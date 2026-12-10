package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.journal.{BootstrapPhases, BootstrapProgress}

import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.matchers.should.Matchers

class BootstrapStepSpec extends AnyWordSpec with Matchers {
  private val clean = BootstrapProgress(
    revision = 17,
    phase = "STREAMING",
    definition = "definition",
    executionId = "execution",
    planned = true,
    upper = Some("64"),
    nextLower = Some("64"),
    index = 2,
    deltaAfter = 190,
    batchSequence = 8,
    completionRoot = "root",
    recoveryAttempts = 2)

  "a clean bootstrap step continuation" should {
    "accept the exact Journal state without spending another recovery attempt" in {
      BootstrapStepContinuation.matches(clean, clean) shouldBe true
      clean.recoveryAttempts shouldBe 2
    }
    "allow only the Journal's sticky cancel transition after a clean step" in {
      BootstrapStepContinuation.matches(
        clean,
        clean.copy(revision = 18, phase = "CANCELING", cancelRequested = true)) shouldBe true
      BootstrapStepContinuation.matches(clean, clean.copy(revision = 18, cancelRequested = true)) shouldBe false
      BootstrapStepContinuation.matches(
        clean,
        clean.copy(revision = 16, phase = "CANCELING", cancelRequested = true)) shouldBe false
    }
    "reject a changed execution, definition, accepted page or late checkpoint" in {
      Vector(
        clean.copy(executionId = "other"),
        clean.copy(definition = "other"),
        clean.copy(appliedPage = 1),
        clean.copy(revision = 18),
        clean.copy(deltaAfter = 191),
        clean.copy(recoveryAttempts = 3))
        .foreach(next => BootstrapStepContinuation.matches(clean, next) shouldBe false)
    }
    "accept monotonic Journal progress made by the materialized streaming graph" in {
      val advanced = clean.copy(revision = 19, deltaAfter = 204, batchSequence = 11)
      BootstrapStepContinuation.matches(clean, advanced) shouldBe true
      BootstrapStepContinuation.matches(clean, advanced.copy(deltaAfter = 189)) shouldBe false
      BootstrapStepContinuation.matches(clean, advanced.copy(batchSequence = 7)) shouldBe false
      BootstrapStepContinuation.matches(clean, advanced.copy(gcCheckpoint = Some("sealed"))) shouldBe false
    }
    "discard an unsealed read view even when the scheduling grant was clean" in {
      val retry =
        clean.copy(
          phase = "SCANNING",
          window = Some("range_0_0"),
          manifest = None,
          upper = Some("64"),
          nextLower = Some("32"),
          recoveryAttempts = 1)
      // A retryable source failure can close all JDBC successfully while its RAW
      // pages still belong to the ended RR transaction. Clean release is not a seal.
      BootstrapStepContinuation.matches(retry, retry) shouldBe true
      BootstrapStepContinuation.needsReadViewRecovery(retry, windowSealed = false) shouldBe true
      BootstrapStepContinuation.needsReadViewRecovery(retry, windowSealed = true) shouldBe false
      BootstrapStepContinuation.needsReadViewRecovery(retry.copy(window = None), windowSealed = false) shouldBe false
      retry.recoveryAttempts shouldBe 1
    }
    "reject a missing seal once the Journal accepted its manifest or target pages" in {
      val window = clean.copy(phase = "SCANNING", window = Some("range_0_0"), manifest = None, appliedPage = 0)
      intercept[IllegalArgumentException] {
        BootstrapStepContinuation.needsReadViewRecovery(
          window.copy(manifest = Some("sealed-output-hash")),
          windowSealed = false)
      }
      intercept[IllegalArgumentException] {
        BootstrapStepContinuation.needsReadViewRecovery(window.copy(appliedPage = 1), windowSealed = false)
      }
      BootstrapStepContinuation.needsReadViewRecovery(
        window.copy(manifest = Some("sealed-output-hash"), appliedPage = 1),
        windowSealed = true) shouldBe false
    }
  }

  "a bounded bootstrap step result" should {
    "keep no-work tail distinct from terminal and unknown release" in {
      val idle = BootstrapStepResult(clean, didWork = false, releaseConfirmed = true, nextDelayMillis = 250)
      idle.phase shouldBe "STREAMING"
      idle.terminal shouldBe false
      idle.paused shouldBe false
      idle.didWork shouldBe false
      val unknown = BootstrapStepResult(
        clean.copy(phase = "PAUSED"),
        didWork = false,
        releaseConfirmed = false,
        nextDelayMillis = 0)
      unknown.terminal shouldBe true
      unknown.paused shouldBe true
      unknown.releaseConfirmed shouldBe false
    }
  }

  "pre-F restart recovery" should {
    "reset even when earlier windows were already completed" in {
      val scanning = clean.copy(phase = "SCANNING", deltaAfter = 0L, batchSequence = 0L)
      BootstrapStepContinuation.requiresBaselineReset(scanning, hasContinuation = false) shouldBe true
      BootstrapStepContinuation.requiresBaselineReset(scanning, hasContinuation = true) shouldBe false
    }
    "keep a durable streaming state on its existing L cursor" in {
      BootstrapStepContinuation.requiresBaselineReset(clean, hasContinuation = false) shouldBe false
      BootstrapStepContinuation.windowId("orders", 17, 2, 0) shouldBe "orders_17_2_0"
      BootstrapStepContinuation.windowId("orders", 18, 2, 0) should not be "orders_17_2_0"
    }
    "preserve the accepted F and replay cursor for a replacement runner after the baseline was sealed" in {
      val replaying = clean.copy(phase = "REPLAYING", fence = Some("orders_F"), deltaAfter = 175L)
      val activating = replaying.copy(phase = "ACTIVATING", deltaAfter = 240L)
      val canceling = activating.copy(phase = "CANCELING", cancelRequested = true)
      Vector(replaying, activating, canceling).foreach { progress =>
        BootstrapStepContinuation.requiresBaselineReset(progress, hasContinuation = false) shouldBe false
      }
    }
    "allow a baseline reset in SCANNING and reject it after the accepted F" in {
      BootstrapPhases.allowed("SCANNING", "SCANNING") shouldBe true
      BootstrapPhases.allowed("REPLAYING", "SCANNING") shouldBe false
      BootstrapPhases.allowed("ACTIVATING", "SCANNING") shouldBe false
      BootstrapPhases.allowed("STREAMING", "SCANNING") shouldBe false
    }
  }
}
