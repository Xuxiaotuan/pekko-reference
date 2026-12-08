package cn.xuyinyin.magic.cdc.worker.causality

import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{BatchCommitResult, CdcCaptureCursor, CdcCapturedBatch, CdcOperation}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapTarget
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec
import cn.xuyinyin.magic.cdc.worker.bootstrap.postgres.PostgresCtidSplitStrategy
import cn.xuyinyin.magic.cdc.worker.sink.postgres.{PostgresSinkApplyEngine, PostgresSinkConfig}
import cn.xuyinyin.magic.cdc.worker.stream.SubSpanBatchPipeline
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.{CompletableFuture, Executors, TimeUnit}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration._

final class P5CtidAndCausalitySlotSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")
  private val proto = CdcGroupProtocol("uk-rep", "gen-1", "55555555-5555-5555-5555-555555555555")

  "PostgresCtidSplitStrategy (P5 Physical Block Splitter)" should {
    "plan O(1) disjoint ctid page intervals with a right-open final tail range" in {
      val ranges = PostgresCtidSplitStrategy.planBlockRanges(totalPages = 2500L, pagesPerChunk = 1000)
      ranges.size shouldBe 3
      ranges(0).sqlWherePredicate shouldBe "ctid >= '(0,1)'::tid AND ctid < '(1000,1)'::tid"
      ranges(1).sqlWherePredicate shouldBe "ctid >= '(1000,1)'::tid AND ctid < '(2000,1)'::tid"
      ranges(2).sqlWherePredicate shouldBe "ctid >= '(2000,1)'::tid"
    }
  }

  "CausalitySlotDetector & BootstrapTarget Secondary-UK Support (P5)" should {
    "discover secondary UNIQUE constraints and prevent unique_violation under concurrent DELETE(id=1, email='a') -> INSERT(id=2, email='a')" in {
      val dbName = "uk_spec_" + UUID.randomUUID().toString.replace("-", "")
      val url    = s"jdbc:h2:mem:$dbName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
      val open: () => Connection = () => DriverManager.getConnection(url, "sa", "")

      val init = open()
      try {
        PostgresSinkApplyEngine.ensureLedgerSchema(init)
        val st = init.createStatement()
        try {
          st.execute("""CREATE TABLE "users" ("id" BIGINT PRIMARY KEY, "email" VARCHAR(128) NOT NULL UNIQUE, "name" VARCHAR(64) NOT NULL)""")
        } finally st.close()
      } finally init.close()

      val schemaJson =
        """{"columns":[
          |  {"name":"id","jdbcType":-5,"typeName":"BIGINT","optional":false},
          |  {"name":"email","jdbcType":12,"typeName":"VARCHAR","length":128,"optional":false},
          |  {"name":"name","jdbcType":12,"typeName":"VARCHAR","length":64,"optional":false}
          |],"primaryKeyColumnNames":["id"]}""".stripMargin
      val codec  = new BootstrapRowCodec(schemaJson)
      val target = new BootstrapTarget(open, "users", codec, "task-uk-1", dialect = "postgres")

      // Previously threw `bootstrap v1 forbids secondary unique constraints` — now succeeds and discovers `email`!
      target.claim()
      val discoveredUks = target.discoverSecondaryUniqueKeys()
      discoveredUks.map(_.map(_.toLowerCase)) should contain(Vector("email"))

      val pool = Executors.newFixedThreadPool(4)
      implicit val ec: ExecutionContext = ExecutionContext.fromExecutorService(pool)
      try {
        val basePg = new PostgresSinkApplyEngine(
          open,
          PostgresSinkConfig("users", Vector("id"), preserveCrossKeyOrder = true),
          Some(proto)
        )
        // Adversarial delay: make `DELETE` take 45ms while `INSERT` takes 1ms!
        // Without `CausalitySlotDetector`, `INSERT(id=2, email='alice@x.com')` would run 44ms BEFORE `DELETE(id=1, email='alice@x.com')` and fail with unique_violation!
        val adversarialSink = new SinkApplyEngine {
          override def commit(
              subscriptionId: String,
              executionId: String,
              batch: CdcCapturedBatch
            )(implicit ec: ExecutionContext): Future[BatchCommitResult] = {
            val isDelete = batch.rows.headOption.exists(_.contains(""""op":"d""""))
            val delayMs  = if (isDelete) 45L else 1L
            val p        = Promise[Unit]()
            CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS).execute(() => p.trySuccess(()))
            p.future.flatMap(_ => basePg.commit(subscriptionId, executionId, batch)(ec))(ec)
          }
        }

        val pipeline = new SubSpanBatchPipeline(
          adversarialSink,
          subSpanParallelism = 4,
          explicitProtocol = Some(proto),
          secondaryUniqueKeys = discoveredUks
        )

        def mkGrp(pos: Long, op: CdcOperation, id: Long, beforeEmail: Option[String], afterEmail: Option[String], name: String): String = {
          val env = CdcEnvelope(
            1,
            op,
            JsObject("id" -> JsNumber(id)),
            beforeEmail.map(em => JsObject("id" -> JsNumber(id), "email" -> JsString(em), "name" -> JsString(name))),
            afterEmail.map(em => JsObject("id" -> JsNumber(id), "email" -> JsString(em), "name" -> JsString(name))),
            CdcSourcePosition("pg-1", "app", "users", snapshot = false, Some("wal.1"), Some(pos), Some(0), None)
          )
          CdcGroup(CdcGroup.id(proto, env), Vector(s"single.${op.code}" -> env)).canonicalJson
        }

        // Seed id=1 with 'alice@x.com', then DELETE id=1 ('alice@x.com') + INSERT id=2 ('alice@x.com') + 10 disjoint users concurrently!
        val rows = Vector(
          mkGrp(1L, CdcOperation.Create, 1L, None, Some("alice@x.com"), "Alice-Old"),
          mkGrp(2L, CdcOperation.Delete, 1L, Some("alice@x.com"), None, "Alice-Old"),
          mkGrp(3L, CdcOperation.Create, 2L, None, Some("alice@x.com"), "Alice-New")
        ) ++ (10 to 19).toVector.map(i => mkGrp(i.toLong, CdcOperation.Create, i.toLong, None, Some(s"u$i@x.com"), s"User-$i"))

        val cur   = """{"sequence":100}"""
        val batch = CdcCapturedBatch("bootstrap", "users", 0L, "uk-b0", CdcCaptureCursor("L", cur, cur), rows)
        Await.result(pipeline.commit("uk-rep", "exec-uk", batch), 10.seconds)

        val check = open()
        try {
          val rs = check.createStatement().executeQuery("""SELECT "id", "name" FROM "users" WHERE "email" = 'alice@x.com'""")
          rs.next() shouldBe true
          rs.getLong(1) shouldBe 2L
          rs.getString(2) shouldBe "Alice-New"
          rs.next() shouldBe false
          rs.close()
        } finally check.close()
      } finally pool.shutdown()
    }
  }
}
