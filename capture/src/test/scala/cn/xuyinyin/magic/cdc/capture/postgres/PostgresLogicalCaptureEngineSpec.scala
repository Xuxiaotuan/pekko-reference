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
      onGroupsAppended = groups => groups.foreach(pushedBatches.add)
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
    } finally {
      engine.close()
      engine.releaseEvidence.reusable shouldBe true
    }
  }
}
