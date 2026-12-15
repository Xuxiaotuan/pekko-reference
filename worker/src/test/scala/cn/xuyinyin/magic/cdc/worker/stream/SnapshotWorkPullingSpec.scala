package cn.xuyinyin.magic.cdc.worker.stream

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Future
import scala.concurrent.duration._

final class SnapshotWorkPullingSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit(
    "snapshot-work-pulling-spec",
    ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
  )

  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  test("fast worker naturally pulls more chunks than slow worker and retries transient MySQL 1412 locally") {
    val key    = SnapshotWorkPullingCoordinator.serviceKey("speed-test")
    val ec     = testKit.system.executionContext
    val counts = new ConcurrentHashMap[String, AtomicInteger]()
    val flakyOnce = new AtomicInteger(0)

    testKit.spawn(
      SnapshotWorkPullingCoordinator.consumerBehavior(
        workerId = "fast-worker",
        key = key,
        executeChunk = work =>
          Future {
            if (work.rangeIndex == 0L && flakyOnce.compareAndSet(0, 1)) {
              throw new java.sql.SQLException("Table definition has changed, please retry transaction", "HY000", 1412)
            }
            counts.computeIfAbsent("fast-worker", _ => new AtomicInteger(0)).incrementAndGet()
            (s"digest-${work.rangeIndex}", 1000, 1L)
          }(ec),
        blockingEc = ec,
        flowControlWindow = 4
      )
    )

    testKit.spawn(
      SnapshotWorkPullingCoordinator.consumerBehavior(
        workerId = "slow-worker",
        key = key,
        executeChunk = work =>
          Future {
            if (work.rangeIndex == 0L && flakyOnce.compareAndSet(0, 1)) {
              throw new java.sql.SQLException("Table definition has changed, please retry transaction", "HY000", 1412)
            }
            Thread.sleep(60L)
            counts.computeIfAbsent("slow-worker", _ => new AtomicInteger(0)).incrementAndGet()
            (s"digest-${work.rangeIndex}", 1000, 60L)
          }(ec),
        blockingEc = ec,
        flowControlWindow = 4
      )
    )

    val ranges = (0L until 20L).toVector.map(i => ("task-1", s"w_${i}_0", i, None, s"${(i + 1) * 1000}", 1000))
    val probe  = testKit.createTestProbe[SnapshotWorkPullingCoordinator.RunResult]()
    testKit.spawn(
      SnapshotWorkPullingCoordinator.producerBehavior(
        producerId = "p-speed",
        key = key,
        ranges = ranges,
        maxGlobalInFlight = 8,
        replyTo = probe.ref
      )
    )

    val res = probe.receiveMessage(10.seconds)
    res.failed shouldBe empty
    res.completed.map(_.rangeIndex) shouldBe (0L until 20L).toVector
    flakyOnce.get() shouldBe 1
    val fastN = counts.getOrDefault("fast-worker", new AtomicInteger(0)).get()
    val slowN = counts.getOrDefault("slow-worker", new AtomicInteger(0)).get()
    fastN + slowN shouldBe 20
    fastN should be > slowN
  }

  test("killing a consumer mid-flight causes WorkPullingProducerController to redeliver unconfirmed chunks to survivor") {
    val key = SnapshotWorkPullingCoordinator.serviceKey("failover-test")
    val ec  = testKit.system.executionContext

    val dyingWorker = testKit.spawn(
      SnapshotWorkPullingCoordinator.consumerBehavior(
        workerId = "dying-worker",
        key = key,
        executeChunk = _ =>
          Future {
            Thread.sleep(3000L) // Never finishes before we stop it
            ("never", 0, 3000L)
          }(ec),
        blockingEc = ec
      )
    )

    val survivor = testKit.spawn(
      SnapshotWorkPullingCoordinator.consumerBehavior(
        workerId = "survivor-worker",
        key = key,
        executeChunk = work => Future.successful((s"ok-${work.rangeIndex}", 500, 2L)),
        blockingEc = ec
      )
    )

    val ranges = (0L until 6L).toVector.map(i => ("task-2", s"w_${i}_0", i, None, s"${(i + 1) * 500}", 500))
    val probe  = testKit.createTestProbe[SnapshotWorkPullingCoordinator.RunResult]()
    testKit.spawn(
      SnapshotWorkPullingCoordinator.producerBehavior(
        producerId = "p-failover",
        key = key,
        ranges = ranges,
        maxGlobalInFlight = 2,
        replyTo = probe.ref
      )
    )

    // Kill dying-worker right away; Pekko DeathWatch must redeliver any chunk assigned to it
    Thread.sleep(100L)
    testKit.stop(dyingWorker)

    val res = probe.receiveMessage(10.seconds)
    res.failed shouldBe empty
    res.completed.map(_.rangeIndex) shouldBe (0L until 6L).toVector
    res.completed.forall(_.workerId == "survivor-worker") shouldBe true
    testKit.stop(survivor)
  }

  test("executeRangesAsync integrates WorkPullingProducerController into ChunkRange/ChunkSealResult contract") {
    val key = SnapshotWorkPullingCoordinator.serviceKey("exec-ranges-test")
    val ec  = testKit.system.executionContext
    val worker = testKit.spawn(
      SnapshotWorkPullingCoordinator.consumerBehavior(
        workerId = "wp-node-1",
        key = key,
        executeChunk = work => Future.successful((s"dig-${work.rangeIndex}", 250, 5L)),
        blockingEc = ec
      )
    )
    val ranges = (0L until 4L).toVector.map(i =>
      cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.ChunkRange(i, if (i == 0L) None else Some(s"${i * 250}"), s"${(i + 1) * 250}")
    )
    val (sealedChunks, workers) = scala.concurrent.Await.result(
      SnapshotWorkPullingCoordinator.executeRangesAsync(
        system = testKit.system,
        key = key,
        taskId = "task-wp-exec",
        revision = 3L,
        ranges = ranges,
        pageRows = 250,
        maxGlobalInFlight = 2
      ),
      scala.concurrent.duration.Duration(10, "seconds")
    )
    sealedChunks.map(_.range.index) shouldBe Vector(0L, 1L, 2L, 3L)
    sealedChunks.map(_.rowCount).sum shouldBe 1000
    workers shouldBe Set("wp-node-1")
    testKit.stop(worker)
  }
}
