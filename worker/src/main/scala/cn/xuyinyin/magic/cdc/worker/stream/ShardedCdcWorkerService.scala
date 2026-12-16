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
import cn.xuyinyin.magic.cdc.control.{CdcMetricsRegistry, CdcTaskStore}
import cn.xuyinyin.magic.cdc.model.CdcLifecycleTypes.{CaptureReadiness, DesiredState, TaskPhase}
import cn.xuyinyin.magic.cdc.model.{CdcMetrics, SwallowedFailures}
import cn.xuyinyin.magic.cdc.worker.bootstrap.SnapshotTimeline
import cn.xuyinyin.magic.cdc.worker.kernel.CdcBootstrapKernel

import spray.json._

import com.typesafe.scalalogging.Logger
import org.apache.pekko.Done
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.util.Timeout

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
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
  private val hotness = new EntityHotness(size => {
    activeLocalEntities.set(size)
    cn.xuyinyin.magic.cdc.model.CdcMetrics.updateWorkerActiveEntities(size)
  })
  @volatile private var stopping            = false

  // The singleton reconciler owns these cursors. Finish the unserved suffix before
  // fetching the next page, otherwise a small wake budget can starve every page tail.
  private final class PartitionReconcileState {
    var pendingCursors      = Map.empty[String, String]
    var unservedStreamTasks = Set.empty[String]
    val wakeWindow          = new ShardedCdcWorkerService.WakeWindow(
      settings.limits.maxPendingOperations,
      settings.limits.candidatePage)
  }
  private val partitionStates = new java.util.concurrent.ConcurrentHashMap[Int, PartitionReconcileState]()
  private def reconcileStateFor(partitionKey: Int): PartitionReconcileState =
    partitionStates.computeIfAbsent(partitionKey, _ => new PartitionReconcileState)

  def activeLocalEntityCount: Int = activeLocalEntities.get()

  def activeLocalEntityIds: Vector[String] = hotness.ids

  initializeStores()

  // ===========================================================================
  // 1. Domain Execution Callbacks Invoked by `WorkerGuardian` Supervision Tree
  // ===========================================================================

  private def initializeStores(): Unit = {
    store.initialize()
    kernel.start()
  }

  private[worker] def executeSnapshotChunkLocal(
      taskId: String,
      windowId: String,
      rangeIndex: Long,
      lower: Option[String],
      upper: String,
      pageRows: Int): Future[(String, Int, Long)] = {
    require(windowId.endsWith(s"_${rangeIndex}_0"), "snapshot range/window mismatch")
    Future(scala.concurrent.blocking {
      store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND")).definition
    })(kernel.blockingEc).flatMap { definition =>
      kernel.executeSnapshotChunk(definition, taskId, windowId, lower, upper, pageRows)
    }(kernel.blockingEc)
  }

  private val wakeRecordCache = new java.util.concurrent.ConcurrentHashMap[String, (Long, cn.xuyinyin.magic.cdc.config.CdcTaskRecord)]()
  private val inFlightCancelDrains = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
  private val WakeRecordCacheTtlMs = 2000L

  private def cachedOrLoadRecord(taskId: String): Option[cn.xuyinyin.magic.cdc.config.CdcTaskRecord] = {
    val now    = System.currentTimeMillis()
    val cached = wakeRecordCache.remove(taskId)
    if (cached != null && (now - cached._1) <= WakeRecordCacheTtlMs) Some(cached._2)
    else store.getRecord(taskId)
  }

  private[worker] def canAutoRecoverOnPush(taskId: String): Future[Boolean] =
    Future(scala.concurrent.blocking {
      store.getRecord(taskId).exists { rec =>
        val ok = DesiredState.fromWire(rec.view.desiredState).contains(DesiredState.Running) &&
          TaskPhase.fromWire(rec.view.phase).contains(TaskPhase.Streaming)
        if (ok) {
          if (wakeRecordCache.size() >= 4096) wakeRecordCache.clear()
          wakeRecordCache.put(taskId, (System.currentTimeMillis(), rec))
        }
        ok
      }
    })(kernel.blockingEc)

  private def markEntityHot(taskId: String): Unit = hotness.hot(taskId)

  private def markEntityClosed(taskId: String): Unit = hotness.closed(taskId)

  private[worker] def buildTableGraph(taskId: String): TableCdcGraph = {
    val record = cachedOrLoadRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
    markEntityHot(taskId)
    logger.info(
      "Sharded TableActor activating on this Worker node taskId={} table={} target={}",
      taskId,
      record.definition.table,
      record.definition.targetTable)
    try {
      val g = kernel.tableGraphFor(record.definition, taskId, onClosed = () => markEntityClosed(taskId))
      persistStreamingPhaseIfNeeded(taskId, record)
      g
    } catch {
      case NonFatal(e) =>
        markEntityClosed(taskId)
        throw e
    }
  }

  private[worker] def buildTableGraphAsync(taskId: String): Future[TableCdcGraph] =
    Future(scala.concurrent.blocking {
      cachedOrLoadRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
    })(kernel.blockingEc).flatMap { record =>
      markEntityHot(taskId)
      logger.info(
        "Sharded TableActor activating asynchronously on this Worker node taskId={} table={} target={}",
        taskId,
        record.definition.table,
        record.definition.targetTable)
      kernel
        .tableGraphForAsync(record.definition, taskId, onClosed = () => markEntityClosed(taskId))
        .map { g =>
          persistStreamingPhaseIfNeeded(taskId, record)
          g
        }(kernel.blockingEc)
        .recoverWith { case NonFatal(e) =>
          markEntityClosed(taskId)
          Future.failed(e)
        }(ec)
    }(ec)

  private def persistStreamingPhaseIfNeeded(taskId: String, record: cn.xuyinyin.magic.cdc.config.CdcTaskRecord): Unit =
    if (DesiredState.fromWire(record.view.desiredState).contains(DesiredState.Running) &&
      (!TaskPhase.fromWire(record.view.phase).contains(TaskPhase.Streaming) ||
        record.view.failureCode.nonEmpty || record.view.failureDetail.nonEmpty || record.view.runtimeHealth != "HEALTHY")) {
      SwallowedFailures.run(
        "worker.activation.persist-streaming-phase",
        "the graph is streaming but the durable row keeps its old phase, so an operator reading the catalog sees a stuck table that is not stuck"
      )(
        store.updatePhase(
          taskId,
          TaskPhase.Streaming.wire,
          "HEALTHY",
          None,
          System.currentTimeMillis(),
          None,
          Some(0)))(logger.underlying)
    }

  private[worker] def runTableBootstrap(taskId: String, handingOff: () => Boolean = () => false): Future[Done] = {
    val record = store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
    markEntityHot(taskId)
    val fut = kernel.runBootstrapUntilStreaming(
      record.definition,
      taskId,
      handingOff = handingOff,
      resumePaused = Option.when(record.view.runtimeHealth == "RESUME_PENDING") {
        (paused, resume) =>
          try store.consumeBootstrapResume(record.definition, record.view.controlRevision, paused)(resume())
          catch {
            case NonFatal(e) =>
              store.rejectBootstrapResume(taskId, record.view.controlRevision)
              throw new IllegalStateException("automatic_recovery_exhausted: bootstrap resume rejected", e)
          }
      },
      onExhausted = Some((paused, detail) =>
        store.updatePhase(taskId, "PAUSED", "PAUSED", paused.failure, System.currentTimeMillis(), Some(detail),
          exhausted = Some(paused))),
      onPhaseDetail = (phase, failureCode, failureDetail) => {
        val health     = if (phase == "STREAMING") "HEALTHY" else if (phase == "PAUSED") "PAUSED" else "VERIFYING"
        val resetRetry = if (phase == "STREAMING") Some(0) else None
        store.updatePhase(taskId, phase, health, failureCode, System.currentTimeMillis(), failureDetail, resetRetry)
      })
    // Releasing here is only correct for the bootstrap's *own* reference (see `EntityHotness`): on
    // success the table keeps streaming under the graph's reference, on failure nothing is left behind.
    fut.onComplete(_ => markEntityClosed(taskId))(ec)
    fut
  }

  private[worker] def recordTransientRetry(taskId: String, attempt: Int, code: String, detail: String): Unit =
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

  private[worker] def recordPermanentPause(taskId: String, code: String, detail: String): Unit =
    try {
      store.updatePhase(taskId, "PAUSED", "PAUSED", Some(code), System.currentTimeMillis(), Some(detail),
        actorPause = true)
    } catch {
      case NonFatal(e) =>
        logger.debug("Failed to record permanent pause for taskId={}: {}", taskId, e.getMessage)
    }

  private def isEligibleToWake(t: CdcTaskView): Boolean = {
    val desired = DesiredState.fromWire(t.desiredState)
    val phase = TaskPhase.fromWire(t.phase)
    desired.contains(DesiredState.Running) &&
    !phase.contains(TaskPhase.Paused) &&
    !phase.contains(TaskPhase.Canceled) &&
    ShardedCdcWorkerService.queuedEligible(t.phase, t.captureReadiness)
  }

  private[worker] def reconcileRunningTasks(
      log: org.slf4j.Logger,
      partition: Option[(Int, Int)] = None): Unit = {
    if (stopping) return
    val pKey  = partition.map(_._1).getOrElse(-1)
    val state = reconcileStateFor(pKey)
    val owns: String => Boolean = partition match {
      case Some((pid, total)) =>
        id => cn.xuyinyin.magic.cdc.worker.cluster.ShardedDaemonTaskActivator.ownsTask(id, pid, total)
      case None =>
        _ => true
    }
    try {
      val now = System.currentTimeMillis()
      if (state.wakeWindow.full) return
      val pageSize = ShardedCdcWorkerService.FallbackPageSize
      val ownedBuckets = partition.map { case (pid, total) =>
        cn.xuyinyin.magic.cdc.worker.cluster.ShardedDaemonTaskActivator.bucketsFor(pid, total)
      }
      val rawFallback = store
        .listAwaitingWake(now - ShardedCdcWorkerService.StaleAfterMillis, pageSize, state.wakeWindow.cursor, ownedBuckets)
      val fallback = rawFallback.filter(t => owns(t.taskId))
      val ownedBucketSet = ownedBuckets.map(_.toSet).getOrElse(Set.empty[Int])
      val pending = if (state.unservedStreamTasks.nonEmpty) state.unservedStreamTasks else {
        settings.captures.flatMap { capture =>
          try {
            val (page, next) =
              kernel.pendingStreamPage(
                capture.id,
                state.pendingCursors.getOrElse(capture.id, ""),
                pageSize,
                ownedBucketSet)
            state.pendingCursors = state.pendingCursors.updated(capture.id, next.getOrElse(""))
            page.filter(owns)
          } catch {
            case NonFatal(error) =>
              log.warn(s"Pending stream scan failed for capture ${capture.id}; retaining cursor", error)
              Set.empty[String]
          }
        }.toSet
      }
      val streaming = store.tasksForSubscriptionIds(pending).filter(isEligibleToWake)
      val eligible  = fallback.filter(isEligibleToWake) ++ streaming
      val byId      = eligible.iterator.map(task => task.taskId -> task).toMap
      val batch     = state.wakeWindow.reserve(
        fallback.map(_.taskId),
        streaming.map(_.taskId),
        pageSize,
        rawPageSize = rawFallback.size,
        rawPageLastId = rawFallback.lastOption.map(_.taskId))
      state.unservedStreamTasks = streaming.iterator.map(_.taskId).toSet -- batch
      var routed = 0
      batch.foreach { taskId =>
        if (stopping || !byId.contains(taskId)) state.wakeWindow.complete(taskId)
        else try {
          val task = byId(taskId)
          val ref = TableCdcSharding.entityRef(system, taskId)
          val recovery = ShardedCdcWorkerService.wakeWithRecovery(task.phase, task.initializationEvidence)
          ref.ask[TableActor.Reply] { replyTo =>
            if (recovery) TableActor.StartRecovered(replyTo) else TableActor.Start(replyTo)
          }.onComplete(_ => state.wakeWindow.complete(taskId))(ec)
          routed += 1
        } catch {
          case NonFatal(e) =>
            state.wakeWindow.complete(taskId)
            log.warn(s"ShardedTaskActivator dispatch failed taskId=$taskId", e)
        }
      }
      val stuck = fallback.filter(t => t.phase == "QUEUED" && now - t.observedAt >= 300000L)
      if (stuck.nonEmpty) {
        CdcMetrics.recordStuckWakeHint()
        log.warn("ShardedTaskActivator found {} ready tasks queued for at least 5 minutes; sampleTaskId={}",
          Int.box(stuck.size), stuck.head.taskId.take(12))
      }
      log.info("ShardedTaskActivator reconciled partition={} candidates={} routed={} pendingSubscriptionWork={}",
        partition.map { case (p, n) => s"$p/$n" }.getOrElse("all"),
        Int.box(eligible.size), Int.box(routed), Int.box(pending.size))

      // Dispatch durable K-drain & ownership release for any CANCELING tasks owned by this partition.
      val cancelingTasks = store.listCancelingTasks(pageSize, ownedBuckets).filter(t => owns(t.taskId))
      cancelingTasks.foreach { task =>
        val taskId = task.taskId
        if (!stopping && inFlightCancelDrains.add(taskId)) {
          val ref = TableCdcSharding.entityRef(system, taskId)
          ref
            .ask[TableActor.Reply](replyTo => TableActor.Stop(replyTo))
            .flatMap {
              case TableActor.Stopped =>
                store.getRecord(taskId) match {
                  case Some(rec) if rec.view.desiredState == "CANCELED" && rec.view.phase == "CANCELING" =>
                    kernel.runCancelDrain(rec.definition, taskId).map { _ =>
                      store.updatePhase(taskId, "CANCELED", "PAUSED", None, System.currentTimeMillis())
                      log.info("Cancel drain & release completed taskId={} table={}", taskId, rec.definition.table)
                    }(kernel.blockingEc)
                  case _ =>
                    Future.successful(())
                }
              case other =>
                Future.failed(new IllegalStateException(s"TableActor stop not confirmed before cancel drain: $other"))
            }(ec)
            .onComplete { outcome =>
              inFlightCancelDrains.remove(taskId)
              outcome.failed.foreach { err =>
                log.warn(s"Cancel drain deferred for taskId=$taskId: ${err.getMessage}")
              }
            }(ec)
        }
      }
    } catch {
      case NonFatal(e) => log.warn("ShardedTaskActivator reconcile failed: {}", e.getClass.getSimpleName)
    }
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

  private[worker] def capturePoolStats = kernel.capturePoolStats

  override def captures(): Future[Vector[CdcCaptureView]] =
    Future.successful(kernel.captures)

  override def discoverTables(captureId: String, pattern: Option[String]): Future[Vector[CdcSourceTableInfo]] = {
    if (captureId == null || !captureId.matches("[A-Za-z0-9_-]{1,64}"))
      Future.failed(new CdcPlatformException("INVALID_DEFINITION"))
    else kernel.discoverTables(captureId, pattern)
  }

  /**
   * Marks `ACCEPTED` / `SUBMITTED` and logs them as `SNAPSHOT_MARK`.
   *
   * These phases happen in the pod that accepted the request, which is not necessarily the pod that owns
   * the table entity (the capture API forwards, and the entity is sharded independently). The mark is
   * therefore also written to the log with an epoch millisecond, so the phase analysis can join the two
   * JVMs by task id instead of silently losing the admission wait.
   */
  private def markAndLog(taskId: String, phase: String): Unit = {
    val timeline = SnapshotTimeline.of(taskId)
    val elapsed  = timeline.mark(phase)
    logger.info(
      "CDC event=SNAPSHOT_MARK detail={}",
      JsObject(
        "bootstrapId"   -> JsString(taskId),
        "phase"         -> JsString(phase),
        "atMillis"      -> JsNumber(timeline.wallClock(phase).getOrElse(System.currentTimeMillis())),
        "elapsedMillis" -> JsNumber(elapsed)).compactPrint)
  }

  private def dispatchWhenCaptureReady(taskId: String, attempt: Int): Unit =
    if (!stopping) {
      store.get(taskId) match {
        case Some(view) if isEligibleToWake(view) =>
          // First dispatch is the start of the user-visible initialization: everything between here and
          // `REGISTERED` (actor spawn, kernel build, journal supervision, JDBC pool warm-up) is time the
          // caller waits for but none of the bootstrap phases can see.
          markAndLog(taskId, "SUBMITTED")
          val ref = TableCdcSharding.entityRef(system, taskId)
          ref.ask[TableActor.Reply](replyTo => TableActor.Start(replyTo)).foreach { reply =>
            logger.info("Submitted task routed to sharded TableActor taskId={} reply={}", taskId, reply)
          }
        case Some(view)
            if DesiredState.fromWire(view.desiredState).contains(DesiredState.Running) &&
              TaskPhase.fromWire(view.phase).contains(TaskPhase.Queued) =>
          // Never give up. The previous version stopped after 60 one-second attempts and fell through to
          // `case _ => ()`, so a task that stayed `QUEUED` for a minute (capture not ready yet, or a stale
          // capture-consumer row from an earlier cancel of the same table) was never dispatched again and
          // sat in `QUEUED` with no error and no log line - observed for over ten minutes on the
          // benchmark. Retrying is cheap (one state-database read); a stranded task is not recoverable
          // without operator action.
          val delay = ShardedCdcWorkerService.dispatchDelay(attempt)
          if (attempt % 30 == 0) {
            logger.warn(
              "CDC dispatch waiting taskId={} attempt={} phase={} readiness={} desired={}",
              taskId,
              attempt,
              view.phase,
              view.captureReadiness,
              view.desiredState)
          }
          system.scheduler.scheduleOnce(delay, () => dispatchWhenCaptureReady(taskId, attempt + 1))(ec)
        case Some(view) =>
          if (attempt % 30 == 0)
            logger.warn(
              "CDC dispatch skipped taskId={} attempt={} phase={} readiness={} desired={}",
              taskId,
              attempt,
              view.phase,
              view.captureReadiness,
              view.desiredState)
        case None => ()
      }
    }

  override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance] = Future {
    request.targetId.foreach(settings.target)
    val acceptance = store.submit(request, System.currentTimeMillis())
    // Marks the instant the request was durably accepted, before any admission wait. Everything between
    // here and `SUBMITTED` is the task sitting in `QUEUED` waiting for a snapshot permit - time the
    // caller pays and the bootstrap phases cannot see.
    markAndLog(acceptance.task.taskId, "ACCEPTED")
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
        markAndLog(acc.task.taskId, "ACCEPTED")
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
    // An already-initialised table must resume from its journal. The actor cannot decide that on its own:
    // `wasStreaming` lives only in memory and is lost on passivation or a worker restart, so resuming used to
    // re-run the snapshot against a populated target and fail closed with
    // "bootstrap replay target claim missing or changed". The task row knows the answer durably.
    val recoverOnly = view.initializationEvidence.nonEmpty
    ref
      .ask[TableActor.Reply](replyTo => TableActor.Resume(replyTo, recoverOnly))
      .foreach(reply => logger.info("Resume routed to sharded TableActor taskId={} reply={}", taskId, reply))
    view
  }

  override def resync(taskId: String, nextGeneration: Option[String]): Future[CdcTaskAcceptance] =
    Future {
      store.resync(taskId, nextGeneration, System.currentTimeMillis())
    }.flatMap { case (canceledView, acceptance) =>
      val oldRef = TableCdcSharding.entityRef(system, canceledView.taskId)
      oldRef
        .ask[TableActor.Reply](replyTo => TableActor.Stop(replyTo))
        .recover { case NonFatal(_) => TableActor.Stopped }
        .map { reply =>
          logger.info("Resync stopped previous generation taskId={} reply={}", canceledView.taskId, reply)
          dispatchWhenCaptureReady(acceptance.task.taskId, 0)
          acceptance
        }
    }

  override def phaseCounts(): Future[Map[String, Long]] =
    Future(store.counts)

  def stop(): Future[Done] = Future {
    stopping = true
    kernel.requestStop()
    kernel.closeAndVerify()
    Done
  }
}

