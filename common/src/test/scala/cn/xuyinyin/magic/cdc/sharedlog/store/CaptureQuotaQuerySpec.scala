package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.testkit.STSpec

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The quota sweep used to run one backlog sum per subscription, so a capture with 10k tables issued
 * 10k round trips and timed out every minute. These tests pin the two properties that make the
 * replacement safe:
 *
 *   - the single statement is *equivalent*: same rows, same `MIN(observed_floor)` semantics, same
 *     strict `>` boundary, inactive and empty subscriptions still handled;
 *   - the statement is actually one round trip and is backed by the indexes it relies on.
 */
class CaptureQuotaQuerySpec extends STSpec {

  private val CaptureId = "cap-1"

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
    val db  = "cdc_quota_" + UUID.randomUUID().toString.replace("-", "")
    val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val statements = new AtomicInteger
    val store = new MySQLCaptureStore(
      countingOpen(url, statements),
      CaptureId,
      "uuid-1",
      maxBytes = 64L * 1024 * 1024,
      partitionStep = 32L)
    store.initialize()
    (store, statements, url)
  }

  private def update(url: String)(sql: String, args: Any*): Unit = {
    val conn = DriverManager.getConnection(url, "sa", "")
    try {
      val ps = conn.prepareStatement(sql)
      try {
        args.zipWithIndex.foreach { case (arg, i) => ps.setObject(i + 1, arg) }
        ps.executeUpdate()
      } finally ps.close()
    } finally conn.close()
  }

  private def subscription(url: String, id: String, table: String, status: String = "CAPTURE_READY"): Unit =
    update(url)(
      """INSERT INTO pekko_capture_subscriptions
        |(capture_id, request_id, table_name, generation, status, schema_id)
        |VALUES('cap-1', ?, ?, 'gen-1', ?, 'schema-1')""".stripMargin,
      id,
      table,
      status)

  private def consumer(url: String, id: String, subscription: String, floor: Long): Unit =
    update(url)(
      """INSERT INTO pekko_capture_consumers_v1
        |(capture_id, consumer_id, consumer_kind, subscription_id, source_node,
        | journal_floor, audit_floor, observed_floor, journal_revision, checkpoint_id)
        |VALUES('cap-1', ?, 'WORKFLOW', ?, 'node-1', 0, 0, ?, 0, '')""".stripMargin,
      id,
      subscription,
      floor)

  /** Appends a live `GROUP` frame whose quota size is exactly `payloadBytes + 256`. */
  private def group(url: String, seq: Long, subscription: String, table: String, payloadBytes: Int): Unit =
    update(url)(
      """INSERT INTO pekko_capture_log
        |(capture_id, seq, source_key, kind, table_name, subscription_id, schema_id, payload, digest,
        | point_json, resume_json)
        |VALUES('cap-1', ?, ?, 'GROUP', ?, ?, 'schema-1', ?, 'digest', NULL, '')""".stripMargin,
      seq,
      f"$seq%064d",
      table,
      subscription,
      "x" * payloadBytes)

  private def indexColumns(conn: Connection, table: String, index: String): Vector[String] = {
    val rs = conn.getMetaData.getIndexInfo(conn.getCatalog, null, table, false, false)
    val columns = Vector.newBuilder[(Int, String)]
    try
      while (rs.next())
        if (Option(rs.getString("INDEX_NAME")).exists(_.equalsIgnoreCase(index)))
          columns += ((rs.getInt("ORDINAL_POSITION"), rs.getString("COLUMN_NAME")))
    finally rs.close()
    columns.result().sortBy(_._1).map(_._2)
  }

  "pending stream pages" should {
    "advance across empty matches without hiding a slower workflow" in {
      val (store, statements, url) = newStore()
      subscription(url, "a", "one")
      subscription(url, "b", "two")
      subscription(url, "c", "three")
      consumer(url, "1" * 64, "a", 100L)
      consumer(url, "2" * 64, "b", 100L)
      consumer(url, "3" * 64, "b", 40L)
      group(url, 80L, "b", "two", 10)
      statements.set(0)
      store.pendingStreamPage("", 1) shouldBe (Set.empty[String] -> Some("a"))
      store.pendingStreamPage("a", 2) shouldBe (Set("b", "c") -> Some("c"))
      store.pendingStreamPage("c", 2) shouldBe (Set.empty[String] -> None)
      statements.get() shouldBe 5 // one directory query per page, plus one batched lookup per nonempty page
      val active = cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity.bootstrap(CaptureId, "c", "gen-1")
      consumer(url, active, "c", 100L)
      update(url)("UPDATE pekko_capture_consumers_v1 SET consumer_kind='BOOTSTRAP' WHERE consumer_id=?", active)
      store.pendingStreamPage("b", 2)._1 shouldBe empty
      update(url)("UPDATE pekko_capture_subscriptions SET generation='gen-2' WHERE request_id='c'")
      store.pendingStreamPage("b", 2)._1 shouldBe Set("c")
    }

    "maintain last_group_seq on appendBatchWithMeta and backfill pre-existing deployments without scanning capture_log on sweep" in {
      import cn.xuyinyin.magic.cdc.model.{CdcOperation, MySQLCdcEnvelope, MySQLCdcGroup, MySQLCdcSourcePosition}
      import spray.json._

      val (store, statements, url) = newStore()
      val schema = store.rememberSchema(
        "orders",
        """{"primaryKeyColumnNames":["id"],"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}]}""")
      store.register("sub-live", "orders", "gen-live", schema.id)
      store.bind("sub-live", CapturePoint("binlog.000001", 10L, 0), """{"pos":10}""", stop = false)

      def mkGroup(pos: Long, id: Long): MySQLCdcGroup = {
        val env = MySQLCdcEnvelope(
          1,
          CdcOperation.Create,
          JsObject("id" -> JsNumber(id)),
          None,
          Some(JsObject("id" -> JsNumber(id))),
          MySQLCdcSourcePosition(CaptureId, "shop", "orders", snapshot = false, Some("binlog.000001"), Some(pos), Some(0), None)
        )
        MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, env), Vector("single.c" -> env))
      }

      val appended = store.appendBatchWithMeta(Vector(mkGroup(20L, 1L), mkGroup(21L, 2L), mkGroup(22L, 3L)))
      val maxSeq   = appended.flatMap(_._2.map(_.sequence)).max

      val conn = DriverManager.getConnection(url, "sa", "")
      try {
        val rs = conn
          .createStatement()
          .executeQuery("SELECT last_group_seq FROM pekko_capture_subscriptions WHERE request_id='sub-live'")
        rs.next() shouldBe true
        rs.getLong(1) shouldBe maxSeq

        // Simulate a pre-upgrade schema lacking `last_group_seq`: initialize() must re-add and backfill it!
        conn.createStatement().execute("ALTER TABLE pekko_capture_subscriptions DROP COLUMN last_group_seq")
      } finally conn.close()

      store.initialize()

      val verifyConn = DriverManager.getConnection(url, "sa", "")
      try {
        val rs = verifyConn
          .createStatement()
          .executeQuery("SELECT last_group_seq FROM pekko_capture_subscriptions WHERE request_id='sub-live'")
        rs.next() shouldBe true
        rs.getLong(1) shouldBe maxSeq

        // Even if GROUP rows in pekko_capture_log are purged, pendingStreamPage reads `s.last_group_seq` directly!
        verifyConn.createStatement().execute("DELETE FROM pekko_capture_log WHERE kind='GROUP'")
      } finally verifyConn.close()

      consumer(url, "f" * 64, "sub-live", maxSeq - 1L)
      statements.set(0)
      store.pendingStreamPage("", 10)._1 shouldBe Set("sub-live")
      statements.get() shouldBe 2

      update(url)("UPDATE pekko_capture_consumers_v1 SET observed_floor=? WHERE subscription_id='sub-live'", maxSeq)
      store.pendingStreamPage("", 10)._1 shouldBe empty
    }
  }

  "overQuotaSubscriptions" should {

    "return the same rows as the per-subscription sweep in a single statement" in {
      val (store, statements, url) = newStore()

      // Two consumers: MIN(floor) = 1, so seq 1..4 count (4 * 356 = 1424), not just seq 3..4.
      subscription(url, "sub-a", "orders")
      consumer(url, "a" * 64, "sub-a", 3L)
      consumer(url, "b" * 64, "sub-a", 1L)
      (1L to 4L).foreach(seq => group(url, seq, "sub-a", "orders", 100))

      // No consumer row means floor 0: every GROUP frame is backlog (2 * 356 = 712).
      subscription(url, "sub-b", "users")
      (5L to 6L).foreach(seq => group(url, seq, "sub-b", "users", 100))

      // Below quota: 356 bytes.
      subscription(url, "sub-c", "items")
      consumer(url, "c" * 64, "sub-c", 0L)
      group(url, 7L, "sub-c", "items", 100)

      // Not CAPTURE_READY: must never be swept, however large its backlog.
      subscription(url, "sub-d", "legacy", status = "CANCELED")
      (8L to 12L).foreach(seq => group(url, seq, "sub-d", "legacy", 10000))

      // No frames at all: LEFT JOIN must yield 0, not NULL and not an error.
      subscription(url, "sub-e", "empty")

      statements.set(0)
      val over = store.overQuotaSubscriptions(perTableMaxBytes = 700L)

      over shouldBe Vector(
        ("sub-a", "orders", 1424L),
        ("sub-b", "users", 712L))
      // Regression: the old shape issued 1 + N statements (N = active subscriptions).
      statements.get() shouldBe 1
    }

    "keep the strict greater-than boundary" in {
      val (store, _, url) = newStore()
      subscription(url, "sub-a", "orders")
      consumer(url, "a" * 64, "sub-a", 0L)
      group(url, 1L, "sub-a", "orders", 100)

      store.overQuotaSubscriptions(perTableMaxBytes = 355L) shouldBe Vector(("sub-a", "orders", 356L))
      store.overQuotaSubscriptions(perTableMaxBytes = 356L) shouldBe Vector.empty
    }

    "be backed by the floor and delivery range indexes, including pre-existing tables" in {
      val (store, _, url) = newStore()
      val conn = DriverManager.getConnection(url, "sa", "")
      try {
        indexColumns(conn, "pekko_capture_consumers_v1", "consumer_route") shouldBe
          Vector("capture_id", "subscription_id", "observed_floor")
        indexColumns(conn, "pekko_capture_log", "deliveries") shouldBe
          Vector("capture_id", "subscription_id", "seq")

        // An existing deployment only has the table, not the new index: initialize must add it.
        val drop = conn.createStatement()
        try drop.execute("DROP INDEX consumer_route")
        finally drop.close()
        indexColumns(conn, "pekko_capture_consumers_v1", "consumer_route") shouldBe Vector.empty
      } finally conn.close()

      store.initialize()
      val check = DriverManager.getConnection(url, "sa", "")
      try
        indexColumns(check, "pekko_capture_consumers_v1", "consumer_route") shouldBe
          Vector("capture_id", "subscription_id", "observed_floor")
      finally check.close()
    }
  }
}
