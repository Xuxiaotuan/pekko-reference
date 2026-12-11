package cn.xuyinyin.magic.cdc.model

import org.slf4j.Logger

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.util.control.NonFatal

/**
 * One place to swallow an exception **visibly**.
 *
 * A bare `catch` that returns unit costs more than it looks. The retention defect is the canonical case: a
 * `BEFORE DELETE` trigger refused every delete, the apply path swallowed the refusal, and 730,405 rows with 100%
 * past retention kept reporting as a healthy empty ledger. The resulting `1.1 ms/row` was attributed to the ledger
 * itself and reached the paper before four isolated probes disproved it.
 *
 * This helper is deliberately **not** an exception-handling abstraction. It does not retry, does not alter control
 * flow, and does not decide whether the failure matters. It only guarantees that a failure which is being ignored
 * is *counted* and *logged at a bounded rate*, so "the author thought about it" and "the author forgot" stop
 * looking identical in the source.
 *
 * Two rules keep it honest:
 *   - `site` is a stable label owned by the call site (e.g. `"capture.task-cancel.release-claim"`), never a message.
 *   - the first occurrence is always logged, so a site that fails once is never silent.
 */
object SwallowedFailures {

  /** Default spacing between log lines for one site; the counter is incremented on every occurrence. */
  private val LogIntervalMs = 60000L

  private val lastLoggedAt = new ConcurrentHashMap[String, AtomicLong]()

  /**
   * Runs `body`, records and logs any non-fatal failure, and returns whether it completed.
   *
   * `false` means the work failed. Callers that must not continue on failure should not use this helper at all -
   * they should let the exception propagate.
   */
  def run(site: String)(body: => Unit)(implicit log: Logger): Boolean =
    try {
      body
      true
    } catch {
      case NonFatal(error) =>
        record(site, error)
        false
    }

  /**
   * Same as [[run]] but with an explicit description of what the failed step was responsible for, so the log line
   * says what is now untrue rather than only where it happened.
   */
  def run(site: String, consequence: String)(body: => Unit)(implicit log: Logger): Boolean =
    try {
      body
      true
    } catch {
      case NonFatal(error) =>
        record(site, error, Some(consequence))
        false
    }

  private def record(site: String, error: Throwable, consequence: Option[String] = None)(implicit
      log: Logger): Unit = {
    CdcMetrics.recordSwallowedFailure(site)
    if (shouldLog(site)) {
      val suffix = consequence.map(c => s"; consequence: $c").getOrElse("")
      log.warn(
        "CDC swallowed failure site={}{} occurrences={} error={}",
        site,
        suffix,
        Long.box(CdcMetrics.swallowedFailureCount(site)),
        s"${error.getClass.getSimpleName}: ${error.getMessage}")
    }
  }

  /** Logs the first occurrence immediately, then at most once per [[LogIntervalMs]] per site. */
  private def shouldLog(site: String): Boolean = {
    val now = System.currentTimeMillis()
    val seen = lastLoggedAt.computeIfAbsent(site, _ => new AtomicLong(0L))
    val prev = seen.get()
    now - prev >= LogIntervalMs && seen.compareAndSet(prev, now)
  }

  def clear(): Unit = lastLoggedAt.clear()
}
