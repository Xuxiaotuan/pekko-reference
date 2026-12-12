package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup

import java.sql.{Date, PreparedStatement, ResultSet, Timestamp, Types}
import java.time.{Instant, LocalDate, LocalDateTime, LocalTime}
import java.util.{Base64, Calendar, Locale, TimeZone}
import spray.json._
import scala.util.control.NonFatal

/**
 * V4 Production Row Codec supporting:
 *   - Signed & UNSIGNED integral types (`TINYINT`..`BIGINT UNSIGNED` via exact `BigDecimal`)
 *   - Exact & floating numerics (`DECIMAL`, `NUMERIC`, `FLOAT`, `DOUBLE`, `REAL`)
 *   - Strings, `TEXT`/`LONGTEXT`/`CLOB`, and `JSON`
 *   - Temporal types (`DATETIME`, `TIMESTAMP`, `DATE`, `TIME`)
 *   - Binary / `BLOB` types (lossless Base64 encoding)
 *   - Single integral PK, single string (`VARCHAR`/`CHAR`) PK, AND multi-column composite PKs!
 */
final class BootstrapRowCodec(val schema: String) {
  private val fields      = schema.parseJson.asJsObject.fields
  private val descriptors = fields("columns").asInstanceOf[JsArray].elements.map(_.asJsObject).toVector
  require(
    descriptors.forall(c => !c.fields.get("generated").contains(JsBoolean(true))),
    "bootstrap forbids virtual/stored generated columns")

  val columns: Vector[(String, Int)] = descriptors.map { c =>
    val f = c.fields
    f("name").asInstanceOf[JsString].value -> f("jdbcType").asInstanceOf[JsNumber].value.toInt
  }

  private val typeNamesByCol: Map[String, String] = descriptors.map { c =>
    val f  = c.fields
    val n  = f("name").asInstanceOf[JsString].value
    val tn = f.get("typeName").collect { case JsString(v) => v.toUpperCase(Locale.ROOT) }.getOrElse("")
    n -> tn
  }.toMap

  val primaryKeyColumns: Vector[String] = {
    val pks = fields("primaryKeyColumnNames")
      .asInstanceOf[JsArray]
      .elements
      .collect { case JsString(s) if s.nonEmpty => s }
      .toVector
    require(pks.nonEmpty, "bootstrap requires at least one primary key column")
    pks
  }

  /** Backward-compatible accessor returning the leading primary key column. */
  val primaryKey: String = primaryKeyColumns.head

  private val integers = Set(Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT)
  private val floats   = Set(Types.FLOAT, Types.DOUBLE, Types.REAL)
  private val strings =
    Set(Types.VARCHAR, Types.CHAR, Types.LONGVARCHAR, Types.NVARCHAR, Types.NCHAR, Types.LONGNVARCHAR, Types.CLOB)
  private val binaries  = Set(Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB)
  private val temporals = Set(Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE, Types.DATE, Types.TIME)

  private val colTypeMap: Map[String, Int] = columns.toMap

  require(
    primaryKeyColumns.forall { pk =>
      colTypeMap
        .get(pk)
        .exists(t => integers.contains(t) || strings.contains(t) || t == Types.DECIMAL || t == Types.NUMERIC)
    },
    "bootstrap primary key columns must be integral, decimal, or character types")

  def integralPrimaryKey: Boolean = primaryKeyColumns.forall(pk => integers(colTypeMap(pk)))

  private def isJsonColumn(colName: String, jdbcType: Int): Boolean =
    jdbcType == Types.OTHER && typeNamesByCol.get(colName).contains("JSON")

  require(
    columns.forall { case (n, t) =>
      n.matches("[A-Za-z_][A-Za-z0-9_]*") &&
      (integers.contains(t) || floats.contains(t) || strings.contains(t) || binaries.contains(t) || temporals.contains(
        t) || isJsonColumn(n, t) ||
        Set(Types.DECIMAL, Types.NUMERIC, Types.BOOLEAN, Types.BIT).contains(t))
    },
    "unsupported bootstrap schema type")

  val schemaId: String = MySQLCdcGroup.hash(MySQLCdcGroup.canonical(schema.parseJson))

  def isCompositeKey: Boolean = primaryKeyColumns.size > 1

  def encodeCursorFromRow(row: JsObject): String =
    if (!isCompositeKey) {
      row.fields(primaryKey) match {
        case JsString(s) => s
        case JsNumber(n) => n.toString
        case other       => other.compactPrint
      }
    } else {
      JsArray(primaryKeyColumns.map(pk => row.fields(pk))).compactPrint
    }

  def encodeCursorFromMap(r: Map[String, String]): String =
    if (!isCompositeKey) {
      r(primaryKey)
    } else {
      JsArray(primaryKeyColumns.map { pk =>
        val raw = r(pk)
        val t   = colTypeMap(pk)
        if (integers.contains(t)) JsNumber(BigDecimal(raw))
        else JsString(raw)
      }).compactPrint
    }

