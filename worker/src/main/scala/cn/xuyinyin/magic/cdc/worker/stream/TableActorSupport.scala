package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.model.{ExecutionFailure, SwallowedFailures, TablePhase}

import org.apache.pekko.Done
import org.apache.pekko.actor.typed.{ActorRef, Behavior, BehaviorInterceptor, TypedActorContext}
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.cluster.typed.Cluster

import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.FiniteDuration
import scala.util.Try
import scala.util.control.NonFatal

/** Re-exports `TablePushProtocol` wire types, constructors, and `Policy` for ergonomic callers on [[TableActor]]. */
private[stream] trait TableActorProtocolAliases {
  type Command              = TablePushProtocol.Command
  type Start                = TablePushProtocol.Start
  type StartRecovered       = TablePushProtocol.StartRecovered
  type Stop                 = TablePushProtocol.Stop
  type Status               = TablePushProtocol.Status
  type GetPhase             = TablePushProtocol.GetPhase
  type Pause                = TablePushProtocol.Pause
  type Resume               = TablePushProtocol.Resume
  type PushCapturedGroups   = TablePushProtocol.PushCapturedGroups
  type PushCompressedBatch  = TablePushProtocol.PushCompressedBatch
  type WakeStart            = TablePushProtocol.WakeStart
  type RemotePause          = TablePushProtocol.RemotePause
  type RemoteResume         = TablePushProtocol.RemoteResume
  type RemoteStop           = TablePushProtocol.RemoteStop
  type InspectActor         = TablePushProtocol.InspectActor
  type Reply                = TablePushProtocol.Reply
  type Running              = TablePushProtocol.Running
  type PausedReply          = TablePushProtocol.PausedReply
  type Failed               = TablePushProtocol.Failed
  type PhaseReply           = TablePushProtocol.PhaseReply
  type ActorInspectionReply = TablePushProtocol.ActorInspectionReply
  type Policy               = TableActorSupport.TableActorPolicy

  val Start                = TablePushProtocol.Start
  val StartRecovered       = TablePushProtocol.StartRecovered
  val Stop                 = TablePushProtocol.Stop
  val Status               = TablePushProtocol.Status
  val GetPhase             = TablePushProtocol.GetPhase
  val Pause                = TablePushProtocol.Pause
  val Resume               = TablePushProtocol.Resume
  val PushCapturedGroups   = TablePushProtocol.PushCapturedGroups
  val Passivate            = TablePushProtocol.Passivate
  val PushCompressedBatch  = TablePushProtocol.PushCompressedBatch
  val WakeStart            = TablePushProtocol.WakeStart
  val RemotePause          = TablePushProtocol.RemotePause
  val RemoteResume         = TablePushProtocol.RemoteResume
  val RemoteStop           = TablePushProtocol.RemoteStop
  val InspectActor         = TablePushProtocol.InspectActor
  val Started              = TablePushProtocol.Started
  val Stopped              = TablePushProtocol.Stopped
  val Running              = TablePushProtocol.Running
  val PausedReply          = TablePushProtocol.PausedReply
  val Failed               = TablePushProtocol.Failed
  val PhaseReply           = TablePushProtocol.PhaseReply
  val ActorInspectionReply = TablePushProtocol.ActorInspectionReply
  val Policy               = TableActorSupport.TableActorPolicy
}

/**
 * Immutable lifecycle policy, per-incarnation telemetry state, failure classifier, and inspection
 * builder extracted from [[TableActor]] so `TableActor` remains a concise, pure state-transition FSM.
 */
