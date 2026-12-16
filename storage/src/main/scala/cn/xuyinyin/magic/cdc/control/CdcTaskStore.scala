package cn.xuyinyin.magic.cdc.control

import cn.xuyinyin.magic.cdc.config.{
  CdcPlatformException,
  CdcPlatformLimits,
  CdcProgressJson,
  CdcTaskAcceptance,
  CdcTaskPage,
  CdcTaskRecord,
  CdcTaskRequest,
  CdcTaskView
}
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.{ExecutionFailure, SwallowedFailures}
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapProgress}
import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection

import org.slf4j.LoggerFactory

import spray.json._

import java.sql.{Connection, SQLException}

/**
 * Slim control-plane task catalog (`pekko_cdc_tasks_v1`).
 *
 * Architectural boundary:
 *   - Stores desired subscription intent (`RUNNING` / `CANCELED`) and projects capture-owned fields
 *     to `pekko_cdc_capture_subscription_v1` so `CaptureMain` (Master) and `WorkerMain` (TaskManager)
 *     coordinate cleanly over durable state + Cluster Sharding.
 *   - Never mutates `BootstrapJournal` (`J`), capture log (`L`), Debezium offsets (`D`), or target ledger (`T`).
 *   - In cluster mode, `CaptureMain` writes operator commands and dispatches sharded control signals,
 *     while `ShardedCdcWorkerService` reconciles active tasks into `TableCdcSharding`.
 */
