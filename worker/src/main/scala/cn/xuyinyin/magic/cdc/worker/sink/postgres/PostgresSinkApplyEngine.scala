package cn.xuyinyin.magic.cdc.worker.sink.postgres

import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  BatchCommitResult,
  CdcCapturedBatch,
  CdcExecutionException,
  CdcOperation,
  Committed,
  ExecutionFailure
}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import spray.json._

import java.math.{BigDecimal => JBigDecimal}
import java.sql.{Connection, PreparedStatement, SQLException, Types}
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
    ledgerTable: String = "pekko_sync_cdc_group_ledger") {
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
        val identityCanonical = CdcGroup.canonical(batch.cursor.upperBound.parseJson)
        val existing          = loadExistingLedgerHashes(conn, subscriptionId, groups.map(_.groupId))
        val pending           = Vector.newBuilder[(CdcGroup, String, String)]

        groups.foreach { group =>
          val evidenceJson = computeEvidenceCanonical(identityCanonical, group)
          val evidenceHash = CdcGroup.hash(evidenceJson)
          existing.get(group.groupId) match {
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
              pending += ((group, evidenceHash, evidenceJson))
          }
        }

        val toApply = pending.result()
        if (toApply.isEmpty) {
          conn.rollback()
          AlreadyCommitted(checkpoint)
        } else {
          insertLedgerBatch(conn, subscriptionId, toApply)
          toApply.foreach { case (group, _, _) =>
            group.members.foreach { case (_, envelope) =>
              applyEnvelope(conn, envelope)
            }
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
        catch { case _: Throwable => () }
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

  private def applyEnvelope(conn: Connection, envelope: CdcEnvelope): Unit =
    envelope.op match {
      case CdcOperation.Read | CdcOperation.Create | CdcOperation.Update =>
        val after   = envelope.after.getOrElse(throw new IllegalArgumentException("upsert requires after image"))
        val columns = after.fields.keys.toVector.sorted
        val isH2    = "H2".equalsIgnoreCase(conn.getMetaData.getDatabaseProductName)
        val sql =
          if (isH2)
            PostgresSinkApplyEngine.buildH2MergeSql(config.targetTable, columns, config.primaryKeyColumns)
          else
            PostgresSinkApplyEngine.buildOnConflictUpsertSql(config.targetTable, columns, config.primaryKeyColumns)
        val ps = conn.prepareStatement(sql)
        try {
          columns.zipWithIndex.foreach { case (col, idx) =>
            bindJsonScalar(ps, idx + 1, after.fields(col))
          }
          ps.executeUpdate()
        } finally ps.close()

      case CdcOperation.Delete =>
        val whereClause = config.primaryKeyColumns.map(k => s""""$k" = ?""").mkString(" AND ")
        val sql         = s"""DELETE FROM "${config.targetTable}" WHERE $whereClause"""
        val ps          = conn.prepareStatement(sql)
        try {
          config.primaryKeyColumns.zipWithIndex.foreach { case (k, idx) =>
            val value = envelope.key.fields
              .getOrElse(k, throw new IllegalArgumentException(s"missing primary key column '$k' in delete envelope"))
            bindJsonScalar(ps, idx + 1, value)
          }
          ps.executeUpdate()
        } finally ps.close()
    }

  private def bindJsonScalar(ps: PreparedStatement, index: Int, value: JsValue): Unit =
    value match {
      case JsNull       => ps.setNull(index, Types.NULL)
      case JsBoolean(b) => ps.setBoolean(index, b)
      case JsString(s)  => ps.setString(index, s)
      case JsNumber(num) =>
        if (num.isValidLong) ps.setLong(index, num.toLongExact)
        else ps.setBigDecimal(index, new JBigDecimal(num.toString))
      case other =>
        throw new IllegalArgumentException(s"unsupported non-scalar JSON value in PostgreSQL sink: $other")
    }

  private def safeRollback(conn: Connection): Unit =
    try conn.rollback()
    catch { case _: Throwable => () }
}
