package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.cluster.{
  CaptureLease,
  CaptureRuntimeControl,
  CaptureSubscriptionRequest,
  CaptureSubscriptionResult,
  CdcRuntimeLeaseStore
}
import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, CdcPlatformSettings}
import cn.xuyinyin.magic.cdc.jdbc.{CdcBlockingExecutors, CdcConnectionPool, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.spi.SourceCaptureEngine
import cn.xuyinyin.magic.cdc.telemetry.WormholeHeartbeatDatamarker

import org.slf4j.LoggerFactory

import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.control.NonFatal

object CdcCaptureRuntime {
  final private[cdc] case class Entry(
      config: CdcCaptureSettings,
      lease: CaptureLease,
      store: MySQLCaptureStore,
      reader: SourceCaptureEngine)

  private[cdc] def requireIncarnation(current: CaptureLease, requested: String): CaptureLease = {
    require(requested.nonEmpty && requested == current.incarnation, "capture incarnation is stale")
    current
  }
}

/**
 * Capture domain lifecycle manager owning `SharedMySQLCapture` readers and shared log `L`.
 *
 * Periodic lease renewal and three-tier log garbage collection are driven declaratively by Pekko
 * Actor `Behaviors.withTimers` inside [[CaptureDomainSharding]] (and [[cn.xuyinyin.magic.cdc.capture.cluster.CaptureGuardian]]
 * in standalone mode) — zero Java `ScheduledExecutorService` threads.
 */
final class CdcCaptureRuntime(
    settings: CdcPlatformSettings,
    leases: CdcRuntimeLeaseStore,
    onGroupsAppended: Vector[PushedCaptureGroup] => Unit = _ => (),
    onRemotePauseTask: (String, String) => Unit = (_, _) => (),
    autoRouteEvaluatorOpt: Option[CdcAutoRouteEvaluator] = None
  )(implicit ec: ExecutionContext)
    extends CaptureRuntimeControl with AutoCloseable {
  import CdcCaptureRuntime.Entry

  private val logger         = LoggerFactory.getLogger(getClass)
  private val leaseTtlMillis = 5000L
  private val initialized    = new AtomicBoolean(false)
  private val entries        = mutable.Map.empty[String, Entry]
  private val incarnation    = UUID.randomUUID().toString

  def runtimeIncarnation: String = incarnation

  private val domainBlockingPool     = CdcBlockingExecutors.create("cdc-capture-domain-io", fallbackThreads = 4)
  private val domainBlockingExecutor = domainBlockingPool.executor
  private[capture] val domainBlockingEc: ExecutionContext = domainBlockingPool.ec

  private val pools = new CdcConnectionPool(
    CdcPoolSettings(
      maxPoolSize = 3,
      minIdle = 0,
      connectionTimeoutMs = 15000L,
      idleTimeoutMs = 15000L,
      maxLifetimeMs = 120000L,
      poolNamePrefix = "cdc-capture"))

  private def openState(config: CdcCaptureSettings): Connection =
    pools.open("sdk-state", config.sdkState.jdbcUrl, config.sdkState.username, config.sdkState.password)

  private def openControl(config: CdcCaptureSettings): Connection =
    pools.open("control", config.controlState.jdbcUrl, config.controlState.username, config.controlState.password)

  private def openSource(config: CdcCaptureSettings): Connection = {
    val sourceUrl =
      if (config.sourceDialect == "postgres")
        s"jdbc:postgresql://${config.source.host}:${config.source.port}/${config.source.database}?connectTimeout=5&socketTimeout=30"
      else
        s"jdbc:mysql://${config.source.host}:${config.source.port}/${config.source.database}" +
          "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&connectTimeout=5000&socketTimeout=5000"
    pools.open("source", sourceUrl, config.source.username, config.source.password, maxPoolSize = 2)
  }

  private def openExternalTarget(targetId: String): Option[Connection] =
    settings.targets.find(_.id == targetId).map { ep =>
      pools.open(s"target-${ep.id}", ep.jdbcUrl, ep.username, ep.password, maxPoolSize = 2)
    }

  private val reconciler =
    new CaptureSubscriptionReconciler(incarnation, openControl, openExternalTarget)(domainBlockingEc)
  private val gc = new CaptureGarbageCollector(
    openState = openState,
    openControl = openControl,
    publishSubscription = (e, sub) => reconciler.publishSubscription(e, sub),
    onSubscriptionPaused = onRemotePauseTask
  )

  private def sourceLockFree(config: CdcCaptureSettings, ownerAttempt: String): Boolean = {
    val connection = openSource(config)
    val sql =
      if (config.sourceDialect == "postgres")
        "SELECT CASE WHEN COUNT(*) = 0 THEN NULL ELSE 1 END FROM pg_locks WHERE locktype = 'advisory' AND objid = hashtext(?)"
      else "SELECT IS_USED_LOCK(?)"
    val statement = connection.prepareStatement(sql)
    try {
      statement.setString(1, s"pekko_capture_${config.id}_${ownerAttempt}")
      val result = statement.executeQuery()
      try result.next() && result.getObject(1) == null
      finally result.close()
    } finally { statement.close(); connection.close() }
  }

  private def sourceTransactionsDrained(config: CdcCaptureSettings): Boolean = {
    val connection = openSource(config)
    val sql =
      if (config.sourceDialect == "postgres")
        "SELECT COUNT(*) FROM pg_stat_activity WHERE usename = ? AND state = 'idle in transaction' AND pid <> pg_backend_pid()"
      else
        "SELECT COUNT(*) FROM information_schema.innodb_trx t JOIN information_schema.processlist p ON p.ID=t.trx_mysql_thread_id WHERE p.USER=?"
    val statement = connection.prepareStatement(sql)
    try {
      statement.setString(1, config.source.username)
      val result = statement.executeQuery()
      try result.next() && result.getLong(1) == 0L
      finally result.close()
    } finally { statement.close(); connection.close() }
  }

  private def acquireLease(config: CdcCaptureSettings): Option[CaptureLease] =
    leases.acquireCapture(config.id, config.sourceLineage, incarnation).orElse {
      leases.currentCapture(config.id).flatMap { snapshot =>
        if (Set("ACQUIRING", "ACTIVE", "UNKNOWN")(snapshot.state) &&
          sourceLockFree(config, snapshot.lease.ownerAttempt) && sourceTransactionsDrained(config)) {
          require(leases.releaseCapture(snapshot.lease, "STOPPED"), "stale capture owner changed during recovery")
          logger.warn(
            "CDC capture owner recovered after source lock release capture={} oldAttempt={}",
            config.id,
            snapshot.lease.ownerAttempt)
          leases.acquireCapture(config.id, config.sourceLineage, incarnation)
        } else None
      }
    }

  private def entry(captureId: String): Entry =
    entries.getOrElse(captureId, throw new IllegalArgumentException("capture runtime is not started: " + captureId))

  def ensureInitialized(): Unit =
    if (initialized.compareAndSet(false, true)) {
      leases.initialize()
    }

  /**
   * Driven by `CaptureDomainActor` 1s `Behaviors.withTimers` tick on `domainBlockingEc`.
   * If lease renewal fails, drains `e.reader.requestClose()` asynchronously BEFORE returning `false`
   * so `CaptureDomainActor` never starts a replacement `SharedMySQLCapture` while the old one is still closing.
   */
  def tickDomainHeartbeatAsync(captureId: String): Future[Boolean] =
    Future(scala.concurrent.blocking {
      synchronized(entries.get(captureId)) match {
        case None => Future.successful(false)
        case Some(e) =>
          if (!leases.renewCapture(e.lease, leaseTtlMillis)) {
            synchronized { entries.remove(captureId); () }
            e.reader
              .requestClose()
              .transform { _ =>
                leases.releaseCapture(e.lease, "UNKNOWN")
                scala.util.Success(false)
              }(domainBlockingEc)
          } else {
            reconciler.scheduleReconcile(e)
            if (e.reader.bootstrapReady) {
              WormholeHeartbeatDatamarker.pulseIfDue(captureId, () => openSource(e.config))
            }
            Future.successful(e.reader.failure.isEmpty)
          }
      }
    })(domainBlockingEc).flatten

  def tickDomainHeartbeat(captureId: String): Unit = {
    Await.result(tickDomainHeartbeatAsync(captureId), Duration(15, "seconds"))
    ()
  }

  /** Driven by `CaptureDomainActor` 15s `Behaviors.withTimers` tick on `domainBlockingEc`. */
  def tickDomainGc(captureId: String): Unit = {
    val opt = synchronized(entries.get(captureId))
    opt.foreach(gc.runDomainCycle)
  }

  def tickAllDomainsHeartbeat(): Unit =
    synchronized(entries.keys.toVector).foreach(tickDomainHeartbeat)

  def tickAllDomainsGc(): Unit =
    synchronized(entries.keys.toVector).foreach(tickDomainGc)

  override def acquire(captureId: String, sourceLineage: String, requestedIncarnation: String): Future[CaptureLease] =
    Future {
      synchronized {
        entries
          .get(captureId)
          .map(e => CdcCaptureRuntime.requireIncarnation(e.lease, requestedIncarnation))
          .getOrElse(
            leases
              .acquireCapture(captureId, sourceLineage, requestedIncarnation)
              .getOrElse(throw new IllegalStateException("capture owner is not available: " + captureId)))
      }
    }

  override def renew(lease: CaptureLease): Future[Boolean] = Future(leases.renewCapture(lease, leaseTtlMillis))

  override def ensureSubscription(request: CaptureSubscriptionRequest): Future[CaptureSubscriptionResult] = Future {
    synchronized {
      val e = entry(request.captureId)
      require(leases.renewCapture(e.lease, leaseTtlMillis), "capture lease is stale")
      val subscription = e.reader.subscribe(request.requestId, request.tableName, request.generation)
      reconciler.publishSubscription(e, subscription)
      CaptureSubscriptionResult(
        request.captureId,
        subscription.requestId,
        subscription.table,
        subscription.generation,
        subscription.status)
    }
  }

  override def cancelSubscription(
      captureId: String,
      requestId: String,
      reason: String): Future[CaptureSubscriptionResult] = Future {
    synchronized {
      val e = entry(captureId)
      require(reason.nonEmpty, "cancellation reason is required")
      require(leases.renewCapture(e.lease, leaseTtlMillis), "capture lease is stale")
      val current = e.store
        .subscription(requestId)
        .getOrElse(throw new IllegalArgumentException("unknown subscription: " + requestId))
      current.status match {
        case "B_PENDING"                    => e.reader.cancelPending(requestId)
        case "CAPTURE_READY"                => e.reader.unsubscribe(requestId)
        case "CAPTURE_STOPPED" | "CANCELED" => ()
        case other => throw new IllegalStateException("subscription cannot be canceled from " + other)
      }
      val result = e.store.subscription(requestId).getOrElse(current)
      reconciler.publishSubscription(e, result)
      CaptureSubscriptionResult(captureId, result.requestId, result.table, result.generation, result.status)
    }
  }

  override def release(lease: CaptureLease): Future[Boolean] = Future(leases.releaseCapture(lease, "STOPPED"))

  def activeStore(captureId: String): Option[MySQLCaptureStore] = synchronized {
    entries.get(captureId).map(_.store)
  }

  def isDomainActive(captureId: String): Boolean = synchronized {
    entries.get(captureId).exists(_.reader.failure.isEmpty)
  }

  /**
   * Cheap gate for standby probing: has the capture owner row become takeable?
   *
   * One primary-key read, no source connection, no `FOR UPDATE`. It answers three cases that all mean
   * "the standby may now try":
   *   - no row at all (nothing has ever owned this capture);
   *   - the previous owner released cleanly (`STOPPED` / `RELEASED`);
   *   - the previous owner stopped heartbeating and its lease expired, which is what a `SIGKILL` looks
   *     like from here.
   *
   * It deliberately does NOT try to decide recovery on its own: the authoritative check stays in
   * `acquireLease`, which re-verifies the source lock and drained transactions inside its own
   * transaction. This only avoids paying that cost on every probe.
   */
  def domainOwnershipTakeable(captureId: String): Boolean =
    leases.currentCapture(captureId) match {
      case None => true
      case Some(snapshot) =>
        Set("STOPPED", "RELEASED")(snapshot.state) ||
          snapshot.leaseExpiresAt.exists(_ <= System.currentTimeMillis())
    }

  def startDomain(captureId: String): Boolean = synchronized {
    ensureInitialized()
    if (entries.contains(captureId)) return true
    val config = settings.captures
      .find(_.id == captureId)
      .getOrElse(throw new IllegalArgumentException("unknown captureId: " + captureId))
    acquireLease(config) match {
      case None => false
      case Some(lease) =>
        val store = new MySQLCaptureStore(() => openState(config), config.id, config.sourceLineage, config.maxLogBytes)
        try {
          store.initialize()
          gc.runStartupGarbageCollection(config, store)
          val isolateDecodeError: (String, String, String) => Unit = { (subId, tbl, reason) =>
            logger.error(
              "CDC per-table decode quarantine triggered capture={} subscription={} table={} reason={}; isolating single table",
              config.id,
              subId,
              tbl,
              reason)
            Future {
              try {
                synchronized(entries.get(config.id)).foreach { activeEntry =>
                  try activeEntry.reader.unsubscribe(subId)
                  catch { case NonFatal(_) => () }
                  activeEntry.store.subscription(subId).foreach(reconciler.publishSubscription(activeEntry, _))
                }
                val ctrl = openControl(config)
                try {
                  val detail = s"CAPTURE_DECODE_QUARANTINE: table=$tbl reason=${reason.take(512)}"
                  val q = ctrl.prepareStatement(
                    """UPDATE pekko_cdc_tasks_v1
                      |SET phase = 'PAUSED',
                      |    runtime_health = 'PAUSED',
                      |    failure_code = 'capture_decode_quarantine',
                      |    failure_detail = ?,
                      |    observed_at = ?,
                      |    schedulable = FALSE
                      |WHERE task_id = ?""".stripMargin)
                  try {
                    q.setString(1, detail)
                    q.setLong(2, System.currentTimeMillis())
                    q.setString(3, subId)
                    q.executeUpdate()
                  } finally q.close()
                  onRemotePauseTask(subId, detail)
                } finally ctrl.close()
              } catch { case NonFatal(_) => () }
            }(domainBlockingEc)
          }
          val onSchemaDiscovered: (String, String) => Unit = { (tbl, schemaJson) =>
            autoRouteEvaluatorOpt.foreach { evaluator =>
              Future {
                try evaluator.evaluateTable(config.id, tbl, schemaJson)
                catch { case NonFatal(_) => () }
              }(domainBlockingEc)
            }
          }
          val reader = SourceCaptureEngineFactory.create(
            config = config,
            store = store,
            ownerAttempt = lease.ownerAttempt,
            onGroupsAppended = onGroupsAppended,
            onSubscriptionDecodeError = Some(isolateDecodeError),
            onSchemaDiscovered = onSchemaDiscovered)
          reader.start()
          require(leases.markCaptureActive(lease), "capture owner activation was fenced")
          val domEntry = Entry(config, lease, store, reader)
          entries += config.id -> domEntry
          reconciler.resetDomainWake(config.id)
          true
        } catch {
          case error: Throwable =>
            leases.releaseCapture(lease, "UNKNOWN")
            throw error
        }
    }
  }

  def stopDomain(captureId: String): Future[Boolean] = synchronized {
    entries.remove(captureId) match {
      case None => Future.successful(true)
      case Some(e) =>
        e.reader.requestClose().map { evidence =>
          val state = if (evidence.reusable) "STOPPED" else "UNKNOWN"
          leases.releaseCapture(e.lease, state) && evidence.reusable
        }
    }
  }

  def start(): Unit = synchronized {
    require(entries.isEmpty, "capture runtime already started")
    ensureInitialized()
    settings.captures.foreach { config =>
      if (!startDomain(config.id)) {
        throw new IllegalStateException("capture owner is not available: " + config.id)
      }
    }
  }

  def status: Vector[(String, String)] = synchronized {
    entries.toVector.map { case (id, e) => id -> e.reader.cachedStartupEvidence.phase }
  }

  def failedCaptures: Vector[(String, Throwable)] = synchronized {
    entries.toVector.flatMap { case (id, e) => e.reader.failure.map(id -> _) }
  }

  def stop(): Future[Boolean] = synchronized {
    val closing = entries.values.toVector.map { e =>
      e.reader.requestClose().flatMap { evidence =>
        val state = if (evidence.reusable) "STOPPED" else "UNKNOWN"
        Future.successful(leases.releaseCapture(e.lease, state) && evidence.reusable)
      }
    }
    entries.clear()
    Future.sequence(closing).map { outcome =>
      pools.close()
      domainBlockingExecutor.shutdown()
      outcome.forall(identity)
    }
  }

  override def close(): Unit = {
    Await.result(stop(), Duration.Inf)
    domainBlockingExecutor.shutdownNow()
    ()
  }
}
