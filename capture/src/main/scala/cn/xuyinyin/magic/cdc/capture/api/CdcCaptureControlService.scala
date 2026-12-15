package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.capture.runtime.CdcAutoRouteEvaluator
import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.cluster.ddata.CdcQosStateCache
import cn.xuyinyin.magic.cdc.config.{
  CdcAutoRouteRule,
  CdcBatchTaskRequest,
  CdcBatchTaskResult,
  CdcCaptureSettings,
  CdcCaptureView,
  CdcClusterSummary,
  CdcPlatformException,
  CdcPlatformSettings,
  CdcPlatformStatus,
  CdcQosPolicy,
  CdcSourceTableInfo,
  CdcTaskAcceptance,
  CdcTaskBatchPage,
  CdcTaskBatchStatus,
  CdcTaskPage,
  CdcTaskRequest,
  CdcTaskService,
  CdcTaskView
}
import cn.xuyinyin.magic.cdc.control.{
  CdcAutoRouteStore,
  CdcClusterTelemetryStore,
  CdcQosStore,
  CdcSourceCatalogDiscovery,
  CdcTaskStore
}
import cn.xuyinyin.magic.cdc.model.CdcLifecycleTypes.{BatchLifecycleAction, DesiredState, TaskPhase}
import cn.xuyinyin.magic.cdc.verify.LiveXorHashVerifier
import cn.xuyinyin.magic.cdc.sharedlog.client.SharedLogCaptureClient
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.sharedlog.wal.PekkoWalPrimaryLog
import cn.xuyinyin.magic.cdc.jdbc.CdcJdbc

import java.sql.{Connection, DriverManager}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

