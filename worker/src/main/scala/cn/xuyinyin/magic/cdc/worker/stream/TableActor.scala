package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.{ExecutionFailure, TablePhase}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec

import org.apache.pekko.Done
import org.apache.pekko.actor.typed._
import org.apache.pekko.actor.typed.scaladsl.{ActorContext, Behaviors, StashBuffer, TimerScheduler}
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding

import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.control.NonFatal
import scala.util.{Failure, Success}

/**
 * Sharded Virtual-Actor state machine (`TableActor`) owning one subscribed table's execution lifecycle.
 *
 * Core architectural invariants:
 *   1. **Pure Functional FSM (`0 var`, `0 Await.result`, `0 Thread.sleep`)**:
 *      All asynchronous side effects (`runSnapshot`, `runCatchUp`, `materializeRecovered`, `stop`,
 *      `autoRecoverOnPush`) bridge back onto the actor mailbox via `context.pipeToSelf`, threading
 *      immutable [[TableActorSupport.ActorTelemetry]] across 9 explicit behavior states:
 *      `idle` -> `awaitingPushAutoRecover` / `initializing` -> `catchingUp` -> `recovering` ->
 *      `streaming` -> `stoppingToPaused` / `suspended` -> `stopping`.
 *   2. **Zero-Overhead Cold-Table Elasticity ($O(|A(t)|)$ Heap)**:
 *      `IdleTimerKey` is armed on `enterIdle` and reset ONLY by actual data arrivals (`PushCapturedGroups` /
 *      `PushCompressedBatch`), NEVER by read-only `Status`, `GetPhase`, or `InspectActor` UI probes.
 *      When `IdleTimeout` fires, `ClusterSharding.Passivate` drains the stream and reclaims 100% of
 *      per-table JVM heap (`0 B` residency); subsequent Artery pushes automatically re-materialize
 *      streaming tables via `autoRecoverOnPush` + `StashBuffer(256)`.
 *   3. **Per-Table Blast-Radius Isolation**:
 *      Transient target errors (`08S01` `CommitUnknown`, deadlocks) schedule bounded exponential backoff
 *      via `AutoRetryTimerKey` while preserving `wasStreaming`, whereas non-recoverable schema/constraint
 *      rejections enter fail-closed `Paused` without affecting any sibling `TableActor` shard entity.
 */
object TableActor extends TableActorProtocolAliases {

  import TableActorSupport.{ActorTelemetry, TableActorPolicy}

  /** Exhaustively sealed private message algebra combining external wire commands and async completions. */
  sealed private trait InternalMsg
  final private case class External(cmd: Command) extends InternalMsg
  final private case class RecoveryStarted(materialized: TableGraphMaterialized, replyTo: ActorRef[Reply])
      extends InternalMsg
  final private case class RecoveryFailed(replyTo: ActorRef[Reply], error: Throwable)          extends InternalMsg
  final private case class MaterializeCompleted(materialized: TableGraphMaterialized, replyTo: Option[ActorRef[Reply]])
      extends InternalMsg
  final private case class MaterializeFailed(
      error: Throwable,
      replyTo: Option[ActorRef[Reply]],
      pauseOnFailure: Boolean)
      extends InternalMsg
  final private case class MaterializeRetryTick(token: Long, replyTo: Option[ActorRef[Reply]], pauseOnFailure: Boolean)
      extends InternalMsg
  final private case class RecoveryRetryTick(
      token: Long,
      replyTo: ActorRef[Reply],
      fallbackToIdleOnFail: Boolean,
      initialPushes: Vector[cn.xuyinyin.magic.cdc.model.PushedCaptureGroup])
      extends InternalMsg
  final private case class StreamCompleted(result: Either[Throwable, Done])                    extends InternalMsg
  final private case class StopCompleted(replyTo: Option[ActorRef[Reply]], terminate: Boolean) extends InternalMsg
  final private case class PauseDrainCompleted(reason: String, replyTo: ActorRef[Reply])       extends InternalMsg
  final private case class PhaseAdvanced(next: TablePhase, replyTo: Option[ActorRef[Reply]])   extends InternalMsg
  final private case class PhaseFailed(error: Throwable, stage: String, replyTo: Option[ActorRef[Reply]])
      extends InternalMsg
  final private case class AutoRetryTick(wasStreaming: Boolean)      extends InternalMsg
  final private case class PushAutoRecoverDecision(allowed: Boolean) extends InternalMsg
  private case object IdleTimeout                                    extends InternalMsg

  private case object IdleTimerKey
  private case object AutoRetryTimerKey
  private case object MaterializeRetryTimerKey
  private case object RecoveryRetryTimerKey

  private val wireInterceptor = TableActorSupport.commandInterceptor[InternalMsg](External.apply)

  def apply(graph: () => TableCdcGraph): Behavior[Command] =
    spawnKernel { (outerSelf, context, timers, stash) =>
      new Kernel(outerSelf, context, timers, stash, graph, None, None, TableActorPolicy(maxTransientRetries = 0))
    }

