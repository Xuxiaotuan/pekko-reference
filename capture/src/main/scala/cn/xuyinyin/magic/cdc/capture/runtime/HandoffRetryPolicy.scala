package cn.xuyinyin.magic.cdc.capture.runtime

/**
 * Retry cadence for `CaptureDomainActor` activation, tuned for lease handoff.
 *
 * Activation can report "lease busy" for two very different reasons, and they want opposite cadences:
 *
 *   - **Handoff.** The pod that owned the capture is terminating, and its MySQL session keeps holding
 *     `GET_LOCK` for the second or two the JVM needs to exit. The lock frees itself almost immediately,
 *     so retrying every 2 s throws away up to 2 s of that window for nothing. Measured on a two-node
 *     footprint, the takeover paid a full 2 s of that backoff on every sample.
 *   - **Genuine steady state.** Another live pod owns the capture and will keep owning it for hours.
 *     Polling fast here would burn state-database round trips forever for no benefit.
 *
 * So the first [[HandoffBudget]] attempts run at [[HandoffIntervalMs]] — enough wall clock to cover a
 * normal pod termination — and anything past that falls back to [[SteadyIntervalMs]]. A failed attempt
 * (an exception rather than a busy lease) is a different class of problem and keeps the conservative
 * [[FailureIntervalMs]]; failures do not consume the handoff budget.
 *
 * Connection cost is not the constraint here: `CdcConnectionPool` caches one `HikariDataSource` per
 * `(role, url, user)`, so a fast retry reuses the pooled connections instead of opening new ones.
 */
private[cdc] object HandoffRetryPolicy {

  /**
   * Cadence of the *cheap* standby probe: one primary-key read of the owner row, no source connection.
   *
   * A standby cannot use [[HandoffIntervalMs]] as a full-attempt cadence without doing real work every
   * 200 ms forever, so it gates on the owner row first and only runs the expensive acquisition path when
   * that row says the lease is free, released, or expired.
   */
  val ProbeIntervalMs: Long = 200L

  /** Fast poll while a terminating owner may still be holding the source lock. */
  val HandoffIntervalMs: Long = 200L

  /** Fast attempts before falling back; `15 x 200 ms` covers a normal pod termination. */
  val HandoffBudget: Int = 15

  /** Steady-state cadence once the handoff window is over. */
  val SteadyIntervalMs: Long = 2000L

  /** Activation raised an exception; back off conservatively instead of hammering. */
  val FailureIntervalMs: Long = 3000L

  /** Wall clock the fast window can cover before falling back to steady state. */
  def handoffWindowMs: Long = HandoffBudget.toLong * HandoffIntervalMs

  /** Delay before the next attempt, after `busyAttempts` consecutive busy results. */
  def busyDelayMs(busyAttempts: Int): Long =
    if (busyAttempts < HandoffBudget) HandoffIntervalMs else SteadyIntervalMs

  /** Delay after an activation exception. Never faster than steady state. */
  def failureDelayMs: Long = math.max(FailureIntervalMs, SteadyIntervalMs)
}
