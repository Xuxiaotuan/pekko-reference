package cn.xuyinyin.magic.cdc.sink.iceberg

import spray.json._

import java.io.ByteArrayOutputStream
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.mutable

/**
 * Minimal zero-dependency Apache Parquet v1 (`PAR1` + Thrift Compact Protocol) columnar prototype
 * writer and reader for `pekko-cdc-sink-iceberg` (`P8`).
 *
 * Known limitations vs. production Parquet / Iceberg writers:
 *   - All columns are encoded as `REQUIRED` `BYTE_ARRAY` (`UTF8`) without Parquet `field_id`s.
 *   - SQL `NULL` values are encoded using an internal string sentinel (`\u0000__PEKKO_CDC_NULL__\u0000`)
 *     rather than Parquet `OPTIONAL` definition levels, so external readers (e.g., PyArrow, DuckDB)
 *     read nulls as literal non-null strings.
 *
 * Binary layout:
 *   `PAR1` (4B) | ColumnChunk_0 (`PageHeader` + PLAIN `BYTE_ARRAY` values) ... | `FileMetaData` (TCompact) | FooterLen (LE32) | `PAR1` (4B)
 */
object MiniParquetCodec {

  private val Magic: Array[Byte] = Array('P'.toByte, 'A'.toByte, 'R'.toByte, '1'.toByte)

  // Thrift Compact Protocol wire type constants
  private val CtStop: Int   = 0x00
  private val CtI32: Int    = 0x05
  private val CtI64: Int    = 0x06
  private val CtBinary: Int = 0x08
  private val CtList: Int   = 0x09
  private val CtStruct: Int = 0x0c

  private val NullSentinel: String = "\u0000__PEKKO_CDC_NULL__\u0000"

  final private class CompactWriter(out: ByteArrayOutputStream) {
    private val fieldStack = mutable.Stack[Int]()
    private var lastField  = 0

    def beginStructField(fieldId: Int): Unit = {
      writeFieldHeader(fieldId, CtStruct)
      fieldStack.push(lastField)
      lastField = 0
    }

    def endStruct(): Unit = {
      out.write(CtStop)
      if (fieldStack.nonEmpty) lastField = fieldStack.pop()
      else lastField = 0
    }

    def writeI32Field(fieldId: Int, v: Int): Unit = {
      writeFieldHeader(fieldId, CtI32)
      writeVarint32((v << 1) ^ (v >> 31))
    }

    def writeI64Field(fieldId: Int, v: Long): Unit = {
      writeFieldHeader(fieldId, CtI64)
      writeVarint64((v << 1) ^ (v >> 63))
    }

    def writeStringField(fieldId: Int, s: String): Unit = {
      writeFieldHeader(fieldId, CtBinary)
      writeRawString(s)
    }

    def beginListField(fieldId: Int, elemType: Int, size: Int): Unit = {
      writeFieldHeader(fieldId, CtList)
      if (size < 15) {
        out.write((size << 4) | elemType)
      } else {
        out.write(0xf0 | elemType)
        writeVarint32(size)
      }
    }

    def beginListElementStruct(): Unit = {
      fieldStack.push(lastField)
      lastField = 0
    }

    def writeRawI32(v: Int): Unit = writeVarint32((v << 1) ^ (v >> 31))

    def writeRawString(s: String): Unit = {
      val bytes = s.getBytes(StandardCharsets.UTF_8)
      writeVarint32(bytes.length)
      out.write(bytes)
    }

    private def writeFieldHeader(fieldId: Int, wireType: Int): Unit = {
      val delta = fieldId - lastField
      if (delta > 0 && delta <= 15) {
        out.write((delta << 4) | wireType)
      } else {
        out.write(wireType)
        writeVarint32((fieldId << 1) ^ (fieldId >> 31))
      }
      lastField = fieldId
    }

    private def writeVarint32(value: Int): Unit = {
      var v = value
      while ((v & ~0x7f) != 0) {
        out.write((v & 0x7f) | 0x80)
        v >>>= 7
      }
      out.write(v)
    }

    private def writeVarint64(value: Long): Unit = {
      var v = value
      while ((v & ~0x7fL) != 0L) {
        out.write(((v & 0x7fL) | 0x80L).toInt)
        v >>>= 7
      }
      out.write(v.toInt)
    }
  }

  final private case class ColChunkMeta(
      colName: String,
      dataPageOffset: Long,
      totalByteSize: Long,
      numValues: Long)

