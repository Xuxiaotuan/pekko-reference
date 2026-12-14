package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.util.zip.{CRC32C, Deflater, DeflaterOutputStream, Inflater, InflaterInputStream}

/**
 * Binary frame codec and 4 KB per-segment Bloom Filter for C2 (`PekkoWalSharedLogBackend`).
 *
 * Wire / on-disk frame format (zero Base64 overhead):
 * {{{
 *   [64-byte Big-Endian Header]
 *     0..1   : magic           = 0x5057 ("PW")
 *     2      : version         = 1
 *     3      : kindCode        (1=GROUP, 2=ACK, 3=BARRIER, 4=SCHEMA, 5=PROFILE, 6=OTHER)
 *     4..5   : flags           (bit 0 = Z1 raw Deflate payload)
 *     6..7   : reserved        = 0
 *     8..15  : epoch           (Long)
 *     16..23 : seq             (Long)
 *     24..31 : prevSubSeq      (Long)
 *     32..39 : subIdHash       (64-bit FNV-1a)
 *     40..47 : schemaIdHash    (64-bit FNV-1a)
 *     48..51 : bodyLen         (Int)
 *     52..55 : crc32c          (Int, hardware-accelerated CRC32C over body bytes)
 *     56..63 : sourceKeyPrefix (Long)
 *   [Variable Body (`bodyLen` bytes)]
 *     subscriptionId | table | sourceKey | schemaId | digest | pointJson | resumeJson | payloadBytes
 * }}}
 */
object PekkoWalFrameCodec {

  val Magic: Short     = 0x5057.toShort
  val Version: Byte    = 1.toByte
  val HeaderSize: Int  = 64
  val FlagDeflate: Int = 1

  private val MinCompressBytes = 512

  private val DeflaterLocal: ThreadLocal[Deflater] =
    ThreadLocal.withInitial(() => new Deflater(Deflater.BEST_SPEED))

  private val InflaterLocal: ThreadLocal[Inflater] =
    ThreadLocal.withInitial(() => new Inflater())

  final case class DecodedHeader(
      kindCode: Byte,
      flags: Int,
      epoch: Long,
      seq: Long,
      prevSubSeq: Long,
      subIdHash: Long,
      schemaIdHash: Long,
      bodyLen: Int,
      crc32c: Int,
      sourceKeyPrefix: Long)

  def kindToCode(kind: String): Byte = kind match {
    case "GROUP"   => 1.toByte
    case "ACK"     => 2.toByte
    case "BARRIER" => 3.toByte
    case "SCHEMA"  => 4.toByte
    case "PROFILE" => 5.toByte
    case _         => 6.toByte
  }

  def codeToKind(code: Byte): String = code match {
    case 1 => "GROUP"
    case 2 => "ACK"
    case 3 => "BARRIER"
    case 4 => "SCHEMA"
    case 5 => "PROFILE"
    case _ => "OTHER"
  }

  def isControlKind(kind: String): Boolean =
    kind == "PROFILE" || kind == "SCHEMA" || kind == "SCHEMA_DROP" || kind == "BARRIER" || kind == "B_INTENT"

  /** 64-bit FNV-1a hash for compact Bloom Filter & `.subidx` indexing. */
  def hash64(value: String): Long = {
    var h = 0xcbf29ce484222325L
    if (value != null) {
      var i = 0
      val n = value.length
      while (i < n) {
        h ^= (value.charAt(i) & 0xff).toLong
        h *= 0x100000001b3L
        i += 1
      }
    }
    h
  }