  def decodeCursorJdbcArgs(cursor: String): Seq[Any] =
    if (!isCompositeKey) {
      Seq(toJdbcKeyParam(primaryKey, cursor))
    } else {
      val elems = cursor.parseJson.asInstanceOf[JsArray].elements
      require(elems.size == primaryKeyColumns.size, "composite cursor arity mismatch")
      primaryKeyColumns.zip(elems).map { case (pk, jsVal) =>
        val str = jsVal match {
          case JsString(s) => s
          case JsNumber(n) => n.toString
          case other       => other.compactPrint
        }
        toJdbcKeyParam(pk, str)
      }
    }

  private def toJdbcKeyParam(colName: String, raw: String): Any = {
    val t = colTypeMap(colName)
    if (integers.contains(t) || t == Types.DECIMAL || t == Types.NUMERIC) new java.math.BigDecimal(raw)
    else raw
  }

  def validateTable(c: java.sql.Connection, table: String): Unit = {
    val jdbc = new BootstrapJdbc(() => throw new IllegalStateException("existing connection only"))
    if (c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("postgresql")) {
      val pgColsSql =
        """SELECT column_name AS name, is_nullable AS nullable
          |FROM information_schema.columns
          |WHERE table_schema = current_schema() AND table_name = ?
          |ORDER BY ordinal_position""".stripMargin
      val actual = jdbc.query(c, pgColsSql, table)
      require(actual.map(_("name")) == columns.map(_._1), "bootstrap PostgreSQL columns changed")
      descriptors.zip(actual).foreach { case (d, a) =>
        d.fields.get("optional").foreach { v =>
          require(v == JsBoolean(a("nullable") == "YES"), "bootstrap PostgreSQL nullability differs")
        }
      }
      return
    }
    val colsSql =
      """SELECT column_name              AS name,
        |       is_nullable              AS nullable,
        |       character_maximum_length AS chars,
        |       numeric_precision        AS precision_value,
        |       numeric_scale            AS scale_value,
        |       datetime_precision       AS temporal_precision,
        |       column_type              AS type_value,
        |       extra                    AS extra_value,
        |       character_set_name       AS charset_value
        |FROM information_schema.columns
        |WHERE table_schema = DATABASE() AND table_name = ?
        |ORDER BY ordinal_position""".stripMargin
    val actual = jdbc.query(c, colsSql, table)
    require(actual.map(_("name")) == columns.map(_._1), "bootstrap columns changed")
    descriptors.zip(actual).foreach { case (d, a) =>
      val f = d.fields
      val t = f("jdbcType").asInstanceOf[JsNumber].value.toInt
      def matches(field: String, value: String): Unit =
        f.get(field)
          .filter(_ != JsNull)
          .foreach(x => require(x.toString == value, "bootstrap column " + field + " differs"))
      f.get("optional").foreach(v => require(v == JsBoolean(a("nullable") == "YES"), "bootstrap nullability differs"))
      require(
        !a("extra_value").toUpperCase(Locale.ROOT).contains("GENERATED"),
        "bootstrap unsupported generated physical column")
      val sealedUnsigned = f.get("typeName").exists(_.toString.toUpperCase(Locale.ROOT).contains("UNSIGNED"))
      val actualUnsigned = a("type_value").toUpperCase(Locale.ROOT).contains("UNSIGNED")
      if (f.contains("typeName")) {
        require(sealedUnsigned == actualUnsigned, "bootstrap column unsigned attribute differs")
      }
      if (strings(t) && !a("type_value").equalsIgnoreCase("json")) {
        matches("length", a("chars"))
        f.get("charsetName")
          .filter(_ != JsNull)
          .foreach(v => require(v == JsString(a("charset_value")), "bootstrap charset differs"))
      }
      if (t == Types.DECIMAL || t == Types.NUMERIC) {
        matches("length", a("precision_value")); matches("scale", a("scale_value"))
      }
      if (t == Types.TIMESTAMP || t == Types.TIMESTAMP_WITH_TIMEZONE) {
        val physicalBase = a("type_value").takeWhile(_ != '(').toLowerCase(Locale.ROOT)
        f.get("typeName").collect { case JsString(tn) => tn.toLowerCase(Locale.ROOT) }.foreach { expectedBase =>
          if (expectedBase.startsWith("datetime"))
            require(physicalBase == "datetime", "bootstrap DATETIME/TIMESTAMP physical mismatch")
          else if (expectedBase.startsWith("timestamp"))
            require(physicalBase == "timestamp", "bootstrap TIMESTAMP/DATETIME physical mismatch")
        }
        matches("length", a("temporal_precision"))
      }
      if (t == Types.BIT)
        require(a("type_value").toLowerCase(Locale.ROOT).startsWith("bit"), "bootstrap invalid BIT column")
    }
  }

  private val utcTimeZone = TimeZone.getTimeZone("UTC")

  private def isTimestampZoneType(colName: String, jdbcType: Int): Boolean =
    jdbcType == Types.TIMESTAMP_WITH_TIMEZONE ||
      (jdbcType == Types.TIMESTAMP && typeNamesByCol.get(colName).exists(_.startsWith("TIMESTAMP")))

