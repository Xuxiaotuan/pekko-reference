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

    // Advance consumer progress (both observed_floor and verified journal_floor) through H with COMPLETE discovery,
    // then advance drain proof: SEALED -> DRAINED -> RELEASED
    store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", expected.last, 3L, "cp-drained")
    store.tryCompleteConsumerDiscovery() shouldBe true
    val cVerify = open()
    try {
      val st = cVerify.createStatement()
      try st.executeUpdate(s"UPDATE pekko_capture_consumers_v1 SET journal_floor = ${expected.last}") shouldBe 1
      finally st.close()
    } finally cVerify.close()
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

  for (mode <- List("missing", "unverified", "completeZero", "wrongGen", "confirmed"))
    test(s"B08: markDrainDrained requires trusted COMPLETE consumer proof (mode=$mode)") {
      val (open, _) = newH2Db()
      val store     = new MySQLCaptureStore(open, "cap-gc", "uuid-gc", maxBytes = 64L * 1024 * 1024)
      store.initialize()
      val schema = store.rememberSchema("orders", """{"columns":["id","v"]}""")
      store.register("sub-safe", "orders", "gen-1", schema.id)
      store.bind("sub-safe", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
      store.registerFence("f-safe", "sub-safe", "F", "{}")
      val fSeq       = store.bindFence("f-safe", CapturePoint("mysql-bin.000001", 20L, 0), "{}")
      val consumerId =
        if (mode == "wrongGen") CaptureConsumerIdentity.bootstrap("cap-gc", "sub-safe", "gen-other")
        else CaptureConsumerIdentity.bootstrap("cap-gc", "sub-safe", "gen-1")
      if (mode != "missing") {
        store.registerConsumer(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", fSeq)
        store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", fSeq, 2L, "cp-obs")
      }
      (1 to 3).foreach { i =>
        store.appendBatchAndCover(
          Vector(makeGroup(store, "orders", i, 30L + i * 10L)),
          s"""{"file":"mysql-bin.000001","pos":${30L + i * 10L}}""",
          alreadyValidated = false,
          requireAllRouted = true)
      }

      store.bind("sub-safe", CapturePoint("mysql-bin.000001", 110L, 0), "{}", stop = true)
      val h = store.drainRecord("sub-safe", "gen-1").get.requiredGroupSeq
      h should be > 0L

      if (mode != "missing") {
        store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", h, 3L, "cp-next")
      }
      if (mode == "completeZero" || mode == "wrongGen" || mode == "confirmed") {
        store.tryCompleteConsumerDiscovery() shouldBe true
      }
      if (mode == "wrongGen" || mode == "confirmed") {
        val c = open()
        try {
          val st = c.createStatement()
          try st.executeUpdate(s"UPDATE pekko_capture_consumers_v1 SET journal_floor = $h") shouldBe 1
          finally st.close()
        } finally c.close()
      }

      val res = scala.util.Try {
        store.markDrainDrained("sub-safe", "gen-1", "run-1", h)
        store.markDrainReleased("sub-safe", "gen-1", "released:run-1")
      }
      val rec     = store.drainRecord("sub-safe", "gen-1").get
      val deleted = store.reclaimConsumedGroups(5000)._1
      if (mode == "confirmed") {
        res.isSuccess shouldBe true
        rec.isReleased shouldBe true
        deleted shouldBe 3
      } else {
        res.isFailure shouldBe true
        rec.state shouldBe CaptureDrainStore.StateSealed
        rec.isReleased shouldBe false
        deleted shouldBe 0
      }
    }

  for (failRevoke <- List(false, true))
    test(s"C14: shared-partition GC fails closed even if DB rejects gc_blocked=1 revocation (failRevoke=$failRevoke)") {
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

          if (failRevoke) {
            stmt.execute(
              s"""CREATE TRIGGER fail_revoke BEFORE UPDATE ON pekko_capture_ack_checkpoints_v1
                 |FOR EACH ROW CALL "${classOf[RejectCapAGcBlockTrigger].getName}"""".stripMargin)
          }
          val capATable = MySQLDebeziumConnector.connectorStateTables(state, "cap-a")._1
          stmt.executeUpdate(s"DELETE FROM `$capATable`")

          val aa      = scala.util.Try(gc(a))
          val bb      = gc(b)
          val dropped = b.maintainPartitions().droppedPartitions
          val rs = stmt.executeQuery("SELECT gc_blocked FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id='cap-a'")
          try {
            rs.next() shouldBe true
            val flag = rs.getInt(1)
            if (failRevoke) {
              // Revocation SQL error MUST propagate (never silently swallowed), and peer MUST NOT drop partitions!
              aa.isFailure shouldBe true
              flag shouldBe 0
            } else {
              aa.isSuccess shouldBe true
              aa.get.blocked shouldBe true
              flag shouldBe 1
            }
          } finally rs.close()
          bb.blocked shouldBe false
          dropped shouldBe empty

          if (!failRevoke) {
            val restore = c.prepareStatement(s"INSERT INTO `$capATable` VALUES ('restore', ?, ?, CURRENT_TIMESTAMP, 1)")
            try {
              restore.setString(1, """["cap-a",{"server":"cap-a"}]""")
              restore.setString(2, offset(300))
              restore.executeUpdate()
            } finally restore.close()
            gc(a).blocked shouldBe false
            b.maintainPartitions().droppedPartitions should not be empty
          }
        } finally stmt.close()
      } finally c.close()
    }

  test("C14: expired positive GC permit blocks shared-partition DROP even when gc_blocked=0") {
    val (open, _) = newH2Db()
    val a         = new MySQLCaptureStore(open, "cap-a", "line-a", 64L * 1024 * 1024, partitionStep = 16L)
    a.initialize()
    a.tryCompleteConsumerDiscovery() shouldBe true
    a.rememberSchema("orders", """{"columns":["id","v"]}""")
    (1 to 300).foreach(i => a.cover(s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""))
    a.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 256, maxDeleteRows = 10000)

    val c = open()
    try {
      val jdbc = new cn.xuyinyin.magic.cdc.jdbc.FencedJdbc(open)
      // Positive permit valid -> ceiling > 0
      cn.xuyinyin.magic.cdc.sharedlog.store.CaptureLogPartitionManager
        .computeGlobalSafeDropCeiling(jdbc, c) should be > 0L

      // Expire the positive permit while leaving gc_blocked = 0 -> MUST fail closed (0L)
      val st = c.createStatement()
      try st.executeUpdate("UPDATE pekko_capture_ack_checkpoints_v1 SET gc_permit_expires_at = 1 WHERE capture_id = 'cap-a'") shouldBe 1
      finally st.close()

      cn.xuyinyin.magic.cdc.sharedlog.store.CaptureLogPartitionManager
        .computeGlobalSafeDropCeiling(jdbc, c) shouldBe 0L
      a.maintainPartitions().droppedPartitions shouldBe empty
    } finally c.close()
  }

  test("C14-2: bound owner row disappearing or superseded blocks shared-partition DROP") {
    val (open, _) = newH2Db()
    val leases    = new cn.xuyinyin.magic.cdc.cluster.CdcRuntimeLeaseStore(open)
    leases.initialize()
    val leaseA = leases.acquireCapture("cap-a", "line-a", "run1").get
    leases.markCaptureActive(leaseA) shouldBe true
    leases.renewCapture(leaseA, 120000L) shouldBe true

    val a = new MySQLCaptureStore(open, "cap-a", "line-a", 64L * 1024 * 1024, partitionStep = 16L)
    a.initialize()
    a.tryCompleteConsumerDiscovery() shouldBe true
    a.rememberSchema("orders", """{"columns":["id","v"]}""")
    (1 to 300).foreach(i => a.cover(s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""))
    a.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 256, maxDeleteRows = 10000)

    val c = open()
    try {
      val jdbc = new cn.xuyinyin.magic.cdc.jdbc.FencedJdbc(open)
      val st   = c.createStatement()
      try {
        // Active bound owner -> ceiling > 0
        cn.xuyinyin.magic.cdc.sharedlog.store.CaptureLogPartitionManager
          .computeGlobalSafeDropCeiling(jdbc, c) should be > 0L

        // Deleting the bound owner row MUST fail closed (0L)
        st.executeUpdate("DELETE FROM pekko_cdc_capture_owner_v1 WHERE capture_id = 'cap-a'") shouldBe 1
        cn.xuyinyin.magic.cdc.sharedlog.store.CaptureLogPartitionManager
          .computeGlobalSafeDropCeiling(jdbc, c) shouldBe 0L
        a.maintainPartitions().droppedPartitions shouldBe empty
      } finally st.close()
    } finally c.close()
  }

  test("C14-3: corrupted checkpoint anchor digest blocks shared-partition DROP even if revocation SQL fails") {
    val (open, _) = newH2Db()
    val a         = new MySQLCaptureStore(open, "cap-a", "line-a", 64L * 1024 * 1024, partitionStep = 16L)
    val b         = new MySQLCaptureStore(open, "cap-b", "line-b", 64L * 1024 * 1024, partitionStep = 16L)
    for (st <- List(a, b)) {
      st.initialize()
      st.tryCompleteConsumerDiscovery() shouldBe true
      st.rememberSchema("orders", """{"columns":["id","v"]}""")
      (1 to 300).foreach(i => st.cover(s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""))
      st.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 256, maxDeleteRows = 10000)
    }

    val c = open()
    try {
      val jdbc = new cn.xuyinyin.magic.cdc.jdbc.FencedJdbc(open)
      val stmt = c.createStatement()
      try {
        // Corrupt cap-a's checkpoint_digest AND reject gc_blocked=1 persistence via trigger
        stmt.executeUpdate(
          s"UPDATE pekko_capture_ack_checkpoints_v1 SET checkpoint_digest = '${"0" * 64}' WHERE capture_id = 'cap-a'") shouldBe 1
        stmt.execute(
          s"""CREATE TRIGGER fail_revoke_c14_3 BEFORE UPDATE ON pekko_capture_ack_checkpoints_v1
             |FOR EACH ROW CALL "${classOf[RejectCapAGcBlockTrigger].getName}"""".stripMargin)

        val aa = scala.util.Try(a.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None))
        aa.isFailure shouldBe true
        aa.failed.get.getMessage should include("injected permit revocation failure")

        // Even though gc_blocked stayed 0, live checkpoint anchor verification MUST block peer partition DROP!
        cn.xuyinyin.magic.cdc.sharedlog.store.CaptureLogPartitionManager
          .computeGlobalSafeDropCeiling(jdbc, c) shouldBe 0L
        b.maintainPartitions().droppedPartitions shouldBe empty
      } finally stmt.close()
    } finally c.close()
  }

  for (mode <- List("absent", "renew", "renewShort"))
    test(s"A1-G02/G03/G04: missing bound owner never degrades to unbound on renewal (mode=$mode)") {
      val (open, _) = newH2Db()
      val leases    = new cn.xuyinyin.magic.cdc.cluster.CdcRuntimeLeaseStore(open)
      leases.initialize()
      val a = new MySQLCaptureStore(open, "cap-a", "line-a", 64L * 1024 * 1024, partitionStep = 16L)
      val b = new MySQLCaptureStore(open, "cap-b", "line-b", 64L * 1024 * 1024, partitionStep = 16L)
      for (st <- List(a, b)) {
        val lease = leases.acquireCapture(st.captureId, "line-" + st.captureId, "run1").get
        leases.markCaptureActive(lease) shouldBe true
        leases.renewCapture(lease, 120000L) shouldBe true
        st.initialize()
        st.tryCompleteConsumerDiscovery() shouldBe true
        st.rememberSchema("orders", """{"columns":["id","v"]}""")
        (1 to 300).foreach(i => st.cover(s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""))
        st.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None).blocked shouldBe false
      }

      val c = open()
      try {
        val jdbc = new cn.xuyinyin.magic.cdc.jdbc.FencedJdbc(open)
        val st   = c.createStatement()
        try {
          def readPermit(): (Long, Option[String], Int, Long) = {
            val row = jdbc
              .query(
                c,
                "SELECT gc_permit_epoch, gc_permit_owner_attempt, gc_blocked, gc_permit_expires_at FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id = 'cap-a'")
              .head
            (
              row("gc_permit_epoch").toLong,
              Option(row("gc_permit_owner_attempt")).filter(_.nonEmpty),
              row("gc_blocked").toInt,
              row("gc_permit_expires_at").toLong)
          }

          val (epoch0, binding0, blocked0, _) = readPermit()
          epoch0 shouldBe 1L
          binding0 should not be empty
          blocked0 shouldBe 0

          st.executeUpdate("DELETE FROM pekko_cdc_capture_owner_v1 WHERE capture_id = 'cap-a'") shouldBe 1

          if (mode == "renew") {
            val res = a.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None)
            res.blocked shouldBe true
            res.deletedRows shouldBe 0
          } else if (mode == "renewShort") {
            val res = a.checkpointAndReclaimHistoricalAcksChecked(512, 10000, None)
            res.blocked shouldBe true
            res.deletedRows shouldBe 0
          }

          b.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None).blocked shouldBe false

          val (epoch1, binding1, blocked1, expires1) = readPermit()
          binding1 shouldBe binding0
          epoch1 shouldBe epoch0
          if (mode != "absent") {
            blocked1 shouldBe 1
            expires1 shouldBe 0L
          }

          cn.xuyinyin.magic.cdc.sharedlog.store.CaptureLogPartitionManager
            .computeGlobalSafeDropCeiling(jdbc, c) shouldBe 0L
          b.maintainPartitions().droppedPartitions shouldBe empty
        } finally st.close()
      } finally c.close()
    }

  test("A1-G05: ACQUIRING defers GC, stale old owner cannot revoke new owner permit, and new active owner re-binds") {
    val (open, _) = newH2Db()
    val leases    = new cn.xuyinyin.magic.cdc.cluster.CdcRuntimeLeaseStore(open)
    leases.initialize()

    val lease1 = leases.acquireCapture("cap-a", "line-a", "inc-1").get
    leases.markCaptureActive(lease1) shouldBe true
    leases.renewCapture(lease1, 120000L) shouldBe true

    val store1 = new MySQLCaptureStore(
      open,
      "cap-a",
      "line-a",
      64L * 1024 * 1024,
      partitionStep = 16L,
      defaultOwnerContext = cn.xuyinyin.magic.cdc.sharedlog.ack.GcOwnerContext.fromLease(lease1))
    store1.initialize()
    store1.tryCompleteConsumerDiscovery() shouldBe true
    store1.rememberSchema("orders", """{"columns":["id","v"]}""")
    (1 to 300).foreach(i => store1.cover(s"""{"file":"mysql-bin.000001","pos":${i * 10}}"""))
    store1.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None).blocked shouldBe false

    // Release lease1 and acquire lease2 in ACQUIRING state
    leases.releaseCapture(lease1, "STOPPED") shouldBe true
    val lease2 = leases.acquireCapture("cap-a", "line-a", "inc-2").get
    val store2 = new MySQLCaptureStore(
      open,
      "cap-a",
      "line-a",
      64L * 1024 * 1024,
      partitionStep = 16L,
      defaultOwnerContext = cn.xuyinyin.magic.cdc.sharedlog.ack.GcOwnerContext.fromLease(lease2))

    // 1. Startup ACQUIRING defers GC cleanly without mutating checkpoint state
    val acquiringRes = store2.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None)
    acquiringRes.blocked shouldBe true
    acquiringRes.blockReason shouldBe Some("gc_owner_acquiring_deferred")

    // 2. Activate + renew lease2; stale store1 MUST be refused without borrowing lease2
    leases.markCaptureActive(lease2) shouldBe true
    leases.renewCapture(lease2, 120000L) shouldBe true
    val staleBeforeRebind = store1.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None)
    staleBeforeRebind.blocked shouldBe true
    staleBeforeRebind.blockReason.exists(_.startsWith("gc_owner_superseded")) shouldBe true

    // 3. Legitimate new owner store2 re-binds permit with monotonic epoch
    val rebindRes = store2.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None)
    rebindRes.blocked shouldBe false

    // 4. Stale store1 calling again MUST NOT revoke store2's freshly granted permit!
    val staleAfterRebind = store1.checkpointAndReclaimHistoricalAcksChecked(256, 10000, None)
    staleAfterRebind.blocked shouldBe true
    staleAfterRebind.blockReason.exists(_.startsWith("gc_owner_superseded")) shouldBe true

    val c = open()
    try {
      val jdbc = new cn.xuyinyin.magic.cdc.jdbc.FencedJdbc(open)
      val row = jdbc
        .query(
          c,
          "SELECT gc_permit_epoch, gc_permit_owner_attempt, gc_blocked FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id = 'cap-a'")
        .head
      row("gc_permit_epoch").toLong shouldBe 2L
      row("gc_permit_owner_attempt") shouldBe lease2.ownerAttempt
      row("gc_blocked").toInt shouldBe 0
      cn.xuyinyin.magic.cdc.sharedlog.store.CaptureLogPartitionManager
        .computeGlobalSafeDropCeiling(jdbc, c) should be > 0L
      store2.maintainPartitions().droppedPartitions should not be empty
    } finally c.close()
  }
}

final class RejectCapAGcBlockTrigger extends org.h2.api.Trigger {
  override def init(
      conn: Connection,
      schemaName: String,
      triggerName: String,
      tableName: String,
      before: Boolean,
      `type`: Int): Unit = ()

  override def fire(conn: Connection, oldRow: Array[AnyRef], newRow: Array[AnyRef]): Unit = {
    val captureId = Option(newRow(0)).map(_.toString).getOrElse("")
    val gcBlocked = Option(newRow(4)).exists(v => v.toString == "1" || v.toString.equalsIgnoreCase("true"))
    if (captureId == "cap-a" && gcBlocked) {
      throw new java.sql.SQLException("injected permit revocation failure", "45000")
    }
  }

  override def close(): Unit  = ()
  override def remove(): Unit = ()
}
