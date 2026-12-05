package cn.xuyinyin.magic.cdc.model

import java.util.concurrent.ConcurrentHashMap

import spray.json._

import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters._

/**
 * Lock-free CDC observability registry residing in `cdc.model` so `capture`, `bootstrap`,
 * and `stream` layers can emit telemetry without reverse-depending on `cdc.platform`.
 */
object CdcMetrics {

  private val rowsAppliedTotal           = new AtomicLong(0L)
  private val snapshotRowsTotal          = new AtomicLong(0L)
  private val pushBatchesTotal           = new AtomicLong(0L)
  private val logPollBatchesTotal        = new AtomicLong(0L)
  private val journalCoalescedSaved      = new AtomicLong(0L)
  private val transientRetriesTotal      = new AtomicLong(0L)
  private val onlineDdlEvolutionsTotal   = new AtomicLong(0L)
  private val quotaEvictionsTotal        = new AtomicLong(0L)
  private val partitionsDroppedTotal     = new AtomicLong(0L)
  private val controlFramesArchivedTotal = new AtomicLong(0L)

  private val tableRowsApplied    = new ConcurrentHashMap[String, AtomicLong]()
  private val tableLastLagMs      = new ConcurrentHashMap[String, AtomicLong]()
  private val captureLogUsedBytes = new ConcurrentHashMap[String, AtomicLong]()
  private val captureLogMaxBytes  = new ConcurrentHashMap[String, AtomicLong]()
  private val captureGcFreedBytes = new ConcurrentHashMap[String, AtomicLong]()

  def recordRowsApplied(subscriptionId: String, rows: Int, lagMs: Long = -1L): Unit = {
    if (rows > 0) {
      rowsAppliedTotal.addAndGet(rows.toLong)
      tableRowsApplied.computeIfAbsent(subscriptionId, _ => new AtomicLong(0L)).addAndGet(rows.toLong)
    }
    if (lagMs >= 0L) {
      tableLastLagMs.computeIfAbsent(subscriptionId, _ => new AtomicLong(0L)).set(lagMs)
    }
  }

  def recordSnapshotRows(rows: Int): Unit =
    if (rows > 0) snapshotRowsTotal.addAndGet(rows.toLong)

  def recordBatchSource(fromDirectPush: Boolean): Unit = {
    if (fromDirectPush) pushBatchesTotal.incrementAndGet()
    else logPollBatchesTotal.incrementAndGet()
    ()
  }

  def recordJournalWriteCoalesced(): Unit = {
    journalCoalescedSaved.incrementAndGet()
    ()
  }

  def recordTransientRetry(): Unit = {
    transientRetriesTotal.incrementAndGet()
    ()
  }

  def recordOnlineDdlEvolution(): Unit = {
    onlineDdlEvolutionsTotal.incrementAndGet()
    ()
  }

  def recordQuotaEviction(): Unit = {
    quotaEvictionsTotal.incrementAndGet()
    ()
  }

  def recordPartitionMaintenance(droppedPartitions: Int, archivedControls: Int): Unit = {
    if (droppedPartitions > 0) partitionsDroppedTotal.addAndGet(droppedPartitions.toLong)
    if (archivedControls > 0) controlFramesArchivedTotal.addAndGet(archivedControls.toLong)
  }

  def updateCaptureLogUsage(captureId: String, usedBytes: Long, maxBytes: Long, newlyFreedBytes: Long = 0L): Unit = {
    captureLogUsedBytes.computeIfAbsent(captureId, _ => new AtomicLong(0L)).set(math.max(0L, usedBytes))
    if (maxBytes > 0L) captureLogMaxBytes.computeIfAbsent(captureId, _ => new AtomicLong(0L)).set(maxBytes)
    if (newlyFreedBytes > 0L)
      captureGcFreedBytes.computeIfAbsent(captureId, _ => new AtomicLong(0L)).addAndGet(newlyFreedBytes)
  }

  private def esc(v: String): String =
    v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

