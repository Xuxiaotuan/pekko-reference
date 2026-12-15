package cn.xuyinyin.magic.cdc.journal

import cn.xuyinyin.magic.cdc.model.{CborSerializable, CdcExecutionException, ExecutionFailure}

import scala.util.control.NonFatal

import org.apache.pekko.actor.typed.{ActorRef, Behavior, Scheduler}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.persistence.typed.scaladsl.{Effect, EventSourcedBehavior, RetentionCriteria}
import org.apache.pekko.persistence.typed.state.scaladsl.{DurableStateBehavior, Effect => DsEffect}
import org.apache.pekko.actor.typed.scaladsl.AskPattern._
import org.apache.pekko.util.Timeout
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._

/**
 * Per-table Pekko Persistence EventSourcedBehavior (the `J` evidence layer in `T / J / D`).
 *
 * Responsibilities & protocol invariants:
 *   - Persists durable table-level progress (`BootstrapProgress`) across snapshot, replay, and streaming phases.
 *   - Enforces optimistic concurrency via `expected` revision so stale or split-brain writers cannot rewind `deltaAfter`.
 *   - `BootstrapJournal` never mutates target data (`T`) or capture log (`L`) directly; recovery combines `T + J + D`.
 */
object BootstrapJournal {
  sealed trait Command

  final case class Read(reply: ActorRef[BootstrapProgress]) extends Command

  final case class Write(expected: Long, value: BootstrapProgress, reply: ActorRef[Result]) extends Command

  private[cdc] final case class ResumeExhausted(
      expected: Long, execution: String, definition: String, reply: ActorRef[Result]) extends Command

  private[cdc] val resumableFailures: Set[String] =
    Set(ExecutionFailure.CaptureNotReady, ExecutionFailure.Transient, ExecutionFailure.Interrupted)

  // Reconstruct old pauses only from adjacent events. Never mutate replayed state: persisted
  // progress receipts must still compare equal to the original serialized Advanced event.
  private[cdc] def legacyPhase(before: BootstrapProgress, after: BootstrapProgress): Option[String] =
    Option.when(before.exhaustedPhase.isEmpty && before.failure.exists(resumableFailures) &&
      after == before.copy(revision = before.revision + 1, phase = "PAUSED",
        failure = Some(ExecutionFailure.BudgetExhausted)))(before.phase)

  private[cdc] def resumePhase(s: BootstrapProgress): Option[String] = {
    val pristine = s == BootstrapProgress(revision = s.revision, phase = "PAUSED", definition = s.definition,
      executionId = s.executionId, recoveryAttempts = s.recoveryAttempts, failure = s.failure,
      exhaustedPhase = s.exhaustedPhase)
    if (s.phase != "PAUSED" || !s.failure.contains(ExecutionFailure.BudgetExhausted) || s.cancelRequested ||
        s.recoveryAttempts < 3 || s.recoveryAttempts > BootstrapPhases.MaxRecoveryAttempts ||
        s.executionId.isEmpty || s.definition.isEmpty || s.recoveryPermit.nonEmpty ||
        s.recoveryReceiptDigest.nonEmpty || s.gcCheckpoint.nonEmpty) None
    else s.exhaustedPhase match {
      case Some("QUEUED") if pristine => Some("QUEUED")
      case Some(p @ ("REPLAYING" | "ACTIVATING")) if s.planned && s.fence.nonEmpty && s.window.isEmpty &&
          s.manifest.isEmpty && s.appliedPage == 0 && s.nextLower == s.upper => Some(p)
      case Some("SCANNING") if s.planned && s.nextLower == s.upper && s.window.isEmpty &&
          s.manifest.isEmpty && s.appliedPage == 0 && s.fence.isEmpty && s.deltaAfter == 0 &&
          s.batchSequence == 0 => Some("SCANNING")
      case _ => None
    }
  }

  final case class Cancel(reply: ActorRef[BootstrapProgress]) extends Command

  private[cdc] case object Stop extends Command

  final private[cdc] case class SealGcCheckpoint(expected: Long, proof: String, reply: ActorRef[Result]) extends Command

  final private[cdc] case class ResumePendingB(
      expected: Long,
      executionId: String,
      definition: String,
      permit: String,
      reply: ActorRef[String])
      extends Command

