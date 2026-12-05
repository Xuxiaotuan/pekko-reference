package cn.xuyinyin.magic.cdc.worker.sink.postgres

import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  CdcCaptureCursor,
  CdcCapturedBatch,
  CdcExecutionException,
  CdcOperation,
  Committed,
  ExecutionFailure,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.worker.stream.{TableCdcGraph, TableGraphJournal, TableGraphSettings}
import cn.xuyinyin.magic.testkit.STSpec
import com.typesafe.config.ConfigFactory
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

class PostgresSinkApplyEngineSpec extends STSpec {

  private val protocol = CdcGroupProtocol("pg-rep-1", "gen-1", "11111111-1111-1111-1111-111111111111")

  private def newPgModeDb(): () => Connection = {
    Class.forName("org.h2.Driver")
    val dbName = "pg_sink_spec_" + UUID.randomUUID().toString.replace("-", "")
    val url = s"jdbc:h2:mem:$dbName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def singleGroup(
      op: CdcOperation,
      id: Long,
      before: Option[JsObject],
      after: Option[JsObject],
      pos: Long): CdcGroup = {
    val env = CdcEnvelope(
      version = 1,
      op = op,
      key = JsObject("id" -> JsNumber(id)),
      before = before,
      after = after,
      source = CdcSourcePosition(
        "pg-1",
        "shop",
        "orders",
        snapshot = false,
        Some("mysql-bin.000001"),
        Some(pos),
        Some(0),
        Some(1700000000000L))
    )
    val gid  = CdcGroup.id(protocol, env)
    val role = "single." + op.code
    CdcGroup(gid, Vector(role -> env))
  }

  private def pkUpdateGroup(oldId: Long, newId: Long, amount: String, pos: Long): CdcGroup = {
    val src = CdcSourcePosition(
      "pg-1",
      "shop",
      "orders",
      snapshot = false,
      Some("mysql-bin.000001"),
      Some(pos),
      Some(0),
      Some(1700000000000L))
    val delEnv = CdcEnvelope(
      1,
      CdcOperation.Delete,
      JsObject("id" -> JsNumber(oldId)),
      Some(JsObject("id" -> JsNumber(oldId), "customer" -> JsString("alice"), "amount" -> JsString(amount))),
      None,
      src
    )
    val insEnv = CdcEnvelope(
      1,
      CdcOperation.Create,
      JsObject("id" -> JsNumber(newId)),
      None,
      Some(JsObject("id" -> JsNumber(newId), "customer" -> JsString("alice"), "amount" -> JsString(amount))),
      src
    )
    val gid = CdcGroup.id(protocol, delEnv)
    CdcGroup(gid, Vector("pk.d" -> delEnv, "pk.c" -> insEnv))
  }

