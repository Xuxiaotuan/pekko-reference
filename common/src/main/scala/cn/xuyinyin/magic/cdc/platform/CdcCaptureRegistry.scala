package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap.BootstrapJdbc
import cn.xuyinyin.magic.cdc.guardian.ManagedCdcJdbc
import cn.xuyinyin.magic.connectors.mysql.source.DebeziumEngineFactory
import cn.xuyinyin.magic.connectors.mysql.source.capture._
import org.apache.pekko.actor.typed.ActorSystem
import spray.json._

import java.sql.Connection
import java.util.concurrent.{Executors, ThreadFactory, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable
import scala.concurrent.Future
import scala.util.control.NonFatal

/**
 * Owns capture domain lifecycle: startup validation, Reader/GC initialization,
 * periodic health/evidence refresh, managed manifest verification and release checks.
 */
private[platform] final class CdcCaptureRegistry(
    settings: CdcPlatformSettings,
    system: ActorSystem[_],
    jdbcConnections: CdcJdbcConnections,
    observe: (String, JsObject) => Unit,
    engineFactory: DebeziumEngineFactory,
    managed: Boolean,
    recoveryStore: Option[CdcTaskStore],
    fenceGuardStore: Option[CdcTaskStore],
    captureEnabled: Boolean,
    stopping: AtomicBoolean) {

  private val refresh = Executors.newSingleThreadScheduledExecutor(new ThreadFactory {
    def newThread(r: Runnable): Thread = { val t = new Thread(r, "cdc-capture-evidence"); t.setDaemon(true); t }
  })

  private val capturesById           = mutable.Map.empty[String, CdcCaptureHandle]
  private val gcById                 = mutable.Map.empty[String, CdcGcCoordinator]
  private val recoveryOnly           = mutable.Set.empty[String]
  private val recoveryReady          = mutable.Set.empty[String]
  private val closing                = mutable.Map.empty[String, Future[CaptureReleaseEvidence]]
  private val nextEvidence           = mutable.Map.empty[String, Long]
  @volatile private var observations = Map.empty[String, Long]
  @volatile private var captureViews = settings.captures.map(c => CdcCaptureView(c.id, c.source.database, "NEW", "WAITING", None))

  def liveCount: Int = synchronized(capturesById.size)

  def handle(captureId: String): CdcCaptureHandle = synchronized {
    capturesById.getOrElse(captureId, throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
  }

  def gc(captureId: String): Option[CdcGcCoordinator] = synchronized(gcById.get(captureId))

  def isRecoveryOnly(captureId: String): Boolean = synchronized(recoveryOnly.contains(captureId))

  def captures: Vector[CdcCaptureView] = {
    if (stopping.get()) captureViews.map(_.copy(readiness = "STOPPING", runtimeHealth = "UNKNOWN"))
    else if (!captureEnabled) captureViews
    else { val current = System.nanoTime(); captureViews.map(v => CdcCaptureHealth.current(v, observations.get(v.captureId), current)) }
  }

  def dispatchCaptureIds: Set[String] =
    if (!captureEnabled) settings.captures.map(_.id).toSet
    else captures.filter(c => c.readiness == "ADMISSION_READY" && c.runtimeHealth == "HEALTHY").map(_.captureId).toSet

  def recoveryCaptureIds: Set[String] = synchronized(recoveryOnly.toSet)

  def gcEnabled: Boolean = captureEnabled && settings.captures.exists(_.gc.nonEmpty)

  def gcViews: Vector[JsObject] = synchronized(gcById.values.toVector).map(_.status)

  def maintainGc(attempt: String, stop: () => Boolean): Unit = {
    val ready = dispatchCaptureIds
    synchronized(gcById.toVector).filter(x => ready(x._1)).foreach(_._2.tick(attempt, stop))
  }

  def releaseEvidence: Vector[(String, CaptureReleaseEvidence)] = synchronized(capturesById.toVector.collect {
    case (id, c) if closing.contains(id) => id -> c.reader.releaseEvidence
  })

  def prepareManagedManifest(): String = {
    require(managed, "resource manifest is only valid for a managed owner")
    val context = ManagedCdcJdbc.context.getOrElse(throw new IllegalStateException("managed owner bootstrap missing"))
    val records = Vector.newBuilder[(String, String, String)]
    def record(open: () => Connection, expected: String): Unit = {
      val c = open()
      try {
        val (uuid, _, _) = ManagedCdcJdbc.databaseIdentity(c)
        require(uuid == expected, "managed manifest database identity changed")
        val endpoint  = ManagedCdcJdbc.endpoint(c.getMetaData.getURL)
        val user      = ManagedCdcJdbc.databaseUser(c)
        val ownership = context
        require(ownership.databaseUsers(context.identity.bootId, endpoint)(user), "managed account registration missing")
        records += ((endpoint, uuid, user))
      } finally c.close()
    }
    settings.captures.foreach { cfg =>
      record(() => jdbcConnections.state(cfg), cfg.stateLineage)
      record(() => jdbcConnections.captureLog(cfg), cfg.stateLineage)
      cfg.materialState.foreach(_ => record(() => jdbcConnections.material(cfg), cfg.stateLineage))
      cfg.gc.foreach(_ => record(() => jdbcConnections.gc(cfg), cfg.stateLineage))
      record(() => jdbcConnections.source(cfg), cfg.sourceLineage)
      if (cfg.sourceObserverUsername.nonEmpty) record(() => jdbcConnections.source(cfg, observer = true), cfg.sourceLineage)
      if (cfg.sourceControllerUsername.nonEmpty) record(() => jdbcConnections.source(cfg, controller = true), cfg.sourceLineage)
    }
    val journal     = system.settings.config.getConfig("pekko-persistence-jdbc.shared-databases.slick.db")
    val journalUrl  = journal.getString("url")
    val endpoint    = ManagedCdcJdbc.endpoint(journalUrl)
    val journalUuid = context.routes.getOrElse(endpoint, throw new IllegalStateException("managed journal endpoint missing"))
    val journalUser = journal.getString("user")
    val ownership   = context
    require(
      ownership.instances(context.identity.bootId).exists(i => i._1 == endpoint && i._2 == journalUuid) &&
        ownership.databaseUsers(context.identity.bootId, endpoint)(journalUser),
      "managed journal registration missing")
    if (settings.captures.exists(_.materialState.nonEmpty)) {
      val scheduling         = system.settings.config.getConfig("pekko.workflow.table-scheduling.jdbc")
      val schedulingEndpoint = ManagedCdcJdbc.endpoint(scheduling.getString("url"))
      val schedulingUuid     = context.routes.getOrElse(schedulingEndpoint, throw new IllegalStateException("managed scheduling endpoint missing"))
      settings.requireMaterialInfrastructureIsolation(Vector(journalUuid -> journalUser, schedulingUuid -> scheduling.getString("username")))
    }
    records += ((endpoint, journalUuid, journalUser))
    val entries = records.result().distinct.sortBy(x => (x._1, x._2, x._3)).map { case (host, uuid, user) =>
      JsObject("endpoint" -> JsString(host), "serverUuid" -> JsString(uuid), "user" -> JsString(user))
    }
    JsObject("version" -> JsNumber(1), "accounts" -> JsArray(entries)).compactPrint
  }

  def start(): Unit = {
    require(!stopping.get(), "CDC kernel stopping")
    val enabledV2 = settings.captures.filter(_.sourceFenceV2).map(_.id).toSet
    validatePersistedFence(enabledV2)
    val deferred = loadDeferredCaptures(enabledV2)
    var continue = true
    settings.captures.foreach { cfg =>
      if (continue) continue = initializeCapture(cfg, deferred)
    }
    scheduleEvidenceRefresh()
  }

  def startWithRecoveryGate(captureId: String, gate: CdcTaskStore.ReaderRecoveryGate): Unit = {
    val reader = synchronized(capturesById(captureId).reader)
    reader.installRecoveryGate(gate)
    reader.start()
    awaitCaptureReady(captureId, reader)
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
    // A live binlog socket is only transport readiness. BootstrapRunner must
    // wait for the persisted checkpoint/ACK admission guard as well, otherwise
    // it repeatedly returns QUEUED while the recovery Reader is already alive.
    // The durable L/D admission proof and a live binlog socket are both
    // required before the capture can enter the scheduler's healthy set.
    def ready = reader.bootstrapReady && reader.streamingConnected.contains(true)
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
    synchronized { recoveryOnly.remove(captureId); recoveryReady.add(captureId) }
    markCaptureReady(captureId)
  }

  private def validatePersistedFence(enabledV2: Set[String]): Unit = {
    // Even direct unmanaged construction must inspect the configured state DB.
    // Missing guard tables fail closed instead of implying v1.
    val guard = fenceGuardStore
      .orElse(recoveryStore)
      .getOrElse(new CdcTaskStore(() => jdbcConnections.state(settings.captures.head), settings.limits))
    val persisted = guard.persistedFenceCaptures()
    require(persisted.subsetOf(enabledV2) && (managed || persisted.isEmpty), "persisted source fence cannot be downgraded")
  }

  private def loadDeferredCaptures(enabledV2: Set[String]): Map[String, String] = {
    val deferred = recoveryStore
      .map { store =>
        val attempt = store.ownerAttempt.filter(_._2 == "ACTIVE").map(_._1).getOrElse(throw new IllegalStateException("managed recovery owner missing"))
        store.recoveryOnlyCaptures(attempt)
      }
      .getOrElse {
        if (enabledV2.nonEmpty) throw new CdcPlatformException("SOURCE_FENCE_V2_UNAVAILABLE")
        else Map.empty[String, String]
      }
    require(deferred.keySet.subsetOf(enabledV2), "fenced recovery capture is not configured for v2")
    deferred
  }

  private def initializeCapture(cfg: CdcCaptureSettings, deferred: Map[String, String]): Boolean = {
    val capture = prepareCapture(cfg)
    if (stopping.get()) return false
    initializeGc(cfg, capture)
    if (stopping.get()) return false
    if (deferred.contains(cfg.id)) synchronized { recoveryOnly += cfg.id }
    else if (captureEnabled) startCapture(cfg, capture.reader)
    else markCaptureReady(cfg.id)
    !stopping.get()
  }

  private def prepareCapture(cfg: CdcCaptureSettings): CdcCaptureHandle = {
    validateCaptureAccounts(cfg)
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
      resourceObserver = Some(observer),
      authorizePendingB = recoveryStore.map(s => (offset: String, ids: Vector[String]) => s.authorizedBPermits(cfg.id, offset, ids)),
      sourceFenceRequired = cfg.sourceFenceV2,
      sourceFenceObserver = if (cfg.sourceFenceV2) Some(() => jdbcConnections.source(cfg, observer = true)) else None,
      sourceFenceUuid = if (cfg.sourceFenceV2) Some(cfg.sourceLineage) else None)
    if (!captureEnabled) reader.enableSharedLogOnly()
    val handle = CdcCaptureHandle(cfg, store, reader)
    val registered = synchronized {
      if (stopping.get()) false else { capturesById.update(cfg.id, handle); true }
    }
    if (!registered) { reader.requestClose(); throw new IllegalStateException("CDC kernel stopping") }
    handle
  }

  private def validateCaptureAccounts(cfg: CdcCaptureSettings): Unit = {
    if (cfg.sourceFenceV2)
      require(
        cfg.sourceObserverUsername.nonEmpty && cfg.sourceControllerUsername.nonEmpty &&
          Set(cfg.source.username, cfg.sourceObserverUsername.get, cfg.sourceControllerUsername.get).size == 3,
        "distinct source fence accounts required")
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
    // A live Debezium socket is not enough for ADMISSION_READY. L/D evidence
    // must be durable before the scheduler can dispatch a table.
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
            if (synchronized(recoveryReady.contains(c.settings.id))) {
              nextEvidence.update(c.settings.id, now + 2000L)
              CdcCaptureView(c.settings.id, c.settings.source.database, "ADMISSION_READY", "HEALTHY", None)
            } else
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
