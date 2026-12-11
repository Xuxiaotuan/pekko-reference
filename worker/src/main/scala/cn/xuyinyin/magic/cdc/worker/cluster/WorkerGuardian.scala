package cn.xuyinyin.magic.cdc.worker.cluster

import cn.xuyinyin.magic.cdc.cluster.ddata.{
  CdcClusterStateCache,
  CdcNodeTelemetryActor,
  CdcQosStateCache,
  CdcSnapshotSlotCounter
}
import cn.xuyinyin.magic.cdc.model.CdcMetrics
import cn.xuyinyin.magic.cdc.config.CdcPlatformSettings
import cn.xuyinyin.magic.cdc.control.CdcClusterTelemetryStore
import cn.xuyinyin.magic.cdc.worker.kernel.CdcBootstrapKernel
import cn.xuyinyin.magic.cdc.worker.sink.mysql.LedgerRetentionTick
import cn.xuyinyin.magic.cdc.worker.stream.{ShardedCdcWorkerService, SnapshotChunkWorker, TableCdcSharding}

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, SupervisorStrategy}
import org.apache.pekko.cluster.typed.{Cluster, ClusterSingleton, ClusterSingletonSettings, SingletonActor}
import org.apache.pekko.management.cluster.bootstrap.ClusterBootstrap
import org.apache.pekko.management.scaladsl.PekkoManagement

import scala.concurrent.{Future, Promise, blocking}
import scala.concurrent.duration._
import scala.util.control.NonFatal

/**
 * Root User Guardian (`/user`) for `pekko-cdc-worker` pods.
 *
 * Modeled directly after `Prism-Pekko`'s `PrismGuardian` + `PumpGuardian`, making the entire
 * Worker Actor Supervision Tree legible at a single glance (zero `Behaviors.empty`, zero ad-hoc
 * `systemActorOf`, zero raw Java `ScheduledExecutorService` telemetry threads):
 *
 * {{{
 *   /user (WorkerGuardian)
 *     +-- ClusterStateCache          (Pekko DData LWWMap[NodeId, CdcNodeHeartbeat])
 *     +-- SnapshotSlotCounter        (Pekko DData PNCounter("pekko-cdc-global-snapshot-slots"))
 *     +-- NodeTelemetryActor         (Behaviors.withTimers -> 2s Gossip CRDT pulse)
 *     +-- JournalGuardian            (Supervised child spawner for EventSourced BootstrapJournal)
 *     +-- SnapshotChunkWorkerPool    (Routers.pool(4) + Receptionist.Register(SnapshotChunkWorker.Key))
 *     +-- SnapshotChunkGroupRouter   (Routers.group(SnapshotChunkWorker.Key).withRoundRobinRouting)
 *     +-- TableCdcSharding           (ShardRegion[TableActor] · role=worker · 30m Passivate)
 *     +-- ShardedTaskActivator       (ClusterSingleton · periodic active-catalog reconciler)
 * }}}
 */
object WorkerGuardian {

  sealed trait Command
  final case class GetNodeRoles(replyTo: ActorRef[Set[String]])   extends Command
  final case class GetRuntimeRefs(replyTo: ActorRef[RuntimeRefs]) extends Command

  final case class RuntimeRefs(
      journalGuardian: ActorRef[JournalGuardian.Command],
      chunkWorkerPool: ActorRef[SnapshotChunkWorker.Command],
      chunkGroupRouter: ActorRef[SnapshotChunkWorker.Command],
      stateCacheOpt: Option[ActorRef[CdcClusterStateCache.Command]],
      slotCounterOpt: Option[ActorRef[CdcSnapshotSlotCounter.Command]])

  sealed private trait ReconcilerCommand
  private case object ReconcileActiveTasksTick extends ReconcilerCommand

