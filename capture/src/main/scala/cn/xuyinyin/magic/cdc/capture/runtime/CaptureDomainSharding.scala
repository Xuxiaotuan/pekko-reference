package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.config.CdcPlatformSettings
import cn.xuyinyin.magic.cdc.model.CborSerializable

import org.apache.pekko.actor.typed._
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.ShardingEnvelope
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity, EntityRef, EntityTypeKey}
import org.apache.pekko.cluster.typed.{ClusterSingleton, ClusterSingletonSettings, SingletonActor}

import scala.concurrent.duration._
import scala.concurrent.{Future, blocking}
import scala.util.{Failure, Success}

/**
 * Non-blocking Pekko Cluster Sharding coordinator for capture domains (`captureId`).
 *
 * Design invariants:
 *   - **Zero JDBC on Actor Dispatcher**: `startDomain`, `tickDomainHeartbeat`, `tickDomainGc`, and
 *     `stopDomain` execute strictly on `runtime.domainBlockingEc` and report back via `context.pipeToSelf`.
 *   - **Pure Actor Timers (`Behaviors.withTimers`)**: 1s lease renewal & subscription reconciliation plus
 *     15s three-tier log GC are owned directly by each active `CaptureDomainActor` (zero Java `ScheduledExecutorService`).
 */
object CaptureDomainSharding {

  sealed trait Command     extends CborSerializable
  case object EnsureActive extends Command
  case object RetryAcquire extends Command
  case object StopDomain   extends Command

  sealed private trait InternalCmd
  final private case class Wire(cmd: Command)                     extends InternalCmd
  final private case class ActivationCompleted(acquired: Boolean) extends InternalCmd
  final private case class ActivationFailed(reason: String)       extends InternalCmd
  private case object HeartbeatTick                               extends InternalCmd
  final private case class HeartbeatDone(stillActive: Boolean)    extends InternalCmd
  private case object GcTick                                      extends InternalCmd
  private case object GcDone                                      extends InternalCmd
  private case object StopCompleted                               extends InternalCmd

  sealed private trait ActivatorCommand
  private case object ReconcileDomainsTick extends ActivatorCommand

  private case object RetryTimerKey
  private case object HeartbeatTimerKey
  private case object GcTimerKey
  private case object InitTickKey
  private case object PeriodicTickKey

  /**
   * First reconcile after this node is elected activator.
   *
   * This, not the lease retry, was the dominant term in failover latency: on election the activator
   * waited 2s before sending the first `EnsureActive`, and a measured handoff spent 2.03s of its 3.49s
   * inside exactly that window (singleton identified at `t+1.51s`, first activation attempt at
   * `t+3.49s`). Reconciling almost immediately removes it.
   */
  private val InitReconcileDelay: FiniteDuration = 200.millis

  /** Steady-state reconcile cadence; only needs to catch tables added out of band. */
  private val PeriodicReconcileInterval: FiniteDuration = 5.seconds

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("pekko-cdc-capture-domain")

  private val wireInterceptor: BehaviorInterceptor[Command, InternalCmd] =
    new BehaviorInterceptor[Command, InternalCmd] {
      override def aroundReceive(
          ctx: TypedActorContext[Command],
          msg: Command,
          target: BehaviorInterceptor.ReceiveTarget[InternalCmd]): Behavior[InternalCmd] =
        target(ctx, Wire(msg))
    }

