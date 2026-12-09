package cn.xuyinyin.magic.cdc.model

import java.util.concurrent.atomic.{AtomicLong, AtomicLongArray}

import org.slf4j.LoggerFactory

/**
 * Temporary, rate-limited instrumentation for the batch-shape investigation.
 *
 * The open question: is `SubSpanBatchPipeline` actually overlapping `K` lanes on the live path, or does
 * every emitted batch contain a single transaction group (which makes the pipeline degenerate to one
 * serial lane)? Answering it needs three numbers that the existing metrics do not expose:
 *
 *   - the distribution of `rows.size` per emitted batch (groups per batch),
 *   - how many segments / distinct lanes a batch is planned into,
 *   - the wall time of one `commit`, so the per-batch round trip can be read directly.
 *
 * Logging is sampled: the first `WarmupEvents` events are always logged, then every `SampleEvery`-th one,
 * plus a rolling summary. This keeps a 20k-row run to a few dozen lines instead of thousands.
 */
object BatchShapeDiagnostics {
  private val logger = LoggerFactory.getLogger("cn.xuyinyin.magic.cdc.diagnostics.BatchShape")

  /** Opt-in switch (`cdc.diagnostics.batch-shape`). Off by default so production runs emit no extra lines. */
  private val enabled: Boolean =
    scala.util
      .Try(com.typesafe.config.ConfigFactory.load().getBoolean("cdc.diagnostics.batch-shape"))
      .getOrElse(false)

  private val WarmupEvents = 3L
  private val SampleEvery  = 16L

  private val readEvents   = new AtomicLong(0L)
  private val pushedBatches = new AtomicLong(0L)
  private val polledBatches = new AtomicLong(0L)
  private val groupsRead    = new AtomicLong(0L)
  private val commitEvents  = new AtomicLong(0L)
  private val commitGroups  = new AtomicLong(0L)
  private val commitNanos   = new AtomicLong(0L)
  private val finalizeEvents = new AtomicLong(0L)
  private val finalizeNanos  = new AtomicLong(0L)

  /** `rows.size` histogram, bucketed: 1, 2-3, 4-7, 8-15, 16-31, 32-63, 64+ */
  private val readBuckets = new AtomicLongArray(7)
  private val multiLaneBatches = new AtomicLong(0L)

  /**
   * Per-phase sample ring. A mean alone is misleading here: one GC pause or one scheduler hiccup inflates it by
   * tens of milliseconds, which is exactly the order of magnitude being attributed. Percentiles are kept instead,
   * over a bounded window so memory stays flat during a long run.
   */
  private final class SegmentStats {
    private val Cap    = 2048
    private val ring   = new Array[Long](Cap)
    private var n      = 0L
    private var pos    = 0
    private var sumMs  = 0L

    def add(millis: Long): Unit = synchronized {
      ring(pos) = millis
      pos = (pos + 1) % Cap
      n += 1L
      sumMs += millis
    }

    /** `(count, mean, p50, p95, p99)` over the retained window. */
    def snapshot: (Long, Long, Long, Long, Long) = synchronized {
      val size = math.min(n, Cap.toLong).toInt
      if (size == 0) (0L, 0L, 0L, 0L, 0L)
      else {
        val sorted = java.util.Arrays.copyOf(ring, size)
        java.util.Arrays.sort(sorted)
        def pick(p: Double): Long = sorted(math.min(size - 1, math.max(0, math.ceil(size * p).toInt - 1)))
        (n, sumMs / n, pick(0.50), pick(0.95), pick(0.99))
      }
    }
  }

  private val segments = new java.util.concurrent.ConcurrentHashMap[String, SegmentStats]()

  /** Records one completed phase of a batch commit; percentiles are reported by [[segmentReport]]. */
  def onSegment(name: String, millis: Long): Unit = {
    // Always-on: the phase timing feeds the Prometheus gauges regardless of the verbose logger below, because
    // the whole point of this instrumentation is to answer "which phase is the limiter" without a redeploy.
    CdcMetrics.recordSinkPhase(name, millis)
    if (!enabled) return
    segments.computeIfAbsent(name, _ => new SegmentStats).add(millis)
  }

  private def segmentReport(): String = {
    val sb = new StringBuilder
    segments.forEach { (name, stats) =>
      val (count, mean, p50, p95, p99) = stats.snapshot
      if (count > 0L) {
        if (sb.nonEmpty) sb.append(' ')
        sb.append(name)
          .append("[n=").append(count)
          .append(" avg=").append(mean)
          .append(" p50=").append(p50)
          .append(" p95=").append(p95)
          .append(" p99=").append(p99)
          .append(']')
      }
    }
    sb.toString
  }

