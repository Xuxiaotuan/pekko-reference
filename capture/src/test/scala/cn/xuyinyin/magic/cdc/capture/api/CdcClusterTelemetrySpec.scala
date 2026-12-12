package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.cluster.ddata.CdcNodeTelemetryActor
import cn.xuyinyin.magic.cdc.config.{
  CdcCaptureSettings,
  CdcPlatformLimits,
  CdcPlatformSettings,
  CdcTargetEndpointSettings,
  CdcTaskRequest,
  MySQLCdcSourceConfig,
  MySQLCdcStateConfig
}
import cn.xuyinyin.magic.cdc.control.{CdcClusterTelemetryStore, CdcTaskStore}
import cn.xuyinyin.magic.cdc.model.CdcMetrics

import java.sql.{Connection, DriverManager}
import java.util.UUID

import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import spray.json._

class CdcClusterTelemetrySpec extends AnyWordSpecLike with Matchers with ScalatestRouteTest {

  Class.forName("org.h2.Driver")
  override def testConfigSource: String = "pekko.actor.provider = local"

  private def newH2Env(): (() => Connection, CdcTaskStore, CdcClusterTelemetryStore) = {
    val dbName = "cdc_cluster_telemetry_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val open   = () => DriverManager.getConnection(url, "sa", "")
    val store  = new CdcTaskStore(open, CdcPlatformLimits())
    store.initialize()
    val telemetry = new CdcClusterTelemetryStore(open)
    telemetry.initialize()
    (open, store, telemetry)
  }

  private def samplePlatformSettings(): CdcPlatformSettings = {
    val srcCfg = MySQLCdcSourceConfig(
      connectorId = "primary",
      host = "127.0.0.1",
      port = 3306,
      database = "shop",
      table = "orders",
      username = "cdc_src",
      password = "secret",
      serverId = 18501L,
      maxBatchSize = 1000,
      pollIntervalMillis = 100,
      groupProtocol = None
    )
    val stateCfg = MySQLCdcStateConfig(
      jdbcUrl = "jdbc:mysql://127.0.0.1:3307/cdc_state",
      username = "cdc_ctl",
      password = "secret",
      offsetTable = "capture_offsets",
      historyTable = "capture_history",
      offsetFlushIntervalMillis = 1000
    )
    val sdkCfg = MySQLCdcStateConfig(
      jdbcUrl = "jdbc:mysql://127.0.0.1:3307/cdc_state",
      username = "cdc_sdk",
      password = "secret",
      offsetTable = "capture_offsets",
      historyTable = "capture_history",
      offsetFlushIntervalMillis = 1000
    )
    val cap = CdcCaptureSettings(
      id = "primary",
      source = srcCfg,
      sdkState = sdkCfg,
      controlState = stateCfg,
      sourceLineage = "11111111-1111-1111-1111-111111111111",
      stateLineage = "22222222-2222-2222-2222-222222222222",
      maxLogBytes = 512L * 1024 * 1024
    )
    CdcPlatformSettings(Vector(cap), CdcPlatformLimits(), runtimeRole = "capture")
  }

