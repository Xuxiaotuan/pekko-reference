package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.journal.MonotonicRevisionFence
import cn.xuyinyin.magic.cdc.model.{MySQLCdcGroup, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.ring.CaptureRingBuffer
import cn.xuyinyin.magic.cdc.spi.{ConsumerFloorAck, SharedLogBackend, SharedLogFrame}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * C2 (`pekko-wal`) implementation of [[SharedLogBackend]] backed by [[PekkoWalSegmentStore]],
 * [[MonotonicRevisionFence]], and optional [[CaptureRingBuffer]] + 3-replica Quorum replication hook.
 *
 * Eliminates `state-mysql` InnoDB B+Tree write amplification from the Shared Log `L` hot path while
 * preserving the exact `SharedLogBackend` SPI contract consumed by Capture and Worker runtimes.
 */
final class PekkoWalSharedLogBackend(
    val captureId: String,
    val store: PekkoWalSegmentStore,
    val epoch: Long = 1L,
    val routeResolver: MySQLCdcGroup => Option[(String, String)] = _ => None,
    val ringBufferOpt: Option[CaptureRingBuffer] = None,
    val quorumReplicator: Option[Vector[SharedLogFrame] => Unit] = None,
    val fence: MonotonicRevisionFence = new MonotonicRevisionFence)
    extends SharedLogBackend {

  private val nextSeqGen       = new AtomicLong(store.lastSeq)
  private val lastSubSeqBySub  = new ConcurrentHashMap[String, java.lang.Long]()

  override def backendKind: String = "pekko-wal"

  override def appendBatchAndCover(
      groups: Vector[MySQLCdcGroup],
      coverOffset: String,
      priorReferences: Vector[Long] = Vector.empty,
      alreadyValidated: Boolean = false,
      requireAllRouted: Boolean = false): (Vector[(String, Option[PushedCaptureGroup])], Long) = synchronized {
    val framesToAppend = Vector.newBuilder[SharedLogFrame]
    val pushedOut      = Vector.newBuilder[(String, Option[PushedCaptureGroup])]
    val ringBatch      = Vector.newBuilder[PushedCaptureGroup]
    val refs           = Vector.newBuilder[Long]
    refs ++= priorReferences

    groups.foreach { g =>
      val headEnv = g.members.head._2
      val sk      = MySQLCdcGroup.hash("group:" + g.groupId)
      store.lookupBySourceKey(sk) match {
        case Some((existingSeq, _)) =>
          refs += existingSeq
          pushedOut += (g.groupId -> None)
        case None =>
          routeResolver(g) match {
            case None =>
              if (requireAllRouted) throw new IllegalArgumentException(s"group lost its durable route: ${g.groupId}")
              pushedOut += (g.groupId -> None)
            case Some((subId, schemaId)) =>
              val seq     = nextSeqGen.incrementAndGet()
              val prevSeq = Option(lastSubSeqBySub.get(subId)).map(_.longValue()).getOrElse(-1L)
              lastSubSeqBySub.put(subId, java.lang.Long.valueOf(seq))
              val payload = g.canonicalJson
              val digest  = MySQLCdcGroup.hash(s"GROUP|$subId|$schemaId|$payload")
              val frame = SharedLogFrame(
                seq = seq,
                epoch = epoch,
                kind = "GROUP",
                table = headEnv.source.table,
                subscriptionId = subId,
                schemaId = schemaId,
                prevSubscriptionSeq = prevSeq,
                sourceKey = sk,
                digest = digest,
                payload = payload
              )
              framesToAppend += frame
              refs += seq
              val pushed = PushedCaptureGroup(
                subscriptionId = subId,
                table = headEnv.source.table,
                schemaId = schemaId,
                sequence = seq,
                prevSubscriptionSeq = prevSeq,
                payload = payload,
                prebound = true
              )
              pushedOut += (g.groupId -> Some(pushed))
              ringBatch += pushed
          }
      }
    }

    val ackSeq = nextSeqGen.incrementAndGet()
    val ackPayload =
      s"""{"offset":${spray.json.JsString(coverOffset).compactPrint},"refs":[${refs.result().mkString(",")}]}"""
    framesToAppend += SharedLogFrame(
      seq = ackSeq,
      epoch = epoch,
      kind = "ACK",
      table = "",
      subscriptionId = "",
      schemaId = "",
      prevSubscriptionSeq = -1L,
      sourceKey = MySQLCdcGroup.hash(s"ack:$ackSeq:$coverOffset"),
      digest = MySQLCdcGroup.hash(ackPayload),
      payload = ackPayload
    )

    val allFrames = framesToAppend.result()
    quorumReplicator match {
      case Some(replicate) => replicate(allFrames)
      case None            => store.appendBatch(allFrames); ()
    }
    ringBufferOpt.foreach(_.recordBatch(ringBatch.result()))
    pushedOut.result() -> ackSeq
  }

  override def fetchSubscriptionFrames(subscriptionId: String, afterSeq: Long, limit: Int): Vector[SharedLogFrame] =
    store.fetchSubscriptionFrames(subscriptionId, afterSeq, limit)

  override def lookupFrame(seq: Long): Option[SharedLogFrame] =
    store.lookupFrame(seq)

  override def lookupBySourceKey(sourceKey: String): Option[(Long, String)] =
    store.lookupBySourceKey(sourceKey)

  override def advanceConsumerFloor(
      consumerId: String,
      subscriptionId: String,
      floorSeq: Long,
      journalRevision: Long): ConsumerFloorAck =
    fence.advance(consumerId, floorSeq, journalRevision)

  override def reclaimSafeSegments(globalSafeFloor: Long): Long =
    store.reclaimSealedSegments(globalSafeFloor)
}
