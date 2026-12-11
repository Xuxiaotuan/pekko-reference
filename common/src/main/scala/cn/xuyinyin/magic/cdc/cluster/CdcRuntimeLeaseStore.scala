package cn.xuyinyin.magic.cdc.cluster

import scala.util.control.NonFatal

import java.sql.{Connection, PreparedStatement}
import java.util.UUID

/** Records the schema contract actually applied by each runtime initializer. */
object CdcRuntimeSchemaVersion {
  val leaseVersion  = 7
  val taskVersion   = 4
  val leaseChecksum = "cdc-runtime-lease-v5-two-role-lease-id-progress-id"
  val taskChecksum  = "cdc-task-store-v4-capture-readiness-projection"

  def record(connection: Connection, version: Int, checksum: String): Unit = {
    val select =
      connection.prepareStatement("SELECT checksum FROM pekko_cdc_runtime_schema_version WHERE version=? FOR UPDATE")
    try {
      select.setInt(1, version)
      val rows = select.executeQuery()
      try {
        if (rows.next())
          require(rows.getString(1) == checksum, s"runtime schema checksum conflict for version $version")
        else {
          val insert = connection.prepareStatement(
            "INSERT INTO pekko_cdc_runtime_schema_version(version,checksum,applied_at) VALUES(?,?,?)")
          try {
            insert.setInt(1, version)
            insert.setString(2, checksum)
            insert.setLong(3, System.currentTimeMillis())
            insert.executeUpdate()
          } finally insert.close()
        }
      } finally rows.close()
    } finally select.close()
  }
}

/**
 * Single-owner capture lease store (`pekko_cdc_capture_owner_v1`) used by `pekko-cdc-capture`
 * to ensure at most one Debezium binlog reader runs per capture domain.
 */
final class CdcRuntimeLeaseStore(open: () => Connection) {
  private val defaultLeaseMillis = 5000L

  private def withConnection[A](f: Connection => A): A = {
    val connection = open()
    try f(connection)
    finally connection.close()
  }

  private def transaction[A](f: Connection => A): A = withConnection { connection =>
    val previous = connection.getAutoCommit
    connection.setAutoCommit(false)
    try {
      val result = f(connection)
      connection.commit()
      result
    } catch {
      case error: Throwable =>
        try connection.rollback()
        catch { case NonFatal(_) => () } // swallowed: rollback on the failure path; the original error is rethrown immediately after
        throw error
    } finally connection.setAutoCommit(previous)
  }

  def initialize(): Unit = transaction { connection =>
    val ddl = Vector(
      """CREATE TABLE IF NOT EXISTS pekko_cdc_runtime_schema_version(
        |  version    INT PRIMARY KEY,
        |  checksum   CHAR(64) NOT NULL,
        |  applied_at BIGINT NOT NULL
        |)""".stripMargin,
      """CREATE TABLE IF NOT EXISTS pekko_cdc_capture_subscription_v1(
        |  task_id                 CHAR(64) PRIMARY KEY,
        |  capture_id              VARCHAR(64) NOT NULL,
        |  request_id              VARCHAR(128) NOT NULL,
        |  table_name              VARCHAR(128) NOT NULL,
        |  generation              VARCHAR(128) NOT NULL,
        |  desired_state           VARCHAR(32) NOT NULL,
        |  state                   VARCHAR(32) NOT NULL,
        |  control_revision        BIGINT NOT NULL,
        |  capture_readiness       VARCHAR(32) NOT NULL,
        |  initialization_evidence LONGTEXT NULL,
        |  b_offset                LONGTEXT NULL,
        |  high_offset             LONGTEXT NULL,
        |  f_offset                LONGTEXT NULL,
        |  k_offset                LONGTEXT NULL,
        |  owner_attempt           VARCHAR(128) NULL,
        |  capture_owner_epoch     BIGINT NULL,
        |  capture_lease_id        VARCHAR(128) NULL,
        |  readiness_digest        CHAR(64) NULL,
        |  updated_at              BIGINT NOT NULL,
        |  UNIQUE(capture_id, table_name, generation),
        |  INDEX subscription_reconcile(capture_id, desired_state, state)
        |)""".stripMargin,
      """CREATE TABLE IF NOT EXISTS pekko_cdc_capture_owner_v1(
        |  capture_id           VARCHAR(64) PRIMARY KEY,
        |  source_lineage       VARCHAR(255) NOT NULL,
        |  owner_attempt        VARCHAR(128) NOT NULL,
        |  owner_epoch          BIGINT NOT NULL,
        |  incarnation          VARCHAR(128) NOT NULL,
        |  state                VARCHAR(32) NOT NULL,
        |  reader_session       VARCHAR(128) NULL,
        |  source_offset_digest CHAR(64) NULL,
        |  release_proof_id     VARCHAR(128) NULL,
        |  lease_expires_at     BIGINT NULL,
        |  last_heartbeat_at    BIGINT NULL,
        |  control_revision     BIGINT NOT NULL DEFAULT 0,
        |  fence_token_hash     CHAR(64) NULL,
        |  lease_id             VARCHAR(128) NULL,
        |  drain_started_at     BIGINT NULL,
        |  drain_deadline_at    BIGINT NULL,
        |  failure_code         VARCHAR(64) NULL,
        |  last_l_seq           BIGINT NULL,
        |  last_source_epoch    BIGINT NULL,
        |  updated_at           BIGINT NOT NULL,
        |  UNIQUE(capture_id, owner_attempt)
        |)""".stripMargin
    )
    ddl.foreach { sql =>
      val statement = connection.createStatement()
      try statement.executeUpdate(sql)
      finally statement.close()
    }
    CdcRuntimeSchemaVersion.record(
      connection,
      CdcRuntimeSchemaVersion.leaseVersion,
      CdcRuntimeSchemaVersion.leaseChecksum)
  }