import com.typesafe.config.Config
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}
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
    runtimeConfigOpt: Option[Config] = None,
    qosStoreOpt: Option[CdcQosStore] = None,
    qosCacheRefOpt: Option[ActorRef[CdcQosStateCache.Command]] = None,
    autoRouteStoreOpt: Option[CdcAutoRouteStore] = None,
    autoRouteEvaluatorOpt: Option[CdcAutoRouteEvaluator] = None,
    resolveCaptureStoreFn: String => Option[MySQLCaptureStore] = _ => None,
    openVerificationSource: Option[CdcCaptureSettings => Connection] = None,
    primaryWalByCapture: Map[String, PekkoWalPrimaryLog] = Map.empty
  )(implicit ec: ExecutionContext)
    extends CdcTaskService with AutoCloseable {

  private val logger                   = LoggerFactory.getLogger(getClass)
  private val captureMaxBytes          = settings.captures.map(c => c.id -> c.maxLogBytes).toMap
  @volatile private var stopping       = false
  @volatile private var cachedActiveHw = 0

  private val controlBlockingPool = new CdcControlExecutor("cdc-control-blocking", workers = 8, waiting = 32)
  private val controlBlockingEc = controlBlockingPool.executionContext

  private[capture] def acceptsControlRequests: Boolean = !stopping && controlBlockingPool.acceptsWork

  private def blockingFuture[A](thunk: => A): Future[A] =
    controlBlockingPool.submit(thunk)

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

  private def dispatchWakeWhenReady(taskId: String): Unit =
    if (!stopping && shardingSystemOpt.isDefined) {
      blockingFuture(store.get(taskId)).foreach { current =>
        current.filter { view =>
          val phase = TaskPhase.fromWire(view.phase)
          DesiredState.fromWire(view.desiredState).contains(DesiredState.Running) &&
          !phase.contains(TaskPhase.Canceled) && !phase.contains(TaskPhase.Paused) &&
          (!phase.contains(TaskPhase.Queued) || view.captureReadiness == "CAPTURE_READY")
        }.foreach(_ => sendToWorkerEntity(taskId, TablePushProtocol.WakeStart()))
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
    val owners      = telemetryStore.captureOwnerStates(System.currentTimeMillis())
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
          val owner     = owners.get(c.id)
          val active    = owner.contains("ACTIVE")
          CdcCaptureView(
            captureId = c.id,
            database = c.source.database,
            readiness = if (active) "ADMISSION_READY" else owner.getOrElse("STARTING"),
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
    dispatchWakeWhenReady(acceptance.task.taskId)
    acceptance
  }

  private def batchCapture(request: CdcBatchTaskRequest): CdcCaptureSettings = {
    request.validate()
    val capture = settings.captures.find(_.id == request.captureId)
      .getOrElse(throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
    request.targetId.foreach(settings.target)
    capture
  }

  private def selectBatchTables(
      request: CdcBatchTaskRequest,
      catalogTables: Vector[CdcSourceTableInfo]
    ): Vector[(String, Boolean)] = {
    val byName = catalogTables.map(t => t.table -> t.hasPrimaryKey).toMap
    if (request.tables.exists(table => !byName.contains(table))) {
      throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val regexMatched = request.tablePattern.map(java.util.regex.Pattern.compile)
      .fold(Vector.empty[String])(re => catalogTables.map(_.table).filter(t => re.matcher(t).matches()))
    (request.tables ++ regexMatched).distinct.sorted.map(table => table -> byName(table))
  }

  private def batchTask(request: CdcBatchTaskRequest, table: String): CdcTaskRequest =
    CdcTaskRequest(
      requestId = request.requestIdFor(table),
      captureId = request.captureId,
      table = table,
      generation = request.generation,
      targetTable = request.targetTableFor(table),
      targetId = request.targetId
    )

  override def submitBatch(request: CdcBatchTaskRequest): Future[CdcBatchTaskResult] = {
    val capture = try batchCapture(request)
    catch { case NonFatal(e) => return Future.failed(e) }

    // Task selection uses only table names and key presence. Cold TABLE_ROWS scans can time out the connection.
    blockingFuture {
      CdcSourceCatalogDiscovery.discover(() => openSourceForCapture(capture), includeEstimates = false)
    }.flatMap { catalogTables =>
      blockingFuture {
        val (pkTables, nonPkTables) = selectBatchTables(request, catalogTables).partition(_._2)
        val now = System.currentTimeMillis()
        val acceptances = store.submitPages(pkTables.map { case (table, _) => batchTask(request, table) }, now)
        // Fresh rows start UNKNOWN. The reconciler wakes them once their barriers have been bound.
        acceptances.filterNot(_.created).foreach(a => dispatchWakeWhenReady(a.task.taskId))
        CdcBatchTaskResult(acceptances.size, acceptances.count(_.created), nonPkTables.map(_._1), acceptances)
      }
    }
  }

  override def enqueueBatch(request: CdcBatchTaskRequest, idempotencyKey: String): Future[CdcTaskBatchStatus] =
    blockingFuture {
      if (!idempotencyKey.matches("[A-Za-z0-9_-]{1,128}"))
        throw new CdcPlatformException("INVALID_DEFINITION")
      val normalized = request.copy(tables = request.tables.distinct.sorted,
        requestPrefix = Some(request.requestPrefix.getOrElse("batch")))
      val json = CdcApiJsonCodecs.batchRequestFormat.write(normalized)
      // Existing durable receipts remain readable even if the runtime's configuration changes.
      normalized.validate()
      store.batches.enqueue(normalized, idempotencyKey,
        cn.xuyinyin.magic.cdc.model.MySQLCdcGroup.canonical(json), System.currentTimeMillis(),
        () => { batchCapture(normalized); () })
    }

  override def getBatch(jobId: String, after: Int, limit: Int): Future[Option[CdcTaskBatchPage]] =
    blockingFuture {
      if (!jobId.matches("[a-f0-9]{64}")) throw new CdcPlatformException("INVALID_TASK_ID")
      if (after < 0 || limit < 1 || limit > 100) throw new CdcPlatformException("INVALID_PAGE")
      store.batches.get(jobId, after, limit)
    }

  private def runBatchStep(): Unit = {
    try store.batches.claim(System.currentTimeMillis()).foreach { claim =>
      val heartbeat = batchExecutor.scheduleWithFixedDelay(
        () => {
          try store.batches.renew(claim, System.currentTimeMillis())
          catch { case NonFatal(e) => logger.warn("CDC batch lease renewal failed ({})", e.getClass.getSimpleName) }
        },
        20L,
        20L,
        java.util.concurrent.TimeUnit.SECONDS
      )
      try {
        val request = CdcApiJsonCodecs.batchDefinition(claim.definition.parseJson)
        val capture = batchCapture(request)
        if (claim.state == "DISCOVERING") {
          val catalog = CdcSourceCatalogDiscovery.discover(() => openSourceForCapture(capture), includeEstimates = false)
          store.batches.freeze(claim, selectBatchTables(request, catalog), System.currentTimeMillis())
        } else {
          store.batches.applySlice(claim, System.currentTimeMillis(), table => batchTask(request, table))
            .foreach(dispatchWakeWhenReady)
        }
      } catch {
        case e: CdcPlatformException => store.batches.fail(claim, e.code, retry = false, System.currentTimeMillis())
        case NonFatal(e) =>
          logger.warn("CDC batch job {} step failed ({})", claim.jobId, e.getClass.getSimpleName)
          store.batches.fail(claim, "BATCH_STEP_FAILED", retry = true, System.currentTimeMillis())
      } finally heartbeat.cancel(false)
    } catch {
      case NonFatal(e) => logger.warn("CDC batch poll failed ({})", e.getClass.getSimpleName)
    }
  }

  private def withCurrentCaptureHealth(tasks: Vector[CdcTaskView]): Vector[CdcTaskView] = {
    if (tasks.exists(_.runtimeHealth == "HEALTHY")) {
      val owners = telemetryStore.captureOwnerStates(System.currentTimeMillis())
      tasks.map(task => task.copy(runtimeHealth = task.healthWithCaptureOwner(owners.get(task.captureId).contains("ACTIVE"))))
    } else tasks
  }

  override def get(taskId: String): Future[Option[CdcTaskView]] = blockingFuture {
    withCurrentCaptureHealth(store.get(taskId).toVector).headOption
  }

  override def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage] = blockingFuture {
    val page = store.listAfter(after, limit)
    page.copy(items = withCurrentCaptureHealth(page.items))
  }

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
    dispatchWakeWhenReady(taskId)
    view
  }

  override def resync(taskId: String, nextGeneration: Option[String]): Future[CdcTaskAcceptance] = blockingFuture {
    val (canceledView, acceptance) = store.resync(taskId, nextGeneration, System.currentTimeMillis())
    sendToWorkerEntity(canceledView.taskId, TablePushProtocol.RemoteStop())
    dispatchWakeWhenReady(acceptance.task.taskId)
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
              dispatchWakeWhenReady(tid)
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

  override def listQosPolicies(): Future[Vector[CdcQosPolicy]] = blockingFuture {
    qosStoreOpt.map(_.list()).getOrElse(CdcQosStateCache.globalReadView.all)
  }

  override def upsertQosPolicy(policy: CdcQosPolicy): Future[CdcQosPolicy] = blockingFuture {
    policy.validate()
    val saved = qosStoreOpt.map(_.upsert(policy)).getOrElse(policy.copy(updatedAt = System.currentTimeMillis()))
    CdcQosStateCache.globalReadView.putLocal(saved)
    qosCacheRefOpt.foreach(_ ! CdcQosStateCache.UpsertPolicy(saved))
    saved
  }

  override def deleteQosPolicy(scope: String): Future[Boolean] = blockingFuture {
    val deleted = qosStoreOpt.map(_.delete(scope)).getOrElse(CdcQosStateCache.globalReadView.get(scope).isDefined)
    CdcQosStateCache.globalReadView.removeLocal(scope)
    CdcQosStateCache.globalLimiter.clearBucket(scope)
    qosCacheRefOpt.foreach(_ ! CdcQosStateCache.RemovePolicy(scope))
    deleted
  }

  override def listAutoRoutes(captureId: Option[String]): Future[Vector[CdcAutoRouteRule]] = blockingFuture {
    val routeStore = autoRouteStoreOpt.getOrElse(throw new CdcPlatformException("CDC_PLATFORM_DISABLED"))
    routeStore.list(captureId)
  }

  override def upsertAutoRoute(
      rule: CdcAutoRouteRule,
      onboardExisting: Boolean): Future[(CdcAutoRouteRule, Vector[CdcTaskAcceptance])] = {
    try {
      rule.validate()
      if (!settings.captures.exists(_.id == rule.captureId))
        throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED")
      rule.targetId.foreach(settings.target)
    } catch { case NonFatal(e) => return Future.failed(e) }

    val saveFut = blockingFuture {
      val routeStore = autoRouteStoreOpt.getOrElse(throw new CdcPlatformException("CDC_PLATFORM_DISABLED"))
      routeStore.upsert(rule)
    }

    if (!onboardExisting) saveFut.map(saved => (saved, Vector.empty))
    else {
      for {
        saved  <- saveFut
        tables <- discoverTables(rule.captureId, Some(rule.tablePattern))
        onboarded <- blockingFuture {
          val pkTableNames = tables.filter(_.hasPrimaryKey).map(_.table)
          (autoRouteEvaluatorOpt, resolveCaptureStoreFn(rule.captureId)) match {
            case (Some(ev), Some(capStore)) =>
              val accs = ev.evaluateExistingSchemas(rule.captureId, capStore, pkTableNames)
              accs.filter(_.created).foreach(a => dispatchWakeWhenReady(a.task.taskId))
              accs
            case _ =>
              Vector.empty[CdcTaskAcceptance]
          }
        }
      } yield (saved, onboarded)
    }
  }

  override def deleteAutoRoute(routeId: String): Future[Boolean] = blockingFuture {
    val routeStore = autoRouteStoreOpt.getOrElse(throw new CdcPlatformException("CDC_PLATFORM_DISABLED"))
    routeStore.delete(routeId)
  }

  private val verificationSlot = new java.util.concurrent.Semaphore(1)
  private lazy val verificationStores = settings.captures.map { cap =>
    val state = cap.sdkState
    cap.id -> new MySQLCaptureStore(
      () => DriverManager.getConnection(CdcJdbc.withTimeouts(state.jdbcUrl), state.username, state.password),
      cap.id,
      cap.sourceLineage,
      cap.maxLogBytes,
      primaryWal = primaryWalByCapture.get(cap.id))
  }.toMap

  private def incompleteVerification(task: CdcTaskView, reason: String): JsObject =
    JsObject(
      "taskId" -> JsString(task.taskId),
      "sourceTable" -> JsString(task.table),
      "targetTable" -> JsString(task.targetTable),
      "status" -> JsString("evidence_incomplete"),
      "reason" -> JsString(reason),
      "consistent" -> JsNull)

  override def verifyTaskChecksum(taskId: String): Future[JsObject] = blockingFuture {
    val taskView = store.get(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
    val capCfg   = settings.captures.find(_.id == taskView.captureId).getOrElse(throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
    val openSrc  = () => openSourceForCapture(capCfg)
    val openTgt: () => Connection = settings.resolveTarget(taskView.targetId) match {
      case Some(ep) =>
        () => DriverManager.getConnection(ep.jdbcUrl, ep.username, ep.password)
      case None =>
        val s = capCfg.sdkState
        () => DriverManager.getConnection(s.jdbcUrl, s.username, s.password)
    }
    openVerificationSource match {
      case None =>
        LiveXorHashVerifier.verifyOnline(taskView.taskId, openSrc, taskView.table, openTgt,
          taskView.targetTable, taskView.columnProjection).toJson
      case Some(_) if taskView.phase != "STREAMING" || taskView.desiredState != "RUNNING" =>
        incompleteVerification(taskView, "TASK_NOT_STREAMING")
      case Some(_) if !verificationSlot.tryAcquire() =>
        incompleteVerification(taskView, "VERIFICATION_BUSY")
      case Some(open) =>
        val log = verificationStores(capCfg.id)
        val newSource = () => open(capCfg)
        val fenceId = java.util.UUID.randomUUID().toString
        val current = () => store.get(taskId).exists { task =>
          task.phase == "STREAMING" && task.desiredState == "RUNNING" &&
          task.controlRevision == taskView.controlRevision
        }
        try {
          scala.util.Using.resource(new SharedLogCaptureClient(capCfg.source, log, Some(newSource))) { client =>
            LiveXorHashVerifier.verifyAtCut(
              taskId, taskView.table, taskView.targetTable, newSource, openTgt, taskView.columnProjection,
              fenceId,
              () => { client.requestFence(fenceId, taskId, "V_END", "{}"); () },
              () => log.verificationCut(fenceId, taskId, Some(
                cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity.bootstrap(capCfg.id, taskId, taskView.generation))),
              current
            ).map(_.toJson).getOrElse(incompleteVerification(taskView, "SAME_CUT_NOT_ESTABLISHED"))
          }
        } catch {
          case NonFatal(error) =>
            logger.warn("CDC verification could not prove a cut for task {} ({})", taskId, error.getClass.getSimpleName)
            incompleteVerification(taskView, "SAME_CUT_NOT_ESTABLISHED")
        } finally verificationSlot.release()
    }
  }

  private val batchExecutor = new java.util.concurrent.ScheduledThreadPoolExecutor(2, (r: Runnable) => {
    val thread = new Thread(r, "cdc-control-batch")
    thread.setDaemon(true)
    thread
  })
  batchExecutor.setRemoveOnCancelPolicy(true)
  batchExecutor.scheduleWithFixedDelay(
    () => { if (!stopping) runBatchStep() },
    250L,
    250L,
    java.util.concurrent.TimeUnit.MILLISECONDS
  )

  override def close(): Unit = {
    stopping = true
    batchExecutor.shutdownNow()
    controlBlockingPool.close()
  }
}
