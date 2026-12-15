package cn.xuyinyin.magic.cdc.cluster

import cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol.{GapHit, GapMiss}
import cn.xuyinyin.magic.cdc.cluster.WalWireProtocol.{WalWireAck, WalWireFrames}
import cn.xuyinyin.magic.cdc.model.CompressedPushBatch

import org.apache.pekko.actor.ExtendedActorSystem
import org.apache.pekko.serialization.{ByteBufferSerializer, SerializerWithStringManifest}

import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-copy Pekko Artery `ByteBufferSerializer` for high-frequency CDC data-plane frames:
 *   - `PB`: `TablePushProtocol.PushCompressedBatch` (bypasses Jackson CBOR wrapper)
 *   - `GH` / `GM`: `CaptureRingProtocol.GapHit` / `GapMiss`
 *   - `WF` / `WF2` / `WA`: `WalWireProtocol.WalWireFrames` (v1 legacy / v2 with `leaderCommitSeq`) / `WalWireAck`
 */
final class CdcBinaryWireSerializer(@annotation.unused system: ExtendedActorSystem)
    extends SerializerWithStringManifest
    with ByteBufferSerializer {

  import CdcBinaryWireSerializer._

  override def identifier: Int = SerializerId

  override def manifest(o: AnyRef): String = o match {
    case _: TablePushProtocol.PushCompressedBatch => ManifestPushBatch
    case _: GapHit                                => ManifestGapHit
    case _: GapMiss                               => ManifestGapMiss
    case _: WalWireFrames                         => ManifestWalFramesV2
    case _: WalWireAck                            => ManifestWalAck
    case other =>
      throw new IllegalArgumentException(s"Unsupported type for CdcBinaryWireSerializer: ${other.getClass.getName}")
  }

  override def toBinary(o: AnyRef): Array[Byte] = {
    val size = encodedSize(o)
    val buf  = ByteBuffer.allocate(size)
    toBinary(o, buf)
    buf.array()
  }

  override def fromBinary(bytes: Array[Byte], manifest: String): AnyRef =
    fromBinary(ByteBuffer.wrap(bytes), manifest)

  override def toBinary(o: AnyRef, buf: ByteBuffer): Unit = {
    val prevOrder = buf.order()
    buf.order(ByteOrder.BIG_ENDIAN)
    try {
      val startPos = buf.position()
      o match {
        case TablePushProtocol.PushCompressedBatch(batch) =>
          writeUtf8(buf, batch.subscriptionId)
          writeUtf8(buf, batch.traceparent.getOrElse(""))
          writeBytes(buf, batch.compressedBytes)

        case GapHit(subId, compressed, empty) =>
          writeUtf8(buf, subId)
          buf.put(if (empty) 1.toByte else 0.toByte)
          writeBytes(buf, compressed)

        case GapMiss(subId, evictedFloorSeq) =>
          writeUtf8(buf, subId)
          buf.putLong(evictedFloorSeq)

        case WalWireFrames(epoch, prevSeq, prevEpoch, firstSeq, lastSeq, frameCount, rawBytes, leaderCommitSeq) =>
          buf.putLong(epoch)
          buf.putLong(prevSeq)
          buf.putLong(prevEpoch)
          buf.putLong(firstSeq)
          buf.putLong(lastSeq)
          buf.putLong(leaderCommitSeq)
          buf.putInt(frameCount)
          writeBytes(buf, rawBytes)

        case WalWireAck(replicaId, epoch, matchedSeq, success, conflictEpoch, conflictSeq) =>
          writeUtf8(buf, replicaId)
          buf.putLong(epoch)
          buf.putLong(matchedSeq)
          buf.put(if (success) 1.toByte else 0.toByte)
          buf.putLong(conflictEpoch)
          buf.putLong(conflictSeq)

        case other =>
          throw new IllegalArgumentException(s"Unsupported type for CdcBinaryWireSerializer: ${other.getClass.getName}")
      }
      CdcBinaryWireSerializer.recordSerialized(buf.position() - startPos)
    } finally {
      buf.order(prevOrder)
    }
  }

  override def fromBinary(buf: ByteBuffer, manifest: String): AnyRef = {
    val prevOrder = buf.order()
    buf.order(ByteOrder.BIG_ENDIAN)
    try {
      val startPos = buf.position()
      val res: AnyRef = manifest match {
        case ManifestPushBatch =>
          val subId   = readUtf8(buf)
          val rawTp   = readUtf8(buf)
          val tpOpt   = if (rawTp.nonEmpty) Some(rawTp) else None
          val payload = readBytes(buf)
          TablePushProtocol.PushCompressedBatch(CompressedPushBatch(subId, payload, tpOpt))

        case ManifestGapHit =>
          val subId   = readUtf8(buf)
          val empty   = buf.get() != 0
          val payload = readBytes(buf)
          GapHit(subId, payload, empty)

        case ManifestGapMiss =>
          val subId           = readUtf8(buf)
          val evictedFloorSeq = buf.getLong()
          GapMiss(subId, evictedFloorSeq)

        case ManifestWalFrames =>
          // Backward-compatible v1 decoder (pre-leaderCommitSeq rolling-upgrade safety; defaults leaderCommitSeq = 0L)
          val epoch      = buf.getLong()
          val prevSeq    = buf.getLong()
          val prevEpoch  = buf.getLong()
          val firstSeq   = buf.getLong()
          val lastSeq    = buf.getLong()
          val frameCount = buf.getInt()
          val rawBytes   = readBytes(buf)
          WalWireFrames(epoch, prevSeq, prevEpoch, firstSeq, lastSeq, frameCount, rawBytes, leaderCommitSeq = 0L)

        case ManifestWalFramesV2 =>
          val epoch           = buf.getLong()
          val prevSeq         = buf.getLong()
          val prevEpoch       = buf.getLong()
          val firstSeq        = buf.getLong()
          val lastSeq         = buf.getLong()
          val leaderCommitSeq = buf.getLong()
          val frameCount      = buf.getInt()
          val rawBytes        = readBytes(buf)
          WalWireFrames(epoch, prevSeq, prevEpoch, firstSeq, lastSeq, frameCount, rawBytes, leaderCommitSeq)

        case ManifestWalAck =>
          val replicaId     = readUtf8(buf)
          val epoch         = buf.getLong()
          val matchedSeq    = buf.getLong()
          val success       = buf.get() != 0
          val conflictEpoch = buf.getLong()
          val conflictSeq   = buf.getLong()
          WalWireAck(replicaId, epoch, matchedSeq, success, conflictEpoch, conflictSeq)

        case other =>
          throw new IllegalArgumentException(s"Unknown manifest for CdcBinaryWireSerializer: $other")
      }
      CdcBinaryWireSerializer.recordDeserialized(buf.position() - startPos)
      res
    } finally {
      buf.order(prevOrder)
    }
  }
}

