package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.control.CdcTaskStore
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity
import cn.xuyinyin.magic.cdc.sharedlog.wal.{PekkoWalPrimaryLog, PekkoWalSegmentStore}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.nio.file.Files
import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet}
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * v1.1 C1.2 / C3.1 regression suite for `pendingStreamPage` cursor progression past the 200-row
 * boundary and SQL `activation_bucket` pushdown (`R_pending(P): P x -> 1.0x`).
 *
 * Verifies:
 *   1. Backward-compatible unfiltered paging (`buckets = Set.empty`) across 450 `CAPTURE_READY`
 *      subscriptions (`> 200` page boundary) wakes start (1), middle (220), and tail (449) across
 *      3 pages with zero starvation and clean cursor wrap-around.
 *   2. An empty intermediate page of 200 caught-up subscriptions still advances its keyset cursor
 *      using the raw SQL page size (`rows.size == limit`), never stranding the tail page.
 *   3. Newly registered subscriptions populate `activation_bucket = CdcTaskStore.activationBucketOf(id)`
 *      on insert, and legacy `-1` rows are safely visible pre-backfill via `OR s.activation_bucket = -1`
 *      and deterministically backfilled on `store.initialize()`.
 *   4. Across 4 independent daemon partitions (`CdcTaskStore.bucketsForPartition(pid, 4)`), SQL
 *      bucket pushdown achieves exact `R_pending(4) == 1.0x` SQL row scan across 450 subscriptions
 *      with 0 cross-partition overlap and 0 starvation across the 200-row boundary (including WAL-only
 *      pending candidates).
 */
