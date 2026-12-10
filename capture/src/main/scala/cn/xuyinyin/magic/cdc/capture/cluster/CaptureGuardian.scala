package cn.xuyinyin.magic.cdc.capture.cluster

import cn.xuyinyin.magic.cdc.capture.runtime.{CdcCaptureRuntime, LocalCaptureDomains}
import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.cluster.ddata.{CdcClusterStateCache, CdcNodeTelemetryActor, CdcQosStateCache}
import cn.xuyinyin.magic.cdc.config.CdcPlatformSettings
import cn.xuyinyin.magic.cdc.control.CdcClusterTelemetryStore

import org.apache.pekko.actor.CoordinatedShutdown
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity}
import org.apache.pekko.cluster.typed.Cluster
import org.apache.pekko.management.cluster.bootstrap.ClusterBootstrap
import org.apache.pekko.management.scaladsl.PekkoManagement

import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.control.NonFatal

/**
 * Root User Guardian (`/user`) for `pekko-cdc-capture` pods.
 *
 * Modeled directly after `Prism-Pekko`'s `PrismGuardian` + `BinlogCaptorGuardian`, replacing
 * `ActorSystem[Nothing](Behaviors.empty)` and `Thread.sleep` loops with an explicit, self-documenting
 * Pekko Actor Supervision Tree:
 *
 * {{{
 *   /user (CaptureGuardian)
 *     +-- ClusterStateCache          (Pekko DData LWWMap[NodeId, CdcNodeHeartbeat] + MemberRemoved reaper)
 *     +-- NodeTelemetryActor         (Behaviors.withTimers -> 2s Gossip CRDT pulse)
 *     +-- WorkerTableShardProxy      (ShardRegion Proxy -> role=worker Artery PushCompressedBatch)
 *     +-- LocalCaptureDomains       (one local CaptureDomainActor per captureId on every pod)
 *     +-- FatalCaptureHealthWatch    (Behaviors.withTimers -> triggers CoordinatedShutdown on fatal error)
 * }}}
 */
object CaptureGuardian {

  sealed trait Command
  final case class GetNodeRoles(replyTo: ActorRef[Set[String]]) extends Command
  private case object HealthWatchTick                           extends Command
  private case object StandaloneHeartbeatTick                   extends Command
  private case object StandaloneGcTick                          extends Command

  private case object HealthWatchTimerKey
  private case object StandaloneHbTimerKey
  private case object StandaloneGcTimerKey

  final case object FatalCaptureExitReason extends CoordinatedShutdown.Reason

  def apply(
      clusterActive: Boolean,
      bootstrapEnabled: Boolean,
      nodeId: String,
      nodeAddress: String,
      settings: CdcPlatformSettings,
      telemetryStore: CdcClusterTelemetryStore,
      nodeTelemetryStore: CdcClusterTelemetryStore,
      buildRuntime: ActorSystem[Nothing] => CdcCaptureRuntime,
      readyPromise: Promise[CdcCaptureRuntime],
      qosCachePromiseOpt: Option[Promise[Option[ActorRef[CdcQosStateCache.Command]]]] = None): Behavior[Command] =
    Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        try {
          if (clusterActive) {
            PekkoManagement(ctx.system).start()
            if (bootstrapEnabled) {
              ClusterBootstrap(ctx.system).start()
            }
            // Initialize Worker Sharding Proxy first so Artery fast-path pushes are ready immediately
            ClusterSharding(ctx.system).init(
              Entity(TablePushProtocol.TypeKey)(_ => Behaviors.empty[TablePushProtocol.Command]).withRole("worker")
            )
          }

          val runtime = buildRuntime(ctx.system)

          val selfRoles: Set[String] =
            if (clusterActive) {
              val roles = Cluster(ctx.system).selfMember.roles
              ctx.log.info(
                "CaptureGuardian launching cluster supervision tree nodeId={} address={} roles={}",
                nodeId,
                nodeAddress,
                roles.mkString(","))

              // 1. Pekko Distributed Data CRDT live cluster state cache (0-SQL topology & UI reads)
              val ddataReadView = new CdcClusterStateCache.LocalReadView
              telemetryStore.bindLiveNodesProvider(now => ddataReadView.activeNodes(now))
              val stateCache = ctx.spawn(CdcClusterStateCache(ddataReadView), "ClusterStateCache")
              val qosCache   = ctx.spawn(CdcQosStateCache(), "QosStateCache")
              qosCachePromiseOpt.foreach(_.trySuccess(Some(qosCache)))

              // 2. One *local* CaptureDomainActor per capture on every pod: ownership is the MySQL lease
              //    plus the source `GET_LOCK`, not cluster membership. The sharded version could not see a
              //    lock release from the idle pod (its entity did not exist there until gossip removed the
              //    dead member, ~2.1 s of a measured takeover).
              LocalCaptureDomains.init(ctx.system, settings, runtime)

              // 3. Actor-based Node Telemetry Reporter (replaces Java ScheduledExecutorService)
              ctx.spawn(
                CdcNodeTelemetryActor(
                  nodeId = nodeId,
                  role = "capture",
                  address = nodeAddress,
                  stateCache = stateCache,
                  durableStoreOpt = Some(nodeTelemetryStore),
                  activeEntitiesFn = () => settings.captures.count(c => runtime.isDomainActive(c.id)),
                  hostedShardsFn = () => settings.captures.count(c => runtime.isDomainActive(c.id)),
                  incarnationFn = () => runtime.runtimeIncarnation
                ),
                "NodeTelemetryActor"
              )

              roles
            } else {
              ctx.log.info("CaptureGuardian launching standalone capture runtime nodeId={}", nodeId)
              qosCachePromiseOpt.foreach(_.trySuccess(None))
              runtime.start()
              timers.startTimerAtFixedRate(StandaloneHbTimerKey, StandaloneHeartbeatTick, 1.second)
              timers.startTimerAtFixedRate(StandaloneGcTimerKey, StandaloneGcTick, 15.seconds)
              Set.empty[String]
            }

          readyPromise.trySuccess(runtime)

          // 4. Declarative Actor timer replacing blocking `while (failedCaptures.isEmpty) Thread.sleep`
          timers.startTimerAtFixedRate(HealthWatchTimerKey, HealthWatchTick, 5.seconds)

          Behaviors.receiveMessage {
            case GetNodeRoles(replyTo) =>
              replyTo ! selfRoles
              Behaviors.same

            case StandaloneHeartbeatTick =>
              scala.concurrent.Future(scala.concurrent.blocking(runtime.tickAllDomainsHeartbeat()))(
                runtime.domainBlockingEc)
              Behaviors.same

            case StandaloneGcTick =>
              scala.concurrent.Future(scala.concurrent.blocking(runtime.tickAllDomainsGc()))(runtime.domainBlockingEc)
              Behaviors.same

            case HealthWatchTick =>
              if (runtime.failedCaptures.nonEmpty) {
                runtime.failedCaptures.foreach { case (cid, err) =>
                  ctx.log.error(
                    "Capture engine entered fatal state; initiating CoordinatedShutdown capture={}",
                    cid,
                    err)
                }
                timers.cancel(HealthWatchTimerKey)
                CoordinatedShutdown(ctx.system).run(FatalCaptureExitReason)
                Behaviors.stopped
              } else {
                Behaviors.same
              }
          }
        } catch {
          case NonFatal(err) =>
            readyPromise.tryFailure(err)
            Behaviors.stopped
        }
      }
    }
}