  def shardedWithPolicy(
      tableId: String,
      shard: ActorRef[ClusterSharding.ShardCommand],
      graph: () => TableCdcGraph,
      policy: Policy): Behavior[Command] =
    spawnKernel { (outerSelf, context, timers, stash) =>
      context.log.debug("Starting sharded TableActor entity tableId={}", tableId)
      new Kernel(outerSelf, context, timers, stash, graph, Some(shard), Some(tableId), policy)
    }

  def sharded(
      tableId: String,
      shard: ActorRef[ClusterSharding.ShardCommand],
      graph: () => TableCdcGraph,
      idlePassivateAfter: Option[FiniteDuration] = None,
      runSnapshot: Option[() => Future[Done]] = None,
      runCatchUp: Option[() => Future[Done]] = None,
      autoRecoverOnPush: Option[() => Future[Boolean]] = None,
      maxTransientRetries: Int = 8,
      onTransientRetry: (Int, String, String) => Unit = (_, _, _) => (),
      onPermanentPause: (String, String) => Unit = (_, _) => ()): Behavior[Command] =
    shardedWithPolicy(
      tableId,
      shard,
      graph,
      Policy(
        idlePassivateAfter = idlePassivateAfter,
        runSnapshot = runSnapshot,
        runCatchUp = runCatchUp,
        autoRecoverOnPush = autoRecoverOnPush,
        maxTransientRetries = maxTransientRetries,
        onTransientRetry = onTransientRetry,
        onPermanentPause = onPermanentPause))

  private def spawnKernel(
      build: (
          ActorRef[Command],
          ActorContext[InternalMsg],
          TimerScheduler[InternalMsg],
          StashBuffer[InternalMsg]) => Kernel): Behavior[Command] =
    Behaviors.setup[Command] { outerCtx =>
      Behaviors.intercept(() => wireInterceptor)(
        Behaviors.withStash[InternalMsg](256) { stash =>
          Behaviors.setup[InternalMsg] { context =>
            Behaviors.withTimers { timers =>
              val now = System.currentTimeMillis()
              build(outerCtx.self, context, timers, stash).enterIdle(
                ActorTelemetry(createdAtMs = now, lastActivityAtMs = now, lastDataAtMs = now))
            }
          }
        }
      )
    }

  /** Stateless transition kernel capturing immutable actor references, graph factory, and [[TableActorPolicy]]. */
  final private class Kernel(
      entitySelf: ActorRef[Command],
      context: ActorContext[InternalMsg],
      timers: TimerScheduler[InternalMsg],
      stash: StashBuffer[InternalMsg],
      graph: () => TableCdcGraph,
      shard: Option[ActorRef[ClusterSharding.ShardCommand]],
      tableIdOpt: Option[String],
      policy: TableActorPolicy) {

    import policy.{autoRecoverOnPush, idlePassivateAfter, maxTransientRetries, runCatchUp, runSnapshot}

    // Graph construction and materialization are blocking JDBC work. Keep them off the actor
    // dispatcher; WorkerGuardian supplies the bounded `cdc-graph-activation` executor.
    private val graphEc: ExecutionContext = policy.graphEc.getOrElse(context.executionContext)

    private val ignoreReply: ActorRef[Reply] = context.system.ignoreRef[Reply]

    private def errorSummary(err: Throwable): String = TableActorSupport.errorSummary(err)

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
        diagOverride: Option[String] = None): ActorInspectionReply =
      TableActorSupport.buildInspection(entitySelf, context, behaviorState, tel, policy, materializedOpt, diagOverride)

    private def handleFailureOrRetry(
        error: Throwable,
        stage: String,
        wasStreaming: Boolean,
        replyTo: Option[ActorRef[Reply]],
        tel: ActorTelemetry): Behavior[InternalMsg] =
      TableActorSupport.classifyFailure(error, stage, tel.retryAttempt, context, policy) match {
        case TableActorSupport.ScheduleRetry(nextAttempt, backoffSec, _, reason) =>
          replyTo.foreach(_ ! Failed(reason))
          timers.startSingleTimer(AutoRetryTimerKey, AutoRetryTick(wasStreaming), backoffSec.seconds)
          suspended(reason, wasStreaming = wasStreaming, isPaused = false, tel.withRetry(nextAttempt, reason))
        case TableActorSupport.PermanentPause(_, reason) =>
          replyTo.foreach(_ ! Failed(reason))
          suspended(reason, wasStreaming = wasStreaming, isPaused = true, tel.withDiagnostic(reason))
      }

    /** Exhaustive wire-command handler for transitional states (`initializing`, `catchingUp`, `recovering`, `stopping`). */
    private def transitionalWireFallback(
        cmd: Command,
        phase: TablePhase,
        reason: Option[String],
        busyLabel: String,
        tel: ActorTelemetry,
        allowPassivateStop: Boolean = true): Behavior[InternalMsg] = {
      val passivateRequested =
        TableActorSupport.replyTransitionalCommand(cmd, entitySelf, context, phase, reason, busyLabel, tel, policy)
      if (passivateRequested && allowPassivateStop) Behaviors.stopped else Behaviors.same
    }

