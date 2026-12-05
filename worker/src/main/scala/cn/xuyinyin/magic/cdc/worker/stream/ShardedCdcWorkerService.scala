package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.config.{
  CdcBatchTaskRequest,
  CdcBatchTaskResult,
  CdcCaptureView,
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
import cn.xuyinyin.magic.cdc.control.{CdcLegacySchemaReclaimer, CdcMetricsRegistry, CdcTaskStore}
import cn.xuyinyin.magic.cdc.model.CdcLifecycleTypes.{CaptureReadiness, DesiredState, TaskPhase}
import cn.xuyinyin.magic.cdc.worker.kernel.CdcBootstrapKernel

import com.typesafe.scalalogging.Logger
import org.apache.pekko.Done
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.cluster.typed.{ClusterSingleton, ClusterSingletonSettings, SingletonActor}
import org.apache.pekko.util.Timeout

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/**
 * Pekko Cluster Sharding Worker service (`pekko-cdc-worker`).
 *
 * Runtime model:
 *   - Every Worker pod is an active Cluster Sharding host (`role = "worker"`).
 *   - Each subscribed table runs as an isolated `TableActor` entity balanced across Worker pods,
 *     automatically passivating out of JVM heap after 30 minutes of inactivity.
 *   - Each Worker pod registers a `SnapshotChunkWorker` via Pekko `Receptionist` so large table
 *     snapshots fan out across all live Worker pods simultaneously.
 *   - A lightweight `ClusterSingleton` reconciler periodically ensures `RUNNING` tasks are materialized.
 */
final class ShardedCdcWorkerService(
    system: ActorSystem[_],
    val store: CdcTaskStore,
    kernel: CdcBootstrapKernel,
    settings: CdcPlatformSettings)
    extends CdcTaskService {

  private val logger                        = Logger(getClass)
  implicit private val ec: ExecutionContext = system.executionContext
  implicit private val askTimeout: Timeout  = Timeout(15.seconds)
  private val activeLocalEntities           = new AtomicInteger(0)
  private val activeLocalEntitySet          = ConcurrentHashMap.newKeySet[String]()
  @volatile private var stopping            = false

  def activeLocalEntityCount: Int = activeLocalEntities.get()

  def activeLocalEntityIds: Vector[String] = activeLocalEntitySet.asScala.toVector.sorted

  initializeRuntime()

  // ===========================================================================
  // 1. Cluster Worker Initialization
  // ===========================================================================

  private def initializeRuntime(): Unit = {
    store.initialize()
    kernel.start()
    registerSnapshotWorker()
    initTableSharding()
    startTaskReconcilerSingleton()
    logger.info("ShardedCdcWorkerService started (mode=cluster-sharding, role=worker, passivate=30m)")
  }

  private def registerSnapshotWorker(): Unit = {
    val workerBehavior = SnapshotChunkWorker { (taskId, windowId, _, lower, upper, pageRows) =>
      val record = store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      kernel.executeSnapshotChunk(record.definition, taskId, windowId, lower, upper, pageRows)
    }
    system.systemActorOf(workerBehavior, "pekko-cdc-snapshot-chunk-worker")
    ()
  }

  private def initTableSharding(): Unit = {
    TableCdcSharding.init(
      system = system,
      graphForTable = buildTableGraph,
      idlePassivateAfter = Some(30.minutes),
      snapshotForTable = taskId => Some(() => runTableBootstrap(taskId)),
      role = Some("worker"),
      onTransientRetry = recordTransientRetry,
      onPermanentPause = recordPermanentPause
    )
    ()
  }

  private def markEntityHot(taskId: String): Unit = {
    activeLocalEntitySet.add(taskId)
    val sz = activeLocalEntitySet.size()
    activeLocalEntities.set(sz)
    cn.xuyinyin.magic.cdc.model.CdcMetrics.updateWorkerActiveEntities(sz)
  }

  private def markEntityClosed(taskId: String): Unit = {
    activeLocalEntitySet.remove(taskId)
    val sz = activeLocalEntitySet.size()
    activeLocalEntities.set(sz)
    cn.xuyinyin.magic.cdc.model.CdcMetrics.updateWorkerActiveEntities(sz)
  }

  private def buildTableGraph(taskId: String): TableCdcGraph = {
    val record = store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
    markEntityHot(taskId)
    logger.info(
      "Sharded TableActor activating on this Worker node taskId={} table={} target={}",
      taskId,
      record.definition.table,
      record.definition.targetTable)
    try {
      val g = kernel.tableGraphFor(record.definition, taskId, onClosed = () => markEntityClosed(taskId))
      if (TaskPhase.fromWire(record.view.phase).contains(TaskPhase.Streaming) &&
        (record.view.failureCode.nonEmpty || record.view.failureDetail.nonEmpty || record.view.runtimeHealth != "HEALTHY")) {
        try
          store.updatePhase(
            taskId,
            TaskPhase.Streaming.wire,
            "HEALTHY",
            None,
            System.currentTimeMillis(),
            None,
            Some(0))
        catch { case NonFatal(_) => () }
      }
      g
    } catch {
      case NonFatal(e) =>
        markEntityClosed(taskId)
        throw e
    }
  }

  private def runTableBootstrap(taskId: String): Future[Done] = {
    val record = store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
    markEntityHot(taskId)
    val fut = kernel.runBootstrapUntilStreaming(
      record.definition,
      taskId,
      onPhaseDetail = (phase, failureCode, failureDetail) => {
        val health     = if (phase == "STREAMING") "HEALTHY" else if (phase == "PAUSED") "PAUSED" else "VERIFYING"
        val resetRetry = if (phase == "STREAMING") Some(0) else None
        store.updatePhase(taskId, phase, health, failureCode, System.currentTimeMillis(), failureDetail, resetRetry)
      })
    fut.failed.foreach(_ => markEntityClosed(taskId))(ec)
    fut
  }

  private def recordTransientRetry(taskId: String, attempt: Int, code: String, detail: String): Unit =
    try {
      CdcMetricsRegistry.recordTransientRetry()
      store.incrementRetry(taskId, code, detail, System.currentTimeMillis())
      store.get(taskId).foreach { view =>
        if (view.phase == "PAUSED") {
          val resumePhase = if (view.initializationEvidence.nonEmpty) "STREAMING" else "QUEUED"
          store.updatePhase(
            taskId,
            resumePhase,
            "RETRYING",
            Some(code),
            System.currentTimeMillis(),
            Some(detail),
            Some(attempt))
        }
      }
    } catch {
      case NonFatal(e) =>
        logger.debug("Failed to record retry for taskId={}: {}", taskId, e.getMessage)
    }

  private def recordPermanentPause(taskId: String, code: String, detail: String): Unit =
    try {
      store.updatePhase(taskId, "PAUSED", "PAUSED", Some(code), System.currentTimeMillis(), Some(detail))
    } catch {
      case NonFatal(e) =>
        logger.debug("Failed to record permanent pause for taskId={}: {}", taskId, e.getMessage)
    }

  sealed private trait ReconcilerCommand
  private case object ReconcileActiveTasksTick extends ReconcilerCommand

  private def startTaskReconcilerSingleton(): Unit = {
    val activatorBehavior: Behavior[ReconcilerCommand] = Behaviors.setup { ctx =>
      Behaviors.withTimers { timers =>
        timers.startSingleTimer("initial-reconcile", ReconcileActiveTasksTick, 12.seconds)
        timers.startTimerAtFixedRate("periodic-reconcile", ReconcileActiveTasksTick, 30.seconds)

        Behaviors.receiveMessage { case ReconcileActiveTasksTick =>
          Future(scala.concurrent.blocking(reconcileRunningTasks(ctx.log)))(ec)
          Behaviors.same
        }
      }
    }

    ClusterSingleton(system).init(
      SingletonActor(activatorBehavior, "pekko-cdc-sharded-activator")
        .withSettings(ClusterSingletonSettings(system).withRole("worker")))
    ()
  }

  private def isEligibleToWake(t: CdcTaskView): Boolean = {
    val desired   = DesiredState.fromWire(t.desiredState)
    val phase     = TaskPhase.fromWire(t.phase)
    val readiness = CaptureReadiness.fromWire(t.captureReadiness)
    desired.contains(DesiredState.Running) &&
    !phase.contains(TaskPhase.Paused) &&
    !phase.contains(TaskPhase.Canceled) &&
    (!phase.contains(TaskPhase.Queued) || readiness == CaptureReadiness.Ready)
  }

  private def reconcileRunningTasks(log: org.slf4j.Logger): Unit =
    try {
      var after: Option[String] = None
      var routed                = 0
      var done                  = false
      while (!done && !stopping) {
        val page = store.listAfter(after, 100)
        page.items
          .filter(isEligibleToWake)
          .foreach { task =>
            val ref = TableCdcSharding.entityRef(system, task.taskId)
            val cmd: ActorRef[TableActor.Reply] => TableActor.Command =
              if (TaskPhase.fromWire(task.phase).contains(TaskPhase.Streaming))
                replyTo => TableActor.StartRecovered(replyTo)
              else replyTo => TableActor.Start(replyTo)
            ref.ask[TableActor.Reply](cmd).onComplete { res =>
              logger.info(
                "Sharded TableActor reconcile taskId={} table={} phase={} result={}",
                task.taskId.take(12),
                task.table,
                task.phase,
                res)
            }
            routed += 1
          }
        after = page.nextAfter
        if (after.isEmpty) done = true
      }
      log.info("ShardedTaskActivator reconciled active RUNNING tasks routed={} across Pekko Cluster Sharding", routed)
    } catch {
      case NonFatal(e) =>
        log.warn("ShardedTaskActivator reconcile failed (will retry in 30s): {}", e.getMessage)
    }

  // ===========================================================================
  // 2. Control-Plane Task Service API
  // ===========================================================================

  override def status: CdcPlatformStatus =
    CdcPlatformStatus(
      enabled = true,
      ownerState = if (stopping) "STOPPING" else "ACTIVE",
      reason = None,
      activeSteps = activeLocalEntities.get(),
      maxActiveSteps = settings.limits.snapshotSteps + settings.limits.tailSteps)

  override def captures(): Future[Vector[CdcCaptureView]] =
    Future.successful(kernel.captures)

  override def discoverTables(captureId: String, pattern: Option[String]): Future[Vector[CdcSourceTableInfo]] = {
    if (captureId == null || !captureId.matches("[A-Za-z0-9_-]{1,64}"))
      Future.failed(new CdcPlatformException("INVALID_DEFINITION"))
    else kernel.discoverTables(captureId, pattern)
  }

  private def dispatchWhenCaptureReady(taskId: String, attempt: Int): Unit =
    if (!stopping) {
      store.get(taskId) match {
        case Some(view) if isEligibleToWake(view) =>
          val ref = TableCdcSharding.entityRef(system, taskId)
          ref.ask[TableActor.Reply](replyTo => TableActor.Start(replyTo)).foreach { reply =>
            logger.info("Submitted task routed to sharded TableActor taskId={} reply={}", taskId, reply)
          }
        case Some(view)
            if DesiredState.fromWire(view.desiredState).contains(DesiredState.Running) &&
              TaskPhase.fromWire(view.phase).contains(TaskPhase.Queued) && attempt < 60 =>
          system.scheduler.scheduleOnce(1.second, () => dispatchWhenCaptureReady(taskId, attempt + 1))(ec)
        case _ => ()
      }
    }

  override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance] = Future {
    request.targetId.foreach(settings.target)
    val acceptance = store.submit(request, System.currentTimeMillis())
    dispatchWhenCaptureReady(acceptance.task.taskId, 0)
    acceptance
  }

  override def submitBatch(request: CdcBatchTaskRequest): Future[CdcBatchTaskResult] = {
    try {
      request.validate()
      request.targetId.foreach(settings.target)
    } catch { case NonFatal(e) => return Future.failed(e) }

    kernel.discoverTables(request.captureId, None).map { catalogTables =>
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
        dispatchWhenCaptureReady(acc.task.taskId, 0)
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
    val ref  = TableCdcSharding.entityRef(system, taskId)
    ref.ask[TableActor.Reply](replyTo => TableActor.Stop(replyTo)).foreach { reply =>
      logger.info("Cancel routed to sharded TableActor taskId={} reply={}", taskId, reply)
    }
    view
  }

  override def pause(taskId: String, reason: Option[String]): Future[CdcTaskView] = Future {
    val cleanReason = reason.map(_.trim).filter(_.nonEmpty).getOrElse("Paused by operator")
    val view        = store.pause(taskId, cleanReason, System.currentTimeMillis())
    val ref         = TableCdcSharding.entityRef(system, taskId)
    ref.ask[TableActor.Reply](replyTo => TableActor.Pause(cleanReason, replyTo)).foreach { reply =>
      logger.info("Pause routed to sharded TableActor taskId={} reply={}", taskId, reply)
    }
    view
  }

  override def resume(taskId: String): Future[CdcTaskView] = Future {
    val view = store.resume(taskId, System.currentTimeMillis())
    val ref  = TableCdcSharding.entityRef(system, taskId)
    ref.ask[TableActor.Reply](replyTo => TableActor.Resume(replyTo)).foreach { reply =>
      logger.info("Resume routed to sharded TableActor taskId={} reply={}", taskId, reply)
    }
    view
  }

  override def resync(taskId: String, nextGeneration: Option[String]): Future[CdcTaskAcceptance] = Future {
    val (canceledView, acceptance) = store.resync(taskId, nextGeneration, System.currentTimeMillis())
    val oldRef                     = TableCdcSharding.entityRef(system, canceledView.taskId)
    oldRef.ask[TableActor.Reply](replyTo => TableActor.Stop(replyTo)).foreach { reply =>
      logger.info("Resync stopped previous generation taskId={} reply={}", canceledView.taskId, reply)
    }
    dispatchWhenCaptureReady(acceptance.task.taskId, 0)
    acceptance
  }

  override def phaseCounts(): Future[Map[String, Long]] =
    Future(store.counts)

  override def reclaimLegacyTables(): Future[Vector[String]] =
    Future(CdcLegacySchemaReclaimer.reclaimRetiredTables(store.open))

  def stop(): Future[Done] = Future {
    stopping = true
    kernel.requestStop()
    kernel.closeAndVerify()
    Done
  }
}
