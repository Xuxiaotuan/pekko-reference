package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.config.{BootstrapAdmission, BootstrapLimits, BootstrapPhase, CdcCaptureSettings}
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournalAccess, BootstrapJournalProgressVerifier, BootstrapPhases, BootstrapProgress}
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, CdcReplaySink, ExecutionFailure, MySQLCdcGroup}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity
import cn.xuyinyin.magic.cdc.sharedlog.client.{CaptureControlClient, CapturedLogReader}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureAdmissionException, CaptureFence, CaptureSubscription, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.spi.TargetSchemaEvolver
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{BootstrapSnapshot, BootstrapSnapshotStrategy, TableGraphSchemaEvolver}

import scala.util.control.NonFatal

import spray.json._

import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeoutException
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

object BootstrapRunner {

  /**
   * Recovery attempts allowed for `reason` before the table is parked in `PAUSED`.
   *
   * Most failures are bounded in attempts; a subscription that is not ready yet is bounded in time (the
   * capture reconciler has to materialise the row), so it gets enough attempts to cover that window at the
   * spacing below rather than three immediate retries.
   */
  def recoveryBudget(reason: String): Int =
    if (BootstrapRunner.waitBoundedFor(reason)) BootstrapPhases.MaxRecoveryAttempts else 3

  /**
   * The reason to persist when the recovery budget runs out.
   *
   * Returns `Unclassified` rather than the budget code itself when no real cause is known. Persisting
   * `automatic_recovery_exhausted: automatic_recovery_exhausted` is worse than admitting ignorance: it looks
   * like a diagnosis while carrying none, and it is the exact field an operator needs.
   */
  private[bootstrap] def exhaustionReason(lastFailure: Option[String]): String =
    lastFailure
      .map(_.trim)
      .filter(r => r.nonEmpty && r != ExecutionFailure.BudgetExhausted)
      .getOrElse(ExecutionFailure.Unclassified)

  /** Capture subscription reconciliation gets a bounded wait for the admission row to appear. */
  def waitBoundedFor(reason: String): Boolean =
    reason == ExecutionFailure.CaptureNotReady

  /**
   * Spacing before the next attempt.
   *
   * A fixed 5 s first step made every transient cost the full step: after introducing the time budget, the
   * measured `B_READY` phase (subscribe -> capture offset sealed) went from `90 ms` to a `6,170 ms` median,
   * because the first attempt failed and the retry waited the whole 5 s. The schedule below starts at
   * `250 ms` and doubles, so a sub-second transient costs about a second while a genuinely slow capture is
   * still covered for ~30 s in total before the table is paused.
   */
  def recoveryBackoffMillis(reason: String, attempt: Int): Long =
    if (!waitBoundedFor(reason)) 0L
    else Vector(250L, 500L, 1000L, 2000L, 4000L, 8000L).lift(math.max(0, attempt)).getOrElse(8000L)

  /**
   * Minimum gap between two re-sends of the same `F` fence control frame (`2 s`).
   *
   * Long enough that a genuinely un-coverable fence costs four small upserts per second rather than a
   * busy loop, short enough that a frame lost to a capture restart is retried within one lease window.
   */
  val FenceResendIntervalMillis: Long     = 2000L
  val FenceResendIntervalNanos: Long      = FenceResendIntervalMillis * 1000000L

  /**
   * Whether an uncovered `F` fence is due for another control-frame delivery.
   *
   * Extracted so the cadence can be asserted without a cluster: the property that matters is that a
   * resend happens *after* the interval and never before it, which is what keeps a fence that capture
   * cannot cover from turning into a hot loop.
   */
  private[bootstrap] def fenceResendDue(lastNanos: Long, nowNanos: Long): Boolean =
    nowNanos - lastNanos >= FenceResendIntervalNanos

  /** Immutable subscription identity and canonical task contract for one table's bootstrap lifecycle. */
  final case class SubscriptionSpec(
      id: String,
      generation: String,
      definition: String,
      database: String)

  /** Storage and IO collaborators spanning Capture (`D/L`), Spool, Target (`T`), and Journal (`J`). */
  final case class StorageDeps(
      capture: CaptureControlClient,
      logStore: MySQLCaptureStore,
      spool: BootstrapStore,
      target: BootstrapTarget,
      journal: BootstrapJournalAccess,
      source: BootstrapSnapshot,
      sink: CdcReplaySink,
      leaseOpen: () => Connection)

  /** Admission concurrency budgets, batch limits, observability hooks, and optional cluster executors. */
  final case class ExecutionOptions(
      admission: BootstrapAdmission,
      limits: BootstrapLimits = BootstrapLimits(),
      observe: (String, JsObject) => Unit = (_, _) => (),
      journalProgressVerifier: Option[BootstrapJournalProgressVerifier] = None,
      distributedChunkExecutor: Option[BootstrapSnapshotStrategy.AsyncDistributedChunkExecutor] = None,
      schemaEvolver: TargetSchemaEvolver = TableGraphSchemaEvolver.NoOp)
}

