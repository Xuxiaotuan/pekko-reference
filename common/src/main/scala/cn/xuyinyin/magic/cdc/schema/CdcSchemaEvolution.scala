package cn.xuyinyin.magic.cdc.schema

import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc

import java.util.Locale

import spray.json._

import java.sql.{Connection, Types}
import java.util.UUID

final case class SchemaEvolutionPolicy(
    allowAddNullableColumn: Boolean = true,
    allowAddDefaultColumn: Boolean = true,
    allowTypeWidening: Boolean = true,
    allowRelaxNullability: Boolean = true,
    allowDropColumn: Boolean = false,
    explicitRenames: Map[String, String] = Map.empty,
    onlineAlgorithm: Boolean = true)

sealed trait SchemaChange {
  def columnName: String
}
object SchemaChange {
  final case class AddColumn(column: CdcColumnSpec) extends SchemaChange { def columnName: String = column.name }

  final case class WidenColumnType(from: CdcColumnSpec, to: CdcColumnSpec) extends SchemaChange {
    def columnName: String = to.name
  }

  final case class RelaxNullability(from: CdcColumnSpec, to: CdcColumnSpec) extends SchemaChange {
    def columnName: String = to.name
  }

  final case class RenameColumn(from: CdcColumnSpec, to: CdcColumnSpec) extends SchemaChange {
    def columnName: String = to.name
  }

  final case class DropColumn(column: CdcColumnSpec) extends SchemaChange { def columnName: String = column.name }
}

final case class SchemaEvolutionPlan(
    tableName: String,
    fromSchemaId: String,
    toSchemaId: String,
    changes: Vector[SchemaChange],
    ddlStatements: Vector[String])

sealed trait SchemaEvolutionResult
object SchemaEvolutionResult {
  final case class NoChange(schemaId: String) extends SchemaEvolutionResult

  final case class EvolutionPlanned(plan: SchemaEvolutionPlan) extends SchemaEvolutionResult

  final case class EvolutionRejected(reasons: Vector[String]) extends SchemaEvolutionResult
}

/**
 * Fail-closed online DDL planner for MySQL CDC table schemas.
 *
 * Only strictly lossless, additive, or explicitly opted-in evolutions produce a DdlPlan.
 * Primary key modifications, type narrowing, charset changes, nullability tightening, and
 * generated/unsigned columns are always rejected so the runtime can safely pause.
 */
object CdcSchemaEvolution {

  private val integralRank: Map[Int, Int] =
    Map(Types.TINYINT -> 1, Types.SMALLINT -> 2, Types.INTEGER -> 3, Types.BIGINT -> 4)

  private val validIdentifier = "[A-Za-z_][A-Za-z0-9_]*"

