package cn.xuyinyin.magic.cdc.sharedlog.ack

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.model.{CdcOperation, MySQLCdcEnvelope, MySQLCdcGroup, MySQLCdcSourcePosition}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureLogPartitionManager, CapturePoint, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.sharedlog.wal.{PekkoWalPrimaryLog, PekkoWalSegmentStore}

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import spray.json.{JsNumber, JsObject, JsString}

import java.nio.file.Files
import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * Verifies the A2.4 / B6.3 GC safety proof counterexample:
 * when `observed_floor` leads `journal_floor` (e.g. `observed_floor = 120`, `journal_floor = 80`,
 * `checkpoint_seq = 150`), physical deletion across `reclaimConsumedGroups`, `maintainPartitions`
 * (`computeGlobalSafeDropCeiling`), and WAL segment GC MUST NEVER delete frames in `[journal_floor, observed_floor)`.
 */
final class CaptureGcVerifiedFloorSafetySpec extends AnyFunSuite with Matchers {

  private def newH2Db(): () => Connection = {
    val dbName = s"gc_verified_floor_${UUID.randomUUID().toString.replace("-", "")}"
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

  test("physical GROUP GC and partition drop NEVER delete frames between journal_floor and observed_floor") {
    val open  = newH2Db()
    val store = new MySQLCaptureStore(open, "cap-gc", "uuid-gc", maxBytes = 64L * 1024 * 1024)
    store.initialize()

    val schema = store.rememberSchema("orders", """{"columns":["id","v"]}""")
    store.register("sub-safe", "orders", "gen-1", schema.id)
    store.bind("sub-safe", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
    store.registerFence("f-safe", "sub-safe", "F", "{}")
    val fSeq = store.bindFence("f-safe", CapturePoint("mysql-bin.000001", 20L, 0), "{}")

    // Append 140 GROUP frames + periodic ACKs so we have seqs spanning past 150
    val seqs = (1 to 140).toVector.map { i =>
      val (out, _) = store.appendBatchAndCover(
        Vector(makeGroup(store, "orders", i, 30L + i * 10L)),
        s"""{"file":"mysql-bin.000001","pos":${30L + i * 10L}}""",
        alreadyValidated = false,
        requireAllRouted = true)
      out.head._2.get.sequence
    }
    val floorVerified = seqs(39)  // e.g. ~80
    val floorObserved = seqs(59)  // e.g. ~120
    floorObserved should be > floorVerified

    val consumerId = CaptureConsumerIdentity.bootstrap("cap-gc", "sub-safe", "gen-1")
    store.registerConsumer(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", fSeq)
    store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-safe", "bootstrap", floorObserved, 2L, "cp-obs")

    // Simulate verified journal_floor lagging behind observed_floor (journal_floor = floorVerified < floorObserved)
    // AND seal an ACK checkpoint strictly above floorObserved
    val c = open()
    try {
      val jdbc = new FencedJdbc(open)
      jdbc.update(
        c,
        "UPDATE pekko_capture_consumers_v1 SET journal_floor = ? WHERE capture_id = ? AND consumer_id = ?",
        floorVerified,
        "cap-gc",
        consumerId)
      store.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 32, maxDeleteRows = 10)

      // 1. Partition safeDropCeiling MUST stop at journal_floor (floorVerified), NOT observed_floor!
      val ceiling = CaptureLogPartitionManager.computeGlobalSafeDropCeiling(jdbc, c)
      ceiling shouldBe floorVerified

      // 2. Intra-window GROUP GC MUST NOT delete any frame >= floorVerified (preserving [floorVerified, floorObserved])
      store.reclaimConsumedGroups(maxDeleteRows = 1000)
      val preserved = jdbc
        .query(
          c,
          "SELECT seq FROM pekko_capture_log WHERE capture_id = ? AND kind = 'GROUP' AND seq >= ? AND seq <= ? ORDER BY seq",
          "cap-gc",
          floorVerified,
          floorObserved)
        .map(_("seq").toLong)
      preserved should contain(floorVerified)
      preserved should contain(floorObserved)
      preserved.size shouldBe 21 // seqs(39) through seqs(59) inclusive

      // 3. When discovery_status = 'COMPLETE' and journal_floor = 0, GC MUST fail-closed (ceiling == 0)
      jdbc.update(c, "UPDATE pekko_capture_gc_state_v1 SET discovery_status = 'COMPLETE' WHERE capture_id = ?", "cap-gc")
      jdbc.update(
        c,
        "UPDATE pekko_capture_consumers_v1 SET journal_floor = 0 WHERE capture_id = ? AND consumer_id = ?",
        "cap-gc",
        consumerId)
      CaptureLogPartitionManager.computeGlobalSafeDropCeiling(jdbc, c) shouldBe 0L
    } finally c.close()
  }

  test("WAL segment GC respects lagging verified journal_floor over unverified observed_floor") {
    val dir  = Files.createTempDirectory("wal-gc-verified-floor")
    val open = newH2Db()
    try {
      val segStore   = new PekkoWalSegmentStore(dir, maxSegmentBytes = 4096, maxFramesPerSegment = 8)
      val primaryWal = new PekkoWalPrimaryLog(segStore)
      val store = new MySQLCaptureStore(
        open,
        "cap-gc",
        "uuid-gc",
        maxBytes = 64L * 1024 * 1024,
        primaryWal = Some(primaryWal))
      store.initialize()

      val schema = store.rememberSchema("orders", """{"columns":["id","v"]}""")
      store.register("sub-wal", "orders", "gen-1", schema.id)
      store.bind("sub-wal", CapturePoint("mysql-bin.000001", 10L, 0), "{}", stop = false)
      store.registerFence("f-wal", "sub-wal", "F", "{}")
      val fSeq = store.bindFence("f-wal", CapturePoint("mysql-bin.000001", 20L, 0), "{}")

      val groups = (1 to 32).toVector.map(i => makeGroup(store, "orders", i, 30L + i * 10L))
      val written = store
        .appendBatchAndCover(groups, """{"file":"mysql-bin.000001","pos":400}""", alreadyValidated = false, requireAllRouted = true)
        ._1
        .map(_._2.get.sequence)
      val verifiedSeq = written(3)
      val observedSeq = written.last

      val consumerId = CaptureConsumerIdentity.bootstrap("cap-gc", "sub-wal", "gen-1")
      store.registerConsumer(consumerId, "BOOTSTRAP", "sub-wal", "bootstrap", fSeq)
      store.projectConsumerJournal(consumerId, "BOOTSTRAP", "sub-wal", "bootstrap", observedSeq, 1L, "cp-obs")

      val c = open()
      try {
        new FencedJdbc(open).update(
          c,
          "UPDATE pekko_capture_consumers_v1 SET journal_floor = ? WHERE capture_id = ? AND consumer_id = ?",
          verifiedSeq,
          "cap-gc",
          consumerId)
      } finally c.close()

      // WAL GC MUST NOT treat sub-wal as caught up (because verified journal_floor = verifiedSeq < observedSeq)
      val report = store.reclaimPrimaryWalSegmentsWithReport()
      report.globalSafeFloor shouldBe verifiedSeq
      report.laggingBlockers.map(_.subscriptionId) should contain("sub-wal")
      // All unverified frames after verifiedSeq remain 100% readable in WAL
      primaryWal.fetchSubscriptionGroups("sub-wal", afterSeq = verifiedSeq, limit = 50).map(_.sequence) shouldBe
        written.drop(4)

      primaryWal.close()
    } finally {
      val s = Files.walk(dir)
      try s.sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists)
      finally s.close()
    }
  }
}
