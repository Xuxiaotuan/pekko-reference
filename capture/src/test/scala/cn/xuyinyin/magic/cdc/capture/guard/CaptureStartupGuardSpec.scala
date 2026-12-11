package cn.xuyinyin.magic.cdc.capture.guard

import cn.xuyinyin.magic.testkit.STSpec

class CaptureStartupGuardSpec extends STSpec {
  private val checkpointKey = """["capture",{"server":"capture"}]"""
  private def checkpoint(snapshot: String = "") = CaptureCheckpoint.decode(
    "capture",
    Vector(
      checkpointKey ->
        ("""{"file":"binlog.000003","pos":120""" + snapshot + "}")))
  private def facts = CaptureRecoveryFacts(
    existingDomain = false,
    hasEvidence = false,
    hasBoundaries = false,
    hasUnboundMarkers = false,
    controlPresent = false,
    historyPresent = false,
    checkpoint = CaptureCheckpoint.missing,
    coverageVerified = false)

  "startup recovery" should {
    "allow a new domain while rejecting an uncertain legacy marker" in {
      CaptureStartupGuard.classify(facts) shouldBe None
      CaptureStartupGuard.classify(
        facts.copy(existingDomain = true, controlPresent = true, hasUnboundMarkers = true)) shouldBe Some(
        "UNBOUND_MARKER_UNPROVEN")
    }
    "pause an existing B with INITIAL before any SDK restart" in {
      CaptureStartupGuard.classify(
        facts.copy(
          existingDomain = true,
          controlPresent = true,
          hasBoundaries = true,
          hasEvidence = true,
          historyPresent = true,
          checkpoint = CaptureCheckpoint
            .decode("capture", Vector(checkpointKey -> """{"file":"binlog.000003","pos":120,"snapshot":"INITIAL"}""")),
          coverageVerified = true)) shouldBe Some("INITIAL_WITH_COMMITMENT")
    }
    "never rebuild an old missing control table or silently replace missing D" in {
      CaptureStartupGuard.classify(facts.copy(existingDomain = true)) shouldBe Some("CONTROL_TABLE_MISSING")
      CaptureStartupGuard.classify(
        facts
          .copy(existingDomain = true, controlPresent = true, hasEvidence = true, historyPresent = true)) shouldBe Some(
        "CHECKPOINT_MISSING")
    }
    "require history and L coverage for a completed checkpoint" in {
      val old = facts.copy(
        existingDomain = true,
        controlPresent = true,
        hasEvidence = true,
        hasBoundaries = true,
        checkpoint = checkpoint())
      CaptureStartupGuard.classify(old) shouldBe Some("SCHEMA_HISTORY_MISSING")
      CaptureStartupGuard.classify(old.copy(historyPresent = true)) shouldBe Some("CHECKPOINT_UNCOVERED")
      CaptureStartupGuard.classify(old.copy(historyPresent = true, coverageVerified = true)) shouldBe None
    }
    "allow an incomplete schema-only start without an accepted boundary" in {
      val initial = CaptureCheckpoint.decode(
        "capture",
        Vector(checkpointKey -> """{"file":"binlog.000003","pos":120,"snapshot":"INITIAL"}"""))
      CaptureStartupGuard.classify(
        facts.copy(
          existingDomain = true,
          controlPresent = true,
          hasEvidence = true,
          historyPresent = true,
          checkpoint = initial,
          coverageVerified = true)) shouldBe None
    }
  }
  "checkpoint decoding" should {
    "reject ambiguous keys, wrong partitions and unknown snapshot states" in {
      CaptureCheckpoint
        .decode("capture", Vector(checkpointKey -> "{}", checkpointKey -> "{}"))
        .status shouldBe "INVALID"
      CaptureCheckpoint
        .decode("capture", Vector("""["capture",{"server":"other"}]""" -> """{"file":"binlog.000003","pos":120}"""))
        .status shouldBe "INVALID"
      for (value <- Vector("true", "\"last\"", "0", "\"UNKNOWN\""))
        CaptureCheckpoint
          .decode("capture", Vector(checkpointKey -> s"""{"file":"binlog.000003","pos":120,"snapshot":$value}"""))
          .status shouldBe "INVALID"
      checkpoint().status shouldBe "COMPLETE"
    }
  }
  "admission evidence" should {
    "require the current ACK, actual D, completed lifecycle and matching attempt" in {
      CaptureStartupGuard.ready("COMPLETED", "MISSING", checkpoint(), 10, 11, 11) shouldBe true
      CaptureStartupGuard.ready("COMPLETED", "MISSING", checkpoint(), 10, 10, 11) shouldBe false
      CaptureStartupGuard.ready("COMPLETED", "MISSING", checkpoint(), 10, 12, 11) shouldBe false
      CaptureStartupGuard.ready("RUNNING", "MISSING", checkpoint(), 10, 11, 11) shouldBe false
      CaptureStartupGuard.ready("SKIPPED", "INITIAL", checkpoint(), 10, 11, 11) shouldBe false
      CaptureStartupGuard.ready("SKIPPED", "COMPLETE", checkpoint(), 10, 11, 11) shouldBe true
    }
    "never turn a stopping attempt back into ready" in {
      val state = new CaptureStartupState("attempt")
      state.starting("MISSING", 10)
      state.stop()
      state.observed("COMPLETED", checkpoint(), 11, 11)
      state.evidence.phase shouldBe "STOPPING"
    }
    "admit on the durable ACK chain after the grace window when no consumer confirmed" in {
      val state = new CaptureStartupState("attempt", admissionGraceMillis = 0L)
      state.starting("COMPLETE", 10)
      state.observed("COMPLETED", checkpoint(), 11, 0)
      state.evidence.phase shouldBe "ADMISSION_READY"
    }
    "stay unpromoted inside the grace window and never admit below the entry floor" in {
      val state = new CaptureStartupState("attempt", admissionGraceMillis = 60000L)
      state.starting("COMPLETE", 10)
      state.observed("COMPLETED", checkpoint(), 11, 0)
      state.evidence.phase shouldBe "STARTING"

      val floorState = new CaptureStartupState("attempt", admissionGraceMillis = 0L)
      floorState.starting("COMPLETE", 10)
      floorState.observed("COMPLETED", checkpoint(), 9, 0)
      floorState.evidence.phase shouldBe "STARTING"
    }
    "admit when the verified chain sits exactly on the entry floor" in {
      // A live reader samples floor and durable from the same ACK head, so they are equal; with a strict `>` nothing
      // could ever be admitted.
      val state = new CaptureStartupState("attempt", admissionGraceMillis = 0L)
      state.starting("COMPLETE", 27237)
      state.observed("SKIPPED", checkpoint(), 27237, 0)
      state.evidence.phase shouldBe "ADMISSION_READY"
    }
    "recover from a start-up verdict that only said 'not ready yet'" in {
      // The wiped-domain case: the state schema is being created, so classify sees a missing table, and the pause used
      // to be terminal - pods ready, HTTP 200, every subscription rejected with CAPTURE_STARTING, forever.
      val state = new CaptureStartupState("attempt", admissionGraceMillis = 0L)
      state.starting("MISSING", 0)
      state.pause("CONTROL_TABLE_MISSING")
      state.observed("COMPLETED", CaptureCheckpoint.missing, 0, 0)
      state.evidence.phase shouldBe "ADMISSION_READY"
    }
    "keep a coverage failure pinned even though the clock moved" in {
      val state = new CaptureStartupState("attempt", admissionGraceMillis = 0L)
      state.starting("COMPLETE", 10)
      state.pause("CHECKPOINT_UNCOVERED")
      state.observed("COMPLETED", checkpoint(), 11, 11)
      state.evidence.phase shouldBe "PAUSED_UNPROVEN"
      state.evidence.reasonCode shouldBe Some("CHECKPOINT_UNCOVERED")
    }
    "keep admission once granted instead of re-deciding it on every heartbeat" in {
      // The flip-flop: admit on one sample, then the next sample (snapshot UNKNOWN, no checkpoint) collapses it back
      // to STARTING, so roughly half of the samples `requireAdmission` reads say "not ready".
      val state = new CaptureStartupState("attempt", admissionGraceMillis = 0L)
      state.starting("MISSING", 0)
      state.observed("UNKNOWN", CaptureCheckpoint.missing, 0, 0)
      state.evidence.phase shouldBe "ADMISSION_READY"
      state.observed("UNKNOWN", CaptureCheckpoint.missing, 0, 0)
      state.evidence.phase shouldBe "ADMISSION_READY"
      state.observed("STARTING", CaptureCheckpoint.missing, 0, 0)
      state.evidence.phase shouldBe "ADMISSION_READY"
    }
    "still revoke admission when the domain is explicitly paused" in {
      val state = new CaptureStartupState("attempt", admissionGraceMillis = 0L)
      state.starting("MISSING", 0)
      state.observed("UNKNOWN", CaptureCheckpoint.missing, 0, 0)
      state.evidence.phase shouldBe "ADMISSION_READY"
      state.pause("CHECKPOINT_UNCOVERED")
      state.evidence.phase shouldBe "PAUSED_UNPROVEN"
    }
  }
}
