package cn.xuyinyin.magic.cdc.journal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Why a journal write was rejected, counted per predicate.
 *
 * Context: a cold-starting table intermittently parks in `PAUSED` with `checkpoint_rejected`. That error is
 * only raised after nine consecutive `Write` rejections, and `Write` is rejected by a conjunction of eight
 * independent predicates, so the failure message alone cannot say which one kept failing. Two candidates are
 * plausible and point at completely different fixes:
 *
 *   - a **revision race** (`expected != revision`): another legitimate writer keeps winning the CAS,
 *   - a **phase or identity mismatch**: a stale writer from an earlier attempt, or a transition the graph
 *     does not permit.
 *
 * This object separates them with data instead of argument. It is observation-only: it never changes an
 * outcome, it only records which predicate refused and emits one warning per reason per process, so a single
 * cold-start run produces a definitive answer without a log flood.
 */
object BootstrapJournalWriteRejections {

  private val counts = new ConcurrentHashMap[String, AtomicLong]()
  private val warned = ConcurrentHashMap.newKeySet[String]()

  /** `record` returns a warning text only the first time a reason is seen in this process. */
  def record(reason: String, bootstrapId: String, detail: String): Option[String] = {
    counts.computeIfAbsent(reason, _ => new AtomicLong()).incrementAndGet()
    if (warned.add(reason))
      Some(s"bootstrap journal write rejected bootstrapId=$bootstrapId reason=$reason $detail")
    else None
  }

  /**
   * Names the first predicate in the `valid` conjunction that failed.
   *
   * Order matters only for reporting: the conjunction is false if any term is false, and reporting the first
   * one is enough to identify the family of the problem.
   */
  def classify(current: BootstrapProgress, expected: Long, next: BootstrapProgress): String =
    if (current.phase == "RECOVERY_PENDING") "recovery_pending"
    else if (expected != current.revision) "revision_mismatch"
    else if (next.revision != expected + 1) "revision_not_incremented"
    else if (!BootstrapPhases.allowed(current.phase, next.phase)) "phase_transition"
    else if (current.cancelRequested && !next.cancelRequested) "cancel_flag"
    else if (current.definition.nonEmpty && next.definition != current.definition) "definition_changed"
    else if (current.executionId.nonEmpty && next.executionId != current.executionId) "execution_id_changed"
    else if (next.recoveryPermit != current.recoveryPermit) "recovery_permit_changed"
    else if (next.recoveryReceiptDigest != current.recoveryReceiptDigest) "recovery_receipt_changed"
    else if (next.recoveryAttempts < current.recoveryAttempts || next.recoveryAttempts > BootstrapPhases.MaxRecoveryAttempts)
      "recovery_attempts_out_of_range"
    else if (next.gcCheckpoint != current.gcCheckpoint) "gc_checkpoint_changed"
    else "unknown"

  /** `reason -> count` snapshot, for a log line or a test assertion. */
  def snapshot: Map[String, Long] = {
    val out = scala.collection.mutable.Map.empty[String, Long]
    counts.forEach((k, v) => out += (k -> v.get()))
    out.toMap
  }

  def total: Long = snapshot.values.sum

  /** Test hook: clears counters and the warned set. */
  def reset(): Unit = {
    counts.clear()
    warned.clear()
  }
}
