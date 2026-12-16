package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.control.CdcTaskStore
import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc

import java.sql.{Connection, SQLException}

/**
 * DDL schema definitions and startup structural verification for the MySQL capture log (`L`).
 */
private[cdc] object CaptureStoreSchema {

  private val TableEngineSuffix = " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin"

  private val DdlStatements: Vector[String] = Vector(
    """CREATE TABLE IF NOT EXISTS pekko_capture_readers(
      |  capture_id VARCHAR(64) PRIMARY KEY,
      |  lineage    VARCHAR(255) NOT NULL,
      |  next_seq   BIGINT NOT NULL,
      |  used_bytes BIGINT NOT NULL,
      |  frontier   LONGTEXT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_fences(
      |  capture_id      VARCHAR(64),
      |  fence_id        VARCHAR(128),
      |  operation_id    CHAR(64) NOT NULL,
      |  subscription_id VARCHAR(128) NOT NULL,
      |  action          VARCHAR(16) NOT NULL,
      |  context_json    LONGTEXT NOT NULL,
      |  point_json      TEXT NULL,
      |  seq             BIGINT NULL,
      |  covered_seq     BIGINT NULL,
      |  PRIMARY KEY(capture_id, fence_id),
      |  UNIQUE KEY operation(capture_id, operation_id)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_schemas(
      |  capture_id VARCHAR(64),
      |  table_name VARCHAR(128),
      |  schema_id  CHAR(64) NOT NULL,
      |  definition LONGTEXT NOT NULL,
      |  PRIMARY KEY(capture_id, table_name)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_subscriptions(
      |  capture_id        VARCHAR(64),
      |  request_id        VARCHAR(128),
      |  table_name        VARCHAR(128) NOT NULL,
      |  generation        VARCHAR(128) NOT NULL,
      |  status            VARCHAR(32) NOT NULL,
      |  schema_id         CHAR(64) NOT NULL,
      |  b_point           TEXT NULL,
      |  k_point           TEXT NULL,
      |  b_seq             BIGINT NULL,
      |  last_group_seq    BIGINT NULL,
      |  activation_bucket SMALLINT NOT NULL DEFAULT -1,
      |  PRIMARY KEY(capture_id, request_id),
      |  INDEX table_route(capture_id, table_name),
      |  INDEX sub_stream_bucket_v1(capture_id, status, activation_bucket, request_id)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_gc_state_v1(
      |  capture_id       VARCHAR(64) PRIMARY KEY,
      |  discovery_status VARCHAR(16) NOT NULL,
      |  barrier_status   VARCHAR(16) NOT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_consumers_v1(
      |  capture_id       VARCHAR(64) NOT NULL,
      |  consumer_id      CHAR(64) NOT NULL,
      |  consumer_kind    VARCHAR(16) NOT NULL,
      |  subscription_id  VARCHAR(128) NOT NULL,
      |  source_node      VARCHAR(128) NOT NULL,
      |  journal_floor    BIGINT NOT NULL,
      |  audit_floor      BIGINT NOT NULL,
      |  observed_floor   BIGINT NOT NULL,
      |  journal_revision BIGINT NOT NULL,
      |  checkpoint_id    VARCHAR(128) NOT NULL,
      |  PRIMARY KEY(capture_id, consumer_id),
      |  INDEX consumer_route(capture_id, subscription_id, observed_floor)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_epochs_v1(
      |  capture_id VARCHAR(64) PRIMARY KEY,
      |  next_epoch BIGINT NOT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_ack_checkpoints_v1(
      |  capture_id                VARCHAR(64) PRIMARY KEY,
      |  checkpoint_seq            BIGINT NOT NULL,
      |  checkpoint_digest         CHAR(64) NOT NULL,
      |  updated_at                BIGINT NOT NULL,
      |  gc_blocked                TINYINT(1) NOT NULL DEFAULT 0,
      |  gc_block_reason           VARCHAR(255) NULL,
      |  gc_permit_epoch           BIGINT NOT NULL DEFAULT 0,
      |  gc_permit_expires_at      BIGINT NOT NULL DEFAULT 0,
      |  gc_permit_owner_attempt   VARCHAR(128) NULL,
      |  gc_permit_offset_verified TINYINT(1) NOT NULL DEFAULT 0
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_log(
      |  capture_id      VARCHAR(64),
      |  seq             BIGINT,
      |  source_key      CHAR(64) NOT NULL,
      |  kind            VARCHAR(16) NOT NULL,
      |  table_name      VARCHAR(128) NOT NULL,
      |  subscription_id VARCHAR(128) NOT NULL,
      |  schema_id       CHAR(64) NOT NULL,
      |  payload         LONGTEXT NOT NULL,
      |  digest          CHAR(64) NOT NULL,
      |  point_json      TEXT NULL,
      |  resume_json     LONGTEXT NULL,
      |  PRIMARY KEY(capture_id, seq),
      |  INDEX occurrence(capture_id, source_key),
      |  INDEX deliveries(capture_id, subscription_id, seq),
      |  INDEX idx_capture_table_kind(capture_id, table_name, kind, subscription_id),
      |  INDEX idx_capture_kind_seq(capture_id, kind, seq),
      |  INDEX idx_capture_seq(seq)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_log_pinned(
      |  capture_id      VARCHAR(64),
      |  seq             BIGINT,
      |  source_key      CHAR(64) NOT NULL,
      |  kind            VARCHAR(16) NOT NULL,
      |  table_name      VARCHAR(128) NOT NULL,
      |  subscription_id VARCHAR(128) NOT NULL,
      |  schema_id       CHAR(64) NOT NULL,
      |  payload         LONGTEXT NOT NULL,
      |  digest          CHAR(64) NOT NULL,
      |  point_json      TEXT NULL,
      |  resume_json     LONGTEXT NULL,
      |  PRIMARY KEY(capture_id, seq),
      |  UNIQUE KEY occurrence_pinned(capture_id, source_key),
      |  INDEX idx_pinned_table_kind(capture_id, table_name, kind, subscription_id),
      |  INDEX idx_pinned_kind_seq(capture_id, kind, seq)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_drain_v1(
      |  capture_id         VARCHAR(64) NOT NULL,
      |  request_id         VARCHAR(128) NOT NULL,
      |  generation         VARCHAR(128) NOT NULL,
      |  lineage            VARCHAR(255) NOT NULL,
      |  b_seq              BIGINT NULL,
      |  k_seq              BIGINT NOT NULL,
      |  k_digest           CHAR(64) NOT NULL,
      |  required_group_seq BIGINT NOT NULL,
      |  mode               VARCHAR(24) NOT NULL,
      |  state              VARCHAR(16) NOT NULL,
      |  version            BIGINT NOT NULL,
      |  execution_id       VARCHAR(128) NULL,
      |  verified_floor     BIGINT NOT NULL DEFAULT 0,
      |  release_proof_ref  VARCHAR(255) NULL,
      |  reason             VARCHAR(255) NULL,
      |  updated_at         BIGINT NOT NULL,
      |  PRIMARY KEY(capture_id, request_id, generation),
      |  INDEX idx_drain_capture_state(capture_id, state, request_id)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_capture_partition_ops_v1(
      |  partition_name   VARCHAR(64) PRIMARY KEY,
      |  lower_inclusive  BIGINT NOT NULL,
      |  upper_exclusive  BIGINT NOT NULL,
      |  state            VARCHAR(24) NOT NULL,
      |  archived_rows    INT NOT NULL DEFAULT 0,
      |  freed_bytes_json LONGTEXT NOT NULL,
      |  updated_at       BIGINT NOT NULL
      |)""".stripMargin
  )

  private def ensureIndex(
      jdbc: FencedJdbc,
      conn: Connection,
      table: String,
      name: String,
      columns: String): Unit = {
    def exists: Boolean = {
      val rs    = conn.getMetaData.getIndexInfo(conn.getCatalog, null, table, false, false)
      var found = false
      try while (rs.next()) if (Option(rs.getString("INDEX_NAME")).exists(_.equalsIgnoreCase(name))) found = true
      finally rs.close()
      found
    }
      if (!exists) {
      try jdbc.update(conn, s"CREATE INDEX $name ON $table($columns)")
      catch {
        // MySQL has no `CREATE INDEX IF NOT EXISTS`; a concurrent/losing creator is success if the
        // index is visible now. Any other SQL failure still propagates.
        case e: SQLException => if (!exists) throw e
      }
    }
  }

  private def ensureColumn(
      jdbc: FencedJdbc,
      conn: Connection,
      table: String,
      column: String,
      definition: String): Unit = {
    def exists: Boolean = {
      val rs    = conn.getMetaData.getColumns(conn.getCatalog, null, table, null)
      var found = false
      try
        while (rs.next())
          if (Option(rs.getString("COLUMN_NAME")).exists(_.equalsIgnoreCase(column))) found = true
      finally rs.close()
      found
    }
    if (!exists) {
      try jdbc.update(conn, s"ALTER TABLE $table ADD COLUMN $column $definition")
      catch {
        case e: SQLException => if (!exists) throw e
      }
    }
  }

  private def backfillLastGroupSeq(jdbc: FencedJdbc, conn: Connection, captureId: String): Unit = {
    val hasNull = jdbc
      .query(
        conn,
        "SELECT 1 FROM pekko_capture_subscriptions WHERE capture_id = ? AND last_group_seq IS NULL LIMIT 1",
        captureId)
      .nonEmpty
    if (hasNull) {
      val maxBySub = jdbc
        .query(
          conn,
          "SELECT subscription_id, MAX(seq) AS m FROM pekko_capture_log WHERE capture_id = ? AND kind = 'GROUP' GROUP BY subscription_id",
          captureId)
        .flatMap(r => Option(r("m")).map(v => r("subscription_id") -> v.toLong))
        .filter(_._2 > 0L)
      jdbc.update(
        conn,
        "UPDATE pekko_capture_subscriptions SET last_group_seq = 0 WHERE capture_id = ? AND last_group_seq IS NULL",
        captureId)
      maxBySub.grouped(256).foreach { chunk =>
        val cases = chunk
          .map(_ => "WHEN ? THEN CASE WHEN COALESCE(last_group_seq, 0) < ? THEN ? ELSE last_group_seq END")
          .mkString(" ")
        val ids = chunk.map(_ => "?").mkString(",")
        val sql =
          s"UPDATE pekko_capture_subscriptions SET last_group_seq = CASE request_id $cases ELSE last_group_seq END WHERE capture_id = ? AND request_id IN ($ids)"
        val args: Seq[Any] =
          chunk.flatMap { case (subId, m) => Vector[Any](subId, m, m) } ++ Vector[Any](captureId) ++ chunk.map(_._1)
        jdbc.update(conn, sql, args: _*)
      }
    }
  }

  private def backfillActivationBucket(jdbc: FencedJdbc, conn: Connection, captureId: String): Unit = {
    val unbucketed = jdbc
      .query(
        conn,
        "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id = ? AND activation_bucket < 0 ORDER BY request_id",
        captureId)
      .map(_("request_id"))
    unbucketed.grouped(200).foreach { batch =>
      val cases = batch.map(_ => "WHEN ? THEN ?").mkString(" ")
      val ids   = batch.map(_ => "?").mkString(", ")
      val sql =
        s"UPDATE pekko_capture_subscriptions SET activation_bucket = CASE request_id $cases ELSE activation_bucket END WHERE capture_id = ? AND request_id IN ($ids)"
      val params: Vector[Any] =
        batch.flatMap(id => Vector[Any](id, CdcTaskStore.activationBucketOf(id))) ++ Vector[Any](captureId) ++ batch
      jdbc.update(conn, sql, params: _*)
    }
  }

  private val VerifyInnoDbSql: String =
    """SELECT COUNT(*) AS total
      |FROM information_schema.tables
      |WHERE table_schema = DATABASE()
      |  AND table_name IN (
      |    'pekko_capture_readers',
      |    'pekko_capture_schemas',
      |    'pekko_capture_subscriptions',
      |    'pekko_capture_log',
      |    'pekko_capture_log_pinned',
      |    'pekko_capture_fences',
      |    'pekko_capture_gc_state_v1',
      |    'pekko_capture_consumers_v1',
      |    'pekko_capture_epochs_v1',
      |    'pekko_capture_drain_v1',
      |    'pekko_capture_partition_ops_v1'
      |  )
      |  AND engine = 'InnoDB'""".stripMargin

  def initialize(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      lineage: String,
      partitionStep: Long = CaptureLogPartitionManager.DefaultPartitionStep): Unit = {
    val mySql  = CaptureLogPartitionManager.isMySql(conn)
    val suffix = if (mySql) TableEngineSuffix else ""
    DdlStatements.foreach(ddl => jdbc.update(conn, ddl + suffix))
    ensureColumn(jdbc, conn, "pekko_capture_subscriptions", "last_group_seq", "BIGINT NULL")
    ensureColumn(jdbc, conn, "pekko_capture_subscriptions", "activation_bucket", "SMALLINT NOT NULL DEFAULT -1")
    ensureColumn(jdbc, conn, "pekko_capture_ack_checkpoints_v1", "gc_blocked", "TINYINT(1) NOT NULL DEFAULT 0")
    ensureColumn(jdbc, conn, "pekko_capture_ack_checkpoints_v1", "gc_block_reason", "VARCHAR(255) NULL")
    ensureColumn(jdbc, conn, "pekko_capture_ack_checkpoints_v1", "gc_permit_epoch", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn(jdbc, conn, "pekko_capture_ack_checkpoints_v1", "gc_permit_expires_at", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn(jdbc, conn, "pekko_capture_ack_checkpoints_v1", "gc_permit_owner_attempt", "VARCHAR(128) NULL")
    ensureColumn(
      jdbc,
      conn,
      "pekko_capture_ack_checkpoints_v1",
      "gc_permit_offset_verified",
      "TINYINT(1) NOT NULL DEFAULT 0")
    ensureIndex(
      jdbc,
      conn,
      "pekko_capture_subscriptions",
      "sub_stream_bucket_v1",
      "capture_id, status, activation_bucket, request_id")
    // `CREATE TABLE IF NOT EXISTS` leaves existing deployments untouched, so the quota sweep's
    // floor aggregation needs the index added explicitly. Without it every sweep scans all consumers.
    ensureIndex(
      jdbc,
      conn,
      "pekko_capture_consumers_v1",
      "consumer_route",
      "capture_id, subscription_id, observed_floor")
    if (mySql) {
      require(jdbc.query(conn, VerifyInnoDbSql).head("total") == "11", "capture state requires InnoDB")
      CaptureLogPartitionManager.ensureMySqlPartitioned(jdbc, conn, partitionStep)
    }
    backfillLastGroupSeq(jdbc, conn, captureId)
    backfillActivationBucket(jdbc, conn, captureId)

    val insertIgnoreReader =
      if (mySql) "INSERT IGNORE INTO pekko_capture_readers VALUES(?,?,1,0,NULL)"
      else
        "MERGE INTO pekko_capture_readers KEY(capture_id) VALUES(?, ?, COALESCE((SELECT next_seq FROM pekko_capture_readers WHERE capture_id=?), 1), COALESCE((SELECT used_bytes FROM pekko_capture_readers WHERE capture_id=?), 0), (SELECT frontier FROM pekko_capture_readers WHERE capture_id=?))"
    if (mySql) {
      jdbc.update(conn, insertIgnoreReader, captureId, lineage)
      jdbc.update(conn, "INSERT IGNORE INTO pekko_capture_epochs_v1 VALUES(?,0)", captureId)
      jdbc.update(conn, "INSERT IGNORE INTO pekko_capture_gc_state_v1 VALUES(?,'UNKNOWN','OPEN')", captureId)
    } else {
      if (jdbc.query(conn, "SELECT 1 FROM pekko_capture_readers WHERE capture_id=?", captureId).isEmpty)
        jdbc.update(conn, "INSERT INTO pekko_capture_readers VALUES(?,?,1,0,NULL)", captureId, lineage)
      if (jdbc.query(conn, "SELECT 1 FROM pekko_capture_epochs_v1 WHERE capture_id=?", captureId).isEmpty)
        jdbc.update(conn, "INSERT INTO pekko_capture_epochs_v1 VALUES(?,0)", captureId)
      if (jdbc.query(conn, "SELECT 1 FROM pekko_capture_gc_state_v1 WHERE capture_id=?", captureId).isEmpty)
        jdbc.update(conn, "INSERT INTO pekko_capture_gc_state_v1 VALUES(?,'UNKNOWN','OPEN')", captureId)
    }

    val headSql =
      """SELECT lineage,
        |       next_seq,
        |       GREATEST(
        |         (SELECT COALESCE(MAX(seq), 0) FROM pekko_capture_log WHERE capture_id = ?),
        |         (SELECT COALESCE(MAX(seq), 0) FROM pekko_capture_log_pinned WHERE capture_id = ?)
        |       ) AS maximum
        |FROM pekko_capture_readers
        |WHERE capture_id = ?""".stripMargin
    val head = jdbc.query(conn, headSql, captureId, captureId, captureId).head
    require(head("lineage") == lineage, "capture lineage changed")
    require(head("next_seq").toLong > head("maximum").toLong, "capture head inconsistent with L")
  }
}
