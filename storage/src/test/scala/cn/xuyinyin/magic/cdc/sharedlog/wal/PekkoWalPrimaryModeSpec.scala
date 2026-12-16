package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.model.{
  CdcOperation,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcSourcePosition
}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity
import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, MySQLCaptureStore}
import cn.xuyinyin.magic.testkit.STSpec
import spray.json._

import java.nio.file.{Files, Path}
import java.sql.{Connection, DriverManager}
import java.util.UUID

class PekkoWalPrimaryModeSpec extends STSpec {

  private def newH2Db(): () => Connection = {
    val dbName = "cdc_wal_primary_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def makeGroup(store: MySQLCaptureStore, table: String, id: Int, pos: Long): MySQLCdcGroup = {
    val env = MySQLCdcEnvelope(
      version = 1,
      op = CdcOperation.Create,
      key = JsObject("id" -> JsNumber(id)),
      before = None,
      after = Some(JsObject("id" -> JsNumber(id), "v" -> JsString(s"val-$id"))),
      source = MySQLCdcSourcePosition(
        "cap-wal",
        "shop",
        table,
        snapshot = false,
        Some("mysql-bin.000001"),
        Some(pos),
        Some(0),
        Some(1700000000000L + id))
    )
    MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, env), Vector("single.c" -> env))
  }

  private def deleteRecursively(dir: Path): Unit =
    if (Files.exists(dir)) {
      val s = Files.walk(dir)
      try s.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
      finally s.close()
    }

  "MySQLCaptureStore with PekkoWalPrimaryLog" should {
    "write steady-state GROUP+ACK batches exclusively to WAL, avoid sequence collisions with control frames, and recover on reopen" in {
      val dir  = Files.createTempDirectory("pekko-wal-primary-spec")
      val open = newH2Db()
      try {
        val segStore   = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 1000)
        val primaryWal = new PekkoWalPrimaryLog(segStore)
        val store = new MySQLCaptureStore(
          open,
          "cap-wal",
          "uuid-wal",
          maxBytes = 64L * 1024 * 1024,
          primaryWal = Some(primaryWal))
        store.initialize()

        val schema = store.rememberSchema("orders", """{"columns":["id","v"]}""")
        store.register("sub-1", "orders", "gen-1", schema.id)
        store.bind("sub-1", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)

        // Mid-bootstrap `[B, F)` group falls through to MySQL L so BootstrapRunLoop sees `(B, F]`
        val midGroup = makeGroup(store, "orders", 1, 20L)
        val (midRes, _) = store.appendBatchAndCover(
          Vector(midGroup),
          """{"file":"mysql-bin.000001","pos":20}""",
          alreadyValidated = false,
          requireAllRouted = true)
        val midSeq = midRes.head._2.get.sequence
        midSeq should be > 0L

        // Bind F fence -> subscription transitions to steady-state STREAMING
        store.registerFence("f-1", "sub-1", "F", "{}")
        val fSeq = store.bindFence("f-1", CapturePoint("mysql-bin.000001", 30L, 0), "{}")
        fSeq should be > midSeq

        def countJdbcGroups(): Long = {
          val c = open()
          try {
            val ps = c.prepareStatement("SELECT COUNT(*) FROM pekko_capture_log WHERE capture_id = 'cap-wal' AND kind = 'GROUP'")
            val rs = ps.executeQuery()
            try { rs.next(); rs.getLong(1) }
            finally { rs.close(); ps.close() }
          } finally c.close()
        }

        val jdbcGroupsBeforeWal = countJdbcGroups()
        jdbcGroupsBeforeWal shouldBe 1L

        // Steady-state streaming batch MUST go 100% into WAL (0 new rows in MySQL pekko_capture_log!)
        val g2 = makeGroup(store, "orders", 2, 40L)
        val g3 = makeGroup(store, "orders", 3, 50L)
        val (walRes, ackSeq) = store.appendBatchAndCover(
          Vector(g2, g3),
          """{"file":"mysql-bin.000001","pos":50}""",
          alreadyValidated = false,
          requireAllRouted = true)

        val p2 = walRes(0)._2.get
        val p3 = walRes(1)._2.get
        p2.sequence should be > fSeq
        p2.prevSubscriptionSeq shouldBe fSeq
        p3.sequence shouldBe (p2.sequence + 1L)
        p3.prevSubscriptionSeq shouldBe p2.sequence
        ackSeq shouldBe (p3.sequence + 1L)

        // Zero new GROUP rows in JDBC!
        countJdbcGroups() shouldBe jdbcGroupsBeforeWal

        // Standalone coverSequence referencing WAL groups (as emitted on TransactionMetadataValue flush)
        // MUST write ACK to WAL without throwing missing-frame errors against JDBC!
        val g4 = makeGroup(store, "orders", 4, 55L)
        val g4Meta = store.appendBatchWithMeta(Vector(g4), alreadyValidated = false).head._2.get
        val walStandaloneAck = store.coverSequence("""{"file":"mysql-bin.000001","pos":55}""", Vector(g4Meta.sequence))
        walStandaloneAck should be > g4Meta.sequence
        countJdbcGroups() shouldBe jdbcGroupsBeforeWal

        // Subsequent MySQL control frame MUST allocate seq > walStandaloneAck (zero collision!)
        store.registerFence("f-2", "sub-1", "V_END", "{}")
        val vSeq = store.bindFence("f-2", CapturePoint("mysql-bin.000001", 60L, 0), "{}")
        vSeq should be > walStandaloneAck

        // Worker walBacked consumer journal projection accepts WAL sequence floors cleanly
        val consumerId = CaptureConsumerIdentity.bootstrap("cap-wal", "sub-1", "gen-1")
        store.registerConsumer(consumerId, "BOOTSTRAP", "sub-1", "bootstrap", fSeq)
        store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-1", "bootstrap", g4Meta.sequence, 1L, "cp-1")

        // Reopen WAL from disk and verify exact gap recovery
        primaryWal.close()
        val reopenedSeg = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 1000)
        val reopenedWal = new PekkoWalPrimaryLog(reopenedSeg)
        try {
          val recovered = reopenedWal.fetchSubscriptionGroups("sub-1", fSeq, 10)
          recovered.map(_.sequence) shouldBe Vector(p2.sequence, p3.sequence, g4Meta.sequence)
          recovered.map(_.prevSubscriptionSeq) shouldBe Vector(fSeq, p2.sequence, p3.sequence)
          recovered.forall(_.prebound) shouldBe true
        } finally reopenedWal.close()
      } finally {
        deleteRecursively(dir)
      }
    }

    "reclaim sealed WAL segments & per-segment RAM indexes, validate WAL-aware verificationCut, and replicate via PekkoWalClusterCoordinator" in {
      val dir1 = Files.createTempDirectory("pekko-wal-gc-leader")
      val dir2 = Files.createTempDirectory("pekko-wal-gc-follower")
      val open = newH2Db()
      val testKit = org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit(
        "wal-coord-spec",
        com.typesafe.config.ConfigFactory.parseString("pekko.actor.provider = local"))
      try {
        val seg1 = new PekkoWalSegmentStore(dir1, maxSegmentBytes = 4096, maxFramesPerSegment = 8)
        val seg2 = new PekkoWalSegmentStore(dir2, maxSegmentBytes = 4096, maxFramesPerSegment = 8)
        val wal1 = new PekkoWalPrimaryLog(seg1)
        val wal2 = new PekkoWalPrimaryLog(seg2)

        val coord1 = testKit.spawn(PekkoWalClusterCoordinator("cap-wal", "leader-1", wal1, configuredQuorum = 2))
        val coord2 = testKit.spawn(PekkoWalClusterCoordinator("cap-wal", "follower-1", wal2, configuredQuorum = 2))

        // Allow Receptionist peer discovery then promote leader-1
        Thread.sleep(250L)
        coord1 ! PekkoWalClusterCoordinator.PromoteToLeader(epoch = 2L)
        Thread.sleep(150L)

        val store = new MySQLCaptureStore(
          open,
          "cap-wal",
          "uuid-wal",
          maxBytes = 64L * 1024 * 1024,
          primaryWal = Some(wal1))
        store.initialize()

        val schema = store.rememberSchema("orders", """{"columns":["id","v"]}""")
        store.register("sub-gc", "orders", "gen-1", schema.id)
        store.bind("sub-gc", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
        store.registerFence("f-gc", "sub-gc", "F", "{}")
        val fSeq = store.bindFence("f-gc", CapturePoint("mysql-bin.000001", 20L, 0), "{}")

        // Write 20 streaming groups across multiple rolled WAL segments (maxFramesPerSegment = 8)
        val groups = (1 to 20).toVector.map(i => makeGroup(store, "orders", i, 30L + i * 10L))
        val (res, ackSeq) = store.appendBatchAndCover(
          groups,
          """{"file":"mysql-bin.000001","pos":500}""",
          alreadyValidated = false,
          requireAllRouted = true)
        val lastGroupSeq = res.last._2.get.sequence
        ackSeq should be > lastGroupSeq
        seg1.segmentCount should be >= 2
        // Quorum replication MUST have replicated frames to follower-1's disk WAL!
        seg2.lastSeq shouldBe ackSeq

        // P0-4: WAL-aware verificationCut refuses cut until consumer observed_floor >= lastGroupSeq
        val consumerId = CaptureConsumerIdentity.bootstrap("cap-wal", "sub-gc", "gen-1")
        store.registerConsumer(consumerId, "BOOTSTRAP", "sub-gc", "bootstrap", fSeq)
        store.registerFence("v-end-1", "sub-gc", "V_END", "{}")
        val cutSeq = store.bindFence("v-end-1", CapturePoint("mysql-bin.000001", 600L, 0), "{}")
        store.cover("""{"file":"mysql-bin.000001","pos":600}""", Vector(cutSeq))
        store.verificationCut("v-end-1", "sub-gc", Some(consumerId)) shouldBe None

        store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-gc", "bootstrap", lastGroupSeq, 1L, "cp-wal-1")
        store.verificationCut("v-end-1", "sub-gc", Some(consumerId)) shouldBe Some(cutSeq)

        // P0-2: Reclaiming sealed segments below consumer floor frees BOTH disk segments and per-segment RAM sourceKeys
        val keysBefore = seg1.indexedKeyCount
        keysBefore should be >= 20
        val reclaimed = wal1.reclaimUpTo(lastGroupSeq)
        reclaimed should be > 0L
        seg1.indexedKeyCount should be < keysBefore

        coord1 ! PekkoWalClusterCoordinator.DemoteToFollower(epoch = 3L)
        coord2 ! PekkoWalClusterCoordinator.DemoteToFollower(epoch = 3L)
        wal1.close()
        wal2.close()
      } finally {
        testKit.shutdownTestKit()
        deleteRecursively(dir1)
        deleteRecursively(dir2)
      }
    }

    "detect hybrid MySQL+WAL predecessor gaps, force durable MySQL fallback via CaptureRingResponder, and wake dormant WAL subscriptions" in {
      val dir     = Files.createTempDirectory("pekko-wal-hybrid-gap")
      val open    = newH2Db()
      val testKit = org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit(
        "wal-hybrid-gap-spec",
        com.typesafe.config.ConfigFactory.parseString("pekko.actor.provider = local"))
      try {
        val segStore   = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 1000)
        val primaryWal = new PekkoWalPrimaryLog(segStore)
        val store = new MySQLCaptureStore(
          open,
          "cap-wal",
          "uuid-wal",
          maxBytes = 64L * 1024 * 1024,
          primaryWal = Some(primaryWal))
        store.initialize()

        val schema = store.rememberSchema("orders", """{"columns":["id","v"]}""")
        // sub-stream is already steady-state STREAMING (F bound)
        store.register("sub-stream", "orders", "gen-1", schema.id)
        store.bind("sub-stream", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
        store.registerFence("f-stream", "sub-stream", "F", "{}")
        store.bindFence("f-stream", CapturePoint("mysql-bin.000001", 20L, 0), "{}")

        // First streaming group goes to WAL (prev = fSeq)
        val g1 = makeGroup(store, "orders", 1, 30L)
        val seq100 = store.appendBatchAndCover(
          Vector(g1),
          """{"file":"mysql-bin.000001","pos":30}""",
          alreadyValidated = false,
          requireAllRouted = true)._1.head._2.get.sequence

        // Register a second table `payments` that is still mid-bootstrap (no F bound yet).
        // A multi-table batch containing BOTH `orders` (streaming) and `payments` (bootstrapping)
        // MUST fall back to MySQL L (producing hybrid seq110 in MySQL for `sub-stream`)!
        val paySchema = store.rememberSchema("payments", """{"columns":["id","v"]}""")
        store.register("sub-boot", "payments", "gen-1", paySchema.id)
        store.bind("sub-boot", CapturePoint("mysql-bin.000001", 35L, 0), "{}", stop = false)

        val g2Orders   = makeGroup(store, "orders", 2, 40L)
        val g2Payments = makeGroup(store, "payments", 1, 41L)
        val hybridOut = store.appendBatchAndCover(
          Vector(g2Orders, g2Payments),
          """{"file":"mysql-bin.000001","pos":41}""",
          alreadyValidated = false,
          requireAllRouted = true)._1
        val seq110 = hybridOut.collectFirst { case (_, Some(pg)) if pg.subscriptionId == "sub-stream" => pg.sequence }.get
        seq110 should be > seq100
        primaryWal.hasExternalFallbackAfter("sub-stream", seq100) shouldBe true

        // Cold CaptureRingBuffer (simulating Worker restart with empty ring) + responder backed by primaryWal
        import cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol
        import cn.xuyinyin.magic.cdc.sharedlog.ring.{CaptureRingBuffer, CaptureRingResponder}
        val coldRing  = new CaptureRingBuffer()
        val responder = testKit.spawn(CaptureRingResponder("cap-wal", coldRing, Some(primaryWal), startRegistered = false))
        val probe     = testKit.createTestProbe[CaptureRingProtocol.GapReply]()

        // Case A: seq110 is in MySQL and NO newer WAL frame yet -> responder MUST reply GapMiss (NOT empty GapHit!)
        responder ! CaptureRingProtocol.FetchGap("sub-stream", seq100, 16, probe.ref)
        probe.receiveMessage() shouldBe a[CaptureRingProtocol.GapMiss]

        // Case A2 (P0-B Capture restart): close & reopen WAL + fresh MySQLCaptureStore.initialize()
        // MUST rehydrate externalFallbackHighWater strictly from pekko_capture_log so Ring STILL replies GapMiss!
        primaryWal.close()
        val restartedSeg = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 1000)
        val restartedWal = new PekkoWalPrimaryLog(restartedSeg)
        val restartedStore = new MySQLCaptureStore(
          open,
          "cap-wal",
          "uuid-wal",
          maxBytes = 64L * 1024 * 1024,
          primaryWal = Some(restartedWal))
        restartedStore.initialize()
        restartedWal.hasExternalFallbackAfter("sub-stream", seq100) shouldBe true

        val restartedResponder =
          testKit.spawn(CaptureRingResponder("cap-wal", new CaptureRingBuffer(), Some(restartedWal), startRegistered = false))
        restartedResponder ! CaptureRingProtocol.FetchGap("sub-stream", seq100, 16, probe.ref)
        probe.receiveMessage() shouldBe a[CaptureRingProtocol.GapMiss]

        // Now sub-boot finishes bootstrap (F bound), so subsequent groups go back to WAL (seq120, seq130)
        restartedStore.registerFence("f-boot", "sub-boot", "F", "{}")
        restartedStore.bindFence("f-boot", CapturePoint("mysql-bin.000001", 45L, 0), "{}")
        val g3 = makeGroup(restartedStore, "orders", 3, 50L)
        val g4 = makeGroup(restartedStore, "orders", 4, 60L)
        val walAgain = restartedStore.appendBatchAndCover(
          Vector(g3, g4),
          """{"file":"mysql-bin.000001","pos":60}""",
          alreadyValidated = false,
          requireAllRouted = true)._1.collect { case (_, Some(pg)) if pg.subscriptionId == "sub-stream" => pg }
        walAgain.size shouldBe 2
        val seq120 = walAgain(0).sequence
        val seq130 = walAgain(1).sequence
        walAgain(0).prevSubscriptionSeq shouldBe seq110
        walAgain(1).prevSubscriptionSeq shouldBe seq120

        // Case B: Worker restarts at afterSeq = seq100 -> WAL detects predecessor gap (expected=seq100, actual=seq110)
        // and MUST NOT skip seq110!
        restartedWal.fetchSubscriptionGroupsChecked("sub-stream", seq100, 16) shouldBe
          WalReadResult.GapDetected(expectedPrevSeq = seq100, actualPrevSeq = seq110, firstSeq = seq120)
        restartedResponder ! CaptureRingProtocol.FetchGap("sub-stream", seq100, 16, probe.ref)
        probe.receiveMessage() shouldBe a[CaptureRingProtocol.GapMiss]

        // After Worker falls back to MySQL L and consumes seq110, WAL serves [seq120, seq130] contiguously!
        restartedResponder ! CaptureRingProtocol.FetchGap("sub-stream", seq110, 16, probe.ref)
        val hit = probe.receiveMessage().asInstanceOf[CaptureRingProtocol.GapHit]
        hit.empty shouldBe false
        val decoded = cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec.unpackPushBatch(hit.compressedGroups)
        decoded.map(_.sequence) shouldBe Vector(seq120, seq130)

        // Once caught up at seq130 with no newer MySQL fallback, responder returns empty GapHit (0 MySQL queries!)
        restartedResponder ! CaptureRingProtocol.FetchGap("sub-stream", seq130, 16, probe.ref)
        val idle = probe.receiveMessage().asInstanceOf[CaptureRingProtocol.GapHit]
        idle.empty shouldBe true

        // Case C (P0-C independent Worker): create a separate Worker MySQLCaptureStore (walBacked = true, primaryWal = None)
        // sharing the same state DB. After automatic 100ms debounced watermark flush (no manual flush call),
        // BOTH Capture store AND independent Worker store MUST discover sub-stream as pending!
        val consumerId = CaptureConsumerIdentity.bootstrap("cap-wal", "sub-stream", "gen-1")
        restartedStore.registerConsumer(consumerId, "BOOTSTRAP", "sub-stream", "bootstrap", seq110)

        val workerStore = new MySQLCaptureStore(
          open,
          "cap-wal",
          "uuid-wal",
          maxBytes = 64L * 1024 * 1024,
          walBacked = true)
        workerStore.initialize()

        var workerSawPending = false
        var attempt          = 0
        while (!workerSawPending && attempt < 20) {
          if (workerStore.pendingStreamPage("", 200)._1.contains("sub-stream")) workerSawPending = true
          else {
            Thread.sleep(50L)
            attempt += 1
          }
        }
        workerSawPending shouldBe true
        restartedStore.pendingStreamPage("", 200)._1 should contain("sub-stream")

        // Once consumer advances to seq130, BOTH Capture and independent Worker clear sub-stream cleanly
        workerStore.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-stream", "bootstrap", seq130, 2L, "cp-130")
        restartedStore.pendingStreamPage("", 200)._1 should not contain "sub-stream"
        workerStore.pendingStreamPage("", 200)._1 should not contain "sub-stream"

        restartedWal.close()
      } finally {
        testKit.shutdownTestKit()
        deleteRecursively(dir)
      }
    }

    "advance WAL GC past quiet caught-up cold tables while strictly preserving unconsumed frames for slow tables" in {
      val dir  = Files.createTempDirectory("pekko-wal-p13-gc")
      val open = newH2Db()
      try {
        val segStore   = new PekkoWalSegmentStore(dir, maxSegmentBytes = 4096, maxFramesPerSegment = 8)
        val primaryWal = new PekkoWalPrimaryLog(segStore)
        val store = new MySQLCaptureStore(
          open,
          "cap-wal",
          "uuid-wal",
          maxBytes = 64L * 1024 * 1024,
          primaryWal = Some(primaryWal))
        store.initialize()

        val coldSchema = store.rememberSchema("cold_t", """{"columns":["id","v"]}""")
        val hotSchema  = store.rememberSchema("hot_t", """{"columns":["id","v"]}""")
        val slowSchema = store.rememberSchema("slow_t", """{"columns":["id","v"]}""")

        store.register("sub-cold", "cold_t", "gen-1", coldSchema.id)
        store.bind("sub-cold", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
        store.registerFence("f-cold", "sub-cold", "F", "{}")
        val coldF = store.bindFence("f-cold", CapturePoint("mysql-bin.000001", 12L, 0), "{}")

        store.register("sub-hot", "hot_t", "gen-1", hotSchema.id)
        store.bind("sub-hot", CapturePoint("mysql-bin.000001", 14L, 0), "{}", stop = false)
        store.registerFence("f-hot", "sub-hot", "F", "{}")
        val hotF = store.bindFence("f-hot", CapturePoint("mysql-bin.000001", 16L, 0), "{}")

        val coldConsumer = CaptureConsumerIdentity.bootstrap("cap-wal", "sub-cold", "gen-1")
        val hotConsumer  = CaptureConsumerIdentity.bootstrap("cap-wal", "sub-hot", "gen-1")
        store.registerConsumer(coldConsumer, "BOOTSTRAP", "sub-cold", "bootstrap", coldF)
        store.registerConsumer(hotConsumer, "BOOTSTRAP", "sub-hot", "bootstrap", hotF)

        // cold_t receives 1 early group and catches up completely; never receives DML again!
        val coldSeq = store.appendBatchAndCover(
          Vector(makeGroup(store, "cold_t", 1, 20L)),
          """{"file":"mysql-bin.000001","pos":20}""",
          alreadyValidated = false,
          requireAllRouted = true)._1.head._2.get.sequence
        store.projectConsumerJournal(coldConsumer, "BOOTSTRAP", "sub-cold", "bootstrap", coldSeq, 1L, "cp-cold")
        // Verify journal_floor alongside observed_floor (C01: BOOTSTRAP consumers never reclaim on unverified observed_floor).
        def setVerifiedFloor(cid: String, seq: Long): Unit = {
          val c = open()
          try {
            val ps = c.prepareStatement(
              "UPDATE pekko_capture_consumers_v1 SET journal_floor = ? WHERE capture_id = ? AND consumer_id = ?")
            try {
              ps.setLong(1, seq)
              ps.setString(2, "cap-wal")
              ps.setString(3, cid)
              ps.executeUpdate()
            } finally ps.close()
          } finally c.close()
        }
        setVerifiedFloor(coldConsumer, coldSeq)

        // hot_t writes 24 groups across multiple rolled WAL segments and catches up to the tip
        val hotGroups = (1 to 24).toVector.map(i => makeGroup(store, "hot_t", i, 30L + i * 10L))
        val hotLast = store.appendBatchAndCover(
          hotGroups,
          """{"file":"mysql-bin.000001","pos":300}""",
          alreadyValidated = false,
          requireAllRouted = true)._1.last._2.get.sequence
        store.projectConsumerJournal(hotConsumer, "BOOTSTRAP", "sub-hot", "bootstrap", hotLast, 1L, "cp-hot")
        setVerifiedFloor(hotConsumer, hotLast)
        segStore.segmentCount should be >= 3

        // 1. Quiet caught-up cold_t (floor == coldSeq) MUST NOT pin WAL segments written for hot_t!
        val report1 = store.reclaimPrimaryWalSegmentsWithReport()
        report1.reclaimedFrames should be > 0L
        report1.laggingBlockers shouldBe empty
        segStore.segmentCount shouldBe 1

        // 2. Now add a genuinely lagging slow_t that leaves 2 unconsumed events in WAL while hot_t rolls more segments
        store.register("sub-slow", "slow_t", "gen-1", slowSchema.id)
        store.bind("sub-slow", CapturePoint("mysql-bin.000001", 310L, 0), "{}", stop = false)
        store.registerFence("f-slow", "sub-slow", "F", "{}")
        val slowF = store.bindFence("f-slow", CapturePoint("mysql-bin.000001", 315L, 0), "{}")
        val slowConsumer = CaptureConsumerIdentity.bootstrap("cap-wal", "sub-slow", "gen-1")
        store.registerConsumer(slowConsumer, "BOOTSTRAP", "sub-slow", "bootstrap", slowF)
        store.projectConsumerJournal(slowConsumer, "BOOTSTRAP", "sub-slow", "bootstrap", slowF, 1L, "cp-slow-0")
        setVerifiedFloor(slowConsumer, slowF)

        val slowGroups = Vector(makeGroup(store, "slow_t", 1, 320L), makeGroup(store, "slow_t", 2, 330L))
        val slowSeqs = store.appendBatchAndCover(
          slowGroups,
          """{"file":"mysql-bin.000001","pos":330}""",
          alreadyValidated = false,
          requireAllRouted = true)._1.map(_._2.get.sequence)

        val moreHot = (25 to 48).toVector.map(i => makeGroup(store, "hot_t", i, 400L + i * 10L))
        val hotLast2 = store.appendBatchAndCover(
          moreHot,
          """{"file":"mysql-bin.000001","pos":900}""",
          alreadyValidated = false,
          requireAllRouted = true)._1.last._2.get.sequence
        store.projectConsumerJournal(hotConsumer, "BOOTSTRAP", "sub-hot", "bootstrap", hotLast2, 2L, "cp-hot-2")
        setVerifiedFloor(hotConsumer, hotLast2)

        // Enforce a tight 256B retention budget: report MUST flag overBudget & identify sub-slow,
        // while NEVER deleting slow_t's unconsumed WAL frames!
        val report2 = store.reclaimPrimaryWalSegmentsWithReport(maxRetainedBytes = 256L)
        report2.overBudget shouldBe true
        report2.laggingBlockers.map(_.subscriptionId) shouldBe Vector("sub-slow")
        report2.laggingBlockers.head.consumerFloor shouldBe slowF
        report2.laggingBlockers.head.latestSeq shouldBe slowSeqs.last

        // Slow table's unconsumed frames remain 100% intact and readable contiguously!
        primaryWal.fetchSubscriptionGroupsChecked("sub-slow", slowF, 10) match {
          case WalReadResult.Contiguous(gs) => gs.map(_.sequence) shouldBe slowSeqs
          case other                        => fail(s"Expected contiguous slow_t frames preserved, got $other")
        }

        primaryWal.close()
      } finally {
        deleteRecursively(dir)
      }
    }

    "retain dirty WAL watermarks across transient DB flush failure and retry until independent Worker sees backlog" in {
      val dir      = Files.createTempDirectory("pekko-wal-watermark-retry")
      val baseOpen = newH2Db()
      val failDb   = new java.util.concurrent.atomic.AtomicBoolean(false)
      val failures = new java.util.concurrent.atomic.AtomicInteger(0)
      val flakyOpen: () => Connection = () => {
        if (failDb.get()) {
          failures.incrementAndGet()
          throw new java.sql.SQLTransientConnectionException("injected transient state-DB failure")
        }
        baseOpen()
      }

      try {
        val segStore   = new PekkoWalSegmentStore(dir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 1000)
        val primaryWal = new PekkoWalPrimaryLog(segStore)
        val captureStore = new MySQLCaptureStore(
          flakyOpen,
          "cap-wal",
          "uuid-wal",
          maxBytes = 64L * 1024 * 1024,
          primaryWal = Some(primaryWal))
        captureStore.initialize()

        val workerStore = new MySQLCaptureStore(
          baseOpen,
          "cap-wal",
          "uuid-wal",
          maxBytes = 64L * 1024 * 1024,
          primaryWal = None,
          walBacked = true)

        val schema = captureStore.rememberSchema("orders", """{"columns":["id","v"]}""")
        captureStore.register("sub-retry", "orders", "gen-1", schema.id)
        captureStore.bind("sub-retry", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
        captureStore.registerFence("f-retry", "sub-retry", "F", "{}")
        val fSeq = captureStore.bindFence("f-retry", CapturePoint("mysql-bin.000001", 20L, 0), "{}")
        val consumerId = CaptureConsumerIdentity.bootstrap("cap-wal", "sub-retry", "gen-1")
        captureStore.registerConsumer(consumerId, "BOOTSTRAP", "sub-retry", "bootstrap", fSeq)
        captureStore.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-retry", "bootstrap", fSeq, 1L, "cp-0")

        // Warm table metadata cache on Capture before injecting DB outage during watermark flush
        val g0 = makeGroup(captureStore, "orders", 1, 30L)
        val seq0 = captureStore
          .appendBatchAndCover(Vector(g0), """{"file":"mysql-bin.000001","pos":30}""", alreadyValidated = false, requireAllRouted = true)
          ._1
          .head
          ._2
          .get
          .sequence
        captureStore.flushPrimaryWalWatermarks() shouldBe 1
        captureStore.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-retry", "bootstrap", seq0, 2L, "cp-1")
        workerStore.pendingStreamPage("", 200)._1 should not contain "sub-retry"

        // Inject DB outage BEFORE appending the next WAL group so the 100ms async watermark flush fails
        failDb.set(true)
        val g1 = makeGroup(captureStore, "orders", 2, 40L)
        captureStore.appendBatchAndCover(
          Vector(g1),
          """{"file":"mysql-bin.000001","pos":40}""",
          alreadyValidated = false,
          requireAllRouted = true)

        // Wait until the deferred async flush hits at least 1 injected DB failure
        var waitedMs = 0
        while (failures.get() == 0 && waitedMs < 2000) {
          Thread.sleep(25L)
          waitedMs += 25
        }
        failures.get() should be >= 1
        // While DB failed, independent Worker still doesn't see the new watermark
        workerStore.pendingStreamPage("", 200)._1 should not contain "sub-retry"

        // Restore DB connectivity with ZERO new writes and ZERO Capture restart:
        // automatic backoff retry MUST flush the retained dirty watermark!
        failDb.set(false)
        var workerPending = Set.empty[String]
        var retryWaitMs   = 0
        while (!workerPending.contains("sub-retry") && retryWaitMs < 3000) {
          Thread.sleep(50L)
          retryWaitMs += 50
          workerPending = workerStore.pendingStreamPage("", 200)._1
        }
        workerPending should contain("sub-retry")

        // Also verify synchronous failure on manual flushPrimaryWalWatermarks() retains the entry for next manual/GC flush
        val g2 = makeGroup(captureStore, "orders", 3, 50L)
        failDb.set(true)
        val seq2 = captureStore
          .appendBatchAndCover(Vector(g2), """{"file":"mysql-bin.000001","pos":50}""", alreadyValidated = false, requireAllRouted = true)
          ._1
          .head
          ._2
          .get
          .sequence
        intercept[java.sql.SQLTransientConnectionException] {
          captureStore.flushPrimaryWalWatermarks()
        }
        workerStore.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-retry", "bootstrap", seq2 - 1L, 3L, "cp-2")
        workerStore.pendingStreamPage("", 200)._1 should not contain "sub-retry"
        failDb.set(false)
        captureStore.flushPrimaryWalWatermarks()
        workerStore.pendingStreamPage("", 200)._1 should contain("sub-retry")

        primaryWal.close()
      } finally {
        deleteRecursively(dir)
      }
    }
  }
}
