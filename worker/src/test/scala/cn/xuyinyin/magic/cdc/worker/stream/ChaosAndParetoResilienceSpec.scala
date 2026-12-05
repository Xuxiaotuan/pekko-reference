package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  CdcOperation,
  Committed,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureTableGraphAccess
import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.worker.sink.postgres.{PostgresSinkApplyEngine, PostgresSinkConfig}
import cn.xuyinyin.magic.testkit.STSpec
import com.typesafe.config.ConfigFactory
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

class ChaosAndParetoResilienceSpec extends STSpec {

  private val testKit = ActorTestKit("chaos-resilience-spec", ConfigFactory.parseString("pekko.actor.provider = local"))

  override protected def afterAll(): Unit = {
    testKit.shutdownTestKit()
    super.afterAll()
  }

  private def newMySqlModeH2(): () => Connection = {
    val dbName = "chaos_l_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def newPgModeH2(): () => Connection = {
    val dbName = "chaos_t_" + UUID.randomUUID().toString.replace("-", "")
    val url =
      s"jdbc:h2:mem:$dbName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  "Chaos & Pareto multi-table resilience guarantees" should {

    "heal dropped Artery push packets via durable pekko_capture_log without losing or duplicating rows" in {
      implicit val ec  = testKit.system.executionContext
      implicit val mat = SystemMaterializer(testKit.system).materializer

      val openL = newMySqlModeH2()
      val store = new MySQLCaptureStore(openL, "cap-chaos", "uuid-chaos", maxBytes = 32L * 1024 * 1024)
      store.initialize()
      val schema = store.rememberSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"},{"name":"v","jdbcType":12,"typeName":"VARCHAR"}],"primaryKeyColumnNames":["id"]}"""
      )
      store.register("sub-chaos", "orders", "gen-1", schema.id)
      store.bind("sub-chaos", CapturePoint("mysql-bin.000001", 100L, 0), "{}", stop = false)

      val openT = newPgModeH2()
      val initT = openT()
      try {
        PostgresSinkApplyEngine.ensureLedgerSchema(initT)
        initT
          .createStatement()
          .execute("""CREATE TABLE "orders_tgt" ("id" BIGINT PRIMARY KEY, "v" VARCHAR(64) NOT NULL)""")
      } finally initT.close()

      val subProtocol = CdcGroupProtocol("sub-chaos", "gen-1", "uuid-chaos")
      val pgSink = new PostgresSinkApplyEngine(openT, PostgresSinkConfig("orders_tgt", Vector("id")), Some(subProtocol))

      def makeStoreGroup(id: Long, value: String, pos: Long): CdcGroup = {
        val env = CdcEnvelope(
          1,
          CdcOperation.Create,
          JsObject("id" -> JsNumber(id)),
          None,
          Some(JsObject("id" -> JsNumber(id), "v" -> JsString(value))),
          CdcSourcePosition(
            "cap-chaos",
            "shop",
            "orders",
            snapshot = false,
            Some("mysql-bin.000001"),
            Some(pos),
            Some(0),
            Some(1700000000000L))
        )
        CdcGroup(CdcGroup.id(store.protocol, env), Vector("single.c" -> env))
      }

      val access    = new CaptureTableGraphAccess(store, "shop")
      val latestRef = new AtomicReference[Option[BatchCheckpoint]](None)
      val journal = new TableGraphJournal {
        override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
          latestRef.set(Some(checkpoint))
          Future.successful(checkpoint.batchSequence + 1L)
        }
        override def latest: Option[BatchCheckpoint] = latestRef.get()
      }
      val settings = TableGraphSettings("sub-chaos", "worker-1", "exec-1", "a" * 64, batchSize = 8)
      val graph    = new TableCdcGraph(access, settings, pgSink, journal)
      val matGraph = graph.materialize()

