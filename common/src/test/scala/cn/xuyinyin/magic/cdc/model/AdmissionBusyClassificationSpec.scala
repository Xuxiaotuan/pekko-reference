package cn.xuyinyin.magic.cdc.model

import cn.xuyinyin.magic.cdc.config.BootstrapAdmission
import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc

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
 *   4. no genuine schema or ownership problem is swallowed by the new classification,
 *   5. **every** permit pool is covered, not just the one that happened to fail first.
 *
 * Point 5 is the lesson of the next incident: the runner budget was fixed, and then a repeated six-table run
 * paused three tables with `capture store connection admission timed out` — a *different* pool
 * (`MySQLCaptureStore`'s `FencedJdbc(slots = 4)`) with a different message, classified as
 * `unclassified_failure` for exactly the same reason. There are five such messages in total and only one was
 * listed. The pools now throw `AdmissionBusy` as a *type*, so classification no longer depends on the wording,
 * and the phrase list is asserted exhaustively as a backstop for details already persisted.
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
      val failure = ExecutionFailure.from(
        new IllegalArgumentException(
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

    "cover every permit pool's message, because covering one at a time is what broke twice" in {
      val pools = Vector(
        "requirement failed: bootstrap active session budget exhausted; leave request in durable scheduler",
        "requirement failed: bootstrap admission timed out",
        "requirement failed: capture store connection admission timed out",
        "requirement failed: bootstrap connection budget exhausted",
        "requirement failed: JDBC connection budget exhausted")
      pools.foreach { msg =>
        withClue(s"pool message not classified as capacity: $msg -> ") {
          ExecutionFailure.classifyMessage(msg) shouldBe ExecutionFailure.AdmissionBusy
        }
      }
      // The list in `ExecutionFailure` must be the same size as the pools actually in the codebase: a sixth
      // pool that reuses none of these phrases has to be noticed here rather than on the cluster.
      ExecutionFailure.admissionPhrases.size shouldBe pools.size
    }

    "throw a typed capacity failure from a permit pool instead of a bare IllegalArgumentException" in {
      // `open` returns null: the pool never needs a real driver for this property, and a null connection is
      // handled by `FencedJdbc`'s own `if (conn != null)` guard. Holding the only permit from inside the body
      // and then asking for a second one is exactly what two concurrent tables on a four-slot pool do.
      val pool = new FencedJdbc(
        open = () => null,
        slots = 1,
        acquireTimeoutSeconds = 1L,
        acquireErrorMessage = "capture store connection admission timed out")
      val caught = intercept[CdcExecutionException] {
        pool.connection { _ =>
          pool.connection(_ => ())
        }
      }
      caught.failure.code shouldBe ExecutionFailure.AdmissionBusy
      ExecutionFailure.Retryable should contain(caught.failure.code)
      ExecutionFailure.from(caught, "bootstrap").code shouldBe ExecutionFailure.AdmissionBusy
      // The refused attempt must not leak the permit: a healthy pool still admits one immediately.
      pool.connection(_ => ())
    }

    "throw the same typed failure when the runner budget is full" in {
      val admission = new BootstrapAdmission(readers = 1, writers = 1, runners = 1)
      admission.reserveRun()
      val caught = intercept[CdcExecutionException](admission.reserveRun())
      caught.failure.code shouldBe ExecutionFailure.AdmissionBusy
      admission.releaseRun()
    }
  }

  /**
   * Matching was case-sensitive, and at 10,000 tables that cost eight tables.
   *
   * The two strings below are copied verbatim from the cluster run (see
   * `docs/zh/research/2026-12-10-cold10k-control-plane.md`): six rows ended with
   * `code=automatic_recovery_exhausted: capture_not_ready` and two with `CdcPlatformException: SCHEMA_NOT_READY`.
   * All eight were stored as `unclassified_failure`, which is **not** retryable, so all eight were parked in
   * `PAUSED` even though both conditions clear by themselves. The reason is that the fragments that should have
   * matched are spelled `CAPTURE_SUBSCRIPTION_NOT_READY` (upper case) and `schema` (lower case), and the
   * comparisons were `message.contains(fragment)` with no case folding.
   */
  "case folding in classification" should {

    /**
      * This assertion **reverses** one that was added earlier the same day, and the reversal is the point.
      *
      * The earlier version asserted that a halted-bootstrap message
      * (`code=automatic_recovery_exhausted: capture_not_ready`) classifies as `CaptureNotReady`, on the
      * reasoning that the lower-case reason must be recognised. The case folding was right; the *ordering*
      * was wrong. `CaptureNotReady` is retryable, so `TableActor` re-ran an already-halted bootstrap about
      * one second later. That run had no memory of the cause, overwrote `failureDetail` with the bare budget
      * code, and the failure after that no longer contained `capture_not_ready` at all - so the task ended as
      * `PAUSED / unclassified_failure` with the real reason destroyed. Observed on `bench_k4_102433_r2`.
      *
      * A budget halt is a decision, not a condition: the runner already stopped trying. Classifying on the
      * decision keeps the cause in `failureDetail` and stops the retry loop that erases it.
      */
    "classify a budget halt as the halt, even when it names the reason that exhausted the budget" in {
      val detail = "IllegalStateException: bootstrap halted in phase=PAUSED " +
        "code=automatic_recovery_exhausted: capture_not_ready"
      ExecutionFailure.classifyMessage(detail) shouldBe ExecutionFailure.BudgetExhausted
      // Not retryable: the runner has already spent its budget, so a retry cannot change the outcome and
      // only serves to overwrite the diagnosis.
      ExecutionFailure.Retryable should not contain ExecutionFailure.BudgetExhausted
    }

    "still recognise a plain capture wait, which is the condition the budget was spent on" in {
      ExecutionFailure.classifyMessage("CaptureAdmissionException: CAPTURE_SUBSCRIPTION_NOT_READY") shouldBe
        ExecutionFailure.CaptureNotReady
      ExecutionFailure.Retryable should contain(ExecutionFailure.CaptureNotReady)
    }

    "treat SCHEMA_NOT_READY as a transient 'not yet', not as an incompatible schema" in {
      val detail = "CdcPlatformException: SCHEMA_NOT_READY"
      ExecutionFailure.classifyMessage(detail) shouldBe ExecutionFailure.Transient
      ExecutionFailure.Retryable should contain(ExecutionFailure.Transient)
      // The terminal one must stay terminal even though it also contains the word "schema".
      ExecutionFailure.classifyMessage("IllegalStateException: SCHEMA_EVOLUTION_REJECTED: SOURCE_TABLE_DROPPED") shouldBe
        ExecutionFailure.SchemaIncompatible
      ExecutionFailure.Retryable should not contain ExecutionFailure.SchemaIncompatible
    }

    "report a value the target cannot hold as a schema incompatibility, not as an unknown fault" in {
      // Observed on the live cluster: a `BIT(8)` table bootstrapped, then every tail batch of a post-bootstrap
      // insert was rejected by the binder and stored as `unclassified_failure`, so the operator-visible code said
      // nothing about the cause.
      val detail = "IllegalStateException: CDC value cannot be converted losslessly for target column b8"
      ExecutionFailure.classifyMessage(detail) shouldBe ExecutionFailure.SchemaIncompatible
      ExecutionFailure.Retryable should not contain ExecutionFailure.SchemaIncompatible
    }

    "keep the upper-case transient fragments working after the change" in {
      ExecutionFailure.classifyMessage("CaptureAdmissionException: CAPTURE_SUBSCRIPTION_NOT_READY") shouldBe
        ExecutionFailure.CaptureNotReady
      ExecutionFailure.classifyMessage("java.sql.SQLException: Lock wait timeout exceeded") shouldBe
        ExecutionFailure.Transient
      ExecutionFailure.classifyMessage("javax.net.SocketTimeoutException: Read timed out") shouldBe
        ExecutionFailure.Transient
    }
  }
}
