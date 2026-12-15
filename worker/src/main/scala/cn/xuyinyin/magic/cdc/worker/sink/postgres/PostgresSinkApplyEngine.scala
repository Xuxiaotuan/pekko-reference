package cn.xuyinyin.magic.cdc.worker.sink.postgres

import cn.xuyinyin.magic.cdc.algebra.{CdcZSetBatchFolder, CoalescePhase}
import cn.xuyinyin.magic.cdc.config.CdcTargetEndpointSettings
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
import cn.xuyinyin.magic.cdc.worker.sink.mysql.GroupLedgerStore
import org.slf4j.LoggerFactory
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
    requireOwnership: Boolean = false,
    ledgerScope: Option[String] = None) {
  require(targetTable.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL target table: $targetTable")
  require(ledgerTable.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL ledger table: $ledgerTable")
  require(
    primaryKeyColumns.nonEmpty && primaryKeyColumns.forall(_.matches("[A-Za-z_][A-Za-z0-9_]*")),
    "PostgreSQL sink requires valid primary key columns"
  )
}

object PostgresSinkApplyEngine {

  private val logger = LoggerFactory.getLogger(getClass)

  private val TrimIntervalMs = 60000L
  private val TrimBatchLimit = 5000
  private val TrimMaxBatches = 8

  private val lastTrimAt   = new ConcurrentHashMap[String, java.lang.Long]()
  private val trimInFlight = ConcurrentHashMap.newKeySet[String]()
  private val indexReady   = ConcurrentHashMap.newKeySet[String]()
  private val lastBlocked  = new ConcurrentHashMap[String, java.lang.Boolean]()

  private[cdc] def clearRetentionState(): Unit = {
    lastTrimAt.clear()
    trimInFlight.clear()
    indexReady.clear()
    lastBlocked.clear()
  }

  private def isH2(conn: Connection): Boolean =
    try Option(conn.getMetaData.getDatabaseProductName).exists(_.equalsIgnoreCase("H2"))
    catch { case NonFatal(_) => false }

  /**
   * Initializes the PostgreSQL transaction-group deduplication ledger and verified-floor
   * retention fence tables if they do not already exist.
   */
  def ensureLedgerSchema(conn: Connection, ledgerTable: String = "pekko_sync_cdc_group_ledger"): Unit = {
    require(ledgerTable.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL ledger table: $ledgerTable")
    val ddls = Vector(
      s"""CREATE TABLE IF NOT EXISTS "$ledgerTable" (
         |  subscription_id VARCHAR(128) NOT NULL,
         |  group_id        VARCHAR(128) NOT NULL,
         |  evidence_sha256 CHAR(64)     NOT NULL,
         |  evidence        TEXT         NOT NULL,
         |  committed_at    BIGINT       NOT NULL,
         |  PRIMARY KEY (subscription_id, group_id)
         |)""".stripMargin,
      s"""CREATE INDEX IF NOT EXISTS "idx_${ledgerTable}_committed_at" ON "$ledgerTable" (committed_at)""",
      """CREATE TABLE IF NOT EXISTS "pekko_sync_cdc_ledger_floor" (
        |  scope_id    VARCHAR(128) PRIMARY KEY,
        |  applied_seq BIGINT       NOT NULL DEFAULT 0
        |)""".stripMargin,
      s"""CREATE TABLE IF NOT EXISTS "pekko_sync_cdc_ledger_positions" (
         |  subscription_id VARCHAR(128) NOT NULL,
         |  group_id        VARCHAR(128) NOT NULL,
         |  scope_id        VARCHAR(128) NOT NULL,
         |  upper_seq       BIGINT       NOT NULL,
         |  PRIMARY KEY (subscription_id, group_id),
         |  FOREIGN KEY (subscription_id, group_id) REFERENCES "$ledgerTable" (subscription_id, group_id) ON DELETE CASCADE,
         |  FOREIGN KEY (scope_id) REFERENCES "pekko_sync_cdc_ledger_floor" (scope_id)
         |)""".stripMargin,
      """CREATE INDEX IF NOT EXISTS "idx_pg_ledger_pos_scope_upper" ON "pekko_sync_cdc_ledger_positions" (scope_id, upper_seq)"""
    )
    val stmt = conn.createStatement()
    try ddls.foreach(stmt.execute)
    finally stmt.close()
  }

  private def ledgerRetentionMigrated(conn: Connection): Boolean = {
    def available(sql: String): Boolean =
      try {
        val ps = conn.prepareStatement(sql)
        try {
          val rs = ps.executeQuery()
          try true
          finally rs.close()
        } finally ps.close()
      } catch {
        case e: SQLException if e.getSQLState == "42P01" || e.getSQLState == "42S02" => false
      }
    val floor = available("""SELECT scope_id, applied_seq FROM "pekko_sync_cdc_ledger_floor" WHERE 1=0""")
    val positions =
      available("""SELECT subscription_id, group_id, scope_id, upper_seq FROM "pekko_sync_cdc_ledger_positions" WHERE 1=0""")
    require(floor == positions, "incomplete PostgreSQL target ledger migration")
    floor
  }

  def registerLedgerScope(conn: Connection, scopeId: String): Option[String] =
    if (!ledgerRetentionMigrated(conn)) None
    else {
      require(conn.getAutoCommit, "PostgreSQL ledger scope registration requires a dedicated auto-commit connection")
      if (isH2(conn)) {
        val ps = conn.prepareStatement(
          """MERGE INTO "pekko_sync_cdc_ledger_floor" (scope_id, applied_seq) KEY (scope_id)
            |VALUES (?, COALESCE((SELECT applied_seq FROM "pekko_sync_cdc_ledger_floor" WHERE scope_id = ?), 0))""".stripMargin)
        try {
          ps.setString(1, scopeId)
          ps.setString(2, scopeId)
          ps.executeUpdate()
        } finally ps.close()
      } else {
        val ps = conn.prepareStatement(
          """INSERT INTO "pekko_sync_cdc_ledger_floor" (scope_id, applied_seq) VALUES (?, 0)
            |ON CONFLICT (scope_id) DO NOTHING""".stripMargin)
        try {
          ps.setString(1, scopeId)
          ps.executeUpdate()
        } finally ps.close()
      }
      Some(scopeId)
    }

  def publishLedgerFloor(conn: Connection, scopeId: String, through: Long): Unit = {
    require(conn.getAutoCommit && through >= 0L, "invalid PostgreSQL ledger floor publication")
    val ps = conn.prepareStatement(
      """UPDATE "pekko_sync_cdc_ledger_floor"
        |SET applied_seq = CASE WHEN applied_seq < ? THEN ? ELSE applied_seq END
        |WHERE scope_id = ?""".stripMargin)
    val updated =
      try {
        ps.setLong(1, through)
        ps.setLong(2, through)
        ps.setString(3, scopeId)
        ps.executeUpdate()
      } finally ps.close()
    if (updated == 0) {
      val read = conn.prepareStatement("""SELECT applied_seq FROM "pekko_sync_cdc_ledger_floor" WHERE scope_id = ?""")
      try {
        read.setString(1, scopeId)
        val rs = read.executeQuery()
        try require(rs.next() && rs.getLong(1) >= through, "missing PostgreSQL target ledger floor")
        finally rs.close()
      } finally read.close()
    }
  }

  def checkLedgerFloor(conn: Connection, scopeId: String, firstSeq: Long): Unit = {
    require(!conn.getAutoCommit, "PostgreSQL ledger floor guard must run inside the target transaction")
    val lock = if (isH2(conn)) " FOR UPDATE" else " FOR SHARE"
    val ps   = conn.prepareStatement("""SELECT applied_seq FROM "pekko_sync_cdc_ledger_floor" WHERE scope_id = ?""" + lock)
    try {
      ps.setString(1, scopeId)
      val rs = ps.executeQuery()
      try {
        require(rs.next(), "missing PostgreSQL target ledger floor")
        val through = rs.getLong(1)
        require(through == 0L || firstSeq > through, "replay overlaps retired PostgreSQL target ledger history")
      } finally rs.close()
    } finally ps.close()
  }

  def recordLedgerPositions(
      conn: Connection,
      subscriptionId: String,
      scopeId: String,
      upperSeq: Long,
      groupIds: Vector[String]): Unit =
    if (groupIds.nonEmpty) {
      require(!conn.getAutoCommit && upperSeq > 0L, "invalid PostgreSQL ledger position")
      val sql =
        """INSERT INTO "pekko_sync_cdc_ledger_positions" (subscription_id, group_id, scope_id, upper_seq)
          |VALUES (?, ?, ?, ?)""".stripMargin
      val ps = conn.prepareStatement(sql)
      try {
        groupIds.foreach { gid =>
          ps.setString(1, subscriptionId)
          ps.setString(2, gid)
          ps.setString(3, scopeId)
          ps.setLong(4, upperSeq)
          ps.addBatch()
        }
        ps.executeBatch()
        ()
      } finally ps.close()
    }

  /**
   * Trims expired PostgreSQL group-ledger rows whose recorded `upper_seq <= applied_seq` floor
   * in bounded batches using portable row-value `WHERE (subscription_id, group_id) IN (SELECT ... LIMIT ?)`,
   * which executes cleanly on both native PostgreSQL and H2 PostgreSQL mode.
   */
  def trimExpiredGroupLedger(
      trimConn: Connection,
      retentionMinutes: Int,
      ledgerTable: String = "pekko_sync_cdc_group_ledger",
      indexAlreadyVerified: Boolean = false,
      nowMillis: Long = System.currentTimeMillis(),
      batchLimit: Int = TrimBatchLimit,
      maxBatches: Int = TrimMaxBatches): GroupLedgerStore.LedgerTrimOutcome = {
    require(ledgerTable.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL ledger table: $ledgerTable")
    require(batchLimit > 0 && maxBatches > 0, "invalid PostgreSQL ledger trim bounds")
    if (retentionMinutes <= 0)
      return GroupLedgerStore.LedgerTrimOutcome(indexAlreadyVerified, 0L, None, failed = false)
    try {
      if (!ledgerRetentionMigrated(trimConn)) {
        val probe = trimConn.prepareStatement(s"""SELECT group_id FROM "$ledgerTable" WHERE 1=0""")
        try probe.executeQuery().close()
        finally probe.close()
        return GroupLedgerStore.LedgerTrimOutcome(
          indexAlreadyVerified,
          0L,
          Some("target ledger migration required"),
          failed = false)
      }
    } catch {
      case NonFatal(error) =>
        return GroupLedgerStore.LedgerTrimOutcome(indexAlreadyVerified, 0L, Some(error.toString), failed = true)
    }

    var idxReady = indexAlreadyVerified
    if (!idxReady) {
      try {
        val st = trimConn.createStatement()
        try st.execute(s"""CREATE INDEX IF NOT EXISTS "idx_${ledgerTable}_committed_at" ON "$ledgerTable" (committed_at)""")
        finally st.close()
        idxReady = true
      } catch {
        case NonFatal(error) =>
          return GroupLedgerStore.LedgerTrimOutcome(false, 0L, Some(error.toString), failed = true)
      }
    }

    val cutoffMillis = nowMillis - retentionMinutes.toLong * 60000L
    val deleteSql =
      s"""DELETE FROM "$ledgerTable"
         |WHERE (subscription_id, group_id) IN (
         |  SELECT l.subscription_id, l.group_id
         |  FROM "$ledgerTable" l
         |  JOIN "pekko_sync_cdc_ledger_positions" p
         |    ON p.subscription_id = l.subscription_id AND p.group_id = l.group_id
         |  JOIN "pekko_sync_cdc_ledger_floor" f
         |    ON f.scope_id = p.scope_id
         |  WHERE l.committed_at < ?
         |    AND p.upper_seq <= f.applied_seq
         |  LIMIT ?
         |)""".stripMargin

    var total   = 0L
    var batches = 0
    var blocked = Option.empty[String]
    var failed  = false
    var more    = true
    while (more && batches < maxBatches && blocked.isEmpty && !failed) {
      batches += 1
      try {
        val del = trimConn.prepareStatement(deleteSql)
        val removed =
          try {
            del.setLong(1, cutoffMillis)
            del.setInt(2, batchLimit)
            del.executeUpdate().toLong
          } finally del.close()
        total += removed
        if (removed < batchLimit.toLong) more = false
      } catch {
        case error: SQLException =>
          val message = Option(error.getMessage).getOrElse(error.toString)
          if (error.getSQLState != "P0001" && error.getSQLState != "45000" &&
            !message.toLowerCase(Locale.ROOT).contains("immutable")) {
            failed = true
          }
          blocked = Some(message)
        case NonFatal(error) =>
          failed = true
          blocked = Some(error.toString)
      }
    }
    GroupLedgerStore.LedgerTrimOutcome(idxReady, total, blocked, failed)
  }

  def ledgerGrowth(
      conn: Connection,
      retentionMinutes: Int,
      ledgerTable: String = "pekko_sync_cdc_group_ledger",
      nowMillis: Long = System.currentTimeMillis()): Option[GroupLedgerStore.LedgerGrowth] =
    try {
      require(ledgerTable.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL ledger table: $ledgerTable")
      val cutoffMillis = nowMillis - retentionMinutes.toLong * 60000L
      val ps = conn.prepareStatement(
        s"""SELECT COUNT(*) AS n,
           |       COALESCE(SUM(CASE WHEN committed_at < ? THEN 1 ELSE 0 END), 0) AS overdue,
           |       COALESCE(MIN(committed_at), ?) AS oldest_ms
           |FROM "$ledgerTable"""".stripMargin)
      try {
        ps.setLong(1, cutoffMillis)
        ps.setLong(2, nowMillis)
        val rs = ps.executeQuery()
        try {
          if (!rs.next()) None
          else {
            val oldestMs = rs.getLong("oldest_ms")
            Some(
              GroupLedgerStore.LedgerGrowth(
                rs.getLong("n"),
                rs.getLong("overdue"),
                math.max(0L, (nowMillis - oldestMs) / 1000L)))
          }
        } finally rs.close()
      } finally ps.close()
    } catch {
      case NonFatal(_) => None
    }

  /**
   * Schedules at most one asynchronous PostgreSQL retention pass per target endpoint per [[TrimIntervalMs]].
   */
  private[cdc] def maybeTrimAsync(
      endpoint: CdcTargetEndpointSettings,
      retentionMinutes: Int,
      open: CdcTargetEndpointSettings => Connection)(implicit ec: ExecutionContext): Unit =
    if (retentionMinutes > 0) {
      val dbKey = s"pg:${endpoint.id}"
      val now   = System.currentTimeMillis()
      val prev  = lastTrimAt.get(dbKey)
      if ((prev == null || (now - prev.longValue()) >= TrimIntervalMs) && trimInFlight.add(dbKey)) {
        lastTrimAt.put(dbKey, java.lang.Long.valueOf(now))
        Future(scala.concurrent.blocking {
          var trimConn: Connection = null
          try {
            trimConn = open(endpoint)
            trimConn.setAutoCommit(true)
            val outcome = trimExpiredGroupLedger(
              trimConn,
              retentionMinutes = retentionMinutes,
              indexAlreadyVerified = indexReady.contains(dbKey))
            CdcMetrics.recordLedgerTrim(outcome.deleted, outcome.blockedReason.isDefined)
            if (outcome.indexReady) indexReady.add(dbKey)
            reportRetention(dbKey, retentionMinutes, outcome, trimConn)
          } catch {
            case NonFatal(error) =>
              CdcMetrics.recordLedgerTrim(0L, failed = true)
              reportRetention(
                dbKey,
                retentionMinutes,
                GroupLedgerStore.LedgerTrimOutcome(indexReady = false, deleted = 0L, Some(error.toString), failed = true),
                null)
          } finally {
            trimInFlight.remove(dbKey)
            if (trimConn != null) {
              try trimConn.close()
              catch { case NonFatal(_) => () } // swallowed: closing the PG retention connection; any trim failure is already reported
            }
          }
        })(ec)
        ()
      }
    }

  private def reportRetention(
      dbKey: String,
      retentionMinutes: Int,
      outcome: GroupLedgerStore.LedgerTrimOutcome,
      trimConn: Connection): Unit = {
    val blocked    = outcome.blockedReason
    val wasBlocked = lastBlocked.get(dbKey)
    if (blocked.isDefined && !java.lang.Boolean.TRUE.equals(wasBlocked)) {
      lastBlocked.put(dbKey, java.lang.Boolean.TRUE)
      logger.warn(
        "CDC PostgreSQL group ledger retention is not working: target={} retentionMinutes={} error={}. " +
          "Preserve receipts. Check the ledger floor migration, ownership and storage capacity before enabling cleanup.",
        dbKey,
        Int.box(retentionMinutes),
        blocked.getOrElse(""))
    } else if (blocked.isEmpty && java.lang.Boolean.TRUE.equals(wasBlocked)) {
      lastBlocked.remove(dbKey)
      logger.info(
        "CDC PostgreSQL group ledger retention recovered target={} deletedRows={}",
        dbKey,
        Long.box(outcome.deleted))
    }
    if (trimConn != null) {
      ledgerGrowth(trimConn, retentionMinutes)
        .foreach(g => CdcMetrics.recordLedgerGrowth(g.rowCount, g.overdueRows, g.oldestAgeSeconds))
    }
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
        val trackedPosition = config.ledgerScope.flatMap { scope =>
          val replay = config.coalescePhase == CoalescePhase.Replaying
          val fields = batch.cursor.value.parseJson.asJsObject.fields
          val firstOpt = fields.get("firstSequence").collect { case JsNumber(n) => n.toLongExact }
          val upperOpt = fields.get("sequence").collect { case JsNumber(n) => n.toLongExact }
          firstOpt match {
            case Some(first) =>
              val upper = upperOpt.getOrElse(first)
              require(first > 0L && first <= upper, "invalid PostgreSQL target ledger interval")
              PostgresSinkApplyEngine.checkLedgerFloor(conn, scope, first)
              if (replay) None else Some(scope -> upper)
            case None =>
              upperOpt match {
                case Some(upper) if upper > 0L =>
                  PostgresSinkApplyEngine.checkLedgerFloor(conn, scope, if (replay) 0L else upper)
                  if (replay) None else Some(scope -> upper)
                case _ =>
                  PostgresSinkApplyEngine.checkLedgerFloor(conn, scope, 0L)
                  None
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
          trackedPosition.foreach { case (scope, upper) =>
            PostgresSinkApplyEngine.recordLedgerPositions(conn, subscriptionId, scope, upper, toApply.map(_._1.groupId))
          }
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
