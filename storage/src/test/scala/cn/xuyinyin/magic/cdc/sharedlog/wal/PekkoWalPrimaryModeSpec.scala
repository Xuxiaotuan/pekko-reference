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
  }
}
