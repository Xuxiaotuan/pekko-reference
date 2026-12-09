package cn.xuyinyin.magic.cdc.capture.runtime

import java.util.concurrent.ConcurrentHashMap

private[runtime] object ReconcileGate {
  sealed trait Decision
  case object Admit                                extends Decision
  final case class Coalesced(runningForMillis: Long) extends Decision
  final case class TakeOver(runningForMillis: Long)  extends Decision
}

/**
 * Admission control for one reconciliation tick per capture, with a *deadline* on the tick.
 *
 * Why this exists at all: reconciliation is coalesced so that a burst of heartbeats cannot run several ticks
 * over the same projection rows at once. The previous implementation was a bare
 * `ConcurrentHashMap.newKeySet` — `add` refused a second tick, and `remove` in a `finally` released it.
 *
 * That is correct only if a tick always finishes. It is the *only* producer of capture-side subscriptions
 * (`CaptureSubscriptionReconciler.reconcileSubscriptions` calls `reader.subscribe`), and it runs on the domain
 * heartbeat path (`CdcCaptureRuntime.tickDomainHeartbeatAsync`). So one tick that blocks on a JDBC call or a
 * reader handshake stops every later tick **permanently and silently**: the busy flag is never released, every
 * subsequent `scheduleReconcile` is dropped without a log line, and newly submitted tables sit in `QUEUED`
 * while the worker retries `CAPTURE_SUBSCRIPTION_NOT_READY` until its recovery budget runs out.
 *
 * Observed exactly that on the cluster: `dyn_h1` was materialised at `03:04:07`, `dyn_h2` and `dyn_h3` were
 * submitted afterwards and never were, both capture pods logged nothing at all for fifteen minutes, and only a
 * capture restart resumed reconciliation.
 *
 * A lease fixes both halves: a tick that has been running longer than [[stuckAfterMillis]] no longer blocks a
 * new one (the new tick wins and the caller is told it took over, so the stall is *reported* rather than
 * silently tolerated), and while a healthy tick runs, dropped ticks are counted so a burst is distinguishable
 * from a wedge.
 */
private[runtime] final class ReconcileGate(stuckAfterMillis: Long = 30000L) {
  import ReconcileGate._

  require(stuckAfterMillis > 0L, "stuckAfterMillis must be positive")

  /**
   * `captureId -> startedAtMillis` of the tick currently believed to be running.
   *
   * The value type is `java.lang.Long`, not `Long`, on purpose: with `ConcurrentHashMap[String, Long]` the
   * compiler unboxes `putIfAbsent`'s `null` ("no previous value") into `0L`, which made the *first* tick of a
   * capture look like a tick that had started at epoch 0 and therefore was taken over immediately. Seven tests
   * failed on exactly that before the value type was boxed, which is the point of writing them first.
   */
  private val running = new ConcurrentHashMap[String, java.lang.Long]()

  /**
   * Attempts to become the running tick for `captureId`.
   *
   * `TakeOver` is returned when the recorded tick is older than the deadline. It is deliberately not a silent
   * `Admit`: the caller must log it, because a takeover means the previous tick is presumed wedged, and that is
   * the single most useful fact an operator can be given here.
   */
  def tryEnter(captureId: String, nowMillis: Long): Decision = {
    val previous = running.putIfAbsent(captureId, java.lang.Long.valueOf(nowMillis))
    if (previous == null) Admit
    else {
      val startedAt  = previous.longValue()
      val runningFor = math.max(0L, nowMillis - startedAt)
      if (runningFor >= stuckAfterMillis) {
        // Replace only if nobody else replaced it in the meantime; if the value moved, another caller already
        // took over and this one is a plain coalesce.
        if (running.replace(captureId, java.lang.Long.valueOf(startedAt), java.lang.Long.valueOf(nowMillis)))
          TakeOver(runningFor)
        else Coalesced(runningFor)
      } else Coalesced(runningFor)
    }
  }

  /** Releases the tick. Safe to call even if the ticket was taken over. */
  def exit(captureId: String): Unit = { running.remove(captureId); () }

  /** Milliseconds the tick for `captureId` has been running, if one is recorded. */
  def runningForMillis(captureId: String, nowMillis: Long): Option[Long] =
    Option(running.get(captureId)).map(started => math.max(0L, nowMillis - started.longValue()))
}
