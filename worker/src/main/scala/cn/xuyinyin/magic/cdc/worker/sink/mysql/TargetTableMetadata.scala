package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.model.{CdcFastJson, MySQLCdcGroup, MySQLCdcGroupProtocol, SnapshotBoundary, SourceBatch}

import java.util.concurrent.ConcurrentHashMap
import scala.util.control.NonFatal

import spray.json._

import java.sql.{Connection, DatabaseMetaData, ResultSet, Types}
import java.util.Locale

final private[cdc] case class SourceColumn(name: String, jdbcType: Int, typeName: String) {
  val lowerName: String = name.toLowerCase(Locale.ROOT)
}

final private[cdc] case class StreamIdentity(
    connectorId: String,
    database: String,
    table: String,
    primaryKeys: Vector[String],
    columns: Vector[SourceColumn],
    schemaFingerprint: String,
    groupProtocol: Option[MySQLCdcGroupProtocol]) {
  def primaryKey: String = primaryKeys.head
}

final private[cdc] case class TargetColumn(
    name: String,
    jdbcType: Int,
    typeName: String,
    nullable: Boolean,
    defaultValue: Option[String],
    ordinal: Int,
    size: Int,
    scale: Int) {
  val lowerName: String = name.toLowerCase(Locale.ROOT)
}

final private[cdc] case class TargetTable(
    name: String,
    columns: Vector[TargetColumn],
    primaryKeys: Vector[TargetColumn],
    quote: String) {
  def primaryKey: TargetColumn               = primaryKeys.head
  val byLowerName: Map[String, TargetColumn] = columns.map(c => c.lowerName -> c).toMap
  def quoted(identifier: String): String     = s"$quote$identifier$quote"
}

/**
 * Resolves target MySQL table metadata via JDBC `DatabaseMetaData`, parses CDC [[StreamIdentity]],
 * and enforces lossless source-to-target column and primary-key compatibility.
 *
 * Compatibility invariants:
 *   - Primary-key column names, count, and ordinal order must match between source and target.
 *   - Integral widening (e.g. `INT -> BIGINT`) and lossless decimal/string compatibility are allowed;
 *     incompatible narrowing or dropped required columns fail fast with a non-retryable schema error so
 *     the affected table freezes deterministically without flapping sibling tables.
 */