  private def domainBehavior(captureId: String, runtime: CdcCaptureRuntime): Behavior[Command] =
    Behaviors.intercept(() => wireInterceptor)(
      Behaviors.setup[InternalCmd] { context =>
        Behaviors.withTimers { timers =>
          def startActiveDomainTimers(): Unit = {
            timers.cancel(RetryTimerKey)
            timers.startTimerAtFixedRate(HeartbeatTimerKey, HeartbeatTick, 1.second)
            timers.startTimerAtFixedRate(GcTimerKey, GcTick, 15.seconds)
          }

          def cancelActiveDomainTimers(): Unit = {
            timers.cancel(HeartbeatTimerKey)
            timers.cancel(GcTimerKey)
          }

          def launchAsyncActivation(busyAttempts: Int): Behavior[InternalCmd] = {
            cancelActiveDomainTimers()
            timers.cancel(RetryTimerKey)
            val fut = Future(blocking(runtime.startDomain(captureId)))(runtime.domainBlockingEc)
            context.pipeToSelf(fut) {
              case Success(acquired) => ActivationCompleted(acquired)
              case Failure(err)      => ActivationFailed(Option(err.getMessage).getOrElse(err.toString))
            }
            activating(stopRequested = false, busyAttempts)
          }

          def launchAsyncStop(): Behavior[InternalCmd] = {
            timers.cancelAll()
            val fut = Future(blocking(runtime.stopDomain(captureId)))(runtime.domainBlockingEc)
            context.pipeToSelf(fut)(_ => StopCompleted)
            stopping()
          }

          /**
           * Arms the next self-probe and waits.
           *
           * A standby pod must not depend on the activator singleton to be told to try. Measured on this
           * cluster, election cost a gossip convergence round of ~2 s during which the standby received
           * nothing at all — even though the outgoing pod had already closed its Debezium engine and
           * released the source lock 150 ms after the delete. That window was the largest single term in
           * a takeover, larger than the lease retry the policy was written for.
           *
           * Racing standbys stay safe: ownership is decided by `acquireCapture` (`SELECT ... FOR UPDATE`,
           * only from `STOPPED`/`RELEASED`) and by the MySQL `GET_LOCK` itself, so a loser backs off. The
           * probe only reads one row to decide whether a real attempt is worth it.
           */
          def enterStandby(busyAttempts: Int): Behavior[InternalCmd] = {
            timers.startSingleTimer(RetryTimerKey, Wire(RetryAcquire), HandoffRetryPolicy.ProbeIntervalMs.millis)
            standby(busyAttempts)
          }

          def standby(busyAttempts: Int): Behavior[InternalCmd] = Behaviors.receiveMessage {
            case Wire(EnsureActive) =>
              // The activator has looked at the catalogue and wants this domain live: attempt regardless
              // of the cheap gate, because it also covers waking a domain nobody has ever claimed.
              if (runtime.isDomainActive(captureId)) {
                startActiveDomainTimers()
                active(hbInFlight = false, gcInFlight = false)
              } else launchAsyncActivation(busyAttempts)

            case Wire(RetryAcquire) =>
              if (runtime.isDomainActive(captureId)) {
                startActiveDomainTimers()
                active(hbInFlight = false, gcInFlight = false)
              } else if (runtime.domainOwnershipTakeable(captureId)) {
                launchAsyncActivation(busyAttempts)
              } else enterStandby(busyAttempts)

            case Wire(StopDomain) =>
              launchAsyncStop()

            case ActivationCompleted(_) | ActivationFailed(_) | HeartbeatTick | HeartbeatDone(_) | GcTick | GcDone |
                StopCompleted =>
              Behaviors.same
          }

          def activating(stopRequested: Boolean, busyAttempts: Int): Behavior[InternalCmd] =
            Behaviors.receiveMessage {
            case ActivationCompleted(true) =>
              if (stopRequested) launchAsyncStop()
              else {
                context.log.info("Sharded CaptureDomainActor activated captureId={} on this Capture Pod", captureId)
                startActiveDomainTimers()
                active(hbInFlight = false, gcInFlight = false)
              }

            case ActivationCompleted(false) =>
              if (stopRequested) launchAsyncStop()
              else {
                val next  = busyAttempts + 1
                val delay = HandoffRetryPolicy.busyDelayMs(next)
                context.log.info(
                  "Capture lease busy during handoff; retrying in {}ms captureId={} attempts={}",
                  Long.box(delay),
                  captureId,
                  Int.box(next))
                timers.startSingleTimer(RetryTimerKey, Wire(RetryAcquire), delay.millis)
                standby(next) // already armed above; enterStandby would duplicate the timer
              }

            case ActivationFailed(reason) =>
              if (stopRequested) launchAsyncStop()
              else {
                // An exception is not a handoff: keep the conservative cadence and do not consume the
                // fast-retry budget, so a later genuine handoff still gets its full window.
                context.log.warn("CaptureDomainActor activation deferred captureId={} reason={}", captureId, reason)
                timers.startSingleTimer(RetryTimerKey, Wire(RetryAcquire), HandoffRetryPolicy.failureDelayMs.millis)
                standby(busyAttempts)
              }

            case Wire(StopDomain) =>
              activating(stopRequested = true, busyAttempts)

            case Wire(EnsureActive) | Wire(RetryAcquire) | HeartbeatTick | HeartbeatDone(_) | GcTick | GcDone |
                StopCompleted =>
              Behaviors.same
          }

          def active(hbInFlight: Boolean, gcInFlight: Boolean): Behavior[InternalCmd] =
            Behaviors
              .receiveMessage[InternalCmd] {
                case HeartbeatTick =>
                  if (hbInFlight) Behaviors.same
                  else {
                    context.pipeToSelf(runtime.tickDomainHeartbeatAsync(captureId)) {
                      case Success(ok) => HeartbeatDone(ok)
                      case Failure(_)  => HeartbeatDone(runtime.isDomainActive(captureId))
                    }
                    active(hbInFlight = true, gcInFlight = gcInFlight)
                  }

                case HeartbeatDone(stillActive) =>
                  if (!stillActive) {
                    cancelActiveDomainTimers()
                    // We just lost activity, most likely to a successor: a fresh handoff window is due.
                    enterStandby(busyAttempts = 0)
                  } else active(hbInFlight = false, gcInFlight = gcInFlight)

                case GcTick =>
                  if (gcInFlight) Behaviors.same
                  else {
                    val fut = Future(blocking(runtime.tickDomainGc(captureId)))(runtime.domainBlockingEc)
                    context.pipeToSelf(fut)(_ => GcDone)
                    active(hbInFlight = hbInFlight, gcInFlight = true)
                  }

                case GcDone =>
                  active(hbInFlight = hbInFlight, gcInFlight = false)

                case Wire(EnsureActive) | Wire(RetryAcquire) =>
                  if (!runtime.isDomainActive(captureId)) launchAsyncActivation(busyAttempts = 0)
                  else Behaviors.same

                case Wire(StopDomain) =>
                  launchAsyncStop()

                case ActivationCompleted(_) | ActivationFailed(_) | StopCompleted =>
                  Behaviors.same
              }
              .receiveSignal { case (_, PostStop) =>
                Future(blocking(runtime.stopDomain(captureId)))(runtime.domainBlockingEc)
                Behaviors.same
              }

          def stopping(): Behavior[InternalCmd] = Behaviors.receiveMessage {
            case StopCompleted =>
              Behaviors.stopped
            case Wire(_) | ActivationCompleted(_) | ActivationFailed(_) | HeartbeatTick | HeartbeatDone(_) | GcTick |
                GcDone =>
              Behaviors.same
          }

          enterStandby(busyAttempts = 0)
        }
      }
    )

