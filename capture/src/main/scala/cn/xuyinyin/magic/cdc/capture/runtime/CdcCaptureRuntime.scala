package cn.xuyinyin.magic.cdc.capture.runtime

import scala.util.control.NonFatal

import cn.xuyinyin.magic.cdc.capture.gc.{CaptureLogPhysicalReclaimer, PhysicalReclaimPolicy}
import cn.xuyinyin.magic.cdc.capture.mysql.{DebeziumEngineFactory, SharedMySQLCapture}
import cn.xuyinyin.magic.cdc.cluster.{
  CaptureLease,
  CaptureRuntimeControl,
  CaptureSubscriptionRequest,
  CaptureSubscriptionResult,
  CdcRuntimeLeaseStore
}
import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, CdcPlatformSettings}
import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.{CdcMetrics, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureSubscription, MySQLCaptureStore}

import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import org.slf4j.LoggerFactory
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.Duration

object CdcCaptureRuntime {
  final private[cdc] case class Entry(
      config: CdcCaptureSettings,
      lease: CaptureLease,
      store: MySQLCaptureStore,
      reader: SharedMySQLCapture)

  private[cdc] def requireIncarnation(current: CaptureLease, requested: String): CaptureLease = {
    require(requested.nonEmpty && requested == current.incarnation, "capture incarnation is stale")
    current
  }
}

