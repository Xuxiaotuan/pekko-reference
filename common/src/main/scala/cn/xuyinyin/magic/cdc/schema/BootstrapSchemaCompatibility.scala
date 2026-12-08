package cn.xuyinyin.magic.cdc.schema

import java.util.Locale

import java.sql.Types

/**
 * Compares the JDBC shape observed from MySQL with the Debezium shape sealed by the Reader.
 * MySQL TEXT family columns are reported as LONGVARCHAR by Connector/J while Debezium keeps
 * the string JDBC code in its schema descriptor. The compatibility is deliberately narrow.
 */
object BootstrapSchemaCompatibility {
  private val textTypeNames   = Set("TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT")
  private val blobTypeNames   = Set("TINYBLOB", "BLOB", "MEDIUMBLOB", "LONGBLOB")
  private val binaryJdbcTypes = Set(Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB)
  private val jsonJdbcTypes   = Set(Types.OTHER, Types.LONGVARCHAR, Types.VARCHAR, Types.CHAR)
  private val tsJdbcTypes     = Set(Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE)

  def compatible(expectedJdbcType: Int, expectedTypeName: String, actualJdbcType: Int): Boolean = {
    val upper = expectedTypeName.toUpperCase(Locale.ROOT)
    actualJdbcType == expectedJdbcType ||
    (textTypeNames.contains(upper) && (actualJdbcType == Types.LONGVARCHAR || actualJdbcType == Types.VARCHAR)) ||
    (blobTypeNames.contains(upper) && binaryJdbcTypes.contains(actualJdbcType)) ||
    (upper == "JSON" && jsonJdbcTypes.contains(actualJdbcType)) ||
    (upper.startsWith("TIMESTAMP") && tsJdbcTypes.contains(expectedJdbcType) && tsJdbcTypes.contains(actualJdbcType))
  }

  def columnsCompatible(expected: Seq[(String, Int, String)], actual: Seq[(String, Int)]): Boolean =
    expected.size == actual.size && expected.zip(actual).forall {
      case ((expectedName, expectedType, expectedTypeName), (actualName, actualType)) =>
        expectedName == actualName && compatible(expectedType, expectedTypeName, actualType)
    }

  /** Plan a fail-closed online DDL evolution between two sealed Debezium/Capture schema JSONs. */
  def planEvolution(
      tableName: String,
      fromSchemaJson: String,
      toSchemaJson: String,
      policy: SchemaEvolutionPolicy = SchemaEvolutionPolicy(),
      mysqlDialect: Boolean = true): SchemaEvolutionResult =
    CdcSchemaEvolution.plan(
      tableName,
      CdcTableSchema.parse(fromSchemaJson),
      CdcTableSchema.parse(toSchemaJson),
      policy,
      mysqlDialect)
}
