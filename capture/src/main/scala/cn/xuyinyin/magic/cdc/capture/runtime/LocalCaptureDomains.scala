package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.config.CdcPlatformSettings

import com.typesafe.config.Config
import org.apache.pekko.actor.typed._
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import scala.concurrent.duration._
import scala.concurrent.{Future, blocking}
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

/**
 * One local capture-domain actor per configured capture, on **every** capture-role pod.
 *
 * Why this replaced `CaptureDomainSharding`
 * -----------------------------------------
 * The sharded version was correct but structurally slow: a Cluster Sharding entity has a single
 * active incarnation, so the idle pod hosted *no actor at all* and could not observe anything. It
 * learned that it was wanted only when gossip removed the dead member and the shard was re-allocated
 * here — measured at **~2.1 s** of a takeover, and outside this codebase's control.
 *
 * Ownership never actually needed the cluster: it is a row in `pekko_cdc_capture_owner_v1` plus the
 * session-scoped MySQL `GET_LOCK`. So every pod now runs a local actor that polls those two things
 * directly ([[CaptureOwnershipClassifier]], default every 200 ms), and the first pod whose probe says
 * [[CaptureOwnership.Takeable]] attempts `startDomain`. Racing pods stay safe: `acquireCapture` is a
 * `SELECT ... FOR UPDATE` that only leaves `STOPPED`/`RELEASED`, and `markCaptureActive` fences the
 * loser, so a race costs a wasted attempt and never a second reader.
 *
 * The single-owner property is unchanged and still guaranteed by the lease row; what disappears is
 * the cluster round trip in front of it.
 */
object LocalCaptureDomains {

  sealed trait Command
  case object StopDomain extends Command

  private sealed trait Internal extends Command
  private case object ProbeTick extends Internal
  private final case class ProbeDone(ownership: CaptureOwnership) extends Internal
  private final case class ActivationCompleted(acquired: Boolean) extends Internal
  private final case class ActivationFailed(reason: String) extends Internal
  private case object HeartbeatTick extends Internal
  private final case class HeartbeatDone(stillActive: Boolean) extends Internal
  private case object GcTick extends Internal
  private case object GcDone extends Internal
  private case object StopCompleted extends Internal

  private case object ProbeTimerKey
  private case object HeartbeatTimerKey
  private case object GcTimerKey

  private val HeartbeatInterval: FiniteDuration = 500.millis
  private val GcInterval: FiniteDuration        = 15.seconds

  /**
   * How often a standby re-reads the ownership row.
   *
   * 200 ms is the whole point of this design: a `SIGKILL`ed owner's `GET_LOCK` disappears with its
   * session, so the probe can see it within one interval instead of waiting for the 5 s lease TTL or
   * for gossip. The cost is two small queries per interval per idle pod (one primary-key read on the
   * owner row, plus one `IS_USED_LOCK` only when the row still looks live); override with
   * `pekko.cdc.capture.handoff.probe-interval-ms`.
   */
  private val DefaultProbeInterval: FiniteDuration = 200.millis

  def probeInterval(config: Config): FiniteDuration =
    if (config.hasPath("pekko.cdc.capture.handoff.probe-interval-ms"))
      math.max(50L, config.getLong("pekko.cdc.capture.handoff.probe-interval-ms")).millis
    else DefaultProbeInterval

  def acquireGraceMillis(config: Config): Long =
    if (config.hasPath("pekko.cdc.capture.handoff.acquire-grace-ms"))
      math.max(1000L, config.getLong("pekko.cdc.capture.handoff.acquire-grace-ms"))
    else CaptureOwnershipClassifier.DefaultAcquireGraceMillis

  /** Spawns one supervised local domain actor per configured capture; returns the supervisor. */
  def init(
      system: ActorSystem[_],
      settings: CdcPlatformSettings,
      runtime: CdcCaptureRuntime): ActorRef[Command] = {
    runtime.ensureInitialized()
    val config         = system.settings.config
    val interval       = probeInterval(config)
    val acquireGraceMs = acquireGraceMillis(config)
    system.log.info(
      "Capture domains run locally on every pod: lease + source-lock election, probe={}ms acquireGrace={}ms",
      interval.toMillis.toString,
      acquireGraceMs.toString)
    system.systemActorOf(
      Behaviors.setup[Command] { context =>
        settings.captures.foreach { capture =>
          context.spawn(
            Behaviors
              .supervise(domainBehavior(capture.id, runtime, interval, acquireGraceMs))
              .onFailure(SupervisorStrategy.restartWithBackoff(1.second, 10.seconds, 0.2)),
            s"capture-domain-${capture.id}")
          ()
        }
        Behaviors.receiveMessage[Command] {
          case StopDomain => Behaviors.stopped
          case _          => Behaviors.same
        }
      },
      "local-capture-domains")
  }

