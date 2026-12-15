package cn.xuyinyin.magic.cdc.control

import cn.xuyinyin.magic.cdc.config.{CdcPlatformLimits, CdcTaskRequest}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * Fault-regression tests for P1-1 DB-side `activation_bucket` pushdown and legacy row backfill.
 */
final class CdcTaskStoreBucketPushdownSpec extends AnyFunSuite with Matchers {

  test("listAwaitingWake pushes activation_bucket into SQL with 1x scan and backfills legacy rows") {
    val dbName = "cdc_bucket_pushdown_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val open: () => Connection = () => DriverManager.getConnection(url, "sa", "")

    val store = new CdcTaskStore(open = open, limits = CdcPlatformLimits())
    store.initialize()

    val submittedAt = 1000L
    val requests = (1 to 120).toVector.map { i =>
      CdcTaskRequest(
        requestId = f"req-$i%03d",
        captureId = "cap-1",
        table = f"t_$i%03d",
        generation = "g1",
        targetTable = f"t_$i%03d")
    }
    val allIds = requests.map(_.taskId).toSet
    requests.foreach(req => store.submit(req, submittedAt))

    // Mark all tasks CAPTURE_READY and reset activation_bucket = -1 to simulate pre-P1-1 legacy rows
    val conn = open()
    try {
      val st = conn.createStatement()
      try {
        st.executeUpdate("UPDATE pekko_cdc_tasks_v1 SET capture_readiness = 'CAPTURE_READY', activation_bucket = -1")
        st.executeUpdate("UPDATE pekko_cdc_capture_subscription_v1 SET capture_readiness = 'CAPTURE_READY'")
      } finally st.close()
    } finally conn.close()

    // Re-running initialize() MUST deterministically backfill activation_bucket for all 120 legacy rows
    store.initialize()

    // Sweep 4 independent partitions with small limit=7: verify 1.0x scan (120 rows total, 0 cross-partition duplicates)
    val totalPartitions = 4
    val seenByPartition = (0 until totalPartitions).map { pid =>
      val buckets = CdcTaskStore.bucketsForPartition(pid, totalPartitions)
      val bucketSet = buckets.toSet
      val buf     = scala.collection.mutable.ArrayBuffer.empty[String]
      var cursor  = Option.empty[String]
      var done    = false
      while (!done) {
        val page = store.listAwaitingWake(
          staleBefore = submittedAt + 120000L,
          limit = 7,
          after = cursor,
          buckets = Some(buckets))
        page.foreach { t =>
          bucketSet should contain(CdcTaskStore.activationBucketOf(t.taskId))
          buf += t.taskId
        }
        if (page.size < 7) done = true
        else cursor = page.lastOption.map(_.taskId)
      }
      buf.toVector
    }

    val totalScannedRows = seenByPartition.map(_.size).sum
    totalScannedRows shouldBe 120
    seenByPartition.flatten.toSet shouldBe allIds
  }
}