    def enterIdle(tel: ActorTelemetry): Behavior[InternalMsg] = {
      scheduleIdlePassivation()
      idle(tel)
    }

    private def idle(tel: ActorTelemetry): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case msg @ External(cmd) =>
          val nextTel = tel.onMessage()
          cmd match {
            case Start(replyTo) =>
              cancelIdlePassivation()
              runSnapshot.fold(materializeDirect(replyTo, nextTel))(fn => startSnapshot(fn, Some(replyTo), nextTel))
            case StartRecovered(replyTo) =>
              cancelIdlePassivation()
              startRecovery(replyTo, nextTel, fallbackToIdleOnFail = maxTransientRetries <= 0)
            case Resume(replyTo, recoverOnly) =>
              // Same durable distinction as the suspended state: an initialised table resumes from the journal.
              if (recoverOnly) entitySelf ! StartRecovered(replyTo) else entitySelf ! Start(replyTo)
              idle(nextTel)
            case Pause(reason, replyTo) =>
              cancelIdlePassivation()
              replyTo ! PausedReply(reason)
              suspended(reason, wasStreaming = false, isPaused = true, nextTel.withDiagnostic(reason))
            case Stop(replyTo) =>
              replyTo ! Stopped
              enterIdle(nextTel)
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
              replyTo ! buildInspection("Idle", tel, None)
              Behaviors.same
            case Passivate =>
              cancelIdlePassivation()
              Behaviors.stopped

            case PushCapturedGroups(_, _) | PushCompressedBatch(_) =>
              autoRecoverOnPush match {
                case Some(checkFn) =>
                  cancelIdlePassivation()
                  context.pipeToSelf(checkFn()) {
                    case Success(ok) => PushAutoRecoverDecision(ok)
                    case Failure(_)  => PushAutoRecoverDecision(false)
                  }
                  awaitingPushAutoRecover(Vector(msg), nextTel)
                case None =>
                  idle(nextTel)
              }
          }

        case IdleTimeout =>
          shard.foreach(_ ! ClusterSharding.Passivate(entitySelf))
          Behaviors.same

