package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.capture.runtime.CdcCaptureRuntime.Entry
import cn.xuyinyin.magic.cdc.config.CdcCaptureSettings
import cn.xuyinyin.magic.cdc.model.SwallowedFailures
import cn.xuyinyin.magic.cdc.sharedlog.store.{AdmissionRejected, CaptureSubscription}

import org.slf4j.LoggerFactory

import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * Projects reader subscription facts into the Control DB (`pekko_cdc_capture_subscription_v1` &
 * `pekko_cdc_tasks_v1`), emits idle-source startup WAKE pulses, and enforces single-generation
 * table conflict pausing without blocking the domain lease heartbeat path.
 */
private[runtime] object CaptureSubscriptionReconciler {

  val ReconcileBatchSize: Int     = 256
  private val QueryTimeoutSeconds = 5
  private val ProjectableStatuses = Set("CAPTURE_READY", "CAPTURE_STOPPED", "CANCELED")

  final private[runtime] case class Candidate(
      requestId: String,
      table: String,
      generation: String,
      desired: String,
      phase: String,
      readiness: String) {
    def canceling: Boolean       = desired == "CANCELED" || phase == "CANCELED"
    def shouldSubscribe: Boolean = desired == "RUNNING" && phase != "PAUSED" && phase != "CANCELED"
    def needsProjection(status: String): Boolean =
      ProjectableStatuses(status) && (status != phase || status != readiness)
  }

  // Only an explicitly identified row error may shrink and retry a page. All shared errors escape immediately.
  private[runtime] def admitPage(page: Vector[Candidate], rejected: AdmissionRejected => Unit)(
      submit: Vector[Candidate] => Unit): Unit = {
    var remaining = page
    while (remaining.nonEmpty) {
      try {
        submit(remaining)
        return
      } catch {
        case e: AdmissionRejected if remaining.exists(_.requestId == e.requestId) =>
          rejected(e)
          remaining = remaining.filterNot(_.requestId == e.requestId)
      }
    }
  }

  private[runtime] final class PendingRetries {
    private val deadlines = new ConcurrentHashMap[(String, String), Long]()
    def due(capture: String, c: Candidate, status: Option[String], now: Long): Boolean = {
      val key = capture -> c.requestId
      if (!c.shouldSubscribe || !status.contains("B_PENDING")) {
        deadlines.remove(key)
        false
      } else {
        val next = now + 30000L
        val deadline = deadlines.computeIfAbsent(key, _ => next)
        now >= deadline && deadlines.replace(key, deadline, next)
      }
    }
  }

  // Keep the lower time bound fixed throughout a sweep. Rows inserted behind the cursor are
  // considered again on wrap, and pending work remains eligible independent of the time bound.
  final private case class Sweep(since: Long, startedAt: Long, after: String) {
    def advance(page: Vector[Candidate], now: Long): Sweep =
      if (page.size < ReconcileBatchSize) Sweep(math.max(0L, startedAt - 5000L), now, "")
      else copy(after = page.last.requestId)
  }

  private[runtime] def readPage(
      connection: Connection,
      captureId: String,
      since: Long,
      after: String): Vector[Candidate] = {
    val query = connection.prepareStatement(
      """SELECT task_id,table_name,generation,desired_state,state,capture_readiness
        |FROM pekko_cdc_capture_subscription_v1
        |WHERE capture_id=? AND task_id>? AND
        |  (updated_at>=? OR state IN ('QUEUED','B_PENDING','CANCELING')
        |   OR (desired_state='CANCELED' AND capture_readiness IN ('CAPTURE_READY','B_PENDING')))
        |ORDER BY task_id LIMIT ?""".stripMargin)
    try {
      query.setQueryTimeout(QueryTimeoutSeconds)
      query.setString(1, captureId)
      query.setString(2, after)
      query.setLong(3, since)
      query.setInt(4, ReconcileBatchSize)
      val rows = query.executeQuery()
      val page = Vector.newBuilder[Candidate]
      try {
        while (rows.next()) {
          page += Candidate(
            rows.getString("task_id"),
            rows.getString("table_name"),
            rows.getString("generation"),
            rows.getString("desired_state"),
            rows.getString("state"),
            rows.getString("capture_readiness"))
        }
      } finally rows.close()
      page.result()
    } finally query.close()
  }
}

