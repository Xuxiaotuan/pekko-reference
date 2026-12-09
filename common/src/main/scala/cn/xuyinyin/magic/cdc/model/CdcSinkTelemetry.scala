package cn.xuyinyin.magic.cdc.model

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

import scala.jdk.CollectionConverters._

/**
 * Sink-side telemetry that has to stay always-on: per-commit-phase latency rings and group-ledger retention state.
 *
 * Kept separate from [[CdcMetrics]] so that registry stays a thin delegating surface (and under the repository's
 * file-size limit), and because both blocks of state share the same reason for existing: the 2026-12-09 single-table
 * investigation burned three wrong hypotheses on bottlenecks that one scrape of these numbers would have identified
 * immediately.
 */
object CdcSinkTelemetry {

  // -----------------------------------------------------------------------------------------------
  // Per-phase commit timings
  // -----------------------------------------------------------------------------------------------

  /**
   * Bounded ring per commit phase (`queueWait`, `ledgerClaim`, `applyEvents`, `commit`, `finalize`, ...).
   *
   * One latency number per batch cannot answer "which phase is the limiter": a mean is dominated by GC pauses and a
   * single tail sample hides the shape. The rings keep the last [[PhaseRingCap]] samples per phase, so a scrape yields
   * percentiles at a fixed, tiny cost (one array store per event, no allocation), and the numbers are available with
   * the verbose diagnostic logger switched off.
   */
  private val PhaseRingCap = 1024

  private final class PhaseRing {
    private val samples = new Array[Long](PhaseRingCap)
    private var pos     = 0
    private var n       = 0L

    def add(millis: Long): Unit = synchronized {
      samples(pos) = millis
      pos = (pos + 1) % PhaseRingCap
      n += 1L
    }

    /** `(count, mean, p50, p95, p99)` in milliseconds over the retained window. */
    def snapshot: (Long, Long, Long, Long, Long) = synchronized {
      val size = math.min(n, PhaseRingCap.toLong).toInt
      if (size == 0) (0L, 0L, 0L, 0L, 0L)
      else {
        val sorted = java.util.Arrays.copyOf(samples, size)
        java.util.Arrays.sort(sorted)
        def pick(p: Double): Long = sorted(math.min(size - 1, math.max(0, math.ceil(size * p).toInt - 1)))
        var sum = 0L
        var i   = 0
        while (i < size) { sum += sorted(i); i += 1 }
        (n, sum / size, pick(0.50), pick(0.95), pick(0.99))
      }
    }
  }

  private val phaseRings = new ConcurrentHashMap[String, PhaseRing]()

  def recordPhase(phase: String, millis: Long): Unit =
    phaseRings.computeIfAbsent(phase, _ => new PhaseRing).add(math.max(0L, millis))

  /** `(phase, count, meanMs, p50Ms, p95Ms, p99Ms)`, sorted by name for stable exposition. */
  def phaseSnapshot: Vector[(String, Long, Long, Long, Long, Long)] =
    phaseRings.asScala.toVector.sortBy(_._1).map { case (phase, ring) =>
      val (count, mean, p50, p95, p99) = ring.snapshot
      (phase, count, mean, p50, p95, p99)
    }

  def resetPhases(): Unit = phaseRings.clear()

  // -----------------------------------------------------------------------------------------------
  // Group-ledger retention
  // -----------------------------------------------------------------------------------------------

  /**
   * Retention is the only thing bounding `pekko_sync_cdc_group_ledger`, and the ledger's primary key is a random
   * digest — so once the table outgrows the instance's readable cache, every insert costs a random page touch.
   * Measured on the same table, same 277 rows: sequential keys `12 ms`, random SHA-256 keys `205 ms` (`17x`).
   *
   * That makes "is retention actually deleting" a throughput question, not a housekeeping one, so it must not be
   * inferable only from a silent no-op. These counters and gauges are the direct answer.
   */
  private val trimDeletedTotal = new AtomicLong(0L)
  private val trimFailedTotal  = new AtomicLong(0L)
  private val rowsGauge        = new AtomicLong(-1L)
  private val overdueRowsGauge = new AtomicLong(-1L)
  private val oldestAgeSeconds = new AtomicLong(0L)