  def encodeFrame(frame: SharedLogFrame): Array[Byte] = {
    val subBytes     = utf8(frame.subscriptionId)
    val tableBytes   = utf8(frame.table)
    val skBytes      = utf8(frame.sourceKey)
    val schemaBytes  = utf8(frame.schemaId)
    val digestBytes  = utf8(frame.digest)
    val pointBytes   = utf8(frame.pointJson.getOrElse(""))
    val resumeBytes  = utf8(frame.resumeJson.getOrElse(""))
    val rawPayload   = utf8(frame.payload)
    val (flags, payloadBytes) =
      if (frame.kind == "GROUP" && rawPayload.length >= MinCompressBytes) {
        val deflated = deflate(rawPayload)
        if (deflated.length + 16 < rawPayload.length) (FlagDeflate, deflated)
        else (0, rawPayload)
      } else (0, rawPayload)

    val bodyLen =
      2 + subBytes.length +
      2 + tableBytes.length +
      2 + skBytes.length +
      2 + schemaBytes.length +
      2 + digestBytes.length +
      2 + pointBytes.length +
      2 + resumeBytes.length +
      4 + payloadBytes.length

    val out = new Array[Byte](HeaderSize + bodyLen)
    val buf = ByteBuffer.wrap(out)

    // Write body first starting at HeaderSize so we can compute CRC32C cleanly.
    buf.position(HeaderSize)
    putShortBytes(buf, subBytes)
    putShortBytes(buf, tableBytes)
    putShortBytes(buf, skBytes)
    putShortBytes(buf, schemaBytes)
    putShortBytes(buf, digestBytes)
    putShortBytes(buf, pointBytes)
    putShortBytes(buf, resumeBytes)
    buf.putInt(payloadBytes.length)
    buf.put(payloadBytes)

    val crc = new CRC32C()
    crc.update(out, HeaderSize, bodyLen)
    val crcValue = crc.getValue.toInt

    // Fill 64-byte header at offset 0.
    buf.position(0)
    buf.putShort(Magic)
    buf.put(Version)
    buf.put(kindToCode(frame.kind))
    buf.putShort(flags.toShort)
    buf.putShort(0.toShort)
    buf.putLong(frame.epoch)
    buf.putLong(frame.seq)
    buf.putLong(frame.prevSubscriptionSeq)
    buf.putLong(hash64(frame.subscriptionId))
    buf.putLong(hash64(frame.schemaId))
    buf.putInt(bodyLen)
    buf.putInt(crcValue)
    buf.putLong(hash64(frame.sourceKey))
    out
  }

  def decodeHeader(headerBytes: Array[Byte], offset: Int = 0): DecodedHeader = {
    require(headerBytes.length - offset >= HeaderSize, "truncated WAL frame header")
    val buf   = ByteBuffer.wrap(headerBytes, offset, HeaderSize)
    val magic = buf.getShort()
    require(magic == Magic, s"corrupted WAL magic: 0x${Integer.toHexString(magic & 0xffff)}")
    val ver = buf.get()
    require(ver == Version, s"unsupported WAL frame version: $ver")
    val kindCode        = buf.get()
    val flags           = buf.getShort() & 0xffff
    val _               = buf.getShort()
    val epoch           = buf.getLong()
    val seq             = buf.getLong()
    val prevSubSeq      = buf.getLong()
    val subIdHash       = buf.getLong()
    val schemaIdHash    = buf.getLong()
    val bodyLen         = buf.getInt()
    val crc32c          = buf.getInt()
    val sourceKeyPrefix = buf.getLong()
    require(bodyLen >= 0 && bodyLen <= 64 * 1024 * 1024, s"invalid WAL body length: $bodyLen")
    DecodedHeader(kindCode, flags, epoch, seq, prevSubSeq, subIdHash, schemaIdHash, bodyLen, crc32c, sourceKeyPrefix)
  }

  def decodeBody(header: DecodedHeader, bodyBytes: Array[Byte], offset: Int = 0): SharedLogFrame = {
    require(bodyBytes.length - offset >= header.bodyLen, "truncated WAL frame body")
    val crc = new CRC32C()
    crc.update(bodyBytes, offset, header.bodyLen)
    require(crc.getValue.toInt == header.crc32c, s"WAL frame CRC32C mismatch at seq=${header.seq}")

    val buf         = ByteBuffer.wrap(bodyBytes, offset, header.bodyLen)
    val subId       = getShortUtf8(buf)
    val table       = getShortUtf8(buf)
    val sourceKey   = getShortUtf8(buf)
    val schemaId    = getShortUtf8(buf)
    val digest      = getShortUtf8(buf)
    val pointRaw    = getShortUtf8(buf)
    val resumeRaw   = getShortUtf8(buf)
    val payloadLen  = buf.getInt()
    val payloadRaw  = new Array[Byte](payloadLen)
    buf.get(payloadRaw)
    val payloadStr =
      if ((header.flags & FlagDeflate) != 0) new String(inflate(payloadRaw), UTF_8)
      else new String(payloadRaw, UTF_8)

    SharedLogFrame(
      seq = header.seq,
      epoch = header.epoch,
      kind = codeToKind(header.kindCode),
      table = table,
      subscriptionId = subId,
      schemaId = schemaId,
      prevSubscriptionSeq = header.prevSubSeq,
      sourceKey = sourceKey,
      digest = digest,
      payload = payloadStr,
      pointJson = if (pointRaw.nonEmpty) Some(pointRaw) else None,
      resumeJson = if (resumeRaw.nonEmpty) Some(resumeRaw) else None
    )
  }