private[worker] object ShardedCdcWorkerService {

  /**
   * How stale a task must be before the fallback sweep re-wakes it.
   *
   * The primary wake is push (`CaptureSubscriptionReconciler` -> `WakeStart` on `CAPTURE_READY`) and submit-time
   * dispatch. This sweep exists only for the wakes that push could not deliver, so it does not need to be fast - it
   * needs to be cheap. One tick behind means a task woken seconds ago is not re-woken, and `listAwaitingWake` pushes
   * the predicate into SQL so a settled catalog costs one indexed query returning almost nothing.
   */
  val StaleAfterMillis: Long = 60000L

  /** Upper bound on fallback rows per pass; a larger backlog is drained over several passes rather than one long one. */
  val FallbackPageSize: Int = 200

  /** Bounds outstanding singleton sweep asks. A timeout frees a slot without cancelling the actor's own retries.
   * BootstrapAdmission remains responsible for actual local sessions, including push and submit paths.
   */
  private[worker] final class WakeWindow(limit: Int, perPass: Int = Int.MaxValue) {
    require(limit > 0 && perPass > 0)
    private var outstanding = Set.empty[String]
    private var after = Option.empty[String]
    private var rotation = Option.empty[String]
    private var preferFallback = true

    def cursor: Option[String] = synchronized { after }
    def full: Boolean = synchronized { outstanding.size >= limit }
    def complete(id: String): Unit = synchronized { outstanding -= id }

    // Only the sweep reserves. Ask callbacks can release slots concurrently.
    def reserve(
        page: Vector[String],
        streams: Vector[String],
        pageSize: Int,
        rawPageSize: Int = -1,
        rawPageLastId: Option[String] = None): Vector[String] = synchronized {
      val free = math.min(perPass, limit - outstanding.size)
      if (free == 0) return Vector.empty
      val effectiveRawSize   = if (rawPageSize >= 0) rawPageSize else page.size
      val effectiveRawLastId = if (rawPageSize >= 0) rawPageLastId else page.lastOption
      val fallback = page.filterNot(outstanding)
      val pending = streams.distinct.filterNot(outstanding ++ page).sorted
      val share = free / 2 + (if (preferFallback) free % 2 else 0)
      val selected = fallback.take(math.max(share, free - pending.size))
      val (streamBatch, next) = WakeOrder.next(pending, rotation, free - selected.size)
      rotation = next
      if (free % 2 == 1 && fallback.nonEmpty && pending.nonEmpty) preferFallback = !preferFallback
      // Advance in SQL order using the raw unfiltered DB page size/tail so partition or eligibility filtering
      // can never falsely reset the cursor before scanning the rest of the catalog.
      if (selected.size == fallback.size) after = if (effectiveRawSize < pageSize) None else effectiveRawLastId
      else if (selected.nonEmpty) after = selected.lastOption
      val batch = selected ++ streamBatch
      outstanding ++= batch
      batch
    }
  }

  /** Rotates a bounded batch out of the eligible ids so no table is starved by a fixed prefix. */
  private[worker] object WakeOrder {

    def next(
        ordered: Vector[String],
        cursor: Option[String],
        budget: Int): (Vector[String], Option[String]) =
      if (ordered.isEmpty || budget <= 0) (Vector.empty, cursor)
      else {
        val start = cursor match {
          case Some(value) =>
            val idx = ordered.indexWhere(_ > value)
            if (idx < 0) 0 else idx
          case None => 0
        }
        val count = math.min(budget, ordered.size)
        val taken = Vector.newBuilder[String]
        var idx   = start
        var left  = count
        while (left > 0) {
          taken += ordered(idx)
          idx = (idx + 1) % ordered.size
          left -= 1
        }
        val batch = taken.result()
        (batch, batch.lastOption)
      }
  }

  /**
   * Should waking this task resume from the journal, or run a full bootstrap?
   *
   * The answer is "resume" whenever the table has ever been initialised. Keying it off the current phase
   * instead is a latent hazard: after a capture failover a table is not `STREAMING`, so the activator sent
   * `Start`, which re-enters a path that is only defined for an empty, unclaimed target
   * (`BootstrapTarget.claim()`). In the common case `CdcBootstrapKernel` still short-circuits to
   * "Bootstrap already STREAMING" from durable state - which is why this did not fail on every run - but when
   * that checkpoint is not visible the table stops with `target already belongs to another initialization`
   * (observed on a re-registered task) and stays there.
   *
   * `initializationEvidence` is the durable marker that the first bootstrap completed, so it is the correct
   * predicate. `STREAMING` is kept in the disjunction as a defensive fallback for rows written before that
   * evidence column was populated.
   */
  def wakeWithRecovery(phase: String, initializationEvidence: Option[String]): Boolean =
    initializationEvidence.nonEmpty || TaskPhase.fromWire(phase).contains(TaskPhase.Streaming)

  /**
   * Delay before the next dispatch attempt for a task that is still `QUEUED`.
   *
   * Fast at first (a normal task becomes eligible within a second or two), then backed off, but **never
   * terminal**. The previous implementation encoded "give up after 60 attempts" as a guard in the match,
   * which turned a slow admission into a permanently stranded task with no error and no log line.
   */
  /** Capture publishes the durable per-task B before a queued task consumes a worker slot. */
  def queuedEligible(phase: String, readiness: String): Boolean =
    !TaskPhase.fromWire(phase).contains(TaskPhase.Queued) ||
    CaptureReadiness.fromWire(readiness) == CaptureReadiness.Ready

  def dispatchDelay(attempt: Int): scala.concurrent.duration.FiniteDuration =
    if (attempt < 60) scala.concurrent.duration.DurationInt(1).second
    else scala.concurrent.duration.DurationInt(5).seconds
}
