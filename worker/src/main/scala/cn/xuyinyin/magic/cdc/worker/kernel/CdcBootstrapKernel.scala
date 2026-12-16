package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.cluster.ddata.CdcSnapshotSlotCounter
import cn.xuyinyin.magic.cdc.config.{
  BootstrapAdmission,
  CdcCaptureSettings,
  CdcCaptureView,
  CdcPlatformException,
  CdcPlatformSettings,
  CdcSourceTableInfo,
  CdcTaskRequest
}
import cn.xuyinyin.magic.cdc.jdbc.CdcBlockingExecutors
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapProgress}
import cn.xuyinyin.magic.cdc.model.{ExecutionFailure, MySQLCdcGroup}
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureControlClient
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.control.{CdcMetricsRegistry, CdcSourceCatalogDiscovery}
import cn.xuyinyin.magic.cdc.worker.bootstrap.{BootstrapTarget, HaltDiagnosis}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{BootstrapRowCodec, BootstrapSnapshot}
import cn.xuyinyin.magic.cdc.worker.cluster.JournalGuardian
import cn.xuyinyin.magic.cdc.worker.stream.{SnapshotChunkWorker, TableCdcGraph, TableCdcGraphRuntime}

import org.apache.pekko.Done
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}
import org.apache.pekko.pattern.after
import spray.json._

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.concurrent.duration._

/**
 * Kernel factory assembling per-table `TableCdcGraph` sessions and capture log access.
 *
 * Isolates blocking JDBC snapshot/sink IO onto a dedicated blocking executor (`cdc-graph-blocking`)
 * so a slow table cannot starve Pekko's actor or stream dispatchers. Graph activation uses its own
 * small `cdc-graph-activation` pool: the shared pool also runs every streaming table's 50 ms push
 * poll, and with ~1,250 tables per pod a graph build queued behind those polls can wait seconds.
 */
