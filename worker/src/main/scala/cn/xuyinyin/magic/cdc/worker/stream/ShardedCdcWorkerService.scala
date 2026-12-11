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
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}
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

  /** Per-task wake counter for [[recordWakeForWatchdog]]; cleared when a task leaves `QUEUED`. */
  private val wakeAttempts  = new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.atomic.AtomicLong]()
  private val wakeFirstSeen = new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.atomic.AtomicLong]()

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
    val _ = rangeIndex
    Future(scala.concurrent.blocking {
      store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND")).definition
    })(kernel.blockingEc).flatMap { definition =>
      kernel.executeSnapshotChunk(definition, taskId, windowId, lower, upper, pageRows)
    }(kernel.blockingEc)
  }

  private[worker] def canAutoRecoverOnPush(taskId: String): Future[Boolean] =
    Future(scala.concurrent.blocking {
      store.get(taskId).exists { t =>
        DesiredState.fromWire(t.desiredState).contains(DesiredState.Running) &&
        TaskPhase.fromWire(t.phase).contains(TaskPhase.Streaming)
      }
    })(kernel.blockingEc)

  private def markEntityHot(taskId: String): Unit = hotness.hot(taskId)

  private def markEntityClosed(taskId: String): Unit = hotness.closed(taskId)

  private[worker] def buildTableGraph(taskId: String): TableCdcGraph = {
    val record = store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
    markEntityHot(taskId)
    logger.info(
      "Sharded TableActor activating on this Worker node taskId={} table={} target={}",
      taskId,
      record.definition.table,
      record.definition.targetTable)
    try {
      val g = kernel.tableGraphFor(record.definition, taskId, onClosed = () => markEntityClosed(taskId))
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
      g
    } catch {
      case NonFatal(e) =>
        markEntityClosed(taskId)
        throw e
    }
  }

  private[worker] def runTableBootstrap(taskId: String): Future[Done] = {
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
      store.updatePhase(taskId, "PAUSED", "PAUSED", Some(code), System.currentTimeMillis(), Some(detail))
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

  private[worker] def reconcileRunningTasks(log: org.slf4j.Logger): Unit =
    try {
      // Two targeted sources replace one full-catalog sweep.
      //
      // (1) Subscriptions with unconsumed frames - already a narrow query on the log side, so the task rows are
      //     fetched by id rather than found by scanning the catalog.
      // (2) Tasks that are still supposed to move but have not been touched recently. `staleBefore` is a full tick
      //     behind, so a task woken moments ago is not re-woken here.
      val pendingSubscriptionIds: Set[String] =
        settings.captures.flatMap(c => kernel.subscriptionsWithPendingStreamWork(c.id)).toSet
      val staleBefore = System.currentTimeMillis() - ShardedCdcWorkerService.StaleAfterMillis

      val candidates =
        (store.tasksForSubscriptionIds(scala.jdk.CollectionConverters.SetHasAsJava(pendingSubscriptionIds).asJava) ++
          store.listAwaitingWake(staleBefore, ShardedCdcWorkerService.FallbackPageSize))
          .groupBy(_.taskId)
          .values
          .map(_.head)
          .toVector

      var routed      = 0
      var skippedCold = 0
      candidates.filter(isEligibleToWake).foreach { task =>
        val isStreaming = TaskPhase.fromWire(task.phase).contains(TaskPhase.Streaming)
        val shouldWake =
          if (!isStreaming) true
          else pendingSubscriptionIds.contains(task.taskId)

        if (!shouldWake) {
          skippedCold += 1
        } else {
          val ref = TableCdcSharding.entityRef(system, task.taskId)
          // Bootstrap runs once per table. Keying this off the *current phase* meant a capture failover
          // re-entered the bootstrap path for tables that were no longer STREAMING. That path is only
          // defined for an empty, unclaimed target: `BootstrapTarget.claim()` requires this task to own the
          // `pekko_bootstrap_targets` row **and** the target table to be empty. `CdcBootstrapKernel` still
          // short-circuits to "Bootstrap already STREAMING" when it can see durable evidence, which is why
          // this did not fail on every run - but when it cannot, the table stops with
          // "target already belongs to another initialization" and stays there. `StartRecovered` resumes
          // from the journal, which is what a restarted capture actually needs.
          val initialized = ShardedCdcWorkerService.wakeWithRecovery(task.phase, task.initializationEvidence)
          // `tell`, not `ask`. The activator only needs the wake to be delivered; the phase it produces is written
          // back to `pekko_cdc_tasks_v1` by the entity itself and read on the next pass. `ask` made a 10,000-table
          // pass cost 10,000 round trips with a 15 s timeout each, which is one of the reasons a pass could run
          // longer than the 30 s tick and overlap the next one.
          val replyTo = system.ignoreRef[TableActor.Reply]
          if (initialized) ref ! TableActor.StartRecovered(replyTo)
          else ref ! TableActor.Start(replyTo)
          routed += 1
          recordWakeForWatchdog(log, task)
        }
      }
      log.info(
        "ShardedTaskActivator reconciled candidates={} routed={} skippedColdPassivated={} pendingSubscriptionWork={}",
        Int.box(candidates.size),
        Int.box(routed),
        Int.box(skippedCold),
        Int.box(pendingSubscriptionIds.size))
    } catch {
      case NonFatal(e) =>
        log.warn("ShardedTaskActivator reconcile failed (will retry in 30s): {}", e.getMessage)
    }

  /**
   * Warns when a task keeps being woken and keeps not moving.
   *
   * A wake is now fire-and-forget, which is what makes a 10,000-table pass cheap - but it also means a wake that
   * cannot land is invisible. That already happened once: the shard coordinator had persisted 2 shards from an
   * earlier configuration while `number-of-shards` was 100, so every entity whose shard id fell outside 0..1 was
   * unreachable. Tasks sat in `QUEUED` with `capture_readiness = CAPTURE_READY` and **no error anywhere**.
   *
   * `cluster.sharding.state-store-mode = ddata` keeps that allocation across image changes, so this is a recurring
   * deployment trap rather than a one-off. The hint below names it explicitly because nothing else in the logs does.
   */
  private def recordWakeForWatchdog(log: org.slf4j.Logger, task: CdcTaskView): Unit = {
    val now     = System.currentTimeMillis()
    val attempt = wakeAttempts.computeIfAbsent(task.taskId, _ => new java.util.concurrent.atomic.AtomicLong(0L))
    val count   = attempt.incrementAndGet()
    if (count >= ShardedCdcWorkerService.WakeWatchdogAttempts) {
      val firstSeen = wakeFirstSeen.computeIfAbsent(task.taskId, _ => new java.util.concurrent.atomic.AtomicLong(now))
      val stuckMs   = now - firstSeen.get()
      if (stuckMs >= ShardedCdcWorkerService.WakeWatchdogMillis) {
        // Re-arm so the warning repeats at most once per watchdog window instead of every tick.
        attempt.set(0L)
        wakeFirstSeen.put(task.taskId, new java.util.concurrent.atomic.AtomicLong(now))
        CdcMetrics.recordStuckWakeHint()
        log.warn(
          "ShardedTaskActivator task was woken {} times over {}ms and is still phase={} table={} taskId={} " +
            "captureReadiness={}. If the shard coordinator was initialised under a different " +
            "`number-of-shards`, entities outside that range can never be hosted: check the " +
            "`ShardCoordinator was moved to the active state with [N] shards` line against the configured N and, " +
            "if they differ, restart the whole worker group.",
          Long.box(count),
          Long.box(stuckMs),
          task.phase,
          task.table,
          task.taskId.take(12),
          task.captureReadiness)
      }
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

  /** A task woken this many times ... */
  val WakeWatchdogAttempts: Long = 6L

  /** ... and still not moved after this long is reported, naming the shard-count trap explicitly. */
  val WakeWatchdogMillis: Long = 300000L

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