  private def bucketOf(n: Int): Int =
    if (n <= 1) 0
    else if (n <= 3) 1
    else if (n <= 7) 2
    else if (n <= 15) 3
    else if (n <= 31) 4
    else if (n <= 63) 5
    else 6

  private def sample(counter: AtomicLong): Boolean = {
    val n = counter.incrementAndGet()
    n <= WarmupEvents || n % SampleEvery == 0L
  }

  /** Called once per batch handed from the shared-log reader (or the Artery push queue) to the stream. */
  def onBatchRead(rows: Int, fromDirectPush: Boolean): Unit = {
    if (!enabled) return
    groupsRead.addAndGet(rows.toLong)
    readBuckets.incrementAndGet(bucketOf(rows))
    if (fromDirectPush) pushedBatches.incrementAndGet() else polledBatches.incrementAndGet()
    if (sample(readEvents)) {
      logger.info(
        "CDC batch-shape read rows={} directPush={} totalBatches={} pushed={} polled={} totalGroups={}",
        Int.box(rows),
        java.lang.Boolean.valueOf(fromDirectPush),
        Long.box(readEvents.get()),
        Long.box(pushedBatches.get()),
        Long.box(polledBatches.get()),
        Long.box(groupsRead.get()))
    }
  }

  /** Called after a batch has been decomposed into per-lane segments, before any lane runs. */
  def onCommitPlan(rows: Int, segments: Int, distinctLanes: Int): Unit =
    if (distinctLanes > 1) multiLaneBatches.incrementAndGet()

  /** Called when a `commit` future completes, with its wall time in milliseconds. */
  def onCommitDone(subs: String, rows: Int, millis: Long): Unit = {
    if (!enabled) return
    commitGroups.addAndGet(rows.toLong)
    commitNanos.addAndGet(millis * 1000000L)
    if (sample(commitEvents)) {
      val done    = commitEvents.get()
      val groups  = commitGroups.get()
      val avgMs   = if (done == 0L) 0L else commitNanos.get() / done / 1000000L
      val rowsAvg = if (done == 0L) 0L else groups / done
      logger.info(
        "CDC batch-shape commit sub={} rows={} millis={} commits={} avgMillis={} avgRowsPerCommit={} " +
          "multiLaneBatches={} readBuckets=[1,2-3,4-7,8-15,16-31,32-63,64+]=[{}] segments[{}]",
        subs.take(12),
        Int.box(rows),
        Long.box(millis),
        Long.box(done),
        Long.box(avgMs),
        Long.box(rowsAvg),
        Long.box(multiLaneBatches.get()),
        bucketReport(),
        segmentReport())
    }
  }

  /** Force-emits the accumulated per-phase averages (used at the end of a measurement run). */
  def flushSegments(): Unit = {
    val report = segmentReport()
    if (report.nonEmpty) logger.info("CDC batch-shape segments {}", report)
  }

  /** Called after the post-commit durability step (`J` journal persist + `L` consumer ACK) completes. */
  def onFinalizeDone(subs: String, millis: Long): Unit = {
    // `finalize` is a single-slot stage (`mapAsync(1)`) behind the `W`-wide commit stage, so it is the one phase
    // whose cost is paid entirely outside the pipeline's parallelism. It has to be visible in the metrics for
    // that reason: a 150 ms journal+ACK flush stalls every lane, which no per-commit number would reveal.
    CdcMetrics.recordSinkPhase("finalize", millis)
    if (!enabled) return
    finalizeNanos.addAndGet(millis * 1000000L)
    val n = finalizeEvents.incrementAndGet()
    if (n <= WarmupEvents || n % SampleEvery == 0L) {
      val avg = if (n == 0L) 0L else finalizeNanos.get() / n / 1000000L
      logger.info(
        "CDC batch-shape finalize sub={} millis={} count={} avgMillis={}",
        subs.take(12),
        Long.box(millis),
        Long.box(n),
        Long.box(avg))
    }
  }

  private def bucketReport(): String = {
    val b = new StringBuilder
    var i = 0
    while (i < 7) {
      if (i > 0) b.append(',')
      b.append(readBuckets.get(i))
      i += 1
    }
    b.toString
  }
}
