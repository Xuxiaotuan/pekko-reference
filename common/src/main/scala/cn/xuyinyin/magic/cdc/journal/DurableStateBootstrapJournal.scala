package cn.xuyinyin.magic.cdc.journal

import cn.xuyinyin.magic.cdc.model.ExecutionFailure

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.persistence.typed.state.scaladsl.{DurableStateBehavior, Effect}

import scala.concurrent.Future
import scala.util.control.NonFatal

/**
 * Canonical Pekko 1.1 `DurableStateBehavior` implementation of per-table progress domain `J` (RFC-001 Track A).
 *
 * Replaces append-only `event_journal` + periodic `snapshot` + delete-events churn with a single
 * versioned row per table in `durable_state`:
 *   - Constant table cardinality: 10,000 tables = 10,000 rows forever.
 *   - `O(1)` cold-wake recovery via single PK lookup (no snapshot + 100-event replay).
 *   - Native single-row `revision` CAS rejects stale split-brain writers.
 *   - Optional `legacyLoader` provides lossless lazy dual-read migration from `EventSourcedBehavior`.
 *
 * Exposes [[asBootstrapJournal]] as the production drop-in backend for [[BootstrapJournal.durableState]],
 * plus the standalone lightweight [[apply]] actor for focused revision-CAS testing.
 */
object DurableStateBootstrapJournal {

  sealed trait Command

  final case class Read(replyTo: ActorRef[BootstrapProgress]) extends Command

  final case class ReadReceipt(replyTo: ActorRef[Option[DurableProgressReceipt]]) extends Command

  final case class Write(
      expectedRevision: Long,
      next: BootstrapProgress,
      replyTo: ActorRef[WriteResult])
      extends Command

  case object Stop extends Command

  sealed trait WriteResult
  final case class Accepted(receipt: DurableProgressReceipt) extends WriteResult
  final case class Rejected(currentRevision: Long, reason: String) extends WriteResult

  /** Process-local actor-issued capability receipt pairing `persistenceId` with its committed `revision`. */
  final class DurableProgressReceipt private[DurableStateBootstrapJournal] (
      val persistenceId: String,
      val revision: Long,
      val state: BootstrapProgress)

  private val issuedReceipts = new java.util.WeakHashMap[DurableProgressReceipt, java.lang.Boolean]()

  private def issueReceipt(persistenceId: String, revision: Long, state: BootstrapProgress): DurableProgressReceipt = {
    val r = new DurableProgressReceipt(persistenceId, revision, state)
    issuedReceipts.synchronized { issuedReceipts.put(r, java.lang.Boolean.TRUE) }
    r
  }

  def isActorIssued(receipt: DurableProgressReceipt): Boolean =
    receipt != null && issuedReceipts.synchronized(issuedReceipts.containsKey(receipt))

  def persistenceIdFor(captureId: String, taskId: String): PersistenceId =
    PersistenceId.ofUniqueId(s"bootstrap-ds-v2-$captureId-$taskId")