  def plan(
      tableName: String,
      from: CdcTableSchema,
      to: CdcTableSchema,
      policy: SchemaEvolutionPolicy = SchemaEvolutionPolicy(),
      mysqlDialect: Boolean = true): SchemaEvolutionResult = {
    if (from.schemaId == to.schemaId) return SchemaEvolutionResult.NoChange(from.schemaId)

    val rejections = Vector.newBuilder[String]
    val changes    = Vector.newBuilder[SchemaChange]

    if (!tableName.matches(validIdentifier)) rejections += s"INVALID_TABLE_NAME:$tableName"
    if (from.primaryKeyColumns != to.primaryKeyColumns)
      rejections += s"PRIMARY_KEY_CHANGED:${from.primaryKeyColumns.mkString(",")}->${to.primaryKeyColumns.mkString(",")}"

    to.columns.foreach { col =>
      if (!col.name.matches(validIdentifier)) rejections += s"INVALID_COLUMN_NAME:${col.name}"
      if (col.generated) rejections += s"GENERATED_COLUMN_UNSUPPORTED:${col.name}"
      if (col.isUnsigned) rejections += s"UNSIGNED_COLUMN_UNSUPPORTED:${col.name}"
    }

    val pkSet         = from.primaryKeyColumns.toSet
    val reverseRename = policy.explicitRenames.map { case (oldN, newN) => newN -> oldN }

    if (policy.explicitRenames.values.toVector.distinct.size != policy.explicitRenames.size) {
      rejections += "DUPLICATE_RENAME_TARGETS"
    }

    // 1. Renamed or dropped columns
    from.columns.foreach { oldCol =>
      if (!to.byName.contains(oldCol.name)) {
        policy.explicitRenames.get(oldCol.name) match {
          case Some(targetName) =>
            if (pkSet.contains(oldCol.name)) rejections += s"CANNOT_RENAME_PRIMARY_KEY:${oldCol.name}"
            else if (from.byName.contains(targetName)) rejections += s"RENAME_TARGET_ALREADY_EXISTED:$targetName"
            else {
              to.byName.get(targetName) match {
                case None =>
                  rejections += s"RENAME_TARGET_MISSING_IN_NEW_SCHEMA:${oldCol.name}->$targetName"
                case Some(renamedCol) =>
                  changes += SchemaChange.RenameColumn(oldCol, renamedCol)
                  val comparableOld = oldCol.copy(name = targetName)
                  if (comparableOld != renamedCol) {
                    if (comparableOld.charsetName != renamedCol.charsetName)
                      rejections += s"CHARSET_CHANGED:$targetName"
                    else if (comparableOld.optional && !renamedCol.optional)
                      rejections += s"NULLABILITY_TIGHTENED:$targetName"
                    else {
                      val typeChanged =
                        comparableOld.jdbcType != renamedCol.jdbcType ||
                          comparableOld.length != renamedCol.length ||
                          comparableOld.scale != renamedCol.scale
                      val nullRelaxed = !comparableOld.optional && renamedCol.optional
                      if (typeChanged) {
                        if (!policy.allowTypeWidening) rejections += s"TYPE_WIDENING_DISABLED:$targetName"
                        else if (isSafeWidening(comparableOld, renamedCol))
                          changes += SchemaChange.WidenColumnType(comparableOld, renamedCol)
                        else rejections += s"INCOMPATIBLE_TYPE_CHANGE:$targetName"
                      } else if (nullRelaxed) {
                        if (policy.allowRelaxNullability)
                          changes += SchemaChange.RelaxNullability(comparableOld, renamedCol)
                        else rejections += s"RELAX_NULLABILITY_DISABLED:$targetName"
                      }
                    }
                  }
              }
            }
          case None =>
            if (pkSet.contains(oldCol.name)) rejections += s"CANNOT_DROP_PRIMARY_KEY:${oldCol.name}"
            else if (!policy.allowDropColumn) rejections += s"DROP_COLUMN_DISABLED:${oldCol.name}"
            else changes += SchemaChange.DropColumn(oldCol)
        }
      }
    }

    // 2. Added and modified columns (skipping columns already accounted for via explicit rename)
    to.columns.foreach { newCol =>
      val isRenamedTarget =
        reverseRename.get(newCol.name).exists(oldN => from.byName.contains(oldN) && !to.byName.contains(oldN))
      if (!isRenamedTarget) {
        from.byName.get(newCol.name) match {
          case None =>
            if (newCol.optional) {
              if (policy.allowAddNullableColumn) changes += SchemaChange.AddColumn(newCol)
              else rejections += s"ADD_NULLABLE_COLUMN_DISABLED:${newCol.name}"
            } else if (newCol.defaultValue.nonEmpty) {
              if (policy.allowAddDefaultColumn) changes += SchemaChange.AddColumn(newCol)
              else rejections += s"ADD_DEFAULT_COLUMN_DISABLED:${newCol.name}"
            } else {
              rejections += s"ADD_NOT_NULL_WITHOUT_DEFAULT:${newCol.name}"
            }
          case Some(oldCol) =>
            if (oldCol != newCol) {
              if (oldCol.charsetName != newCol.charsetName)
                rejections += s"CHARSET_CHANGED:${newCol.name}"
              else if (oldCol.optional && !newCol.optional)
                rejections += s"NULLABILITY_TIGHTENED:${newCol.name}"
              else {
                val typeChanged =
                  oldCol.jdbcType != newCol.jdbcType || oldCol.length != newCol.length || oldCol.scale != newCol.scale
                val nullRelaxed = !oldCol.optional && newCol.optional
                if (typeChanged) {
                  if (!policy.allowTypeWidening) rejections += s"TYPE_WIDENING_DISABLED:${newCol.name}"
                  else if (isSafeWidening(oldCol, newCol)) changes += SchemaChange.WidenColumnType(oldCol, newCol)
                  else rejections += s"INCOMPATIBLE_TYPE_CHANGE:${newCol.name}"
                } else if (nullRelaxed) {
                  if (pkSet.contains(newCol.name)) rejections += s"PRIMARY_KEY_CANNOT_BE_NULLABLE:${newCol.name}"
                  else if (policy.allowRelaxNullability) changes += SchemaChange.RelaxNullability(oldCol, newCol)
                  else rejections += s"RELAX_NULLABILITY_DISABLED:${newCol.name}"
                }
              }
            }
        }
      }
    }

    val errors = rejections.result()
    if (errors.nonEmpty) SchemaEvolutionResult.EvolutionRejected(errors)
    else {
      val planned = changes.result()
      if (planned.isEmpty) SchemaEvolutionResult.NoChange(to.schemaId)
      else {
        val ddls = planned.map(toDdl(tableName, _, policy, mysqlDialect))
        SchemaEvolutionResult.EvolutionPlanned(
          SchemaEvolutionPlan(tableName, from.schemaId, to.schemaId, planned, ddls))
      }
    }
  }