final class PendingStreamPageCursorSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  private val CaptureId = "cap-c12"
  private val PageSize  = 200
  private val TotalSubs = 450

  private final class SqlProbe {
    val statements     = new AtomicInteger(0)
    val subRowsScanned = new AtomicInteger(0)
    val scannedSubIds  = new ConcurrentLinkedQueue[String]()

    def reset(): Unit = {
      statements.set(0)
      subRowsScanned.set(0)
      scannedSubIds.clear()
    }
  }

  private def countingOpen(url: String, probe: SqlProbe): () => Connection = () => {
    val real = DriverManager.getConnection(url, "sa", "")
    Proxy
      .newProxyInstance(
        classOf[Connection].getClassLoader,
        Array(classOf[Connection]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
            if (method.getName == "prepareStatement" || method.getName == "createStatement")
              probe.statements.incrementAndGet()
            val result =
              try method.invoke(real, (if (args == null) Array.empty[AnyRef] else args): _*)
              catch { case e: InvocationTargetException => throw e.getCause }
            if (method.getName == "prepareStatement" && args != null && args.nonEmpty && args(0) != null &&
              args(0).toString.contains("FROM pekko_capture_subscriptions")) {
              val ps = result.asInstanceOf[PreparedStatement]
              Proxy
                .newProxyInstance(
                  classOf[PreparedStatement].getClassLoader,
                  Array(classOf[PreparedStatement]),
                  new InvocationHandler {
                    override def invoke(pProxy: Any, pMethod: Method, pArgs: Array[AnyRef]): AnyRef = {
                      val pRes =
                        try pMethod.invoke(ps, (if (pArgs == null) Array.empty[AnyRef] else pArgs): _*)
                        catch { case e: InvocationTargetException => throw e.getCause }
                      if (pMethod.getName == "executeQuery" && pRes.isInstanceOf[ResultSet]) {
                        val rs = pRes.asInstanceOf[ResultSet]
                        Proxy
                          .newProxyInstance(
                            classOf[ResultSet].getClassLoader,
                            Array(classOf[ResultSet]),
                            new InvocationHandler {
                              override def invoke(rProxy: Any, rMethod: Method, rArgs: Array[AnyRef]): AnyRef = {
                                val rRes =
                                  try rMethod.invoke(rs, (if (rArgs == null) Array.empty[AnyRef] else rArgs): _*)
                                  catch { case e: InvocationTargetException => throw e.getCause }
                                if (rMethod.getName == "next" && java.lang.Boolean.TRUE.equals(rRes)) {
                                  probe.subRowsScanned.incrementAndGet()
                                  probe.scannedSubIds.add(rs.getString("request_id"))
                                }
                                rRes
                              }
                            }
                          )
                          .asInstanceOf[ResultSet]
                      } else pRes
                    }
                  }
                )
                .asInstanceOf[PreparedStatement]
            } else result
          }
        }
      )
      .asInstanceOf[Connection]
  }

  private def newStore(primaryWal: Option[PekkoWalPrimaryLog] = None): (MySQLCaptureStore, SqlProbe, String) = {
    val db    = "cdc_c12_cursor_" + UUID.randomUUID().toString.replace("-", "")
    val url   = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val probe = new SqlProbe
    val store = new MySQLCaptureStore(
      countingOpen(url, probe),
      CaptureId,
      "lineage-c12",
      maxBytes = 64L * 1024 * 1024,
      partitionStep = 64L,
      primaryWal = primaryWal,
      walBacked = primaryWal.isDefined)
    store.initialize()
    (store, probe, url)
  }

  private def subId(index: Int): String = f"sub-$index%04d"

  private def seedCatalog(
      url: String,
      pendingIndices: Set[Int],
      populateBuckets: Boolean = true): Vector[String] = {
    val ids  = (1 to TotalSubs).map(subId).toVector
    val conn = DriverManager.getConnection(url, "sa", "")
    conn.setAutoCommit(false)
    try {
      val insertSub = conn.prepareStatement(
        """INSERT INTO pekko_capture_subscriptions
          |(capture_id, request_id, table_name, generation, status, schema_id, last_group_seq, activation_bucket)
          |VALUES(?, ?, ?, 'gen-1', 'CAPTURE_READY', 'schema-1', ?, ?)""".stripMargin)
      val insertConsumer = conn.prepareStatement(
        """INSERT INTO pekko_capture_consumers_v1
          |(capture_id, consumer_id, consumer_kind, subscription_id, source_node,
          | journal_floor, audit_floor, observed_floor, journal_revision, checkpoint_id)
          |VALUES(?, ?, 'BOOTSTRAP', ?, 'node-1', 10, 10, 10, 1, 'ckpt-1')""".stripMargin)
      try {
        (1 to TotalSubs).foreach { i =>
          val id        = subId(i)
          val latestSeq = if (pendingIndices.contains(i)) 50L else 10L
          val bucket    = if (populateBuckets) CdcTaskStore.activationBucketOf(id) else -1
          insertSub.setString(1, CaptureId)
          insertSub.setString(2, id)
          insertSub.setString(3, f"tbl_$i%04d")
          insertSub.setLong(4, latestSeq)
          insertSub.setInt(5, bucket)
          insertSub.addBatch()

          val consumerId = CaptureConsumerIdentity.bootstrap(CaptureId, id, "gen-1")
          insertConsumer.setString(1, CaptureId)
          insertConsumer.setString(2, consumerId)
          insertConsumer.setString(3, id)
          insertConsumer.addBatch()
        }
        insertSub.executeBatch()
        insertConsumer.executeBatch()
        conn.commit()
      } finally {
        insertSub.close()
        insertConsumer.close()
      }
    } finally conn.close()
    ids
  }

  private def sweepAllPages(
      store: MySQLCaptureStore,
      limit: Int,
      buckets: Set[Int] = Set.empty): Vector[(Set[String], Option[String])] = {
    val pages  = Vector.newBuilder[(Set[String], Option[String])]
    var cursor = Option("")
    while (cursor.isDefined) {
      val (pending, next) = store.pendingStreamPage(cursor.get, limit, buckets)
      pages += (pending -> next)
      cursor = next
    }
    pages.result()
  }

  "MySQLCaptureStore.pendingStreamPage (v1.1 C1.2 / C3.1)" should {

    "advance cleanly across the 200-row boundary to wake start (1), middle (220), and tail (449) subscriptions" in {
      val (store, probe, url) = newStore()
      seedCatalog(url, pendingIndices = Set(1, 220, 449))

      probe.reset()
      val pages = sweepAllPages(store, PageSize)

      pages.size shouldBe 3
      pages(0) shouldBe (Set(subId(1)) -> Some(subId(200)))
      pages(1) shouldBe (Set(subId(220)) -> Some(subId(400)))
      pages(2) shouldBe (Set(subId(449)) -> None)

      // Each non-empty page issues exactly 2 SQL statements (subscription page + batched BOOTSTRAP consumer lookup)
      probe.statements.get() shouldBe 6
      probe.subRowsScanned.get() shouldBe TotalSubs

      // Once all 3 catch up (observed_floor = 50), another full sweep yields 0 pending while still traversing all 3 pages
      val conn = DriverManager.getConnection(url, "sa", "")
      try {
        val st = conn.createStatement()
        try st.executeUpdate("UPDATE pekko_capture_consumers_v1 SET observed_floor = 50")
        finally st.close()
      } finally conn.close()

      val settled = sweepAllPages(store, PageSize)
      settled.size shouldBe 3
      settled.flatMap(_._1) shouldBe empty
      settled.map(_._2) shouldBe Vector(Some(subId(200)), Some(subId(400)), None)
    }

    "never reset cursor prematurely when an entire 200-row middle page has zero pending backlog" in {
      val (store, _, url) = newStore()
      // Page 1 has start backlog (1), Page 2 (201..400) is 100% idle, Page 3 has tail backlog (449)
      seedCatalog(url, pendingIndices = Set(1, 449))

      val pages = sweepAllPages(store, PageSize)

      pages.size shouldBe 3
      pages(0) shouldBe (Set(subId(1)) -> Some(subId(200)))
      pages(1) shouldBe (Set.empty[String] -> Some(subId(400)))
      pages(2) shouldBe (Set(subId(449)) -> None)
    }

    "populate activation_bucket on register and backfill legacy -1 rows on initialize" in {
      val (store, _, url) = newStore()
      val schema          = store.rememberSchema("orders", """{"table":"orders","columns":["id"]}""")
      store.register("sub-reg-1", "orders", "gen-1", schema.id)

      val conn = DriverManager.getConnection(url, "sa", "")
      try {
        val rs = conn
          .createStatement()
          .executeQuery("SELECT activation_bucket FROM pekko_capture_subscriptions WHERE request_id = 'sub-reg-1'")
        try {
          rs.next() shouldBe true
          rs.getInt(1) shouldBe CdcTaskStore.activationBucketOf("sub-reg-1")
        } finally rs.close()
      } finally conn.close()

      // Seed 450 legacy rows with activation_bucket = -1
      seedCatalog(url, pendingIndices = Set(1, 220, 449), populateBuckets = false)

      // Pre-backfill: rolling-upgrade fallback (`OR s.activation_bucket = -1`) still wakes all 3 pending targets
      // with zero cross-partition duplicates and zero starvation.
      val preBackfillWoken = (0 until 4).flatMap { pid =>
        val buckets = CdcTaskStore.bucketsForPartition(pid, 4).toSet
        sweepAllPages(store, PageSize, buckets).flatMap(_._1)
      }
      preBackfillWoken.size shouldBe 3
      preBackfillWoken.toSet shouldBe Set(subId(1), subId(220), subId(449))

      // Re-running initialize() deterministically backfills all 450 legacy -1 rows
      store.initialize()

      val verifyConn = DriverManager.getConnection(url, "sa", "")
      try {
        val rs = verifyConn
          .createStatement()
          .executeQuery("SELECT COUNT(*) FROM pekko_capture_subscriptions WHERE activation_bucket < 0")
        try {
          rs.next() shouldBe true
          rs.getInt(1) shouldBe 0
        } finally rs.close()
      } finally verifyConn.close()
    }

    "push activation_bucket into SQL across 4 partitions achieving exact R_pending(4) == 1.0x scan with 0 overlap and 0 starvation" in {
      val (store, probe, url) = newStore()
      val pendingTargets      = Set(1, 220, 449)
      val allIds              = seedCatalog(url, pendingIndices = pendingTargets, populateBuckets = true)
      val totalPartitions     = 4

      def owns(id: String, pid: Int): Boolean =
        Math.floorMod(CdcTaskStore.activationBucketOf(id), totalPartitions) == pid

      // 1. Verify mathematical partition completeness across all 450 subscription IDs
      val bucketsByPartition =
        (0 until totalPartitions).map(pid => CdcTaskStore.bucketsForPartition(pid, totalPartitions).toSet)
      bucketsByPartition.map(_.size).sum shouldBe CdcTaskStore.ActivationBucketCount
      bucketsByPartition.reduce(_ ++ _).size shouldBe CdcTaskStore.ActivationBucketCount

      val ownershipCounts = allIds.map(id => (0 until totalPartitions).count(pid => owns(id, pid)))
      ownershipCounts.forall(_ == 1) shouldBe true

      // 2. Baseline 1-partition unfiltered sweep
      probe.reset()
      val singlePartitionPages = sweepAllPages(store, PageSize)
      val baselineRows         = probe.subRowsScanned.get()
      singlePartitionPages.size shouldBe 3
      baselineRows shouldBe TotalSubs

      // 3. 4-partition SQL bucket pushdown at production pageSize = 200
      probe.reset()
      val wokenAt200 = (0 until totalPartitions).map { pid =>
        val buckets = bucketsByPartition(pid)
        val pages   = sweepAllPages(store, PageSize, buckets)
        val woken   = pages.flatMap(_._1).toSet
        woken.foreach(id => owns(id, pid) shouldBe true)
        (pid, pages.size, woken)
      }
      val rowsScannedAt200 = probe.subRowsScanned.get()
      val idsScannedAt200  = scala.jdk.CollectionConverters.CollectionHasAsScala(probe.scannedSubIds).asScala.toVector

      val rPendingAt200 = rowsScannedAt200.toDouble / baselineRows.toDouble
      rPendingAt200 shouldBe 1.0
      idsScannedAt200.size shouldBe TotalSubs
      idsScannedAt200.distinct.size shouldBe TotalSubs
      idsScannedAt200.toSet shouldBe allIds.toSet

      val allWokenAt200 = wokenAt200.flatMap(_._3)
      allWokenAt200.size shouldBe pendingTargets.size
      allWokenAt200.toSet shouldBe pendingTargets.map(subId)

      // 4. 4-partition SQL bucket pushdown at small pageSize = 50 (forces 3 pages per partition across the 450 rows)
      probe.reset()
      val wokenAt50 = (0 until totalPartitions).map { pid =>
        val buckets = bucketsByPartition(pid)
        val pages   = sweepAllPages(store, limit = 50, buckets = buckets)
        val woken   = pages.flatMap(_._1).toSet
        woken.foreach(id => owns(id, pid) shouldBe true)
        (pid, pages.size, woken)
      }
      val rowsScannedAt50 = probe.subRowsScanned.get()
      val idsScannedAt50  = scala.jdk.CollectionConverters.CollectionHasAsScala(probe.scannedSubIds).asScala.toVector

      // Every partition traversed multiple pages, yet aggregate scan across all 4 partitions stays exact 1.0x!
      wokenAt50.foreach { case (_, pagesVisited, _) => pagesVisited should be >= 2 }
      (rowsScannedAt50.toDouble / baselineRows.toDouble) shouldBe 1.0
      idsScannedAt50.size shouldBe TotalSubs
      idsScannedAt50.distinct.size shouldBe TotalSubs

      val allWokenAt50 = wokenAt50.flatMap(_._3)
      allWokenAt50.size shouldBe pendingTargets.size
      allWokenAt50.toSet shouldBe pendingTargets.map(subId)
    }

    "filter WAL-only pending candidates by the same activation_bucket set" in {
      val walDir = Files.createTempDirectory("cdc-c31-wal-")
      val wal    = new PekkoWalPrimaryLog(new PekkoWalSegmentStore(walDir, maxSegmentBytes = 1024 * 1024, maxFramesPerSegment = 1000))
      try {
        val (store, probe, url) = newStore(primaryWal = Some(wal))
        // Seed 450 caught-up rows in MySQL (`last_group_seq = 10`, `observed_floor = 10`)
        seedCatalog(url, pendingIndices = Set.empty, populateBuckets = true)

        // Advance only WAL in-memory sequence (never flushed to MySQL `last_group_seq`) for start/middle/tail
        val walTargets = Set(1, 220, 449)
        walTargets.foreach(i => wal.recordExternalFallback(subId(i), 99L))

        probe.reset()
        val wokenByPartition = (0 until 4).map { pid =>
          val buckets = CdcTaskStore.bucketsForPartition(pid, 4).toSet
          val woken   = sweepAllPages(store, PageSize, buckets).flatMap(_._1).toSet
          woken.foreach(id => buckets should contain(CdcTaskStore.activationBucketOf(id)))
          woken
        }

        probe.subRowsScanned.get() shouldBe TotalSubs
        wokenByPartition.map(_.size).sum shouldBe walTargets.size
        wokenByPartition.reduce(_ ++ _) shouldBe walTargets.map(subId)
      } finally {
        wal.close()
        Files.walk(walDir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists)
      }
    }
  }
}