  final private[cdc] case class ResumePendingBWithReceipt(
      expected: Long,
      executionId: String,
      definition: String,
      permit: String,
      digest: String,
      reply: ActorRef[String])
      extends Command

  final private[cdc] case class CompleteRecoveryReceipt(
      expected: Long,
      permit: String,
      digest: String,
      reply: ActorRef[String])
      extends Command

  final private[cdc] case class ReadPersistedRecoveryReceipt(reply: ActorRef[Option[PersistedRecoveryReceipt]])
      extends Command

  final private[cdc] case class ReadPersistedProgress(reply: ActorRef[Option[PersistedProgress]]) extends Command

  final private case class ResumeChecked(
      expected: Long,
      executionId: String,
      definition: String,
      permit: String,
      accepted: Option[Boolean],
      reply: ActorRef[String])
      extends Command

  final private case class ResumeReceiptChecked(
      expected: Long,
      executionId: String,
      definition: String,
      permit: String,
      digest: String,
      accepted: Option[Boolean],
      reply: ActorRef[String])
      extends Command

  final private case class CompletionChecked(
      expected: Long,
      permit: String,
      digest: String,
      accepted: Option[Boolean],
      reply: ActorRef[String])
      extends Command

  final class PersistedRecoveryReceipt private[BootstrapJournal] (
      val persistenceId: String,
      val sequenceNr: Long,
      val revision: Long,
      val executionId: String,
      val permitId: String,
      val receiptDigest: String,
      val phase: String)

  final class PersistedProgress private[BootstrapJournal] (
      val persistenceId: String,
      val sequenceNr: Long,
      val state: BootstrapProgress)
  // Receipt identity is a process-local capability, not a serialized state or a JVM constructor guarantee.
  private val issuedProgress = new java.util.WeakHashMap[PersistedProgress, java.lang.Boolean]()
  private val issuedRecovery = new java.util.WeakHashMap[PersistedRecoveryReceipt, java.lang.Boolean]()

  private def issueProgress(persistenceId: String, sequenceNr: Long, state: BootstrapProgress): PersistedProgress = {
    val receipt = new PersistedProgress(persistenceId, sequenceNr, state)
    issuedProgress.synchronized { issuedProgress.put(receipt, java.lang.Boolean.TRUE) }
    receipt
  }

  private def issueRecovery(
      persistenceId: String,
      sequenceNr: Long,
      revision: Long,
      executionId: String,
      permitId: String,
      digest: String,
      phase: String): PersistedRecoveryReceipt = {
    val receipt =
      new PersistedRecoveryReceipt(persistenceId, sequenceNr, revision, executionId, permitId, digest, phase)
    issuedRecovery.synchronized { issuedRecovery.put(receipt, java.lang.Boolean.TRUE) }
    receipt
  }

  private[magic] def isActorIssuedProgress(receipt: PersistedProgress): Boolean =
    receipt != null && issuedProgress.synchronized { issuedProgress.containsKey(receipt) }

  private[magic] def isActorIssuedRecovery(receipt: PersistedRecoveryReceipt): Boolean =
    receipt != null && issuedRecovery.synchronized { issuedRecovery.containsKey(receipt) }

  final case class Result(accepted: Boolean, state: BootstrapProgress)

  final case class Advanced(state: BootstrapProgress) extends CborSerializable

