package cn.xuyinyin.magic.cdc.model

import cn.xuyinyin.magic.cdc.config.CdcClusterSummary

import cn.xuyinyin.magic.cdc.telemetry.CdcTraceContext

import java.util.concurrent.ConcurrentHashMap

import spray.json._

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicLongArray}
import scala.jdk.CollectionConverters._

/**
 * Lock-free CDC observability registry residing in `cdc.model` so `capture`, `bootstrap`,
 * and `stream` layers can emit telemetry without reverse-depending on `cdc.platform`.
 */
object CdcMetrics {

  final case class NodeCounterSnapshot(
      rowsAppliedTotal: Long,
      snapshotRowsTotal: Long,
      directPushBatchesTotal: Long,
      logPollBatchesTotal: Long,
      journalWritesCoalesced: Long,
      transientRetriesTotal: Long,
      onlineDdlEvolutionsTotal: Long,
      quotaEvictionsTotal: Long,
      partitionsDroppedTotal: Long,
      controlFramesArchivedTotal: Long,
      workerActiveEntities: Int,
      sinkCommitCount: Long,
      captureGroupsAppendedTotal: Long = 0L,
      captureGcFreedBytesTotal: Long = 0L,
      sinkP50Ms: Double = 0.0,
      sinkP95Ms: Double = 0.0,
      sinkP99Ms: Double = 0.0)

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
  private val workerActiveEntities       = new AtomicInteger(0)
  private val zsetEventsCoalescedTotal   = new AtomicLong(0L)
  private val zsetZeroAnnihilatedTotal   = new AtomicLong(0L)
  private val captureFreshnessLagMs      = new ConcurrentHashMap[String, AtomicLong]()

  // Sink commit latency histogram buckets in milliseconds: 5, 10, 25, 50, 100, 250, 500, 1000, 2500, +Inf
  private val HistogramBoundsMs    = Array[Long](5L, 10L, 25L, 50L, 100L, 250L, 500L, 1000L, 2500L)
  private val HistogramBoundLabels = Array("0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1.0", "2.5")
  private[cdc] object CaptureReads {
    sealed abstract class Reason(val label: String) {
      val hit, empty, error = new AtomicLong()
    }
    case object Initial extends Reason("initial")
    case object Gap extends Reason("gap")
    case object Idle extends Reason("idle")
    case object Backlog extends Reason("backlog")
    val active = new AtomicInteger()

    private final class Timing(name: String) {
      private val bins = new AtomicLongArray(HistogramBoundsMs.length + 1)
      private val nanos = new AtomicLong()
      def add(ns: Long): Unit = {
        var i = 0
        while (i < HistogramBoundsMs.length && ns > HistogramBoundsMs(i) * 1000000L) i += 1
        bins.incrementAndGet(i)
        nanos.addAndGet(ns)
      }
      def render(sb: StringBuilder): Unit = {
        sb.append(s"# TYPE $name histogram\n")
        var count = 0L
        (HistogramBoundLabels :+ "+Inf").zipWithIndex.foreach { case (le, index) =>
          count += bins.get(index)
          sb.append(s"${name}_bucket{le=\"$le\"} $count\n")
        }
        sb.append(s"${name}_sum ${nanos.get() / 1e9}\n${name}_count $count\n")
      }
    }
    private val queue = new Timing("cdc_capture_durable_queue_seconds")
    private val read = new Timing("cdc_capture_durable_read_seconds")

    def observe(reason: Reason, submitted: Long)(op: => Option[CdcCapturedBatch]): Option[CdcCapturedBatch] = {
      queue.add(System.nanoTime() - submitted)
      val start = System.nanoTime()
      try {
        val result = op
        (if (result.isDefined) reason.hit else reason.empty).incrementAndGet()
        result
      } catch {
        case scala.util.control.NonFatal(e) => reason.error.incrementAndGet(); throw e
      } finally read.add(System.nanoTime() - start)
    }

    def render(sb: StringBuilder): Unit = {
      sb.append(s"# TYPE cdc_capture_sources_active gauge\ncdc_capture_sources_active ${active.get()}\n")
      sb.append("# TYPE cdc_capture_durable_reads_total counter\n")
      Vector(Initial, Gap, Idle, Backlog).foreach { reason =>
        Vector("hit" -> reason.hit, "empty" -> reason.empty, "error" -> reason.error).foreach { case (result, value) =>
          sb.append(s"cdc_capture_durable_reads_total{reason=\"${reason.label}\",result=\"$result\"} ${value.get()}\n")
        }
      }
      queue.render(sb)
      read.render(sb)
    }
  }

