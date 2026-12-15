package cn.xuyinyin.magic.cdc.cluster

/**
 * Zero-copy Artery TCP binary replication wire envelopes for C2 (`PekkoWalSharedLogBackend`).
 * Serialized directly to/from Netty `ByteBuffer` via `CdcBinaryWireSerializer` with zero Base64 overhead.
 */
object WalWireProtocol {

  final case class WalWireFrames(
      epoch: Long,
      prevSeq: Long,
      prevEpoch: Long,
      firstSeq: Long,
      lastSeq: Long,
      frameCount: Int,
      rawBytes: Array[Byte],
      leaderCommitSeq: Long = 0L)
      extends BinaryWireSerializable

  final case class WalWireAck(
      replicaId: String,
      epoch: Long,
      matchedSeq: Long,
      success: Boolean,
      conflictEpoch: Long = 0L,
      conflictSeq: Long = 0L)
      extends BinaryWireSerializable
}
