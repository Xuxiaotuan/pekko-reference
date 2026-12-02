package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap.{BootstrapJdbc, BootstrapProgress}
import cn.xuyinyin.magic.cdc.runtime.{CdcRuntimeLeaseStore, TaskLease, WorkerLease}
import cn.xuyinyin.magic.cdc.savepoint.CdcSavepointTaskPage

import java.sql.{Connection, SQLException}
import java.util.UUID

/** Control-plane task, owner, and grant index. Never mutates Journal, L, D, or target receipts. */
final class CdcTaskStore(
    val open: () => Connection,
    val limits: CdcPlatformLimits,
    requireCaptureReadiness: Boolean = false) {
  private val jdbc = new BootstrapJdbc(open, 2)
  import jdbc._

  private val savepointQueries = new CdcTaskSavepointQueries(jdbc)
  private val grantStore = new CdcTaskGrantStore(
    jdbc,
    limits,
    requireCaptureReadiness,
    owner,
    row,
    record,
    syncCaptureSubscription)

  def initialize(): Unit = CdcTaskStoreSchema.initialize(jdbc, syncCaptureSubscription)

  private def validateId(id: String): Unit =
    if (id == null || !id.matches("[a-f0-9]{64}")) throw new CdcPlatformException("INVALID_TASK_ID")

  /** Projects only the capture-owned fields so CaptureRuntime does not depend on task scheduling columns. */
  private def syncCaptureSubscription(c: Connection, id: String, now: Long): Unit = {
    query(
      c,
      "SELECT task_id,capture_id,request_id,table_name,generation,desired_state,phase,control_revision,capture_readiness,initialization_evidence FROM pekko_cdc_tasks_v1 WHERE task_id=?",
      id).headOption.foreach { r =>
      update(
        c,
        "INSERT INTO pekko_cdc_capture_subscription_v1(task_id,capture_id,request_id,table_name,generation,desired_state,state,control_revision,capture_readiness,initialization_evidence,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?) " +
          "ON DUPLICATE KEY UPDATE capture_id=VALUES(capture_id),request_id=VALUES(request_id),table_name=VALUES(table_name),generation=VALUES(generation),desired_state=VALUES(desired_state),state=VALUES(state),control_revision=VALUES(control_revision),capture_readiness=VALUES(capture_readiness),initialization_evidence=VALUES(initialization_evidence),updated_at=VALUES(updated_at)",
        r("task_id"),
        r("capture_id"),
        r("request_id"),
        r("table_name"),
        r("generation"),
        r("desired_state"),
        r("phase"),
        r("control_revision").toLong,
        r("capture_readiness"),
        Option(r("initialization_evidence")).orNull,
        now)
    }
  }

  private def record(r: Map[String, String]): CdcTaskRecord = {
    val request = CdcTaskRequest(r("request_id"), r("capture_id"), r("table_name"), r("generation"), r("target_table"))
    val phase   = r("phase")
    val grant   = Option(r("grant_id"))
    val view = CdcTaskView(
      r("task_id"),
      request.requestId,
      request.captureId,
      request.table,
      request.generation,
      request.targetTable,
      r("definition_hash"),
      r("desired_state"),
      r("control_revision").toLong,
      phase,
      r("journal_revision").toLong,
      Option(r("execution_id")),
      r("capture_readiness"),
      Option(r("initialization_evidence")),
      r("runtime_health"),
      r("release_status"),
      Option(r("failure_code")),
      r("observed_at").toLong,
      Option(r("last_verified_at")).map(_.toLong),
      !Set("PAUSED", "CANCELED").contains(phase) && r("release_status") != "UNKNOWN",
      Option(r.getOrElse("cancel_evidence", null)))
    CdcTaskRecord(
      view,
      request,
      grant,
      Option(r("grant_owner")),
      r("due_at").toLong,
      Option(r("continuation_json")).map(CdcProgressJson.decode),
      r("work_pool"),
      Set("1", "TRUE", "true")(r("schedulable")),
      r("wake_seq").toLong)
  }

  private def row(c: Connection, id: String, lock: Boolean = false): Option[CdcTaskRecord] =
    query(
      c,
      "SELECT t.* FROM pekko_cdc_tasks_v1 t WHERE t.task_id=?" + (if (lock) " FOR UPDATE" else ""),
      id).headOption.map(record)

  private def owner(c: Connection): Map[String, String] =
    query(c, "SELECT * FROM pekko_cdc_owner_v1 WHERE platform_id='default' FOR UPDATE").head

  private[cdc] def ownerAttempt: Option[(String, String)] = connection(c =>
    query(c, "SELECT owner_attempt,status FROM pekko_cdc_owner_v1 WHERE platform_id='default'").headOption.flatMap(r =>
      Option(r("owner_attempt")).map(_ -> r("status"))))

  def beginOwner(attempt: String, now: Long): Boolean = transaction { c =>
    require(attempt.matches("[A-Za-z0-9_-]{1,128}"))
    val old    = owner(c)
    val active = query(c, "SELECT COUNT(*) AS n FROM pekko_cdc_grants_v1 WHERE status IN ('ACTIVE','UNKNOWN')").head("n").toLong
    if (old("status") == "STOPPED" && active == 0) {
      val lineage = Option(old("owner_attempt"))
        .flatMap { previous =>
          query(c, "SELECT lineage FROM pekko_cdc_clean_owner_v1 WHERE owner_attempt=? AND clean=TRUE", previous).headOption.map(_("lineage"))
        }
        .getOrElse(UUID.randomUUID().toString)
      update(c, "INSERT INTO pekko_cdc_clean_owner_v1(owner_attempt,lineage,clean) VALUES(?,?,FALSE)", attempt, lineage)
      update(c, "UPDATE pekko_cdc_owner_v1 SET owner_attempt=?,status='ACTIVE',updated_at=? WHERE platform_id='default'", attempt, now)
      true
    } else old("owner_attempt") == attempt && old("status") == "ACTIVE"
  }

  def ownerStatus: String =
    connection(c => query(c, "SELECT status FROM pekko_cdc_owner_v1 WHERE platform_id='default'").head("status"))

  def endOwner(attempt: String, confirmed: Boolean, now: Long): Boolean = transaction { c =>
    val old = owner(c)
    if (old("owner_attempt") != attempt) false
    else {
      val active = query(c, "SELECT COUNT(*) AS n FROM pekko_cdc_grants_v1 WHERE status IN ('ACTIVE','UNKNOWN')").head("n").toLong
      val clean  = confirmed && active == 0
      update(c, "UPDATE pekko_cdc_clean_owner_v1 SET clean=? WHERE owner_attempt=?", clean, attempt)
      update(c, "UPDATE pekko_cdc_owner_v1 SET status=?,updated_at=? WHERE platform_id='default'", if (clean) "STOPPED" else "UNKNOWN", now)
      clean
    }
  }

  def submit(request: CdcTaskRequest, now: Long): CdcTaskAcceptance = {
    request.validate()
    try
      transaction { c =>
        owner(c)
        row(c, request.taskId, lock = true) match {
          case Some(existing) =>
            if (existing.view.definitionFingerprint != request.fingerprint) throw new CdcPlatformException("CONFLICT")
            CdcTaskAcceptance(existing.view, false)
          case None =>
            if (query(
                c,
                "SELECT task_id FROM pekko_cdc_tasks_v1 WHERE capture_id=? AND table_name=? AND generation=?",
                request.captureId,
                request.table,
                request.generation).nonEmpty)
              throw new CdcPlatformException("CONFLICT")
            update(
              c,
              "INSERT INTO pekko_cdc_tasks_v1(task_id,capture_id,request_id,table_name,generation,target_table,definition_hash,desired_state,control_revision,phase,journal_revision,capture_readiness,runtime_health,release_status,observed_at,due_at,work_pool,schedulable) VALUES(?,?,?,?,?,?,?,'RUNNING',1,'QUEUED',0,'UNKNOWN','WAITING','RELEASED',?,?,'SNAPSHOT',TRUE)",
              request.taskId,
              request.captureId,
              request.requestId,
              request.table,
              request.generation,
              request.targetTable,
              request.fingerprint,
              now,
              now)
            syncCaptureSubscription(c, request.taskId, now)
            CdcTaskAcceptance(row(c, request.taskId).get.view, true)
        }
      }
    catch { case e: SQLException if Option(e.getSQLState).exists(_.startsWith("23")) => throw new CdcPlatformException("CONFLICT") }
  }

  def get(id: String): Option[CdcTaskView]                      = { validateId(id); connection(c => row(c, id).map(_.view)) }
  private[cdc] def getRecord(id: String): Option[CdcTaskRecord] = { validateId(id); connection(c => row(c, id)) }

  def listAfter(after: Option[String], limit: Int): CdcTaskPage = {
    if (limit < 1 || limit > 100 || after.exists(x => !x.matches("[a-f0-9]{64}"))) throw new CdcPlatformException("INVALID_PAGE")
    connection { c =>
      val rows = query(
        c,
        "SELECT t.* FROM pekko_cdc_tasks_v1 t WHERE t.task_id>? ORDER BY t.task_id LIMIT ?",
        after.getOrElse(""),
        limit + 1).map(record).map(_.view)
      CdcTaskPage(rows.take(limit), if (rows.size > limit) rows.take(limit).lastOption.map(_.taskId) else None)
    }
  }

  def savepointTaskPage(captureId: String, after: Option[(String, String)], limit: Int): CdcSavepointTaskPage =
    savepointQueries.taskPage(captureId, after, limit)

  def savepointTaskCount(captureId: String): Int =
    savepointQueries.taskCount(captureId)

  def savepointTableSetDigest(captureId: String): String =
    savepointQueries.tableSetDigest(captureId)

  def cancel(id: String, now: Long): CdcTaskView = {
    validateId(id)
    transaction { c =>
      owner(c)
      val task = row(c, id, lock = true).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      val v    = task.view
      if (v.phase == "PAUSED" || v.releaseStatus == "UNKNOWN") throw new CdcPlatformException("CANCEL_NOT_PERMITTED")
      if (v.desiredState != "CANCELED" && v.phase != "CANCELED") {
        val preexec = v.executionId.isEmpty && task.grantId.isEmpty && v.phase == "QUEUED"
        update(
          c,
          "UPDATE pekko_cdc_tasks_v1 SET desired_state='CANCELED',control_revision=control_revision+1,phase=?,cancel_evidence=?,observed_at=?,due_at=?,schedulable=? WHERE task_id=?",
          if (preexec) "CANCELED" else "CANCELING",
          if (preexec) "PREEXEC_CANCEL" else v.cancellationEvidence.orNull,
          now,
          now,
          !preexec && task.grantId.isEmpty,
          id)
        syncCaptureSubscription(c, id, now)
      }
      row(c, id).get.view
    }
  }

  private[cdc] def claim(attempt: String, pool: String, ready: Set[String], now: Long, onlyTasks: Option[Set[String]] = None): Option[CdcTaskGrant] =
    grantStore.claim(attempt, pool, ready, now, onlyTasks)

  private[cdc] def claimWithLease(
      attempt: String,
      pool: String,
      ready: Set[String],
      now: Long,
      onlyTasks: Option[Set[String]],
      worker: WorkerLease,
      leases: CdcRuntimeLeaseStore): Option[(CdcTaskGrant, TaskLease)] =
    grantStore.claimWithLease(attempt, pool, ready, now, onlyTasks, worker, leases)

  private[cdc] def continuation(grant: CdcTaskGrant): Option[BootstrapProgress] =
    grantStore.continuation(grant)

  private[cdc] def continuationWithProvenance(grant: CdcTaskGrant): (Option[BootstrapProgress], Boolean) =
    grantStore.continuationWithProvenance(grant)

  private[cdc] def finish(
      grant: CdcTaskGrant,
      progress: BootstrapProgress,
      initialization: Option[String],
      readiness: String,
      didWork: Boolean,
      validationComplete: Boolean,
      delay: Long,
      now: Long,
      taskLease: Option[TaskLease] = None): Unit =
    grantStore.finish(grant, progress, initialization, readiness, didWork, validationComplete, delay, now, taskLease)

  private[cdc] def defer(grant: CdcTaskGrant, delay: Long, now: Long, taskLease: Option[TaskLease] = None): Unit =
    grantStore.defer(grant, delay, now, taskLease)

  private[cdc] def finishFailureReleased(grant: CdcTaskGrant, code: String, now: Long, taskLease: Option[TaskLease] = None): Unit =
    grantStore.finishFailureReleased(grant, code, now, taskLease)

  private[cdc] def finishPlannedStop(grant: CdcTaskGrant, now: Long, taskLease: Option[TaskLease] = None): Unit =
    grantStore.finishPlannedStop(grant, now, taskLease)

  private[cdc] def finishUnknown(grant: CdcTaskGrant, code: String, now: Long, taskLease: Option[TaskLease] = None): Unit =
    grantStore.finishUnknown(grant, code, now, taskLease)

  def dispatch(attempt: String, captures: Set[String], maxFrames: Int, now: Long): CdcDispatchResult =
    grantStore.dispatch(attempt, captures, maxFrames, now)

  def recoverColdPage(attempt: String, after: Option[String], limit: Int, now: Long): Option[String] =
    grantStore.recoverColdPage(attempt, after, limit, now)

  def grants: Vector[(String, String, String)] = grantStore.grants

  def counts: Map[String, Long] = grantStore.counts
}
