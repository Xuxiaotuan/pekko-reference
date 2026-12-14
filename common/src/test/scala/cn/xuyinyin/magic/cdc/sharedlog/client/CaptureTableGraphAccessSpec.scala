package cn.xuyinyin.magic.cdc.sharedlog.client

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.{CdcMetrics, CdcCaptureCursor, CdcCapturedBatch, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.KillSwitches
import org.apache.pekko.stream.scaladsl.{Keep, Sink}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.{CountDownLatch, Executors, LinkedBlockingQueue, TimeUnit}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

class CaptureTableGraphAccessSpec extends AnyWordSpec with BeforeAndAfterAll {
  private implicit val system: ActorSystem = ActorSystem("capture-test",
    ConfigFactory.parseString("pekko.actor.provider=local").withFallback(ConfigFactory.load()))
  private val executor = Executors.newSingleThreadExecutor()
  private implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(executor)
  private val store = new MySQLCaptureStore(() => fail("unexpected JDBC"), "test", "lineage", 100000L)
  private val config = MySQLCdcSourceConfig("test", "localhost", 1, "db", "t", "", "", 1L, 10, 7)
  private def access(ms: Long) = new SharedLogCaptureClient(config, store, pollIntervalMillis = ms).tableGraphAccess
  private def group(n: Long, schema: String = "a") = PushedCaptureGroup("s", "t", schema, n, n - 1, n.toString)
  private def batch(rows: Vector[PushedCaptureGroup], seq: Long) =
    CdcCapturedBatch("src", "p", seq, "id", CdcCaptureCursor("k", s"""{"sequence":${rows.last.sequence}}""", ""),
      rows.map(_.payload))

  override def afterAll(): Unit = {
    Await.result(system.terminate(), 5.seconds)
    executor.shutdownNow()
    super.afterAll()
  }

  private def metric(key: String): Double = CdcMetrics.renderPrometheus().linesIterator
    .find(_.startsWith(key + " ")).get.split(" ").last.toDouble
  private def reads(reason: String, result: String): Double =
    metric(s"""cdc_capture_durable_reads_total{reason="$reason",result="$result"}""")

  "capture polling" should {
    "measure executor queue time and report errors without retaining failed sources" in {
      val jobs = new LinkedBlockingQueue[Runnable]()
      val held = ExecutionContext.fromExecutor(job => { jobs.add(job); () })
      val before = reads("initial", "error")
      val queued = metric("cdc_capture_durable_queue_seconds_sum")
      val timed = metric("cdc_capture_durable_read_seconds_count")
      val (source, _) = access(100).batchSource(new CapturePushInbox("s"), 10, 3, 2, Duration.Zero,
        (_, _, _) => throw new IllegalStateException("test read"), batch)(held)
      val result = source.runWith(Sink.head)
      val job = jobs.poll(2, TimeUnit.SECONDS)
      assert(metric("cdc_capture_sources_active") == 1)
      assert(jobs.poll(60, TimeUnit.MILLISECONDS) == null)
      job.run()
      intercept[IllegalStateException](Await.result(result, 2.seconds))
      assert(reads("initial", "error") == before + 1)
      assert(metric("cdc_capture_durable_queue_seconds_sum") >= queued + 0.05)
      assert(metric("cdc_capture_durable_read_seconds_count") == timed + 1)
      org.scalatest.concurrent.Eventually.eventually { assert(metric("cdc_capture_sources_active") == 0) }
    }

    "honour the client interval, leave one worker free and detach on cancel" in {
      val calls = new LinkedBlockingQueue[(Long, Long)]()
      val inbox = new CapturePushInbox("s")
      val empty = reads("initial", "empty")
      val (source, offer) = access(250).batchSource(inbox, 10, 3, 10, Duration.Zero,
        (pos, _, seq) => { calls.add(pos -> seq); None }, batch)
      val (kill, done) = source.viaMat(KillSwitches.single)(Keep.right).toMat(Sink.ignore)(Keep.both).run()
      try {
        assert(calls.poll(2, TimeUnit.SECONDS) == (10L -> 3L))
        assert(Await.result(Future(42), 150.millis) == 42)
        assert(calls.poll(180, TimeUnit.MILLISECONDS) == null)
        assert(calls.poll(1, TimeUnit.SECONDS) == (10L -> 3L))
      } finally kill.shutdown()
      Await.result(done, 2.seconds)
      assert(calls.poll(400, TimeUnit.MILLISECONDS) == null)
      assert(reads("initial", "empty") == empty + 1)
      assert(metric("cdc_capture_sources_active") == 0)
      offer(Vector(group(11)))
      assert(inbox.queue.isEmpty)
    }

    "wake well before the idle deadline and split schemas without another read" in {
      val calls = new LinkedBlockingQueue[java.lang.Long]()
      val (source, offer) = access(5000).batchSource(new CapturePushInbox("s"), 10, 3, 10, 20.millis,
        (pos, _, _) => { calls.add(pos); None }, batch)
      val result = source.take(2).runWith(Sink.seq)
      assert(calls.poll(2, TimeUnit.SECONDS) == 10L)
      assert(calls.poll(100, TimeUnit.MILLISECONDS) == null)
      offer(Vector(group(9), group(10), group(10)))
      assert(calls.poll(150, TimeUnit.MILLISECONDS) == null)
      offer(Vector(group(11), group(12), group(13, "b")))
      val batches = Await.result(result, 1.second)
      assert(batches.map(_.rows) == Seq(Vector("11", "12"), Vector("13")))
      assert(batches.map(_.batchSequence) == Seq(3L, 4L))
      assert(calls.isEmpty)
    }

    "reject nonpositive polling intervals before creating a source" in {
      intercept[IllegalArgumentException](access(0))
      intercept[IllegalArgumentException](access(-1))
    }

    "discard a late empty read after cancellation without starting another poll" in {
      val calls = new LinkedBlockingQueue[java.lang.Long]()
      val release = new CountDownLatch(1)
      val inbox = new CapturePushInbox("s")
      val (source, offer) = access(100).batchSource(inbox, 10, 3, 10, Duration.Zero,
        (pos, _, _) => {
          calls.add(pos)
          assert(release.await(5, TimeUnit.SECONDS))
          None
        }, batch)
      val (kill, done) = source.viaMat(KillSwitches.single)(Keep.right).toMat(Sink.ignore)(Keep.both).run()
      try {
        assert(calls.poll(2, TimeUnit.SECONDS) == 10L)
        offer(Vector(group(13)))
        kill.shutdown()
        Await.result(done, 2.seconds)
      } finally release.countDown()
      Await.result(Future(()), 2.seconds) // single-thread executor has finished the read
      assert(calls.poll(350, TimeUnit.MILLISECONDS) == null)
      assert(inbox.queue.isEmpty)
    }

    "catch up immediately on a full durable batch and delay after a partial batch without push" in {
      val calls = new LinkedBlockingQueue[(Long, Int, Long)]()
      val hits = Vector("initial", "backlog", "idle").map(r => r -> reads(r, "hit"))
      val (source, _) = access(800).batchSource(new CapturePushInbox("s"), 10, 3, 2, Duration.Zero,
        (pos, limit, seq) => {
          calls.add((pos, limit, seq))
          val rows = if (pos == 10) Vector(group(11), group(12)) else Vector(group(pos + 1))
          Some(batch(rows, seq))
        }, (_, _) => fail("unexpected push"))
      val result = source.take(3).runWith(Sink.seq)
      assert(calls.poll(2, TimeUnit.SECONDS) == ((10L, 2, 3L)))
      assert(calls.poll(400, TimeUnit.MILLISECONDS) == ((12L, 8, 4L)))
      assert(calls.poll(600, TimeUnit.MILLISECONDS) == null)
      assert(calls.poll(2, TimeUnit.SECONDS) == ((13L, 2, 5L)))
      assert(Await.result(result, 2.seconds).flatMap(_.rows) == Seq("11", "12", "13", "14"))
      hits.foreach { case (r, n) => assert(reads(r, "hit") == n + 1) }
    }

    "recover a gap after a valid prefix and resume at the durable cursor" in {
      val inbox = new CapturePushInbox("s")
      val (source, offer) = access(5000).batchSource(inbox, 10, 3, 10, Duration.Zero,
        (pos, _, seq) => {
          assert(pos == 11 && seq == 4)
          inbox.offer(Vector(group(14)))
          Some(batch(Vector(group(12), group(13)), seq))
        }, batch)
      offer(Vector(group(11), group(13)))
      val gap = reads("gap", "hit")
      val batches = Await.result(source.take(3).runWith(Sink.seq), 2.seconds)
      assert(reads("gap", "hit") == gap + 1)
      assert(batches.flatMap(_.rows) == Seq("11", "12", "13", "14"))
    }

    "back off consecutive empty idle polls and reset immediately on push" in {
      val calls = new LinkedBlockingQueue[java.lang.Long]()
      val inbox = new CapturePushInbox("s")
      val (source, offer) = access(60).batchSource(inbox, 10, 3, 10, Duration.Zero,
        (_, _, _) => { calls.add(java.lang.Long.valueOf(System.nanoTime())); None }, batch)
      val (kill, done) = source.viaMat(KillSwitches.single)(Keep.right).toMat(Sink.seq)(Keep.both).run()
      try {
        val t0 = calls.poll(2, TimeUnit.SECONDS)
        val t1 = calls.poll(2, TimeUnit.SECONDS) // ~60ms after t0
        val t2 = calls.poll(2, TimeUnit.SECONDS) // ~120ms after t1
        val t3 = calls.poll(2, TimeUnit.SECONDS) // ~240ms after t2
        assert(t0 != null && t1 != null && t2 != null && t3 != null)
        val d1 = (t1.longValue() - t0.longValue()) / 1000000L
        val d2 = (t2.longValue() - t1.longValue()) / 1000000L
        val d3 = (t3.longValue() - t2.longValue()) / 1000000L
        assert(d2 > d1 && d3 > d2, s"expected exponential backoff, got d1=$d1 d2=$d2 d3=$d3")
        // Push should wake immediately without waiting for the backed-off idle timer.
        val beforePush = System.nanoTime()
        offer(Vector(group(11)))
        // After push resets emptyStreak, the next idle poll should occur around interval (60ms), not 480ms.
        val tAfterPush = calls.poll(1, TimeUnit.SECONDS)
        assert(tAfterPush != null)
        val dAfterPush = (tAfterPush.longValue() - beforePush) / 1000000L
        assert(dAfterPush < 300L, s"expected backoff reset after push, got ${dAfterPush}ms")
      } finally kill.shutdown()
      val batches = Await.result(done, 2.seconds)
      assert(batches.flatMap(_.rows) == Seq("11"))
    }

    "evict per-subscription reader entries on stream stop and bound CdcMetrics per-subscription maps" in {
      val name = "reader_evict_" + java.util.UUID.randomUUID().toString.replace("-", "")
      val url  = s"jdbc:h2:mem:$name;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val realStore = new MySQLCaptureStore(
        () => java.sql.DriverManager.getConnection(url, "sa", ""),
        "cap-" + name,
        "uuid",
        100000L)
      realStore.initialize()
      val schema = realStore.rememberSchema(
        "t",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      realStore.register("sub-evict", "t", "g1", schema.id)
      realStore.bind("sub-evict", cn.xuyinyin.magic.cdc.sharedlog.store.CapturePoint("mysql-bin.000001", 100L, 0), "{}", stop = false)
      val acc = new SharedLogCaptureClient(config.copy(database = "db"), realStore, pollIntervalMillis = 100L).tableGraphAccess
      val cid = "a" * 64
      val (src, _) = acc.tableSourceWithPush("sub-evict", "bootstrap", "exec-1", 0L, 0L, 8, cid)
      val (kill, done) = src.viaMat(KillSwitches.single)(Keep.right).toMat(Sink.ignore)(Keep.both).run()
      org.scalatest.concurrent.Eventually.eventually {
        assert(acc.cachedReaderCount == 1)
      }
      kill.shutdown()
      Await.result(done, 2.seconds)
      org.scalatest.concurrent.Eventually.eventually {
        assert(acc.cachedReaderCount == 0)
      }

      CdcMetrics.recordRowsApplied("sub-metric-temp", 5, lagMs = 12L)
      CdcMetrics.removeSubscriptionMetrics("sub-metric-temp")
      assert(!CdcMetrics.renderPrometheus().contains("sub-metric-temp"))
    }
  }
}
