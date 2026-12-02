package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap.BootstrapJdbc
import cn.xuyinyin.magic.connectors.mysql.source.DebeziumEngineFactory
import cn.xuyinyin.magic.connectors.mysql.source.capture._
import org.apache.pekko.actor.typed.ActorSystem
import spray.json._

import java.util.concurrent.{Executors, ThreadFactory, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable
import scala.concurrent.Future
import scala.util.control.NonFatal

/**
 * Owns capture domain lifecycle: Reader/GC initialization, periodic health/evidence
 * refresh, and release verification.
 */
private[platform] final class CdcCaptureRegistry(
    settings: CdcPlatformSettings,
    system: ActorSystem[_],
    jdbcConnections: CdcJdbcConnections,
    observe: (String, JsObject) => Unit,
    engineFactory: DebeziumEngineFactory,
    captureEnabled: Boolean,
    stopping: AtomicBoolean) {

  private val refresh = Executors.newSingleThreadScheduledExecutor(new ThreadFactory {
    def newThread(r: Runnable): Thread = { val t = new Thread(r, "cdc-capture-evidence"); t.setDaemon(true); t }
  })

  private val capturesById           = mutable.Map.empty[String, CdcCaptureHandle]
  private val gcById                 = mutable.Map.empty[String, CdcGcCoordinator]
  private val closing                = mutable.Map.empty[String, Future[CaptureReleaseEvidence]]
  private val nextEvidence           = mutable.Map.empty[String, Long]
  @volatile private var observations = Map.empty[String, Long]
  @volatile private var captureViews = settings.captures.map(c => CdcCaptureView(c.id, c.source.database, "NEW", "WAITING", None))

  def liveCount: Int = synchronized(capturesById.size)

  def handle(captureId: String): CdcCaptureHandle = synchronized {
    capturesById.getOrElse(captureId, throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
  }

  def gc(captureId: String): Option[CdcGcCoordinator] = synchronized(gcById.get(captureId))

  def captures: Vector[CdcCaptureView] = {
    if (stopping.get()) captureViews.map(_.copy(readiness = "STOPPING", runtimeHealth = "UNKNOWN"))
    else if (!captureEnabled) captureViews
    else { val current = System.nanoTime(); captureViews.map(v => CdcCaptureHealth.current(v, observations.get(v.captureId), current)) }
  }

  def dispatchCaptureIds: Set[String] =
    if (!captureEnabled) settings.captures.map(_.id).toSet
    else captures.filter(c => c.readiness == "ADMISSION_READY" && c.runtimeHealth == "HEALTHY").map(_.captureId).toSet

  def gcEnabled: Boolean = captureEnabled && settings.captures.exists(_.gc.nonEmpty)

  def gcViews: Vector[JsObject] = synchronized(gcById.values.toVector).map(_.status)

  def maintainGc(attempt: String, stop: () => Boolean): Unit = {
    val ready = dispatchCaptureIds
    synchronized(gcById.toVector).filter(x => ready(x._1)).foreach(_._2.tick(attempt, stop))
  }

  def releaseEvidence: Vector[(String, CaptureReleaseEvidence)] = synchronized(capturesById.toVector.collect {
    case (id, c) if closing.contains(id) => id -> c.reader.releaseEvidence
  })

  def start(): Unit = {
    require(!stopping.get(), "CDC kernel stopping")
    var continue = true
    settings.captures.foreach { cfg =>
      if (continue) continue = initializeCapture(cfg)
    }
    scheduleEvidenceRefresh()
  }

  def requestStop(): Unit = {
    refresh.shutdown()
    val all = synchronized(capturesById.values.toVector)
    all.foreach { c =>
      val request = c.reader.requestClose()
      synchronized { closing.getOrElseUpdate(c.settings.id, request) }
    }
  }

  def verifyReleased(): Boolean = {
    val all = synchronized(capturesById.values.toVector)
    val evidence = all.map { c =>
      val request = synchronized(closing.get(c.settings.id))
      if (request.exists(_.isCompleted) && c.reader.releaseEvidence.reusable) true
      else { c.reader.refreshRelease(); false }
    }
    evidence.forall(identity)
  }

  private def markCaptureReady(captureId: String): Unit = synchronized {
    captureViews =
      captureViews.map(view => if (view.captureId == captureId) view.copy(readiness = "ADMISSION_READY", runtimeHealth = "HEALTHY") else view)
  }

  private def awaitCaptureReady(captureId: String, reader: SharedMySQLCapture): Unit = {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30L)
    def ready    = reader.bootstrapReady && reader.streamingConnected.contains(true)
    while (!ready && System.nanoTime() < deadline) {
      reader.startupEvidence
      if (!ready) Thread.sleep(50L)
    }
    if (!ready) {
      val evidence = reader.startupEvidence
      observe(
        "CAPTURE_RECOVERY_READY_TIMEOUT",
        JsObject(
          "captureId"          -> JsString(captureId),
          "phase"              -> JsString(evidence.phase),
          "snapshot"           -> JsString(evidence.snapshot),
          "currentCheckpoint"  -> JsString(evidence.currentCheckpoint),
          "durableAck"         -> JsNumber(evidence.durableAck),
          "confirmedAck"       -> JsNumber(evidence.confirmedAck),
          "streamingConnected" -> reader.streamingConnected.map(JsBoolean(_)).getOrElse(JsNull)))
      throw new CdcKernelDeferred
    }
    markCaptureReady(captureId)
  }

  private def initializeCapture(cfg: CdcCaptureSettings): Boolean = {
    val capture = prepareCapture(cfg)
    if (stopping.get()) return false
    initializeGc(cfg, capture)
    if (stopping.get()) return false
    if (captureEnabled) startCapture(cfg, capture.reader)
    else markCaptureReady(cfg.id)
    !stopping.get()
  }

  private def prepareCapture(cfg: CdcCaptureSettings): CdcCaptureHandle = {
    jdbcConnections.requireStateIdentity(cfg)
    val store = new MySQLCaptureStore(() => jdbcConnections.captureLog(cfg), cfg.id, cfg.sourceLineage, cfg.maxLogBytes)
    store.initialize()
    val observer = CaptureResourceObserver.exclusiveAccounts(
      () => jdbcConnections.source(cfg, observer = true),
      () => jdbcConnections.state(cfg),
      cfg.source.username,
      cfg.sdkState.username,
      cfg.sourceLineage,
      cfg.stateLineage)
    val reader = new SharedMySQLCapture(
      cfg.source,
      cfg.sdkState.copy(jdbcUrl = CdcJdbc.withTimeouts(cfg.sdkState.jdbcUrl)),
      store,
      engineFactory,
      (kind, data) => observe(kind, JsObject(data.fields + ("captureId" -> JsString(cfg.id)))),
      resourceObserver = Some(observer))
    if (!captureEnabled) reader.enableSharedLogOnly()
    val handle = CdcCaptureHandle(cfg, store, reader)
    val registered = synchronized {
      if (stopping.get()) false else { capturesById.update(cfg.id, handle); true }
    }
    if (!registered) { reader.requestClose(); throw new IllegalStateException("CDC kernel stopping") }
    handle
  }

  private def initializeGc(cfg: CdcCaptureSettings, capture: CdcCaptureHandle): Unit = {
    if (captureEnabled) cfg.gc.foreach { _ =>
      val gc = new CdcGcCoordinator(
        cfg,
        capture.store,
        capture.reader,
        () => jdbcConnections.state(cfg),
        () => jdbcConnections.gc(cfg),
        system,
        settings.captures.map(_.id).toSet,
        observe)
      synchronized { gcById.update(cfg.id, gc) }
      val root  = new BootstrapJdbc(() => jdbcConnections.state(cfg))
      val owner = root.connection(c => root.query(c, "SELECT owner_attempt FROM pekko_cdc_owner_v1 WHERE platform_id='default'").head("owner_attempt"))
      gc.initialize(owner, () => stopping.get())
    }
  }

  private def startCapture(cfg: CdcCaptureSettings, reader: SharedMySQLCapture): Unit = {
    reader.start()
    awaitCaptureReady(cfg.id, reader)
  }

  private def scheduleEvidenceRefresh(): Unit = {
    if (!stopping.get())
      try refresh.scheduleWithFixedDelay(new Runnable { def run(): Unit = refreshCaptures() }, 0L, 250L, TimeUnit.MILLISECONDS)
      catch { case _: java.util.concurrent.RejectedExecutionException if stopping.get() => () }
  }

  private def refreshCaptures(): Unit = {
    if (!captureEnabled) return
    if (!stopping.get()) {
      val current = synchronized(capturesById.values.toVector)
      val now     = System.currentTimeMillis()
      current.foreach { c =>
        if (nextEvidence.getOrElse(c.settings.id, 0L) <= now) {
          val view =
            try {
              val e = c.reader.startupEvidence
              nextEvidence.update(c.settings.id, now + (if (e.phase == "ADMISSION_READY") 2000L else 250L))
              CdcCaptureView(
                c.settings.id,
                c.settings.source.database,
                e.phase,
                if (e.phase == "ADMISSION_READY" && c.reader.streamingConnected.contains(true)) "HEALTHY"
                else if (e.phase == "STARTING") "STARTING"
                else "UNKNOWN",
                e.reasonCode)
            } catch {
              case NonFatal(_) => CdcCaptureView(c.settings.id, c.settings.source.database, "UNKNOWN", "UNKNOWN", Some("CAPTURE_UNAVAILABLE"))
            }
          observations = observations.updated(c.settings.id, System.nanoTime())
          captureViews = captureViews.map(old => if (old.captureId == view.captureId) view else old)
        }
      }
    }
  }
}
