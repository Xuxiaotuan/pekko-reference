package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.capture.CdcCaptureRuntimeMain
import cn.xuyinyin.magic.cdc.config.{
  CdcBatchTaskRequest,
  CdcBatchTaskResult,
  CdcCaptureView,
  CdcPlatformLimits,
  CdcPlatformStatus,
  CdcSourceTableInfo,
  CdcTaskAcceptance,
  CdcTaskPage,
  CdcTaskRequest,
  CdcTaskService,
  CdcTaskView
}
import cn.xuyinyin.magic.cdc.control.CdcTaskStore
import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  Committed,
  TableGraphCapture,
  TablePhase
}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import cn.xuyinyin.magic.cdc.worker.CdcRuntime

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.{ExecutionContext, Future}

import com.typesafe.config.ConfigFactory
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import org.apache.pekko.http.scaladsl.testkit.ScalatestRouteTest
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import spray.json._

class CdcBatchAndLifecycleSpec extends AnyWordSpecLike with Matchers with ScalatestRouteTest with BeforeAndAfterAll {

  Class.forName("org.h2.Driver")
  override def testConfigSource: String = "pekko.actor.provider = local"

  private val typedTestKit =
    ActorTestKit("cdc-lifecycle-spec", ConfigFactory.parseString("pekko.actor.provider = local"))

  override protected def afterAll(): Unit = {
    typedTestKit.shutdownTestKit()
    super.afterAll()
  }

  private def newH2Store(): (CdcTaskStore, () => Connection) = {
    val dbName = "cdc_lifecycle_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val open   = () => DriverManager.getConnection(url, "sa", "")
    val store  = new CdcTaskStore(open, CdcPlatformLimits())
    store.initialize()
    (store, open)
  }

  final private class StoreBackedRouteService(
      store: CdcTaskStore,
      catalog: Vector[CdcSourceTableInfo])
      extends CdcTaskService {

    override def status: CdcPlatformStatus = CdcPlatformStatus(enabled = true, "ACTIVE", None, 0, 4)

    override def captures(): Future[Vector[CdcCaptureView]] =
      Future.successful(Vector(CdcCaptureView("primary", "shop", "ADMISSION_READY", "HEALTHY", None)))

    override def discoverTables(captureId: String, pattern: Option[String]): Future[Vector[CdcSourceTableInfo]] = {
      val compiled = pattern.map(java.util.regex.Pattern.compile)
      Future.successful(catalog.filter(t => compiled.forall(_.matcher(t.table).matches())))
    }

    override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance] =
      Future.successful(store.submit(request, 1000L))

    override def submitBatch(request: CdcBatchTaskRequest): Future[CdcBatchTaskResult] = {
      request.validate()
      val byName = catalog.map(t => t.table -> t).toMap
      val regexMatched = request.tablePattern
        .map(p => java.util.regex.Pattern.compile(p))
        .map(re => catalog.filter(t => re.matcher(t.table).matches()).map(_.table))
        .getOrElse(Vector.empty)
      val selected               = (request.tables ++ regexMatched).distinct.sorted
      val (pkTables, nonPkNames) = selected.partition(n => byName.get(n).exists(_.hasPrimaryKey))
      val accepted = pkTables.map { tbl =>
        store.submit(
          CdcTaskRequest(
            requestId = request.requestIdFor(tbl),
            captureId = request.captureId,
            table = tbl,
            generation = request.generation,
            targetTable = request.targetTableFor(tbl)
          ),
          now = 1000L
        )
      }
      Future.successful(
        CdcBatchTaskResult(
          submitted = accepted.size,
          created = accepted.count(_.created),
          skippedNoPrimaryKey = nonPkNames,
          tasks = accepted
        ))
    }

    override def get(taskId: String): Future[Option[CdcTaskView]] =
      Future.successful(store.get(taskId))

