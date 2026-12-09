package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.sharedlog.client.SharedLogCaptureClient
import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, MySQLCaptureStore}

import java.sql.{Connection, DriverManager}
import java.util.UUID
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

/**
 * Regression cover for a silent, permanent stall found by repeated-sampling runs on 2026-12-09.
 *
 * Symptom observed on the cluster: a table's snapshot finished — all 13 windows completed and the target
 * already held every row — yet the task sat in `Scanning` for 180 s with **zero log output**, and was only
 * stopped because the caller had a timeout.
 *
 * Cause: `BootstrapRunner.scheduledScan` moves `Scanning -> Replaying` once the `F` fence is *covered*.
 * The control frame that asks capture to cover it was written exactly once; if that write raced a capture
 * restart or the frame was collected, `scheduledScan` answered `false` forever. `false` means "no work",
 * so the kernel backed off quietly — forever.
 *
 * The fix re-sends the frame on a bounded cadence. That is only safe if re-requesting an uncovered fence
 * is idempotent, which is what these tests pin:
 *   1. re-requesting does not raise `fence request conflict` (the guard that would make a resend fatal),
 *   2. re-requesting actually re-delivers the control frame (proved by deleting it first),
 *   3. a duplicate frame is not created when the first one is still present,
 *   4. the resend cadence is bounded, so an un-coverable fence cannot become a hot loop.
 */
class FenceResendOnUncoveredSpec extends AnyWordSpec with Matchers {

  private val sourceTable = "orders"
  private val context     = """{"bootstrap":"task","schema":"schema","window":"F"}"""

  /** H2 schema standing in for the shared state store, plus the source-side control table. */
  private def fixture(body: (MySQLCaptureStore, SharedLogCaptureClient, Connection) => Unit): Unit = {
    val db  = "fence_resend_" + UUID.randomUUID().toString.replace("-", "")
    val url =
      s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    def open(): Connection = DriverManager.getConnection(url, "sa", "")

    val keepAlive = open()
    try {
      val stmt = keepAlive.createStatement()
      try {
        // The control table lives on the *source* database and is normally created by capture setup.
        stmt.execute(
          """CREATE TABLE IF NOT EXISTS pekko_capture_control(
            |  operation_id VARCHAR(128) PRIMARY KEY,
            |  action VARCHAR(32) NOT NULL,
            |  table_name VARCHAR(128) NOT NULL,
            |  generation VARCHAR(128) NOT NULL)""".stripMargin)
      } finally stmt.close()

      val store = new MySQLCaptureStore(() => open(), "capture", "lineage", 1048576L)
      store.initialize()
      val schemaJson = """{"primaryKeyColumnNames":["id"],"columns":[{"name":"id","jdbcType":-5}]}"""
      val schemaId   = store.rememberSchema(sourceTable, schemaJson).id
      store.register("task", sourceTable, "g1", schemaId)
      store.bind("task", CapturePoint("mysql-bin.000001", 100L, 0), """{"pos":100}""", stop = false)

      val client = new SharedLogCaptureClient(
        MySQLCdcSourceConfig("capture", "localhost", 1, "source", sourceTable, "user", "unused", 1, 128, 100),
        store,
        Some(() => open()))

      body(store, client, keepAlive)
    } finally keepAlive.close()
  }

  private def controlRows(conn: Connection): Long = {
    val q = conn.createStatement()
    try {
      val rs = q.executeQuery("SELECT COUNT(*) FROM pekko_capture_control")
      rs.next()
      rs.getLong(1)
    } finally q.close()
  }

  "an uncovered F fence" should {

    "accept a repeated request instead of failing on the idempotency guard" in fixture { (_, client, _) =>
      val first = client.requestFence("task_F", "task", "F", context)
      first.covered shouldBe false
      // A resend must not throw `fence request conflict`; capture would otherwise treat it as fatal.
      val second = client.requestFence("task_F", "task", "F", context)
      second.covered shouldBe false
      second.id shouldBe first.id
    }

    "re-deliver the control frame when the previous one is gone" in fixture { (_, client, conn) =>
      client.requestFence("task_F", "task", "F", context)
      controlRows(conn) shouldBe 1L

      // Simulate the frame being lost: collected by GC, or consumed by a capture that then restarted.
      val del = conn.createStatement()
      try del.execute("DELETE FROM pekko_capture_control")
      finally del.close()
      controlRows(conn) shouldBe 0L

      // This is the call `scheduledScan` used to never make. Without it the table waits forever.
      client.requestFence("task_F", "task", "F", context)
      withClue("a resend must rebuild the control frame, otherwise the fix cannot recover a lost one: ") {
        controlRows(conn) shouldBe 1L
      }
    }

    "not duplicate the control frame while the first one is still pending" in fixture { (_, client, conn) =>
      client.requestFence("task_F", "task", "F", context)
      client.requestFence("task_F", "task", "F", context)
      client.requestFence("task_F", "task", "F", context)
      withClue("capture must not see three requests for one fence: ") {
        controlRows(conn) shouldBe 1L
      }
    }

    "keep the canonical context so a resend cannot silently change the fence" in fixture { (_, client, _) =>
      val canonical = MySQLCdcGroup.canonical(context.parseJson)
      val fence     = client.requestFence("task_F", "task", "F", context)
      fence.context shouldBe canonical
      // Reordering the JSON must be recognised as the same request, not a conflict.
      noException should be thrownBy client.requestFence(
        "task_F",
        "task",
        "F",
        """{"window":"F","schema":"schema","bootstrap":"task"}""")
    }
  }

  "the fence resend cadence" should {

    "be bounded below and above" in {
      // Too small a value turns an un-coverable fence into a hot loop of writes; too large a value is
      // indistinguishable from the stall this fix exists to remove.
      BootstrapRunner.FenceResendIntervalMillis should be >= 500L
      BootstrapRunner.FenceResendIntervalMillis should be <= 10000L
    }

    "be due after the interval and not before" in {
      val interval = BootstrapRunner.FenceResendIntervalNanos
      BootstrapRunner.fenceResendDue(0L, 0L) shouldBe false
      BootstrapRunner.fenceResendDue(0L, interval - 1L) shouldBe false
      BootstrapRunner.fenceResendDue(0L, interval) shouldBe true
      BootstrapRunner.fenceResendDue(0L, interval * 4L) shouldBe true
    }
  }
}