  private def queryOne(statement: PreparedStatement): Option[Map[String, String]] = {
    val result = statement.executeQuery()
    try {
      if (!result.next()) None
      else {
        val metadata = result.getMetaData
        Some((1 to metadata.getColumnCount).map { index =>
          metadata.getColumnLabel(index) -> result.getString(index)
        }.toMap)
      }
    } finally result.close()
  }

  def acquireCapture(captureId: String, sourceLineage: String, incarnation: String): Option[CaptureLease] =
    transaction { connection =>
      val current =
        connection.prepareStatement(
          "SELECT owner_attempt,owner_epoch,state FROM pekko_cdc_capture_owner_v1 WHERE capture_id=? FOR UPDATE")
      current.setString(1, captureId)
      val row =
        try queryOne(current)
        finally current.close()
      val allowed = row.forall(r => Set("STOPPED", "RELEASED").contains(r("state")))
      if (!allowed) None
      else {
        val attempt = UUID.randomUUID().toString
        val leaseId = UUID.randomUUID().toString
        val epoch   = row.map(_("owner_epoch").toLong + 1L).getOrElse(1L)
        val statement = connection.prepareStatement(
          "INSERT INTO pekko_cdc_capture_owner_v1(capture_id,source_lineage,owner_attempt,owner_epoch,incarnation,lease_id,state,updated_at) VALUES(?,?,?,?,?,?,?,?) " +
            "ON DUPLICATE KEY UPDATE source_lineage=VALUES(source_lineage),owner_attempt=VALUES(owner_attempt),owner_epoch=VALUES(owner_epoch),incarnation=VALUES(incarnation),lease_id=VALUES(lease_id),state=VALUES(state),updated_at=VALUES(updated_at)")
        try {
          statement.setString(1, captureId)
          statement.setString(2, sourceLineage)
          statement.setString(3, attempt)
          statement.setLong(4, epoch)
          statement.setString(5, incarnation)
          statement.setString(6, leaseId)
          statement.setString(7, "ACQUIRING")
          statement.setLong(8, System.currentTimeMillis())
          statement.executeUpdate()
        } finally statement.close()
        Some(CaptureLease(captureId, sourceLineage, attempt, epoch, incarnation, Some(leaseId)))
      }
    }

  def currentCapture(captureId: String): Option[CaptureOwnerSnapshot] = withConnection { connection =>
    val statement = connection.prepareStatement(
      "SELECT source_lineage,owner_attempt,owner_epoch,incarnation,lease_id,state,updated_at,lease_expires_at " +
        "FROM pekko_cdc_capture_owner_v1 WHERE capture_id=?")
    try {
      statement.setString(1, captureId)
      queryOne(statement).map { row =>
        CaptureOwnerSnapshot(
          CaptureLease(
            captureId,
            row("source_lineage"),
            row("owner_attempt"),
            row("owner_epoch").toLong,
            row("incarnation"),
            Option(row("lease_id"))),
          row("state"),
          row("updated_at").toLong,
          Option(row("lease_expires_at")).map(_.toLong))
      }
    } finally statement.close()
  }

  def markCaptureActive(lease: CaptureLease): Boolean = updateCaptureState(lease, "ACQUIRING", "ACTIVE")

