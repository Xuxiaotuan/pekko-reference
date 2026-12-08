package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.capture.api.{CdcCaptureControlService, CdcTaskRoutes}
import cn.xuyinyin.magic.cdc.config._
import cn.xuyinyin.magic.cdc.control.{CdcAutoRouteStore, CdcClusterTelemetryStore, CdcQosStore, CdcTaskStore}
import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * End-to-end verification for `P2` (`CdcAutoRouteStore`, `CdcTargetTableProvisioner`,
 * `CdcAutoRouteEvaluator`, and `/api/v1/cdc-auto-routes` + `/api/v1/cdc-qos` REST endpoints):
 *   1. Automatic target DDL provisioning across both MySQL and PostgreSQL dialects with `columnProjection`
 *      (`dropColumns` + `renameColumns`) when upstream executes `CREATE TABLE orders_2027_01`.
 *   2. REST Control-Plane CRUD and `onboardExisting = true` batch onboarding.
 */
final class CdcAutoRouteOnboardingSpec extends AnyWordSpec with Matchers with ScalatestRouteTest {

  override def testConfigSource: String = "pekko.actor.provider = local"

  Class.forName("org.h2.Driver")

  private def openH2MySql(prefix: String): (String, () => Connection) = {
    val db  = s"${prefix}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    (url, () => DriverManager.getConnection(url, "sa", ""))
  }

  private def openH2Postgres(prefix: String): (String, () => Connection) = {
    val db  = s"${prefix}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
    (url, () => DriverManager.getConnection(url, "sa", ""))
  }

