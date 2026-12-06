package cn.xuyinyin.magic.cdc.cluster.ddata

import cn.xuyinyin.magic.cdc.model.CborSerializable

import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, Behavior, SupervisorStrategy}
import org.apache.pekko.cluster.ddata.typed.scaladsl.{DistributedData, Replicator}
import org.apache.pekko.cluster.ddata.{PNCounter, PNCounterKey, SelfUniqueAddress}

/**
 * Pekko Distributed Data (`PNCounter` CRDT) cluster-wide snapshot concurrency counter.
 *
 * Modeled directly after `Prism-Pekko`'s `PNCounterCache("global-task-limit")`, tracking
 * in-flight distributed snapshot chunks across all Worker pods via gossip CRDTs without SQL locks.
 */
object CdcSnapshotSlotCounter {

  sealed trait Command extends CborSerializable

  final case class Increment(delta: Int = 1)                     extends Command
  final case class Decrement(delta: Int = 1)                     extends Command
  final case class GetInFlight(replyTo: ActorRef[InFlightReply]) extends Command
  final case class InFlightReply(inFlightChunks: Long)           extends CborSerializable

  sealed private trait InternalMsg                                                       extends Command
  final private case class InternalChanged(chg: Replicator.SubscribeResponse[PNCounter]) extends InternalMsg
  final private case class InternalUpdated(rsp: Replicator.UpdateResponse[PNCounter])    extends InternalMsg

  val ServicesKey: ServiceKey[Command] = ServiceKey[Command]("pekko-cdc-snapshot-slot-counter")
  val CounterKey: PNCounterKey         = PNCounterKey("pekko-cdc-global-snapshot-slots")

  def apply(): Behavior[Command] =
    Behaviors
      .supervise[Command] {
        Behaviors.setup { ctx =>
          DistributedData.withReplicatorMessageAdapter[Command, PNCounter] { replicator =>
            implicit val selfNode: SelfUniqueAddress = DistributedData(ctx.system).selfUniqueAddress
            ctx.system.receptionist ! Receptionist.Register(ServicesKey, ctx.self)
            replicator.subscribe(CounterKey, InternalChanged.apply)

            def active(currentValue: Long): Behavior[Command] = Behaviors.receiveMessage {
              case Increment(delta) =>
                val safeDelta = math.max(1, delta).toLong
                replicator.askUpdate(
                  askReplyTo =>
                    Replicator.Update(CounterKey, PNCounter.empty, Replicator.WriteLocal, askReplyTo)(
                      _.increment(selfNode, safeDelta)),
                  InternalUpdated.apply
                )
                active(currentValue + safeDelta)

              case Decrement(delta) =>
                val safeDelta = math.max(1, delta).toLong
                replicator.askUpdate(
                  askReplyTo =>
                    Replicator.Update(CounterKey, PNCounter.empty, Replicator.WriteLocal, askReplyTo)(
                      _.decrement(selfNode, safeDelta)),
                  InternalUpdated.apply
                )
                active(math.max(0L, currentValue - safeDelta))

              case GetInFlight(replyTo) =>
                replyTo ! InFlightReply(math.max(0L, currentValue))
                Behaviors.same

              case InternalChanged(chg @ Replicator.Changed(CounterKey)) =>
                active(math.max(0L, chg.get(CounterKey).value.longValue))

              case InternalChanged(_) | InternalUpdated(_) =>
                Behaviors.same
            }

            active(0L)
          }
        }
      }
      .onFailure(SupervisorStrategy.restart)
}
