package cn.xuyinyin.magic.cdc.worker.sink.mysql

import scala.util.control.NonFatal

import spray.json._

import java.math.RoundingMode
import java.sql.{PreparedStatement, Timestamp, Types}
import java.time.{Instant, LocalDate, LocalDateTime, LocalTime, OffsetDateTime, OffsetTime}
import java.util.{Base64, Calendar, Locale, TimeZone}

sealed private[cdc] trait BoundValue {
  def jdbcType: Int
  def value: Any
}

final private[cdc] case class NullValue(jdbcType: Int) extends BoundValue {
  val value: Any = null
}
final private[cdc] case class IntegralValue(jdbcType: Int, value: Any) extends BoundValue
final private[cdc] case class InstantValue(value: Instant) extends BoundValue {
  val jdbcType: Int = Types.TIMESTAMP
}
final private[cdc] case class ObjectValue(jdbcType: Int, value: Any)         extends BoundValue
final private[cdc] case class BinaryValue(jdbcType: Int, value: Array[Byte]) extends BoundValue

sealed private[cdc] trait PlannedEvent
final private[cdc] case class Upsert(values: Vector[(TargetColumn, BoundValue)]) extends PlannedEvent
final private[cdc] case class Delete(keys: Vector[BoundValue])                   extends PlannedEvent

/**
 * Lossless JSON-to-JDBC value decoding, precision validation, and `PreparedStatement` parameter binding.
 */