  "PostgresSinkApplyEngine (SinkApplyEngine SPI)" should {

    "render idiomatic PostgreSQL ON CONFLICT DO UPDATE and DO NOTHING statements" in {
      PostgresSinkApplyEngine.buildOnConflictUpsertSql(
        "orders_pg",
        Vector("amount", "customer", "id"),
        Vector("id")
      ) shouldBe
      """INSERT INTO "orders_pg" ("amount", "customer", "id") VALUES (?, ?, ?) ON CONFLICT ("id") DO UPDATE SET "amount" = EXCLUDED."amount", "customer" = EXCLUDED."customer""""

      PostgresSinkApplyEngine.buildOnConflictUpsertSql(
        "order_items_pg",
        Vector("item_seq", "order_id"),
        Vector("order_id", "item_seq")
      ) shouldBe
      """INSERT INTO "order_items_pg" ("item_seq", "order_id") VALUES (?, ?) ON CONFLICT ("order_id", "item_seq") DO NOTHING"""
    }

    "apply upserts, primary-key updates, and deletes idempotently and reject tampered replays" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      val open                          = newPgModeDb()
      val initConn                      = open()
      try {
        PostgresSinkApplyEngine.ensureLedgerSchema(initConn)
        val stmt = initConn.createStatement()
        try {
          stmt.execute("""CREATE TABLE "orders_pg" (
                         |  "id" BIGINT PRIMARY KEY,
                         |  "customer" VARCHAR(64) NOT NULL,
                         |  "amount" DECIMAL(12, 2) NOT NULL
                         |)""".stripMargin)
        } finally stmt.close()
      } finally initConn.close()

      val sink = new PostgresSinkApplyEngine(open, PostgresSinkConfig("orders_pg", Vector("id")), Some(protocol))

      val g1 = singleGroup(
        CdcOperation.Create,
        10L,
        None,
        Some(JsObject("id" -> JsNumber(10), "customer" -> JsString("alice"), "amount" -> JsString("99.50"))),
        100L)
      val g2 = singleGroup(
        CdcOperation.Create,
        20L,
        None,
        Some(JsObject("id" -> JsNumber(20), "customer" -> JsString("bob"), "amount" -> JsString("45.00"))),
        200L)
      val g3 = pkUpdateGroup(10L, 11L, "125.00", 300L)
      val g4 = singleGroup(
        CdcOperation.Delete,
        20L,
        Some(JsObject("id" -> JsNumber(20), "customer" -> JsString("bob"), "amount" -> JsString("45.00"))),
        None,
        400L)

      val batch = CdcCapturedBatch(
        sourceNodeId = "pg-1",
        partitionId = "sub-pg",
        batchSequence = 1L,
        batchId = "batch-1",
        cursor = CdcCaptureCursor("mysql.binlog.groups.v1", """{"sequence":4}""", """{"sequence":4}"""),
        rows = Vector(g1.canonicalJson, g2.canonicalJson, g3.canonicalJson, g4.canonicalJson)
      )

      val first = Await.result(sink.commit("sub-pg", "exec-1", batch), 5.seconds)
      first shouldBe a[Committed]

      // Replay of the exact same batch must return AlreadyCommitted without duplicating or mutating rows
      val second = Await.result(sink.commit("sub-pg", "exec-1", batch), 5.seconds)
      second shouldBe a[AlreadyCommitted]

      val verifyConn = open()
      try {
        val rs = verifyConn
          .createStatement()
          .executeQuery("""SELECT "id", "customer", "amount" FROM "orders_pg" ORDER BY "id"""")
        try {
          rs.next() shouldBe true
          rs.getLong(1) shouldBe 11L
          rs.getString(2) shouldBe "alice"
          rs.getBigDecimal(3).toPlainString shouldBe "125.00"
          rs.next() shouldBe false
        } finally rs.close()
      } finally verifyConn.close()

      // Tampering payload under the same position/groupId must fail closed with ProtocolConflict
      val tamperedG1 = singleGroup(
        CdcOperation.Create,
        10L,
        None,
        Some(JsObject("id" -> JsNumber(10), "customer" -> JsString("mallory"), "amount" -> JsString("999.99"))),
        100L)
      val tamperedBatch = batch.copy(rows = Vector(tamperedG1.canonicalJson))
      val err = intercept[CdcExecutionException] {
        Await.result(sink.commit("sub-pg", "exec-1", tamperedBatch), 5.seconds)
      }
      err.failure.code shouldBe ExecutionFailure.ProtocolConflict
    }

    "plug directly into TableCdcGraph without MySQL sink coupling" in {
      val system = ActorSystem[Nothing](
        Behaviors.empty,
        "pg-spi-graph-spec",
        ConfigFactory.parseString("pekko.actor.provider = local"))
      try {
        implicit val ec: ExecutionContext = system.executionContext
        implicit val mat                  = SystemMaterializer(system).materializer
        val open                          = newPgModeDb()
        val initConn                      = open()
        try {
          PostgresSinkApplyEngine.ensureLedgerSchema(initConn)
          initConn
            .createStatement()
            .execute("""CREATE TABLE "users_pg" ("id" BIGINT PRIMARY KEY, "name" VARCHAR(64) NOT NULL)""")
        } finally initConn.close()

        val g = singleGroup(
          CdcOperation.Create,
          1L,
          None,
          Some(JsObject("id" -> JsNumber(1), "name" -> JsString("spi-user"))),
          500L)
        val batch = CdcCapturedBatch(
          "node-1",
          "sub-1",
          0L,
          "b-0",
          CdcCaptureCursor("mysql.binlog.groups.v1", """{"sequence":1}""", """{"sequence":1}"""),
          Vector(g.canonicalJson))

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
            Source.single(batch)

          override def acknowledgeTableBatch(
              sub: String,
              node: String,
              consumer: String,
              b: CdcCapturedBatch,
              rev: Long
            )(implicit ec: ExecutionContext): Future[Done] =
            Future.successful(Done)
        }

        val latestRef = new AtomicReference[Option[BatchCheckpoint]](None)
        val journal = new TableGraphJournal {
          override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
            latestRef.set(Some(checkpoint))
            Future.successful(1L)
          }
          override def latest: Option[BatchCheckpoint] = latestRef.get()
        }

        val pgSink = new PostgresSinkApplyEngine(open, PostgresSinkConfig("users_pg", Vector("id")), Some(protocol))
        val settings = TableGraphSettings(
          subscriptionId = "sub-1",
          sourceNodeId = "node-1",
          executionId = "exec-1",
          consumerId = "a" * 64)

        val graph        = new TableCdcGraph(capture, settings, pgSink, journal)
        val materialized = graph.materialize()
        Await.result(materialized.completion, 5.seconds) shouldBe Done

        val check = open()
        try {
          val rs = check.createStatement().executeQuery("""SELECT "name" FROM "users_pg" WHERE "id" = 1""")
          rs.next() shouldBe true
          rs.getString(1) shouldBe "spi-user"
        } finally check.close()
      } finally {
        system.terminate()
        Await.result(system.whenTerminated, 5.seconds)
      }
    }
  }
}