  /**
   * Signals "I am leaving" while keeping a **bounded** expiry.
   *
   * `releaseCapture` clears `lease_expires_at` to NULL, which is right for a clean stop the owner
   * performs itself, but wrong for a drain: if the pod is SIGKILLed a moment later, a NULL expiry never
   * expires, and the successor waits forever on a lock that MySQL has not reaped yet. A drain therefore
   * carries a grace deadline so the row becomes takeable even if the process dies mid-handover.
   */
  def markDraining(lease: CaptureLease, graceMillis: Long): Boolean = transaction { connection =>
    require(graceMillis > 0L, "invalid drain grace")
    val now     = System.currentTimeMillis()
    val statement = connection.prepareStatement(
      "UPDATE pekko_cdc_capture_owner_v1 SET state='DRAINING', lease_expires_at=?, updated_at=? " +
        "WHERE capture_id=? AND owner_attempt=? AND owner_epoch=? AND incarnation=? " +
        "AND (lease_id IS NULL OR lease_id=?)")
    try {
      statement.setLong(1, now + graceMillis)
      statement.setLong(2, now)
      statement.setString(3, lease.captureId)
      statement.setString(4, lease.ownerAttempt)
      statement.setLong(5, lease.ownerEpoch)
      statement.setString(6, lease.incarnation)
      lease.leaseId match {
        case Some(value) => statement.setString(7, value); case None => statement.setObject(7, null)
      }
      statement.executeUpdate() == 1
    } finally statement.close()
  }

  def renewCapture(lease: CaptureLease, ttlMillis: Long = defaultLeaseMillis): Boolean = transaction { connection =>
    require(ttlMillis > 0L, "invalid capture lease ttl")
    val now = System.currentTimeMillis()
    val statement = connection.prepareStatement(
      "UPDATE pekko_cdc_capture_owner_v1 SET last_heartbeat_at=?,lease_expires_at=?,control_revision=control_revision+1,updated_at=? " +
        "WHERE capture_id=? AND owner_attempt=? AND owner_epoch=? AND incarnation=? AND state='ACTIVE' " +
        "AND (lease_expires_at IS NULL OR lease_expires_at>?) AND (lease_id IS NULL OR lease_id=?)")
    try {
      statement.setLong(1, now)
      statement.setLong(2, now + ttlMillis)
      statement.setLong(3, now)
      statement.setString(4, lease.captureId)
      statement.setString(5, lease.ownerAttempt)
      statement.setLong(6, lease.ownerEpoch)
      statement.setString(7, lease.incarnation)
      statement.setLong(8, now)
      lease.leaseId match {
        case Some(value) => statement.setString(9, value); case None => statement.setObject(9, null)
      }
      statement.executeUpdate() == 1
    } finally statement.close()
  }

  def releaseCapture(lease: CaptureLease, state: String = "STOPPED"): Boolean = {
    require(Set("DRAINING", "STOPPED", "UNKNOWN").contains(state), "invalid capture release state")
    transaction { connection =>
      val sql =
        """UPDATE pekko_cdc_capture_owner_v1
          |SET state = ?, lease_expires_at = NULL, updated_at = ?
          |WHERE capture_id = ? AND owner_attempt = ? AND owner_epoch = ? AND incarnation = ?
          |  AND (lease_id IS NULL OR lease_id = ?)""".stripMargin
      val statement = connection.prepareStatement(sql)
      try {
        statement.setString(1, state)
        statement.setLong(2, System.currentTimeMillis())
        statement.setString(3, lease.captureId)
        statement.setString(4, lease.ownerAttempt)
        statement.setLong(5, lease.ownerEpoch)
        statement.setString(6, lease.incarnation)
        lease.leaseId match {
          case Some(value) => statement.setString(7, value); case None => statement.setObject(7, null)
        }
        statement.executeUpdate() == 1
      } finally statement.close()
    }
  }

  private def updateCaptureState(lease: CaptureLease, expected: String, next: String): Boolean =
    transaction { connection =>
      val sql =
        """UPDATE pekko_cdc_capture_owner_v1
          |SET state = ?, lease_expires_at = NULL, updated_at = ?
          |WHERE capture_id = ? AND owner_attempt = ? AND owner_epoch = ? AND state = ? AND incarnation = ?
          |  AND (lease_id IS NULL OR lease_id = ?)""".stripMargin
      val statement = connection.prepareStatement(sql)
      try {
        statement.setString(1, next)
        statement.setLong(2, System.currentTimeMillis())
        statement.setString(3, lease.captureId)
        statement.setString(4, lease.ownerAttempt)
        statement.setLong(5, lease.ownerEpoch)
        statement.setString(6, expected)
        statement.setString(7, lease.incarnation)
        lease.leaseId match {
          case Some(value) => statement.setString(8, value); case None => statement.setObject(8, null)
        }
        statement.executeUpdate() == 1
      } finally statement.close()
    }
}
