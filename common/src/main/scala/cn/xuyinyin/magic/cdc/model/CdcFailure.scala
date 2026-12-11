package cn.xuyinyin.magic.cdc.model

/**
 * The failure taxonomy, as a type.
 *
 * Why this exists: classification used to be string matching over `getMessage`, and the same disease recurred five
 * times. Three were **case** bugs (`capture_not_ready` written lower-case, `CAPTURE_SUBSCRIPTION_NOT_READY` and
 * `SCHEMA_NOT_READY` written upper-case, matched against a case-sensitive fragment list), and two were simply "nobody
 * remembered to add the fragment". Every one of them ended in `unclassified_failure`, which was also not retryable,
 * so the default consequence of "I did not recognise this" was "park the table permanently and lose the diagnosis".
 *
 * A message-based matcher must be told about every new failure point by hand, and forgetting costs nothing at compile
 * time. A type cannot be forgotten: adding a member to this sealed trait forces the `code` and `retryable` decisions,
 * and `CdcFailure.all` gives a test something to compare the emitted codes against.
 *
 * `retryable` is the whole point of the classification - it decides whether a table waits or stops - so it lives next
 * to the case rather than in a separate set that can drift.
 */
sealed trait CdcFailure extends Product with Serializable {

  /** Stable operator-facing code; this is what lands in `pekko_cdc_tasks_v1.failure_code`. */
  def code: String

  /** Whether the actor state machine should schedule another attempt instead of parking the table. */
  def retryable: Boolean
}

object CdcFailure {

  /** The commit outcome is unknown (`08S01` mid-commit). Retrying is safe because the target ledger is idempotent. */
  case object CommitUnknown extends CdcFailure {
    val code      = "commit_outcome_unknown"
    val retryable = true
  }

  case object ProgressUnknown extends CdcFailure {
    val code      = "progress_outcome_unknown"
    val retryable = true
  }

  /** Network, lock timeout, deadlock, connection reset: conditions that clear by themselves. */
  case object Transient extends CdcFailure {
    val code      = "transient_infrastructure"
    val retryable = true
  }

  /** The same group id arrived with different evidence: the source lineage or routing is wrong. Never retry. */
  case object ProtocolConflict extends CdcFailure {
    val code      = "protocol_conflict"
    val retryable = false
  }

  /** A source value cannot be placed in the target column without changing it. Retrying cannot fix a type. */
  case object SchemaIncompatible extends CdcFailure {
    val code      = "schema_incompatible"
    val retryable = false
  }

  /** The target table belongs to another initialization. Retrying would fight the other owner. */
  case object TargetConflict extends CdcFailure {
    val code      = "target_owner_conflict"
    val retryable = false
  }

  case object QuotaExceeded extends CdcFailure {
    val code      = "subscription_log_quota_exceeded"
    val retryable = false
  }

  /** The subscription's log floor is gone; the caller has to resync from a new generation. */
  case object CaptureResyncRequired extends CdcFailure {
    val code      = "capture_subscription_resync_required"
    val retryable = false
  }

  /** The capture has not finished creating or activating the subscription yet. A "not yet", not a fault. */
  case object CaptureNotReady extends CdcFailure {
    val code      = "capture_not_ready"
    val retryable = true
  }

  /**
   * A fixed-size permit pool could not admit the work in time.
   *
   * A capacity condition, not a fault: the pool clears as soon as one holder finishes. Thrown as a type by
   * `FencedJdbc` and `BootstrapAdmission`, so a sixth pool cannot be added without either reusing this case or
   * classifying by type.
   */
  case object AdmissionBusy extends CdcFailure {
    val code      = "admission_busy"
    val retryable = true
  }

  case object ReleaseUnknown extends CdcFailure {
    val code      = "local_release_unconfirmed"
    val retryable = true
  }

  case object BudgetExhausted extends CdcFailure {
    val code      = "automatic_recovery_exhausted"
    val retryable = false
  }

  case object Interrupted extends CdcFailure {
    val code      = "execution_interrupted"
    val retryable = true
  }

  /**
   * The bootstrap journal rejected the write eight times because another writer kept advancing the revision.
   *
   * This code already existed and was already operator-visible (it appears in `CHANGELOG.md` and in the paper's
   * cold-start section) but it was **constructed from a string literal**, so it belonged to no taxonomy and to no
   * retry rule - which is why the paper describes it as "a transient condition escalated into a permanent stop".
   * A revision race clears on its own, so the outer retry budget is the right bound, the same one every other
   * transient condition uses.
   */
  case object CheckpointRejected extends CdcFailure {
    val code      = "checkpoint_rejected"
    val retryable = true
  }

  /**
   * Nothing matched. **Retryable, deliberately.**
   *
   * The previous default was "not retryable", which made an unrecognised failure a permanent stop *and* discarded the
   * reason. That is the worst possible pair of outcomes for a classifier's fallback. Retrying is bounded by the
   * actor's own `maxTransientRetries`, after which the table parks as `automatic_recovery_exhausted` with the cause
   * preserved - so the cost of a wrong guess is a handful of attempts, not an unbounded loop, and the diagnosis
   * survives either way.
   */
  case object Unclassified extends CdcFailure {
    val code      = "unclassified_failure"
    val retryable = true
  }

  val all: Vector[CdcFailure] = Vector(
    CommitUnknown,
    ProgressUnknown,
    Transient,
    ProtocolConflict,
    SchemaIncompatible,
    TargetConflict,
    QuotaExceeded,
    CaptureResyncRequired,
    CaptureNotReady,
    AdmissionBusy,
    ReleaseUnknown,
    BudgetExhausted,
    Interrupted,
    CheckpointRejected,
    Unclassified
  )

  private val byCode: Map[String, CdcFailure] = all.map(failure => failure.code -> failure).toMap

  /** Recognises a persisted code. A value that is not in the taxonomy is a defect, not data. */
  def fromCode(code: String): Option[CdcFailure] = Option(code).flatMap(byCode.get)
}
