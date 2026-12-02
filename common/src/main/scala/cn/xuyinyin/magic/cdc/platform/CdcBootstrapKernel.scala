package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap._
import cn.xuyinyin.magic.cdc.guardian.SnapshotGuardianWire
import cn.xuyinyin.magic.cdc.recovery.ExecutionFailure
import cn.xuyinyin.magic.cdc.savepoint.{CdcSavepointCoordinator, CdcSavepointHeader, CdcSavepointStore, TableCheckpointRef}
import cn.xuyinyin.magic.connectors.mysql.source.DebeziumEngineFactory
import cn.xuyinyin.magic.connectors.mysql.source.capture._
import org.apache.pekko.actor.typed.ActorSystem
import spray.json._

import java.sql.Connection
import java.util.concurrent.{Executors, ThreadFactory}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration._
import scala.util.control.NonFatal

/** Real kernel assembly; control/query rows never substitute for the existing T/J/D evidence. */
final class CdcBootstrapKernel(
    settings: CdcPlatformSettings,
    system: ActorSystem[_],
    observe: (String, JsObject) => Unit = (_, _) => (),
    engineFactory: DebeziumEngineFactory = DebeziumEngineFactory.real,
    managed: Boolean = false,
    private[cdc] val recoveryStore: Option[CdcTaskStore] = None,
    private[cdc] val freshAttest: Option[(SnapshotGuardianWire.WorkerAttestationContext, String) => SnapshotGuardianWire.VerifiedWorkerAttestation] =
      None,
    private[cdc] val fenceGuardStore: Option[CdcTaskStore] = None,
    private[cdc] val wrapSource: (String, Connection) => Connection = (_, c) => c,
    private[cdc] val savepointTasks: Option[CdcTaskStore] = None,
    private[cdc] val captureEnabled: Boolean = true)
    extends CdcPlatformKernel {

  private val logger                                                     = org.slf4j.LoggerFactory.getLogger(getClass)
  implicit private val actorEc: ExecutionContext                         = system.executionContext
  implicit private val scheduler: org.apache.pekko.actor.typed.Scheduler = system.scheduler
  private val stopping                                                   = new AtomicBoolean()

  // Per-table graphs perform JDBC reads and sink commits. Keep those blocking
  // operations off the Pekko Streams dispatcher so a locked table cannot stall
  // another table's graph or the runtime control loop.
  private val graphBlockingExecutor = Executors.newFixedThreadPool(
    math.max(1, settings.limits.snapshotSteps + settings.limits.tailSteps),
    new ThreadFactory {
      def newThread(r: Runnable): Thread = { val t = new Thread(r, "cdc-graph-blocking"); t.setDaemon(true); t }
    })
  private val graphBlockingEc: ExecutionContext = ExecutionContext.fromExecutorService(graphBlockingExecutor)

  private val jdbcConnections = new CdcJdbcConnections(managed)
  private val admission = new BootstrapAdmission(
    settings.limits.snapshotSteps,
    settings.limits.snapshotSteps + settings.limits.tailSteps,
    settings.limits.snapshotSteps + settings.limits.tailSteps)
  private val tableSessionFactory =
    new CdcTableSessionFactory(system, managed, recoveryStore, jdbcConnections, admission, graphBlockingEc, observe)
  private val captureRegistry =
    new CdcCaptureRegistry(settings, system, jdbcConnections, observe, engineFactory, managed, recoveryStore, fenceGuardStore, captureEnabled, stopping)
  private val sessionRegistry     = new CdcTableSessionRegistry(system, settings.limits, stopping)
  private val recoveryCoordinator = new CdcRecoveryCoordinator(system, recoveryStore, freshAttest, wrapSource, captureRegistry)
  private val savepointStore      = savepointTasks.map(s => new CdcSavepointStore(s.open))

  override def createSavepoint(captureId: String, savepointId: String, ownerEpoch: String): CdcSavepointHeader = synchronized {
    val capture   = captureRegistry.handle(captureId)
    val tasks     = savepointTasks.getOrElse(throw new CdcPlatformException("SAVEPOINT_UNAVAILABLE"))
    val manifests = savepointStore.get
    new CdcSavepointCoordinator(tasks, manifests, capture.reader, capture.settings.sourceLineage, ownerEpoch).create(savepointId)
  }

  override def restoreSavepoint(savepointId: String): Option[(CdcSavepointHeader, Vector[TableCheckpointRef])] =
    savepointStore.flatMap(_.readSealed(savepointId))

  override def captures: Vector[CdcCaptureView] = captureRegistry.captures

  def resourceEvidence: JsObject = JsObject(
    "cachedJournals"     -> JsNumber(sessionRegistry.cachedCount),
    "creatingSessions"   -> JsNumber(sessionRegistry.creatingCount),
    "peakCachedJournals" -> JsNumber(sessionRegistry.peakCount),
    "configuredCaptures" -> JsNumber(settings.captures.size),
    "liveCaptures"       -> JsNumber(captureRegistry.liveCount))

  def captureReleaseEvidence: Vector[(String, CaptureReleaseEvidence)] = captureRegistry.releaseEvidence

  override def gcEnabled: Boolean                                      = captureRegistry.gcEnabled
  override def gcViews: Vector[JsObject]                               = captureRegistry.gcViews
  override def maintainGc(attempt: String, stop: () => Boolean): Unit  = captureRegistry.maintainGc(attempt, stop)
  override def prepareManagedManifest(): String                        = captureRegistry.prepareManagedManifest()
  override def start(): Unit                                           = captureRegistry.start()
  override def dispatchCaptureIds: Set[String]                         = captureRegistry.dispatchCaptureIds
  override def recoveryCaptureIds: Set[String]                         = captureRegistry.recoveryCaptureIds
  override def admissibleTasks(pool: String): Option[Set[String]]      = sessionRegistry.admissibleTasks(pool)

  override def run(
      task: CdcTaskRequest,
      id: String,
      cancel: Boolean,
      continuation: Option[BootstrapProgress],
      stop: () => Boolean,
      workPool: String): CdcKernelOutcome =
    runWithContinuation(task, id, cancel, continuation, true, stop, workPool)

  override def runWithContinuation(
      task: CdcTaskRequest,
      id: String,
      cancel: Boolean,
      continuation: Option[BootstrapProgress],
      sameOwner: Boolean,
      stop: () => Boolean,
      workPool: String): CdcKernelOutcome = {
    // A parked tail needs no Journal/Actor/validation session. The immutable clean
    // progress belongs to this runtime owner; an interrupted JVM never receives it.
    val gc        = captureRegistry.gc(task.captureId)
    val gcRequest = if (cancel) None else gc.flatMap(_.requested(id))
    if (gcRequest.isEmpty && sameOwner && !cancel && continuation.exists(_.phase == "STREAMING") && !sessionRegistry.contains(id)) {
      val capture = captureRegistry.handle(task.captureId)
      val p       = continuation.get
      if (capture.store.readForConsumer(id, p.deltaAfter, 1, CaptureConsumerIdentity.bootstrap(capture.store.captureId, id, task.generation)).isEmpty)
        return CdcKernelOutcome(p, true, false, true, settings.limits.tailDelayMillis, None)
    }

    val session = sessionRegistry.acquireOrCreate(
      id,
      workPool,
      stop,
      createSession = () => tableSessionFactory.create(task, id, workPool, captureRegistry.handle(task.captureId), sessionRegistry.stopJournal),
      onCreateFailure = observeFailure(id, _))

    try {
      val captureSettings = settings.captures.find(_.id == task.captureId).getOrElse(throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
      recoveryCoordinator.prepareSession(captureSettings, task, id, cancel, session.journal)
      if (cancel) Await.result(new BootstrapJournalAccess(session.journal).cancel(), 10.seconds)

      gcRequest.foreach { floor =>
        if (session.graph.state.phase == "STREAMING" && !gc.get.covered(session.graph.state, floor)) session.graph.requestGcCheckpoint()
      }
      val result = session.graph.step(stop, continuation)
      logger.info("CDC graph step completed task={} phase={} didWork={} validationComplete={}", id, result.progress.phase, result.didWork, result.validationComplete)

      if (result.progress.phase == "STREAMING" && result.validationComplete && !session.graph.gcCheckpointRequested)
        gcRequest.filter(f => gc.get.covered(result.progress, f)).foreach { _ =>
          try gc.get.publish(id, session.graph.gcPublisher)
          catch {
            case NonFatal(e) =>
              if (!ExecutionFailure.from(e, "gc-publication").releaseConfirmed) throw e
              val detail = (e.getClass.getSimpleName + ":" + Option(e.getMessage).getOrElse("")).take(256)
              observe("GC_PUBLICATION_DEFERRED", JsObject("taskId" -> JsString(id), "error" -> JsString(detail)))
          }
        }

      val proof = if (result.progress.phase == "STREAMING" && result.validationComplete) session.target.activation else None
      // A STREAMING result is a durable transition, not the end of the
      // session. Once the tail graph is materialized it still needs the same
      // Journal actor for ACK/L progress. Releasing that actor here makes the
      // first sink commit succeed and the following Journal persist fail,
      // leaving the target one batch behind with no visible runtime error.
      val graphOwnsSession = result.progress.phase == "STREAMING" && session.graph.materializedActive
      if ((result.validationComplete && !graphOwnsSession) || result.terminal || result.paused)
        sessionRegistry.releaseSession(id, session)

      CdcKernelOutcome(result.progress, result.releaseConfirmed, result.didWork, result.validationComplete, result.nextDelayMillis, proof)
    } catch {
      case e: CdcKernelDeferred =>
        // A deferred attempt has not entered the table graph. Do not retain a
        // Journal/graph session across the retry, otherwise a reservation or
        // a recovery gate left by the previous owner can make every later
        // attempt defer against the same stale session.
        try sessionRegistry.releaseSession(id, session)
        catch { case release: Throwable => release.addSuppressed(e); throw release }
        throw e
      case e: Throwable =>
        observeFailure(id, e)
        if (ExecutionFailure.from(e, "cdc-kernel").releaseConfirmed) {
          try sessionRegistry.releaseSession(id, session)
          catch { case release: Throwable => release.addSuppressed(e); throw release }
        }
        throw e
    }
  }

  override def requestStop(): Unit = {
    stopping.set(true)
    sessionRegistry.stopAllMaterialized()
    captureRegistry.requestStop()
  }

  override def closeAndVerify(): Boolean = {
    requestStop()
    val sessionsReleased = sessionRegistry.closeAllAndVerify()
    val capturesReleased = captureRegistry.verifyReleased()
    val released         = sessionsReleased && capturesReleased
    if (released) graphBlockingExecutor.shutdown()
    released
  }

  private def observeFailure(id: String, e: Throwable): Unit = {
    val failure = ExecutionFailure.from(e, "cdc-kernel")
    val causes  = Iterator.iterate(Option(e))(_.flatMap(x => Option(x.getCause))).takeWhile(_.nonEmpty).flatten.take(8).toVector
    val sql     = causes.collectFirst { case x: java.sql.SQLException => JsString(Option(x.getSQLState).getOrElse("")) }.getOrElse(JsNull)
    val frames  = causes.flatMap(_.getStackTrace.take(4)).take(12).map(f => JsString(s"${f.getClassName}.${f.getMethodName}:${f.getLineNumber}"))
    try
      observe(
        "KERNEL_FAILURE",
        JsObject(
          "taskId"           -> JsString(id),
          "code"             -> JsString(failure.code),
          "releaseConfirmed" -> JsBoolean(failure.releaseConfirmed),
          "classes"          -> JsArray(causes.map(x => JsString(x.getClass.getName))),
          "frames"           -> JsArray(frames),
          "sqlState"         -> sql))
    catch { case NonFatal(_) => () }
  }
}
