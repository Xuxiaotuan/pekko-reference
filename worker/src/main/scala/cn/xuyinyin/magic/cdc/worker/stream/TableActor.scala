package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.model.{ExecutionFailure, TablePhase}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec

import org.apache.pekko.Done
import org.apache.pekko.actor.typed._
import org.apache.pekko.actor.typed.scaladsl.{ActorContext, Behaviors, StashBuffer, TimerScheduler}
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.cluster.typed.Cluster

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

/**
 * Pure functional, exhaustively `sealed` Pekko Typed Actor owning one table's lifecycle.
 *
 * Design invariants:
 *   - **Zero blocking IO**: contains zero `java.sql.Connection` or `Await.result` calls; all snapshot,
 *     catch-up, recovery, and shutdown operations run asynchronously via `context.pipeToSelf`.
 *   - **Zero mutable Actor state (`var`)**: runtime counters, retry budget, and diagnostics are carried
 *     immutably inside [[TableActor.ActorTelemetry]] across pure `Behavior` transitions.
 *   - **100% `sealed` exhaustivity**: external `TablePushProtocol.Command` wire messages are bridged into
 *     the actor-private `sealed trait InternalMsg` via a zero-overhead `BehaviorInterceptor` (spawning zero
 *     extra child actors while preserving `ClusterSharding.Passivate(entityRef)` identity).
 *   - **Typed failure preservation**: `Throwable` causes (including `CdcExecutionException(failure)`) flow
 *     directly into `ExecutionFailure.from(error, stage)` without premature flattening to `String`.
 */
object TableActor {

  // Re-export wire protocol types & constructors for ergonomic callers within `worker`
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

