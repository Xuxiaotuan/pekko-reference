package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap.{BootstrapRowCodec, BootstrapSnapshot}
import cn.xuyinyin.magic.cdc.model._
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
    () => DriverManager.getConnection(s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "")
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
      ExecutionFailure.from(new IllegalArgumentException("SCHEMA_EVOLUTION_REJECTED: DROP_COLUMN_DISABLED:c1"), "ddl").code shouldBe
        ExecutionFailure.SchemaIncompatible
      ExecutionFailure.from(new IllegalArgumentException("requirement failed: target already belongs to another initialization"), "claim").code shouldBe
        ExecutionFailure.TargetConflict
      ExecutionFailure.from(new IllegalStateException("CAPTURE_STARTING"), "subscribe").code shouldBe
        ExecutionFailure.CaptureNotReady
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
          st.executeUpdate("INSERT INTO composite_orders VALUES ('t1', 100, DATE '2026-12-04', '{\"k\":1}', X'DEADBEEF')")
          st.executeUpdate("INSERT INTO composite_orders VALUES ('t1', 200, DATE '2026-12-05', '{\"k\":2}', X'CAFEBABE')")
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
        override def status: CdcPlatformStatus                                   = CdcPlatformStatus(true, "ACTIVE", None, 1, 4)
        override def captures(): Future[Vector[CdcCaptureView]]                  = Future.successful(Vector.empty)
        override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance]  = Future.successful(CdcTaskAcceptance(sampleTask, created = true))
        override def get(taskId: String): Future[Option[CdcTaskView]]            = Future.successful(Some(sampleTask))
        override def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage] = Future.successful(CdcTaskPage(Vector(sampleTask), None))
        override def cancel(taskId: String): Future[CdcTaskView]                 = Future.successful(sampleTask.copy(phase = "CANCELED"))
        override def resume(taskId: String): Future[CdcTaskView]                 = Future.successful(sampleTask.copy(phase = "QUEUED", retryCount = 0))
        override def phaseCounts(): Future[Map[String, Long]]                    = Future.successful(Map("STREAMING" -> 2L))
        override def reclaimLegacyTables(): Future[Vector[String]]               = Future.successful(Vector("pekko_cdc_worker_v1"))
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
}
