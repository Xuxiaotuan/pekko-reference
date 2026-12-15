package cn.xuyinyin.magic.cdc.sharedlog.ring

import cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol
import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
import cn.xuyinyin.magic.cdc.sharedlog.wal.{PekkoWalPrimaryLog, WalReadResult}

import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.actor.typed.receptionist.Receptionist
import org.apache.pekko.actor.typed.scaladsl.AskPattern._
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.Timeout

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicReference
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.control.NonFatal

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
    val maxFramesPerSubscription: Int = 32768) {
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

/**
 * Lightweight Typed Actor serving `CaptureRingProtocol.FetchGap` over Artery `ByteBufferSerializer`.
 *
 * Checks the in-memory `CaptureRingBuffer` first (`< 1 ms` zero-disk RAM hit). When `walFallbackOpt`
 * is attached (`pekko.cdc.shared-log.backend = "pekko-wal"`), falls back directly to
 * `PekkoWalPrimaryLog.fetchSubscriptionGroups` on Ring Miss so Workers never need to read `state-mysql`.
 */
object CaptureRingResponder {

  def apply(
      captureId: String,
      ring: CaptureRingBuffer,
      walFallbackOpt: Option[PekkoWalPrimaryLog] = None,
      startRegistered: Boolean = true): Behavior[CaptureRingProtocol.Command] =
    Behaviors.setup { ctx =>
      val key        = CaptureRingProtocol.serviceKey(captureId)
      var registered = false
      if (startRegistered) {
        ctx.system.receptionist ! Receptionist.Register(key, ctx.self)
        registered = true
      }
      Behaviors.receiveMessage {
        case CaptureRingProtocol.SetLeaderActive(active) =>
          if (active && !registered) {
            ctx.system.receptionist ! Receptionist.Register(key, ctx.self)
            registered = true
            ctx.log.info("CaptureRingResponder registered as active leader for capture={}", captureId)
          } else if (!active && registered) {
            ctx.system.receptionist ! Receptionist.Deregister(key, ctx.self)
            registered = false
            ctx.log.info("CaptureRingResponder deregistered from active leadership for capture={}", captureId)
          }
          Behaviors.same

        case CaptureRingProtocol.FetchGap(subId, afterSeq, limit, replyTo) =>
          ring.fetchGap(subId, afterSeq, limit) match {
            case RingLookupResult.Hit(groups) =>
              val packed = if (groups.isEmpty) Array.emptyByteArray else CapturePayloadCodec.packPushBatch(groups)
              replyTo ! CaptureRingProtocol.GapHit(subId, packed, empty = groups.isEmpty)
            case RingLookupResult.Miss(evictedFloor) =>
              walFallbackOpt match {
                case Some(wal) =>
                  wal.fetchSubscriptionGroupsChecked(subId, afterSeq, limit) match {
                    case WalReadResult.Contiguous(walGroups) =>
                      val packed = CapturePayloadCodec.packPushBatch(walGroups)
                      replyTo ! CaptureRingProtocol.GapHit(subId, packed, empty = false)
                    case WalReadResult.CaughtUp(_) =>
                      if (wal.hasExternalFallbackAfter(subId, afterSeq)) {
                        replyTo ! CaptureRingProtocol.GapMiss(subId, evictedFloor)
                      } else {
                        replyTo ! CaptureRingProtocol.GapHit(subId, Array.emptyByteArray, empty = true)
                      }
                    case WalReadResult.GapDetected(expected, actual, firstSeq) =>
                      ctx.log.debug(
                        "WAL predecessor gap detected for capture={} sub={} expectedPrev={} actualPrev={} firstSeq={}; delegating to durable MySQL fallback",
                        captureId,
                        subId,
                        Long.box(expected),
                        Long.box(actual),
                        Long.box(firstSeq))
                      replyTo ! CaptureRingProtocol.GapMiss(subId, firstSeq)
                  }
                case None =>
                  replyTo ! CaptureRingProtocol.GapMiss(subId, evictedFloor)
              }
          }
          Behaviors.same
      }
    }
}

/**
 * Worker-side Receptionist client querying Capture's active-leader [[CaptureRingResponder]] over
 * `CdcBinaryWireSerializer`. Provides non-blocking `fetchGapAsync` so Worker blocking pools never stall.
 */
final class CaptureRingClient(captureId: String, system: ActorSystem[_]) {

  private val currentResponder = new AtomicReference[Option[ActorRef[CaptureRingProtocol.Command]]](None)
  private val key              = CaptureRingProtocol.serviceKey(captureId)

  private val subscriberBehavior: Behavior[Receptionist.Listing] =
    Behaviors.setup { ctx =>
      ctx.system.receptionist ! Receptionist.Subscribe(key, ctx.self)
      Behaviors.receiveMessage { listing =>
        val refs = listing.serviceInstances(key)
        currentResponder.set(refs.headOption)
        Behaviors.same
      }
    }

  system.systemActorOf(subscriberBehavior, s"cdc-ring-client-$captureId-${java.util.UUID.randomUUID().toString.take(8)}")

  def fetchGapAsync(subscriptionId: String, afterSeq: Long, limit: Int)(
      implicit ec: ExecutionContext): Future[Option[Vector[PushedCaptureGroup]]] =
    currentResponder.get() match {
      case None => Future.successful(None)
      case Some(responder) =>
        implicit val timeout: Timeout = 2.seconds
        implicit val scheduler        = system.scheduler
        responder
          .ask[CaptureRingProtocol.GapReply](replyTo =>
            CaptureRingProtocol.FetchGap(subscriptionId, afterSeq, limit, replyTo)
          )
          .map {
            case CaptureRingProtocol.GapHit(_, _, true) =>
              Some(Vector.empty[PushedCaptureGroup])
            case CaptureRingProtocol.GapHit(_, packed, false) =>
              Some(CapturePayloadCodec.unpackPushBatch(packed))
            case CaptureRingProtocol.GapMiss(_, _) =>
              None
          }
          .recover { case NonFatal(_) => None }
    }

  def fetchGap(subscriptionId: String, afterSeq: Long, limit: Int): Option[Vector[PushedCaptureGroup]] =
    try Await.result(fetchGapAsync(subscriptionId, afterSeq, limit)(system.executionContext), 3.seconds)
    catch { case NonFatal(_) => None }
}