  private val sinkCommitBuckets    = new AtomicLongArray(HistogramBoundsMs.length + 1)
  private val sinkCommitCount      = new AtomicLong(0L)
  private val sinkCommitSumNanos   = new AtomicLong(0L)

  private val MaxTrackedSubscriptions = 16384
  private val tableRowsApplied        = new ConcurrentHashMap[String, AtomicLong]()
  private val tableLastLagMs          = new ConcurrentHashMap[String, AtomicLong]()
  private val captureLogUsedBytes     = new ConcurrentHashMap[String, AtomicLong]()
  private val captureLogMaxBytes      = new ConcurrentHashMap[String, AtomicLong]()
  private val captureGcFreedBytes     = new ConcurrentHashMap[String, AtomicLong]()
  private val captureGroupsTotal      = new ConcurrentHashMap[String, AtomicLong]()
  private val captureBinlogLagMs      = new ConcurrentHashMap[String, AtomicLong]()

  private def boundedCounter(map: ConcurrentHashMap[String, AtomicLong], key: String): AtomicLong = {
    val existing = map.get(key)
    if (existing != null) existing
    else {
      if (map.size() >= MaxTrackedSubscriptions) {
        val it = map.keySet().iterator()
        if (it.hasNext) map.remove(it.next())
      }
      map.computeIfAbsent(key, _ => new AtomicLong(0L))
    }
  }

  def removeSubscriptionMetrics(subscriptionId: String): Unit = {
    tableRowsApplied.remove(subscriptionId)
    tableLastLagMs.remove(subscriptionId)
    ()
  }

  private[cdc] def trackedSubscriptionMetricsCount: Int =
    math.max(tableRowsApplied.size(), tableLastLagMs.size())

