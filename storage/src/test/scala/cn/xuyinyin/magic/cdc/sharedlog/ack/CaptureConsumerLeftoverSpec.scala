package cn.xuyinyin.magic.cdc.sharedlog.ack

import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, MySQLCaptureStore}
import cn.xuyinyin.magic.testkit.STSpec

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * A consumer row whose `journal_floor` frame has been reclaimed, left behind by a cancelled
 * subscription, used to block admission forever: `registerConsumer` compared the incoming `resume`
 * against a floor that no longer referred to anything in the log, so re-subscribing a previously used
 * table deferred silently until somebody ran a hand-written DELETE.
 *
 * The two cases must stay distinguishable: an orphaned leftover is released and re-admitted, whereas a
 * live subscription with a reclaimed floor is a real anomaly and must keep failing closed.
 */
class CaptureConsumerLeftoverSpec extends STSpec {

  private def newH2(): () => Connection = {
    val dbName = "cdc_consumer_leftover_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def store(open: () => Connection): MySQLCaptureStore = {
    val s = new MySQLCaptureStore(open, "cap-1", "uuid-1", maxBytes = 64L * 1024 * 1024, partitionStep = 32L)
    s.initialize()
    s
  }

  private val schemaJson =
    """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}"""

  private val consumer = "a" * 64

  private def persistOrphanedFloor(open: () => Connection): Unit = {
    val conn = open()
    try {
      val ps = conn.prepareStatement(
        "UPDATE pekko_capture_consumers_v1 SET journal_floor = ? WHERE capture_id = ? AND consumer_id = ?")
      try {
        ps.setLong(1, 999999L) // beyond the log head: no such frame survives
        ps.setString(2, "cap-1")
        ps.setString(3, consumer)
        ps.executeUpdate() shouldBe 1
      } finally ps.close()
    } finally conn.close()
  }

  private def floorOf(open: () => Connection): Long = {
    val conn = open()
    try {
      val rs = conn
        .createStatement()
        .executeQuery(
          s"SELECT journal_floor FROM pekko_capture_consumers_v1 WHERE capture_id = 'cap-1' AND consumer_id = '$consumer'")
      try {
        rs.next() shouldBe true
        rs.getLong(1)
      } finally rs.close()
    } finally conn.close()
  }

  "consumer admission over a reclaimed floor" should {

    "release an orphaned leftover row and re-admit instead of deferring forever" in {
      val open = newH2()
      val s    = store(open)
      val sch  = s.rememberSchema("orders", schemaJson)
      s.register("sub-orders", "orders", "gen-1", sch.id)
      s.registerConsumer(consumer, "WORKFLOW", "sub-orders", "worker-1", 0L)
      persistOrphanedFloor(open)

      // This is the re-subscription that used to stall: same consumer identity, same table, resume 0.
      noException should be thrownBy
        s.registerConsumer(consumer, "WORKFLOW", "sub-orders", "worker-1", 0L)

      floorOf(open) shouldBe 0L
    }

    "keep failing closed when the floor belongs to a live streaming subscription" in {
      val open = newH2()
      val s    = store(open)
      val sch  = s.rememberSchema("orders", schemaJson)
      s.register("sub-orders", "orders", "gen-1", sch.id)
      s.bind("sub-orders", CapturePoint("mysql-bin.000001", 100L, 0), "{}", stop = false)
      s.subscription("sub-orders").map(_.status) shouldBe Some("CAPTURE_READY")
      s.registerConsumer(consumer, "WORKFLOW", "sub-orders", "worker-1", 0L)
      persistOrphanedFloor(open)

      val error = intercept[IllegalArgumentException] {
        s.registerConsumer(consumer, "WORKFLOW", "sub-orders", "worker-1", 0L)
      }
      error.getMessage should include("consumer identity or persisted Journal cursor changed")
    }
  }
}
