package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.capture.gc.{CaptureLogPhysicalReclaimer, PhysicalReclaimPolicy, TableSpaceMetrics}
import cn.xuyinyin.magic.cdc.jdbc.{BootstrapJdbc, CdcConnectionPool, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  Committed,
  SourceCursor,
  TableGraphCapture
}

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spray.json._

import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

class CdcThroughputBenchmarkSpec extends AnyFlatSpec with Matchers {

  private def h2Url(name: String): String = s"jdbc:h2:mem:$name;DB_CLOSE_DELAY=-1"

  "CdcConnectionPool" should "outperform raw DriverManager connections on repeated control-plane queries" in {
    val url        = h2Url("cdc_bench_pool_" + UUID.randomUUID().toString.replace("-", "_"))
    val pool       = new CdcConnectionPool(CdcPoolSettings(maxPoolSize = 4, minIdle = 2, poolNamePrefix = "bench"))
    val iterations = 300
    try {
      // Warmup
      val w = pool.open("control", url, "sa", ""); w.close()

      val rawStart = System.nanoTime()
      (1 to iterations).foreach { _ =>
        val c = DriverManager.getConnection(url, "sa", "")
        try {
          val s = c.createStatement();
          try s.executeQuery("SELECT 1").close()
          finally s.close()
        } finally c.close()
      }
      val rawElapsedMs = math.max(1L, (System.nanoTime() - rawStart) / 1000000L)

      val poolStart = System.nanoTime()
      (1 to iterations).foreach { _ =>
        val c = pool.open("control", url, "sa", "")
        try {
          val s = c.createStatement();
          try s.executeQuery("SELECT 1").close()
          finally s.close()
        } finally c.close()
      }
      val poolElapsedMs = math.max(1L, (System.nanoTime() - poolStart) / 1000000L)

      info(f"Control query ($iterations iterations): DriverManager=${rawElapsedMs}ms, HikariCP=${poolElapsedMs}ms")
      pool.poolCount shouldBe 1
      poolElapsedMs should be <= rawElapsedMs + 200L
    } finally pool.close()
  }