  private def isSafeWidening(oldCol: CdcColumnSpec, newCol: CdcColumnSpec): Boolean = {
    if (integralRank.contains(oldCol.jdbcType) && integralRank.contains(newCol.jdbcType)) {
      integralRank(newCol.jdbcType) > integralRank(oldCol.jdbcType)
    } else if (oldCol.jdbcType == Types.VARCHAR && newCol.jdbcType == Types.VARCHAR) {
      (oldCol.length, newCol.length) match {
        case (Some(oldLen), Some(newLen)) => newLen > oldLen
        case _                            => false
      }
    } else if ((oldCol.jdbcType == Types.DECIMAL || oldCol.jdbcType == Types.NUMERIC) &&
      (newCol.jdbcType == Types.DECIMAL || newCol.jdbcType == Types.NUMERIC)) {
      (oldCol.length, newCol.length, oldCol.scale, newCol.scale) match {
        case (Some(oldP), Some(newP), Some(oldS), Some(newS)) => oldS == newS && newP > oldP
        case _                                                => false
      }
    } else if ((oldCol.jdbcType == Types.FLOAT || oldCol.jdbcType == Types.REAL) && newCol.jdbcType == Types.DOUBLE) {
      true
    } else false
  }

  private def quoteIdent(name: String, mysqlDialect: Boolean): String =
    if (mysqlDialect) s"`$name`" else name

  private def formatDefault(col: CdcColumnSpec): String = col.defaultValue match {
    case None => ""
    case Some(v) =>
      val numeric = integralRank.contains(
        col.jdbcType) || col.jdbcType == Types.DECIMAL || col.jdbcType == Types.NUMERIC || col.jdbcType == Types.BOOLEAN
      if (numeric) s" DEFAULT $v"
      else s" DEFAULT '${v.replace("'", "''")}'"
  }

  private def toDdl(
      tableName: String,
      change: SchemaChange,
      policy: SchemaEvolutionPolicy,
      mysqlDialect: Boolean): String = {
    val tbl    = quoteIdent(tableName, mysqlDialect)
    val suffix = if (mysqlDialect && policy.onlineAlgorithm) ", ALGORITHM=INPLACE, LOCK=NONE" else ""
    change match {
      case SchemaChange.AddColumn(col) =>
        val colName  = quoteIdent(col.name, mysqlDialect)
        val sqlType  = CdcTableSchema.toSqlType(col, mysqlDialect)
        val nullSpec = if (col.optional) "NULL" else "NOT NULL"
        s"ALTER TABLE $tbl ADD COLUMN $colName $sqlType $nullSpec${formatDefault(col)}$suffix"
      case SchemaChange.WidenColumnType(_, col) =>
        val colName  = quoteIdent(col.name, mysqlDialect)
        val sqlType  = CdcTableSchema.toSqlType(col, mysqlDialect)
        val nullSpec = if (col.optional) "NULL" else "NOT NULL"
        if (mysqlDialect) s"ALTER TABLE $tbl MODIFY COLUMN $colName $sqlType $nullSpec$suffix"
        else s"ALTER TABLE $tbl ALTER COLUMN $colName SET DATA TYPE $sqlType"
      case SchemaChange.RelaxNullability(_, col) =>
        val colName = quoteIdent(col.name, mysqlDialect)
        val sqlType = CdcTableSchema.toSqlType(col, mysqlDialect)
        if (mysqlDialect) s"ALTER TABLE $tbl MODIFY COLUMN $colName $sqlType NULL$suffix"
        else s"ALTER TABLE $tbl ALTER COLUMN $colName DROP NOT NULL"
      case SchemaChange.RenameColumn(oldCol, newCol) =>
        val oldName = quoteIdent(oldCol.name, mysqlDialect)
        val newName = quoteIdent(newCol.name, mysqlDialect)
        s"ALTER TABLE $tbl RENAME COLUMN $oldName TO $newName$suffix"
      case SchemaChange.DropColumn(col) =>
        val colName = quoteIdent(col.name, mysqlDialect)
        s"ALTER TABLE $tbl DROP COLUMN $colName$suffix"
    }
  }
}

final case class SchemaEvolutionAudit(
    evolutionId: String,
    captureId: String,
    tableName: String,
    fromSchemaId: String,
    toSchemaId: String,
    ddlStatements: Vector[String],
    status: String,
    appliedAt: Long)

/**
 * Idempotent, auditable DDL executor for target tables.
 *
 * Inspects target column metadata before executing ADD/DROP DDL so crash-retry after
 * an already-applied MySQL implicit-commit DDL remains idempotent.
 */
