package cn.xuyinyin.magic.cdc.worker.sink.postgres

import cn.xuyinyin.magic.cdc.algebra.{CdcZSetBatchFolder, CoalescePhase}
import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  BatchCommitResult,
  CdcCapturedBatch,
  CdcExecutionException,
  CdcMetrics,
  CdcOperation,
  Committed,
  ExecutionFailure
}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import spray.json._

import java.math.{BigDecimal => JBigDecimal}
import java.sql.{Connection, Date => SqlDate, PreparedStatement, SQLException, Timestamp, Types}
import java.time.{Instant, LocalDate, LocalDateTime, LocalTime, OffsetDateTime}
import java.util.{Base64, Calendar, Locale, TimeZone, UUID}
import java.util.concurrent.ConcurrentHashMap
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * Configuration for the PostgreSQL `ON CONFLICT` transactional target sink.
 *
 * @param targetTable        target PostgreSQL table identifier
 * @param primaryKeyColumns  ordered primary-key column names used by `ON CONFLICT (...) DO UPDATE`
 * @param ledgerTable        co-located transactional group deduplication ledger table
 */
final case class PostgresSinkConfig(
    targetTable: String,
    primaryKeyColumns: Vector[String],
    ledgerTable: String = "pekko_sync_cdc_group_ledger",
    coalescePhase: CoalescePhase = CoalescePhase.Streaming,
    preserveCrossKeyOrder: Boolean = false,
    requireOwnership: Boolean = false) {
  require(targetTable.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL target table: $targetTable")
  require(ledgerTable.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL ledger table: $ledgerTable")
  require(
    primaryKeyColumns.nonEmpty && primaryKeyColumns.forall(_.matches("[A-Za-z_][A-Za-z0-9_]*")),
    "PostgreSQL sink requires valid primary key columns"
  )
}

object PostgresSinkApplyEngine {

  /**
   * Initializes the PostgreSQL transaction-group deduplication ledger if it does not already exist.
   */
  def ensureLedgerSchema(conn: Connection, ledgerTable: String = "pekko_sync_cdc_group_ledger"): Unit = {
    val ddl =
      s"""CREATE TABLE IF NOT EXISTS "$ledgerTable" (
         |  subscription_id VARCHAR(128) NOT NULL,
         |  group_id        VARCHAR(128) NOT NULL,
         |  evidence_sha256 CHAR(64)     NOT NULL,
         |  evidence        TEXT         NOT NULL,
         |  committed_at    BIGINT       NOT NULL,
         |  PRIMARY KEY (subscription_id, group_id)
         |)""".stripMargin
    val stmt = conn.createStatement()
    try stmt.execute(ddl)
    finally stmt.close()
  }

  /**
   * Builds the native PostgreSQL `INSERT ... ON CONFLICT (...) DO UPDATE / DO NOTHING` statement.
   */
  def buildOnConflictUpsertSql(
      targetTable: String,
      columns: Vector[String],
      primaryKeyColumns: Vector[String]): String = {
    val quotedCols   = columns.map(c => s""""$c"""").mkString(", ")
    val placeholders = columns.map(_ => "?").mkString(", ")
    val pkSet        = primaryKeyColumns.toSet
    val quotedPks    = primaryKeyColumns.map(k => s""""$k"""").mkString(", ")
    val nonPkCols    = columns.filterNot(pkSet.contains)

    val conflictClause =
      if (nonPkCols.isEmpty) s"ON CONFLICT ($quotedPks) DO NOTHING"
      else {
        val updates = nonPkCols.map(c => s""""$c" = EXCLUDED."$c"""").mkString(", ")
        s"ON CONFLICT ($quotedPks) DO UPDATE SET $updates"
      }
    s"""INSERT INTO "$targetTable" ($quotedCols) VALUES ($placeholders) $conflictClause"""
  }

  private[cdc] def buildH2MergeSql(
      targetTable: String,
      columns: Vector[String],
      primaryKeyColumns: Vector[String]): String = {
    val quotedCols   = columns.map(c => s""""$c"""").mkString(", ")
    val quotedPks    = primaryKeyColumns.map(k => s""""$k"""").mkString(", ")
    val placeholders = columns.map(_ => "?").mkString(", ")
    s"""MERGE INTO "$targetTable" ($quotedCols) KEY ($quotedPks) VALUES ($placeholders)"""
  }

  /**
   * Builds a single-RTT PostgreSQL columnar `INSERT INTO ... SELECT * FROM UNNEST(...) ON CONFLICT` query.
   */
  def buildUnnestUpsertSql(
      targetTable: String,
      columns: Vector[(String, String)],
      primaryKeyColumns: Vector[String]): String = {
    val quotedCols = columns.map { case (c, _) => s""""$c"""" }.mkString(", ")
    val unnestArgs = columns.map { case (_, pgArrayElemType) => s"?::$pgArrayElemType[]" }.mkString(", ")
    val pkSet      = primaryKeyColumns.toSet
    val quotedPks  = primaryKeyColumns.map(k => s""""$k"""").mkString(", ")
    val nonPkCols  = columns.map(_._1).filterNot(pkSet.contains)

    val conflictClause =
      if (nonPkCols.isEmpty) s"ON CONFLICT ($quotedPks) DO NOTHING"
      else {
        val updates = nonPkCols.map(c => s""""$c" = EXCLUDED."$c"""").mkString(", ")
        s"ON CONFLICT ($quotedPks) DO UPDATE SET $updates"
      }
    s"""INSERT INTO "$targetTable" ($quotedCols) SELECT * FROM UNNEST($unnestArgs) $conflictClause"""
  }

  final private[postgres] case class PgColMeta(name: String, jdbcType: Int, typeName: String)

  private val colMetaCache = new ConcurrentHashMap[String, (Long, Map[String, PgColMeta])]()
  private val MetaTtlMs    = 30000L
  private val UtcTimeZone  = TimeZone.getTimeZone("UTC")

  private[postgres] def clearMetadataCache(): Unit = colMetaCache.clear()
}

/**
 * PostgreSQL implementation of [[SinkApplyEngine]] demonstrating multi-dialect extensibility via `cdc.spi`.
 *
 * Applies ordered `CdcGroup` batches using PostgreSQL `INSERT ... ON CONFLICT (...) DO UPDATE` and
 * `DELETE`, co-committing cryptographic group receipts into `pekko_sync_cdc_group_ledger` within the
 * same local JDBC transaction to guarantee effectively-once delivery without XA.
 */
final class PostgresSinkApplyEngine(
    openConnection: () => Connection,
    config: PostgresSinkConfig,
    protocol: Option[CdcGroupProtocol] = None)
    extends SinkApplyEngine {

  private def resolveProtocol(batch: CdcCapturedBatch): CdcGroupProtocol =
    protocol.getOrElse {
      val fields = batch.cursor.upperBound.parseJson.asJsObject.fields
      val protoVal = fields
        .get("groupProtocol")
        .orElse(fields.get("protocol"))
        .getOrElse(throw new IllegalArgumentException(
          "PostgresSinkApplyEngine requires explicit protocol or batch cursor groupProtocol"))
      CdcGroupProtocol.parse(protoVal)
    }

  override def commit(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] = Future {
    val activeProtocol = resolveProtocol(batch)
    val groups         = batch.rows.map(CdcGroup.parse(_, activeProtocol))
    val totalEvents    = groups.iterator.map(_.members.size.toLong).sum
    val checkpoint = BatchCheckpoint(
      batch.sourceNodeId,
      batch.partitionId,
      batch.batchSequence,
      batch.batchId,
      batch.cursor.toSourceCursor,
      totalEvents,
      totalEvents
    )

    if (groups.isEmpty) Committed(checkpoint)
    else {
      val conn  = openConnection()
      var stage = "APPLYING"
      try {
        conn.setAutoCommit(false)
        if (config.requireOwnership) {
          require(activeProtocol.replicationId == subscriptionId, "PostgreSQL subscription identity changed")
          val lock = if (conn.getMetaData.getDatabaseProductName.equalsIgnoreCase("H2")) " FOR UPDATE" else " FOR SHARE"
          scala.util.Using.resource(conn.prepareStatement(
            "SELECT bootstrap_id FROM pekko_bootstrap_targets WHERE target_key=? AND table_name=?" + lock)) { q =>
            q.setString(1, CdcGroup.hash(config.targetTable))
            q.setString(2, config.targetTable)
            scala.util.Using.resource(q.executeQuery()) { rs =>
              require(rs.next() && rs.getString(1) == subscriptionId, "PostgreSQL target ownership changed")
            }
          }
        }
        val identityCanonical = CdcGroup.canonical(batch.cursor.upperBound.parseJson)
        val existing          = loadExistingLedgerHashes(conn, subscriptionId, groups.map(_.groupId))
        val seenInBatch       = mutable.HashMap.empty[String, String]
        val pending           = Vector.newBuilder[(CdcGroup, String, String)]

        groups.foreach { group =>
          val evidenceJson = computeEvidenceCanonical(identityCanonical, group)
          val evidenceHash = CdcGroup.hash(evidenceJson)
          existing.get(group.groupId).orElse(seenInBatch.get(group.groupId)) match {
            case Some(recordedHash) =>
              if (recordedHash != evidenceHash) {
                throw new CdcExecutionException(
                  ExecutionFailure(
                    ExecutionFailure.ProtocolConflict,
                    "postgres-group-evidence",
                    Some(batch.batchId),
                    releaseConfirmed = true),
                  new IllegalStateException(s"PostgreSQL group ledger evidence mismatch for groupId=${group.groupId}")
                )
              }
            case None =>
              seenInBatch.put(group.groupId, evidenceHash)
              pending += ((group, evidenceHash, evidenceJson))
          }
        }

        val toApply = pending.result()
        if (toApply.isEmpty) {
          conn.rollback()
          AlreadyCommitted(checkpoint)
        } else {
          insertLedgerBatch(conn, subscriptionId, toApply)
          val orderedEnvelopes = toApply.flatMap(_._1.members.map(_._2))
          if (config.preserveCrossKeyOrder)
            orderedEnvelopes.foreach(event => applyEnvelopesBatched(conn, Vector(event)))
          else {
            val (folded, stats) = CdcZSetBatchFolder.foldWithStats(orderedEnvelopes, config.coalescePhase)
            CdcMetrics.recordZSetCoalesced(stats.coalescedSaved, stats.zeroAnnihilatedKeys)
            if (folded.nonEmpty) applyEnvelopesBatched(conn, folded)
          }
          stage = "COMMITTING"
          conn.commit()
          Committed(checkpoint)
        }
      } catch {
        case e: CdcExecutionException =>
          safeRollback(conn)
          throw e
        case e: SQLException if stage == "COMMITTING" =>
          safeRollback(conn)
          throw new CdcExecutionException(
            ExecutionFailure(
              ExecutionFailure.CommitUnknown,
              "postgres-sink-commit",
              Some(batch.batchId),
              releaseConfirmed = true),
            e)
        case NonFatal(e) =>
          safeRollback(conn)
          throw e
      } finally {
        try conn.close()
        catch { case NonFatal(_) => () } // swallowed: closing the apply connection in a finally; the original error is rethrown
      }
    }
  }

  private def computeEvidenceCanonical(identityCanonical: String, group: CdcGroup): String =
    CdcGroup.canonical(
      JsObject(
        "group"       -> group.canonicalJson.parseJson,
        "identity"    -> identityCanonical.parseJson,
        "targetTable" -> JsString(config.targetTable)
      ))

  private def loadExistingLedgerHashes(
      conn: Connection,
      subscriptionId: String,
      groupIds: Vector[String]): Map[String, String] = {
    val found = mutable.Map.empty[String, String]
    groupIds.distinct.grouped(256).foreach { chunk =>
      val placeholders = chunk.map(_ => "?").mkString(",")
      val sql =
        s"""SELECT group_id, evidence_sha256
           |FROM "${config.ledgerTable}"
           |WHERE subscription_id = ? AND group_id IN ($placeholders)""".stripMargin
      val ps = conn.prepareStatement(sql)
      try {
        ps.setString(1, subscriptionId)
        chunk.zipWithIndex.foreach { case (gid, idx) => ps.setString(idx + 2, gid) }
        val rs = ps.executeQuery()
        try {
          while (rs.next()) {
            found.update(rs.getString(1), rs.getString(2))
          }
        } finally rs.close()
      } finally ps.close()
    }
    found.toMap
  }

  private def insertLedgerBatch(
      conn: Connection,
      subscriptionId: String,
      entries: Vector[(CdcGroup, String, String)]): Unit = {
    val sql =
      s"""INSERT INTO "${config.ledgerTable}" (subscription_id, group_id, evidence_sha256, evidence, committed_at)
         |VALUES (?, ?, ?, ?, ?)""".stripMargin
    val ps  = conn.prepareStatement(sql)
    val now = System.currentTimeMillis()
    try {
      entries.foreach { case (group, hash, evJson) =>
        ps.setString(1, subscriptionId)
        ps.setString(2, group.groupId)
        ps.setString(3, hash)
        ps.setString(4, evJson)
        ps.setLong(5, now)
        ps.addBatch()
      }
      ps.executeBatch()
    } finally ps.close()
  }

  private def resolveColumnsMeta(conn: Connection): Map[String, PostgresSinkApplyEngine.PgColMeta] = {
    import PostgresSinkApplyEngine.{colMetaCache, MetaTtlMs, PgColMeta}
    val urlKey = Option(conn.getMetaData.getURL).getOrElse("") + "|" + config.targetTable
    val now    = System.currentTimeMillis()
    val cached = colMetaCache.get(urlKey)
    if (cached != null && (now - cached._1) < MetaTtlMs && cached._2.nonEmpty) cached._2
    else {
      val meta   = conn.getMetaData
      val schema = Option(conn.getSchema).filter(_.nonEmpty).orNull
      def fetchWithName(tblPattern: String): Map[String, PgColMeta] = {
        val rs  = meta.getColumns(conn.getCatalog, schema, tblPattern, "%")
        val out = Map.newBuilder[String, PgColMeta]
        try {
          while (rs.next()) {
            val colName  = rs.getString("COLUMN_NAME")
            val jdbcType = rs.getInt("DATA_TYPE")
            val typeName = Option(rs.getString("TYPE_NAME")).getOrElse("").toLowerCase(Locale.ROOT)
            out += (colName.toLowerCase(Locale.ROOT) -> PgColMeta(colName, jdbcType, typeName))
          }
        } finally rs.close()
        out.result()
      }
      val exact = fetchWithName(config.targetTable)
      val resolved =
        if (exact.nonEmpty) exact
        else {
          val lower = fetchWithName(config.targetTable.toLowerCase(Locale.ROOT))
          if (lower.nonEmpty) lower else fetchWithName(config.targetTable.toUpperCase(Locale.ROOT))
        }
      if (resolved.nonEmpty) colMetaCache.put(urlKey, (now, resolved))
      resolved
    }
  }

  private def pgUnnestElemType(colMetaOpt: Option[PostgresSinkApplyEngine.PgColMeta]): Option[String] =
    colMetaOpt.flatMap { m =>
      m.typeName match {
        case "int8" | "bigint" | "bigserial"          => Some("int8")
        case "int4" | "integer" | "int" | "serial"    => Some("int4")
        case "int2" | "smallint" | "smallserial"      => Some("int2")
        case "bool" | "boolean"                       => Some("bool")
        case "float8" | "double precision"            => Some("float8")
        case "float4" | "real"                        => Some("float4")
        case "numeric" | "decimal"                    => Some("numeric")
        case "text" | "varchar" | "bpchar" | "char"   => Some("text")
        case "bytea"                                  => Some("bytea")
        case "uuid"                                   => Some("uuid")
        case "date"                                   => Some("date")
        case "time"                                   => Some("time")
        case "timestamp"                              => Some("timestamp")
        case "timestamptz"                            => Some("timestamptz")
        case "jsonb"                                  => Some("jsonb")
        case "json"                                   => Some("json")
        case _                                        => None
      }
    }

  private def normalizeTemporal(raw: String): String = {
    val trimmed = raw.trim
    val withT =
      if (trimmed.length >= 19 && trimmed.charAt(10) == ' ')
        trimmed.substring(0, 10) + "T" + trimmed.substring(11)
      else trimmed
    if (withT.matches(".*[+-]\\d{2}$")) withT + ":00" else withT
  }

  private def toTypedJdbcObject(
      value: JsValue,
      colMetaOpt: Option[PostgresSinkApplyEngine.PgColMeta],
      isPostgres: Boolean): AnyRef =
    if (value == JsNull) null
    else {
      val tn = colMetaOpt.map(_.typeName).getOrElse("")
      val jt = colMetaOpt.map(_.jdbcType).getOrElse(Types.OTHER)
      if (tn == "bytea" || jt == Types.BINARY || jt == Types.VARBINARY || jt == Types.LONGVARBINARY || jt == Types.BLOB) {
        value match {
          case JsString(b64) => Base64.getDecoder.decode(b64)
          case other => throw new IllegalArgumentException(s"expected Base64 string for BYTEA column, got $other")
        }
      } else if (tn == "jsonb" || tn == "json") {
        val rawJson = value match {
          case JsString(s) => s
          case other       => other.compactPrint
        }
        if (isPostgres) {
          val pgObj = new org.postgresql.util.PGobject()
          pgObj.setType(tn)
          pgObj.setValue(rawJson)
          pgObj
        } else rawJson
      } else if (tn == "uuid") {
        value match {
          case JsString(s) => if (isPostgres) UUID.fromString(s) else s
          case other       => throw new IllegalArgumentException(s"expected UUID string, got $other")
        }
      } else if (jt == Types.NUMERIC || jt == Types.DECIMAL || tn == "numeric" || tn == "decimal") {
        value match {
          case JsString(s) => new JBigDecimal(s)
          case JsNumber(n) => n.bigDecimal
          case other       => throw new IllegalArgumentException(s"invalid NUMERIC value: $other")
        }
      } else if (jt == Types.BIGINT || tn == "int8" || tn == "bigint" || tn == "bigserial") {
        value match {
          case JsNumber(n) if n.isValidLong => java.lang.Long.valueOf(n.toLong)
          case JsNumber(n)                  => n.bigDecimal
          case JsString(s)                  => new JBigDecimal(s)
          case other                        => throw new IllegalArgumentException(s"invalid BIGINT value: $other")
        }
      } else if (jt == Types.INTEGER || jt == Types.SMALLINT || jt == Types.TINYINT || tn == "int4" || tn == "int2") {
        value match {
          case JsNumber(n) if n.isValidInt => java.lang.Integer.valueOf(n.toInt)
          case JsString(s)                 => java.lang.Integer.valueOf(s.toInt)
          case other                       => throw new IllegalArgumentException(s"invalid INT value: $other")
        }
      } else if (jt == Types.DOUBLE || jt == Types.FLOAT || jt == Types.REAL || tn == "float8" || tn == "float4") {
        value match {
          case JsNumber(n) => java.lang.Double.valueOf(n.toDouble)
          case JsString(s) => java.lang.Double.valueOf(s.toDouble)
          case other       => throw new IllegalArgumentException(s"invalid FLOAT value: $other")
        }
      } else if (jt == Types.BOOLEAN || jt == Types.BIT || tn == "bool" || tn == "boolean") {
        value match {
          case JsBoolean(b) => java.lang.Boolean.valueOf(b)
          case other        => throw new IllegalArgumentException(s"invalid BOOLEAN value: $other")
        }
      } else if (jt == Types.DATE || tn == "date") {
        value match {
          case JsString(s) => SqlDate.valueOf(LocalDate.parse(s.trim))
          case other       => throw new IllegalArgumentException(s"invalid DATE value: $other")
        }
      } else if (jt == Types.TIME || tn == "time") {
        value match {
          case JsString(s) => LocalTime.parse(s.trim)
          case other       => throw new IllegalArgumentException(s"invalid TIME value: $other")
        }
      } else if (jt == Types.TIMESTAMP || jt == Types.TIMESTAMP_WITH_TIMEZONE || tn.startsWith("timestamp")) {
        value match {
          case JsString(s) =>
            val norm = normalizeTemporal(s)
            scala.util
              .Try(Timestamp.from(Instant.parse(norm)))
              .orElse(scala.util.Try(Timestamp.from(OffsetDateTime.parse(norm).toInstant)))
              .orElse(scala.util.Try(Timestamp.valueOf(LocalDateTime.parse(norm))))
              .getOrElse(throw new IllegalArgumentException(s"invalid TIMESTAMP value: $s"))
          case other => throw new IllegalArgumentException(s"invalid TIMESTAMP value: $other")
        }
      } else {
        value match {
          case JsBoolean(b) => java.lang.Boolean.valueOf(b)
          case JsString(s)  => s
          case JsNumber(num) =>
            if (num.isValidLong) java.lang.Long.valueOf(num.toLongExact)
            else new JBigDecimal(num.toString)
          case other =>
            throw new IllegalArgumentException(s"unsupported non-scalar JSON value in PostgreSQL sink: $other")
        }
      }
    }

  private def bindTypedScalar(
      ps: PreparedStatement,
      index: Int,
      value: JsValue,
      colMetaOpt: Option[PostgresSinkApplyEngine.PgColMeta],
      isPostgres: Boolean): Unit = {
    val obj = toTypedJdbcObject(value, colMetaOpt, isPostgres)
    if (obj == null) {
      val sqlType = colMetaOpt.map(_.jdbcType).filter(_ != Types.OTHER).getOrElse(Types.NULL)
      ps.setNull(index, sqlType)
    } else {
      obj match {
        case bytes: Array[Byte] => ps.setBytes(index, bytes)
        case bd: JBigDecimal    => ps.setBigDecimal(index, bd)
        case l: java.lang.Long  => ps.setLong(index, l.longValue())
        case i: java.lang.Integer => ps.setInt(index, i.intValue())
        case d: java.lang.Double  => ps.setDouble(index, d.doubleValue())
        case b: java.lang.Boolean => ps.setBoolean(index, b.booleanValue())
        case dt: SqlDate          => ps.setDate(index, dt)
        case ts: Timestamp =>
          ps.setTimestamp(index, ts, Calendar.getInstance(PostgresSinkApplyEngine.UtcTimeZone))
        case s: String => ps.setString(index, s)
        case other     => ps.setObject(index, other)
      }
    }
  }

  private def applyEnvelopesBatched(conn: Connection, envelopes: Vector[CdcEnvelope]): Unit = {
    if (envelopes.isEmpty) return
    val prodName   = Option(conn.getMetaData.getDatabaseProductName).getOrElse("")
    val isH2       = "H2".equalsIgnoreCase(prodName)
    val isPostgres = prodName.toLowerCase(Locale.ROOT).contains("postgresql")
    val metaByCol  = resolveColumnsMeta(conn)
    var i          = 0
    val n          = envelopes.size

    while (i < n) {
      envelopes(i).op match {
        case CdcOperation.Read | CdcOperation.Create | CdcOperation.Update =>
          val firstAfter =
            envelopes(i).after.getOrElse(throw new IllegalArgumentException("upsert requires after image"))
          val columns = firstAfter.fields.keys.toVector.sorted
          val dedupedByPk = mutable.LinkedHashMap.empty[Vector[JsValue], JsObject]
          var j           = i
          var sameCols    = true
          while (j < n && sameCols && envelopes(j).op != CdcOperation.Delete) {
            val aft  = envelopes(j).after.getOrElse(throw new IllegalArgumentException("upsert requires after image"))
            val cols = if (j == i) columns else aft.fields.keys.toVector.sorted
            if (cols != columns) {
              sameCols = false
            } else {
              val pkTuple = config.primaryKeyColumns.map(k => aft.fields.getOrElse(k, JsNull))
              if (dedupedByPk.contains(pkTuple)) dedupedByPk.remove(pkTuple)
              dedupedByPk.put(pkTuple, aft)
              j += 1
            }
          }
          val rowsToWrite = dedupedByPk.values.toVector
          val colMetas    = columns.map(c => metaByCol.get(c.toLowerCase(Locale.ROOT)))
          val unnestTypes = colMetas.map(pgUnnestElemType)

          if (isPostgres && rowsToWrite.size >= 2 && unnestTypes.forall(_.isDefined) &&
            !unnestTypes.exists(t =>
              t.contains("jsonb") || t.contains("json") || t.contains("timestamp") || t.contains("timestamptz"))) {
            val typedCols = columns.zip(unnestTypes.map(_.get))
            val sql = PostgresSinkApplyEngine.buildUnnestUpsertSql(
              config.targetTable,
              typedCols,
              config.primaryKeyColumns)
            val ps        = conn.prepareStatement(sql)
            val sqlArrays = mutable.ArrayBuffer.empty[java.sql.Array]
            try {
              var cIdx = 0
              while (cIdx < columns.size) {
                val colName  = columns(cIdx)
                val elemType = unnestTypes(cIdx).get
                val cMeta    = colMetas(cIdx)
                val arrData  = new Array[AnyRef](rowsToWrite.size)
                var rIdx     = 0
                while (rIdx < rowsToWrite.size) {
                  arrData(rIdx) = toTypedJdbcObject(rowsToWrite(rIdx).fields(colName), cMeta, isPostgres = true)
                  rIdx += 1
                }
                val sqlArray = conn.createArrayOf(elemType, arrData)
                sqlArrays += sqlArray
                ps.setArray(cIdx + 1, sqlArray)
                cIdx += 1
              }
              ps.executeUpdate()
            } finally {
              sqlArrays.foreach { arr =>
                try arr.free()
                catch { case NonFatal(_) => () } // swallowed: releasing temporary JDBC SQL array after statement execution
              }
              ps.close()
            }
          } else {
            val sql =
              if (isH2) PostgresSinkApplyEngine.buildH2MergeSql(config.targetTable, columns, config.primaryKeyColumns)
              else PostgresSinkApplyEngine.buildOnConflictUpsertSql(config.targetTable, columns, config.primaryKeyColumns)
            val ps = conn.prepareStatement(sql)
            try {
              rowsToWrite.foreach { aft =>
                var cIdx = 0
                while (cIdx < columns.size) {
                  bindTypedScalar(ps, cIdx + 1, aft.fields(columns(cIdx)), colMetas(cIdx), isPostgres)
                  cIdx += 1
                }
                ps.addBatch()
              }
              ps.executeBatch()
            } finally ps.close()
          }
          i = j

        case CdcOperation.Delete =>
          val pkMetas     = config.primaryKeyColumns.map(k => metaByCol.get(k.toLowerCase(Locale.ROOT)))
          val whereClause = config.primaryKeyColumns.map(k => s""""$k" = ?""").mkString(" AND ")
          val sql         = s"""DELETE FROM "${config.targetTable}" WHERE $whereClause"""
          val ps          = conn.prepareStatement(sql)
          try {
            var j = i
            while (j < n && envelopes(j).op == CdcOperation.Delete) {
              val delEnv = envelopes(j)
              config.primaryKeyColumns.zipWithIndex.foreach { case (k, idx) =>
                val value = delEnv.key.fields
                  .getOrElse(k, throw new IllegalArgumentException(s"missing primary key column '$k' in delete envelope"))
                bindTypedScalar(ps, idx + 1, value, pkMetas(idx), isPostgres)
              }
              ps.addBatch()
              j += 1
            }
            ps.executeBatch()
            i = j
          } finally ps.close()
      }
    }
  }

  private def safeRollback(conn: Connection): Unit =
    try conn.rollback()
    catch { case NonFatal(_) => () } // swallowed: rollback helper used while unwinding
}