  def apply(
      id: String,
      validatePendingB: (String, BootstrapProgress) => Future[Boolean] = (_, _) => Future.successful(false),
      validateReceipt: (String, String, BootstrapProgress) => Future[Boolean] = (_, _, _) => Future.successful(false),
      validateConsumed: (String, String, BootstrapProgress) => Future[Boolean] = (_, _, _) => Future.successful(false))
      : Behavior[Command] =
    Behaviors.setup { ctx =>
      def eligible(s: BootstrapProgress, expected: Long, execution: String, definition: String): Boolean =
        s.revision == expected && ((s.phase == "PAUSED" && s.failure.contains("local_release_unconfirmed")) ||
          (s.phase == "QUEUED" && s.failure.isEmpty)) &&
          execution.nonEmpty && s.executionId == execution && definition.nonEmpty && s.definition == definition && !s.cancelRequested &&
          !s.planned && s.upper.isEmpty && s.nextLower.isEmpty && s.index == 0 && s.attempt == 0 && s.window.isEmpty &&
          s.manifest.isEmpty && s.appliedPage == 0 && s.fence.isEmpty && s.deltaAfter == 0 && s.batchSequence == 0 && s.completionRoot.isEmpty
      var previousPhase = Option.empty[String]
      EventSourcedBehavior[Command, Advanced, BootstrapProgress](
        PersistenceId.ofUniqueId("bootstrap-v1-" + id),
        BootstrapProgress(),
        (s, c) =>
          c match {
            case Read(r) => Effect.reply(r)(s)
            case ReadPersistedProgress(r) =>
              val sequence = EventSourcedBehavior.lastSequenceNumber(ctx)
              Effect.reply(r)(if (sequence > 0) Some(issueProgress("bootstrap-v1-" + id, sequence, s)) else None)
            case ReadPersistedRecoveryReceipt(r) =>
              val evidence = for {
                p <- s.recoveryPermit
                d <- s.recoveryReceiptDigest if s.executionId.nonEmpty && !s.cancelRequested &&
                  s.phase == "RECOVERY_PENDING"
              } yield issueRecovery(
                "bootstrap-v1-" + id,
                EventSourcedBehavior.lastSequenceNumber(ctx),
                s.revision,
                s.executionId,
                p,
                d,
                s.phase)
              Effect.reply(r)(evidence)
            case ResumeExhausted(expected, execution, definition, r) =>
              resumePhase(s.copy(exhaustedPhase = s.exhaustedPhase.orElse(previousPhase))) match {
                case Some(phase) if s.revision == expected && s.executionId == execution && s.definition == definition =>
                  Effect.persist(Advanced(s.copy(revision = expected + 1, phase = phase, recoveryAttempts = 0,
                    failure = None, exhaustedPhase = None))).thenReply(r)(x => Result(true, x))
                case _ => Effect.reply(r)(Result(false, s))
              }
            case Write(expected, n, r) =>
              val valid =
                s.phase != "RECOVERY_PENDING" && s.phase != "PAUSED" &&
                  (n.exhaustedPhase.isEmpty || (n.exhaustedPhase.contains(s.phase) && s.failure.exists(resumableFailures) &&
                    n == s.copy(revision = expected + 1, phase = "PAUSED", exhaustedPhase = Some(s.phase),
                      failure = Some(ExecutionFailure.BudgetExhausted)))) && expected == s.revision && n.revision == expected + 1 && BootstrapPhases
                  .allowed(s.phase, n.phase) &&
                  (!s.cancelRequested || n.cancelRequested) && (s.definition.isEmpty || n.definition == s.definition) &&
                  (s.executionId.isEmpty || n.executionId == s.executionId) && n.recoveryPermit == s.recoveryPermit && n.recoveryReceiptDigest == s.recoveryReceiptDigest &&
                  n.recoveryAttempts >= s.recoveryAttempts && n.recoveryAttempts <= BootstrapPhases.MaxRecoveryAttempts && n.gcCheckpoint == s.gcCheckpoint
              if (valid) Effect.persist(Advanced(n)).thenReply(r)(x => Result(true, x))
              else {
                // Observation only: name the predicate that refused, so a cold-start run says which of
                // "revision race" / "phase or identity mismatch" is actually happening instead of only
                // reporting nine rejections and a generic `checkpoint_rejected`.
                val reason = BootstrapJournalWriteRejections.classify(s, expected, n)
                BootstrapJournalWriteRejections
                  .record(
                    reason,
                    id,
                    s"expectedRevision=$expected actualRevision=${s.revision} " +
                      s"currentPhase=${s.phase} proposedPhase=${n.phase}")
                  .foreach(ctx.log.warn)
                Effect.reply(r)(Result(false, s))
              }
            case SealGcCheckpoint(expected, proof, r) =>
              val valid = scala.util.Try(BootstrapGcCheckpoint.validate(proof, id, s)).isSuccess
              if (s.phase == "STREAMING" && !s.cancelRequested && expected == s.revision && valid)
                Effect
                  .persist(Advanced(s.copy(revision = s.revision + 1, gcCheckpoint = Some(proof))))
                  .thenReply(r)(x => Result(true, x))
              else Effect.reply(r)(Result(false, s))
            case Cancel(r) =>
              if (s.cancelRequested || s.phase == "CANCELED" || s.phase == "PAUSED" || s.phase == "RECOVERY_PENDING")
                Effect.reply(r)(s)
              else
                Effect
                  .persist(Advanced(s.copy(revision = s.revision + 1, phase = "CANCELING", cancelRequested = true)))
                  .thenReply(r)(identity)
            case Stop =>
              Effect.stop()
            case ResumePendingB(expected, execution, definition, permit, r) =>
              if (!eligible(s, expected, execution, definition) || s.recoveryReceiptDigest.nonEmpty || !permit.matches(
                  "[A-Za-z0-9_-]{1,128}"))
                Effect.reply(r)("REJECTED")
              else {
                val checked =
                  try validatePendingB(permit, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result =>
                  ResumeChecked(expected, execution, definition, permit, result.toOption, r))
                Effect.none
              }
            case ResumeChecked(expected, execution, definition, permit, accepted, r) =>
              if (accepted.isEmpty) Effect.reply(r)("UNKNOWN")
              else if (!accepted.contains(true) || !eligible(s, expected, execution, definition))
                Effect.reply(r)("REJECTED")
              else
                Effect
                  .persist(Advanced(
                    s.copy(revision = s.revision + 1, phase = "QUEUED", failure = None, recoveryPermit = Some(permit))))
                  .thenReply(r)(_ => "ACCEPTED")
            case ResumePendingBWithReceipt(expected, execution, definition, permit, digest, r) =>
              if (!eligible(s, expected, execution, definition) || !permit.matches("[A-Za-z0-9_-]{1,128}") || !digest
                  .matches("[a-f0-9]{64}") ||
                s.recoveryReceiptDigest.exists(_ != digest) || s.recoveryPermit.exists(_ != permit))
                Effect.reply(r)("REJECTED")
              else {
                val checked =
                  try validateReceipt(permit, digest, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result =>
                  ResumeReceiptChecked(expected, execution, definition, permit, digest, result.toOption, r))
                Effect.none
              }
            case ResumeReceiptChecked(expected, execution, definition, permit, digest, accepted, r) =>
              if (accepted.isEmpty) Effect.reply(r)("UNKNOWN")
              else if (!accepted.contains(true) || !eligible(s, expected, execution, definition) ||
                s.recoveryReceiptDigest.exists(_ != digest) || s.recoveryPermit.exists(_ != permit))
                Effect.reply(r)("REJECTED")
              else
                Effect
                  .persist(
                    Advanced(
                      s.copy(
                        revision = s.revision + 1,
                        phase = "RECOVERY_PENDING",
                        failure = None,
                        recoveryPermit = Some(permit),
                        recoveryReceiptDigest = Some(digest))))
                  .thenReply(r)(_ => "ACCEPTED")
            case CompleteRecoveryReceipt(expected, permit, digest, r) =>
              if (s.phase != "RECOVERY_PENDING" || s.revision != expected || !s.recoveryPermit.contains(permit) ||
                !s.recoveryReceiptDigest.contains(digest) || s.cancelRequested) Effect.reply(r)("REJECTED")
              else {
                val checked =
                  try validateConsumed(permit, digest, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result => CompletionChecked(expected, permit, digest, result.toOption, r))
                Effect.none
              }
            case CompletionChecked(expected, permit, digest, accepted, r) =>
              if (accepted.isEmpty) Effect.reply(r)("UNKNOWN")
              else if (!accepted.contains(
                  true) || s.phase != "RECOVERY_PENDING" || s.revision != expected || s.cancelRequested ||
                !s.recoveryPermit.contains(permit) || !s.recoveryReceiptDigest.contains(digest))
                Effect.reply(r)("REJECTED")
              else
                Effect
                  .persist(Advanced(s.copy(revision = s.revision + 1, phase = "QUEUED")))
                  .thenReply(r)(_ => "ACCEPTED")
          },
        (before, e) => {
          previousPhase = legacyPhase(before, e.state)
          e.state
        })
        .withRetention(RetentionCriteria.snapshotEvery(numberOfEvents = 100, keepNSnapshots = 2).withDeleteEventsOnSnapshot)
    }

