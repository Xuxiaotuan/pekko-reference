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
import cn.xuyinyin.magic.cdc.worker.stream.{
  ShardedCdcWorkerService,
  SnapshotChunkWorker,
  SnapshotWorkPullingCoordinator,
  TableCdcSharding
}

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, SupervisorStrategy}
import org.apache.pekko.cluster.sharding.external.ExternalShardAllocation
import org.apache.pekko.cluster.typed.{Cluster, ClusterSingleton, ClusterSingletonSettings, SingletonActor}
import org.apache.pekko.management.cluster.bootstrap.ClusterBootstrap
import org.apache.pekko.management.scaladsl.PekkoManagement

import scala.concurrent.{Promise, blocking}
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

        val rootCfg = ctx.system.settings.config
        val useDurableStateJournal =
          rootCfg.hasPath("pekko.cdc.journal.backend") &&
            rootCfg.getString("pekko.cdc.journal.backend").equalsIgnoreCase("durable-state")
        val useWorkPullingProducer =
          rootCfg.hasPath("pekko.cdc.snapshot.work-pulling") &&
            rootCfg.getBoolean("pekko.cdc.snapshot.work-pulling")

        // 1. Supervised Journal & Snapshot Chunk Worker Pool + Declarative Group Router
        val journalGuardian = ctx.spawn(JournalGuardian(useDurableStateJournal), "JournalGuardian")

        val chunkPoolSize = math.max(2, math.min(settings.limits.snapshotSteps * 2, 8))
        val chunkWorkerPool = ctx.spawn(
          SnapshotChunkWorker.poolBehavior(chunkPoolSize, workerService.executeSnapshotChunkLocal),
          "SnapshotChunkWorkerPool"
        )
        val chunkGroupRouter = ctx.spawn(
          SnapshotChunkWorker.groupRouterBehavior(),
          "SnapshotChunkGroupRouter"
        )
        ctx.spawn(
          SnapshotWorkPullingCoordinator.consumerBehavior(
            workerId = nodeId.replaceAll("[^A-Za-z0-9_-]", "_"),
            key = SnapshotWorkPullingCoordinator.serviceKey("default"),
            executeChunk = work =>
              workerService.executeSnapshotChunkLocal(
                work.taskId,
                work.windowId,
                work.rangeIndex,
                work.lower,
                work.upper,
                work.pageRows),
            blockingEc = kernel.blockingEc
          ),
          "SnapshotWorkPullingConsumer"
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
            val useExternalAllocation =
              sysCfg.hasPath("pekko.cdc.sharding.external-allocation") &&
                sysCfg.getBoolean("pekko.cdc.sharding.external-allocation")
            val daemonPartitions =
              if (sysCfg.hasPath("pekko.cdc.activator.daemon-partitions"))
                math.max(1, sysCfg.getInt("pekko.cdc.activator.daemon-partitions"))
              else 1
            ctx.log.info(
              "WorkerGuardian v2 switches: externalAllocation={} daemonPartitions={} workPullingProducer={} journalBackend={}",
              Boolean.box(useExternalAllocation),
              Int.box(daemonPartitions),
              Boolean.box(useWorkPullingProducer),
              if (useDurableStateJournal) "durable-state" else "event-sourced")

            TableCdcSharding.init(
              system = ctx.system,
              graphForTable = workerService.buildTableGraph,
              asyncGraphForTable = Some(workerService.buildTableGraphAsync),
              idlePassivateAfter = configuredPassivateAfter,
              cooperativeSnapshot = Some((id, handingOff) => workerService.runTableBootstrap(id, handingOff)),
              autoRecoverOnPush = taskId => Some(() => workerService.canAutoRecoverOnPush(taskId)),
              graphEc = Some(kernel.activationEc),
              role = Some("worker"),
              onTransientRetry = workerService.recordTransientRetry,
              onPermanentPause = workerService.recordPermanentPause,
              useExternalAllocation = useExternalAllocation
            )

            // 4. Active-Task Reconciler: ShardedDaemonProcess (when daemonPartitions > 1) or ClusterSingleton
            if (daemonPartitions > 1) {
              val daemonLog = ctx.log
              ShardedDaemonTaskActivator.init(
                system = ctx.system,
                numberOfPartitions = daemonPartitions,
                sweepInterval = 1.second,
                blockingEc = kernel.blockingEc,
                sweepPartition = { (partitionId, totalPartitions) =>
                  blocking(workerService.reconcileRunningTasks(daemonLog, Some(partitionId -> totalPartitions)))
                  if (partitionId == 0) {
                    LedgerRetentionTick.run(settings, kernel.blockingEc)
                  }
                }
              )
            } else {
              val activatorBehavior: Behavior[ReconcilerCommand] =
                Behaviors
                  .supervise[ReconcilerCommand] {
                    Behaviors.setup { actCtx =>
                      val reconcileGate  = new ActivatorSweepGate
                      val reconcileSkips = new java.util.concurrent.atomic.AtomicLong(0L)
                      Behaviors.withTimers { timers =>
                        timers.startSingleTimer("initial-reconcile", ReconcileActiveTasksTick, 2.seconds)
                        // The gate serializes queries. WakeWindow bounds outstanding asks across ticks.
                        timers.startTimerAtFixedRate("periodic-reconcile", ReconcileActiveTasksTick, 1.second)
                        Behaviors.receiveMessage { case ReconcileActiveTasksTick =>
                          val log = actCtx.log
                          if (!reconcileGate.trySchedule(kernel.blockingEc) {
                            blocking(workerService.reconcileRunningTasks(log))
                          }) {
                            reconcileSkips.incrementAndGet()
                            CdcMetrics.recordReconcileSkip()
                            actCtx.log.warn(
                              "ShardedTaskActivator previous pass still running; skipped this tick (skips={}). " +
                                "A sustained skip means the sweep is no longer bounded by the catalog query alone.",
                              Long.box(reconcileSkips.get()))
                          }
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
            }

            // 4b. Throughput-Aware Hot-Shard Load Balancer ClusterSingleton (Track B-1)
            val hotShardLbOpt: Option[ActorRef[HotShardLoadBalancer.Command]] =
              if (!useExternalAllocation) None
              else {
                val extClient = ExternalShardAllocation(ctx.system).clientFor(TableCdcSharding.TypeKey.name)
                val lb = ClusterSingleton(ctx.system).init(
                  SingletonActor(
                    HotShardLoadBalancer(
                      policy = HotShardLoadBalancer.RebalancePolicy(),
                      evaluateInterval = 15.seconds,
                      applyMigration = m => {
                        extClient.updateShardLocation(m.shardId, HotShardLoadBalancer.parseAddress(m.toNode))
                        ()
                      }
                    ),
                    "pekko-cdc-hot-shard-load-balancer"
                  ).withSettings(ClusterSingletonSettings(ctx.system).withRole("worker"))
                )
                Some(lb)
              }

            // 5. Actor-based Node Telemetry Reporter (zero Java ScheduledExecutorService)
            val selfClusterAddr = Cluster(ctx.system).selfMember.address.toString
            var prevRowsTotal   = 0L
            var prevPulseMs     = System.currentTimeMillis()
            val onTelemetryPulse: cn.xuyinyin.magic.cdc.config.CdcNodeHeartbeat => Unit = hb =>
              hotShardLbOpt.foreach { lb =>
                val dtSec = math.max(0.5, (hb.updatedAt - prevPulseMs).toDouble / 1000.0)
                val rps   = math.max(0.0, (hb.rowsAppliedTotal - prevRowsTotal).toDouble / dtSec)
                prevRowsTotal = hb.rowsAppliedTotal
                prevPulseMs = hb.updatedAt
                val shardBuckets = workerService.activeLocalEntityIds.groupBy(id => math.abs(id.hashCode % numShards).toString)
                val totalEntities = math.max(1, workerService.activeLocalEntityIds.size)
                val hotShards = shardBuckets.iterator
                  .map { case (shardId, ids) =>
                    val shareRps = rps * (ids.size.toDouble / totalEntities.toDouble)
                    HotShardLoadBalancer.ShardLoadMetric(
                      shardId = shardId,
                      rowsPerSec = shareRps,
                      avgApplyMs = hb.sinkP50Ms,
                      bootstrapping = false)
                  }
                  .toVector
                  .sortBy(-_.rowsPerSec)
                  .take(32)
                lb ! HotShardLoadBalancer.ReportNodeLoad(
                  HotShardLoadBalancer.NodeShardLoadSnapshot(
                    nodeAddress = selfClusterAddr,
                    totalRowsPerSec = rps,
                    blockingQueueDepth = 0,
                    hotShards = hotShards,
                    reportedAtMs = hb.updatedAt
                  )
                )
              }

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
                activeEntityIdsFn = () => workerService.activeLocalEntityIds,
                onHeartbeat = onTelemetryPulse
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
