package cn.xuyinyin.magic.cdc.sharedlog.codec

import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup

import java.nio.charset.StandardCharsets.UTF_8

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, DataInputStream, DataOutputStream}
import java.util.Base64
import java.util.zip.{Deflater, DeflaterOutputStream, Inflater, InflaterInputStream}

/**
 * Binary and storage payload codec for CDC event groups:
 *   1. Transparent fast-zlib (`Z1:` Base64) compression for `GROUP` frames in `pekko_capture_log`,
 *      reducing MySQL network and InnoDB page I/O while preserving logical canonical JSON digests.
 *   2. Compact Deflate-compressed binary wire framing (`packPushBatch` / `unpackPushBatch`)
 *      for Capture-to-Worker Artery TCP pushes without intermediate JSON reparsing.
 */
object CapturePayloadCodec {

  private val Prefix          = "Z1:"
  private val MinCompressSize = 1024
  private val PushV2Magic     = -2
  private val PushMinDeflate  = 2048

  private val DeflaterLocal: ThreadLocal[Deflater] =
    ThreadLocal.withInitial(() => new Deflater(Deflater.BEST_SPEED))

  private val InflaterLocal: ThreadLocal[Inflater] =
    ThreadLocal.withInitial(() => new Inflater())

  def encodeStoredPayload(kind: String, logicalPayload: String): String = {
    if (kind != "GROUP" || logicalPayload.length < MinCompressSize) logicalPayload
    else {
      val raw        = logicalPayload.getBytes(UTF_8)
      val compressed = deflateBytes(raw)
      val encoded    = Prefix + Base64.getEncoder.encodeToString(compressed)
      if (encoded.length + 16 < logicalPayload.length) encoded else logicalPayload
    }
  }

  def decodeStoredPayload(storedPayload: String): String = {
    if (storedPayload == null || !storedPayload.startsWith(Prefix)) storedPayload
    else {
      val compressed = Base64.getDecoder.decode(storedPayload.substring(Prefix.length))
      new String(inflateBytes(compressed), UTF_8)
    }
  }

  def packPushBatch(groups: Vector[PushedCaptureGroup]): Array[Byte] = {
    if (groups.isEmpty) return Array.emptyByteArray
    val h       = groups.head
    val uniform = groups.forall(g =>
      g.subscriptionId == h.subscriptionId && g.table == h.table && g.schemaId == h.schemaId &&
        g.prebound == h.prebound && g.traceparent == h.traceparent)

    val rawOut = new ByteArrayOutputStream(math.max(256, groups.size * 128))
    val dos    = new DataOutputStream(rawOut)
    try {
      if (uniform) {
        dos.writeInt(PushV2Magic)
        dos.writeInt(groups.size)
        dos.writeUTF(h.subscriptionId)
        dos.writeUTF(h.table)
        dos.writeUTF(h.schemaId)
        dos.writeBoolean(h.prebound)
        dos.writeUTF(h.traceparent.getOrElse(""))
        groups.foreach { g =>
          dos.writeLong(g.sequence)
          dos.writeLong(g.prevSubscriptionSeq)
          val bytes = g.payload.getBytes(UTF_8)
          dos.writeInt(bytes.length)
          dos.write(bytes)
        }
      } else {
        dos.writeInt(groups.size)
        groups.foreach { g =>
          dos.writeUTF(g.subscriptionId)
          dos.writeUTF(g.table)
          dos.writeUTF(g.schemaId)
          dos.writeLong(g.sequence)
          dos.writeLong(g.prevSubscriptionSeq)
          dos.writeBoolean(g.prebound)
          dos.writeUTF(g.traceparent.getOrElse(""))
          val bytes = g.payload.getBytes(UTF_8)
          dos.writeInt(bytes.length)
          dos.write(bytes)
        }
      }
    } finally dos.close()

    val rawBytes = rawOut.toByteArray
    if (uniform && rawBytes.length < PushMinDeflate) {
      // Uncompressed V2 fast envelope: prefix byte 0x00 + raw payload (avoids Deflate overhead on small batches)
      val out = new Array[Byte](1 + rawBytes.length)
      out(0) = 0.toByte
      System.arraycopy(rawBytes, 0, out, 1, rawBytes.length)
      out
    } else {
      val deflated = deflateBytes(rawBytes)
      val out      = new Array[Byte](1 + deflated.length)
      out(0) = 1.toByte
      System.arraycopy(deflated, 0, out, 1, deflated.length)
      out
    }
  }

