package cn.xuyinyin.magic.cdc.cluster.ddata

import cn.xuyinyin.magic.cdc.config.CdcNodeHeartbeat
import cn.xuyinyin.magic.cdc.model.CborSerializable

import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, Behavior, SupervisorStrategy}
import org.apache.pekko.cluster.ClusterEvent.MemberRemoved
import org.apache.pekko.cluster.ddata.typed.scaladsl.{DistributedData, Replicator}
import org.apache.pekko.cluster.ddata.{LWWMap, LWWMapKey, SelfUniqueAddress}
import org.apache.pekko.cluster.typed.{Cluster, Subscribe}

/**
 * Pekko Distributed Data (`LWWMap` CRDT) live cluster node state cache.
 *
 * Replaces high-frequency SQL heartbeat polling across cluster pods with sub-millisecond
 * gossip-replicated `ReadLocal` / `WriteLocal` CRDT state, modeled directly after `Prism-Pekko`'s
 * `PumpStateCache` + `ClusterEvent.MemberRemoved` automatic pruning.
 */
object CdcClusterStateCache {

  sealed trait Command extends CborSerializable

  final case class UpsertNode(heartbeat: CdcNodeHeartbeat)                           extends Command
  final case class RemoveNode(nodeId: String)                                        extends Command
  final case class GetActiveNodes(nowMillis: Long, replyTo: ActorRef[NodesSnapshot]) extends Command

  final case class NodesSnapshot(nodes: Vector[CdcNodeHeartbeat]) extends CborSerializable

  sealed private trait InternalMsg extends Command
  final private case class InternalSubscribeChanged(chg: Replicator.SubscribeResponse[LWWMap[String, CdcNodeHeartbeat]])
      extends InternalMsg
  final private case class InternalUpdateAck(rsp: Replicator.UpdateResponse[LWWMap[String, CdcNodeHeartbeat]])
      extends InternalMsg
  final private case class InternalMemberRemoved(address: String) extends InternalMsg

  val ServicesKey: ServiceKey[Command] = ServiceKey[Command]("pekko-cdc-cluster-state-cache")

  val CacheKey: LWWMapKey[String, CdcNodeHeartbeat] =
    LWWMapKey[String, CdcNodeHeartbeat]("pekko-cdc-cluster-nodes-lww")

  /** Lock-free local CRDT read view updated reactively by `Replicator.Subscribe`. */
  final class LocalReadView {
    @volatile private var entries: Map[String, CdcNodeHeartbeat] = Map.empty

    private[ddata] def update(next: Map[String, CdcNodeHeartbeat]): Unit =
      entries = next

    def activeNodes(nowMillis: Long, activeWindowMillis: Long = 15000L): Vector[CdcNodeHeartbeat] = {
      val minUpdated = nowMillis - math.max(1000L, activeWindowMillis)
      entries.valuesIterator
        .filter(_.updatedAt >= minUpdated)
        .toVector
        .sortBy(n => (n.role, n.nodeId))
    }

    def nonEmpty: Boolean = entries.nonEmpty
  }

  def apply(readView: LocalReadView = new LocalReadView): Behavior[Command] =
    Behaviors
      .supervise[Command] {
        Behaviors.setup { ctx =>
          DistributedData.withReplicatorMessageAdapter[Command, LWWMap[String, CdcNodeHeartbeat]] { replicator =>
            implicit val selfNode: SelfUniqueAddress = DistributedData(ctx.system).selfUniqueAddress

            ctx.system.receptionist ! Receptionist.Register(ServicesKey, ctx.self)
            replicator.subscribe(CacheKey, InternalSubscribeChanged.apply)

            val memberAdapter: ActorRef[MemberRemoved] = ctx.messageAdapter { ev =>
              InternalMemberRemoved(s"${ev.member.address.host.getOrElse("")}:${ev.member.address.port.getOrElse(0)}")
            }
            Cluster(ctx.system).subscriptions ! Subscribe(memberAdapter, classOf[MemberRemoved])

            ctx.log.info("CdcClusterStateCache (Pekko DData LWWMap CRDT) started on {}", selfNode.uniqueAddress)

            Behaviors.receiveMessage {
              case UpsertNode(hb) =>
                replicator.askUpdate(
                  askReplyTo =>
                    Replicator.Update(
                      CacheKey,
                      LWWMap.empty[String, CdcNodeHeartbeat],
                      Replicator.WriteLocal,
                      askReplyTo)(_.put(selfNode, hb.nodeId, hb)),
                  InternalUpdateAck.apply
                )
                Behaviors.same

              case RemoveNode(nodeId) =>
                replicator.askUpdate(
                  askReplyTo =>
                    Replicator.Update(
                      CacheKey,
                      LWWMap.empty[String, CdcNodeHeartbeat],
                      Replicator.WriteLocal,
                      askReplyTo)(_.remove(selfNode, nodeId)),
                  InternalUpdateAck.apply
                )
                Behaviors.same

              case GetActiveNodes(nowMillis, replyTo) =>
                replyTo ! NodesSnapshot(readView.activeNodes(nowMillis))
                Behaviors.same

              case InternalSubscribeChanged(chg @ Replicator.Changed(CacheKey)) =>
                readView.update(chg.get(CacheKey).entries)
                Behaviors.same

              case InternalSubscribeChanged(_) =>
                Behaviors.same

              case InternalMemberRemoved(removedHostPort) =>
                val staleIds = readView
                  .activeNodes(Long.MaxValue / 2, Long.MaxValue / 4)
                  .filter(_.address == removedHostPort)
                  .map(_.nodeId)
                staleIds.foreach { staleId =>
                  ctx.log.info(
                    "Pruning departed cluster member from DData LWWMap nodeId={} addr={}",
                    staleId,
                    removedHostPort)
                  ctx.self ! RemoveNode(staleId)
                }
                Behaviors.same

              case InternalUpdateAck(_) =>
                Behaviors.same
            }
          }
        }
      }
      .onFailure(SupervisorStrategy.restart)
}