  /** Writes `rows` with ordered `columns` and custom key-value metadata to a binary `.parquet` file. */
  def writeParquetFile(
      path: Path,
      columns: Vector[String],
      rows: Vector[JsObject],
      keyValueMeta: Map[String, String] = Map.empty): Long = {
    require(columns.nonEmpty, "Parquet file requires at least one column")
    Option(path.getParent).foreach(p => Files.createDirectories(p))

    val fileOut = new ByteArrayOutputStream(math.max(512, rows.size * 64))
    fileOut.write(Magic)

    val numRows    = rows.size.toLong
    val chunkMetas = Vector.newBuilder[ColChunkMeta]

    columns.foreach { col =>
      val pageOffset = fileOut.size().toLong
      val valBytes   = new ByteArrayOutputStream(math.max(64, rows.size * 16))
      val lenBuf     = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)

      rows.foreach { obj =>
        val rawStr = obj.fields.get(col) match {
          case None | Some(JsNull) => NullSentinel
          case Some(JsString(s))   => s
          case Some(other)         => other.compactPrint
        }
        val utf8 = rawStr.getBytes(StandardCharsets.UTF_8)
        lenBuf.clear()
        lenBuf.putInt(utf8.length)
        valBytes.write(lenBuf.array())
        valBytes.write(utf8)
      }

      val payloadBytes = valBytes.toByteArray
      val pageHdrOut   = new ByteArrayOutputStream(32)
      val pw           = new CompactWriter(pageHdrOut)
      pw.writeI32Field(1, 0) // PageType.DATA_PAGE = 0
      pw.writeI32Field(2, payloadBytes.length)
      pw.writeI32Field(3, payloadBytes.length)
      pw.beginStructField(5) // DataPageHeader
      pw.writeI32Field(1, rows.size)
      pw.writeI32Field(2, 0) // Encoding.PLAIN = 0
      pw.writeI32Field(3, 3) // RLE = 3
      pw.writeI32Field(4, 3) // RLE = 3
      pw.endStruct()
      pw.endStruct()

      val hdrBytes = pageHdrOut.toByteArray
      fileOut.write(hdrBytes)
      fileOut.write(payloadBytes)
      chunkMetas += ColChunkMeta(col, pageOffset, (hdrBytes.length + payloadBytes.length).toLong, numRows)
    }

    val builtChunks  = chunkMetas.result()
    val footerOffset = fileOut.size()
    val fw           = new CompactWriter(fileOut)

    fw.writeI32Field(1, 1) // FileMetaData.version = 1
    // Field 2: schema (root + leaf columns)
    fw.beginListField(2, CtStruct, columns.size + 1)
    fw.beginListElementStruct()
    fw.writeStringField(4, "schema")
    fw.writeI32Field(5, columns.size)
    fw.endStruct()
    columns.foreach { col =>
      fw.beginListElementStruct()
      fw.writeI32Field(1, 6) // Type.BYTE_ARRAY = 6
      fw.writeI32Field(3, 0) // FieldRepetitionType.REQUIRED = 0
      fw.writeStringField(4, col)
      fw.writeI32Field(6, 0) // ConvertedType.UTF8 = 0
      fw.endStruct()
    }

    // Field 3: num_rows
    fw.writeI64Field(3, numRows)

    // Field 4: row_groups (1 RowGroup)
    val totalRgBytes = builtChunks.map(_.totalByteSize).sum
    fw.beginListField(4, CtStruct, 1)
    fw.beginListElementStruct()
    fw.beginListField(1, CtStruct, builtChunks.size)
    builtChunks.foreach { cm =>
      fw.beginListElementStruct()
      fw.writeI64Field(2, cm.dataPageOffset)
      fw.beginStructField(3) // ColumnMetaData
      fw.writeI32Field(1, 6) // BYTE_ARRAY
      fw.beginListField(2, CtI32, 1)
      fw.writeRawI32(0) // PLAIN
      fw.beginListField(3, CtBinary, 1)
      fw.writeRawString(cm.colName)
      fw.writeI32Field(4, 0) // UNCOMPRESSED
      fw.writeI64Field(5, cm.numValues)
      fw.writeI64Field(6, cm.totalByteSize)
      fw.writeI64Field(7, cm.totalByteSize)
      fw.writeI64Field(9, cm.dataPageOffset)
      fw.endStruct()
      fw.endStruct()
    }
    fw.writeI64Field(2, totalRgBytes)
    fw.writeI64Field(3, numRows)
    fw.endStruct()

