package cn.xuyinyin.magic.cdc.schema

import cn.xuyinyin.magic.cdc.model.{
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol
}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine

import spray.json._

import java.sql.Types
import java.util.Locale
import scala.concurrent.{ExecutionContext, Future}

/**
 * Declarative, deterministic column projection, rename, and drop rewrite DSL for CDC streams.
 *
 * Bridges destructive or divergent upstream schema evolutions (e.g., upstream dropped columns
 * retained as defaults downstream, renamed business columns, or PII column redaction/omission)
 * without mutating the immutable shared capture log `L` or breaking `MySQLCdcGroup` SHA-256
 * physical position identity (`I_g`).
 */
final case class CdcColumnProjection(
    renameColumns: Map[String, String] = Map.empty,
    dropColumns: Set[String] = Set.empty,
    computedDefaults: Map[String, JsValue] = Map.empty,
    protectedPrimaryKeys: Set[String] = Set.empty) {

  private val validIdentifier = "[A-Za-z_][A-Za-z0-9_]*"

  require(
    dropColumns.intersect(protectedPrimaryKeys).isEmpty,
    s"primary key columns cannot be dropped: ${dropColumns.intersect(protectedPrimaryKeys).mkString(",")}"
  )
  require(
    renameColumns.keys.forall(_.matches(validIdentifier)) &&
      renameColumns.values.forall(_.matches(validIdentifier)),
    "column rename identifiers must be valid SQL identifiers"
  )
  require(
    renameColumns.values.toVector.distinct.size == renameColumns.size,
    "column rename targets must be distinct"
  )
  require(
    dropColumns.intersect(renameColumns.keySet).isEmpty,
    "a column cannot be simultaneously dropped and renamed"
  )

  def isIdentity: Boolean =
    renameColumns.isEmpty && dropColumns.isEmpty && computedDefaults.isEmpty

  def toJson: JsObject = JsObject(
    "renameColumns"    -> JsObject(renameColumns.toVector.sortBy(_._1).map { case (k, v) => k -> JsString(v) }.toMap),
    "dropColumns"      -> JsArray(dropColumns.toVector.sorted.map(JsString(_))),
    "computedDefaults" -> JsObject(computedDefaults.toVector.sortBy(_._1).toMap)
  )

  /** Projects a `CdcTableSchema` into the resulting downstream target schema and recomputes `schemaId`. */
  def projectSchema(sourceSchema: CdcTableSchema): CdcTableSchema = {
    val pkSet = sourceSchema.primaryKeyColumns.toSet
    require(
      dropColumns.intersect(pkSet).isEmpty,
      s"cannot drop primary key column from schema: ${dropColumns.intersect(pkSet).mkString(",")}"
    )
    val baseCols = sourceSchema.columns
      .filterNot(c => dropColumns.contains(c.name))
      .map { c =>
        renameColumns.get(c.name) match {
          case Some(newName) => c.copy(name = newName)
          case None          => c
        }
      }
    val existingLower = baseCols.map(_.name.toLowerCase(Locale.ROOT)).toSet
    val extraCols = computedDefaults.toVector.sortBy(_._1).flatMap { case (colName, jsVal) =>
      if (existingLower.contains(colName.toLowerCase(Locale.ROOT))) None
      else {
        val (jt, tn, opt) = jsVal match {
          case JsBoolean(_)             => (Types.BOOLEAN, "BOOLEAN", false)
          case JsNumber(n) if n.isWhole => (Types.BIGINT, "BIGINT", false)
          case JsNumber(_)              => (Types.DECIMAL, "DECIMAL", false)
          case JsNull                   => (Types.VARCHAR, "VARCHAR", true)
          case _                        => (Types.VARCHAR, "VARCHAR", false)
        }
        Some(CdcColumnSpec(name = colName, jdbcType = jt, typeName = tn, optional = opt))
      }
    }
    val projectedCols = baseCols ++ extraCols
    val projectedPk   = sourceSchema.primaryKeyColumns.map(pk => renameColumns.getOrElse(pk, pk))
    val canonical     = MySQLCdcGroup.canonical(schemaRootJson(projectedCols, projectedPk))
    CdcTableSchema(projectedCols, projectedPk, MySQLCdcGroup.hash(canonical))
  }

  /** Renders canonical schema JSON suitable for `BootstrapRowCodec` on the projected downstream target. */
  def toCanonicalSchemaJson(sourceSchema: CdcTableSchema): String = {
    val projected = projectSchema(sourceSchema)
    MySQLCdcGroup.canonical(schemaRootJson(projected.columns, projected.primaryKeyColumns))
  }

  private def schemaRootJson(cols: Vector[CdcColumnSpec], pks: Vector[String]): JsObject = {
    val colObjs = cols.map { c =>
      val base = Map[String, JsValue](
        "name"      -> JsString(c.name),
        "jdbcType"  -> JsNumber(c.jdbcType),
        "typeName"  -> JsString(c.typeName),
        "optional"  -> JsBoolean(c.optional),
        "generated" -> JsBoolean(c.generated)
      )
      val withLen   = c.length.fold(base)(l => base + ("length" -> JsNumber(l)))
      val withScale = c.scale.fold(withLen)(s => withLen + ("scale" -> JsNumber(s)))
      val withCs    = c.charsetName.fold(withScale)(cs => withScale + ("charsetName" -> JsString(cs)))
      val withDef   = c.defaultValue.fold(withCs)(dv => withCs + ("defaultValue" -> JsString(dv)))
      JsObject(withDef)
    }
    JsObject(
      "columns"               -> JsArray(colObjs),
      "primaryKeyColumnNames" -> JsArray(pks.map(JsString(_)))
    )
  }

  def rewriteRowObject(obj: JsObject, isKey: Boolean): JsObject = {
    if (isKey) {
      val forbidden = obj.fields.keySet.intersect(dropColumns)
      require(forbidden.isEmpty, s"cannot drop primary key field from CDC envelope key: ${forbidden.mkString(",")}")
    }
    val builder = Map.newBuilder[String, JsValue]
    obj.fields.foreach { case (col, value) =>
      if (!dropColumns.contains(col)) {
        val targetCol = renameColumns.getOrElse(col, col)
        builder += (targetCol -> value)
      }
    }
    val mapped = builder.result()
    if (isKey || computedDefaults.isEmpty) JsObject(mapped)
    else {
      val merged = computedDefaults.foldLeft(mapped) { case (acc, (defaultCol, defaultVal)) =>
        if (acc.contains(defaultCol)) acc else acc + (defaultCol -> defaultVal)
      }
      JsObject(merged)
    }
  }

  def rewriteEnvelope(env: MySQLCdcEnvelope): MySQLCdcEnvelope =
    if (isIdentity) env
    else
      env.copy(
        key = rewriteRowObject(env.key, isKey = true),
        before = env.before.map(rewriteRowObject(_, isKey = false)),
        after = env.after.map(rewriteRowObject(_, isKey = false))
      )

  def rewriteGroup(group: MySQLCdcGroup): MySQLCdcGroup =
    if (isIdentity) group
    else MySQLCdcGroup(group.groupId, group.members.map { case (role, env) => role -> rewriteEnvelope(env) })

  def rewriteBatch(
      batch: CdcCapturedBatch,
      targetSchemaOverride: Option[CdcTableSchema] = None): CdcCapturedBatch =
    if (isIdentity && targetSchemaOverride.isEmpty) batch
    else {
      val upperObj = batch.cursor.upperBound.parseJson.asJsObject
      val protoOpt = upperObj.fields.get("groupProtocol").map(MySQLCdcGroupProtocol.parse)
      val rewrittenRows = protoOpt match {
        case Some(proto) if !isIdentity =>
          batch.rows.map { raw =>
            val parsed = MySQLCdcGroup.parse(raw, proto)
            rewriteGroup(parsed).canonicalJson
          }
        case _ => batch.rows
      }
      val rewrittenCursor = targetSchemaOverride match {
        case None => batch.cursor
        case Some(projSchema) =>
          val projectedCols = JsArray(projSchema.columns.map { c =>
            JsObject(
              "name"     -> JsString(c.name),
              "jdbcType" -> JsNumber(c.jdbcType),
              "typeName" -> JsString(c.typeName)
            )
          })
          val originalSourceFp = upperObj.fields
            .get("sourceSchemaFingerprint")
            .orElse(upperObj.fields.get("schemaFingerprint"))
          val withSourceFp = originalSourceFp match {
            case Some(fp: JsString) => upperObj.fields + ("sourceSchemaFingerprint" -> fp)
            case _                  => upperObj.fields
          }
          val basePatched = withSourceFp +
            ("schemaFingerprint" -> JsString(projSchema.schemaId)) +
            ("columns"           -> projectedCols) +
            ("primaryKey"        -> JsString(projSchema.primaryKeyColumns.head))
          val patchedFields =
            if (projSchema.primaryKeyColumns.size > 1)
              basePatched + ("primaryKeys" -> JsArray(projSchema.primaryKeyColumns.map(JsString(_))))
            else basePatched - "primaryKeys"
          val patchedUpper   = JsObject(patchedFields)
          val canonicalUpper = MySQLCdcGroup.canonical(patchedUpper)
          CdcCaptureCursor(batch.cursor.kind, batch.cursor.value, canonicalUpper)
      }
      batch.copy(cursor = rewrittenCursor, rows = rewrittenRows)
    }
}

