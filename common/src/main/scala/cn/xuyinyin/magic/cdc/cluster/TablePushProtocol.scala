package cn.xuyinyin.magic.cdc.cluster

import cn.xuyinyin.magic.cdc.model.{CborSerializable, CompressedPushBatch, PushedCaptureGroup, TablePhase}

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.cluster.sharding.typed.scaladsl.EntityTypeKey

/**
 * Exhaustively `sealed` Cluster Sharding wire contract for sharded `TableActor` entities
 * (`pekko-cdc-table`, hosted on `role = "worker"`).
 *
 * Lives in `common` so `capture` can address Worker entities over Pekko Artery TCP without
 * depending on `worker`, while preserving 100% Scala compiler pattern-match exhaustivity.
 */
object TablePushProtocol {

  sealed trait Command extends CborSerializable

  final case class Start(replyTo: ActorRef[Reply])                                                extends Command
  final case class StartRecovered(replyTo: ActorRef[Reply])                                       extends Command
  final case class Stop(replyTo: ActorRef[Reply])                                                 extends Command
  final case class Status(replyTo: ActorRef[Reply])                                               extends Command
  final case class GetPhase(replyTo: ActorRef[PhaseReply])                                        extends Command
  final case class Pause(reason: String, replyTo: ActorRef[Reply])                                extends Command
  /**
   * Resume a suspended table.
   *
   * `recoverOnly` is the durable answer to "has this table ever been initialised?", supplied by the caller
   * because the actor cannot know it: `wasStreaming` is actor-local and is lost on passivation and on every
   * restart. Without it, resuming a table whose actor had been re-created ran a full bootstrap against a
   * target that already held data, which `BootstrapReplaySink` refuses ("target claim missing or changed")
   * and which left the table `PAUSED` permanently. Recovery from the journal is the correct action there.
   */
  final case class Resume(replyTo: ActorRef[Reply], recoverOnly: Boolean = false)                  extends Command
  final case class PushCapturedGroups(subscriptionId: String, groups: Vector[PushedCaptureGroup]) extends Command
  case object Passivate                                                                           extends Command

  final case class PushCompressedBatch(batch: CompressedPushBatch)           extends Command
  final case class WakeStart(tsMillis: Long = System.currentTimeMillis())    extends Command
  final case class RemotePause(reason: String)                               extends Command
  final case class RemoteResume(tsMillis: Long = System.currentTimeMillis()) extends Command
  final case class RemoteStop(tsMillis: Long = System.currentTimeMillis())   extends Command
  final case class InspectActor(replyTo: ActorRef[ActorInspectionReply])     extends Command

  sealed trait Reply extends CborSerializable

  case object Started                                                    extends Reply
  case object Stopped                                                    extends Reply
  final case class Running(value: Boolean)                               extends Reply
  final case class PausedReply(reason: String)                           extends Reply
  final case class Failed(error: String)                                 extends Reply
  final case class PhaseReply(phase: TablePhase, reason: Option[String]) extends Reply

  final case class ActorInspectionReply(
      actorPath: String,
      actorUid: Long,
      behaviorState: String,
      dispatcherId: String,
      createdAtMs: Long,
      lastActivityAtMs: Long,
      passivateIdleAfterMs: Long,
      messagesProcessed: Long,
      arteryPushBatches: Long,
      arteryCompressedBytes: Long,
      pushedGroupsOffered: Long,
      batchesCommitted: Long,
      groupsCommitted: Long,
      coalescedJournalSaves: Long,
      lastBatchSeq: Long,
      lastCursorBound: String,
      lastCommitDurationMs: Double,
      lastCommitAtMs: Long,
      retryAttempt: Int,
      maxTransientRetries: Int,
      lastDiagnostic: Option[String],
      childActors: Vector[String],
      lastTraceparent: Option[String] = None)
      extends CborSerializable

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("pekko-cdc-table")
}
