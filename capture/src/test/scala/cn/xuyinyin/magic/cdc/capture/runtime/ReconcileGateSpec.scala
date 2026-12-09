package cn.xuyinyin.magic.cdc.capture.runtime

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * The property under test is liveness reporting, not a value: a wedged reconcile tick must be *visible*.
 *
 * On the cluster it was not. `dyn_h1` got its capture subscription; `dyn_h2` and `dyn_h3`, submitted seconds
 * later, never did. The worker retried `CAPTURE_SUBSCRIPTION_NOT_READY` (`250 ms -> 8 s`) until its budget ran
 * out, and neither capture pod logged a single line for fifteen minutes. The old coalescer was
 * `if (busy.add(id)) { try reconcile finally busy.remove(id) }`, so a tick that never returned kept the flag set
 * and every later heartbeat dropped its tick silently.
 *
 * The second property is the one I got wrong first: **the gate must not start a second tick.** My initial version
 * returned `TakeOver` and ran a fresh `reconcileSubscriptions` beside the wedged one; each takeover opened
 * another control connection, and once the small master pool was exhausted every API call that touched the
 * store blocked forever — the public API accepted TCP connections and answered nothing, `/health` included,
 * while `/ready` still returned 200. The `bench-110` image did that within two minutes; `bench-93` had not.
 * So the deadline only changes what is reported, never how many ticks run.
 */
class ReconcileGateSpec extends AnyWordSpec with Matchers {
  import ReconcileGate._

  private val DeadlineMillis = 30000L

  "reconcile gate" should {

    "admit the first tick" in {
      val gate = new ReconcileGate(DeadlineMillis)
      gate.tryEnter("primary", 1000L) shouldBe Admit
    }

    "coalesce a tick that arrives while a healthy one is running" in {
      val gate = new ReconcileGate(DeadlineMillis)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.tryEnter("primary", 2000L) shouldBe Coalesced(1000L)
    }

    "report a tick past the deadline as stuck rather than admitting a second one" in {
      val gate = new ReconcileGate(DeadlineMillis)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      val decision = gate.tryEnter("primary", 1000L + DeadlineMillis)
      decision shouldBe ReconcileGate.Stuck(DeadlineMillis)
      // The decisive assertion: no second tick may run, because a second tick is what exhausted the pool.
      decision should not be Admit
      gate.runningForMillis("primary", 1000L + DeadlineMillis) shouldBe Some(DeadlineMillis)
    }

    "keep reporting stuck on every later tick, so a wedge cannot become quiet again" in {
      val gate = new ReconcileGate(DeadlineMillis)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.tryEnter("primary", 31000L) shouldBe ReconcileGate.Stuck(DeadlineMillis)
      gate.tryEnter("primary", 61000L) shouldBe ReconcileGate.Stuck(60000L)
      gate.tryEnter("primary", 91000L) shouldBe ReconcileGate.Stuck(90000L)
    }

    "release the slot when the tick finishes, so the next heartbeat runs" in {
      val gate = new ReconcileGate(DeadlineMillis)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.exit("primary")
      gate.tryEnter("primary", 1500L) shouldBe Admit
      gate.runningForMillis("primary", 1600L) shouldBe Some(100L)
    }

    "keep captures independent, because one wedged capture must not wedge the other" in {
      val gate = new ReconcileGate(DeadlineMillis)
      gate.tryEnter("a", 1000L) shouldBe Admit
      gate.tryEnter("b", 1000L) shouldBe Admit
      gate.tryEnter("a", 2000L) shouldBe Coalesced(1000L)
      gate.exit("a")
      gate.runningForMillis("a", 2500L) shouldBe None
      gate.runningForMillis("b", 2500L) shouldBe Some(1500L)
    }

    "report nothing running once released, even if it had been reported stuck" in {
      val gate = new ReconcileGate(DeadlineMillis)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.tryEnter("primary", 41000L) shouldBe ReconcileGate.Stuck(40000L)
      gate.exit("primary")
      gate.runningForMillis("primary", 42000L) shouldBe None
      gate.tryEnter("primary", 43000L) shouldBe Admit
    }
  }
}
