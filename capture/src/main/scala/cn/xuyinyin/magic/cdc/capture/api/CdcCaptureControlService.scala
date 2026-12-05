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
import cn.xuyinyin.magic.cdc.model.CdcLifecycleTypes.{BatchLifecycleAction, CaptureReadiness, DesiredState, TaskPhase}

import java.sql.Connection
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.util.control.NonFatal

import com.typesafe.config.Config
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.slf4j.LoggerFactory
import spray.json._

/**
 * Control-Plane service hosted on `pekko-cdc-capture`.
 *
 * Design invariants:
 *   - **Dedicated blocking pool (`controlBlockingEc`)**: all catalog, telemetry, and upstream metadata
 *     JDBC queries execute on a bounded daemon thread pool so HTTP `/ui` polling never starves Pekko's
 *     `default-dispatcher` ForkJoinPool.
 *   - **Strongly-typed lifecycle ADTs**: uses `DesiredState`, `TaskPhase`, `CaptureReadiness`, and
 *     `BatchLifecycleAction` ADTs rather than ad-hoc string matching.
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

  private val threadSeq = new AtomicInteger(1)
  private val controlBlockingPool = Executors.newFixedThreadPool(
    8,
    (r: Runnable) => {
      val t = new Thread(r, s"cdc-control-blocking-${threadSeq.getAndIncrement()}")
      t.setDaemon(true)
      t
    }
  )
  private val controlBlockingEc: ExecutionContext =
    ExecutionContext.fromExecutorService(controlBlockingPool)

  private def blockingFuture[A](thunk: => A): Future[A] =
    Future(blocking(thunk))(controlBlockingEc)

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
    numberOfShardsFn = () => numberOfShards,
    blockingEc = controlBlockingEc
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

  private def isEligibleToWake(view: CdcTaskView): Boolean = {
    val desired   = DesiredState.fromWire(view.desiredState)
    val phase     = TaskPhase.fromWire(view.phase)
    val readiness = CaptureReadiness.fromWire(view.captureReadiness)
    desired.contains(DesiredState.Running) &&
    !phase.contains(TaskPhase.Canceled) &&
    !phase.contains(TaskPhase.Paused) &&
    (!phase.contains(TaskPhase.Queued) || readiness == CaptureReadiness.Ready)
  }

  private def dispatchWakeWhenReady(taskId: String, attempt: Int): Unit =
    if (!stopping && shardingSystemOpt.isDefined) {
      blockingFuture(store.get(taskId)).foreach {
        case Some(view) if isEligibleToWake(view) =>
          sendToWorkerEntity(taskId, TablePushProtocol.WakeStart())
        case Some(view)
            if DesiredState.fromWire(view.desiredState).contains(DesiredState.Running) &&
              TaskPhase.fromWire(view.phase).contains(TaskPhase.Queued) && attempt < 60 =>
          shardingSystemOpt.foreach { sys =>
            sys.scheduler.scheduleOnce(1.second, () => dispatchWakeWhenReady(taskId, attempt + 1))(ec)
          }
        case _ => ()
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

  override def captures(): Future[Vector[CdcCaptureView]] = blockingFuture {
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

  override def clusterSummary(): Future[Option[CdcClusterSummary]] = blockingFuture {
    val counts  = store.counts
    val summary = telemetryStore.aggregate(System.currentTimeMillis(), captureMaxBytes, counts)
    cachedActiveHw = summary.workerActiveEntities
    Some(summary)
  }

  override def topologyJson(): Future[JsObject] =
    topologyInspector.topologyJson()

  override def configJson(): Future[JsObject] = blockingFuture {
    CdcRuntimeConfigView.render(settings, runtimeConfigOpt, systemName, numberOfShards)
  }

  override def taskActorDetailJson(taskId: String): Future[JsObject] =
    topologyInspector.taskActorDetailJson(taskId)

  override def discoverTables(captureId: String, pattern: Option[String]): Future[Vector[CdcSourceTableInfo]] =
    blockingFuture {
      if (captureId == null || !captureId.matches("[A-Za-z0-9_-]{1,64}"))
        throw new CdcPlatformException("INVALID_DEFINITION")
      val cap =
        settings.captures.find(_.id == captureId).getOrElse(throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
      CdcSourceCatalogDiscovery.discover(() => openSourceForCapture(cap), pattern)
    }

  override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance] = blockingFuture {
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
    } catch { case NonFatal(e) => return Future.failed(e) }

    discoverTables(request.captureId, None).flatMap { catalogTables =>
      blockingFuture {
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
  }

  override def get(taskId: String): Future[Option[CdcTaskView]] =
    blockingFuture(store.get(taskId))

  override def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage] =
    blockingFuture(store.listAfter(after, limit))

  override def cancel(taskId: String): Future[CdcTaskView] = blockingFuture {
    val view = store.cancel(taskId, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemoteStop())
    view
  }

  override def pause(taskId: String, reason: Option[String]): Future[CdcTaskView] = blockingFuture {
    val cleanReason = reason.map(_.trim).filter(_.nonEmpty).getOrElse("Paused by operator")
    val view        = store.pause(taskId, cleanReason, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemotePause(cleanReason))
    view
  }

  override def resume(taskId: String): Future[CdcTaskView] = blockingFuture {
    val view = store.resume(taskId, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemoteResume())
    view
  }

  override def resync(taskId: String, nextGeneration: Option[String]): Future[CdcTaskAcceptance] = blockingFuture {
    val (canceledView, acceptance) = store.resync(taskId, nextGeneration, System.currentTimeMillis())
    sendToWorkerEntity(canceledView.taskId, TablePushProtocol.RemoteStop())
    dispatchWakeWhenReady(acceptance.task.taskId, 0)
    acceptance
  }

  override def batchLifecycle(action: String, taskIds: Vector[String], reason: Option[String]): Future[JsObject] =
    blockingFuture {
      val parsedAction =
        BatchLifecycleAction.parse(action).getOrElse(throw new CdcPlatformException("INVALID_DEFINITION"))
      val uniqueIds = taskIds.map(_.trim).filter(_.nonEmpty).distinct.take(200)
      if (uniqueIds.isEmpty)
        throw new CdcPlatformException("INVALID_DEFINITION")

      val now       = System.currentTimeMillis()
      var succeeded = 0
      val errors    = Vector.newBuilder[BatchActionErrorDto]

      uniqueIds.foreach { tid =>
        try {
          parsedAction match {
            case BatchLifecycleAction.Resume =>
              store.resume(tid, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemoteResume())
              dispatchWakeWhenReady(tid, 0)
              succeeded += 1
            case BatchLifecycleAction.Pause =>
              val r = reason.map(_.trim).filter(_.nonEmpty).getOrElse("Batch paused by operator")
              store.pause(tid, r, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemotePause(r))
              succeeded += 1
            case BatchLifecycleAction.Cancel =>
              store.cancel(tid, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemoteStop())
              succeeded += 1
          }
        } catch {
          case NonFatal(e) =>
            errors += BatchActionErrorDto(
              taskId = tid,
              error = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
            )
        }
      }

      val errVec = errors.result()
      CdcApiJsonCodecs.batchActionResultFormat
        .write(
          BatchActionResultDto(
            action = parsedAction.wire,
            requested = uniqueIds.size,
            succeeded = succeeded,
            failed = errVec.size,
            errors = errVec
          ))
        .asJsObject
    }

  override def phaseCounts(): Future[Map[String, Long]] =
    blockingFuture(store.counts)

  override def reclaimLegacyTables(): Future[Vector[String]] =
    blockingFuture(CdcLegacySchemaReclaimer.reclaimRetiredTables(store.open))

  override def close(): Unit = {
    stopping = true
    controlBlockingPool.shutdown()
  }
}
