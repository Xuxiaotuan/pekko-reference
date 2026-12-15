package cn.xuyinyin.magic.cdc.journal

import cn.xuyinyin.magic.cdc.config.CdcProgressJson
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.persistence.testkit.PersistenceTestKitDurableStateStorePlugin
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.Await
import scala.concurrent.duration._

/**
 * v1.3 E2.1 Persistence Compatibility Fixture Suite.
 *
 * Stores golden N-1 JSON fixtures across all 7 operational lifecycle states
 * (`empty`, `scanning`, `replaying`, `streaming`, `paused`, `canceled`, `backlogged`)
 * — deliberately omitting newer N-only optional fields (`exhaustedPhase`, `gcCheckpoint`,
 * `recoveryPermit`, `recoveryReceiptDigest`) where N-1 did not emit them — and verifies:
 *   1. Lossless forward-compatible deserialization via `CdcProgressJson.decode` and canonical re-encoding.
 *   2. Monotonic revision CAS and legal phase-transition invariants in both `BootstrapJournal`
 *      (`EventSourcedBehavior`) and `DurableStateBootstrapJournal` (`DurableStateBehavior` lazy dual-read).
 *   3. Explicit downgrade-prohibition detection when N-only fields or phases are present.
 */
final class PersistenceCompatibilityFixtureSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {

  private val testKit = ActorTestKit(
    "persistence-compat-fixture-spec",
    PersistenceTestKitDurableStateStorePlugin.config.withFallback(
      ConfigFactory.parseString(
        """pekko.actor.provider = local
          |pekko.persistence.journal.plugin = "pekko.persistence.journal.inmem"
          |pekko.persistence.snapshot-store.plugin = "pekko.persistence.snapshot-store.local"
          |pekko.persistence.snapshot-store.local.dir = "target/persistence-compat-snapshots"
          |""".stripMargin
      ).withFallback(ConfigFactory.load("application-test"))
    )
  )

  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  /**
   * Golden N-1 serialized `BootstrapProgress` fixtures matching pre-upgrade flat JSON layout
   * (omitting optional fields that were null/absent in N-1).
   */
  private val GoldenNMinus1Fixtures: Vector[(String, String, BootstrapProgress)] = Vector(
    (
      "empty",
      """{"revision":1,"phase":"QUEUED","definition":"def-empty-v1","executionId":"exec-empty-1","planned":false,"index":0,"attempt":0,"appliedPage":0,"deltaAfter":0,"batchSequence":0,"completionRoot":"","recoveryAttempts":0,"cancelRequested":false}""",
      BootstrapProgress(
        revision = 1L,
        phase = "QUEUED",
        definition = "def-empty-v1",
        executionId = "exec-empty-1"
      )
    ),
    (
      "scanning",
      """{"revision":5,"phase":"SCANNING","definition":"def-scan-v1","executionId":"exec-scan-1","upper":"100000","planned":true,"nextLower":"25000","index":3,"attempt":1,"window":"w-3","manifest":"m-3","appliedPage":12,"deltaAfter":0,"batchSequence":0,"completionRoot":"","recoveryAttempts":0,"cancelRequested":false}""",
      BootstrapProgress(
        revision = 5L,
        phase = "SCANNING",
        definition = "def-scan-v1",
        executionId = "exec-scan-1",
        upper = Some("100000"),
        planned = true,
        nextLower = Some("25000"),
        index = 3L,
        attempt = 1,
        window = Some("w-3"),
        manifest = Some("m-3"),
        appliedPage = 12
      )
    ),
    (
      "replaying",
      """{"revision":9,"phase":"REPLAYING","definition":"def-replay-v1","executionId":"exec-replay-1","upper":"100000","planned":true,"nextLower":"100000","index":10,"attempt":0,"appliedPage":0,"fence":"fence-f-01","deltaAfter":4200,"batchSequence":17,"completionRoot":"root-hash-replay","recoveryAttempts":1,"cancelRequested":false}""",
      BootstrapProgress(
        revision = 9L,
        phase = "REPLAYING",
        definition = "def-replay-v1",
        executionId = "exec-replay-1",
        upper = Some("100000"),
        planned = true,
        nextLower = Some("100000"),
        index = 10L,
        fence = Some("fence-f-01"),
        deltaAfter = 4200L,
        batchSequence = 17L,
        completionRoot = "root-hash-replay",
        recoveryAttempts = 1
      )
    ),
    (
      "streaming",
      """{"revision":42,"phase":"STREAMING","definition":"def-stream-v1","executionId":"exec-stream-1","upper":"100000","planned":true,"nextLower":"100000","index":10,"attempt":0,"appliedPage":0,"fence":"fence-f-02","deltaAfter":98765,"batchSequence":310,"completionRoot":"root-hash-stream","recoveryAttempts":0,"cancelRequested":false}""",
      BootstrapProgress(
        revision = 42L,
        phase = "STREAMING",
        definition = "def-stream-v1",
        executionId = "exec-stream-1",
        upper = Some("100000"),
        planned = true,
        nextLower = Some("100000"),
        index = 10L,
        fence = Some("fence-f-02"),
        deltaAfter = 98765L,
        batchSequence = 310L,
        completionRoot = "root-hash-stream"
      )
    ),
    (
      "paused",
      """{"revision":14,"phase":"PAUSED","definition":"def-paused-v1","executionId":"exec-paused-1","upper":"50000","planned":true,"nextLower":"50000","index":5,"attempt":0,"appliedPage":0,"fence":"fence-f-03","deltaAfter":500,"batchSequence":4,"completionRoot":"root-hash-paused","recoveryAttempts":3,"cancelRequested":false,"failure":"automatic_recovery_exhausted"}""",
      BootstrapProgress(
        revision = 14L,
        phase = "PAUSED",
        definition = "def-paused-v1",
        executionId = "exec-paused-1",
        upper = Some("50000"),
        planned = true,
        nextLower = Some("50000"),
        index = 5L,
        fence = Some("fence-f-03"),
        deltaAfter = 500L,
        batchSequence = 4L,
        completionRoot = "root-hash-paused",
        recoveryAttempts = 3,
        failure = Some(ExecutionFailure.BudgetExhausted)
      )
    ),
    (
      "canceled",
      """{"revision":21,"phase":"CANCELED","definition":"def-cancel-v1","executionId":"exec-cancel-1","planned":true,"index":2,"attempt":0,"appliedPage":0,"deltaAfter":120,"batchSequence":2,"completionRoot":"root-hash-cancel","recoveryAttempts":0,"cancelRequested":true}""",
      BootstrapProgress(
        revision = 21L,
        phase = "CANCELED",
        definition = "def-cancel-v1",
        executionId = "exec-cancel-1",
        planned = true,
        index = 2L,
        deltaAfter = 120L,
        batchSequence = 2L,
        completionRoot = "root-hash-cancel",
        cancelRequested = true
      )
    ),
    (
      "backlogged",
      """{"revision":77,"phase":"STREAMING","definition":"def-backlog-v1","executionId":"exec-backlog-1","upper":"250000","planned":true,"nextLower":"250000","index":25,"attempt":0,"appliedPage":0,"fence":"fence-f-04","deltaAfter":180500,"batchSequence":640,"completionRoot":"root-hash-backlog","recoveryAttempts":2,"cancelRequested":false,"failure":"transient_infrastructure"}""",
      BootstrapProgress(
        revision = 77L,
        phase = "STREAMING",
        definition = "def-backlog-v1",
        executionId = "exec-backlog-1",
        upper = Some("250000"),
        planned = true,
        nextLower = Some("250000"),
        index = 25L,
        fence = Some("fence-f-04"),
        deltaAfter = 180500L,
        batchSequence = 640L,
        completionRoot = "root-hash-backlog",
        recoveryAttempts = 2,
        failure = Some(ExecutionFailure.Transient)
      )
    )
  )

  private def requiresVersionN(p: BootstrapProgress): Boolean =
    p.phase == "RECOVERY_PENDING" ||
      p.exhaustedPhase.nonEmpty ||
      p.gcCheckpoint.nonEmpty ||
      p.recoveryReceiptDigest.nonEmpty ||
      p.recoveryAttempts > 3