  "CdcClusterTelemetryStore and CdcCaptureControlService" should {

    "show streaming tasks as waiting when their capture owner lease expires" in {
      val (open, taskStore, telemetry) = newH2Env()
      val request = CdcTaskRequest("lease-test", "primary", "orders", "g1", "orders_mirror")
      val now = System.currentTimeMillis()
      taskStore.submit(request, now)
      taskStore.updatePhase(request.taskId, "STREAMING", "HEALTHY", None, now)
      val conn = open()
      try {
        val statement = conn.createStatement()
        try {
          statement.executeUpdate(
            "INSERT INTO pekko_cdc_capture_owner_v1(capture_id,source_lineage,owner_attempt,owner_epoch,incarnation,state,updated_at,lease_expires_at) " +
              s"VALUES('primary','lineage','owner',1,'inc','ACTIVE',$now,${now + 60000L})")
          val service = new CdcCaptureControlService(
            settings = samplePlatformSettings(),
            store = taskStore,
            telemetryStore = telemetry,
            openSourceForCapture = _ => open()
          )(system.dispatcher)
          val route = new CdcTaskRoutes(Some(service))(system.dispatcher).routes
          val path = s"/api/v1/cdc-tasks/${request.taskId}"
          try {
            Get(path) ~> route ~> check {
              responseAs[String].parseJson.asJsObject.fields("runtimeHealth") shouldBe JsString("HEALTHY")
            }
            statement.executeUpdate("UPDATE pekko_cdc_capture_owner_v1 SET lease_expires_at=1")
            Get(path) ~> route ~> check {
              val fields = responseAs[String].parseJson.asJsObject.fields
              fields("runtimeHealth") shouldBe JsString("WAITING")
              fields("phase") shouldBe JsString("STREAMING")
            }
            Get("/api/v1/cdc-tasks") ~> route ~> check {
              val items = responseAs[String].parseJson.asJsObject.fields("items").asInstanceOf[JsArray].elements
              items.head.asJsObject.fields("runtimeHealth") shouldBe JsString("WAITING")
            }
            Get("/api/v1/cdc-topology") ~> route ~> check {
              val placements = responseAs[String].parseJson.asJsObject.fields("tablePlacements")
              val placement = placements.asInstanceOf[JsArray].elements.head.asJsObject.fields
              placement("runtimeHealth") shouldBe JsString("WAITING")
              placement("captureNode") shouldBe JsNull
            }
          } finally service.close()
        } finally statement.close()
      } finally conn.close()
    }

    "return an incomplete checksum verdict over the HTTP route when independent scans match" in {
      val (open, taskStore, telemetry) = newH2Env()
      val conn = open()
      val url = try {
        val stmt = conn.createStatement()
        try {
          stmt.execute("CREATE TABLE orders(id BIGINT PRIMARY KEY)")
          stmt.execute("CREATE TABLE orders_mirror(id BIGINT PRIMARY KEY)")
          stmt.execute("INSERT INTO orders VALUES (1)")
          stmt.execute("INSERT INTO orders_mirror VALUES (1)")
        } finally stmt.close()
        conn.getMetaData.getURL
      } finally conn.close()

      val target = CdcTargetEndpointSettings("diagnostic", "mysql", url, "sa", "")
      val request = CdcTaskRequest("checksum-test", "primary", "orders", "g1", "orders_mirror", Some(target.id))
      taskStore.submit(request, System.currentTimeMillis())
      val service = new CdcCaptureControlService(
        settings = samplePlatformSettings().copy(targets = Vector(target)),
        store = taskStore,
        telemetryStore = telemetry,
        openSourceForCapture = _ => open()
      )(system.dispatcher)
      try {
        Post("/api/v1/cdc-tasks/" + request.taskId + "/verify") ~>
        new CdcTaskRoutes(Some(service))(system.dispatcher).routes ~> check {
          status shouldBe StatusCodes.OK
          val payload = responseAs[String].parseJson.asJsObject.fields
          payload("taskId") shouldBe JsString(request.taskId)
          payload("status") shouldBe JsString("evidence_incomplete")
          payload("consistent") shouldBe JsNull
          payload("sourceRowsScanned") shouldBe JsNumber(1)
          payload("targetRowsScanned") shouldBe JsNumber(1)
          payload("sourceDigestHex") shouldBe payload("targetDigestHex")
        }
      } finally service.close()
    }

    "aggregate heartbeats across Capture Masters and Worker TaskManagers, expire stale pods, and surface L ledgers" in {
      val (open, taskStore, telemetry) = newH2Env()

      // Seed authoritative pekko_capture_readers & pekko_cdc_capture_owner_v1 rows
      val conn = open()
      try {
        val st = conn.createStatement()
        try {
          st.executeUpdate("""CREATE TABLE IF NOT EXISTS pekko_capture_readers(
                             |  capture_id VARCHAR(64) PRIMARY KEY,
                             |  lineage    VARCHAR(255) NOT NULL,
                             |  next_seq   BIGINT NOT NULL,
                             |  used_bytes BIGINT NOT NULL,
                             |  frontier   LONGTEXT NULL
                             |)""".stripMargin)
          st.executeUpdate(
            "INSERT INTO pekko_capture_readers(capture_id, lineage, next_seq, used_bytes, frontier) " +
              "VALUES('primary', 'lin-1', 4200, 16777216, NULL)")
          st.executeUpdate(
            "INSERT INTO pekko_cdc_capture_owner_v1(capture_id, source_lineage, owner_attempt, owner_epoch, incarnation, state, updated_at, lease_expires_at) " +
              s"VALUES('primary', 'lin-1', 'capture-pod-0', 7, 'inc-7', 'ACTIVE', 10000, ${System.currentTimeMillis() + 60000L})")
        } finally st.close()
      } finally conn.close()

      val now = System.currentTimeMillis()
      def emitPulse(
          nodeId: String,
          role: String,
          address: String,
          ts: Long,
          activeEntities: Int,
          snap: CdcMetrics.NodeCounterSnapshot): Unit =
        telemetry.upsertHeartbeat(
          CdcNodeTelemetryActor.sampleHeartbeat(
            nodeId = nodeId,
            role = role,
            address = address,
            startedAt = now - 60000L,
            nowMillis = ts,
            activeEntitiesFn = () => activeEntities,
            hostedShardsFn = () => activeEntities,
            activeEntityIdsFn = () => Vector.empty,
            incarnationFn = () => "",
            countersFn = () => snap
          )
        )

      // 30s old -> must be excluded from active window!
      emitPulse(
        "worker-dead-9",
        "worker",
        "10.0.0.99:2551",
        now - 30000L,
        99,
        CdcMetrics.NodeCounterSnapshot(999999L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 99, 0L))

      emitPulse(
        "capture-pod-0",
        "capture",
        "10.0.0.11:2551",
        now,
        1,
        CdcMetrics.NodeCounterSnapshot(
          rowsAppliedTotal = 0L,
          snapshotRowsTotal = 0L,
          directPushBatchesTotal = 0L,
          logPollBatchesTotal = 0L,
          journalWritesCoalesced = 0L,
          transientRetriesTotal = 0L,
          onlineDdlEvolutionsTotal = 0L,
          quotaEvictionsTotal = 0L,
          partitionsDroppedTotal = 14L,
          controlFramesArchivedTotal = 3L,
          workerActiveEntities = 0,
          sinkCommitCount = 0L
        ))

      emitPulse(
        "worker-pod-0",
        "worker",
        "10.0.0.21:2551",
        now,
        12,
        CdcMetrics.NodeCounterSnapshot(
          rowsAppliedTotal = 15000L,
          snapshotRowsTotal = 50000L,
          directPushBatchesTotal = 900L,
          logPollBatchesTotal = 100L,
          journalWritesCoalesced = 720L,
          transientRetriesTotal = 1L,
          onlineDdlEvolutionsTotal = 2L,
          quotaEvictionsTotal = 0L,
          partitionsDroppedTotal = 0L,
          controlFramesArchivedTotal = 0L,
          workerActiveEntities = 12,
          sinkCommitCount = 1000L
        ))

      emitPulse(
        "worker-pod-1",
        "worker",
        "10.0.0.22:2551",
        now,
        8,
        CdcMetrics.NodeCounterSnapshot(
          rowsAppliedTotal = 10000L,
          snapshotRowsTotal = 30000L,
          directPushBatchesTotal = 700L,
          logPollBatchesTotal = 300L,
          journalWritesCoalesced = 600L,
          transientRetriesTotal = 2L,
          onlineDdlEvolutionsTotal = 1L,
          quotaEvictionsTotal = 0L,
          partitionsDroppedTotal = 0L,
          controlFramesArchivedTotal = 0L,
          workerActiveEntities = 8,
          sinkCommitCount = 800L
        ))

      // Seed upstream source H2 table for Master discoverTables & submitBatch
      val srcDbName = "cdc_master_src_" + UUID.randomUUID().toString.replace("-", "")
      val srcUrl    = s"jdbc:h2:mem:$srcDbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val initSrc   = DriverManager.getConnection(srcUrl, "sa", "")
      try {
        val st = initSrc.createStatement()
        try st.executeUpdate("CREATE TABLE orders (id BIGINT PRIMARY KEY, total DECIMAL(10,2))")
        finally st.close()
      } finally initSrc.close()

      val controlService = new CdcCaptureControlService(
        settings = samplePlatformSettings(),
        store = taskStore,
        telemetryStore = telemetry,
        openSourceForCapture = _ => DriverManager.getConnection(srcUrl, "sa", "")
      )(system.dispatcher)

      val route = new CdcTaskRoutes(Some(controlService))(system.dispatcher).routes

      // Submit batch via Capture Master
      val batchPayload = JsObject(
        "captureId"    -> JsString("primary"),
        "generation"   -> JsString("gen-1"),
        "tablePattern" -> JsString("^order.*$"),
        "targetSuffix" -> JsString("_mirror")
      )
      Post("/api/v1/cdc-tasks/batch", HttpEntity(ContentTypes.`application/json`, batchPayload.compactPrint)) ~>
      route ~> check {
        status shouldBe StatusCodes.Accepted
        responseAs[String].parseJson.asJsObject.fields("created") shouldBe JsNumber(1)
      }

      // Verify Capture Master reads cluster-wide ADMISSION_READY from pekko_cdc_capture_owner_v1
      Get("/api/v1/cdc-captures") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val items = responseAs[String].parseJson.asJsObject.fields("items").asInstanceOf[JsArray].elements
        items.head.asJsObject.fields("readiness") shouldBe JsString("ADMISSION_READY")
      }

      // Verify /api/v1/cdc-cluster returns summed multi-pod KPIs and excludes stale worker-dead-9
      Get("/api/v1/cdc-cluster") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val cl = responseAs[String].parseJson.asJsObject.fields
        cl("captureMastersActive") shouldBe JsNumber(1)
        cl("workerNodesActive") shouldBe JsNumber(2)
        cl("workerActiveEntities") shouldBe JsNumber(20) // 12 + 8
        cl("rowsAppliedTotal") shouldBe JsNumber(25000)  // 15000 + 10000
        cl("snapshotRowsTotal") shouldBe JsNumber(80000) // 50000 + 30000
        cl("directPushBatchesTotal") shouldBe JsNumber(1600)
        cl("logPollBatchesTotal") shouldBe JsNumber(400)
        cl("directPushHitRatio") shouldBe JsNumber(BigDecimal("0.8000"))
        cl("partitionsDroppedTotal") shouldBe JsNumber(14)
        cl("sinkCommitCount") shouldBe JsNumber(1800)
        val ledgers = cl("captureLedgers").asInstanceOf[JsArray].elements
        ledgers.head.asJsObject.fields("nextSeq") shouldBe JsNumber(4200)
        ledgers.head.asJsObject.fields("usedBytes") shouldBe JsNumber(16777216)
      }