private[stream] object TableActorSupport {

  /**
   * Cohesive lifecycle, passivation, auto-wake, and retry policy for a single [[TableActor]] entity.
   *
   * Consolidates optional hooks and retry budgets into one immutable value object rather than
   * threading 7 separate parameters across `TableActor`, `Kernel`, and `TableActorSupport`.
   */
  final case class TableActorPolicy(
      idlePassivateAfter: Option[FiniteDuration] = None,
      runSnapshot: Option[() => Future[Done]] = None,
      runCatchUp: Option[() => Future[Done]] = None,
      autoRecoverOnPush: Option[() => Future[Boolean]] = None,
      maxTransientRetries: Int = 8,
      onTransientRetry: (Int, String, String) => Unit = (_, _, _) => (),
      onPermanentPause: (String, String) => Unit = (_, _) => (),
      graphEc: Option[ExecutionContext] = None,
      requestHandoff: () => Unit = () => (),
      graphAsync: Option[() => Future[TableCdcGraph]] = None)

  /** Immutable per-incarnation telemetry and retry state threaded across pure `Behavior` transitions. */
  final case class ActorTelemetry(
      createdAtMs: Long,
      lastActivityAtMs: Long,
      lastDataAtMs: Long = 0L,
      retryAttempt: Int = 0,
      messagesProcessed: Long = 0L,
      arteryPushBatches: Long = 0L,
      arteryCompressedBytes: Long = 0L,
      pushedGroupsOffered: Long = 0L,
      lastDiagnostic: Option[String] = None,
      lastTraceparent: Option[String] = None) {

    def onMessage(nowMs: Long = System.currentTimeMillis()): ActorTelemetry =
      copy(messagesProcessed = messagesProcessed + 1L, lastActivityAtMs = nowMs)

    def touchData(nowMs: Long = System.currentTimeMillis()): ActorTelemetry =
      copy(lastActivityAtMs = nowMs, lastDataAtMs = nowMs)

    def onGroupsPushed(
        groupCount: Int,
        compressedBytes: Long = 0L,
        isArteryBatch: Boolean = false,
        traceparentOpt: Option[String] = None): ActorTelemetry = {
      val now = System.currentTimeMillis()
      copy(
        messagesProcessed = messagesProcessed + 1L,
        lastActivityAtMs = now,
        lastDataAtMs = now,
        arteryPushBatches = arteryPushBatches + (if (isArteryBatch) 1L else 0L),
        arteryCompressedBytes = arteryCompressedBytes + compressedBytes,
        pushedGroupsOffered = pushedGroupsOffered + groupCount.toLong,
        lastTraceparent = traceparentOpt.orElse(lastTraceparent)
      )
    }

    def clearFailure: ActorTelemetry = {
      val now = System.currentTimeMillis()
      copy(retryAttempt = 0, lastDiagnostic = None, lastActivityAtMs = now, lastDataAtMs = now)
    }

    def withRetry(nextAttempt: Int, diag: String): ActorTelemetry =
      copy(retryAttempt = nextAttempt, lastDiagnostic = Some(diag.take(512)))

    def withDiagnostic(diag: String): ActorTelemetry =
      copy(lastDiagnostic = Some(diag.take(512)))
  }

  def errorSummary(err: Throwable): String =
    Option(err.getMessage).filter(_.nonEmpty).getOrElse(err.toString)

  def commandInterceptor[M](wrap: TablePushProtocol.Command => M): BehaviorInterceptor[TablePushProtocol.Command, M] =
    new BehaviorInterceptor[TablePushProtocol.Command, M] {
      override def aroundReceive(
          ctx: TypedActorContext[TablePushProtocol.Command],
          msg: TablePushProtocol.Command,
          target: BehaviorInterceptor.ReceiveTarget[M]): Behavior[M] =
        target(ctx, wrap(msg))
    }

  sealed trait FailureDecision
  final case class ScheduleRetry(nextAttempt: Int, backoffSec: Long, code: String, reason: String)
      extends FailureDecision
  final case class PermanentPause(finalCode: String, reason: String) extends FailureDecision

  /**
   * Classifies a stream/bootstrap exception into either bounded exponential backoff (`ScheduleRetry`,
   * e.g., `SQLState 08S01` `commit_outcome_unknown` or deadlocks) or fail-closed isolation (`PermanentPause`,
   * e.g., incompatible Online DDL or exhausted retry budget), isolating blast radius strictly to this table.
   */
  def classifyFailure(
      error: Throwable,
      stage: String,
      retryAttempt: Int,
      context: ActorContext[_],
      policy: TableActorPolicy): FailureDecision = {
    val structured = ExecutionFailure.from(error, stage)
    val summary    = errorSummary(error)
    val reason     = structured.detail.getOrElse(summary)
    val code       = structured.code
    val waitingForAdmission = code == ExecutionFailure.AdmissionBusy && structured.releaseConfirmed
    val retryable = ExecutionFailure.Retryable(code) &&
      (code != ExecutionFailure.AdmissionBusy || structured.releaseConfirmed)
    if (waitingForAdmission || (retryable && retryAttempt < policy.maxTransientRetries)) {
      val nextAttempt = if (waitingForAdmission) retryAttempt else retryAttempt + 1
      val backoffSec  = if (waitingForAdmission) 1L else math.min(30L, 1L << math.min(nextAttempt - 1, 5))
      if (waitingForAdmission) {
        context.log.debug("TableActor waiting for admission: {}", reason.take(240))
      } else {
        context.log.warn(
          "TableActor scheduling transient self-heal retry={}/{} in {}s code={} reason={}",
          Int.box(nextAttempt),
          Int.box(policy.maxTransientRetries),
          Long.box(backoffSec),
          code,
          reason.take(240))
        SwallowedFailures.run(
          "worker.table-actor.record-transient-retry",
          "the durable retry counter and RETRYING phase are not updated, so the attempt count restarts on the next replica"
        )(policy.onTransientRetry(nextAttempt, code, reason))(context.log)
      }
      ScheduleRetry(nextAttempt, backoffSec, code, reason)
    } else {
      val finalCode = if (retryable && retryAttempt >= policy.maxTransientRetries) ExecutionFailure.BudgetExhausted
      else code
      SwallowedFailures.run(
        "worker.table-actor.record-permanent-pause",
        "the durable row still says STREAMING while this actor is parked, so an operator sees a healthy table that will never apply another row"
      )(policy.onPermanentPause(finalCode, reason))(context.log)
      PermanentPause(finalCode, reason)
    }
  }

  def buildInspection(
      entitySelf: ActorRef[TablePushProtocol.Command],
      context: ActorContext[_],
      behaviorState: String,
      tel: ActorTelemetry,
      policy: TableActorPolicy,
      materializedOpt: Option[TableGraphMaterialized],
      diagOverride: Option[String] = None): TablePushProtocol.ActorInspectionReply = {
    val st = materializedOpt.map(_.runtimeStats()).getOrElse(TableStreamRuntimeStats())
    val fullPath =
      try {
        val addr = Cluster(context.system).selfMember.address
        entitySelf.path.toSerializationFormatWithAddress(addr)
      } catch {
        case NonFatal(_) => entitySelf.path.toString
      }
    val selfSer = entitySelf.path.toSerializationFormat
    val parsedUid = selfSer.lastIndexOf('#') match {
      case idx if idx >= 0 => Try(selfSer.substring(idx + 1).toLong).getOrElse(0L)
      case _               => 0L
    }
    val children = context.children.map { c =>
      val cs = c.path.toSerializationFormat
      val suffix = cs.lastIndexOf('#') match {
        case idx if idx >= 0 => cs.substring(idx)
        case _               => ""
      }
      s"${c.path.name}$suffix"
    }.toVector

    TablePushProtocol.ActorInspectionReply(
      actorPath = fullPath,
      actorUid = parsedUid,
      behaviorState = behaviorState,
      dispatcherId = "pekko.actor.default-dispatcher",
      createdAtMs = tel.createdAtMs,
      lastActivityAtMs = tel.lastActivityAtMs,
      passivateIdleAfterMs = policy.idlePassivateAfter.map(_.toMillis).getOrElse(0L),
      messagesProcessed = tel.messagesProcessed,
      arteryPushBatches = tel.arteryPushBatches,
      arteryCompressedBytes = tel.arteryCompressedBytes,
      pushedGroupsOffered = tel.pushedGroupsOffered,
      batchesCommitted = st.batchesCommitted,
      groupsCommitted = st.groupsCommitted,
      coalescedJournalSaves = st.coalescedJournalSaves,
      lastBatchSeq = st.lastBatchSeq,
      lastCursorBound = st.lastCursorBound,
      lastCommitDurationMs = st.lastCommitDurationMs,
      lastCommitAtMs = st.lastCommitAtMs,
      retryAttempt = tel.retryAttempt,
      maxTransientRetries = policy.maxTransientRetries,
      lastDiagnostic = diagOverride.orElse(tel.lastDiagnostic),
      childActors = children,
      lastTraceparent = tel.lastTraceparent
    )
  }

  def replyTransitionalCommand(
      cmd: TablePushProtocol.Command,
      entitySelf: ActorRef[TablePushProtocol.Command],
      context: ActorContext[_],
      phase: TablePhase,
      reason: Option[String],
      busyLabel: String,
      tel: ActorTelemetry,
      policy: TableActorPolicy): Boolean = cmd match {
    case TablePushProtocol.Start(replyTo) =>
      replyTo ! TablePushProtocol.Failed(s"table graph is $busyLabel")
      false
    case TablePushProtocol.StartRecovered(replyTo) =>
      val detail =
        if (busyLabel == "recovering") "already recovering"
        else if (busyLabel == "stopping") "stopping"
        else busyLabel
      replyTo ! TablePushProtocol.Failed(s"table graph is $detail")
      false
    case TablePushProtocol.Stop(replyTo) =>
      val detail = if (busyLabel == "stopping") "already stopping" else busyLabel
      replyTo ! TablePushProtocol.Failed(s"table graph is $detail")
      false
    case TablePushProtocol.Pause(_, replyTo) =>
      replyTo ! TablePushProtocol.Failed(s"table graph is $busyLabel")
      false
    case TablePushProtocol.Resume(replyTo, _) =>
      replyTo ! TablePushProtocol.Failed(s"table graph is $busyLabel")
      false
    case TablePushProtocol.Status(replyTo) =>
      replyTo ! TablePushProtocol.Running(false)
      false
    case TablePushProtocol.GetPhase(replyTo) =>
      replyTo ! TablePushProtocol.PhaseReply(phase, reason)
      false
    case TablePushProtocol.InspectActor(replyTo) =>
      replyTo ! buildInspection(entitySelf, context, s"Transitional($busyLabel)", tel, policy, None, reason)
      false
    case TablePushProtocol.Passivate =>
      true
    case TablePushProtocol.PushCapturedGroups(_, _) | TablePushProtocol.PushCompressedBatch(_) |
        TablePushProtocol.WakeStart(_) | TablePushProtocol.RemotePause(_) | TablePushProtocol.RemoteResume(_) |
        TablePushProtocol.RemoteStop(_) =>
      false
  }
}
