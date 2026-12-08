package cn.xuyinyin.magic.cdc.schema

import java.sql.{Connection, Types}
import java.util.Locale

/**
 * Cross-dialect (`mysql` <-> `postgres` & H2-compatible) idempotent target-table DDL generator
 * and executor (`P2` automatic `CREATE TABLE` provisioning).
 *
 * Applies optional [[CdcColumnProjection]] (`includeColumns` / `dropColumns` / `renameColumns`)
 * *before* rendering `CREATE TABLE IF NOT EXISTS` so projected target schemas match downstream
 * `BootstrapTarget` and `ProjectedSinkApplyEngine` expectations 1-to-1.
 */
object CdcTargetTableProvisioner {

  def renderCreateTableDdl(
      targetTable: String,
      sourceSchema: CdcTableSchema,
      dialect: String,
      projectionOpt: Option[CdcColumnProjection] = None,
      isH2: Boolean = false): String = {
    require(targetTable != null && targetTable.matches("[A-Za-z_][A-Za-z0-9_]{0,127}"), s"invalid targetTable: $targetTable")
    require(Set("mysql", "postgres").contains(dialect), s"unsupported target dialect: $dialect")

    val effectiveSchema = projectionOpt.filterNot(_.isIdentity).fold(sourceSchema) { proj =>
      val guarded = proj.copy(protectedPrimaryKeys = sourceSchema.primaryKeyColumns.toSet)
      guarded.projectSchema(sourceSchema)
    }
    require(effectiveSchema.columns.nonEmpty && effectiveSchema.primaryKeyColumns.nonEmpty, "provisioned schema requires columns & PK")

    val isPg = dialect == "postgres"
    def q(ident: String): String = if (isPg) s""""$ident"""" else s"`$ident`"

    val colDefs = effectiveSchema.columns.map { col =>
      val sqlType  = renderColumnType(col, isPg, isH2)
      val nullSpec = if (col.optional) "NULL" else "NOT NULL"
      s"${q(col.name)} $sqlType $nullSpec"
    }
    val pkDef = s"PRIMARY KEY (${effectiveSchema.primaryKeyColumns.map(q).mkString(", ")})"
    val body  = (colDefs :+ pkDef).mkString(", ")

    if (isPg) s"CREATE TABLE IF NOT EXISTS ${q(targetTable)} ($body)"
    else if (isH2) s"CREATE TABLE IF NOT EXISTS ${q(targetTable)} ($body)"
    else s"CREATE TABLE IF NOT EXISTS ${q(targetTable)} ($body) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin"
  }

  def ensureTargetTable(
      conn: Connection,
      targetTable: String,
      sourceSchema: CdcTableSchema,
      dialect: String,
      projectionOpt: Option[CdcColumnProjection] = None): String = {
    val prodName = Option(conn.getMetaData.getDatabaseProductName).getOrElse("").toLowerCase(Locale.ROOT)
    val isH2     = prodName.contains("h2")
    val ddl      = renderCreateTableDdl(targetTable, sourceSchema, dialect, projectionOpt, isH2)
    val st       = conn.createStatement()
    try {
      st.execute(ddl)
      ddl
    } finally st.close()
  }

  private def renderColumnType(col: CdcColumnSpec, isPg: Boolean, isH2: Boolean): String = {
    val upperTn = col.typeName.toUpperCase(Locale.ROOT)
    if (isPg) {
      renderPostgresType(col, upperTn, isH2)
    } else {
      renderMySqlType(col, upperTn, isH2)
    }
  }

