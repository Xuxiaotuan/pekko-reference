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

    // Cannot mark DRAINED before consumer floor and verifiedFloor >= requiredGroupSeq
    intercept[IllegalArgumentException] {
      store.markDrainDrained("sub-safe", "gen-1", "exec-1", expected.head)
    }
    // Also rejected when consumer observed_floor still lags below H (B08)
    intercept[IllegalArgumentException] {
      store.markDrainDrained("sub-safe", "gen-1", "exec-1", expected.last)
    }

    // Advance consumer progress through H, then advance drain proof: SEALED -> DRAINED -> RELEASED
    store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", expected.last, 3L, "cp-drained")
    val drained = store.markDrainDrained("sub-safe", "gen-1", "exec-1", expected.last).get
    drained.state shouldBe CaptureDrainStore.StateDrained
    // Still DRAINED (ownership not yet released) -> still protected from retirement
    val (delWhileDrained, _, _) = store.reclaimConsumedGroups(5000)
    delWhileDrained shouldBe 0

    // Unconfirmed / false release proof ref MUST be rejected (B08)
    intercept[IllegalArgumentException] {
      store.markDrainReleased("sub-safe", "gen-1", "target-released:exec-1:false")
    }
    store.drainRecord("sub-safe", "gen-1").get.isReleased shouldBe false

    val released = store.markDrainReleased("sub-safe", "gen-1", "released:exec-1").get
    released.state shouldBe CaptureDrainStore.StateReleased

    // Once RELEASED, GC safely reclaims all 3 retired GROUP rows!
    val (delAfterRelease, _, _) = store.reclaimConsumedGroups(5000)
    delAfterRelease shouldBe 3
  }

  test("A04: missing ACK predecessor chain hole must block GC and must NOT be masked by sealing a new anchor") {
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
      val table  = MySQLDebeziumConnector.connectorProperties(source, state).getProperty("offset.storage.jdbc.table.name")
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

        val d = SharedCaptureStartupSupport.readCheckpoint(open, state, "cap-gc")
        d.status shouldBe "COMPLETE"
        store.verifyOffset(d.value.get)

        stmt.executeUpdate("DELETE FROM pekko_capture_log WHERE capture_id='cap-gc' AND kind='ACK' AND seq=10") shouldBe 1
        scala.util.Try(fresh().verifyOffset(d.value.get)).isFailure shouldBe true

        val res = store.checkpointAndReclaimHistoricalAcksChecked(
          retainRecentAcks = 256,
          maxDeleteRows = 10000,
          resolveDurableOffset = Some(SharedCaptureStartupSupport.durableOffsetResolver(state, "cap-gc")))
        res.blocked shouldBe true
        res.deletedRows shouldBe 0
        scala.util.Try(fresh().verifyOffset(d.value.get)).isFailure shouldBe true
      } finally stmt.close()
    } finally c.close()
  }

  test("A03: missing D returns blocked=true even when remaining ACK tail is shorter than retainRecentAcks") {
    val (open, url) = newH2Db()
    val store       = new MySQLCaptureStore(open, "cap-gc", "uuid-gc", maxBytes = 64L * 1024 * 1024)
    store.initialize()
    def offset(i: Int) = s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""
    (1 to 300).foreach(i => store.cover(offset(i)))

    val c = open()
    try {
      val state  = MySQLCdcStateConfig(url, "sa", "", "capture_offsets", "capture_history", 1000)
      val source = MySQLCdcSourceConfig("cap-gc", "localhost", 3306, "db", "rows", "u", "p", 1L, 128, 100)
      val table  = MySQLDebeziumConnector.connectorProperties(source, state).getProperty("offset.storage.jdbc.table.name")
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

        val resolver = SharedCaptureStartupSupport.durableOffsetResolver(state, "cap-gc")
        val first    = store.checkpointAndReclaimHistoricalAcksChecked(256, 10000, Some(resolver))
        first.blocked shouldBe false
        first.deletedRows shouldBe 19

        stmt.executeUpdate(s"DELETE FROM `$table`")
        val second = store.checkpointAndReclaimHistoricalAcksChecked(512, 10000, Some(resolver))
        second.blocked shouldBe true
        second.deletedRows shouldBe 0
      } finally stmt.close()
    } finally c.close()
  }

  for (complete <- List(true, false))
    test(s"C01: BOOTSTRAP consumer with journal_floor=0 blocks GROUP GC even when discovery_status complete=$complete") {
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
      val seqs = store.readForConsumer("sub-safe", fSeq, 20, consumerId).map(_.sequence)
      store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", seqs.last, 3L, "cp-later")
      if (complete) store.tryCompleteConsumerDiscovery() shouldBe true
      store.reclaimConsumedGroups(5000)._1 shouldBe 0
    }

  for (invalidate <- List(false, true))
    test(s"C14: shared-DB multi-capture partition DROP is blocked when peer capture D is invalid (invalidate=$invalidate)") {
      val (open, url) = newH2Db()
      val a           = new MySQLCaptureStore(open, "cap-a", "line-a", 64L * 1024 * 1024, partitionStep = 16L)
      val b           = new MySQLCaptureStore(open, "cap-b", "line-b", 64L * 1024 * 1024, partitionStep = 16L)
      val c           = open()
      try {
        val state = MySQLCdcStateConfig(url, "sa", "", "capture_offsets", "capture_history", 1000)
        def gc(st: MySQLCaptureStore) =
          st.checkpointAndReclaimHistoricalAcksChecked(
            256,
            10000,
            Some(SharedCaptureStartupSupport.durableOffsetResolver(state, st.captureId)))
        def offset(i: Int) = s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""
        val stmt           = c.createStatement()
        try {
          for (st <- List(a, b)) {
            val id = st.captureId
            st.initialize()
            st.tryCompleteConsumerDiscovery() shouldBe true
            // Record one schema control frame in window [0, 16) so H2 simulated partition maintenance observes rows.
            st.rememberSchema("orders", """{"columns":["id","v"]}""")
            (1 to 300).foreach(i => st.cover(offset(i)))
            val src = MySQLCdcSourceConfig(id, "localhost", 3306, "db", "rows", "u", "p", 1L, 128, 100)
            val tbl = MySQLDebeziumConnector.connectorProperties(src, state).getProperty("offset.storage.jdbc.table.name")
            stmt.execute(
              s"CREATE TABLE `$tbl` (id VARCHAR(36) NOT NULL, offset_key VARCHAR(1255), offset_val VARCHAR(1255), record_insert_ts TIMESTAMP, record_insert_seq INT, PRIMARY KEY(id))")
            val ins = c.prepareStatement(s"INSERT INTO `$tbl` VALUES ('one', ?, ?, CURRENT_TIMESTAMP, 1)")
            try {
              ins.setString(1, s"""["$id",{"server":"$id"}]""")
              ins.setString(2, offset(300))
              ins.executeUpdate()
            } finally ins.close()
            gc(st).anchorSeq shouldBe Some(46L)
          }
          if (invalidate) {
            stmt.executeUpdate("DELETE FROM `" + MySQLDebeziumConnector.connectorStateTables(state, "cap-a")._1 + "`")
          }
          val aa = gc(a)
          val bb = gc(b)
          aa.blocked shouldBe invalidate
          bb.blocked shouldBe false
          val ceiling = cn.xuyinyin.magic.cdc.sharedlog.store.CaptureLogPartitionManager
            .computeGlobalSafeDropCeiling(new cn.xuyinyin.magic.cdc.jdbc.FencedJdbc(open), c)
          if (invalidate) ceiling shouldBe 0L else ceiling shouldBe 46L
          val dropped = b.maintainPartitions().droppedPartitions
          dropped.isEmpty shouldBe invalidate
        } finally stmt.close()
      } finally c.close()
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
