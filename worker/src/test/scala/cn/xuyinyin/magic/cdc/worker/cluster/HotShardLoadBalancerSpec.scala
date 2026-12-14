package cn.xuyinyin.magic.cdc.worker.cluster

import cn.xuyinyin.magic.cdc.worker.cluster.HotShardLoadBalancer._

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.CopyOnWriteArrayList
import scala.concurrent.duration._

final class HotShardLoadBalancerSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit(
    "hot-shard-rebalancer-spec",
    ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
  )

  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  test("enforces imbalance threshold, skips bootstrapping shards, avoids overshoot, and caps migrations per cycle") {
    val now = 100000L
    val w1 = NodeShardLoadSnapshot(
      nodeAddress = "pekko://sys@worker-1:2551",
      totalRowsPerSec = 5000.0,
      blockingQueueDepth = 8,
      hotShards = Vector(
        ShardLoadMetric("shard-boot", rowsPerSec = 1800.0, avgApplyMs = 10.0, bootstrapping = true),  // skip: bootstrapping
        ShardLoadMetric("shard-giant", rowsPerSec = 4200.0, avgApplyMs = 15.0, bootstrapping = false), // skip: would overshoot
        ShardLoadMetric("shard-hot-1", rowsPerSec = 1500.0, avgApplyMs = 8.0, bootstrapping = false),  // pick #1
        ShardLoadMetric("shard-hot-2", rowsPerSec = 900.0, avgApplyMs = 6.0, bootstrapping = false),   // pick #2
        ShardLoadMetric("shard-hot-3", rowsPerSec = 600.0, avgApplyMs = 4.0, bootstrapping = false)    // capped by max=2
      ),
      reportedAtMs = now
    )
    val w2 = NodeShardLoadSnapshot(
      nodeAddress = "pekko://sys@worker-2:2551",
      totalRowsPerSec = 200.0,
      blockingQueueDepth = 0,
      hotShards = Vector(ShardLoadMetric("shard-cold", rowsPerSec = 200.0, avgApplyMs = 2.0, bootstrapping = false)),
      reportedAtMs = now
    )

    val planned = planMigrations(Vector(w1, w2), cooldownUntilMs = Map.empty, nowMs = now)
    planned.map(_.shardId) shouldBe Vector("shard-hot-1", "shard-hot-2")
    planned.forall(m => m.fromNode == w1.nodeAddress && m.toNode == w2.nodeAddress) shouldBe true
  }

  test("cooldown lock prevents ping-pong oscillation across consecutive evaluation cycles") {
    val applied = new CopyOnWriteArrayList[PlannedMigration]()
    val policy  = RebalancePolicy(cooldownMs = 120000L, maxMigrationsPerCycle = 1)
    val actor   = testKit.spawn(HotShardLoadBalancer(policy, evaluateInterval = Duration.Zero, m => { applied.add(m); () }))
    val probe   = testKit.createTestProbe[Vector[PlannedMigration]]()

    val t0 = 500000L
    actor ! ReportNodeLoad(
      NodeShardLoadSnapshot(
        "pekko://sys@worker-1:2551",
        3000.0,
        4,
        Vector(ShardLoadMetric("shard-42", 1200.0, 5.0, bootstrapping = false)),
        t0
      )
    )
    actor ! ReportNodeLoad(
      NodeShardLoadSnapshot("pekko://sys@worker-2:2551", 100.0, 0, Vector.empty, t0)
    )

    // First cycle migrates shard-42 from worker-1 -> worker-2
    actor ! TriggerEvaluate(t0, Some(probe.ref))
    probe.receiveMessage().map(_.shardId) shouldBe Vector("shard-42")

    // 30s later (< 120s cooldown), even if worker-2 now looks heavier, shard-42 MUST NOT bounce back!
    val t1 = t0 + 30000L
    actor ! ReportNodeLoad(
      NodeShardLoadSnapshot(
        "pekko://sys@worker-2:2551",
        3000.0,
        4,
        Vector(ShardLoadMetric("shard-42", 1200.0, 5.0, bootstrapping = false)),
        t1
      )
    )
    actor ! ReportNodeLoad(
      NodeShardLoadSnapshot("pekko://sys@worker-1:2551", 100.0, 0, Vector.empty, t1)
    )
    actor ! TriggerEvaluate(t1, Some(probe.ref))
    probe.receiveMessage() shouldBe empty

    // After 120s cooldown expires, shard-42 becomes eligible again
    val t2 = t0 + 125000L
    actor ! ReportNodeLoad(
      NodeShardLoadSnapshot(
        "pekko://sys@worker-2:2551",
        3000.0,
        4,
        Vector(ShardLoadMetric("shard-42", 1200.0, 5.0, bootstrapping = false)),
        t2
      )
    )
    actor ! ReportNodeLoad(
      NodeShardLoadSnapshot("pekko://sys@worker-1:2551", 100.0, 0, Vector.empty, t2)
    )
    actor ! TriggerEvaluate(t2, Some(probe.ref))
    probe.receiveMessage().map(_.shardId) shouldBe Vector("shard-42")
    applied.size() shouldBe 2
  }
}
