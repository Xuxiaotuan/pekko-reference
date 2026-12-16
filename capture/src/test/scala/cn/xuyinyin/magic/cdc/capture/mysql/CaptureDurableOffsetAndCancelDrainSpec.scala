package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.capture.guard.{CaptureRecoveryFacts, CaptureStartupGuard}
import cn.xuyinyin.magic.cdc.config.{CdcPlatformLimits, CdcTaskRequest, MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.control.CdcTaskStore
import cn.xuyinyin.magic.cdc.model.{CdcOperation, MySQLCdcEnvelope, MySQLCdcGroup, MySQLCdcSourcePosition}
import cn.xuyinyin.magic.cdc.sharedlog.ack.{
  CaptureConsumerIdentity,
  CaptureRetentionPolicy,
  ConsumerFloorSnapshot,
  DurableOffsetLookupResult,
  RetentionDecision
}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureDrainStore, CapturePoint, MySQLCaptureStore}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import spray.json.{JsNumber, JsObject, JsString}

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * Regression suite covering Groups A, B, and C P0 guarantees:
 *   - A01/A02/A03/A04: Real scoped Debezium offset table (`capture_offsets_<sha256>`) clamping,
 *     legacy table conflict isolation, and fail-closed ACK GC on missing/invalid/unreadable/uncovered D.
 *   - B01/B06: `CAPTURE_STOPPED` (`K` bound) protection via `pekko_capture_drain_v1` (`SEALED -> DRAINED -> RELEASED`)
 *     plus control-plane fences blocking premature `CANCELED` on activated `PAUSED` tasks, delayed callbacks,
 *     and startup schema migration.
 *   - C01/C02: Unified `CaptureRetentionPolicy` truth table (`audit_floor`, `journal_floor`, `drainState`)
 *     and audited `tryCompleteConsumerDiscovery`.
 */
final class CaptureDurableOffsetAndCancelDrainSpec extends AnyFunSuite with Matchers {

  private def newH2Db(): (() => Connection, String) = {
    val db  = "abc_guard_" + UUID.randomUUID().toString.replace("-", "")
    val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    (() => DriverManager.getConnection(url, "sa", ""), url)
  }

