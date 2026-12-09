package cn.xuyinyin.magic.cdc.model

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Covers `BootstrapAdmission` exhaustion as a *capacity* condition rather than a fault.
 *
 * The limiter is `snapshotSteps + tailSteps` (four on this deployment), so submitting six tables at once makes
 * two of them fail `reserveRun()` immediately with
 * "bootstrap active session budget exhausted; leave request in durable scheduler".
 *
 * That message says what should happen — the request waits in the durable scheduler — but it matched no known
 * fragment, so `ExecutionFailure.from` classified it as `unclassified_failure`, which is **not** in `Retryable`,
 * and the kernel parked the table in `PAUSED`. Measured on the cluster: a six-table cold start ended `1/6`
 * healthy, and the single dead table's `failureDetail` was exactly that message.
 *
 * What must hold:
 *   1. the message classifies as `AdmissionBusy`, and that code is retryable,
 *   2. it is not mistaken for `CaptureNotReady` (a different wait with a different cause),
 *   3. it is time-bounded for the runner, so a table actually waits rather than burning three quick attempts,
 *   4. no genuine schema or ownership problem is swallowed by the new classification.
 */
class AdmissionBusyClassificationSpec extends AnyWordSpec with Matchers {

  private val message =
    "IllegalArgumentException: requirement failed: bootstrap active session budget exhausted; " +
      "leave request in durable scheduler"

  "admission budget exhaustion" should {

    "classify as AdmissionBusy and be retryable" in {
      ExecutionFailure.classifyMessage(message) shouldBe ExecutionFailure.AdmissionBusy
      ExecutionFailure.Retryable should contain(ExecutionFailure.AdmissionBusy)
    }

    "be classified through the throwable path too, which is what the kernel actually uses" in {
      val failure = ExecutionFailure.from(new IllegalArgumentException(
        "requirement failed: bootstrap active session budget exhausted; leave request in durable scheduler"),
        "bootstrap")
      failure.code shouldBe ExecutionFailure.AdmissionBusy
      ExecutionFailure.Retryable should contain(failure.code)
    }

    "not be confused with a capture that is not ready" in {
      ExecutionFailure.classifyMessage(message) should not be ExecutionFailure.CaptureNotReady
      ExecutionFailure.classifyMessage("CAPTURE_SUBSCRIPTION_NOT_READY") shouldBe ExecutionFailure.CaptureNotReady
    }

    "leave genuine terminal problems alone" in {
      ExecutionFailure.classifyMessage("target already belongs to another initialization") shouldBe
        ExecutionFailure.TargetConflict
      ExecutionFailure.classifyMessage("SUBSCRIPTION_LOG_QUOTA_EXCEEDED") shouldBe
        ExecutionFailure.QuotaExceeded
      ExecutionFailure.classifyMessage("bootstrap target columns differ from source") shouldBe
        ExecutionFailure.SchemaIncompatible
      ExecutionFailure.classifyMessage(null) shouldBe ExecutionFailure.Unclassified
    }
  }
}