  /**
   * Pekko 1.1 `DurableStateBehavior` drop-in backend for `BootstrapJournal` (RFC-001 Track A, P1-4).
   *
   * Activated via `-Dpekko.cdc.journal.backend=durable-state`. Preserves the exact `BootstrapJournal.Command`
   * protocol and transition guards while persisting one single versioned row per table in `durable_state`
   * (`O(1)` cold-wake PK lookup, zero `event_journal` append bloat, native single-row `revision` CAS).
   */
  def durableState(
      id: String,
      validatePendingB: (String, BootstrapProgress) => Future[Boolean] = (_, _) => Future.successful(false),
      validateReceipt: (String, String, BootstrapProgress) => Future[Boolean] = (_, _, _) => Future.successful(false),
      validateConsumed: (String, String, BootstrapProgress) => Future[Boolean] = (_, _, _) => Future.successful(false))
      : Behavior[Command] =
    Behaviors.setup { ctx =>
      def eligible(s: BootstrapProgress, expected: Long, execution: String, definition: String): Boolean =
        s.revision == expected && ((s.phase == "PAUSED" && s.failure.contains("local_release_unconfirmed")) ||
          (s.phase == "QUEUED" && s.failure.isEmpty)) &&
          execution.nonEmpty && s.executionId == execution && definition.nonEmpty && s.definition == definition && !s.cancelRequested &&
          !s.planned && s.upper.isEmpty && s.nextLower.isEmpty && s.index == 0 && s.attempt == 0 && s.window.isEmpty &&
          s.manifest.isEmpty && s.appliedPage == 0 && s.fence.isEmpty && s.deltaAfter == 0 && s.batchSequence == 0 && s.completionRoot.isEmpty

      val rawPid = "bootstrap-ds-v2-" + id
      DurableStateBehavior[Command, BootstrapProgress](
        persistenceId = PersistenceId.ofUniqueId(rawPid),
        emptyState = BootstrapProgress(),
        commandHandler = { (s, c) =>
          c match {
            case Read(r) => DsEffect.reply(r)(s)
            case ReadPersistedProgress(r) =>
              DsEffect.reply(r)(if (s.revision > 0L) Some(issueProgress(rawPid, s.revision, s)) else None)
            case ReadPersistedRecoveryReceipt(r) =>
              val evidence = for {
                p <- s.recoveryPermit
                d <- s.recoveryReceiptDigest if s.executionId.nonEmpty && !s.cancelRequested &&
                  s.phase == "RECOVERY_PENDING"
              } yield issueRecovery(rawPid, s.revision, s.revision, s.executionId, p, d, s.phase)
              DsEffect.reply(r)(evidence)
            case ResumeExhausted(expected, execution, definition, r) =>
              resumePhase(s) match {
                case Some(phase) if s.revision == expected && s.executionId == execution && s.definition == definition =>
                  DsEffect
                    .persist(s.copy(
                      revision = expected + 1,
                      phase = phase,
                      recoveryAttempts = 0,
                      failure = None,
                      exhaustedPhase = None))
                    .thenReply(r)(x => Result(true, x))
                case _ => DsEffect.reply(r)(Result(false, s))
              }
            case Write(expected, n, r) =>
              val valid =
                s.phase != "RECOVERY_PENDING" && s.phase != "PAUSED" &&
                  (n.exhaustedPhase.isEmpty || (n.exhaustedPhase.contains(s.phase) && s.failure.exists(resumableFailures) &&
                    n == s.copy(
                      revision = expected + 1,
                      phase = "PAUSED",
                      exhaustedPhase = Some(s.phase),
                      failure = Some(ExecutionFailure.BudgetExhausted)))) &&
                  expected == s.revision && n.revision == expected + 1 && BootstrapPhases.allowed(s.phase, n.phase) &&
                  (!s.cancelRequested || n.cancelRequested) && (s.definition.isEmpty || n.definition == s.definition) &&
                  (s.executionId.isEmpty || n.executionId == s.executionId) && n.recoveryPermit == s.recoveryPermit &&
                  n.recoveryReceiptDigest == s.recoveryReceiptDigest &&
                  n.recoveryAttempts >= s.recoveryAttempts && n.recoveryAttempts <= BootstrapPhases.MaxRecoveryAttempts &&
                  n.gcCheckpoint == s.gcCheckpoint
              if (valid) DsEffect.persist(n).thenReply(r)(x => Result(true, x))
              else {
                val reason = BootstrapJournalWriteRejections.classify(s, expected, n)
                BootstrapJournalWriteRejections
                  .record(
                    reason,
                    id,
                    s"expectedRevision=$expected actualRevision=${s.revision} currentPhase=${s.phase} proposedPhase=${n.phase}")
                  .foreach(ctx.log.warn)
                DsEffect.reply(r)(Result(false, s))
              }
            case SealGcCheckpoint(expected, proof, r) =>
              val valid = scala.util.Try(BootstrapGcCheckpoint.validate(proof, id, s)).isSuccess
              if (s.phase == "STREAMING" && !s.cancelRequested && expected == s.revision && valid)
                DsEffect
                  .persist(s.copy(revision = s.revision + 1, gcCheckpoint = Some(proof)))
                  .thenReply(r)(x => Result(true, x))
              else DsEffect.reply(r)(Result(false, s))
            case Cancel(r) =>
              if (s.cancelRequested || s.phase == "CANCELED" || s.phase == "PAUSED" || s.phase == "RECOVERY_PENDING")
                DsEffect.reply(r)(s)
              else
                DsEffect
                  .persist(s.copy(revision = s.revision + 1, phase = "CANCELING", cancelRequested = true))
                  .thenReply(r)(identity)
            case Stop =>
              DsEffect.stop()
            case ResumePendingB(expected, execution, definition, permit, r) =>
              if (!eligible(s, expected, execution, definition) || s.recoveryReceiptDigest.nonEmpty || !permit.matches(
                  "[A-Za-z0-9_-]{1,128}"))
                DsEffect.reply(r)("REJECTED")
              else {
                val checked =
                  try validatePendingB(permit, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result =>
                  ResumeChecked(expected, execution, definition, permit, result.toOption, r))
                DsEffect.none
              }
            case ResumeChecked(expected, execution, definition, permit, accepted, r) =>
              if (accepted.isEmpty) DsEffect.reply(r)("UNKNOWN")
              else if (!accepted.contains(true) || !eligible(s, expected, execution, definition))
                DsEffect.reply(r)("REJECTED")
              else
                DsEffect
                  .persist(
                    s.copy(revision = s.revision + 1, phase = "QUEUED", failure = None, recoveryPermit = Some(permit)))
                  .thenReply(r)(_ => "ACCEPTED")
            case ResumePendingBWithReceipt(expected, execution, definition, permit, digest, r) =>
              if (!eligible(s, expected, execution, definition) || !permit.matches("[A-Za-z0-9_-]{1,128}") ||
                !digest.matches("[a-f0-9]{64}") ||
                s.recoveryReceiptDigest.exists(_ != digest) || s.recoveryPermit.exists(_ != permit))
                DsEffect.reply(r)("REJECTED")
              else {
                val checked =
                  try validateReceipt(permit, digest, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result =>
                  ResumeReceiptChecked(expected, execution, definition, permit, digest, result.toOption, r))
                DsEffect.none
              }
            case ResumeReceiptChecked(expected, execution, definition, permit, digest, accepted, r) =>
              if (accepted.isEmpty) DsEffect.reply(r)("UNKNOWN")
              else if (!accepted.contains(true) || !eligible(s, expected, execution, definition) ||
                s.recoveryReceiptDigest.exists(_ != digest) || s.recoveryPermit.exists(_ != permit))
                DsEffect.reply(r)("REJECTED")
              else
                DsEffect
                  .persist(
                    s.copy(
                      revision = s.revision + 1,
                      phase = "RECOVERY_PENDING",
                      failure = None,
                      recoveryPermit = Some(permit),
                      recoveryReceiptDigest = Some(digest)))
                  .thenReply(r)(_ => "ACCEPTED")
            case CompleteRecoveryReceipt(expected, permit, digest, r) =>
              if (s.phase != "RECOVERY_PENDING" || s.revision != expected || !s.recoveryPermit.contains(permit) ||
                !s.recoveryReceiptDigest.contains(digest) || s.cancelRequested) DsEffect.reply(r)("REJECTED")
              else {
                val checked =
                  try validateConsumed(permit, digest, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result => CompletionChecked(expected, permit, digest, result.toOption, r))
                DsEffect.none
              }
            case CompletionChecked(expected, permit, digest, accepted, r) =>
              if (accepted.isEmpty) DsEffect.reply(r)("UNKNOWN")
              else if (!accepted.contains(
                  true) || s.phase != "RECOVERY_PENDING" || s.revision != expected || s.cancelRequested ||
                !s.recoveryPermit.contains(permit) || !s.recoveryReceiptDigest.contains(digest))
                DsEffect.reply(r)("REJECTED")
              else
                DsEffect
                  .persist(s.copy(revision = s.revision + 1, phase = "QUEUED"))
                  .thenReply(r)(_ => "ACCEPTED")
          }
        }
      )
    }
}