  /**
   * Declared width of a `BIT` column, from the result-set metadata.
   *
   * MySQL reports `BIT(1)` and `BIT(8)` with the same `jdbcType` (`BIT`), the same type name and even the same
   * `columnClassName` (`java.lang.Boolean`); only the precision distinguishes them. Verified against the real
   * server and the shipped connector: `precision = 1` for `BIT(1)` and `8` for `BIT(8)`.
   *
   * Reading a multi-bit column with `getBoolean` is lossy: `1`, `2`, `7` and `255` all come back `true`, so a bitmap
   * drifting from `2` to `7` would compare equal. Confirmed on `BIT(8)` holding exactly those four values.
   */
  private def bitWidth(r: ResultSet, columnIndex: Int): Int =
    try math.max(1, r.getMetaData.getPrecision(columnIndex))
    catch { case NonFatal(_) => 1 }

  /** `true` when this column is a bit field wider than one bit, which must not be read as a boolean. */
  private def isMultiBit(r: ResultSet, columnIndex: Int, jdbcType: Int): Boolean =
    jdbcType == Types.BIT && bitWidth(r, columnIndex) > 1

  def read(r: ResultSet): JsObject = JsObject(columns.zipWithIndex.map { case ((n, t), i) =>
    val value: JsValue =
      if (r.getObject(i + 1) == null) JsNull
      else if (integers(t)) JsNumber(BigDecimal(r.getBigDecimal(i + 1)))
      else if (floats(t)) JsNumber(BigDecimal.decimal(r.getDouble(i + 1)))
      else if (strings(t) || isJsonColumn(n, t)) JsString(r.getString(i + 1))
      else if (binaries(t)) JsString(Base64.getEncoder.encodeToString(r.getBytes(i + 1)))
      // Multi-bit fields are carried as bytes so the width survives. Base64 matches the convention used for every
      // other binary column, so the payload stays a plain string all the way through.
      else if (isMultiBit(r, i + 1, t)) JsString(Base64.getEncoder.encodeToString(r.getBytes(i + 1)))
      else
        t match {
          case Types.DECIMAL | Types.NUMERIC => JsString(r.getBigDecimal(i + 1).toPlainString)
          case Types.DATE                    => JsString(r.getObject(i + 1, classOf[LocalDate]).toString)
          case Types.TIME                    => JsString(r.getObject(i + 1, classOf[LocalTime]).toString)
          case Types.TIMESTAMP | Types.TIMESTAMP_WITH_TIMEZONE =>
            if (isTimestampZoneType(n, t))
              JsString(r.getTimestamp(i + 1, Calendar.getInstance(utcTimeZone)).toInstant.toString)
            else JsString(r.getObject(i + 1, classOf[LocalDateTime]).toString)
          case Types.BOOLEAN | Types.BIT => JsBoolean(r.getBoolean(i + 1))
        }
    n -> value
  }.toMap)

  def bind(q: PreparedStatement, row: JsObject): Unit = {
    require(row.fields.keySet == columns.map(_._1).toSet, "bootstrap image must contain every sealed column")
    columns.zipWithIndex.foreach { case ((name, t), i) =>
      row.fields(name) match {
        case JsNull => q.setNull(i + 1, t)
        case value if integers(t) =>
          val n = BigDecimal(value match {
            case JsNumber(v) => v.toString
            case JsString(v) => v
            case _           => throw new IllegalArgumentException("invalid integral value")
          })
          q.setBigDecimal(i + 1, n.bigDecimal)
        case value if floats(t) =>
          val d = value match {
            case JsNumber(v) => v.toDouble
            case JsString(v) => v.toDouble
            case _           => throw new IllegalArgumentException("invalid floating value")
          }
          q.setDouble(i + 1, d)
        case JsString(s) if strings(t) || isJsonColumn(name, t) => q.setString(i + 1, s)
        case JsString(s) if binaries(t)                         => q.setBytes(i + 1, Base64.getDecoder.decode(s))
        // A multi-bit value arrives base64-encoded, exactly like a binary column, and is written back as bytes so the
        // declared width is preserved. Writing it with `setBoolean` would collapse it to 0/1.
        case JsString(s) if t == Types.BIT                       => q.setBytes(i + 1, Base64.getDecoder.decode(s))
        case JsString(s) if t == Types.DECIMAL || t == Types.NUMERIC =>
          q.setBigDecimal(i + 1, new java.math.BigDecimal(s))
        case JsString(s) if t == Types.DATE => q.setDate(i + 1, Date.valueOf(LocalDate.parse(s)))
        case JsString(s) if t == Types.TIME => q.setObject(i + 1, LocalTime.parse(s))
        case JsString(s) if t == Types.TIMESTAMP || t == Types.TIMESTAMP_WITH_TIMEZONE =>
          if (isTimestampZoneType(name, t))
            q.setTimestamp(i + 1, Timestamp.from(Instant.parse(s)), Calendar.getInstance(utcTimeZone))
          else q.setObject(i + 1, LocalDateTime.parse(s))
        case JsBoolean(v) if t == Types.BOOLEAN || t == Types.BIT => q.setBoolean(i + 1, v)
        case _ => throw new IllegalArgumentException("bootstrap value does not match sealed schema")
      }
    }
  }
}