  /** Immutable per-incarnation telemetry & retry state threaded across pure Behavior transitions. */
  final private case class ActorTelemetry(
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

  /** Exhaustively sealed private message algebra combining external wire commands and async completions. */
  sealed private trait InternalMsg
  final private case class External(cmd: Command) extends InternalMsg
  final private case class RecoveryStarted(materialized: TableGraphMaterialized, replyTo: ActorRef[Reply])
      extends InternalMsg
  final private case class RecoveryFailed(replyTo: ActorRef[Reply], error: Throwable)          extends InternalMsg
  final private case class StreamCompleted(result: Either[Throwable, Done])                    extends InternalMsg
  final private case class StopCompleted(replyTo: Option[ActorRef[Reply]], terminate: Boolean) extends InternalMsg
  final private case class PauseDrainCompleted(reason: String, replyTo: ActorRef[Reply])       extends InternalMsg
  final private case class PhaseAdvanced(next: TablePhase, replyTo: Option[ActorRef[Reply]])   extends InternalMsg
  final private case class PhaseFailed(error: Throwable, stage: String, replyTo: Option[ActorRef[Reply]])
      extends InternalMsg
  final private case class AutoRetryTick(wasStreaming: Boolean) extends InternalMsg
  private case object IdleTimeout                               extends InternalMsg

  private case object IdleTimerKey
  private case object AutoRetryTimerKey

  private val wireInterceptor: BehaviorInterceptor[Command, InternalMsg] =
    new BehaviorInterceptor[Command, InternalMsg] {
      override def aroundReceive(
          ctx: TypedActorContext[Command],
          msg: Command,
          target: BehaviorInterceptor.ReceiveTarget[InternalMsg]): Behavior[InternalMsg] =
        target(ctx, External(msg))
    }

  def apply(graph: () => TableCdcGraph): Behavior[Command] =
    Behaviors.setup[Command] { outerCtx =>
      Behaviors.intercept(() => wireInterceptor)(
        Behaviors.withStash[InternalMsg](256) { stash =>
          Behaviors.setup[InternalMsg] { context =>
            Behaviors.withTimers { timers =>
              val now = System.currentTimeMillis()
              new Kernel(
                entitySelf = outerCtx.self,
                context = context,
                timers = timers,
                stash = stash,
                graph = graph,
                runSnapshot = None,
                runCatchUp = None,
                shard = None,
                idlePassivateAfter = None
              ).idle(ActorTelemetry(createdAtMs = now, lastActivityAtMs = now))
            }
          }
        }
      )
    }

  def sharded(
      tableId: String,
      shard: ActorRef[ClusterSharding.ShardCommand],
      graph: () => TableCdcGraph,
      idlePassivateAfter: Option[FiniteDuration] = None,
      runSnapshot: Option[() => Future[Done]] = None,
      runCatchUp: Option[() => Future[Done]] = None,
      maxTransientRetries: Int = 8,
      onTransientRetry: (Int, String, String) => Unit = (_, _, _) => (),
      onPermanentPause: (String, String) => Unit = (_, _) => ()): Behavior[Command] =
    Behaviors.setup[Command] { outerCtx =>
      Behaviors.intercept(() => wireInterceptor)(
        Behaviors.withStash[InternalMsg](256) { stash =>
          Behaviors.setup[InternalMsg] { context =>
            Behaviors.withTimers { timers =>
              context.log.debug("Starting sharded TableActor entity tableId={}", tableId)
              val now = System.currentTimeMillis()
              new Kernel(
                entitySelf = outerCtx.self,
                context = context,
                timers = timers,
                stash = stash,
                graph = graph,
                runSnapshot = runSnapshot,
                runCatchUp = runCatchUp,
                shard = Some(shard),
                idlePassivateAfter = idlePassivateAfter,
                maxTransientRetries = maxTransientRetries,
                onTransientRetry = onTransientRetry,
                onPermanentPause = onPermanentPause
              ).idle(ActorTelemetry(createdAtMs = now, lastActivityAtMs = now))
            }
          }
        }
      )
    }

  /** Stateless transition kernel capturing immutable configuration dependencies only (zero `var` fields). */
  final private class Kernel(
      entitySelf: ActorRef[Command],
      context: ActorContext[InternalMsg],
      timers: TimerScheduler[InternalMsg],
      stash: StashBuffer[InternalMsg],
      graph: () => TableCdcGraph,
      runSnapshot: Option[() => Future[Done]],
      runCatchUp: Option[() => Future[Done]],
      shard: Option[ActorRef[ClusterSharding.ShardCommand]],
      idlePassivateAfter: Option[FiniteDuration],
      maxTransientRetries: Int = 0,
      onTransientRetry: (Int, String, String) => Unit = (_, _, _) => (),
      onPermanentPause: (String, String) => Unit = (_, _) => ()) {

    private val ignoreReply: ActorRef[Reply] = context.system.ignoreRef[Reply]

    private def errorSummary(err: Throwable): String =
      Option(err.getMessage).filter(_.nonEmpty).getOrElse(err.toString)

    private def scheduleIdlePassivation(): Unit =
      idlePassivateAfter.foreach(d => timers.startSingleTimer(IdleTimerKey, IdleTimeout, d))

    private def cancelIdlePassivation(): Unit =
      timers.cancel(IdleTimerKey)

    private def watchCompletion(materialized: TableGraphMaterialized): Unit =
      context.pipeToSelf(materialized.completion) {
        case Success(done)  => StreamCompleted(Right(done))
        case Failure(error) => StreamCompleted(Left(error))
      }

    private def buildInspection(
        behaviorState: String,
        tel: ActorTelemetry,
        materializedOpt: Option[TableGraphMaterialized],
        diagOverride: Option[String] = None): ActorInspectionReply = {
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

      ActorInspectionReply(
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

    private def handleFailureOrRetry(
        error: Throwable,
        stage: String,
        wasStreaming: Boolean,
        replyTo: Option[ActorRef[Reply]],
        tel: ActorTelemetry): Behavior[InternalMsg] = {
      val structured = ExecutionFailure.from(error, stage)
      val reason     = structured.detail.getOrElse(errorSummary(error))
      val code       = structured.code
      replyTo.foreach(_ ! Failed(reason))

      if (tel.retryAttempt < maxTransientRetries && ExecutionFailure.Retryable.contains(code)) {
        val nextAttempt = tel.retryAttempt + 1
        val backoffSec  = math.min(30L, 1L << math.min(nextAttempt - 1, 5))
        context.log.warn(
          "TableActor scheduling transient self-heal retry={}/{} in {}s code={} reason={}",
          Int.box(nextAttempt),
          Int.box(maxTransientRetries),
          Long.box(backoffSec),
          code,
          reason.take(240))
        try onTransientRetry(nextAttempt, code, reason)
        catch { case NonFatal(_) => () }
        timers.startSingleTimer(AutoRetryTimerKey, AutoRetryTick(wasStreaming), backoffSec.seconds)
        retrying(reason, tel.withRetry(nextAttempt, reason))
      } else {
        val finalCode =
          if (tel.retryAttempt >= maxTransientRetries && ExecutionFailure.Retryable.contains(code))
            ExecutionFailure.BudgetExhausted
          else code
        try onPermanentPause(finalCode, reason)
        catch { case NonFatal(_) => () }
        paused(reason, wasStreaming = wasStreaming, tel.withDiagnostic(reason))
      }
    }

    /** Exhaustive wire-command handler for transitional states (`initializing`, `catchingUp`, `recovering`, `stopping`). */
    private def transitionalWireFallback(
        cmd: Command,
        phase: TablePhase,
        reason: Option[String],
        busyLabel: String,
        tel: ActorTelemetry,
        allowPassivateStop: Boolean = true): Behavior[InternalMsg] = cmd match {
      case Start(replyTo) =>
        replyTo ! Failed(s"table graph is $busyLabel")
        Behaviors.same
      case StartRecovered(replyTo) =>
        val detail =
          if (busyLabel == "recovering") "already recovering"
          else if (busyLabel == "stopping") "stopping"
          else busyLabel
        replyTo ! Failed(s"table graph is $detail")
        Behaviors.same
      case Stop(replyTo) =>
        val detail = if (busyLabel == "stopping") "already stopping" else busyLabel
        replyTo ! Failed(s"table graph is $detail")
        Behaviors.same
      case Pause(_, replyTo) =>
        replyTo ! Failed(s"table graph is $busyLabel")
        Behaviors.same
      case Resume(replyTo) =>
        replyTo ! Failed(s"table graph is $busyLabel")
        Behaviors.same
      case Status(replyTo) =>
        replyTo ! Running(false)
        Behaviors.same
      case GetPhase(replyTo) =>
        replyTo ! PhaseReply(phase, reason)
        Behaviors.same
      case InspectActor(replyTo) =>
        replyTo ! buildInspection(s"Transitional($busyLabel)", tel, None, reason)
        Behaviors.same
      case Passivate =>
        if (allowPassivateStop) Behaviors.stopped else Behaviors.same
      case PushCapturedGroups(_, _) | PushCompressedBatch(_) | WakeStart(_) | RemotePause(_) | RemoteResume(_) |
          RemoteStop(_) =>
        Behaviors.same
    }

    def idle(tel: ActorTelemetry): Behavior[InternalMsg] = {
      scheduleIdlePassivation()
      Behaviors.receiveMessage {
        case External(cmd) =>
          val nextTel = tel.onMessage()
          cmd match {
            case Start(replyTo) =>
              cancelIdlePassivation()
              runSnapshot.fold(materializeDirect(replyTo, nextTel))(fn => startSnapshot(fn, Some(replyTo), nextTel))

            case StartRecovered(replyTo) =>
              cancelIdlePassivation()
              startRecovery(replyTo, nextTel, fallbackToIdleOnSyncThrow = true)

            case Resume(replyTo) =>
              entitySelf ! Start(replyTo)
              idle(nextTel)

            case Pause(reason, replyTo) =>
              cancelIdlePassivation()
              replyTo ! PausedReply(reason)
              paused(reason, wasStreaming = false, nextTel.withDiagnostic(reason))

            case Stop(replyTo) =>
              cancelIdlePassivation()
              replyTo ! Stopped
              idle(nextTel)

            case WakeStart(_) =>
              entitySelf ! Start(ignoreReply)
              idle(nextTel)

            case RemotePause(reason) =>
              entitySelf ! Pause(reason, ignoreReply)
              idle(nextTel)

            case RemoteResume(_) =>
              entitySelf ! Resume(ignoreReply)
              idle(nextTel)

            case RemoteStop(_) =>
              entitySelf ! Stop(ignoreReply)
              idle(nextTel)

            case Status(replyTo) =>
              replyTo ! Running(false)
              idle(nextTel)

            case GetPhase(replyTo) =>
              replyTo ! PhaseReply(TablePhase.Idle, None)
              idle(nextTel)

            case InspectActor(replyTo) =>
              replyTo ! buildInspection("Idle", nextTel, None)
              idle(nextTel)

            case Passivate =>
              cancelIdlePassivation()
              Behaviors.stopped

            case PushCapturedGroups(_, _) | PushCompressedBatch(_) =>
              idle(nextTel)
          }

        case IdleTimeout =>
          shard.foreach(_ ! ClusterSharding.Passivate(entitySelf))
          Behaviors.same

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | StopCompleted(_, _) |
            PauseDrainCompleted(_, _) | PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) =>
          Behaviors.same
      }
    }

    private def startRecovery(
        replyTo: ActorRef[Reply],
        tel: ActorTelemetry,
        fallbackToIdleOnSyncThrow: Boolean): Behavior[InternalMsg] =
      try {
        context.pipeToSelf(graph().materializeRecovered()(context.executionContext)) {
          case Success(value) => RecoveryStarted(value, replyTo)
          case Failure(error) => RecoveryFailed(replyTo, error)
        }
        recovering(tel)
      } catch {
        case NonFatal(error) =>
          if (fallbackToIdleOnSyncThrow) {
            replyTo ! Failed(error.toString)
            idle(tel.withDiagnostic(errorSummary(error)))
          } else {
            handleFailureOrRetry(error, "recover-stream", wasStreaming = true, Some(replyTo), tel)
          }
      }

    private def startSnapshot(
        snapshotFn: () => Future[Done],
        replyTo: Option[ActorRef[Reply]],
        tel: ActorTelemetry): Behavior[InternalMsg] =
      try {
        context.pipeToSelf(snapshotFn()) {
          case Success(_)     => PhaseAdvanced(TablePhase.CatchingUp, replyTo)
          case Failure(error) => PhaseFailed(error, "bootstrap-snapshot", replyTo)
        }
        initializing(tel)
      } catch {
        case NonFatal(error) =>
          handleFailureOrRetry(error, "bootstrap-snapshot", wasStreaming = false, replyTo, tel)
      }

    private def initializing(tel: ActorTelemetry): Behavior[InternalMsg] = Behaviors.receiveMessage {
      case PhaseAdvanced(nextPhase, replyTo) if nextPhase == TablePhase.CatchingUp =>
        runCatchUp match {
          case Some(catchUpFn) =>
            try {
              context.pipeToSelf(catchUpFn()) {
                case Success(_)     => PhaseAdvanced(TablePhase.Streaming, replyTo)
                case Failure(error) => PhaseFailed(error, "bootstrap-catchup", replyTo)
              }
              catchingUp(tel)
            } catch {
              case NonFatal(error) =>
                handleFailureOrRetry(error, "bootstrap-catchup", wasStreaming = false, replyTo, tel)
            }
          case None =>
            replyTo.fold(materializeQuiet(tel))(r => materializeDirect(r, tel))
        }

      case PhaseFailed(error, stage, replyTo) =>
        handleFailureOrRetry(error, stage, wasStreaming = false, replyTo, tel)

      case External(cmd) =>
        transitionalWireFallback(cmd, TablePhase.Initializing, None, "initializing", tel.onMessage())

      case PhaseAdvanced(_, _) | RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) |
          StopCompleted(_, _) | PauseDrainCompleted(_, _) | AutoRetryTick(_) | IdleTimeout =>
        Behaviors.same
    }

    private def catchingUp(tel: ActorTelemetry): Behavior[InternalMsg] = Behaviors.receiveMessage {
      case PhaseAdvanced(nextPhase, replyTo) if nextPhase == TablePhase.Streaming =>
        replyTo.fold(materializeQuiet(tel))(r => materializeDirect(r, tel))

      case PhaseFailed(error, stage, replyTo) =>
        handleFailureOrRetry(error, stage, wasStreaming = false, replyTo, tel)

      case External(cmd) =>
        transitionalWireFallback(cmd, TablePhase.CatchingUp, None, "catching up", tel.onMessage())

      case PhaseAdvanced(_, _) | RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) |
          StopCompleted(_, _) | PauseDrainCompleted(_, _) | AutoRetryTick(_) | IdleTimeout =>
        Behaviors.same
    }

    private def recovering(tel: ActorTelemetry): Behavior[InternalMsg] = Behaviors.receiveMessage {
      case RecoveryStarted(materialized, replyTo) =>
        watchCompletion(materialized)
        replyTo ! Started
        stash.unstashAll(streaming(materialized, tel.clearFailure))

      case RecoveryFailed(replyTo, error) =>
        stash.clear()
        if (maxTransientRetries > 0)
          handleFailureOrRetry(error, "recover-stream", wasStreaming = true, Some(replyTo), tel)
        else {
          val msg = errorSummary(error)
          replyTo ! Failed(msg)
          idle(tel.withDiagnostic(msg))
        }

      case msg @ External(PushCapturedGroups(_, _) | PushCompressedBatch(_)) =>
        // Stash Artery fast-path batches arriving during async journal recovery so zero push batches are dropped
        if (!stash.isFull) stash.stash(msg)
        Behaviors.same

      case External(cmd) =>
        transitionalWireFallback(
          cmd,
          TablePhase.Initializing,
          None,
          "recovering",
          tel.onMessage(),
          allowPassivateStop = false)

      case PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | StreamCompleted(_) | StopCompleted(_, _) |
          PauseDrainCompleted(_, _) | AutoRetryTick(_) | IdleTimeout =>
        Behaviors.same
    }

    private def materializeDirect(replyTo: ActorRef[Reply], tel: ActorTelemetry): Behavior[InternalMsg] =
      try {
        val materialized = graph().materialize()
        watchCompletion(materialized)
        replyTo ! Started
        streaming(materialized, tel.clearFailure)
      } catch {
        case NonFatal(error) =>
          replyTo ! Failed(error.toString)
          idle(tel.withDiagnostic(errorSummary(error)))
      }

    private def materializeQuiet(tel: ActorTelemetry): Behavior[InternalMsg] =
      try {
        val materialized = graph().materialize()
        watchCompletion(materialized)
        streaming(materialized, tel.clearFailure)
      } catch {
        case NonFatal(error) =>
          val msg = errorSummary(error)
          paused(msg, wasStreaming = false, tel.withDiagnostic(msg))
      }

    private def streaming(materialized: TableGraphMaterialized, tel: ActorTelemetry): Behavior[InternalMsg] = {
      scheduleIdlePassivation()
      Behaviors.receiveMessage {
        case External(cmd) =>
          cmd match {
            case Start(replyTo) =>
              replyTo ! Started
              streaming(materialized, tel.onMessage())

            case StartRecovered(replyTo) =>
              replyTo ! Started
              streaming(materialized, tel.onMessage())

            case PushCapturedGroups(_, groups) =>
              materialized.offerPushed(groups)
              streaming(materialized, tel.onGroupsPushed(groups.size))

            case PushCompressedBatch(packed) =>
              val unpacked = CapturePayloadCodec.unpackPushBatch(packed.compressedBytes)
              materialized.offerPushed(unpacked)
              streaming(
                materialized,
                tel.onGroupsPushed(unpacked.size, packed.compressedBytes.length.toLong, isArteryBatch = true))

            case Pause(reason, replyTo) =>
              cancelIdlePassivation()
              context.pipeToSelf(materialized.stop())(_ => PauseDrainCompleted(reason, replyTo))
              stoppingToPaused(reason, replyTo, wasStreaming = true, tel.onMessage())

            case Stop(replyTo) =>
              cancelIdlePassivation()
              context.pipeToSelf(materialized.stop())(_ => StopCompleted(Some(replyTo), terminate = false))
              stopping(tel.onMessage())

            case Resume(replyTo) =>
              replyTo ! Started
              streaming(materialized, tel.onMessage())

            case WakeStart(_) | RemoteResume(_) =>
              streaming(materialized, tel.onMessage())

            case RemotePause(reason) =>
              entitySelf ! Pause(reason, ignoreReply)
              streaming(materialized, tel.onMessage())

            case RemoteStop(_) =>
              entitySelf ! Stop(ignoreReply)
              streaming(materialized, tel.onMessage())

            case Passivate =>
              cancelIdlePassivation()
              context.pipeToSelf(materialized.stop())(_ => StopCompleted(None, terminate = true))
              stopping(tel.onMessage())

            case Status(replyTo) =>
              val nextTel = tel.onMessage()
              replyTo ! Running(true)
              streaming(materialized, nextTel)

            case GetPhase(replyTo) =>
              val nextTel = tel.onMessage()
              replyTo ! PhaseReply(TablePhase.Streaming, None)
              streaming(materialized, nextTel)

            case InspectActor(replyTo) =>
              // Do not reset idle passivation timer on passive UI inspection!
              replyTo ! buildInspection("StreamingActive", tel, Some(materialized))
              Behaviors.same
          }

        case IdleTimeout =>
          shard.foreach(_ ! ClusterSharding.Passivate(entitySelf))
          Behaviors.same

        case StreamCompleted(Right(_)) =>
          Behaviors.same

        case StreamCompleted(Left(error)) =>
          cancelIdlePassivation()
          handleFailureOrRetry(error, "table-stream", wasStreaming = true, None, tel)

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StopCompleted(_, _) | PauseDrainCompleted(_, _) |
            PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) =>
          Behaviors.same
      }
    }

