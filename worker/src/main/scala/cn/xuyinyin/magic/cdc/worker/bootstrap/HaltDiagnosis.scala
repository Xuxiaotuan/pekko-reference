package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.model.ExecutionFailure

/**
 * Chooses the string persisted as `failure_detail` for a halted bootstrap.
 *
 * The field exists so an operator can answer "why did this table stop". It has been wrong twice, both times by
 * letting a **code** overwrite the only informative artifact:
 *
 *   - `automatic_recovery_exhausted: automatic_recovery_exhausted` replaced a real `capture_not_ready` diagnosis on
 *     `bench_k4_102433_r2` (2026-12-10), because the budget code was written over the cause that had exhausted it.
 *   - The same field later read `automatic_recovery_exhausted: unclassified_failure` on a freshly initialised state
 *     database. The cause was `Table 'cdc_state.snapshot' doesn't exist`, and it was lost twice over: once because
 *     the recovery cause stored a code (`unclassified_failure`) rather than a message, and once because only the
 *     *last* error was kept - by then every attempt reported `Circuit Breaker is open; calls are failing fast`, the
 *     cascade, not the cause.
 *
 * Two rules follow:
 *   1. A message always beats a code. `unclassified_failure` says nothing; the exception that produced it says
 *      everything.
 *   2. The first error is kept alongside the last one, because a retry ladder converts a real cause into a cascade of
 *      symptoms and the informative one is the earliest.
 */
private[cdc] object HaltDiagnosis {

  /** Keeps the persisted detail readable in a UI cell without truncating the part that names the cause. */
  private val MaxLength = 900

  /**
   * @param reason        the code the run stopped on, e.g. `automatic_recovery_exhausted`
   * @param recoveryCause the reason the recovery budget ran out on (a code, from `RECOVERY_EXHAUSTED`)
   * @param firstError    the first `e.toString` observed in this run
   * @param lastError     the most recent `e.toString` observed in this run
   */
  def detail(
      reason: String,
      recoveryCause: Option[String],
      firstError: Option[String],
      lastError: Option[String]
    ): String = {
    val informativeCause = recoveryCause.map(_.trim).filter(c => c.nonEmpty && c != ExecutionFailure.Unclassified)
    val first            = firstError.map(_.trim).filter(_.nonEmpty)
    val last             = lastError.map(_.trim).filter(_.nonEmpty)

    val parts =
      if (reason == ExecutionFailure.BudgetExhausted) {
        // Name the class of failure, then the earliest message, then the latest only when it differs.
        val head = informativeCause.toVector
        val body = first match {
          case Some(f) => Vector(f) ++ last.filter(_ != f).map(l => s"last: $l")
          case None    => last.toVector
        }
        head ++ body
      } else {
        // A terminal, already-classified stop: the message is the detail, the code is the caller's business.
        val head = last.orElse(first).toVector
        head ++ informativeCause.toVector.filter(c => c != reason && !head.contains(c))
      }

    if (parts.isEmpty) reason
    else {
      val joined = parts.mkString(" | ")
      if (joined.length <= MaxLength) joined else joined.take(MaxLength) + "..."
    }
  }

  /**
   * The code to persist. Rich classification is only applied when the run's own code carries no information, so a
   * budget exhaustion stays a budget exhaustion (`ExecutionFailure.classifyMessage` would otherwise promote it to
   * something specific and hide that the budget, not the condition, is what stopped the table).
   */
  def code(reason: String, detail: String): String =
    if (reason == ExecutionFailure.Unclassified) ExecutionFailure.classifyMessage(detail)
    else reason
}