object CdcSchemaEvolutionExecutor {
  private val initializedTargets = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
}

final class CdcSchemaEvolutionExecutor(open: () => Connection) {

  private val jdbc = new BootstrapJdbc(open, 2)
  import jdbc._

  def initialize(): Unit = connection { c =>
    val dbKey = s"${Option(c.getMetaData.getURL).getOrElse("")}|${Option(c.getCatalog).getOrElse("")}|${Option(c.getSchema).getOrElse("")}"
    if (!CdcSchemaEvolutionExecutor.initializedTargets.contains(dbKey)) {
      val mysql   = c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")
      val ddlType = if (mysql) "LONGTEXT" else "TEXT"
      val suffix  = if (mysql) " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" else ""
      update(
        c,
        "CREATE TABLE IF NOT EXISTS pekko_cdc_schema_evolutions_v1(" +
          "evolution_id VARCHAR(64) PRIMARY KEY," +
          "capture_id VARCHAR(64) NOT NULL," +
          "table_name VARCHAR(128) NOT NULL," +
          "from_schema_id CHAR(64) NOT NULL," +
          "to_schema_id CHAR(64) NOT NULL," +
          s"ddl_json $ddlType NOT NULL," +
          "status VARCHAR(24) NOT NULL," +
          "applied_at BIGINT NOT NULL," +
          "UNIQUE(capture_id,table_name,from_schema_id,to_schema_id))" + suffix)
      if (dbKey.nonEmpty && CdcSchemaEvolutionExecutor.initializedTargets.size() < 1024) {
        CdcSchemaEvolutionExecutor.initializedTargets.add(dbKey)
        ()
      }
    }
  }

  def applyPlan(
      captureId: String,
      plan: SchemaEvolutionPlan,
      now: Long = System.currentTimeMillis()): SchemaEvolutionAudit = connection { c =>
    val existing = query(
      c,
      "SELECT evolution_id,status,ddl_json,applied_at FROM pekko_cdc_schema_evolutions_v1 WHERE capture_id=? AND table_name=? AND from_schema_id=? AND to_schema_id=?",
      captureId,
      plan.tableName,
      plan.fromSchemaId,
      plan.toSchemaId).headOption

    existing match {
      case Some(row) if row("status") == "APPLIED" =>
        SchemaEvolutionAudit(
          row("evolution_id"),
          captureId,
          plan.tableName,
          plan.fromSchemaId,
          plan.toSchemaId,
          plan.ddlStatements,
          "APPLIED",
          row("applied_at").toLong)
      case _ =>
        val existingCols = existingColumnNames(c, plan.tableName)
        plan.changes.zip(plan.ddlStatements).foreach { case (change, ddl) =>
          val skip = change match {
            case SchemaChange.AddColumn(col)  => existingCols.contains(col.name.toLowerCase(Locale.ROOT))
            case SchemaChange.DropColumn(col) => !existingCols.contains(col.name.toLowerCase(Locale.ROOT))
            case SchemaChange.RenameColumn(oldCol, newCol) =>
              existingCols.contains(newCol.name.toLowerCase(Locale.ROOT)) &&
              !existingCols.contains(oldCol.name.toLowerCase(Locale.ROOT))
            case _ => false
          }
          if (!skip) {
            val s = c.createStatement()
            try s.execute(ddl)
            finally s.close()
          }
        }
        val evolutionId = existing.map(_("evolution_id")).getOrElse(UUID.randomUUID().toString)
        val ddlJson     = JsArray(plan.ddlStatements.map(JsString(_))).compactPrint
        if (existing.isEmpty) {
          update(
            c,
            "INSERT INTO pekko_cdc_schema_evolutions_v1 VALUES(?,?,?,?,?,?,?,?)",
            evolutionId,
            captureId,
            plan.tableName,
            plan.fromSchemaId,
            plan.toSchemaId,
            ddlJson,
            "APPLIED",
            now)
        } else {
          update(
            c,
            "UPDATE pekko_cdc_schema_evolutions_v1 SET status='APPLIED',applied_at=? WHERE evolution_id=?",
            now,
            evolutionId)
        }
        SchemaEvolutionAudit(
          evolutionId,
          captureId,
          plan.tableName,
          plan.fromSchemaId,
          plan.toSchemaId,
          plan.ddlStatements,
          "APPLIED",
          now)
    }
  }

  private def existingColumnNames(c: Connection, tableName: String): Set[String] = {
    val rs  = c.getMetaData.getColumns(c.getCatalog, null, "%", "%")
    val out = Set.newBuilder[String]
    try {
      while (rs.next()) {
        if (rs.getString("TABLE_NAME").equalsIgnoreCase(tableName))
          out += rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT)
      }
      out.result()
    } finally rs.close()
  }
}