object CdcBinaryWireSerializer {
  val SerializerId: Int = 20261214

  val ManifestPushBatch: String = "PB"
  val ManifestGapHit: String    = "GH"
  val ManifestGapMiss: String   = "GM"
  val ManifestWalFrames: String   = "WF"
  val ManifestWalFramesV2: String = "WF2"
  val ManifestWalAck: String      = "WA"

  private val serializedMsgs   = new AtomicLong(0L)
  private val deserializedMsgs = new AtomicLong(0L)
  private val serializedByteSum = new AtomicLong(0L)
  private val deserializedByteSum = new AtomicLong(0L)

  private[cluster] def recordSerialized(bytes: Int): Unit = {
    serializedMsgs.incrementAndGet()
    serializedByteSum.addAndGet(bytes.toLong)
    ()
  }

  private[cluster] def recordDeserialized(bytes: Int): Unit = {
    deserializedMsgs.incrementAndGet()
    deserializedByteSum.addAndGet(bytes.toLong)
    ()
  }

  def wireStats: (Long, Long, Long, Long) =
    (serializedMsgs.get(), deserializedMsgs.get(), serializedByteSum.get(), deserializedByteSum.get())

  private def utf8Len(s: String): Int =
    if (s == null || s.isEmpty) 0 else s.getBytes(UTF_8).length

  private[cluster] def encodedSize(o: AnyRef): Int = o match {
    case TablePushProtocol.PushCompressedBatch(b) =>
      4 + utf8Len(b.subscriptionId) + 4 + utf8Len(b.traceparent.getOrElse("")) + 4 +
        (if (b.compressedBytes == null) 0 else b.compressedBytes.length)
    case GapHit(subId, compressed, _) =>
      4 + utf8Len(subId) + 1 + 4 + (if (compressed == null) 0 else compressed.length)
    case GapMiss(subId, _) =>
      4 + utf8Len(subId) + 8
    case WalWireFrames(_, _, _, _, _, _, rawBytes, _) =>
      8 * 6 + 4 + 4 + (if (rawBytes == null) 0 else rawBytes.length)
    case WalWireAck(replicaId, _, _, _, _, _) =>
      4 + utf8Len(replicaId) + 8 + 8 + 1 + 8 + 8
    case other =>
      throw new IllegalArgumentException(s"Unsupported type for CdcBinaryWireSerializer: ${other.getClass.getName}")
  }

  private def writeUtf8(buf: ByteBuffer, value: String): Unit =
    if (value == null || value.isEmpty) {
      buf.putInt(0)
    } else {
      val bytes = value.getBytes(UTF_8)
      buf.putInt(bytes.length)
      buf.put(bytes)
    }

  private def readUtf8(buf: ByteBuffer): String = {
    val len = buf.getInt()
    if (len == 0) ""
    else {
      require(len > 0 && len <= buf.remaining(), s"corrupt binary wire UTF-8 length=$len remaining=${buf.remaining()}")
      val bytes = new Array[Byte](len)
      buf.get(bytes)
      new String(bytes, UTF_8)
    }
  }

  private def writeBytes(buf: ByteBuffer, bytes: Array[Byte]): Unit =
    if (bytes == null || bytes.isEmpty) {
      buf.putInt(0)
    } else {
      buf.putInt(bytes.length)
      buf.put(bytes)
    }

  private def readBytes(buf: ByteBuffer): Array[Byte] = {
    val len = buf.getInt()
    if (len == 0) Array.emptyByteArray
    else {
      require(len > 0 && len <= buf.remaining(), s"corrupt binary wire payload length=$len remaining=${buf.remaining()}")
      val bytes = new Array[Byte](len)
      buf.get(bytes)
      bytes
    }
  }
}
