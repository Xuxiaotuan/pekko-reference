package cn.xuyinyin.magic.cdc.model

import java.sql.SQLException

/** Safe control data, never a Throwable, SQL text, credential or row payload. */
final case class ExecutionFailure(
    code: String,
    stage: String,
    batchId: Option[String] = None,
    releaseConfirmed: Boolean = true,
    detail: Option[String] = None)
    extends CborSerializable

object ExecutionFailure {

  /**
   * Builds a failure from the taxonomy instead of a string literal.
   *
   * Prefer this at every throw site: a literal can name a code that no case owns, and nothing notices until an
   * operator sees a `failure_code` that no query, dashboard or retry rule knows about.
   */
  def of(
      failure: CdcFailure,
      stage: String,
      batchId: Option[String] = None,
      releaseConfirmed: Boolean = true,
      detail: Option[String] = None): ExecutionFailure =
    ExecutionFailure(failure.code, stage, batchId, releaseConfirmed, detail)

  // Every code below is derived from [[CdcFailure]] rather than restated. A restated string can drift from the
  // taxonomy without anything failing; a derived one cannot, and `CdcFailure.all` gives the test suite something to
  // compare the emitted codes against.
  val CommitUnknown          = CdcFailure.CommitUnknown.code
  val ProgressUnknown        = CdcFailure.ProgressUnknown.code
  val Transient              = CdcFailure.Transient.code
  val ProtocolConflict       = CdcFailure.ProtocolConflict.code
  val SchemaIncompatible     = CdcFailure.SchemaIncompatible.code
  val TargetConflict         = CdcFailure.TargetConflict.code
  val QuotaExceeded          = CdcFailure.QuotaExceeded.code
  val CaptureResyncRequired  = CdcFailure.CaptureResyncRequired.code
  val CaptureNotReady        = CdcFailure.CaptureNotReady.code

  /**
   * The worker's own per-pod bootstrap budget is full (`BootstrapAdmission.reserveRun`).
   *
   * This is a *capacity* condition, not a fault: the limiter is `snapshotSteps + tailSteps` and it clears as
   * soon as a running table finishes. `reserveRun` fails fast with the message "...leave request in durable
   * scheduler", and the request is indeed supposed to wait there — but because the message matched no known
   * fragment it classified as `unclassified_failure` and the table parked in `PAUSED`. Submitting six tables
   * to a limit of four therefore left two of them permanently dead, which is exactly what happened on the
   * cluster (`1/6` healthy in a six-table cold start).
   */
  val AdmissionBusy          = CdcFailure.AdmissionBusy.code

  /**
   * Every message a fixed-size permit pool can raise when it cannot admit work in time.
   *
   * These are *capacity* conditions: the pool clears as soon as one holder finishes, so the right answer is to
   * wait, not to park the table. They were spread across five separate `require(...)` calls in three files, and
   * only one of them was classified — the other four fell through to `unclassified_failure` (not retryable) and
   * parked healthy tables in `PAUSED`. Consolidating them here, and throwing [[AdmissionBusy]] from the pools
   * themselves (see `FencedJdbc` and `BootstrapAdmission`), means a sixth pool cannot be added without either
   * reusing one of these phrases or classifying by type.
   */
  val admissionPhrases: Vector[String] = Vector(
    "bootstrap active session budget exhausted",    // BootstrapAdmission.reserveRun (snapshotSteps + tailSteps)
    "bootstrap admission timed out",                 // BootstrapAdmission.use (read/write pools)
    "capture store connection admission timed out",  // MySQLCaptureStore's FencedJdbc(slots = 4)
    "bootstrap connection budget exhausted",         // BootstrapJdbc's FencedJdbc
    "JDBC connection budget exhausted"               // FencedJdbc's default
  )

  def isAdmissionBusyMessage(message: String): Boolean =
    message != null && admissionPhrases.exists(message.contains)

