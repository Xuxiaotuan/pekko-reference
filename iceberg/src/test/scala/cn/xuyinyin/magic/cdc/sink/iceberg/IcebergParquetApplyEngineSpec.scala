package cn.xuyinyin.magic.cdc.sink.iceberg

import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  CdcCaptureCursor,
  CdcCapturedBatch,
  CdcOperation,
  Committed
}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration._

final class IcebergParquetApplyEngineSpec extends AnyWordSpec with Matchers {

  implicit private val ec: ExecutionContext = ExecutionContext.global
  private val proto = CdcGroupProtocol("ice-sub-1", "gen-1", "77777777-7777-7777-7777-777777777777")

  private def mkGroup(pos: Long, op: CdcOperation, id: String, beforeAmt: Option[String], afterAmt: Option[String]): String = {
    val env = CdcEnvelope(
      1,
      op,
      JsObject("id" -> JsString(id)),
      beforeAmt.map(a => JsObject("id" -> JsString(id), "amount" -> JsString(a), "region" -> JsString("ap-east"))),
      afterAmt.map(a => JsObject("id" -> JsString(id), "amount" -> JsString(a), "region" -> JsString("ap-east"))),
      CdcSourcePosition("mysql-1", "lake", "orders", snapshot = false, Some("bin.1"), Some(pos), Some(0), None)
    )
    CdcGroup(CdcGroup.id(proto, env), Vector(s"single.${op.code}" -> env)).canonicalJson
  }

  "IcebergParquetApplyEngine & MiniParquetCodec (P8 Lakehouse Sink)" should {

    "write spec-valid PAR1 Parquet Data & Equality-Delete files, annihilate 0_Z cycles, and deduplicate crash replays via Iceberg v2 Snapshot Summary" in {
      val rootDir = Files.createTempDirectory("pekko-cdc-iceberg-spec-")
      val cfg = IcebergSinkConfig(
        tableRootDir = rootDir,
        tableName = "orders_lake",
        columns = Vector("id", "amount", "region"),
        primaryKeyColumns = Vector("id")
      )
      val engine = new IcebergParquetApplyEngine(cfg, Some(proto))

      // Batch 0:
      // - id="101": Create(10.00) -> Update(25.50) (telescopes to 1 Data row!)
      // - id="102": Create(99.00)
      // - id="999": Create(5.00) -> Delete(5.00) (DBSP 0_Z annihilation in STREAMING -> never touches Parquet!)
      val b0Rows = Vector(
        mkGroup(1L, CdcOperation.Create, "101", None, Some("10.00")),
        mkGroup(2L, CdcOperation.Update, "101", Some("10.00"), Some("25.50")),
        mkGroup(3L, CdcOperation.Create, "102", None, Some("99.00")),
        mkGroup(4L, CdcOperation.Create, "999", None, Some("5.00")),
        mkGroup(5L, CdcOperation.Delete, "999", Some("5.00"), None)
      )
      val cur0 = """{"sequence":5}"""
      val b0   = CdcCapturedBatch("bootstrap", "orders", 0L, "ice-b0", CdcCaptureCursor("L", cur0, cur0), b0Rows)

      val r0 = Await.result(engine.commit("ice-sub-1", "exec-1", b0), 5.seconds)
      r0 shouldBe a[Committed]

      // Crash-recovery replay of Batch 0 -> must return AlreadyCommitted without creating a new Iceberg snapshot!
      val metaAfterB0 = engine.currentMetadataJson()
      val r0Replay    = Await.result(engine.commit("ice-sub-1", "exec-1", b0), 5.seconds)
      r0Replay shouldBe an[AlreadyCommitted]
      engine.currentMetadataJson() shouldBe metaAfterB0

      // Batch 1:
      // - Delete id="102" (emits Iceberg v2 Equality-Delete Parquet file `content = 2`!)
      // - Create id="103" (88.00)
      val b1Rows = Vector(
        mkGroup(6L, CdcOperation.Delete, "102", Some("99.00"), None),
        mkGroup(7L, CdcOperation.Create, "103", None, Some("88.00"))
      )
      val cur1 = """{"sequence":7}"""
      val b1   = CdcCapturedBatch("bootstrap", "orders", 1L, "ice-b1", CdcCaptureCursor("L", cur1, cur1), b1Rows)
      Await.result(engine.commit("ice-sub-1", "exec-1", b1), 5.seconds) shouldBe a[Committed]

      // Verify written `.parquet` files on disk carry genuine `PAR1` header & trailing magic
      val parquetFiles = Files.list(rootDir.resolve("data")).iterator()
      var countFiles   = 0
      while (parquetFiles.hasNext) {
        val p     = parquetFiles.next()
        val bytes = Files.readAllBytes(p)
        new String(bytes, 0, 4, StandardCharsets.US_ASCII) shouldBe "PAR1"
        new String(bytes, bytes.length - 4, 4, StandardCharsets.US_ASCII) shouldBe "PAR1"
        countFiles += 1
      }
      countFiles shouldBe 3 // 1 Data file (b0) + 1 Equality-Delete file (b1) + 1 Data file (b1)

      // Replay Iceberg v2 manifests to materialize table state -> exact convergence!
      val liveState = engine.materializeTableState()
      liveState.size shouldBe 2
      liveState("""{"id":"101"}""").fields("amount") shouldBe JsString("25.50")
      liveState("""{"id":"103"}""").fields("amount") shouldBe JsString("88.00")
      liveState.contains("""{"id":"102"}""") shouldBe false
      liveState.contains("""{"id":"999"}""") shouldBe false

      val meta = engine.currentMetadataJson()
      meta.fields("format-version") shouldBe JsNumber(2)
      meta.fields("snapshots").asInstanceOf[JsArray].elements.size shouldBe 2
    }
  }
}
