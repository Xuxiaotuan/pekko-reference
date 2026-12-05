package cn.xuyinyin.magic.cdc.cluster

import cn.xuyinyin.magic.cdc.model.{CborSerializable, CompressedPushBatch}

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.cluster.sharding.typed.scaladsl.EntityTypeKey

/**
 * Shared Cluster Sharding wire contract for direct Artery push and live Actor introspection
 * from `pekko-cdc-capture` to sharded `TableActor` entities on `pekko-cdc-worker`.
 *
 * Lives in `common` so `capture` never depends on `worker` (`cdc.stream`).
 */
object TablePushProtocol {

  trait Command extends CborSerializable

  final case class PushCompressedBatch(batch: CompressedPushBatch)           extends Command
  final case class WakeStart(tsMillis: Long = System.currentTimeMillis())    extends Command
  final case class RemotePause(reason: String)                               extends Command
  final case class RemoteResume(tsMillis: Long = System.currentTimeMillis()) extends Command
  final case class RemoteStop(tsMillis: Long = System.currentTimeMillis())   extends Command
  final case class InspectActor(replyTo: ActorRef[ActorInspectionReply])     extends Command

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
      childActors: Vector[String])
      extends CborSerializable

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("pekko-cdc-table")
}
