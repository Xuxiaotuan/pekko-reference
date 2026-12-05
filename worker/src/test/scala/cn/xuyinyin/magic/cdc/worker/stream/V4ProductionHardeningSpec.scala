package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.config.{
  CdcCaptureView,
  CdcPlatformStatus,
  CdcTaskAcceptance,
  CdcTaskPage,
  CdcTaskRequest,
  CdcTaskService,
  CdcTaskView
}
import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  CdcOperation,
  ExecutionFailure,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol,
  MySQLCdcSourcePosition,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.capture.api.CdcTaskRoutes
import cn.xuyinyin.magic.cdc.control.{CdcLegacySchemaReclaimer, CdcMetricsRegistry}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{BootstrapRowCodec, BootstrapSnapshot}

import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.sql.DriverManager
import java.util.UUID
import scala.concurrent.Future

final class V4ProductionHardeningSpec extends AnyWordSpec with Matchers with ScalatestRouteTest {

  override def testConfigSource: String = "pekko.actor.provider = local"

  private def h2Open(dbName: String) = {
    Class.forName("org.h2.Driver")
    () =>
      DriverManager.getConnection(s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "")
  }

  "V4-2 ExecutionFailure rich classifier" should {
    "classify transient infrastructure errors and sanitize credentials" in {
      val err = new IllegalStateException(
        "distributed snapshot chunk failed: No operations allowed after statement closed. jdbc:mysql://u:password=s3cr3t@host/db")
      val f = ExecutionFailure.from(err, "snapshot")
      f.code shouldBe ExecutionFailure.Transient
      ExecutionFailure.Retryable.contains(f.code) shouldBe true
      f.detail.get should include("No operations allowed after statement closed")
      f.detail.get should not include "s3cr3t"
      f.detail.get should include("password=<redacted>")
    }

    "classify schema incompatibility and target ownership conflicts distinctly from unclassified" in {
      ExecutionFailure
        .from(new IllegalArgumentException("SCHEMA_EVOLUTION_REJECTED: DROP_COLUMN_DISABLED:c1"), "ddl")
        .code shouldBe
      ExecutionFailure.SchemaIncompatible
      ExecutionFailure
        .from(
          new IllegalArgumentException("requirement failed: target already belongs to another initialization"),
          "claim")
        .code shouldBe
      ExecutionFailure.TargetConflict
      ExecutionFailure.from(new IllegalStateException("CAPTURE_STARTING"), "subscribe").code shouldBe
      ExecutionFailure.CaptureNotReady
      ExecutionFailure
        .from(
          new java.sql.SQLException("Table definition has changed, please retry transaction", "HY000", 1412),
          "snapshot")
        .code shouldBe ExecutionFailure.Transient
      ExecutionFailure
        .from(new java.util.concurrent.TimeoutException("Future timed out after [40 seconds]"), "snapshot")
        .code shouldBe ExecutionFailure.Transient
    }
  }

