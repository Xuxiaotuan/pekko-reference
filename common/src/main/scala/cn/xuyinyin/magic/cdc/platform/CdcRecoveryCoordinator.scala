package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap.{BootstrapJournal, BootstrapJournalAccess}
import cn.xuyinyin.magic.cdc.guardian.SnapshotGuardianWire
import cn.xuyinyin.magic.cdc.recovery.{CdcExecutionException, ExecutionFailure}
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}

import java.sql.Connection
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration._
import scala.util.control.NonFatal

/**
 * Coordinates source-fence v2 recovery sessions and v1 pending-B permit transitions
 * before a table session executes its bounded step.
 */
private[platform] final class CdcRecoveryCoordinator(
    system: ActorSystem[_],
    recoveryStore: Option[CdcTaskStore],
    freshAttest: Option[(SnapshotGuardianWire.WorkerAttestationContext, String) => SnapshotGuardianWire.VerifiedWorkerAttestation],
    wrapSource: (String, Connection) => Connection,
    captures: CdcCaptureRegistry) {

  private val logger                                                     = org.slf4j.LoggerFactory.getLogger(getClass)
  implicit private val actorEc: ExecutionContext                         = system.executionContext
  implicit private val scheduler: org.apache.pekko.actor.typed.Scheduler = system.scheduler

  def prepareSession(
      captureSettings: CdcCaptureSettings,
      task: CdcTaskRequest,
      id: String,
      cancel: Boolean,
      journal: ActorRef[BootstrapJournal.Command]): Unit = {
    val access = new BootstrapJournalAccess(journal)
    if (cancel && captureSettings.sourceFenceV2 && Await.result(access.read(), 10.seconds).phase == "RECOVERY_PENDING")
      throw new CdcPlatformException("SOURCE_FENCE_V2_CANCEL_PENDING")

    if (!cancel && captureSettings.sourceFenceV2)
      runSourceFenceV2Recovery(captureSettings, task, id, access)

    if (!cancel && !captureSettings.sourceFenceV2)
      resumePendingBPermits(task, id, access)
  }

  private def runSourceFenceV2Recovery(
      captureSettings: CdcCaptureSettings,
      task: CdcTaskRequest,
      id: String,
      access: BootstrapJournalAccess): Unit = {
    val stateStore = recoveryStore.getOrElse(throw new CdcPlatformException("SOURCE_FENCE_V2_UNAVAILABLE"))
    stateStore.claimedFencePermit(task.captureId, id) match {
      case Some((permit, binding, manifestDigest)) =>
        val attestation = freshAttest.getOrElse(throw new CdcPlatformException("SOURCE_FENCE_V2_UNAVAILABLE"))
        val paused      = captures.isRecoveryOnly(task.captureId)
        val outcome = new CdcFenceRecoverySession(captureSettings, stateStore, system, access, attestation, wrapSource).run(
          permit,
          binding,
          manifestDigest,
          paused)
        logger.info("CDC recovery session task={} permit={} ready={} paused={} gate={}", id, permit, outcome.ready, paused, outcome.readerGate.nonEmpty)
        if (!outcome.ready) {
          if (paused) {
            val gate = outcome.readerGate.getOrElse(throw new IllegalStateException("reader recovery gate missing"))
            captures.startWithRecoveryGate(task.captureId, gate)
          }
          throw new CdcKernelDeferred
        }
      // The source release and Journal receipt are now durable. The
      // graph tail starts from the same Journal deltaAfter, so no second
      // source transaction or guessed D boundary is introduced here.
      case None =>
        require(Await.result(access.read(), 10.seconds).phase != "RECOVERY_PENDING", "pending Journal without v2 permit")
    }
  }

  private def resumePendingBPermits(task: CdcTaskRequest, id: String, access: BootstrapJournalAccess): Unit = {
    recoveryStore.flatMap(_.pendingBPermit(task.captureId, id)).filterNot(_.consumed).foreach { p =>
      def uncertain(stage: String, e: Throwable) =
        new CdcExecutionException(ExecutionFailure(ExecutionFailure.ReleaseUnknown, stage, releaseConfirmed = false), e)

      val previous =
        try Await.result(access.read(), 10.seconds)
        catch { case NonFatal(e) => throw uncertain("pending-b-journal-read", e) }

      val resumed = if (previous.phase == "PAUSED" || (previous.phase == "QUEUED" && !previous.recoveryPermit.contains(p.id))) {
        val outcome =
          try Await.result(access.resumePendingB(previous.revision, previous.executionId, previous.definition, p.id), 10.seconds)
          catch {
            case NonFatal(error) =>
              val readback =
                try Some(Await.result(access.read(), 10.seconds))
                catch { case NonFatal(_) => None }
              if (readback.exists(s =>
                  s.revision == previous.revision + 1 && s.phase == "QUEUED" && s.executionId == previous.executionId &&
                    s.definition == previous.definition && s.failure.isEmpty && s.recoveryPermit.contains(p.id))) "ACCEPTED"
              else throw uncertain("pending-b-journal-result", error)
          }
        outcome match {
          case "ACCEPTED" => true
          case "REJECTED" => false
          case _          => throw uncertain("pending-b-permit-validation", new IllegalStateException("pending B permit validation result unknown"))
        }
      } else
        previous.phase == "QUEUED" && previous.recoveryPermit.contains(p.id) && previous.executionId.nonEmpty && previous.definition.nonEmpty &&
        !previous.planned && previous.window.isEmpty && previous.index == 0 && !previous.cancelRequested

      if (!resumed) {
        val rejected =
          try recoveryStore.get.rejectBPermit(p.id, id)
          catch {
            case NonFatal(error) =>
              val failure = ExecutionFailure.from(error, "pending-b-rejection")
              val readback =
                if (failure.code == ExecutionFailure.CommitUnknown && failure.releaseConfirmed)
                  try recoveryStore.get.rejectedBPermit(p.id, id)
                  catch { case NonFatal(_) => false }
                else false
              if (readback) true else throw uncertain("pending-b-rejection-result", error)
          }
        if (!rejected) throw uncertain("pending-b-rejection", new IllegalStateException("pending B rejection not persisted"))
        throw new CdcExecutionException(
          ExecutionFailure("checkpoint_rejected", "pending-b-journal"),
          new IllegalStateException("pending B Journal transition rejected"))
      }

      val consumed =
        try recoveryStore.get.consumeBPermit(p.id, id)
        catch {
          case NonFatal(error) =>
            val failure = ExecutionFailure.from(error, "pending-b-permit")
            val readback =
              if (failure.code == ExecutionFailure.CommitUnknown && failure.releaseConfirmed)
                try recoveryStore.get.consumedBPermit(p.id, id)
                catch { case NonFatal(_) => false }
              else false
            if (readback) true else throw uncertain("pending-b-permit-result", error)
        }
      if (!consumed) throw uncertain("pending-b-permit", new IllegalStateException("pending B permit consumption rejected"))
    }
  }
}