  def apply(
      clusterActive: Boolean,
      bootstrapEnabled: Boolean,
      nodeId: String,
      nodeAddress: String,
      numShards: Int,
      settings: CdcPlatformSettings,
      telemetryStore: CdcClusterTelemetryStore,
      buildServices: ActorSystem[Nothing] => (CdcBootstrapKernel, ShardedCdcWorkerService),
      readyPromise: Promise[ShardedCdcWorkerService]): Behavior[Command] =
    Behaviors.setup { ctx =>
      try {
        val (kernel, workerService) = buildServices(ctx.system)

        // 1. Supervised Journal & Snapshot Chunk Worker Pool + Declarative Group Router
        val journalGuardian = ctx.spawn(JournalGuardian(), "JournalGuardian")

        val chunkPoolSize = math.max(2, math.min(settings.limits.snapshotSteps * 2, 8))
        val chunkWorkerPool = ctx.spawn(
          SnapshotChunkWorker.poolBehavior(chunkPoolSize, workerService.executeSnapshotChunkLocal),
          "SnapshotChunkWorkerPool"
        )
        val chunkGroupRouter = ctx.spawn(
          SnapshotChunkWorker.groupRouterBehavior(),
          "SnapshotChunkGroupRouter"
        )

        val (stateCacheOpt, slotCounterOpt, selfRoles) =
          if (clusterActive) {
            PekkoManagement(ctx.system).start()
            if (bootstrapEnabled) {
              ClusterBootstrap(ctx.system).start()
            }
            val roles = Cluster(ctx.system).selfMember.roles
            ctx.log.info(
              "WorkerGuardian launching cluster supervision tree nodeId={} address={} roles={}",
              nodeId,
              nodeAddress,
              roles.mkString(","))

            // 2. Pekko Distributed Data CRDTs (LWWMap live telemetry + PNCounter global snapshot slots)
            val ddataReadView = new CdcClusterStateCache.LocalReadView
            telemetryStore.bindLiveNodesProvider(now => ddataReadView.activeNodes(now))
            val stateCache  = ctx.spawn(CdcClusterStateCache(ddataReadView), "ClusterStateCache")
            val slotCounter = ctx.spawn(CdcSnapshotSlotCounter(), "SnapshotSlotCounter")
            ctx.spawn(CdcQosStateCache(), "QosStateCache")

            kernel.bindGuardianRefs(journalGuardian, chunkGroupRouter, slotCounter)

            // 3. Sharded TableActor Entity Region (role = "worker", configurable idle passivation)
            val sysCfg = ctx.system.settings.config
            val configuredPassivateAfter = {
              val candidates = Seq(
                "pekko.cdc.cdc-platform.idle-passivate-after",
                "pekko.cluster.sharding.passivate-idle-entity-after",
                "pekko.cluster.sharding.passivation.default-idle-strategy.idle-entity.timeout"
              )
              candidates
                .collectFirst {
                  case p if sysCfg.hasPath(p) =>
                    val millis = sysCfg.getDuration(p).toMillis
                    if (millis > 0L) Some(millis.millis) else None
                }
                .flatten
                .orElse(Some(30.minutes))
            }
            TableCdcSharding.init(
              system = ctx.system,
              graphForTable = workerService.buildTableGraph,
              idlePassivateAfter = configuredPassivateAfter,
              snapshotForTable = taskId => Some(() => workerService.runTableBootstrap(taskId)),
              autoRecoverOnPush = taskId => Some(() => workerService.canAutoRecoverOnPush(taskId)),
              role = Some("worker"),
              onTransientRetry = workerService.recordTransientRetry,
              onPermanentPause = workerService.recordPermanentPause
            )

            // 4. ClusterSingleton Active-Task Reconciler (oldest worker pod)
            val activatorBehavior: Behavior[ReconcilerCommand] =
              Behaviors
                .supervise[ReconcilerCommand] {
                  Behaviors.setup { actCtx =>
                    val reconcileInFlight = new java.util.concurrent.atomic.AtomicBoolean(false)
                    val reconcileSkips    = new java.util.concurrent.atomic.AtomicLong(0L)
                    Behaviors.withTimers { timers =>
                      timers.startSingleTimer("initial-reconcile", ReconcileActiveTasksTick, 12.seconds)
                      timers.startTimerAtFixedRate("periodic-reconcile", ReconcileActiveTasksTick, 30.seconds)
                      Behaviors.receiveMessage { case ReconcileActiveTasksTick =>
                        // One pass at a time.
                        //
                        // The tick is fixed-rate, so a pass that outlives its interval used to be *overlapped*: the
                        // next tick started another full sweep on the same blocking pool while the previous one was
                        // still running. Measured shape: `runningForMs=13998 droppedSoFar=51` - a pass that could not
                        // finish inside the interval, squeezed by the passes behind it. Nothing in the logs said
                        // "skipped", because the skip did not exist.
                        //
                        // Skipping is reported rather than silent, for the same reason every other swallowed failure
                        // in this codebase is now counted: a slower-than-expected sweep is a real signal.
                        if (reconcileInFlight.compareAndSet(false, true)) {
                          Future(blocking {
                            try workerService.reconcileRunningTasks(actCtx.log)
                            finally reconcileInFlight.set(false)
                          })(kernel.blockingEc)
                        } else {
                          reconcileSkips.incrementAndGet()
                          CdcMetrics.recordReconcileSkip()
                          actCtx.log.warn(
                            "ShardedTaskActivator pass still running after {}s; skipped this tick (skips={}). " +
                              "A sustained skip means the sweep is no longer bounded by the catalog query alone.",
                            Long.box(30L),
                            Long.box(reconcileSkips.get()))
                        }
                        // Ledger retention must not depend on traffic: on the apply path it only ran
                        // while rows were arriving, so an idle deployment kept hours of ledger rows at a
                        // 60-minute retention setting.
                        LedgerRetentionTick.run(settings, kernel.blockingEc)
                        Behaviors.same
                      }
                    }
                  }
                }
                .onFailure(SupervisorStrategy.restartWithBackoff(2.seconds, 30.seconds, 0.2))

            ClusterSingleton(ctx.system).init(
              SingletonActor(activatorBehavior, "pekko-cdc-sharded-activator")
                .withSettings(ClusterSingletonSettings(ctx.system).withRole("worker"))
            )

            // 5. Actor-based Node Telemetry Reporter (zero Java ScheduledExecutorService)
            ctx.spawn(
              CdcNodeTelemetryActor(
                nodeId = nodeId,
                role = "worker",
                address = nodeAddress,
                stateCache = stateCache,
                durableStoreOpt = Some(telemetryStore),
                activeEntitiesFn = () => workerService.activeLocalEntityCount,
                hostedShardsFn =
                  () => workerService.activeLocalEntityIds.map(id => math.abs(id.hashCode % numShards)).distinct.size,
                activeEntityIdsFn = () => workerService.activeLocalEntityIds
              ),
              "NodeTelemetryActor"
            )

            (Some(stateCache), Some(slotCounter), roles)
          } else {
            ctx.log.info("WorkerGuardian launched in local standalone mode nodeId={}", nodeId)
            (None, None, Set.empty[String])
          }

        readyPromise.trySuccess(workerService)
        val refs = RuntimeRefs(journalGuardian, chunkWorkerPool, chunkGroupRouter, stateCacheOpt, slotCounterOpt)

        Behaviors.receiveMessage {
          case GetNodeRoles(replyTo) =>
            replyTo ! selfRoles
            Behaviors.same

          case GetRuntimeRefs(replyTo) =>
            replyTo ! refs
            Behaviors.same
        }
      } catch {
        case NonFatal(err) =>
          readyPromise.tryFailure(err)
          Behaviors.stopped
      }
    }
}