      try {
        val appended = store.appendBatchWithMeta(
          Vector(
            makeStoreGroup(1L, "fast-1", 110L),
            makeStoreGroup(2L, "dropped-push-2", 120L),
            makeStoreGroup(3L, "out-of-order-push-3", 130L)
          )
        )
        val p1 = appended(0)._2.get.copy(prevSubscriptionSeq = 0L)
        val p2 = appended(1)._2.get.copy(prevSubscriptionSeq = p1.sequence)
        val p3 = appended(2)._2.get.copy(prevSubscriptionSeq = p2.sequence)

        // Deliver p1 via fast push, DROP p2 (network glitch), and push p3 directly (causal gap -> L fallback!)
        matGraph.offerPushed(Vector(p1))
        matGraph.offerPushed(Vector(p3))

        val deadline = System.nanoTime() + 5000000000L
        var rowCount = 0
        while (rowCount < 3 && System.nanoTime() < deadline) {
          val c = openT()
          try {
            val rs = c.createStatement().executeQuery("""SELECT COUNT(*) FROM "orders_tgt"""")
            rs.next()
            rowCount = rs.getInt(1)
            rs.close()
          } finally c.close()
          if (rowCount < 3) Thread.sleep(40L)
        }
        rowCount shouldBe 3

        // Subsequent contiguous push p4 resumes fast-path cleanly
        val p4 = store
          .appendBatchWithMeta(Vector(makeStoreGroup(4L, "resumed-push-4", 140L)))
          .head
          ._2
          .get
          .copy(prevSubscriptionSeq = p3.sequence)
        matGraph.offerPushed(Vector(p4))

        val deadline2 = System.nanoTime() + 5000000000L
        while (rowCount < 4 && System.nanoTime() < deadline2) {
          val c = openT()
          try {
            val rs = c.createStatement().executeQuery("""SELECT COUNT(*) FROM "orders_tgt"""")
            rs.next()
            rowCount = rs.getInt(1)
            rs.close()
          } finally c.close()
          if (rowCount < 4) Thread.sleep(40L)
        }
        rowCount shouldBe 4
      } finally {
        Await.result(matGraph.stop(), 5.seconds)
      }
    }

    "deduplicate pre-crash committed T batches during shard failover and passivate idle cold TableActors" in {
      implicit val ec  = testKit.system.executionContext
      implicit val mat = SystemMaterializer(testKit.system).materializer

      val openT = newPgModeH2()
      val initT = openT()
      try {
        PostgresSinkApplyEngine.ensureLedgerSchema(initT)
        initT
          .createStatement()
          .execute("""CREATE TABLE "accounts_tgt" ("id" BIGINT PRIMARY KEY, "bal" BIGINT NOT NULL)""")
      } finally initT.close()

      val proto  = CdcGroupProtocol("sub-failover", "gen-1", "uuid-1")
      val pgSink = new PostgresSinkApplyEngine(openT, PostgresSinkConfig("accounts_tgt", Vector("id")), Some(proto))

      def batchFor(seq: Long, id: Long, bal: Long): CdcCapturedBatch = {
        val env = CdcEnvelope(
          1,
          CdcOperation.Create,
          JsObject("id" -> JsNumber(id)),
          None,
          Some(JsObject("id" -> JsNumber(id), "bal" -> JsNumber(bal))),
          CdcSourcePosition(
            "n1",
            "shop",
            "accounts",
            snapshot = false,
            Some("bin.1"),
            Some(seq * 100L),
            Some(0),
            Some(1L))
        )
        val grp = CdcGroup(CdcGroup.id(proto, env), Vector("single.c" -> env))
        val cur = s"""{"sequence":$seq}"""
        CdcCapturedBatch(
          "n1",
          "sub-failover",
          seq - 1L,
          s"b-$seq",
          CdcCaptureCursor("mysql.binlog.groups.v1", cur, cur),
          Vector(grp.canonicalJson))
      }

      val b1 = batchFor(1L, 100L, 500L)
      val b2 = batchFor(2L, 200L, 900L)

      // Simulate crash AFTER T committed b1, BEFORE J persisted b1's checkpoint!
      Await.result(pgSink.commit("sub-failover", "exec-old", b1), 5.seconds) shouldBe a[Committed]

      val resultsObserved = new ConcurrentLinkedQueue[BatchCommitResult]()
      val observingSink = new cn.xuyinyin.magic.cdc.spi.SinkApplyEngine {
        override def commit(
            sub: String,
            exec: String,
            b: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
          pgSink.commit(sub, exec, b).map { r => resultsObserved.add(r); r }
      }

      val capture = new TableGraphCapture {
        override def tableSource(
            sub: String,
            node: String,
            exec: String,
            after: Long,
            seq: Long,
            size: Int,
            consumer: String
          )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] =
          Source(Vector(b1, b2)).concat(Source.maybe[CdcCapturedBatch])

        override def acknowledgeTableBatch(
            sub: String,
            node: String,
            consumer: String,
            b: CdcCapturedBatch,
            rev: Long
          )(implicit ec: ExecutionContext): Future[Done] = Future.successful(Done)
      }

      val latestRef = new AtomicReference[Option[BatchCheckpoint]](None)
      val journal = new TableGraphJournal {
        override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
          latestRef.set(Some(checkpoint))
          Future.successful(checkpoint.batchSequence + 1L)
        }
        override def latest: Option[BatchCheckpoint] = latestRef.get()
      }

      val shardProbe = testKit.createTestProbe[ClusterSharding.ShardCommand]()
      val actor = testKit.spawn(
        TableActor.sharded(
          tableId = "cold-capable-table",
          shard = shardProbe.ref,
          graph = () =>
            new TableCdcGraph(
              capture,
              TableGraphSettings("sub-failover", "n1", "exec-new", "f" * 64),
              observingSink,
              journal),
          idlePassivateAfter = Some(150.millis)
        ))

      val replyProbe = testKit.createTestProbe[TableActor.Reply]()
      actor ! TableActor.StartRecovered(replyProbe.ref)
      replyProbe.expectMessage(TableActor.Started)

      // Wait for b1 (AlreadyCommitted) and b2 (Committed) to finish, then observe automatic idle Passivate!
      val passivateMsg = shardProbe.expectMessageType[ClusterSharding.Passivate[TableActor.Command]](3.seconds)
      passivateMsg.entity shouldBe actor

      val recorded = resultsObserved.toArray.toVector
      recorded.size shouldBe 2
      recorded(0) shouldBe a[AlreadyCommitted]
      recorded(1) shouldBe a[Committed]

      // Confirm shard passivation stops the cold actor cleanly with zero errors
      actor ! TableActor.Passivate
      replyProbe.expectTerminated(actor, 3.seconds)

      val verifyConn = openT()
      try {
        val rs = verifyConn.createStatement().executeQuery("""SELECT COUNT(*), SUM("bal") FROM "accounts_tgt"""")
        rs.next() shouldBe true
        rs.getInt(1) shouldBe 2
        rs.getLong(2) shouldBe 1400L
      } finally verifyConn.close()
    }
  }
}
