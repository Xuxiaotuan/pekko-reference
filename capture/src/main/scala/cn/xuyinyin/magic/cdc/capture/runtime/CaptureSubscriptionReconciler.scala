package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.capture.runtime.CdcCaptureRuntime.Entry
import cn.xuyinyin.magic.cdc.config.CdcCaptureSettings
import cn.xuyinyin.magic.cdc.sharedlog.store.CaptureSubscription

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

  /**
   * Rows one reconcile tick may touch.
   *
   * The tick used to be unbounded, which is not a performance preference but a liveness property: it runs on the
   * domain heartbeat, so a tick that enumerates 10,412 rows takes 128 s and every heartbeat in that window is
   * dropped. 256 rows keeps a tick at tens of milliseconds on this deployment and lets a backlog of ten thousand
   * drain over ~40 ticks (about a minute at the 1.5 s heartbeat) instead of blocking everything meanwhile.
   */
  val ReconcileBatchSize: Int = 256

  /**
   * How many consecutive windows the rotation cycles through before it repeats.
   *
   * `WindowSlots x ReconcileBatchSize` = 64 x 256 = 16,384 rows are therefore visited within 64 ticks. At the
   * domain heartbeat (1.5 s) that is under two minutes, which is the bound that matters: a stuck row can delay a
   * healthy one by at most one cycle, instead of forever.
   */
  val WindowSlots: Int = 64

  /** Offset for tick `tick`: strides through the window slots and wraps. Pure, so it is unit-testable. */
  def windowOffset(tick: Long): Long =
    math.floorMod(tick, WindowSlots.toLong) * ReconcileBatchSize.toLong
}

