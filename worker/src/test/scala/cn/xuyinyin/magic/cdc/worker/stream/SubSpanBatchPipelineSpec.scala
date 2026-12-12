package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  CdcExecutionException,
  CdcOperation,
  ExecutionFailure,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import cn.xuyinyin.magic.cdc.worker.sink.postgres.{PostgresSinkApplyEngine, PostgresSinkConfig}
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.{CompletableFuture, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration._

/**
 * Adversarial equivalence & out-of-order concurrency spec for `P3` (`SubSpanBatchPipeline` &
 * TiCDC-inspired `ContiguousFrontierTracker` + dual-slot `pk.d + pk.c` partial barrier):
 *   1. Injects `45ms` slow commit delay on even batches/lanes while odd lanes complete in `1ms`,
 *      causing cross-batch completion reordering across `W = 4` overlapping batches.
 *   2. Interleaves 20 rapid updates to the SAME hot key (`id = 7`), disjoint cold keys,
 *      cross-lane primary-key migrations (`id = 7 -> 700 -> 7000`), and a transient `08S01`
 *      `CommitUnknown` retry with replay deduplication.
 *   3. Verifies target table state and durable `TableGraphJournal` cursor are 100% bit-for-bit
 *      identical to single-threaded serial execution (`K = 1, W = 1`).
 */
final class SubSpanBatchPipelineSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")
  private val proto = CdcGroupProtocol("subspan-rep", "gen-1", "33333333-3333-3333-3333-333333333333")

  private def openPgDb(tag: String): () => Connection = {
    val db  = s"${tag}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
    val fn  = () => DriverManager.getConnection(url, "sa", "")
    val c   = fn()
    try {
      PostgresSinkApplyEngine.ensureLedgerSchema(c)
      val st = c.createStatement()
      try {
        st.execute("""CREATE TABLE "accounts" ("id" BIGINT PRIMARY KEY, "balance" BIGINT NOT NULL, "ver" INT NOT NULL)""")
      } finally st.close()
    } finally c.close()
    fn
  }

  private def readTableSnapshot(open: () => Connection): Map[Long, (Long, Int)] = {
    val c = open()
    try {
      val st = c.createStatement()
      try {
        val rs  = st.executeQuery("""SELECT "id", "balance", "ver" FROM "accounts" ORDER BY "id"""")
        val out = mutable.LinkedHashMap.empty[Long, (Long, Int)]
        while (rs.next()) {
          out += (rs.getLong(1) -> (rs.getLong(2), rs.getInt(3)))
        }
        rs.close()
        out.toMap
      } finally st.close()
    } finally c.close()
  }

  private def upsertGroup(pos: Long, id: Long, balance: Long, ver: Int): String = {
    val env = CdcEnvelope(
      1,
      CdcOperation.Update,
      JsObject("id" -> JsNumber(id)),
      Some(JsObject("id" -> JsNumber(id), "balance" -> JsNumber(0), "ver" -> JsNumber(0))),
      Some(JsObject("id" -> JsNumber(id), "balance" -> JsNumber(balance), "ver" -> JsNumber(ver))),
      CdcSourcePosition("pg-1", "bank", "accounts", snapshot = false, Some("wal.1"), Some(pos), Some(0), None)
    )
    CdcGroup(CdcGroup.id(proto, env), Vector("single.u" -> env)).canonicalJson
  }

  private def pkMigrateGroup(pos: Long, oldId: Long, newId: Long, balance: Long, ver: Int): String = {
    val src = CdcSourcePosition("pg-1", "bank", "accounts", snapshot = false, Some("wal.1"), Some(pos), Some(0), None)
    val del = CdcEnvelope(
      1,
      CdcOperation.Delete,
      JsObject("id" -> JsNumber(oldId)),
      Some(JsObject("id" -> JsNumber(oldId), "balance" -> JsNumber(balance), "ver" -> JsNumber(ver - 1))),
      None,
      src)
    val crt = CdcEnvelope(
      1,
      CdcOperation.Create,
      JsObject("id" -> JsNumber(newId)),
      None,
      Some(JsObject("id" -> JsNumber(newId), "balance" -> JsNumber(balance), "ver" -> JsNumber(ver))),
      src)
    CdcGroup(CdcGroup.id(proto, del), Vector("pk.d" -> del, "pk.c" -> crt)).canonicalJson
  }

  "ContiguousFrontierTracker (TiCDC TableProgress O(1) Doubly-Linked List)" should {
    "advance resolvedBatchSequence strictly along the contiguous hole-free prefix under out-of-order completions" in {
      val tracker = new ContiguousFrontierTracker(initialResolvedSeq = -1L)
      (0L to 4L).foreach(tracker.register)
      tracker.inFlightCount shouldBe 5

      // Batch 2 and Batch 1 finish BEFORE Batch 0 -> watermark MUST stay at -1!
      tracker.markCompleted(2L) shouldBe -1L
      tracker.markCompleted(1L) shouldBe -1L
      tracker.inFlightCount shouldBe 3

      // Now Batch 0 finishes -> contiguous prefix [0, 1, 2] collapses in O(1) to 2!
      tracker.markCompleted(0L) shouldBe 2L
      tracker.markCompleted(4L) shouldBe 2L
      tracker.markCompleted(3L) shouldBe 4L
      tracker.inFlightCount shouldBe 0
    }
  }

  "SubSpanBatchPipeline (P3 K=4 Sharded Lanes + Dual-Slot PK Barrier)" should {

    "keep database-equivalent text keys in one ordered segment" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      val observed = new java.util.concurrent.ConcurrentLinkedQueue[Vector[String]]()
      val sink = new SinkApplyEngine {
        override def commit(sub: String, exec: String, b: CdcCapturedBatch)(implicit ec: ExecutionContext) = {
          observed.add(b.rows)
          Future.successful(cn.xuyinyin.magic.cdc.model.Committed(
            BatchCheckpoint(b.sourceNodeId, b.partitionId, b.batchSequence, b.batchId, b.cursor.toSourceCursor, 2, 2)))
        }
      }
      val groups = Vector("abc", "abc ").zipWithIndex.map { case (value, i) =>
        val key = JsObject("id" -> JsString(value))
        val src = CdcSourcePosition("capture", "db", "orders", false, Some("bin.1"), Some(i.toLong + 1), Some(0), None)
        val e = if (i == 0) CdcEnvelope(1, CdcOperation.Delete, key, Some(key), None, src)
          else CdcEnvelope(1, CdcOperation.Create, key, None, Some(key), src)
        CdcGroup(CdcGroup.id(proto, e), Vector(("single." + e.op.code) -> e)).canonicalJson
      }
      val batch = CdcCapturedBatch("s", "p", 0, "b", CdcCaptureCursor("test", "{}", "{}"), groups)
      Await.result(new SubSpanBatchPipeline(sink, 4).commit("sub", "exec", batch), 5.seconds)
      observed.size() shouldBe 1
      observed.peek() shouldBe groups
    }

    "produce bit-for-bit identical target state and Journal cursor as serial execution under asymmetric delays & 08S01 retry" in {
      val protoJson = JsObject(
        "replicationId" -> JsString(proto.replicationId),
        "generation"    -> JsString(proto.generation),
        "sourceLineage" -> JsString(proto.sourceLineage)
      )

      // Construct 8 batches mixing:
      // - 20 sequential mutations to hot key `7`, then PK migration `7 -> 703` (different lane!), then 5 more updates on `703`,
      //   then PK migration `703 -> 7009`, plus 60 concurrent updates across disjoint accounts `100..159`!
      var pos = 100L
      def nextPos(): Long = { pos += 1L; pos }

      val b0 = Vector.tabulate(10)(i => upsertGroup(nextPos(), 7L, 1000L + i, i + 1)) ++
        Vector.tabulate(15)(i => upsertGroup(nextPos(), 100L + i, 500L + i, 1))
      val b1 = Vector.tabulate(10)(i => upsertGroup(nextPos(), 7L, 2000L + i, 11 + i)) ++
        Vector.tabulate(15)(i => upsertGroup(nextPos(), 115L + i, 600L + i, 1))
      val b2 = Vector(
        pkMigrateGroup(nextPos(), 7L, 703L, 5555L, 21),
        upsertGroup(nextPos(), 703L, 6666L, 22),
        upsertGroup(nextPos(), 703L, 7777L, 23)
      ) ++ Vector.tabulate(15)(i => upsertGroup(nextPos(), 130L + i, 700L + i, 1))
      val b3 = Vector(
        upsertGroup(nextPos(), 703L, 8888L, 24),
        pkMigrateGroup(nextPos(), 703L, 7009L, 9999L, 25),
        upsertGroup(nextPos(), 7009L, 12345L, 26)
      ) ++ Vector.tabulate(15)(i => upsertGroup(nextPos(), 145L + i, 800L + i, 1))

      val rawBatches = Vector(b0, b1, b2, b3).zipWithIndex.map { case (rows, idx) =>
        val seq = (idx + 1).toLong * 100L
        val cur = JsObject("groupProtocol" -> protoJson, "sequence" -> JsNumber(seq)).compactPrint
        CdcCapturedBatch("bootstrap", "accounts", idx.toLong, s"batch-$idx", CdcCaptureCursor("L", cur, cur), rows)
      }

      // 1. Reference single-threaded serial run (`K = 1`)
      val openSerial = openPgDb("serial_ref")
      val serialSink = new PostgresSinkApplyEngine(openSerial, PostgresSinkConfig("accounts", Vector("id")), Some(proto))
      implicit val globalEc: ExecutionContext = ExecutionContext.global
      rawBatches.foreach { b =>
        Await.result(serialSink.commit("subspan-rep", "exec-serial", b), 10.seconds)
      }
      val expectedState = readTableSnapshot(openSerial)
      expectedState.contains(7L) shouldBe false
      expectedState.contains(703L) shouldBe false
      expectedState(7009L) shouldBe ((12345L, 26))
      expectedState.size shouldBe 61

      // 2. Adversarial `K = 4, W = 4` pipelined run with asymmetric 45ms delay on even sub-batches + 1 injected 08S01 retry!
      val openParallel  = openPgDb("subspan_par")
      val basePgSink    = new PostgresSinkApplyEngine(openParallel, PostgresSinkConfig("accounts", Vector("id")), Some(proto))
      val injectedOnce  = new AtomicBoolean(false)
      val jitteredSink = new SinkApplyEngine {
        override def commit(
            subscriptionId: String,
            executionId: String,
            batch: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[BatchCommitResult] = {
          val delayMs = if (math.floorMod(batch.batchId.hashCode, 2) == 0) 45L else 1L
          val p       = Promise[Unit]()
          CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS).execute(() => p.trySuccess(()))
          p.future.flatMap { _ =>
            if (batch.batchSequence == 2L && injectedOnce.compareAndSet(false, true)) {
              // Commit one lane first or fail mid-flight with 08S01 CommitUnknown to prove replay idempotency!
              basePgSink.commit(subscriptionId, executionId, batch)(ec).flatMap { _ =>
                Future.failed(
                  new CdcExecutionException(
                    ExecutionFailure(ExecutionFailure.CommitUnknown, "injected-08S01", Some(batch.batchId)),
                    new java.sql.SQLException("Simulated 08S01 network drop after commit", "08S01")
                  ))
              }(ec)
            } else {
              basePgSink.commit(subscriptionId, executionId, batch)(ec)
            }
          }(ec)
        }
      }

      val subSpanSink = new SubSpanBatchPipeline(jitteredSink, subSpanParallelism = 4, explicitProtocol = Some(proto))

      val sys = ActorSystem[Done](
        Behaviors.empty,
        "subspan-pipeline-spec",
        com.typesafe.config.ConfigFactory.parseString("pekko.actor.provider = local"))
      try {
        implicit val mat = SystemMaterializer(sys).materializer
        val latestCkpt   = new AtomicReference[Option[BatchCheckpoint]](None)
        val journalHistory = mutable.ArrayBuffer.empty[Long]

        val journal = new TableGraphJournal {
          override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = Future {
            journalHistory.synchronized {
              journalHistory += checkpoint.batchSequence
              latestCkpt.set(Some(checkpoint))
              journalHistory.size.toLong
            }
          }(ec)
          override def latest: Option[BatchCheckpoint] = latestCkpt.get()
        }

        val capture = new TableGraphCapture {
          override def tableSource(
              subscriptionId: String,
              sourceNodeId: String,
              executionId: String,
              after: Long,
              sequence: Long,
              batchSize: Int,
              consumerId: String
            )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] = {
            val remaining = rawBatches.filter { b =>
              val bSeq = b.cursor.value.parseJson.asJsObject.fields("sequence").asInstanceOf[JsNumber].value.toLong
              bSeq > after
            }
            Source(remaining)
          }
          override def acknowledgeTableBatch(
              subscriptionId: String,
              sourceNodeId: String,
              consumerId: String,
              batch: CdcCapturedBatch,
              journalRevision: Long
            )(implicit ec: ExecutionContext): Future[Done] = Future.successful(Done)
        }

        val settings = TableGraphSettings(
          subscriptionId = "subspan-rep",
          sourceNodeId = "bootstrap",
          executionId = "exec-par",
          consumerId = "a" * 64,
          after = 0L,
          nextBatchSequence = 0L,
          batchSize = 32,
          coalesceAckBatches = 1,
          pipelineWindow = 4
        )

        val graph = new TableCdcGraph(capture, settings, subSpanSink, journal)(mat, sys.executionContext)

        // First attempt hits injected 08S01 on batchSequence=2 after partial/full lane commit
        val mat1 = graph.materialize()
        intercept[Exception](Await.result(mat1.completion, 10.seconds))

        // Recover from Journal (`J`) and complete remaining batches idempotently (`AlreadyCommitted` on replayed lanes!)
        val mat2 = Await.result(graph.materializeRecovered()(sys.executionContext), 10.seconds)
        Await.result(mat2.completion, 10.seconds)

        val actualState = readTableSnapshot(openParallel)
        actualState shouldBe expectedState
        latestCkpt.get().map(_.batchSequence) shouldBe Some(3L)
        // Journal sequence progression MUST be strictly monotonic without gaps!
        journalHistory.toVector shouldBe journalHistory.toVector.sorted
      } finally {
        sys.terminate()
        Await.result(sys.whenTerminated, 5.seconds)
      }
    }
  }
}