  /**
   * Production drop-in `DurableStateBehavior` speaking the full [[BootstrapJournal.Command]] protocol.
   *
   * Activated when `pekko.cdc.journal.backend = "durable-state"`. Supports optional lazy dual-read
   * migration from legacy EventSourced progress via `legacyLoader`.
   */
  def asBootstrapJournal(
      id: String,
      validatePendingB: (String, BootstrapProgress) => Future[Boolean] = (_, _) => Future.successful(false),
      validateReceipt: (String, String, BootstrapProgress) => Future[Boolean] = (_, _, _) => Future.successful(false),
      validateConsumed: (String, String, BootstrapProgress) => Future[Boolean] = (_, _, _) => Future.successful(false),
      legacyLoader: Option[() => Option[BootstrapProgress]] = None): Behavior[BootstrapJournal.Command] =
    Behaviors.setup { ctx =>
      def eligible(s: BootstrapProgress, expected: Long, execution: String, definition: String): Boolean =
        s.revision == expected && ((s.phase == "PAUSED" && s.failure.contains("local_release_unconfirmed")) ||
          (s.phase == "QUEUED" && s.failure.isEmpty)) &&
          execution.nonEmpty && s.executionId == execution && definition.nonEmpty && s.definition == definition && !s.cancelRequested &&
          !s.planned && s.upper.isEmpty && s.nextLower.isEmpty && s.index == 0 && s.attempt == 0 && s.window.isEmpty &&
          s.manifest.isEmpty && s.appliedPage == 0 && s.fence.isEmpty && s.deltaAfter == 0 && s.batchSequence == 0 && s.completionRoot.isEmpty

      val rawPid = "bootstrap-ds-v2-" + id
      DurableStateBehavior[BootstrapJournal.Command, BootstrapProgress](
        persistenceId = PersistenceId.ofUniqueId(rawPid),
        emptyState = BootstrapProgress(),
        commandHandler = { (rawState, cmd) =>
          val s =
            if (rawState.revision == 0L) legacyLoader.flatMap(_()).filter(_.revision > 0L).getOrElse(rawState)
            else rawState
          cmd match {
            case BootstrapJournal.Read(r) =>
              if (rawState.revision == 0L && s.revision > 0L) Effect.persist(s).thenReply(r)(identity)
              else Effect.reply(r)(s)
            case BootstrapJournal.ReadPersistedProgress(r) =>
              if (rawState.revision == 0L && s.revision > 0L)
                Effect.persist(s).thenReply(r)(p => Some(BootstrapJournal.issueProgress(rawPid, p.revision, p)))
              else
                Effect.reply(r)(if (s.revision > 0L) Some(BootstrapJournal.issueProgress(rawPid, s.revision, s)) else None)
            case BootstrapJournal.ReadPersistedRecoveryReceipt(r) =>
              val evidence = for {
                p <- s.recoveryPermit
                d <- s.recoveryReceiptDigest if s.executionId.nonEmpty && !s.cancelRequested &&
                  s.phase == "RECOVERY_PENDING"
              } yield BootstrapJournal.issueRecovery(rawPid, s.revision, s.revision, s.executionId, p, d, s.phase)
              Effect.reply(r)(evidence)
            case BootstrapJournal.ResumeExhausted(expected, execution, definition, r) =>
              BootstrapJournal.resumePhase(s) match {
                case Some(phase) if s.revision == expected && s.executionId == execution && s.definition == definition =>
                  Effect
                    .persist(s.copy(
                      revision = expected + 1,
                      phase = phase,
                      recoveryAttempts = 0,
                      failure = None,
                      exhaustedPhase = None))
                    .thenReply(r)(x => BootstrapJournal.Result(true, x))
                case _ => Effect.reply(r)(BootstrapJournal.Result(false, s))
              }
            case BootstrapJournal.Write(expected, n, r) =>
              val valid =
                s.phase != "RECOVERY_PENDING" && s.phase != "PAUSED" &&
                  (n.exhaustedPhase.isEmpty || (n.exhaustedPhase.contains(s.phase) && s.failure.exists(
                    BootstrapJournal.resumableFailures) &&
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
              if (valid) Effect.persist(n).thenReply(r)(x => BootstrapJournal.Result(true, x))
              else {
                val reason = BootstrapJournalWriteRejections.classify(s, expected, n)
                BootstrapJournalWriteRejections
                  .record(
                    reason,
                    id,
                    s"expectedRevision=$expected actualRevision=${s.revision} currentPhase=${s.phase} proposedPhase=${n.phase}")
                  .foreach(ctx.log.warn)
                Effect.reply(r)(BootstrapJournal.Result(false, s))
              }
            case BootstrapJournal.SealGcCheckpoint(expected, proof, r) =>
              val valid = scala.util.Try(BootstrapGcCheckpoint.validate(proof, id, s)).isSuccess
              if (s.phase == "STREAMING" && !s.cancelRequested && expected == s.revision && valid)
                Effect
                  .persist(s.copy(revision = s.revision + 1, gcCheckpoint = Some(proof)))
                  .thenReply(r)(x => BootstrapJournal.Result(true, x))
              else Effect.reply(r)(BootstrapJournal.Result(false, s))
            case BootstrapJournal.Cancel(r) =>
              if (s.cancelRequested || s.phase == "CANCELED" || s.phase == "PAUSED" || s.phase == "RECOVERY_PENDING")
                Effect.reply(r)(s)
              else
                Effect
                  .persist(s.copy(revision = s.revision + 1, phase = "CANCELING", cancelRequested = true))
                  .thenReply(r)(identity)
            case BootstrapJournal.Stop =>
              Effect.stop()
            case BootstrapJournal.ResumePendingB(expected, execution, definition, permit, r) =>
              if (!eligible(s, expected, execution, definition) || s.recoveryReceiptDigest.nonEmpty || !permit.matches(
                  "[A-Za-z0-9_-]{1,128}"))
                Effect.reply(r)("REJECTED")
              else {
                val checked =
                  try validatePendingB(permit, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result =>
                  BootstrapJournal.ResumeChecked(expected, execution, definition, permit, result.toOption, r))
                Effect.none
              }
            case BootstrapJournal.ResumeChecked(expected, execution, definition, permit, accepted, r) =>
              if (accepted.isEmpty) Effect.reply(r)("UNKNOWN")
              else if (!accepted.contains(true) || !eligible(s, expected, execution, definition))
                Effect.reply(r)("REJECTED")
              else
                Effect
                  .persist(
                    s.copy(revision = s.revision + 1, phase = "QUEUED", failure = None, recoveryPermit = Some(permit)))
                  .thenReply(r)(_ => "ACCEPTED")
            case BootstrapJournal.ResumePendingBWithReceipt(expected, execution, definition, permit, digest, r) =>
              if (!eligible(s, expected, execution, definition) || !permit.matches("[A-Za-z0-9_-]{1,128}") ||
                !digest.matches("[a-f0-9]{64}") ||
                s.recoveryReceiptDigest.exists(_ != digest) || s.recoveryPermit.exists(_ != permit))
                Effect.reply(r)("REJECTED")
              else {
                val checked =
                  try validateReceipt(permit, digest, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result =>
                  BootstrapJournal.ResumeReceiptChecked(expected, execution, definition, permit, digest, result.toOption, r))
                Effect.none
              }
            case BootstrapJournal.ResumeReceiptChecked(expected, execution, definition, permit, digest, accepted, r) =>
              if (accepted.isEmpty) Effect.reply(r)("UNKNOWN")
              else if (!accepted.contains(true) || !eligible(s, expected, execution, definition) ||
                s.recoveryReceiptDigest.exists(_ != digest) || s.recoveryPermit.exists(_ != permit))
                Effect.reply(r)("REJECTED")
              else
                Effect
                  .persist(
                    s.copy(
                      revision = s.revision + 1,
                      phase = "RECOVERY_PENDING",
                      failure = None,
                      recoveryPermit = Some(permit),
                      recoveryReceiptDigest = Some(digest)))
                  .thenReply(r)(_ => "ACCEPTED")
            case BootstrapJournal.CompleteRecoveryReceipt(expected, permit, digest, r) =>
              if (s.phase != "RECOVERY_PENDING" || s.revision != expected || !s.recoveryPermit.contains(permit) ||
                !s.recoveryReceiptDigest.contains(digest) || s.cancelRequested) Effect.reply(r)("REJECTED")
              else {
                val checked =
                  try validateConsumed(permit, digest, s)
                  catch { case NonFatal(e) => Future.failed(e) }
                ctx.pipeToSelf(checked)(result =>
                  BootstrapJournal.CompletionChecked(expected, permit, digest, result.toOption, r))
                Effect.none
              }
            case BootstrapJournal.CompletionChecked(expected, permit, digest, accepted, r) =>
              if (accepted.isEmpty) Effect.reply(r)("UNKNOWN")
              else if (!accepted.contains(
                  true) || s.phase != "RECOVERY_PENDING" || s.revision != expected || s.cancelRequested ||
                !s.recoveryPermit.contains(permit) || !s.recoveryReceiptDigest.contains(digest))
                Effect.reply(r)("REJECTED")
              else
                Effect
                  .persist(s.copy(revision = s.revision + 1, phase = "QUEUED"))
                  .thenReply(r)(_ => "ACCEPTED")
          }
        }
      )
    }

  def apply(
      persistenceId: PersistenceId,
      legacyLoader: Option[() => Option[BootstrapProgress]] = None): Behavior[Command] = {
    val rawId = persistenceId.id
    DurableStateBehavior[Command, BootstrapProgress](
      persistenceId = persistenceId,
      emptyState = BootstrapProgress(),
      commandHandler = { (state, command) =>
        command match {
          case Stop =>
            Effect.stop()

          case Read(replyTo) =>
            if (state.revision == 0L) {
              legacyLoader.flatMap(_()) match {
                case Some(migrated) if migrated.revision > 0L =>
                  Effect.persist(migrated).thenReply(replyTo)(identity)
                case _ =>
                  Effect.reply(replyTo)(state)
              }
            } else {
              Effect.reply(replyTo)(state)
            }

          case ReadReceipt(replyTo) =>
            if (state.revision == 0L) {
              legacyLoader.flatMap(_()) match {
                case Some(migrated) if migrated.revision > 0L =>
                  Effect.persist(migrated).thenReply(replyTo)(s => Some(issueReceipt(rawId, s.revision, s)))
                case _ =>
                  Effect.reply(replyTo)(None)
              }
            } else {
              Effect.reply(replyTo)(Some(issueReceipt(rawId, state.revision, state)))
            }

          case Write(expectedRevision, next, replyTo) =>
            val effectiveBase =
              if (state.revision == 0L) legacyLoader.flatMap(_()).filter(_.revision > 0L).getOrElse(state)
              else state

            if (expectedRevision != effectiveBase.revision) {
              Effect.reply(replyTo)(
                Rejected(effectiveBase.revision, s"revision mismatch: expected=$expectedRevision actual=${effectiveBase.revision}")
              )
            } else if (next.revision != effectiveBase.revision + 1L) {
              Effect.reply(replyTo)(
                Rejected(effectiveBase.revision, s"next revision must be ${effectiveBase.revision + 1L}, got ${next.revision}")
              )
            } else if (next.deltaAfter < effectiveBase.deltaAfter) {
              Effect.reply(replyTo)(
                Rejected(effectiveBase.revision, s"deltaAfter cannot regress: ${effectiveBase.deltaAfter} -> ${next.deltaAfter}")
              )
            } else {
              Effect
                .persist(next)
                .thenReply(replyTo)(persisted => Accepted(issueReceipt(rawId, persisted.revision, persisted)))
            }
        }
      }
    )
  }
}