final private[runtime] class CaptureSubscriptionReconciler(
    incarnation: String,
    openControl: CdcCaptureSettings => Connection,
    openExternalTarget: String => Option[Connection] = _ => None
  )(implicit ec: ExecutionContext) {

  private val logger                  = LoggerFactory.getLogger(getClass)
  private val lastReconciledUpdatedAt = new ConcurrentHashMap[String, Long]()
  private val lastStopEmittedAt       = new ConcurrentHashMap[String, Long]()
  private val startupWakeState        = new ConcurrentHashMap[String, (Long, Int, Long)]()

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

  /** Consecutive ticks whose row batch was full, i.e. a backlog is being worked off. */
  @volatile private var reconcileBacklog = 0L

  /** Per-capture tick counter; only decides where the rotating window starts. */
  private val reconcileTicks = new ConcurrentHashMap[String, java.lang.Long]()

  def resetDomainWake(captureId: String): Unit = {
    startupWakeState.put(captureId, (System.currentTimeMillis(), 0, 0L))
    lastReconciledUpdatedAt.remove(captureId)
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
      try {
        syncTask.setString(1, subscription.status)
        syncTask.setString(2, subscription.requestId)
        syncTask.setString(3, subscription.status)
        syncTask.executeUpdate()
      } catch { case NonFatal(_) => () }
      finally syncTask.close()

      if (subscription.status == "CAPTURE_STOPPED" || subscription.status == "CANCELED") {
        val finalizeCancel = connection.prepareStatement(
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
        )
        try {
          finalizeCancel.setLong(1, System.currentTimeMillis())
          finalizeCancel.setString(2, subscription.requestId)
          finalizeCancel.executeUpdate()
        } catch { case NonFatal(_) => () }
        finally finalizeCancel.close()

        var preInitCanceled = false
        var extTargetIdOpt  = Option.empty[String]
        val taskCheck = connection.prepareStatement(
          "SELECT target_id FROM pekko_cdc_tasks_v1 WHERE task_id = ? AND desired_state = 'CANCELED' AND initialization_evidence IS NULL"
        )
        try {
          taskCheck.setString(1, subscription.requestId)
          val rs = taskCheck.executeQuery()
          try if (rs.next()) {
            preInitCanceled = true
            extTargetIdOpt = Option(rs.getString(1)).map(_.trim).filter(_.nonEmpty)
          } finally rs.close()
        } catch { case NonFatal(_) => () }
        finally taskCheck.close()

        if (preInitCanceled) {
          extTargetIdOpt match {
            case None =>
              val releaseTarget =
                connection.prepareStatement("DELETE FROM pekko_bootstrap_targets WHERE bootstrap_id = ?")
              try {
                releaseTarget.setString(1, subscription.requestId)
                releaseTarget.executeUpdate()
              } catch { case NonFatal(_) => () }
              finally releaseTarget.close()
            case Some(tid) =>
              try {
                openExternalTarget(tid).foreach { targetConn =>
                  try {
                    val ps = targetConn.prepareStatement("DELETE FROM pekko_bootstrap_targets WHERE bootstrap_id = ?")
                    try {
                      ps.setString(1, subscription.requestId)
                      ps.executeUpdate()
                    } finally ps.close()
                  } finally targetConn.close()
                }
              } catch { case NonFatal(_) => () }
          }
        }
      }
    } finally connection.close()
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
    // Monotonic per capture: it only decides where the rotating window starts.
    val tick = reconcileTicks.merge(entry.config.id, 1L, (a, b) => a + b)
    val prevUpdated    = Option(lastReconciledUpdatedAt.get(entry.config.id)).getOrElse(0L)
    val sinceUpdatedAt = math.max(0L, prevUpdated - 5000L)
    var maxSeenUpdated = sinceUpdatedAt
    val connection     = openControl(entry.config)
    try {
      val query = connection.prepareStatement(
        "SELECT task_id,table_name,generation,desired_state,state AS phase,updated_at FROM pekko_cdc_capture_subscription_v1 " +
          "WHERE capture_id=? AND (updated_at>=? OR state IN ('QUEUED','B_PENDING','CANCELING') " +
          "OR (desired_state='CANCELED' AND capture_readiness IN ('CAPTURE_READY','B_PENDING'))) " +
          // Two properties this query must have, both learned the hard way on 2026-12-10.
          //
          // 1. **Bounded work per tick.** Without a LIMIT a tick did one store read plus one projection write per
          //    row; with 10,412 cancelled rows queued that meant a tick of 128 s (measured:
          //    `reconcile appears wedged ... runningForMs=127993`), and every heartbeat in that window was
          //    dropped. A tick must cost O(batch), not O(backlog).
          // 2. **A rotating window, not a fixed one.** Bounding alone is not enough, because the `OR state IN
          //    (...)` clause below selects pending rows *regardless of the watermark*: with a plain `LIMIT` the
          //    same first 256 rows come back every tick, and any of them that cannot make progress becomes
          //    head-of-line blocking for everything behind it. That is exactly what happened - the warning read
          //    `batch was full processed=256 backlogPasses=6651`, i.e. 6,651 ticks over the same 256 rows, while
          //    freshly submitted tables were never reached. An `OFFSET` that advances every tick guarantees each
          //    row is visited within `slots` ticks no matter how many rows are stuck.
          "ORDER BY updated_at ASC, task_id ASC LIMIT ? OFFSET ?")
      try {
        query.setString(1, entry.config.id)
        query.setLong(2, sinceUpdatedAt)
        query.setInt(3, CaptureSubscriptionReconciler.ReconcileBatchSize)
        query.setLong(4, CaptureSubscriptionReconciler.windowOffset(tick))
        val rows = query.executeQuery()
        var processed = 0
        try
          while (rows.next()) {
            processed += 1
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
                    case NonFatal(error) =>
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
                    val prevStop = Option(lastStopEmittedAt.get(requestId)).getOrElse(0L)
                    if (nowMs - prevStop >= 5000L) {
                      entry.reader.unsubscribe(requestId)
                      lastStopEmittedAt.put(requestId, nowMs)
                    }
                  case _ =>
                    lastStopEmittedAt.remove(requestId)
                }
                entry.store.subscription(requestId).foreach(publishSubscription(entry, _))
              } catch {
                case NonFatal(error) =>
                  logger.warn(
                    "CDC capture cancellation deferred capture={} request={} reason={}",
                    entry.config.id,
                    requestId,
                    error.toString)
              }
            }
            entry.store.subscription(requestId).foreach { subscription =>
              if (Set("CAPTURE_READY", "CAPTURE_STOPPED", "CANCELED").contains(subscription.status))
                try publishSubscription(entry, subscription)
                catch {
                  case NonFatal(error) =>
                    logger.warn(
                      "CDC capture readiness projection deferred capture={} request={} reason={}",
                      entry.config.id,
                      requestId,
                      error.toString)
                }
            }
          }
        finally rows.close()
        // The watermark advances unconditionally. Holding it was my first attempt and it was wrong: the
        // `OR state IN (...)` clause selects pending rows without consulting the watermark at all, so holding it
        // changed nothing about which rows came back - it only made the same 256 rows repeat forever. Coverage
        // of the remainder comes from the rotating `OFFSET`, not from withholding the watermark.
        val truncated = processed >= CaptureSubscriptionReconciler.ReconcileBatchSize
        if (truncated) {
          reconcileBacklog += 1L
          if (reconcileBacklog % 10L == 1L)
            logger.warn(
              "CDC capture reconcile batch was full capture={} processed={} backlogPasses={} " +
                "- the window rotates each tick, so the remainder is reached within {} ticks",
              entry.config.id,
              Int.box(processed),
              Long.box(reconcileBacklog),
              Int.box(CaptureSubscriptionReconciler.WindowSlots))
        } else {
          reconcileBacklog = 0L
        }
        if (maxSeenUpdated > sinceUpdatedAt) {
          lastReconciledUpdatedAt.put(entry.config.id, maxSeenUpdated)
        }
        requeueUnpausedSuccessors(entry, connection)
      } finally query.close()
    } finally connection.close()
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
          |                      AND s.table_name = t.table_name AND s.state IN ('B_PENDING', 'CAPTURE_READY'))""".stripMargin)
      val pending = try {
        select.setString(1, entry.config.id)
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
}
