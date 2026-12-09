package cn.xuyinyin.magic.cdc.worker.stream

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.duration._

/**
 * Regression cover for "a task that stays `QUEUED` is never dispatched again".
 *
 * Observed on the cluster: repetition 5 of a snapshot benchmark sat in `QUEUED` for more than ten minutes
 * with no error and no log line. The dispatch retry loop encoded a 60-attempt ceiling in a match guard
 * (`attempt < 60`), and the fall-through branch was `case _ => ()` — so the *only* retry chain for that
 * task ended silently. The periodic reconciler is supposed to pick such a task up, but it judged the same
 * task ineligible (its capture readiness was not `READY`), so nothing ever moved it.
 *
 * The policy is now a pure function so the invariant can be asserted directly: the delay may grow, but it
 * must exist for every attempt — there is no attempt number at which dispatch becomes terminal.
 */
class QueuedDispatchRetrySpec extends AnyWordSpec with Matchers {

  "queued dispatch retry" should {

    "poll every second while the task is likely to become eligible shortly" in {
      ShardedCdcWorkerService.dispatchDelay(0) shouldBe 1.second
      ShardedCdcWorkerService.dispatchDelay(1) shouldBe 1.second
      ShardedCdcWorkerService.dispatchDelay(59) shouldBe 1.second
    }

    "back off after the first minute instead of stopping" in {
      ShardedCdcWorkerService.dispatchDelay(60) shouldBe 5.seconds
      ShardedCdcWorkerService.dispatchDelay(61) shouldBe 5.seconds
    }

    "stay bounded for an arbitrarily long wait, and never become terminal" in {
      // A stranded task used to be indistinguishable from a finished one: the chain simply ended. Every
      // attempt must still schedule the next one, which means the delay is defined and positive forever.
      for (attempt <- Seq(120, 1_000, 100_000, Int.MaxValue - 1)) {
        val delay = ShardedCdcWorkerService.dispatchDelay(attempt)
        withClue(s"attempt $attempt must still retry: ") {
          delay.toMillis should be > 0L
          delay shouldBe 5.seconds
        }
      }
    }

    "never exceed five seconds, so a rescued task still starts promptly" in {
      ShardedCdcWorkerService.dispatchDelay(59).toMillis should be <= 5_000L
      ShardedCdcWorkerService.dispatchDelay(10_000).toMillis should be <= 5_000L
    }
  }

  "queued eligibility" should {

    "accept a queued task whose stored readiness is already ready" in {
      ShardedCdcWorkerService.queuedEligible("QUEUED", "CAPTURE_READY", live = false) shouldBe true
    }

    "accept a queued task when this worker observes the capture ready right now" in {
      // The stored value is a snapshot taken at submit time and is only refreshed once the task has its own
      // subscription. A task submitted during a brief capture stop was therefore never eligible again.
      ShardedCdcWorkerService.queuedEligible("QUEUED", "CAPTURE_STOPPED", live = true) shouldBe true
    }

    "hold a queued task back while neither the stored nor the live readiness is ready" in {
      ShardedCdcWorkerService.queuedEligible("QUEUED", "CAPTURE_STOPPED", live = false) shouldBe false
      ShardedCdcWorkerService.queuedEligible("QUEUED", "UNKNOWN", live = false) shouldBe false
    }

    "never gate a task that is already past queueing" in {
      ShardedCdcWorkerService.queuedEligible("BOOTSTRAPPING", "CAPTURE_STOPPED", live = false) shouldBe true
      ShardedCdcWorkerService.queuedEligible("STREAMING", "UNKNOWN", live = false) shouldBe true
    }
  }
}
