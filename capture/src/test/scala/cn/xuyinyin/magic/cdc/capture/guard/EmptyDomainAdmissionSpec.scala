package cn.xuyinyin.magic.cdc.capture.guard

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * The first subscription must be creatable on an empty deployment.
 *
 * Admission gated subscription creation on `durable > ackFloor`, which is the correct test when there is history: it
 * proves a consumer confirmed a position past the point this attempt started from. On a brand-new state instance both
 * are `0`, so the test is `0 > 0`, and the domain deadlocks - because the *first* subscription is what causes a
 * snapshot to run and a consumer to exist, the two requirements wait on each other forever.
 *
 * This was not theoretical. A freshly initialised state instance reported `subs=0 consumers=0` while the reconciler
 * logged `CAPTURE_STARTING` on every tick, and no table could ever be subscribed.
 */
class EmptyDomainAdmissionSpec extends AnyWordSpec with Matchers {

  private def state(graceMillis: Long = 0L): CaptureStartupState = new CaptureStartupState("attempt-1", graceMillis)

  private def checkpoint(status: String) = CaptureCheckpoint(status, None)

  "admission on an empty domain" should {

    "admit a fresh domain once the grace window has elapsed" in {
      // ackFloor 0 and durable 0: nothing has ever been written, so there is no history to contradict.
      val s = state()
      s.starting("COMPLETE", 0L)
      s.observed("MISSING", checkpoint("COMPLETE"), durable = 0L, confirmed = 0L)

      withClue("an empty domain must not wait for an ack that can never arrive: ") {
        s.evidence.phase shouldBe "ADMISSION_READY"
      }
      s.evidence.reasonCode shouldBe None
    }

    "still refuse a domain that has history but no consumer confirmation" in {
      // ackFloor > 0 means this attempt resumed from a known position; admitting without a confirming consumer would
      // allow a subscription to anchor past data a consumer had not yet acknowledged.
      val s = state()
      s.starting("COMPLETE", 500L)
      s.observed("MISSING", checkpoint("COMPLETE"), durable = 500L, confirmed = 500L)

      withClue("durable == floor is not progress, so admission must stay closed: ") {
        s.evidence.phase shouldBe "STARTING"
      }
      s.evidence.reasonCode shouldBe Some("CAPTURE_STARTING")
    }

    "admit a domain with history once the durable chain moves past the floor" in {
      val s = state()
      s.starting("COMPLETE", 500L)
      s.observed("MISSING", checkpoint("COMPLETE"), durable = 574L, confirmed = 574L)

      s.evidence.phase shouldBe "ADMISSION_READY"
    }

    "not admit an empty domain before the grace window elapses" in {
      // A domain that is empty because it is *still starting* must not be admitted ahead of its first observation;
      // that is what the grace window is for.
      val s = state(graceMillis = 60000L)
      s.starting("COMPLETE", 0L)
      s.observed("MISSING", checkpoint("COMPLETE"), durable = 0L, confirmed = 0L)

      s.evidence.phase shouldBe "STARTING"
    }

    "admit on the strict path when snapshot and checkpoint are complete and the chain advanced" in {
      val s = state()
      s.starting("COMPLETE", 100L)
      s.observed("COMPLETED", checkpoint("COMPLETE"), durable = 200L, confirmed = 250L)

      s.evidence.phase shouldBe "ADMISSION_READY"
    }
  }
}
