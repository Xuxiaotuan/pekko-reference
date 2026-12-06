package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.config.BootstrapPhase
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.{ExecutionFailure, MySQLCdcGroup}

import spray.json._

import java.util.UUID
import scala.util.control.NonFatal

/**
 * Standalone blocking run-loop coordinator (`B -> Snapshot -> F -> Replay -> Audit -> STREAMING`)
 * extracted from [[BootstrapRunner]] to keep `BootstrapRunner` focused on incremental `step` / `stepAsync`
 * execution while preserving full standalone admission & test compatibility.
 */
private[bootstrap] object BootstrapRunLoop {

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
            leaseJdbc.query(connection, "SELECT GET_LOCK(?, 0) AS acquired", lockName).head("acquired") == "1"
          require(acquired, "bootstrap already running")
          try {
            if (prepareRun(runner, stop)) release = release && runUntilStopped(runner, stop)
          } catch {
            case NonFatal(e) => release = handleRunPreparationFailure(runner, e)
          } finally {
            require(
              leaseJdbc.query(connection, "SELECT RELEASE_LOCK(?) AS released", lockName).head("released") == "1",
              "bootstrap lease release unconfirmed")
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
    registerRetention(state)
    spool.initialize(boundDefinition, state.definition.nonEmpty)
    source.validate(Some(logStore.lineage))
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
        batch.rows.foreach(group => target.verifyGroup(group, batch.cursor.upperBound))
        after = entries.last.sequence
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
              resetBaselineAfterRestart(current)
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
}