final class CdcBootstrapKernel(
    settings: CdcPlatformSettings,
    system: ActorSystem[_],
    observe: (String, JsObject) => Unit = (_, _) => (),
    captureClientFactory: Option[(CdcCaptureSettings, MySQLCaptureStore) => CaptureControlClient] = None) {

  private val logger   = org.slf4j.LoggerFactory.getLogger(getClass)
  private val stopping = new AtomicBoolean()

  private val graphBlockingPool = CdcBlockingExecutors.create(
    namePrefix = "cdc-graph-blocking",
    // Virtual threads are preferred when supported. Only the fixed pool fallback uses three threads per step.
    fallbackThreads = math.max(8, (settings.limits.snapshotSteps + settings.limits.tailSteps) * 3))
  private val graphBlockingExecutor             = graphBlockingPool.executor
  private val graphBlockingEc: ExecutionContext = graphBlockingPool.ec
  private val jdbcConnections = new CdcJdbcConnections

  // Streaming work is admitted separately from bootstrap so a restart wave cannot occupy every
  // `cdc-runtime-state` connection with sink commits while graph activation and bootstrap still
  // need a few. Streaming takes at most half the pool (6 of 12), leaving the rest for activation,
  // bootstrap and control queries. All of these numbers are per pod; the cluster-wide wake window
  // is unchanged.
  private val statePoolCapacity        = jdbcConnections.statePoolSize
  private val streamApplyConnections   = math.max(1, math.min(6, statePoolCapacity / 2))
  private val graphActivationLimit     = math.max(2, math.min(6, statePoolCapacity / 2))
  private val streamApplyAdmission     = new AsyncInFlightAdmission("cdc-stream-apply", streamApplyConnections)
  private val asyncGraphActivation     = new AsyncInFlightAdmission("cdc-async-graph-activation", graphActivationLimit)
  private val graphActivation = new GraphActivationGuard(
    new InFlightAdmission("cdc-graph-activation", graphActivationLimit, waitMillis = 2000L))

  // Only the three admitted graph builds need this pool. Queueing a build here (instead of on the
  // shared pool) keeps the activation wait out of the streaming source polls and out of bootstrap.
  private val graphActivationPool = CdcBlockingExecutors.create(
    namePrefix = "cdc-graph-activation",
    fallbackThreads = graphActivationLimit + 1,
    preferVirtualThreads = false)
  private val graphActivationEc: ExecutionContext = graphActivationPool.ec

  private val admission = new BootstrapAdmission(
    settings.limits.snapshotSteps,
    settings.limits.snapshotSteps + settings.limits.tailSteps,
    settings.limits.snapshotSteps + settings.limits.tailSteps)
  private val tableSessionFactory =
    new CdcTableSessionFactory(
      system,
      jdbcConnections,
      admission,
      streamApplyAdmission,
      graphBlockingEc,
      observe,
      settings.resolveTarget)
  private val captureRegistry =
    new CdcCaptureRegistry(settings, jdbcConnections, stopping, captureClientFactory, Some(system))

  logger.info(
    "CDC per-pod admission statePoolCapacity={} streamApplyConnections={} graphActivations={}",
    Int.box(statePoolCapacity),
    Int.box(streamApplyConnections),
    Int.box(graphActivationLimit))

  private[worker] def capturePoolStats = jdbcConnections.capturePoolStats

  def captures: Vector[CdcCaptureView] = captureRegistry.captures

  def blockingEc: ExecutionContext = graphBlockingEc

  /** Execution context for graph construction and materialization; never the actor dispatcher. */
  def activationEc: ExecutionContext = graphActivationEc

  def pendingStreamPage(
      captureId: String,
      after: String,
      limit: Int,
      buckets: Set[Int] = Set.empty): (Set[String], Option[String]) =
    captureRegistry.handle(captureId).store.pendingStreamPage(after, limit, buckets)

  def start(): Unit = captureRegistry.start()

  def bindGuardianRefs(
      journalGuardian: ActorRef[JournalGuardian.Command],
      chunkGroupRouter: ActorRef[SnapshotChunkWorker.Command],
      slotCounter: ActorRef[CdcSnapshotSlotCounter.Command]): Unit =
    tableSessionFactory.bindGuardianRefs(journalGuardian, chunkGroupRouter, slotCounter)

  /**
   * Discovers user base tables and their ordered primary-key columns from the upstream source catalog,
   * filtering out internal CDC/journal state tables and applying an optional regular-expression filter.
   */
  def discoverTables(
      captureId: String,
      pattern: Option[String] = None): Future[Vector[CdcSourceTableInfo]] = Future {
    val handle = captureRegistry.handle(captureId)
    CdcSourceCatalogDiscovery.discover(() => jdbcConnections.source(handle.settings), pattern)
  }(graphBlockingEc)

  /** Builds a standalone TableCdcGraph for a sharded TableActor entity, stopping its BootstrapJournal when the stream closes. */
  def tableGraphFor(task: CdcTaskRequest, taskId: String, onClosed: () => Unit = () => ()): TableCdcGraph =
    graphActivation.build {
      val session = tableSessionFactory.create(
        task,
        taskId,
        captureRegistry.handle(task.captureId),
        stopJournal = _ ! BootstrapJournal.Stop,
        onGraphClosed = onClosed,
        forStreamingOnly = true)
      session.graph.tailGraph.getOrElse {
        session.journal ! BootstrapJournal.Stop
        onClosed()
        throw new IllegalStateException(s"TableCdcGraph unavailable for task=$taskId")
      }
    }

  /**
   * Non-blocking asynchronous `TableCdcGraph` builder for sharded `TableActor` activation waves.
   *
   * Spawns and replays `BootstrapJournal` asynchronously before queueing on `asyncGraphActivation`,
   * eliminating blocking `Await.result` waits and `AdmissionBusy` timeout storms when hundreds of
   * cold tables wake concurrently on a single Worker pod.
   */
  def tableGraphForAsync(
      task: CdcTaskRequest,
      taskId: String,
      onClosed: () => Unit = () => ()): Future[TableCdcGraph] =
    Future
      .fromTry(scala.util.Try(captureRegistry.handle(task.captureId)))
      .flatMap { handle =>
        tableSessionFactory
          .createStreamingAsync(
            task,
            taskId,
            handle,
            asyncGraphActivation,
            stopJournal = _ ! BootstrapJournal.Stop,
            onGraphClosed = onClosed)
          .map { session =>
            session.graph.tailGraph.getOrElse {
              session.journal ! BootstrapJournal.Stop
              onClosed()
              throw new IllegalStateException(s"TableCdcGraph unavailable for task=$taskId")
            }
          }(system.executionContext)
      }(system.executionContext)

  /**
   * Executes bounded K drain, target ownership release, and durable `pekko_capture_drain_v1`
   * (`SEALED -> DRAINED -> RELEASED`) completion for a `CANCELING` task after its streaming
   * `TableActor` has stopped.
   */
  def runCancelDrain(task: CdcTaskRequest, taskId: String): Future[Done] =
    Future
      .fromTry(scala.util.Try(captureRegistry.handle(task.captureId)))
      .flatMap { handle =>
        tableSessionFactory
          .createAsync(
            task,
            taskId,
            handle,
            stopJournal = _ ! BootstrapJournal.Stop)
          .flatMap { session =>
            Future(scala.concurrent.blocking {
              try {
                session.runner.cancelStep()
                Done
              } finally {
                session.journal ! BootstrapJournal.Stop
              }
            })(graphBlockingEc)
          }(system.executionContext)
      }(system.executionContext)

  /**
   * Executes a single disjoint snapshot chunk range `(lower, upper]` directly on this Worker pod's
   * pooled source and target connections, enabling cluster-wide scan & upsert parallelism.
   */
  def executeSnapshotChunk(
      task: CdcTaskRequest,
      taskId: String,
      windowId: String,
      lower: Option[String],
      upper: String,
      pageRows: Int): Future[(String, Int, Long)] = Future {
    val t0     = System.nanoTime()
    val handle = captureRegistry.handle(task.captureId)
    val codec = new BootstrapRowCodec(
      handle.store.schema(task.table).getOrElse(throw new CdcPlatformException("SCHEMA_NOT_READY")).definition)
    val source = new BootstrapSnapshot(
      () => jdbcConnections.source(handle.settings),
      task.table,
      codec,
      handle.settings.bootstrapLimits.windowRows,
      handle.settings.bootstrapLimits.windowBytes)
    val targetEndpoint = settings.resolveTarget(task.targetId)
    val openTargetConn: () => java.sql.Connection = targetEndpoint match {
      case Some(ep) => () => jdbcConnections.target(ep)
      case None     => () => jdbcConnections.state(handle.settings)
    }
    val targetDialect = targetEndpoint.map(_.dialect).getOrElse("mysql")
    val activeProjOpt = task.columnProjection.filterNot(_.isIdentity).map { p =>
      p.copy(protectedPrimaryKeys = codec.primaryKeyColumns.toSet)
    }
    val target = new BootstrapTarget(
      openTargetConn,
      task.targetTable,
      codec,
      taskId,
      dialect = targetDialect,
      projectionOpt = activeProjOpt)
    val parts = windowId.stripPrefix(taskId + "_").split("_", -1)
    require(windowId.startsWith(taskId + "_") && parts.length == 3 && parts.forall(_.toLongOption.exists(_ >= 0)),
      "invalid distributed snapshot window")
    val scanned = target.withDirectWriter(parts.head.toLong) { writePage =>
      source.scanDirect(windowId, lower, upper, pageRows, () => stopping.get()) { (_, rows) =>
        writePage(rows)
      }
    }
    val elapsedMs = math.max(1L, (System.nanoTime() - t0) / 1000000L)
    CdcMetricsRegistry.recordSnapshotRows(scanned)
    val digest = MySQLCdcGroup.hash(s"$windowId|${lower.getOrElse("")}|$upper|$scanned")
    logger.info(
      "Distributed snapshot chunk completed on this Worker taskId={} table={} window={} rows={} elapsedMs={}",
      taskId.take(12),
      task.table,
      windowId.takeRight(10),
      Int.box(scanned),
      Long.box(elapsedMs))
    (digest, scanned, elapsedMs)
  }(graphBlockingEc)

  /**
   * Drives a table's BootstrapRunner (`B -> LOW/HIGH snapshot windows -> F finite replay -> ACTIVATING -> STREAMING`)
   * via a non-blocking tail-recursive `Future` + Pekko `after(...)` scheduler pipeline (zero `Thread.sleep` loops)
   * before handing off to the materialized `TableCdcGraph` tail stream.
   */
  def runBootstrapUntilStreaming(
      task: CdcTaskRequest,
      taskId: String,
      handingOff: () => Boolean = () => false,
      onPhase: (String, Option[String]) => Unit = (_, _) => (),
      onPhaseDetail: (String, Option[String], Option[String]) => Unit = (_, _, _) => (),
      onExhausted: Option[(BootstrapProgress, String) => Unit] = None,
      resumePaused: Option[(BootstrapProgress, () => BootstrapProgress) => BootstrapProgress] = None): Future[Done] = {
    val handle         = captureRegistry.handle(task.captureId)
    val schemaDeadline = System.nanoTime() + 30000000000L

    def awaitSchemaReady(): Future[Unit] =
      Future(blocking(handle.store.schema(task.table).nonEmpty))(graphBlockingEc).flatMap { ready =>
        if (ready || handingOff() || stopping.get() || System.nanoTime() >= schemaDeadline) Future.successful(())
        else after(250.millis, system.classicSystem.scheduler)(awaitSchemaReady())(system.executionContext)
      }(system.executionContext)

    awaitSchemaReady().flatMap { _ =>
      @volatile var lastErrorSummary: Option[String] = None
      // The *first* error of this run, kept separately from the last one.
      //
      // They are not interchangeable. A retry ladder turns an informative first failure into a cascade: the real
      // cause was `Table 'cdc_state.snapshot' doesn't exist`, and every retry after it reported `Circuit Breaker is
      // open; calls are failing fast`. Persisting only the last one therefore stored the symptom and discarded the
      // cause - the same shape as the budget code overwriting `capture_not_ready` on bench_k4_102433_r2.
      @volatile var firstErrorSummary: Option[String] = None
      @volatile var lastRecoveryCause: Option[String] = None
      val sessionFut = tableSessionFactory.createAsync(
        task,
        taskId,
        handle,
        stopJournal = _ ! BootstrapJournal.Stop,
        extraObserve = (ev: String, payload: JsObject) => {
          if (ev == "FAILURE") {
            payload.fields.get("error").collect { case JsString(err) => err }.foreach { err =>
              lastErrorSummary = Some(err)
              if (firstErrorSummary.isEmpty) firstErrorSummary = Some(err)
            }
          }
          // `RECOVERY_EXHAUSTED` names the condition the budget ran out on. Without it the operator is told
          // "automatic_recovery_exhausted: automatic_recovery_exhausted", which explains nothing.
          if (ev == "RECOVERY_EXHAUSTED") {
            payload.fields.get("lastReason").collect { case JsString(r) => r }.foreach { r =>
              // Never let the budget code overwrite a real cause. A second exhaustion emitted from an
              // already-paused state carries `lastReason = automatic_recovery_exhausted`, and it used to
              // replace the correct `capture_not_ready` captured moments earlier.
              if (r != ExecutionFailure.BudgetExhausted || lastRecoveryCause.isEmpty) lastRecoveryCause = Some(r)
            }
          }
        }
      )

      sessionFut.flatMap { session =>
        val runtime: TableCdcGraphRuntime = session.graph

        def finishWithProgress(current: BootstrapProgress): Future[Done] =
          if (current.phase == "STREAMING") {
            logger.info(
              "Bootstrap completed -> STREAMING taskId={} table={} target={} windows={} deltaAfter={}",
              taskId.take(12),
              task.table,
              task.targetTable,
              Long.box(current.index),
              Long.box(current.deltaAfter))
            onPhase("STREAMING", None)
            onPhaseDetail("STREAMING", None, None)
            Future.successful(Done)
          } else {
            val reason = current.failure.getOrElse(s"bootstrap ended in phase=${current.phase}")
            // Both codes and messages are retained; see `HaltDiagnosis` for why a message must never lose to a code
            // and why the first error of the run is kept alongside the last.
            val detail = HaltDiagnosis.detail(reason, lastRecoveryCause, firstErrorSummary, lastErrorSummary)
            val richCode = HaltDiagnosis.code(reason, detail)
            logger.warn(
              "Bootstrap halted taskId={} table={} phase={} code={} detail={}",
              taskId.take(12),
              task.table,
              current.phase,
              richCode,
              detail)
            onPhase(current.phase, Some(richCode))
            if (current.phase == "PAUSED" && reason == ExecutionFailure.BudgetExhausted && onExhausted.nonEmpty)
              onExhausted.foreach(_(current, detail))
            else onPhaseDetail(current.phase, Some(richCode), Some(detail))
            Future.failed(
              new IllegalStateException(s"bootstrap halted in phase=${current.phase} code=$richCode: $detail"))
          }

        // A `didWork = false` tick is normal for a few hundred milliseconds (waiting on a snapshot
        // window, a fence, an audit). It is pathological when it persists, and it used to be *silent*:
        // one table sat in `Scanning` for 180 s with zero output while its target already held every row,
        // which is indistinguishable from a hang. Log a warning on a bounded cadence so a stall becomes
        // visible within seconds, without flooding the log.
        val idleWarnEveryTicks = 40 // 40 x 250 ms = 10 s
        var idleTicks          = 0
        var idleWarned         = 0

        def noteIdle(current: BootstrapProgress): Unit = {
          idleTicks += 1
          if (idleTicks >= idleWarnEveryTicks) {
            idleWarned += 1
            idleTicks = 0
            logger.warn(
              "Bootstrap idle taskId={} table={} phase={} window={} planned={} lower==upper={} idleFor~{}s occurrences={}",
              taskId.take(12),
              task.table,
              current.phase,
              current.window.getOrElse("none"),
              Boolean.box(current.planned),
              Boolean.box(current.nextLower == current.upper),
              Long.box((idleWarnEveryTicks * 250L) / 1000L),
              idleWarned.toString)
          }
        }

        // A shard handoff is not a durable cancellation. Finish the current step before yielding.
        def driveStepsAsync(continuation: Option[BootstrapProgress], lastPhase: String): Future[Done] =
          if (handingOff()) Future.failed(new java.util.concurrent.CancellationException("table handoff"))
          else runtime
            .stepAsync(() => stopping.get(), continuation)(graphBlockingEc)
            .flatMap { result =>
              val current  = result.progress
              val nextCont = if (result.releaseConfirmed) Some(current) else continuation
              val nextLast =
                if (current.phase != lastPhase) {
                  logger.info(
                    "Bootstrap phase transition taskId={} table={} {} -> {} windowIndex={} deltaAfter={}",
                    taskId.take(12),
                    task.table,
                    lastPhase,
                    current.phase,
                    Long.box(current.index),
                    Long.box(current.deltaAfter))
                  onPhase(current.phase, current.failure)
                  current.phase
                } else lastPhase

              if (stopping
                  .get() || current.phase == "STREAMING" || current.phase == "PAUSED" || current.phase == "CANCELED") {
                finishWithProgress(current)
              } else if (!result.didWork) {
                noteIdle(current)
                val delayMs = math.max(50L, math.min(result.nextDelayMillis, 250L)).millis
                after(delayMs, system.classicSystem.scheduler)(driveStepsAsync(nextCont, nextLast))(
                  system.executionContext)
              } else {
                driveStepsAsync(nextCont, nextLast)
              }
            }(graphBlockingEc)

        val initFut = Future(blocking(runtime.state))(graphBlockingEc).flatMap { initial =>
          if (handingOff() || stopping.get()) Future.failed(new java.util.concurrent.CancellationException("table handoff"))
          else if (resumePaused.nonEmpty) {
            // Validate even a missing or already advanced checkpoint before allowing any work.
            val restored = resumePaused.get(initial, () => session.runner.resumeExhausted(initial.revision, initial.executionId))
            driveStepsAsync(Some(restored), restored.phase)
          } else if (initial.phase == "STREAMING") {
            logger.info(
              "Bootstrap already STREAMING taskId={} table={} target={} deltaAfter={}",
              taskId.take(12),
              task.table,
              task.targetTable,
              Long.box(initial.deltaAfter))
            onPhase("STREAMING", None)
            onPhaseDetail("STREAMING", None, None)
            Future.successful(Done)
          } else if (initial.phase == "PAUSED") {
            // A `PAUSED` bootstrap was halted deliberately and its diagnosis is already durable. Starting the
            // scheduler again cannot add information - it has no memory of the cause, so its single step
            // re-halts immediately and rewrites `failureDetail` with the bare budget code, destroying the
            // reason that was recorded correctly a second earlier. Return the stored diagnosis unchanged.
            logger.warn(
              "Bootstrap already PAUSED taskId={} table={} code={} - not restarting a halted bootstrap",
              taskId.take(12),
              task.table,
              initial.failure.getOrElse(ExecutionFailure.Unclassified))
            Future.failed(
              new IllegalStateException(
                s"bootstrap already halted phase=PAUSED code=${initial.failure.getOrElse(
                    ExecutionFailure.BudgetExhausted)}"))
          } else {
            logger.info(
              "Bootstrap starting taskId={} table={} target={} initialPhase={}",
              taskId.take(12),
              task.table,
              task.targetTable,
              initial.phase)
            driveStepsAsync(None, initial.phase)
          }
        }(graphBlockingEc)

        initFut.transformWith { outcome =>
          JournalGuardian.release(session.journal)
            .flatMap(_ => Future.fromTry(outcome))(system.executionContext)
        }(system.executionContext)
      }(system.executionContext)
    }(system.executionContext)
  }

  def requestStop(): Unit = {
    stopping.set(true)
    captureRegistry.requestStop()
  }

  def closeAndVerify(): Boolean = {
    requestStop()
    streamApplyAdmission.close()
    asyncGraphActivation.close()
    val released = captureRegistry.verifyReleased()
    if (released) {
      graphActivationPool.close()
      graphBlockingExecutor.shutdown()
      jdbcConnections.close()
    }
    released
  }
}