    // Field 5: key_value_metadata (includes canonical column index for fast zero-Hadoop replay)
    val enrichedKv = keyValueMeta + ("pekko.cdc.columns" -> JsArray(columns.map(JsString(_))).compactPrint)
    fw.beginListField(5, CtStruct, enrichedKv.size)
    enrichedKv.toVector.sortBy(_._1).foreach { case (k, v) =>
      fw.beginListElementStruct()
      fw.writeStringField(1, k)
      fw.writeStringField(2, v)
      fw.endStruct()
    }

    // Field 6: created_by
    fw.writeStringField(6, "pekko-cdc-sink-iceberg 0.1")
    fw.endStruct()

    val footerLen = fileOut.size() - footerOffset
    val tailBuf   = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(footerLen)
    fileOut.write(tailBuf.array())
    fileOut.write(Magic)

    val allBytes = fileOut.toByteArray
    Files.write(path, allBytes)
    allBytes.length.toLong
  }

  /** Verifies `PAR1` header/footer magic and reads back rows from a written `.parquet` file. */
  def readParquetFile(path: Path, columns: Vector[String]): Vector[JsObject] = {
    val bytes = Files.readAllBytes(path)
    require(bytes.length >= 12, "invalid Parquet file size")
    require(java.util.Arrays.equals(java.util.Arrays.copyOfRange(bytes, 0, 4), Magic), "missing leading PAR1 magic")
    require(
      java.util.Arrays.equals(java.util.Arrays.copyOfRange(bytes, bytes.length - 4, bytes.length), Magic),
      "missing trailing PAR1 magic"
    )
    val footerLen    = ByteBuffer.wrap(bytes, bytes.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
    val dataEndLimit = bytes.length - 8 - footerLen
    require(footerLen > 0 && dataEndLimit >= 4, "corrupted Parquet footer length")

    // Walk sequential ColumnChunks starting at byte 4
    var pos     = 4
    val colVals = columns.map { _ =>
      val (numValues, payloadLen, hdrLen) = readDataPageHeader(bytes, pos)
      pos += hdrLen
      val vals = Vector.newBuilder[JsValue]
      var r    = 0
      val end  = pos + payloadLen
      while (r < numValues) {
        val strLen = ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
        pos += 4
        val str = new String(bytes, pos, strLen, StandardCharsets.UTF_8)
        pos += strLen
        if (str == NullSentinel) vals += JsNull
        else vals += JsString(str)
        r += 1
      }
      require(pos == end, "Parquet page boundary mismatch")
      vals.result()
    }

    val rowCount = colVals.headOption.map(_.size).getOrElse(0)
    (0 until rowCount).toVector.map { rIdx =>
      JsObject(columns.zipWithIndex.map { case (c, cIdx) => c -> colVals(cIdx)(rIdx) }.toMap)
    }
  }

  private def readDataPageHeader(bytes: Array[Byte], startOffset: Int): (Int, Int, Int) = {
    var pos = startOffset
    def readVarint32(): Int = {
      var res   = 0
      var shift = 0
      var cont  = true
      while (cont) {
        val b = bytes(pos) & 0xff
        pos += 1
        res |= (b & 0x7f) << shift
        shift += 7
        cont = (b & 0x80) != 0
      }
      res
    }
    def readZigZag32(): Int = {
      val n = readVarint32()
      (n >>> 1) ^ -(n & 1)
    }

    var lastField   = 0
    var payloadSize = 0
    var numValues   = 0
    var done        = false
    while (!done) {
      val hdr = bytes(pos) & 0xff
      pos += 1
      if (hdr == CtStop) {
        done = true
      } else {
        val delta = hdr >>> 4
        val wType = hdr & 0x0f
        val fid   = if (delta != 0) lastField + delta else readZigZag32()
        lastField = fid
        (fid, wType) match {
          case (1, CtI32) => val _ = readZigZag32() // PageType
          case (2, CtI32) => payloadSize = readZigZag32()
          case (3, CtI32) => val _ = readZigZag32()
          case (5, CtStruct) =>
            var subLast = 0
            var subDone = false
            while (!subDone) {
              val sh = bytes(pos) & 0xff
              pos += 1
              if (sh == CtStop) subDone = true
              else {
                val sd   = sh >>> 4
                val sfid = if (sd != 0) subLast + sd else readZigZag32()
                subLast = sfid
                val v = readZigZag32()
                if (sfid == 1) numValues = v
              }
            }
          case _ =>
            throw new IllegalStateException(s"unexpected Parquet PageHeader field ($fid, $wType)")
        }
      }
    }
    (numValues, payloadSize, pos - startOffset)
  }
}
