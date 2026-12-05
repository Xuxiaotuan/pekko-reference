package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  CdcExecutionException,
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

  private val BatchLedgerTable = "pekko_sync_batch_ledger"

  def fetchExistingGroupLedger(connection: Connection, groupIds: Vector[String]): Map[String, String] =
    if (groupIds.isEmpty) Map.empty
    else {
      val result = Map.newBuilder[String, String]
      groupIds.distinct.grouped(500).foreach { chunk =>
        val placeholders = chunk.map(_ => "?").mkString(",")
        val sql =
          s"SELECT group_id, evidence FROM pekko_sync_cdc_group_ledger WHERE group_id IN ($placeholders) FOR UPDATE"
        using(connection.prepareStatement(sql)) { stmt =>
          chunk.zipWithIndex.foreach { case (gid, idx) => stmt.setString(idx + 1, gid) }
          using(stmt.executeQuery()) { rows =>
            while (rows.next()) result += (rows.getString(1) -> rows.getString(2))
          }
        }
      }
      result.result()
    }

  def insertGroupLedgerBatch(
      statements: JdbcStatementScope,
      entries: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])]): Unit =
    if (entries.nonEmpty) {
      val insert = statements.prepare("INSERT INTO pekko_sync_cdc_group_ledger(group_id, evidence) VALUES (?, ?)")
      entries.foreach { case (group, evidence, _) =>
        insert.setString(1, group.groupId)
        insert.setString(2, evidence)
        insert.addBatch()
      }
      insert.executeBatch()
      ()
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

  def ensureTrimIndexAndDeleteExpired(
      trimConn: Connection,
      retentionMinutes: Int,
      indexAlreadyVerified: Boolean): Boolean = {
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
        case NonFatal(_) => indexReady = true
      }
    }

    val deleteSql =
      "DELETE FROM pekko_sync_cdc_group_ledger WHERE committed_at < (UTC_TIMESTAMP(6) - INTERVAL ? MINUTE) LIMIT 5000"
    using(trimConn.prepareStatement(deleteSql)) { del =>
      del.setInt(1, retentionMinutes)
      del.executeUpdate()
    }
    indexReady
  }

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
