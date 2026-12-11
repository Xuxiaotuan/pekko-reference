package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.CdcMetrics
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._

/**
 * The activator sweep must not overlap itself, and must not page the whole catalog.
 *
 * Two measured symptoms motivate this file:
 *
 *   - `runningForMs=13998 droppedSoFar=51`: a pass that could not finish inside its 30 s tick, squeezed by the passes
 *     queued behind it. The sweep ran `Future(blocking(...))` on every tick with nothing marking a pass as in flight,
 *     so a slow pass was not skipped - it was *stacked*.
 *   - `QUEUED 9,992` after a 10,000-table registration. `listAfter` paged the entire task table to translate a tiny
 *     set of pending subscription ids (or none at all) into task rows. That is `O(catalog)` on a platform whose steady
 *     state is "nearly every table settled".
 *
 * The gate below is the shape used in `WorkerGuardian`; the bounds are the ones the activator uses.
 */
class ActivatorSweepGateSpec extends AnyWordSpec with Matchers {

  /** Verbatim shape of the gate in `WorkerGuardian`: CAS, run, always release. */
  private class Gate {
    private val inFlight = new AtomicBoolean(false)
    private val skips    = new AtomicInteger(0)

    def attempt(body: () => Unit): Boolean =
      if (inFlight.compareAndSet(false, true)) {
        try {
          body()
          true
        } finally inFlight.set(false)
      } else {
        skips.incrementAndGet()
        false
      }

    def skipped: Int = skips.get()
  }

  "the sweep gate" should {

    "skip a tick while a pass is still running, instead of stacking another" in {
      val gate    = new Gate
      val started = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val ran     = new AtomicInteger(0)

      val slow = new Thread(() =>
        gate.attempt { () =>
          ran.incrementAndGet()
          started.countDown()
          release.await(5, SECONDS)
          ()
        })
      slow.start()
      started.await(5, SECONDS) shouldBe true

      // Three ticks arrive while the first pass is still inside its body.
      (1 to 3).foreach(_ => gate.attempt(() => ran.incrementAndGet()) shouldBe false)

      withClue("a tick during an in-flight pass must be dropped, not queued: ") {
        ran.get() shouldBe 1
        gate.skipped shouldBe 3
      }

      release.countDown()
      slow.join(5000)
      withClue("the gate must re-open once the pass finishes, or the reconciler stops forever: ") {
        gate.attempt(() => ()) shouldBe true
      }
    }

    "re-open even when the pass throws, because a stuck gate stops the reconciler forever" in {
      val gate = new Gate

      val thrown = intercept[IllegalStateException] {
        gate.attempt(() => throw new IllegalStateException("sweep failed"))
      }
      thrown.getMessage shouldBe "sweep failed"

      withClue("the `finally` must release the gate even on failure: ") {
        gate.attempt(() => ()) shouldBe true
      }
      gate.skipped shouldBe 0
    }
  }

  "activator bounds" should {

    "keep the fallback page small enough that one pass cannot become a full catalog scan" in {
      // A pass that reads 200 rows cannot take as long as one that reads 10,000, however slow the network is.
      ShardedCdcWorkerService.FallbackPageSize should be <= 500
      ShardedCdcWorkerService.FallbackPageSize should be > 0
    }

    "keep a task out of the fallback sweep for at least one tick after it was touched" in {
      // The primary wake is push. If the fallback re-woke everything within a tick it would defeat that and turn the
      // sweep back into a periodic storm over the hottest tables.
      ShardedCdcWorkerService.StaleAfterMillis should be >= 30000L
    }

    "require several attempts spread over minutes before reporting a stuck wake" in {
      // One un-answered wake is normal (the entity may be passivating). A report should mean "this is not moving".
      ShardedCdcWorkerService.WakeWatchdogAttempts should be >= 3L
      ShardedCdcWorkerService.WakeWatchdogMillis should be >= 180000L
    }
  }

  "the liveness counters" should {

    "be exported, because a skipped sweep used to be indistinguishable from no sweep" in {
      val before = CdcMetrics.reconcileSkipCount()
      CdcMetrics.recordReconcileSkip()
      CdcMetrics.reconcileSkipCount() shouldBe before + 1L

      val hintsBefore = CdcMetrics.stuckWakeHintCount()
      CdcMetrics.recordStuckWakeHint()
      CdcMetrics.stuckWakeHintCount() shouldBe hintsBefore + 1L
    }
  }
}
