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
  val CommitUnknown          = "commit_outcome_unknown"
  val ProgressUnknown        = "progress_outcome_unknown"
  val Transient              = "transient_infrastructure"
  val ProtocolConflict       = "protocol_conflict"
  val SchemaIncompatible     = "schema_incompatible"
  val TargetConflict         = "target_owner_conflict"
  val QuotaExceeded          = "subscription_log_quota_exceeded"
  val CaptureNotReady        = "capture_not_ready"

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
  val AdmissionBusy          = "admission_busy"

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

  val Unclassified           = "unclassified_failure"
  val ReleaseUnknown         = "local_release_unconfirmed"
  val BudgetExhausted        = "automatic_recovery_exhausted"
  val Interrupted            = "execution_interrupted"
  val Retryable: Set[String] =
    Set(CommitUnknown, ProgressUnknown, Transient, CaptureNotReady, AdmissionBusy, Interrupted)

  private val transientMessageFragments: Vector[String] = Vector(
    "CAPTURE_STARTING",
    "CAPTURE_SUBSCRIPTION_NOT_READY",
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
    message != null && transientMessageFragments.exists(frag => message.contains(frag))

  def classifyMessage(message: String): String =
    if (message == null) Unclassified
    else if (message.contains("CAPTURE_STARTING") || message.contains("CAPTURE_SUBSCRIPTION_NOT_READY")) CaptureNotReady
    else if (isAdmissionBusyMessage(message)) AdmissionBusy
    else if (isTransientMessage(message)) Transient
    else if (message.contains("target already belongs to another initialization")) TargetConflict
    else if (message.contains("SUBSCRIPTION_LOG_QUOTA_EXCEEDED")) QuotaExceeded
    else if (message.contains("schema") ||
      message.contains("DDL") ||
      message.contains("bootstrap key") ||
      message.contains("bootstrap columns") ||
      // `bootstrap target columns differ from source` is a schema incompatibility too, and used to fall
      // through to `unclassified_failure` because it says "columns differ" rather than "bootstrap columns".
      // Both codes are non-retryable, so this changes only what the operator is told, not what happens.
      message.contains("target columns differ") ||
      message.contains("SCHEMA_EVOLUTION_REJECTED")) SchemaIncompatible
    else Unclassified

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
