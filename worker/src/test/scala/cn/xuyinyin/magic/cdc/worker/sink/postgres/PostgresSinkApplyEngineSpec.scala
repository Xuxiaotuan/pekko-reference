package cn.xuyinyin.magic.cdc.worker.sink.postgres

import cn.xuyinyin.magic.cdc.algebra.CoalescePhase
import cn.xuyinyin.magic.cdc.config.{
  BootstrapLimits,
  CdcCaptureSettings,
  CdcPlatformLimits,
  CdcPlatformSettings,
  CdcTargetEndpointSettings,
  MySQLCdcSourceConfig,
  MySQLCdcStateConfig
}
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
import cn.xuyinyin.magic.cdc.worker.sink.mysql.LedgerRetentionTick
import cn.xuyinyin.magic.cdc.worker.stream.{TableCdcGraph, TableGraphJournal, TableGraphSettings}
import cn.xuyinyin.magic.testkit.STSpec
import com.typesafe.config.ConfigFactory
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.sql.{Connection, DriverManager, SQLException}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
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

    "produce identical final state for single-row vs folded batch paths on duplicate same-batch keys" in {
      implicit val ec: ExecutionContext = ExecutionContext.global

      def runScenario(preserveCrossKeyOrder: Boolean, phase: CoalescePhase): Map[Long, (String, String)] = {
        val open = newPgModeDb()
        val init = open()
        try {
          PostgresSinkApplyEngine.ensureLedgerSchema(init)
          val st = init.createStatement()
          try {
            st.execute("""CREATE TABLE "dup_orders" (
                         |  "id" BIGINT PRIMARY KEY,
                         |  "customer" VARCHAR(64) NOT NULL,
                         |  "amount" DECIMAL(12, 2) NOT NULL
                         |)""".stripMargin)
            // Seed pre-existing row id=20 so Delete -> Create and Update -> Update can be verified
            st.execute("""INSERT INTO "dup_orders" ("id", "customer", "amount") VALUES (20, 'seed', 10.00)""")
          } finally st.close()
        } finally init.close()

        val sink = new PostgresSinkApplyEngine(
          open,
          PostgresSinkConfig(
            "dup_orders",
            Vector("id"),
            coalescePhase = phase,
            preserveCrossKeyOrder = preserveCrossKeyOrder),
          Some(protocol)
        )

        val rows = Vector(
          // id=10: Create -> Update -> Update (duplicate PK 3x in one batch)
          singleGroup(CdcOperation.Create, 10L, None, Some(JsObject("id" -> JsNumber(10), "customer" -> JsString("a"), "amount" -> JsString("1.00"))), 101L),
          singleGroup(CdcOperation.Update, 10L, Some(JsObject("id" -> JsNumber(10), "customer" -> JsString("a"), "amount" -> JsString("1.00"))), Some(JsObject("id" -> JsNumber(10), "customer" -> JsString("a"), "amount" -> JsString("2.00"))), 102L),
          singleGroup(CdcOperation.Update, 10L, Some(JsObject("id" -> JsNumber(10), "customer" -> JsString("a"), "amount" -> JsString("2.00"))), Some(JsObject("id" -> JsNumber(10), "customer" -> JsString("a"), "amount" -> JsString("3.50"))), 103L),
          // id=20: Delete -> Create -> Update (delete-recreate in one batch)
          singleGroup(CdcOperation.Delete, 20L, Some(JsObject("id" -> JsNumber(20), "customer" -> JsString("seed"), "amount" -> JsString("10.00"))), None, 104L),
          singleGroup(CdcOperation.Create, 20L, None, Some(JsObject("id" -> JsNumber(20), "customer" -> JsString("reborn"), "amount" -> JsString("50.00"))), 105L),
          singleGroup(CdcOperation.Update, 20L, Some(JsObject("id" -> JsNumber(20), "customer" -> JsString("reborn"), "amount" -> JsString("50.00"))), Some(JsObject("id" -> JsNumber(20), "customer" -> JsString("reborn"), "amount" -> JsString("55.25"))), 106L),
          // id=30: Create -> Delete (transient cycle)
          singleGroup(CdcOperation.Create, 30L, None, Some(JsObject("id" -> JsNumber(30), "customer" -> JsString("temp"), "amount" -> JsString("9.00"))), 107L),
          singleGroup(CdcOperation.Delete, 30L, Some(JsObject("id" -> JsNumber(30), "customer" -> JsString("temp"), "amount" -> JsString("9.00"))), None, 108L)
        )
        val batch = CdcCapturedBatch(
          "pg-1",
          "sub-dup",
          1L,
          "batch-dup",
          CdcCaptureCursor("mysql.binlog.groups.v1", """{"sequence":8}""", """{"sequence":8}"""),
          rows.map(_.canonicalJson)
        )
        Await.result(sink.commit("sub-dup", "exec-1", batch), 5.seconds) shouldBe a[Committed]

        val check = open()
        try {
          val rs  = check.createStatement().executeQuery("""SELECT "id", "customer", "amount" FROM "dup_orders" ORDER BY "id"""")
          val out = scala.collection.mutable.Map.empty[Long, (String, String)]
          try {
            while (rs.next()) out.put(rs.getLong(1), (rs.getString(2), rs.getBigDecimal(3).toPlainString))
          } finally rs.close()
          out.toMap
        } finally check.close()
      }

      val expected = Map(10L -> ("a", "3.50"), 20L -> ("reborn", "55.25"))
      runScenario(preserveCrossKeyOrder = true, CoalescePhase.Streaming) shouldBe expected
      runScenario(preserveCrossKeyOrder = false, CoalescePhase.Streaming) shouldBe expected
      runScenario(preserveCrossKeyOrder = true, CoalescePhase.Replaying) shouldBe expected
      runScenario(preserveCrossKeyOrder = false, CoalescePhase.Replaying) shouldBe expected
    }

    "deduplicate identical intra-batch groupIds, reject conflicting intra-batch groupIds, and roll back ledger atomically on DML failure" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      val open                          = newPgModeDb()
      val init                          = open()
      try {
        PostgresSinkApplyEngine.ensureLedgerSchema(init)
        init
          .createStatement()
          .execute("""CREATE TABLE "atomic_orders" ("id" BIGINT PRIMARY KEY, "customer" VARCHAR(64) NOT NULL)""")
      } finally init.close()

      val sink = new PostgresSinkApplyEngine(open, PostgresSinkConfig("atomic_orders", Vector("id")), Some(protocol))

      // 1. Identical duplicate groupId inside the same batch must succeed without PK violation on group ledger
      val g1 = singleGroup(CdcOperation.Create, 1L, None, Some(JsObject("id" -> JsNumber(1), "customer" -> JsString("alice"))), 100L)
      val dupBatch = CdcCapturedBatch(
        "pg-1",
        "sub-atom",
        1L,
        "b-dup-gid",
        CdcCaptureCursor("mysql.binlog.groups.v1", """{"sequence":1}""", """{"sequence":1}"""),
        Vector(g1.canonicalJson, g1.canonicalJson)
      )
      Await.result(sink.commit("sub-atom", "exec-1", dupBatch), 5.seconds) shouldBe a[Committed]

      // 2. Conflicting duplicate groupId inside the same batch must fail closed with ProtocolConflict
      val g2a = singleGroup(CdcOperation.Create, 2L, None, Some(JsObject("id" -> JsNumber(2), "customer" -> JsString("bob"))), 200L)
      val g2b = singleGroup(CdcOperation.Create, 2L, None, Some(JsObject("id" -> JsNumber(2), "customer" -> JsString("mallory"))), 200L)
      val conflictBatch = dupBatch.copy(batchSequence = 2L, batchId = "b-conflict", rows = Vector(g2a.canonicalJson, g2b.canonicalJson))
      intercept[CdcExecutionException] {
        Await.result(sink.commit("sub-atom", "exec-1", conflictBatch), 5.seconds)
      }.failure.code shouldBe ExecutionFailure.ProtocolConflict

      // 3. Target DML failure (NOT NULL violation) must roll back ledger insertion in the same transaction
      val gBad = singleGroup(CdcOperation.Create, 3L, None, Some(JsObject("id" -> JsNumber(3), "customer" -> JsNull)), 300L)
      val badBatch = dupBatch.copy(batchSequence = 3L, batchId = "b-null-fail", rows = Vector(gBad.canonicalJson))
      intercept[SQLException] {
        Await.result(sink.commit("sub-atom", "exec-1", badBatch), 5.seconds)
      }

      val verify = open()
      try {
        val rsLedger = verify.createStatement().executeQuery("""SELECT COUNT(*) FROM "pekko_sync_cdc_group_ledger"""")
        rsLedger.next() shouldBe true
        rsLedger.getInt(1) shouldBe 1 // Only g1 committed; g2* and gBad rolled back completely!
        rsLedger.close()

        val rsData = verify.createStatement().executeQuery("""SELECT COUNT(*) FROM "atomic_orders"""")
        rsData.next() shouldBe true
        rsData.getInt(1) shouldBe 1
        rsData.close()
      } finally verify.close()
    }

    "classify post-commit transport failure as CommitUnknown and converge cleanly under reshaped replay batches" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      val openReal                      = newPgModeDb()
      val init                          = openReal()
      try {
        PostgresSinkApplyEngine.ensureLedgerSchema(init)
        init
          .createStatement()
          .execute("""CREATE TABLE "unknown_commit_orders" ("id" BIGINT PRIMARY KEY, "customer" VARCHAR(64) NOT NULL)""")
      } finally init.close()

      // Inject a one-shot transport error AFTER the database has already committed the transaction!
      val failNextCommitAfterServerCommit = new AtomicBoolean(true)
      val openFlaky: () => Connection = () => {
        val delegate = openReal()
        Proxy
          .newProxyInstance(
            getClass.getClassLoader,
            Array(classOf[Connection]),
            new InvocationHandler {
              override def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
                if (method.getName == "commit" && failNextCommitAfterServerCommit.compareAndSet(true, false)) {
                  delegate.commit()
                  throw new SQLException("simulated socket reset after server commit", "08006")
                } else {
                  try method.invoke(delegate, args: _*)
                  catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
                }
            }
          )
          .asInstanceOf[Connection]
      }

      val sink = new PostgresSinkApplyEngine(openFlaky, PostgresSinkConfig("unknown_commit_orders", Vector("id")), Some(protocol))

      val g1 = singleGroup(CdcOperation.Create, 100L, None, Some(JsObject("id" -> JsNumber(100), "customer" -> JsString("alice"))), 1000L)
      val g2 = singleGroup(CdcOperation.Create, 101L, None, Some(JsObject("id" -> JsNumber(101), "customer" -> JsString("bob"))), 1001L)
      val g3 = singleGroup(CdcOperation.Create, 102L, None, Some(JsObject("id" -> JsNumber(102), "customer" -> JsString("carol"))), 1002L)

      val cursor1 = CdcCaptureCursor("mysql.binlog.groups.v1", """{"sequence":2}""", """{"sequence":2}""")
      val firstBatch = CdcCapturedBatch("pg-1", "sub-unk", 1L, "b-1", cursor1, Vector(g1.canonicalJson, g2.canonicalJson))

      val unkErr = intercept[CdcExecutionException] {
        Await.result(sink.commit("sub-unk", "exec-1", firstBatch), 5.seconds)
      }
      unkErr.failure.code shouldBe ExecutionFailure.CommitUnknown

      // Replay reshaped into a single-group batch (g1 only) -> AlreadyCommitted
      val splitReplay = CdcCapturedBatch("pg-1", "sub-unk", 1L, "b-1-split", cursor1, Vector(g1.canonicalJson))
      Await.result(sink.commit("sub-unk", "exec-2", splitReplay), 5.seconds) shouldBe an[AlreadyCommitted]

      // Replay merged with a new group (g2 already committed + g3 new) -> skips g2, applies only g3!
      val mergedReplay = CdcCapturedBatch("pg-1", "sub-unk", 2L, "b-2-merged", cursor1, Vector(g2.canonicalJson, g3.canonicalJson))
      Await.result(sink.commit("sub-unk", "exec-2", mergedReplay), 5.seconds) shouldBe a[Committed]

      val verify = openReal()
      try {
        val rs  = verify.createStatement().executeQuery("""SELECT "id", "customer" FROM "unknown_commit_orders" ORDER BY "id"""")
        val out = Vector.newBuilder[(Long, String)]
        try while (rs.next()) out += (rs.getLong(1) -> rs.getString(2))
        finally rs.close()
        out.result() shouldBe Vector(100L -> "alice", 101L -> "bob", 102L -> "carol")
      } finally verify.close()
    }

    "trim PostgreSQL ledger rows below the verified floor while preserving rows above the floor and fencing late replays" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      val open                          = newPgModeDb()
      val scopeId                       = "pg-scope-orders"
      val subId                         = "sub-pg-trim"
      val init                          = open()
      try {
        PostgresSinkApplyEngine.ensureLedgerSchema(init)
        init.setAutoCommit(true)
        PostgresSinkApplyEngine.registerLedgerScope(init, scopeId) shouldBe Some(scopeId)
        init
          .createStatement()
          .execute("""CREATE TABLE "trim_orders" ("id" BIGINT PRIMARY KEY, "customer" VARCHAR(64) NOT NULL)""")
      } finally init.close()

      val sink = new PostgresSinkApplyEngine(
        open,
        PostgresSinkConfig("trim_orders", Vector("id"), ledgerScope = Some(scopeId)),
        Some(protocol))

      val g1 = singleGroup(CdcOperation.Create, 1L, None, Some(JsObject("id" -> JsNumber(1), "customer" -> JsString("a"))), 100L)
      val g2 = singleGroup(CdcOperation.Create, 2L, None, Some(JsObject("id" -> JsNumber(2), "customer" -> JsString("b"))), 200L)
      val g3 = singleGroup(CdcOperation.Create, 3L, None, Some(JsObject("id" -> JsNumber(3), "customer" -> JsString("c"))), 300L)
      val g4 = singleGroup(CdcOperation.Create, 4L, None, Some(JsObject("id" -> JsNumber(4), "customer" -> JsString("d"))), 400L)

      val b1 = CdcCapturedBatch("pg-1", subId, 1L, "b-1",
        CdcCaptureCursor("mysql.binlog.groups.v1", """{"firstSequence":1,"sequence":10}""", """{"sequence":10}"""),
        Vector(g1.canonicalJson))
      val b2 = CdcCapturedBatch("pg-1", subId, 2L, "b-2",
        CdcCaptureCursor("mysql.binlog.groups.v1", """{"firstSequence":11,"sequence":20}""", """{"sequence":20}"""),
        Vector(g2.canonicalJson))
      val b3 = CdcCapturedBatch("pg-1", subId, 3L, "b-3",
        CdcCaptureCursor("mysql.binlog.groups.v1", """{"firstSequence":21,"sequence":30}""", """{"sequence":30}"""),
        Vector(g3.canonicalJson))
      val b4 = CdcCapturedBatch("pg-1", subId, 4L, "b-4",
        CdcCaptureCursor("mysql.binlog.groups.v1", """{"firstSequence":31,"sequence":40}""", """{"sequence":40}"""),
        Vector(g4.canonicalJson))

      Await.result(sink.commit(subId, "exec-1", b1), 5.seconds) shouldBe a[Committed]
      Await.result(sink.commit(subId, "exec-1", b2), 5.seconds) shouldBe a[Committed]
      Await.result(sink.commit(subId, "exec-1", b3), 5.seconds) shouldBe a[Committed]
      Await.result(sink.commit(subId, "exec-1", b4), 5.seconds) shouldBe a[Committed]

      val nowMs     = System.currentTimeMillis()
      val expiredMs = nowMs - 120L * 60000L
      val freshMs   = nowMs - 5L * 60000L

      val conn = open()
      try {
        conn.setAutoCommit(true)
        // Age g1 (seq=10), g2 (seq=20), and g3 (seq=30) past 60m retention; keep g4 (seq=40) fresh;
        // also insert a legacy unmapped receipt older than retention (must NEVER be deleted).
        val upd = conn.prepareStatement(
          """UPDATE "pekko_sync_cdc_group_ledger" SET committed_at = ? WHERE subscription_id = ? AND group_id = ?""")
        try {
          Vector(g1.groupId -> expiredMs, g2.groupId -> expiredMs, g3.groupId -> expiredMs, g4.groupId -> freshMs)
            .foreach { case (gid, ts) =>
              upd.setLong(1, ts)
              upd.setString(2, subId)
              upd.setString(3, gid)
              upd.executeUpdate()
            }
        } finally upd.close()

        val insLegacy = conn.prepareStatement(
          """INSERT INTO "pekko_sync_cdc_group_ledger"
            |(subscription_id, group_id, evidence_sha256, evidence, committed_at)
            |VALUES (?, 'legacy-unmapped', ?, '{}', ?)""".stripMargin)
        try {
          insLegacy.setString(1, subId)
          insLegacy.setString(2, "0" * 64)
          insLegacy.setLong(3, expiredMs)
          insLegacy.executeUpdate()
        } finally insLegacy.close()

        def remainingGroupIds(): Set[String] = {
          val rs  = conn.createStatement().executeQuery("""SELECT group_id FROM "pekko_sync_cdc_group_ledger"""")
          val out = Set.newBuilder[String]
          try while (rs.next()) out += rs.getString(1)
          finally rs.close()
          out.result()
        }

        def remainingPositionCount(): Int = {
          val rs = conn.createStatement().executeQuery("""SELECT COUNT(*) FROM "pekko_sync_cdc_ledger_positions"""")
          try { rs.next(); rs.getInt(1) }
          finally rs.close()
        }

        // Before publishing a verified floor (applied_seq = 0), nothing may be trimmed!
        val beforeFloor = PostgresSinkApplyEngine.trimExpiredGroupLedger(conn, retentionMinutes = 60, nowMillis = nowMs)
        beforeFloor.deleted shouldBe 0L
        beforeFloor.blockedReason shouldBe empty
        beforeFloor.failed shouldBe false
        remainingGroupIds().size shouldBe 5

        // Publish verified floor = 20 (attempting to regress to 10 must be ignored).
        // Expected: g1 (seq 10 <= 20, expired) and g2 (seq 20 <= 20, expired) are trimmed;
        // g3 (seq 30 > 20, expired), g4 (seq 40 > 20, fresh), and legacy-unmapped are preserved!
        PostgresSinkApplyEngine.publishLedgerFloor(conn, scopeId, 20L)
        PostgresSinkApplyEngine.publishLedgerFloor(conn, scopeId, 10L)

        val trimmed = PostgresSinkApplyEngine.trimExpiredGroupLedger(
          conn,
          retentionMinutes = 60,
          nowMillis = nowMs,
          batchLimit = 1,
          maxBatches = 8)
        trimmed.deleted shouldBe 2L
        trimmed.blockedReason shouldBe empty
        trimmed.failed shouldBe false
        trimmed.indexReady shouldBe true

        remainingGroupIds() shouldBe Set(g3.groupId, g4.groupId, "legacy-unmapped")
        remainingPositionCount() shouldBe 2 // g1 & g2 cascaded out of positions

        // Growth telemetry accurately counts 3 remaining rows, 2 overdue (g3 + legacy-unmapped)
        val growth = PostgresSinkApplyEngine.ledgerGrowth(conn, retentionMinutes = 60, nowMillis = nowMs).get
        growth.rowCount shouldBe 3L
        growth.overdueRows shouldBe 2L
        growth.oldestAgeSeconds should be >= 7000L

        // Late replay overlapping retired floor (firstSequence = 15 <= 20) must be fenced!
        conn.setAutoCommit(false)
        intercept[IllegalArgumentException] {
          PostgresSinkApplyEngine.checkLedgerFloor(conn, scopeId, 15L)
        }
        PostgresSinkApplyEngine.checkLedgerFloor(conn, scopeId, 21L)
        conn.rollback()
        conn.setAutoCommit(true)

        // Advance floor to 40: g3 (expired, seq 30 <= 40) is trimmed; g4 (fresh, seq 40 <= 40) & legacy remain!
        PostgresSinkApplyEngine.publishLedgerFloor(conn, scopeId, 40L)
        val secondPass = PostgresSinkApplyEngine.trimExpiredGroupLedger(conn, retentionMinutes = 60, nowMillis = nowMs)
        secondPass.deleted shouldBe 1L
        remainingGroupIds() shouldBe Set(g4.groupId, "legacy-unmapped")

        // Fail-closed on partial or missing migration
        conn.createStatement().execute("""DROP TABLE "pekko_sync_cdc_ledger_positions"""")
        PostgresSinkApplyEngine.trimExpiredGroupLedger(conn, retentionMinutes = 60, nowMillis = nowMs).failed shouldBe true
        conn.createStatement().execute("""DROP TABLE "pekko_sync_cdc_ledger_floor"""")
        val unmigrated = PostgresSinkApplyEngine.trimExpiredGroupLedger(conn, retentionMinutes = 60, nowMillis = nowMs)
        unmigrated.failed shouldBe false
        unmigrated.blockedReason shouldBe Some("target ledger migration required")
      } finally conn.close()
    }

    "drive PostgreSQL ledger retention end-to-end from LedgerRetentionTick" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      PostgresSinkApplyEngine.clearRetentionState()

      val dbName = "pg_tick_spec_" + UUID.randomUUID().toString.replace("-", "")
      val pgUrl  = s"jdbc:h2:mem:$dbName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
      val conn   = DriverManager.getConnection(pgUrl, "sa", "")
      try {
        conn.setAutoCommit(true)
        PostgresSinkApplyEngine.ensureLedgerSchema(conn)
        PostgresSinkApplyEngine.registerLedgerScope(conn, "tick-scope")
        PostgresSinkApplyEngine.publishLedgerFloor(conn, "tick-scope", 10L)

        val oldTs = System.currentTimeMillis() - 180L * 60000L
        val insL = conn.prepareStatement(
          """INSERT INTO "pekko_sync_cdc_group_ledger"
            |(subscription_id, group_id, evidence_sha256, evidence, committed_at)
            |VALUES ('sub-tick', ?, ?, '{}', ?)""".stripMargin)
        try {
          Vector("gid-below-floor", "gid-above-floor").foreach { gid =>
            insL.setString(1, gid)
            insL.setString(2, "a" * 64)
            insL.setLong(3, oldTs)
            insL.executeUpdate()
          }
        } finally insL.close()

        conn.setAutoCommit(false)
        PostgresSinkApplyEngine.recordLedgerPositions(conn, "sub-tick", "tick-scope", 10L, Vector("gid-below-floor"))
        PostgresSinkApplyEngine.recordLedgerPositions(conn, "sub-tick", "tick-scope", 11L, Vector("gid-above-floor"))
        conn.commit()
        conn.setAutoCommit(true)

        val source = MySQLCdcSourceConfig(
          "first", "127.0.0.1", 14375, "source", "pekko_capture_control",
          "source_sdk", "source-secret", 4810, 128, 100)
        val state = MySQLCdcStateConfig("jdbc:mysql://127.0.0.1:1/state", "control", "secret", "offsets", "history", 0)
        val capture = CdcCaptureSettings(
          "first", source, state.copy(username = "sdk", password = "sdk-secret"), state,
          "11111111-1111-1111-1111-111111111111",
          "22222222-2222-2222-2222-222222222222",
          bootstrapLimits = BootstrapLimits(ledgerRetentionMinutes = 60))
        val pgTarget = CdcTargetEndpointSettings("pg-warehouse-tick", "postgres", pgUrl, "sa", "")
        val platformSettings = CdcPlatformSettings(Vector(capture), CdcPlatformLimits(), targets = Vector(pgTarget))

        LedgerRetentionTick.run(platformSettings, ec)

        val deadline = System.currentTimeMillis() + 5000L
        var ids      = Set.empty[String]
        while (System.currentTimeMillis() < deadline && ids != Set("gid-above-floor")) {
          val rs  = conn.createStatement().executeQuery("""SELECT group_id FROM "pekko_sync_cdc_group_ledger"""")
          val buf = Set.newBuilder[String]
          try while (rs.next()) buf += rs.getString(1)
          finally rs.close()
          ids = buf.result()
          if (ids != Set("gid-above-floor")) Thread.sleep(25L)
        }
        ids shouldBe Set("gid-above-floor")
      } finally {
        conn.close()
        PostgresSinkApplyEngine.clearRetentionState()
      }
    }
  }
}
