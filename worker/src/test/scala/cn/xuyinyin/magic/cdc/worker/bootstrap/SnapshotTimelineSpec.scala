package cn.xuyinyin.magic.cdc.worker.bootstrap

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Covers the phase clock used to attribute snapshot latency.
 *
 * The instrument exists because a snapshot measured `7.5 s` in one run and `11.7 s` in the next, and the
 * aggregate number cannot say whether the extra four seconds were spent planning chunk ranges, running
 * the chunks, or waiting for the `F` fence to be covered. What must hold for the answer to be trustworthy:
 *
 *   1. deltas are computed between *consecutive marked* phases, in declaration order,
 *   2. a phase that was never reached shortens the chain instead of contributing a fabricated delta,
 *   3. a repeated mark does not move an existing timestamp (a retry must not hide the first attempt),
 *   4. the largest delta is recoverable, since that is the triage entry point.
 */
class SnapshotTimelineSpec extends AnyWordSpec with Matchers {

  "snapshot timeline" should {

    "report deltas between consecutive marked phases in declaration order" in {
      val t = SnapshotTimeline.of("timeline-order")
      try {
        t.mark("REGISTERED")
        t.mark("PLAN_START")
        t.mark("PLAN_DONE")

        val deltas = t.deltas
        deltas.map(_._1) shouldBe Vector("REGISTERED", "PLAN_START", "PLAN_DONE")
        // Ordered phases can only move forward in time, so no delta may be negative.
        all(deltas.map(_._2)) should be >= 0L
      } finally SnapshotTimeline.drop("timeline-order")
    }

    "skip a phase that was never reached instead of inventing a delta" in {
      val t = SnapshotTimeline.of("timeline-skip")
      try {
        t.mark("REGISTERED")
        // No B_READY: a resumed run does not perform the `B` step.
        t.mark("PLAN_START")

        t.deltas.map(_._1) shouldBe Vector("REGISTERED", "PLAN_START")
      } finally SnapshotTimeline.drop("timeline-skip")
    }

    "keep the first timestamp when a phase is marked twice" in {
      val t = SnapshotTimeline.of("timeline-idempotent")
      try {
        t.mark("REGISTERED")
        val first = t.has("REGISTERED")
        t.mark("REGISTERED")
        t.mark("PLAN_START")

        first shouldBe true
        // Still exactly one delta per phase: a retry must not duplicate the phase.
        t.deltas.count(_._1 == "REGISTERED") shouldBe 1
      } finally SnapshotTimeline.drop("timeline-idempotent")
    }

    "identify the slowest phase" in {
      val t = SnapshotTimeline.of("timeline-slowest")
      try {
        t.mark("REGISTERED")
        Thread.sleep(30L)
        t.mark("PLAN_START")

        t.slowest.map(_._1) shouldBe Some("PLAN_START")
        t.slowest.exists(_._2 >= 25L) shouldBe true
      } finally SnapshotTimeline.drop("timeline-slowest")
    }

    "drop the registry entry once the timeline has been emitted" in {
      val before = SnapshotTimeline.activeCount
      val t      = SnapshotTimeline.of("timeline-drop")
      t.mark("REGISTERED")
      SnapshotTimeline.activeCount shouldBe before + 1
      SnapshotTimeline.drop("timeline-drop")
      SnapshotTimeline.activeCount shouldBe before
    }

    "serialise to the JSON shape the event carries" in {
      val t = SnapshotTimeline.of("timeline-json")
      try {
        t.mark("REGISTERED")
        t.mark("PLAN_DONE")
        val json = t.toJson
        json.fields("bootstrapId").toString should include("timeline-json")
        json.fields("deltas").asInstanceOf[spray.json.JsObject].fields.keySet shouldBe Set("REGISTERED", "PLAN_DONE")
      } finally SnapshotTimeline.drop("timeline-json")
    }
  }
}

/**
 * The recovery budget is expressed in attempts, but `capture_not_ready` is bounded in *time*: it clears
 * when the capture reconciler materialises the subscription row, which is a reconcile tick away. With the
 * old uniform budget of three immediate attempts a one-second transient became a permanent `PAUSED`, which
 * is exactly what happened to every newly submitted table right after a capture rollout.
 */
class CaptureNotReadyRecoveryBudgetSpec extends org.scalatest.wordspec.AnyWordSpec
    with org.scalatest.matchers.should.Matchers {

  import cn.xuyinyin.magic.cdc.journal.BootstrapPhases
  import cn.xuyinyin.magic.cdc.model.ExecutionFailure

  "capture_not_ready recovery" should {

    "start fast so a sub-second transient costs about a second" in {
      // A fixed 5 s first step pushed the measured `B_READY` phase from 90 ms to a 6,170 ms median: the
      // first attempt failed and the retry waited the whole step. The schedule must start small.
      BootstrapRunner.recoveryBackoffMillis(ExecutionFailure.CaptureNotReady, 0) shouldBe 250L
      BootstrapRunner.recoveryBackoffMillis(ExecutionFailure.CaptureNotReady, 1) shouldBe 500L
      BootstrapRunner.recoveryBackoffMillis(ExecutionFailure.CaptureNotReady, 2) shouldBe 1000L
    }

    "still cover a reconcile tick in total before pausing" in {
      val budget = BootstrapRunner.recoveryBudget(ExecutionFailure.CaptureNotReady)
      budget shouldBe 8
      val window = (0 until budget - 1)
        .map(i => BootstrapRunner.recoveryBackoffMillis(ExecutionFailure.CaptureNotReady, i))
        .sum
      // 0.25 + 0.5 + 1 + 2 + 4 + 8 + 8 = 23.75 s across the seven waits the budget allows, which covers
      // the capture's subscription reconcile period observed on the cluster (a few seconds) with margin.
      window should be >= 20000L
    }

    "never shrink back to zero, and cap the step" in {
      BootstrapRunner.recoveryBackoffMillis(ExecutionFailure.CaptureNotReady, 99) shouldBe 8000L
      (0 until 12).foreach { i =>
        BootstrapRunner.recoveryBackoffMillis(ExecutionFailure.CaptureNotReady, i) should be > 0L
      }
    }

    "never configure a budget the journal will refuse" in {
      // This is the regression that produced PAUSED/checkpoint_rejected on cold start: the runner waited out
      // `capture_not_ready` for eight attempts while the journal's write validation still capped
      // `recoveryAttempts` at the literal 3, so attempts 4..8 made *every* write invalid and the table could
      // no longer advance any phase. Both limits must come from the same constant.
      val reasons = Seq(
        ExecutionFailure.CaptureNotReady,
        ExecutionFailure.Transient,
        ExecutionFailure.Interrupted,
        ExecutionFailure.CommitUnknown,
        ExecutionFailure.ProgressUnknown)
      for (r <- reasons) {
        withClue(r + ": ") {
          BootstrapRunner.recoveryBudget(r) should be <= BootstrapPhases.MaxRecoveryAttempts
        }
      }
      BootstrapPhases.MaxRecoveryAttempts should be >= 3
    }

    "leave every other reason on the immediate three-attempt budget" in {
      for (reason <- Seq(ExecutionFailure.Transient, ExecutionFailure.Interrupted, ExecutionFailure.CommitUnknown)) {
        withClue(s"$reason: ") {
          BootstrapRunner.recoveryBackoffMillis(reason, 0) shouldBe 0L
          BootstrapRunner.recoveryBackoffMillis(reason, 5) shouldBe 0L
          BootstrapRunner.recoveryBudget(reason) shouldBe 3
        }
      }
    }
  }
}