  private def domainBehavior(
      captureId: String,
      runtime: CdcCaptureRuntime,
      probeInterval: FiniteDuration,
      acquireGraceMs: Long): Behavior[Command] =
    Behaviors.setup[Command] { context =>
      Behaviors.withTimers { timers =>

        def armProbe(delay: FiniteDuration): Unit =
          timers.startSingleTimer(ProbeTimerKey, ProbeTick, delay)

        def startActiveTimers(): Unit = {
          timers.cancel(ProbeTimerKey)
          timers.startTimerAtFixedRate(HeartbeatTimerKey, HeartbeatTick, HeartbeatInterval)
          timers.startTimerAtFixedRate(GcTimerKey, GcTick, GcInterval)
        }

        def stopActiveTimers(): Unit = {
          timers.cancel(HeartbeatTimerKey)
          timers.cancel(GcTimerKey)
        }

        def launchActivation(): Behavior[Command] = {
          timers.cancel(ProbeTimerKey)
          context.pipeToSelf(Future(blocking(runtime.startDomain(captureId)))(runtime.domainBlockingEc)) {
            case Success(acquired) => ActivationCompleted(acquired)
            case Failure(err)      => ActivationFailed(Option(err.getMessage).getOrElse(err.toString))
          }
          activating()
        }

        def launchStop(): Behavior[Command] = {
          timers.cancelAll()
          context.pipeToSelf(Future(blocking(runtime.stopDomain(captureId)))(runtime.domainBlockingEc))(_ =>
            StopCompleted)
          stopping()
        }

        def probeOwnership(): CaptureOwnership =
          try runtime.ownershipProbe(captureId, acquireGraceMs)
          catch {
            case NonFatal(err) =>
              CaptureOwnership.ProbeFailed(Option(err.getMessage).getOrElse(err.toString))
          }

        /**
         * Fast cadence while a handoff is plausible, then steady state.
         *
         * An idle standby that has never seen a takeable lease has nothing to hurry for, but one that
         * just lost the lease does: a peer may be restarting for a minute and the second it dies this
         * pod must be the one that notices.
         */
        def nextProbeDelay(busyAttempts: Int): FiniteDuration =
          if (busyAttempts < HandoffRetryPolicy.HandoffBudget) probeInterval
          else math.max(probeInterval.toMillis, HandoffRetryPolicy.SteadyIntervalMs / 2).millis

        /** Waiting for the lease to become takeable; nothing else is running here. */
        def standby(busyAttempts: Int): Behavior[Command] =
          Behaviors.receiveMessage {
            case ProbeTick =>
              context.pipeToSelf(Future(blocking(probeOwnership()))(runtime.domainBlockingEc)) {
                case Success(ownership) => ProbeDone(ownership)
                case Failure(err) =>
                  ProbeDone(CaptureOwnership.ProbeFailed(Option(err.getMessage).getOrElse(err.toString)))
              }
              awaitingProbe(busyAttempts)

            case StopDomain =>
              launchStop()

            case _ =>
              Behaviors.same
          }

        def awaitingProbe(busyAttempts: Int): Behavior[Command] =
          Behaviors.receiveMessage {
            case ProbeDone(CaptureOwnership.Draining) =>
              // CoordinatedShutdown already handed the capture over; do not race the successor to take it back.
              timers.cancelAll()
              Behaviors.stopped

            case ProbeDone(CaptureOwnership.ActiveLocally) =>
              startActiveTimers()
              active(hbInFlight = false, gcInFlight = false)

            case ProbeDone(CaptureOwnership.Takeable) =>
              launchActivation()

            case ProbeDone(CaptureOwnership.ProbeFailed(reason)) =>
              // A failed probe is not evidence of anything. Retry on the conservative cadence.
              context.log.debug("capture ownership probe failed captureId={} reason={}", captureId, reason)
              armProbe(HandoffRetryPolicy.failureDelayMs.millis)
              standby(busyAttempts)

            case ProbeDone(other) =>
              context.log.debug("capture standby captureId={} ownership={}", captureId, other.toString)
              armProbe(nextProbeDelay(busyAttempts))
              standby(busyAttempts)

            case StopDomain =>
              launchStop()

            case _ =>
              Behaviors.same
          }

        def activating(): Behavior[Command] =
          Behaviors.receiveMessage {
            case ActivationCompleted(true) =>
              if (runtime.isDraining) { timers.cancelAll(); Behaviors.stopped }
              else {
                context.log.info(
                  "CaptureDomainActor activated captureId={} on this Capture Pod (local election, probe={}ms)",
                  captureId,
                  probeInterval.toMillis.toString)
                startActiveTimers()
                active(hbInFlight = false, gcInFlight = false)
              }

            case ActivationCompleted(false) =>
              // The lease is still held by a live owner: keep probing while the window is open.
              armProbe(HandoffRetryPolicy.busyDelayMs(1).millis)
              standby(busyAttempts = 1)

            case ActivationFailed(reason) =>
              if (runtime.isDraining) { timers.cancelAll(); Behaviors.stopped }
              else {
                context.log.warn("CaptureDomainActor activation deferred captureId={} reason={}", captureId, reason)
                armProbe(HandoffRetryPolicy.failureDelayMs.millis)
                standby(busyAttempts = 0)
              }

            case StopDomain =>
              launchStop()

            case _ =>
              Behaviors.same
          }

        def active(hbInFlight: Boolean, gcInFlight: Boolean): Behavior[Command] =
          Behaviors
            .receiveMessage[Command] {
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
                  stopActiveTimers()
                  // Lost the lease (or the reader died): a fresh handoff window is due.
                  armProbe(probeInterval)
                  standby(busyAttempts = 0)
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

              case StopDomain =>
                launchStop()

              case _ =>
                Behaviors.same
            }
            .receiveSignal { case (_, PostStop) =>
              stopActiveTimers()
              // Release off-thread: PostStop runs on the actor's dispatcher and `stopDomain` does JDBC.
              Future(blocking(runtime.stopDomain(captureId)))(runtime.domainBlockingEc)
              Behaviors.same
            }

        def stopping(): Behavior[Command] = Behaviors.receiveMessage {
          case StopCompleted => Behaviors.stopped
          case _             => Behaviors.same
        }

        // Probe at once: a pod that boots while the capture is unowned should take it without waiting
        // a full interval, and a pod that boots next to a live owner pays a single read for it.
        armProbe(Duration.Zero)
        standby(busyAttempts = 0)
      }
    }
}
