package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.config._
import cn.xuyinyin.magic.cdc.control.{CdcClusterTelemetryStore, CdcTaskStore}
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._
import spray.json.DefaultJsonProtocol._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.{CountDownLatch, TimeUnit}

final class CdcAsyncTaskBatchSpec extends AnyWordSpec with Matchers with ScalatestRouteTest with Eventually {
  override def testConfigSource: String = "pekko.actor.provider = local"

  private def openDatabase(): () => Connection = {
    val url = s"jdbc:h2:mem:${UUID.randomUUID()};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def execute(open: () => Connection, sql: String): Unit = {
    val c = open()
    try {
      val stmt = c.createStatement()
      try stmt.executeUpdate(sql)
      finally stmt.close()
    } finally c.close()
  }

  "Asynchronous batch onboarding" should {
    "roll back tasks and batch progress together when applying a slice fails" in {
      val store = new CdcTaskStore(openDatabase(), CdcPlatformLimits())
      store.initialize()
      val definition = CdcBatchTaskRequest("cap-shop", "g1", tables = Vector("orders_a", "orders_b"))
      def request(table: String): CdcTaskRequest =
        CdcTaskRequest(definition.requestIdFor(table), definition.captureId, table, definition.generation, table)

      val job = store.batches.enqueue(definition, "atomic", "fixture", 1000L, () => ())
      val discovery = store.batches.claim(1000L).get
      store.batches.freeze(discovery, definition.tables.map(_ -> true), 1001L)
      val claim = store.batches.claim(1002L).get

      intercept[IllegalStateException] {
        store.batches.applySlice(claim, 1003L, table => {
          if (table == "orders_b") throw new IllegalStateException("interrupted batch slice")
          request(table)
        })
      }
      store.listAfter(None, 10).items shouldBe empty
      val pending = store.batches.get(job.jobId, 0, 10).get
      pending.job.submitted shouldBe 0
      pending.items.map(_.state) shouldBe Vector("PENDING", "PENDING")

      store.batches.applySlice(claim, 1004L, request) should have size 2
      store.batches.get(job.jobId, 0, 10).get.job.created shouldBe 2
    }

    "resume a frozen job after lease expiry and reject writes from the previous claimant" in {
      val openControl = openDatabase()
      val limits = CdcPlatformLimits()
      val first = new CdcTaskStore(openControl, limits)
      first.initialize()
      val definition = CdcBatchTaskRequest("cap-shop", "g1", tablePattern = Some("orders_.*"))
      def request(table: String): CdcTaskRequest =
        CdcTaskRequest(definition.requestIdFor(table), definition.captureId, table, definition.generation, table)

      val queued = first.batches.enqueue(definition, "resume", "fixture", 1000L, () => ())
      val discovery = first.batches.claim(1000L).get
      first.batches.freeze(discovery, Vector("orders_a" -> true, "orders_b" -> true, "orders_c" -> false), 1010L)
      val interrupted = first.batches.claim(1011L).get
      val second = new CdcTaskStore(openControl, limits)
      second.batches.claim(1012L) shouldBe None
      val recovered = second.batches.claim(62000L).get
      recovered.state shouldBe "RUNNING"
      first.batches.applySlice(interrupted, 62001L, request) shouldBe empty

      second.submit(request("orders_a"), 62000L)
      second.submit(request("orders_b").copy(requestId = "manual-orders-b"), 62000L)
      second.batches.applySlice(recovered, 62001L, request) shouldBe Vector(request("orders_a").taskId)
      val finished = second.batches.get(queued.jobId, 0, 100).get
      finished.job.state shouldBe "COMPLETED_WITH_ERRORS"
      finished.job.submitted shouldBe 1
      finished.job.created shouldBe 0
      finished.job.failed shouldBe 1
      finished.items.map(_.state) shouldBe Vector("EXISTING", "FAILED", "SKIPPED_NO_PRIMARY_KEY")
      finished.items(1).failureCode shouldBe Some("CONFLICT")
      second.batches.claim(63000L) shouldBe None
    }

    "accept without waiting for discovery, identify retries, and page durable results after restart" in {
      val openControl = openDatabase()
      val openSource  = openDatabase()
      execute(openSource, "CREATE TABLE orders_a (id INT PRIMARY KEY)")
      execute(openSource, "CREATE TABLE orders_b (id INT NOT NULL)")
      val limits = CdcPlatformLimits()
      val store  = new CdcTaskStore(openControl, limits)
      store.initialize()
      val telemetry = new CdcClusterTelemetryStore(openControl)
      val sourceGate = new CountDownLatch(1)
      val settings   = CdcPlatformSettings(
        Vector(CdcCaptureSettings(
          id = "cap-shop",
          source = MySQLCdcSourceConfig("cap-shop", "127.0.0.1", 3306, "shop", "control", "u", "p", 1L, 128, 50),
          sdkState = MySQLCdcStateConfig("jdbc:mysql://127.0.0.1/state", "sdk_u", "p", "off", "hist", 1000),
          controlState = MySQLCdcStateConfig("jdbc:mysql://127.0.0.1/state", "control_u", "p", "off", "hist", 1000),
          sourceLineage = "11111111-1111-1111-1111-111111111111",
          stateLineage = "22222222-2222-2222-2222-222222222222"
        )),
        limits
      )
      val first = new CdcCaptureControlService(
        settings,
        store,
        telemetry,
        _ => {
          require(sourceGate.await(20, TimeUnit.SECONDS))
          openSource()
        }
      )
      val resource = "/api/v1/cdc-task-batches"
      val payload = """{"captureId":"cap-shop","generation":"g1","tablePattern":"orders_.*"}"""
      def post(body: String) =
        Post(resource, HttpEntity(ContentTypes.`application/json`, body)) ~> addHeader(RawHeader("Idempotency-Key", "batch-1"))

      val jobId = try {
        val route = new CdcTaskRoutes(Some(first)).routes
        val id = post(payload) ~> route ~> check {
          status shouldBe StatusCodes.Accepted
          responseAs[String].parseJson.asJsObject.fields("jobId").convertTo[String]
        }
        post(payload) ~> route ~> check {
          status shouldBe StatusCodes.Accepted
          responseAs[String].parseJson.asJsObject.fields("jobId") shouldBe JsString(id)
        }
        post(payload.replace("g1", "g2")) ~> route ~> check { status shouldBe StatusCodes.Conflict }
        sourceGate.countDown()
        eventually(timeout(scaled(org.scalatest.time.Span(12, org.scalatest.time.Seconds)))) {
          Get(s"$resource/$id") ~> route ~> check {
            responseAs[String].parseJson.asJsObject.fields("state") shouldBe JsString("COMPLETED")
          }
        }
        id
      } finally {
        sourceGate.countDown()
        first.close()
      }

      execute(openSource, "CREATE TABLE orders_new (id INT PRIMARY KEY)")
      val second = new CdcCaptureControlService(settings, new CdcTaskStore(openControl, limits), telemetry, _ => openSource())
      try {
        val route = new CdcTaskRoutes(Some(second)).routes
        Get(s"$resource/$jobId?pageSize=1") ~> route ~> check {
          status shouldBe StatusCodes.OK
          val result = responseAs[String].parseJson.asJsObject.fields
          result("state") shouldBe JsString("COMPLETED")
          result("selected") shouldBe JsNumber(2)
          result("created") shouldBe JsNumber(1)
          result("skippedNoPrimaryKey") shouldBe JsNumber(1)
          result("nextAfter") shouldBe JsNumber(1)
        }
        Get(s"$resource/$jobId?pageSize=1&after=1") ~> route ~> check {
          status shouldBe StatusCodes.OK
          val result = responseAs[String].parseJson.asJsObject.fields
          val items  = result("items").asInstanceOf[JsArray].elements
          items.map(_.asJsObject.fields("table")) shouldBe Vector(JsString("orders_b"))
          result("nextAfter") shouldBe JsNull
        }
        store.listAfter(None, 10).items.map(_.table) shouldBe Vector("orders_a")
        val legacyPayload = """{"captureId":"cap-shop","generation":"g-legacy","tables":["orders_a","orders_b"]}"""
        Post("/api/v1/cdc-tasks/batch", HttpEntity(ContentTypes.`application/json`, legacyPayload)) ~> route ~> check {
          status shouldBe StatusCodes.Accepted
          val result = responseAs[String].parseJson.asJsObject.fields
          result("submitted") shouldBe JsNumber(1)
          result("created") shouldBe JsNumber(1)
          result("skippedNoPrimaryKey") shouldBe JsArray(JsString("orders_b"))
          result("tasks").asInstanceOf[JsArray].elements should have size 1
        }
      } finally second.close()
    }
  }
}