  "Golden N-1 persistence compatibility fixtures (v1.3 E2.1)" should {

    "deserialize all 7 N-1 lifecycle states losslessly and preserve canonical JSON round-trip" in {
      GoldenNMinus1Fixtures.size shouldBe 7
      GoldenNMinus1Fixtures.foreach { case (label, rawJson, expected) =>
        withClue(s"fixture=$label: ") {
          val decoded = CdcProgressJson.decode(rawJson)
          decoded shouldBe expected
          decoded.exhaustedPhase shouldBe None
          decoded.gcCheckpoint shouldBe None
          decoded.recoveryPermit shouldBe None
          decoded.recoveryReceiptDigest shouldBe None

          val reEncoded = CdcProgressJson.encode(decoded)
          CdcProgressJson.decode(reEncoded) shouldBe expected
        }
      }
    }

    "migrate every N-1 fixture cleanly into DurableStateBootstrapJournal and enforce monotonic revision & deltaAfter invariants" in {
      val readP  = testKit.createTestProbe[BootstrapProgress]()
      val writeP = testKit.createTestProbe[DurableStateBootstrapJournal.WriteResult]()

      GoldenNMinus1Fixtures.foreach { case (label, rawJson, expected) =>
        withClue(s"durable-state migration fixture=$label: ") {
          val decoded = CdcProgressJson.decode(rawJson)
          val pid     = DurableStateBootstrapJournal.persistenceIdFor("compat-cap", s"fixture-$label-${System.nanoTime()}")
          val actor   = testKit.spawn(DurableStateBootstrapJournal(pid, legacyLoader = Some(() => Some(decoded))))

          // 1. Lazy dual-read persists N-1 state into DurableStateBehavior
          actor ! DurableStateBootstrapJournal.Read(readP.ref)
          readP.receiveMessage() shouldBe expected

          // 2. Restart without legacyLoader -> durable_state row is authoritative
          testKit.stop(actor)
          val reopened = testKit.spawn(DurableStateBootstrapJournal(pid, legacyLoader = None))
          reopened ! DurableStateBootstrapJournal.Read(readP.ref)
          val recovered = readP.receiveMessage()
          recovered shouldBe expected

          // 3. Stale revision CAS (expected = revision - 1) MUST be rejected
          reopened ! DurableStateBootstrapJournal.Write(
            expectedRevision = recovered.revision - 1L,
            next = recovered.copy(revision = recovered.revision + 1L),
            replyTo = writeP.ref)
          writeP.receiveMessage() shouldBe a[DurableStateBootstrapJournal.Rejected]

          // 4. Non-consecutive revision jump (revision + 2) MUST be rejected
          reopened ! DurableStateBootstrapJournal.Write(
            expectedRevision = recovered.revision,
            next = recovered.copy(revision = recovered.revision + 2L),
            replyTo = writeP.ref)
          writeP.receiveMessage() shouldBe a[DurableStateBootstrapJournal.Rejected]

          // 5. deltaAfter regression MUST be rejected when deltaAfter > 0
          if (recovered.deltaAfter > 0L) {
            reopened ! DurableStateBootstrapJournal.Write(
              expectedRevision = recovered.revision,
              next = recovered.copy(revision = recovered.revision + 1L, deltaAfter = recovered.deltaAfter - 1L),
              replyTo = writeP.ref)
            writeP.receiveMessage() shouldBe a[DurableStateBootstrapJournal.Rejected]
          }

          // 6. Monotonic advance succeeds and increments revision by exactly +1
          val advanced = recovered.copy(
            revision = recovered.revision + 1L,
            deltaAfter = recovered.deltaAfter + 10L,
            batchSequence = recovered.batchSequence + 1L)
          reopened ! DurableStateBootstrapJournal.Write(
            expectedRevision = recovered.revision,
            next = advanced,
            replyTo = writeP.ref)
          writeP.receiveMessage() match {
            case DurableStateBootstrapJournal.Accepted(receipt) =>
              receipt.revision shouldBe (expected.revision + 1L)
              receipt.state.deltaAfter shouldBe (expected.deltaAfter + 10L)
            case other => fail(s"expected Accepted, got $other")
          }
          testKit.stop(reopened)
        }
      }
    }

    "enforce monotonic phase transition graph and reject illegal backward phase jumps" in {
      // Legal forward transitions
      BootstrapPhases.allowed("QUEUED", "SCANNING") shouldBe true
      BootstrapPhases.allowed("SCANNING", "REPLAYING") shouldBe true
      BootstrapPhases.allowed("SCANNING", "ACTIVATING") shouldBe true
      BootstrapPhases.allowed("REPLAYING", "ACTIVATING") shouldBe true
      BootstrapPhases.allowed("ACTIVATING", "STREAMING") shouldBe true
      BootstrapPhases.allowed("STREAMING", "PAUSED") shouldBe true
      BootstrapPhases.allowed("STREAMING", "CANCELING") shouldBe true
      BootstrapPhases.allowed("CANCELING", "CANCELED") shouldBe true

      // Illegal backward or skip transitions MUST be rejected
      BootstrapPhases.allowed("QUEUED", "STREAMING") shouldBe false
      BootstrapPhases.allowed("REPLAYING", "SCANNING") shouldBe false
      BootstrapPhases.allowed("STREAMING", "SCANNING") shouldBe false
      BootstrapPhases.allowed("STREAMING", "REPLAYING") shouldBe false
      BootstrapPhases.allowed("CANCELED", "QUEUED") shouldBe false
      BootstrapPhases.allowed("CANCELED", "STREAMING") shouldBe false
      BootstrapPhases.allowed("CANCELED", "PAUSED") shouldBe false
      BootstrapPhases.allowed("PAUSED", "STREAMING") shouldBe false
      BootstrapPhases.allowed("RECOVERY_PENDING", "STREAMING") shouldBe false
    }

    "flag N-only persisted features as non-downgradeable to N-1 and enforce strict monotonic recoveryAttempts in BootstrapJournal" in {
      implicit val ec: scala.concurrent.ExecutionContext             = testKit.system.executionContext
      implicit val scheduler: org.apache.pekko.actor.typed.Scheduler = testKit.system.scheduler

      // None of the golden N-1 fixtures require N-only rollback protection
      GoldenNMinus1Fixtures.foreach { case (label, rawJson, _) =>
        withClue(s"N-1 fixture=$label should not require N-only fields: ") {
          requiresVersionN(CdcProgressJson.decode(rawJson)) shouldBe false
        }
      }

      // N-only states (exhaustedPhase, gcCheckpoint, RECOVERY_PENDING, recoveryAttempts > 3) MUST prohibit N-1 downgrade
      val streamingN1 = CdcProgressJson.decode(GoldenNMinus1Fixtures.find(_._1 == "streaming").get._2)
      requiresVersionN(streamingN1.copy(gcCheckpoint = Some("""{"proof":"v2"}"""))) shouldBe true
      requiresVersionN(streamingN1.copy(phase = "PAUSED", exhaustedPhase = Some("REPLAYING"))) shouldBe true
      requiresVersionN(streamingN1.copy(phase = "RECOVERY_PENDING", recoveryReceiptDigest = Some("a" * 64))) shouldBe true
      requiresVersionN(streamingN1.copy(recoveryAttempts = 5)) shouldBe true

      // Live EventSourced BootstrapJournal rejects recoveryAttempts regression and illegal phase jumps
      val ref    = testKit.spawn(BootstrapJournal("compat-es-" + System.nanoTime()))
      val access = new BootstrapJournalAccess(ref)

      val s1 = Await.result(
        access.update(_.copy(phase = "SCANNING", definition = "def-es", executionId = "exec-es", planned = true, recoveryAttempts = 2)),
        10.seconds)
      s1.revision shouldBe 1L
      s1.phase shouldBe "SCANNING"

      // Regressing recoveryAttempts (2 -> 1) MUST fail with checkpoint_rejected
      val err1 = intercept[CdcExecutionException](
        Await.result(access.update(_.copy(recoveryAttempts = 1)), 10.seconds))
      err1.failure.code shouldBe ExecutionFailure.CheckpointRejected

      // Skipping REPLAYING/ACTIVATING directly to STREAMING MUST fail with checkpoint_rejected
      val err2 = intercept[CdcExecutionException](
        Await.result(access.update(_.copy(phase = "STREAMING")), 10.seconds))
      err2.failure.code shouldBe ExecutionFailure.CheckpointRejected

      testKit.stop(ref)
    }
  }
}
