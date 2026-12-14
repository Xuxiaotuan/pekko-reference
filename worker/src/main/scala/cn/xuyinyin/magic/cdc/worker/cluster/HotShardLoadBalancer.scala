package cn.xuyinyin.magic.cdc.worker.cluster

import cn.xuyinyin.magic.cdc.model.CborSerializable

import org.apache.pekko.actor.Address
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import scala.collection.mutable
import scala.concurrent.duration._

/**
 * Throughput-aware hot-shard online rebalancer for Pekko `ExternalShardAllocationStrategy` (RFC-001 Track B-1).
 *
 * Solves Pareto hot-table skew across Worker pods where static shard-count balancing leaves an overloaded
 * pod hosting multiple hot tables while sibling pods sit idle. Enforces four anti-thrashing guards:
 *   1. Imbalance ratio (`maxLoad / max(1, minLoad) >= minImbalanceRatio`) AND absolute delta (`>= minAbsoluteDeltaRowsPerSec`).
 *   2. Steady-state only (`!shard.bootstrapping`) + anti-overshoot (`targetLoad + shardLoad < sourceLoad - shardLoad * 0.2`).
 *   3. Per-shard cooldown lock (`cooldownMs`, default 120s) eliminating ping-pong oscillations.
 *   4. Per-cycle cap (`maxMigrationsPerCycle`, default 2) bounding cluster stream handoff churn.
 */
object HotShardLoadBalancer {

  final case class ShardLoadMetric(
      shardId: String,
      rowsPerSec: Double,
      avgApplyMs: Double,
      bootstrapping: Boolean)
      extends CborSerializable

  final case class NodeShardLoadSnapshot(
      nodeAddress: String,
      totalRowsPerSec: Double,
      blockingQueueDepth: Int,
      hotShards: Vector[ShardLoadMetric],
      reportedAtMs: Long)
      extends CborSerializable

  final case class PlannedMigration(
      shardId: String,
      fromNode: String,
      toNode: String,
      estimatedRowsPerSec: Double)

  final case class RebalancePolicy(
      minImbalanceRatio: Double = 1.8,
      minAbsoluteDeltaRowsPerSec: Double = 500.0,
      cooldownMs: Long = 120000L,
      maxMigrationsPerCycle: Int = 2,
      snapshotMaxAgeMs: Long = 30000L) {
    require(minImbalanceRatio > 1.0, "minImbalanceRatio must be > 1.0")
    require(minAbsoluteDeltaRowsPerSec >= 0.0, "minAbsoluteDeltaRowsPerSec must be >= 0")
    require(cooldownMs >= 0L, "cooldownMs must be >= 0")
    require(maxMigrationsPerCycle >= 1, "maxMigrationsPerCycle must be >= 1")
  }

  /**
   * Pure deterministic rebalancing planner evaluating the four anti-thrashing guards.
   */
  def planMigrations(
      snapshots: Vector[NodeShardLoadSnapshot],
      cooldownUntilMs: Map[String, Long],
      nowMs: Long,
      policy: RebalancePolicy = RebalancePolicy()): Vector[PlannedMigration] = {
    val live = snapshots.filter(s => (nowMs - s.reportedAtMs) <= policy.snapshotMaxAgeMs)
    if (live.size < 2) Vector.empty
    else {
      val projectedLoad = mutable.HashMap.from(live.map(s => s.nodeAddress -> s.totalRowsPerSec))
      val eligibleByNode = mutable.HashMap.from(
        live.map { s =>
          val candidates = s.hotShards
            .filterNot(_.bootstrapping)
            .filter(_.rowsPerSec > 0.0)
            .filter(m => cooldownUntilMs.getOrElse(m.shardId, 0L) <= nowMs)
            .sortBy(-_.rowsPerSec)
          s.nodeAddress -> mutable.ArrayBuffer.from(candidates)
        }
      )

      val planned = Vector.newBuilder[PlannedMigration]
      var count   = 0
      var keepGoing = true

      while (count < policy.maxMigrationsPerCycle && keepGoing) {
        val (heaviestNode, maxLoad) = projectedLoad.maxBy(_._2)
        val (lightestNode, minLoad) = projectedLoad.minBy(_._2)
        val delta                   = maxLoad - minLoad
        val ratio                   = maxLoad / math.max(1.0, minLoad)

        if (heaviestNode == lightestNode || ratio < policy.minImbalanceRatio || delta < policy.minAbsoluteDeltaRowsPerSec) {
          keepGoing = false
        } else {
          val candidates = eligibleByNode(heaviestNode)
          // Anti-overshoot: choose the hottest eligible shard that will not invert node loads after move.
          val pickedIdx = candidates.indexWhere { s =>
            (minLoad + s.rowsPerSec) < (maxLoad - s.rowsPerSec * 0.2)
          }
          if (pickedIdx < 0) {
            keepGoing = false
          } else {
            val shard = candidates.remove(pickedIdx)
            projectedLoad.update(heaviestNode, math.max(0.0, maxLoad - shard.rowsPerSec))
            projectedLoad.update(lightestNode, minLoad + shard.rowsPerSec)
            planned += PlannedMigration(shard.shardId, heaviestNode, lightestNode, shard.rowsPerSec)
            count += 1
          }
        }
      }
      planned.result()
    }
  }

  sealed trait Command extends CborSerializable
  final case class ReportNodeLoad(snapshot: NodeShardLoadSnapshot) extends Command
  final case class TriggerEvaluate(nowMs: Long, replyTo: Option[ActorRef[Vector[PlannedMigration]]] = None)
      extends Command
  private case object EvaluateTick extends Command

  /**
   * ClusterSingleton coordinator receiving compact per-node shard snapshots and invoking
   * `applyMigration` (wired to `ExternalShardAllocation.clientFor(typeKey).updateShardLocation`).
   */
  def apply(
      policy: RebalancePolicy,
      evaluateInterval: FiniteDuration,
      applyMigration: PlannedMigration => Unit): Behavior[Command] =
    Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        if (evaluateInterval > Duration.Zero) {
          timers.startTimerAtFixedRate("hot-shard-rebalance-eval", EvaluateTick, evaluateInterval)
        }
        val latestSnapshots = mutable.HashMap.empty[String, NodeShardLoadSnapshot]
        val cooldownUntil   = mutable.HashMap.empty[String, Long]

        def runEvaluation(nowMs: Long): Vector[PlannedMigration] = {
          val migrations = planMigrations(latestSnapshots.values.toVector, cooldownUntil.toMap, nowMs, policy)
          migrations.foreach { m =>
            cooldownUntil.update(m.shardId, nowMs + policy.cooldownMs)
            ctx.log.info(
              "HotShardLoadBalancer migrating shard={} from={} to={} estRowsPerSec={}",
              m.shardId,
              m.fromNode,
              m.toNode,
              m.estimatedRowsPerSec)
            applyMigration(m)
          }
          migrations
        }

        Behaviors.receiveMessage {
          case ReportNodeLoad(snap) =>
            latestSnapshots.update(snap.nodeAddress, snap)
            Behaviors.same

          case EvaluateTick =>
            runEvaluation(System.currentTimeMillis())
            Behaviors.same

          case TriggerEvaluate(nowMs, replyTo) =>
            val result = runEvaluation(nowMs)
            replyTo.foreach(_ ! result)
            Behaviors.same
        }
      }
    }

  /** Helper parsing a serialized node address string into a Pekko `Address` for `ExternalShardAllocationClient`. */
  def parseAddress(raw: String): Address = org.apache.pekko.actor.AddressFromURIString.parse(raw)
}