  def recordLedgerTrim(deleted: Long, failed: Boolean): Unit = {
    if (deleted > 0L) trimDeletedTotal.addAndGet(deleted)
    if (failed) trimFailedTotal.incrementAndGet()
    ()
  }

  def recordLedgerGrowth(rowCount: Long, overdueRows: Long, oldestAge: Long): Unit = {
    rowsGauge.set(rowCount)
    overdueRowsGauge.set(overdueRows)
    oldestAgeSeconds.set(oldestAge)
  }

  /** `(deletedTotal, failedTotal, rowCount, overdueRows, oldestAgeSeconds)`; gauges are `-1` when never set. */
  def retentionSnapshot: (Long, Long, Long, Long, Long) =
    (trimDeletedTotal.get(), trimFailedTotal.get(), rowsGauge.get(), overdueRowsGauge.get(), oldestAgeSeconds.get())

  def resetRetention(): Unit = {
    trimDeletedTotal.set(0L)
    trimFailedTotal.set(0L)
    rowsGauge.set(-1L)
    overdueRowsGauge.set(-1L)
    oldestAgeSeconds.set(0L)
  }

  /** Appends the Prometheus exposition for every series above. Callers own the `StringBuilder`. */
  def renderPrometheus(sb: StringBuilder, esc: String => String): Unit = {
    val phases = phaseSnapshot
    if (phases.nonEmpty) {
      sb.append("# HELP cdc_sink_phase_ms Sink commit phase latency quantiles in milliseconds.\n")
      sb.append("# TYPE cdc_sink_phase_ms gauge\n")
      phases.foreach { case (phase, _, mean, p50, p95, p99) =>
        val q = esc(phase)
        sb.append(s"""cdc_sink_phase_ms{phase="$q",quantile="0.50"} $p50\n""")
        sb.append(s"""cdc_sink_phase_ms{phase="$q",quantile="0.95"} $p95\n""")
        sb.append(s"""cdc_sink_phase_ms{phase="$q",quantile="0.99"} $p99\n""")
        sb.append(s"""cdc_sink_phase_ms{phase="$q",quantile="mean"} $mean\n""")
      }
      sb.append("# HELP cdc_sink_phase_events_total Samples retained per sink commit phase.\n")
      sb.append("# TYPE cdc_sink_phase_events_total counter\n")
      phases.foreach { case (phase, count, _, _, _, _) =>
        sb.append(s"""cdc_sink_phase_events_total{phase="${esc(phase)}"} $count\n""")
      }
    }

    val (deleted, failed, rows, overdue, oldest) = retentionSnapshot
    sb.append("# HELP cdc_ledger_trim_deleted_total Expired group-ledger rows removed by retention.\n")
    sb.append("# TYPE cdc_ledger_trim_deleted_total counter\n")
    sb.append(s"cdc_ledger_trim_deleted_total $deleted\n")
    sb.append("# HELP cdc_ledger_trim_failed_total Retention passes that could not delete (e.g. an immutability trigger).\n")
    sb.append("# TYPE cdc_ledger_trim_failed_total counter\n")
    sb.append(s"cdc_ledger_trim_failed_total $failed\n")
    if (rows >= 0L) {
      sb.append("# HELP cdc_ledger_rows Group-ledger row count; unbounded growth raises per-insert cost.\n")
      sb.append("# TYPE cdc_ledger_rows gauge\n")
      sb.append(s"cdc_ledger_rows $rows\n")
      sb.append("# HELP cdc_ledger_rows_overdue Rows already past the configured retention window.\n")
      sb.append("# TYPE cdc_ledger_rows_overdue gauge\n")
      sb.append(s"cdc_ledger_rows_overdue $overdue\n")
      sb.append("# HELP cdc_ledger_oldest_age_seconds Age of the oldest retained ledger row.\n")
      sb.append("# TYPE cdc_ledger_oldest_age_seconds gauge\n")
      sb.append(s"cdc_ledger_oldest_age_seconds $oldest\n")
    }
  }
}