  def encodeBatchBytes(frames: Vector[SharedLogFrame]): Array[Byte] = {
    val encoded   = frames.map(encodeFrame)
    val totalSize = encoded.iterator.map(_.length).sum
    val out       = new Array[Byte](totalSize)
    var pos       = 0
    encoded.foreach { arr =>
      System.arraycopy(arr, 0, out, pos, arr.length)
      pos += arr.length
    }
    out
  }

  def decodeBatchBytes(raw: Array[Byte]): Vector[SharedLogFrame] = {
    val out = Vector.newBuilder[SharedLogFrame]
    var pos = 0
    while (pos < raw.length) {
      val header = decodeHeader(raw, pos)
      pos += HeaderSize
      out += decodeBody(header, raw, pos)
      pos += header.bodyLen
    }
    out.result()
  }

  private def utf8(s: String): Array[Byte] =
    if (s == null || s.isEmpty) Array.emptyByteArray else s.getBytes(UTF_8)

  private def putShortBytes(buf: ByteBuffer, bytes: Array[Byte]): Unit = {
    require(bytes.length <= 65535, s"metadata string too large: ${bytes.length}")
    buf.putShort(bytes.length.toShort)
    if (bytes.nonEmpty) buf.put(bytes)
  }

  private def getShortUtf8(buf: ByteBuffer): String = {
    val len = buf.getShort() & 0xffff
    if (len == 0) ""
    else {
      val arr = new Array[Byte](len)
      buf.get(arr)
      new String(arr, UTF_8)
    }
  }

  private def deflate(raw: Array[Byte]): Array[Byte] = {
    val d = DeflaterLocal.get()
    d.reset()
    val baos = new ByteArrayOutputStream(raw.length / 2 + 32)
    val dos  = new DeflaterOutputStream(baos, d)
    try dos.write(raw)
    finally dos.close()
    d.reset()
    baos.toByteArray
  }

  private def inflate(compressed: Array[Byte]): Array[Byte] = {
    val inf = InflaterLocal.get()
    inf.reset()
    val iis = new InflaterInputStream(new ByteArrayInputStream(compressed), inf)
    try iis.readAllBytes()
    finally {
      iis.close()
      inf.reset()
    }
  }
}

/**
 * Fixed 4,096-byte (32,768-bit) per-segment Bloom Filter enabling $O(1)$ zero-disk-I/O skipping
 * of historical WAL segments that do not contain a lagging table's `subscriptionId`.
 */
final class SegmentBloomFilter private (private val bits: Array[Byte]) {
  require(bits.length == SegmentBloomFilter.SizeBytes, "BloomFilter must be exactly 4096 bytes")

  def add(subIdHash: Long): Unit = {
    val h1 = (subIdHash & 0xffffffffL).toInt
    val h2 = ((subIdHash >>> 32) & 0xffffffffL).toInt
    var k  = 0
    while (k < 3) {
      val bit = Math.floorMod(h1 + k * h2, SegmentBloomFilter.NumBits)
      bits(bit >>> 3) = (bits(bit >>> 3) | (1 << (bit & 7))).toByte
      k += 1
    }
  }

  def mightContain(subIdHash: Long): Boolean = {
    val h1 = (subIdHash & 0xffffffffL).toInt
    val h2 = ((subIdHash >>> 32) & 0xffffffffL).toInt
    var k  = 0
    while (k < 3) {
      val bit = Math.floorMod(h1 + k * h2, SegmentBloomFilter.NumBits)
      if ((bits(bit >>> 3) & (1 << (bit & 7))) == 0) return false
      k += 1
    }
    true
  }

  def toBytes: Array[Byte] = bits.clone()
}

object SegmentBloomFilter {
  val SizeBytes: Int = 4096
  val NumBits: Int   = SizeBytes * 8

  def empty(): SegmentBloomFilter            = new SegmentBloomFilter(new Array[Byte](SizeBytes))
  def fromBytes(b: Array[Byte]): SegmentBloomFilter = new SegmentBloomFilter(b.clone())
}