  "V4-4 BootstrapRowCodec & BootstrapSnapshot universal PKs and types" should {
    "support UNSIGNED integers, VARCHAR PK, composite PKs, DATE, JSON, and BLOB columns" in {
      val schemaJson =
        """{
          |  "primaryKeyColumnNames": ["tenant_id", "order_no"],
          |  "columns": [
          |    {"name": "tenant_id", "jdbcType": 12, "typeName": "VARCHAR", "length": 32},
          |    {"name": "order_no", "jdbcType": -5, "typeName": "BIGINT UNSIGNED"},
          |    {"name": "created_date", "jdbcType": 91, "typeName": "DATE"},
          |    {"name": "meta_json", "jdbcType": 12, "typeName": "JSON"},
          |    {"name": "raw_blob", "jdbcType": -3, "typeName": "VARBINARY"}
          |  ]
          |}""".stripMargin

      val codec = new BootstrapRowCodec(schemaJson)
      codec.isCompositeKey shouldBe true
      codec.primaryKeyColumns shouldBe Vector("tenant_id", "order_no")

      val dbName = "v4_composite_" + UUID.randomUUID().toString.replace("-", "")
      val open   = h2Open(dbName)
      val c      = open()
      try {
        val st = c.createStatement()
        try {
          st.executeUpdate(
            "CREATE TABLE composite_orders(" +
              "tenant_id VARCHAR(32) NOT NULL, " +
              "order_no BIGINT NOT NULL, " +
              "created_date DATE, " +
              "meta_json VARCHAR(255), " +
              "raw_blob VARBINARY(64), " +
              "PRIMARY KEY(tenant_id, order_no))")
          st.executeUpdate(
            "INSERT INTO composite_orders VALUES ('t1', 100, DATE '2026-12-04', '{\"k\":1}', X'DEADBEEF')")
          st.executeUpdate(
            "INSERT INTO composite_orders VALUES ('t1', 200, DATE '2026-12-05', '{\"k\":2}', X'CAFEBABE')")
          st.executeUpdate("INSERT INTO composite_orders VALUES ('t2', 50,  DATE '2026-12-05', '{\"k\":3}', X'0102')")
        } finally st.close()
      } finally c.close()

      val snap  = new BootstrapSnapshot(open, "composite_orders", codec, 100, 1024 * 1024)
      val upper = snap.maximum()
      upper shouldBe Some("""["t2",50]""")
      val u1 = snap.nextUpper(None, upper.get, 2)
      u1 shouldBe """["t1",200]"""

      val collected = Vector.newBuilder[JsObject]
      val total     = snap.scanDirect("w0", None, upper.get, 2, () => false)((_, page) => collected ++= page)
      total shouldBe 3
      val rows = collected.result()
      rows.map(_.fields("tenant_id")) shouldBe Vector(JsString("t1"), JsString("t1"), JsString("t2"))
    }
  }

  "V4-2 & V4-7 CdcTaskRoutes resume, metrics, and legacy table reclaim endpoints" should {
    "expose /metrics, /api/v1/cdc-metrics, /resume, and /cdc-admin/reclaim-legacy-tables" in {
      val sampleTask = CdcTaskView(
        taskId = "a" * 64,
        requestId = "req-v4",
        captureId = "primary",
        table = "orders",
        generation = "g1",
        targetTable = "target_orders",
        definitionFingerprint = "b" * 64,
        desiredState = "RUNNING",
        controlRevision = 2L,
        phase = "QUEUED",
        journalRevision = 0L,
        executionId = None,
        captureReadiness = "CAPTURE_READY",
        initializationEvidence = None,
        runtimeHealth = "WAITING",
        releaseStatus = "RELEASED",
        failureCode = None,
        observedAt = 1000L,
        lastVerifiedAt = Some(1000L),
        cancelAllowed = true,
        failureDetail = None,
        retryCount = 0)

      val stubService = new CdcTaskService {
        override def status: CdcPlatformStatus                  = CdcPlatformStatus(true, "ACTIVE", None, 1, 4)
        override def captures(): Future[Vector[CdcCaptureView]] = Future.successful(Vector.empty)
        override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance] =
          Future.successful(CdcTaskAcceptance(sampleTask, created = true))
        override def get(taskId: String): Future[Option[CdcTaskView]] = Future.successful(Some(sampleTask))
        override def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage] =
          Future.successful(CdcTaskPage(Vector(sampleTask), None))
        override def cancel(taskId: String): Future[CdcTaskView] =
          Future.successful(sampleTask.copy(phase = "CANCELED"))
        override def resume(taskId: String): Future[CdcTaskView] =
          Future.successful(sampleTask.copy(phase = "QUEUED", retryCount = 0))
        override def phaseCounts(): Future[Map[String, Long]]      = Future.successful(Map("STREAMING" -> 2L))
        override def reclaimLegacyTables(): Future[Vector[String]] = Future.successful(Vector("pekko_cdc_worker_v1"))
      }