object CdcColumnProjection {
  private val validIdentifier = "[A-Za-z_][A-Za-z0-9_]*"

  def fromJson(value: JsValue): CdcColumnProjection = {
    val fields = value match {
      case o: JsObject => o.fields
      case _           => throw new IllegalArgumentException("columnProjection must be a JSON object")
    }
    val allowed = Set("renameColumns", "dropColumns", "computedDefaults")
    require(
      fields.keySet.subsetOf(allowed),
      s"unsupported columnProjection fields: ${(fields.keySet -- allowed).mkString(",")}")

    val renames: Map[String, String] = fields.get("renameColumns") match {
      case None | Some(JsNull) => Map.empty
      case Some(JsObject(m)) =>
        m.map {
          case (k, JsString(v)) if k.matches(validIdentifier) && v.matches(validIdentifier) => k -> v
          case (k, _) => throw new IllegalArgumentException(s"invalid column rename mapping for '$k'")
        }
      case _ => throw new IllegalArgumentException("renameColumns must be an object")
    }

    val drops: Set[String] = fields.get("dropColumns") match {
      case None | Some(JsNull) => Set.empty
      case Some(JsArray(elems)) =>
        elems.map {
          case JsString(col) if col.matches(validIdentifier) => col
          case other => throw new IllegalArgumentException(s"invalid dropColumns element: $other")
        }.toSet
      case _ => throw new IllegalArgumentException("dropColumns must be an array")
    }

    val defaults: Map[String, JsValue] = fields.get("computedDefaults") match {
      case None | Some(JsNull) => Map.empty
      case Some(JsObject(m)) =>
        m.foreach { case (k, _) =>
          require(k.matches(validIdentifier), s"invalid computedDefaults column name: $k")
        }
        m
      case _ => throw new IllegalArgumentException("computedDefaults must be an object")
    }

    CdcColumnProjection(renameColumns = renames, dropColumns = drops, computedDefaults = defaults)
  }
}

/**
 * Dialect-agnostic `SinkApplyEngine` decorator applying [[CdcColumnProjection]] before target commit.
 */
final class ProjectedSinkApplyEngine(
    underlying: SinkApplyEngine,
    val projection: CdcColumnProjection,
    resolveTargetSchema: Option[String => Option[CdcTableSchema]] = None)
    extends SinkApplyEngine {

  override def commit(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] = {
    val schemaOverride = resolveTargetSchema.flatMap { resolver =>
      scala.util
        .Try(batch.cursor.upperBound.parseJson.asJsObject.fields("schemaFingerprint"))
        .toOption
        .collect { case JsString(fp) => fp }
        .flatMap(resolver)
        .map(projection.projectSchema)
    }
    val projectedBatch = projection.rewriteBatch(batch, schemaOverride)
    underlying.commit(subscriptionId, executionId, projectedBatch)
  }
}
