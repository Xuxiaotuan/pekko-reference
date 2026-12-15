package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Unified read outcome contract shared across WAL readback and hybrid MySQL fallback paths. */
sealed trait WalReadResult

object WalReadResult {
  final case class Contiguous(groups: Vector[PushedCaptureGroup]) extends WalReadResult
  final case class CaughtUp(watermark: Long) extends WalReadResult
  final case class GapDetected(expectedPrevSeq: Long, actualPrevSeq: Long, firstSeq: Long) extends WalReadResult
}

/**
 * Primary sequential WAL coordinator attached to `MySQLCaptureStore` when
 * `pekko.cdc.shared-log.backend = "pekko-wal"` is enabled (RFC-001 Track C2).
 *
 * Keeps sequence numbers strictly monotonic across rare MySQL control frames (`B`/`F`/`K`/`SCHEMA`)
 * and high-frequency WAL `GROUP`/`ACK` frames, while exposing lock-free telemetry and subscription
 * gap reads for `CaptureRingResponder`.
 */
final class PekkoWalPrimaryLog(val store: PekkoWalSegmentStore) extends AutoCloseable {

  private val nextSeqGen                = new AtomicLong(math.max(1L, store.lastSeq + 1L))
  private val totalFrames               = new AtomicLong(0L)
  private val totalBatches              = new AtomicLong(0L)
  private val totalNanos                = new AtomicLong(0L)
  private val reclaimedFrames           = new AtomicLong(0L)
  private val externalFallbackHighWater = new ConcurrentHashMap[String, java.lang.Long]()
  @volatile private var quorumAppender: Option[Vector[SharedLogFrame] => Unit] = None

  /**
   * Attaches a cluster 2/3 Quorum replication callback (`PekkoWalReplicationActor`) so every
   * committed batch is replicated across peer Capture pods before returning to `SharedMySQLCapture`.
   */
  def bindQuorumAppender(fn: Option[Vector[SharedLogFrame] => Unit]): Unit = {
    quorumAppender = fn
  }

  def isQuorumEnabled: Boolean = quorumAppender.isDefined

  def currentNextSeq: Long = nextSeqGen.get()

  def advanceMinNextSeq(minNextSeq: Long): Unit = {
    var done = false
    while (!done) {
      val cur = nextSeqGen.get()
      if (cur >= minNextSeq) done = true
      else done = nextSeqGen.compareAndSet(cur, minNextSeq)
    }
  }

  def allocateSeq(): Long = nextSeqGen.getAndIncrement()

  def appendBatchWithStats(frames: Vector[SharedLogFrame]): Unit =
    if (frames.nonEmpty) {
      val t0 = System.nanoTime()
      quorumAppender match {
        case Some(replicate) => replicate(frames)
        case None =>
          store.appendBatch(frames)
          store.persistCommitSeq(frames.last.seq)
      }
      totalNanos.addAndGet(System.nanoTime() - t0)
      totalFrames.addAndGet(frames.size.toLong)
      totalBatches.incrementAndGet()
      advanceMinNextSeq(frames.last.seq + 1L)
    }

  /** Reclaims sealed WAL segments strictly below `globalSafeFloor` and releases per-segment RAM indexes. */
  def reclaimUpTo(globalSafeFloor: Long): Long =
    if (globalSafeFloor <= 0L) 0L
    else {
      val n = store.reclaimSealedSegments(globalSafeFloor)
      if (n > 0L) reclaimedFrames.addAndGet(n)
      n
    }

  def maxGroupSeqAtOrBefore(subscriptionId: String, cutSeq: Long): Long =
    store.maxGroupSeqAtOrBefore(subscriptionId, cutSeq)

  def totalReclaimedFrames: Long = reclaimedFrames.get()

  /**
   * Records a group sequence written to the external MySQL `pekko_capture_log` fallback while WAL
   * primary mode is active (for example when a batch contains a still-bootstrapping subscription).
   */
  def recordExternalFallback(subscriptionId: String, sequence: Long): Unit =
    if (subscriptionId.nonEmpty && sequence > 0L) {
      externalFallbackHighWater.merge(
        subscriptionId,
        java.lang.Long.valueOf(sequence),
        (oldVal, newVal) => java.lang.Long.valueOf(math.max(oldVal.longValue(), newVal.longValue())))
      advanceMinNextSeq(sequence + 1L)
    }

