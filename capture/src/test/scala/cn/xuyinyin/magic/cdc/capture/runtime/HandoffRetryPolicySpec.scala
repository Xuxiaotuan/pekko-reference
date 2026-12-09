package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.testkit.STSpec

/**
 * The retry cadence is the whole fix for handoff latency, so it is asserted as a contract rather than
 * left implicit in a timer call.
 *
 * The three properties that matter:
 *   - a busy lease is retried fast enough that a terminating owner's lock release is noticed quickly;
 *   - the fast window is bounded, so a capture legitimately owned by another live pod is not polled
 *     forever;
 *   - an activation *failure* never runs faster than the steady cadence, because hammering a genuinely
 *     broken activation configures a worse problem than the latency it saves.
 */
class HandoffRetryPolicySpec extends STSpec {

  "handoff retry cadence" should {

    "retry fast for the whole handoff window" in {
      val delays = (0 until HandoffRetryPolicy.HandoffBudget).map(HandoffRetryPolicy.busyDelayMs)
      delays.distinct shouldBe Vector(HandoffRetryPolicy.HandoffIntervalMs)
      HandoffRetryPolicy.HandoffIntervalMs should be < 500L
    }

    "cover a normal pod termination inside the fast window" in {
      // Kubernetes SIGTERM plus JVM exit measured 1.5-2s on the reference footprint; the window has to
      // be at least that, or the fallback engages before the lock could possibly be free.
      HandoffRetryPolicy.handoffWindowMs should be >= 3000L
    }

    "fall back to the steady cadence instead of polling forever" in {
      HandoffRetryPolicy.busyDelayMs(HandoffRetryPolicy.HandoffBudget) shouldBe HandoffRetryPolicy.SteadyIntervalMs
      HandoffRetryPolicy.busyDelayMs(HandoffRetryPolicy.HandoffBudget + 1) shouldBe HandoffRetryPolicy.SteadyIntervalMs
      HandoffRetryPolicy.busyDelayMs(10_000) shouldBe HandoffRetryPolicy.SteadyIntervalMs
    }

    "never retry a failure faster than steady state" in {
      HandoffRetryPolicy.failureDelayMs should be >= HandoffRetryPolicy.SteadyIntervalMs
    }
  }
}
