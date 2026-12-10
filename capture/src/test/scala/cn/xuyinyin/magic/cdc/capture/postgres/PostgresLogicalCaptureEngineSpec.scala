package cn.xuyinyin.magic.cdc.capture.postgres

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.{CdcOperation, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore

import org.apache.pekko.Done
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Future, Promise}
import scala.jdk.CollectionConverters._

class PostgresLogicalCaptureEngineSpec extends AnyFlatSpec with Matchers {
  Class.forName("org.h2.Driver")

  private def openH2MySql(prefix: String): () => Connection = {
    val db  = s"${prefix}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def openH2Postgres(prefix: String): () => Connection = {
    val db  = s"${prefix}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  "PostgresLogicalCaptureEngine" should "bind B/F control markers, encode single & PK-change WAL groups into L, push over Artery, and advance slot LSN after ACK" in {
    val openL = openH2MySql("pg_cap_l")
    val openS = openH2Postgres("pg_cap_src")
    val store = new MySQLCaptureStore(openL, "pg-cap-1", "pg-sys-id-001", maxBytes = 32L * 1024 * 1024)
    store.initialize()

    val pushedBatches = new ConcurrentLinkedQueue[PushedCaptureGroup]()
    val slotCommits   = new AtomicInteger(0)

    @volatile var feedHandler: (Vector[PostgresWalEvent], () => Unit) => Unit = null
    val walDone                                                               = Promise[Done]()
    val walSource = new PostgresWalStreamSource {
      override def start(onBatch: (Vector[PostgresWalEvent], () => Unit) => Unit): Future[Done] = {
        feedHandler = onBatch
        walDone.future
      }
      override def close(): Unit = { walDone.trySuccess(Done); () }
    }

    val srcCfg = MySQLCdcSourceConfig(
      connectorId = "pg-cap-1",
      host = "127.0.0.1",
      port = 5432,
      database = "shop",
      table = "pekko_capture_control",
      username = "sa",
      password = "",
      serverId = 1L,
      maxBatchSize = 128,
      pollIntervalMillis = 50
    )

    val engine = new PostgresLogicalCaptureEngine(
      source = srcCfg,
      store = store,
      walSource = walSource,
      openSourceOverride = Some(openS),
      onGroupsAppended = groups => groups.foreach(pushedBatches.add),
      strictFullImages = true
    )

    try {
      engine.start()
      engine.bootstrapReady shouldBe true

      engine.rememberTableSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"},{"name":"v","jdbcType":12,"typeName":"VARCHAR"}],"primaryKeyColumnNames":["id"]}"""
      )

      val pendingSub = engine.subscribe("sub-pg-1", "orders", "gen-1")
      pendingSub.status shouldBe "B_PENDING"

      // 1. Deliver SUBSCRIBE control transaction in WAL -> seals lower boundary B
      val subMarkerOp = store.markerId("sub-pg-1", stop = false)
      feedHandler(
        Vector(
          PostgresWalEvent.ControlInsert(100L, 10L, 0, subMarkerOp, "SUBSCRIBE", "orders", "gen-1"),
          PostgresWalEvent.TransactionCommit(110L, 10L, 1L)
        ),
        () => slotCommits.incrementAndGet()
      )
      store.subscription("sub-pg-1").get.status shouldBe "CAPTURE_READY"
      slotCommits.get() shouldBe 1

      // 2. Deliver an INSERT + a Primary-Key UPDATE (`id: 1 -> 2`) -> produces `single.c` and `pk.d + pk.c`
      feedHandler(
        Vector(
          PostgresWalEvent.RowChange(
            lsn = 200L,
            xid = 11L,
            rowOrdinal = 0,
            table = "orders",
            op = CdcOperation.Create,
            key = JsObject("id" -> JsNumber(1)),
            before = None,
            after = Some(JsObject("id" -> JsNumber(1), "v" -> JsString("created")))
          ),
          PostgresWalEvent.RowChange(
            lsn = 210L,
            xid = 12L,
            rowOrdinal = 0,
            table = "orders",
            op = CdcOperation.Update,
            key = JsObject("id" -> JsNumber(2)),
            before = Some(JsObject("id" -> JsNumber(1), "v" -> JsString("created"))),
            after = Some(JsObject("id" -> JsNumber(2), "v" -> JsString("pk-migrated")))
          )
        ),
        () => slotCommits.incrementAndGet()
      )
      slotCommits.get() shouldBe 2

      val pushed = pushedBatches.asScala.toVector
      pushed.size shouldBe 2
      pushed(0).prevSubscriptionSeq shouldBe 0L
      pushed(1).prevSubscriptionSeq shouldBe pushed(0).sequence

      val entries = store.read("sub-pg-1", after = 0L, limit = 10)
      entries.size shouldBe 2
      entries(0).group.members.map(_._1) shouldBe Vector("single.c")
      entries(1).group.members.map(_._1) shouldBe Vector("pk.d", "pk.c")

      // 3. Request and bind cutover fence `F`
      val regFence = engine.requestFence("sub-pg-1_F", "sub-pg-1", "F", """{"window":"F"}""")
      regFence.covered shouldBe false
      feedHandler(
        Vector(
          PostgresWalEvent.ControlInsert(300L, 13L, 0, store.fenceOperation("sub-pg-1_F"), "F", "orders", "gen-1"),
          PostgresWalEvent.TransactionCommit(310L, 13L, 1L)
        ),
        () => slotCommits.incrementAndGet()
      )
      store.fence("sub-pg-1_F").get.covered shouldBe true
      slotCommits.get() shouldBe 3

      val incomplete = PostgresWalEvent.RowChange(
        320L, 14L, 0, "orders", CdcOperation.Update, JsObject("id" -> JsNumber(2)),
        Some(JsObject("id" -> JsNumber(2), "v" -> JsString("pk-migrated"))),
        Some(JsObject("id" -> JsNumber(2))))
      intercept[IllegalArgumentException] {
        feedHandler(Vector(incomplete), () => slotCommits.incrementAndGet())
      }.getMessage should include("complete WAL after image")
      intercept[IllegalArgumentException] {
        feedHandler(Vector(PostgresWalEvent.Truncate(330L, 15L, 0, Vector("unused", "orders"))),
          () => slotCommits.incrementAndGet())
      }.getMessage should include("cannot replay TRUNCATE for orders")
      slotCommits.get() shouldBe 3
      store.read("sub-pg-1", after = 0L, limit = 10).size shouldBe 2
    } finally {
      engine.close()
      engine.releaseEvidence.reusable shouldBe true
    }
  }

  "strict PostgreSQL CTID decoding" should "restore unchanged TOAST values from the old tuple and decode all TRUNCATE tables" in {
    val events = PostgresSlotWalStreamSource.decodeSlotChanges(
      Vector(
        ("0/100", 1L, "BEGIN 1"),
        ("0/110", 1L,
          """table public.orders: UPDATE: old-key: id[bigint]:4 note[text]:'new-tuple: it''s \\ kept' new-tuple: id[bigint]:5 note[text]:unchanged-toast-datum"""),
        ("0/120", 1L, "COMMIT 1"),
        ("0/130", 2L, "BEGIN 2"),
        ("0/140", 2L, """table private.unrelated, public."Orders", public.items: TRUNCATE: (no-flags)"""),
        ("0/150", 2L, "COMMIT 2")),
      _ => Vector("id"),
      strictFullImages = true)
    val update = events.head.asInstanceOf[PostgresWalEvent.RowChange]
    val note = JsString("""new-tuple: it's \ kept""")
    update.before.get.fields shouldBe Map("id" -> JsNumber(4), "note" -> note)
    update.after.get.fields shouldBe Map("id" -> JsNumber(5), "note" -> note)
    events(2).asInstanceOf[PostgresWalEvent.Truncate].tables shouldBe Vector("Orders", "items")
  }

  "PostgresSlotWalStreamSource" should "parse/format LSNs, decode wal2json v1/v2 & control markers, and auto-discover catalog schemas" in {
    val lsn = PostgresSlotWalStreamSource.parseLsn("16/B374D848")
    PostgresSlotWalStreamSource.formatLsn(lsn) shouldBe "16/B374D848"

    val v2Rows = Vector(
      ("0/1000010", 42L, """{"action":"B"}"""),
      (
        "0/1000020",
        42L,
        """{"action":"I","schema":"public","table":"pekko_capture_control","columns":[{"name":"operation_id","value":"op-1"},{"name":"action","value":"SUBSCRIBE"},{"name":"table_name","value":"orders"},{"name":"generation","value":"g1"}]}"""
      ),
      (
        "0/1000030",
        42L,
        """{"action":"I","schema":"public","table":"orders","columns":[{"name":"id","value":101},{"name":"amount","value":500}],"pk":[{"name":"id"}]}"""
      ),
      ("0/1000040", 42L, """{"action":"C"}""")
    )
    val decodedV2 = PostgresSlotWalStreamSource.decodeSlotChanges(v2Rows)
    decodedV2.size shouldBe 3
    decodedV2(0) shouldBe a[PostgresWalEvent.ControlInsert]
    decodedV2(1) shouldBe PostgresWalEvent.RowChange(
      PostgresSlotWalStreamSource.parseLsn("0/1000030"),
      42L,
      1,
      "orders",
      CdcOperation.Create,
      JsObject("id" -> JsNumber(101)),
      None,
      Some(JsObject("id" -> JsNumber(101), "amount" -> JsNumber(500)))
    )
    decodedV2(2) shouldBe PostgresWalEvent.TransactionCommit(
      PostgresSlotWalStreamSource.parseLsn("0/1000040"),
      42L,
      2L
    )

    val v1Rows = Vector(
      (
        "0/2000010",
        77L,
        """{"change":[{"kind":"update","schema":"public","table":"orders","columnnames":["id","amount"],"columnvalues":[101,900],"oldkeys":{"keynames":["id"],"keyvalues":[101]}}]}"""
      )
    )
    val decodedV1 = PostgresSlotWalStreamSource.decodeSlotChanges(v1Rows)
    decodedV1.size shouldBe 2
    decodedV1(0) shouldBe a[PostgresWalEvent.RowChange]
    decodedV1(1) shouldBe PostgresWalEvent.TransactionCommit(
      PostgresSlotWalStreamSource.parseLsn("0/2000010"),
      77L,
      1L
    )

    val tdRows = Vector(
      ("0/3000010", 88L, "BEGIN 88"),
      (
        "0/3000020",
        88L,
        "table public.pekko_capture_control: INSERT: operation_id[character varying]:'op-td-1' action[character varying]:'SUBSCRIBE' table_name[character varying]:'orders' generation[character varying]:'g1'"
      ),
      (
        "0/3000030",
        88L,
        "table public.orders: UPDATE: old-key: id[bigint]:101 new-tuple: id[bigint]:102 note[character varying]:'it''s ok'"
      ),
      ("0/3000040", 88L, "COMMIT 88")
    )
    val decodedTd = PostgresSlotWalStreamSource.decodeSlotChanges(tdRows)
    decodedTd.size shouldBe 3
    decodedTd(0) shouldBe a[PostgresWalEvent.ControlInsert]
    decodedTd(1) shouldBe PostgresWalEvent.RowChange(
      PostgresSlotWalStreamSource.parseLsn("0/3000030"),
      88L,
      1,
      "orders",
      CdcOperation.Update,
      JsObject("id" -> JsNumber(102)),
      Some(JsObject("id" -> JsNumber(101), "note" -> JsString("it's ok"))),
      Some(JsObject("id" -> JsNumber(102), "note" -> JsString("it's ok")))
    )
    decodedTd(2) shouldBe PostgresWalEvent.TransactionCommit(
      PostgresSlotWalStreamSource.parseLsn("0/3000040"),
      88L,
      2L
    )

    val openL = openH2MySql("pg_disc_l")
    val openS = openH2Postgres("pg_disc_src")
    val store = new MySQLCaptureStore(openL, "pg-disc-1", "pg-sys-disc", maxBytes = 16L * 1024 * 1024)
    store.initialize()
    val conn = openS()
    try {
      val stmt = conn.createStatement()
      try {
        stmt.execute("CREATE SCHEMA IF NOT EXISTS public")
        stmt.execute("CREATE TABLE public.customers (id BIGINT PRIMARY KEY, email VARCHAR(128) NOT NULL)")
      } finally stmt.close()
      val count = PostgresSlotWalStreamSource.discoverCatalogSchemas(conn, store)
      count shouldBe 1
      store.schema("customers").isDefined shouldBe true
    } finally conn.close()
  }
}