      // Verify /api/v1/cdc-metrics ALSO reflects cluster-aggregated counters on Capture
      Get("/api/v1/cdc-metrics") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val mt = responseAs[String].parseJson.asJsObject.fields
        mt("rowsAppliedTotal") shouldBe JsNumber(25000)
        mt("workerActiveEntities") shouldBe JsNumber(20)
        mt("partitionsDroppedTotal") shouldBe JsNumber(14)
      }

      // Verify /metrics exports cluster-summed counters + per-node JVM/GC/thread gauges + L watermarks
      Get("/metrics") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val prom = responseAs[String]
        prom should include("cdc_rows_applied_total 25000")
        prom should include("pekko_cdc_node_heap_used_bytes")
        prom should include("pekko_cdc_node_threads_live")
        prom should include("pekko_cdc_capture_next_seq{capture=\"primary\"} 4200")
      }

      // Verify /api/v1/cdc-topology returns live Pekko Actor nodes, protocol edges, and shard placement
      Get("/api/v1/cdc-topology") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val topo = responseAs[String].parseJson.asJsObject.fields
        topo("actors").asInstanceOf[JsArray].elements.size should be >= 6
        topo("edges").asInstanceOf[JsArray].elements.size should be >= 6
        topo("tablePlacements").asInstanceOf[JsArray].elements.size shouldBe 1
      }

      // Verify /api/v1/cdc-config returns categorized runtime parameters with redacted credentials
      Get("/api/v1/cdc-config") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val raw = responseAs[String]
        raw should include("pekko-cluster")
        raw should include("********")
        raw should not include "secret"
      }

      // Clean node shutdown immediately removes worker-pod-1 from cluster summary
      telemetry.removeNode("worker-pod-1")
      Get("/api/v1/cdc-cluster") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val cl = responseAs[String].parseJson.asJsObject.fields
        cl("workerNodesActive") shouldBe JsNumber(1)
        cl("workerActiveEntities") shouldBe JsNumber(12)
        cl("rowsAppliedTotal") shouldBe JsNumber(15000)
      }
    }
  }

  "Capture heartbeat" should {
    "dispatch a heartbeat while all four fallback domain threads are blocked" in {
      import cn.xuyinyin.magic.cdc.capture.runtime.CdcCaptureRuntime
      import cn.xuyinyin.magic.cdc.cluster.CdcRuntimeLeaseStore
      import java.util.concurrent.{CountDownLatch, TimeUnit}
      import scala.concurrent.{Await, ExecutionContext}
      import scala.concurrent.duration._

      val runtime = new CdcCaptureRuntime(
        samplePlatformSettings(),
        new CdcRuntimeLeaseStore(() => fail("an inactive domain must not renew")))(ExecutionContext.global)
      val busy = new CountDownLatch(4)
      val release = new CountDownLatch(1)
      try {
        (1 to 4).foreach { _ =>
          runtime.domainBlockingEc.execute(() => {
            busy.countDown()
            release.await()
          })
        }
        busy.await(5, TimeUnit.SECONDS) shouldBe true
        Await.result(runtime.tickDomainHeartbeatAsync("inactive"), 1500.millis) shouldBe false
      } finally {
        release.countDown()
        runtime.close()
      }
    }
  }
}
