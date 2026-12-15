package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.control.CdcTaskStore
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable

/**
 * v1.1 C1.2 regression suite for `pendingStreamPage` cursor progression past the 200-row
 * boundary and multi-partition scan coverage / amplification accounting (`R(P)`).
 *
 * Verifies:
 *   1. Across 450 `CAPTURE_READY` subscriptions (`> 200` page boundary), pending backlog at the
 *      start (index 1), middle (index 220), and tail (index 449) is discovered across 3 pages
 *      with zero starvation and clean cursor wrap-around.
 *   2. An empty intermediate page of 200 caught-up subscriptions still advances its keyset cursor
 *      using the raw unfiltered DB page size (`rows.size == limit`), never stranding the tail page.
 *   3. Across 4 independent daemon partitions (`CdcTaskStore.bucketsForPartition(pid, 4)`), every
 *      subscription belongs to exactly 1 partition (100% coverage, 0 duplicates, 0 dropped), all
 *      3 pending subscriptions are woken by their owning partition, and the un-pushed-down scan
 *      amplification ratio `R(4) = 4.0x` is directly observed and bounded.
 */
final class PendingStreamPageCursorSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  private val CaptureId = "cap-c12"
  private val PageSize  = 200
  private val TotalSubs = 450

  private def countingOpen(url: String, statements: AtomicInteger): () => Connection = () => {
    val real = DriverManager.getConnection(url, "sa", "")
    Proxy
      .newProxyInstance(
        classOf[Connection].getClassLoader,
        Array(classOf[Connection]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
            if (method.getName == "prepareStatement" || method.getName == "createStatement")
              statements.incrementAndGet()
            try method.invoke(real, (if (args == null) Array.empty[AnyRef] else args): _*)
            catch { case e: InvocationTargetException => throw e.getCause }
          }
        }
      )
      .asInstanceOf[Connection]
  }

  private def newStore(): (MySQLCaptureStore, AtomicInteger, String) = {
    val db         = "cdc_c12_cursor_" + UUID.randomUUID().toString.replace("-", "")
    val url        = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val statements = new AtomicInteger(0)
    val store = new MySQLCaptureStore(
      countingOpen(url, statements),
      CaptureId,
      "lineage-c12",
      maxBytes = 64L * 1024 * 1024,
      partitionStep = 64L)
    store.initialize()
    (store, statements, url)
  }

  private def subId(index: Int): String = f"sub-$index%04d"

  private def seedCatalog(url: String, pendingIndices: Set[Int]): Vector[String] = {
    val ids  = (1 to TotalSubs).map(subId).toVector
    val conn = DriverManager.getConnection(url, "sa", "")
    conn.setAutoCommit(false)
    try {
      val insertSub = conn.prepareStatement(
        """INSERT INTO pekko_capture_subscriptions
          |(capture_id, request_id, table_name, generation, status, schema_id, last_group_seq)
          |VALUES(?, ?, ?, 'gen-1', 'CAPTURE_READY', 'schema-1', ?)""".stripMargin)
      val insertConsumer = conn.prepareStatement(
        """INSERT INTO pekko_capture_consumers_v1
          |(capture_id, consumer_id, consumer_kind, subscription_id, source_node,
          | journal_floor, audit_floor, observed_floor, journal_revision, checkpoint_id)
          |VALUES(?, ?, 'BOOTSTRAP', ?, 'node-1', 10, 10, 10, 1, 'ckpt-1')""".stripMargin)
      try {
        (1 to TotalSubs).foreach { i =>
          val id        = subId(i)
          val latestSeq = if (pendingIndices.contains(i)) 50L else 10L
          insertSub.setString(1, CaptureId)
          insertSub.setString(2, id)
          insertSub.setString(3, f"tbl_$i%04d")
          insertSub.setLong(4, latestSeq)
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

  private def sweepAllPages(store: MySQLCaptureStore, limit: Int): Vector[(Set[String], Option[String])] = {
    val pages  = Vector.newBuilder[(Set[String], Option[String])]
    var cursor = Option("")
    while (cursor.isDefined) {
      val (pending, next) = store.pendingStreamPage(cursor.get, limit)
      pages += (pending -> next)
      cursor = next
    }
    pages.result()
  }

  "MySQLCaptureStore.pendingStreamPage (v1.1 C1.2)" should {

    "advance cleanly across the 200-row boundary to wake start (1), middle (220), and tail (449) subscriptions" in {
      val (store, statements, url) = newStore()
      seedCatalog(url, pendingIndices = Set(1, 220, 449))

      statements.set(0)
      val pages = sweepAllPages(store, PageSize)

      pages.size shouldBe 3
      pages(0) shouldBe (Set(subId(1)) -> Some(subId(200)))
      pages(1) shouldBe (Set(subId(220)) -> Some(subId(400)))
      pages(2) shouldBe (Set(subId(449)) -> None)

      // Each non-empty page issues exactly 2 SQL statements (subscription page + batched BOOTSTRAP consumer lookup)
      statements.get() shouldBe 6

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

    "preserve exact disjoint partition coverage across 4 partitions and expose R(4)=4.0x scan amplification" in {
      val (store, statements, url) = newStore()
      val pendingTargets           = Set(1, 220, 449)
      val allIds                   = seedCatalog(url, pendingIndices = pendingTargets)
      val totalPartitions          = 4

      def owns(id: String, pid: Int): Boolean =
        Math.floorMod(CdcTaskStore.activationBucketOf(id), totalPartitions) == pid

      // 1. Verify mathematical partition completeness across all 450 subscription IDs
      val bucketsByPartition = (0 until totalPartitions).map(pid => CdcTaskStore.bucketsForPartition(pid, totalPartitions).toSet)
      bucketsByPartition.map(_.size).sum shouldBe CdcTaskStore.ActivationBucketCount
      bucketsByPartition.reduce(_ ++ _).size shouldBe CdcTaskStore.ActivationBucketCount

      val ownershipCounts = allIds.map(id => (0 until totalPartitions).count(pid => owns(id, pid)))
      ownershipCounts.forall(_ == 1) shouldBe true

      // 2. Baseline 1-partition sweep statement count
      statements.set(0)
      val singlePartitionPages = sweepAllPages(store, PageSize)
      val singlePartitionStmts = statements.get()
      singlePartitionPages.size shouldBe 3
      singlePartitionStmts shouldBe 6

      // 3. Simulate 4 independent ShardedDaemonTaskActivator partitions (each keeping its own cursor
      //    and applying post-query `page.filter(owns)` exactly like ShardedCdcWorkerService.reconcileRunningTasks)
      statements.set(0)
      val wokenByPartition = (0 until totalPartitions).map { pid =>
        var cursor   = ""
        var finished = false
        val woken    = mutable.Set.empty[String]
        var pageNum  = 0
        while (!finished) {
          val (page, next) = store.pendingStreamPage(cursor, PageSize)
          woken ++= page.filter(id => owns(id, pid))
          pageNum += 1
          next match {
            case Some(c) => cursor = c
            case None    => finished = true
          }
        }
        (pid, pageNum, woken.toSet)
      }
      val fourPartitionStmts = statements.get()

      // Every partition traversed all 3 pages (450 rows each) -> zero starvation, exact 1x wake per target
      wokenByPartition.foreach { case (_, pagesVisited, _) => pagesVisited shouldBe 3 }
      val allWoken = wokenByPartition.flatMap(_._3)
      allWoken.size shouldBe pendingTargets.size
      allWoken.toSet shouldBe pendingTargets.map(subId)

      // Scan amplification R(P) = total rows/statements examined across P partitions / single partition baseline = 4.0
      val scanAmplification = fourPartitionStmts.toDouble / singlePartitionStmts.toDouble
      scanAmplification shouldBe 4.0
    }
  }
}
