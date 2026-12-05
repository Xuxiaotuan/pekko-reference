package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.model.{CborSerializable, ExecutionFailure, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec

import org.apache.pekko.Done
import org.apache.pekko.actor.typed.scaladsl.{ActorContext, Behaviors, TimerScheduler}
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{Failure, Success}

/**
 * Pure functional Typed Actor owning one table's lifecycle without locks or `Await.result`.
 *
 * Supports both direct graph execution (`apply`) and full Pekko Cluster Sharding lifecycle (`sharded`)
 * with explicit phase transitions (`Idle -> Initializing -> CatchingUp -> Streaming -> Paused -> Stopping`),
 * exponential-backoff transient self-healing, and automatic idle `Passivate`.
 */
object TableActor {

  type Command              = TablePushProtocol.Command
  type PushCompressedBatch  = TablePushProtocol.PushCompressedBatch
  type WakeStart            = TablePushProtocol.WakeStart
  type RemotePause          = TablePushProtocol.RemotePause
  type RemoteResume         = TablePushProtocol.RemoteResume
  type RemoteStop           = TablePushProtocol.RemoteStop
  type InspectActor         = TablePushProtocol.InspectActor
  type ActorInspectionReply = TablePushProtocol.ActorInspectionReply
  val PushCompressedBatch  = TablePushProtocol.PushCompressedBatch
  val WakeStart            = TablePushProtocol.WakeStart
  val RemotePause          = TablePushProtocol.RemotePause
  val RemoteResume         = TablePushProtocol.RemoteResume
  val RemoteStop           = TablePushProtocol.RemoteStop
  val InspectActor         = TablePushProtocol.InspectActor
  val ActorInspectionReply = TablePushProtocol.ActorInspectionReply

  final case class Start(replyTo: ActorRef[Reply])                                                extends Command
  final case class StartRecovered(replyTo: ActorRef[Reply])                                       extends Command
  final case class Stop(replyTo: ActorRef[Reply])                                                 extends Command
  final case class Status(replyTo: ActorRef[Reply])                                               extends Command
  final case class GetPhase(replyTo: ActorRef[PhaseReply])                                        extends Command
  final case class Pause(reason: String, replyTo: ActorRef[Reply])                                extends Command
  final case class Resume(replyTo: ActorRef[Reply])                                               extends Command
  final case class PushCapturedGroups(subscriptionId: String, groups: Vector[PushedCaptureGroup]) extends Command
  case object Passivate                                                                           extends Command

  sealed trait Reply extends CborSerializable

  case object Started                                                    extends Reply
  case object Stopped                                                    extends Reply
  final case class Running(value: Boolean)                               extends Reply
  final case class PausedReply(reason: String)                           extends Reply
  final case class Failed(error: String)                                 extends Reply
  final case class PhaseReply(phase: TablePhase, reason: Option[String]) extends Reply

  // Internal async completion messages delivered via context.pipeToSelf
  final private case class RecoveryStarted(materialized: TableGraphMaterialized, replyTo: ActorRef[Reply])
      extends Command
  final private case class RecoveryFailed(replyTo: ActorRef[Reply], error: String)             extends Command
  final private case class StreamCompleted(result: Either[String, Done])                       extends Command
  final private case class StopCompleted(replyTo: Option[ActorRef[Reply]], terminate: Boolean) extends Command
  final private case class PhaseAdvanced(next: TablePhase, replyTo: Option[ActorRef[Reply]])   extends Command
  final private case class PhaseFailed(reason: String, replyTo: Option[ActorRef[Reply]])       extends Command
  final private case class AutoRetryTick(wasStreaming: Boolean)                                extends Command
  private case object IdleTimeout                                                              extends Command

  private case object IdleTimerKey
  private case object AutoRetryTimerKey

  def apply(graph: () => TableCdcGraph): Behavior[Command] =
    Behaviors.setup { context =>
      Behaviors.withTimers { timers =>
        new StateMachine(context, timers, graph, None, None, None, None).idle()
      }
    }

  /**
   * Creates a Pekko Cluster Sharding behavior for a single table (`tableId`).
   *
   * Never executes blocking JDBC on the Actor thread: snapshot initialization, catch-up, stream
   * recovery, and graceful shutdown are all driven asynchronously via `context.pipeToSelf`, with
   * bounded exponential-backoff retries on transient errors and automatic Shard passivation after
   * `idlePassivateAfter` of inactivity.
   */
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
    Behaviors.setup { context =>
      Behaviors.withTimers { timers =>
        context.log.debug("Starting sharded TableActor entity tableId={}", tableId)
        new StateMachine(
          context = context,
          timers = timers,
          graph = graph,
          runSnapshot = runSnapshot,
          runCatchUp = runCatchUp,
          shard = Some(shard),
          idlePassivateAfter = idlePassivateAfter,
          maxTransientRetries = maxTransientRetries,
          onTransientRetry = onTransientRetry,
          onPermanentPause = onPermanentPause
        ).idle()
      }
    }

  final private class StateMachine(
      context: ActorContext[Command],
      timers: TimerScheduler[Command],
      graph: () => TableCdcGraph,
      runSnapshot: Option[() => Future[Done]],
      runCatchUp: Option[() => Future[Done]],
      shard: Option[ActorRef[ClusterSharding.ShardCommand]],
      idlePassivateAfter: Option[FiniteDuration],
      maxTransientRetries: Int = 0,
      onTransientRetry: (Int, String, String) => Unit = (_, _, _) => (),
      onPermanentPause: (String, String) => Unit = (_, _) => ()) {

    private var retryAttempt: Int              = 0
    private val createdAtMs: Long              = System.currentTimeMillis()
    private var lastActivityAtMs: Long         = createdAtMs
    private var messagesProcessed: Long        = 0L
    private var arteryPushBatches: Long        = 0L
    private var arteryCompressedBytes: Long    = 0L
    private var pushedGroupsOffered: Long      = 0L
    private var lastDiagnostic: Option[String] = None

    private def recordMsg(): Unit = {
      messagesProcessed += 1L
      lastActivityAtMs = System.currentTimeMillis()
    }

    private def buildInspection(
        behaviorState: String,
        materializedOpt: Option[TableGraphMaterialized],
        diagOverride: Option[String] = None): ActorInspectionReply = {
      val st = materializedOpt.map(_.runtimeStats()).getOrElse(TableStreamRuntimeStats())
      val fullPath =
        try {
          val addr = org.apache.pekko.cluster.typed.Cluster(context.system).selfMember.address
          context.self.path.toSerializationFormatWithAddress(addr)
        } catch {
          case _: Throwable => context.self.path.toString
        }
      val selfSer = context.self.path.toSerializationFormat
      val parsedUid = selfSer.lastIndexOf('#') match {
        case idx if idx >= 0 => scala.util.Try(selfSer.substring(idx + 1).toLong).getOrElse(0L)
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
        createdAtMs = createdAtMs,
        lastActivityAtMs = lastActivityAtMs,
        passivateIdleAfterMs = idlePassivateAfter.map(_.toMillis).getOrElse(0L),
        messagesProcessed = messagesProcessed,
        arteryPushBatches = arteryPushBatches,
        arteryCompressedBytes = arteryCompressedBytes,
        pushedGroupsOffered = pushedGroupsOffered,
        batchesCommitted = st.batchesCommitted,
        groupsCommitted = st.groupsCommitted,
        coalescedJournalSaves = st.coalescedJournalSaves,
        lastBatchSeq = st.lastBatchSeq,
        lastCursorBound = st.lastCursorBound,
        lastCommitDurationMs = st.lastCommitDurationMs,
        lastCommitAtMs = st.lastCommitAtMs,
        retryAttempt = retryAttempt,
        maxTransientRetries = maxTransientRetries,
        lastDiagnostic = diagOverride.orElse(lastDiagnostic),
        childActors = children
      )
    }

    private def errorMessage(err: Throwable): String =
      Option(err.getMessage).getOrElse(err.toString)

    private def scheduleIdlePassivation(): Unit =
      idlePassivateAfter.foreach(d => timers.startSingleTimer(IdleTimerKey, IdleTimeout, d))

    private def cancelIdlePassivation(): Unit =
      timers.cancel(IdleTimerKey)

    private def watchCompletion(materialized: TableGraphMaterialized): Unit =
      context.pipeToSelf(materialized.completion) {
        case Success(done)  => StreamCompleted(Right(done))
        case Failure(error) => StreamCompleted(Left(errorMessage(error)))
      }

    private def handleFailureOrRetry(
        reason: String,
        wasStreaming: Boolean,
        replyTo: Option[ActorRef[Reply]]): Behavior[Command] = {
      replyTo.foreach(_ ! Failed(reason))
      lastDiagnostic = Some(reason.take(512))
      val code = ExecutionFailure.classifyMessage(reason)
      if (retryAttempt < maxTransientRetries && ExecutionFailure.Retryable.contains(code)) {
        retryAttempt += 1
        val backoffSec = math.min(30L, 1L << math.min(retryAttempt - 1, 5))
        context.log.warn(
          "TableActor scheduling transient self-heal retry={}/{} in {}s code={} reason={}",
          Int.box(retryAttempt),
          Int.box(maxTransientRetries),
          Long.box(backoffSec),
          code,
          reason.take(240))
        try onTransientRetry(retryAttempt, code, reason)
        catch { case _: Throwable => () }
        timers.startSingleTimer(AutoRetryTimerKey, AutoRetryTick(wasStreaming), backoffSec.seconds)
        retrying(reason)
      } else {
        val finalCode =
          if (retryAttempt >= maxTransientRetries && ExecutionFailure.Retryable.contains(code))
            ExecutionFailure.BudgetExhausted
          else code
        try onPermanentPause(finalCode, reason)
        catch { case _: Throwable => () }
        paused(reason, wasStreaming = wasStreaming)
      }
    }

    /** Shared fallback handler for non-streaming transitional states (`initializing`, `catchingUp`, `recovering`, `stopping`). */
    private def transitionalFallback(
        cmd: Command,
        phase: TablePhase,
        reason: Option[String],
        busyLabel: String,
        allowPassivateStop: Boolean = true): Behavior[Command] = cmd match {
      case Start(replyTo) => replyTo ! Failed(s"table graph is $busyLabel"); Behaviors.same
      case StartRecovered(replyTo) =>
        replyTo ! Failed(s"table graph is ${if (busyLabel == "recovering") "already recovering"
          else if (busyLabel == "stopping") "stopping"
          else busyLabel}"); Behaviors.same
      case Stop(replyTo) =>
        replyTo ! Failed(s"table graph is ${if (busyLabel == "stopping") "already stopping" else busyLabel}");
        Behaviors.same
      case Status(replyTo)       => replyTo ! Running(false); Behaviors.same
      case GetPhase(replyTo)     => replyTo ! PhaseReply(phase, reason); Behaviors.same
      case InspectActor(replyTo) => replyTo ! buildInspection(s"Transitional($busyLabel)", None, reason); Behaviors.same
      case Passivate if allowPassivateStop => Behaviors.stopped
      case _                               => Behaviors.same
    }

    def idle(): Behavior[Command] = {
      scheduleIdlePassivation()
      Behaviors.receiveMessage {
        case Start(replyTo) =>
          cancelIdlePassivation()
          runSnapshot.fold(materializeDirect(replyTo))(fn => startSnapshot(fn, Some(replyTo)))

        case StartRecovered(replyTo) =>
          cancelIdlePassivation()
          try {
            context.pipeToSelf(graph().materializeRecovered()(context.executionContext)) {
              case Success(value) => RecoveryStarted(value, replyTo)
              case Failure(error) => RecoveryFailed(replyTo, error.toString)
            }
            recovering()
          } catch {
            case error: Throwable =>
              replyTo ! Failed(error.toString)
              scheduleIdlePassivation()
              Behaviors.same
          }

        case Resume(replyTo) =>
          context.self ! Start(replyTo)
          Behaviors.same

        case Pause(reason, replyTo) =>
          cancelIdlePassivation()
          replyTo ! PausedReply(reason)
          paused(reason)

        case Stop(replyTo) =>
          cancelIdlePassivation()
          replyTo ! Stopped
          Behaviors.same

        case WakeStart(_) =>
          context.self ! Start(context.system.ignoreRef[Reply])
          Behaviors.same

        case RemotePause(reason) =>
          context.self ! Pause(reason, context.system.ignoreRef[Reply])
          Behaviors.same

        case RemoteResume(_) =>
          context.self ! Resume(context.system.ignoreRef[Reply])
          Behaviors.same

        case RemoteStop(_) =>
          context.self ! Stop(context.system.ignoreRef[Reply])
          Behaviors.same

        case Status(replyTo) =>
          replyTo ! Running(false)
          Behaviors.same

        case GetPhase(replyTo) =>
          replyTo ! PhaseReply(TablePhase.Idle, None)
          Behaviors.same

        case InspectActor(replyTo) =>
          replyTo ! buildInspection("Idle", None)
          Behaviors.same

        case IdleTimeout =>
          shard.foreach(_ ! ClusterSharding.Passivate(context.self))
          Behaviors.same

        case Passivate =>
          cancelIdlePassivation()
          Behaviors.stopped

        case _ =>
          Behaviors.same
      }
    }

    private def startSnapshot(snapshotFn: () => Future[Done], replyTo: Option[ActorRef[Reply]]): Behavior[Command] =
      try {
        context.pipeToSelf(snapshotFn()) {
          case Success(_)     => PhaseAdvanced(TablePhase.CatchingUp, replyTo)
          case Failure(error) => PhaseFailed(errorMessage(error), replyTo)
        }
        initializing()
      } catch {
        case error: Throwable =>
          val msg = errorMessage(error)
          replyTo.foreach(_ ! Failed(msg))
          paused(msg)
      }

    private def initializing(): Behavior[Command] = Behaviors.receiveMessage {
      case PhaseAdvanced(TablePhase.CatchingUp, replyTo) =>
        runCatchUp match {
          case Some(catchUpFn) =>
            try {
              context.pipeToSelf(catchUpFn()) {
                case Success(_)     => PhaseAdvanced(TablePhase.Streaming, replyTo)
                case Failure(error) => PhaseFailed(errorMessage(error), replyTo)
              }
              catchingUp()
            } catch {
              case error: Throwable =>
                val msg = errorMessage(error)
                replyTo.foreach(_ ! Failed(msg))
                paused(msg)
            }
          case None =>
            replyTo.fold(materializeQuiet())(materializeDirect)
        }

      case PhaseFailed(reason, replyTo) =>
        handleFailureOrRetry(reason, wasStreaming = false, replyTo)

      case other =>
        transitionalFallback(other, TablePhase.Initializing, None, "initializing")
    }

    private def catchingUp(): Behavior[Command] = Behaviors.receiveMessage {
      case PhaseAdvanced(TablePhase.Streaming, replyTo) =>
        replyTo.fold(materializeQuiet())(materializeDirect)

      case PhaseFailed(reason, replyTo) =>
        handleFailureOrRetry(reason, wasStreaming = false, replyTo)

      case other =>
        transitionalFallback(other, TablePhase.CatchingUp, None, "catching up")
    }

    private def recovering(): Behavior[Command] = Behaviors.receiveMessage {
      case RecoveryStarted(materialized, replyTo) =>
        retryAttempt = 0
        watchCompletion(materialized)
        replyTo ! Started
        streaming(materialized)

      case RecoveryFailed(replyTo, error) =>
        if (maxTransientRetries > 0) handleFailureOrRetry(error, wasStreaming = true, Some(replyTo))
        else {
          replyTo ! Failed(error)
          idle()
        }

      case other =>
        transitionalFallback(other, TablePhase.Initializing, None, "recovering", allowPassivateStop = false)
    }

    private def materializeDirect(replyTo: ActorRef[Reply]): Behavior[Command] =
      try {
        val materialized = graph().materialize()
        watchCompletion(materialized)
        replyTo ! Started
        streaming(materialized)
      } catch {
        case error: Throwable =>
          replyTo ! Failed(error.toString)
          idle()
      }

    private def materializeQuiet(): Behavior[Command] =
      try {
        val materialized = graph().materialize()
        watchCompletion(materialized)
        streaming(materialized)
      } catch {
        case error: Throwable =>
          paused(errorMessage(error))
      }

    private def streaming(materialized: TableGraphMaterialized): Behavior[Command] = {
      retryAttempt = 0
      lastDiagnostic = None
      scheduleIdlePassivation()
      Behaviors.receiveMessage {
        case Start(replyTo)          => recordMsg(); replyTo ! Started; Behaviors.same
        case StartRecovered(replyTo) => recordMsg(); replyTo ! Started; Behaviors.same

        case PushCapturedGroups(_, groups) =>
          recordMsg()
          pushedGroupsOffered += groups.size.toLong
          scheduleIdlePassivation()
          materialized.offerPushed(groups)
          Behaviors.same

        case PushCompressedBatch(packed) =>
          recordMsg()
          arteryPushBatches += 1L
          arteryCompressedBytes += packed.compressedBytes.length.toLong
          val unpacked = CapturePayloadCodec.unpackPushBatch(packed.compressedBytes)
          pushedGroupsOffered += unpacked.size.toLong
          scheduleIdlePassivation()
          materialized.offerPushed(unpacked)
          Behaviors.same

        case Pause(reason, replyTo) =>
          cancelIdlePassivation()
          context.pipeToSelf(materialized.stop())(_ => PhaseFailed(reason, Some(replyTo)))
          stoppingToPaused(reason, replyTo, wasStreaming = true)

        case Stop(replyTo) =>
          cancelIdlePassivation()
          context.pipeToSelf(materialized.stop())(_ => StopCompleted(Some(replyTo), terminate = false))
          stopping()

        case RemotePause(reason) =>
          context.self ! Pause(reason, context.system.ignoreRef[Reply])
          Behaviors.same

        case RemoteStop(_) =>
          context.self ! Stop(context.system.ignoreRef[Reply])
          Behaviors.same

        case Passivate =>
          cancelIdlePassivation()
          context.pipeToSelf(materialized.stop())(_ => StopCompleted(None, terminate = true))
          stopping()

        case IdleTimeout =>
          shard.foreach(_ ! ClusterSharding.Passivate(context.self))
          Behaviors.same

        case StreamCompleted(Right(_)) =>
          Behaviors.same

        case StreamCompleted(Left(error)) =>
          cancelIdlePassivation()
          handleFailureOrRetry(error, wasStreaming = true, None)

        case Status(replyTo)       => replyTo ! Running(true); Behaviors.same
        case GetPhase(replyTo)     => replyTo ! PhaseReply(TablePhase.Streaming, None); Behaviors.same
        case InspectActor(replyTo) => replyTo ! buildInspection("StreamingActive", Some(materialized)); Behaviors.same
        case _                     => Behaviors.same
      }
    }

    private def stoppingToPaused(
        reason: String,
        replyTo: ActorRef[Reply],
        wasStreaming: Boolean): Behavior[Command] =
      Behaviors.receiveMessage {
        case PhaseFailed(_, _) => replyTo ! PausedReply(reason); paused(reason, wasStreaming = wasStreaming)
        case Status(r)         => r ! Running(false); Behaviors.same
        case GetPhase(r)       => r ! PhaseReply(TablePhase.Stopping, Some(reason)); Behaviors.same
        case InspectActor(r)   => r ! buildInspection("StoppingToPaused", None, Some(reason)); Behaviors.same
        case _                 => Behaviors.same
      }

    private def retrying(lastReason: String): Behavior[Command] = Behaviors.receiveMessage {
      case AutoRetryTick(wasStreaming) =>
        if (wasStreaming) {
          try {
            val noop = context.system.ignoreRef[Reply]
            context.pipeToSelf(graph().materializeRecovered()(context.executionContext)) {
              case Success(value) => RecoveryStarted(value, noop)
              case Failure(error) => RecoveryFailed(noop, errorMessage(error))
            }
            recovering()
          } catch {
            case error: Throwable =>
              handleFailureOrRetry(errorMessage(error), wasStreaming = true, None)
          }
        } else {
          runSnapshot.fold(materializeQuiet())(fn => startSnapshot(fn, None))
        }

      case Resume(replyTo) =>
        timers.cancel(AutoRetryTimerKey)
        retryAttempt = 0
        runSnapshot.fold(materializeDirect(replyTo))(fn => startSnapshot(fn, Some(replyTo)))

      case Stop(replyTo) =>
        timers.cancel(AutoRetryTimerKey)
        retryAttempt = 0
        replyTo ! Stopped
        idle()

      case Pause(reason, replyTo) =>
        timers.cancel(AutoRetryTimerKey)
        replyTo ! PausedReply(reason)
        paused(reason)

      case RemotePause(reason) =>
        context.self ! Pause(reason, context.system.ignoreRef[Reply])
        Behaviors.same

      case RemoteResume(_) =>
        context.self ! Resume(context.system.ignoreRef[Reply])
        Behaviors.same

      case RemoteStop(_) =>
        context.self ! Stop(context.system.ignoreRef[Reply])
        Behaviors.same

      case Status(replyTo)       => replyTo ! Running(false); Behaviors.same
      case GetPhase(replyTo)     => replyTo ! PhaseReply(TablePhase.Initializing, Some(lastReason)); Behaviors.same
      case InspectActor(replyTo) => replyTo ! buildInspection("RetryingBackoff", None, Some(lastReason)); Behaviors.same
      case Passivate             => timers.cancel(AutoRetryTimerKey); Behaviors.stopped
      case _                     => Behaviors.same
    }

    private def paused(reason: String, wasStreaming: Boolean = false): Behavior[Command] = Behaviors.receiveMessage {
      case Resume(replyTo) =>
        timers.cancel(AutoRetryTimerKey)
        retryAttempt = 0
        if (wasStreaming) {
          try {
            context.pipeToSelf(graph().materializeRecovered()(context.executionContext)) {
              case Success(value) => RecoveryStarted(value, replyTo)
              case Failure(error) => RecoveryFailed(replyTo, errorMessage(error))
            }
            recovering()
          } catch {
            case error: Throwable =>
              replyTo ! Failed(errorMessage(error))
              Behaviors.same
          }
        } else {
          runSnapshot.fold(materializeDirect(replyTo))(fn => startSnapshot(fn, Some(replyTo)))
        }

      case Pause(newReason, replyTo) =>
        replyTo ! PausedReply(newReason)
        paused(newReason, wasStreaming = wasStreaming)

      case Start(replyTo)          => replyTo ! Failed(s"table graph is paused: $reason"); Behaviors.same
      case StartRecovered(replyTo) => replyTo ! Failed(s"table graph is paused: $reason"); Behaviors.same
      case Stop(replyTo)           => replyTo ! Stopped; idle()
      case RemotePause(newReason)  => paused(newReason, wasStreaming = wasStreaming)
      case RemoteResume(_)         => context.self ! Resume(context.system.ignoreRef[Reply]); Behaviors.same
      case RemoteStop(_)           => idle()
      case Status(replyTo)         => replyTo ! Running(false); Behaviors.same
      case GetPhase(replyTo)       => replyTo ! PhaseReply(TablePhase.Paused, Some(reason)); Behaviors.same
      case InspectActor(replyTo)   => replyTo ! buildInspection("Paused", None, Some(reason)); Behaviors.same
      case Passivate               => Behaviors.stopped
      case _                       => Behaviors.same
    }

    private def stopping(): Behavior[Command] = Behaviors.receiveMessage {
      case StopCompleted(replyTo, terminate) =>
        replyTo.foreach(_ ! Stopped)
        if (terminate) Behaviors.stopped else idle()

      case other =>
        transitionalFallback(other, TablePhase.Stopping, None, "stopping", allowPassivateStop = false)
    }
  }
}
