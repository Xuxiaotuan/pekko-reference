package cn.xuyinyin.magic.cdc.journal

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.persistence.testkit.PersistenceTestKitDurableStateStorePlugin
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

final class DurableStateBootstrapJournalSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit(
    "durable-state-bootstrap-spec",
    PersistenceTestKitDurableStateStorePlugin.config.withFallback(
      ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
    )
  )

  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  test("DurableStateBootstrapJournal enforces single-row revision CAS, non-regressing deltaAfter, and survives restart") {
    val pid   = DurableStateBootstrapJournal.persistenceIdFor("primary", "orders_06")
    val actor = testKit.spawn(DurableStateBootstrapJournal(pid))
    val readP = testKit.createTestProbe[BootstrapProgress]()
    val writeP = testKit.createTestProbe[DurableStateBootstrapJournal.WriteResult]()

    actor ! DurableStateBootstrapJournal.Read(readP.ref)
    val initial = readP.receiveMessage()
    initial.revision shouldBe 0L

    // Advance revision 0 -> 1 with deltaAfter = 100
    val p1 = initial.copy(revision = 1L, phase = "STREAMING", deltaAfter = 100L, batchSequence = 1L)
    actor ! DurableStateBootstrapJournal.Write(expectedRevision = 0L, p1, writeP.ref)
    val r1 = writeP.receiveMessage() match {
      case DurableStateBootstrapJournal.Accepted(receipt) =>
        DurableStateBootstrapJournal.isActorIssued(receipt) shouldBe true
        receipt.revision shouldBe 1L
        receipt.state.deltaAfter shouldBe 100L
        receipt
      case other => fail(s"expected Accepted, got $other")
    }

    // Stale writer with expectedRevision=0 is rejected
    actor ! DurableStateBootstrapJournal.Write(expectedRevision = 0L, p1.copy(revision = 2L, deltaAfter = 200L), writeP.ref)
    writeP.receiveMessage() shouldBe a[DurableStateBootstrapJournal.Rejected]

    // Regressing deltaAfter (100 -> 50) is rejected
    actor ! DurableStateBootstrapJournal.Write(expectedRevision = 1L, p1.copy(revision = 2L, deltaAfter = 50L), writeP.ref)
    writeP.receiveMessage() shouldBe a[DurableStateBootstrapJournal.Rejected]

    // Stop actor and reincarnate on the same persistenceId -> O(1) single-row recovery
    testKit.stop(actor)
    val recovered = testKit.spawn(DurableStateBootstrapJournal(pid))
    recovered ! DurableStateBootstrapJournal.Read(readP.ref)
    val afterRestart = readP.receiveMessage()
    afterRestart.revision shouldBe 1L
    afterRestart.phase shouldBe "STREAMING"
    afterRestart.deltaAfter shouldBe 100L
    r1.state shouldBe afterRestart
  }

  test("DurableStateBootstrapJournal lazily migrates legacy EventSourced progress on first read") {
    val pid    = DurableStateBootstrapJournal.persistenceIdFor("primary", "legacy_table_01")
    val legacy = BootstrapProgress(revision = 42L, phase = "STREAMING", deltaAfter = 9876L, batchSequence = 12L)
    val actor  = testKit.spawn(DurableStateBootstrapJournal(pid, legacyLoader = Some(() => Some(legacy))))
    val readP  = testKit.createTestProbe[BootstrapProgress]()

    actor ! DurableStateBootstrapJournal.Read(readP.ref)
    val migrated = readP.receiveMessage()
    migrated.revision shouldBe 42L
    migrated.deltaAfter shouldBe 9876L

    // Reincarnate WITHOUT legacyLoader -> state is now durably persisted in durable_state!
    testKit.stop(actor)
    val reincarnated = testKit.spawn(DurableStateBootstrapJournal(pid, legacyLoader = None))
    reincarnated ! DurableStateBootstrapJournal.Read(readP.ref)
    val persisted = readP.receiveMessage()
    persisted.revision shouldBe 42L
    persisted.deltaAfter shouldBe 9876L
  }

  test("MonotonicRevisionFence rejects delayed zombie Worker packets and never regresses observed_floor") {
    val fence = new MonotonicRevisionFence

    val a1 = fence.advance("consumer-1", floorSeq = 500L, journalRevision = 90L)
    a1.accepted shouldBe true
    a1.effectiveFloorSeq shouldBe 500L

    // Worker-2 takes over and advances to rev=91, floor=520
    val a2 = fence.advance("consumer-1", floorSeq = 520L, journalRevision = 91L)
    a2.accepted shouldBe true
    a2.effectiveFloorSeq shouldBe 520L

    // Delayed zombie Worker-1 packet (rev=90, floor=500 or even spoofed floor=999) MUST be rejected
    val zombie = fence.advance("consumer-1", floorSeq = 999L, journalRevision = 90L)
    zombie.accepted shouldBe false
    zombie.effectiveFloorSeq shouldBe 520L
    zombie.effectiveJournalRevision shouldBe 91L

    // Duplicate same-revision packet MUST also be rejected
    fence.advance("consumer-1", floorSeq = 600L, journalRevision = 91L).accepted shouldBe false
  }

  test("BootstrapJournal.durableState drop-in adapter enforces revision CAS, ReadPersistedProgress, and Cancel") {
    val taskId = "ds-dropin-01"
    val ref    = testKit.spawn(BootstrapJournal.durableState(taskId))
    val resP   = testKit.createTestProbe[BootstrapJournal.Result]()
    val progP  = testKit.createTestProbe[BootstrapProgress]()
    val rcptP  = testKit.createTestProbe[Option[BootstrapJournal.PersistedProgress]]()

    ref ! BootstrapJournal.Read(progP.ref)
    progP.receiveMessage().revision shouldBe 0L

    val s1 = BootstrapProgress(revision = 1L, phase = "QUEUED", definition = "def-1", executionId = "exec-1")
    ref ! BootstrapJournal.Write(expected = 0L, s1, resP.ref)
    resP.receiveMessage().accepted shouldBe true

    // Stale revision rejected
    ref ! BootstrapJournal.Write(expected = 0L, s1.copy(revision = 1L), resP.ref)
    resP.receiveMessage().accepted shouldBe false

    ref ! BootstrapJournal.ReadPersistedProgress(rcptP.ref)
    val receipt = rcptP.receiveMessage().get
    BootstrapJournal.isActorIssuedProgress(receipt) shouldBe true
    receipt.state.revision shouldBe 1L

    ref ! BootstrapJournal.Cancel(progP.ref)
    val canceled = progP.receiveMessage()
    canceled.cancelRequested shouldBe true
    canceled.phase shouldBe "CANCELING"
    canceled.revision shouldBe 2L

    // Reincarnate -> single durable_state row recovered in O(1)
    ref ! BootstrapJournal.Stop
    Thread.sleep(100L)
    val reopened = testKit.spawn(BootstrapJournal.durableState(taskId))
    reopened ! BootstrapJournal.Read(progP.ref)
    val reloaded = progP.receiveMessage()
    reloaded.revision shouldBe 2L
    reloaded.phase shouldBe "CANCELING"
    reloaded.cancelRequested shouldBe true
  }
}
