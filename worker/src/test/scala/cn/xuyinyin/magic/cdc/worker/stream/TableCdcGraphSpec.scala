package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.capture.mysql.SharedMySQLCapture
import cn.xuyinyin.magic.cdc.config.{MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.model.{BatchCheckpoint, CdcCaptureCursor, CdcCapturedBatch, Committed}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.{Done, NotUsed}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

class TableCdcGraphSpec extends AnyWordSpec with Matchers {
  private def localConfig() =
    com.typesafe.config.ConfigFactory
      .parseString("pekko.actor.provider = local")
      .withFallback(com.typesafe.config.ConfigFactory.load())

  "a table CDC graph" should {
    "materialize source, sink, journal and ACK as one independently stoppable stream" in {
      implicit val system: ActorSystem[Nothing] =
        ActorSystem[Nothing](Behaviors.empty, "table-graph-test", localConfig())
      implicit val ec: ExecutionContext = system.executionContext
      implicit val materializer         = SystemMaterializer(system).materializer
      val acknowledged                  = new AtomicInteger(0)
      val order                         = scala.collection.mutable.ArrayBuffer.empty[String]
      val batch = CdcCapturedBatch(
        "source-1",
        "mysql-cdc:capture",
        0,
        "batch-1",
        CdcCaptureCursor(
          "mysql.capture.groups.v1",
          JsObject("sequence" -> JsNumber(1), "version" -> JsNumber(1)).compactPrint,
          "{}"),
        Vector("{\"id\":1}"))
      val capture = new FakeCapture(batch, acknowledged, Some(order))
      val journal = new RecordingJournal(Some(order))
      val sink = new TableGraphSink {
        override def commit(
            subscriptionId: String,
            executionId: String,
            b: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[cn.xuyinyin.magic.cdc.model.BatchCommitResult] = {
          order.synchronized(order += "T");
          Future.successful(
            Committed(
              BatchCheckpoint(
                b.sourceNodeId,
                b.partitionId,
                b.batchSequence,
                b.batchId,
                b.toSourceBatch.cursor,
                b.rows.size,
                b.rows.size)))
        }
      }
      val graph =
        TableCdcGraphRuntime.fromGraph(
          new TableCdcGraph(capture, TableGraphSettings("sub-1", "source-1", "execution-1", "a" * 64), sink, journal))
      val materialized = graph.materialize()
      Await.result(materialized.completion, 5.seconds) shouldBe Done
      acknowledged.get() shouldBe 1
      journal.latest.map(_.batchId) shouldBe Some("batch-1")
      order.toVector shouldBe Vector("T", "J", "L")
      Await.result(materialized.stop(), 5.seconds) shouldBe Done
      system.terminate()
      Await.result(system.whenTerminated, 5.seconds)
    }

    "flush a full pending batch while the source remains open and never double-ack on stop" in {
      checkIdleGraph(failSecond = false)
    }

    "abort an idle source without acknowledging a failed timer checkpoint" in {
      checkIdleGraph(failSecond = true)
    }

    "release table ownership after stop so the graph can be materialized again" in {
      implicit val system: ActorSystem[Nothing] =
        ActorSystem[Nothing](Behaviors.empty, "table-actor-test", localConfig())
      implicit val ec: ExecutionContext = system.executionContext
      implicit val materializer         = SystemMaterializer(system).materializer
      val batch = CdcCapturedBatch(
        "source-1",
        "mysql-cdc:capture",
        0,
        "batch-1",
        CdcCaptureCursor(
          "mysql.capture.groups.v1",
          JsObject("sequence" -> JsNumber(1), "version" -> JsNumber(1)).compactPrint,
          "{}"),
        Vector("{\"id\":1}"))
      val capture = new FakeCapture(batch, new AtomicInteger(0))
      val journal = new RecordingJournal
      val sink = new TableGraphSink {
        override def commit(
            subscriptionId: String,
            executionId: String,
            b: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[cn.xuyinyin.magic.cdc.model.BatchCommitResult] =
          Future.successful(
            Committed(
              BatchCheckpoint(
                b.sourceNodeId,
                b.partitionId,
                b.batchSequence,
                b.batchId,
                b.toSourceBatch.cursor,
                b.rows.size,
                b.rows.size)))
      }
      val actor = system.systemActorOf(
        TableActor(() =>
          new TableCdcGraph(capture, TableGraphSettings("sub-1", "source-1", "execution-1", "b" * 64), sink, journal)),
        "table-owner")
      val probe = org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[TableActor.Reply]()(system)
      actor ! TableActor.Start(probe.ref)
      probe.expectMessage(TableActor.Started)
      actor ! TableActor.Status(probe.ref)
      probe.expectMessage(TableActor.Running(true))
      actor ! TableActor.Stop(probe.ref)
      probe.expectMessage(TableActor.Stopped)
      actor ! TableActor.Status(probe.ref)
      probe.expectMessage(TableActor.Running(false))
      actor ! TableActor.Start(probe.ref)
      probe.expectMessage(TableActor.Started)
      system.terminate()
      Await.result(system.whenTerminated, 5.seconds)
    }

    "coalesce Journal and ACK writes across partial single-row batches instead of flushing every small batch" in {
      implicit val system: ActorSystem[Nothing] =
        ActorSystem[Nothing](Behaviors.empty, "coalesce-partial-test", localConfig())
      implicit val ec: ExecutionContext = system.executionContext
      implicit val materializer         = SystemMaterializer(system).materializer
      try {
        val acks    = new AtomicInteger(0)
        val batches = (0 until 5).toVector.map { idx =>
          CdcCapturedBatch(
            "source-1",
            "mysql-cdc:capture",
            idx.toLong,
            s"batch-$idx",
            CdcCaptureCursor(
              "mysql.capture.groups.v1",
              JsObject("sequence" -> JsNumber(idx + 1), "version" -> JsNumber(1)).compactPrint,
              "{}"),
            Vector(s"""{"id":${idx + 1}}""")) // 1 row < batchSize / 4 (128 / 4 = 32)
        }
        val capture = new SharedMySQLCapture(
          MySQLCdcSourceConfig("cap", "127.0.0.1", 3306, "db", "source_rows", "u", "p", 1, 1, 1),
          MySQLCdcStateConfig("jdbc:mysql://127.0.0.1/db", "u", "p", "offsets", "history", 0),
          new MySQLCaptureStore(() => null, "cap", "lineage", 1024L)) {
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
              b: CdcCapturedBatch,
              journalRevision: Long
            )(implicit ec: ExecutionContext): Future[Done] = {
            acks.incrementAndGet()
            Future.successful(Done)
          }
        }
        val journal = new RecordingJournal
        val sink = new TableGraphSink {
          override def commit(
              subscriptionId: String,
              executionId: String,
              b: CdcCapturedBatch
            )(implicit ec: ExecutionContext): Future[cn.xuyinyin.magic.cdc.model.BatchCommitResult] =
            Future.successful(
              Committed(
                BatchCheckpoint(
                  b.sourceNodeId,
                  b.partitionId,
                  b.batchSequence,
                  b.batchId,
                  b.toSourceBatch.cursor,
                  b.rows.size,
                  b.rows.size)))
        }
        val graph = new TableCdcGraph(
          capture,
          TableGraphSettings("sub-1", "source-1", "execution-1", "c" * 64, batchSize = 128, coalesceAckBatches = 4),
          sink,
          journal)
        val run = graph.materialize()
        Await.result(run.completion, 5.seconds) shouldBe Done
        // batch-0 flushes immediately (`first = true`), batches 1..4 coalesce to 1 flush (`batchesSinceAck >= 4`): 2 ACKs total, 3 coalesced saves.
        acks.get() shouldBe 2
        run.runtimeStats().coalescedJournalSaves shouldBe 3L
        journal.latest.map(_.batchId) shouldBe Some("batch-4")
      } finally {
        system.terminate()
        Await.result(system.whenTerminated, 5.seconds)
      }
    }
  }

  private def checkIdleGraph(failSecond: Boolean): Unit = {
    implicit val system: ActorSystem[Nothing] =
      ActorSystem[Nothing](Behaviors.empty, "idle-graph-test", localConfig())
    implicit val ec: ExecutionContext = system.executionContext
    implicit val materializer = SystemMaterializer(system).materializer
    try {
      val ack = new AtomicInteger()
      val batch = CdcCapturedBatch("s", "p", 0, "batch-1", CdcCaptureCursor("test", "{}", "{}"), Vector.fill(8)("x"))
      val journal = new RecordingJournal(failSecond = failSecond)
      val sink = new TableGraphSink {
        override def commit(sub: String, execution: String, b: CdcCapturedBatch)(implicit ec: ExecutionContext) =
          Future.successful(Committed(BatchCheckpoint(b.sourceNodeId, b.partitionId, b.batchSequence,
            b.batchId, b.cursor.toSourceCursor, b.rows.size, b.rows.size)))
      }
      val graph = new TableCdcGraph(new FakeCapture(batch, ack, idle = true),
        TableGraphSettings("sub", "s", "exec", "a" * 64, batchSize = 8, coalesceAckBatches = 8), sink, journal)
      val run = graph.materialize()
      if (failSecond) {
        val failure = intercept[IllegalStateException](Await.result(run.completion, 5.seconds))
        failure.getMessage shouldBe "timer persistence failed"
        ack.get shouldBe 1
        journal.latest.map(_.batchId) shouldBe Some("batch-1")
      } else {
        val deadline = 5.seconds.fromNow
        while (ack.get < 2 && deadline.hasTimeLeft()) Thread.sleep(10)
        ack.get shouldBe 2
        journal.latest.map(_.batchId) shouldBe Some("batch-2")
        run.completion.isCompleted shouldBe false
        Await.result(run.stop(), 5.seconds)
        ack.get shouldBe 2
      }
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 5.seconds)
    }
  }

  final private class RecordingJournal(order: Option[scala.collection.mutable.ArrayBuffer[String]] = None,
      failSecond: Boolean = false)
      extends TableGraphJournal {
    @volatile private var value: Option[BatchCheckpoint] = None
    override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
      if (failSecond && checkpoint.batchId == "batch-2") Future.failed(new IllegalStateException("timer persistence failed"))
      else {
        order.foreach(buffer => buffer.synchronized { buffer += "J" })
        value = Some(checkpoint)
        Future.successful(1L)
      }
    }
    override def latest: Option[BatchCheckpoint] = value
  }

  final private class FakeCapture(
      batch: CdcCapturedBatch,
      acknowledged: AtomicInteger,
      order: Option[scala.collection.mutable.ArrayBuffer[String]] = None,
      idle: Boolean = false)
      extends SharedMySQLCapture(
        MySQLCdcSourceConfig("cap", "127.0.0.1", 3306, "db", "source_rows", "u", "p", 1, 1, 1),
        MySQLCdcStateConfig("jdbc:mysql://127.0.0.1/db", "u", "p", "offsets", "history", 0),
        new MySQLCaptureStore(() => null, "cap", "lineage", 1024L)) {
    override def tableSource(
        subscriptionId: String,
        sourceNodeId: String,
        executionId: String,
        after: Long,
        sequence: Long,
        batchSize: Int,
        consumerId: String
      )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] =
      if (idle) Source(Vector(batch, batch.copy(batchSequence = 1, batchId = "batch-2")))
        .concat(Source.maybe[CdcCapturedBatch])
      else Source.single(batch)
    override def acknowledgeTableBatch(
        subscriptionId: String,
        sourceNodeId: String,
        consumerId: String,
        b: CdcCapturedBatch,
        journalRevision: Long
      )(implicit ec: ExecutionContext): Future[Done] = {
      acknowledged.incrementAndGet(); order.foreach(buffer => buffer.synchronized { buffer += "L" });
      Future.successful(Done)
    }
  }
}
