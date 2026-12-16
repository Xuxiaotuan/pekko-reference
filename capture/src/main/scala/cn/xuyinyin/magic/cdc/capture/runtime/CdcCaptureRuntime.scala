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
import cn.xuyinyin.magic.cdc.model.{PushedCaptureGroup, SwallowedFailures}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.sharedlog.wal.PekkoWalPrimaryLog
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureControlClient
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
      reader: SourceCaptureEngine with CaptureControlClient)

  private[cdc] def requireIncarnation(current: CaptureLease, requested: String): CaptureLease = {
    require(requested.nonEmpty && requested == current.incarnation, "capture incarnation is stale")
    current
  }
}

/**
 * Capture domain lifecycle manager owning `SharedMySQLCapture` readers and shared log `L`.
 *
 * Periodic lease renewal and three-tier log garbage collection are driven declaratively by Pekko
 * Actor `Behaviors.withTimers` inside [[LocalCaptureDomains]] (and [[cn.xuyinyin.magic.cdc.capture.cluster.CaptureGuardian]]
 * in standalone mode) — zero Java `ScheduledExecutorService` threads.
 */
final class CdcCaptureRuntime(
    settings: CdcPlatformSettings,
    leases: CdcRuntimeLeaseStore,
    onGroupsAppended: Vector[PushedCaptureGroup] => Unit = _ => (),
    onRemotePauseTask: (String, String) => Unit = (_, _) => (),
    autoRouteEvaluatorOpt: Option[CdcAutoRouteEvaluator] = None,
    onSubscriptionReady: String => Unit = _ => (),
    primaryWalByCapture: Map[String, PekkoWalPrimaryLog] = Map.empty,
    onCaptureLeaderAcquired: (String, Long) => Unit = (_, _) => (),
    onCaptureLeaderReleased: (String, Long) => Unit = (_, _) => ()
  )(implicit ec: ExecutionContext)
    extends CaptureRuntimeControl with AutoCloseable {
  import CdcCaptureRuntime.Entry

  private val logger         = LoggerFactory.getLogger(getClass)

  /**
   * How long a lease survives without a heartbeat.
   *
   * This is the **authority** on "is the owner gone", and it is deliberately short. The tempting signal
   * - `IS_USED_LOCK` on the owner's session - cannot be trusted on its own: MySQL keeps a silently dead
   * client (killed container, SNAT'd socket) in `Sleep` until TCP keepalive gives up, and the session
   * keeps its user locks the whole time. Measured on the lab cluster: the pod was long gone and
   * `IS_USED_LOCK` still returned a connection id 51 s later. A 2 s TTL with a 500 ms heartbeat bounds
   * detection to ~2 s and costs two small UPDATEs per second.
   */
  private val leaseTtlMillis = 2000L
  private val initialized    = new AtomicBoolean(false)
  private val draining       = new AtomicBoolean(false)
  private val entries        = mutable.Map.empty[String, Entry]
  private val incarnation    = UUID.randomUUID().toString

  def runtimeIncarnation: String = incarnation

  /**
   * How long a draining owner is still believed after it says it is leaving.
   *
   * Long enough to cover closing the Debezium engine (measured 0.3-1 s), short enough that a pod killed
   * mid-handover does not keep the capture hostage.
   */
  private val DrainGraceMillis = 3000L

  /** True once CoordinatedShutdown has handed every capture over; probes must not re-acquire. */
  def isDraining: Boolean = draining.get()

  // A schema snapshot can submit thousands of route evaluations. Queueing renewal behind
  // them can exhaust the two-second lease even though the database is available.
  private val heartbeatPool = CdcBlockingExecutors.create("cdc-capture-heartbeat", fallbackThreads = 2)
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
    new CaptureSubscriptionReconciler(
      incarnation, openControl, openExternalTarget, onSubscriptionReady, settings.resolveTarget(None).map(_.id))(domainBlockingEc)
  private val gc = new CaptureGarbageCollector(
    openState = openState,
    openControl = openControl,
    publishSubscription = (e, sub) => reconciler.publishSubscription(e, sub),
    onSubscriptionPaused = onRemotePauseTask
  )

  /**
   * Is the previous owner's session gone, i.e. is its `GET_LOCK` free?
   *
   * **The lock lives on the state server, not on the source.** `SharedMySQLCapture.acquireStateOwnerSession`
   * opens `stateConnection()` (`config.sdkState`) and takes `GET_LOCK('pekko_capture_<id>_<attempt>')`
   * there; the source connection is only used to read the binlog. Probing `IS_USED_LOCK` on the source
   * therefore always returns `NULL` ("free") and turns this check into a no-op.
   *
   * That mattered little while the caller was gated on the lease expiring first, and it mattered a great
   * deal once the probe became the fast path: every idle pod then concluded the owner was dead and stole
   * the lease, roughly once per heartbeat (`owner_epoch` reached 1393 on the lab cluster in under a
   * minute). It is the same mistake either way, so the query now runs where the lock is.
   *
   * PostgreSQL is the exception: there the engine takes a source-side advisory lock, so the probe stays
   * on the source connection.
   */
  private def ownerSessionGone(config: CdcCaptureSettings, ownerAttempt: String): Boolean = {
    val stateOwned = SourceCaptureEngineFactory.ownerLockLivesOnState(config.sourceDialect)
    val connection = if (stateOwned) openState(config) else openSource(config)
    val name       = SourceCaptureEngineFactory.ownerLockName(config.sourceDialect, config.id, ownerAttempt)
    val sql =
      if (stateOwned) "SELECT IS_USED_LOCK(?)"
      else
        "SELECT CASE WHEN COUNT(*) = 0 THEN NULL ELSE 1 END FROM pg_locks WHERE locktype = 'advisory' AND objid = hashtext(?)"
    val statement = connection.prepareStatement(sql)
    try {
      statement.setString(1, name)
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
        // Takeover evidence, strongest first:
        //   - the row's own lease has expired: nobody renewed it, which is what the lease *means*;
        //   - the owner's session is gone: true when the client closed cleanly, and an unreliable yes/no
        //     after a `SIGKILL` (see `leaseTtlMillis`), so it is an enabler and never a blocker.
        // `DRAINING` is in the set because a cleanly stopped pod marks the row and then closes its
        // reader; without it the capture would be left with no owner at all.
        val leaseExpired = snapshot.leaseExpiresAt.exists(_ <= System.currentTimeMillis()) ||
          // A `DRAINING` row with no deadline can only come from a version that cleared the expiry while
          // handing over (`releaseCapture` sets it NULL). Treat it as drained, or that row never expires.
          (snapshot.state == "DRAINING" && snapshot.leaseExpiresAt.isEmpty)
        if (Set("ACQUIRING", "ACTIVE", "UNKNOWN", "DRAINING")(snapshot.state) &&
          (leaseExpired || ownerSessionGone(config, snapshot.lease.ownerAttempt)) &&
          sourceTransactionsDrained(config)) {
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
   * Driven by `CaptureDomainActor` 500ms `Behaviors.withTimers` tick on the heartbeat pool.
   * If lease renewal fails, drains `e.reader.requestClose()` asynchronously BEFORE returning `false`
   * so `CaptureDomainActor` never starts a replacement `SharedMySQLCapture` while the old one is still closing.
   */
  def tickDomainHeartbeatAsync(captureId: String): Future[Boolean] = {
    val submitted = System.nanoTime()
    Future(scala.concurrent.blocking {
      synchronized(entries.get(captureId)) match {
        case None => Future.successful(false)
        case Some(e) =>
          val started = System.nanoTime()
          val renewed = leases.renewCapture(e.lease, leaseTtlMillis)
          val finished = System.nanoTime()
          if (!renewed || (finished - submitted) / 1000000L >= leaseTtlMillis / 2)
            logger.warn(s"Capture heartbeat capture=$captureId renewed=$renewed " +
              s"queueMs=${(started - submitted) / 1000000L} renewMs=${(finished - started) / 1000000L}")
          if (!renewed) {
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
    })(heartbeatPool.ec).flatten
  }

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
   * Cheap gate for standby probing: what should this pod do about `captureId` right now?
   *
   * One primary-key read of the owner row, and a source connection only when that row still looks
   * live. It answers the three cases a standby cares about:
   *   - no row / `STOPPED` / `RELEASED` / expired lease -> take it;
   *   - a peer is inside `startDomain` (`ACQUIRING`, still inside the grace window) -> wait, because
   *     stealing would abort its bootstrap and waste the snapshot work it has already done;
   *   - an `ACTIVE` owner whose session is gone -> take it now. This is the sub-second path: a
   *     `SIGKILL`ed owner's `GET_LOCK` disappears with its TCP session, so `IS_USED_LOCK` is the only
   *     signal that does not have to wait for the 5 s lease TTL or for cluster gossip.
   *
   * It deliberately does NOT decide recovery on its own: the authoritative check stays in
   * `acquireLease`, which re-verifies the source lock and drained transactions inside its own
   * transaction. This only avoids paying that cost on every probe.
   */
  private val standbyWarmupAt = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()
  private val StandbyWarmupIntervalMs = 20000L

  private def maybeWarmStandbyAsync(config: CdcCaptureSettings, now: Long): Unit = {
    val prev = standbyWarmupAt.get(config.id)
    if ((prev == null || (now - prev.longValue()) >= StandbyWarmupIntervalMs) &&
      standbyWarmupAt.put(config.id, java.lang.Long.valueOf(now)) == prev) {
      Future {
        try {
          scala.util.Using.resource(openState(config)) { c =>
            val st = c.createStatement()
            try { st.setQueryTimeout(3); st.executeQuery("SELECT 1").close() }
            finally st.close()
          }
          scala.util.Using.resource(openControl(config)) { c =>
            val st = c.createStatement()
            try { st.setQueryTimeout(3); st.executeQuery("SELECT 1").close() }
            finally st.close()
          }
          scala.util.Using.resource(openSource(config)) { c =>
            val st = c.createStatement()
            try { st.setQueryTimeout(3); st.executeQuery("SELECT 1").close() }
            finally st.close()
          }
        } catch {
          case NonFatal(_) => () // swallowed: best-effort standby pool pre-warming; never blocks takeover
        }
      }(domainBlockingEc)
      ()
    }
  }

  def ownershipProbe(captureId: String, acquireGraceMs: Long): CaptureOwnership = {
    val locallyOwned = synchronized { entries.contains(captureId) }
    if (draining.get()) CaptureOwnership.Draining
    else if (locallyOwned) CaptureOwnership.ActiveLocally
    else {
      val config   = captureConfig(captureId)
      val now      = System.currentTimeMillis()
      val snapshot = leases.currentCapture(captureId)
      val decision = CaptureOwnershipClassifier.classify(
        locallyActive = false,
        state = snapshot.map(_.state),
        updatedAt = snapshot.map(_.updatedAt),
        leaseExpiresAt = snapshot.flatMap(_.leaseExpiresAt),
        now = now,
        sourceLockFree = () => snapshot.exists(s => ownerSessionGone(config, s.lease.ownerAttempt)),
        acquireGraceMillis = acquireGraceMs)
      if (decision == CaptureOwnership.HeldByLiveOwner) maybeWarmStandbyAsync(config, now)
      decision
    }
  }

  private def captureConfig(captureId: String): CdcCaptureSettings =
    settings.captures
      .find(_.id == captureId)
      .getOrElse(throw new IllegalArgumentException("unknown captureId: " + captureId))

  /**
   * Hands every capture over at the **start** of shutdown, before the cluster-leave phase.
   *
   * Measured on the lab cluster: `kubectl delete` -> the successor's domain start was `3.4-4.7 s`, of
   * which only `2.0-2.2 s` was the successor's own work (engine start dominates). The rest was this pod
   * still holding the lease while CoordinatedShutdown walked its phases.
   *
   * Releasing only at `PhaseBeforeActorSystemTerminate` is safe and tidy but slow, and the earlier
   * experiment that moved it there showed no gain **because nothing was watching**: with Cluster
   * Sharding there was no actor on the other side to observe a release. Local election changed that,
   * so the release now happens as early as possible.
   *
   * The state is `DRAINING`, not `STOPPED`, on purpose: a successor probing the row sees "an owner is
   * leaving but its session is not gone yet" and waits. It only becomes takeable once the reader is
   * really closed and the session-scoped `GET_LOCK` disappears, which is what keeps a second binlog
   * reader from ever existing. `DRAINING` also means the local probe on *this* pod stops re-acquiring.
   */
  def beginDrain(): Unit = {
    if (!draining.compareAndSet(false, true)) return
    val active = synchronized {
      val copy = entries.toVector
      entries.clear()
      copy
    }
    active.foreach { case (captureId, e) =>
      try {
        if (leases.markDraining(e.lease, DrainGraceMillis))
          logger.info(
            "CDC capture lease marked DRAINING for handoff capture={} graceMs={}",
            captureId,
            Long.box(DrainGraceMillis))
      } catch {
        case NonFatal(error) =>
          // A lease that is not marked DRAINING still hands off, but the successor takes over abruptly instead of
          // after the grace window this method exists to provide, so the delay shows up as unexplained latency.
          SwallowedFailures.run(
            "capture.runtime.begin-drain.mark-draining",
            "the successor takes over abruptly instead of after the drain grace window"
          )(throw error)(logger)
      }
      try e.reader.requestClose()
      catch { case NonFatal(_) => () } // swallowed: the reader is discarded right after regardless
    }
  }

  def startDomain(captureId: String): Boolean = synchronized {
    ensureInitialized()
    if (entries.contains(captureId)) return true
    val config     = captureConfig(captureId)
    val startedAt  = System.nanoTime()
    var storeMs    = 0L
    var gcMs       = 0L
    var readerMs   = 0L
    def elapsedMs(since: Long): Long = (System.nanoTime() - since) / 1000000L
    acquireLease(config) match {
      case None => false
      case Some(lease) =>
        val acquireMs = elapsedMs(startedAt)
        logger.info(
          "CDC capture lease acquired capture={} epoch={} acquireMs={}",
          config.id,
          Long.box(lease.ownerEpoch),
          Long.box(acquireMs))
        val store = new MySQLCaptureStore(
          () => openState(config),
          config.id,
          config.sourceLineage,
          config.maxLogBytes,
          primaryWal = primaryWalByCapture.get(config.id),
          defaultOwnerContext = cn.xuyinyin.magic.cdc.sharedlog.ack.GcOwnerContext.fromLease(lease))
        var readerStarted                                 = false
        var startedReaderOpt: Option[SourceCaptureEngine with CaptureControlClient] = None
        try {
          val storeStart = System.nanoTime()
          store.initialize()
          store.tryCompleteConsumerDiscovery()
          storeMs = elapsedMs(storeStart)
          val gcStart = System.nanoTime()
          gc.runStartupGarbageCollection(config, store, lease)
          gcMs = elapsedMs(gcStart)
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
                  catch {
                    case NonFatal(error) =>
                      // Publishing the subscription anyway would advertise a table this reader still routes, which is
                      // exactly how two readers end up consuming one capture.
                      SwallowedFailures.run(
                        "capture.runtime.unsubscribe.reader",
                        "the reader keeps routing a subscription the control plane now considers removed"
                      )(throw error)(logger)
                  }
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
              } catch {
                case NonFatal(error) =>
                  // This is the per-table decode quarantine: the capture has stopped decoding this table, and the only
                  // durable trace of that is the PAUSED row written above. Swallowing a failure here leaves the
                  // catalog reporting a healthy table that will never apply another row.
                  SwallowedFailures.run(
                    "capture.runtime.decode-quarantine.mark-paused",
                    "the quarantined table stays reported as healthy while the capture no longer decodes it"
                  )(throw error)(logger)
              }
            }(domainBlockingEc)
          }
          val onSchemaDiscovered: (String, String) => Unit = { (tbl, schemaJson) =>
            autoRouteEvaluatorOpt.foreach { evaluator =>
              Future {
                try evaluator.evaluateTable(config.id, tbl, schemaJson)
                catch { case NonFatal(_) => () } // swallowed: auto-route hint; a missed evaluation is retried by the next schema discovery
              }(domainBlockingEc)
            }
          }
          // Never take the runtime monitor on the binlog thread. Resolve ownership on the IO worker.
          val projections = new BoundSubscriptionProjections(
            current = () => synchronized(entries.get(config.id).filter(e => e.store eq store)),
            publish = reconciler.publishSubscription)(domainBlockingEc)
          val reader = SourceCaptureEngineFactory.create(
            config = config,
            store = store,
            ownerAttempt = lease.ownerAttempt,
            onGroupsAppended = onGroupsAppended,
            onSubscriptionDecodeError = Some(isolateDecodeError),
            onBound = projections.offer,
            onSchemaDiscovered = onSchemaDiscovered)
          val readerStart = System.nanoTime()
          startedReaderOpt = Some(reader)
          logger.info(
            "CDC capture reader created capture={} reader={} identity={}",
            config.id,
            reader.getClass.getSimpleName,
            Integer.valueOf(System.identityHashCode(reader)))
          reader.start()
          readerStarted = true
          readerMs = elapsedMs(readerStart)
          require(leases.markCaptureActive(lease), "capture owner activation was fenced")
          require(leases.renewCapture(lease, leaseTtlMillis), "capture initial lease renewal was fenced")
          val domEntry = Entry(config, lease, store, reader)
          entries += config.id -> domEntry
          reconciler.resetDomainWake(config.id)
          try onCaptureLeaderAcquired(config.id, lease.ownerEpoch)
          catch { case NonFatal(err) => logger.warn("Capture leader callback failed capture={}: {}", config.id, err.getMessage) }
          logger.info(
            "CDC capture domain started capture={} acquireMs={} storeInitMs={} startupGcMs={} readerStartMs={} totalMs={}",
            config.id,
            Long.box(acquireMs),
            Long.box(storeMs),
            Long.box(gcMs),
            Long.box(readerMs),
            Long.box(elapsedMs(startedAt)))
          true
        } catch {
          case error: Throwable =>
            // Fenced or failed after `reader.start()`: the engine may already hold the source session
            // and be writing to `L`. Leaving it running would mean a second reader on the same capture,
            // so close it before releasing and rethrowing.
            if (readerStarted) {
              try startedReaderOpt.foreach(_.requestClose())
              catch { case NonFatal(_) => () } // swallowed: the reader is released right after regardless
            }
            leases.releaseCapture(lease, "UNKNOWN")
            throw error
        }
    }
  }

  def stopDomain(captureId: String): Future[Boolean] = synchronized {
    entries.remove(captureId) match {
      case None => Future.successful(true)
      case Some(e) =>
        try onCaptureLeaderReleased(captureId, e.lease.ownerEpoch)
        catch { case NonFatal(_) => () } // swallowed: lease is being released right below regardless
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
      try onCaptureLeaderReleased(e.config.id, e.lease.ownerEpoch)
      catch { case NonFatal(_) => () } // swallowed: runtime is shutting down
      e.reader.requestClose().flatMap { evidence =>
        val state = if (evidence.reusable) "STOPPED" else "UNKNOWN"
        Future.successful(leases.releaseCapture(e.lease, state) && evidence.reusable)
      }
    }
    entries.clear()
    Future.sequence(closing).map { outcome =>
      pools.close()
      heartbeatPool.close()
      domainBlockingExecutor.shutdown()
      outcome.forall(identity)
    }
  }

  override def close(): Unit = {
    Await.result(stop(), Duration.Inf)
    heartbeatPool.executor.shutdownNow()
    domainBlockingExecutor.shutdownNow()
    ()
  }
}
