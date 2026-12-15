package cn.xuyinyin.magic.cdc.sharedlog.ring

import cn.xuyinyin.magic.cdc.model.{CdcCaptureCursor, CdcCapturedBatch, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.client.{CaptureBatchStage, CapturePushInbox}

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._

final class CaptureRingBufferSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private implicit val system: ActorSystem = ActorSystem("capture-ring-buffer-spec")
  import system.dispatcher

  override protected def afterAll(): Unit = {
    system.terminate()
    ()
  }

  private def mkGroup(sub: String, seq: Long, prev: Long, schema: String = "v1", payload: String = "{}"): PushedCaptureGroup =
    PushedCaptureGroup(sub, "orders", schema, seq, prev, payload)

  test("CaptureRingBuffer serves provably contiguous gaps, splits on schemaId changes, and rejects broken links") {
    val ring = new CaptureRingBuffer(maxBytes = 1024 * 1024)
    ring.recordBatch(
      Vector(
        mkGroup("s1", seq = 10L, prev = 5L, schema = "v1"),
        mkGroup("s1", seq = 12L, prev = 10L, schema = "v1"),
        mkGroup("s1", seq = 15L, prev = 12L, schema = "v2"),
        mkGroup("s2", seq = 11L, prev = 4L, schema = "v1")
      )
    )

    // Provable contiguous hit stopping cleanly before schema v2
    ring.fetchGap("s1", afterSeq = 5L, limit = 10) match {
      case RingLookupResult.Hit(gs) =>
        gs.map(_.sequence) shouldBe Vector(10L, 12L)
      case other =>
        fail(s"expected Hit, got $other")
    }

    // Next pull picks up schema v2 seamlessly
    ring.fetchGap("s1", afterSeq = 12L, limit = 10) match {
      case RingLookupResult.Hit(gs) =>
        gs.map(_.sequence) shouldBe Vector(15L)
      case other =>
        fail(s"expected Hit, got $other")
    }

    // Querying from seq=15 (already caught up, above evictedFloor=0) returns empty Hit
    ring.fetchGap("s1", afterSeq = 15L, limit = 10) shouldBe RingLookupResult.Hit(Vector.empty)

    // Querying from seq=3 where first buffered frame has prev=5 != 3 MUST return Miss!
    ring.fetchGap("s1", afterSeq = 3L, limit = 10) shouldBe a[RingLookupResult.Miss]
  }

  test("CaptureRingBuffer enforces maxBytes budget and advances evictedFloorSeq monotonically") {
    val bigPayload = "x" * 600
    val ring       = new CaptureRingBuffer(maxBytes = 1600L)
    ring.recordBatch(
      Vector(
        mkGroup("s1", seq = 10L, prev = 5L, payload = bigPayload),
        mkGroup("s1", seq = 20L, prev = 10L, payload = bigPayload),
        mkGroup("s1", seq = 30L, prev = 20L, payload = bigPayload)
      )
    )

    ring.currentBytes should be <= 1600L
    ring.evictedFloorSeq should be >= 10L
    ring.fetchGap("s1", afterSeq = 5L, limit = 10) shouldBe a[RingLookupResult.Miss]
    ring.fetchGap("s1", afterSeq = 20L, limit = 10) match {
      case RingLookupResult.Hit(gs) => gs.map(_.sequence) shouldBe Vector(30L)
      case other                    => fail(s"expected Hit for seq=30, got $other")
    }
  }

  test("CaptureBatchStage recovers a pushed gap from CaptureRingBuffer with zero durable SQL reads") {
    val ring = new CaptureRingBuffer(maxBytes = 1024 * 1024)
    val g105 = mkGroup("s1", seq = 105L, prev = 100L, payload = """{"id":105}""")
    val g108 = mkGroup("s1", seq = 108L, prev = 105L, payload = """{"id":108}""")
    ring.recordBatch(Vector(g105, g108))

    val durableReads = new AtomicInteger(0)
    val inbox        = new CapturePushInbox("s1")
    // Simulate g105 dropped in transit; only g108 arrives in push inbox (gap: prev=105 != current=100)
    inbox.offer(Vector(g108))

    val stage = new CaptureBatchStage(
      inbox = inbox,
      after = 100L,
      sequence = 1L,
      batchSize = 16,
      interval = 100.millis,
      linger = Duration.Zero,
      readDurable = { (_, _, _) =>
        durableReads.incrementAndGet()
        None
      },
      fromPush = { (groups, seq) =>
        CdcCapturedBatch(
          sourceNodeId = "bootstrap",
          partitionId = "s1",
          batchSequence = seq,
          batchId = s"b-$seq",
          cursor = CdcCaptureCursor("capture", s"""{"sequence":${groups.last.sequence}}""", "{}"),
          rows = groups.map(_.payload)
        )
      },
      fetchRingGap = Some((afterSeq, limit) =>
        ring.fetchGap("s1", afterSeq, limit) match {
          case RingLookupResult.Hit(gs) => Some(gs)
          case RingLookupResult.Miss(_) => None
        }
      )
    )

    val batch = Await.result(Source.fromGraph(stage).take(1).runWith(Sink.head), 5.seconds)
    batch.rows shouldBe Vector("""{"id":105}""", """{"id":108}""")
    durableReads.get() shouldBe 0
  }

  test("CaptureRingResponder only registers in Receptionist when Active Leader and serves fetchGapAsync") {
    import org.apache.pekko.actor.typed.scaladsl.adapter._
    val typedSys = system.toTyped
    val capId    = "cap-leader-only"
    val ring     = new CaptureRingBuffer(maxBytes = 1024 * 1024)
    val g1       = mkGroup("s-lead", seq = 10L, prev = 5L, payload = """{"id":10}""")
    ring.recordBatch(Vector(g1))

    val responder = typedSys.systemActorOf(
      CaptureRingResponder(capId, ring, walFallbackOpt = None, startRegistered = false),
      "ring-responder-leader-only")
    val client = new CaptureRingClient(capId, typedSys)

    // Before SetLeaderActive(true), standby responder is NOT registered in Receptionist
    Thread.sleep(150L)
    Await.result(client.fetchGapAsync("s-lead", 5L, 10)(typedSys.executionContext), 3.seconds) shouldBe None

    // Promote to active leader -> client discovers responder and fetches gap asynchronously
    responder ! cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol.SetLeaderActive(true)
    var fetched = Option.empty[Vector[PushedCaptureGroup]]
    val deadline = System.currentTimeMillis() + 3000L
    while (fetched.isEmpty && System.currentTimeMillis() < deadline) {
      fetched = Await.result(client.fetchGapAsync("s-lead", 5L, 10)(typedSys.executionContext), 3.seconds)
      if (fetched.isEmpty) Thread.sleep(50L)
    }
    fetched.map(_.map(_.sequence)) shouldBe Some(Vector(10L))

    // Demote -> deregisters from Receptionist
    responder ! cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol.SetLeaderActive(false)
    var stillVisible = true
    val demoteDeadline = System.currentTimeMillis() + 3000L
    while (stillVisible && System.currentTimeMillis() < demoteDeadline) {
      stillVisible = Await.result(client.fetchGapAsync("s-lead", 5L, 10)(typedSys.executionContext), 3.seconds).isDefined
      if (stillVisible) Thread.sleep(50L)
    }
    stillVisible shouldBe false
  }
}
