package cn.xuyinyin.magic.cdc.platform

import java.sql.Connection

/**
 * V4-7: Explicit, allowlist-guarded cleanup of retired pre-V4 experimental metadata tables.
 *
 * Only drops known retired internal control/GC prototype tables that are no longer referenced by the
 * V4 production runtime — never touches active V4 tables, Debezium offset/history tables, Pekko
 * Persistence `event_journal`/`snapshot`, `pekko_sync_cdc_group_ledger`, or any user/target tables.
 */
object CdcLegacySchemaReclaimer {

  val RetiredLegacyTables: Vector[String] = Vector(
    "pekko_capture_ack_gc_state_v1",
    "pekko_capture_ack_page_nodes_v1",
    "pekko_capture_ack_page_pins_v1",
    "pekko_capture_ack_page_refs_v1",
    "pekko_capture_ack_pages_v1",
    "pekko_capture_ack_prior_v1",
    "pekko_capture_gc_actual_d_v1",
    "pekko_capture_gc_audits_v1",
    "pekko_capture_gc_checkpoints_v1",
    "pekko_capture_gc_frames_v1",
    "pekko_capture_gc_namespace_v1",
    "pekko_capture_gc_operations_v1",
    "pekko_capture_gc_pins_v1",
    "pekko_capture_gc_retention_v1",
    "pekko_capture_gc_schedule_v1",
    "pekko_cdc_b_budget_v1",
    "pekko_cdc_b_fence_intent_v2",
    "pekko_cdc_b_fence_scan_v2",
    "pekko_cdc_b_fence_v2",
    "pekko_cdc_b_proof_anchor_v2",
    "pekko_cdc_b_receipt_v2",
    "pekko_cdc_b_recovery_v1",
    "pekko_cdc_b_rejection_v1",
    "pekko_cdc_b_release_v2",
    "pekko_cdc_clean_owner_v1",
    "pekko_cdc_dispatch_v1",
    "pekko_cdc_grants_v1",
    "pekko_cdc_managed_manifest_v1",
    "pekko_cdc_managed_owner_v1",
    "pekko_cdc_owner_admission_v2",
    "pekko_cdc_owner_delegation_v2",
    "pekko_cdc_owner_freeze_v2",
    "pekko_cdc_owner_v1",
    "pekko_cdc_reader_start_v2",
    "pekko_cdc_savepoint_pages_v1",
    "pekko_cdc_savepoint_tables_v1",
    "pekko_cdc_savepoints_v1",
    "pekko_cdc_task_handoff_v1",
    "pekko_cdc_task_lease_v1",
    "pekko_cdc_unknown_recovery_v1",
    "pekko_cdc_worker_v1"
  )

  def reclaimRetiredTables(open: () => Connection): Vector[String] = {
    val c = open()
    try {
      val existing = scala.collection.mutable.Set.empty[String]
      val rs       = c.getMetaData.getTables(c.getCatalog, null, "%", Array("TABLE"))
      try while (rs.next()) existing += rs.getString("TABLE_NAME").toLowerCase(java.util.Locale.ROOT)
      finally rs.close()

      val dropped = Vector.newBuilder[String]
      RetiredLegacyTables.foreach { tbl =>
        if (existing.contains(tbl.toLowerCase(java.util.Locale.ROOT))) {
          val stmt = c.createStatement()
          try {
            stmt.executeUpdate(s"DROP TABLE IF EXISTS `$tbl`")
            dropped += tbl
          } finally stmt.close()
        }
      }
      dropped.result()
    } finally c.close()
  }
}
