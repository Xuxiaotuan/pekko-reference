package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.schema.BootstrapSchemaCompatibility
import cn.xuyinyin.magic.cdc.model.JsonFields._

import org.apache.kafka.connect.data.Struct
import spray.json._

import java.sql.Connection
import java.util.Base64
import scala.jdk.CollectionConverters._

/**
 * Converts Debezium Kafka Connect `Struct` table descriptors into canonical JSON and verifies
 * that live source JDBC column/primary-key metadata matches the captured Debezium schema before `B`.
 */
private[cdc] object SourceMetadataValidator {

  def structToJson(value: Any): JsValue = value match {
    case null      => JsNull
    case s: Struct => JsObject(s.schema().fields().asScala.map(f => f.name() -> structToJson(s.get(f))).toMap)
    case s: String => JsString(s)
    case b: java.lang.Boolean   => JsBoolean(b.booleanValue())
    case n: java.lang.Number    => JsNumber(BigDecimal(n.toString))
    case xs: java.util.List[_]  => JsArray(xs.asScala.toVector.map(structToJson))
    case m: java.util.Map[_, _] => JsObject(m.asScala.map { case (k, v) => k.toString -> structToJson(v) }.toMap)
    case bytes: Array[Byte]     => JsString(Base64.getEncoder.encodeToString(bytes))
    case _                      => throw new IllegalArgumentException("unsupported captured schema descriptor")
  }

  def verifyJdbcMatchesCapturedSchema(
      conn: Connection,
      database: String,
      table: String,
      capturedDefinitionJson: String): Unit = {
    val expected = capturedDefinitionJson.parseJson.asJsObject

    val cols       = conn.getMetaData.getColumns(database, null, table, null)
    val actualCols = Vector.newBuilder[(String, Int)]
    try {
      while (cols.next()) {
        if (cols.getString("TABLE_NAME") == table && cols.getString("TABLE_CAT") == database) {
          actualCols += cols.getString("COLUMN_NAME") -> cols.getInt("DATA_TYPE")
        }
      }
    } finally cols.close()

    val wantedCols = expected.arr("columns").map { elem =>
      val f = elem.asJsObject
      (f.str("name"), f.int("jdbcType"), f.optStr("typeName").getOrElse(""))
    }
    require(
      BootstrapSchemaCompatibility.columnsCompatible(wantedCols, actualCols.result()),
      "BLOCKED_SCHEMA: JDBC and Reader schema differ")

    val expectedPks = expected.arr("primaryKeyColumnNames")
    require(expectedPks.nonEmpty, "at least one primary key required")

    val keys       = conn.getMetaData.getPrimaryKeys(database, null, table)
    val actualKeys = Vector.newBuilder[(Int, String)]
    try {
      while (keys.next()) {
        if (keys.getString("TABLE_NAME") == table) {
          actualKeys += keys.getInt("KEY_SEQ") -> keys.getString("COLUMN_NAME")
        }
      }
    } finally keys.close()

    val orderedActualPks = actualKeys.result().sortBy(_._1).map(x => JsString(x._2))
    require(orderedActualPks == expectedPks, "BLOCKED_SCHEMA: Reader and JDBC primary keys differ")
  }
}