      CdcMetricsRegistry.recordRowsApplied("sub-test-v4", 42, 15L)
      val route = new CdcTaskRoutes(Some(stubService))(system.dispatcher).routes

      Post(s"/api/v1/cdc-tasks/${"a" * 64}/resume") ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        val fields = responseAs[String].parseJson.asJsObject.fields
        fields("phase") shouldBe JsString("QUEUED")
        fields("retryCount") shouldBe JsNumber(0)
      }

      Get("/metrics") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val body = responseAs[String]
        body should include("cdc_rows_applied_total")
        body should include("""cdc_tasks_by_phase{phase="STREAMING"} 2""")
      }

      Get("/api/v1/cdc-metrics") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val json = responseAs[String].parseJson.asJsObject.fields
        json should contain key "rowsAppliedTotal"
        json should contain key "directPushHitRatio"
      }

      Post("/api/v1/cdc-admin/reclaim-legacy-tables") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val json = responseAs[String].parseJson.asJsObject.fields
        json("droppedCount") shouldBe JsNumber(1)
      }
    }
  }

  "V4-7 CdcLegacySchemaReclaimer" should {
    "drop only allowlisted retired legacy tables while leaving active and business tables intact" in {
      val dbName = "v4_reclaim_" + UUID.randomUUID().toString.replace("-", "")
      val open   = h2Open(dbName)
      val c      = open()
      try {
        val st = c.createStatement()
        try {
          st.executeUpdate("CREATE TABLE pekko_cdc_worker_v1(id INT PRIMARY KEY)")
          st.executeUpdate("CREATE TABLE pekko_capture_ack_pages_v1(id INT PRIMARY KEY)")
          st.executeUpdate("CREATE TABLE pekko_cdc_tasks_v1(id INT PRIMARY KEY)")
          st.executeUpdate("CREATE TABLE business_orders(id INT PRIMARY KEY)")
        } finally st.close()
      } finally c.close()

      val dropped = CdcLegacySchemaReclaimer.reclaimRetiredTables(open)
      dropped.toSet shouldBe Set("pekko_cdc_worker_v1", "pekko_capture_ack_pages_v1")

      val verifyConn = open()
      try {
        val rs   = verifyConn.getMetaData.getTables(verifyConn.getCatalog, null, "%", Array("TABLE"))
        val kept = Iterator.continually(rs).takeWhile(_.next()).map(_.getString("TABLE_NAME").toLowerCase).toSet
        rs.close()
        kept should contain("pekko_cdc_tasks_v1")
        kept should contain("business_orders")
        kept should not contain "pekko_cdc_worker_v1"
      } finally verifyConn.close()
    }
  }

  "V4-8 Hot-path canonical JSON, SHA-256 HexFormat, and lifecycle leak guards" should {
    "produce byte-for-byte identical canonical JSON and SHA-256 digests without per-row AST roundtrips" in {
      val sample = "pekko-cdc:\"quote\"\\slash\nutf8-café-λ-🙂"
      val legacyHex = java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(sample.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        .map(b => f"${b & 0xFF}%02x")
        .mkString
      MySQLCdcGroup.hash(sample) shouldBe legacyHex

      val protocol = MySQLCdcGroupProtocol("sub-1", "gen-1", "uuid-1")
      val env = MySQLCdcEnvelope(
        1,
        CdcOperation.Create,
        JsObject("id" -> JsNumber(42)),
        None,
        Some(JsObject("id" -> JsNumber(42), "note" -> JsString("hello \"world\"\nline2"))),
        MySQLCdcSourcePosition(
          "cap-1",
          "db_1",
          "orders",
          snapshot = false,
          Some("mysql-bin.000003"),
          Some(8192L),
          Some(0),
          Some(1700000000000L)))
      val gid   = MySQLCdcGroup.id(protocol, env)
      val group = MySQLCdcGroup(gid, Vector("single.c" -> env))

      val legacyGroupJson = MySQLCdcGroup.canonical(
        JsObject(
          "version" -> JsNumber(1),
          "groupId" -> JsString(gid),
          "members" -> JsArray(
            Vector(
              JsObject(
                "eventId"  -> JsString(MySQLCdcGroup.eventId(gid, "single.c")),
                "role"     -> JsString("single.c"),
                "envelope" -> env.canonicalJson.parseJson)))))
      group.canonicalJson shouldBe legacyGroupJson
      MySQLCdcGroup.parse(group.canonicalJson, protocol) shouldBe group

      val rawIdentity       = """{"zKey":1,"aKey":"val","nested":{"b":2,"a":1}}"""
      val targetTable       = "target_orders_v1"
      val canonicalIdentity = MySQLCdcGroup.canonical(rawIdentity.parseJson)
      val fastEvidence = cn.xuyinyin.magic.cdc.worker.sink.mysql.MySQLCdcApplyEngine
        .groupEvidenceCanonical(group.canonicalJson, canonicalIdentity, JsString(targetTable).compactPrint)
      val legacyEvidence = MySQLCdcGroup.canonical(
        JsObject(
          "identity"    -> rawIdentity.parseJson,
          "targetTable" -> JsString(targetTable),
          "group"       -> group.canonicalJson.parseJson))
      fastEvidence shouldBe legacyEvidence
    }

    "track unconfirmed closes via ConnectionCloseTracker without dynamic Proxy reflection" in {
      val tracker = new cn.xuyinyin.magic.cdc.worker.sink.mysql.MySQLCdcApplyEngine.ConnectionCloseTracker
      tracker.hasUnconfirmedClose shouldBe false
      tracker.openCount.incrementAndGet()
      tracker.hasUnconfirmedClose shouldBe true
      tracker.closeCount.incrementAndGet()
      tracker.hasUnconfirmedClose shouldBe false
      tracker.closeError.set(new java.sql.SQLException("close failed"))
      tracker.hasUnconfirmedClose shouldBe true
    }

    "invoke TableCdcGraph onClosed callback exactly once when stream completes or stops" in {
      import org.apache.pekko.Done
      import org.apache.pekko.stream.scaladsl.Source
      import cn.xuyinyin.magic.cdc.model.CdcCapturedBatch
      import scala.concurrent.Await
      import scala.concurrent.duration._

      val closedCount = new java.util.concurrent.atomic.AtomicInteger(0)
      val dummyCapture = new TableGraphCapture {
        override def tableSource(
            subId: String,
            nodeId: String,
            execId: String,
            after: Long,
            seq: Long,
            batchSize: Int,
            consumerId: String
          )(implicit ec: scala.concurrent.ExecutionContext) = Source.empty[CdcCapturedBatch]
        override def acknowledgeTableBatch(
            subId: String,
            nodeId: String,
            consumerId: String,
            batch: CdcCapturedBatch,
            rev: Long
          )(implicit ec: scala.concurrent.ExecutionContext) = Future.successful(Done)
      }
      val dummySink = new TableGraphSink {
        override def commit(
            subId: String,
            execId: String,
            batch: CdcCapturedBatch
          )(implicit ec: scala.concurrent.ExecutionContext) =
          Future.failed(new UnsupportedOperationException)
      }
      val dummyJournal = new TableGraphJournal {
        override def persist(checkpoint: BatchCheckpoint)(implicit ec: scala.concurrent.ExecutionContext) =
          Future.successful(1L)
        override def latest = None
      }

      val graph = new TableCdcGraph(
        dummyCapture,
        TableGraphSettings("sub-1", "bootstrap", "exec-1", "a" * 64),
        dummySink,
        dummyJournal,
        onClosed = () => { closedCount.incrementAndGet(); () })(materializer, executor)
      val running = graph.materialize()
      Await.result(running.completion, 5.seconds) shouldBe Done
      Await.result(running.stop(), 5.seconds) shouldBe Done
      closedCount.get() shouldBe 1
    }
  }
}
