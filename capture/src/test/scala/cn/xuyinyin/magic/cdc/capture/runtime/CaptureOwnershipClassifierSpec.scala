package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.testkit.STSpec

/**
 * The ownership decision table is the entire takeover path now, so it is asserted rather than left
 * implicit in a chain of `if`s inside an actor.
 *
 * Background: the idle capture pod used to host nothing (Cluster Sharding, one active incarnation),
 * so it could not observe a lock release and only woke after gossip removed the dead member. Every
 * pod now probes the lease row plus the source `GET_LOCK`, and this is what the probe concludes.
 */
class CaptureOwnershipClassifierSpec extends STSpec {

  private val now = 1_700_000_000_000L

  private def classify(
      state: Option[String],
      updatedAt: Long = now - 500L,
      leaseExpiresAt: Option[Long] = Some(now + 4000L),
      lockFree: Boolean = false,
      grace: Long = CaptureOwnershipClassifier.DefaultAcquireGraceMillis): CaptureOwnership =
    CaptureOwnershipClassifier.classify(
      locallyActive = false,
      state = state,
      updatedAt = Some(updatedAt),
      leaseExpiresAt = leaseExpiresAt,
      now = now,
      sourceLockFree = () => lockFree,
      acquireGraceMillis = grace)

  "a capture ownership probe" should {

    "keep the domain on the pod that already runs it" in {
      CaptureOwnershipClassifier.classify(
        locallyActive = true,
        state = Some("ACTIVE"),
        updatedAt = Some(now),
        leaseExpiresAt = Some(now + 4000L),
        now = now,
        sourceLockFree = () => false) shouldBe CaptureOwnership.ActiveLocally
    }

    "claim a capture that has never been owned" in {
      classify(state = None) shouldBe CaptureOwnership.Takeable
    }

    "claim a capture whose owner released it, without touching the source" in {
      var probed = false
      val out = CaptureOwnershipClassifier.classify(
        locallyActive = false,
        state = Some("STOPPED"),
        updatedAt = Some(now - 100L),
        leaseExpiresAt = None,
        now = now,
        sourceLockFree = () => { probed = true; false })
      out shouldBe CaptureOwnership.Takeable
      // A graceful stop is already decisive; asking the source would just add a round trip to the
      // one path that is supposed to be fastest.
      probed shouldBe false
    }

    "claim a capture whose lease has expired (owner stopped heartbeating)" in {
      classify(state = Some("ACTIVE"), leaseExpiresAt = Some(now - 1L)) shouldBe CaptureOwnership.Takeable
    }

    "claim a SIGKILLed owner the moment its source session is gone" in {
      // The lease still says ACTIVE and has not expired (TTL is 5 s), which used to hold the successor
      // back. The lock died with the socket, so this is the sub-second path.
      val expired = classify(state = Some("ACTIVE"), leaseExpiresAt = Some(now + 4000L), lockFree = true)
      expired shouldBe CaptureOwnership.Takeable
    }

    "leave a live owner alone" in {
      classify(state = Some("ACTIVE"), leaseExpiresAt = Some(now + 4000L), lockFree = false) shouldBe
        CaptureOwnership.HeldByLiveOwner
    }

    "wait for a peer that is inside startDomain rather than stealing its bootstrap" in {
      classify(state = Some("ACQUIRING"), updatedAt = now - 1500L, leaseExpiresAt = None, lockFree = true) shouldBe
        CaptureOwnership.Initializing(1500L)
    }

    "take over from a peer that died mid-bootstrap once the grace window has passed" in {
      classify(
        state = Some("ACQUIRING"),
        updatedAt = now - 30_000L,
        leaseExpiresAt = None,
        lockFree = true) shouldBe CaptureOwnership.Takeable
    }

    "keep waiting for a peer that died mid-bootstrap but whose session is somehow still open" in {
      classify(
        state = Some("ACQUIRING"),
        updatedAt = now - 30_000L,
        leaseExpiresAt = None,
        lockFree = false) shouldBe CaptureOwnership.HeldByLiveOwner
    }

    "treat an unknown release state like a live owner until the lock is gone" in {
      classify(state = Some("UNKNOWN"), leaseExpiresAt = None, lockFree = false) shouldBe
        CaptureOwnership.HeldByLiveOwner
      classify(state = Some("UNKNOWN"), leaseExpiresAt = None, lockFree = true) shouldBe
        CaptureOwnership.Takeable
    }

    "never re-acquire while the pod itself is handing the capture over" in {
      // During CoordinatedShutdown the local probe must not race the successor for the very lease this
      // pod just released - it would restart the domain in a dying JVM.
      CaptureOwnershipClassifier.classify(
        locallyActive = false,
        state = Some("DRAINING"),
        updatedAt = Some(now),
        leaseExpiresAt = None,
        now = now,
        sourceLockFree = () => true,
        draining = true) shouldBe CaptureOwnership.Draining
    }

    "treat DRAINING differently depending on whether it carries a deadline" in {
      // A drain WITH a deadline and a live session is still respected: the owner is closing its reader.
      classify(state = Some("DRAINING"), leaseExpiresAt = Some(now + 2000L), lockFree = false) shouldBe
        CaptureOwnership.HeldByLiveOwner
      // With no deadline at all, the owner announced its exit and then died. Waiting for its source lock
      // is pointless: MySQL keeps a silently dead session (and its `GET_LOCK`) for hours.
      classify(state = Some("DRAINING"), leaseExpiresAt = None, lockFree = false) shouldBe
        CaptureOwnership.Takeable
      // A deadline that has passed is the ordinary path.
      classify(state = Some("DRAINING"), leaseExpiresAt = Some(now - 1L), lockFree = false) shouldBe
        CaptureOwnership.Takeable
    }
  }

  "the owner lock probe" should {

    "ask the server that actually holds the lock" in {
      // MySQL takes `GET_LOCK` on the state connection, so asking the source returns NULL and every
      // owner looks dead. That is not a theoretical mix-up: it made every idle pod steal the lease once
      // per heartbeat (`owner_epoch` hit 1393 in under a minute on the lab cluster).
      SourceCaptureEngineFactory.ownerLockLivesOnState("mysql") shouldBe true
      SourceCaptureEngineFactory.ownerLockLivesOnState("postgres") shouldBe false
    }

    "build exactly the names the engines take" in {
      SourceCaptureEngineFactory.ownerLockName("mysql", "primary", "abc") shouldBe "pekko_capture_primary_abc"
      SourceCaptureEngineFactory.ownerLockName("postgres", "primary", "abc") shouldBe "pekko_pg_capture_primary_abc"
    }
  }
}
