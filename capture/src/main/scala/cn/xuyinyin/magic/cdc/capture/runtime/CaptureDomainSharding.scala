package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.config.CdcPlatformSettings
import cn.xuyinyin.magic.cdc.model.CborSerializable

import scala.util.control.NonFatal

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, PostStop}
import org.apache.pekko.cluster.sharding.typed.ShardingEnvelope
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity, EntityRef, EntityTypeKey}
import org.apache.pekko.cluster.typed.{ClusterSingleton, ClusterSingletonSettings, SingletonActor}

import scala.concurrent.duration._

/**
 * Pekko Cluster Sharding coordinator for capture domains (`captureId`).
 *
 * Distributes `SharedMySQLCapture` instances across `pekko-cdc-capture` pods (`role = "capture"`):
 *   - Supports multi-replica rolling deployments with zero lock-contention crash loops.
 *   - Balances multiple MySQL source domains automatically across active capture pods.
 *   - Keeps warm standby capture pods ready for sub-second failover on single-source deployments.
 */
object CaptureDomainSharding {

  sealed trait Command     extends CborSerializable
  case object EnsureActive extends Command
  case object RetryAcquire extends Command
  case object StopDomain   extends Command

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("pekko-cdc-capture-domain")

  private def domainBehavior(captureId: String, runtime: CdcCaptureRuntime): Behavior[Command] =
    Behaviors.setup { context =>
      Behaviors.withTimers { timers =>
        def tryActivate(): Behavior[Command] = {
          if (runtime.isDomainActive(captureId)) {
            Behaviors.same
          } else {
            try {
              if (runtime.startDomain(captureId)) {
                context.log.info("Sharded CaptureDomainActor activated captureId={} on this Capture Pod", captureId)
                timers.cancel("retry-acquire")
                active()
              } else {
                context.log.info("Capture lease busy during handoff; retrying in 2s captureId={}", captureId)
                timers.startSingleTimer("retry-acquire", RetryAcquire, 2.seconds)
                standby()
              }
            } catch {
              case NonFatal(e) =>
                context.log.warn("CaptureDomainActor activation deferred captureId={} reason={}", captureId, e.toString)
                timers.startSingleTimer("retry-acquire", RetryAcquire, 3.seconds)
                standby()
            }
          }
        }

        def standby(): Behavior[Command] = Behaviors.receiveMessage {
          case EnsureActive | RetryAcquire =>
            tryActivate()
          case StopDomain =>
            timers.cancelAll()
            runtime.stopDomain(captureId)
            Behaviors.stopped
        }

        def active(): Behavior[Command] =
          Behaviors
            .receiveMessage[Command] {
              case EnsureActive | RetryAcquire =>
                if (!runtime.isDomainActive(captureId)) tryActivate()
                else Behaviors.same
              case StopDomain =>
                timers.cancelAll()
                runtime.stopDomain(captureId)
                Behaviors.stopped
            }
            .receiveSignal { case (_, PostStop) =>
              runtime.stopDomain(captureId)
              Behaviors.same
            }

        standby()
      }
    }

  def init(
      system: ActorSystem[_],
      settings: CdcPlatformSettings,
      runtime: CdcCaptureRuntime): ActorRef[ShardingEnvelope[Command]] = {
    runtime.startSchedulerOnly()
    val region = ClusterSharding(system).init(
      Entity(TypeKey)(entityCtx => domainBehavior(entityCtx.entityId, runtime))
        .withRole("capture")
        .withStopMessage(StopDomain))

    val activator: Behavior[String] = Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        timers.startSingleTimer("init-ensure", "tick", 2.seconds)
        timers.startTimerAtFixedRate("periodic-ensure", "tick", 5.seconds)
        Behaviors.receiveMessage {
          case "tick" =>
            settings.captures.foreach { c =>
              entityRef(system, c.id) ! EnsureActive
            }
            Behaviors.same
          case _ =>
            Behaviors.same
        }
      }
    }

    ClusterSingleton(system).init(
      SingletonActor(activator, "pekko-cdc-capture-domain-activator")
        .withSettings(ClusterSingletonSettings(system).withRole("capture")))

    region
  }

  def entityRef(system: ActorSystem[_], captureId: String): EntityRef[Command] =
    ClusterSharding(system).entityRefFor(TypeKey, captureId)
}
