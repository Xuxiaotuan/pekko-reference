package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.model.ExecutionFailure
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * `failure_detail` must name the cause, not the bookkeeping.
 *
 * Two measured failures motivate every case below:
 *
 *   - `bench_k4_102433_r2` persisted `automatic_recovery_exhausted: automatic_recovery_exhausted` - the budget code
 *     written over the `capture_not_ready` diagnosis that had exhausted it.
 *   - A freshly initialised state database persisted `automatic_recovery_exhausted: unclassified_failure` while the
 *     actual cause was `Table 'cdc_state.snapshot' doesn't exist`. It was lost twice: the recovery cause held a code
 *     with no information, and only the last error was kept - by then every attempt reported the circuit-breaker
 *     cascade rather than the missing table.
 */
class HaltDiagnosisSpec extends AnyWordSpec with Matchers {

  private val Budget    = ExecutionFailure.BudgetExhausted
  private val Unclass   = ExecutionFailure.Unclassified
  private val Snapshot  = "java.lang.IllegalStateException: Table 'cdc_state.snapshot' doesn't exist"
  private val Breaker   = "org.apache.pekko.persistence.typed.internal.JournalFailureException: Circuit Breaker is open"
  private val NotReady  = ExecutionFailure.CaptureNotReady

  "halt detail" should {

    "keep the real cause when the budget code would have overwritten it" in {
      // The first incident: the budget code is not a cause, so it must never be the whole detail.
      val detail = HaltDiagnosis.detail(Budget, Some(NotReady), None, None)
      detail shouldBe NotReady
      detail should not be Budget
    }

    "prefer a message over a code that carries no information" in {
      // The second incident, exactly: cause = unclassified, and the only content is the exception.
      val detail = HaltDiagnosis.detail(Budget, Some(Unclass), Some(Snapshot), Some(Snapshot))
      withClue("'unclassified_failure' tells an operator nothing; the exception names the missing table: ") {
        detail should include("cdc_state.snapshot")
      }
      detail should not be Unclass
    }

    "keep the first error when the last is only the cascade it caused" in {
      val detail = HaltDiagnosis.detail(Budget, Some(ExecutionFailure.Transient), Some(Snapshot), Some(Breaker))
      withClue("the earliest error is the cause; later ones are the retry ladder talking about itself: ") {
        detail should include("cdc_state.snapshot")
        detail should include("last:")
        detail should include("Circuit Breaker")
      }
      // Order matters: the cause first, the symptom second.
      detail.indexOf("cdc_state.snapshot") should be < detail.indexOf("Circuit Breaker")
    }

    "not repeat the same message twice" in {
      val detail = HaltDiagnosis.detail(Budget, None, Some(Snapshot), Some(Snapshot))
      detail.sliding(Snapshot.length).count(_ == Snapshot) shouldBe 1
    }

    "fall back to the code only when nothing else exists" in {
      HaltDiagnosis.detail(Budget, None, None, None) shouldBe Budget
      HaltDiagnosis.detail(ExecutionFailure.SchemaIncompatible, None, None, None) shouldBe
        ExecutionFailure.SchemaIncompatible
    }

    "use the exception for a terminal stop that was already classified" in {
      val detail = HaltDiagnosis.detail(ExecutionFailure.Transient, Some(ExecutionFailure.Transient), None, Some(Breaker))
      detail shouldBe Breaker
    }

    "stay bounded so a pathological stack-bearing message cannot fill the column" in {
      val huge = "x" * 5000
      HaltDiagnosis.detail(Budget, None, Some(huge), None).length should be <= 903
    }

    "differ from the inline selection it replaced, on the exact inputs that produced both bad strings" in {
      // The previous logic was inline in the kernel and therefore not testable in isolation, so the difference is
      // demonstrated differentially instead: same inputs, both implementations, different answers.
      def previousSelection(reason: String, cause: Option[String], last: Option[String]): String =
        if (reason == ExecutionFailure.BudgetExhausted) cause.orElse(last).getOrElse(reason)
        else last.getOrElse(reason)

      val cause = Some(Unclass)
      val last  = Some(Breaker)

      withClue("the old selection persisted the cascade, not the cause: ") {
        previousSelection(Budget, cause, last) shouldBe Unclass
      }
      withClue("the new selection names the table, and keeps the cascade as context: ") {
        val detail = HaltDiagnosis.detail(Budget, cause, Some(Snapshot), last)
        detail should include("cdc_state.snapshot")
        detail should include("Circuit Breaker")
      }
    }

    "leave the budget code alone, but upgrade a bare unclassified stop" in {
      // A budget exhaustion stays a budget exhaustion: promoting it would hide that the budget, not the condition,
      // is what stopped the table. An `unclassified_failure` carrying a message is upgraded to the real class.
      HaltDiagnosis.code(Budget, "anything") shouldBe Budget
      HaltDiagnosis.code(
        Unclass,
        "java.lang.IllegalStateException: CDC value cannot be converted losslessly for target column b8") shouldBe
        ExecutionFailure.SchemaIncompatible
    }
  }
}
