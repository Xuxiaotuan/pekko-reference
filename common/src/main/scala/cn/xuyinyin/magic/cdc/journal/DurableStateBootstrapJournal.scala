package cn.xuyinyin.magic.cdc.journal

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.persistence.typed.state.scaladsl.{DurableStateBehavior, Effect}

/**
 * Pekko 1.1 `DurableStateBehavior` implementation of per-table progress domain `J` (RFC-001 Track A).
 *
 * Replaces append-only `event_journal` + periodic `snapshot` + delete-events churn with a single
 * versioned row per table in `durable_state`:
 *   - Constant table cardinality: 10,000 tables = 10,000 rows forever.
 *   - $O(1)$ cold-wake recovery via single PK lookup (no snapshot + 100-event replay).
 *   - Native single-row `revision` CAS rejects stale split-brain writers.
 *   - Optional `legacyLoader` provides lossless lazy dual-read migration from `EventSourcedBehavior`.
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
