package cn.xuyinyin.magic.cdc.control

import scala.util.control.NonFatal

import cn.xuyinyin.magic.cdc.cluster.CdcRuntimeSchemaVersion
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc

import java.sql.{Connection, SQLException}
import java.util.Locale

/** Initializes the v2 control-plane tables owned by CdcTaskStore and CdcCaptureRuntime. */
private[cdc] object CdcTaskStoreSchema {

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[CdcTaskStore])

  def initialize(jdbc: BootstrapJdbc, syncCaptureSubscriptions: (Connection, Vector[String], Long) => Unit): Unit =
    jdbc.connection { c =>
      import jdbc._
      logger.info(
        "CDC control JDBC endpoint={} database={}",
        c.getMetaData.getURL.replaceAll("(?i)(password=)[^&]*", "$1<redacted>"),
        Option(c.getCatalog).getOrElse(""))
      val mysql  = c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")
      val suffix = if (mysql) " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" else ""
      (Vector(
        """CREATE TABLE IF NOT EXISTS pekko_cdc_tasks_v1(
          |  task_id                 CHAR(64) PRIMARY KEY,
          |  capture_id              VARCHAR(64) NOT NULL,
          |  request_id              VARCHAR(128) NOT NULL,
          |  table_name              VARCHAR(128) NOT NULL,
          |  generation              VARCHAR(128) NOT NULL,
          |  target_table            VARCHAR(128) NOT NULL,
          |  definition_hash         CHAR(64) NOT NULL,
          |  desired_state           VARCHAR(32) NOT NULL,
          |  control_revision        BIGINT NOT NULL,
          |  phase                   VARCHAR(32) NOT NULL,
          |  journal_revision        BIGINT NOT NULL,
          |  execution_id            VARCHAR(128),
          |  capture_readiness       VARCHAR(32) NOT NULL,
          |  initialization_evidence LONGTEXT,
          |  runtime_health          VARCHAR(32) NOT NULL,
          |  release_status          VARCHAR(32) NOT NULL,
          |  failure_code            VARCHAR(64),
          |  observed_at             BIGINT NOT NULL,
          |  last_verified_at        BIGINT,
          |  due_at                  BIGINT NOT NULL,
          |  grant_id                VARCHAR(64),
          |  grant_owner             VARCHAR(128),
          |  continuation_json       LONGTEXT,
          |  continuation_owner      VARCHAR(128),
          |  cancel_evidence         VARCHAR(32),
          |  work_pool               VARCHAR(16) NOT NULL,
          |  schedulable             BOOLEAN NOT NULL,
          |  delta_after             BIGINT NOT NULL DEFAULT 0,
          |  wake_seq                BIGINT NOT NULL DEFAULT 0,
          |  UNIQUE(capture_id, request_id),
          |  UNIQUE(capture_id, table_name, generation)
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
          |  reader_session       VARCHAR(128),
          |  source_offset_digest CHAR(64),
          |  release_proof_id     VARCHAR(128),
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
          |  UNIQUE KEY capture_owner_attempt(capture_id, owner_attempt)
          |)""".stripMargin,
        """CREATE TABLE IF NOT EXISTS pekko_cdc_runtime_schema_version(
          |  version    INT PRIMARY KEY,
          |  checksum   CHAR(64) NOT NULL,
          |  applied_at BIGINT NOT NULL
          |)""".stripMargin
      ) ++ CdcTaskBatchStore.schema).foreach(sql => update(c, sql + suffix))

      // The journal/snapshot schema lives in a bundled resource and used to be applied by hand. Creating it here is
      // what makes a fresh state database usable at all; the two manifest rewrites below explicitly tolerate the
      // tables being absent, which is how the gap stayed invisible until a table tried to recover its journal.
      PersistenceSchema.ensure(c, mysql)

      def index(table: String, name: String, columns: String): Unit = {
        val rs    = c.getMetaData.getIndexInfo(c.getCatalog, null, table, false, false)
        var found = false
        try while (rs.next()) if (Option(rs.getString("INDEX_NAME")).exists(_.equalsIgnoreCase(name))) found = true
        finally rs.close()
        if (!found)
          try update(c, s"CREATE INDEX $name ON $table($columns)")
          catch {
            case e: SQLException =>
              val check  = c.getMetaData.getIndexInfo(c.getCatalog, null, table, false, false)
              var exists = false
              try
                while (check.next())
                  if (Option(check.getString("INDEX_NAME")).exists(_.equalsIgnoreCase(name))) exists = true
              finally check.close()
              if (!exists) throw e
          }
      }
      def ensureColumn(table: String, column: String, ddlType: String): Unit = {
        val rs    = c.getMetaData.getColumns(c.getCatalog, null, table, null)
        var found = false
        try while (rs.next()) if (Option(rs.getString("COLUMN_NAME")).exists(_.equalsIgnoreCase(column))) found = true
        finally rs.close()
        if (!found) {
          try update(c, s"ALTER TABLE $table ADD COLUMN $column $ddlType")
          catch {
            case e: SQLException =>
              val check  = c.getMetaData.getColumns(c.getCatalog, null, table, null)
              var exists = false
              try
                while (check.next())
                  if (Option(check.getString("COLUMN_NAME")).exists(_.equalsIgnoreCase(column))) exists = true
              finally check.close()
              if (!exists) throw e
          }
        }
      }
      ensureColumn("pekko_cdc_tasks_v1", "failure_detail", "TEXT NULL")
      ensureColumn("pekko_cdc_tasks_v1", "retry_count", "INT NOT NULL DEFAULT 0")
      ensureColumn("pekko_cdc_tasks_v1", "target_id", "VARCHAR(64) NULL")
      ensureColumn("pekko_cdc_tasks_v1", "projection_json", "LONGTEXT NULL")
      ensureColumn("pekko_cdc_tasks_v1", "replaces_task_id", "CHAR(64) NULL")
      ensureColumn("pekko_cdc_tasks_v1", "activation_bucket", "SMALLINT NOT NULL DEFAULT -1")

      index("pekko_cdc_tasks_v1", "cdc_task_ready_v1", "capture_id,work_pool,schedulable,due_at,task_id")
      index("pekko_cdc_tasks_v1", "cdc_task_wake_bucket_v1", "desired_state,schedulable,activation_bucket,task_id")
      index("pekko_cdc_capture_subscription_v1", "idx_sub_capture_updated", "capture_id,updated_at")
      index("pekko_cdc_capture_subscription_v1", "idx_sub_reconcile_cursor", "capture_id,task_id")

      val projectionNow = System.currentTimeMillis()
      // Migrate pre-3-module-split EventSourced manifests in colocated State DB if present.
      try
        update(
          c,
          "UPDATE event_journal SET event_ser_manifest = REPLACE(event_ser_manifest, 'cn.xuyinyin.magic.cdc.bootstrap.', 'cn.xuyinyin.magic.cdc.journal.') WHERE event_ser_manifest LIKE 'cn.xuyinyin.magic.cdc.bootstrap.%'")
      catch { case NonFatal(_) => () } // swallowed: column renamed in a later schema version; PersistenceSchema.ensure made the table itself
      try
        update(
          c,
          "UPDATE snapshot SET snapshot_ser_manifest = REPLACE(snapshot_ser_manifest, 'cn.xuyinyin.magic.cdc.bootstrap.', 'cn.xuyinyin.magic.cdc.journal.') WHERE snapshot_ser_manifest LIKE 'cn.xuyinyin.magic.cdc.bootstrap.%'")
      catch { case NonFatal(_) => () } // swallowed: column renamed in a later schema version; PersistenceSchema.ensure made the table itself
      // Finalize ONLY provably pre-execution tasks whose desired_state was already CANCELED.
      // Activated or B-bound tasks must stay in CANCELING (schedulable = TRUE) across restarts so
      // the worker drains up to K and releases target ownership before reaching CANCELED.
      update(
        c,
        "UPDATE pekko_cdc_tasks_v1 SET phase='CANCELED',schedulable=FALSE,cancel_evidence=COALESCE(cancel_evidence,'CANCELED_RECONCILED') WHERE desired_state='CANCELED' AND phase<>'CANCELED' AND initialization_evidence IS NULL AND execution_id IS NULL AND capture_readiness NOT IN ('CAPTURE_READY','CAPTURE_STOPPED')")
      // Backfill deterministic activation_bucket for legacy rows created before P1-1 partition pushdown.
      val unbucketed = query(c, "SELECT task_id FROM pekko_cdc_tasks_v1 WHERE activation_bucket < 0 ORDER BY task_id")
        .map(_("task_id"))
      unbucketed.grouped(200).foreach { batch =>
        val cases = batch.map(_ => "WHEN ? THEN ?").mkString(" ")
        val ids   = batch.map(_ => "?").mkString(", ")
        val sql =
          s"UPDATE pekko_cdc_tasks_v1 SET activation_bucket = CASE task_id $cases ELSE activation_bucket END WHERE task_id IN ($ids)"
        val params: Vector[Any] =
          batch.flatMap(id => Vector[Any](id, CdcTaskStore.activationBucketOf(id))) ++ batch
        update(c, sql, params: _*)
      }
      // Projected in batches, not row by row: see CdcTaskStore.syncCaptureSubscriptions for the cold-start failure
      // this replaced (two pods contending on per-row locks at 10,000 queued tasks).
      syncCaptureSubscriptions(
        c,
        query(c, "SELECT task_id FROM pekko_cdc_tasks_v1 ORDER BY task_id").map(_("task_id")),
        projectionNow)
      CdcRuntimeSchemaVersion.record(c, CdcRuntimeSchemaVersion.taskVersion, CdcRuntimeSchemaVersion.taskChecksum)
    }
}
