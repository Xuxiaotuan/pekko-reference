package cn.xuyinyin.magic.cdc.stream

import cn.xuyinyin.magic.cdc.capture.{CapturePayloadCodec, CompressedPushBatch, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.model.{CborSerializable, ExecutionFailure}
import org.apache.pekko.Done
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.{ActorContext, Behaviors, TimerScheduler}
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{Failure, Success}

/** Explicit lifecycle phase of one table entity. */
sealed trait TablePhase extends CborSerializable
object TablePhase {
  case object Idle         extends TablePhase
  case object Initializing extends TablePhase
  case object CatchingUp   extends TablePhase
  case object Streaming    extends TablePhase
  case object Paused       extends TablePhase
  case object Stopping     extends TablePhase
}

/**
 * Pure functional Typed Actor owning one table's lifecycle without locks or Await.result.
 *
 * Supports both direct graph execution (apply) and full Pekko Cluster Sharding lifecycle
 * with explicit phase transitions (Idle -> Initializing -> CatchingUp -> Streaming -> Paused -> Stopping)
 * and automatic idle Passivation (sharded).
 */
object TableActor {
  sealed trait Command extends CborSerializable

  final case class Start(replyTo: ActorRef[Reply])                                           extends Command

  final case class StartRecovered(replyTo: ActorRef[Reply])                                  extends Command

  final case class Stop(replyTo: ActorRef[Reply])                                            extends Command

  final case class Status(replyTo: ActorRef[Reply])                                          extends Command

  final case class GetPhase(replyTo: ActorRef[PhaseReply])                                   extends Command

  final case class Pause(reason: String, replyTo: ActorRef[Reply])                           extends Command

  final case class Resume(replyTo: ActorRef[Reply])                                          extends Command
  final case class PushCapturedGroups(subscriptionId: String, groups: Vector[PushedCaptureGroup]) extends Command
  final case class PushCompressedBatch(batch: CompressedPushBatch)                             extends Command
  case object Passivate                                                                      extends Command

  sealed trait Reply extends CborSerializable
  case object Started                                                   extends Reply
  case object Stopped                                                   extends Reply
  final case class Running(value: Boolean)                              extends Reply

  final case class PausedReply(reason: String)                          extends Reply

  final case class Failed(error: String)                                extends Reply

  final case class PhaseReply(phase: TablePhase, reason: Option[String]) extends Reply

  // Internal async completion messages delivered via context.pipeToSelf
  final private case class RecoveryStarted(materialized: TableGraphMaterialized, replyTo: ActorRef[Reply]) extends Command

  final private case class RecoveryFailed(replyTo: ActorRef[Reply], error: String)                         extends Command

  final private case class StreamCompleted(result: Either[String, Done])                                   extends Command

  final private case class StopCompleted(replyTo: Option[ActorRef[Reply]], terminate: Boolean)             extends Command

  final private case class PhaseAdvanced(next: TablePhase, replyTo: Option[ActorRef[Reply]])               extends Command

  final private case class PhaseFailed(reason: String, replyTo: Option[ActorRef[Reply]])                   extends Command
  final private case class AutoRetryTick(wasStreaming: Boolean)                                            extends Command
  private case object IdleTimeout                                                                          extends Command
  private case object IdleTimerKey
  private case object AutoRetryTimerKey

  /** Direct table graph lifecycle actor (preserves compatibility with TableGraphRegistry). */
  def apply(graph: () => TableCdcGraph): Behavior[Command] =
    Behaviors.setup { context =>
      Behaviors.withTimers { timers =>
        new StateMachine(
          context = context,
          timers = timers,
          graph = graph,
          runSnapshot = None,
          runCatchUp = None,
          shard = None,
          idlePassivateAfter = None).idle()
      }
    }

  /**
   * Full Pekko-native sharded table entity supporting explicit Initializing/CatchingUp/Streaming
   * transitions, exponential-backoff transient fault self-healing, fail-closed Paused state,
   * and automatic idle Passivation.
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
          onPermanentPause = onPermanentPause).idle()
      }
    }

  private final class StateMachine(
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

    private var retryAttempt: Int = 0

    private def handleFailureOrRetry(
        reason: String,
        wasStreaming: Boolean,
        replyTo: Option[ActorRef[Reply]]): Behavior[Command] = {
      replyTo.foreach(_ ! Failed(reason))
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
        val finalCode = if (retryAttempt >= maxTransientRetries && ExecutionFailure.Retryable.contains(code)) ExecutionFailure.BudgetExhausted else code
        try onPermanentPause(finalCode, reason)
        catch { case _: Throwable => () }
        paused(reason)
      }
    }

    private def scheduleIdlePassivation(): Unit =
      idlePassivateAfter.foreach(d => timers.startSingleTimer(IdleTimerKey, IdleTimeout, d))

    private def cancelIdlePassivation(): Unit =
      timers.cancel(IdleTimerKey)

    private def watchCompletion(materialized: TableGraphMaterialized): Unit =
      context.pipeToSelf(materialized.completion) {
        case Success(done)  => StreamCompleted(Right(done))
        case Failure(error) => StreamCompleted(Left(Option(error.getMessage).getOrElse(error.toString)))
      }

    def idle(): Behavior[Command] = {
      scheduleIdlePassivation()
      Behaviors.receiveMessage {
        case Start(replyTo) =>
          cancelIdlePassivation()
          runSnapshot match {
            case Some(snapshotFn) =>
              startSnapshot(snapshotFn, Some(replyTo))
            case None =>
              materializeDirect(replyTo)
          }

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

        case Status(replyTo) =>
          replyTo ! Running(false)
          Behaviors.same

        case GetPhase(replyTo) =>
          replyTo ! PhaseReply(TablePhase.Idle, None)
          Behaviors.same

        case IdleTimeout =>
          shard match {
            case Some(s) =>
              s ! ClusterSharding.Passivate(context.self)
              Behaviors.same
            case None =>
              Behaviors.same
          }

        case Passivate =>
          cancelIdlePassivation()
          Behaviors.stopped

        case _ =>
          Behaviors.same
      }
    }

    private def startSnapshot(snapshotFn: () => Future[Done], replyTo: Option[ActorRef[Reply]]): Behavior[Command] = {
      try {
        context.pipeToSelf(snapshotFn()) {
          case Success(_)     => PhaseAdvanced(TablePhase.CatchingUp, replyTo)
          case Failure(error) => PhaseFailed(Option(error.getMessage).getOrElse(error.toString), replyTo)
        }
        initializing()
      } catch {
        case error: Throwable =>
          val msg = Option(error.getMessage).getOrElse(error.toString)
          replyTo.foreach(_ ! Failed(msg))
          paused(msg)
      }
    }

    private def initializing(): Behavior[Command] = Behaviors.receiveMessage {
      case PhaseAdvanced(TablePhase.CatchingUp, replyTo) =>
        runCatchUp match {
          case Some(catchUpFn) =>
            try {
              context.pipeToSelf(catchUpFn()) {
                case Success(_)     => PhaseAdvanced(TablePhase.Streaming, replyTo)
                case Failure(error) => PhaseFailed(Option(error.getMessage).getOrElse(error.toString), replyTo)
              }
              catchingUp()
            } catch {
              case error: Throwable =>
                val msg = Option(error.getMessage).getOrElse(error.toString)
                replyTo.foreach(_ ! Failed(msg))
                paused(msg)
            }
          case None =>
            replyTo match {
              case Some(r) => materializeDirect(r)
              case None    => materializeQuiet()
            }
        }

      case PhaseFailed(reason, replyTo) =>
        handleFailureOrRetry(reason, wasStreaming = false, replyTo)

      case Start(replyTo) =>
        replyTo ! Failed("table graph is initializing")
        Behaviors.same

      case StartRecovered(replyTo) =>
        replyTo ! Failed("table graph is initializing")
        Behaviors.same

      case Stop(replyTo) =>
        replyTo ! Failed("table graph is initializing")
        Behaviors.same

      case Status(replyTo) =>
        replyTo ! Running(false)
        Behaviors.same

      case GetPhase(replyTo) =>
        replyTo ! PhaseReply(TablePhase.Initializing, None)
        Behaviors.same

      case Passivate =>
        Behaviors.stopped

      case _ =>
        Behaviors.same
    }

    private def catchingUp(): Behavior[Command] = Behaviors.receiveMessage {
      case PhaseAdvanced(TablePhase.Streaming, replyTo) =>
        replyTo match {
          case Some(r) => materializeDirect(r)
          case None    => materializeQuiet()
        }

      case PhaseFailed(reason, replyTo) =>
        handleFailureOrRetry(reason, wasStreaming = false, replyTo)

      case Start(replyTo) =>
        replyTo ! Failed("table graph is catching up")
        Behaviors.same

      case StartRecovered(replyTo) =>
        replyTo ! Failed("table graph is catching up")
        Behaviors.same

      case Stop(replyTo) =>
        replyTo ! Failed("table graph is catching up")
        Behaviors.same

      case Status(replyTo) =>
        replyTo ! Running(false)
        Behaviors.same

      case GetPhase(replyTo) =>
        replyTo ! PhaseReply(TablePhase.CatchingUp, None)
        Behaviors.same

      case Passivate =>
        Behaviors.stopped

      case _ =>
        Behaviors.same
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

      case Start(replyTo) =>
        replyTo ! Failed("table graph is recovering")
        Behaviors.same

      case StartRecovered(replyTo) =>
        replyTo ! Failed("table graph is already recovering")
        Behaviors.same

      case Stop(replyTo) =>
        replyTo ! Failed("table graph is recovering")
        Behaviors.same

      case Status(replyTo) =>
        replyTo ! Running(false)
        Behaviors.same

      case GetPhase(replyTo) =>
        replyTo ! PhaseReply(TablePhase.Initializing, None)
        Behaviors.same

      case _ =>
        Behaviors.same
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
          paused(Option(error.getMessage).getOrElse(error.toString))
      }

    private def streaming(materialized: TableGraphMaterialized): Behavior[Command] = {
      retryAttempt = 0
      scheduleIdlePassivation()
      Behaviors.receiveMessage {
        case Start(replyTo) =>
          replyTo ! Started
          Behaviors.same

        case StartRecovered(replyTo) =>
          replyTo ! Started
          Behaviors.same

        case PushCapturedGroups(_, groups) =>
          scheduleIdlePassivation()
          materialized.offerPushed(groups)
          Behaviors.same

        case PushCompressedBatch(packed) =>
          scheduleIdlePassivation()
          materialized.offerPushed(CapturePayloadCodec.unpackPushBatch(packed.compressedBytes))
          Behaviors.same

        case Pause(reason, replyTo) =>
          cancelIdlePassivation()
          context.pipeToSelf(materialized.stop())(_ => PhaseFailed(reason, Some(replyTo)))
          stoppingToPaused(reason, replyTo)

        case Stop(replyTo) =>
          cancelIdlePassivation()
          context.pipeToSelf(materialized.stop())(_ => StopCompleted(Some(replyTo), terminate = false))
          stopping()

        case Passivate =>
          cancelIdlePassivation()
          context.pipeToSelf(materialized.stop())(_ => StopCompleted(None, terminate = true))
          stopping()

        case IdleTimeout =>
          shard match {
            case Some(s) =>
              s ! ClusterSharding.Passivate(context.self)
              Behaviors.same
            case None =>
              Behaviors.same
          }

        case StreamCompleted(Right(_)) =>
          // Bounded stream completed cleanly; remain ready or allow idle passivation.
          Behaviors.same

        case StreamCompleted(Left(error)) =>
          cancelIdlePassivation()
          handleFailureOrRetry(error, wasStreaming = true, None)

        case Status(replyTo) =>
          replyTo ! Running(true)
          Behaviors.same

        case GetPhase(replyTo) =>
          replyTo ! PhaseReply(TablePhase.Streaming, None)
          Behaviors.same

        case _ =>
          Behaviors.same
      }
    }

    private def stoppingToPaused(reason: String, replyTo: ActorRef[Reply]): Behavior[Command] = Behaviors.receiveMessage {
      case PhaseFailed(_, _) =>
        replyTo ! PausedReply(reason)
        paused(reason)
      case Status(r) =>
        r ! Running(false)
        Behaviors.same
      case GetPhase(r) =>
        r ! PhaseReply(TablePhase.Stopping, Some(reason))
        Behaviors.same
      case _ =>
        Behaviors.same
    }

    private def retrying(lastReason: String): Behavior[Command] = Behaviors.receiveMessage {
      case AutoRetryTick(wasStreaming) =>
        if (wasStreaming) {
          try {
            val noop = context.system.ignoreRef[Reply]
            context.pipeToSelf(graph().materializeRecovered()(context.executionContext)) {
              case Success(value) => RecoveryStarted(value, noop)
              case Failure(error) => RecoveryFailed(noop, Option(error.getMessage).getOrElse(error.toString))
            }
            recovering()
          } catch {
            case error: Throwable =>
              handleFailureOrRetry(Option(error.getMessage).getOrElse(error.toString), wasStreaming = true, None)
          }
        } else {
          runSnapshot match {
            case Some(snapshotFn) => startSnapshot(snapshotFn, None)
            case None             => materializeQuiet()
          }
        }

      case Resume(replyTo) =>
        timers.cancel(AutoRetryTimerKey)
        retryAttempt = 0
        runSnapshot match {
          case Some(snapshotFn) => startSnapshot(snapshotFn, Some(replyTo))
          case None             => materializeDirect(replyTo)
        }

      case Stop(replyTo) =>
        timers.cancel(AutoRetryTimerKey)
        retryAttempt = 0
        replyTo ! Stopped
        idle()

      case Pause(reason, replyTo) =>
        timers.cancel(AutoRetryTimerKey)
        replyTo ! PausedReply(reason)
        paused(reason)

      case Status(replyTo) =>
        replyTo ! Running(false)
        Behaviors.same

      case GetPhase(replyTo) =>
        replyTo ! PhaseReply(TablePhase.Initializing, Some(lastReason))
        Behaviors.same

      case Passivate =>
        timers.cancel(AutoRetryTimerKey)
        Behaviors.stopped

      case _ =>
        Behaviors.same
    }

    private def paused(reason: String): Behavior[Command] = Behaviors.receiveMessage {
      case Resume(replyTo) =>
        timers.cancel(AutoRetryTimerKey)
        retryAttempt = 0
        runSnapshot match {
          case Some(snapshotFn) => startSnapshot(snapshotFn, Some(replyTo))
          case None             => materializeDirect(replyTo)
        }

      case Start(replyTo) =>
        replyTo ! Failed(s"table graph is paused: $reason")
        Behaviors.same

      case StartRecovered(replyTo) =>
        replyTo ! Failed(s"table graph is paused: $reason")
        Behaviors.same

      case Stop(replyTo) =>
        replyTo ! Stopped
        idle()

      case Status(replyTo) =>
        replyTo ! Running(false)
        Behaviors.same

      case GetPhase(replyTo) =>
        replyTo ! PhaseReply(TablePhase.Paused, Some(reason))
        Behaviors.same

      case Passivate =>
        Behaviors.stopped

      case _ =>
        Behaviors.same
    }

    private def stopping(): Behavior[Command] = Behaviors.receiveMessage {
      case StopCompleted(replyTo, terminate) =>
        replyTo.foreach(_ ! Stopped)
        if (terminate) Behaviors.stopped else idle()

      case Start(replyTo) =>
        replyTo ! Failed("table graph is stopping")
        Behaviors.same

      case StartRecovered(replyTo) =>
        replyTo ! Failed("table graph is stopping")
        Behaviors.same

      case Stop(replyTo) =>
        replyTo ! Failed("table graph is already stopping")
        Behaviors.same

      case Status(replyTo) =>
        replyTo ! Running(false)
        Behaviors.same

      case GetPhase(replyTo) =>
        replyTo ! PhaseReply(TablePhase.Stopping, None)
        Behaviors.same

      case _ =>
        Behaviors.same
    }
  }
}
