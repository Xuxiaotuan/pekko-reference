package cn.xuyinyin.magic.cdc.sharedlog.ring

import cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol
import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec

import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.receptionist.Receptionist
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable

/**
 * Result of querying [[CaptureRingBuffer]] for a subscription gap `(afterSeq, ...]`.
 * A hit is ONLY returned when causal continuity from `afterSeq` is provably intact.
 */
sealed trait RingLookupResult
object RingLookupResult {
  final case class Hit(groups: Vector[PushedCaptureGroup]) extends RingLookupResult
  final case class Miss(evictedFloorSeq: Long)             extends RingLookupResult
}

/**
 * Bounded read-through memory ring buffer hosted in Capture (`default = 128 MiB`).
 *
 * Only frames that are ALREADY durably committed to `L` (MySQL COMMIT or C2 2/3 Quorum COMMIT)
 * are appended here. Therefore:
 *   1. Crash safety and $T \prec J \prec L \prec D$ are completely unaffected.
 *   2. Short gaps caused by Artery packet drops, cold-table wake races, or Track B hot-shard
 *      migrations are served in `< 2 ms` over `ByteBufferSerializer` with zero durable storage reads.
 *   3. Eviction advances `evictedFloorSeq` monotonically; any query whose continuity from `afterSeq`
 *      cannot be proven returns `Miss(evictedFloorSeq)` and falls back to `SharedLogBackend`.
 */
