package cn.xuyinyin.magic.cdc.journal

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Covers the classifier that names *which* predicate rejected a journal write.
 *
 * The defect it exists for: a cold-starting table intermittently parks in `PAUSED` with
 * `checkpoint_rejected`, which is only raised after nine consecutive `Write` rejections. The rejection is a
 * conjunction of independent predicates, so the error alone cannot distinguish a **revision race** (another
 * legitimate writer keeps winning the CAS) from a **phase or identity mismatch** (a stale writer, or a
 * transition the state graph forbids) — and those two have completely different fixes.
 *
 * What must hold:
 *   1. each predicate is named accurately when it is the one that failed,
 *   2. a revision race is *not* reported as a phase problem (the distinction the diagnosis depends on),
 *   3. the counters are per reason, and `reset` clears them for a fresh run.
 */
class BootstrapJournalWriteRejectionsSpec extends AnyWordSpec with Matchers {

  private def progress(
      revision: Long,
      phase: String = "QUEUED",
      cancelRequested: Boolean = false,
      definition: String = "",
      executionId: String = "",
      recoveryPermit: Option[String] = None,
      recoveryReceiptDigest: Option[String] = None,
      recoveryAttempts: Int = 0,
      gcCheckpoint: Option[String] = None): BootstrapProgress =
    BootstrapProgress(
      revision = revision,
      phase = phase,
      cancelRequested = cancelRequested,
      definition = definition,
      executionId = executionId,
      recoveryPermit = recoveryPermit,
      recoveryReceiptDigest = recoveryReceiptDigest,
      recoveryAttempts = recoveryAttempts,
      gcCheckpoint = gcCheckpoint)

  "journal write rejection classifier" should {

    "name a revision race as a revision mismatch" in {
      val current = progress(revision = 7L)
      // The writer read revision 5 but the journal is already at 7: another writer won the CAS.
      BootstrapJournalWriteRejections.classify(current, expected = 5L, next = current.copy(revision = 6L)) shouldBe
        "revision_mismatch"
    }

    "not confuse a revision race with a phase problem" in {
      val current = progress(revision = 7L)
      // Even though QUEUED -> STREAMING is illegal, the revision mismatch is the *first* thing wrong, and
      // reporting the phase would send the reader after the wrong defect.
      val next = current.copy(revision = 6L, phase = "STREAMING")
      BootstrapJournalWriteRejections.classify(current, expected = 5L, next) shouldBe "revision_mismatch"
    }

    "name an illegal transition when the revision is correct" in {
      val current = progress(revision = 3L, phase = "QUEUED")
      val next    = current.copy(revision = 4L, phase = "STREAMING")
      BootstrapJournalWriteRejections.classify(current, expected = 3L, next) shouldBe "phase_transition"
    }

    "name a stale execution id" in {
      val current = progress(revision = 3L, phase = "SCANNING", executionId = "run-b")
      val next    = current.copy(revision = 4L, executionId = "run-a")
      BootstrapJournalWriteRejections.classify(current, expected = 3L, next) shouldBe "execution_id_changed"
    }

    "name a recovery receipt change" in {
      val current = progress(revision = 3L, phase = "SCANNING", recoveryReceiptDigest = Some("d1"))
      val next    = current.copy(revision = 4L, recoveryReceiptDigest = Some("d2"))
      BootstrapJournalWriteRejections.classify(current, expected = 3L, next) shouldBe "recovery_receipt_changed"
    }

    "name a recovery budget overflow" in {
      // The ceiling is `BootstrapPhases.MaxRecoveryAttempts`, not the old literal 3: a write that proposes
      // more attempts than the journal allows can never be accepted, so it must be identified by name.
      val ceiling = BootstrapPhases.MaxRecoveryAttempts
      val current = progress(revision = 3L, phase = "SCANNING", recoveryAttempts = ceiling)
      val next    = current.copy(revision = 4L, recoveryAttempts = ceiling + 1)
      BootstrapJournalWriteRejections.classify(current, expected = 3L, next) shouldBe
        "recovery_attempts_out_of_range"
    }

    "accept an attempt count the journal allows" in {
      // Regression guard for the defect this whole file exists for: the reporter used to cap at 3 while the
      // runner could legitimately reach 8, so a legal attempt was reported as a rejection.
      val ceiling = BootstrapPhases.MaxRecoveryAttempts
      val current = progress(revision = 3L, phase = "SCANNING", recoveryAttempts = ceiling - 1)
      val next    = current.copy(revision = 4L, recoveryAttempts = ceiling)
      BootstrapJournalWriteRejections.classify(current, expected = 3L, next) should not be
        "recovery_attempts_out_of_range"
    }

    "count per reason and clear on reset" in {
      BootstrapJournalWriteRejections.reset()
      val current = progress(revision = 1L)
      BootstrapJournalWriteRejections.classify(current, 0L, current.copy(revision = 2L)) shouldBe "revision_mismatch"
      BootstrapJournalWriteRejections.record("revision_mismatch", "boot-1", "detail")
      BootstrapJournalWriteRejections.record("revision_mismatch", "boot-1", "detail")
      BootstrapJournalWriteRejections.record("phase_transition", "boot-1", "detail")

      BootstrapJournalWriteRejections.snapshot shouldBe Map("revision_mismatch" -> 2L, "phase_transition" -> 1L)
      BootstrapJournalWriteRejections.total shouldBe 3L

      BootstrapJournalWriteRejections.reset()
      BootstrapJournalWriteRejections.snapshot shouldBe empty
    }

    "warn once per reason, not once per rejection" in {
      BootstrapJournalWriteRejections.reset()
      BootstrapJournalWriteRejections.record("revision_mismatch", "boot-2", "d").isDefined shouldBe true
      BootstrapJournalWriteRejections.record("revision_mismatch", "boot-2", "d") shouldBe None
      // The count still rises, so the ratio between reasons survives a quiet log.
      BootstrapJournalWriteRejections.snapshot("revision_mismatch") shouldBe 2L
    }
  }
}