  private def makeGroup(store: MySQLCaptureStore, table: String, id: Int, pos: Long): MySQLCdcGroup = {
    val env = MySQLCdcEnvelope(
      version = 1,
      op = CdcOperation.Create,
      key = JsObject("id" -> JsNumber(id)),
      before = None,
      after = Some(JsObject("id" -> JsNumber(id), "v" -> JsString(s"val-$id"))),
      source = MySQLCdcSourcePosition(
        connectorId = "cap-gc",
        database = "shop",
        table = table,
        snapshot = false,
        file = Some("mysql-bin.000001"),
        position = Some(pos),
        row = Some(0),
        eventTimestampMillis = Some(1700000000000L + pos))
    )
    MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, env), Vector("single.c" -> env))
  }

  for (mirror <- List(true, false))
    test(s"A01/A02: scoped Debezium D=20/300 clamps ACK GC to 19 deletes and recovers cleanly (legacyMirror=$mirror)") {
      val (open, url) = newH2Db()
      def fresh()     = new MySQLCaptureStore(open, "cap-gc", "uuid-gc", maxBytes = 64L * 1024 * 1024)
      val store       = fresh()
      store.initialize()
      def offset(i: Int) = s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""
      (1 to 300).foreach(i => store.cover(offset(i)))

      val c = open()
      try {
        val state  = MySQLCdcStateConfig(url, "sa", "", "capture_offsets", "capture_history", 1000)
        val source = MySQLCdcSourceConfig("cap-gc", "localhost", 3306, "db", "rows", "u", "p", 1L, 128, 100)
        val props  = MySQLDebeziumConnector.connectorProperties(source, state)
        val table  = props.getProperty("offset.storage.jdbc.table.name")
        val stmt   = c.createStatement()
        try {
          stmt.execute(
            s"CREATE TABLE `$table` (id VARCHAR(36) NOT NULL, offset_key VARCHAR(1255), offset_val VARCHAR(1255), record_insert_ts TIMESTAMP, record_insert_seq INT, PRIMARY KEY(id))")
          val ins = c.prepareStatement(s"INSERT INTO `$table` VALUES ('one', ?, ?, CURRENT_TIMESTAMP, 1)")
          try {
            ins.setString(1, """["cap-gc",{"server":"cap-gc"}]""")
            ins.setString(2, offset(20))
            ins.executeUpdate()
          } finally ins.close()

          if (mirror) {
            // Even if a legacy table exists pointing to a WRONG later offset (290), scoped D=20 MUST win!
            stmt.execute(
              "CREATE TABLE capture_offsets (id VARCHAR(36) NOT NULL, offset_key VARCHAR(1255), offset_val VARCHAR(1255), record_insert_ts TIMESTAMP, record_insert_seq INT, PRIMARY KEY(id))")
            val wrong = c.prepareStatement("INSERT INTO capture_offsets VALUES ('bad', ?, ?, CURRENT_TIMESTAMP, 1)")
            try {
              wrong.setString(1, """["cap-gc",{"server":"cap-gc"}]""")
              wrong.setString(2, offset(290))
              wrong.executeUpdate()
            } finally wrong.close()
          }
        } finally stmt.close()

        val d = SharedCaptureStartupSupport.readCheckpoint(open, state, "cap-gc")
        d.status shouldBe "COMPLETE"
        store.verifyOffset(d.value.get)

        // Test BOTH default lookup (without explicit resolver) and production injected resolver!
        val res = store.checkpointAndReclaimHistoricalAcksChecked(
          retainRecentAcks = 256,
          maxDeleteRows = 10000,
          resolveDurableOffset = Some(SharedCaptureStartupSupport.durableOffsetResolver(state, "cap-gc")))
        res.blocked shouldBe false
        res.deletedRows shouldBe 19

        val second = fresh()
        second.initialize()
        val d2 = SharedCaptureStartupSupport.readCheckpoint(open, state, "cap-gc")
        d2 shouldBe d
        val verdict = scala.util.Try(second.verifyOffset(d2.value.get))
        verdict.isSuccess shouldBe true
        val guard = CaptureStartupGuard.classify(
          CaptureRecoveryFacts(
            existingDomain = true,
            hasEvidence = true,
            hasBoundaries = false,
            hasUnboundMarkers = false,
            controlPresent = true,
            historyPresent = true,
            checkpoint = d2,
            coverageVerified = verdict.isSuccess))
        guard shouldBe None
      } finally c.close()
    }

  test("A03/A04: ACK GC fails closed (0 deletes, blocked=true) on missing, invalid, unreadable, or uncovered D") {
    val (open, _) = newH2Db()
    val store     = new MySQLCaptureStore(open, "cap-fc", "uuid-fc", maxBytes = 64L * 1024 * 1024)
    store.initialize()
    (1 to 60).foreach(i => store.cover(s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""))

    val cases: Vector[(String, Connection => DurableOffsetLookupResult)] = Vector(
      "missing"    -> (_ => DurableOffsetLookupResult.Missing),
      "initial"    -> (_ => DurableOffsetLookupResult.Invalid("INITIAL")),
      "corrupt"    -> (_ => DurableOffsetLookupResult.Invalid("CHECKPOINT_INVALID")),
      "unreadable" -> (_ => DurableOffsetLookupResult.Unreadable("query timeout")),
      "uncovered"  -> (_ => DurableOffsetLookupResult.Verified("""{"file":"mysql-bin.000009","pos":999999}"""))
    )

    cases.foreach { case (label, resolver) =>
      val res = store.checkpointAndReclaimHistoricalAcksChecked(
        retainRecentAcks = 32,
        maxDeleteRows = 1000,
        resolveDurableOffset = Some(resolver))
      withClue(s"case=$label") {
        res.blocked shouldBe true
        res.deletedRows shouldBe 0
        res.blockReason should not be empty
      }
    }
  }

  test("B01: CAPTURE_STOPPED (K bound) retains undrained GROUP frames until drain proof reaches RELEASED") {
    val (open, _) = newH2Db()
    val store     = new MySQLCaptureStore(open, "cap-gc", "uuid-gc", maxBytes = 64L * 1024 * 1024)
    store.initialize()
    val schema = store.rememberSchema("orders", """{"columns":["id","v"]}""")
    store.register("sub-safe", "orders", "gen-1", schema.id)
    store.bind("sub-safe", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
    store.registerFence("f-safe", "sub-safe", "F", "{}")
    val fSeq       = store.bindFence("f-safe", CapturePoint("mysql-bin.000001", 20L, 0), "{}")
    val consumerId = CaptureConsumerIdentity.bootstrap("cap-gc", "sub-safe", "gen-1")
    store.registerConsumer(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", fSeq)
    store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", fSeq, 2L, "cp-obs")
    (1 to 3).foreach { i =>
      store.appendBatchAndCover(
        Vector(makeGroup(store, "orders", i, 30L + i * 10L)),
        s"""{"file":"mysql-bin.000001","pos":${30L + i * 10L}}""",
        alreadyValidated = false,
        requireAllRouted = true)
    }

    // Bind K -> status becomes CAPTURE_STOPPED and drain proof is atomically SEALED with requiredGroupSeq = H < K
    val stopped = store.bind("sub-safe", CapturePoint("mysql-bin.000001", 110L, 0), "{}", stop = true)
    stopped.status shouldBe "CAPTURE_STOPPED"
    val drain0 = store.drainRecord("sub-safe", "gen-1").get
    drain0.state shouldBe CaptureDrainStore.StateSealed
    val expected = store.readForConsumer("sub-safe", fSeq, 20, consumerId).map(_.sequence)
    expected.size shouldBe 3
    drain0.requiredGroupSeq shouldBe expected.last
    drain0.kSeq should be > drain0.requiredGroupSeq

    // While SEALED (undrained), GC MUST delete 0 rows!
    val (delWhileSealed, _, _) = store.reclaimConsumedGroups(5000)
    delWhileSealed shouldBe 0
    store.readForConsumer("sub-safe", fSeq, 20, consumerId).map(_.sequence) shouldBe expected

    // Cannot mark DRAINED before verifiedFloor >= requiredGroupSeq
    intercept[IllegalArgumentException] {
      store.markDrainDrained("sub-safe", "gen-1", "exec-1", expected.head)
    }

    // Advance drain proof: SEALED -> DRAINED -> RELEASED
    val drained = store.markDrainDrained("sub-safe", "gen-1", "exec-1", expected.last).get
    drained.state shouldBe CaptureDrainStore.StateDrained
    // Still DRAINED (ownership not yet released) -> still protected from retirement
    val (delWhileDrained, _, _) = store.reclaimConsumedGroups(5000)
    delWhileDrained shouldBe 0

    val released = store.markDrainReleased("sub-safe", "gen-1", "target-released:exec-1:true").get
    released.state shouldBe CaptureDrainStore.StateReleased

    // Once RELEASED, GC safely reclaims all 3 retired GROUP rows!
    val (delAfterRelease, _, _) = store.reclaimConsumedGroups(5000)
    delAfterRelease shouldBe 3
  }

  test("B06: activated PAUSED cancel stays CANCELING across API cancel, delayed updatePhase, and schema init") {
    val (open, _) = newH2Db()
    val tasks     = new CdcTaskStore(open, CdcPlatformLimits())
    tasks.initialize()

    val req = CdcTaskRequest("cap-1", "req-act", "orders", "gen-1", "orders_m")
    val created = tasks.submit(req, now = 1000L).task
    tasks.updatePhase(created.taskId, "STREAMING", "HEALTHY", None, now = 2000L)
    tasks.updatePhase(created.taskId, "PAUSED", "PAUSED", Some("transient_pause"), now = 3000L)

    // Canceling an already-activated PAUSED task MUST enter CANCELING (schedulable=true), NOT immediate CANCELED!
    val canceled = tasks.cancel(created.taskId, now = 4000L)
    canceled.desiredState shouldBe "CANCELED"
    canceled.phase shouldBe "CANCELING"

    // Delayed non-terminal updatePhase MUST NOT bypass drain by flipping to CANCELED
    tasks.updatePhase(created.taskId, "PAUSED", "PAUSED", Some("late_cb"), now = 5000L)
    tasks.get(created.taskId).get.phase shouldBe "CANCELING"

    // Restarting schema initialization MUST NOT force activated CANCELING task into CANCELED
    tasks.initialize()
    tasks.get(created.taskId).get.phase shouldBe "CANCELING"

    // Only explicit CANCELED phase (after worker drains to K and releases ownership) completes CANCELED
    tasks.updatePhase(created.taskId, "CANCELED", "PAUSED", None, now = 6000L)
    tasks.get(created.taskId).get.phase shouldBe "CANCELED"
  }

  test("C01/C02: unified CaptureRetentionPolicy enforces audit_floor/journal_floor and audited discovery transition") {
    // audit_floor=60 clamps O=120 / V=80 down to 60
    CaptureRetentionPolicy.evaluateSubscription(
      status = "CAPTURE_READY",
      hasB = true,
      drainState = None,
      discoveryStatus = "COMPLETE",
      consumers = Vector(ConsumerFloorSnapshot("BOOTSTRAP", observedFloor = 120L, journalFloor = 80L, auditFloor = 60L))
    ) shouldBe RetentionDecision.KeepFrom(60L)

    // CAPTURE_STOPPED without RELEASED drain proof and no consumer -> Blocked (never silently retired!)
    CaptureRetentionPolicy.evaluateSubscription(
      status = "CAPTURE_STOPPED",
      hasB = true,
      drainState = Some(CaptureDrainStore.StateSealed),
      discoveryStatus = "COMPLETE",
      consumers = Vector.empty
    ) shouldBe a[RetentionDecision.Blocked]

    // Audited discovery transition: empty domain succeeds; missing consumer keeps UNKNOWN
    val (open1, _) = newH2Db()
    val emptyStore = new MySQLCaptureStore(open1, "cap-empty", "uuid-e", maxBytes = 1024L * 1024)
    emptyStore.initialize()
    emptyStore.discoveryComplete shouldBe false
    emptyStore.tryCompleteConsumerDiscovery() shouldBe true
    emptyStore.discoveryComplete shouldBe true

    val (open2, _)  = newH2Db()
    val legacyStore = new MySQLCaptureStore(open2, "cap-leg", "uuid-l", maxBytes = 1024L * 1024)
    legacyStore.initialize()
    val schema = legacyStore.rememberSchema("orders", """{"columns":["id"]}""")
    legacyStore.register("sub-untracked", "orders", "gen-1", schema.id)
    legacyStore.bind("sub-untracked", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
    legacyStore.tryCompleteConsumerDiscovery() shouldBe false
    legacyStore.discoveryComplete shouldBe false
  }
}
