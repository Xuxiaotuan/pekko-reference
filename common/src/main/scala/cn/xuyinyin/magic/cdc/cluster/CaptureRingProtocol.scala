package cn.xuyinyin.magic.cdc.cluster

import cn.xuyinyin.magic.cdc.model.CborSerializable

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.receptionist.ServiceKey

/** Marker trait for high-frequency data-plane messages serialized via `CdcBinaryWireSerializer` (`ByteBufferSerializer`). */
trait BinaryWireSerializable

/**
 * Artery TCP gap-fill protocol between Worker `CaptureBatchStage` and Capture's bounded in-memory `CaptureRingBuffer`.
 *
 * When a Worker detects a `prevSubscriptionSeq` discontinuity (packet drop, shard handoff, or hot-table migration),
 * it queries Capture's ring buffer first; on a provably contiguous hit, the missing frames return in `< 2 ms`
 * over `ByteBufferSerializer` with zero `state-mysql` reads. On `GapMiss`, the Worker falls back transparently
 * to the durable `SharedLogBackend`.
 */
object CaptureRingProtocol {

  sealed trait Command extends CborSerializable

  final case class FetchGap(
      subscriptionId: String,
      afterSeq: Long,
      limit: Int,
      replyTo: ActorRef[GapReply])
      extends Command

  /** Local-only lifecycle toggle so only the active Capture Leader registers in Pekko Receptionist. */
  final case class SetLeaderActive(active: Boolean) extends Command

  sealed trait GapReply extends BinaryWireSerializable

  final case class GapHit(
      subscriptionId: String,
      compressedGroups: Array[Byte],
      empty: Boolean)
      extends GapReply

  final case class GapMiss(
      subscriptionId: String,
      evictedFloorSeq: Long)
      extends GapReply

  def serviceKey(captureId: String): ServiceKey[Command] =
    ServiceKey[Command](s"pekko-cdc-ring-$captureId")
}