final private[runtime] class CaptureSubscriptionReconciler(
    incarnation: String,
    openControl: CdcCaptureSettings => Connection,
    openExternalTarget: String => Option[Connection] = _ => None,
    onSubscriptionReady: String => Unit = _ => (),
    defaultTargetId: Option[String] = None
  )(implicit ec: ExecutionContext) {

  import CaptureSubscriptionReconciler._

  private val logger            = LoggerFactory.getLogger(getClass)
  private val pendingRetries = new PendingRetries
  private val retryAfter = new ConcurrentHashMap[String, Long]()
  private val sweeps            = new ConcurrentHashMap[String, Sweep]()
  private val lastStopEmittedAt = new ConcurrentHashMap[String, Long]()
  private val startupWakeState  = new ConcurrentHashMap[String, (Long, Int, Long)]()

  /**
   * Coalesces ticks *with a deadline*.
   *
   * A bare busy-set silently disabled reconciliation for good whenever one tick hung: it is the only producer
   * of capture-side subscriptions, and it runs on the domain heartbeat, so nothing else would ever retry.
   * See [[ReconcileGate]] for the cluster observation that led here.
   */
  private val reconcileGate = new ReconcileGate()

  /** Ticks dropped because a healthy one was already running. Reported so a burst is distinguishable from a wedge. */
  @volatile private var reconcileCoalesced = 0L

  /** Ticks dropped because the running one is past its deadline. This is the number an operator needs. */
  @volatile private var reconcileStuck = 0L

  def resetDomainWake(captureId: String): Unit = {
    startupWakeState.put(captureId, (System.currentTimeMillis(), 0, 0L))
    retryAfter.remove(captureId)
    sweeps.remove(captureId)
  }

  def publishSubscription(entry: Entry, subscription: CaptureSubscription): Unit = {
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
      val readinessChanged = try {
        syncTask.setString(1, subscription.status)
        syncTask.setString(2, subscription.requestId)
        syncTask.setString(3, subscription.status)
        syncTask.executeUpdate() > 0
      } catch { case NonFatal(_) => false }
      finally syncTask.close()

      if (subscription.status == "CAPTURE_READY" && readinessChanged) {
        val task = connection.prepareStatement(
          "SELECT 1 FROM pekko_cdc_tasks_v1 WHERE task_id=? AND desired_state='RUNNING' AND phase='QUEUED'")
        try {
          task.setQueryTimeout(QueryTimeoutSeconds)
          task.setString(1, subscription.requestId)
          val rows = task.executeQuery()
          try if (rows.next()) onSubscriptionReady(subscription.requestId)
          finally rows.close()
        } finally task.close()
      }

      if (subscription.status == "CAPTURE_STOPPED" || subscription.status == "CANCELED") {
        // For CAPTURE_STOPPED (K bound), activated tasks must not be finalized until the worker's
        // durable drain proof (`pekko_capture_drain_v1`) reaches `RELEASED`. Pre-init tasks or
        // CANCELED (no B) subscriptions may finalize directly.
        val drainReleased =
          subscription.status == "CANCELED" ||
            entry.store.drainRecord(subscription.requestId, subscription.generation).exists(_.isReleased)
        val finalizeSql =
          if (drainReleased)
            """UPDATE pekko_cdc_tasks_v1
              |SET phase = 'CANCELED',
              |    runtime_health = 'PAUSED',
              |    cancel_evidence = COALESCE(cancel_evidence, 'K_SEALED_CANCEL'),
              |    schedulable = FALSE,
              |    observed_at = ?
              |WHERE task_id = ?
              |  AND desired_state = 'CANCELED'
              |  AND phase = 'CANCELING'
              |  AND release_status = 'RELEASED'""".stripMargin
          else
            """UPDATE pekko_cdc_tasks_v1
              |SET phase = 'CANCELED',
              |    runtime_health = 'PAUSED',
              |    cancel_evidence = COALESCE(cancel_evidence, 'K_SEALED_CANCEL'),
              |    schedulable = FALSE,
              |    observed_at = ?
              |WHERE task_id = ?
              |  AND desired_state = 'CANCELED'
              |  AND phase = 'CANCELING'
              |  AND release_status = 'RELEASED'
              |  AND initialization_evidence IS NULL""".stripMargin
        val finalizeCancel = connection.prepareStatement(finalizeSql)
        try {
          finalizeCancel.setLong(1, System.currentTimeMillis())
          finalizeCancel.setString(2, subscription.requestId)
          finalizeCancel.executeUpdate()
        } catch {
          case NonFatal(error) =>
            // The subscription is already released, so a failure here leaves the task in CANCELING for good: it
            // cannot be cancelled again (that path requires CANCELING) and it will never reach CANCELED.
            SwallowedFailures.run(
              "capture.reconcile.finalize-cancel",
              "the task stays in CANCELING forever because the release is already recorded"
            )(throw error)(logger)
        } finally finalizeCancel.close()

        releasePreInitOwnership(connection, subscription.requestId)
      }
    } finally connection.close()
  }

  private[runtime] def releasePreInitOwnership(connection: Connection, requestId: String): Unit = {
    var preInitCanceled = false
    var extTargetIdOpt  = Option.empty[String]
    val taskCheck = connection.prepareStatement(
      "SELECT target_id FROM pekko_cdc_tasks_v1 WHERE task_id = ? AND desired_state = 'CANCELED' AND initialization_evidence IS NULL"
    )
    try {
      taskCheck.setString(1, requestId)
      val rs = taskCheck.executeQuery()
      try
        if (rs.next()) {
          preInitCanceled = true
          extTargetIdOpt = Option(rs.getString(1)).map(_.trim).filter(_.nonEmpty)
        }
      finally rs.close()
    } catch {
      case NonFatal(error) =>
        // This query decides whether the ownership row should be released. Swallowing it left
        // `preInitCanceled = false`, so the release block was skipped and the table name stayed occupied by a
        // task that no longer exists - the operator got `target_owner_conflict` on an empty target and the only
        // recovery was a hand-written DELETE.
        SwallowedFailures.run(
          "capture.reconcile.pre-init-cancel-probe",
          "the bootstrap ownership row is not released, so the table name stays occupied by a cancelled task"
        )(throw error)(logger)
    } finally taskCheck.close()

    if (preInitCanceled) {
      extTargetIdOpt.orElse(defaultTargetId) match {
        case None =>
          val releaseTarget =
            connection.prepareStatement("DELETE FROM pekko_bootstrap_targets WHERE bootstrap_id = ?")
          try {
            releaseTarget.setString(1, requestId)
            releaseTarget.executeUpdate()
          } catch {
            case NonFatal(error) =>
              SwallowedFailures.run(
                "capture.reconcile.release-ownership-row",
                "the ownership row survives the cancel and the table name stays occupied"
              )(throw error)(logger)
          } finally releaseTarget.close()
        case Some(tid) =>
          try {
            openExternalTarget(tid).foreach { targetConn =>
              try {
                val ps = targetConn.prepareStatement("DELETE FROM pekko_bootstrap_targets WHERE bootstrap_id = ?")
                try {
                  ps.setString(1, requestId)
                  ps.executeUpdate()
                } finally ps.close()
              } finally targetConn.close()
            }
          } catch {
            case NonFatal(error) =>
              SwallowedFailures.run(
                "capture.reconcile.release-external-ownership-row",
                "an external target endpoint keeps an ownership row for a cancelled task"
              )(throw error)(logger)
          }
      }
    }
  }

  def scheduleReconcile(entry: Entry): Unit = {
    import ReconcileGate._
    val now = System.currentTimeMillis()
    reconcileGate.tryEnter(entry.config.id, now) match {
      case Admit =>
        Future {
          try reconcileSubscriptions(entry)
          finally reconcileGate.exit(entry.config.id)
        }
      case Coalesced(runningFor) =>
        reconcileCoalesced += 1L
        if (reconcileCoalesced % 50L == 1L)
          logger.warn(
            "CDC capture reconcile coalesced capture={} runningForMs={} droppedSoFar={}",
            entry.config.id,
            Long.box(runningFor),
            Long.box(reconcileCoalesced))
      case Stuck(runningFor) =>
        // Loud, and still no second tick. Starting one beside the wedged tick is what exhausted the control
        // pool and took the public API down with it (see [[ReconcileGate]]); the tick itself is what has to be
        // bounded, so this reports the condition instead of adding pressure to a pool that cannot take it.
        reconcileStuck += 1L
        if (reconcileStuck % 5L == 1L || runningFor >= 300000L)
          logger.warn(
            "CDC capture reconcile appears wedged capture={} runningForMs={} warnings={} " +
              "- ticks are being dropped until it returns; subscriptions stay QUEUED",
            entry.config.id,
            Long.box(runningFor),
            Long.box(reconcileStuck))
    }
  }

  private def pulseIdleStartupWake(entry: Entry): Unit = {
    val nowMs = System.currentTimeMillis()
    Option(startupWakeState.get(entry.config.id)).foreach { case (startedAt, slot, lastPulseAt) =>
      if (slot < 6 && nowMs - startedAt >= 1500L && nowMs - lastPulseAt >= 2500L) {
        if (entry.reader.cachedStartupEvidence.phase == "ADMISSION_READY") {
          startupWakeState.remove(entry.config.id)
        } else {
          try {
            if (entry.reader.pulseStartupWake(incarnation, slot)) {
              logger.info(
                "CDC capture emitted idle-source WAKE pulse capture={} slot={}",
                entry.config.id,
                Int.box(slot))
              startupWakeState.put(entry.config.id, (startedAt, slot + 1, nowMs))
            }
          } catch {
            case NonFatal(error) =>
              logger.debug(
                "CDC capture startup WAKE pulse skipped capture={} reason={}",
                entry.config.id,
                error.getMessage)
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
      try rs.next() && (rs.getString("desired_state") == "CANCELED" || rs.getString("state") == "CANCELED")
      finally rs.close()
    } finally st.close()
  }

  private def reconcileSubscriptions(entry: Entry): Unit = {
    pulseIdleStartupWake(entry)
    val captureId  = entry.config.id
    val sweep      = sweeps.computeIfAbsent(captureId, _ => Sweep(0L, System.currentTimeMillis(), ""))
    val connection = openControl(entry.config)
    try {
      val page     = readPage(connection, captureId, sweep.since, sweep.after)
      val statuses = entry.store.subscriptionStatuses(page.map(_.requestId))
      val now = System.currentTimeMillis()
      val paused = retryAfter.getOrDefault(captureId, 0L) > now
      val active = if (paused) Set.empty[String] else entry.store.activeTables(page.collect {
        case c if c.shouldSubscribe && !statuses.contains(c.requestId) => c.table
      })
      val batchable = page.filter { c =>
        val status = statuses.get(c.requestId)
        if (paused) c.shouldSubscribe && status.isEmpty
        else pendingRetries.due(captureId, c, status, now) ||
          (c.shouldSubscribe && status.isEmpty && !active(c.table))
      }
      if (!paused && batchable.nonEmpty) {
        try {
          admitPage(batchable, e => logger.warn(
            "CDC capture admission rejected capture={} request={} reason={}", captureId, e.requestId, e.toString)) { rows =>
            entry.reader.subscribeBatch(rows.map(c => (c.requestId, c.table, c.generation)))
            ()
          }
          retryAfter.remove(captureId)
        } catch {
          case NonFatal(error) =>
            retryAfter.put(captureId, System.currentTimeMillis() + 5000L)
            logger.warn(s"CDC capture admission deferred capture=$captureId size=${batchable.size}", error)
        }
      }
      // Deferred rows remain QUEUED or B_PENDING and are selected on wrap. Never fan out a shared failure.
      val batched = batchable.iterator.map(_.requestId).toSet
      page.foreach { candidate =>
        if (!batched.contains(candidate.requestId)) {
          try reconcileCandidate(entry, connection, candidate, statuses.get(candidate.requestId))
          catch {
            case NonFatal(error) =>
              logger.warn(
                "CDC capture reconciliation deferred capture={} request={} reason={}",
                captureId,
                candidate.requestId,
                error.toString)
          }
        }
      }
      sweeps.replace(captureId, sweep, sweep.advance(page, System.currentTimeMillis()))
      requeueUnpausedSuccessors(entry, connection)
    } finally connection.close()
  }

  private def reconcileCandidate(
      entry: Entry,
      connection: Connection,
      candidate: Candidate,
      status: Option[String]): Unit = {
    val requestId = candidate.requestId
    if (candidate.shouldSubscribe && status.isEmpty) {
      entry.store.activeSubscription(candidate.table) match {
        case Some(active) if active.requestId == requestId =>
          if (candidate.needsProjection(active.status)) publishSubscription(entry, active)
        case Some(active) if isSubscriptionCanceledInControl(connection, entry.config.id, active.requestId) =>
          logger.debug(
            "Deferring replacement subscription {} while predecessor {} seals K",
            requestId,
            active.requestId)
        case Some(active) =>
          pauseConflictingProjection(entry, requestId, candidate.table, candidate.generation, active)
        case None =>
          entry.reader.subscribe(requestId, candidate.table, candidate.generation)
      }
    } else if (candidate.canceling && status.nonEmpty) {
      val current = entry.store.subscription(requestId)
      val now     = System.currentTimeMillis()
      current.foreach { subscription =>
        subscription.status match {
          case "B_PENDING" =>
            entry.reader.cancelPending(requestId)
            lastStopEmittedAt.remove(requestId)
          case "CAPTURE_READY" =>
            val previousStop = Option(lastStopEmittedAt.get(requestId)).getOrElse(0L)
            if (now - previousStop >= 5000L) {
              entry.reader.unsubscribe(requestId)
              lastStopEmittedAt.put(requestId, now)
            }
          case _ =>
            lastStopEmittedAt.remove(requestId)
        }
      }
      entry.store.subscription(requestId).foreach(publishSubscription(entry, _))
    } else if (status.exists(candidate.needsProjection)) {
      // Statuses only decide which rows need review. Read and validate the current B/K evidence
      // before publishing it, so a status sampled before a concurrent change cannot be published.
      entry.store
        .subscription(requestId)
        .filter(sub => candidate.needsProjection(sub.status))
        .foreach(publishSubscription(entry, _))
    }
  }

  /**
   * Re-queues tasks that were paused because their table already had a live subscription, once that
   * predecessor is gone.
   *
   * `pauseConflictingProjection` correctly refuses to run two subscriptions for one table. But the pause used
   * to be one-way: after the predecessor sealed `K`, the successor stayed `PAUSED` with
   * `TABLE_ALREADY_SUBSCRIBED` forever, so an operator had to re-register under a new table name. This step
   * closes that loop — the pause becomes "wait", not "fail". It only ever touches tasks whose failure code is
   * exactly the conflict code, and only when no active subscription remains for the table.
   */
  private def requeueUnpausedSuccessors(entry: Entry, connection: Connection): Unit = {
    try {
      val select = connection.prepareStatement(
        """SELECT t.task_id, t.table_name FROM pekko_cdc_tasks_v1 t
          |WHERE t.capture_id = ? AND t.failure_code = 'TABLE_ALREADY_SUBSCRIBED' AND t.desired_state = 'RUNNING'
          |  AND t.phase = 'PAUSED'
          |  AND NOT EXISTS (SELECT 1 FROM pekko_cdc_capture_subscription_v1 s
          |                    WHERE s.capture_id = t.capture_id AND s.task_id <> t.task_id
          |                      AND s.table_name = t.table_name AND s.state IN ('B_PENDING', 'CAPTURE_READY'))
          |ORDER BY t.task_id LIMIT ?""".stripMargin)
      val pending =
        try {
          select.setQueryTimeout(QueryTimeoutSeconds)
          select.setString(1, entry.config.id)
          select.setInt(2, ReconcileBatchSize)
          val rs = select.executeQuery()
          try {
            val buf = scala.collection.mutable.ArrayBuffer.empty[(String, String)]
            while (rs.next()) buf += (rs.getString(1) -> rs.getString(2))
            buf.toVector
          } finally rs.close()
        } finally select.close()

      pending.foreach { case (taskId, table) =>
        val requeue = connection.prepareStatement(
          """UPDATE pekko_cdc_tasks_v1
            |SET phase = 'QUEUED',
            |    runtime_health = 'WAITING',
            |    capture_readiness = 'UNKNOWN',
            |    failure_code = NULL,
            |    failure_detail = NULL,
            |    schedulable = TRUE,
            |    observed_at = ?
            |WHERE task_id = ? AND failure_code = 'TABLE_ALREADY_SUBSCRIBED' AND phase = 'PAUSED'""".stripMargin)
        try {
          requeue.setLong(1, System.currentTimeMillis())
          requeue.setString(2, taskId)
          if (requeue.executeUpdate() > 0) {
            val sync = connection.prepareStatement(
              "UPDATE pekko_cdc_capture_subscription_v1 SET state = 'QUEUED', capture_readiness = 'QUEUED', initialization_evidence = NULL, control_revision = control_revision + 1, updated_at = ? WHERE capture_id = ? AND task_id = ? AND state = 'PAUSED'")
            try {
              sync.setLong(1, System.currentTimeMillis())
              sync.setString(2, entry.config.id)
              sync.setString(3, taskId)
              sync.executeUpdate()
            } finally sync.close()
            logger.info(
              "CDC capture re-queued subscription blocked by a sealed predecessor capture={} request={} table={}",
              entry.config.id,
              taskId,
              table)
          }
        } finally requeue.close()
      }
    } catch {
      case NonFatal(error) =>
        logger.debug("CDC capture successor re-queue skipped capture={} reason={}", entry.config.id, error.toString)
    }
  }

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
      } catch {
        case NonFatal(error) =>
          // The subscription is already paused by this point. Leaving the task row un-paused makes it look runnable
          // while its subscription can never be activated, so the worker re-dispatches it forever.
          SwallowedFailures.run(
            "capture.reconcile.sync-task-paused",
            "the task row stays schedulable while its subscription is paused, so it is re-dispatched forever"
          )(throw error)(logger)
      } finally syncTask.close()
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
}