private[cdc] object MySQLRowValueBinder {

  private val UtcTimeZone       = TimeZone.getTimeZone("UTC")
  private val TenPowers         = Array(1, 10, 100, 1000, 10000, 100000, 1000000, 10000000, 100000000, 1000000000)
  private val MaxUnsignedTiny   = new java.math.BigDecimal("255")
  private val MaxUnsignedSmall  = new java.math.BigDecimal("65535")
  private val MaxUnsignedMedium = new java.math.BigDecimal("16777215")
  private val MaxUnsignedInt    = new java.math.BigDecimal("4294967295")
  private val MaxUnsignedBigInt = new java.math.BigDecimal("18446744073709551615")

  def bindValue(column: TargetColumn, value: JsValue): BoundValue =
    if (value == JsNull) {
      if (!column.nullable) throw new IllegalStateException(s"target column ${column.name} does not allow null")
      NullValue(column.jdbcType)
    } else if (column.typeName.equalsIgnoreCase("JSON")) {
      ObjectValue(Types.VARCHAR, string(value, column))
    } else {
      column.jdbcType match {
        case Types.BOOLEAN | Types.BIT =>
          // `BIT(1)` is a boolean and the capture encodes it as one. `BIT(n>1)` is a bitmap: the capture encodes
          // it as base64 of the big-endian bytes (Debezium `io.debezium.data.Bits`), and MySQL reports both
          // widths with the same JDBC type, so the width has to come from `COLUMN_SIZE`. Requiring a boolean
          // here rejected every incremental change to a multi-bit column with "cannot be converted losslessly",
          // which parked the table: the snapshot path was fixed but the tail was not, so a `BIT(8)` table
          // bootstrapped and then silently stopped applying rows.
          val width = if (column.jdbcType == Types.BIT) math.max(1, column.size) else 1
          if (width > 1) multiBitValue(value, column, width)
          else
            value match {
              case JsBoolean(v) => ObjectValue(column.jdbcType, Boolean.box(v))
              case _            => conversion(column)
            }

        case Types.TINYINT | Types.SMALLINT | Types.INTEGER | Types.BIGINT
            if column.typeName.toUpperCase(Locale.ROOT).contains("UNSIGNED") =>
          val raw = value match {
            case JsNumber(n) if n.isWhole && n >= 0 => n.bigDecimal
            case JsString(text)                     => parseDecimal(text, column)
            case _                                  => conversion(column)
          }
          val whole =
            try raw.setScale(0, RoundingMode.UNNECESSARY)
            catch { case _: ArithmeticException => conversion(column) }
          val upperBound = column.jdbcType match {
            case Types.TINYINT  => MaxUnsignedTiny
            case Types.SMALLINT => MaxUnsignedSmall
            case Types.INTEGER =>
              if (column.typeName.toUpperCase(Locale.ROOT).startsWith("MEDIUMINT")) MaxUnsignedMedium
              else MaxUnsignedInt
            case _ => MaxUnsignedBigInt
          }
          if (whole.signum() < 0 || whole.compareTo(upperBound) > 0) conversion(column)
          ObjectValue(Types.NUMERIC, whole)

        case Types.TINYINT =>
          val n = exactLong(value, column)
          if (n < Byte.MinValue || n > Byte.MaxValue) conversion(column)
          IntegralValue(column.jdbcType, n.toByte)

        case Types.SMALLINT =>
          val n = exactLong(value, column)
          if (n < Short.MinValue || n > Short.MaxValue) conversion(column)
          IntegralValue(column.jdbcType, n.toShort)

        case Types.INTEGER =>
          val n = exactLong(value, column)
          if (n < Int.MinValue || n > Int.MaxValue) conversion(column)
          IntegralValue(column.jdbcType, n.toInt)

        case Types.BIGINT =>
          IntegralValue(column.jdbcType, exactLong(value, column))

        case Types.NUMERIC | Types.DECIMAL =>
          val decimal = value match {
            case JsString(text) => parseDecimal(text, column)
            case JsNumber(n)    => n.bigDecimal
            case _              => conversion(column)
          }
          val scaled =
            try decimal.setScale(column.scale, RoundingMode.UNNECESSARY)
            catch { case _: ArithmeticException => conversion(column) }
          if (column.size > 0 && scaled.precision() > column.size) conversion(column)
          ObjectValue(column.jdbcType, scaled)

        case Types.REAL =>
          val original  = jsonNumber(value, column)
          val converted = original.toFloat
          if (!java.lang.Float.isFinite(converted) || BigDecimal.decimal(converted) != original) conversion(column)
          ObjectValue(column.jdbcType, Float.box(converted))

        case Types.FLOAT | Types.DOUBLE =>
          val original  = jsonNumber(value, column)
          val converted = original.toDouble
          if (!java.lang.Double.isFinite(converted) || BigDecimal.decimal(converted) != original) conversion(column)
          ObjectValue(column.jdbcType, Double.box(converted))

        case Types.CHAR | Types.VARCHAR | Types.LONGVARCHAR | Types.NCHAR | Types.NVARCHAR | Types.LONGNVARCHAR =>
          val text = string(value, column)
          if (column.size > 0 && text.length > column.size) conversion(column)
          ObjectValue(column.jdbcType, text)

        case Types.BINARY | Types.VARBINARY | Types.LONGVARBINARY | Types.BLOB =>
          val bytes =
            try Base64.getDecoder.decode(string(value, column))
            catch { case NonFatal(_) => conversion(column) }
          val isBlob = column.typeName.toUpperCase(Locale.ROOT).contains("BLOB")
          if (!isBlob && column.size > 0 && bytes.length > column.size) conversion(column)
          BinaryValue(column.jdbcType, bytes)

        case Types.DATE =>
          ObjectValue(column.jdbcType, java.sql.Date.valueOf(parseDate(string(value, column), column)))

        case Types.TIME =>
          val time = parseTime(string(value, column), column)
          requireFractionalPrecision(time.getNano, column)
          ObjectValue(column.jdbcType, time)

        case Types.TIME_WITH_TIMEZONE =>
          val time = parseOffsetTime(string(value, column), column)
          requireFractionalPrecision(time.getNano, column)
          ObjectValue(column.jdbcType, time)

        case Types.TIMESTAMP =>
          parseTimestamp(string(value, column), column)

        case Types.TIMESTAMP_WITH_TIMEZONE =>
          ObjectValue(column.jdbcType, parseOffsetTimestamp(string(value, column), column))

        case Types.OTHER if column.typeName.equalsIgnoreCase("JSON") =>
          ObjectValue(column.jdbcType, string(value, column))

        case _ =>
          throw new IllegalStateException(s"unsupported target column type ${column.name}: ${column.typeName}")
      }
    }

  def setParameter(statement: PreparedStatement, index: Int, value: BoundValue): Unit = value match {
    case NullValue(jdbcType)                     => statement.setNull(index, jdbcType)
    case IntegralValue(Types.TINYINT, v: Byte)   => statement.setByte(index, v)
    case IntegralValue(Types.SMALLINT, v: Short) => statement.setShort(index, v)
    case IntegralValue(Types.INTEGER, v: Int)    => statement.setInt(index, v)
    case IntegralValue(Types.BIGINT, v: Long)    => statement.setLong(index, v)
    case InstantValue(v)       => statement.setTimestamp(index, Timestamp.from(v), Calendar.getInstance(UtcTimeZone))
    case BinaryValue(_, bytes) => statement.setBytes(index, bytes)
    case ObjectValue(Types.VARCHAR, s: String) => statement.setString(index, s)
    case ObjectValue(jdbcType, v)              => statement.setObject(index, v, jdbcType)
    case other                                 => statement.setObject(index, other.value, other.jdbcType)
  }

  /**
   * Decodes one `BIT(n>1)` value without dropping bits.
   *
   * The capture encodes a bitmap as base64 of its big-endian bytes, so `BIT(8)=9` arrives as `"CQ=="`. A whole
   * number is accepted as well because the type may also be produced without a connector (tests, or a future
   * reader), and it is the natural way to write a bitmap by hand. Both forms are checked against the declared
   * width: a byte string longer than `ceil(width/8)` or a number with a set bit above `width` is a conversion
   * failure, never a truncation - silently masking the value would make the target disagree with the source
   * while the ledger recorded the batch as applied.
   */
  private def multiBitValue(value: JsValue, column: TargetColumn, width: Int): BoundValue = {
    val byteWidth = (width + 7) / 8
    val decoded = value match {
      case JsString(text) => try Base64.getDecoder.decode(text) catch { case NonFatal(_) => conversion(column) }
      case JsNumber(n) if n.isWhole && n >= 0 =>
        val whole = n.toBigIntExact.getOrElse(conversion(column))
        if (whole.bitLength > width) conversion(column)
        val raw     = whole.toByteArray
        val trimmed = if (raw.length > 1 && raw(0) == 0.toByte) raw.drop(1) else raw
        trimmed
      case _ => conversion(column)
    }
    if (decoded.length > byteWidth) conversion(column)
    val bytes =
      if (decoded.length == byteWidth) decoded
      else Array.fill(byteWidth - decoded.length)(0.toByte) ++ decoded
    val unusedHighBits = width % 8
    if (unusedHighBits != 0 && ((bytes(0) & 0xff) >> unusedHighBits) != 0) conversion(column)
    BinaryValue(column.jdbcType, bytes)
  }

  private def exactLong(value: JsValue, column: TargetColumn): Long = value match {
    case JsNumber(n) if n.isWhole && n.isValidLong => n.toLong
    case _                                         => conversion(column)
  }

  private def jsonNumber(value: JsValue, column: TargetColumn): BigDecimal = value match {
    case JsNumber(n) => n
    case _           => conversion(column)
  }

  private def parseDecimal(value: String, column: TargetColumn): java.math.BigDecimal =
    try new java.math.BigDecimal(value)
    catch { case _: NumberFormatException => conversion(column) }

  private def string(value: JsValue, column: TargetColumn): String = value match {
    case JsString(text) => text
    case _              => conversion(column)
  }

  private def parseDate(value: String, column: TargetColumn): LocalDate =
    try LocalDate.parse(value)
    catch { case NonFatal(_) => conversion(column) }

  private def parseTime(value: String, column: TargetColumn): LocalTime =
    try LocalTime.parse(value)
    catch { case NonFatal(_) => conversion(column) }

  private def parseOffsetTime(value: String, column: TargetColumn): OffsetTime =
    try OffsetTime.parse(value)
    catch { case NonFatal(_) => conversion(column) }

  private def normalizeIsoTemporal(raw: String): String = {
    val trimmed = raw.trim
    val withT =
      if (trimmed.length >= 19 && trimmed.charAt(10) == ' ')
        trimmed.substring(0, 10) + "T" + trimmed.substring(11)
      else trimmed
    // Normalize PostgreSQL short timezone offset `+00` / `-05` to ISO `+00:00` / `-05:00`
    if (withT.matches(".*[+-]\\d{2}$")) withT + ":00"
    else withT
  }

  private def parseTimestamp(value: String, column: TargetColumn): BoundValue = {
    val norm = normalizeIsoTemporal(value)
    try InstantValue(Instant.parse(norm))
    catch {
      case NonFatal(_) =>
        try InstantValue(OffsetDateTime.parse(norm).toInstant)
        catch {
          case NonFatal(_) =>
            try ObjectValue(column.jdbcType, LocalDateTime.parse(norm))
            catch { case NonFatal(_) => conversion(column) }
        }
    }
  }

  private def parseOffsetTimestamp(value: String, column: TargetColumn): OffsetDateTime =
    try OffsetDateTime.parse(normalizeIsoTemporal(value))
    catch { case NonFatal(_) => conversion(column) }

  private def requireFractionalPrecision(nanos: Int, column: TargetColumn): Unit = {
    if (column.scale < 0 || column.scale > 9) {
      throw new IllegalStateException(
        s"target column ${column.name} has unsupported fractional precision ${column.scale}")
    }
    val quantum = TenPowers(9 - column.scale)
    if (nanos % quantum != 0) conversion(column)
  }

  private def conversion(column: TargetColumn): Nothing =
    throw new IllegalStateException(s"CDC value cannot be converted losslessly for target column ${column.name}")
}