    override def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage] =
      Future.successful(store.listAfter(after, limit))

    override def cancel(taskId: String): Future[CdcTaskView] =
      Future.successful(store.cancel(taskId, 2000L))

    override def pause(taskId: String, reason: Option[String]): Future[CdcTaskView] =
      Future.successful(store.pause(taskId, reason.getOrElse("Paused by operator"), 2000L))

    override def resume(taskId: String): Future[CdcTaskView] =
      Future.successful(store.resume(taskId, 3000L))

    override def resync(taskId: String, nextGeneration: Option[String]): Future[CdcTaskAcceptance] =
      Future.successful(store.resync(taskId, nextGeneration, 4000L)._2)
  }

  "Master batch onboarding and headless Worker TableActor lifecycle" should {

    "reject disabled Worker runtime configurations before opening resources" in {
      intercept[IllegalArgumentException](CdcRuntime.start(ConfigFactory.empty()))
    }

    "discover upstream tables, batch-onboard PK tables idempotently, and skip non-PK tables" in {
      val (store, _) = newH2Store()
      val catalog = Vector(
        CdcSourceTableInfo("audit_logs_no_pk", Vector.empty, 5000L),
        CdcSourceTableInfo("order_items", Vector("order_id", "item_seq"), 12000L),
        CdcSourceTableInfo("orders", Vector("id"), 3000L),
        CdcSourceTableInfo("users", Vector("id"), 800L)
      )
      val service = new StoreBackedRouteService(store, catalog)
      val route   = CdcCaptureRuntimeMain.routes(service)(system.dispatcher)

      Get("/api/v1/cdc-captures/primary/tables?pattern=%5Eorder.*") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val obj = responseAs[String].parseJson.asJsObject.fields
        obj("count") shouldBe JsNumber(2)
      }

      val batchBody = JsObject(
        "captureId"    -> JsString("primary"),
        "generation"   -> JsString("gen-1"),
        "tablePattern" -> JsString("^(order.*|audit_.*)$"),
        "targetSuffix" -> JsString("_mirror")
      )

      Post(
        "/api/v1/cdc-tasks/batch",
        HttpEntity(ContentTypes.`application/json`, batchBody.compactPrint)) ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        val fields = responseAs[String].parseJson.asJsObject.fields
        fields("submitted") shouldBe JsNumber(2)
        fields("created") shouldBe JsNumber(2)
        fields("skippedNoPrimaryKey") shouldBe JsArray(JsString("audit_logs_no_pk"))
      }

      Post(
        "/api/v1/cdc-tasks/batch",
        HttpEntity(ContentTypes.`application/json`, batchBody.compactPrint)) ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        val fields = responseAs[String].parseJson.asJsObject.fields
        fields("submitted") shouldBe JsNumber(2)
        fields("created") shouldBe JsNumber(0)
      }
    }

    "drive pause -> resume -> resync transitions deterministically across store and Master REST routes" in {
      val (store, _) = newH2Store()
      val catalog    = Vector(CdcSourceTableInfo("orders", Vector("id"), 100L))
      val service    = new StoreBackedRouteService(store, catalog)
      val route      = CdcCaptureRuntimeMain.routes(service)(system.dispatcher)

      val accepted =
        store.submit(CdcTaskRequest("req-orders-gen-1", "primary", "orders", "gen-1", "orders_mirror"), 1000L)
      val taskId = accepted.task.taskId

      Post(
        s"/api/v1/cdc-tasks/$taskId/pause",
        HttpEntity(ContentTypes.`application/json`, """{"reason":"online index rebuild"}""")) ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        val f = responseAs[String].parseJson.asJsObject.fields
        f("phase") shouldBe JsString("PAUSED")
        f("failureCode") shouldBe JsString("OPERATOR_PAUSED")
        f("failureDetail") shouldBe JsString("online index rebuild")
      }

      Get("/api/v1/cdc-tasks?pageSize=100&phase=PAUSED") ~> route ~> check {
        status shouldBe StatusCodes.OK
        val items = responseAs[String].parseJson.asJsObject.fields("items").asInstanceOf[JsArray].elements
        items.size shouldBe 1
      }

      Post(s"/api/v1/cdc-tasks/$taskId/resume") ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        val f = responseAs[String].parseJson.asJsObject.fields
        f("phase") shouldBe JsString("QUEUED")
        f("failureCode") shouldBe JsNull
      }

      Post(s"/api/v1/cdc-tasks/$taskId/resync") ~> route ~> check {
        status shouldBe StatusCodes.Accepted
        val taskObj = responseAs[String].parseJson.asJsObject.fields("task").asJsObject.fields
        taskObj("generation") shouldBe JsString("gen-2")
        taskObj("table") shouldBe JsString("orders")
        taskObj("targetTable") shouldBe JsString("orders_mirror")
        taskObj("taskId") should not be JsString(taskId)
      }

      store.get(taskId).get.desiredState shouldBe "CANCELED"
      store.nextGenerationId("gen-1") shouldBe "gen-2"
      store.nextGenerationId("v9") shouldBe "v10"
      store.nextGenerationId("initial") shouldBe "initial-r2"
    }

    "drive TableActor via remote Master sharding wire commands (WakeStart / RemotePause / RemoteResume / RemoteStop)" in {
      val ec  = typedTestKit.system.executionContext
      val mat = SystemMaterializer(typedTestKit.system).materializer

      val snapshotRuns = new AtomicInteger(0)
      val recoverRuns  = new AtomicInteger(0)
      val latestRef    = new AtomicReference[Option[BatchCheckpoint]](None)

      val batch = CdcCapturedBatch(
        "node-1",
        "sub-1",
        0L,
        "b-0",
        CdcCaptureCursor("mysql.binlog.groups.v1", """{"sequence":10}""", """{"sequence":10}"""),
        Vector("""{"g":1}"""))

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
          Source.single(batch).concat(Source.maybe[CdcCapturedBatch])

        override def acknowledgeTableBatch(
            sub: String,
            node: String,
            consumer: String,
            b: CdcCapturedBatch,
            rev: Long
          )(implicit ec: ExecutionContext): Future[Done] =
          Future.successful(Done)
      }

      val sink = new SinkApplyEngine {
        override def commit(
            subscriptionId: String,
            executionId: String,
            b: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
          Future.successful(
            Committed(
              BatchCheckpoint(
                b.sourceNodeId,
                b.partitionId,
                b.batchSequence,
                b.batchId,
                b.cursor.toSourceCursor,
                1L,
                1L)))
      }

      val journal = new TableGraphJournal {
        override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
          latestRef.set(Some(checkpoint))
          Future.successful(1L)
        }
        override def latest: Option[BatchCheckpoint] = latestRef.get()
        override def recover(
            settings: TableGraphSettings
          )(implicit ec: ExecutionContext): Future[TableGraphSettings] = {
          recoverRuns.incrementAndGet()
          super.recover(settings)
        }
      }

      val settings   = TableGraphSettings("sub-1", "node-1", "exec-1", "b" * 64)
      val buildGraph = () => new TableCdcGraph(capture, settings, sink, journal)(mat, ec)

      val shardProbe =
        typedTestKit.createTestProbe[org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding.ShardCommand]()
      val actor = typedTestKit.spawn(
        TableActor.sharded(
          tableId = "t-1",
          shard = shardProbe.ref,
          graph = buildGraph,
          runSnapshot = Some(() => {
            snapshotRuns.incrementAndGet()
            Future.successful(Done)
          })
        ))

      val phaseProbe = typedTestKit.createTestProbe[TableActor.PhaseReply]()

      actor ! TableActor.WakeStart()
      phaseProbe.awaitAssert {
        actor ! TableActor.GetPhase(phaseProbe.ref)
        phaseProbe.receiveMessage() shouldBe TableActor.PhaseReply(TablePhase.Streaming, None)
      }
      snapshotRuns.get() shouldBe 1

      actor ! TableActor.RemotePause("master-maintenance")
      phaseProbe.awaitAssert {
        actor ! TableActor.GetPhase(phaseProbe.ref)
        phaseProbe.receiveMessage() shouldBe TableActor.PhaseReply(TablePhase.Paused, Some("master-maintenance"))
      }

      actor ! TableActor.RemoteResume()
      phaseProbe.awaitAssert {
        actor ! TableActor.GetPhase(phaseProbe.ref)
        phaseProbe.receiveMessage() shouldBe TableActor.PhaseReply(TablePhase.Streaming, None)
      }
      snapshotRuns.get() shouldBe 1
      recoverRuns.get() shouldBe 1

      actor ! TableActor.RemoteStop()
      phaseProbe.awaitAssert {
        actor ! TableActor.GetPhase(phaseProbe.ref)
        phaseProbe.receiveMessage() shouldBe TableActor.PhaseReply(TablePhase.Idle, None)
      }
    }
  }
}
