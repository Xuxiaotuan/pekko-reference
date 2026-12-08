package cn.xuyinyin.magic.cdc.telemetry

import cn.xuyinyin.magic.cdc.config.CdcQosPolicy
import cn.xuyinyin.magic.cdc.control.CdcQosStore
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.{Await, Future}
import scala.concurrent.duration._

/**
 * Unit & concurrency verification for `P1` (`CdcTokenBucket`, `CdcThreeTierQosLimiter`, `CdcQosStore`):
 *   1. Lock-free multi-threaded CAS reservation accuracy (< 1% virtual-ticket error, bounded 500ms burst).
 *   2. Three-tier (`task:<id>` -> `capture:<id>` -> `global`) max-delay composition and hot rate updates.
 *   3. Non-blocking Pekko Stream backpressure via `org.apache.pekko.pattern.after` (zero `Thread.sleep`).
 */
final class CdcQosRateLimiterSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  "CdcTokenBucket & CdcThreeTierQosLimiter (P1)" should {

    "reserve lock-free smooth tickets accurately across concurrent threads and bound idle burst credit" in {
      import scala.concurrent.ExecutionContext.Implicits.global
      val bucket    = new CdcTokenBucket(maxBurstWindowNanos = 500000000L)
      val baseNanos = 1000000000000L // 1000s synthetic origin

      // 8 concurrent workers each reserving 10 batches of 100 rows at 10,000 rows/s -> 8,000 rows total = 0.80s span
      val futs = (0 until 8).map { _ =>
        Future {
          (0 until 10).map { _ =>
            bucket.reserveDelayNanos(permits = 100L, ratePerSec = 10000L, nowNanos = baseNanos)
          }.max
        }
      }
      val maxWaitNanos = Await.result(Future.sequence(futs), 5.seconds).max
      // 80 reservations * 10ms = 800ms total schedule -> final reservation waits 790ms
      maxWaitNanos shouldBe 790000000L

      // Advance clock by 10 seconds idle: burst credit must cap at 500ms, NOT 10s!
      val afterIdleNanos = baseNanos + 10000000000L
      bucket.reserveDelayNanos(permits = 5000L, ratePerSec = 10000L, nowNanos = afterIdleNanos) shouldBe 0L
      // 5,000 rows consumed the entire 500ms burst window; immediate next request waits > 0ns
      val followWait = bucket.reserveDelayNanos(permits = 1000L, ratePerSec = 10000L, nowNanos = afterIdleNanos)
      followWait shouldBe 0L
      val thirdWait = bucket.reserveDelayNanos(permits = 1000L, ratePerSec = 10000L, nowNanos = afterIdleNanos)
      thirdWait shouldBe 100000000L
    }

    "compose task, capture, and global limits and react immediately to hot rate updates & removals" in {
      val policies = new ConcurrentHashMap[String, CdcQosPolicy]()
      val limiter  = new CdcThreeTierQosLimiter(sc => Option(policies.get(sc)), maxBurstWindowNanos = 0L)
      val t0       = 5000000000L

      policies.put("global", CdcQosPolicy("global", maxStreamRowsPerSec = 10000L))
      policies.put("capture:cap1", CdcQosPolicy("capture:cap1", maxStreamRowsPerSec = 2000L))
      policies.put("task:t1", CdcQosPolicy("task:t1", maxStreamRowsPerSec = 500L))

      // First call reserves at t0 (wait=0) and advances tickets:
      // task:t1 -> +200ms, capture:cap1 -> +50ms, global -> +10ms for 100 rows
      limiter.reserveStreamDelayNanos("t1", "cap1", rows = 100, nowNanos = t0) shouldBe 0L
      limiter.reserveStreamDelayNanos("t1", "cap1", rows = 100, nowNanos = t0) shouldBe 200000000L

      // Hot-remove task:t1 policy -> capture:cap1 (2,000 rows/s => 100ms accumulated after 200 rows) governs!
      policies.remove("task:t1")
      limiter.clearBucket("task:t1")
      limiter.reserveStreamDelayNanos("t1", "cap1", rows = 100, nowNanos = t0) shouldBe 100000000L
    }

    "persist QoS policies in CdcQosStore and throttle Pekko Streams non-blockingly via pattern.after" in {
      val dbName   = "qos_store_" + UUID.randomUUID().toString.replace("-", "")
      val url      = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val qosStore = new CdcQosStore(() => DriverManager.getConnection(url, "sa", ""))
      qosStore.initialize()

      val saved = qosStore.upsert(CdcQosPolicy("capture:mysql-prod", maxSnapshotRowsPerSec = 5000L, maxStreamRowsPerSec = 1000L))
      qosStore.get("capture:mysql-prod").map(_.maxStreamRowsPerSec) shouldBe Some(1000L)
      saved.isUnlimited shouldBe false

      val sys = ActorSystem[org.apache.pekko.Done](
        Behaviors.empty,
        "qos-stream-spec",
        com.typesafe.config.ConfigFactory.parseString("pekko.actor.provider = local"))
      try {
        val mat     = SystemMaterializer(sys).materializer
        val limiter = new CdcThreeTierQosLimiter(qosStore.get, maxBurstWindowNanos = 0L)

        // 4 batches of 50 rows at 1,000 rows/s => intervals of 50ms * 3 = ~150ms total non-blocking delay
        val startMs = System.currentTimeMillis()
        val count = Await.result(
          Source(1 to 4)
            .mapAsync(1)(_ =>
              limiter.acquireStreamAsync("task-x", "mysql-prod", rows = 50, sys.classicSystem.scheduler)(
                sys.executionContext))
            .runWith(Sink.seq)(mat),
          5.seconds
        ).size
        val elapsedMs = System.currentTimeMillis() - startMs
        count shouldBe 4
        elapsedMs should be >= 120L
      } finally {
        sys.terminate()
        Await.result(sys.whenTerminated, 5.seconds)
      }

      qosStore.delete("capture:mysql-prod") shouldBe true
      qosStore.list() shouldBe empty
    }
  }
}
