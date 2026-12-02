package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.bootstrap.{BootstrapJdbc, BootstrapProgress}
import cn.xuyinyin.magic.cdc.runtime.{CdcRuntimeLeaseStore, TaskLease, TaskProgressSnapshot, WorkerLease}
import cn.xuyinyin.magic.connectors.mysql.source.capture.CaptureFenceBinding

import java.sql.Connection
import java.util.UUID

/**
 * Owns task scheduling grants, runtime lease progress commits, L-frame dispatch
 * wakeups, and bounded cold-page recovery for CdcTaskStore.
 */
private[platform] final class CdcTaskGrantStore(
    jdbc: BootstrapJdbc,
    limits: CdcPlatformLimits,
    requireCaptureReadiness: Boolean,
    owner: Connection => Map[String, String],
    managedOn: (Connection, String) => Option[CdcManagedOwner],
    row: (Connection, String, Boolean) => Option[CdcTaskRecord],
    record: Map[String, String] => CdcTaskRecord,
    permit: Map[String, String] => CdcBRecoveryPermit,
    fenceBinding: Map[String, String] => CaptureFenceBinding,
    syncCaptureSubscription: (Connection, String, Long) => Unit) {
  import jdbc._

  /** Admit only the claimed v2 recovery task while its capture reader is paused. */
  def claimFenceRecovery(attempt: String, captures: Set[String], now: Long): Option[CdcTaskGrant] =
    claimFenceRecoveryInternal(attempt, captures, now, None).map(_._1)

  def claimFenceRecoveryWithLease(
      attempt: String,
      captures: Set[String],
      now: Long,
      worker: WorkerLease,
      leases: CdcRuntimeLeaseStore): Option[(CdcTaskGrant, TaskLease)] =
    claimFenceRecoveryInternal(attempt, captures, now, Some(worker -> leases)).collect { case (grant, Some(lease)) => grant -> lease }

  private def claimFenceRecoveryInternal(
      attempt: String,
      captures: Set[String],
      now: Long,
      lease: Option[(WorkerLease, CdcRuntimeLeaseStore)]): Option[(CdcTaskGrant, Option[TaskLease])] = transaction { c =>
    val o = owner(c)
    if (o("status") != "ACTIVE" || o("owner_attempt") != attempt || managedOn(c, attempt).isEmpty || captures.isEmpty) None
    else {
      val count = query(c, "SELECT COUNT(*) AS n FROM pekko_cdc_grants_v1 WHERE pool='SNAPSHOT' AND status IN ('ACTIVE','UNKNOWN')").head("n").toInt
      if (count >= limits.snapshotSteps) None
      else {
        val permits =
          query(c, "SELECT * FROM pekko_cdc_b_recovery_v1 WHERE claimed_by=? AND proof_version=2 ORDER BY task_id LIMIT 2 FOR UPDATE", attempt)
        require(permits.size <= 1, "multiple fenced recoveries require separate admission")
        permits.headOption.map(permit).filter(p => captures(p.captureId)).flatMap { p =>
          val fences = query(c, "SELECT * FROM pekko_cdc_b_fence_v2 WHERE permit_id=? FOR UPDATE", p.id)
          require(fences.size == 1, "source fence evidence missing")
          val f = fenceBinding(fences.head)
          require(
            f.table == p.table && f.generation == p.generation && f.action == "SUBSCRIBE" && f.operation == MySQLCdcGroup.hash(
              p.captureId + "|B|" + p.taskId),
            "source fence evidence mismatch")
          if (p.consumed)
            require(
              query(c, "SELECT 1 FROM pekko_cdc_b_receipt_v2 WHERE permit_id=? AND task_id=? AND owner_attempt=?", p.id, p.taskId, attempt).size == 1,
              "consumed recovery receipt missing")
          val released = query(c, "SELECT 1 FROM pekko_cdc_b_release_v2 WHERE permit_id=?", p.id).nonEmpty
          row(c, p.taskId, true)
            .filter(t =>
              !released && t.view.captureId == p.captureId && t.view.desiredState == "RUNNING" &&
                t.grantId.isEmpty && t.workPool == "SNAPSHOT" && t.dueAt <= now && !Set("PAUSED", "CANCELED")(t.view.phase))
            .flatMap { task =>
              val eligible = query(c, "SELECT 1 FROM pekko_cdc_tasks_v1 WHERE task_id=? AND schedulable=TRUE", task.view.taskId).nonEmpty
              if (!eligible) None
              else {
                val taskLease = lease.flatMap { case (worker, store) => store.claimTaskOn(c, worker, task.view.taskId, task.view.captureId) }
                if (lease.nonEmpty && taskLease.isEmpty) None
                else {
                  val id = UUID.randomUUID().toString
                  update(c, "INSERT INTO pekko_cdc_grants_v1 VALUES(?,?,?,?,'ACTIVE',?,NULL)", id, task.view.taskId, attempt, "SNAPSHOT", now)
                  update(
                    c,
                    "UPDATE pekko_cdc_tasks_v1 SET grant_id=?,grant_owner=?,release_status='IN_USE',runtime_health='WORKING',observed_at=?,schedulable=FALSE WHERE task_id=?",
                    id,
                    attempt,
                    now,
                    task.view.taskId)
                  Some(CdcTaskGrant(id, attempt, "SNAPSHOT", row(c, task.view.taskId, false).get) -> taskLease)
                }
              }
            }
        }
      }
    }
  }

  def claim(attempt: String, pool: String, ready: Set[String], now: Long, onlyTasks: Option[Set[String]] = None): Option[CdcTaskGrant] =
    claimInternal(attempt, pool, ready, now, onlyTasks, None).map(_._1)

  /**
   * Atomically acquires the runtime task lease and the legacy execution grant.
   * The runtime lease table and the task/grant tables share this transaction.
   */
  def claimWithLease(
      attempt: String,
      pool: String,
      ready: Set[String],
      now: Long,
      onlyTasks: Option[Set[String]],
      worker: WorkerLease,
      leases: CdcRuntimeLeaseStore): Option[(CdcTaskGrant, TaskLease)] =
    claimInternal(attempt, pool, ready, now, onlyTasks, Some(worker -> leases)).collect { case (grant, Some(lease)) => grant -> lease }

  private def claimInternal(
      attempt: String,
      pool: String,
      ready: Set[String],
      now: Long,
      onlyTasks: Option[Set[String]],
      lease: Option[(WorkerLease, CdcRuntimeLeaseStore)]): Option[(CdcTaskGrant, Option[TaskLease])] = transaction { c =>
    require(pool == "SNAPSHOT" || pool == "TAIL")
    val o = owner(c)
    if (o("status") != "ACTIVE" || o("owner_attempt") != attempt || ready.isEmpty || onlyTasks.exists(_.isEmpty)) None
    else {
      val count   = query(c, "SELECT COUNT(*) AS n FROM pekko_cdc_grants_v1 WHERE pool=? AND status IN ('ACTIVE','UNKNOWN')", pool).head("n").toInt
      val maximum = if (pool == "TAIL") limits.tailSteps else limits.snapshotSteps
      if (count >= maximum) None
      else {
        val captureIds = ready.toVector.sorted
        require(captureIds.size <= 32, "too many configured capture domains")
        val candidates = selectClaimCandidates(c, pool, ready, captureIds, now, onlyTasks)
        candidates.sortBy(t => (t.dueAt, t.view.taskId)).headOption.flatMap { task =>
          val taskLease = lease.flatMap { case (worker, store) => store.claimTaskOn(c, worker, task.view.taskId, task.view.captureId) }
          if (lease.nonEmpty && taskLease.isEmpty) None
          else {
            val id = UUID.randomUUID().toString
            update(c, "INSERT INTO pekko_cdc_grants_v1 VALUES(?,?,?,?,'ACTIVE',?,NULL)", id, task.view.taskId, attempt, pool, now)
            update(
              c,
              "UPDATE pekko_cdc_tasks_v1 SET grant_id=?,grant_owner=?,release_status='IN_USE',runtime_health='WORKING',observed_at=?,schedulable=FALSE WHERE task_id=?",
              id,
              attempt,
              now,
              task.view.taskId)
            Some(CdcTaskGrant(id, attempt, pool, row(c, task.view.taskId, false).get) -> taskLease)
          }
        }
      }
    }
  }

  private def selectClaimCandidates(
      c: Connection,
      pool: String,
      ready: Set[String],
      captureIds: Vector[String],
      now: Long,
      onlyTasks: Option[Set[String]]): Vector[CdcTaskRecord] = onlyTasks match {
    case Some(ids) =>
      require(ids.size <= 32, "too many pinned validation tasks")
      ids.toVector.sorted
        .flatMap { id =>
          query(
            c,
            "SELECT * FROM pekko_cdc_tasks_v1 WHERE task_id=? AND work_pool=? AND desired_state='RUNNING' AND phase NOT IN ('PAUSED','CANCELED') AND schedulable=TRUE AND due_at<=? FOR UPDATE",
            id,
            pool,
            now).map(record)
        }
        .filter(t => ready(t.view.captureId) && captureSubscriptionReady(c, t))
    case None =>
      // Equality predicates match the scheduling index prefix. At most one head row
      // per configured capture is locked; terminal and unready domains are never scanned.
      captureIds
        .flatMap { capture =>
          val readiness =
            if (requireCaptureReadiness)
              " AND EXISTS (SELECT 1 FROM pekko_cdc_capture_subscription_v1 ready_subscription WHERE ready_subscription.task_id=pekko_cdc_tasks_v1.task_id AND ready_subscription.capture_id=pekko_cdc_tasks_v1.capture_id AND ready_subscription.state='CAPTURE_READY' AND ready_subscription.capture_readiness='CAPTURE_READY')"
            else ""
          query(
            c,
            s"SELECT * FROM pekko_cdc_tasks_v1 WHERE capture_id=? AND work_pool=? AND desired_state='RUNNING' AND phase NOT IN ('PAUSED','CANCELED') AND schedulable=TRUE AND due_at<=?$readiness ORDER BY due_at,task_id LIMIT 1 FOR UPDATE",
            capture,
            pool,
            now).map(record)
        }
        .filter(t => captureSubscriptionReady(c, t))
  }

  /**
   * Worker-only mode must wait for the shared Reader's durable CAPTURE_READY
   * subscription. Production enables the Control DB projection; legacy
   * fixtures retain the previous scheduling behavior.
   */
  private def captureSubscriptionReady(c: Connection, task: CdcTaskRecord): Boolean = {
    if (!requireCaptureReadiness) true
    else if (query(c, "SELECT 1 AS n FROM pekko_cdc_capture_owner_v1 WHERE capture_id=?", task.view.captureId).isEmpty)
      query(
        c,
        "SELECT 1 AS n FROM pekko_cdc_capture_subscription_v1 WHERE task_id=? AND capture_id=? AND state='CAPTURE_READY' AND capture_readiness='CAPTURE_READY' LIMIT 1",
        task.view.taskId,
        task.view.captureId).nonEmpty
    else
      query(
        c,
        "SELECT 1 AS n FROM pekko_cdc_capture_subscription_v1 s " +
          "JOIN pekko_cdc_capture_owner_v1 o ON o.capture_id=s.capture_id " +
          "WHERE s.task_id=? AND s.capture_id=? AND s.state='CAPTURE_READY' AND s.capture_readiness='CAPTURE_READY' " +
          "AND o.state='ACTIVE' AND s.capture_owner_epoch=o.owner_epoch " +
          "AND (s.capture_lease_id IS NULL OR s.capture_lease_id=o.lease_id) LIMIT 1",
        task.view.taskId,
        task.view.captureId).nonEmpty
  }

  private def requireGrant(c: Connection, grant: CdcTaskGrant): CdcTaskRecord = {
    val r = row(c, grant.task.view.taskId, true).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
    if (!r.grantId.contains(grant.id) || !r.grantOwner.contains(grant.owner)) throw new CdcPlatformException("STALE_GRANT")
    r
  }

  def continuation(grant: CdcTaskGrant): Option[BootstrapProgress] = continuationWithProvenance(grant)._1

  /** Cross-owner evidence remains a candidate until Runner compares it with persisted Journal. */
  def continuationWithProvenance(grant: CdcTaskGrant): (Option[BootstrapProgress], Boolean) = connection { c =>
    val r = query(
      c,
      "SELECT continuation_json,continuation_owner FROM pekko_cdc_tasks_v1 WHERE task_id=? AND grant_id=? AND grant_owner=?",
      grant.task.view.taskId,
      grant.id,
      grant.owner).head
    val previous = Option(r("continuation_owner"))
    val same     = previous.contains(grant.owner)
    val inherited = previous.exists { p =>
      query(
        c,
        "SELECT previous.lineage FROM pekko_cdc_clean_owner_v1 previous JOIN pekko_cdc_clean_owner_v1 current_owner ON previous.lineage=current_owner.lineage WHERE previous.owner_attempt=? AND previous.clean=TRUE AND current_owner.owner_attempt=?",
        p,
        grant.owner).nonEmpty
    }
    (if (same || inherited) Option(r("continuation_json")).map(CdcProgressJson.decode) else None, same)
  }

  def finish(
      grant: CdcTaskGrant,
      progress: BootstrapProgress,
      initialization: Option[String],
      readiness: String,
      didWork: Boolean,
      validationComplete: Boolean,
      delay: Long,
      now: Long,
      taskLease: Option[TaskLease] = None): Unit = transaction { c =>
    val old      = requireGrant(c, grant)
    val canceled = old.view.desiredState == "CANCELED"
    val phase    = if (canceled && !Set("PAUSED", "CANCELED").contains(progress.phase)) "CANCELING" else progress.phase
    update(c, "UPDATE pekko_cdc_grants_v1 SET status='RELEASED',finished_at=? WHERE grant_id=? AND status='ACTIVE'", now, grant.id)
    update(
      c,
      "UPDATE pekko_cdc_tasks_v1 SET phase=?,journal_revision=?,execution_id=?,capture_readiness=?,initialization_evidence=?,runtime_health=?,release_status='RELEASED',failure_code=?,observed_at=?,last_verified_at=?,due_at=?,grant_id=NULL,grant_owner=NULL,continuation_json=?,continuation_owner=?,work_pool=?,schedulable=?,delta_after=? WHERE task_id=?",
      phase,
      progress.revision,
      Option(progress.executionId).filter(_.nonEmpty).orNull,
      readiness,
      initialization.orElse(old.view.initializationEvidence).orNull,
      if (phase == "PAUSED") "PAUSED"
      else if (phase == "CANCELED") "STOPPED"
      else if (validationComplete && progress.phase == "STREAMING") "HEALTHY"
      else "VERIFYING",
      if (validationComplete && progress.phase == "STREAMING") null else progress.failure.orNull,
      now,
      if (validationComplete) Long.box(now) else old.view.lastVerifiedAt.map(Long.box).orNull,
      now + math.max(0L, delay),
      CdcProgressJson.encode(progress),
      grant.owner,
      if (progress.phase == "STREAMING" || (phase == "CANCELING" && old.workPool == "TAIL")) "TAIL" else "SNAPSHOT",
      !Set("PAUSED", "CANCELED").contains(
        phase) && (phase != "STREAMING" || !validationComplete || canceled || old.wakeSequence > progress.deltaAfter),
      progress.deltaAfter,
      old.view.taskId)
    taskLease.foreach(lease =>
      updateTaskLease(
        c,
        lease,
        TaskProgressSnapshot(progress.deltaAfter, progress.revision, Option(progress.completionRoot).filter(_.nonEmpty)),
        "RELEASED"))
    syncCaptureSubscription(c, old.view.taskId, now)
  }

  def defer(grant: CdcTaskGrant, delay: Long, now: Long, taskLease: Option[TaskLease] = None): Unit = transaction { c =>
    val old = requireGrant(c, grant)
    update(c, "UPDATE pekko_cdc_grants_v1 SET status='RELEASED',finished_at=? WHERE grant_id=?", now, grant.id)
    update(
      c,
      "UPDATE pekko_cdc_tasks_v1 SET grant_id=NULL,grant_owner=NULL,release_status='RELEASED',runtime_health='WAITING',due_at=?,schedulable=TRUE WHERE task_id=?",
      now + delay,
      old.view.taskId)
    taskLease.foreach(lease =>
      updateTaskLease(c, lease, TaskProgressSnapshot(lease.lastLSeq, lease.lastJournalRevision, lease.lastTargetBatch), "RELEASED"))
    syncCaptureSubscription(c, old.view.taskId, now)
  }

  def finishFailureReleased(grant: CdcTaskGrant, code: String, now: Long, taskLease: Option[TaskLease] = None): Unit = transaction { c =>
    requireGrant(c, grant)
    update(c, "UPDATE pekko_cdc_grants_v1 SET status='RELEASED',finished_at=? WHERE grant_id=?", now, grant.id)
    update(
      c,
      "UPDATE pekko_cdc_tasks_v1 SET phase='PAUSED',runtime_health='PAUSED',release_status='RELEASED',failure_code=?,observed_at=?,schedulable=FALSE,grant_id=NULL,grant_owner=NULL WHERE task_id=?",
      code,
      now,
      grant.task.view.taskId)
    taskLease.foreach(lease =>
      updateTaskLease(c, lease, TaskProgressSnapshot(lease.lastLSeq, lease.lastJournalRevision, lease.lastTargetBatch), "RELEASED"))
    syncCaptureSubscription(c, grant.task.view.taskId, now)
  }

  /** Release a grant acquired immediately before a planned runtime stop. */
  def finishPlannedStop(grant: CdcTaskGrant, now: Long, taskLease: Option[TaskLease] = None): Unit = transaction { c =>
    val old = requireGrant(c, grant)
    update(c, "UPDATE pekko_cdc_grants_v1 SET status='RELEASED',finished_at=? WHERE grant_id=?", now, grant.id)
    update(
      c,
      "UPDATE pekko_cdc_tasks_v1 SET runtime_health='WAITING',release_status='RELEASED',failure_code=NULL,observed_at=?,schedulable=TRUE,grant_id=NULL,grant_owner=NULL,due_at=? WHERE task_id=?",
      now,
      now,
      old.view.taskId)
    taskLease.foreach(lease =>
      updateTaskLease(c, lease, TaskProgressSnapshot(lease.lastLSeq, lease.lastJournalRevision, lease.lastTargetBatch), "RELEASED"))
    syncCaptureSubscription(c, old.view.taskId, now)
  }

  def finishUnknown(grant: CdcTaskGrant, code: String, now: Long, taskLease: Option[TaskLease] = None): Unit = transaction { c =>
    val current = owner(c)
    requireGrant(c, grant)
    update(c, "UPDATE pekko_cdc_grants_v1 SET status='UNKNOWN' WHERE grant_id=?", grant.id)
    update(
      c,
      "UPDATE pekko_cdc_tasks_v1 SET phase='PAUSED',runtime_health='UNKNOWN',release_status='UNKNOWN',failure_code=?,observed_at=?,schedulable=FALSE WHERE task_id=?",
      code,
      now,
      grant.task.view.taskId)
    taskLease.foreach(lease =>
      updateTaskLease(c, lease, TaskProgressSnapshot(lease.lastLSeq, lease.lastJournalRevision, lease.lastTargetBatch), "UNKNOWN"))
    syncCaptureSubscription(c, grant.task.view.taskId, now)
    if (current("owner_attempt") == grant.owner && managedOn(c, grant.owner).nonEmpty)
      update(c, "UPDATE pekko_cdc_owner_v1 SET status='UNKNOWN',updated_at=? WHERE platform_id='default'", now)
  }

  private def updateTaskLease(c: Connection, lease: TaskLease, progress: TaskProgressSnapshot, state: String): Unit = {
    require(Set("RELEASED", "UNKNOWN").contains(state), "invalid task lease transition")
    val changed = update(
      c,
      "UPDATE pekko_cdc_task_lease_v1 SET last_l_seq=CASE WHEN last_l_seq<? THEN ? ELSE last_l_seq END,last_journal_revision=CASE WHEN last_journal_revision<? THEN ? ELSE last_journal_revision END,last_target_batch=COALESCE(?,last_target_batch),state=?,lease_expires_at=NULL,control_revision=control_revision+1,updated_at=? WHERE task_id=? AND worker_id=? AND worker_incarnation=? AND lease_epoch=? AND state='ACTIVE' AND (worker_epoch IS NULL OR worker_epoch=?) AND (capture_owner_epoch IS NULL OR capture_owner_epoch=?) AND (lease_id IS NULL OR lease_id=?)",
      progress.lastLSeq,
      progress.lastLSeq,
      progress.lastJournalRevision,
      progress.lastJournalRevision,
      progress.lastTargetBatch.orNull,
      state,
      System.currentTimeMillis(),
      lease.taskId,
      lease.workerId,
      lease.workerIncarnation,
      lease.leaseEpoch,
      lease.workerEpoch.map(Long.box).orNull,
      lease.captureOwnerEpoch.map(Long.box).orNull,
      lease.leaseId.orNull)
    require(changed == 1, "task lease is stale while committing progress")
  }

  /** Bounded scan of new immutable L frames, not a poll of every subscribed table. */
  def dispatch(attempt: String, captures: Set[String], maxFrames: Int, now: Long): CdcDispatchResult = transaction { c =>
    require(captures.size <= 32 && maxFrames >= math.max(1, captures.size) && maxFrames <= 128)
    val own = owner(c)
    if (own("owner_attempt") != attempt || own("status") != "ACTIVE") throw new CdcPlatformException("OWNER_RELEASE_UNPROVEN")
    var frames = 0; var caughtUp = true
    val budget = math.max(1, maxFrames / math.max(1, captures.size))
    captures.toVector.sorted.foreach { capture =>
      val previous = query(c, "SELECT after_seq FROM pekko_cdc_dispatch_v1 WHERE capture_id=? FOR UPDATE", capture).headOption
      val after    = previous.map(_("after_seq").toLong).getOrElse(0L)
      if (previous.isEmpty) update(c, "INSERT INTO pekko_cdc_dispatch_v1 VALUES(?,0)", capture)
      val entries =
        query(c, "SELECT seq,kind,subscription_id FROM pekko_capture_log WHERE capture_id=? AND seq>? ORDER BY seq LIMIT ?", capture, after, budget)
      frames += entries.size
      if (entries.size == budget) caughtUp = false
      entries.filter(_("kind") == "GROUP").foreach { entry =>
        val sequence = entry("seq").toLong
        update(
          c,
          "UPDATE pekko_cdc_tasks_v1 SET wake_seq=CASE WHEN wake_seq<? THEN ? ELSE wake_seq END,schedulable=CASE WHEN phase='STREAMING' AND grant_id IS NULL AND delta_after<? THEN TRUE ELSE schedulable END,due_at=CASE WHEN phase='STREAMING' AND delta_after<? THEN ? ELSE due_at END WHERE task_id=? AND capture_id=? AND phase NOT IN ('PAUSED','CANCELED')",
          sequence,
          sequence,
          sequence,
          sequence,
          now,
          entry("subscription_id"),
          capture)
      }
      entries.lastOption.foreach(e => update(c, "UPDATE pekko_cdc_dispatch_v1 SET after_seq=? WHERE capture_id=?", e("seq").toLong, capture))
    }
    CdcDispatchResult(frames, caughtUp)
  }

  /** Controlled owner restart: activate only a bounded metadata page, never all Actors. */
  def recoverColdPage(attempt: String, after: Option[String], limit: Int, now: Long): Option[String] = transaction { c =>
    require(limit > 0 && limit <= 128 && after.forall(_.matches("[a-f0-9]{64}")))
    val own = owner(c)
    if (own("owner_attempt") != attempt || own("status") != "ACTIVE") throw new CdcPlatformException("OWNER_RELEASE_UNPROVEN")
    val page = query(c, "SELECT task_id FROM pekko_cdc_tasks_v1 WHERE task_id>? ORDER BY task_id LIMIT ?", after.getOrElse(""), limit + 1)
    val ids  = page.take(limit).map(_("task_id"))
    if (ids.nonEmpty)
      update(
        c,
        "UPDATE pekko_cdc_tasks_v1 SET schedulable=TRUE,due_at=?,runtime_health='VERIFYING' WHERE task_id IN (" + ids
          .map(_ => "?")
          .mkString(",") + ") AND grant_id IS NULL AND phase NOT IN ('PAUSED','CANCELED')",
        (Vector[Any](now) ++ ids): _*)
    if (page.size > limit) ids.lastOption else None
  }

  def grants: Vector[(String, String, String)] = connection(c =>
    query(c, "SELECT grant_id,owner_attempt,status FROM pekko_cdc_grants_v1 WHERE status IN ('ACTIVE','UNKNOWN') ORDER BY grant_id LIMIT 128").map(
      r => (r("grant_id"), r("owner_attempt"), r("status"))))

  def counts: Map[String, Long] = connection(c =>
    query(c, "SELECT status,COUNT(*) AS n FROM pekko_cdc_grants_v1 WHERE status IN ('ACTIVE','UNKNOWN') GROUP BY status")
      .map(r => r("status") -> r("n").toLong)
      .toMap)
}