  def recordRowsApplied(subscriptionId: String, rows: Int, lagMs: Long = -1L): Unit = {
    if (rows > 0) {
      rowsAppliedTotal.addAndGet(rows.toLong)
      boundedCounter(tableRowsApplied, subscriptionId).addAndGet(rows.toLong)
    }
    if (lagMs >= 0L) {
      boundedCounter(tableLastLagMs, subscriptionId).set(lagMs)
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

  /**
   * Per-site count of exceptions a `catch` decided not to rethrow.
   *
   * This exists because a swallowed exception is not only a lost stack trace: the retention defect showed that one
   * silent `catch` can preserve a wrong belief for hours (the ledger looked empty while 730,405 rows were past
   * retention) and that belief reached the paper. A counter cannot be rotated away by log GC and cannot be missed by
   * an operator who is not grepping for one specific string.
   *
   * `site` is a stable `file:line-ish` label chosen by the call site, never a message, because messages change.
   */
  private val swallowedFailures = new ConcurrentHashMap[String, AtomicLong]()

  def recordSwallowedFailure(site: String): Unit = {
    swallowedFailures.computeIfAbsent(site, _ => new AtomicLong(0L)).incrementAndGet()
    ()
  }

  /**
   * Activator sweeps skipped because the previous one had not finished, and tasks woken repeatedly without moving.
   *
   * Both are liveness signals that were previously invisible: a skipped sweep simply did not happen, and a wake that
   * could not be delivered produced no output at all (the shard-coordinator trap). Neither is an error, so neither
   * belongs in a failure code - but an operator needs to see them before concluding "it is just slow".
   */
  private val reconcileSkipsTotal = new AtomicLong(0L)
  private val stuckWakeHintsTotal = new AtomicLong(0L)

  def recordReconcileSkip(): Unit = {
    reconcileSkipsTotal.incrementAndGet()
    ()
  }

  def recordStuckWakeHint(): Unit = {
    stuckWakeHintsTotal.incrementAndGet()
    ()
  }

  def reconcileSkipCount(): Long     = reconcileSkipsTotal.get()
  def stuckWakeHintCount(): Long     = stuckWakeHintsTotal.get()

  def swallowedFailureCount(site: String): Long = {
    val counter = swallowedFailures.get(site)
    if (counter == null) 0L else counter.get()
  }

  def swallowedFailureSnapshot: Map[String, Long] =
    swallowedFailures.asScala.map { case (site, counter) => site -> counter.get() }.toMap

  def resetSwallowedFailures(): Unit = swallowedFailures.clear()

  def recordQuotaEviction(): Unit = {
    quotaEvictionsTotal.incrementAndGet()
    ()
  }

  def recordPartitionMaintenance(droppedPartitions: Int, archivedControls: Int): Unit = {
    if (droppedPartitions > 0) partitionsDroppedTotal.addAndGet(droppedPartitions.toLong)
    if (archivedControls > 0) controlFramesArchivedTotal.addAndGet(archivedControls.toLong)
  }

  def updateWorkerActiveEntities(activeCount: Int): Unit =
    workerActiveEntities.set(math.max(0, activeCount))

  def recordZSetCoalesced(coalescedSaved: Int, zeroAnnihilated: Int): Unit = {
    if (coalescedSaved > 0) zsetEventsCoalescedTotal.addAndGet(coalescedSaved.toLong)
    if (zeroAnnihilated > 0) zsetZeroAnnihilatedTotal.addAndGet(zeroAnnihilated.toLong)
  }

  def recordFreshnessWatermark(captureId: String, sourceEpochMs: Long, observedAtMs: Long = System.currentTimeMillis()): Unit = {
    val lag = math.max(0L, observedAtMs - sourceEpochMs)
    captureFreshnessLagMs.computeIfAbsent(captureId, _ => new AtomicLong(0L)).set(lag)
  }

  def latestFreshnessLagMs(captureId: String): Option[Long] =
    Option(captureFreshnessLagMs.get(captureId)).map(_.get())

  // ---------------------------------------------------------------------------------------------
  // Always-on sink phase timings and ledger retention state live in [[CdcSinkTelemetry]]; these are thin
  // delegations so callers keep a single import surface.
  // ---------------------------------------------------------------------------------------------

  def recordSinkPhase(phase: String, millis: Long): Unit = CdcSinkTelemetry.recordPhase(phase, millis)

  def sinkPhaseSnapshot(): Vector[(String, Long, Long, Long, Long, Long)] = CdcSinkTelemetry.phaseSnapshot

  def resetSinkPhases(): Unit = CdcSinkTelemetry.resetPhases()

  def recordLedgerTrim(deleted: Long, failed: Boolean): Unit = CdcSinkTelemetry.recordLedgerTrim(deleted, failed)

  def recordLedgerGrowth(rowCount: Long, overdueRows: Long, oldestAgeSeconds: Long): Unit =
    CdcSinkTelemetry.recordLedgerGrowth(rowCount, overdueRows, oldestAgeSeconds)

  def ledgerRetentionSnapshot: (Long, Long, Long, Long, Long) = CdcSinkTelemetry.retentionSnapshot

  def resetLedgerRetention(): Unit = CdcSinkTelemetry.resetRetention()

  def recordSinkCommitDurationNanos(durationNanos: Long): Unit = {
    val safeNanos = math.max(0L, durationNanos)
    val ms        = safeNanos / 1000000L
    sinkCommitCount.incrementAndGet()
    sinkCommitSumNanos.addAndGet(safeNanos)
    var i = 0
    while (i < HistogramBoundsMs.length) {
      if (ms <= HistogramBoundsMs(i)) {
        sinkCommitBuckets.incrementAndGet(i)
      }
      i += 1
    }
    sinkCommitBuckets.incrementAndGet(HistogramBoundsMs.length)
    ()
  }

  def recordCaptureAppended(captureId: String, groups: Int, binlogLagMs: Long = -1L): Unit = {
    if (groups > 0) {
      captureGroupsTotal.computeIfAbsent(captureId, _ => new AtomicLong(0L)).addAndGet(groups.toLong)
    }
    if (binlogLagMs >= 0L) {
      captureBinlogLagMs.computeIfAbsent(captureId, _ => new AtomicLong(0L)).set(binlogLagMs)
    }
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
    CaptureReads.render(sb)
    sb.append("# TYPE cdc_activator_reconcile_skips_total counter\n")
    sb.append(s"cdc_activator_reconcile_skips_total ${reconcileSkipCount()}\n")
    sb.append("# TYPE cdc_activator_stuck_wake_hints_total counter\n")
    sb.append(s"cdc_activator_stuck_wake_hints_total ${stuckWakeHintCount()}\n")
    sb.append("# TYPE cdc_swallowed_failures_total counter\n")
    swallowedFailureSnapshot.toVector.sortBy(_._1).foreach { case (site, count) =>
      sb.append(s"cdc_swallowed_failures_total{site=\"$site\"} $count\n")
    }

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

    sb.append(
      "# HELP cdc_worker_active_entities Sharded TableActor entities currently materialized in JVM heap (excludes passivated cold tables).\n")
    sb.append("# TYPE cdc_worker_active_entities gauge\n")
    sb.append(s"cdc_worker_active_entities ${workerActiveEntities.get()}\n")

    sb.append("# HELP cdc_zset_events_coalesced_total Target DML events eliminated by DBSP Z-Set algebraic batch folding.\n")
    sb.append("# TYPE cdc_zset_events_coalesced_total counter\n")
    sb.append(s"cdc_zset_events_coalesced_total ${zsetEventsCoalescedTotal.get()}\n")

    sb.append("# HELP cdc_zset_zero_annihilated_total Transient Create..Delete cycles annihilated to 0_Z in STREAMING phase.\n")
    sb.append("# TYPE cdc_zset_zero_annihilated_total counter\n")
    sb.append(s"cdc_zset_zero_annihilated_total ${zsetZeroAnnihilatedTotal.get()}\n")

    if (!captureFreshnessLagMs.isEmpty) {
      sb.append("# HELP cdc_replication_freshness_lag_ms Wormhole inline heartbeat datamarker end-to-end freshness lag in milliseconds.\n")
      sb.append("# TYPE cdc_replication_freshness_lag_ms gauge\n")
      captureFreshnessLagMs.entrySet().asScala.toVector.sortBy(_.getKey).foreach { e =>
        sb.append(s"""cdc_replication_freshness_lag_ms{capture_id="${esc(e.getKey)}"} ${e.getValue.get()}\n""")
      }
    }

    sb.append("# HELP cdc_sink_commit_duration_seconds Target sink batch commit latency histogram in seconds.\n")
    sb.append("# TYPE cdc_sink_commit_duration_seconds histogram\n")
    var bIdx = 0
    while (bIdx < HistogramBoundLabels.length) {
      sb.append(s"""cdc_sink_commit_duration_seconds_bucket{le="${HistogramBoundLabels(bIdx)}"} ${sinkCommitBuckets.get(
          bIdx)}\n""")
      bIdx += 1
    }
    sb.append(
      s"""cdc_sink_commit_duration_seconds_bucket{le="+Inf"} ${sinkCommitBuckets.get(HistogramBoundLabels.length)}\n""")
    val sumSeconds = BigDecimal(sinkCommitSumNanos.get()) / BigDecimal(1000000000L)
    sb.append(s"cdc_sink_commit_duration_seconds_sum $sumSeconds\n")
    sb.append(s"cdc_sink_commit_duration_seconds_count ${sinkCommitCount.get()}\n")

    // Node-local per-phase timings and ledger retention state. A worker only knows its own shard, so each
    // replica publishes what it executed and the scrape aggregates across pods.
    CdcSinkTelemetry.renderPrometheus(sb, esc)

    if (!captureGroupsTotal.isEmpty) {
      sb.append("# HELP cdc_capture_groups_appended_total Total CDC transaction groups appended to shared log L.\n")
      sb.append("# TYPE cdc_capture_groups_appended_total counter\n")
      captureGroupsTotal.entrySet().asScala.toVector.sortBy(_.getKey).foreach { e =>
        sb.append(s"""cdc_capture_groups_appended_total{capture="${esc(e.getKey)}"} ${e.getValue.get()}\n""")
      }
    }

    if (!captureBinlogLagMs.isEmpty) {
      sb.append("# HELP cdc_capture_binlog_lag_ms Latest upstream binlog-to-capture-log append lag in milliseconds.\n")
      sb.append("# TYPE cdc_capture_binlog_lag_ms gauge\n")
      captureBinlogLagMs.entrySet().asScala.toVector.sortBy(_.getKey).foreach { e =>
        sb.append(s"""cdc_capture_binlog_lag_ms{capture="${esc(e.getKey)}"} ${e.getValue.get()}\n""")
      }
    }

    if (!captureGcFreedBytes.isEmpty) {
      sb.append("# HELP cdc_capture_log_freed_bytes_total Cumulative shared-log bytes reclaimed by GC.\n")
      sb.append("# TYPE cdc_capture_log_freed_bytes_total counter\n")
      captureGcFreedBytes.entrySet().asScala.toVector.sortBy(_.getKey).foreach { e =>
        sb.append(s"""cdc_capture_log_freed_bytes_total{capture="${esc(e.getKey)}"} ${e.getValue.get()}\n""")
      }
    }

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

    sb.append("# HELP cdc_e2e_trace_spans_total Completed W3C traceparent spans across Capture -> Artery -> Sink.\n")
    sb.append("# TYPE cdc_e2e_trace_spans_total counter\n")
    sb.append(s"cdc_e2e_trace_spans_total ${CdcTraceContext.completedSpanCount}\n")
    sb.append("# HELP cdc_e2e_trace_max_latency_ms Maximum observed end-to-end W3C traceparent latency in ms.\n")
    sb.append("# TYPE cdc_e2e_trace_max_latency_ms gauge\n")
    sb.append(s"cdc_e2e_trace_max_latency_ms ${CdcTraceContext.maxE2ELatencyMs}\n")

    sb.toString()
  }

  def latencyQuantileMs(quantile: Double): Double = {
    val total = sinkCommitCount.get()
    if (total <= 0L) 0.0
    else {
      val targetRank = math.max(1.0, total.toDouble * quantile)
      var prevCum    = 0L
      var prevBound  = 0.0
      var i          = 0
      var result     = -1.0
      while (i < HistogramBoundsMs.length && result < 0.0) {
        val cum   = sinkCommitBuckets.get(i)
        val upper = HistogramBoundsMs(i).toDouble
        if (cum.toDouble >= targetRank) {
          val bucketCount = math.max(1L, cum - prevCum).toDouble
          val frac        = (targetRank - prevCum.toDouble) / bucketCount
          result = BigDecimal(prevBound + frac * (upper - prevBound))
            .setScale(2, BigDecimal.RoundingMode.HALF_UP)
            .toDouble
        }
        prevCum = cum
        prevBound = upper
        i += 1
      }
      if (result < 0.0) HistogramBoundsMs.last.toDouble else result
    }
  }

  def snapshotCounters(): NodeCounterSnapshot = {
    val capGroups = captureGroupsTotal.values().asScala.map(_.get()).sum
    val capFreed  = captureGcFreedBytes.values().asScala.map(_.get()).sum
    NodeCounterSnapshot(
      rowsAppliedTotal = rowsAppliedTotal.get(),
      snapshotRowsTotal = snapshotRowsTotal.get(),
      directPushBatchesTotal = pushBatchesTotal.get(),
      logPollBatchesTotal = logPollBatchesTotal.get(),
      journalWritesCoalesced = journalCoalescedSaved.get(),
      transientRetriesTotal = transientRetriesTotal.get(),
      onlineDdlEvolutionsTotal = onlineDdlEvolutionsTotal.get(),
      quotaEvictionsTotal = quotaEvictionsTotal.get(),
      partitionsDroppedTotal = partitionsDroppedTotal.get(),
      controlFramesArchivedTotal = controlFramesArchivedTotal.get(),
      workerActiveEntities = workerActiveEntities.get(),
      sinkCommitCount = sinkCommitCount.get(),
      captureGroupsAppendedTotal = capGroups,
      captureGcFreedBytesTotal = capFreed,
      sinkP50Ms = latencyQuantileMs(0.50),
      sinkP95Ms = latencyQuantileMs(0.95),
      sinkP99Ms = latencyQuantileMs(0.99)
    )
  }

  /**
   * Renders cluster-aggregated + per-node JVM/GC/Pekko/Ledger Prometheus exposition so scraping
   * `:8080/metrics` on `pekko-cdc-capture` surfaces complete cluster telemetry.
   */
  def renderClusterPrometheus(summary: CdcClusterSummary): String = {
    val sb = new StringBuilder(6144)
    sb.append("# HELP cdc_rows_applied_total Cluster-wide incremental CDC groups applied to target tables.\n")
    sb.append("# TYPE cdc_rows_applied_total counter\n")
    sb.append(s"cdc_rows_applied_total ${summary.rowsAppliedTotal}\n")

    sb.append("# HELP cdc_snapshot_rows_total Cluster-wide baseline snapshot rows scanned and written.\n")
    sb.append("# TYPE cdc_snapshot_rows_total counter\n")
    sb.append(s"cdc_snapshot_rows_total ${summary.snapshotRowsTotal}\n")

    sb.append("# HELP cdc_batches_received_total Cluster-wide incremental batches delivered by transport mode.\n")
    sb.append("# TYPE cdc_batches_received_total counter\n")
    sb.append(s"""cdc_batches_received_total{source="direct_push"} ${summary.directPushBatchesTotal}\n""")
    sb.append(s"""cdc_batches_received_total{source="log_poll"} ${summary.logPollBatchesTotal}\n""")

    sb.append("# HELP cdc_direct_push_hit_ratio Cluster-wide Artery TCP fast-path hit ratio (0.0..1.0).\n")
    sb.append("# TYPE cdc_direct_push_hit_ratio gauge\n")
    sb.append(s"cdc_direct_push_hit_ratio ${summary.directPushHitRatio}\n")

    sb.append("# HELP cdc_journal_writes_coalesced_total State DB journal transactions saved by batch coalescing.\n")
    sb.append("# TYPE cdc_journal_writes_coalesced_total counter\n")
    sb.append(s"cdc_journal_writes_coalesced_total ${summary.journalWritesCoalesced}\n")

    sb.append("# HELP cdc_transient_retries_total Cluster-wide exponential-backoff transient retries.\n")
    sb.append("# TYPE cdc_transient_retries_total counter\n")
    sb.append(s"cdc_transient_retries_total ${summary.transientRetriesTotal}\n")

    sb.append("# HELP cdc_online_ddl_evolutions_total Cluster-wide lossless online DDL evolutions.\n")
    sb.append("# TYPE cdc_online_ddl_evolutions_total counter\n")
    sb.append(s"cdc_online_ddl_evolutions_total ${summary.onlineDdlEvolutionsTotal}\n")

    sb.append("# HELP cdc_quota_evictions_total Slow-table spool quota circuit-breaker isolations.\n")
    sb.append("# TYPE cdc_quota_evictions_total counter\n")
    sb.append(s"cdc_quota_evictions_total ${summary.quotaEvictionsTotal}\n")

    sb.append("# HELP cdc_capture_log_partitions_dropped_total Sealed range partitions dropped in O(1) DDL time.\n")
    sb.append("# TYPE cdc_capture_log_partitions_dropped_total counter\n")
    sb.append(s"cdc_capture_log_partitions_dropped_total ${summary.partitionsDroppedTotal}\n")

    sb.append("# HELP cdc_capture_log_control_archived_total Control/anchor frames rescued prior to partition drop.\n")
    sb.append("# TYPE cdc_capture_log_control_archived_total counter\n")
    sb.append(s"cdc_capture_log_control_archived_total ${summary.controlFramesArchivedTotal}\n")

    sb.append("# HELP cdc_worker_active_entities Sharded TableActor entities currently materialized across Workers.\n")
    sb.append("# TYPE cdc_worker_active_entities gauge\n")
    sb.append(s"cdc_worker_active_entities ${summary.workerActiveEntities}\n")

    sb.append("# HELP cdc_sink_commit_count_total Cluster-wide atomic target sink batch commits.\n")
    sb.append("# TYPE cdc_sink_commit_count_total counter\n")
    sb.append(s"cdc_sink_commit_count_total ${summary.sinkCommitCount}\n")

    sb.append("# HELP cdc_sink_commit_latency_ms Target sink batch commit latency quantiles in milliseconds.\n")
    sb.append("# TYPE cdc_sink_commit_latency_ms gauge\n")
    sb.append(s"""cdc_sink_commit_latency_ms{quantile="0.50"} ${summary.sinkP50Ms}\n""")
    sb.append(s"""cdc_sink_commit_latency_ms{quantile="0.95"} ${summary.sinkP95Ms}\n""")
    sb.append(s"""cdc_sink_commit_latency_ms{quantile="0.99"} ${summary.sinkP99Ms}\n""")

    // Per-phase sink timings. Without these, a slow table can only be described end-to-end, and the first
    // three hypotheses about the single-table bottleneck were all wrong for exactly that reason.
    // Per-phase sink timings and ledger retention state, shared with the node-level renderer.
    CdcSinkTelemetry.renderPrometheus(sb, esc)

    sb.append("# HELP pekko_cdc_cluster_nodes_active Active Pekko CDC nodes by role (capture | worker).\n")
    sb.append("# TYPE pekko_cdc_cluster_nodes_active gauge\n")
    sb.append(s"""pekko_cdc_cluster_nodes_active{role="capture"} ${summary.captureMastersActive}\n""")
    sb.append(s"""pekko_cdc_cluster_nodes_active{role="worker"} ${summary.workerNodesActive}\n""")

    if (summary.nodes.nonEmpty) {
      sb.append("# HELP pekko_cdc_node_heap_used_bytes Per-node JVM heap memory currently used in bytes.\n")
      sb.append("# TYPE pekko_cdc_node_heap_used_bytes gauge\n")
      summary.nodes.foreach { n =>
        sb.append(s"""pekko_cdc_node_heap_used_bytes{node="${esc(n.nodeId)}",role="${esc(n.role)}",address="${esc(
            n.address)}"} ${n.heapUsedBytes}\n""")
      }

      sb.append("# HELP pekko_cdc_node_heap_max_bytes Per-node JVM maximum heap capacity in bytes.\n")
      sb.append("# TYPE pekko_cdc_node_heap_max_bytes gauge\n")
      summary.nodes.foreach { n =>
        sb.append(s"""pekko_cdc_node_heap_max_bytes{node="${esc(n.nodeId)}",role="${esc(
            n.role)}"} ${n.heapMaxBytes}\n""")
      }

      sb.append("# HELP pekko_cdc_node_nonheap_used_bytes Per-node JVM non-heap (Metaspace/CodeCache) bytes.\n")
      sb.append("# TYPE pekko_cdc_node_nonheap_used_bytes gauge\n")
      summary.nodes.foreach { n =>
        sb.append(s"""pekko_cdc_node_nonheap_used_bytes{node="${esc(n.nodeId)}",role="${esc(
            n.role)}"} ${n.nonHeapUsedBytes}\n""")
      }

      sb.append("# HELP pekko_cdc_node_threads_live Per-node live JVM thread count.\n")
      sb.append("# TYPE pekko_cdc_node_threads_live gauge\n")
      summary.nodes.foreach { n =>
        sb.append(s"""pekko_cdc_node_threads_live{node="${esc(n.nodeId)}",role="${esc(n.role)}"} ${n.liveThreads}\n""")
      }

      sb.append("# HELP pekko_cdc_node_gc_collections_total Per-node cumulative JVM GC collection count.\n")
      sb.append("# TYPE pekko_cdc_node_gc_collections_total counter\n")
      summary.nodes.foreach { n =>
        sb.append(s"""pekko_cdc_node_gc_collections_total{node="${esc(n.nodeId)}",role="${esc(
            n.role)}"} ${n.gcCount}\n""")
      }

      sb.append("# HELP pekko_cdc_node_gc_time_ms_total Per-node cumulative JVM GC pause time in milliseconds.\n")
      sb.append("# TYPE pekko_cdc_node_gc_time_ms_total counter\n")
      summary.nodes.foreach { n =>
        sb.append(s"""pekko_cdc_node_gc_time_ms_total{node="${esc(n.nodeId)}",role="${esc(n.role)}"} ${n.gcTimeMs}\n""")
      }

      sb.append("# HELP pekko_cdc_node_uptime_seconds Per-node JVM process uptime in seconds.\n")
      sb.append("# TYPE pekko_cdc_node_uptime_seconds gauge\n")
      summary.nodes.foreach { n =>
        val upSec = math.max(0L, (summary.observedAt - n.startedAt) / 1000L)
        sb.append(s"""pekko_cdc_node_uptime_seconds{node="${esc(n.nodeId)}",role="${esc(n.role)}"} $upSec\n""")
      }

      sb.append("# HELP pekko_cdc_node_active_actors Per-node materialized Pekko CDC domain/table actors.\n")
      sb.append("# TYPE pekko_cdc_node_active_actors gauge\n")
      summary.nodes.foreach { n =>
        sb.append(s"""pekko_cdc_node_active_actors{node="${esc(n.nodeId)}",role="${esc(
            n.role)}"} ${n.activeEntities}\n""")
      }

      sb.append("# HELP pekko_cdc_node_hosted_shards Per-node hosted Pekko Cluster Sharding shards.\n")
      sb.append("# TYPE pekko_cdc_node_hosted_shards gauge\n")
      summary.nodes.foreach { n =>
        sb.append(s"""pekko_cdc_node_hosted_shards{node="${esc(n.nodeId)}",role="${esc(
            n.role)}"} ${n.hostedShards}\n""")
      }
    }

    if (summary.captureLedgers.nonEmpty) {
      sb.append("# HELP cdc_capture_log_used_bytes Current bytes retained in pekko_capture_log.\n")
      sb.append("# TYPE cdc_capture_log_used_bytes gauge\n")
      summary.captureLedgers.foreach { l =>
        sb.append(s"""cdc_capture_log_used_bytes{capture="${esc(l.captureId)}"} ${l.usedBytes}\n""")
      }

      sb.append("# HELP cdc_capture_log_max_bytes Configured capacity ceiling for pekko_capture_log.\n")
      sb.append("# TYPE cdc_capture_log_max_bytes gauge\n")
      summary.captureLedgers.foreach { l =>
        sb.append(s"""cdc_capture_log_max_bytes{capture="${esc(l.captureId)}"} ${l.maxBytes}\n""")
      }

      sb.append("# HELP pekko_cdc_capture_next_seq Authoritative next sequence cursor in pekko_capture_readers.\n")
      sb.append("# TYPE pekko_cdc_capture_next_seq counter\n")
      summary.captureLedgers.foreach { l =>
        sb.append(s"""pekko_cdc_capture_next_seq{capture="${esc(l.captureId)}"} ${l.nextSeq}\n""")
      }

      sb.append("# HELP pekko_cdc_capture_ack_checkpoint_seq Global folded ACK safe ceiling sequence.\n")
      sb.append("# TYPE pekko_cdc_capture_ack_checkpoint_seq gauge\n")
      summary.captureLedgers.foreach { l =>
        sb.append(s"""pekko_cdc_capture_ack_checkpoint_seq{capture="${esc(l.captureId)}"} ${l.ackCheckpointSeq}\n""")
      }

      sb.append("# HELP pekko_cdc_capture_owner_epoch Monotonic fenced lease epoch per capture domain.\n")
      sb.append("# TYPE pekko_cdc_capture_owner_epoch gauge\n")
      summary.captureLedgers.foreach { l =>
        sb.append(s"""pekko_cdc_capture_owner_epoch{capture="${esc(l.captureId)}",state="${esc(
            l.ownerState.getOrElse("UNKNOWN"))}"} ${l.ownerEpoch.getOrElse(0L)}\n""")
      }

      sb.append("# HELP pekko_cdc_capture_subscriptions_active Open subscriptions registered in L.\n")
      sb.append("# TYPE pekko_cdc_capture_subscriptions_active gauge\n")
      summary.captureLedgers.foreach { l =>
        sb.append(s"""pekko_cdc_capture_subscriptions_active{capture="${esc(
            l.captureId)}"} ${l.activeSubscriptions}\n""")
      }
    }

    if (summary.tasksByPhase.nonEmpty) {
      sb.append("# HELP cdc_tasks_by_phase Current number of table subscriptions in each lifecycle phase.\n")
      sb.append("# TYPE cdc_tasks_by_phase gauge\n")
      summary.tasksByPhase.toVector.sortBy(_._1).foreach { case (ph, n) =>
        sb.append(s"""cdc_tasks_by_phase{phase="${esc(ph)}"} $n\n""")
      }
    }

    sb.append("# HELP cdc_e2e_trace_spans_total Completed W3C traceparent spans across Capture -> Artery -> Sink.\n")
    sb.append("# TYPE cdc_e2e_trace_spans_total counter\n")
    sb.append(s"cdc_e2e_trace_spans_total ${CdcTraceContext.completedSpanCount}\n")
    sb.append("# HELP cdc_e2e_trace_max_latency_ms Maximum observed end-to-end W3C traceparent latency in ms.\n")
    sb.append("# TYPE cdc_e2e_trace_max_latency_ms gauge\n")
    sb.append(s"cdc_e2e_trace_max_latency_ms ${CdcTraceContext.maxE2ELatencyMs}\n")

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
      "workerActiveEntities"       -> JsNumber(workerActiveEntities.get()),
      "sinkCommitCount"            -> JsNumber(sinkCommitCount.get()),
      "e2eTraceSpansTotal"         -> JsNumber(CdcTraceContext.completedSpanCount),
      "e2eTraceMaxLatencyMs"       -> JsNumber(CdcTraceContext.maxE2ELatencyMs),
      "captureLogUsedBytes" -> JsObject(
        captureLogUsedBytes.entrySet().asScala.map(e => e.getKey -> JsNumber(e.getValue.get())).toMap),
      "tasksByPhase" -> JsObject(phaseCounts.map { case (k, v) => k -> JsNumber(v) })
    )
  }
}
