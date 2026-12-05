package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.config.{
  CdcBatchTaskRequest,
  CdcBatchTaskResult,
  CdcCaptureSettings,
  CdcCaptureView,
  CdcClusterSummary,
  CdcPlatformException,
  CdcPlatformSettings,
  CdcPlatformStatus,
  CdcSourceTableInfo,
  CdcTaskAcceptance,
  CdcTaskPage,
  CdcTaskRequest,
  CdcTaskService,
  CdcTaskView
}
import cn.xuyinyin.magic.cdc.control.{
  CdcClusterTelemetryStore,
  CdcLegacySchemaReclaimer,
  CdcSourceCatalogDiscovery,
  CdcTaskStore
}

import java.sql.Connection
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

import com.typesafe.config.Config
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.slf4j.LoggerFactory
import spray.json._

/**
 * Control-Plane service hosted on `pekko-cdc-capture`.
 *
 * Coordinates:
 *   - Durable task catalog mutations (`CdcTaskStore`) and upstream table discovery (`CdcSourceCatalogDiscovery`).
 *   - Artery TCP sharding control dispatch (`WakeStart`, `RemotePause`, `RemoteResume`, `RemoteStop`)
 *     to `pekko-cdc-worker` nodes (`TablePushProtocol.TypeKey`, `role = "worker"`).
 *   - Delegates live Pekko Actor topology & `InspectActor` introspection to [[CdcTopologyInspector]]
 *     and credential-redacted configuration rendering to [[CdcRuntimeConfigView]].
 */