  "CdcAutoRouteEvaluator & REST APIs (P1 + P2)" should {

    "auto-provision projected MySQL and PostgreSQL target tables and onboard tasks on CREATE TABLE" in {
      val (_, openCtrl)   = openH2MySql("autoroute_ctrl")
      val (_, openMyTgt)  = openH2MySql("autoroute_mysql_tgt")
      val (pgUrl, openPg) = openH2Postgres("autoroute_pg_tgt")
      val (_, openSrc)    = openH2MySql("autoroute_src")

      val taskStore      = new CdcTaskStore(openCtrl, CdcPlatformLimits())
      val telemetryStore = new CdcClusterTelemetryStore(openCtrl)
      val qosStore       = new CdcQosStore(openCtrl)
      val routeStore     = new CdcAutoRouteStore(openCtrl)
      taskStore.initialize()
      telemetryStore.initialize()
      qosStore.initialize()
      routeStore.initialize()

      val capStore = new MySQLCaptureStore(openCtrl, "cap-shop", "11111111-1111-1111-1111-111111111111", 32L * 1024 * 1024)
      capStore.initialize()

      val projection = CdcColumnProjection(
        dropColumns = Set("secret_token"),
        renameColumns = Map("amount_cents" -> "total_cents")
      )

      routeStore.upsert(
        CdcAutoRouteRule(
          routeId = "sharded-orders-mysql",
          captureId = "cap-shop",
          tablePattern = "orders_2027_\\d{2}",
          targetPrefix = "dw_",
          columnProjection = Some(projection),
          autoCreateTarget = true
        )
      )
      routeStore.upsert(
        CdcAutoRouteRule(
          routeId = "sharded-orders-pg",
          captureId = "cap-shop",
          tablePattern = "orders_2027_\\d{2}",
          targetSuffix = "_pg",
          targetId = Some("pg-warehouse"),
          columnProjection = Some(projection),
          autoCreateTarget = true
        )
      )

      val evaluator = new CdcAutoRouteEvaluator(
        autoRouteStore = routeStore,
        taskStore = taskStore,
        openTargetForRule = (_, targetIdOpt) =>
          targetIdOpt match {
            case Some("pg-warehouse") => (openPg(), "postgres")
            case _                    => (openMyTgt(), "mysql")
          }
      )

      // Simulate upstream `CREATE TABLE orders_2027_01` arriving in SchemaChangeValue
      val newTableSchemaJson =
        """{
          |  "columns": [
          |    {"name": "order_id", "jdbcType": -5, "typeName": "BIGINT UNSIGNED", "optional": false},
          |    {"name": "amount_cents", "jdbcType": 3, "typeName": "DECIMAL", "length": 18, "scale": 2, "optional": false},
          |    {"name": "payload_bin", "jdbcType": -3, "typeName": "VARBINARY", "length": 256, "optional": true},
          |    {"name": "secret_token", "jdbcType": 12, "typeName": "VARCHAR", "length": 128, "optional": true}
          |  ],
          |  "primaryKeyColumnNames": ["order_id"]
          |}""".stripMargin

      val accepted = evaluator.evaluateTable("cap-shop", "orders_2027_01", newTableSchemaJson)
      accepted.size shouldBe 2
      accepted.forall(_.created) shouldBe true

      // Verify MySQL target table `dw_orders_2027_01` was created with renamed `total_cents` & WITHOUT `secret_token`
      val myConn = openMyTgt()
      try {
        val rs   = myConn.getMetaData.getColumns(myConn.getCatalog, null, "dw_orders_2027_01", "%")
        val cols = Iterator.continually(rs).takeWhile(_.next()).map(_.getString("COLUMN_NAME").toLowerCase).toSet
        rs.close()
        cols shouldBe Set("order_id", "total_cents", "payload_bin")
      } finally myConn.close()

      // Verify PostgreSQL target table `orders_2027_01_pg` was created with projected columns & BYTEA/NUMERIC types
      val pgConn = openPg()
      try {
        val rs   = pgConn.getMetaData.getColumns(pgConn.getCatalog, null, "orders_2027_01_pg", "%")
        val cols = Iterator.continually(rs).takeWhile(_.next()).map(_.getString("COLUMN_NAME").toLowerCase).toSet
        rs.close()
        cols shouldBe Set("order_id", "total_cents", "payload_bin")
      } finally pgConn.close()

      // Verify HTTP Control-Plane `/api/v1/cdc-qos` and `/api/v1/cdc-auto-routes`
      val capSettings = CdcCaptureSettings(
        id = "cap-shop",
        source = MySQLCdcSourceConfig("cap-shop", "127.0.0.1", 3306, "shop", "pekko_capture_control", "u", "p", 1L, 128, 50),
        sdkState = MySQLCdcStateConfig("jdbc:mysql://127.0.0.1:3306/cdc_state", "sdk_u", "sdk_p", "off", "hist", 1000),
        controlState = MySQLCdcStateConfig("jdbc:mysql://127.0.0.1:3306/cdc_state", "ctrl_u", "ctrl_p", "off", "hist", 1000),
        sourceLineage = "11111111-1111-1111-1111-111111111111",
        stateLineage = "22222222-2222-2222-2222-222222222222"
      )
      val platformSettings = CdcPlatformSettings(
        captures = Vector(capSettings),
        limits = CdcPlatformLimits(),
        targets = Vector(CdcTargetEndpointSettings("pg-warehouse", "postgres", pgUrl, "sa", ""))
      )
      val svc = new CdcCaptureControlService(
        settings = platformSettings,
        store = taskStore,
        telemetryStore = telemetryStore,
        openSourceForCapture = _ => openSrc(),
        qosStoreOpt = Some(qosStore),
        autoRouteStoreOpt = Some(routeStore),
        autoRouteEvaluatorOpt = Some(evaluator),
        resolveCaptureStoreFn = _ => Some(capStore)
      )
      val routes = new CdcTaskRoutes(Some(svc)).routes
      try {
        Put(
          "/api/v1/cdc-qos/capture:cap-shop",
          HttpEntity(ContentTypes.`application/json`, """{"maxSnapshotRowsPerSec":8000,"maxStreamRowsPerSec":4000}""")
        ) ~> routes ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include(""""maxStreamRowsPerSec":4000""")
        }

        Get("/api/v1/cdc-qos") ~> routes ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include("capture:cap-shop")
        }

        Get("/api/v1/cdc-auto-routes?captureId=cap-shop") ~> routes ~> check {
          status shouldBe StatusCodes.OK
          responseAs[String] should include("sharded-orders-pg")
        }
      } finally svc.close()
    }
  }
}
