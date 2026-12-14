package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardOpenOption}

final class PekkoWalSegmentStoreSpec extends AnyFunSuite with Matchers {

  private def withTempDir(f: Path => Unit): Unit = {
    val dir = Files.createTempDirectory("pekko-wal-spec-")
    try f(dir)
    finally {
      val s = Files.walk(dir)
      try s.sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists)
      finally s.close()
    }
  }

  private def mkFrame(
      seq: Long,
      sub: String = "sub-1",
      kind: String = "GROUP",
      epoch: Long = 1L,
      prev: Long = -1L,
      payload: String = """{"id":1,"status":"PAID","note":"xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"}"""): SharedLogFrame =
    SharedLogFrame(
      seq = seq,
      epoch = epoch,
      kind = kind,
      table = "orders",
      subscriptionId = sub,
      schemaId = "schema-v1",
      prevSubscriptionSeq = prev,
      sourceKey = s"sk-$seq",
      digest = s"dg-$seq",
      payload = payload
    )

  test("rolls segments, indexes subscriptions via 4KB BloomFilter + .subidx, and rescues control frames on O(1) delete") {
    withTempDir { dir =>
      // Small segment cap (12 frames per segment) to exercise rolling across 4 segments
      val store = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 12)
      try {
        val frames = Vector.newBuilder[SharedLogFrame]
        frames += mkFrame(1L, sub = "", kind = "PROFILE", payload = """{"version":2}""")
        frames += mkFrame(2L, sub = "sub-A", kind = "SCHEMA", payload = """{"cols":["id","amt"]}""")
        (3L to 40L).foreach { seq =>
          val sub = if (seq % 7 == 0) "sub-rare" else "sub-hot"
          frames += mkFrame(seq, sub = sub, kind = "GROUP", payload = s"""{"seq":$seq,"pad":"${"a" * 700}"}""")
        }
        store.appendBatch(frames.result())

        store.segmentCount should be >= 3
        store.lastSeq shouldBe 40L

        // Query rare subscription across multiple segments (skipping unrelated segments via BloomFilter)
        val rare = store.fetchSubscriptionFrames("sub-rare", afterSeq = 0L, limit = 100)
        rare.map(_.seq) shouldBe Vector(7L, 14L, 21L, 28L, 35L)

        // O(1) reclaim segments strictly below globalSafeFloor = 30 -> rescues PROFILE(1) & SCHEMA(2) into pinned_control.wal!
        val reclaimed = store.reclaimSealedSegments(globalSafeFloor = 30L)
        reclaimed should be >= 24L
        store.pinnedCount shouldBe 2

        // Control frames remain queryable even after their historical segment was deleted!
        store.lookupFrame(1L).map(_.kind) shouldBe Some("PROFILE")
        store.lookupFrame(2L).map(_.kind) shouldBe Some("SCHEMA")
        // Reclaimed GROUP frame seq=3 is gone
        store.lookupFrame(3L) shouldBe None
        // Active tail frame seq=40 is intact
        store.lookupFrame(40L).map(_.subscriptionId) shouldBe Some("sub-hot")
      } finally store.close()
    }
  }

  test("crash recovery truncates torn partial tail bytes cleanly and preserves all CRC32C-verified frames") {
    withTempDir { dir =>
      val store = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 100)
      store.appendBatch((1L to 10L).toVector.map(i => mkFrame(i)))
      store.close()

      // Simulate sudden power loss leaving 27 garbage bytes appended to the active segment tail
      val walFile = PekkoWalSegmentStore.segmentWalPath(dir, 1L)
      val ch      = FileChannel.open(walFile, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
      try ch.write(java.nio.ByteBuffer.wrap(Array.fill[Byte](27)(0x42.toByte)))
      finally ch.close()

      val recovered = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 100)
      try {
        recovered.lastSeq shouldBe 10L
        recovered.lookupFrame(10L).map(_.seq) shouldBe Some(10L)
        // Can cleanly append seq=11 right after recovery
        recovered.appendBatch(Vector(mkFrame(11L)))
        recovered.lastSeq shouldBe 11L
      } finally recovered.close()
    }
  }

  test("truncateFrom cleanly chops split-brain uncommitted tails across segment boundaries") {
    withTempDir { dir =>
      val store = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 10)
      try {
        store.appendBatch((1L to 25L).toVector.map(i => mkFrame(i, epoch = 1L)))
        store.segmentCount shouldBe 3
        store.lastSeq shouldBe 25L

        // Truncate from seq=15 (drops segment 3 completely and truncates segment 2 at seq=15)
        val removed = store.truncateFrom(15L)
        removed shouldBe 11L
        store.lastSeq shouldBe 14L
        store.lookupFrame(14L) shouldBe defined
        store.lookupFrame(15L) shouldBe None

        // New leader at epoch=2 overwrites seq=15..17 seamlessly
        store.appendBatch((15L to 17L).toVector.map(i => mkFrame(i, epoch = 2L)))
        store.lastSeq shouldBe 17L
        store.epochAt(14L) shouldBe Some(1L)
        store.epochAt(15L) shouldBe Some(2L)
        store.epochAt(17L) shouldBe Some(2L)
      } finally store.close()
    }
  }
}
