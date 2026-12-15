package cn.xuyinyin.magic.cdc.cluster.ddata

import cn.xuyinyin.magic.cdc.config.CdcNodeHeartbeat
import cn.xuyinyin.magic.cdc.model.CdcMetrics

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, Behavior, PostStop, SupervisorStrategy}

import java.lang.management.ManagementFactory
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Durable heartbeat persistence sink decoupling [[CdcNodeTelemetryActor]] (in `common`) from
 * JDBC storage implementations (`CdcClusterTelemetryStore` in `storage`).
 */
trait CdcNodeTelemetrySink {
  def upsertHeartbeat(hb: CdcNodeHeartbeat): Unit
  def removeNode(nodeId: String): Unit
  def pruneStaleNodes(cutoffMillis: Long): Int
}

/**
 * Pure Pekko Typed Actor (`Behaviors.withTimers`) pulsing local JVM & Actor telemetry into
 * [[CdcClusterStateCache]] (`LWWMap` CRDT), eliminating raw Java `ScheduledExecutorService`
 * threads and replacing 2-second SQL heartbeat polling with Pekko Gossip replication.
 */
object CdcNodeTelemetryActor {

  sealed trait Command
  private case object PulseTick extends Command

  private case object PulseTimerKey

  def sampleHeartbeat(
      nodeId: String,
      role: String,
      address: String,
      startedAt: Long,
      nowMillis: Long,
      activeEntitiesFn: () => Int,
      hostedShardsFn: () => Int,
      activeEntityIdsFn: () => Vector[String],
      incarnationFn: () => String,
      countersFn: () => CdcMetrics.NodeCounterSnapshot = () => CdcMetrics.snapshotCounters()): CdcNodeHeartbeat = {
    val rt       = Runtime.getRuntime
    val heapUsed = math.max(0L, rt.totalMemory() - rt.freeMemory())
    val heapMax  = math.max(heapUsed, rt.maxMemory())
    val cores    = math.max(1, rt.availableProcessors())
    val nonHeap  = Try(math.max(0L, ManagementFactory.getMemoryMXBean.getNonHeapMemoryUsage.getUsed)).getOrElse(0L)
    val threads  = Try(math.max(1, ManagementFactory.getThreadMXBean.getThreadCount)).getOrElse(1)
    val gcBeans  = Try(ManagementFactory.getGarbageCollectorMXBeans.asScala.toVector).getOrElse(Vector.empty)
    val gcCount  = gcBeans.map(b => math.max(0L, b.getCollectionCount)).sum
    val gcTimeMs = gcBeans.map(b => math.max(0L, b.getCollectionTime)).sum
    val snap     = countersFn()
    val ids      = Try(activeEntityIdsFn().take(256)).getOrElse(Vector.empty)

    CdcNodeHeartbeat(
      nodeId = nodeId,
      role = role,
      address = address,
      startedAt = startedAt,
      updatedAt = nowMillis,
      heapUsedBytes = heapUsed,
      heapMaxBytes = heapMax,
      cpuCores = cores,
      activeEntities = math.max(0, Try(activeEntitiesFn()).getOrElse(0)),
      rowsAppliedTotal = snap.rowsAppliedTotal,
      snapshotRowsTotal = snap.snapshotRowsTotal,
      directPushBatchesTotal = snap.directPushBatchesTotal,
      logPollBatchesTotal = snap.logPollBatchesTotal,
      journalWritesCoalesced = snap.journalWritesCoalesced,
      transientRetriesTotal = snap.transientRetriesTotal,
      onlineDdlEvolutionsTotal = snap.onlineDdlEvolutionsTotal,
      quotaEvictionsTotal = snap.quotaEvictionsTotal,
      partitionsDroppedTotal = snap.partitionsDroppedTotal,
      controlFramesArchivedTotal = snap.controlFramesArchivedTotal,
      sinkCommitCount = snap.sinkCommitCount,
      nonHeapUsedBytes = nonHeap,
      liveThreads = threads,
      gcCount = gcCount,
      gcTimeMs = gcTimeMs,
      hostedShards = math.max(0, Try(hostedShardsFn()).getOrElse(0)),
      incarnation = Try(incarnationFn()).getOrElse(""),
      activeEntityIds = ids,
      captureGroupsAppendedTotal = snap.captureGroupsAppendedTotal,
      captureGcFreedBytesTotal = snap.captureGcFreedBytesTotal,
      sinkP50Ms = snap.sinkP50Ms,
      sinkP95Ms = snap.sinkP95Ms,
      sinkP99Ms = snap.sinkP99Ms
    )
  }

  def apply(
      nodeId: String,
      role: String,
      address: String,
      stateCache: ActorRef[CdcClusterStateCache.Command],
      durableStoreOpt: Option[CdcNodeTelemetrySink] = None,
      activeEntitiesFn: () => Int = () => 0,
      hostedShardsFn: () => Int = () => 0,
      activeEntityIdsFn: () => Vector[String] = () => Vector.empty,
      incarnationFn: () => String = () => "",
      pulseInterval: FiniteDuration = 2.seconds,
      onHeartbeat: CdcNodeHeartbeat => Unit = _ => ()): Behavior[Command] =
    Behaviors
      .supervise[Command] {
        Behaviors.setup { ctx =>
          Behaviors.withTimers { timers =>
            val startedAt                     = System.currentTimeMillis()
            implicit val ec: ExecutionContext = ctx.executionContext
            timers.startTimerAtFixedRate(PulseTimerKey, PulseTick, pulseInterval)

            def emitPulse(tickIndex: Long): Unit = {
              val now = System.currentTimeMillis()
              val hb = sampleHeartbeat(
                nodeId = nodeId,
                role = role,
                address = address,
                startedAt = startedAt,
                nowMillis = now,
                activeEntitiesFn = activeEntitiesFn,
                hostedShardsFn = hostedShardsFn,
                activeEntityIdsFn = activeEntityIdsFn,
                incarnationFn = incarnationFn
              )
              stateCache ! CdcClusterStateCache.UpsertNode(hb)
              try onHeartbeat(hb)
              catch { case NonFatal(_) => () } // swallowed: optional hot-shard telemetry observer; heartbeat gossip already succeeded

              // Persist coarse low-frequency durable checkpoint every 15 pulses (~30s) for cold audit only
              if (tickIndex % 15L == 0L) {
                durableStoreOpt.foreach { store =>
                  Future(blocking {
                    try {
                      store.upsertHeartbeat(hb)
                      if (role == "capture") store.pruneStaleNodes(now - 90000L)
                    } catch { case NonFatal(_) => () } // swallowed: node heartbeat telemetry only; a missed beat shows up as staleness in the cluster view
                  })
                }
              }
            }

            emitPulse(0L)

            def running(tickIndex: Long): Behavior[Command] =
              Behaviors
                .receiveMessage[Command] { case PulseTick =>
                  emitPulse(tickIndex)
                  running(tickIndex + 1L)
                }
                .receiveSignal { case (_, PostStop) =>
                  stateCache ! CdcClusterStateCache.RemoveNode(nodeId)
                  durableStoreOpt.foreach(s => Future(blocking(s.removeNode(nodeId))))
                  Behaviors.same
                }

            running(1L)
          }
        }
      }
      .onFailure(SupervisorStrategy.restartWithBackoff(1.second, 15.seconds, 0.2))
}
