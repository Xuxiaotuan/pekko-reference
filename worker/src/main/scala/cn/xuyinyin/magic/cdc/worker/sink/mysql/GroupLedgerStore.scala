package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  CdcExecutionException,
  CdcFastJson,
  ExecutionFailure,
  MySQLCdcGroup,
  SourceCursor
}

import scala.util.control.NonFatal

import java.sql.{Connection, SQLException}
import java.util.Locale

final private[cdc] case class LedgerRecord(
    batchId: String,
    workflowId: String,
    executionId: String,
    checkpoint: BatchCheckpoint)

/**
 * Manages target-side idempotency ledgers (`pekko_sync_cdc_group_ledger` and legacy `pekko_sync_batch_ledger`)
 * inside the same target MySQL transaction as business DML, plus bounded sliding-window retention trimming.
 */
private[cdc] object GroupLedgerStore {

  // Opt in only after the target migration and a full drain of pre-fence workers.
  // A missing migration can never authorize a legacy time-only DELETE.
  private def migrated(c: Connection): Boolean = {
    def available(sql: String): Boolean =
      try using(c.prepareStatement(sql))(q => using(q.executeQuery())(_ => true))
      catch {
        case e: SQLException if e.getSQLState == "42S02" || e.getSQLState == "42P01" => false
      }
    val floor = available("SELECT scope_id, applied_seq FROM pekko_sync_cdc_ledger_floor WHERE 1=0")
    val positions = available("SELECT group_id, scope_id, upper_seq FROM pekko_sync_cdc_ledger_positions WHERE 1=0")
    require(floor == positions, "incomplete target ledger migration")
    floor
  }

  private[cdc] def registerScope(c: Connection, scope: String): Option[String] = {
    val enabled = migrated(c)
    if (!enabled) None
    else {
      require(c.getAutoCommit, "ledger scope registration requires a dedicated connection")
      using(c.prepareStatement("INSERT INTO pekko_sync_cdc_ledger_floor(scope_id, applied_seq) VALUES (?,0) " +
        "ON DUPLICATE KEY UPDATE applied_seq=applied_seq")) { q =>
        q.setString(1, scope)
        q.executeUpdate()
      }
      Some(scope)
    }
  }

  private[cdc] def publishFloor(c: Connection, scope: String, through: Long): Unit = {
    require(c.getAutoCommit && through >= 0L, "invalid ledger floor publication")
    using(c.prepareStatement("UPDATE pekko_sync_cdc_ledger_floor SET applied_seq=GREATEST(applied_seq,?) WHERE scope_id=?")) { q =>
      q.setLong(1, through)
      q.setString(2, scope)
      if (q.executeUpdate() == 0) {
        // A no-op UPDATE can report zero for an already published prefix.
        using(c.prepareStatement("SELECT applied_seq FROM pekko_sync_cdc_ledger_floor WHERE scope_id=?")) { read =>
          read.setString(1, scope)
          using(read.executeQuery())(r => require(r.next() && r.getLong(1) >= through, "missing target ledger floor"))
        }
      }
    }
  }

  // Stop-time drain also uses the replay sink. Check its real range, but keep
  // replay receipts for bootstrap audit even when the streaming prefix advances.
  private[mysql] def guardInterval(c: Connection, scope: String, subscription: String,
      cursor: SourceCursor, replay: Boolean): Option[(String, Long)] = {
    import spray.json._
    val fields = CdcFastJson.parseJsValue(cursor.value).asJsObject.fields
    if (replay && !fields.contains("firstSequence")) {
      checkFloor(c, scope, 0L)
      None
    } else {
      val first = fields("firstSequence").asInstanceOf[JsNumber].value.toLongExact
      val upper = fields("sequence").asInstanceOf[JsNumber].value.toLongExact
      require(first > 0L && first <= upper && fields("subscriptionId") == JsString(subscription),
        "invalid target ledger interval")
      checkFloor(c, scope, first)
      if (replay) None else Some(scope -> upper)
    }
  }

  // Shared lock stays held through the actual bucket commit. A stalled writer must
  // finish before the exclusive floor update, or observe the new floor and abort.
  private[cdc] def checkFloor(c: Connection, scope: String, first: Long): Unit = {
    require(!c.getAutoCommit, "ledger guard must run inside the target transaction")
    val lock = if (isMySql(c)) " FOR SHARE" else " FOR UPDATE"
    using(c.prepareStatement("SELECT applied_seq FROM pekko_sync_cdc_ledger_floor WHERE scope_id=?" + lock)) { q =>
      q.setString(1, scope)
      using(q.executeQuery()) { r =>
        require(r.next(), "missing target ledger floor")
        val through = r.getLong(1)
        require(through == 0L || first > through, "replay overlaps retired target ledger history")
      }
    }
  }

  private[cdc] def recordPositions(c: Connection, scope: String, upper: Long, ids: Vector[String]): Unit =
    if (ids.nonEmpty) {
      require(!c.getAutoCommit && upper > 0L, "invalid ledger position")
      ids.grouped(256).foreach { chunk =>
        val values = Array.fill(chunk.size)("(?,?,?)").mkString(",")
        val sql    = s"INSERT INTO pekko_sync_cdc_ledger_positions(group_id,scope_id,upper_seq) VALUES $values"
        using(c.prepareStatement(sql)) { q =>
          var idx = 1
          chunk.foreach { id =>
            q.setString(idx, id); idx += 1
            q.setString(idx, scope); idx += 1
            q.setLong(idx, upper); idx += 1
          }
          q.executeUpdate()
          ()
        }
      }
    }

  private val BatchLedgerTable = "pekko_sync_batch_ledger"

  /**
   * Ledger evidence is now stored as a fixed-length SHA-256 digest rather than the full canonical group JSON.
   * Irreversible-by-design (it needs equality, not the payload), it shrinks a ledger row from ~1.25 KiB to 64
   * bytes, which removes the off-page LONGTEXT write from the hottest phase of every committed segment.
   *
   * Rows written before the change still hold the verbatim canonical JSON, so a replay that runs into one of
   * them must keep matching: [[evidenceMatches]] accepts either the digest or the pre-digest payload whose
   * digest equals the expected value.
   */
  def evidenceMatches(stored: String, expected: String): Boolean =
    stored == expected || MySQLCdcGroup.hash(stored) == expected

  def fetchExistingGroupLedger(connection: Connection, groupIds: Vector[String]): Map[String, String] =
    if (groupIds.isEmpty) Map.empty
    else {
      val result = Map.newBuilder[String, String]
      groupIds.distinct.grouped(500).foreach { chunk =>
        val placeholders = chunk.map(_ => "?").mkString(",")
        val sql =
          s"SELECT group_id, evidence FROM pekko_sync_cdc_group_ledger WHERE group_id IN ($placeholders)"
        using(connection.prepareStatement(sql)) { stmt =>
          chunk.zipWithIndex.foreach { case (gid, idx) => stmt.setString(idx + 1, gid) }
          using(stmt.executeQuery()) { rows =>
            while (rows.next()) result += (rows.getString(1) -> rows.getString(2))
          }
        }
      }
      result.result()
    }

  /**
   * Claims the groups this batch is allowed to apply, inserting their ledger rows as a side effect.
   *
   * The steady state is "no group in this batch was ever applied", so the previous unconditional
   * `SELECT ... WHERE group_id IN (...)` was pure overhead on every batch. Instead the insert is attempted
   * first behind a savepoint: it succeeds and no read happens at all; only when the driver reports a
   * duplicate key is the savepoint rolled back and the read performed, to distinguish a harmless replay
   * from a genuinely conflicting evidence payload. Replay therefore costs one wasted insert attempt, which
   * is far cheaper than a read of a ledger table that grows without bound.
   */
  def claimNewGroups(
      connection: Connection,
      entries: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])]
    ): Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])] =
    if (entries.isEmpty) Vector.empty
    else {
      val savepoint =
        try Some(connection.setSavepoint())
        catch { case NonFatal(_) => None }
      try {
        insertGroupLedgerRows(connection, entries)
        entries
      } catch {
        case error: SQLException if isDuplicateKey(error) && savepoint.isDefined =>
          connection.rollback(savepoint.get)
          val existing = fetchExistingGroupLedger(connection, entries.map(_._1.groupId))
          val fresh    = entries.filterNot { case (group, _, _) => existing.contains(group.groupId) }
          entries.foreach { case (group, evidence, _) =>
            existing.get(group.groupId).foreach { seen =>
              if (!GroupLedgerStore.evidenceMatches(seen, evidence)) {
                throw new CdcExecutionException(
                  ExecutionFailure(ExecutionFailure.ProtocolConflict, "group-evidence", Some(group.groupId)),
                  new IllegalStateException(s"conflicting CDC group evidence: ${group.groupId}"))
              }
            }
          }
          insertGroupLedgerRows(connection, fresh)
          fresh
      }
    }

  /** Single multi-row `INSERT` per 256-row chunk for the given groups; no de-duplication read. */
  private def insertGroupLedgerRows(
      connection: Connection,
      entries: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])]
    ): Unit =
    if (entries.nonEmpty) {
      entries.grouped(256).foreach { chunk =>
        val values = Array.fill(chunk.size)("(?,?)").mkString(",")
        val sql    = s"INSERT INTO pekko_sync_cdc_group_ledger(group_id, evidence) VALUES $values"
        using(connection.prepareStatement(sql)) { insert =>
          var idx = 1
          chunk.foreach { case (group, evidence, _) =>
            insert.setString(idx, group.groupId); idx += 1
            insert.setString(idx, evidence); idx += 1
          }
          insert.executeUpdate()
          ()
        }
      }
    }

  def validateGroupLedger(connection: Connection, targetTable: String): Unit = {
    require(connection.getMetaData.supportsTransactions(), "CDC group protocol requires transactional storage")
    val pk = using(
      connection.getMetaData
        .getPrimaryKeys(connection.getCatalog, connection.getSchema, "pekko_sync_cdc_group_ledger")) { rows =>
      val keys = Vector.newBuilder[(Int, String)]
      while (rows.next()) keys += rows.getInt("KEY_SEQ") -> rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT)
      keys.result().sortBy(_._1).map(_._2)
    }
    if (pk != Vector("group_id")) {
      throw new CdcExecutionException(
        ExecutionFailure(ExecutionFailure.ProtocolConflict, "group-ledger"),
        new IllegalStateException("CDC group ledger requires group_id as its single PRIMARY KEY"))
    }
    if (connection.getMetaData.getDatabaseProductName.equalsIgnoreCase("MySQL")) {
      val engineSql = "SELECT ENGINE FROM information_schema.tables WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?"
      Vector(targetTable, "pekko_sync_cdc_group_ledger").foreach { tbl =>
        using(connection.prepareStatement(engineSql)) { ps =>
          ps.setString(1, tbl)
          using(ps.executeQuery()) { rows =>
            if (!rows.next() || !"InnoDB".equalsIgnoreCase(rows.getString(1))) {
              throw new IllegalStateException(s"CDC group protocol requires InnoDB for $tbl")
            }
          }
        }
      }
    }
    using(
      connection.prepareStatement(
        "SELECT group_id, evidence, committed_at FROM pekko_sync_cdc_group_ledger WHERE 1 = 0")) {
      _.executeQuery().close()
    }
  }

  /**
   * Result of one retention pass. `deleted` is the number of expired ledger rows removed; `blockedReason` is
   * set when the database itself refuses the `DELETE` (e.g. an immutability trigger), which is the difference
   * between "nothing to trim" and "retention is not working at all".
   */
  final case class LedgerTrimOutcome(
      indexReady: Boolean,
      deleted: Long,
      blockedReason: Option[String],
      failed: Boolean)

  /** Rows deleted per `DELETE ... LIMIT` inside one pass. Kept bounded so a large backlog cannot hold locks. */
  private val TrimBatchLimit = 5000

  /** Bounded drain: at most this many `DELETE` statements per pass, so one pass is never unbounded work. */
  private val TrimMaxBatches = 8

  /**
   * Drops expired ledger rows so the ledger stays small enough to keep its random primary keys cheap.
   *
   * Two things here are load-bearing and were both wrong before:
   *
   * 1. **The delete actually has to happen.** The ledger's primary key is a random SHA-256, so every inserted
   *    row touches a different B+tree page. Measured on the benchmark instance: 277 rows with sequential keys
   *    cost `10 ms`, the same 277 rows with random SHA-256 keys cost `192 ms` — a `19x` difference that comes
   *    purely from page locality once the table outgrows `innodb_buffer_pool_size`. An unbounded ledger is
   *    therefore not a storage concern, it is a throughput concern.
   * 2. **A refused delete is not "nothing to do".** The previous version wrapped the whole pass in
   *    `NonFatal => ()`, so a database that rejects `DELETE` on this table (an immutability trigger raises
   *    `SQLSTATE 45000`) looked exactly like a healthy empty queue. The ledger had grown to 730k rows with
   *    100% of them past the configured retention and nothing reported it.
   */
  def trimExpiredGroupLedger(
      trimConn: Connection,
      retentionMinutes: Int,
      indexAlreadyVerified: Boolean): LedgerTrimOutcome = {
    if (retentionMinutes <= 0) return LedgerTrimOutcome(indexAlreadyVerified, 0L, None, failed = false)
    try {
      if (!migrated(trimConn)) {
        using(trimConn.prepareStatement("SELECT group_id FROM pekko_sync_cdc_group_ledger WHERE 1=0")) { q =>
          using(q.executeQuery())(_ => ())
        }
        return LedgerTrimOutcome(indexAlreadyVerified, 0L, Some("target ledger migration required"), failed = false)
      }
    } catch {
      case NonFatal(error) => return LedgerTrimOutcome(indexAlreadyVerified, 0L, Some(error.toString), failed = true)
    }
    var indexReady = indexAlreadyVerified
    if (!indexReady) {
      val checkIdxSql =
        """SELECT COUNT(*)
          |FROM information_schema.statistics
          |WHERE table_schema = DATABASE()
          |  AND table_name = 'pekko_sync_cdc_group_ledger'
          |  AND index_name = 'idx_group_ledger_committed_at'""".stripMargin
      try {
        using(trimConn.prepareStatement(checkIdxSql)) { q =>
          val hasIdx = using(q.executeQuery())(rs => rs.next() && rs.getInt(1) > 0)
          if (!hasIdx) {
            val addIdxSql =
              """ALTER TABLE pekko_sync_cdc_group_ledger
                |ADD INDEX idx_group_ledger_committed_at (committed_at),
                |ALGORITHM=INPLACE, LOCK=NONE""".stripMargin
            using(trimConn.createStatement())(_.execute(addIdxSql))
          }
        }
        indexReady = true
      } catch {
        case NonFatal(error) => return LedgerTrimOutcome(false, 0L, Some(error.toString), failed = true)
      }
    }

    // Legacy and snapshot receipts have no mapping. They are retained indefinitely.
    val cutoff = if (isMySql(trimConn)) "(UTC_TIMESTAMP(6) - INTERVAL ? MINUTE)"
      else "DATEADD('MINUTE', -?, CURRENT_TIMESTAMP)"
    val deleteSql =
      "DELETE FROM pekko_sync_cdc_group_ledger WHERE committed_at < " + cutoff +
        " AND group_id IN (SELECT p.group_id FROM pekko_sync_cdc_ledger_positions p " +
        "JOIN pekko_sync_cdc_ledger_floor f ON f.scope_id=p.scope_id WHERE p.upper_seq <= f.applied_seq)" +
        " LIMIT " + TrimBatchLimit
    var total     = 0L
    var batches   = 0
    var blocked   = Option.empty[String]
    var failed    = false
    var more      = true
    while (more && batches < TrimMaxBatches && blocked.isEmpty && !failed) {
      batches += 1
      try {
        val removed = using(trimConn.prepareStatement(deleteSql)) { del =>
          del.setInt(1, retentionMinutes)
          del.executeUpdate().toLong
        }
        total += removed
        // Stop as soon as a batch is short: the queue is drained, no point paying for more round trips.
        if (removed < TrimBatchLimit.toLong) more = false
      } catch {
        case error: SQLException =>
          val message = Option(error.getMessage).getOrElse(error.toString)
          // A refused DELETE (immutability trigger) is not "nothing to trim": it means retention is inert.
          if (error.getSQLState != "45000" && !message.toLowerCase(Locale.ROOT).contains("immutable")) {
            failed = true
          }
          blocked = Some(message)
        case NonFatal(error) =>
          failed = true
          blocked = Some(error.toString)
      }
    }
    LedgerTrimOutcome(indexReady, total, blocked, failed)
  }

  private def isMySql(conn: Connection): Boolean =
    try Option(conn.getMetaData.getDatabaseProductName).exists(_.toLowerCase(Locale.ROOT).contains("mysql"))
    catch { case NonFatal(_) => false }

  /** Row count and age spread of the ledger, so unbounded growth is observable instead of silent. */
  final case class LedgerGrowth(rowCount: Long, overdueRows: Long, oldestAgeSeconds: Long)

  def ledgerGrowth(conn: Connection, retentionMinutes: Int): Option[LedgerGrowth] =
    try
      using(
        conn.prepareStatement(
          if (isMySql(conn))
            """SELECT COUNT(*) AS n,
              |       SUM(committed_at < (UTC_TIMESTAMP(6) - INTERVAL ? MINUTE)) AS overdue,
              |       TIMESTAMPDIFF(SECOND, COALESCE(MIN(committed_at), UTC_TIMESTAMP(6)), UTC_TIMESTAMP(6)) AS oldest
              |FROM pekko_sync_cdc_group_ledger""".stripMargin
          else
            """SELECT COUNT(*) AS n,
              |       SUM(CASE WHEN committed_at < DATEADD('MINUTE', -?, CURRENT_TIMESTAMP) THEN 1 ELSE 0 END) AS overdue,
              |       DATEDIFF('SECOND', COALESCE(MIN(committed_at), CURRENT_TIMESTAMP), CURRENT_TIMESTAMP) AS oldest
              |FROM pekko_sync_cdc_group_ledger""".stripMargin)) { ps =>
        ps.setInt(1, retentionMinutes)
        using(ps.executeQuery()) { rs =>
          if (!rs.next()) None
          else
            Some(
              LedgerGrowth(
                rs.getLong("n"),
                rs.getLong("overdue"),
                math.max(0L, rs.getLong("oldest"))))
        }
      }
    catch { case NonFatal(_) => None }

  def validateBatchLedger(connection: Connection): Unit = {
    val sql =
      s"""SELECT batch_id, workflow_id, execution_id, source_node_id, partition_id, batch_sequence,
         |       cursor_kind, cursor_value, upper_bound, source_rows, target_rows, committed_at
         |FROM $BatchLedgerTable WHERE 1 = 0""".stripMargin
    using(connection.prepareStatement(sql))(_.executeQuery().close())
  }

  def findBatchLedger(connection: Connection, batchId: String): Option[LedgerRecord] = {
    val sql =
      s"""SELECT workflow_id, execution_id, source_node_id, partition_id, batch_sequence, cursor_kind,
         |       cursor_value, upper_bound, source_rows, target_rows
         |FROM $BatchLedgerTable WHERE batch_id = ?""".stripMargin
    using(connection.prepareStatement(sql)) { ps =>
      ps.setString(1, batchId)
      using(ps.executeQuery()) { rows =>
        Option.when(rows.next()) {
          LedgerRecord(
            batchId,
            rows.getString("workflow_id"),
            rows.getString("execution_id"),
            BatchCheckpoint(
              rows.getString("source_node_id"),
              rows.getString("partition_id"),
              rows.getLong("batch_sequence"),
              batchId,
              SourceCursor(
                rows.getString("cursor_kind"),
                rows.getString("cursor_value"),
                rows.getString("upper_bound")),
              rows.getLong("source_rows"),
              rows.getLong("target_rows")
            )
          )
        }
      }
    }
  }

  def insertBatchLedger(connection: Connection, record: LedgerRecord): Unit = {
    val sql =
      s"""INSERT INTO $BatchLedgerTable (
         |  batch_id, workflow_id, execution_id, source_node_id, partition_id,
         |  batch_sequence, cursor_kind, cursor_value, upper_bound, source_rows, target_rows
         |) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin
    using(connection.prepareStatement(sql)) { ps =>
      val cp = record.checkpoint
      ps.setString(1, record.batchId)
      ps.setString(2, record.workflowId)
      ps.setString(3, record.executionId)
      ps.setString(4, cp.sourceNodeId)
      ps.setString(5, cp.partitionId)
      ps.setLong(6, cp.batchSequence)
      ps.setString(7, cp.cursor.kind)
      ps.setString(8, cp.cursor.value)
      ps.setString(9, cp.cursor.upperBound)
      ps.setLong(10, cp.sourceRowsScanned)
      ps.setLong(11, cp.targetRowsWritten)
      ps.executeUpdate()
      ()
    }
  }

  def isDuplicateKey(error: SQLException): Boolean =
    error.getErrorCode == 1062 || Option(error.getSQLState).exists(s => s == "23505" || s == "23000")

  private def using[A <: AutoCloseable, B](resource: A)(body: A => B): B =
    try body(resource)
    finally if (resource != null) resource.close()
}
