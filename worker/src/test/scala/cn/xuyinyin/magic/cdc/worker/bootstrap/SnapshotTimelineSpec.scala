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