final class CdcTaskStore(
    val open: () => Connection,
    val limits: CdcPlatformLimits,
    requireCaptureReadiness: Boolean = false,
    releaseExternalTargetClaim: CdcTaskView => Unit = _ => (),
    defaultTargetId: Option[String] = None) {
  private val jdbc = new BootstrapJdbc(open, 2)
  private implicit val logger: org.slf4j.Logger = LoggerFactory.getLogger(classOf[CdcTaskStore])
  import jdbc._

  private[cdc] val batches = new CdcTaskBatchStore(new BootstrapJdbc(open, 2), submitInTransaction)

  def initialize(): Unit = CdcTaskStoreSchema.initialize(jdbc, syncCaptureSubscriptions)

  private def validateId(id: String): Unit =
    if (id == null || !id.matches("[a-f0-9]{64}")) throw new CdcPlatformException("INVALID_TASK_ID")

  /** Projects one task's capture-owned fields after a single-task change. */
  private def syncCaptureSubscription(c: Connection, id: String, now: Long): Unit =
    syncCaptureSubscriptions(c, Vector(id), now)

  /**
   * Projects only the capture-owned fields so CaptureRuntime stays decoupled from worker scheduling.
   *
   * Batched on purpose. The projection used to run two statements per task (`SELECT` then an upsert) for every row in
   * the catalog, on every start-up. At 10,000 queued tasks that is 20,000 round trips per pod - and because two pods
   * start together and touch the same rows in the same order, they spent the start-up budget waiting on each other's
   * row locks. Measured on 2026-12-11: both capture pods stopped after `persistence schema ensured`, never bound
   * HTTP, and were killed by the liveness probe every 66 s, for as long as the catalog held 10,000 rows. One
   * statement per [[SubscriptionProjectionBatch]] rows makes the start-up cost independent of how contended the rows
   * are, and keeps the two pods from interleaving per-row locks at all.
   */
  private def syncCaptureSubscriptions(c: Connection, ids: Vector[String], now: Long): Unit =
    ids.grouped(SubscriptionProjectionBatch).foreach { batch =>
      val placeholders = List.fill(batch.size)("?").mkString(", ")
      val selectSql =
        s"""SELECT task_id, capture_id, request_id, table_name, generation,
           |       desired_state, phase, control_revision, capture_readiness, initialization_evidence
           |FROM pekko_cdc_tasks_v1 WHERE task_id IN ($placeholders)""".stripMargin
      val rows = query(c, selectSql, batch: _*)
      if (rows.nonEmpty) {
        val valueGroups = List.fill(rows.size)("(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").mkString(", ")
        val upsertSql =
          s"""INSERT INTO pekko_cdc_capture_subscription_v1(
             |  task_id, capture_id, request_id, table_name, generation,
             |  desired_state, state, control_revision, capture_readiness, initialization_evidence, updated_at
             |) VALUES $valueGroups
             |ON DUPLICATE KEY UPDATE
             |  capture_id              = VALUES(capture_id),
             |  request_id              = VALUES(request_id),
             |  table_name              = VALUES(table_name),
             |  generation              = VALUES(generation),
             |  desired_state           = VALUES(desired_state),
             |  state                   = VALUES(state),
             |  control_revision        = VALUES(control_revision),
             |  capture_readiness       = VALUES(capture_readiness),
             |  initialization_evidence = VALUES(initialization_evidence),
             |  updated_at              = VALUES(updated_at)""".stripMargin
        val params = rows.flatMap { r =>
          Vector[Any](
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
        update(c, upsertSql, params: _*)
      }
    }

  /** Rows per projection statement. 200 keeps 2,200 bind parameters, well inside every driver's limit. */
  private val SubscriptionProjectionBatch = 200

  private def record(r: Map[String, String]): CdcTaskRecord = {
    val targetIdOpt       = Option(r.getOrElse("target_id", null)).map(_.trim).filter(_.nonEmpty)
    val replacesTaskIdOpt = Option(r.getOrElse("replaces_task_id", null)).map(_.trim).filter(_.nonEmpty)
    val projectionOpt = Option(r.getOrElse("projection_json", null))
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap(raw => scala.util.Try(CdcColumnProjection.fromJson(raw.parseJson)).toOption)
    val request =
      CdcTaskRequest(
        r("request_id"),
        r("capture_id"),
        r("table_name"),
        r("generation"),
        r("target_table"),
        targetIdOpt,
        projectionOpt,
        replacesTaskIdOpt)
    val phase = r("phase")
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
      r("phase") != "CANCELED" && r("release_status") != "UNKNOWN",
      Option(r.getOrElse("cancel_evidence", null)),
      Option(r.getOrElse("failure_detail", null)),
      Option(r.getOrElse("retry_count", null)).flatMap(s => scala.util.Try(s.toInt).toOption).getOrElse(0),
      targetIdOpt,
      projectionOpt,
      replacesTaskIdOpt)
    CdcTaskRecord(
      view,
      request,
      r("due_at").toLong,
      Option(r("continuation_json")).map(CdcProgressJson.decode),
      Set("1", "TRUE", "true")(r("schedulable")),
      r("wake_seq").toLong)
  }

  private def row(c: Connection, id: String, lock: Boolean = false): Option[CdcTaskRecord] =
    query(
      c,
      "SELECT t.*, COALESCE(s.capture_readiness, t.capture_readiness) AS live_capture_readiness " +
        "FROM pekko_cdc_tasks_v1 t LEFT JOIN pekko_cdc_capture_subscription_v1 s ON s.task_id=t.task_id WHERE t.task_id=?" +
        (if (lock) " FOR UPDATE OF t" else ""),
      id).headOption.map(m =>
      record(m.updated("capture_readiness", m.getOrElse("live_capture_readiness", m("capture_readiness")))))

  def submit(request: CdcTaskRequest, now: Long): CdcTaskAcceptance = {
    request.validate()
    try transaction(c => submitInTransaction(c, request, now))
    catch {
      case e: SQLException if Option(e.getSQLState).exists(_.startsWith("23")) =>
        throw new CdcPlatformException("CONFLICT")
    }
  }

  private def submitInTransaction(c: Connection, request: CdcTaskRequest, now: Long): CdcTaskAcceptance =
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
        insertNew(c, Vector(request), now)
        CdcTaskAcceptance(row(c, request.taskId).get.view, true)
    }

  private def insertNew(c: Connection, requests: Vector[CdcTaskRequest], now: Long): Unit = {
    val values = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RUNNING', 1, 'QUEUED', 0, 'UNKNOWN', 'WAITING', 'RELEASED', ?, ?, 'SNAPSHOT', TRUE)"
    val sql =
      s"""INSERT INTO pekko_cdc_tasks_v1(
         |  task_id, activation_bucket, capture_id, request_id, table_name, generation, target_table, target_id, projection_json, replaces_task_id, definition_hash,
         |  desired_state, control_revision, phase, journal_revision, capture_readiness,
         |  runtime_health, release_status, observed_at, due_at, work_pool, schedulable
         |) VALUES ${Vector.fill(requests.size)(values).mkString(",")}""".stripMargin
    val params = requests.flatMap { r =>
      val projection = r.columnProjection.filterNot(_.isIdentity).map(_.toJson.compactPrint).orNull
      Vector[Any](r.taskId, CdcTaskStore.activationBucketOf(r.taskId), r.captureId, r.requestId, r.table, r.generation, r.targetTable,
        r.targetId.orNull, projection, r.replacesTaskId.orNull, r.fingerprint, now, now)
    }
    update(c, sql, params: _*)
    syncCaptureSubscriptions(c, requests.map(_.taskId), now)
  }

  /** One transaction per page. The unique keys also protect the table/generation and request identities. */
  private[cdc] def submitPages(requests: Vector[CdcTaskRequest], now: Long): Vector[CdcTaskAcceptance] =
    requests.grouped(SubscriptionProjectionBatch).flatMap { page =>
      page.foreach(_.validate())
      val ids = page.map(_.taskId)
      val placeholders = Vector.fill(ids.size)("?").mkString(",")
      try transaction { c =>
        val existing = query(c, s"SELECT task_id, definition_hash FROM pekko_cdc_tasks_v1 WHERE task_id IN ($placeholders) FOR UPDATE",
          ids: _*).map(r => r("task_id") -> r("definition_hash")).toMap
        if (page.exists(r => existing.get(r.taskId).exists(_ != r.fingerprint))) throw new CdcPlatformException("CONFLICT")
        val fresh = page.filterNot(r => existing.contains(r.taskId))
        if (fresh.nonEmpty) insertNew(c, fresh, now)
        val views = query(c,
          "SELECT t.*, COALESCE(s.capture_readiness, t.capture_readiness) AS live_capture_readiness " +
            "FROM pekko_cdc_tasks_v1 t LEFT JOIN pekko_cdc_capture_subscription_v1 s ON s.task_id=t.task_id " +
            s"WHERE t.task_id IN ($placeholders)", ids: _*).map { m =>
          m("task_id") -> record(m.updated("capture_readiness", m("live_capture_readiness"))).view
        }.toMap
        ids.map(id => CdcTaskAcceptance(views(id), !existing.contains(id)))
      } catch {
        case e: SQLException if Option(e.getSQLState).exists(_.startsWith("23")) =>
          throw new CdcPlatformException("CONFLICT")
      }
    }.toVector

  def get(id: String): Option[CdcTaskView] = { validateId(id); connection(c => row(c, id).map(_.view)) }

  private[cdc] def getRecord(id: String): Option[CdcTaskRecord] = { validateId(id); connection(c => row(c, id)) }

  private[cdc] def updatePhase(
      id: String,
      phase: String,
      runtimeHealth: String,
      failureCode: Option[String],
      now: Long,
      failureDetail: Option[String] = None,
      retryCount: Option[Int] = None,
      exhausted: Option[BootstrapProgress] = None,
      actorPause: Boolean = false): Unit = transaction { c =>
    val existing = row(c, id, lock = true)
    if (existing.exists(_.view.desiredState == "CANCELED")) {
      val v = existing.get.view
      val preExecutionOnly =
        v.initializationEvidence.isEmpty &&
          v.captureReadiness != "CAPTURE_READY" &&
          v.captureReadiness != "CAPTURE_STOPPED"
      // Only finalize to CANCELED when the worker itself reports Canceled (after drain & release)
      // or when the task was provably never bound/activated. Delayed PAUSED/STREAMING callbacks
      // MUST NOT bypass K drain by flipping an activated CANCELING task straight to CANCELED.
      if (v.phase != "CANCELED" && (phase == "CANCELED" || preExecutionOnly)) {
        update(
          c,
          "UPDATE pekko_cdc_tasks_v1 SET phase='CANCELED',schedulable=FALSE,cancel_evidence=COALESCE(cancel_evidence,?),observed_at=?,last_verified_at=? WHERE task_id=?",
          if (phase == "CANCELED") "DRAIN_RELEASED_CANCEL" else "STOPPED_AFTER_CANCEL",
          now,
          now,
          id)
        syncCaptureSubscription(c, id, now)
      }
    } else if ((actorPause || runtimeHealth == "RETRYING") && existing.exists { record =>
      val v = record.view
      v.runtimeHealth == "RESUME_PENDING" || (v.phase == "PAUSED" &&
        v.failureCode.contains(ExecutionFailure.BudgetExhausted) && (runtimeHealth == "RETRYING" || v.failureDetail.nonEmpty))
    }) {
      // A delayed actor callback cannot overwrite a pending operator request or its original diagnosis.
      ()
    } else if (existing.isDefined) {
      exhausted.foreach { p =>
        require(phase == "PAUSED" && failureCode.contains(ExecutionFailure.BudgetExhausted))
        val resumable = p.exhaustedPhase.nonEmpty && BootstrapJournal.resumePhase(p).nonEmpty
        update(c, "UPDATE pekko_cdc_tasks_v1 SET journal_revision=?,execution_id=? WHERE task_id=?",
          p.revision, Option.when(resumable)(p.executionId).orNull, id)
      }
      val initEv = if (phase == "STREAMING") "STREAMING_ACTIVATED" else null
      retryCount match {
        case Some(rc) =>
          update(
            c,
            "UPDATE pekko_cdc_tasks_v1 SET phase=?,runtime_health=?,failure_code=?,failure_detail=?,retry_count=?,initialization_evidence=COALESCE(initialization_evidence,?),observed_at=?,last_verified_at=? WHERE task_id=? AND desired_state<>'CANCELED'",
            phase,
            runtimeHealth,
            failureCode.orNull,
            failureDetail.map(_.take(1024)).orNull,
            rc,
            initEv,
            now,
            now,
            id)
        case None =>
          update(
            c,
            "UPDATE pekko_cdc_tasks_v1 SET phase=?,runtime_health=?,failure_code=?,failure_detail=?,initialization_evidence=COALESCE(initialization_evidence,?),observed_at=?,last_verified_at=? WHERE task_id=? AND desired_state<>'CANCELED'",
            phase,
            runtimeHealth,
            failureCode.orNull,
            failureDetail.map(_.take(1024)).orNull,
            initEv,
            now,
            now,
            id)
      }
    }
    ()
  }

  def incrementRetry(id: String, failureCode: String, failureDetail: String, now: Long): Int = transaction { c =>
    update(
      c,
      "UPDATE pekko_cdc_tasks_v1 SET retry_count=retry_count+1,runtime_health='RETRYING',failure_code=?,failure_detail=?,observed_at=? WHERE task_id=? AND desired_state='RUNNING' AND runtime_health<>'RESUME_PENDING' AND phase<>'PAUSED'",
      failureCode,
      Option(failureDetail).map(_.take(1024)).orNull,
      now,
      id)
    row(c, id).map(_.view.retryCount).getOrElse(1)
  }

  /**
   * Bounded keyset page for the wake fallback. When `buckets` is provided, pushes partition ownership
   * directly into SQL via `t.activation_bucket IN (...)` so each ShardedDaemon activator scans only
   * its own disjoint slice (`1x` catalog scan instead of `P x`).
   */
  def listAwaitingWake(
      staleBefore: Long,
      limit: Int,
      after: Option[String] = None,
      buckets: Option[Vector[Int]] = None): Vector[CdcTaskView] = {
    if (limit < 1 || limit > 1000) throw new CdcPlatformException("INVALID_PAGE")
    after.foreach(validateId)
    buckets match {
      case Some(bs) if bs.isEmpty => Vector.empty
      case _ =>
        connection { c =>
          val (bucketClause, bucketParams) = buckets match {
            case Some(bs) =>
              val distinct = bs.distinct
              (s"  AND t.activation_bucket IN (${Vector.fill(distinct.size)("?").mkString(",")})\n", distinct.map(Int.box))
            case None =>
              ("", Vector.empty[Any])
          }
          val sql =
            s"""SELECT t.*, COALESCE(s.capture_readiness, t.capture_readiness) AS live_capture_readiness
               |FROM pekko_cdc_tasks_v1 t
               |LEFT JOIN pekko_cdc_capture_subscription_v1 s ON s.task_id = t.task_id
               |WHERE t.task_id > ? AND t.desired_state = 'RUNNING'
               |  AND t.schedulable = TRUE
               |${bucketClause}  AND t.phase NOT IN ('STREAMING','PAUSED','CANCELED','CANCELING')
               |  AND (t.phase <> 'QUEUED' OR COALESCE(s.capture_readiness,t.capture_readiness) = 'CAPTURE_READY')
               |  AND t.observed_at < ?
               |ORDER BY t.task_id LIMIT ?""".stripMargin
          val params: Vector[Any] = (Vector[Any](after.getOrElse("")) ++ bucketParams) :+ staleBefore :+ limit
          query(c, sql, params: _*)
            .map(m => record(m.updated("capture_readiness", m("live_capture_readiness"))).view)
        }
    }
  }

  /**
   * Lists tasks awaiting bounded K drain and target ownership release on Worker partitions.
   * Pushes the 64-bucket filter into SQL identically to [[listAwaitingWake]].
   */
  def listCancelingTasks(
      limit: Int,
      buckets: Option[Vector[Int]] = None): Vector[CdcTaskView] = {
    if (limit < 1 || limit > 1000) throw new CdcPlatformException("INVALID_PAGE")
    buckets match {
      case Some(bs) if bs.isEmpty => Vector.empty
      case _ =>
        connection { c =>
          val (bucketClause, bucketParams) = buckets match {
            case Some(bs) =>
              val distinct = bs.distinct
              (s"  AND t.activation_bucket IN (${Vector.fill(distinct.size)("?").mkString(",")})\n", distinct.map(Int.box))
            case None =>
              ("", Vector.empty[Any])
          }
          val sql =
            s"""SELECT t.*, COALESCE(s.capture_readiness, t.capture_readiness) AS live_capture_readiness
               |FROM pekko_cdc_tasks_v1 t
               |LEFT JOIN pekko_cdc_capture_subscription_v1 s ON s.task_id = t.task_id
               |WHERE t.desired_state = 'CANCELED'
               |  AND t.phase = 'CANCELING'
               |  AND t.schedulable = TRUE
               |  AND t.release_status <> 'UNKNOWN'
               |${bucketClause}ORDER BY t.task_id LIMIT ?""".stripMargin
          val params: Vector[Any] = bucketParams :+ limit
          query(c, sql, params: _*)
            .map(m => record(m.updated("capture_readiness", m("live_capture_readiness"))).view)
        }
    }
  }

  /** Recover only streaming tasks named by the capture log; bootstrap has its own fairness cursor. */
  def tasksForSubscriptionIds(ids: Iterable[String]): Vector[CdcTaskView] = {
    val wanted = ids.iterator.filter(_ != null).map(_.trim).filter(_.nonEmpty).toVector.distinct
    wanted.grouped(200).flatMap { batch =>
      connection { c =>
        val placeholders = batch.map(_ => "?").mkString(",")
        query(c,
          s"SELECT * FROM pekko_cdc_tasks_v1 WHERE desired_state='RUNNING' AND phase='STREAMING' AND task_id IN ($placeholders)",
          batch: _*).map(record(_).view)
      }
    }.toVector
  }

  def listAfter(after: Option[String], limit: Int): CdcTaskPage = {
    if (limit < 1 || limit > 100 || after.exists(x => !x.matches("[a-f0-9]{64}")))
      throw new CdcPlatformException("INVALID_PAGE")
    connection { c =>
      val rows = query(
        c,
        "SELECT t.*, COALESCE(s.capture_readiness, t.capture_readiness) AS live_capture_readiness " +
          "FROM pekko_cdc_tasks_v1 t LEFT JOIN pekko_cdc_capture_subscription_v1 s ON s.task_id=t.task_id " +
          "WHERE t.task_id>? ORDER BY t.task_id LIMIT ?",
        after.getOrElse(""),
        limit + 1)
        .map(m => record(m.updated("capture_readiness", m.getOrElse("live_capture_readiness", m("capture_readiness")))))
        .map(_.view)
      CdcTaskPage(rows.take(limit), if (rows.size > limit) rows.take(limit).lastOption.map(_.taskId) else None)
    }
  }

  def cancel(id: String, now: Long): CdcTaskView = {
    validateId(id)
    val releaseDefault = transaction { c =>
      val task = row(c, id, lock = true).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      val v    = task.view
      if (v.releaseStatus == "UNKNOWN") throw new CdcPlatformException("CANCEL_NOT_PERMITTED")
      val canceling = v.desiredState != "CANCELED" && v.phase != "CANCELED"
      if (canceling) {
        // Only tasks that have never started execution and never bound a B boundary may short-circuit
        // to immediate PREEXEC_CANCEL. Activated tasks (even when currently PAUSED) must enter
        // CANCELING so the worker seals K, drains through H, and releases ownership before CANCELED.
        val preExecutionOnly =
          v.initializationEvidence.isEmpty &&
            v.executionId.isEmpty &&
            v.captureReadiness != "CAPTURE_READY" &&
            v.captureReadiness != "CAPTURE_STOPPED"
        val immediate = preExecutionOnly && (v.phase == "QUEUED" || v.phase == "PAUSED")
        val cancelTaskSql =
          """UPDATE pekko_cdc_tasks_v1
            |SET desired_state = 'CANCELED',
            |    control_revision = control_revision + 1,
            |    phase = ?,
            |    cancel_evidence = ?,
            |    observed_at = ?,
            |    due_at = ?,
            |    schedulable = ?
            |WHERE task_id = ?""".stripMargin
        update(
          c,
          cancelTaskSql,
          if (immediate) "CANCELED" else "CANCELING",
          if (immediate) "PREEXEC_CANCEL" else v.cancellationEvidence.orNull,
          now,
          now,
          !immediate,
          id)
        if (v.initializationEvidence.isEmpty && v.targetId.isEmpty && defaultTargetId.isEmpty) {
          // Leaving this row behind permanently occupies the table name: the next submit fails with
          // `target_owner_conflict` even though the target table is empty. The failure is recorded rather than
          // swallowed so the leak is visible before an operator has to rediscover it by hand.
          SwallowedFailures.run(
            "control.task-cancel.release-ownership-row",
            "the bootstrap ownership row survives the cancel and the table name stays occupied")(
            update(c, "DELETE FROM pekko_bootstrap_targets WHERE bootstrap_id=?", id))
        }
        syncCaptureSubscription(c, id, now)
      }
      canceling && v.initializationEvidence.isEmpty && v.targetId.isEmpty
    }
    val out = connection(c => row(c, id).get.view)
    val routedTarget = out.targetId.orElse(defaultTargetId.filter(_ => releaseDefault))
    if (out.initializationEvidence.isEmpty && routedTarget.nonEmpty) {
      SwallowedFailures.run(
        "control.task-cancel.release-external-claim",
        "an external target endpoint keeps a claim this task will never use again")(
        releaseExternalTargetClaim(out.copy(targetId = routedTarget)))
    }
    out
  }

  /**
   * Transitions an active or queued task into an operator-initiated `PAUSED` state while keeping
   * its upstream capture subscription open in `L` so subsequent `resume` continues without data loss.
   */
  def pause(id: String, reason: String, now: Long): CdcTaskView = {
    validateId(id)
    val cleanReason = Option(reason).map(_.trim).filter(_.nonEmpty).getOrElse("Paused by operator").take(512)
    transaction { c =>
      val task = row(c, id, lock = true).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      val v    = task.view
      if (v.desiredState == "CANCELED" || v.phase == "CANCELED" || v.phase == "CANCELING")
        throw new CdcPlatformException("CONFLICT")
      if (v.releaseStatus == "UNKNOWN")
        throw new CdcPlatformException("OWNER_RELEASE_UNPROVEN")
      if (v.phase != "PAUSED") {
        val pauseSql =
          """UPDATE pekko_cdc_tasks_v1
            |SET control_revision = control_revision + 1,
            |    phase = 'PAUSED',
            |    runtime_health = 'PAUSED',
            |    failure_code = 'OPERATOR_PAUSED',
            |    failure_detail = ?,
            |    observed_at = ?,
            |    schedulable = FALSE
            |WHERE task_id = ?""".stripMargin
        update(c, pauseSql, cleanReason, now, id)
        syncCaptureSubscription(c, id, now)
      }
      row(c, id).get.view
    }
  }

  private def legacyBudget(v: CdcTaskView): Boolean =
    v.journalRevision == 0 && v.executionId.isEmpty &&
      v.failureDetail.exists(detail => (BootstrapJournal.resumableFailures.exists(detail.contains) ||
        detail.contains("phase=PAUSED code=" + ExecutionFailure.BudgetExhausted)) &&
        !Set(ExecutionFailure.ReleaseUnknown, ExecutionFailure.CommitUnknown, ExecutionFailure.ProgressUnknown,
          ExecutionFailure.CaptureResyncRequired).exists(detail.contains))

  // Serialize the one-shot journal CAS against cancellation, pause and duplicate resume.
  private[cdc] def consumeBootstrapResume(task: CdcTaskRequest, revision: Long, paused: BootstrapProgress)(
      resumeJournal: => BootstrapProgress): BootstrapProgress = transaction { c =>
    val v = row(c, task.taskId, lock = true).getOrElse(throw new CdcPlatformException("NOT_FOUND")).view
    val legacy = legacyBudget(v) && paused.exhaustedPhase.isEmpty
    val bound = v.journalRevision == paused.revision && v.executionId.contains(paused.executionId) &&
      paused.exhaustedPhase.nonEmpty
    val allowed = paused.phase == "PAUSED" && v.controlRevision == revision && v.desiredState == "RUNNING" && v.phase == "QUEUED" &&
      v.runtimeHealth == "RESUME_PENDING" && v.releaseStatus == "RELEASED" && v.initializationEvidence.isEmpty &&
      v.failureCode.contains(ExecutionFailure.BudgetExhausted) && v.generation == task.generation &&
      v.definitionFingerprint == task.fingerprint && (legacy || (bound && BootstrapJournal.resumePhase(paused).nonEmpty))
    if (!allowed) throw new CdcPlatformException("CONFLICT")
    val restored = resumeJournal
    update(c, "UPDATE pekko_cdc_tasks_v1 SET runtime_health='WAITING', failure_code=NULL, failure_detail=NULL WHERE task_id=?", task.taskId)
    restored
  }

  private[cdc] def rejectBootstrapResume(id: String, revision: Long): Unit = transaction { c =>
    update(c, """UPDATE pekko_cdc_tasks_v1 SET phase='PAUSED', runtime_health='PAUSED', schedulable=FALSE
      WHERE task_id=? AND control_revision=? AND runtime_health='RESUME_PENDING' AND desired_state='RUNNING'""",
      id, revision)
    ()
  }

  def resume(id: String, now: Long): CdcTaskView = {
    validateId(id)
    transaction { c =>
      val task = row(c, id, lock = true).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      val v    = task.view
      if (v.desiredState == "CANCELED" || v.phase == "CANCELED") throw new CdcPlatformException("CONFLICT")
      if (v.releaseStatus == "UNKNOWN") throw new CdcPlatformException("OWNER_RELEASE_UNPROVEN")
      val budget = v.failureCode.contains(ExecutionFailure.BudgetExhausted) && v.initializationEvidence.isEmpty
      if (v.phase == "CANCELING" || v.failureCode.exists(Set(ExecutionFailure.ReleaseUnknown,
          ExecutionFailure.CommitUnknown, ExecutionFailure.ProgressUnknown)) ||
          (budget && (v.phase != "PAUSED" || v.releaseStatus != "RELEASED" ||
            !(legacyBudget(v) || (v.journalRevision > 0 && v.executionId.exists(_.nonEmpty))))))
        throw new CdcPlatformException("CONFLICT")
      val targetPhase = if (v.initializationEvidence.nonEmpty) "STREAMING" else "QUEUED"
      val resumeTaskSql =
        """UPDATE pekko_cdc_tasks_v1
          |SET desired_state = 'RUNNING',
          |    control_revision = control_revision + 1,
          |    phase = ?,
          |    runtime_health = ?,
          |    failure_code = ?,
          |    failure_detail = ?,
          |    retry_count = 0,
          |    observed_at = ?,
          |    due_at = ?,
          |    schedulable = TRUE
          |WHERE task_id = ?""".stripMargin
      update(c, resumeTaskSql, targetPhase, if (budget) "RESUME_PENDING" else "WAITING",
        v.failureCode.filter(_ => budget).orNull, v.failureDetail.filter(_ => budget).orNull, now, now, id)
      val resumeSubSql =
        """UPDATE pekko_cdc_capture_subscription_v1
          |SET desired_state = 'RUNNING',
          |    state = CASE WHEN state = 'PAUSED' THEN 'QUEUED' ELSE state END,
          |    capture_readiness = CASE WHEN capture_readiness = 'PAUSED' THEN 'UNKNOWN' ELSE capture_readiness END,
          |    control_revision = control_revision + 1,
          |    updated_at = ?
          |WHERE task_id = ?""".stripMargin
      update(c, resumeSubSql, now, id)
      row(c, id).get.view
    }
  }

  /** Computes the next monotonic generation identifier when `resync` is invoked without an explicit generation. */
  def nextGenerationId(current: String): String = {
    val trailingNumber = "^(.*?)(\\d+)$".r
    val candidate = current match {
      case trailingNumber(prefix, digits) =>
        val nextNum = BigInt(digits) + 1
        s"$prefix$nextNum"
      case other =>
        s"$other-r2"
    }
    if (candidate.length <= 128) candidate else s"resync-${System.currentTimeMillis()}"
  }

  /**
   * Atomically cancels the current task generation and registers a fresh replacement task under `nextGeneration`
   * so the table executes a clean lockless snapshot + `(B, F]` catch-up from scratch.
   */
  def resync(id: String, nextGeneration: Option[String], now: Long): (CdcTaskView, CdcTaskAcceptance) = {
    validateId(id)
    val canceledView = cancel(id, now)
    val newGen = nextGeneration
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse(nextGenerationId(canceledView.generation))
    if (newGen == canceledView.generation) throw new CdcPlatformException("CONFLICT")
    val baseReq = canceledView.requestId.replaceAll(s"-${java.util.regex.Pattern.quote(canceledView.generation)}$$", "")
    val rawReqId = s"$baseReq-$newGen"
    val newReqId =
      if (rawReqId.length <= 128 && rawReqId.matches("[A-Za-z0-9_-]{1,128}")) rawReqId
      else s"resync-${canceledView.table}-${now % 1000000L}"
    val nextRequest = CdcTaskRequest(
      requestId = newReqId,
      captureId = canceledView.captureId,
      table = canceledView.table,
      generation = newGen,
      targetTable = canceledView.targetTable,
      targetId = canceledView.targetId,
      columnProjection = canceledView.columnProjection,
      replacesTaskId = Some(canceledView.taskId)
    )
    val acceptance = submit(nextRequest, now)
    (canceledView, acceptance)
  }

  def counts: Map[String, Long] = connection { c =>
    query(c, "SELECT phase,COUNT(*) AS n FROM pekko_cdc_tasks_v1 GROUP BY phase")
      .map(r => r("phase") -> r("n").toLong)
      .toMap
  }
}

object CdcTaskStore {

  /** Fixed logical bucket count stored in `pekko_cdc_tasks_v1.activation_bucket` so Worker HPA scaling never rehashes rows. */
  val ActivationBucketCount: Int = 64

  /** Stable bucket in `[0, ActivationBucketCount)` for a given `taskId`. */
  def activationBucketOf(taskId: String): Int =
    Math.floorMod(scala.util.hashing.MurmurHash3.stringHash(taskId), ActivationBucketCount)

  /** Disjoint set of logical buckets owned by daemon shard `partitionId` out of `totalPartitions`. */
  def bucketsForPartition(partitionId: Int, totalPartitions: Int): Vector[Int] = {
    require(totalPartitions >= 1 && totalPartitions <= ActivationBucketCount,
      s"totalPartitions must be in [1, $ActivationBucketCount], got $totalPartitions")
    require(partitionId >= 0 && partitionId < totalPartitions,
      s"partitionId must be in [0, $totalPartitions), got $partitionId")
    (0 until ActivationBucketCount).iterator.filter(b => Math.floorMod(b, totalPartitions) == partitionId).toVector
  }
}