/** Capture-only runtime. It owns source readers and L, never task grants. */
final class CdcCaptureRuntime(
    settings: CdcPlatformSettings,
    leases: CdcRuntimeLeaseStore,
    onGroupsAppended: Vector[PushedCaptureGroup] => Unit = _ => ()
  )(implicit ec: ExecutionContext)
    extends CaptureRuntimeControl with AutoCloseable {
  import CdcCaptureRuntime.Entry

  // ===========================================================================
  // 1. Runtime State, Pools & Source Lease Recovery
  // ===========================================================================

  private val logger                  = LoggerFactory.getLogger(getClass)
  private val leaseTtlMillis          = 5000L
  private val schedulersStarted       = new AtomicBoolean(false)
  private val lastPhysicalReclaimAt   = mutable.Map.empty[String, Long]
  private val lastReconciledUpdatedAt = mutable.Map.empty[String, Long]
  private val lastStopEmittedAt       = mutable.Map.empty[String, Long]
  private val startupWakeState =
    mutable.Map.empty[String, (Long, Int, Long)] // captureId -> (startedAt, slot, lastPulseAt)
  private val entries       = mutable.Map.empty[String, Entry]
  private val reconcileBusy = mutable.Set.empty[String]
  private val incarnation   = UUID.randomUUID().toString

  def runtimeIncarnation: String = incarnation

  private val heartbeat: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r =>
    val thread = new Thread(r, "cdc-capture-heartbeat")
    thread.setDaemon(true)
    thread
  }

  private val gcScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r =>
    val thread = new Thread(r, "cdc-capture-gc")
    thread.setDaemon(true)
    thread
  }

  private val domainBlockingExecutor = Executors.newFixedThreadPool(
    4,
    (r: Runnable) => {
      val thread = new Thread(r, "cdc-capture-domain-io")
      thread.setDaemon(true)
      thread
    }
  )

  private[capture] val domainBlockingEc: ExecutionContext =
    ExecutionContext.fromExecutorService(domainBlockingExecutor)

  private val pools = new CdcConnectionPool(
    CdcPoolSettings(maxPoolSize = 4, minIdle = 1, poolNamePrefix = "cdc-capture"))

  private def openState(config: CdcCaptureSettings): Connection =
    pools.open("sdk-state", config.sdkState.jdbcUrl, config.sdkState.username, config.sdkState.password)

  private def openControl(config: CdcCaptureSettings): Connection =
    pools.open("control", config.controlState.jdbcUrl, config.controlState.username, config.controlState.password)

  private def openSource(config: CdcCaptureSettings): Connection = {
    val sourceUrl =
      s"jdbc:mysql://${config.source.host}:${config.source.port}/${config.source.database}" +
        "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&connectTimeout=5000&socketTimeout=5000"
    pools.open("source", sourceUrl, config.source.username, config.source.password, maxPoolSize = 2)
  }

  /**
   * Publish the Reader fact after its Capture State transaction has returned.
   * WorkerRuntime consumes this Control DB projection and never opens Capture State.
   */
  private def publishSubscription(entry: Entry, subscription: CaptureSubscription): Unit = {
    val connection = openControl(entry.config)
    try {
      val updateSql =
        """UPDATE pekko_cdc_capture_subscription_v1
          |SET state = ?,
          |    capture_readiness = ?,
          |    owner_attempt = ?,
          |    capture_owner_epoch = ?,
          |    capture_lease_id = ?,
          |    control_revision = control_revision + 1,
          |    updated_at = ?
          |WHERE capture_id = ? AND task_id = ?
          |  AND (state <> ?
          |    OR capture_readiness <> ?
          |    OR COALESCE(owner_attempt, '') <> ?
          |    OR COALESCE(capture_owner_epoch, -1) <> ?
          |    OR COALESCE(capture_lease_id, '') <> ?)""".stripMargin
      val update = connection.prepareStatement(updateSql)
      try {
        update.setString(1, subscription.status)
        update.setString(2, subscription.status)
        update.setString(3, entry.lease.ownerAttempt)
        update.setLong(4, entry.lease.ownerEpoch)
        entry.lease.leaseId match {
          case Some(value) => update.setString(5, value); case None => update.setObject(5, null)
        }
        update.setLong(6, System.currentTimeMillis())
        update.setString(7, entry.config.id)
        update.setString(8, subscription.requestId)
        update.setString(9, subscription.status)
        update.setString(10, subscription.status)
        update.setString(11, entry.lease.ownerAttempt)
        update.setLong(12, entry.lease.ownerEpoch)
        entry.lease.leaseId match {
          case Some(value) => update.setString(13, value); case None => update.setString(13, "")
        }
        update.executeUpdate()
      } finally update.close()
      val syncTask = connection.prepareStatement(
        "UPDATE pekko_cdc_tasks_v1 SET capture_readiness=? WHERE task_id=? AND capture_readiness<>?")
      try {
        syncTask.setString(1, subscription.status)
        syncTask.setString(2, subscription.requestId)
        syncTask.setString(3, subscription.status)
        syncTask.executeUpdate()
      } catch { case NonFatal(_) => () }
      finally syncTask.close()
    } finally connection.close()
  }

  /** A stale owner is recoverable only after the source proves its old lock is gone. */
  private def sourceLockFree(config: CdcCaptureSettings, ownerAttempt: String): Boolean = {
    val connection = openSource(config)
    val statement  = connection.prepareStatement("SELECT IS_USED_LOCK(?)")
    try {
      statement.setString(1, s"pekko_capture_${config.id}_${ownerAttempt}")
      val result = statement.executeQuery()
      try result.next() && result.getObject(1) == null
      finally result.close()
    } finally { statement.close(); connection.close() }
  }

  private def sourceTransactionsDrained(config: CdcCaptureSettings): Boolean = {
    val connection = openSource(config)
    val statement = connection.prepareStatement(
      "SELECT COUNT(*) FROM information_schema.innodb_trx t JOIN information_schema.processlist p ON p.ID=t.trx_mysql_thread_id WHERE p.USER=?")
    try {
      statement.setString(1, config.source.username)
      val result = statement.executeQuery()
      try result.next() && result.getLong(1) == 0L
      finally result.close()
    } finally { statement.close(); connection.close() }
  }

  private def acquireLease(config: CdcCaptureSettings): Option[CaptureLease] = {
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
  }

  // ===========================================================================
  // 2. Subscription Reconciliation & Idle-Source Startup Wake
  // ===========================================================================

  private def pulseIdleStartupWake(entry: Entry): Unit = {
    val nowMs = System.currentTimeMillis()
    startupWakeState.get(entry.config.id).foreach { case (startedAt, slot, lastPulseAt) =>
      if (slot < 6 && nowMs - startedAt >= 1500L && nowMs - lastPulseAt >= 2500L) {
        if (entry.reader.cachedStartupEvidence.phase == "ADMISSION_READY") {
          startupWakeState.remove(entry.config.id)
        } else {
          try {
            if (entry.reader.pulseStartupWake(incarnation, slot)) {
              logger
                .info("CDC capture emitted idle-source WAKE pulse capture={} slot={}", entry.config.id, Int.box(slot))
              startupWakeState.update(entry.config.id, (startedAt, slot + 1, nowMs))
            }
          } catch {
            case error: Throwable =>
              logger
                .debug("CDC capture startup WAKE pulse skipped capture={} reason={}", entry.config.id, error.getMessage)
          }
        }
      }
    }
  }

  private def isSubscriptionCanceledInControl(
      connection: Connection,
      captureId: String,
      requestId: String): Boolean = {
    val st = connection.prepareStatement(
      "SELECT desired_state, state FROM pekko_cdc_capture_subscription_v1 WHERE capture_id=? AND task_id=?")
    try {
      st.setString(1, captureId)
      st.setString(2, requestId)
      val rs = st.executeQuery()
      try
        rs.next() &&
          (rs.getString("desired_state") == "CANCELED" || rs.getString("state") == "CANCELED")
      finally rs.close()
    } finally st.close()
  }

  private def reconcileSubscriptions(entry: Entry): Unit = {
    pulseIdleStartupWake(entry)

    // Incremental subscription reconciliation: process CANCELED rows before RUNNING rows so resync replacements
    // never observe an un-detached predecessor before its STOP marker has been emitted.
    val sinceUpdatedAt = math.max(0L, lastReconciledUpdatedAt.getOrElse(entry.config.id, 0L) - 5000L)
    var maxSeenUpdated = sinceUpdatedAt
    val connection     = openControl(entry.config)
    try {
      val query = connection.prepareStatement(
        "SELECT task_id,table_name,generation,desired_state,state AS phase,updated_at FROM pekko_cdc_capture_subscription_v1 " +
          "WHERE capture_id=? AND (updated_at>=? OR state IN ('QUEUED','B_PENDING','CANCELING') " +
          "OR (desired_state='CANCELED' AND capture_readiness IN ('CAPTURE_READY','B_PENDING'))) " +
          "ORDER BY CASE WHEN desired_state='CANCELED' OR state='CANCELED' THEN 0 ELSE 1 END, updated_at ASC")
      try {
        query.setString(1, entry.config.id)
        query.setLong(2, sinceUpdatedAt)
        val rows = query.executeQuery()
        try
          while (rows.next()) {
            val rowUpdated = rows.getLong("updated_at")
            if (rowUpdated > maxSeenUpdated) maxSeenUpdated = rowUpdated
            val requestId  = rows.getString("task_id")
            val table      = rows.getString("table_name")
            val generation = rows.getString("generation")
            val desired    = rows.getString("desired_state")
            val phase      = rows.getString("phase")
            val current    = entry.store.subscription(requestId)
            if (desired == "RUNNING" && !Set("PAUSED", "CANCELED").contains(phase) && current.isEmpty) {
              entry.store.activeSubscription(table) match {
                case Some(active) if isSubscriptionCanceledInControl(connection, entry.config.id, active.requestId) =>
                  // Outgoing generation (e.g. from resync) is waiting for its STOP marker to seal K in Debezium;
                  // defer admission to next 1s sweep instead of permanently pausing the replacement generation.
                  logger.debug(
                    "Deferring replacement subscription {} ({}) while predecessor {} seals K",
                    requestId,
                    generation,
                    active.requestId)
                case Some(active) =>
                  pauseConflictingProjection(entry, requestId, table, generation, active)
                case None =>
                  try entry.reader.subscribe(requestId, table, generation)
                  catch {
                    case error: Throwable =>
                      logger.warn(
                        "CDC capture subscription deferred capture={} request={} table={} generation={} reason={}",
                        entry.config.id,
                        requestId,
                        table,
                        generation,
                        error.toString)
                  }
              }
            } else if (desired == "CANCELED" || phase == "CANCELED") current.foreach { subscription =>
              try {
                val nowMs = System.currentTimeMillis()
                subscription.status match {
                  case "B_PENDING" =>
                    entry.reader.cancelPending(requestId)
                    lastStopEmittedAt.remove(requestId)
                  case "CAPTURE_READY" =>
                    val prevStop = lastStopEmittedAt.getOrElse(requestId, 0L)
                    if (nowMs - prevStop >= 5000L) {
                      entry.reader.unsubscribe(requestId)
                      lastStopEmittedAt.update(requestId, nowMs)
                    }
                  case _ =>
                    lastStopEmittedAt.remove(requestId)
                }
                entry.store.subscription(requestId).foreach(publishSubscription(entry, _))
              } catch {
                case error: Throwable =>
                  logger.warn(
                    "CDC capture cancellation deferred capture={} request={} reason={}",
                    entry.config.id,
                    requestId,
                    error.toString)
              }
            }
            entry.store.subscription(requestId).foreach { subscription =>
              if (subscription.status == "CAPTURE_READY" || subscription.status == "CAPTURE_STOPPED" || subscription.status == "CANCELED")
                try publishSubscription(entry, subscription)
                catch {
                  case error: Throwable =>
                    logger
                      .warn(
                        "CDC capture readiness projection deferred capture={} request={} reason={}",
                        entry.config.id,
                        requestId,
                        error.toString)
                }
            }
          }
        finally rows.close()
        if (maxSeenUpdated > sinceUpdatedAt) {
          lastReconciledUpdatedAt.update(entry.config.id, maxSeenUpdated)
        }
      } finally query.close()
    } finally connection.close()
  }

  /**
   * A second control request must stop retrying when an older generation is
   * still effective. The existing subscription remains untouched.
   */
  private def pauseConflictingProjection(
      entry: Entry,
      requestId: String,
      table: String,
      generation: String,
      active: CaptureSubscription): Unit = {
    val connection = openControl(entry.config)
    val nowMs      = System.currentTimeMillis()
    val evidence =
      s"TABLE_ALREADY_SUBSCRIBED activeRequestId=${active.requestId} activeGeneration=${active.generation} requestedRequestId=$requestId requestedGeneration=$generation"
    try {
      val pauseSql =
        """UPDATE pekko_cdc_capture_subscription_v1
          |SET state = 'PAUSED',
          |    capture_readiness = 'PAUSED',
          |    initialization_evidence = ?,
          |    control_revision = control_revision + 1,
          |    updated_at = ?
          |WHERE capture_id = ? AND task_id = ? AND state NOT IN ('PAUSED', 'CANCELED')""".stripMargin
      val update = connection.prepareStatement(pauseSql)
      try {
        update.setString(1, evidence)
        update.setLong(2, nowMs)
        update.setString(3, entry.config.id)
        update.setString(4, requestId)
        update.executeUpdate()
      } finally update.close()
      val syncTaskSql =
        """UPDATE pekko_cdc_tasks_v1
          |SET phase = 'PAUSED',
          |    runtime_health = 'PAUSED',
          |    capture_readiness = 'PAUSED',
          |    failure_code = 'TABLE_ALREADY_SUBSCRIBED',
          |    failure_detail = ?,
          |    schedulable = FALSE,
          |    observed_at = ?
          |WHERE task_id = ? AND desired_state <> 'CANCELED' AND phase NOT IN ('PAUSED', 'CANCELED')""".stripMargin
      val syncTask = connection.prepareStatement(syncTaskSql)
      try {
        syncTask.setString(1, evidence)
        syncTask.setLong(2, nowMs)
        syncTask.setString(3, requestId)
        syncTask.executeUpdate()
      } catch { case NonFatal(_) => () }
      finally syncTask.close()
      logger.warn(
        "CDC capture subscription paused due to active table capture={} request={} table={} generation={} activeRequest={} activeGeneration={}",
        entry.config.id,
        requestId,
        table,
        generation,
        active.requestId,
        active.generation)
    } finally connection.close()
  }

  /**
   * Subscription reconciliation may perform JDBC and source calls. It must not
   * occupy the lease heartbeat thread, otherwise a slow table admission can
   * make a healthy Reader appear expired. One reconciliation remains in flight
   * per capture and SharedMySQLCapture serializes the actual command path.
   */
  private def scheduleReconcile(entry: Entry): Unit = {
    val scheduled = reconcileBusy.synchronized {
      if (reconcileBusy(entry.config.id)) false else { reconcileBusy += entry.config.id; true }
    }
    if (scheduled) Future {
      try reconcileSubscriptions(entry)
      finally reconcileBusy.synchronized(reconcileBusy -= entry.config.id)
    }
  }

  private def renewLeases(): Unit = synchronized {
    entries.values.foreach { entry =>
      if (!leases.renewCapture(entry.lease, leaseTtlMillis)) {
        entry.reader.requestClose()
        leases.releaseCapture(entry.lease, "UNKNOWN")
      } else scheduleReconcile(entry)
    }
  }

  // ===========================================================================
  // 3. Capture Control Facade & Sharded Domain Lifecycle
  // ===========================================================================

  private def entry(captureId: String): Entry =
    entries.getOrElse(captureId, throw new IllegalArgumentException("capture runtime is not started: " + captureId))

  override def acquire(captureId: String, sourceLineage: String, requestedIncarnation: String): Future[CaptureLease] =
    Future {
      synchronized {
        entries
          .get(captureId)
          .map(entry => CdcCaptureRuntime.requireIncarnation(entry.lease, requestedIncarnation))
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
      publishSubscription(e, subscription)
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
      publishSubscription(e, result)
      CaptureSubscriptionResult(captureId, result.requestId, result.table, result.generation, result.status)
    }
  }

  override def release(lease: CaptureLease): Future[Boolean] = Future(leases.releaseCapture(lease, "STOPPED"))

  def isDomainActive(captureId: String): Boolean = synchronized {
    entries.get(captureId).exists(_.reader.failure.isEmpty)
  }

  /** Starts background lease-renewal and GC schedulers once without eagerly claiming all domains on this Pod. */
  def startSchedulerOnly(): Unit = synchronized {
    if (schedulersStarted.compareAndSet(false, true)) {
      leases.initialize()
      heartbeat.scheduleWithFixedDelay(
        () =>
          try renewLeases()
          catch {
            case NonFatal(error) => logger.warn("CDC capture heartbeat failed", error)
          },
        1000L,
        1000L,
        TimeUnit.MILLISECONDS)
      gcScheduler.scheduleWithFixedDelay(
        () =>
          try runBackgroundGc()
          catch {
            case NonFatal(error) => logger.warn("CDC capture background GC failed", error)
          },
        10L,
        15L,
        TimeUnit.SECONDS)
    }
  }

  /**
   * Claims and starts a single capture domain (`captureId`) on this Pod.
   * Returns `false` cleanly (without throwing) if another live Pod still holds the lease during handoff.
   */
  def startDomain(captureId: String): Boolean = synchronized {
    startSchedulerOnly()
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
          runStartupGarbageCollection(config, store)
          val reader = new SharedMySQLCapture(
            config.source,
            config.sdkState,
            store,
            DebeziumEngineFactory.real,
            ownerLockName = Some(s"pekko_capture_${config.id}_${lease.ownerAttempt}"),
            onGroupsAppended = onGroupsAppended)
          reader.start()
          require(leases.markCaptureActive(lease), "capture owner activation was fenced")
          val domEntry = Entry(config, lease, store, reader)
          entries += config.id -> domEntry
          startupWakeState.update(config.id, (System.currentTimeMillis(), 0, 0L))
          lastReconciledUpdatedAt.remove(config.id)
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
      case Some(entry) =>
        entry.reader.requestClose().map { evidence =>
          val state = if (evidence.reusable) "STOPPED" else "UNKNOWN"
          leases.releaseCapture(entry.lease, state) && evidence.reusable
        }
    }
  }

  def start(): Unit = synchronized {
    require(entries.isEmpty, "capture runtime already started")
    startSchedulerOnly()
    settings.captures.foreach { config =>
      if (!startDomain(config.id)) {
        throw new IllegalStateException("capture owner is not available: " + config.id)
      }
    }
  }

  // ===========================================================================
  // 4. Per-Table Quota Circuit Breaker & Three-Tier Garbage Collection
  // ===========================================================================

  private def runStartupGarbageCollection(config: CdcCaptureSettings, store: MySQLCaptureStore): Unit =
    try {
      var totalAckDeleted = 0
      var totalAckFreed   = 0L
      var ackRemaining    = 0L
      var ackRound        = 0
      var moreAcks        = true
      while (moreAcks && ackRound < 25) {
        val (ackDel, ackFree, rem) =
          store.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 256, maxDeleteRows = 10000)
        totalAckDeleted += ackDel
        totalAckFreed += ackFree
        ackRemaining = rem
        ackRound += 1
        moreAcks = ackDel >= 5000
      }

      val partRes = store.maintainPartitions()
      if (partRes.preSplitAdded.nonEmpty || partRes.droppedPartitions.nonEmpty) {
        CdcMetrics.recordPartitionMaintenance(partRes.droppedPartitions.size, partRes.archivedControlRows)
        logger.info(
          "CDC capture startup partition maintenance capture={} preSplit={} dropped={} archivedControls={} freedBytes={}",
          config.id,
          partRes.preSplitAdded.mkString(","),
          partRes.droppedPartitions.mkString(","),
          Int.box(partRes.archivedControlRows),
          Long.box(partRes.freedBytes))
      }

      val (deleted, freed, remaining) = store.reclaimConsumedGroups(maxDeleteRows = 20000)
      if (deleted > 0 || totalAckDeleted > 0) {
        logger.info(
          "CDC capture startup GC reclaimed capture={} deletedGroups={} deletedAcks={} freedBytes={} remainingUsedBytes={}",
          config.id,
          Int.box(deleted),
          Int.box(totalAckDeleted),
          Long.box(freed + totalAckFreed + partRes.freedBytes),
          Long.box(remaining))
      }
    } catch {
      case NonFatal(error) => logger.warn("CDC capture startup GC skipped capture={}", config.id, error)
    }

  private def enforcePerTableQuota(entry: Entry): Unit =
    try {
      val offenders = entry.store.overQuotaSubscriptions(entry.config.perTableMaxLogBytes)
      offenders.foreach { case (subId, tbl, backlogBytes) =>
        logger.error(
          "CDC slow-table circuit breaker triggered capture={} subscription={} table={} backlogBytes={} quotaBytes={}; stopping single subscription to protect cluster",
          entry.config.id,
          subId,
          tbl,
          Long.box(backlogBytes),
          Long.box(entry.config.perTableMaxLogBytes))
        try {
          entry.reader.unsubscribe(subId)
          CdcMetrics.recordQuotaEviction()
          entry.store.subscription(subId).foreach(publishSubscription(entry, _))

          val ctrl = openControl(entry.config)
          try {
            val now = System.currentTimeMillis()
            val detail =
              s"SUBSCRIPTION_LOG_QUOTA_EXCEEDED: table=$tbl unconsumed backlog=${backlogBytes / 1048576}MiB exceeded quota=${entry.config.perTableMaxLogBytes / 1048576}MiB"
            val quotaPauseSql =
              """UPDATE pekko_cdc_tasks_v1
                |SET phase = 'PAUSED',
                |    runtime_health = 'PAUSED',
                |    failure_code = 'subscription_log_quota_exceeded',
                |    failure_detail = ?,
                |    observed_at = ?,
                |    schedulable = FALSE
                |WHERE task_id = ?""".stripMargin
            val q = ctrl.prepareStatement(quotaPauseSql)
            try {
              q.setString(1, detail)
              q.setLong(2, now)
              q.setString(3, subId)
              q.executeUpdate()
            } finally q.close()
          } finally ctrl.close()
        } catch {
          case NonFatal(err) =>
            logger.warn(
              "CDC slow-table circuit breaker deferred capture={} subscription={} reason={}",
              entry.config.id,
              subId,
              err.getMessage)
        }
      }
    } catch {
      case NonFatal(err) =>
        logger.warn("CDC over-quota check skipped capture={} reason={}", entry.config.id, err.getMessage)
    }

  private def reclaimConsumedAndHistoricalLogs(entry: Entry): Unit = {
    // 1. Fold ACK checkpoint anchor first so sealed historical partitions become eligible for O(1) DROP PARTITION
    val (ackDeleted, ackFreed, _) =
      entry.store.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 256, maxDeleteRows = 10000)

    // 2. Pre-split ahead-of-write partitions and drop fully covered historical partitions in O(1) metadata time
    val partRes = entry.store.maintainPartitions()
    if (partRes.preSplitAdded.nonEmpty || partRes.droppedPartitions.nonEmpty) {
      CdcMetrics.recordPartitionMaintenance(partRes.droppedPartitions.size, partRes.archivedControlRows)
      logger.info(
        "CDC capture partition maintenance capture={} preSplit={} dropped={} archivedControls={} freedBytes={}",
        entry.config.id,
        partRes.preSplitAdded.mkString(","),
        partRes.droppedPartitions.mkString(","),
        Int.box(partRes.archivedControlRows),
        Long.box(partRes.freedBytes))
    }

    // 3. Reclaim any remaining intra-partition consumed groups or stopped-subscription orphans
    var totalDeleted = 0
    var totalFreed   = 0L
    var remaining    = 0L
    var round        = 0
    var more         = true
    while (more && round < 4) {
      val (deleted, freed, used) = entry.store.reclaimConsumedGroups(maxDeleteRows = 5000)
      totalDeleted += deleted
      totalFreed += freed
      remaining = used
      round += 1
      more = deleted >= 5000
    }

    val totalCycleFreed = partRes.freedBytes + ackFreed + totalFreed
    CdcMetrics.updateCaptureLogUsage(entry.config.id, remaining, entry.config.maxLogBytes, totalCycleFreed)
    if (totalDeleted > 0 || ackDeleted > 0) {
      logger.info(
        "CDC capture intra-window GC reclaimed capture={} deletedGroups={} deletedAcks={} freedBytes={} remainingUsedBytes={}",
        entry.config.id,
        Int.box(totalDeleted),
        Int.box(ackDeleted),
        Long.box(totalFreed + ackFreed),
        Long.box(remaining))
    }
  }

  private def maybeReclaimPhysicalTablespace(entry: Entry): Unit = {
    val now      = System.currentTimeMillis()
    val lastPhys = lastPhysicalReclaimAt.getOrElse(entry.config.id, 0L)
    if (now - lastPhys >= 10L * 60L * 1000L) {
      lastPhysicalReclaimAt.update(entry.config.id, now)
      try {
        val reclaimer = new CaptureLogPhysicalReclaimer(
          () => openState(entry.config),
          entry.config.id,
          PhysicalReclaimPolicy(minReclaimedBytes = 0L, minFreeBytes = 32L * 1024 * 1024, minFragmentationRatio = 0.25))
        reclaimer.initialize()
        val res = reclaimer.reclaim(now)
        if (res.status != "SKIPPED") {
          logger.info(
            "CDC capture physical tablespace reclaim capture={} status={} reason={} beforeFree={} afterFree={}",
            entry.config.id,
            res.status,
            res.reason,
            Long.box(res.beforeMetrics.freeBytes),
            Long.box(res.afterMetrics.freeBytes))
        }
      } catch {
        case NonFatal(error) =>
          logger.warn("CDC capture physical reclaim deferred capture={} reason={}", entry.config.id, error.getMessage)
      }
    }
  }

  private def runBackgroundGc(): Unit =
    synchronized(entries.values.toVector).foreach { entry =>
      enforcePerTableQuota(entry)
      reclaimConsumedAndHistoricalLogs(entry)
      maybeReclaimPhysicalTablespace(entry)
    }

  def status: Vector[(String, String)] = synchronized {
    entries.toVector.map { case (id, entry) =>
      id -> entry.reader.cachedStartupEvidence.phase
    }
  }

  def failedCaptures: Vector[(String, Throwable)] = synchronized {
    entries.toVector.flatMap { case (id, entry) =>
      entry.reader.failure.map(id -> _)
    }
  }

  def stop(): Future[Boolean] = synchronized {
    heartbeat.shutdown()
    gcScheduler.shutdown()
    val closing = entries.values.toVector.map { entry =>
      entry.reader.requestClose().flatMap { evidence =>
        val state = if (evidence.reusable) "STOPPED" else "UNKNOWN"
        Future.successful(leases.releaseCapture(entry.lease, state) && evidence.reusable)
      }
    }
    entries.clear()
    val results: Future[Seq[Boolean]] = Future.sequence(closing)
    results.map { outcome =>
      pools.close()
      domainBlockingExecutor.shutdown()
      outcome.forall(identity)
    }
  }

  override def close(): Unit = {
    heartbeat.shutdownNow()
    gcScheduler.shutdownNow()
    Await.result(stop(), Duration.Inf)
    domainBlockingExecutor.shutdownNow()
    ()
  }
}
