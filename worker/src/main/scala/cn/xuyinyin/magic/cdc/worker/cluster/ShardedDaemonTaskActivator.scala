package cn.xuyinyin.magic.cdc.worker.cluster

import org.apache.pekko.actor.typed.{ActorSystem, Behavior, SupervisorStrategy}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.ClusterShardingSettings
import org.apache.pekko.cluster.sharding.typed.scaladsl.ShardedDaemonProcess

import cn.xuyinyin.magic.cdc.control.CdcTaskStore

import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.control.NonFatal

/**
 * Horizontally scalable catalog activator built on Pekko `ShardedDaemonProcess` (RFC-001 Track A).
 *
 * Replaces the single-node `ClusterSingleton` reconciler with `N` sharded daemon instances
 * automatically distributed across `role = "worker"` pods. Each daemon shard `i in [0, N)` owns
 * tasks where `floorMod(MurmurHash3.stringHash(taskId), N) == i`, enabling linear catalog sweep
 * scaling to 100k+ tables with automatic failover on Worker pod loss.
 */
object ShardedDaemonTaskActivator {

  sealed trait Command
  private case object SweepTick extends Command
  case object Stop              extends Command

  val DaemonName: String = "cdc-task-activator-daemon"

  /** Deterministic, balanced partition assignment backed by fixed logical buckets (`CdcTaskStore.ActivationBucketCount`). */
  def partitionOf(taskId: String, totalPartitions: Int): Int = {
    require(totalPartitions > 0, "totalPartitions must be positive")
    Math.floorMod(CdcTaskStore.activationBucketOf(taskId), totalPartitions)
  }

  def ownsTask(taskId: String, partitionId: Int, totalPartitions: Int): Boolean =
    partitionOf(taskId, totalPartitions) == partitionId

  def bucketsFor(partitionId: Int, totalPartitions: Int): Vector[Int] =
    CdcTaskStore.bucketsForPartition(partitionId, totalPartitions)

  /** Initializes `numberOfPartitions` supervised daemon actors distributed across Worker nodes. */
  def init(
      system: ActorSystem[_],
      numberOfPartitions: Int,
      sweepInterval: FiniteDuration,
      blockingEc: ExecutionContext,
      sweepPartition: (Int, Int) => Unit,
      role: String = "worker"): Unit = {
    require(numberOfPartitions >= 1 && numberOfPartitions <= 64, "numberOfPartitions must be in [1, 64]")
    val shardingSettings = ClusterShardingSettings(system).withRole(role)
    ShardedDaemonProcess(system).init(
      name = DaemonName,
      numberOfInstances = numberOfPartitions,
      behaviorFactory = partitionId =>
        daemonBehavior(partitionId, numberOfPartitions, sweepInterval, blockingEc, sweepPartition),
      settings = org.apache.pekko.cluster.sharding.typed.ShardedDaemonProcessSettings(system)
        .withShardingSettings(shardingSettings),
      stopMessage = Some(Stop)
    )
  }

  private[cluster] def daemonBehavior(
      partitionId: Int,
      totalPartitions: Int,
      sweepInterval: FiniteDuration,
      blockingEc: ExecutionContext,
      sweepPartition: (Int, Int) => Unit): Behavior[Command] =
    Behaviors
      .supervise[Command] {
        Behaviors.setup { ctx =>
          val gate  = new ActivatorSweepGate
          val skips = new AtomicLong(0L)
          Behaviors.withTimers { timers =>
            timers.startSingleTimer("initial-daemon-sweep", SweepTick, 2.seconds)
            timers.startTimerAtFixedRate("periodic-daemon-sweep", SweepTick, sweepInterval)
            Behaviors.receiveMessage {
              case Stop =>
                Behaviors.stopped
              case SweepTick =>
                val scheduled = gate.trySchedule(blockingEc) {
                  try sweepPartition(partitionId, totalPartitions)
                  catch {
                    case NonFatal(error) =>
                      ctx.log.warn(
                        "ShardedDaemonTaskActivator partition={}/{} sweep failed: {}",
                        partitionId,
                        totalPartitions,
                        error.getMessage)
                  }
                }
                if (!scheduled) {
                  val skipped = skips.incrementAndGet()
                  if (skipped == 1L || skipped % 30L == 0L) {
                    ctx.log.debug(
                      "ShardedDaemonTaskActivator partition={}/{} skipped overlapping tick totalSkipped={}",
                      partitionId,
                      totalPartitions,
                      skipped)
                  }
                }
                Behaviors.same
            }
          }
        }
      }
      .onFailure[Exception](SupervisorStrategy.restartWithBackoff(2.seconds, 30.seconds, 0.2))
}