/**
 * Per-table lockless initialization, bounded `(B, F]` right-overwrite replay, cryptographic audit,
 * and `STREAMING` cutover state machine.
 *
 * Convergence & Crash-Determinism Invariants:
 *   - **Pre-Closed Lower Boundary `B`**: Subscribes the table in `L` and seals binlog/WAL boundary `B`
 *     *before* scanning any baseline row, ensuring every mutation concurrent with snapshot scanning
 *     is captured inside `(B, F]`.
 *   - **Lockless Parallel Snapshot + Bounded `(B, F]` Right-Overwrite**: Disjoint primary-key chunks
 *     are scanned in short-lived `REPEATABLE READ` transactions (`table` derived directly from `deps.source.table`);
 *     replaying `(B, F]` with full row images (`binlog_row_image = FULL`) right-overwrites any MVCC
 *     read-skew across chunks so target `T` converges exactly to source state at cutover fence `F`.
 *   - **Non-Blocking Async Step Progression (`stepAsync`)**: Guarded by an atomic `stepActive` CAS flag
 *     and session-scoped `GET_LOCK` lease so Pekko dispatcher threads never block during multi-chunk scans.
 */
final class BootstrapRunner(
    spec: BootstrapRunner.SubscriptionSpec,
    deps: BootstrapRunner.StorageDeps,
    options: BootstrapRunner.ExecutionOptions
  )(implicit sinkEc: ExecutionContext)
    extends TableGraphLifecycle {
  val id: String         = spec.id
  val table: String      = deps.source.table
  val generation: String = spec.generation
  require(id.matches("[A-Za-z0-9_-]{1,96}"))

  private val definition                               = spec.definition
  private val database                                 = spec.database
  private[bootstrap] val capture: CaptureControlClient = deps.capture
  private[bootstrap] val logStore: MySQLCaptureStore   = deps.logStore
  private[bootstrap] val spool: BootstrapStore         = deps.spool
  private[bootstrap] val target: BootstrapTarget       = deps.target
  private val journal: BootstrapJournalAccess          = deps.journal
  private[bootstrap] val source: BootstrapSnapshot     = deps.source
  private val sink: CdcReplaySink                      = deps.sink
  private[bootstrap] val leaseOpen: () => Connection   = deps.leaseOpen
  private[bootstrap] val admission: BootstrapAdmission = options.admission
  private[bootstrap] val limits: BootstrapLimits       = options.limits
  private val observe: (String, JsObject) => Unit      = options.observe
  private val journalProgressVerifier                  = options.journalProgressVerifier
  private[bootstrap] val distributedChunkExecutor      = options.distributedChunkExecutor
  private val schemaEvolver: TargetSchemaEvolver       = options.schemaEvolver
  require(!source.postgresCtid || limits.fastSnapshot, "PostgreSQL CTID requires fast snapshot execution")

  private[bootstrap] val boundDefinition = MySQLCdcGroup.canonical(
    JsObject(Map(
      "version"    -> JsNumber(1),
      "definition" -> JsString(definition),
      "capture"    -> JsString(logStore.captureId),
      "lineage"    -> JsString(logStore.lineage),
      "database"   -> JsString(database),
      "table"      -> JsString(table),
      "generation" -> JsString(generation),
      "target"     -> JsString(target.table),
      "schema"     -> JsString(source.codec.schemaId)
    ) ++ Option.when(source.postgresCtid)("snapshotStrategy" -> JsString("postgres-ctid"))))

  private[bootstrap] val log               = new CapturedLogReader(logStore, database)
  private[bootstrap] val retentionConsumer = CaptureConsumerIdentity.bootstrap(logStore.captureId, id, generation)
  @volatile private[bootstrap] var retentionRegistered = false
  private[bootstrap] val stepActive                    = new java.util.concurrent.atomic.AtomicBoolean(false)

  private[bootstrap] lazy val auditor = new BootstrapAuditor(this)

  private def waitFor[A](f: Future[A]): A = Await.result(f, 40.seconds)

  private def waitSink[A](f: Future[A]): A =
    try waitFor(f)
    catch {
      case e: TimeoutException =>
        throw new CdcExecutionException(
          ExecutionFailure(ExecutionFailure.ReleaseUnknown, "bootstrap-replay-wait", releaseConfirmed = false),
          e)
    }

  def state: BootstrapProgress = waitFor(journal.read())

  private[worker] def resumeExhausted(expected: Long, execution: String): BootstrapProgress = {
    val result = waitFor(journal.resumeExhausted(expected, execution, MySQLCdcGroup.hash(boundDefinition)))
    require(result.accepted, "stale or unsafe bootstrap resume")
    recordProgress(result.state)
  }

  private[bootstrap] def validateSource(): Unit = {
    if (source.postgresCtid) {
      val decoder = logStore.captureDecoder.getOrElse(throw new CaptureAdmissionException("CAPTURE_NOT_READY"))
      require(decoder == CdcCaptureSettings.PostgresCtidDecoder, "PostgreSQL CTID requires Capture's full-image WAL profile")
    }
    source.validate(Some(logStore.lineage))
  }

  private[bootstrap] def registerRetention(current: BootstrapProgress): Unit =
    if (!retentionRegistered) {
      logStore.registerConsumer(retentionConsumer, "BOOTSTRAP", id, "bootstrap", current.deltaAfter)
      retentionRegistered = true
    }

  private[bootstrap] def update(f: BootstrapProgress => BootstrapProgress): BootstrapProgress =
    recordProgress(waitFor(journal.update(f)))

  private def recordProgress(n: BootstrapProgress): BootstrapProgress = {
    observe("J_COMMITTED", json(n))
    if (retentionRegistered) {
      val evidence = MySQLCdcGroup.hash(
        MySQLCdcGroup.canonical(
          JsObject(
            "revision"   -> JsNumber(n.revision),
            "deltaAfter" -> JsNumber(n.deltaAfter),
            "execution"  -> JsString(n.executionId))))
      logStore.projectConsumerJournal(
        retentionConsumer,
        "BOOTSTRAP",
        id,
        "bootstrap",
        n.deltaAfter,
        n.revision,
        evidence)
      journalProgressVerifier.foreach { verifier =>
        val receipt = waitFor(journal.persistedProgress())
          .getOrElse(throw new IllegalStateException("persisted bootstrap progress missing"))
        require(receipt.state == n, "bootstrap Journal moved before projection")
        val expectedDefinition = MySQLCdcGroup.hash(boundDefinition)
        if (receipt.state.definition == expectedDefinition && receipt.state.executionId.nonEmpty) {
          logStore.projectBootstrapVerified(retentionConsumer, id, generation, expectedDefinition, receipt, verifier)
          observe(
            "J_FLOOR_VERIFIED",
            JsObject("deltaAfter" -> JsNumber(n.deltaAfter), "journalSequence" -> JsNumber(receipt.sequenceNr)))
        } else {
          observe(
            "J_FLOOR_DEFERRED",
            JsObject("deltaAfter" -> JsNumber(n.deltaAfter), "journalSequence" -> JsNumber(receipt.sequenceNr)))
        }
      }
    }
    n
  }

  def json(s: BootstrapProgress): JsObject = JsObject(
    "revision"         -> JsNumber(s.revision),
    "phase"            -> JsString(s.phase),
    "executionId"      -> JsString(s.executionId),
    "index"            -> JsNumber(s.index),
    "attempt"          -> JsNumber(s.attempt),
    "window"           -> s.window.map(JsString(_)).getOrElse(JsNull),
    "appliedPage"      -> JsNumber(s.appliedPage),
    "fence"            -> s.fence.map(JsString(_)).getOrElse(JsNull),
    "deltaAfter"       -> JsNumber(s.deltaAfter),
    "batchSequence"    -> JsNumber(s.batchSequence),
    "completionRoot"   -> JsString(s.completionRoot),
    "recoveryAttempts" -> JsNumber(s.recoveryAttempts),
    "cancelRequested"  -> JsBoolean(s.cancelRequested),
    "failure"          -> s.failure.map(JsString(_)).getOrElse(JsNull),
    "recoveryPermit"   -> s.recoveryPermit.map(JsString(_)).getOrElse(JsNull)
  )

  private[bootstrap] def mark(phase: String): Long = {
    val timeline = SnapshotTimeline.of(id)
    val elapsed  = timeline.mark(phase)
    // Cross-pod correlatable: the task API runs on capture pods while the entity runs here, so the
    // analysis joins marks by `bootstrapId` on epoch millis instead of trusting one JVM's clock.
    observe(
      "SNAPSHOT_MARK",
      JsObject(
        "bootstrapId"  -> JsString(id),
        "phase"        -> JsString(phase),
        "atMillis"     -> JsNumber(timeline.wallClock(phase).getOrElse(System.currentTimeMillis())),
        "elapsedMillis" -> JsNumber(elapsed)))
    elapsed
  }

  private[bootstrap] def healthy(): Unit   = capture.failure.foreach(throw _)
  private[bootstrap] def canceled: Boolean = state.cancelRequested

  /**
   * Emits a progress event.
   *
   * `STREAMING` additionally closes the phase clock: the whole point of [[SnapshotTimeline]] is to answer
   * "which phase moved" for a snapshot that took 7.5 s once and 11.7 s the next time, and the answer is
   * only complete once every phase has been reached. The timeline is emitted before the phase event so a
   * log reader sees the breakdown first, and the registry entry is dropped afterwards.
   */
  private[bootstrap] def emit(kind: String, fields: (String, JsValue)*): Unit = {
    observe(kind, JsObject(fields.toMap))
    if (kind == BootstrapPhase.Streaming) {
      // `mark` (not `timeline.mark`): the phase must also appear as a `SNAPSHOT_MARK` line, otherwise the
      // cross-pod analysis sees a chain that never reaches STREAMING and drops the whole initialization.
      mark("STREAMING")
      val timeline = SnapshotTimeline.of(id)
      observe("SNAPSHOT_TIMELINE", timeline.toJson)
      SnapshotTimeline.drop(id)
    }
  }

  private[bootstrap] def poll(label: String)(ready: => Boolean): Unit = {
    val deadline = System.nanoTime() + 30000000000L
    while (!ready) {
      healthy()
      require(System.nanoTime() < deadline, "bootstrap wait expired: " + label)
      Thread.sleep(25)
    }
  }

  private[bootstrap] def requestCoveredFence(name: String, action: String, ctx: String): CaptureFence = {
    capture.requestFence(name, id, action, ctx)
    poll(action) { logStore.fence(name).exists(_.covered) }
    if (action == "F") mark("F_READY")
    val f = logStore.fence(name).get
    emit(
      action + "_COVERED",
      "fence"    -> JsString(name),
      "point"    -> f.point.get.json.parseJson,
      "sequence" -> JsNumber(f.sequence.get))
    f
  }

  private[bootstrap] def windowContext(window: String): String =
    MySQLCdcGroup.canonical(
      JsObject("bootstrap" -> JsString(id), "window" -> JsString(window), "schema" -> JsString(source.codec.schemaId)))

  private[bootstrap] def activationFence(fenceId: Option[String], sub: CaptureSubscription): CaptureFence = {
    val fid = fenceId.getOrElse(throw new IllegalArgumentException("bootstrap activation fence missing"))
    val cur = state
    val allowEmptyAtB = BootstrapActivationFence.isDirectEmptyCutover(cur, id)
    val f =
      if (allowEmptyAtB && fid == id + "_B")
        BootstrapActivationFence.syntheticEmptyFence(id, windowContext("F"), sub)
      else
        logStore.fence(fid).getOrElse(throw new IllegalArgumentException("bootstrap activation fence not found"))
    BootstrapActivationFence.verify(
      id,
      table,
      generation,
      source.codec.schemaId,
      windowContext("F"),
      sub,
      f,
      allowEmptyCutoverAtB = allowEmptyAtB)
    f
  }

  /**
   * Consumes one recovery attempt for `reason`, pausing when the budget is exhausted.
   *
   * The budget is counted in *attempts*, but not every failure is bounded in attempts: a
   * `CAPTURE_SUBSCRIPTION_NOT_READY` clears only when the capture's reconciler materialises the
   * subscription row for this task, which is bounded in *time* (a reconcile tick), not in how many times
   * this worker asks. With the old `3` immediate attempts (50-250 ms apart) a one-second transient was
   * escalated to a permanent `PAUSED` with `automatic_recovery_exhausted` — observed right after a capture
   * rollout, where every newly submitted table paused within a second and never started.
   *
   * So the wait-bounded reasons get a longer budget *and* are spaced out, which turns the same condition
   * into a wait the runner can ride out.
   */
  private[bootstrap] def recover(reason: String): Unit = {
    val s = state
    // Already parked: the budget decision is durable and write-once. Re-escalating from a `PAUSED` state can
    // only overwrite the recorded cause with the budget code, because `s.failure` is by then the budget code
    // itself - which is how `automatic_recovery_exhausted: automatic_recovery_exhausted` got persisted after a
    // correct `capture_not_ready` diagnosis (bench_k4_102433_r2, 2026-12-10).
    if (s.phase == BootstrapPhase.Paused) return
    // Shared slots free up as other tasks finish. Keep the recovery budget and journal intact while waiting.
    if (reason == ExecutionFailure.AdmissionBusy) {
      Thread.sleep(250L)
      return
    }
    val budget = BootstrapRunner.recoveryBudget(reason)
    val wait   = BootstrapRunner.recoveryBackoffMillis(reason, s.recoveryAttempts)
    if (wait > 0L) Thread.sleep(wait)
    if (s.recoveryAttempts >= budget) {
      // Carry the reason forward. Escalating to a bare `automatic_recovery_exhausted` told the operator what
      // happened but not why: the persisted detail read "code=automatic_recovery_exhausted:
      // automatic_recovery_exhausted", which is exactly the field one would want to hold the last real
      // failure. The kernel reads `lastReason` off this event when the code is the budget code.
      val last = BootstrapRunner.exhaustionReason(s.failure)
      emit(
        "RECOVERY_EXHAUSTED",
        "reason"     -> JsString(reason),
        "lastReason" -> JsString(BootstrapRunner.exhaustionReason(Some(reason).filter(_.nonEmpty).orElse(s.failure))),
        "previousReason" -> JsString(last),
        "attempts"  -> JsNumber(s.recoveryAttempts),
        "budget"    -> JsNumber(budget))
      val safe = Set(ExecutionFailure.CaptureNotReady, ExecutionFailure.Transient, ExecutionFailure.Interrupted)
      update { current =>
        require(current == s, "bootstrap moved during exhaustion")
        current.copy(phase = BootstrapPhase.Paused, failure = Some(ExecutionFailure.BudgetExhausted),
          exhaustedPhase = Option.when(safe(reason) && safe(last))(s.phase))
      }
    } else {
      update(_.copy(recoveryAttempts = s.recoveryAttempts + 1, failure = Some(reason)))
    }
    ()
  }

  private[bootstrap] def audit(): String = auditor.auditAll(state)

  private[bootstrap] def scanStep(): Unit = {
    val s = state
    if (s.window.isEmpty && !s.planned) {
      val upper = source.maximum()
      update(_.copy(phase = BootstrapPhase.Scanning, upper = upper, planned = true, nextLower = None))
      emit("BASELINE_PLANNED_AFTER_RESET", "upper" -> upper.map(JsString(_)).getOrElse(JsNull))
    } else if (s.window.isEmpty && s.planned && s.nextLower == s.upper) {
      if (!source.postgresCtid && s.upper.isEmpty && s.index == 0L && s.completionRoot.isEmpty) {
        val sub  = logStore.subscription(id).get
        val bSeq = sub.bSequence.get
        mark("F_READY")
        emit("F_READY", "sequence" -> JsNumber(bSeq), "directEmptyCutover" -> JsBoolean(true))
        update(
          _.copy(
            phase = BootstrapPhase.Activating,
            fence = Some(id + "_B"),
            deltaAfter = bSeq))
        ()
      } else {
        if (source.postgresCtid) source.validatePostgresCtid(s.upper)
        emit("BEFORE_F")
        val f = requestCoveredFence(id + "_F", "F", windowContext("F"))
        emit("F_READY", "sequence" -> JsNumber(f.sequence.get))
        update(
          _.copy(
            phase = BootstrapPhase.Replaying,
            fence = Some(f.id),
            deltaAfter = logStore.subscription(id).get.bSequence.get))
        ()
      }
    } else if (s.window.isEmpty && s.planned && s.nextLower != s.upper && limits.fastSnapshot) {
      BootstrapSnapshotStrategy.executeFastParallel(this, s)
    } else {
      BootstrapSnapshotStrategy.executeWindowFold(this)
    }
  }

  private[bootstrap] def replay(tail: Boolean): Boolean = {
    val s = state
    val entries =
      if (tail) logStore.readForConsumer(id, s.deltaAfter, limits.groupBatch, retentionConsumer)
      else {
        val sub = logStore.subscription(id).get
        val f   = activationFence(s.fence, sub)
        if (f.id == id + "_B") Vector.empty
        else logStore.readThroughForConsumer(id, s.deltaAfter, f.id, limits.groupBatch, retentionConsumer)
      }
    if (entries.nonEmpty) {
      val b = log
        .readBatch(id, s.deltaAfter, entries.size, "source", s.executionId, s.batchSequence, Some(retentionConsumer))
        .get
      require(b.rows.nonEmpty && b.rows.size <= entries.size, "capture finite replay moved")
      val consumedLastSeq = entries(b.rows.size - 1).sequence
      admission.writing {
        waitSink(schemaEvolver.ensureSchema(id, b)(sinkEc))
        waitSink(sink.commitBatch(id, s.executionId, b, _ => ()))
        emit(
          "REPLAY_T",
          "batchSequence" -> JsNumber(b.batchSequence),
          "groups"        -> JsNumber(b.rows.size),
          "lastSequence"  -> JsNumber(consumedLastSeq))
      }
      update(_.copy(deltaAfter = consumedLastSeq, batchSequence = s.batchSequence + 1))
      true
    } else false
  }

  /**
   * Hands the target back to the store when this attempt is cancelled for good.
   *
   * There are two cancel paths — `cancelStep` (the `Stop` path, which is what a cancelled task actually
   * takes) and the terminal branch of `scheduledCancel` — and ownership must be released on both, or a
   * cancelled table stays claimed forever and every later subscription fails with
   * "target already belongs to another initialization".
   */
  private def releaseTargetOwnership(finalSub: Option[CaptureSubscription]): BootstrapTarget.OwnershipReleaseResult = {
    val outcome = target.releaseOwnershipResult()
    val releasedFlag = outcome match {
      case BootstrapTarget.OwnershipReleaseResult.Released(deleted) => deleted
      case _                                                        => false
    }
    val outcomeLabel = outcome match {
      case BootstrapTarget.OwnershipReleaseResult.Released(deleted)      => s"released:$deleted"
      case BootstrapTarget.OwnershipReleaseResult.RetainedByPolicy(rows) => s"retained_populated:$rows"
      case BootstrapTarget.OwnershipReleaseResult.Unknown(reason)        => s"unknown:$reason"
    }
    emit(
      BootstrapPhase.Canceled,
      "K" -> finalSub.flatMap(_.k).map(_.json.parseJson).getOrElse(JsNull),
      "ownershipReleased" -> JsBoolean(releasedFlag),
      "ownershipReleaseOutcome" -> JsString(outcomeLabel))
    outcome
  }

  /**
   * Shared terminal drain & release gate used by both `cancelStep` (synchronous stop) and
   * `scheduledCancel` (step-driven cancel). Enforces:
   *   1. When activated and K is sealed, verifies `deltaAfter >= requiredGroupSeq` (refusing to
   *      treat an empty read as complete if a gap exists before `H`) and persists `DRAINED`.
   *   2. Releases target ownership with a 3-state outcome (`Released`, `RetainedByPolicy`, `Unknown`).
   *      On `Unknown`, fails closed without marking `RELEASED` or `Canceled`.
   *   3. Persists `RELEASED` with a confirmed proof ref on `pekko_capture_drain_v1` BEFORE
   *      advancing the bootstrap journal to `Canceled`.
   */
  private def finalizeCancelWithDrainProof(finalSub: Option[CaptureSubscription]): Unit = {
    val activated = target.activation.nonEmpty
    finalSub.foreach { sub =>
      if (sub.k.nonEmpty) {
        logStore.drainRecord(id, sub.generation).foreach { drain =>
          if (activated) {
            if (state.deltaAfter < drain.requiredGroupSeq) {
              throw new IllegalStateException(
                s"cancel drain incomplete before K: deltaAfter=${state.deltaAfter} < requiredGroupSeq=${drain.requiredGroupSeq} (kSeq=${drain.kSeq})")
            }
            if (drain.requiredGroupSeq > 0L) {
              // Ensure both observed and verified journal floors are durably projected through
              // state.deltaAfter >= H even when streaming had already caught up before cancel ran.
              registerRetention(state)
              recordProgress(state)
            }
            logStore.markDrainDrained(id, sub.generation, state.executionId, state.deltaAfter)
          }
        }
      }
    }
    val execTag = if (state.executionId.nonEmpty) state.executionId else id
    val releaseProofRef = releaseTargetOwnership(finalSub) match {
      case BootstrapTarget.OwnershipReleaseResult.Released(_) =>
        s"released:$execTag"
      case BootstrapTarget.OwnershipReleaseResult.RetainedByPolicy(rows) =>
        s"retained-populated:$execTag:$rows"
      case BootstrapTarget.OwnershipReleaseResult.Unknown(reason) =>
        stepReleaseUnknown = true
        throw new IllegalStateException(s"target ownership release unknown: $reason")
    }
    finalSub.foreach { sub =>
      if (sub.k.nonEmpty) {
        logStore.markDrainReleased(
          id,
          sub.generation,
          releaseProofRef,
          allowPreInitDirect = !activated)
      }
    }
    update(_.copy(phase = BootstrapPhase.Canceled))
  }

  private[worker] def cancelStep(): Unit = {
    logStore.subscription(id).foreach { sub =>
      if (sub.status == BootstrapPhase.BPending) {
        capture.cancelPending(id)
      } else if (sub.status == BootstrapPhase.CaptureReady) {
        capture.unsubscribe(id)
        poll("K") { logStore.subscription(id).exists(_.k.nonEmpty) }
      }
    }
    val finalSub = logStore.subscription(id)
    if (target.activation.nonEmpty && finalSub.exists(_.k.nonEmpty)) {
      while (replay(tail = true)) {}
    }
    finalizeCancelWithDrainProof(finalSub)
  }

  @volatile private[bootstrap] var stepPrepared                                  = false
  @volatile private[bootstrap] var stepLastClean: Option[BootstrapProgress]      = None
  @volatile private[bootstrap] var stepLastObserved: Option[BootstrapProgress]   = None
  @volatile private[bootstrap] var stepReleaseUnknown                            = false
  @volatile private[bootstrap] var stepRestoring                                 = false
  @volatile private[bootstrap] var stepAudit: Option[auditor.BootstrapStepAudit] = None
  @volatile private[bootstrap] var stepCancelIssued                              = false

  /**
   * When the last `F` fence control frame was re-sent, in `System.nanoTime` terms.
   *
   * `requestFence` writes the control frame exactly once. If that write races a capture restart (or the
   * frame is collected before capture reads it), nothing ever re-sends it, and `scheduledScan` used to
   * answer `false` forever: the table sat in `Scanning` with **zero log output**, after its snapshot
   * windows had all completed and the target already held every row.
   *
   * Re-sending is safe because both halves are idempotent: `registerFence` returns the existing row, and
   * `writeControl` inserts on a stable `fenceOperation(id)` key. It is rate-limited so a fence that is
   * genuinely un-coverable cannot turn this into a hot loop of writes.
   */
  @volatile private[bootstrap] var fenceResendAtNanos: Long = 0L

  /** How many times this run has re-sent the fence frame; surfaced in the warning so a log tells a story. */
  @volatile private[bootstrap] var fenceResendCount: Int = 0

  private def scheduledCancel(): Boolean = {
    val earlyReturn: Option[Boolean] = logStore.subscription(id) match {
      case Some(sub) if sub.status == BootstrapPhase.BPending =>
        try {
          capture.cancelPending(id)
          None
        } catch {
          case _: IllegalArgumentException
              if logStore.subscription(id).exists(_.status == BootstrapPhase.CaptureReady) =>
            Some(true)
        }
      case Some(sub) if sub.status == BootstrapPhase.CaptureReady =>
        if (!stepCancelIssued) {
          capture.unsubscribe(id)
          stepCancelIssued = true
          Some(true)
        } else Some(false)
      case _ => None
    }

    earlyReturn.getOrElse {
      val sub = logStore.subscription(id)
      if (sub.exists(_.status == BootstrapPhase.CaptureReady)) false
      else if (target.activation.nonEmpty && sub.exists(_.k.nonEmpty) && replay(tail = true)) true
      else {
        finalizeCancelWithDrainProof(sub)
        true
      }
    }
  }

  /**
   * Re-sends the `F` fence control frame at most once every [[BootstrapRunner.FenceResendIntervalMillis]].
   *
   * Called from `scheduledScan` when the fence row exists but capture has not covered it. Without this,
   * a single lost control frame parks the table in `Scanning` permanently and silently.
   */
  private def resendFence(name: String): Unit = {
    val now = System.nanoTime()
    if (BootstrapRunner.fenceResendDue(fenceResendAtNanos, now)) {
      fenceResendAtNanos = now
      fenceResendCount += 1
      emit("FENCE_RESEND", "fence" -> JsString(name), "attempt" -> JsNumber(fenceResendCount))
      capture.requestFence(name, id, "F", windowContext("F"))
    }
  }

  private def scheduledScan(): Boolean = {
    val s = state
    if (s.window.isEmpty && s.planned && s.nextLower == s.upper) {
      if (!source.postgresCtid && s.upper.isEmpty && s.index == 0L && s.completionRoot.isEmpty) {
        val sub  = logStore.subscription(id).get
        val bSeq = sub.bSequence.get
        mark("F_READY")
        emit("F_READY", "sequence" -> JsNumber(bSeq), "directEmptyCutover" -> JsBoolean(true))
        update(
          _.copy(
            phase = BootstrapPhase.Activating,
            fence = Some(id + "_B"),
            deltaAfter = bSeq))
        true
      } else {
        val name = id + "_F"
        logStore.fence(name) match {
          case None =>
            if (source.postgresCtid) source.validatePostgresCtid(s.upper)
            emit("BEFORE_F")
            capture.requestFence(name, id, "F", windowContext("F"))
            true
          case Some(f) if f.covered =>
            if (source.postgresCtid) source.validatePostgresCtid(s.upper)
            emit("F_READY", "sequence" -> JsNumber(f.sequence.get))
            update(
              _.copy(
                phase = BootstrapPhase.Replaying,
                fence = Some(f.id),
                deltaAfter = logStore.subscription(id).get.bSequence.get))
            true
          case Some(_) =>
            // The fence row exists but capture has not covered it. Re-send the frame (rate limited) instead
            // of answering `false` forever; see `resendFence`. Returning `false` keeps the kernel's 250 ms
            // backoff, so an un-coverable fence costs four small writes per second, not a hot loop.
            resendFence(name)
            false
        }
      }
    } else {
      scanStep()
      true
    }
  }

  private[bootstrap] def prepareStep(continuation: Option[BootstrapProgress]): Unit = {
    mark("REGISTERED")
    val before = state
    require(before.phase != BootstrapPhase.RecoveryPending, "bootstrap recovery receipt has not been consumed")
    val proof = stepLastClean.orElse(continuation)
    proof.foreach(p =>
      require(BootstrapStepContinuation.matches(p, before), "clean bootstrap step no longer matches Journal"))
    if (!stepPrepared) {
      spool.initialize(boundDefinition, before.definition.nonEmpty)
      validateSource()
      target.claim()
      if (before.definition.isEmpty) {
        update(_.copy(definition = MySQLCdcGroup.hash(boundDefinition), executionId = UUID.randomUUID().toString))
      } else {
        require(before.definition == MySQLCdcGroup.hash(boundDefinition), "bootstrap definition changed")
        if (proof.isEmpty) {
          if (BootstrapStepContinuation.requiresBaselineReset(before, hasContinuation = false)) {
            BootstrapRunLoop.resetBaselineAfterRestart(this, state)
          } else {
            recover(ExecutionFailure.Interrupted)
          }
          stepRestoring = false
        } else {
          if (BootstrapStepContinuation.needsReadViewRecovery(
              before,
              before.window.exists(w => spool.manifest(w).nonEmpty))) {
            stepRestoring = true
          }
          if (before.phase == BootstrapPhase.Streaming) {
            require(target.activation.nonEmpty, "durable STREAMING has no target activation proof")
          }
        }
      }
      stepPrepared = true
      emit("BOOTSTRAP_REGISTERED", "executionId" -> JsString(state.executionId))
    }
  }

  final private class StepActivity {
    var didWork  = false
    var complete = true
  }

  private def advanceStep(stop: () => Boolean, work: StepActivity): Unit = {
    if (!Set(BootstrapPhase.Paused, BootstrapPhase.Canceled, BootstrapPhase.RecoveryPending).contains(
        state.phase) && !stop()) {
      healthy()
      if (canceled) {
        stepAudit = None
        work.didWork = scheduledCancel()
      } else {
        val s = state
        if (stepRestoring && BootstrapStepContinuation.needsReadViewRecovery(
            s,
            s.window.exists(w => spool.manifest(w).nonEmpty))) {
          val old  = s.window.get
          val next = s"${id}_${s.index}_${s.attempt + 1}"
          spool.register(next, spool.spec(old))
          update(_.copy(attempt = s.attempt + 1, window = Some(next), manifest = None, appliedPage = 0))
          emit("ABANDONED", "window" -> JsString(old))
          work.didWork = true
        }
        if (stepRestoring && state.phase != BootstrapPhase.Streaming) stepRestoring = false
        if (stepRestoring) {
          if (stepAudit.isEmpty) stepAudit = Some(auditor.newStepAudit(state))
          if (stepAudit.get.advance().nonEmpty) {
            stepAudit = None
            stepRestoring = false
          }
          work.didWork = true
          work.complete = !stepRestoring
        } else if (logStore.subscription(id).isEmpty) {
          capture.subscribe(id, table, generation)
          work.didWork = true
        } else if (logStore.subscription(id).exists(_.b.isEmpty)) {
          work.complete = false
        } else if (!state.planned) {
          mark("B_READY")
          val upper = source.maximum()
          update(_.copy(phase = BootstrapPhase.Scanning, upper = upper, planned = true))
          work.didWork = true
        } else {
          state.phase match {
            case BootstrapPhase.Scanning =>
              work.didWork = scheduledScan()
            case BootstrapPhase.Replaying =>
              if (!replay(tail = false)) {
                val fSeq = activationFence(state.fence, logStore.subscription(id).get).sequence.get
                update(_.copy(phase = BootstrapPhase.Activating, deltaAfter = fSeq))
              }
              work.didWork = true
            case BootstrapPhase.Activating =>
              if (stepAudit.isEmpty) stepAudit = Some(auditor.newStepAudit(state))
              stepAudit.get.advance().foreach { proof =>
                emit("BEFORE_ACTIVATE", "proof" -> proof.parseJson)
                if (!canceled && !stop()) {
                  target.activate(proof)
                  emit("ACTIVATION_T", "proof" -> proof.parseJson)
                  if (!canceled) {
                    val accepted = update(_.copy(phase = BootstrapPhase.Streaming))
                    if (accepted.phase == BootstrapPhase.Streaming)
                      emit(BootstrapPhase.Streaming, "proof" -> proof.parseJson)
                  }
                }
                stepAudit = None
              }
              work.didWork = true
              work.complete = state.phase == BootstrapPhase.Streaming
            case BootstrapPhase.Streaming =>
              work.didWork = replay(tail = true)
            case other =>
              throw new IllegalArgumentException("unexpected bootstrap phase: " + other)
          }
        }
      }
    }
  }

  def step(stop: () => Boolean = () => false, continuation: Option[BootstrapProgress] = None): BootstrapStepResult =
    synchronized {
      require(stepActive.compareAndSet(false, true), "concurrent bootstrap step unsupported")
      try {
        if (stepReleaseUnknown) {
          BootstrapStepResult(
            stepLastObserved.getOrElse(state),
            didWork = false,
            releaseConfirmed = false,
            0,
            validationComplete = false)
        } else {
          val initial = state
          if (initial.phase == BootstrapPhase.RecoveryPending) {
            BootstrapStepResult(initial, didWork = false, releaseConfirmed = true, 250, validationComplete = false)
          } else if (stop() || Set(BootstrapPhase.Paused, BootstrapPhase.Canceled).contains(initial.phase)) {
            BootstrapStepResult(initial, didWork = false, releaseConfirmed = true, 0)
          } else if (!capture.bootstrapReady) {
            healthy()
            BootstrapStepResult(initial, didWork = false, releaseConfirmed = true, 250, validationComplete = false)
          } else {
            admission.reserveRun()
            val leaseJdbc = new BootstrapJdbc(leaseOpen, 1)
            var release   = true
            val work      = new StepActivity
            try {
              leaseJdbc.connection { c =>
                BootstrapRunLoop.setMySqlLeaseWaitTimeout(c, 45)
                val name     = "bootstrap-" + MySQLCdcGroup.hash(logStore.captureId + "|" + id).take(40)
                val acquired = BootstrapRunLoop.lockQuery(c)(leaseJdbc.query(c, "SELECT GET_LOCK(?, 0) AS acquired", name).head("acquired"))
                if (!acquired) BootstrapRunLoop.setMySqlLeaseWaitTimeout(c, 28800)
                require(acquired, "bootstrap already running")
                try {
                  registerRetention(state)
                  prepareStep(continuation)
                  advanceStep(stop, work)
                } catch {
                  case NonFatal(e) =>
                    val failure = ExecutionFailure.from(e, "bootstrap-step")
                    emit("FAILURE", "code" -> JsString(failure.code), "error" -> JsString(e.toString))
                    stepAudit = None
                    if (failure.releaseConfirmed && ExecutionFailure.Retryable(
                        failure.code) && capture.failure.isEmpty) {
                      recover(failure.code)
                      stepRestoring = true
                    } else {
                      release = failure.releaseConfirmed
                      update(_.copy(phase = BootstrapPhase.Paused, failure = Some(failure.code)))
                    }
                } finally {
                  try {
                    BootstrapRunLoop.unlock(leaseJdbc, c, name)
                  } finally {
                    BootstrapRunLoop.setMySqlLeaseWaitTimeout(c, 28800)
                  }
                }
              }
            } catch {
              case NonFatal(e) =>
                if (!ExecutionFailure.from(e, "bootstrap-step-close").releaseConfirmed) {
                  release = false
                  stepReleaseUnknown = true
                }
                throw e
            } finally if (release) admission.releaseRun()

            val accepted = state
            stepLastObserved = Some(accepted)
            if (!release) stepReleaseUnknown = true
            if (release) stepLastClean = Some(accepted)
            BootstrapStepResult(
              accepted,
              work.didWork,
              release,
              if (work.didWork) 0 else 250,
              work.complete && !stepRestoring)
          }
        }
      } finally stepActive.set(false)
    }

  override def stepAsync(
      stop: () => Boolean = () => false,
      continuation: Option[BootstrapProgress] = None
    )(implicit ec: ExecutionContext): Future[BootstrapStepResult] =
    BootstrapRunLoop.stepAsync(this, stop, continuation)(ec)

  /**
   * Executes the full lockless table-initialization protocol (`B -> Snapshot -> F -> Replay(B, F] -> Audit -> STREAMING`)
   * under an exclusive per-table MySQL advisory lease (`GET_LOCK`) and bounded `BootstrapAdmission` permit.
   */
  def run(stop: () => Boolean = () => false): Unit =
    BootstrapRunLoop.execute(this, stop)
}