final class BootstrapJournalAccess(
    ref: ActorRef[BootstrapJournal.Command],
    requestTimeout: Timeout = Timeout(60.seconds)
  )(implicit ec: ExecutionContext,
    scheduler: Scheduler) {
  implicit private val timeout: Timeout = requestTimeout

  def read(): Future[BootstrapProgress] = ref.ask(BootstrapJournal.Read)

  private[cdc] def resumeExhausted(expected: Long, execution: String, definition: String): Future[BootstrapJournal.Result] =
    ref.ask(r => BootstrapJournal.ResumeExhausted(expected, execution, definition, r))

  def cancel(): Future[BootstrapProgress] = ref.ask(BootstrapJournal.Cancel)

  private[cdc] def sealGcCheckpoint(expected: Long, proof: String): Future[BootstrapJournal.Result] =
    ref.ask(r => BootstrapJournal.SealGcCheckpoint(expected, proof, r))

  private[magic] def resumePendingB(
      expected: Long,
      executionId: String,
      definition: String,
      permit: String): Future[String] =
    ref.ask(r => BootstrapJournal.ResumePendingB(expected, executionId, definition, permit, r))

  private[magic] def resumePendingBWithReceipt(
      expected: Long,
      executionId: String,
      definition: String,
      permit: String,
      digest: String): Future[String] =
    ref.ask(r => BootstrapJournal.ResumePendingBWithReceipt(expected, executionId, definition, permit, digest, r))

  private[magic] def persistedRecoveryReceipt(): Future[Option[BootstrapJournal.PersistedRecoveryReceipt]] =
    ref.ask(BootstrapJournal.ReadPersistedRecoveryReceipt)

  private[magic] def persistedProgress(): Future[Option[BootstrapJournal.PersistedProgress]] =
    ref.ask(BootstrapJournal.ReadPersistedProgress)

  private[magic] def completeRecoveryReceipt(expected: Long, permit: String, digest: String): Future[String] =
    ref.ask(r => BootstrapJournal.CompleteRecoveryReceipt(expected, permit, digest, r))

  def update(f: BootstrapProgress => BootstrapProgress): Future[BootstrapProgress] = {
    def loop(left: Int): Future[BootstrapProgress] = read().flatMap { s =>
      val proposed = f(s)
      val n = proposed.copy(
        revision = s.revision + 1,
        phase =
          if (s.cancelRequested && proposed.phase != "CANCELED" && proposed.phase != "PAUSED") "CANCELING"
          else proposed.phase,
        cancelRequested = s.cancelRequested || proposed.cancelRequested)
      ref.ask[BootstrapJournal.Result](r => BootstrapJournal.Write(s.revision, n, r)).flatMap { x =>
        if (x.accepted) Future.successful(x.state)
        else if (x.state.revision != s.revision && left > 0) loop(left - 1)
        else
          Future.failed(
            new CdcExecutionException(
              ExecutionFailure(ExecutionFailure.CheckpointRejected, "bootstrap-journal"),
              new IllegalStateException("bootstrap checkpoint explicitly rejected")))
      }
    }
    loop(8)
  }
}
