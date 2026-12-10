package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.model.ExecutionFailure

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * The escalation reason must never be the budget code that the escalation itself produced.
 *
 * The persisted detail read `code=automatic_recovery_exhausted: automatic_recovery_exhausted`, which looks
 * like a diagnosis and carries none — it is the one field an operator needs, filled with the name of the
 * failure that is supposed to *contain* the cause.
 *
 * The first attempt at fixing this preferred a captured `lastReason` over the budget code. That was right for
 * a single escalation and wrong the moment a second one occurred: `TableActor` retried the halted bootstrap
 * about one second later, and that fresh run emitted `lastReason = automatic_recovery_exhausted` because
 * `state.failure` had already been replaced by the budget code. The second event overwrote the correct
 * `capture_not_ready` captured by the first. Observed on `bench_k4_102433_r2` at 10:26:32.406 and
 * 10:26:33.504 (2026-12-10).
 *
 * So the guard belongs here, at the value that gets persisted, and it must be idempotent under repetition.
 */
class RecoveryExhaustionReasonSpec extends AnyWordSpec with Matchers {

  "the escalation reason" should {

    "carry the real cause forward" in {
      BootstrapRunner.exhaustionReason(Some(ExecutionFailure.CaptureNotReady)) shouldBe ExecutionFailure.CaptureNotReady
      BootstrapRunner.exhaustionReason(Some(ExecutionFailure.AdmissionBusy)) shouldBe ExecutionFailure.AdmissionBusy
    }

    "never repeat the budget code" in {
      BootstrapRunner.exhaustionReason(Some(ExecutionFailure.BudgetExhausted)) should not be
        ExecutionFailure.BudgetExhausted
    }

    "admit ignorance when there is no cause, instead of claiming the budget was the cause" in {
      BootstrapRunner.exhaustionReason(None) shouldBe ExecutionFailure.Unclassified
      BootstrapRunner.exhaustionReason(Some("")) shouldBe ExecutionFailure.Unclassified
      BootstrapRunner.exhaustionReason(Some("   ")) shouldBe ExecutionFailure.Unclassified
    }

    "stay correct when called twice, which is what the retry did" in {
      val first  = BootstrapRunner.exhaustionReason(Some(ExecutionFailure.CaptureNotReady))
      val second = BootstrapRunner.exhaustionReason(Some(ExecutionFailure.BudgetExhausted))
      first shouldBe ExecutionFailure.CaptureNotReady
      second should not be ExecutionFailure.BudgetExhausted
      // The second call must not resurrect the real cause by accident either: it has none to offer, and
      // inventing one would be the opposite error.
      second shouldBe ExecutionFailure.Unclassified
    }

    "keep the cause readable through the persisted message format" in {
      // The format the kernel writes, so a future reader of `failureDetail` sees the cause and not the code.
      val persisted =
        s"IllegalStateException: bootstrap halted in phase=PAUSED code=${ExecutionFailure.BudgetExhausted}: " +
          BootstrapRunner.exhaustionReason(Some(ExecutionFailure.CaptureNotReady))
      persisted should include(ExecutionFailure.CaptureNotReady)
      persisted should not include s"${ExecutionFailure.BudgetExhausted}: ${ExecutionFailure.BudgetExhausted}"
    }
  }
}
