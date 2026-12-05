package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.capture.CdcCaptureRuntimeMain
import cn.xuyinyin.magic.cdc.config.{
  CdcCaptureView,
  CdcPlatformStatus,
  CdcTaskAcceptance,
  CdcTaskPage,
  CdcTaskRequest,
  CdcTaskService,
  CdcTaskView
}

import scala.concurrent.Future

import com.typesafe.config.ConfigFactory
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import spray.json._

/** Verifies the Master standalone route assembly, loopback guard, and built-in `/ui`. */
class CdcStandaloneRoutesSpec extends AnyWordSpecLike with Matchers with ScalatestRouteTest {
  override def testConfigSource: String = "pekko.actor.provider = local"
  private val request                   = CdcTaskRequest("request-1", "capture-1", "orders", "g1", "target_orders")
  private val task = CdcTaskView(
    "task-1",
    request.requestId,
    request.captureId,
    request.table,
    request.generation,
    request.targetTable,
    "fingerprint",
    "RUNNING",
    1L,
    "QUEUED",
    0L,
    None,
    "STARTING",
    None,
    "UNKNOWN",
    "NOT_ALLOCATED",
    None,
    1L,
    None,
    true)

  final private class Service extends CdcTaskService {
    var submitted  = Vector.empty[CdcTaskRequest]
    var canceled   = Vector.empty[String]
    def status     = CdcPlatformStatus(true, "ACTIVE", None, 0, 2)
    def captures() = Future.successful(Vector(CdcCaptureView("capture-1", "shop", "STARTING", "UNKNOWN", None)))
    def submit(value: CdcTaskRequest) = { submitted :+= value; Future.successful(CdcTaskAcceptance(task, true)) }
    def get(id: String)               = Future.successful(Option.when(id == task.taskId)(task))
    def listAfter(after: Option[String], limit: Int) = Future.successful(CdcTaskPage(Vector(task), None))
    def cancel(id: String) = {
      canceled :+= id; Future.successful(task.copy(desiredState = "CANCELED", phase = "CANCELING"))
    }
    override def batchLifecycle(action: String, taskIds: Vector[String], reason: Option[String]) =
      Future.successful(
        JsObject(
          "action"    -> JsString(action),
          "requested" -> JsNumber(taskIds.size),
          "succeeded" -> JsNumber(taskIds.size),
          "failed"    -> JsNumber(0)))
  }

  "Standalone CDC Master routes" should {
    "require an explicit loopback management endpoint in standalone mode" in {
      CdcCaptureRuntimeMain.httpAddress(
        ConfigFactory.parseString("pekko.cdc-standalone.http.port=0")) shouldBe ("127.0.0.1" -> 0)
      intercept[IllegalArgumentException](CdcCaptureRuntimeMain.httpAddress(ConfigFactory.empty()))
      intercept[IllegalArgumentException](
        CdcCaptureRuntimeMain.httpAddress(
          ConfigFactory.parseString("pekko.cdc-standalone.http { host=0.0.0.0, port=8080 }")))
    }

    "expose CDC operations, cluster summary (/api/v1/cdc-cluster), and Master runtime Web UI (/ui)" in {
      val service = new Service
      val route   = CdcCaptureRuntimeMain.routes(service)(system.dispatcher)
      val body = JsObject(
        "requestId"   -> JsString(request.requestId),
        "captureId"   -> JsString(request.captureId),
        "table"       -> JsString(request.table),
        "generation"  -> JsString(request.generation),
        "targetTable" -> JsString(request.targetTable))
      Post("/api/v1/cdc-tasks", HttpEntity(ContentTypes.`application/json`, body.compactPrint)) ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        responseAs[String].parseJson.asJsObject.fields("task").asJsObject.fields("phase") shouldBe JsString("QUEUED")
      }
      Get("/api/v1/cdc-tasks/task-1") ~> route ~> check { status shouldBe StatusCodes.OK }
      Post("/api/v1/cdc-tasks/task-1/cancel") ~> route ~> check { status shouldBe StatusCodes.Accepted }
      service.submitted shouldBe Vector(request)
      service.canceled shouldBe Vector("task-1")
      Get("/api/v1/cdc-cluster") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val fields = responseAs[String].parseJson.asJsObject.fields
        fields should contain key "captureMastersActive"
        fields should contain key "workerNodesActive"
      }
      Get("/") ~> route ~> check {
        status shouldBe StatusCodes.Found
      }
      Get("/ui") ~> route ~> check {
        status shouldBe StatusCodes.OK
        responseAs[String] should include("Master Runtime UI")
        responseAs[String] should include("Layer 1")
      }
      val batchBody = JsObject("action" -> JsString("resume"), "taskIds" -> JsArray(JsString("task-1")))
      Post(
        "/api/v1/cdc-tasks/batch-action",
        HttpEntity(ContentTypes.`application/json`, batchBody.compactPrint)) ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        responseAs[String].parseJson.asJsObject.fields("succeeded") shouldBe JsNumber(1)
      }
      for (path <- Vector("/api/v1/workflows", "/api/v1/schedules")) {
        Get(path) ~> route ~> check { handled shouldBe false }
      }
    }
  }
}
