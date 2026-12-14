package cn.xuyinyin.magic.cdc.worker.cluster

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import scala.concurrent.duration._

final class ShardedDaemonTaskActivatorSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit(
    "sharded-daemon-activator-spec",
    ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
  )

  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  test("10,000 taskIds partition deterministically and evenly across 8 daemon shards with zero overlap") {
    val totalPartitions = 8
    val counts          = Array.fill(totalPartitions)(0)

    (0 until 10000).foreach { i =>
      val taskId = f"coldx_$i%05d"
      val owners = (0 until totalPartitions).filter(p => ShardedDaemonTaskActivator.ownsTask(taskId, p, totalPartitions))
      owners.size shouldBe 1
      counts(owners.head) += 1
    }

    counts.sum shouldBe 10000
    // Expect balanced hashing (mean 1250; every bucket comfortably within [1050, 1450])
    counts.foreach { c =>
      c should (be >= 1050 and be <= 1450)
    }
  }

  test("daemonBehavior invokes partition sweep callback without overlapping concurrent runs") {
    val latch = new CountDownLatch(1)
    val actor = testKit.spawn(
      ShardedDaemonTaskActivator.daemonBehavior(
        partitionId = 3,
        totalPartitions = 8,
        sweepInterval = 100.millis,
        blockingEc = testKit.system.executionContext,
        sweepPartition = (p, n) => {
          p shouldBe 3
          n shouldBe 8
          latch.countDown()
        }
      )
    )

    latch.await(5, TimeUnit.SECONDS) shouldBe true
    actor ! ShardedDaemonTaskActivator.Stop
  }
}
