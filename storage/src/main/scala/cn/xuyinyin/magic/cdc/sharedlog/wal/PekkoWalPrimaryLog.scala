package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import java.util.concurrent.atomic.AtomicLong

/**
 * Primary sequential WAL coordinator attached to `MySQLCaptureStore` when
 * `pekko.cdc.shared-log.backend = "pekko-wal"` is enabled (RFC-001 Track C2).
 *
 * Keeps sequence numbers strictly monotonic across rare MySQL control frames (`B`/`F`/`K`/`SCHEMA`)
 * and high-frequency WAL `GROUP`/`ACK` frames, while exposing lock-free telemetry and subscription
 * gap reads for `CaptureRingResponder`.
 */
final class PekkoWalPrimaryLog(val store: PekkoWalSegmentStore) extends AutoCloseable {

  private val nextSeqGen       = new AtomicLong(math.max(1L, store.lastSeq + 1L))
  private val totalFrames      = new AtomicLong(0L)
  private val totalBatches     = new AtomicLong(0L)
  private val totalNanos       = new AtomicLong(0L)
  private val reclaimedFrames  = new AtomicLong(0L)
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
        case None            => store.appendBatch(frames)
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
   * Fetches up to `limit` contiguous `GROUP` frames for `subscriptionId` strictly after `afterSeq`,
   * stopping at any `schemaId` change boundary so Worker batch schema invariants hold.
   */
  def fetchSubscriptionGroups(subscriptionId: String, afterSeq: Long, limit: Int): Vector[PushedCaptureGroup] = {
    val frames = store.fetchSubscriptionFrames(subscriptionId, afterSeq, limit)
    if (frames.isEmpty) Vector.empty
    else {
      val out       = Vector.newBuilder[PushedCaptureGroup]
      var schemaOpt = Option.empty[String]
      var stop      = false
      val it        = frames.iterator
      while (it.hasNext && !stop) {
        val f = it.next()
        if (f.kind == "GROUP") {
          schemaOpt match {
            case None =>
              schemaOpt = Some(f.schemaId)
              out += PushedCaptureGroup(
                subscriptionId = f.subscriptionId,
                table = f.table,
                schemaId = f.schemaId,
                sequence = f.seq,
                prevSubscriptionSeq = f.prevSubscriptionSeq,
                payload = f.payload,
                prebound = true)
            case Some(s) if s == f.schemaId =>
              out += PushedCaptureGroup(
                subscriptionId = f.subscriptionId,
                table = f.table,
                schemaId = f.schemaId,
                sequence = f.seq,
                prevSubscriptionSeq = f.prevSubscriptionSeq,
                payload = f.payload,
                prebound = true)
            case _ =>
              stop = true
          }
        }
      }
      out.result()
    }
  }

  def stats: (Long, Long, Double) = {
    val batches = totalBatches.get()
    val avgUs   = if (batches > 0L) (totalNanos.get().toDouble / batches.toDouble) / 1000.0 else 0.0
    (totalFrames.get(), batches, avgUs)
  }

  override def close(): Unit = store.close()
}
