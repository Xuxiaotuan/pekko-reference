package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.config.{BootstrapAdmission, BootstrapPhase}
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.journal.BootstrapProgress
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure, MySQLCdcGroup}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapSnapshotStrategy

import spray.json._

import java.sql.Connection
import java.util.{Locale, UUID}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.util.control.NonFatal

/**
 * Standalone blocking run-loop coordinator (`B -> Snapshot -> F -> Replay -> Audit -> STREAMING`)
 * extracted from [[BootstrapRunner]] to keep `BootstrapRunner` focused on incremental `step` / `stepAsync`
 * execution while preserving full standalone admission & test compatibility.
 */
private[bootstrap] object BootstrapRunLoop {

  // GET_LOCK belongs to the physical MySQL session. Returning a possibly locked session
  // to a pool would allow the next borrower to acquire the same lock recursively.
  private[bootstrap] def lockQuery(conn: Connection)(op: => String): Boolean =
    try op match {
      case "1" => true
      case "0" => false
      case _ => throw new IllegalStateException("unknown MySQL lock result")
    } catch {
      case NonFatal(error) =>
        try conn.abort((r: Runnable) => r.run())
        catch { case NonFatal(abortError) => error.addSuppressed(abortError) }
        throw new CdcExecutionException(
          ExecutionFailure(ExecutionFailure.ReleaseUnknown, "bootstrap-step-lease", releaseConfirmed = false), error)
    }

  private[bootstrap] def unlock(jdbc: BootstrapJdbc, conn: Connection, name: String): Unit = {
    lockQuery(conn) {
      val result = jdbc.query(conn, "SELECT RELEASE_LOCK(?) AS released", name).head("released")
      require(result == "1", "bootstrap lease release unconfirmed")
      result
    }
    ()
  }

  def execute(runner: BootstrapRunner, stop: () => Boolean): Unit = {
    import runner._
    if (state.phase != BootstrapPhase.RecoveryPending) {
      admission.reserveRun()
      val leaseJdbc = new BootstrapJdbc(leaseOpen, 1)
      var release   = true
      try {
        leaseJdbc.connection { connection =>
          val lockName = "bootstrap-" + MySQLCdcGroup.hash(logStore.captureId + "|" + id).take(40)
          val acquired =
            lockQuery(connection)(leaseJdbc.query(connection, "SELECT GET_LOCK(?, 0) AS acquired", lockName).head("acquired"))
          require(acquired, "bootstrap already running")
          try {
            if (prepareRun(runner, stop)) release = release && runUntilStopped(runner, stop)
          } catch {
            case NonFatal(e) => release = handleRunPreparationFailure(runner, e)
          } finally {
            unlock(leaseJdbc, connection, lockName)
          }
        }
      } catch {
        case NonFatal(e) =>
          if (!ExecutionFailure.from(e, "bootstrap-session-close").releaseConfirmed) release = false
          throw e
      } finally if (release) admission.releaseRun()
    }
  }

  private def prepareRun(runner: BootstrapRunner, stop: () => Boolean): Boolean = {
    import runner._
    mark("REGISTERED")
    registerRetention(state)
    spool.initialize(boundDefinition, state.definition.nonEmpty)
    validateSource()
    target.claim()
    val current = state
    if (current.phase == BootstrapPhase.Canceled || current.phase == BootstrapPhase.Paused) false
    else {
      if (current.definition.isEmpty) {
        update(_.copy(definition = MySQLCdcGroup.hash(boundDefinition), executionId = UUID.randomUUID().toString))
      } else {
        require(current.definition == MySQLCdcGroup.hash(boundDefinition), "bootstrap definition changed")
        recover(ExecutionFailure.Interrupted)
      }
      if (state.phase == BootstrapPhase.Paused) false
      else {
        if (state.phase == BootstrapPhase.Streaming) verifyRecoveredStreaming(runner)
        emit("BOOTSTRAP_REGISTERED", "executionId" -> JsString(state.executionId))
        if (canceled) true
        else {
          val readyDeadline = System.nanoTime() + 90000000000L
          while (!canceled && !stop() && capture.startupEvidence.phase != "ADMISSION_READY") {
            healthy()
            require(System.nanoTime() < readyDeadline, "capture admission wait expired")
            Thread.sleep(250)
          }
          if (stop()) false
          else {
            if (!canceled) capture.subscribe(id, table, generation)
            if (!canceled) poll("B") { logStore.subscription(id).exists(_.b.nonEmpty) }
            if (!canceled && logStore.subscription(id).exists(_.b.nonEmpty)) mark("B_READY")
            if (!canceled && !state.planned) {
              val upper = source.maximum()
              update(_.copy(phase = BootstrapPhase.Scanning, upper = upper, planned = true))
            }
            true
          }
        }
      }
    }
  }

  private def verifyRecoveredStreaming(runner: BootstrapRunner): Unit = {
    import runner._
    val proof = audit()
    require(target.activation.contains(proof), "durable STREAMING has no target activation proof")
    var after = activationFence(state.fence, logStore.subscription(id).get).sequence.get
    val last  = state.deltaAfter
    var more  = true
    while (more) {
      val entries =
        logStore.readForConsumer(id, after, limits.groupBatch, retentionConsumer).takeWhile(_.sequence <= last)
      more = entries.nonEmpty
      if (entries.nonEmpty) {
        val batch = log.readBatch(id, after, entries.size, "source", state.executionId, 0, Some(retentionConsumer)).get
        require(batch.rows.nonEmpty && batch.rows.size <= entries.size, "recovered streaming batch empty")
        batch.rows.foreach(group => target.verifyGroup(group, batch.cursor.upperBound))
        after = entries(batch.rows.size - 1).sequence
      }
    }
    require(after == last, "streaming Journal cursor is not retained in L")
  }

  private def runUntilStopped(runner: BootstrapRunner, stop: () => Boolean): Boolean = {
    import runner._
    var recovering       = true
    var releaseConfirmed = true
    while (!stop() && !Set(BootstrapPhase.Paused, BootstrapPhase.Canceled).contains(state.phase)) {
      try {
        healthy()
        if (canceled) cancelStep()
        else {
          if (recovering) {
            val current = state
            if (BootstrapStepContinuation.requiresBaselineReset(current, hasContinuation = false)) {
              resetBaselineAfterRestart(runner, current)
            }
            recovering = false
          }
          advanceRunPhase(runner)
        }
      } catch {
        case NonFatal(e) =>
          releaseConfirmed = releaseConfirmed && handleRunFailure(runner, e, () => recovering = true)
      }
    }
    releaseConfirmed
  }

  private[bootstrap] def resetBaselineAfterRestart(runner: BootstrapRunner, before: BootstrapProgress): Unit = {
    import runner._
    require(
      BootstrapStepContinuation.requiresBaselineReset(before, hasContinuation = false),
      "baseline reset requires a pre-F scan without replay progress")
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

  private def advanceRunPhase(runner: BootstrapRunner): Unit = {
    import runner._
    state.phase match {
      case BootstrapPhase.Scanning =>
        scanStep()
      case BootstrapPhase.Replaying =>
        if (!replay(tail = false)) {
          val fSeq = activationFence(state.fence, logStore.subscription(id).get).sequence.get
          update(_.copy(phase = BootstrapPhase.Activating, deltaAfter = fSeq))
        }
        ()
      case BootstrapPhase.Activating =>
        val proof = audit()
        emit("BEFORE_ACTIVATE", "proof" -> proof.parseJson)
        if (!canceled) {
          target.activate(proof)
          emit("ACTIVATION_T", "proof" -> proof.parseJson)
          if (!canceled) {
            val accepted = update(_.copy(phase = BootstrapPhase.Streaming))
            if (accepted.phase == BootstrapPhase.Streaming) emit(BootstrapPhase.Streaming, "proof" -> proof.parseJson)
          }
        }
      case BootstrapPhase.Streaming =>
        if (!replay(tail = true)) Thread.sleep(50)
      case other =>
        throw new IllegalArgumentException("unexpected bootstrap phase: " + other)
    }
  }

  private def handleRunFailure(runner: BootstrapRunner, error: Throwable, markRecovering: () => Unit): Boolean = {
    import runner._
    val failure = ExecutionFailure.from(error, "bootstrap")
    emit("FAILURE", "code" -> JsString(failure.code), "error" -> JsString(error.toString))
    if (canceled && failure.releaseConfirmed && capture.failure.isEmpty) {
      cancelStep()
    } else if (failure.releaseConfirmed && ExecutionFailure.Retryable(failure.code) && capture.failure.isEmpty) {
      recover(failure.code)
      markRecovering()
    } else {
      update(_.copy(phase = BootstrapPhase.Paused, failure = Some(failure.code)))
    }
    failure.releaseConfirmed
  }

  private def handleRunPreparationFailure(runner: BootstrapRunner, error: Throwable): Boolean = {
    import runner._
    val failure = ExecutionFailure.from(error, "bootstrap-prepare")
    emit("FAILURE", "code" -> JsString(failure.code), "error" -> JsString(error.toString))
    update(_.copy(phase = BootstrapPhase.Paused, failure = Some(failure.code)))
    failure.releaseConfirmed
  }

  private[bootstrap] def setMySqlLeaseWaitTimeout(conn: Connection, seconds: Int): Unit =
    try {
      val prod = Option(conn.getMetaData.getDatabaseProductName).getOrElse("").toLowerCase(Locale.ROOT)
      if (prod.contains("mysql")) {
        val st = conn.createStatement()
        try st.execute(s"SET SESSION wait_timeout = $seconds")
        finally st.close()
      }
    } catch { case NonFatal(_) => () } // swallowed: best-effort session tuning; the lease still works with the server default

  private def startLeaseKeepalive(conn: Connection): () => Unit = {
    val stopped = new AtomicBoolean(false)
    val t = new Thread(
      () => {
        while (!stopped.get()) {
          try {
            Thread.sleep(15000L)
            if (!stopped.get()) {
              conn.synchronized {
                if (!stopped.get() && !conn.isClosed) {
                  val st = conn.createStatement()
                  try {
                    st.setQueryTimeout(5)
                    val rs = st.executeQuery("SELECT 1")
                    try rs.next()
                    finally rs.close()
                  } finally st.close()
                }
              }
            }
          } catch {
            case _: InterruptedException => stopped.set(true)
            case NonFatal(_)             => ()
          }
        }
      },
      "cdc-bootstrap-lease-keepalive"
    )
    t.setDaemon(true)
    t.start()
    () => {
      if (stopped.compareAndSet(false, true)) {
        t.interrupt()
      }
    }
  }

  // Own the permit and connection until the snapshot completes, including partial acquisition failures.
  private[bootstrap] final class AsyncLease(
      admission: BootstrapAdmission,
      active: AtomicBoolean,
      open: () => Connection,
      lockName: String,
      markUnknown: () => Unit) {
    private val jdbc = new BootstrapJdbc(open, 1)
    private var reserved = false
    private var conn: Connection = _
    private var locked = false
    private var stopKeepalive: () => Unit = () => ()

    def acquire[A](prepare: => A): A = {
      require(active.compareAndSet(false, true), "concurrent bootstrap step unsupported")
      try {
        admission.reserveRun()
        reserved = true
        conn = open()
        setMySqlLeaseWaitTimeout(conn, 45)
        locked = lockQuery(conn)(jdbc.query(conn, "SELECT GET_LOCK(?, 2) AS acquired", lockName).head("acquired"))
        require(locked, "bootstrap already running")
        val result = prepare
        stopKeepalive = startLeaseKeepalive(conn)
        result
      } catch {
        case error: Throwable =>
          try close(ExecutionFailure.from(error, "bootstrap-step-prepare").releaseConfirmed)
          catch {
            case NonFatal(cleanup) =>
              cleanup.addSuppressed(error)
              throw cleanup
          }
          throw error
      }
    }

    def close(release: Boolean): Unit = {
      var confirmed = false
      try {
        if (conn != null) conn.synchronized {
          try {
            stopKeepalive()
            if (locked) unlock(jdbc, conn, lockName)
          } finally {
            try setMySqlLeaseWaitTimeout(conn, 28800)
            finally conn.close()
          }
        }
        confirmed = release
      } catch {
        case NonFatal(error) =>
          throw new CdcExecutionException(
            ExecutionFailure(ExecutionFailure.ReleaseUnknown, "bootstrap-step-lease", releaseConfirmed = false),
            error)
      } finally {
        if (!confirmed) markUnknown()
        else if (reserved) admission.releaseRun()
        active.set(false)
      }
    }
  }

  /**
   * Non-blocking `stepAsync` coordinator that evaluates state strictly on `ec` (zero caller-thread
   * `Await.result`) and serializes fast-parallel snapshot execution under `stepActive` + `synchronized`
   * lease release.
   */
  def stepAsync(
      runner: BootstrapRunner,
      stop: () => Boolean,
      continuation: Option[BootstrapProgress]
    )(implicit ec: ExecutionContext): Future[BootstrapStepResult] = {
    import runner._
    Future(blocking {
      val cur = runner.synchronized(state)
      val canRunAsyncFastScan = runner.synchronized {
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
      }
      (cur, canRunAsyncFastScan)
    })(ec).flatMap {
      case (_, false) =>
        Future(blocking(runner.step(stop, continuation)))(ec)
      case (cur, true) =>
        Future(blocking {
          val lockName = "bootstrap-" + MySQLCdcGroup.hash(logStore.captureId + "|" + id).take(40)
          val lease = new AsyncLease(admission, stepActive, leaseOpen, lockName, () => stepReleaseUnknown = true)
          val scanStartState = lease.acquire {
            runner.synchronized {
              registerRetention(cur)
              prepareStep(continuation)
              state
            }
          }
          (lease, scanStartState)
        })(ec).flatMap { case (lease, scanStartState) =>
          val snapFut =
            try {
              BootstrapSnapshotStrategy.executeFastParallelAsync(
                runner = runner,
                current = scanStartState,
                synchronizeUpdate = true
              )(ec)
            } catch {
              case NonFatal(syncErr) => Future.failed(syncErr)
            }

          snapFut.transform { outcome =>
            blocking {
              runner.synchronized {
                var release = true
                try {
                  outcome match {
                    case scala.util.Success(_) => ()
                    case scala.util.Failure(e) if NonFatal(e) =>
                      val failure = ExecutionFailure.from(e, "bootstrap-step")
                      release = failure.releaseConfirmed
                      emit("FAILURE", "code" -> JsString(failure.code), "error" -> JsString(e.toString))
                      stepAudit = None
                      if (failure.releaseConfirmed && ExecutionFailure.Retryable(
                          failure.code) && capture.failure.isEmpty) {
                        recover(failure.code)
                        stepRestoring = true
                      } else {
                        update(_.copy(phase = BootstrapPhase.Paused, failure = Some(failure.code)))
                      }
                    case scala.util.Failure(fatal) =>
                      throw fatal
                  }
                } finally lease.close(release)
                val accepted = state
                stepLastObserved = Some(accepted)
                if (release) stepLastClean = Some(accepted)
                scala.util.Success(
                  BootstrapStepResult(accepted, didWork = true, release, 0, validationComplete = !stepRestoring)
                )
              }
            }
          }(ec)
        }(ec)
    }(ec)
  }
}
