package cn.xuyinyin.magic.cdc.schema

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup

import java.util.Locale

import spray.json._

import java.sql.Types

final case class CdcColumnSpec(
    name: String,
    jdbcType: Int,
    typeName: String,
    optional: Boolean,
    length: Option[Int] = None,
    scale: Option[Int] = None,
    charsetName: Option[String] = None,
    defaultValue: Option[String] = None,
    generated: Boolean = false) {
  def isUnsigned: Boolean = typeName.toUpperCase(Locale.ROOT).contains("UNSIGNED")
}

final case class CdcTableSchema(
    columns: Vector[CdcColumnSpec],
    primaryKeyColumns: Vector[String],
    schemaId: String) {
  lazy val byName: Map[String, CdcColumnSpec] = columns.map(c => c.name -> c).toMap
}

/** Parses the canonical Debezium/Capture schema JSON sealed by SharedMySQLCapture. */
object CdcTableSchema {

  def parse(schemaJson: String): CdcTableSchema = {
    val root   = schemaJson.parseJson.asJsObject
    val fields = root.fields
    val columns = fields("columns")
      .asInstanceOf[JsArray]
      .elements
      .map { elem =>
        val f = elem.asJsObject.fields
        def optInt(key: String): Option[Int] = f.get(key).flatMap {
          case JsNull      => None
          case JsNumber(v) => Some(v.toIntExact)
          case JsString(s) => Some(s.toInt)
          case other       => throw new IllegalArgumentException(s"invalid numeric schema field $key: $other")
        }
        def optStr(key: String): Option[String] = f.get(key).flatMap {
          case JsNull      => None
          case JsString(s) => Some(s)
          case other       => Some(other.compactPrint)
        }
        CdcColumnSpec(
          name = f("name").asInstanceOf[JsString].value,
          jdbcType = f("jdbcType").asInstanceOf[JsNumber].value.toInt,
          typeName = optStr("typeName").getOrElse(""),
          optional = f.get("optional").forall {
            case JsBoolean(b) => b
            case _            => true
          },
          length = optInt("length"),
          scale = optInt("scale"),
          charsetName = optStr("charsetName"),
          defaultValue = optStr("defaultValue").orElse(optStr("defaultValueExpression")),
          generated = f.get("generated").contains(JsBoolean(true)))
      }
      .toVector

    val pk = fields("primaryKeyColumnNames")
      .asInstanceOf[JsArray]
      .elements
      .map {
        case JsString(s) => s
        case other       => throw new IllegalArgumentException(s"invalid primary key column: $other")
      }
      .toVector

    val schemaId = MySQLCdcGroup.hash(MySQLCdcGroup.canonical(root))
    CdcTableSchema(columns, pk, schemaId)
  }

  def toSqlType(col: CdcColumnSpec, mysqlDialect: Boolean = true): String = col.jdbcType match {
    case Types.TINYINT  => "TINYINT"
    case Types.SMALLINT => "SMALLINT"
    case Types.INTEGER  => "INT"
    case Types.BIGINT   => "BIGINT"
    case Types.VARCHAR =>
      val len = col.length.getOrElse(255)
      s"VARCHAR($len)"
    case Types.CHAR =>
      val len = col.length.getOrElse(1)
      s"CHAR($len)"
    case Types.LONGVARCHAR =>
      val upper = col.typeName.toUpperCase(Locale.ROOT)
      if (Set("TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT").contains(upper)) upper else "TEXT"
    case Types.DECIMAL | Types.NUMERIC =>
      val p = col.length.getOrElse(18)
      val s = col.scale.getOrElse(0)
      s"DECIMAL($p,$s)"
    case Types.TIMESTAMP =>
      if (mysqlDialect) col.length.filter(_ > 0).map(p => s"DATETIME($p)").getOrElse("DATETIME")
      else "TIMESTAMP"
    case Types.TIMESTAMP_WITH_TIMEZONE =>
      if (mysqlDialect) col.length.filter(_ > 0).map(p => s"TIMESTAMP($p)").getOrElse("TIMESTAMP")
      else "TIMESTAMPTZ"
    case Types.DATE                                           => "DATE"
    case Types.TIME                                           => "TIME"
    case Types.BOOLEAN                                        => "BOOLEAN"
    case Types.BIT                                            => if (mysqlDialect) "BIT(1)" else "BOOLEAN"
    case Types.OTHER if col.typeName.equalsIgnoreCase("JSON") => if (mysqlDialect) "JSON" else "JSONB"
    case other => throw new IllegalArgumentException(s"unsupported JDBC type for online DDL: $other (${col.typeName})")
  }
}
