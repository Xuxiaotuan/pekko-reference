package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.journal.MonotonicRevisionFence
import cn.xuyinyin.magic.cdc.model.{MySQLCdcGroup, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.ring.CaptureRingBuffer
import cn.xuyinyin.magic.cdc.spi.{ConsumerFloorAck, SharedLogBackend, SharedLogFrame}

import java.util.concurrent.ConcurrentHashMap

/**
 * C2 (`pekko-wal`) implementation of [[SharedLogBackend]] backed by [[PekkoWalPrimaryLog]],
 * [[MonotonicRevisionFence]], and optional [[CaptureRingBuffer]].
 *
 * Delegates all sequence allocation, quorum replication, segment telemetry, and reclamation
 * directly to [[PekkoWalPrimaryLog]] so there is a single WAL runtime engine shared between
 * the `SharedLogBackend` SPI and `MySQLCaptureStore`'s primary WAL fast path.
 */
final class PekkoWalSharedLogBackend(
    val captureId: String,
    val primaryLog: PekkoWalPrimaryLog,
    val epoch: Long,
    val routeResolver: MySQLCdcGroup => Option[(String, String)],
    val ringBufferOpt: Option[CaptureRingBuffer],
    val fence: MonotonicRevisionFence)
    extends SharedLogBackend {

  /** Convenience constructor wrapping a raw [[PekkoWalSegmentStore]] and optional quorum hook. */
  def this(
      captureId: String,
      store: PekkoWalSegmentStore,
      epoch: Long = 1L,
      routeResolver: MySQLCdcGroup => Option[(String, String)] = _ => None,
      ringBufferOpt: Option[CaptureRingBuffer] = None,
      quorumReplicator: Option[Vector[SharedLogFrame] => Unit] = None,
      fence: MonotonicRevisionFence = new MonotonicRevisionFence) = {
    this(
      captureId = captureId,
      primaryLog = {
        val log = new PekkoWalPrimaryLog(store)
        log.bindQuorumAppender(quorumReplicator)
        log
      },
      epoch = epoch,
      routeResolver = routeResolver,
      ringBufferOpt = ringBufferOpt,
      fence = fence
    )
  }

  def store: PekkoWalSegmentStore = primaryLog.store

  private val lastSubSeqBySub = new ConcurrentHashMap[String, java.lang.Long]()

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
              val seq     = primaryLog.allocateSeq()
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

    val ackSeq = primaryLog.allocateSeq()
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

    primaryLog.appendBatchWithStats(framesToAppend.result())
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
    primaryLog.reclaimUpTo(globalSafeFloor)
}
