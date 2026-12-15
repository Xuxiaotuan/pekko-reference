package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.sharedlog.wal.PekkoWalReplicationActor._
import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path}
import scala.concurrent.duration._

final class PekkoWalQuorumAndCatchUpSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit(
    "pekko-wal-quorum-spec",
    ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
  )

  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  private def tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

  private def deleteTree(dir: Path): Unit = {
    val s = Files.walk(dir)
    try s.sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists)
    finally s.close()
  }

  private def mkFrame(seq: Long, epoch: Long, sub: String = "sub-orders"): SharedLogFrame =
    SharedLogFrame(
      seq = seq,
      epoch = epoch,
      kind = "GROUP",
      table = "orders",
      subscriptionId = sub,
      schemaId = "v1",
      prevSubscriptionSeq = if (seq > 1L) seq - 1L else -1L,
      sourceKey = s"sk-$epoch-$seq",
      digest = s"dg-$epoch-$seq",
      payload = s"""{"id":$seq,"amount":${seq * 10},"epoch":$epoch}"""
    )

  test("3-replica 2/3 Quorum commits with 1 follower down, truncates split-brain dirty tail, and catches up via StreamRefs") {
    val d0 = tempDir("wal-r0-")
    val d1 = tempDir("wal-r1-")
    val d2 = tempDir("wal-r2-")
    val s0 = new PekkoWalSegmentStore(d0, maxFramesPerSegment = 64)
    val s1 = new PekkoWalSegmentStore(d1, maxFramesPerSegment = 64)
    val s2 = new PekkoWalSegmentStore(d2, maxFramesPerSegment = 64)

    try {
      val r0 = testKit.spawn(PekkoWalReplicationActor("capture-0", s0, quorumSize = 2, initialEpoch = 1L))
      val r1 = testKit.spawn(PekkoWalReplicationActor("capture-1", s1, quorumSize = 2, initialEpoch = 1L))
      val r2 = testKit.spawn(PekkoWalReplicationActor("capture-2", s2, quorumSize = 2, initialEpoch = 1L))

      // 1. Capture-0 is Leader at epoch=1 with followers r1 and r2; commit seq 1..4 on all 3 replicas
      r0 ! BecomeLeader(epoch = 1L, followers = Vector(r1, r2))
      val commitProbe = testKit.createTestProbe[QuorumCommitResult]()
      r0 ! LeaderAppend((1L to 4L).toVector.map(mkFrame(_, epoch = 1L)), commitProbe.ref)
      val c1 = commitProbe.receiveMessage(5.seconds)
      c1.committed shouldBe true
      c1.commitSeq shouldBe 4L

      // Wait briefly for r2 to also observe seq=4
      val statusProbe = testKit.createTestProbe[ReplicaStatus]()
      eventuallyStatus(r1, statusProbe, expectedSeq = 4L)
      eventuallyStatus(r2, statusProbe, expectedSeq = 4L)

      // 2. Simulate split-brain: r0 writes uncommitted (epoch=1, seq=5) locally while isolated (never reaches r1/r2)
      s0.appendBatch(Vector(mkFrame(5L, epoch = 1L)))
      s0.lastSeq shouldBe 5L
      s0.epochAt(5L) shouldBe Some(1L)

      // 3. r1 wins election at epoch=2; r2 is stopped (1 of 3 down), r0 rejoins as follower!
      testKit.stop(r2)
      r1 ! BecomeLeader(epoch = 2L, followers = Vector(r0))
      r1 ! LeaderAppend((5L to 7L).toVector.map(mkFrame(_, epoch = 2L)), commitProbe.ref)
      val c2 = commitProbe.receiveMessage(5.seconds)
      c2.committed shouldBe true
      c2.epoch shouldBe 2L
      c2.commitSeq shouldBe 7L

      // Verify r0 automatically truncated its dirty (epoch=1, seq=5) tail and matched (epoch=2, seq=5..7)
      s0.lastSeq shouldBe 7L
      s0.epochAt(5L) shouldBe Some(2L)
      s0.epochAt(7L) shouldBe Some(2L)
      s0.lookupFrame(5L).map(_.payload) shouldBe s1.lookupFrame(5L).map(_.payload)

      // 4. Restart lagging replica r2 (still stuck at seq=4) and catch up via Pekko StreamRefs!
      val r2Restarted = testKit.spawn(PekkoWalReplicationActor("capture-2", s2, quorumSize = 2, initialEpoch = 1L))
      val offerProbe  = testKit.createTestProbe[CatchUpStreamOffer]()
      r1 ! RequestCatchUpStream("capture-2", afterSeq = s2.lastSeq, offerProbe.ref)
      val offer = offerProbe.receiveMessage(5.seconds)
      offer.epoch shouldBe 2L
      offer.fromSeq shouldBe 5L

      r2Restarted ! ApplyCatchUpStream(offer, statusProbe.ref)
      val syncedStatus = statusProbe.receiveMessage(5.seconds)
      syncedStatus.lastSeq shouldBe 7L
      syncedStatus.epoch shouldBe 2L
      s2.epochAt(5L) shouldBe Some(2L)
      s2.lookupFrame(7L).map(_.payload) shouldBe s1.lookupFrame(7L).map(_.payload)

      // 5. Verify MonotonicRevisionFence on Leader rejects stale zombie consumer ACKs
      val floorProbe = testKit.createTestProbe[cn.xuyinyin.magic.cdc.spi.ConsumerFloorAck]()
      r1 ! AdvanceConsumerFloor("c-1", "sub-orders", floorSeq = 6L, journalRevision = 10L, floorProbe.ref)
      floorProbe.receiveMessage().accepted shouldBe true
      r1 ! AdvanceConsumerFloor("c-1", "sub-orders", floorSeq = 7L, journalRevision = 9L, floorProbe.ref)
      floorProbe.receiveMessage().accepted shouldBe false
    } finally {
      s0.close()
      s1.close()
      s2.close()
      deleteTree(d0)
      deleteTree(d1)
      deleteTree(d2)
    }
  }

  test("sequential WAL append throughput benchmark (20,000 frames in 128-frame batches)") {
    val dir   = tempDir("wal-bench-")
    val store = new PekkoWalSegmentStore(dir, maxSegmentBytes = 64L * 1024L * 1024L, maxFramesPerSegment = 100000, syncOnAppend = false)
    try {
      val totalFrames = 20000
      val batchSize   = 128
      val batches = (1 to totalFrames).grouped(batchSize).map { range =>
        range.toVector.map(i => mkFrame(i.toLong, epoch = 1L, sub = s"sub-${i % 16}"))
      }.toVector

      val t0 = System.nanoTime()
      batches.foreach(store.appendBatch)
      val elapsedMs = math.max(1.0, (System.nanoTime() - t0) / 1e6)
      val rate      = totalFrames * 1000.0 / elapsedMs

      info(f"PekkoWalSegmentStore 20,000 frames sequential append: elapsed=${elapsedMs}%.2f ms, throughput=${rate}%.0f frames/s")
      store.lastSeq shouldBe totalFrames.toLong
      rate should be > 10000.0
    } finally {
      store.close()
      deleteTree(dir)
    }
  }

  test("3-replica 2/3 Quorum replication throughput benchmark (20,000 frames in 128-frame batches)") {
    val d0 = tempDir("wal-qb0-")
    val d1 = tempDir("wal-qb1-")
    val d2 = tempDir("wal-qb2-")
    val s0 = new PekkoWalSegmentStore(d0, maxFramesPerSegment = 100000, syncOnAppend = false)
    val s1 = new PekkoWalSegmentStore(d1, maxFramesPerSegment = 100000, syncOnAppend = false)
    val s2 = new PekkoWalSegmentStore(d2, maxFramesPerSegment = 100000, syncOnAppend = false)
    try {
      val r0 = testKit.spawn(PekkoWalReplicationActor("bench-0", s0, quorumSize = 2, initialEpoch = 1L))
      val r1 = testKit.spawn(PekkoWalReplicationActor("bench-1", s1, quorumSize = 2, initialEpoch = 1L))
      val r2 = testKit.spawn(PekkoWalReplicationActor("bench-2", s2, quorumSize = 2, initialEpoch = 1L))
      r0 ! BecomeLeader(epoch = 1L, followers = Vector(r1, r2))

      val totalFrames = 20000
      val batchSize   = 128
      val batches = (1 to totalFrames).grouped(batchSize).map { range =>
        range.toVector.map(i => mkFrame(i.toLong, epoch = 1L, sub = s"sub-${i % 16}"))
      }.toVector

      val probe = testKit.createTestProbe[QuorumCommitResult]()
      val t0    = System.nanoTime()
      batches.foreach { batch =>
        r0 ! LeaderAppend(batch, probe.ref)
        val ack = probe.receiveMessage(5.seconds)
        ack.committed shouldBe true
      }
      val elapsedMs = math.max(1.0, (System.nanoTime() - t0) / 1e6)
      val rate      = totalFrames * 1000.0 / elapsedMs
      info(f"PekkoWal 3-replica 2/3 Quorum 20,000 frames: elapsed=${elapsedMs}%.2f ms, throughput=${rate}%.0f frames/s")
      s0.lastSeq shouldBe totalFrames.toLong
      rate should be > 5000.0
    } finally {
      s0.close()
      s1.close()
      s2.close()
      deleteTree(d0)
      deleteTree(d1)
      deleteTree(d2)
    }
  }

  test("strict WAL coordinator rejects writes when replicas < configuredQuorum instead of silently downgrading to 1") {
    val dStrict = tempDir("wal-strict-")
    val dDegrad = tempDir("wal-degrad-")
    val sStrict = new PekkoWalSegmentStore(dStrict, maxFramesPerSegment = 64, syncOnAppend = true)
    val sDegrad = new PekkoWalSegmentStore(dDegrad, maxFramesPerSegment = 64, syncOnAppend = true)
    val walStrict = new PekkoWalPrimaryLog(sStrict)
    val walDegrad = new PekkoWalPrimaryLog(sDegrad)
    try {
      // Default allowQuorumDowngrade = false: 0 peers with configuredQuorum = 2 MUST fail fast & write 0 uncommitted frames
      val coordStrict = testKit.spawn(
        PekkoWalClusterCoordinator("cap-strict-only", "leader-strict", walStrict, configuredQuorum = 2))
      coordStrict ! PekkoWalClusterCoordinator.PromoteToLeader(epoch = 1L)
      Thread.sleep(150L)

      val err = intercept[IllegalStateException] {
        walStrict.appendBatchWithStats(Vector(mkFrame(1L, epoch = 1L), mkFrame(2L, epoch = 1L)))
      }
      err.getMessage should include("insufficient WAL replicas for strict quorum")
      sStrict.lastSeq shouldBe 0L
      sStrict.persistedCommitSeq shouldBe 0L

      // Explicit allowQuorumDowngrade = true: degrades cleanly to quorum = 1 when solo
      val coordDegrad = testKit.spawn(
        PekkoWalClusterCoordinator(
          "cap-degrad-only",
          "leader-degrad",
          walDegrad,
          configuredQuorum = 2,
          allowQuorumDowngrade = true))
      coordDegrad ! PekkoWalClusterCoordinator.PromoteToLeader(epoch = 1L)
      Thread.sleep(150L)

      walDegrad.appendBatchWithStats(Vector(mkFrame(1L, epoch = 1L), mkFrame(2L, epoch = 1L)))
      sDegrad.lastSeq shouldBe 2L
      sDegrad.persistedCommitSeq shouldBe 2L
    } finally {
      walStrict.close()
      walDegrad.close()
      deleteTree(dStrict)
      deleteTree(dDegrad)
    }
  }

  test("WAL restart restores persisted commitSeq strictly separate from uncommitted local tail lastSeq") {
    val d0 = tempDir("wal-cmeta-l-")
    val d1 = tempDir("wal-cmeta-f-")
    val s0 = new PekkoWalSegmentStore(d0, maxFramesPerSegment = 64, syncOnAppend = true)
    val s1 = new PekkoWalSegmentStore(d1, maxFramesPerSegment = 64, syncOnAppend = true)
    try {
      val r0 = testKit.spawn(PekkoWalReplicationActor("cmeta-0", s0, quorumSize = 2, initialEpoch = 1L))
      val r1 = testKit.spawn(PekkoWalReplicationActor("cmeta-1", s1, quorumSize = 2, initialEpoch = 1L))
      r0 ! BecomeLeader(epoch = 1L, followers = Vector(r1))

      val commitProbe = testKit.createTestProbe[QuorumCommitResult]()
      r0 ! LeaderAppend((1L to 2L).toVector.map(mkFrame(_, epoch = 1L)), commitProbe.ref)
      val c1 = commitProbe.receiveMessage(5.seconds)
      c1.committed shouldBe true
      c1.commitSeq shouldBe 2L
      s0.persistedCommitSeq shouldBe 2L

      // Simulate Leader crash right after appending uncommitted frames 3..5 locally (never quorum-confirmed!)
      s0.appendBatch((3L to 5L).toVector.map(mkFrame(_, epoch = 1L)))
      s0.lastSeq shouldBe 5L
      s0.persistedCommitSeq shouldBe 2L

      testKit.stop(r0)
      s0.close()

      // Reopen store from disk and spawn a fresh PekkoWalReplicationActor:
      // commitSeq MUST stay at persisted 2L (NOT store.lastSeq = 5L!)
      val reopened = new PekkoWalSegmentStore(d0, maxFramesPerSegment = 64, syncOnAppend = true)
      try {
        reopened.lastSeq shouldBe 5L
        reopened.persistedCommitSeq shouldBe 2L

        val r0Restarted = testKit.spawn(PekkoWalReplicationActor("cmeta-0-restarted", reopened, quorumSize = 2))
        val statusProbe = testKit.createTestProbe[ReplicaStatus]()
        r0Restarted ! GetReplicaStatus(statusProbe.ref)
        val status = statusProbe.receiveMessage(5.seconds)
        status.lastSeq shouldBe 5L
        status.commitSeq shouldBe 2L

        // P0-A hard invariant: readableSeq <= committedSeq <= lastSeq across both PrimaryLog and CaptureRingResponder!
        val reopenedWal = new PekkoWalPrimaryLog(reopened)
        reopenedWal.latestKnownSeq("sub-orders") shouldBe 2L
        reopenedWal.fetchSubscriptionGroups("sub-orders", afterSeq = 0L, limit = 10).map(_.sequence) shouldBe Vector(1L, 2L)
        reopenedWal.fetchSubscriptionGroupsChecked("sub-orders", afterSeq = 2L, limit = 10) shouldBe
          WalReadResult.CaughtUp(2L)

        val coldRing  = new cn.xuyinyin.magic.cdc.sharedlog.ring.CaptureRingBuffer()
        val responder = testKit.spawn(
          cn.xuyinyin.magic.cdc.sharedlog.ring.CaptureRingResponder(
            "cap-cmeta-read",
            coldRing,
            Some(reopenedWal),
            startRegistered = false))
        val gapProbe = testKit.createTestProbe[cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol.GapReply]()
        responder ! cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol.FetchGap("sub-orders", 2L, 10, gapProbe.ref)
        val reply = gapProbe.receiveMessage(5.seconds).asInstanceOf[cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol.GapHit]
        reply.empty shouldBe true
        reply.compressedGroups shouldBe empty

        // Once quorum confirms seq 5, frames [3, 4, 5] immediately become contiguously readable
        reopened.persistCommitSeq(5L)
        reopenedWal.fetchSubscriptionGroupsChecked("sub-orders", afterSeq = 2L, limit = 10) match {
          case WalReadResult.Contiguous(gs) => gs.map(_.sequence) shouldBe Vector(3L, 4L, 5L)
          case other                        => fail(s"Expected contiguous [3, 4, 5] after commitSeq=5, got $other")
        }
      } finally reopened.close()
    } finally {
      s1.close()
      deleteTree(d0)
      deleteTree(d1)
    }
  }

  test("3-replica quorum=3 never lets follower commitSeq exceed leader commitSeq when 3rd replica is unresponsive") {
    val d0 = tempDir("wal-q3-l-")
    val d1 = tempDir("wal-q3-f1-")
    val s0 = new PekkoWalSegmentStore(d0, maxFramesPerSegment = 64, syncOnAppend = true)
    val s1 = new PekkoWalSegmentStore(d1, maxFramesPerSegment = 64, syncOnAppend = true)
    try {
      val r0     = testKit.spawn(PekkoWalReplicationActor("q3-leader", s0, quorumSize = 3, initialEpoch = 1L))
      val r1     = testKit.spawn(PekkoWalReplicationActor("q3-follower-1", s1, quorumSize = 3, initialEpoch = 1L))
      val r2Dead = testKit.createTestProbe[Command]()

      r0 ! BecomeLeader(epoch = 1L, followers = Vector(r1, r2Dead.ref), effectiveQuorumSize = 3)

      val commitProbe = testKit.createTestProbe[QuorumCommitResult]()
      r0 ! LeaderAppend((1L to 2L).toVector.map(mkFrame(_, epoch = 1L)), commitProbe.ref)

      // Unresponsive 3rd replica received the batch with leaderCommitSeq = 0, but intentionally does not ACK yet
      val replToR2 = r2Dead.receiveMessage(5.seconds).asInstanceOf[ReplicateBatch]
      replToR2.wire.lastSeq shouldBe 2L
      replToR2.wire.leaderCommitSeq shouldBe 0L

      // Wait until responsive follower r1 has replicated seq 1..2 locally
      val statusProbe = testKit.createTestProbe[ReplicaStatus]()
      eventuallyStatus(r1, statusProbe, expectedSeq = 2L)

      // Quorum (3) is NOT met: BOTH leader and follower MUST keep commitSeq == 0 even though lastSeq == 2!
      commitProbe.expectNoMessage(200.millis)

      r0 ! GetReplicaStatus(statusProbe.ref)
      val leaderStatus = statusProbe.receiveMessage(5.seconds)
      leaderStatus.lastSeq shouldBe 2L
      leaderStatus.commitSeq shouldBe 0L
      s0.persistedCommitSeq shouldBe 0L

      r1 ! GetReplicaStatus(statusProbe.ref)
      val followerStatus = statusProbe.receiveMessage(5.seconds)
      followerStatus.lastSeq shouldBe 2L
      followerStatus.commitSeq shouldBe 0L
      s1.persistedCommitSeq shouldBe 0L

      // Even if follower r1 is queried via PekkoWalPrimaryLog, uncommitted replicated frames MUST NOT be readable!
      val followerWal = new PekkoWalPrimaryLog(s1)
      followerWal.fetchSubscriptionGroupsChecked("sub-orders", afterSeq = 0L, limit = 10) shouldBe
        WalReadResult.CaughtUp(0L)

      // Once the 3rd replica finally ACKs, quorum completes and CommitAdvance propagates commitSeq=2 to r1
      replToR2.replyTo ! cn.xuyinyin.magic.cdc.cluster.WalWireProtocol.WalWireAck(
        replicaId = "q3-follower-2",
        epoch = 1L,
        matchedSeq = 2L,
        success = true
      )
      val committed = commitProbe.receiveMessage(5.seconds)
      committed.committed shouldBe true
      committed.commitSeq shouldBe 2L
      s0.persistedCommitSeq shouldBe 2L

      var r1Committed = 0L
      var tries       = 0
      while (r1Committed < 2L && tries < 40) {
        r1 ! GetReplicaStatus(statusProbe.ref)
        r1Committed = statusProbe.receiveMessage(2.seconds).commitSeq
        if (r1Committed < 2L) Thread.sleep(25L)
        tries += 1
      }
      r1Committed shouldBe 2L
      s1.persistedCommitSeq shouldBe 2L
    } finally {
      s0.close()
      s1.close()
      deleteTree(d0)
      deleteTree(d1)
    }
  }

  test("partitioned former leader with uncommitted dirty tail NEVER commits old-epoch frame on new leader's CommitAdvance") {
    val dA = tempDir("wal-split-a-")
    val dB = tempDir("wal-split-b-")
    val dC = tempDir("wal-split-c-")
    val sA = new PekkoWalSegmentStore(dA, maxFramesPerSegment = 64, syncOnAppend = true)
    val sB = new PekkoWalSegmentStore(dB, maxFramesPerSegment = 64, syncOnAppend = true)
    val sC = new PekkoWalSegmentStore(dC, maxFramesPerSegment = 64, syncOnAppend = true)
    try {
      val rA = testKit.spawn(PekkoWalReplicationActor("replica-a", sA, quorumSize = 2, initialEpoch = 1L))
      val rB = testKit.spawn(PekkoWalReplicationActor("replica-b", sB, quorumSize = 2, initialEpoch = 1L))
      val rC = testKit.spawn(PekkoWalReplicationActor("replica-c", sC, quorumSize = 2, initialEpoch = 1L))

      val commitProbe = testKit.createTestProbe[QuorumCommitResult]()
      val statusProbe = testKit.createTestProbe[ReplicaStatus]()

      // 1. Old Leader C commits seq 1..2 at epoch=1 across A, B, C
      rC ! BecomeLeader(epoch = 1L, followers = Vector(rA, rB))
      rC ! LeaderAppend((1L to 2L).toVector.map(mkFrame(_, epoch = 1L)), commitProbe.ref)
      val c1 = commitProbe.receiveMessage(5.seconds)
      c1.committed shouldBe true
      c1.commitSeq shouldBe 2L
      eventuallyStatus(rA, statusProbe, expectedSeq = 2L)
      eventuallyStatus(rB, statusProbe, expectedSeq = 2L)

      // 2. Old Leader C is isolated and appends uncommitted dirty frame (seq=3, epoch=1) locally
      sC.appendBatch(Vector(mkFrame(3L, epoch = 1L)))
      sC.lastSeq shouldBe 3L
      sC.persistedCommitSeq shouldBe 2L
      sC.epochAt(3L) shouldBe Some(1L)

      // 3. New Leader A takes over at epoch=2 with Follower B and commits authoritative seq 3..4 (epoch=2)
      rA ! BecomeLeader(epoch = 2L, followers = Vector(rB))
      rA ! LeaderAppend((3L to 4L).toVector.map(mkFrame(_, epoch = 2L)), commitProbe.ref)
      val c2 = commitProbe.receiveMessage(5.seconds)
      c2.committed shouldBe true
      c2.commitSeq shouldBe 4L
      eventuallyStatus(rB, statusProbe, expectedSeq = 4L)

      // 4. New Leader A reconnects to lagging C and replicates seq=5 (prevSeq=4 > C's localLast=3):
      //    C rejects ReplicateBatch, B ACKs seq=5, A commits 5 and broadcasts CommitAdvance(epoch=2, commitSeq=5) to C!
      rA ! BecomeLeader(epoch = 2L, followers = Vector(rB, rC))
      rA ! LeaderAppend(Vector(mkFrame(5L, epoch = 2L)), commitProbe.ref)
      val c3 = commitProbe.receiveMessage(5.seconds)
      c3.committed shouldBe true
      c3.commitSeq shouldBe 5L
      eventuallyStatus(rB, statusProbe, expectedSeq = 5L)

      // Give C time to receive both ReplicateBatch(prevSeq=4) rejection AND CommitAdvance(epoch=2, 5)
      Thread.sleep(200L)

      // C MUST NOT commit its unverified dirty epoch=1 frame at seq=3!
      rC ! GetReplicaStatus(statusProbe.ref)
      val stC = statusProbe.receiveMessage(5.seconds)
      stC.epoch shouldBe 2L
      stC.lastSeq shouldBe 3L
      stC.commitSeq shouldBe 2L
      sC.persistedCommitSeq shouldBe 2L
      sC.epochAt(3L) shouldBe Some(1L)

      val walC = new PekkoWalPrimaryLog(sC)
      walC.fetchSubscriptionGroupsChecked("sub-orders", afterSeq = 2L, limit = 10) shouldBe
        WalReadResult.CaughtUp(2L)

      // 5. Once C catches up cleanly from committed prefix seq=2 via StreamRefs, dirty seq=3 is replaced by epoch=2
      val offerProbe = testKit.createTestProbe[CatchUpStreamOffer]()
      rA ! RequestCatchUpStream("replica-c", afterSeq = 2L, offerProbe.ref)
      val offer = offerProbe.receiveMessage(5.seconds)
      offer.epoch shouldBe 2L
      offer.leaderCommitSeq shouldBe 5L
      offer.prevEpoch shouldBe 1L

      rC ! ApplyCatchUpStream(offer, statusProbe.ref)
      val syncedC = statusProbe.receiveMessage(5.seconds)
      syncedC.lastSeq shouldBe 5L
      syncedC.commitSeq shouldBe 5L
      sC.persistedCommitSeq shouldBe 5L
      sC.epochAt(3L) shouldBe Some(2L)
      sC.lookupFrame(3L).map(_.payload) shouldBe sA.lookupFrame(3L).map(_.payload)
    } finally {
      sA.close()
      sB.close()
      sC.close()
      deleteTree(dA)
      deleteTree(dB)
      deleteTree(dC)
    }
  }

  private def eventuallyStatus(
      ref: org.apache.pekko.actor.typed.ActorRef[Command],
      probe: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[ReplicaStatus],
      expectedSeq: Long): Unit = {
    var ok = false
    var i  = 0
    while (!ok && i < 40) {
      ref ! GetReplicaStatus(probe.ref)
      val st = probe.receiveMessage(2.seconds)
      if (st.lastSeq >= expectedSeq) ok = true
      else {
        Thread.sleep(25L)
        i += 1
      }
    }
    ok shouldBe true
  }
}
