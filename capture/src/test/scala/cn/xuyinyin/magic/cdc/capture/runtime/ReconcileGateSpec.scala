package cn.xuyinyin.magic.cdc.capture.runtime

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * The property under test is liveness, not correctness of a value: a single wedged reconcile tick must not be
 * able to stop reconciliation for good.
 *
 * That is what happened on the cluster. `dyn_h1` got its capture subscription at `03:04:07`; `dyn_h2` and
 * `dyn_h3` were submitted seconds later and never did. The worker kept retrying
 * `CAPTURE_SUBSCRIPTION_NOT_READY` (backoff `250 ms -> 8 s`) until its budget ran out and paused the tables, and
 * neither capture pod logged a single line for fifteen minutes. The old coalescer was
 * `if (busy.add(id)) { try reconcile finally busy.remove(id) }`, so a tick that never returned kept the flag set
 * and every later heartbeat dropped its tick silently. A capture restart was the only thing that cleared it.
 */
class ReconcileGateSpec extends AnyWordSpec with Matchers {
  import ReconcileGate._

  private val Stuck = 30000L

  "reconcile gate" should {

    "admit the first tick" in {
      val gate = new ReconcileGate(Stuck)
      gate.tryEnter("primary", 1000L) shouldBe Admit
    }

    "coalesce a tick that arrives while a healthy one is running" in {
      val gate = new ReconcileGate(Stuck)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.tryEnter("primary", 2000L) shouldBe Coalesced(1000L)
    }

    "take over a tick that has been running past the deadline, instead of dropping the new one" in {
      val gate = new ReconcileGate(Stuck)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.tryEnter("primary", 1000L + Stuck) shouldBe TakeOver(Stuck)
    }

    "keep admitting after a takeover, so a wedged tick cannot stop the control plane" in {
      val gate = new ReconcileGate(Stuck)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.tryEnter("primary", 31000L) shouldBe TakeOver(Stuck)
      // The takeover tick is now the running one; a tick just after it coalesces against *it*, not the corpse.
      gate.tryEnter("primary", 32000L) shouldBe Coalesced(1000L)
      gate.exit("primary")
      gate.tryEnter("primary", 33000L) shouldBe Admit
    }

    "release the slot when the tick finishes, so the next heartbeat runs" in {
      val gate = new ReconcileGate(Stuck)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.exit("primary")
      gate.tryEnter("primary", 1500L) shouldBe Admit
      gate.runningForMillis("primary", 1600L) shouldBe Some(100L)
    }

    "keep captures independent, because one wedged capture must not wedge the other" in {
      val gate = new ReconcileGate(Stuck)
      gate.tryEnter("a", 1000L) shouldBe Admit
      gate.tryEnter("b", 1000L) shouldBe Admit
      gate.tryEnter("a", 2000L) shouldBe Coalesced(1000L)
      gate.exit("a")
      gate.runningForMillis("a", 2500L) shouldBe None
      gate.runningForMillis("b", 2500L) shouldBe Some(1500L)
    }

    "report nothing running once released, even if it was taken over" in {
      val gate = new ReconcileGate(Stuck)
      gate.tryEnter("primary", 1000L) shouldBe Admit
      gate.tryEnter("primary", 41000L) shouldBe TakeOver(40000L)
      gate.exit("primary")
      gate.runningForMillis("primary", 42000L) shouldBe None
    }
  }
}