  val Unclassified           = CdcFailure.Unclassified.code
  val ReleaseUnknown         = CdcFailure.ReleaseUnknown.code
  val BudgetExhausted        = CdcFailure.BudgetExhausted.code
  val Interrupted            = CdcFailure.Interrupted.code
  val CheckpointRejected     = CdcFailure.CheckpointRejected.code

  /**
   * Derived from the taxonomy, not maintained by hand.
   *
   * The hand-maintained set is how `AdmissionBusy` shipped as "permanent" while five permit pools were throwing it: the
   * case existed, the set did not list it, and the omission was silent. A set computed from `retryable` cannot omit a
   * case that was added later.
   */
  val Retryable: Set[String] = CdcFailure.all.filter(_.retryable).map(_.code).toSet

  private val transientMessageFragments: Vector[String] = Vector(
    "CAPTURE_STARTING",
    "CAPTURE_SUBSCRIPTION_NOT_READY",
    // The scanner reports `SCHEMA_NOT_READY` while a source table's columns are not yet discoverable. It is a
    // *not yet* condition, not an incompatible schema, and it is retryable. Ten thousand registrations at once
    // produced two of these and they ended up in `PAUSED / unclassified_failure`.
    "SCHEMA_NOT_READY",
    "No operations allowed after",
    "Connection is closed",
    "Communications link failure",
    "Connection reset",
    "Connect timed out",
    "Read timed out",
    "SocketTimeoutException",
    "AskTimeoutException",
    "Ask timed out",
    "Future timed out",
    "TimeoutException",
    "Failed to persist event type",
    "TransientConnectionException",
    "Lock wait timeout exceeded",
    "Deadlock found when trying to get lock",
    "Table definition has changed",
    "please retry transaction",
    "bootstrap already running",
    "bootstrap registry admission timed out"
  )

  /**
   * Lower-cased view of [[transientMessageFragments]], computed once.
   *
   * Matching used to be **case-sensitive**, and that is a defect with a production fingerprint: at 10,000
   * tables six rows stopped with `code=automatic_recovery_exhausted: capture_not_ready` and two with
   * `SCHEMA_NOT_READY`, and *all eight* were reported as `unclassified_failure` (not retryable) because the
   * fragments that should have matched are written in upper case (`CAPTURE_SUBSCRIPTION_NOT_READY`) or in
   * lower case (`schema`). A condition that clears by itself was therefore escalated to a permanent stop - the
   * same disease as the recovery ceiling, one layer further out.
   */
  private val transientLower: Vector[String] = transientMessageFragments.map(_.toLowerCase(java.util.Locale.ROOT))

  def sanitizeDetail(error: Throwable): String = {
    val raw = Option(error)
      .map { e =>
        val root = Iterator
          .iterate(Option(e))(_.flatMap(x => Option(x.getCause)))
          .take(16)
          .takeWhile(_.nonEmpty)
          .flatten
          .toVector
          .lastOption
          .getOrElse(e)
        val cls = root.getClass.getSimpleName
        val msg = Option(root.getMessage).orElse(Option(e.getMessage)).getOrElse(cls)
        s"$cls: $msg"
      }
      .getOrElse("unknown")
    raw.replaceAll("(?i)(password=)[^&\\s;]*", "$1<redacted>").take(512)
  }

  def isTransientMessage(message: String): Boolean =
    message != null && {
      val lower = message.toLowerCase(java.util.Locale.ROOT)
      transientLower.exists(lower.contains)
    }