final class CaptureRingBuffer(
    val maxBytes: Long = 128L * 1024L * 1024L,
    val maxFramesPerSubscription: Int = 8192) {
  require(maxBytes >= 1024L, "maxBytes must be >= 1024")
  require(maxFramesPerSubscription >= 16, "maxFramesPerSubscription must be >= 16")

  private val globalFifo   = new mutable.ArrayDeque[CaptureRingBuffer.Entry]()
  private val bySub        = new mutable.HashMap[String, mutable.ArrayDeque[CaptureRingBuffer.Entry]]()
  private val lastSeqBySub = new mutable.HashMap[String, Long]()

  private var usedBytes: Long       = 0L
  private var evictedFloor: Long    = 0L
  private var highestSeq: Long      = 0L
  private var totalRecorded: Long   = 0L
  private var totalEvicted: Long    = 0L
  private var totalHitQueries: Long = 0L
  private var totalMissQueries: Long = 0L

  def currentBytes: Long        = synchronized(usedBytes)
  def currentFrames: Int        = synchronized(globalFifo.size)
  def evictedFloorSeq: Long     = synchronized(evictedFloor)
  def highestRecordedSeq: Long  = synchronized(highestSeq)
  def stats: (Long, Long, Long, Long) =
    synchronized((totalRecorded, totalEvicted, totalHitQueries, totalMissQueries))

  def recordBatch(groups: Vector[PushedCaptureGroup]): Unit =
    if (groups.nonEmpty) synchronized {
      groups.foreach { g =>
        val bytes = estimateBytes(g)
        if (bytes <= maxBytes) {
          val entry    = CaptureRingBuffer.Entry(g, bytes)
          globalFifo.append(entry)
          val subQueue = bySub.getOrElseUpdate(g.subscriptionId, new mutable.ArrayDeque[CaptureRingBuffer.Entry]())
          subQueue.append(entry)
          usedBytes += bytes
          totalRecorded += 1L
          if (g.sequence > highestSeq) highestSeq = g.sequence
          lastSeqBySub.update(g.subscriptionId, math.max(lastSeqBySub.getOrElse(g.subscriptionId, 0L), g.sequence))

          while (subQueue.size > maxFramesPerSubscription) {
            val dropped = subQueue.removeHead()
            evictedFloor = math.max(evictedFloor, dropped.group.sequence)
            totalEvicted += 1L
          }
          evictToBudget()
        }
      }
    }

  /**
   * Returns a provably contiguous prefix for `subscriptionId` strictly after `afterSeq` (stopping at
   * any `schemaId` change boundary), or `RingLookupResult.Miss` when continuity cannot be proven.
   */
  def fetchGap(subscriptionId: String, afterSeq: Long, limit: Int): RingLookupResult = synchronized {
    require(limit > 0, "limit must be positive")
    val subQueueOpt = bySub.get(subscriptionId)
    val lastKnown   = lastSeqBySub.getOrElse(subscriptionId, 0L)

    val result: RingLookupResult = subQueueOpt match {
      case None =>
        // If `afterSeq` is strictly above `evictedFloor` and we have seen frames up to `highestSeq`
        // without any newer frame for this subscription, we know no frame exists in `(afterSeq, highestSeq]`.
        if (afterSeq > 0L && afterSeq >= evictedFloor && highestSeq >= afterSeq && lastKnown <= afterSeq) {
          RingLookupResult.Hit(Vector.empty)
        } else {
          RingLookupResult.Miss(evictedFloor)
        }

      case Some(queue) =>
        val out = Vector.newBuilder[PushedCaptureGroup]
        var schemaOpt = Option.empty[String]
        var expected  = afterSeq
        var done      = false
        var gapFound  = false
        var count     = 0
        val it        = queue.iterator

        while (it.hasNext && !done && count < limit) {
          val g = it.next().group
          if (g.sequence > afterSeq) {
            if (count == 0) {
              // First frame after `afterSeq` MUST prove exact causal link `prevSubscriptionSeq == afterSeq`!
              if (g.prevSubscriptionSeq != afterSeq) {
                gapFound = true
                done = true
              } else {
                schemaOpt = Some(g.schemaId)
                out += g
                expected = g.sequence
                count += 1
              }
            } else if (schemaOpt.contains(g.schemaId) && g.prevSubscriptionSeq == expected) {
              out += g
              expected = g.sequence
              count += 1
            } else {
              done = true
            }
          }
        }

        if (gapFound) {
          RingLookupResult.Miss(evictedFloor)
        } else if (count > 0) {
          RingLookupResult.Hit(out.result())
        } else if (afterSeq > 0L && afterSeq >= evictedFloor && lastKnown <= afterSeq && highestSeq >= afterSeq) {
          RingLookupResult.Hit(Vector.empty)
        } else {
          RingLookupResult.Miss(evictedFloor)
        }
    }

    result match {
      case _: RingLookupResult.Hit  => totalHitQueries += 1L
      case _: RingLookupResult.Miss => totalMissQueries += 1L
    }
    result
  }

  private def evictToBudget(): Unit = {
    while (usedBytes > maxBytes && globalFifo.nonEmpty) {
      val oldest = globalFifo.removeHead()
      usedBytes = math.max(0L, usedBytes - oldest.approxBytes)
      evictedFloor = math.max(evictedFloor, oldest.group.sequence)
      totalEvicted += 1L
      bySub.get(oldest.group.subscriptionId).foreach { subQ =>
        while (subQ.nonEmpty && subQ.head.group.sequence <= oldest.group.sequence) {
          subQ.removeHead()
        }
        if (subQ.isEmpty) bySub.remove(oldest.group.subscriptionId)
      }
    }
  }

  private def estimateBytes(g: PushedCaptureGroup): Long =
    192L +
      g.subscriptionId.length * 2L +
      g.table.length * 2L +
      g.schemaId.length * 2L +
      g.payload.getBytes(UTF_8).length.toLong
}

object CaptureRingBuffer {
  private[ring] final case class Entry(group: PushedCaptureGroup, approxBytes: Long)
}

/** Lightweight Typed Actor serving `CaptureRingProtocol.FetchGap` over Artery `ByteBufferSerializer`. */
object CaptureRingResponder {

  def apply(captureId: String, ring: CaptureRingBuffer): Behavior[CaptureRingProtocol.Command] =
    Behaviors.setup { ctx =>
      ctx.system.receptionist ! Receptionist.Register(CaptureRingProtocol.serviceKey(captureId), ctx.self)
      Behaviors.receiveMessage { case CaptureRingProtocol.FetchGap(subId, afterSeq, limit, replyTo) =>
        ring.fetchGap(subId, afterSeq, limit) match {
          case RingLookupResult.Hit(groups) =>
            val packed = if (groups.isEmpty) Array.emptyByteArray else CapturePayloadCodec.packPushBatch(groups)
            replyTo ! CaptureRingProtocol.GapHit(subId, packed, empty = groups.isEmpty)
          case RingLookupResult.Miss(evictedFloor) =>
            replyTo ! CaptureRingProtocol.GapMiss(subId, evictedFloor)
        }
        Behaviors.same
      }
    }
}