    private def stoppingToPaused(
        reason: String,
        replyTo: ActorRef[Reply],
        wasStreaming: Boolean,
        tel: ActorTelemetry): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case PauseDrainCompleted(_, _) =>
          replyTo ! PausedReply(reason)
          paused(reason, wasStreaming = wasStreaming, tel.withDiagnostic(reason))

        case External(cmd) =>
          transitionalWireFallback(
            cmd,
            TablePhase.Stopping,
            Some(reason),
            "stopping",
            tel.onMessage(),
            allowPassivateStop = false)

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | StopCompleted(_, _) |
            PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) | IdleTimeout =>
          Behaviors.same
      }

    private def retrying(lastReason: String, tel: ActorTelemetry): Behavior[InternalMsg] = Behaviors.receiveMessage {
      case AutoRetryTick(wasStreaming) =>
        if (wasStreaming) startRecovery(ignoreReply, tel, fallbackToIdleOnSyncThrow = false)
        else runSnapshot.fold(materializeQuiet(tel))(fn => startSnapshot(fn, None, tel))

      case External(cmd) =>
        val nextTel = tel.onMessage()
        cmd match {
          case Resume(replyTo) =>
            timers.cancel(AutoRetryTimerKey)
            val resetTel = nextTel.clearFailure
            runSnapshot.fold(materializeDirect(replyTo, resetTel))(fn => startSnapshot(fn, Some(replyTo), resetTel))

          case Stop(replyTo) =>
            timers.cancel(AutoRetryTimerKey)
            replyTo ! Stopped
            idle(nextTel.clearFailure)

          case Pause(reason, replyTo) =>
            timers.cancel(AutoRetryTimerKey)
            replyTo ! PausedReply(reason)
            paused(reason, wasStreaming = false, nextTel.withDiagnostic(reason))

          case RemotePause(reason) =>
            entitySelf ! Pause(reason, ignoreReply)
            retrying(lastReason, nextTel)

          case RemoteResume(_) =>
            entitySelf ! Resume(ignoreReply)
            retrying(lastReason, nextTel)

          case RemoteStop(_) =>
            entitySelf ! Stop(ignoreReply)
            retrying(lastReason, nextTel)

          case Status(replyTo) =>
            replyTo ! Running(false)
            retrying(lastReason, nextTel)

          case GetPhase(replyTo) =>
            replyTo ! PhaseReply(TablePhase.Initializing, Some(lastReason))
            retrying(lastReason, nextTel)

          case InspectActor(replyTo) =>
            replyTo ! buildInspection("RetryingBackoff", tel, None, Some(lastReason))
            Behaviors.same

          case Passivate =>
            timers.cancel(AutoRetryTimerKey)
            Behaviors.stopped

          case Start(replyTo) =>
            replyTo ! Failed(s"table graph is retrying after transient error: $lastReason")
            retrying(lastReason, nextTel)

          case StartRecovered(replyTo) =>
            replyTo ! Failed(s"table graph is retrying after transient error: $lastReason")
            retrying(lastReason, nextTel)

          case PushCapturedGroups(_, _) | PushCompressedBatch(_) | WakeStart(_) =>
            retrying(lastReason, nextTel)
        }

      case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | StopCompleted(_, _) |
          PauseDrainCompleted(_, _) | PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | IdleTimeout =>
        Behaviors.same
    }

    private def paused(reason: String, wasStreaming: Boolean, tel: ActorTelemetry): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case External(cmd) =>
          val nextTel = tel.onMessage()
          cmd match {
            case Resume(replyTo) =>
              timers.cancel(AutoRetryTimerKey)
              val resetTel = nextTel.clearFailure
              if (wasStreaming) startRecovery(replyTo, resetTel, fallbackToIdleOnSyncThrow = true)
              else
                runSnapshot.fold(materializeDirect(replyTo, resetTel))(fn => startSnapshot(fn, Some(replyTo), resetTel))

            case Pause(newReason, replyTo) =>
              replyTo ! PausedReply(newReason)
              paused(newReason, wasStreaming = wasStreaming, nextTel.withDiagnostic(newReason))

            case Start(replyTo) =>
              replyTo ! Failed(s"table graph is paused: $reason")
              paused(reason, wasStreaming, nextTel)

            case StartRecovered(replyTo) =>
              replyTo ! Failed(s"table graph is paused: $reason")
              paused(reason, wasStreaming, nextTel)

            case Stop(replyTo) =>
              replyTo ! Stopped
              idle(nextTel.clearFailure)

            case RemotePause(newReason) =>
              paused(newReason, wasStreaming = wasStreaming, nextTel.withDiagnostic(newReason))

            case RemoteResume(_) =>
              entitySelf ! Resume(ignoreReply)
              paused(reason, wasStreaming, nextTel)

            case RemoteStop(_) =>
              idle(nextTel.clearFailure)

            case Status(replyTo) =>
              replyTo ! Running(false)
              paused(reason, wasStreaming, nextTel)

            case GetPhase(replyTo) =>
              replyTo ! PhaseReply(TablePhase.Paused, Some(reason))
              paused(reason, wasStreaming, nextTel)

            case InspectActor(replyTo) =>
              replyTo ! buildInspection("Paused", tel, None, Some(reason))
              Behaviors.same

            case Passivate =>
              Behaviors.stopped

            case PushCapturedGroups(_, _) | PushCompressedBatch(_) | WakeStart(_) =>
              paused(reason, wasStreaming, nextTel)
          }

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | StopCompleted(_, _) |
            PauseDrainCompleted(_, _) | PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) | IdleTimeout =>
          Behaviors.same
      }

    private def stopping(tel: ActorTelemetry): Behavior[InternalMsg] = Behaviors.receiveMessage {
      case StopCompleted(replyTo, terminate) =>
        replyTo.foreach(_ ! Stopped)
        if (terminate) {
          stash.clear()
          Behaviors.stopped
        } else {
          stash.unstashAll(idle(tel.onMessage()))
        }

      case msg @ External(WakeStart(_) | RemoteResume(_)) =>
        if (!stash.isFull) stash.stash(msg)
        Behaviors.same

      case External(cmd) =>
        transitionalWireFallback(
          cmd,
          TablePhase.Stopping,
          None,
          "stopping",
          tel.onMessage(),
          allowPassivateStop = false)

      case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | PauseDrainCompleted(_, _) |
          PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) | IdleTimeout =>
        Behaviors.same
    }
  }
}
