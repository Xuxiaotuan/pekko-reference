package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.config.{BootstrapAdmission, BootstrapLimits, BootstrapPhase}
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournalAccess, BootstrapJournalProgressVerifier, BootstrapProgress}
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, CdcReplaySink, ExecutionFailure, MySQLCdcGroup}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity
import cn.xuyinyin.magic.cdc.sharedlog.client.{CaptureControlClient, CapturedLogReader}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureFence, CaptureSubscription, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{BootstrapSnapshot, BootstrapSnapshotStrategy}

import scala.util.control.NonFatal

import spray.json._

import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeoutException
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/**
 * Serial per-table initialization, bounded `(B, F]` replay, audit, and activation state machine.
 *
 * Snapshot execution strategies are delegated to [[BootstrapSnapshotStrategy]] while admission
 * budgets and phase constants live in [[BootstrapAdmission]].
 */
final class BootstrapRunner(
    val id: String,
    val table: String,
    val generation: String,
    definition: String,
    private[bootstrap] val capture: CaptureControlClient,
    private[bootstrap] val logStore: MySQLCaptureStore,
    private[bootstrap] val spool: BootstrapStore,
    private[bootstrap] val target: BootstrapTarget,
    journal: BootstrapJournalAccess,
    private[bootstrap] val source: BootstrapSnapshot,
    sink: CdcReplaySink,
    database: String,
    private[bootstrap] val leaseOpen: () => Connection,
    private[bootstrap] val admission: BootstrapAdmission,
    private[bootstrap] val limits: BootstrapLimits = BootstrapLimits(),
    observe: (String, JsObject) => Unit = (_, _) => (),
    journalProgressVerifier: Option[BootstrapJournalProgressVerifier] = None,
    distributedChunkExecutor: Option[BootstrapSnapshotStrategy.AsyncDistributedChunkExecutor] = None
  )(implicit sinkEc: ExecutionContext)
    extends TableGraphLifecycle {
  require(id.matches("[A-Za-z0-9_-]{1,96}"))

  private[bootstrap] val boundDefinition = MySQLCdcGroup.canonical(
    JsObject(
      "version"    -> JsNumber(1),
      "definition" -> JsString(definition),
      "capture"    -> JsString(logStore.captureId),
      "lineage"    -> JsString(logStore.lineage),
      "database"   -> JsString(database),
      "table"      -> JsString(table),
      "generation" -> JsString(generation),
      "target"     -> JsString(target.table),
      "schema"     -> JsString(source.codec.schemaId)
    ))

  private[bootstrap] val log               = new CapturedLogReader(logStore, database)
  private[bootstrap] val retentionConsumer = CaptureConsumerIdentity.bootstrap(logStore.captureId, id, generation)
  private var retentionRegistered          = false

  private lazy val auditor = new BootstrapAuditor(
    id,
    boundDefinition,
    source.codec.schemaId,
    logStore,
    log,
    spool,
    target,
    limits,
    retentionConsumer,
    context,
    activationFence)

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

  private[bootstrap] def healthy(): Unit   = capture.failure.foreach(throw _)
  private[bootstrap] def canceled: Boolean = state.cancelRequested

  private[bootstrap] def emit(kind: String, fields: (String, JsValue)*): Unit =
    observe(kind, JsObject(fields.toMap))

  private[bootstrap] def poll(label: String)(ready: => Boolean): Unit = {
    val deadline = System.nanoTime() + 30000000000L
    while (!ready) {
      healthy()
      require(System.nanoTime() < deadline, "bootstrap wait expired: " + label)
      Thread.sleep(25)
    }
  }

  private def fence(name: String, action: String, ctx: String): CaptureFence = {
    capture.requestFence(name, id, action, ctx)
    poll(action) { logStore.fence(name).exists(_.covered) }
    val f = logStore.fence(name).get
    emit(
      action + "_COVERED",
      "fence"    -> JsString(name),
      "point"    -> f.point.get.json.parseJson,
      "sequence" -> JsNumber(f.sequence.get))
    f
  }

  private def context(window: String): String =
    MySQLCdcGroup.canonical(
      JsObject("bootstrap" -> JsString(id), "window" -> JsString(window), "schema" -> JsString(source.codec.schemaId)))

  private[bootstrap] def activationFence(fenceId: Option[String], sub: CaptureSubscription): CaptureFence = {
    val fid = fenceId.getOrElse(throw new IllegalArgumentException("bootstrap activation fence missing"))
    val f   = logStore.fence(fid).getOrElse(throw new IllegalArgumentException("bootstrap activation fence not found"))
    BootstrapActivationFence.verify(id, table, generation, source.codec.schemaId, context("F"), sub, f)
    f
  }

  private[bootstrap] def recover(reason: String): Unit = {
    val s = state
    if (s.recoveryAttempts >= 3) {
      update(_.copy(phase = BootstrapPhase.Paused, failure = Some(ExecutionFailure.BudgetExhausted)))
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
      emit("BEFORE_F")
      val f = fence(id + "_F", "F", context("F"))
      emit("F_READY", "sequence" -> JsNumber(f.sequence.get))
      update(
        _.copy(
          phase = BootstrapPhase.Replaying,
          fence = Some(f.id),
          deltaAfter = logStore.subscription(id).get.bSequence.get))
      ()
    } else if (s.window.isEmpty && s.planned && s.nextLower != s.upper && limits.fastSnapshot) {
      BootstrapSnapshotStrategy.executeFastParallel(
        bootstrapId = id,
        current = s,
        source = source,
        target = target,
        limits = limits,
        canceled = () => canceled,
        distributedChunkExecutor = distributedChunkExecutor,
        emit = (k, kvs) => emit(k, kvs: _*),
        updateProgress = update
      )
    } else {
      BootstrapSnapshotStrategy.executeWindowFold(
        bootstrapId = id,
        retentionConsumer = retentionConsumer,
        readState = () => state,
        source = source,
        spool = spool,
        target = target,
        logStore = logStore,
        admission = admission,
        limits = limits,
        canceled = () => canceled,
        requestFence = fence,
        windowContext = context,
        verifyWindow = auditor.verifyWindow,
        emit = (k, kvs) => emit(k, kvs: _*),
        updateProgress = update
      )
    }
  }

  private[bootstrap] def replay(tail: Boolean): Boolean = {
    val s = state
    val entries =
      if (tail) logStore.readForConsumer(id, s.deltaAfter, limits.groupBatch, retentionConsumer)
      else {
        val f = activationFence(s.fence, logStore.subscription(id).get)
        logStore.readThroughForConsumer(id, s.deltaAfter, f.id, limits.groupBatch, retentionConsumer)
      }
    if (entries.nonEmpty) {
      val b = log
        .readBatch(id, s.deltaAfter, entries.size, "source", s.executionId, s.batchSequence, Some(retentionConsumer))
        .get
      require(b.rows.size == entries.size, "capture finite replay moved")
      admission.writing {
        waitSink(sink.commitBatch(id, s.executionId, b, _ => ()))
        emit(
          "REPLAY_T",
          "batchSequence" -> JsNumber(b.batchSequence),
          "groups"        -> JsNumber(b.rows.size),
          "lastSequence"  -> JsNumber(entries.last.sequence))
      }
      update(_.copy(deltaAfter = entries.last.sequence, batchSequence = s.batchSequence + 1))
      true
    } else false
  }

  private[bootstrap] def resetBaselineAfterRestart(before: BootstrapProgress): Unit = {
    require(
      before.phase != BootstrapPhase.Streaming &&
        before.phase != BootstrapPhase.Canceled &&
        before.phase != BootstrapPhase.Paused,
      "baseline reset is only valid before streaming")
    val epoch = (before.revision + 1).toInt
    spool.resetForRescan()
    target.resetForRescan(epoch)
    update(
      _.copy(
        phase = BootstrapPhase.Scanning,
        planned = false,
        upper = None,
        nextLower = None,
        index = 0,
        attempt = 0,
        window = None,
        manifest = None,
        appliedPage = 0,
        deltaAfter = 0,
        batchSequence = 0,
        completionRoot = "",
        failure = None))
    emit("BASELINE_RESET_AFTER_RESTART", "epoch" -> JsNumber(epoch))
  }

  private[bootstrap] def cancelStep(): Unit = {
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
    update(_.copy(phase = BootstrapPhase.Canceled))
    emit(BootstrapPhase.Canceled, "K" -> finalSub.flatMap(_.k).map(_.json.parseJson).getOrElse(JsNull))
  }

  private var stepPrepared                                  = false
  private var stepLastClean: Option[BootstrapProgress]      = None
  private var stepLastObserved: Option[BootstrapProgress]   = None
  private var stepReleaseUnknown                            = false
  private var stepRestoring                                 = false
  private var stepAudit: Option[auditor.BootstrapStepAudit] = None
  private var stepCancelIssued                              = false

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
        update(_.copy(phase = BootstrapPhase.Canceled))
        emit(BootstrapPhase.Canceled, "K" -> sub.flatMap(_.k).map(_.json.parseJson).getOrElse(JsNull))
        true
      }
    }
  }

  private def scheduledScan(): Boolean = {
    val s = state
    if (s.window.isEmpty && s.planned && s.nextLower == s.upper) {
      val name = id + "_F"
      logStore.fence(name) match {
        case None =>
          emit("BEFORE_F")
          capture.requestFence(name, id, "F", context("F"))
          true
        case Some(f) if f.covered =>
          emit("F_READY", "sequence" -> JsNumber(f.sequence.get))
          update(
            _.copy(
              phase = BootstrapPhase.Replaying,
              fence = Some(f.id),
              deltaAfter = logStore.subscription(id).get.bSequence.get))
          true
        case _ => false
      }
    } else {
      scanStep()
      true
    }
  }

  private def prepareStep(continuation: Option[BootstrapProgress]): Unit = {
    val before = state
    require(before.phase != BootstrapPhase.RecoveryPending, "bootstrap recovery receipt has not been consumed")
    val proof = stepLastClean.orElse(continuation)
    proof.foreach(p =>
      require(BootstrapStepContinuation.matches(p, before), "clean bootstrap step no longer matches Journal"))
    if (!stepPrepared) {
      spool.initialize(boundDefinition, before.definition.nonEmpty)
      source.validate(Some(logStore.lineage))
      target.claim()
      if (before.definition.isEmpty) {
        update(_.copy(definition = MySQLCdcGroup.hash(boundDefinition), executionId = UUID.randomUUID().toString))
      } else {
        require(before.definition == MySQLCdcGroup.hash(boundDefinition), "bootstrap definition changed")
        if (proof.isEmpty) {
          if (BootstrapStepContinuation.requiresBaselineReset(before, hasContinuation = false)) {
            resetBaselineAfterRestart(state)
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
              val name     = "bootstrap-" + MySQLCdcGroup.hash(logStore.captureId + "|" + id).take(40)
              val acquired = leaseJdbc.query(c, "SELECT GET_LOCK(?, 0) AS acquired", name).head("acquired") == "1"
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
                  if (failure.releaseConfirmed && ExecutionFailure.Retryable(failure.code) && capture.failure.isEmpty) {
                    recover(failure.code)
                    stepRestoring = true
                  } else {
                    release = failure.releaseConfirmed
                    update(_.copy(phase = BootstrapPhase.Paused, failure = Some(failure.code)))
                  }
              } finally {
                if (leaseJdbc.query(c, "SELECT RELEASE_LOCK(?) AS released", name).head("released") != "1") {
                  throw new CdcExecutionException(
                    ExecutionFailure(ExecutionFailure.ReleaseUnknown, "bootstrap-step-lease", releaseConfirmed = false),
                    new IllegalStateException("bootstrap lease release unconfirmed"))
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
    }

  override def stepAsync(
      stop: () => Boolean = () => false,
      continuation: Option[BootstrapProgress] = None
    )(implicit ec: ExecutionContext): Future[BootstrapStepResult] = {
    val cur = state
    val canRunAsyncFastScan =
      !stepReleaseUnknown &&
        !stop() &&
        capture.bootstrapReady &&
        stepPrepared &&
        !stepRestoring &&
        !cur.cancelRequested &&
        cur.phase == BootstrapPhase.Scanning &&
        cur.window.isEmpty &&
        cur.planned &&
        cur.nextLower != cur.upper &&
        limits.fastSnapshot

    if (!canRunAsyncFastScan) {
      Future(scala.concurrent.blocking(step(stop, continuation)))(ec)
    } else {
      Future(scala.concurrent.blocking {
        admission.reserveRun()
        val conn      = leaseOpen()
        val leaseJdbc = new BootstrapJdbc(() => conn, 1)
        val lockName  = "bootstrap-" + MySQLCdcGroup.hash(logStore.captureId + "|" + id).take(40)
        val acquired =
          try leaseJdbc.query(conn, "SELECT GET_LOCK(?, 0) AS acquired", lockName).head("acquired") == "1"
          catch {
            case e: Throwable =>
              try conn.close()
              catch { case NonFatal(_) => () }
              admission.releaseRun()
              throw e
          }
        if (!acquired) {
          try conn.close()
          catch { case NonFatal(_) => () }
          admission.releaseRun()
          throw new IllegalArgumentException("bootstrap already running")
        }
        (conn, leaseJdbc, lockName)
      })(ec).flatMap { case (conn, leaseJdbc, lockName) =>
        val snapFut =
          try {
            registerRetention(cur)
            prepareStep(continuation)
            BootstrapSnapshotStrategy.executeFastParallelAsync(
              bootstrapId = id,
              current = state,
              source = source,
              target = target,
              limits = limits,
              canceled = () => canceled,
              distributedChunkExecutor = distributedChunkExecutor,
              emit = (k, kvs) => emit(k, kvs: _*),
              updateProgress = update
            )(ec)
          } catch {
            case NonFatal(syncErr) => Future.failed(syncErr)
          }

        snapFut.transform { outcome =>
          var release = true
          try {
            outcome match {
              case scala.util.Success(_) => ()
              case scala.util.Failure(e) if NonFatal(e) =>
                val failure = ExecutionFailure.from(e, "bootstrap-step")
                emit("FAILURE", "code" -> JsString(failure.code), "error" -> JsString(e.toString))
                stepAudit = None
                if (failure.releaseConfirmed && ExecutionFailure.Retryable(failure.code) && capture.failure.isEmpty) {
                  recover(failure.code)
                  stepRestoring = true
                } else {
                  release = failure.releaseConfirmed
                  update(_.copy(phase = BootstrapPhase.Paused, failure = Some(failure.code)))
                }
              case scala.util.Failure(fatal) =>
                throw fatal
            }
          } finally {
            try {
              if (leaseJdbc.query(conn, "SELECT RELEASE_LOCK(?) AS released", lockName).head("released") != "1") {
                release = false
                stepReleaseUnknown = true
                throw new CdcExecutionException(
                  ExecutionFailure(ExecutionFailure.ReleaseUnknown, "bootstrap-step-lease", releaseConfirmed = false),
                  new IllegalStateException("bootstrap lease release unconfirmed"))
              }
            } finally {
              try conn.close()
              catch { case NonFatal(_) => () }
              if (release) admission.releaseRun()
            }
          }
          val accepted = state
          stepLastObserved = Some(accepted)
          if (!release) stepReleaseUnknown = true
          if (release) stepLastClean = Some(accepted)
          scala.util.Success(
            BootstrapStepResult(accepted, didWork = true, release, 0, validationComplete = !stepRestoring)
          )
        }(ec)
      }(ec)
    }
  }

  /**
   * Executes the full lockless table-initialization protocol (`B -> Snapshot -> F -> Replay(B, F] -> Audit -> STREAMING`)
   * under an exclusive per-table MySQL advisory lease (`GET_LOCK`) and bounded `BootstrapAdmission` permit.
   */
  def run(stop: () => Boolean = () => false): Unit =
    BootstrapRunLoop.execute(this, stop)
}