  private def renderMySqlType(col: CdcColumnSpec, upperTn: String, isH2: Boolean): String = {
    val unsigned = if (col.isUnsigned && !isH2) " UNSIGNED" else ""
    if (upperTn == "JSON") {
      if (isH2) "CLOB" else "JSON"
    } else {
      col.jdbcType match {
        case Types.BOOLEAN => "BOOLEAN"
        case Types.BIT =>
          val n = col.length.filter(l => l > 0 && l <= 64).getOrElse(1)
          if (isH2 && n == 1) "BOOLEAN" else s"BIT($n)"
        case Types.TINYINT => s"TINYINT$unsigned"
        case Types.SMALLINT => s"SMALLINT$unsigned"
        case Types.INTEGER =>
          if (upperTn.startsWith("MEDIUMINT") && !isH2) s"MEDIUMINT$unsigned"
          else s"INT$unsigned"
        case Types.BIGINT =>
          if (col.isUnsigned && isH2) "NUMERIC(20, 0)"
          else s"BIGINT$unsigned"
        case Types.DECIMAL | Types.NUMERIC =>
          val p = col.length.filter(_ > 0).getOrElse(38)
          val s = col.scale.filter(_ >= 0).getOrElse(0)
          s"DECIMAL($p, $s)"
        case Types.REAL             => "FLOAT"
        case Types.FLOAT | Types.DOUBLE => "DOUBLE"
        case Types.CHAR =>
          val len = col.length.filter(l => l > 0 && l <= 255).getOrElse(1)
          s"CHAR($len)"
        case Types.VARCHAR | Types.NVARCHAR =>
          val len = col.length.filter(l => l > 0 && l <= 16383).getOrElse(255)
          s"VARCHAR($len)"
        case Types.LONGVARCHAR | Types.LONGNVARCHAR | Types.CLOB =>
          if (isH2) "CLOB" else "LONGTEXT"
        case Types.BINARY =>
          val len = col.length.filter(l => l > 0 && l <= 255).getOrElse(16)
          s"BINARY($len)"
        case Types.VARBINARY =>
          val len = col.length.filter(l => l > 0 && l <= 65535).getOrElse(1024)
          s"VARBINARY($len)"
        case Types.LONGVARBINARY | Types.BLOB =>
          if (isH2) "BLOB" else "LONGBLOB"
        case Types.DATE => "DATE"
        case Types.TIME =>
          val fsp = col.length.orElse(col.scale).filter(x => x >= 0 && x <= 6)
          if (isH2 || fsp.isEmpty) "TIME" else s"TIME(${fsp.get})"
        case Types.TIMESTAMP_WITH_TIMEZONE =>
          val fsp = col.length.orElse(col.scale).filter(x => x >= 0 && x <= 6)
          if (isH2 || fsp.isEmpty) "TIMESTAMP" else s"TIMESTAMP(${fsp.get})"
        case Types.TIMESTAMP =>
          val base = if (upperTn.startsWith("TIMESTAMP")) "TIMESTAMP" else if (isH2) "TIMESTAMP" else "DATETIME"
          val fsp  = col.length.orElse(col.scale).filter(x => x >= 0 && x <= 6)
          if (isH2 || fsp.isEmpty) base else s"$base(${fsp.get})"
        case _ => "TEXT"
      }
    }
  }

  private def renderPostgresType(col: CdcColumnSpec, upperTn: String, isH2: Boolean): String =
    if (upperTn == "JSON" || upperTn == "JSONB") {
      if (isH2) "TEXT" else "JSONB"
    } else if (upperTn == "UUID") {
      if (isH2) "VARCHAR(36)" else "UUID"
    } else if (col.isUnsigned && col.jdbcType == Types.BIGINT) {
      "NUMERIC(20, 0)"
    } else if (col.isUnsigned && col.jdbcType == Types.INTEGER) {
      "BIGINT"
    } else {
      col.jdbcType match {
        case Types.BOOLEAN | Types.BIT          => "BOOLEAN"
        case Types.TINYINT | Types.SMALLINT     => "SMALLINT"
        case Types.INTEGER                      => "INTEGER"
        case Types.BIGINT                       => "BIGINT"
        case Types.DECIMAL | Types.NUMERIC =>
          val p = col.length.filter(_ > 0).getOrElse(38)
          val s = col.scale.filter(_ >= 0).getOrElse(0)
          s"NUMERIC($p, $s)"
        case Types.REAL                         => "REAL"
        case Types.FLOAT | Types.DOUBLE         => "DOUBLE PRECISION"
        case Types.CHAR =>
          val len = col.length.filter(l => l > 0 && l <= 1024).getOrElse(1)
          s"CHAR($len)"
        case Types.VARCHAR | Types.NVARCHAR =>
          col.length.filter(l => l > 0 && l <= 10485760).fold("TEXT")(len => s"VARCHAR($len)")
        case Types.LONGVARCHAR | Types.LONGNVARCHAR | Types.CLOB => "TEXT"
        case Types.BINARY | Types.VARBINARY | Types.LONGVARBINARY | Types.BLOB =>
          "BYTEA"
        case Types.DATE                         => "DATE"
        case Types.TIME                         => "TIME"
        case Types.TIMESTAMP_WITH_TIMEZONE      => if (isH2) "TIMESTAMP" else "TIMESTAMPTZ"
        case Types.TIMESTAMP =>
          if (upperTn.startsWith("TIMESTAMPTZ") && !isH2) "TIMESTAMPTZ" else "TIMESTAMP"
        case _                                  => "TEXT"
      }
    }
}
