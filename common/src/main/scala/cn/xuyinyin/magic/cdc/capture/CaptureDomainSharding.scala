package cn.xuyinyin.magic.cdc.capture

import cn.xuyinyin.magic.cdc.model.CborSerializable
import cn.xuyinyin.magic.cdc.platform.CdcPlatformSettings
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.cluster.sharding.typed.ShardingEnvelope
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity, EntityRef, EntityTypeKey}
import org.apache.pekko.cluster.typed.{ClusterSingleton, ClusterSingletonSettings, SingletonActor}

import scala.concurrent.duration._
import scala.util.control.NonFatal

/**
 * Phase 5 Architecture Optimization: Pekko Cluster Sharding HA for Capture Domains (`captureId`).
 *
 * Distributes `SharedMySQLCapture` instances across multiple `pekko-cdc-capture` Pods (`role = "capture"`):
 *   - Supports multi-replica Capture deployments (`replicas >= 2`, `RollingUpdate`) with zero CrashLoopBackOff.
 *   - Multiple MySQL source instances (`captureId`s) balance automatically across Capture Pods.
 *   - Single-source deployments keep a warm standby Capture Pod in the cluster for fast failover
 *     without cold container/JVM startup latency.
 */
object CaptureDomainSharding {

  sealed trait Command extends CborSerializable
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
            .receiveSignal {
              case (_, org.apache.pekko.actor.typed.PostStop) =>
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