  /** True when MySQL fallback storage holds at least one group strictly newer than `afterSeq`. */
  def hasExternalFallbackAfter(subscriptionId: String, afterSeq: Long): Boolean = {
    val hw = externalFallbackHighWater.get(subscriptionId)
    hw != null && hw.longValue() > afterSeq
  }

  /** Highest known `GROUP` sequence for `subscriptionId` across WAL segments and hybrid MySQL fallback. */
  def latestKnownSeq(subscriptionId: String): Long = {
    val walMax = store.latestGroupSeqFor(subscriptionId)
    val extMax = Option(externalFallbackHighWater.get(subscriptionId)).map(_.longValue()).getOrElse(0L)
    math.max(walMax, extMax)
  }

  /**
   * Fetches up to `limit` contiguous `GROUP` frames for `subscriptionId` strictly after `afterSeq`,
   * enforcing both predecessor continuity (`prevSubscriptionSeq`) and single-schema batch invariants.
   *
   * Returns:
   *   - [[WalReadResult.GapDetected]] if the first retained WAL frame's `prevSubscriptionSeq != afterSeq`
   *     (e.g. a hybrid MySQL fallback group or reclaimed segment sits between `afterSeq` and WAL), so
   *     callers MUST fall back to durable MySQL `pekko_capture_log` instead of skipping missing events.
   *   - [[WalReadResult.CaughtUp]] when no WAL `GROUP` frames exist strictly after `afterSeq`.
   *   - [[WalReadResult.Contiguous]] with a strictly contiguous single-schema batch otherwise.
   */
  def fetchSubscriptionGroupsChecked(subscriptionId: String, afterSeq: Long, limit: Int): WalReadResult = {
    val frames = store.fetchSubscriptionFrames(subscriptionId, afterSeq, limit)
    val groupFrames = frames.filter(_.kind == "GROUP")
    if (groupFrames.isEmpty) {
      WalReadResult.CaughtUp(store.lastSeq)
    } else {
      val first = groupFrames.head
      if (afterSeq > 0L && first.prevSubscriptionSeq != afterSeq) {
        WalReadResult.GapDetected(
          expectedPrevSeq = afterSeq,
          actualPrevSeq = first.prevSubscriptionSeq,
          firstSeq = first.seq)
      } else {
        val out       = Vector.newBuilder[PushedCaptureGroup]
        val schemaId  = first.schemaId
        var expected  = first.seq
        out += PushedCaptureGroup(
          subscriptionId = first.subscriptionId,
          table = first.table,
          schemaId = first.schemaId,
          sequence = first.seq,
          prevSubscriptionSeq = first.prevSubscriptionSeq,
          payload = first.payload,
          prebound = true)
        var stop = false
        val it   = groupFrames.iterator.drop(1)
        while (it.hasNext && !stop) {
          val f = it.next()
          if (f.schemaId == schemaId && f.prevSubscriptionSeq == expected) {
            out += PushedCaptureGroup(
              subscriptionId = f.subscriptionId,
              table = f.table,
              schemaId = f.schemaId,
              sequence = f.seq,
              prevSubscriptionSeq = f.prevSubscriptionSeq,
              payload = f.payload,
              prebound = true)
            expected = f.seq
          } else {
            stop = true
          }
        }
        WalReadResult.Contiguous(out.result())
      }
    }
  }

  /**
   * Backward-compatible helper returning only contiguous `GROUP` frames after `afterSeq`
   * (returns empty when caught up or when a predecessor gap requires external fallback).
   */
  def fetchSubscriptionGroups(subscriptionId: String, afterSeq: Long, limit: Int): Vector[PushedCaptureGroup] =
    fetchSubscriptionGroupsChecked(subscriptionId, afterSeq, limit) match {
      case WalReadResult.Contiguous(groups) => groups
      case _                                => Vector.empty
    }

  def stats: (Long, Long, Double) = {
    val batches = totalBatches.get()
    val avgUs   = if (batches > 0L) (totalNanos.get().toDouble / batches.toDouble) / 1000.0 else 0.0
    (totalFrames.get(), batches, avgUs)
  }

  override def close(): Unit = store.close()
}
