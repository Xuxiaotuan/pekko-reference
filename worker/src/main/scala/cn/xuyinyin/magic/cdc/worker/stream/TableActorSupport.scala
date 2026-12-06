package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.model.TablePhase

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.cluster.typed.Cluster

import scala.concurrent.duration.FiniteDuration
import scala.util.Try
import scala.util.control.NonFatal

/** Re-exports `TablePushProtocol` wire types and constructors for ergonomic callers on [[TableActor]]. */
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
}

/**
 * Immutable telemetry value class and inspection DTO builder extracted from [[TableActor]]
 * so `TableActor` remains a concise, pure state-transition specification.
 */
private[stream] object TableActorSupport {

  /** Immutable per-incarnation telemetry & retry state threaded across pure Behavior transitions. */
  final case class ActorTelemetry(
      createdAtMs: Long,
      lastActivityAtMs: Long,
      retryAttempt: Int = 0,
      messagesProcessed: Long = 0L,
      arteryPushBatches: Long = 0L,
      arteryCompressedBytes: Long = 0L,
      pushedGroupsOffered: Long = 0L,
      lastDiagnostic: Option[String] = None) {

    def onMessage(nowMs: Long = System.currentTimeMillis()): ActorTelemetry =
      copy(messagesProcessed = messagesProcessed + 1L, lastActivityAtMs = nowMs)

    def onGroupsPushed(groupCount: Int, compressedBytes: Long = 0L, isArteryBatch: Boolean = false): ActorTelemetry = {
      val now = System.currentTimeMillis()
      copy(
        messagesProcessed = messagesProcessed + 1L,
        lastActivityAtMs = now,
        arteryPushBatches = arteryPushBatches + (if (isArteryBatch) 1L else 0L),
        arteryCompressedBytes = arteryCompressedBytes + compressedBytes,
        pushedGroupsOffered = pushedGroupsOffered + groupCount.toLong
      )
    }

    def clearFailure: ActorTelemetry =
      copy(retryAttempt = 0, lastDiagnostic = None, lastActivityAtMs = System.currentTimeMillis())

    def withRetry(nextAttempt: Int, diag: String): ActorTelemetry =
      copy(retryAttempt = nextAttempt, lastDiagnostic = Some(diag.take(512)))

    def withDiagnostic(diag: String): ActorTelemetry =
      copy(lastDiagnostic = Some(diag.take(512)))
  }

  def buildInspection(
      entitySelf: ActorRef[TablePushProtocol.Command],
      context: ActorContext[_],
      behaviorState: String,
      tel: ActorTelemetry,
      idlePassivateAfter: Option[FiniteDuration],
      maxTransientRetries: Int,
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
      passivateIdleAfterMs = idlePassivateAfter.map(_.toMillis).getOrElse(0L),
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
      maxTransientRetries = maxTransientRetries,
      lastDiagnostic = diagOverride.orElse(tel.lastDiagnostic),
      childActors = children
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
      idlePassivateAfter: Option[FiniteDuration],
      maxTransientRetries: Int): Boolean = cmd match {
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
    case TablePushProtocol.Resume(replyTo) =>
      replyTo ! TablePushProtocol.Failed(s"table graph is $busyLabel")
      false
    case TablePushProtocol.Status(replyTo) =>
      replyTo ! TablePushProtocol.Running(false)
      false
    case TablePushProtocol.GetPhase(replyTo) =>
      replyTo ! TablePushProtocol.PhaseReply(phase, reason)
      false
    case TablePushProtocol.InspectActor(replyTo) =>
      replyTo ! buildInspection(
        entitySelf,
        context,
        s"Transitional($busyLabel)",
        tel,
        idlePassivateAfter,
        maxTransientRetries,
        None,
        reason)
      false
    case TablePushProtocol.Passivate =>
      true
    case TablePushProtocol.PushCapturedGroups(_, _) | TablePushProtocol.PushCompressedBatch(_) |
        TablePushProtocol.WakeStart(_) | TablePushProtocol.RemotePause(_) | TablePushProtocol.RemoteResume(_) |
        TablePushProtocol.RemoteStop(_) =>
      false
  }
}