        case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
            MaterializeFailed(_, _, _) =>
          Behaviors.same

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | StopCompleted(_, _) |
            PauseDrainCompleted(_, _) | PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) |
            PushAutoRecoverDecision(_) =>
          Behaviors.same
      }

    private def extractPushedGroups(
        msgs: Vector[External]): (Vector[cn.xuyinyin.magic.cdc.model.PushedCaptureGroup], ActorTelemetry => ActorTelemetry) = {
      val out           = Vector.newBuilder[cn.xuyinyin.magic.cdc.model.PushedCaptureGroup]
      var arteryBatches = 0L
      var arteryBytes   = 0L
      var lastTp        = Option.empty[String]
      msgs.foreach {
        case External(PushCapturedGroups(_, groups)) =>
          out ++= groups
          groups.reverseIterator.flatMap(_.traceparent).nextOption().foreach(tp => lastTp = Some(tp))
        case External(PushCompressedBatch(packed)) =>
          val unpacked = CapturePayloadCodec.unpackPushBatch(packed.compressedBytes)
          out ++= unpacked
          arteryBatches += 1L
          arteryBytes += packed.compressedBytes.length.toLong
          packed.traceparent
            .orElse(unpacked.reverseIterator.flatMap(_.traceparent).nextOption())
            .foreach(tp => lastTp = Some(tp))
        case _ => ()
      }
      val groups = out.result()
      val updateTel: ActorTelemetry => ActorTelemetry = { base =>
        if (groups.isEmpty) base
        else
          base.copy(
            lastDataAtMs = System.currentTimeMillis(),
            arteryPushBatches = base.arteryPushBatches + arteryBatches,
            arteryCompressedBytes = base.arteryCompressedBytes + arteryBytes,
            pushedGroupsOffered = base.pushedGroupsOffered + groups.size.toLong,
            lastTraceparent = lastTp.orElse(base.lastTraceparent)
          )
      }
      (groups, updateTel)
    }

    private def buildGraphFuture(): Future[TableCdcGraph] =
      policy.graphAsync match {
        case Some(asyncFn) =>
          try asyncFn()
          catch { case NonFatal(err) => Future.failed(err) }
        case None =>
          Future(scala.concurrent.blocking(graph()))(graphEc)
      }

    private def awaitingPushAutoRecover(
        bufferedPushes: Vector[External],
        tel: ActorTelemetry): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case PushAutoRecoverDecision(true) =>
          val (seededPushes, applyPushTel) = extractPushedGroups(bufferedPushes)
          startRecovery(ignoreReply, applyPushTel(tel), fallbackToIdleOnFail = false, initialPushes = seededPushes)

        case PushAutoRecoverDecision(false) =>
          stash.unstashAll(enterIdle(tel))

        case pushMsg @ External(PushCapturedGroups(_, _) | PushCompressedBatch(_)) =>
          val bounded = if (bufferedPushes.size < 64) bufferedPushes :+ pushMsg else bufferedPushes
          awaitingPushAutoRecover(bounded, tel.onMessage())

        case other @ External(_) =>
          if (!stash.isFull) stash.stash(other)
          Behaviors.same

        case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
            MaterializeFailed(_, _, _) =>
          Behaviors.same

        case IdleTimeout | RecoveryStarted(_, _) | RecoveryFailed(_, _) |
            StreamCompleted(_) | StopCompleted(_, _) | PauseDrainCompleted(_, _) | PhaseAdvanced(_, _) |
            PhaseFailed(_, _, _) | AutoRetryTick(_) =>
          Behaviors.same
      }

    private def startRecovery(
        replyTo: ActorRef[Reply],
        tel: ActorTelemetry,
        fallbackToIdleOnFail: Boolean,
        initialPushes: Vector[cn.xuyinyin.magic.cdc.model.PushedCaptureGroup] = Vector.empty): Behavior[InternalMsg] =
      launchRecovery(System.nanoTime(), replyTo, tel, fallbackToIdleOnFail, initialPushes, pendingStop = None)

    private def launchRecovery(
        token: Long,
        replyTo: ActorRef[Reply],
        tel: ActorTelemetry,
        fallbackToIdleOnFail: Boolean,
        initialPushes: Vector[cn.xuyinyin.magic.cdc.model.PushedCaptureGroup],
        pendingStop: Option[(Option[ActorRef[Reply]], Boolean)]): Behavior[InternalMsg] = {
      timers.cancel(RecoveryRetryTimerKey)
      val fut = buildGraphFuture().flatMap(_.materializeRecovered(initialPushes)(graphEc))(graphEc)
      context.pipeToSelf(fut) {
        case Success(value) => RecoveryStarted(value, replyTo)
        case Failure(error) => RecoveryFailed(replyTo, error)
      }
      recovering(tel, fallbackToIdleOnFail, pendingStop, token, retrying = false, initialPushes = initialPushes)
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

    // Sharding must not see Terminated while a previous incarnation can still advance the Journal.
    private def drainBootstrap(tel: ActorTelemetry, phase: TablePhase): Behavior[InternalMsg] = {
      policy.requestHandoff()
      Behaviors.receiveMessage {
        case PhaseAdvanced(_, reply) =>
          reply.foreach(_ ! Failed("table handoff"))
          Behaviors.stopped
        case PhaseFailed(_, _, reply) =>
          reply.foreach(_ ! Failed("table handoff"))
          Behaviors.stopped
        case External(cmd) => transitionalWireFallback(cmd, phase, None, "draining", tel, allowPassivateStop = false)
        case _ => Behaviors.same
      }
    }

    private def initializing(tel: ActorTelemetry): Behavior[InternalMsg] = Behaviors.receiveMessage {
      case External(Passivate) => drainBootstrap(tel, TablePhase.Initializing)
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

      case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
          MaterializeFailed(_, _, _) =>
        Behaviors.same

      case PhaseAdvanced(_, _) | RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) |
          StopCompleted(_, _) | PauseDrainCompleted(_, _) | AutoRetryTick(_) | PushAutoRecoverDecision(_) |
          IdleTimeout =>
        Behaviors.same
    }

    private def catchingUp(tel: ActorTelemetry): Behavior[InternalMsg] = Behaviors.receiveMessage {
      case External(Passivate) => drainBootstrap(tel, TablePhase.CatchingUp)
      case PhaseAdvanced(nextPhase, replyTo) if nextPhase == TablePhase.Streaming =>
        replyTo.fold(materializeQuiet(tel))(r => materializeDirect(r, tel))

      case PhaseFailed(error, stage, replyTo) =>
        handleFailureOrRetry(error, stage, wasStreaming = false, replyTo, tel)

      case External(cmd) =>
        transitionalWireFallback(cmd, TablePhase.CatchingUp, None, "catching up", tel.onMessage())

      case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
          MaterializeFailed(_, _, _) =>
        Behaviors.same

      case PhaseAdvanced(_, _) | RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) |
          StopCompleted(_, _) | PauseDrainCompleted(_, _) | AutoRetryTick(_) | PushAutoRecoverDecision(_) |
          IdleTimeout =>
        Behaviors.same
    }

    private def recovering(
        tel: ActorTelemetry,
        fallbackToIdleOnFail: Boolean,
        pendingStop: Option[(Option[ActorRef[Reply]], Boolean)],
        token: Long,
        retrying: Boolean,
        initialPushes: Vector[cn.xuyinyin.magic.cdc.model.PushedCaptureGroup]): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case RecoveryStarted(materialized, replyTo) =>
          timers.cancel(RecoveryRetryTimerKey)
          pendingStop match {
            case Some((stopReplyOpt, terminate)) =>
              stash.clear()
              replyTo ! Failed("table graph stopped during recovery")
              context.pipeToSelf(materialized.stop())(_ => StopCompleted(stopReplyOpt, terminate))
              stopping(tel)
            case None =>
              watchCompletion(materialized)
              replyTo ! Started
              stash.unstashAll(enterStreaming(materialized, tel.clearFailure))
          }

        case RecoveryFailed(replyTo, error) =>
          val msg = errorSummary(error)
          pendingStop match {
            case Some((stopReplyOpt, terminate)) =>
              timers.cancel(RecoveryRetryTimerKey)
              stash.clear()
              replyTo ! Failed(msg)
              stopReplyOpt.foreach(_ ! Stopped)
              if (terminate) Behaviors.stopped else enterIdle(tel.withDiagnostic(msg))
            case None if isCapacityWait(error) =>
              context.log.debug("TableActor recovery waiting for per-pod admission: {}", msg.take(240))
              timers.startSingleTimer(
                RecoveryRetryTimerKey,
                RecoveryRetryTick(token, replyTo, fallbackToIdleOnFail, initialPushes),
                250.millis)
              recovering(tel.withDiagnostic(msg), fallbackToIdleOnFail, None, token, retrying = true, initialPushes)
            case None =>
              timers.cancel(RecoveryRetryTimerKey)
              stash.clear()
              if (!fallbackToIdleOnFail && maxTransientRetries > 0)
                handleFailureOrRetry(error, "recover-stream", wasStreaming = true, Some(replyTo), tel)
              else {
                replyTo ! Failed(msg)
                enterIdle(tel.withDiagnostic(msg))
              }
          }

        case RecoveryRetryTick(tickToken, replyTo, tickFallback, tickPushes) if tickToken == token && retrying =>
          pendingStop match {
            case Some((stopReplyOpt, terminate)) =>
              timers.cancel(RecoveryRetryTimerKey)
              stash.clear()
              replyTo ! Failed("table graph stopped during recovery")
              stopReplyOpt.foreach(_ ! Stopped)
              if (terminate) Behaviors.stopped else enterIdle(tel)
            case None =>
              launchRecovery(token, replyTo, tel, tickFallback, tickPushes, pendingStop = None)
          }

        case External(Stop(stopReply)) =>
          pendingStop match {
            case Some(_) =>
              stopReply ! Stopped
              Behaviors.same
            case None =>
              stash.clear()
              recovering(
                tel.onMessage(),
                fallbackToIdleOnFail,
                Some((Some(stopReply), false)),
                token,
                retrying,
                Vector.empty)
          }

        case External(Passivate) =>
          val merged = pendingStop match {
            case Some((stopReplyOpt, _)) => Some((stopReplyOpt, true))
            case None                    => Some((None, true))
          }
          stash.clear()
          recovering(tel.onMessage(), fallbackToIdleOnFail, merged, token, retrying, Vector.empty)

        case msg @ External(PushCapturedGroups(_, _) | PushCompressedBatch(_)) =>
          if (pendingStop.isEmpty && !stash.isFull) stash.stash(msg)
          Behaviors.same

        case External(cmd) =>
          transitionalWireFallback(
            cmd,
            TablePhase.Initializing,
            None,
            "recovering",
            tel.onMessage(),
            allowPassivateStop = false)

        case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
            MaterializeFailed(_, _, _) =>
          Behaviors.same

        case PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | StreamCompleted(_) | StopCompleted(_, _) |
            PauseDrainCompleted(_, _) | AutoRetryTick(_) | PushAutoRecoverDecision(_) | IdleTimeout =>
          Behaviors.same
      }

    private def materializeDirect(replyTo: ActorRef[Reply], tel: ActorTelemetry): Behavior[InternalMsg] =
      startMaterialize(Some(replyTo), pauseOnFailure = false, tel)

    private def materializeQuiet(tel: ActorTelemetry): Behavior[InternalMsg] =
      startMaterialize(None, pauseOnFailure = true, tel)

    /**
     * Builds and materializes the graph off the actor dispatcher. Both steps are JDBC-heavy
     * (`discoverSecondaryUniqueKeys`, schema-evolution bootstrap, journal registration), so doing
     * them synchronously here used to park one actor-dispatcher thread per waking table and made
     * the restart wave look like a connection-timeout storm.
     */
    private def startMaterialize(
        replyTo: Option[ActorRef[Reply]],
        pauseOnFailure: Boolean,
        tel: ActorTelemetry): Behavior[InternalMsg] =
      launchMaterialize(System.nanoTime(), replyTo, pauseOnFailure, tel, pendingStop = None)

    private def launchMaterialize(
        token: Long,
        replyTo: Option[ActorRef[Reply]],
        pauseOnFailure: Boolean,
        tel: ActorTelemetry,
        pendingStop: Option[(Option[ActorRef[Reply]], Boolean)]): Behavior[InternalMsg] = {
      timers.cancel(MaterializeRetryTimerKey)
      val fut = buildGraphFuture().map(g => scala.concurrent.blocking(g.materialize()))(graphEc)
      context.pipeToSelf(fut) {
        case Success(value) => MaterializeCompleted(value, replyTo)
        case Failure(error) => MaterializeFailed(error, replyTo, pauseOnFailure)
      }
      materializing(tel, pendingStop, token, retrying = false)
    }

    /**
     * `AdmissionBusy` here means the per-pod state or activation permit pool is full. It is a
     * capacity wait, not a table fault: retrying must not consume the transient-retry budget, and
     * `pauseOnFailure` (the quiet post-bootstrap path) must not turn a busy pod into a dead table.
     */
    private def isCapacityWait(error: Throwable): Boolean = {
      val failure = ExecutionFailure.from(error, "materialize")
      failure.code == ExecutionFailure.AdmissionBusy && failure.releaseConfirmed
    }

    /**
     * Materialization is asynchronous, so `Stop`/`Passivate` can arrive before the graph exists.
     * They are remembered and applied to the materialized graph (instead of dropping the graph on
     * the floor while its journal keeps running). Mirrors `recovering`, but merges a `Stop` with
     * `Passivate` instead of letting the later command erase the earlier reply.
     */
    private def materializing(
        tel: ActorTelemetry,
        pendingStop: Option[(Option[ActorRef[Reply]], Boolean)],
        token: Long,
        retrying: Boolean): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case MaterializeCompleted(materialized, replyTo) =>
          timers.cancel(MaterializeRetryTimerKey)
          pendingStop match {
            case Some((stopReplyOpt, terminate)) =>
              stash.clear()
              replyTo.foreach(_ ! Failed("table graph stopped during materialization"))
              context.pipeToSelf(materialized.stop())(_ => StopCompleted(stopReplyOpt, terminate))
              stopping(tel)
            case None =>
              watchCompletion(materialized)
              replyTo.foreach(_ ! Started)
              stash.unstashAll(enterStreaming(materialized, tel.clearFailure))
          }

        case MaterializeFailed(error, replyTo, pauseOnFailure) =>
          pendingStop match {
            case Some((stopReplyOpt, terminate)) =>
              timers.cancel(MaterializeRetryTimerKey)
              stash.clear()
              val msg = errorSummary(error)
              replyTo.foreach(_ ! Failed(msg))
              stopReplyOpt.foreach(_ ! Stopped)
              if (terminate) Behaviors.stopped else enterIdle(tel.withDiagnostic(msg))
            case None if isCapacityWait(error) =>
              val msg = errorSummary(error)
              context.log.debug("TableActor materialization waiting for per-pod admission: {}", msg.take(240))
              timers.startSingleTimer(
                MaterializeRetryTimerKey,
                MaterializeRetryTick(token, replyTo, pauseOnFailure),
                1.second)
              materializing(tel.withDiagnostic(msg), None, token, retrying = true)
            case None =>
              timers.cancel(MaterializeRetryTimerKey)
              stash.clear()
              val msg = errorSummary(error)
              if (pauseOnFailure) suspended(msg, wasStreaming = false, isPaused = true, tel.withDiagnostic(msg))
              else {
                replyTo.foreach(_ ! Failed(error.toString))
                enterIdle(tel.withDiagnostic(msg))
              }
          }

        case MaterializeRetryTick(tickToken, replyTo, pauseOnFailure) if tickToken == token && retrying =>
          pendingStop match {
            case Some((stopReplyOpt, terminate)) =>
              // No graph was built, so stop immediately instead of waiting for another retry.
              timers.cancel(MaterializeRetryTimerKey)
              stopReplyOpt.foreach(_ ! Stopped)
              if (terminate) Behaviors.stopped else enterIdle(tel)
            case None =>
              launchMaterialize(token, replyTo, pauseOnFailure, tel, pendingStop = None)
          }

        case External(Stop(stopReply)) =>
          pendingStop match {
            case Some(_) =>
              // A stop is already pending; acknowledge this caller instead of overwriting the
              // first reply (or passivation's terminate flag).
              stopReply ! Stopped
              Behaviors.same
            case None =>
              stash.clear()
              materializing(tel.onMessage(), Some((Some(stopReply), false)), token, retrying)
          }

        case External(Passivate) =>
          val merged = pendingStop match {
            case Some((stopReplyOpt, _)) => Some((stopReplyOpt, true))
            case None                    => Some((None, true))
          }
          stash.clear()
          materializing(tel.onMessage(), merged, token, retrying)

        case msg @ External(PushCapturedGroups(_, _) | PushCompressedBatch(_)) =>
          if (pendingStop.isEmpty && !stash.isFull) stash.stash(msg)
          Behaviors.same

        case External(cmd) =>
          transitionalWireFallback(
            cmd,
            TablePhase.Initializing,
            None,
            "materializing",
            tel.onMessage(),
            allowPassivateStop = false)

        case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | RecoveryStarted(_, _) |
            RecoveryFailed(_, _) | StreamCompleted(_) | StopCompleted(_, _) | PauseDrainCompleted(_, _) |
            PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) | PushAutoRecoverDecision(_) | IdleTimeout =>
          Behaviors.same
      }

    private def enterStreaming(materialized: TableGraphMaterialized, tel: ActorTelemetry): Behavior[InternalMsg] = {
      scheduleIdlePassivation()
      streaming(materialized, tel.touchData())
    }

    private def streaming(materialized: TableGraphMaterialized, tel: ActorTelemetry): Behavior[InternalMsg] =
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
              scheduleIdlePassivation()
              val tp = groups.reverseIterator.flatMap(_.traceparent).nextOption()
              streaming(materialized, tel.onGroupsPushed(groups.size, traceparentOpt = tp))

            case PushCompressedBatch(packed) =>
              val unpacked = CapturePayloadCodec.unpackPushBatch(packed.compressedBytes)
              materialized.offerPushed(unpacked)
              scheduleIdlePassivation()
              val tp = packed.traceparent.orElse(unpacked.reverseIterator.flatMap(_.traceparent).nextOption())
              streaming(
                materialized,
                tel.onGroupsPushed(unpacked.size, packed.compressedBytes.length.toLong, isArteryBatch = true, tp))

            case Pause(reason, replyTo) =>
              cancelIdlePassivation()
              context.pipeToSelf(materialized.stop())(_ => PauseDrainCompleted(reason, replyTo))
              stoppingToPaused(reason, replyTo, wasStreaming = true, tel.onMessage())

            case Stop(replyTo) =>
              cancelIdlePassivation()
              context.pipeToSelf(materialized.stop())(_ => StopCompleted(Some(replyTo), terminate = false))
              stopping(tel.onMessage())

            case Resume(replyTo, _) =>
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
              replyTo ! buildInspection("StreamingActive", tel, Some(materialized))
              Behaviors.same
          }

        case IdleTimeout =>
          val lastActiveMs = math.max(tel.lastDataAtMs, materialized.runtimeStats().lastCommitAtMs)
          val idleForMs    = math.max(0L, System.currentTimeMillis() - lastActiveMs)
          idlePassivateAfter match {
            case Some(d) if idleForMs < d.toMillis =>
              timers.startSingleTimer(IdleTimerKey, IdleTimeout, math.max(50L, d.toMillis - idleForMs).millis)
              Behaviors.same
            case _ =>
              shard.foreach(_ ! ClusterSharding.Passivate(entitySelf))
              Behaviors.same
          }

        case StreamCompleted(Right(_)) =>
          Behaviors.same

        case StreamCompleted(Left(error)) =>
          cancelIdlePassivation()
          handleFailureOrRetry(error, "table-stream", wasStreaming = true, None, tel)

        case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
            MaterializeFailed(_, _, _) =>
          Behaviors.same

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StopCompleted(_, _) | PauseDrainCompleted(_, _) |
            PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) | PushAutoRecoverDecision(_) =>
          Behaviors.same
      }

    private def stoppingToPaused(
        reason: String,
        replyTo: ActorRef[Reply],
        wasStreaming: Boolean,
        tel: ActorTelemetry): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case PauseDrainCompleted(_, _) =>
          replyTo ! PausedReply(reason)
          suspended(reason, wasStreaming = wasStreaming, isPaused = true, tel.withDiagnostic(reason))

        case External(cmd) =>
          transitionalWireFallback(
            cmd,
            TablePhase.Stopping,
            Some(reason),
            "stopping",
            tel.onMessage(),
            allowPassivateStop = false)

        case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
            MaterializeFailed(_, _, _) =>
          Behaviors.same

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | StopCompleted(_, _) |
            PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) | PushAutoRecoverDecision(_) | IdleTimeout =>
          Behaviors.same
      }

    private def suspended(
        reason: String,
        wasStreaming: Boolean,
        isPaused: Boolean,
        tel: ActorTelemetry): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case AutoRetryTick(tickWasStreaming) if !isPaused =>
          if (tickWasStreaming) startRecovery(ignoreReply, tel, fallbackToIdleOnFail = false)
          else runSnapshot.fold(materializeQuiet(tel))(fn => startSnapshot(fn, None, tel))

        case External(cmd) =>
          val nextTel = tel.onMessage()
          cmd match {
            case Resume(replyTo, recoverOnly) =>
              timers.cancel(AutoRetryTimerKey)
              val resetTel = nextTel.clearFailure
              // `wasStreaming` is actor-local: it is gone after passivation or a worker restart. A table that
              // had already completed its bootstrap must therefore resume from the journal, not re-run the
              // snapshot - the caller supplies that durable fact as `recoverOnly`.
              if (wasStreaming || recoverOnly) startRecovery(replyTo, resetTel, fallbackToIdleOnFail = isPaused)
              else
                runSnapshot.fold(materializeDirect(replyTo, resetTel))(fn => startSnapshot(fn, Some(replyTo), resetTel))

            case Pause(newReason, replyTo) =>
              timers.cancel(AutoRetryTimerKey)
              replyTo ! PausedReply(newReason)
              suspended(newReason, wasStreaming = wasStreaming, isPaused = true, nextTel.withDiagnostic(newReason))

            case Stop(replyTo) =>
              timers.cancel(AutoRetryTimerKey)
              replyTo ! Stopped
              enterIdle(nextTel.clearFailure)
            case RemotePause(newReason) =>
              timers.cancel(AutoRetryTimerKey)
              suspended(newReason, wasStreaming = wasStreaming, isPaused = true, nextTel.withDiagnostic(newReason))
            case RemoteResume(_) =>
              entitySelf ! Resume(ignoreReply)
              suspended(reason, wasStreaming, isPaused, nextTel)
            case RemoteStop(_) =>
              timers.cancel(AutoRetryTimerKey)
              enterIdle(nextTel.clearFailure)
            case Status(replyTo) =>
              replyTo ! Running(false)
              suspended(reason, wasStreaming, isPaused, nextTel)
            case GetPhase(replyTo) =>
              val phase =
                if (isPaused) TablePhase.Paused else if (wasStreaming) TablePhase.Streaming else TablePhase.Initializing
              replyTo ! PhaseReply(phase, Some(reason))
              suspended(reason, wasStreaming, isPaused, nextTel)
            case InspectActor(replyTo) =>
              val label = if (isPaused) "Paused" else "RetryingBackoff"
              replyTo ! buildInspection(label, tel, None, Some(reason))
              Behaviors.same
            case Passivate =>
              timers.cancel(AutoRetryTimerKey)
              Behaviors.stopped
            case Start(replyTo) =>
              val detail = if (isPaused) s"paused: $reason" else s"retrying after transient error: $reason"
              replyTo ! Failed(s"table graph is $detail")
              suspended(reason, wasStreaming, isPaused, nextTel)
            case StartRecovered(replyTo) =>
              val detail = if (isPaused) s"paused: $reason" else s"retrying after transient error: $reason"
              replyTo ! Failed(s"table graph is $detail")
              suspended(reason, wasStreaming, isPaused, nextTel)

            case PushCapturedGroups(_, _) | PushCompressedBatch(_) | WakeStart(_) =>
              suspended(reason, wasStreaming, isPaused, nextTel)
          }

        case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
            MaterializeFailed(_, _, _) =>
          Behaviors.same

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | StopCompleted(_, _) |
            PauseDrainCompleted(_, _) | PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) |
            PushAutoRecoverDecision(_) | IdleTimeout =>
          Behaviors.same
      }

    private def stopping(tel: ActorTelemetry, sawPushDuringPassivate: Boolean = false): Behavior[InternalMsg] =
      Behaviors.receiveMessage {
        case StopCompleted(replyTo, terminate) =>
          replyTo.foreach(_ ! Stopped)
          if (terminate) {
            stash.clear()
            if (sawPushDuringPassivate) {
              tableIdOpt.foreach { tid =>
                val sys = context.system
                sys.scheduler.scheduleOnce(
                  25.millis,
                  () => {
                    try ClusterSharding(sys).entityRefFor(TableCdcSharding.TypeKey, tid) ! WakeStart()
                    catch { case NonFatal(_) => () } // swallowed: best-effort wake after passivation; the reconciler re-wakes this table on its next tick
                  }
                )(sys.executionContext)
              }
            }
            Behaviors.stopped
          } else {
            stash.unstashAll(enterIdle(tel.onMessage()))
          }

        case External(PushCapturedGroups(_, _) | PushCompressedBatch(_)) =>
          stopping(tel.onMessage(), sawPushDuringPassivate = true)

        case msg @ External(WakeStart(_) | RemoteResume(_)) =>
          if (!stash.isFull) stash.stash(msg)
          stopping(tel, sawPushDuringPassivate = true)

        case External(cmd) =>
          transitionalWireFallback(
            cmd,
            TablePhase.Stopping,
            None,
            "stopping",
            tel.onMessage(),
            allowPassivateStop = false)

        case MaterializeRetryTick(_, _, _) | RecoveryRetryTick(_, _, _, _) | MaterializeCompleted(_, _) |
            MaterializeFailed(_, _, _) =>
          Behaviors.same

        case RecoveryStarted(_, _) | RecoveryFailed(_, _) | StreamCompleted(_) | PauseDrainCompleted(_, _) |
            PhaseAdvanced(_, _) | PhaseFailed(_, _, _) | AutoRetryTick(_) | PushAutoRecoverDecision(_) | IdleTimeout =>
          Behaviors.same
      }
  }
}