  def renderPrometheus(phaseCounts: Map[String, Long] = Map.empty): String = {
    val sb = new StringBuilder(2048)
    sb.append("# HELP cdc_rows_applied_total Total incremental CDC rows/groups applied to target tables.\n")
    sb.append("# TYPE cdc_rows_applied_total counter\n")
    sb.append(s"cdc_rows_applied_total ${rowsAppliedTotal.get()}\n")

    sb.append("# HELP cdc_snapshot_rows_total Total baseline snapshot rows scanned and written.\n")
    sb.append("# TYPE cdc_snapshot_rows_total counter\n")
    sb.append(s"cdc_snapshot_rows_total ${snapshotRowsTotal.get()}\n")

    sb.append("# HELP cdc_batches_received_total Incremental batches delivered by transport mode.\n")
    sb.append("# TYPE cdc_batches_received_total counter\n")
    sb.append(s"""cdc_batches_received_total{source="direct_push"} ${pushBatchesTotal.get()}\n""")
    sb.append(s"""cdc_batches_received_total{source="log_poll"} ${logPollBatchesTotal.get()}\n""")

    sb.append(
      "# HELP cdc_journal_writes_coalesced_total State DB journal transactions saved by tail-aware batch coalescing.\n")
    sb.append("# TYPE cdc_journal_writes_coalesced_total counter\n")
    sb.append(s"cdc_journal_writes_coalesced_total ${journalCoalescedSaved.get()}\n")

    sb.append("# HELP cdc_transient_retries_total Automatic exponential-backoff transient self-heal retries.\n")
    sb.append("# TYPE cdc_transient_retries_total counter\n")
    sb.append(s"cdc_transient_retries_total ${transientRetriesTotal.get()}\n")

    sb.append(
      "# HELP cdc_online_ddl_evolutions_total Lossless online DDL schema evolutions applied without downtime.\n")
    sb.append("# TYPE cdc_online_ddl_evolutions_total counter\n")
    sb.append(s"cdc_online_ddl_evolutions_total ${onlineDdlEvolutionsTotal.get()}\n")

    sb.append("# HELP cdc_quota_evictions_total Slow-table spool quota circuit-breaker isolations.\n")
    sb.append("# TYPE cdc_quota_evictions_total counter\n")
    sb.append(s"cdc_quota_evictions_total ${quotaEvictionsTotal.get()}\n")

    sb.append("# HELP cdc_capture_log_partitions_dropped_total Sealed range partitions dropped in O(1) DDL time.\n")
    sb.append("# TYPE cdc_capture_log_partitions_dropped_total counter\n")
    sb.append(s"cdc_capture_log_partitions_dropped_total ${partitionsDroppedTotal.get()}\n")

    sb.append(
      "# HELP cdc_capture_log_control_archived_total Long-lived control/anchor frames archived prior to partition drop.\n")
    sb.append("# TYPE cdc_capture_log_control_archived_total counter\n")
    sb.append(s"cdc_capture_log_control_archived_total ${controlFramesArchivedTotal.get()}\n")

    if (!tableRowsApplied.isEmpty) {
      sb.append("# HELP cdc_subscription_rows_applied_total Per-subscription incremental groups applied.\n")
      sb.append("# TYPE cdc_subscription_rows_applied_total counter\n")
      tableRowsApplied.entrySet().asScala.toVector.sortBy(_.getKey).foreach { e =>
        sb.append(
          s"""cdc_subscription_rows_applied_total{subscription="${esc(e.getKey.take(16))}"} ${e.getValue.get()}\n""")
      }
    }

    if (!tableLastLagMs.isEmpty) {
      sb.append(
        "# HELP cdc_subscription_replication_lag_ms Latest observed source-to-target apply lag in milliseconds.\n")
      sb.append("# TYPE cdc_subscription_replication_lag_ms gauge\n")
      tableLastLagMs.entrySet().asScala.toVector.sortBy(_.getKey).foreach { e =>
        sb.append(
          s"""cdc_subscription_replication_lag_ms{subscription="${esc(e.getKey.take(16))}"} ${e.getValue.get()}\n""")
      }
    }

    if (!captureLogUsedBytes.isEmpty) {
      sb.append("# HELP cdc_capture_log_used_bytes Current bytes retained in pekko_capture_log.\n")
      sb.append("# TYPE cdc_capture_log_used_bytes gauge\n")
      captureLogUsedBytes.entrySet().asScala.toVector.sortBy(_.getKey).foreach { e =>
        sb.append(s"""cdc_capture_log_used_bytes{capture="${esc(e.getKey)}"} ${e.getValue.get()}\n""")
      }
    }

    if (!captureLogMaxBytes.isEmpty) {
      sb.append("# HELP cdc_capture_log_max_bytes Configured capacity ceiling for pekko_capture_log.\n")
      sb.append("# TYPE cdc_capture_log_max_bytes gauge\n")
      captureLogMaxBytes.entrySet().asScala.toVector.sortBy(_.getKey).foreach { e =>
        sb.append(s"""cdc_capture_log_max_bytes{capture="${esc(e.getKey)}"} ${e.getValue.get()}\n""")
      }
    }

    if (phaseCounts.nonEmpty) {
      sb.append("# HELP cdc_tasks_by_phase Current number of tasks in each lifecycle phase.\n")
      sb.append("# TYPE cdc_tasks_by_phase gauge\n")
      phaseCounts.toVector.sortBy(_._1).foreach { case (ph, n) =>
        sb.append(s"""cdc_tasks_by_phase{phase="${esc(ph)}"} $n\n""")
      }
    }

    sb.toString()
  }

  def renderJson(phaseCounts: Map[String, Long] = Map.empty): JsObject = {
    val push  = pushBatchesTotal.get()
    val poll  = logPollBatchesTotal.get()
    val total = push + poll
    val pushRatio =
      if (total > 0L) BigDecimal(push.toDouble / total.toDouble).setScale(4, BigDecimal.RoundingMode.HALF_UP)
      else BigDecimal(0)
    JsObject(
      "rowsAppliedTotal"           -> JsNumber(rowsAppliedTotal.get()),
      "snapshotRowsTotal"          -> JsNumber(snapshotRowsTotal.get()),
      "directPushBatchesTotal"     -> JsNumber(push),
      "logPollBatchesTotal"        -> JsNumber(poll),
      "directPushHitRatio"         -> JsNumber(pushRatio),
      "journalWritesCoalesced"     -> JsNumber(journalCoalescedSaved.get()),
      "transientRetriesTotal"      -> JsNumber(transientRetriesTotal.get()),
      "onlineDdlEvolutionsTotal"   -> JsNumber(onlineDdlEvolutionsTotal.get()),
      "quotaEvictionsTotal"        -> JsNumber(quotaEvictionsTotal.get()),
      "partitionsDroppedTotal"     -> JsNumber(partitionsDroppedTotal.get()),
      "controlFramesArchivedTotal" -> JsNumber(controlFramesArchivedTotal.get()),
      "captureLogUsedBytes" -> JsObject(
        captureLogUsedBytes.entrySet().asScala.map(e => e.getKey -> JsNumber(e.getValue.get())).toMap),
      "tasksByPhase" -> JsObject(phaseCounts.map { case (k, v) => k -> JsNumber(v) })
    )
  }
}