final class CdcCaptureControlService(
    settings: CdcPlatformSettings,
    val store: CdcTaskStore,
    val telemetryStore: CdcClusterTelemetryStore,
    openSourceForCapture: CdcCaptureSettings => Connection,
    shardingSystemOpt: Option[ActorSystem[_]] = None,
    failedCapturesFn: () => Map[String, Throwable] = () => Map.empty,
    runtimeConfigOpt: Option[Config] = None
  )(implicit ec: ExecutionContext)
    extends CdcTaskService with AutoCloseable {

  private val logger                   = LoggerFactory.getLogger(getClass)
  private val captureMaxBytes          = settings.captures.map(c => c.id -> c.maxLogBytes).toMap
  @volatile private var stopping       = false
  @volatile private var cachedActiveHw = 0

  private def numberOfShards: Int =
    runtimeConfigOpt
      .filter(_.hasPath("pekko.cluster.sharding.number-of-shards"))
      .map(c => math.max(1, c.getInt("pekko.cluster.sharding.number-of-shards")))
      .getOrElse(100)

  private def systemName: String =
    shardingSystemOpt
      .map(_.name)
      .orElse(
        runtimeConfigOpt
          .filter(_.hasPath("pekko.pekko-sys"))
          .map(_.getString("pekko.pekko-sys")))
      .getOrElse("pekko-cluster-system-prod")

  private val topologyInspector = new CdcTopologyInspector(
    settings = settings,
    store = store,
    telemetryStore = telemetryStore,
    captureMaxBytes = captureMaxBytes,
    shardingSystemOpt = shardingSystemOpt,
    systemNameFn = () => systemName,
    numberOfShardsFn = () => numberOfShards
  )

  private def sendToWorkerEntity(taskId: String, cmd: TablePushProtocol.Command): Unit =
    shardingSystemOpt.foreach { sys =>
      try {
        ClusterSharding(sys).entityRefFor(TablePushProtocol.TypeKey, taskId) ! cmd
      } catch {
        case NonFatal(e) =>
          logger.debug(
            "Deferred sharding command {} for taskId={} (worker reconciler fallback active): {}",
            cmd.getClass.getSimpleName,
            taskId,
            e.getMessage)
      }
    }

  private def dispatchWakeWhenReady(taskId: String, attempt: Int): Unit =
    if (!stopping && shardingSystemOpt.isDefined) {
      try {
        store.get(taskId) match {
          case Some(view) if view.desiredState == "RUNNING" && view.phase != "CANCELED" && view.phase != "PAUSED" =>
            if (view.phase != "QUEUED" || view.captureReadiness == "CAPTURE_READY") {
              sendToWorkerEntity(taskId, TablePushProtocol.WakeStart())
            } else if (attempt < 60) {
              shardingSystemOpt.foreach { sys =>
                sys.scheduler.scheduleOnce(1.second, () => dispatchWakeWhenReady(taskId, attempt + 1))(ec)
              }
            }
          case _ => ()
        }
      } catch {
        case NonFatal(_) => ()
      }
    }

  override def status: CdcPlatformStatus = {
    val failed = failedCapturesFn()
    val state =
      if (stopping) "STOPPING"
      else if (failed.nonEmpty) "DEGRADED"
      else "ACTIVE"
    val reasonOpt = failed.headOption.map { case (cid, err) => s"capture $cid failed: ${err.getMessage}" }
    CdcPlatformStatus(
      enabled = true,
      ownerState = state,
      reason = reasonOpt,
      activeSteps = cachedActiveHw,
      maxActiveSteps = settings.limits.snapshotSteps + settings.limits.tailSteps
    )
  }

  override def captures(): Future[Vector[CdcCaptureView]] = Future {
    val summary     = telemetryStore.aggregate(System.currentTimeMillis(), captureMaxBytes)
    val ledgerByCap = summary.captureLedgers.map(l => l.captureId -> l).toMap
    val failed      = failedCapturesFn()
    settings.captures.map { c =>
      failed.get(c.id) match {
        case Some(err) =>
          CdcCaptureView(
            captureId = c.id,
            database = c.source.database,
            readiness = "FAILED",
            runtimeHealth = "FAILED",
            reason = Option(err.getMessage))
        case None =>
          val ledgerOpt = ledgerByCap.get(c.id)
          val active    = ledgerOpt.flatMap(_.ownerState).contains("ACTIVE")
          CdcCaptureView(
            captureId = c.id,
            database = c.source.database,
            readiness = if (active) "ADMISSION_READY" else ledgerOpt.flatMap(_.ownerState).getOrElse("STARTING"),
            runtimeHealth = if (active) "HEALTHY" else "WAITING",
            reason = None
          )
      }
    }
  }

  override def clusterSummary(): Future[Option[CdcClusterSummary]] = Future {
    val counts  = store.counts
    val summary = telemetryStore.aggregate(System.currentTimeMillis(), captureMaxBytes, counts)
    cachedActiveHw = summary.workerActiveEntities
    Some(summary)
  }

  override def topologyJson(): Future[JsObject] =
    topologyInspector.topologyJson()

  override def configJson(): Future[JsObject] = Future {
    CdcRuntimeConfigView.render(settings, runtimeConfigOpt, systemName, numberOfShards)
  }

  override def taskActorDetailJson(taskId: String): Future[JsObject] =
    topologyInspector.taskActorDetailJson(taskId)

  override def discoverTables(captureId: String, pattern: Option[String]): Future[Vector[CdcSourceTableInfo]] = Future {
    if (captureId == null || !captureId.matches("[A-Za-z0-9_-]{1,64}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    val cap =
      settings.captures.find(_.id == captureId).getOrElse(throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
    CdcSourceCatalogDiscovery.discover(() => openSourceForCapture(cap), pattern)
  }

  override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance] = Future {
    request.validate()
    if (!settings.captures.exists(_.id == request.captureId))
      throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED")
    request.targetId.foreach(settings.target)
    val acceptance = store.submit(request, System.currentTimeMillis())
    dispatchWakeWhenReady(acceptance.task.taskId, 0)
    acceptance
  }

  override def submitBatch(request: CdcBatchTaskRequest): Future[CdcBatchTaskResult] = {
    try {
      request.validate()
      if (!settings.captures.exists(_.id == request.captureId))
        throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED")
      request.targetId.foreach(settings.target)
    } catch { case e: Throwable => return Future.failed(e) }

    discoverTables(request.captureId, None).map { catalogTables =>
      val byName        = catalogTables.map(t => t.table -> t).toMap
      val compiledRegex = request.tablePattern.map(java.util.regex.Pattern.compile)
      val regexMatched = compiledRegex
        .map(re => catalogTables.filter(t => re.matcher(t.table).matches()).map(_.table))
        .getOrElse(Vector.empty)

      val unknownExplicit = request.tables.filterNot(byName.contains)
      if (unknownExplicit.nonEmpty) {
        throw new CdcPlatformException("INVALID_DEFINITION")
      }

      val selectedNames           = (request.tables ++ regexMatched).distinct.sorted
      val (pkTables, nonPkTables) = selectedNames.partition(name => byName.get(name).exists(_.hasPrimaryKey))
      val now                     = System.currentTimeMillis()
      val acceptances = pkTables.map { srcTable =>
        val singleReq = CdcTaskRequest(
          requestId = request.requestIdFor(srcTable),
          captureId = request.captureId,
          table = srcTable,
          generation = request.generation,
          targetTable = request.targetTableFor(srcTable),
          targetId = request.targetId
        )
        val acc = store.submit(singleReq, now)
        dispatchWakeWhenReady(acc.task.taskId, 0)
        acc
      }

      CdcBatchTaskResult(
        submitted = acceptances.size,
        created = acceptances.count(_.created),
        skippedNoPrimaryKey = nonPkTables,
        tasks = acceptances
      )
    }
  }

  override def get(taskId: String): Future[Option[CdcTaskView]] =
    Future(store.get(taskId))

  override def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage] =
    Future(store.listAfter(after, limit))

  override def cancel(taskId: String): Future[CdcTaskView] = Future {
    val view = store.cancel(taskId, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemoteStop())
    view
  }

  override def pause(taskId: String, reason: Option[String]): Future[CdcTaskView] = Future {
    val cleanReason = reason.map(_.trim).filter(_.nonEmpty).getOrElse("Paused by operator")
    val view        = store.pause(taskId, cleanReason, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemotePause(cleanReason))
    view
  }

  override def resume(taskId: String): Future[CdcTaskView] = Future {
    val view = store.resume(taskId, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemoteResume())
    view
  }

  override def resync(taskId: String, nextGeneration: Option[String]): Future[CdcTaskAcceptance] = Future {
    val (canceledView, acceptance) = store.resync(taskId, nextGeneration, System.currentTimeMillis())
    sendToWorkerEntity(canceledView.taskId, TablePushProtocol.RemoteStop())
    dispatchWakeWhenReady(acceptance.task.taskId, 0)
    acceptance
  }

  override def batchLifecycle(action: String, taskIds: Vector[String], reason: Option[String]): Future[JsObject] =
    Future {
      val cleanAction = Option(action).map(_.trim.toLowerCase).getOrElse("")
      if (!Set("resume", "pause", "cancel").contains(cleanAction))
        throw new CdcPlatformException("INVALID_DEFINITION")
      val uniqueIds = taskIds.map(_.trim).filter(_.nonEmpty).distinct.take(200)
      if (uniqueIds.isEmpty)
        throw new CdcPlatformException("INVALID_DEFINITION")

      val now       = System.currentTimeMillis()
      var succeeded = 0
      val errors    = Vector.newBuilder[JsObject]

      uniqueIds.foreach { tid =>
        try {
          cleanAction match {
            case "resume" =>
              store.resume(tid, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemoteResume())
              dispatchWakeWhenReady(tid, 0)
              succeeded += 1
            case "pause" =>
              val r = reason.map(_.trim).filter(_.nonEmpty).getOrElse("Batch paused by operator")
              store.pause(tid, r, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemotePause(r))
              succeeded += 1
            case "cancel" =>
              store.cancel(tid, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemoteStop())
              succeeded += 1
          }
        } catch {
          case NonFatal(e) =>
            errors += JsObject(
              "taskId" -> JsString(tid),
              "error"  -> JsString(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
            )
        }
      }

      val errVec = errors.result()
      JsObject(
        "action"    -> JsString(cleanAction),
        "requested" -> JsNumber(uniqueIds.size),
        "succeeded" -> JsNumber(succeeded),
        "failed"    -> JsNumber(errVec.size),
        "errors"    -> JsArray(errVec)
      )
    }

  override def phaseCounts(): Future[Map[String, Long]] =
    Future(store.counts)

  override def reclaimLegacyTables(): Future[Vector[String]] =
    Future(CdcLegacySchemaReclaimer.reclaimRetiredTables(store.open))

  override def close(): Unit =
    stopping = true
}