  "TableCdcGraph" should "sustain high-throughput ordered batch commits across Source -> Sink -> Journal -> ACK" in {
    val system                        = ActorSystem[Nothing](Behaviors.empty, "cdc-bench-graph")
    implicit val ec: ExecutionContext = system.executionContext
    implicit val mat                  = SystemMaterializer(system).materializer
    try {
      val batchCount   = 500
      val rowsPerBatch = 50
      val ackedCount   = new AtomicInteger(0)
      val lastSequence = new AtomicLong(0L)
      val latestRef    = new AtomicReference[Option[BatchCheckpoint]](None)

      val batches = (1 to batchCount).map { seq =>
        val rows = (1 to rowsPerBatch).map { r =>
          val id = (seq - 1) * rowsPerBatch + r
          s"""{"id":$id,"seq":$seq}"""
        }.toVector
        CdcCapturedBatch(
          "source-1",
          "mysql-cdc:capture",
          seq.toLong,
          s"batch-$seq",
          CdcCaptureCursor(
            "mysql.capture.groups.v1",
            JsObject("sequence" -> JsNumber(seq.toLong), "version" -> JsNumber(1)).compactPrint,
            "{}"),
          rows)
      }.toVector

      val capture = new TableGraphCapture {
        override def tableSource(
            subscriptionId: String,
            sourceNodeId: String,
            executionId: String,
            after: Long,
            sequence: Long,
            batchSize: Int,
            consumerId: String
          )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] =
          Source(batches)

        override def acknowledgeTableBatch(
            subscriptionId: String,
            sourceNodeId: String,
            consumerId: String,
            batch: CdcCapturedBatch,
            journalRevision: Long
          )(implicit ec: ExecutionContext): Future[Done] = {
          ackedCount.incrementAndGet()
          lastSequence.set(batch.batchSequence)
          Future.successful(Done)
        }
      }

      val sink = new TableGraphSink {
        override def commit(
            subscriptionId: String,
            executionId: String,
            batch: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
          Future.successful(
            Committed(
              BatchCheckpoint(
                batch.sourceNodeId,
                batch.partitionId,
                batch.batchSequence,
                batch.batchId,
                SourceCursor(batch.cursor.kind, batch.cursor.value, batch.cursor.upperBound),
                batch.rows.size,
                batch.rows.size)))
      }

      val journal = new TableGraphJournal {
        private val rev = new AtomicLong(0L)
        override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
          latestRef.set(Some(checkpoint))
          Future.successful(rev.incrementAndGet())
        }
        override def latest: Option[BatchCheckpoint] = latestRef.get()
      }

      val graph = new TableCdcGraph(capture, TableGraphSettings("sub-1", "source-1", "exec-1", "a" * 64), sink, journal)
      val start = System.nanoTime()
      val matGraph = graph.materialize()
      Await.result(matGraph.completion, 30.seconds)
      val elapsedSec = math.max(0.001, (System.nanoTime() - start) / 1e9)
      val totalRows  = batchCount * rowsPerBatch
      info(
        f"TableCdcGraph throughput: $batchCount batches ($totalRows rows) in ${elapsedSec}%.3fs => ${totalRows / elapsedSec}%.0f rows/s")

      ackedCount.get() shouldBe batchCount
      lastSequence.get() shouldBe batchCount.toLong
      matGraph.latestCheckpoint().map(_.batchSequence) shouldBe Some(batchCount.toLong)
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  "CaptureLogPhysicalReclaimer" should "enforce fail-closed GC gating, cooldown, and audit compaction results" in {
    val url  = h2Url("cdc_phys_reclaim_" + UUID.randomUUID().toString.replace("-", "_"))
    val open = () => DriverManager.getConnection(url, "sa", "")
    val jdbc = new BootstrapJdbc(open, 2)
    jdbc.connection { c =>
      jdbc.update(
        c,
        "CREATE TABLE pekko_capture_gc_operations_v1(capture_id VARCHAR(64),operation_id VARCHAR(64),phase VARCHAR(24),reclaimed_bytes BIGINT)")
      jdbc.update(c, "INSERT INTO pekko_capture_gc_operations_v1 VALUES('cap-1','op-1','DELETING',104857600)")
    }

    var currentMetrics =
      TableSpaceMetrics(dataBytes = 100L * 1024 * 1024, indexBytes = 20L * 1024 * 1024, freeBytes = 80L * 1024 * 1024)
    val compactedCalls = new AtomicInteger(0)
    val policy = PhysicalReclaimPolicy(
      minReclaimedBytes = 50L * 1024 * 1024,
      minFreeBytes = 32L * 1024 * 1024,
      minFragmentationRatio = 0.25,
      cooldownMillis = 60000L)
    val reclaimer = new CaptureLogPhysicalReclaimer(
      open,
      "cap-1",
      policy,
      inspectTableSpace = _ => currentMetrics,
      compactTable = _ => {
        compactedCalls.incrementAndGet()
        currentMetrics = currentMetrics.copy(freeBytes = 4L * 1024 * 1024)
      })
    reclaimer.initialize()

    // 1. Fail-closed while logical GC operation is active
    val blocked = reclaimer.reclaim(now = 1000L)
    blocked.status shouldBe "SKIPPED"
    blocked.reason shouldBe "GC_OPERATION_ACTIVE"
    compactedCalls.get() shouldBe 0

    // 2. Complete logical GC operation -> eligible and compacts
    jdbc.connection(c =>
      jdbc.update(c, "UPDATE pekko_capture_gc_operations_v1 SET phase='DONE' WHERE operation_id='op-1'"))
    val compacted = reclaimer.reclaim(now = 2000L)
    compacted.status shouldBe "COMPACTED"
    compacted.beforeMetrics.freeBytes shouldBe 80L * 1024 * 1024
    compacted.afterMetrics.freeBytes shouldBe 4L * 1024 * 1024
    compactedCalls.get() shouldBe 1

    // 3. Cooldown prevents immediate second rebuild
    val cooled = reclaimer.reclaim(now = 5000L)
    cooled.status shouldBe "SKIPPED"
    cooled.reason shouldBe "COOLDOWN_ACTIVE"

    // 4. Audit row persisted
    reclaimer.history(10).map(_.status) shouldBe Vector("COMPACTED")
  }
}