  /**
   * Classifies a failure message. **Case-insensitive on purpose.**
   *
   * The previous version compared raw strings, so `capture_not_ready` (lower case, as produced by the recovery
   * escalation) matched none of the upper-case fragments, and `SCHEMA_NOT_READY` matched none of the lower-case
   * ones. Both are conditions that clear by themselves, and both were parked as `unclassified_failure`.
   */
  def classify(message: String): CdcFailure =
    if (message == null) CdcFailure.Unclassified
    else {
      val lower = message.toLowerCase(java.util.Locale.ROOT)
      // The budget code is checked **first**, before the fragments of the reason that exhausted it.
      //
      // A halted bootstrap's message is `... code=automatic_recovery_exhausted: capture_not_ready`, i.e. it
      // contains both. Matching `capture_not_ready` first made the failure *retryable*, so `TableActor`
      // re-ran the bootstrap one second later; that fresh run had no memory of the cause, overwrote the
      // stored detail with the bare budget code, and the run after that no longer contained
      // `capture_not_ready` at all and was persisted as `unclassified_failure`. The retry destroyed the
      // only copy of the reason. Observed on `bench_k4_102433_r2` (2026-12-10 10:26:32 - 10:26:33).
      //
      // Retrying cannot help here: the runner has already decided the budget is spent and parked the table.
      // The reason is still preserved in `failureDetail` (`capture_not_ready`), so nothing is lost by
      // classifying on the decision rather than on the condition that led to it.
      if (lower.contains(BudgetExhausted)) CdcFailure.BudgetExhausted
      else if (lower.contains(CaptureResyncRequired)) CdcFailure.CaptureResyncRequired
      else if (lower.contains("capture_starting") || lower.contains("capture_subscription_not_ready") ||
        lower.contains("capture_not_ready")) CdcFailure.CaptureNotReady
      else if (isAdmissionBusyMessage(message)) CdcFailure.AdmissionBusy
      else if (isTransientMessage(message)) CdcFailure.Transient
      else if (lower.contains("target already belongs to another initialization")) CdcFailure.TargetConflict
      else if (lower.contains("subscription_log_quota_exceeded")) CdcFailure.QuotaExceeded
      // Schema *incompatibility* is checked after the transient conditions above, because `SCHEMA_NOT_READY`
      // contains the word "schema" too and must not be mistaken for a terminal incompatibility.
      else if (lower.contains("schema") ||
        lower.contains("ddl") ||
        lower.contains("bootstrap key") ||
        lower.contains("bootstrap columns") ||
        lower.contains("target columns differ") ||
        // A value that cannot be placed in the target column without changing it is a type mismatch, not an
        // unknown fault. The multi-bit `BIT(n)` tail rejection ("CDC value cannot be converted losslessly for
        // target column b8") was stored as `unclassified_failure`, which hid the cause from every operator query.
        lower.contains("cannot be converted losslessly") ||
        lower.contains("unsupported target column type") ||
        lower.contains("schema_evolution_rejected")) CdcFailure.SchemaIncompatible
      else CdcFailure.Unclassified
    }

  /** The string form of [[classify]]. Kept because operator queries and the persistence column are strings. */
  def classifyMessage(message: String): String = classify(message).code

  def from(error: Throwable, stage: String): ExecutionFailure = {
    val chain = Iterator
      .iterate(Option(error))(_.flatMap(e => Option(e.getCause)))
      .take(32)
      .takeWhile(_.nonEmpty)
      .flatten
      .toVector
    val summary = sanitizeDetail(error)
    chain
      .collectFirst { case e: CdcExecutionException =>
        if (e.failure.detail.nonEmpty) e.failure else e.failure.copy(detail = Some(summary))
      }
      .getOrElse {
        val sqlTransient = chain.collect { case s: SQLException => s }.exists { s =>
          Option(s.getSQLState).exists(v => v.startsWith("08") || v.startsWith("40")) ||
          Set(1040, 1158, 1159, 1160, 1161, 1205, 1213, 1412).contains(s.getErrorCode)
        }
        val msgCombined = chain.flatMap(e => Option(e.getMessage)).mkString(" | ")
        val code =
          if (sqlTransient) Transient
          else classifyMessage(msgCombined + " | " + summary)
        ExecutionFailure(code, stage, detail = Some(summary))
      }
  }
}

final class CdcExecutionException(val failure: ExecutionFailure, cause: Throwable)
    extends IllegalStateException(Option(cause).flatMap(e => Option(e.getMessage)).getOrElse(failure.code), cause)