private[cdc] object TargetTableMetadata {

  private val IntegralRanks  = Map(Types.TINYINT -> 1, Types.SMALLINT -> 2, Types.INTEGER -> 3, Types.BIGINT -> 4)
  private val IntegralTypes  = IntegralRanks.keySet
  private val BooleanTypes   = Set(Types.BOOLEAN, Types.BIT)
  private val DecimalTypes   = Set(Types.NUMERIC, Types.DECIMAL)
  private val BinaryTypes    = Set(Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB)
  private val TimestampTypes = Set(Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE)
  private val TextTypeNames  = Set("TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT")

  private val SupportedSourceTypes: Set[Int] = BooleanTypes ++ IntegralTypes ++ DecimalTypes ++ BinaryTypes ++ Set(
    Types.REAL,
    Types.FLOAT,
    Types.DOUBLE,
    Types.CHAR,
    Types.VARCHAR,
    Types.LONGVARCHAR,
    Types.NCHAR,
    Types.NVARCHAR,
    Types.LONGNVARCHAR,
    Types.DATE,
    Types.TIME,
    Types.TIME_WITH_TIMEZONE,
    Types.TIMESTAMP,
    Types.TIMESTAMP_WITH_TIMEZONE
  )

  def resolveTarget(
      connection: Connection,
      config: MySQLCdcApplyConfig,
      readTypeName: ResultSet => String): TargetTable = {
    val metadata  = connection.getMetaData
    val catalog   = Option(connection.getCatalog).filter(_.nonEmpty).getOrElse(config.database)
    val schema    = Option(connection.getSchema).filter(_.nonEmpty)
    val tableName = metadataIdentifier(metadata, config.table)

    val mysqlFspByCol: Map[String, Int] =
      if (Option(metadata.getDatabaseProductName).exists(_.toLowerCase(Locale.ROOT).contains("mysql"))) {
        try {
          val ps = connection.prepareStatement(
            "SELECT column_name, datetime_precision FROM information_schema.columns WHERE table_schema = ? AND table_name = ? AND datetime_precision IS NOT NULL"
          )
          try {
            ps.setString(1, catalog)
            ps.setString(2, tableName)
            val rs  = ps.executeQuery()
            val out = Map.newBuilder[String, Int]
            try while (rs.next()) out += rs.getString(1).toLowerCase(Locale.ROOT) -> rs.getInt(2)
            finally rs.close()
            out.result()
          } finally ps.close()
        } catch { case NonFatal(_) => Map.empty }
      } else Map.empty

    val columns = using(metadata.getColumns(catalog, schema.orNull, escapePattern(metadata, tableName), null)) { rows =>
      val builder = Vector.newBuilder[TargetColumn]
      while (rows.next()) {
        if (matches(rows, catalog, schema, tableName)) {
          val colName  = requiredMetadata(rows, "COLUMN_NAME")
          val rawScale = rows.getInt("DECIMAL_DIGITS")
          val fspScale =
            if (rawScale == 0) mysqlFspByCol.getOrElse(colName.toLowerCase(Locale.ROOT), 0)
            else rawScale
          builder += TargetColumn(
            name = colName,
            jdbcType = rows.getInt("DATA_TYPE"),
            typeName = readTypeName(rows),
            nullable = rows.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls,
            defaultValue = Option(rows.getString("COLUMN_DEF")),
            ordinal = rows.getInt("ORDINAL_POSITION"),
            size = rows.getInt("COLUMN_SIZE"),
            scale = fspScale
          )
        }
      }
      builder.result().sortBy(_.ordinal)
    }

    if (columns.isEmpty) throw new IllegalStateException("MySQL CDC target table metadata was not found")
    if (columns.map(_.lowerName).distinct.size != columns.size || columns.exists(_.ordinal <= 0)) {
      throw new IllegalStateException("MySQL CDC target column metadata is ambiguous or unordered")
    }
    columns.foreach { column =>
      requireIdentifier(column.name, "target column")
      if (!supportedTarget(column)) {
        throw new IllegalStateException(s"unsupported target column type ${column.name}: ${column.typeName}")
      }
    }

    val primaryKeys = using(metadata.getPrimaryKeys(catalog, schema.orNull, tableName)) { rows =>
      val builder = Vector.newBuilder[(Int, String)]
      while (rows.next()) {
        if (matches(rows, catalog, schema, tableName)) {
          builder += rows.getInt("KEY_SEQ") -> requiredMetadata(rows, "COLUMN_NAME")
        }
      }
      builder.result().sortBy(_._1).map(_._2)
    }
    if (primaryKeys.isEmpty) {
      throw new IllegalStateException("MySQL CDC apply target requires at least one primary key")
    }
    val resolvedPrimaryKeys = primaryKeys.map { pkName =>
      columns
        .find(_.name.equalsIgnoreCase(pkName))
        .getOrElse(throw new IllegalStateException(s"MySQL CDC target primary key metadata is missing for $pkName"))
    }
    val quote = Option(metadata.getIdentifierQuoteString)
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse(throw new IllegalStateException("JDBC target does not support quoted identifiers"))

    TargetTable(tableName, columns, resolvedPrimaryKeys, quote)
  }

  def validateCompatibility(identity: StreamIdentity, target: TargetTable): Unit = {
    val pkMismatch =
      target.primaryKeys.size != identity.primaryKeys.size ||
        target.primaryKeys.zip(identity.primaryKeys).exists { case (tPk, sPk) => !tPk.name.equalsIgnoreCase(sPk) }
    if (pkMismatch) {
      val srcPks = identity.primaryKeys.mkString(",")
      val dstPks = target.primaryKeys.map(_.name).mkString(",")
      throw new IllegalStateException(s"source primary keys ($srcPks) do not match target primary keys ($dstPks)")
    }

    val sourceNames = identity.columns.map(_.lowerName).toSet
    identity.columns.foreach { source =>
      val targetCol = target.byLowerName.getOrElse(
        source.lowerName,
        throw new IllegalStateException(s"target is missing source column ${source.name}"))
      if (!compatibleType(source, targetCol)) {
        throw new IllegalStateException(
          s"source type ${source.typeName} (${source.jdbcType}) for ${source.name} cannot be applied losslessly " +
            s"to target type ${targetCol.typeName} (${targetCol.jdbcType})")
      }
    }

    target.columns
      .find(c => !sourceNames.contains(c.lowerName) && !c.nullable && c.defaultValue.isEmpty)
      .foreach(c => throw new IllegalStateException(s"required extra target column ${c.name} has no default"))
  }

  def parseBatchIdentity(batch: SourceBatch): StreamIdentity = {
    val groupedKinds = Set(MySQLCdcGroupProtocol.CursorKind, "mysql.capture.groups.v1")
    if (!batch.partitionId.startsWith("mysql-cdc:") || !(groupedKinds + "mysql.binlog.v1").contains(
        batch.cursor.kind)) {
      throw new IllegalStateException("CDC batch partition or cursor kind is unsupported")
    }
    if (batch.cursor.upperBound.isEmpty) throw new IllegalStateException("CDC batch stream identity is missing")
    val identity = parseIdentity(batch.cursor.upperBound)
    if (groupedKinds.contains(batch.cursor.kind) != identity.groupProtocol.nonEmpty) {
      throw new IllegalStateException("CDC cursor protocol does not match stream identity")
    }
    if (batch.partitionId != s"mysql-cdc:${identity.connectorId}") {
      throw new IllegalStateException("CDC batch partition does not match connector")
    }
    identity
  }

  def parseBoundary(boundary: SnapshotBoundary): StreamIdentity = {
    if (!boundary.partitionId.startsWith("mysql-cdc:")) {
      throw new IllegalStateException("CDC boundary partition is unsupported")
    }
    val raw = boundary.upperBound.getOrElse(throw new IllegalStateException("CDC boundary stream identity is missing"))
    val identity = parseIdentity(raw)
    if (boundary.partitionId != s"mysql-cdc:${identity.connectorId}") {
      throw new IllegalStateException("CDC boundary partition does not match connector")
    }
    identity
  }

  final private[mysql] case class CachedStreamIdentity(
      identity: StreamIdentity,
      canonicalJson: String,
      sourceSchemaFingerprint: Option[String])

  private val MaxCachedIdentities = 4096
  private val identityCache       = new ConcurrentHashMap[String, CachedStreamIdentity]()

  private[mysql] def cachedIdentity(json: String): CachedStreamIdentity = {
    val existing = identityCache.get(json)
    if (existing != null) existing
    else {
      val jsObj =
        try CdcFastJson.parseJsValue(json).asJsObject
        catch { case NonFatal(_) => throw new IllegalStateException("CDC stream identity is malformed") }
      val id = parseIdentityFields(jsObj.fields)
      val sourceSchemaOpt = jsObj.fields
        .get("sourceSchemaFingerprint")
        .collect { case JsString(v) if v.matches("[a-f0-9]{64}") => v }
      val canonical = MySQLCdcGroup.canonical(jsObj)
      val entry     = CachedStreamIdentity(id, canonical, sourceSchemaOpt)
      if (identityCache.size() >= MaxCachedIdentities) identityCache.clear()
      identityCache.put(json, entry)
      entry
    }
  }

  private[mysql] def canonicalStreamIdentity(json: String): String =
    cachedIdentity(json).canonicalJson

  def parseIdentity(json: String): StreamIdentity =
    cachedIdentity(json).identity

  private def parseIdentityFields(fields: Map[String, JsValue]): StreamIdentity = {

    val grouped = fields.get("version").contains(JsNumber(2))
    val baseExpected =
      Set("version", "connectorId", "database", "table", "primaryKey", "columns", "schemaFingerprint") ++
        (if (grouped) Set("groupProtocol") else Set.empty[String])
    val allowed = baseExpected + "primaryKeys" + "sourceSchemaFingerprint"
    if (!baseExpected.subsetOf(fields.keySet) || !(fields.keySet subsetOf allowed) || (!grouped && fields.get(
        "version") != Some(JsNumber(1)))) {
      throw new IllegalStateException("CDC stream identity version or fields are invalid")
    }

    def required(name: String): String = fields.get(name) match {
      case Some(JsString(v)) if v.nonEmpty => v
      case _                               => throw new IllegalStateException(s"CDC stream identity $name is invalid")
    }

    val columns = fields("columns") match {
      case JsArray(values) if values.nonEmpty =>
        values.map {
          case JsObject(col) if col.keySet == Set("name", "jdbcType", "typeName") =>
            val name = col.get("name") match {
              case Some(JsString(v)) => requireIdentifier(v, "source column")
              case _                 => throw new IllegalStateException("CDC stream identity column name is invalid")
            }
            val typeName = col.get("typeName") match {
              case Some(JsString(v)) if v.nonEmpty => v
              case _ => throw new IllegalStateException("CDC stream identity column type name is invalid")
            }
            val jdbcType = col.get("jdbcType") match {
              case Some(JsNumber(v))
                  if v.isValidInt && (SupportedSourceTypes.contains(v.toInt) ||
                    (v.toInt == Types.OTHER && typeName.equalsIgnoreCase("JSON"))) =>
                v.toInt
              case _ => throw new IllegalStateException("CDC stream identity column type is invalid")
            }
            SourceColumn(name, jdbcType, typeName)
          case _ => throw new IllegalStateException("CDC stream identity columns are invalid")
        }
      case _ => throw new IllegalStateException("CDC stream identity columns are missing")
    }

    if (columns.map(_.lowerName).distinct.size != columns.size) {
      throw new IllegalStateException("CDC stream identity column names are ambiguous")
    }
    val primaryKey = requireIdentifier(required("primaryKey"), "source primary key")
    val primaryKeys = fields.get("primaryKeys") match {
      case Some(JsArray(elems)) if elems.nonEmpty =>
        elems.map {
          case JsString(v) if v.nonEmpty => requireIdentifier(v, "source primary key")
          case _ => throw new IllegalStateException("CDC stream identity primaryKeys element is invalid")
        }
      case None => Vector(primaryKey)
      case _    => throw new IllegalStateException("CDC stream identity primaryKeys is invalid")
    }
    primaryKeys.foreach { pk =>
      if (!columns.exists(_.name.equalsIgnoreCase(pk))) {
        throw new IllegalStateException(s"CDC stream identity primary key $pk is not a source column")
      }
    }
    val fingerprint = required("schemaFingerprint")
    if (!fingerprint.matches("[0-9a-f]{64}")) {
      throw new IllegalStateException("CDC stream identity schema fingerprint is invalid")
    }

    StreamIdentity(
      required("connectorId"),
      requireIdentifier(required("database"), "source database"),
      requireIdentifier(required("table"), "source table"),
      primaryKeys,
      columns,
      fingerprint,
      if (grouped) Some(MySQLCdcGroupProtocol.parse(fields("groupProtocol"))) else None
    )
  }

  def requiredMetadata(rows: ResultSet, name: String): String =
    Option(rows.getString(name))
      .filter(_.nonEmpty)
      .getOrElse(throw new IllegalStateException(s"JDBC target metadata $name is missing"))

  def requireIdentifier(value: String, label: String): String =
    if (value.matches("[A-Za-z_][A-Za-z0-9_]*")) value
    else throw new IllegalStateException(s"$label must be a valid identifier")

  private def supportedTarget(column: TargetColumn): Boolean = column.jdbcType match {
    case Types.BOOLEAN | Types.BIT | Types.TINYINT | Types.SMALLINT | Types.INTEGER | Types.BIGINT | Types.NUMERIC |
        Types.DECIMAL | Types.REAL | Types.FLOAT | Types.DOUBLE | Types.CHAR | Types.VARCHAR | Types.LONGVARCHAR |
        Types.NCHAR | Types.NVARCHAR | Types.LONGNVARCHAR | Types.BINARY | Types.VARBINARY | Types.LONGVARBINARY |
        Types.BLOB | Types.DATE | Types.TIME | Types.TIME_WITH_TIMEZONE | Types.TIMESTAMP |
        Types.TIMESTAMP_WITH_TIMEZONE =>
      true
    case Types.OTHER if column.typeName.equalsIgnoreCase("JSON") => true
    case _                                                       => false
  }

  private def compatibleType(source: SourceColumn, target: TargetColumn): Boolean =
    (IntegralRanks.get(source.jdbcType), IntegralRanks.get(target.jdbcType)) match {
      case (Some(sourceRank), Some(targetRank)) => targetRank >= sourceRank
      case (Some(_), None) | (None, Some(_))    => false
      case (None, None) if source.typeName.equalsIgnoreCase("JSON") && target.typeName.equalsIgnoreCase("JSON") =>
        true
      case (None, None) if BooleanTypes.contains(source.jdbcType)   => BooleanTypes.contains(target.jdbcType)
      case (None, None) if DecimalTypes.contains(source.jdbcType)   => DecimalTypes.contains(target.jdbcType)
      case (None, None) if BinaryTypes.contains(source.jdbcType)    => BinaryTypes.contains(target.jdbcType)
      case (None, None) if TimestampTypes.contains(source.jdbcType) => TimestampTypes.contains(target.jdbcType)
      case (None, None)
          if TextTypeNames(source.typeName.toUpperCase(Locale.ROOT)) &&
            TextTypeNames(target.typeName.toUpperCase(Locale.ROOT)) =>
        true
      case (None, None) => source.jdbcType == target.jdbcType
    }

  private def matches(rows: ResultSet, catalog: String, schema: Option[String], table: String): Boolean =
    Option(rows.getString("TABLE_CAT")).forall(_.equalsIgnoreCase(catalog)) &&
      schema.forall(expected => Option(rows.getString("TABLE_SCHEM")).exists(_.equalsIgnoreCase(expected))) &&
      Option(rows.getString("TABLE_NAME")).exists(_.equalsIgnoreCase(table))

  private def metadataIdentifier(metadata: DatabaseMetaData, value: String): String =
    if (metadata.storesUpperCaseIdentifiers) value.toUpperCase(Locale.ROOT)
    else if (metadata.storesLowerCaseIdentifiers) value.toLowerCase(Locale.ROOT)
    else value

  private def escapePattern(metadata: DatabaseMetaData, value: String): String = {
    val escape = Option(metadata.getSearchStringEscape).getOrElse("")
    if (escape.isEmpty) value
    else value.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%")
  }

  private def using[A <: AutoCloseable, B](resource: A)(body: A => B): B =
    try body(resource)
    finally if (resource != null) resource.close()
}