  def unpackPushBatch(compressedBytes: Array[Byte]): Vector[PushedCaptureGroup] = {
    if (compressedBytes == null || compressedBytes.isEmpty) Vector.empty
    else {
      // Detect V2 envelope (leading byte 0x00 = raw, 0x01 = deflated) vs legacy V1 zlib header (0x78)
      val rawBytes: Array[Byte] =
        if (compressedBytes(0) == 0.toByte) {
          java.util.Arrays.copyOfRange(compressedBytes, 1, compressedBytes.length)
        } else if (compressedBytes(0) == 1.toByte) {
          inflateBytes(java.util.Arrays.copyOfRange(compressedBytes, 1, compressedBytes.length))
        } else {
          inflateBytes(compressedBytes)
        }

      val dis = new DataInputStream(new ByteArrayInputStream(rawBytes))
      try {
        val firstInt = dis.readInt()
        if (firstInt == PushV2Magic) {
          val n        = dis.readInt()
          val subId    = dis.readUTF()
          val table    = dis.readUTF()
          val schemaId = dis.readUTF()
          val prebound = dis.readBoolean()
          val rawTp    = dis.readUTF()
          val tpOpt    = if (rawTp.nonEmpty) Some(rawTp) else None
          val out      = Vector.newBuilder[PushedCaptureGroup]
          out.sizeHint(n)
          var i = 0
          while (i < n) {
            val seq     = dis.readLong()
            val prevSeq = dis.readLong()
            val len     = dis.readInt()
            val buf     = new Array[Byte](len)
            dis.readFully(buf)
            out += PushedCaptureGroup(subId, table, schemaId, seq, prevSeq, new String(buf, UTF_8), prebound, tpOpt)
            i += 1
          }
          out.result()
        } else {
          val n   = firstInt
          val out = Vector.newBuilder[PushedCaptureGroup]
          out.sizeHint(n)
          var i = 0
          while (i < n) {
            val subId    = dis.readUTF()
            val table    = dis.readUTF()
            val schemaId = dis.readUTF()
            val seq      = dis.readLong()
            val prevSeq  = dis.readLong()
            val prebound = dis.readBoolean()
            val rawTp    = dis.readUTF()
            val tpOpt    = if (rawTp.nonEmpty) Some(rawTp) else None
            val len      = dis.readInt()
            val buf      = new Array[Byte](len)
            dis.readFully(buf)
            out += PushedCaptureGroup(subId, table, schemaId, seq, prevSeq, new String(buf, UTF_8), prebound, tpOpt)
            i += 1
          }
          out.result()
        }
      } finally dis.close()
    }
  }

  private def deflateBytes(raw: Array[Byte]): Array[Byte] = {
    val deflater = DeflaterLocal.get()
    deflater.reset()
    val baos = new ByteArrayOutputStream(raw.length / 2 + 32)
    val dos  = new DeflaterOutputStream(baos, deflater)
    try dos.write(raw)
    finally dos.close()
    deflater.reset()
    baos.toByteArray
  }

  private def inflateBytes(compressed: Array[Byte]): Array[Byte] = {
    val inflater = InflaterLocal.get()
    inflater.reset()
    val bais = new ByteArrayInputStream(compressed)
    val iis  = new InflaterInputStream(bais, inflater)
    try iis.readAllBytes()
    finally {
      iis.close()
      inflater.reset()
    }
  }
}
