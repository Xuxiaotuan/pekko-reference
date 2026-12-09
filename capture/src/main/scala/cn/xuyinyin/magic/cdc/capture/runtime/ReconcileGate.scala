package cn.xuyinyin.magic.cdc.capture.runtime

import java.util.concurrent.ConcurrentHashMap

private[runtime] object ReconcileGate {
  sealed trait Decision
  case object Admit                                  extends Decision
  final case class Coalesced(runningForMillis: Long) extends Decision
  final case class Stuck(runningForMillis: Long)     extends Decision
}

/**
 * Detects a reconcile tick that has been running far longer than it should, and reports it.
 *
 * Reconciliation is coalesced so that a burst of heartbeats cannot run several ticks over the same projection
 * rows at once. The original implementation was a bare
 * `ConcurrentHashMap.newKeySet` — `add` refused a second tick, `remove` in a `finally` released it — which is
 * correct only if a tick always finishes.
 *
 * It is the *only* producer of capture-side subscriptions (`reconcileSubscriptions` calls `reader.subscribe`) and
 * it runs on the domain heartbeat path, so one tick that never returns means every later tick is dropped, with no
 * log line at all, and newly submitted tables sit in `QUEUED` while the worker retries
 * `CAPTURE_SUBSCRIPTION_NOT_READY` until its budget runs out. Observed on the cluster: `dyn_h1` was materialised,
 * `dyn_h2` and `dyn_h3` were submitted seconds later and never were, both capture pods logged nothing for fifteen
 * minutes, and only a restart resumed reconciliation.
 *
 * **This gate reports the stall; it deliberately does not start a second tick.** My first version did — a
 * `TakeOver` decision ran a fresh `reconcileSubscriptions` beside the wedged one — and that made the outage worse:
 * each takeover opened another control-database connection, the pool is small (`maxPoolSize = 3` for the master
 * control pool), and once it was exhausted every API call that touched the store blocked forever. The public API
 * then accepted TCP connections and never answered a single request, including `/health`, while `/ready` still
 * returned 200 — the capture `bench-110` image did exactly that within two minutes, and `bench-93` had not. So the
 * concurrency here must stay at one tick, and the real fix belongs in the tick: its JDBC work needs bounded
 * statement and connection-acquire timeouts so that "running forever" is not reachable in the first place.
 */
private[runtime] final class ReconcileGate(stuckAfterMillis: Long = 30000L) {
  import ReconcileGate._

  require(stuckAfterMillis > 0L, "stuckAfterMillis must be positive")

  /**
   * `captureId -> startedAtMillis` of the tick currently believed to be running.
   *
   * The value type is `java.lang.Long`, not `Long`, on purpose: with `ConcurrentHashMap[String, Long]` the
   * compiler unboxes `putIfAbsent`'s `null` ("no previous value") into `0L`, which made the *first* tick of a
   * capture look like a tick that had started at epoch 0 and therefore was reported as stuck immediately.
   */
  private val running = new ConcurrentHashMap[String, java.lang.Long]()

  /** Attempts to become the running tick for `captureId`. */
  def tryEnter(captureId: String, nowMillis: Long): Decision = {
    val previous = running.putIfAbsent(captureId, java.lang.Long.valueOf(nowMillis))
    if (previous == null) Admit
    else {
      val runningFor = math.max(0L, nowMillis - previous.longValue())
      if (runningFor >= stuckAfterMillis) Stuck(runningFor) else Coalesced(runningFor)
    }
  }

  /** Releases the tick. Safe to call even if the tick was reported stuck. */
  def exit(captureId: String): Unit = { running.remove(captureId); () }

  /** Milliseconds the tick for `captureId` has been running, if one is recorded. */
  def runningForMillis(captureId: String, nowMillis: Long): Option[Long] =
    Option(running.get(captureId)).map(started => math.max(0L, nowMillis - started.longValue()))
}