  def init(
      system: ActorSystem[_],
      settings: CdcPlatformSettings,
      runtime: CdcCaptureRuntime): ActorRef[ShardingEnvelope[Command]] = {
    runtime.ensureInitialized()
    val region = ClusterSharding(system).init(
      Entity(TypeKey)(entityCtx => domainBehavior(entityCtx.entityId, runtime))
        .withRole("capture")
        .withStopMessage(StopDomain)
    )

    val activator: Behavior[ActivatorCommand] = Behaviors.setup { _ =>
      Behaviors.withTimers { timers =>
        timers.startSingleTimer(InitTickKey, ReconcileDomainsTick, InitReconcileDelay)
        timers.startTimerAtFixedRate(PeriodicTickKey, ReconcileDomainsTick, PeriodicReconcileInterval)
        Behaviors.receiveMessage { case ReconcileDomainsTick =>
          settings.captures.foreach { c =>
            entityRef(system, c.id) ! EnsureActive
          }
          Behaviors.same
        }
      }
    }

    ClusterSingleton(system).init(
      SingletonActor(activator, "pekko-cdc-capture-domain-activator")
        .withSettings(ClusterSingletonSettings(system).withRole("capture"))
    )

    region
  }

  def entityRef(system: ActorSystem[_], captureId: String): EntityRef[Command] =
    ClusterSharding(system).entityRefFor(TypeKey, captureId)
}
