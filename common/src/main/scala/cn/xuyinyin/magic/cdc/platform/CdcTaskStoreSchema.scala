package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap.BootstrapJdbc
import cn.xuyinyin.magic.cdc.capture.CdcRuntimeSchemaVersion
import cn.xuyinyin.magic.cdc.platform.CdcSavepointStore

import java.sql.{Connection, SQLException}

/** Initializes and migrates the control-plane tables owned by CdcTaskStore. */
private[cdc] object CdcTaskStoreSchema {

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[CdcTaskStore])

  def initialize(jdbc: BootstrapJdbc, syncCaptureSubscription: (Connection, String, Long) => Unit): Unit = jdbc.connection { c =>
    import jdbc._
    logger.info(
      "CDC control JDBC endpoint={} database={}",
      c.getMetaData.getURL.replaceAll("(?i)(password=)[^&]*", "$1<redacted>"),
      Option(c.getCatalog).getOrElse(""))
    val mysql  = c.getMetaData.getDatabaseProductName.toLowerCase(java.util.Locale.ROOT).contains("mysql")
    val suffix = if (mysql) " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" else ""
    Vector(
      "CREATE TABLE IF NOT EXISTS pekko_cdc_owner_v1(platform_id VARCHAR(32) PRIMARY KEY,owner_attempt VARCHAR(128),status VARCHAR(32) NOT NULL,updated_at BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_clean_owner_v1(owner_attempt VARCHAR(128) PRIMARY KEY,lineage VARCHAR(128) NOT NULL,clean BOOLEAN NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_managed_owner_v1(owner_attempt VARCHAR(128) PRIMARY KEY,boot_id VARCHAR(128) NOT NULL,deployment_id VARCHAR(255) NOT NULL,host_id VARCHAR(128) NOT NULL,guardian_boot VARCHAR(128) NOT NULL,guardian_key TEXT NOT NULL,process_id BIGINT NOT NULL,start_identity VARCHAR(128) NOT NULL,profile_hash VARCHAR(128) NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_managed_manifest_v1(owner_attempt VARCHAR(128) PRIMARY KEY,manifest_json LONGTEXT NOT NULL,created_at BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_recovery_v1(owner_attempt VARCHAR(128) PRIMARY KEY,permit_id VARCHAR(128) NOT NULL,task_id CHAR(64) NOT NULL,capture_id VARCHAR(64) NOT NULL,offset_json LONGTEXT NOT NULL,marker_present BOOLEAN NOT NULL,table_name VARCHAR(128) NOT NULL,generation VARCHAR(128) NOT NULL,operation_id VARCHAR(128) NOT NULL,signed_proof LONGTEXT NOT NULL,created_at BIGINT NOT NULL,claimed_by VARCHAR(128),consumed BOOLEAN NOT NULL DEFAULT FALSE,proof_version INT NOT NULL DEFAULT 1)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_fence_v2(permit_id VARCHAR(128) PRIMARY KEY,source_uuid VARCHAR(64) NOT NULL,database_name VARCHAR(128) NOT NULL,epoch BIGINT NOT NULL,owner_token VARCHAR(128) NOT NULL,version BIGINT NOT NULL,operation_id VARCHAR(128) NOT NULL,action VARCHAR(16) NOT NULL,table_name VARCHAR(128) NOT NULL,generation VARCHAR(128) NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_fence_intent_v2(owner_attempt VARCHAR(128) PRIMARY KEY,task_id CHAR(64) NOT NULL,capture_id VARCHAR(64) NOT NULL,offset_json LONGTEXT NOT NULL,marker_present BOOLEAN NOT NULL,source_uuid VARCHAR(64) NOT NULL,database_name VARCHAR(128) NOT NULL,epoch BIGINT NOT NULL,owner_token VARCHAR(128) NOT NULL,version BIGINT NOT NULL,operation_id VARCHAR(128) NOT NULL,action VARCHAR(16) NOT NULL,table_name VARCHAR(128) NOT NULL,generation VARCHAR(128) NOT NULL,guardian_operation VARCHAR(128) NOT NULL,signed_proof LONGTEXT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_fence_scan_v2(owner_attempt VARCHAR(128) PRIMARY KEY,task_id CHAR(64) NOT NULL,capture_id VARCHAR(64) NOT NULL,offset_json LONGTEXT NOT NULL,marker_present BOOLEAN NOT NULL,source_uuid VARCHAR(64) NOT NULL,database_name VARCHAR(128) NOT NULL,epoch BIGINT NOT NULL,owner_token VARCHAR(128) NOT NULL,version BIGINT NOT NULL,operation_id VARCHAR(128) NOT NULL,action VARCHAR(16) NOT NULL,table_name VARCHAR(128) NOT NULL,generation VARCHAR(128) NOT NULL,previous_cursor VARCHAR(64) NOT NULL,scan_cursor VARCHAR(64) NOT NULL,done BOOLEAN NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_receipt_v2(permit_id VARCHAR(128) PRIMARY KEY,task_id CHAR(64) NOT NULL,owner_attempt VARCHAR(128) NOT NULL,binding_digest CHAR(64) NOT NULL,version_after BIGINT NOT NULL,marker_created BOOLEAN NOT NULL,controller_account VARCHAR(255) NOT NULL,manifest_digest CHAR(64) NOT NULL,receipt_digest CHAR(64) NOT NULL,attestation LONGTEXT NOT NULL,nonce VARCHAR(64) NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_proof_anchor_v2(permit_id VARCHAR(128) PRIMARY KEY,witness_json LONGTEXT NOT NULL,witness_digest CHAR(64) NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_release_v2(permit_id VARCHAR(128) PRIMARY KEY,task_id CHAR(64) NOT NULL,owner_attempt VARCHAR(128) NOT NULL,receipt_digest CHAR(64) NOT NULL,release_digest CHAR(64) NOT NULL,attestation LONGTEXT NOT NULL,nonce VARCHAR(64) NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_reader_start_v2(permit_id VARCHAR(128) PRIMARY KEY,task_id CHAR(64) NOT NULL,capture_id VARCHAR(64) NOT NULL,owner_attempt VARCHAR(128) NOT NULL,token_hash CHAR(64) NOT NULL,reader_connection BIGINT NOT NULL,state_uuid VARCHAR(64) NOT NULL,state_database VARCHAR(128) NOT NULL,old_offset_hash CHAR(64) NOT NULL,journal_sequence BIGINT NOT NULL,source_epoch BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_owner_freeze_v2(owner_attempt VARCHAR(128) PRIMARY KEY,permit_id VARCHAR(128) NOT NULL,task_id CHAR(64) NOT NULL,capture_id VARCHAR(64) NOT NULL,manifest_digest CHAR(64) NOT NULL,isolation_operation VARCHAR(128) NOT NULL,isolation_proof LONGTEXT NOT NULL,evidence_digest CHAR(64) NOT NULL,created_at BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_owner_admission_v2(old_attempt VARCHAR(128) PRIMARY KEY,new_attempt VARCHAR(128) NOT NULL UNIQUE,permit_id VARCHAR(128) NOT NULL,freeze_digest CHAR(64) NOT NULL,manifest_digest CHAR(64) NOT NULL,attestation LONGTEXT NOT NULL,nonce VARCHAR(64) NOT NULL,created_at BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_owner_delegation_v2(old_attempt VARCHAR(128) PRIMARY KEY,new_attempt VARCHAR(128) NOT NULL,permit_id VARCHAR(128) NOT NULL,freeze_digest CHAR(64) NOT NULL,receipt_digest CHAR(64) NOT NULL,journal_pid VARCHAR(255) NOT NULL,journal_sequence BIGINT NOT NULL,journal_revision BIGINT NOT NULL,execution_id VARCHAR(128) NOT NULL,attestation LONGTEXT NOT NULL,nonce VARCHAR(64) NOT NULL,created_at BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_budget_v1(task_id CHAR(64) PRIMARY KEY,attempts INT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_b_rejection_v1(permit_id VARCHAR(128) PRIMARY KEY,task_id CHAR(64) NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_capture_subscription_v1(task_id CHAR(64) PRIMARY KEY,capture_id VARCHAR(64) NOT NULL,request_id VARCHAR(128) NOT NULL,table_name VARCHAR(128) NOT NULL,generation VARCHAR(128) NOT NULL,desired_state VARCHAR(32) NOT NULL,state VARCHAR(32) NOT NULL,control_revision BIGINT NOT NULL,capture_readiness VARCHAR(32) NOT NULL,initialization_evidence LONGTEXT NULL,b_offset LONGTEXT NULL,high_offset LONGTEXT NULL,f_offset LONGTEXT NULL,k_offset LONGTEXT NULL,owner_attempt VARCHAR(128) NULL,capture_owner_epoch BIGINT NULL,capture_lease_id VARCHAR(128) NULL,readiness_digest CHAR(64) NULL,updated_at BIGINT NOT NULL,UNIQUE(capture_id,table_name,generation),INDEX subscription_reconcile(capture_id,desired_state,state))",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_tasks_v1(task_id CHAR(64) PRIMARY KEY,capture_id VARCHAR(64) NOT NULL,request_id VARCHAR(128) NOT NULL,table_name VARCHAR(128) NOT NULL,generation VARCHAR(128) NOT NULL,target_table VARCHAR(128) NOT NULL,definition_hash CHAR(64) NOT NULL,desired_state VARCHAR(32) NOT NULL,control_revision BIGINT NOT NULL,phase VARCHAR(32) NOT NULL,journal_revision BIGINT NOT NULL,execution_id VARCHAR(128),capture_readiness VARCHAR(32) NOT NULL,initialization_evidence LONGTEXT,runtime_health VARCHAR(32) NOT NULL,release_status VARCHAR(32) NOT NULL,failure_code VARCHAR(64),observed_at BIGINT NOT NULL,last_verified_at BIGINT,due_at BIGINT NOT NULL,grant_id VARCHAR(64),grant_owner VARCHAR(128),continuation_json LONGTEXT,continuation_owner VARCHAR(128),cancel_evidence VARCHAR(32),work_pool VARCHAR(16) NOT NULL,schedulable BOOLEAN NOT NULL,delta_after BIGINT NOT NULL DEFAULT 0,wake_seq BIGINT NOT NULL DEFAULT 0,UNIQUE(capture_id,request_id),UNIQUE(capture_id,table_name,generation))",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_dispatch_v1(capture_id VARCHAR(64) PRIMARY KEY,after_seq BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_grants_v1(grant_id VARCHAR(64) PRIMARY KEY,task_id CHAR(64) NOT NULL,owner_attempt VARCHAR(128) NOT NULL,pool VARCHAR(16) NOT NULL,status VARCHAR(32) NOT NULL,created_at BIGINT NOT NULL,finished_at BIGINT)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_runtime_schema_version(version INT PRIMARY KEY,checksum CHAR(64) NOT NULL,applied_at BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_unknown_recovery_v1(grant_id VARCHAR(64) PRIMARY KEY,task_id CHAR(64) NOT NULL,old_owner_attempt VARCHAR(128) NOT NULL,decision VARCHAR(64) NOT NULL,proof_json LONGTEXT NOT NULL,created_at BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_capture_owner_v1(capture_id VARCHAR(64) PRIMARY KEY,source_lineage VARCHAR(255) NOT NULL,owner_attempt VARCHAR(128) NOT NULL,owner_epoch BIGINT NOT NULL,incarnation VARCHAR(128) NOT NULL,state VARCHAR(32) NOT NULL,reader_session VARCHAR(128),source_offset_digest CHAR(64),release_proof_id VARCHAR(128),lease_expires_at BIGINT NULL,last_heartbeat_at BIGINT NULL,control_revision BIGINT NOT NULL DEFAULT 0,fence_token_hash CHAR(64) NULL,lease_id VARCHAR(128) NULL,drain_started_at BIGINT NULL,drain_deadline_at BIGINT NULL,failure_code VARCHAR(64) NULL,last_l_seq BIGINT NULL,last_source_epoch BIGINT NULL,updated_at BIGINT NOT NULL,UNIQUE KEY capture_owner_attempt(capture_id,owner_attempt))",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_worker_v1(worker_id VARCHAR(128) PRIMARY KEY,incarnation VARCHAR(128) NOT NULL,worker_epoch BIGINT NOT NULL,state VARCHAR(32) NOT NULL,capacity_json LONGTEXT NOT NULL,active_graphs INT NOT NULL,heartbeat_at BIGINT NOT NULL,lease_expires_at BIGINT NULL,last_heartbeat_at BIGINT NULL,drain_started_at BIGINT NULL,drain_deadline_at BIGINT NULL,max_active_graphs INT NULL,failure_code VARCHAR(64) NULL,lease_id VARCHAR(128) NULL,control_revision BIGINT NOT NULL DEFAULT 0,updated_at BIGINT NOT NULL,UNIQUE KEY worker_instance(worker_id,incarnation))",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_task_lease_v1(task_id CHAR(64) PRIMARY KEY,capture_id VARCHAR(64) NOT NULL,worker_id VARCHAR(128),worker_incarnation VARCHAR(128),worker_lease_id VARCHAR(128) NULL,lease_epoch BIGINT NOT NULL,state VARCHAR(32) NOT NULL,last_l_seq BIGINT NOT NULL,last_journal_revision BIGINT NOT NULL,last_target_batch VARCHAR(128),release_proof LONGTEXT,lease_expires_at BIGINT NULL,renewed_at BIGINT NULL,handoff_id VARCHAR(128) NULL,fence_token_hash CHAR(64) NULL,lease_id VARCHAR(128) NULL,last_ack_kind VARCHAR(16) NULL,last_ack_digest CHAR(64) NULL,last_progress_id CHAR(64) NULL,last_progress_digest CHAR(64) NULL,unknown_since BIGINT NULL,release_state VARCHAR(32) NULL,failure_code VARCHAR(64) NULL,control_revision BIGINT NOT NULL DEFAULT 0,capture_owner_epoch BIGINT NULL,worker_epoch BIGINT NULL,updated_at BIGINT NOT NULL,INDEX lease_worker(worker_id,state),INDEX lease_capture(capture_id,state))",
      "CREATE TABLE IF NOT EXISTS pekko_cdc_task_handoff_v1(handoff_id VARCHAR(128) PRIMARY KEY,task_id CHAR(64) NOT NULL,old_worker_id VARCHAR(128) NOT NULL,old_incarnation VARCHAR(128) NOT NULL,old_lease_epoch BIGINT NOT NULL,new_worker_id VARCHAR(128),new_incarnation VARCHAR(128),new_lease_epoch BIGINT,state VARCHAR(32) NOT NULL,t_digest CHAR(64),journal_revision BIGINT,d_seq BIGINT,release_proof LONGTEXT,old_release_state VARCHAR(32) NULL,proof_digest CHAR(64) NULL,new_claimed_at BIGINT NULL,failure_code VARCHAR(64) NULL,created_at BIGINT NOT NULL,updated_at BIGINT NOT NULL,INDEX handoff_task(task_id,created_at))"
    ).foreach(sql => update(c, sql + suffix))

    def ensureColumn(table: String, column: String, definition: String): Unit = {
      val rs    = c.getMetaData.getColumns(c.getCatalog, null, table, "%")
      var found = false
      try
        while (rs.next()) if (rs.getString("TABLE_NAME").equalsIgnoreCase(table) && rs.getString("COLUMN_NAME").equalsIgnoreCase(column)) found = true
      finally rs.close()
      if (!found) update(c, s"ALTER TABLE $table ADD COLUMN $column $definition")
    }

    ensureColumn("pekko_cdc_capture_owner_v1", "lease_expires_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_capture_owner_v1", "last_heartbeat_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_capture_owner_v1", "control_revision", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn("pekko_cdc_capture_owner_v1", "fence_token_hash", "CHAR(64) NULL")
    ensureColumn("pekko_cdc_capture_owner_v1", "lease_id", "VARCHAR(128) NULL")
    ensureColumn("pekko_cdc_capture_owner_v1", "drain_started_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_capture_owner_v1", "drain_deadline_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_capture_owner_v1", "failure_code", "VARCHAR(64) NULL")
    ensureColumn("pekko_cdc_capture_owner_v1", "last_l_seq", "BIGINT NULL")
    ensureColumn("pekko_cdc_capture_owner_v1", "last_source_epoch", "BIGINT NULL")
    ensureColumn("pekko_cdc_worker_v1", "lease_expires_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_worker_v1", "last_heartbeat_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_worker_v1", "drain_started_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_worker_v1", "drain_deadline_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_worker_v1", "max_active_graphs", "INT NULL")
    ensureColumn("pekko_cdc_worker_v1", "failure_code", "VARCHAR(64) NULL")
    ensureColumn("pekko_cdc_worker_v1", "lease_id", "VARCHAR(128) NULL")
    ensureColumn("pekko_cdc_worker_v1", "control_revision", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn("pekko_cdc_task_lease_v1", "lease_expires_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "renewed_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "handoff_id", "VARCHAR(128) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "fence_token_hash", "CHAR(64) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "lease_id", "VARCHAR(128) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "worker_lease_id", "VARCHAR(128) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "last_ack_kind", "VARCHAR(16) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "last_ack_digest", "CHAR(64) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "last_progress_id", "CHAR(64) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "last_progress_digest", "CHAR(64) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "unknown_since", "BIGINT NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "release_state", "VARCHAR(32) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "failure_code", "VARCHAR(64) NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "control_revision", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn("pekko_cdc_task_lease_v1", "capture_owner_epoch", "BIGINT NULL")
    ensureColumn("pekko_cdc_task_lease_v1", "worker_epoch", "BIGINT NULL")
    ensureColumn("pekko_cdc_capture_subscription_v1", "capture_owner_epoch", "BIGINT NULL")
    ensureColumn("pekko_cdc_capture_subscription_v1", "capture_lease_id", "VARCHAR(128) NULL")
    ensureColumn("pekko_cdc_capture_subscription_v1", "readiness_digest", "CHAR(64) NULL")
    ensureColumn("pekko_cdc_task_handoff_v1", "old_release_state", "VARCHAR(32) NULL")
    ensureColumn("pekko_cdc_task_handoff_v1", "proof_digest", "CHAR(64) NULL")
    ensureColumn("pekko_cdc_task_handoff_v1", "new_claimed_at", "BIGINT NULL")
    ensureColumn("pekko_cdc_task_handoff_v1", "failure_code", "VARCHAR(64) NULL")

    CdcSavepointStore.initializeOn(c)

    def hasProofVersion: Boolean = {
      Vector("pekko_cdc_b_recovery_v1", "PEKKO_CDC_B_RECOVERY_V1").exists { table =>
        val rs = c.getMetaData.getColumns(c.getCatalog, null, table, "%")
        var found = false
        try
          while (rs.next())
            if (rs.getString("TABLE_NAME").equalsIgnoreCase("pekko_cdc_b_recovery_v1") && rs
                .getString("COLUMN_NAME")
                .equalsIgnoreCase("proof_version")) found = true
        finally rs.close()
        found
      }
    }
    if (!hasProofVersion)
      try update(c, "ALTER TABLE pekko_cdc_b_recovery_v1 ADD COLUMN proof_version INT NOT NULL DEFAULT 1")
      catch { case e: SQLException => if (!hasProofVersion) throw e }

    def index(table: String, name: String, columns: String): Unit = {
      val rs = c.getMetaData.getIndexInfo(c.getCatalog, null, table, false, false)
      var found = false
      try while (rs.next()) if (Option(rs.getString("INDEX_NAME")).exists(_.equalsIgnoreCase(name))) found = true
      finally rs.close()
      if (!found)
        try update(c, s"CREATE INDEX $name ON $table($columns)")
        catch {
          case e: SQLException =>
            val check = c.getMetaData.getIndexInfo(c.getCatalog, null, table, false, false)
            var exists = false
            try while (check.next()) if (Option(check.getString("INDEX_NAME")).exists(_.equalsIgnoreCase(name))) exists = true
            finally check.close()
            if (!exists) throw e
        }
    }
    index("pekko_cdc_tasks_v1", "cdc_task_ready_v1", "capture_id,work_pool,schedulable,due_at,task_id")
    index("pekko_cdc_grants_v1", "cdc_grant_budget_v1", "pool,status")
    index("pekko_cdc_grants_v1", "cdc_grant_state_v1", "status,grant_id")
    index("pekko_cdc_b_recovery_v1", "cdc_b_recovery_active_v2", "capture_id,task_id,claimed_by,consumed")
    index("pekko_cdc_b_recovery_v1", "cdc_b_recovery_cancel_v1", "task_id,consumed")
    index("pekko_cdc_b_recovery_v1", "cdc_b_recovery_claim_v1", "claimed_by,consumed")
    index("pekko_cdc_b_recovery_v1", "cdc_b_recovery_permit_v2", "permit_id")
    index("pekko_cdc_managed_owner_v1", "cdc_managed_owner_boot_v1", "boot_id")

    val projectionNow = System.currentTimeMillis()
    query(c, "SELECT task_id FROM pekko_cdc_tasks_v1 ORDER BY task_id").foreach(r => syncCaptureSubscription(c, r("task_id"), projectionNow))
    if (query(c, "SELECT platform_id FROM pekko_cdc_owner_v1 WHERE platform_id='default'").isEmpty) {
      val retained = Vector(
        "pekko_cdc_clean_owner_v1",
        "pekko_cdc_tasks_v1",
        "pekko_cdc_grants_v1",
        "pekko_cdc_dispatch_v1",
        "pekko_cdc_managed_owner_v1",
        "pekko_cdc_managed_manifest_v1",
        "pekko_cdc_b_recovery_v1",
        "pekko_cdc_b_fence_v2",
        "pekko_cdc_b_fence_intent_v2",
        "pekko_cdc_b_fence_scan_v2",
        "pekko_cdc_b_receipt_v2",
        "pekko_cdc_b_proof_anchor_v2",
        "pekko_cdc_b_release_v2",
        "pekko_cdc_reader_start_v2",
        "pekko_cdc_owner_freeze_v2",
        "pekko_cdc_owner_admission_v2",
        "pekko_cdc_owner_delegation_v2",
        "pekko_cdc_b_budget_v1",
        "pekko_cdc_b_rejection_v1").exists(t => query(c, s"SELECT 1 AS n FROM $t LIMIT 1").nonEmpty)
      if (retained) throw new CdcPlatformException("CONTROL_OWNER_MISSING")
      try update(c, "INSERT INTO pekko_cdc_owner_v1 VALUES('default',NULL,'STOPPED',0)")
      catch {
        case _: SQLException =>
          require(query(c, "SELECT platform_id FROM pekko_cdc_owner_v1 WHERE platform_id='default'").nonEmpty, "CDC owner initialization failed")
      }
    }
    CdcRuntimeSchemaVersion.record(c, CdcRuntimeSchemaVersion.taskVersion, CdcRuntimeSchemaVersion.taskChecksum)
  }
}
