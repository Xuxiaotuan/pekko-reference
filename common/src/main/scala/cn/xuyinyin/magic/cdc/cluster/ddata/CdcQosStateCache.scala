package cn.xuyinyin.magic.cdc.cluster.ddata

import cn.xuyinyin.magic.cdc.config.CdcQosPolicy
import cn.xuyinyin.magic.cdc.model.CborSerializable
import cn.xuyinyin.magic.cdc.telemetry.CdcThreeTierQosLimiter

import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, Behavior, SupervisorStrategy}
import org.apache.pekko.cluster.ddata.typed.scaladsl.{DistributedData, Replicator}
import org.apache.pekko.cluster.ddata.{LWWMap, LWWMapKey, SelfUniqueAddress}

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters._

/**
 * Pekko Distributed Data (`LWWMap[String, CdcQosPolicy]`) cluster-wide live QoS policy replicator.
 *
 * Propagates operator `PUT / DELETE /api/v1/cdc-qos/{scope}` mutations across all Capture & Worker
 * pods in sub-second gossip latency with zero hot-path SQL polling.
 */
object CdcQosStateCache {

  sealed trait Command extends CborSerializable

  final case class UpsertPolicy(policy: CdcQosPolicy)                          extends Command
  final case class RemovePolicy(scope: String)                                 extends Command
  final case class GetPolicies(replyTo: ActorRef[PoliciesSnapshot])            extends Command
  final case class SeedPolicies(policies: Vector[CdcQosPolicy])                extends Command

  final case class PoliciesSnapshot(policies: Vector[CdcQosPolicy]) extends CborSerializable

  sealed private trait InternalMsg extends Command
  final private case class InternalSubscribeChanged(chg: Replicator.SubscribeResponse[LWWMap[String, CdcQosPolicy]])
      extends InternalMsg
  final private case class InternalUpdateAck(rsp: Replicator.UpdateResponse[LWWMap[String, CdcQosPolicy]])
      extends InternalMsg

  val ServicesKey: ServiceKey[Command] = ServiceKey[Command]("pekko-cdc-qos-state-cache")

  val CacheKey: LWWMapKey[String, CdcQosPolicy] =
    LWWMapKey[String, CdcQosPolicy]("pekko-cdc-qos-policies-lww")

  /** Lock-free local CRDT read view shared across all `TableCdcGraph` and `BootstrapSnapshot` readers on a JVM. */
  final class LocalReadView {
    private val map = new ConcurrentHashMap[String, CdcQosPolicy]()

    def putLocal(policy: CdcQosPolicy): Unit = {
      if (policy.isUnlimited) map.remove(policy.scope)
      else map.put(policy.scope, policy)
      ()
    }

    def removeLocal(scope: String): Unit = {
      map.remove(scope)
      ()
    }

    def replaceAll(next: Map[String, CdcQosPolicy]): Unit = {
      map.clear()
      next.foreach { case (k, v) => if (!v.isUnlimited) map.put(k, v) }
    }

    def get(scope: String): Option[CdcQosPolicy] = Option(map.get(scope))

    def all: Vector[CdcQosPolicy] = map.values().asScala.toVector.sortBy(_.scope)
  }

  /** Process-wide read view and three-tier limiter (works identically in standalone & cluster modes). */
  val globalReadView: LocalReadView          = new LocalReadView
  val globalLimiter: CdcThreeTierQosLimiter = new CdcThreeTierQosLimiter(globalReadView.get)

  def apply(readView: LocalReadView = globalReadView): Behavior[Command] =
    Behaviors
      .supervise[Command] {
        Behaviors.setup { ctx =>
          DistributedData.withReplicatorMessageAdapter[Command, LWWMap[String, CdcQosPolicy]] { replicator =>
            implicit val selfNode: SelfUniqueAddress = DistributedData(ctx.system).selfUniqueAddress

            ctx.system.receptionist ! Receptionist.Register(ServicesKey, ctx.self)
            replicator.subscribe(CacheKey, InternalSubscribeChanged.apply)

            Behaviors.receiveMessage {
              case UpsertPolicy(policy) =>
                readView.putLocal(policy)
                replicator.askUpdate(
                  askReplyTo =>
                    Replicator.Update(
                      CacheKey,
                      LWWMap.empty[String, CdcQosPolicy],
                      Replicator.WriteLocal,
                      askReplyTo)(m => if (policy.isUnlimited) m.remove(selfNode, policy.scope) else m.put(selfNode, policy.scope, policy)),
                  InternalUpdateAck.apply
                )
                Behaviors.same

              case SeedPolicies(policies) =>
                policies.foreach { p =>
                  readView.putLocal(p)
                  replicator.askUpdate(
                    askReplyTo =>
                      Replicator.Update(
                        CacheKey,
                        LWWMap.empty[String, CdcQosPolicy],
                        Replicator.WriteLocal,
                        askReplyTo)(_.put(selfNode, p.scope, p)),
                    InternalUpdateAck.apply
                  )
                }
                Behaviors.same

              case RemovePolicy(scope) =>
                readView.removeLocal(scope)
                globalLimiter.clearBucket(scope)
                replicator.askUpdate(
                  askReplyTo =>
                    Replicator.Update(
                      CacheKey,
                      LWWMap.empty[String, CdcQosPolicy],
                      Replicator.WriteLocal,
                      askReplyTo)(_.remove(selfNode, scope)),
                  InternalUpdateAck.apply
                )
                Behaviors.same

              case GetPolicies(replyTo) =>
                replyTo ! PoliciesSnapshot(readView.all)
                Behaviors.same

              case InternalSubscribeChanged(chg @ Replicator.Changed(CacheKey)) =>
                readView.replaceAll(chg.get(CacheKey).entries)
                Behaviors.same

              case InternalSubscribeChanged(_) | InternalUpdateAck(_) =>
                Behaviors.same
            }
          }
        }
      }
      .onFailure(SupervisorStrategy.restart)
}
