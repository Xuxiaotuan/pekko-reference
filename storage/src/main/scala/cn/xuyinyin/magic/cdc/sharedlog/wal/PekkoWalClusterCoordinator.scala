package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.receptionist.Receptionist
import org.apache.pekko.actor.typed.scaladsl.AskPattern._
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.Timeout

import scala.concurrent.Await
import scala.concurrent.duration._

/**
 * Cluster-wide coordinator binding a Capture pod's local [[PekkoWalPrimaryLog]] to
 * [[PekkoWalReplicationActor]] via Pekko Receptionist (P0-1: eliminates single-node WAL SPOF).
 *
 * Lifecycle:
 *   1. Spawns the local `PekkoWalReplicationActor` and registers it under
 *      `PekkoWalReplicationActor.serviceKey(captureId)`.
 *   2. Subscribes to peer Capture replicas in the cluster.
 *   3. On `PromoteToLeader(epoch)` (triggered when `CdcCaptureRuntime` acquires the capture lease),
 *      promotes `selfReplica` with `effectiveQuorumSize = min(configuredQuorum, peers.size + 1)`
 *      and binds `primaryWal.bindQuorumAppender(...)` so every batch commits across majority replicas
 *      via zero-copy `CdcBinaryWireSerializer` before returning.
 *   4. On `DemoteToFollower(epoch)` (lease released/draining), unbinds the quorum appender and
 *      demotes `selfReplica` to follower mode.
 */
object PekkoWalClusterCoordinator {

  sealed trait Command
  final case class PromoteToLeader(epoch: Long)  extends Command
  final case class DemoteToFollower(epoch: Long) extends Command
  final case class GetReplicaRef(replyTo: ActorRef[ActorRef[PekkoWalReplicationActor.Command]]) extends Command
  private final case class PeersUpdated(peers: Set[ActorRef[PekkoWalReplicationActor.Command]]) extends Command

  def apply(
      captureId: String,
      replicaId: String,
      primaryWal: PekkoWalPrimaryLog,
      configuredQuorum: Int = 2,
      replicationTimeout: FiniteDuration = 5.seconds,
      allowQuorumDowngrade: Boolean = false): Behavior[Command] =
    Behaviors.setup { ctx =>
      val key         = PekkoWalReplicationActor.serviceKey(captureId)
      val selfReplica = ctx.spawn(
        PekkoWalReplicationActor(replicaId, primaryWal.store, quorumSize = configuredQuorum),
        s"wal-replica-$captureId")
      ctx.system.receptionist ! Receptionist.Register(key, selfReplica)

      val listingAdapter = ctx.messageAdapter[Receptionist.Listing] { listing =>
        PeersUpdated(listing.serviceInstances(key) - selfReplica)
      }
      ctx.system.receptionist ! Receptionist.Subscribe(key, listingAdapter)

      var isLeader     = false
      var currentEpoch = math.max(1L, primaryWal.store.lastEpoch)
      var currentPeers = Vector.empty[ActorRef[PekkoWalReplicationActor.Command]]

      def effectiveQuorumFor(peers: Vector[ActorRef[PekkoWalReplicationActor.Command]]): Int =
        if (!allowQuorumDowngrade) configuredQuorum
        else if (peers.isEmpty) 1
        else math.min(configuredQuorum, peers.size + 1)

      def bindLeaderAppender(): Unit = {
        implicit val timeout: Timeout = Timeout(replicationTimeout)
        implicit val scheduler        = ctx.system.scheduler
        primaryWal.bindQuorumAppender(Some { frames: Vector[SharedLogFrame] =>
          val res = Await.result(
            selfReplica.ask[PekkoWalReplicationActor.QuorumCommitResult](replyTo =>
              PekkoWalReplicationActor.LeaderAppend(frames, replyTo)
            ),
            replicationTimeout + 1.second
          )
          if (!res.committed) {
            throw new IllegalStateException(
              s"Pekko WAL quorum commit rejected capture=$captureId epoch=${res.epoch}: ${res.error.getOrElse("unknown")}")
          }
        })
      }

      Behaviors.receiveMessage {
        case GetReplicaRef(replyTo) =>
          replyTo ! selfReplica
          Behaviors.same

        case PeersUpdated(peersSet) =>
          currentPeers = peersSet.toVector
          if (isLeader) {
            val effQ = effectiveQuorumFor(currentPeers)
            selfReplica ! PekkoWalReplicationActor.BecomeLeader(currentEpoch, currentPeers, effQ)
            ctx.log.info(
              "PekkoWalClusterCoordinator refreshed leader peers capture={} epoch={} peers={} effectiveQuorum={}",
              captureId,
              Long.box(currentEpoch),
              Int.box(currentPeers.size),
              Int.box(effQ))
          }
          Behaviors.same

        case PromoteToLeader(epoch) =>
          isLeader = true
          currentEpoch = math.max(currentEpoch, epoch)
          val effQ = effectiveQuorumFor(currentPeers)
          selfReplica ! PekkoWalReplicationActor.BecomeLeader(currentEpoch, currentPeers, effQ)
          bindLeaderAppender()
          ctx.log.info(
            "PekkoWalClusterCoordinator promoted capture={} replica={} epoch={} peers={} effectiveQuorum={}",
            captureId,
            replicaId,
            Long.box(currentEpoch),
            Int.box(currentPeers.size),
            Int.box(effQ))
          Behaviors.same

        case DemoteToFollower(epoch) =>
          isLeader = false
          currentEpoch = math.max(currentEpoch, epoch)
          primaryWal.bindQuorumAppender(None)
          selfReplica ! PekkoWalReplicationActor.BecomeFollower(currentEpoch, selfReplica)
          ctx.log.info(
            "PekkoWalClusterCoordinator demoted capture={} replica={} epoch={}",
            captureId,
            replicaId,
            Long.box(currentEpoch))
          Behaviors.same
      }
    }
}
