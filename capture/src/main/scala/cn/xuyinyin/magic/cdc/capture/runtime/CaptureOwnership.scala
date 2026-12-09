package cn.xuyinyin.magic.cdc.capture.runtime

/**
 * What a *local* capture domain should conclude about ownership right now.
 *
 * This exists because the old design asked the cluster instead: `CaptureDomainSharding` is a Cluster
 * Sharding entity with a single active incarnation, so the idle pod hosted no entity, could not
 * observe anything, and only learned that it was wanted after gossip removed the dead member
 * (~2.1 s of a measured handoff). Every capture pod now hosts a local domain actor and asks the
 * lease + the source lock directly, which the standby can do continuously.
 */
sealed trait CaptureOwnership extends Product with Serializable

object CaptureOwnership {

  /** This pod already runs the reader for the capture. */
  case object ActiveLocally extends CaptureOwnership

  /** Nobody is capturing, or the previous owner is provably gone: an attempt is worth making. */
  case object Takeable extends CaptureOwnership

  /** A live owner holds the lease and its source session is still open. */
  case object HeldByLiveOwner extends CaptureOwnership

  /**
   * A peer is inside `startDomain` (state `ACQUIRING`) and has not taken the source lock yet.
   * Stealing here would abort its bootstrap and waste seconds of snapshot work, so wait.
   */
  final case class Initializing(ageMs: Long) extends CaptureOwnership

  /** The probe itself failed (state DB or source unreachable). Do not act on a failed probe. */
  final case class ProbeFailed(cause: String) extends CaptureOwnership

  /** This pod is shutting down: it is handing the capture over and must not re-acquire it. */
  case object Draining extends CaptureOwnership
}

/**
 * Pure decision table for [[CaptureOwnership]], extracted so the matrix can be asserted without a
 * cluster, a MySQL, or a clock.
 *
 * `sourceLockFree` is a *thunk* on purpose: it costs one round trip to the source instance, and it is
 * only needed when the lease row still looks live. That is what makes a 200 ms probe affordable.
 *
 * The ordering matters:
 *   1. an expired TTL is decisive without touching the source;
 *   2. `STOPPED` / `RELEASED` is decisive (a graceful stop released it);
 *   3. `ACQUIRING` inside the grace window is a peer mid-bootstrap, not a corpse;
 *   4. only then does the source lock decide, and it is the only sub-second signal for a `SIGKILL`.
 */
object CaptureOwnershipClassifier {

  /**
   * How long an `ACQUIRING` row is believed to be a live peer.
   *
   * `startDomain` writes `ACQUIRING`, then does store init + startup GC + engine start before
   * `markCaptureActive` flips it to `ACTIVE`; measured at ~2.5 s on the live cluster. 8 s covers it
   * with margin while still bounding how long a pod that died mid-bootstrap keeps the lease hostage.
   */
  val DefaultAcquireGraceMillis = 8000L

  def classify(
      locallyActive: Boolean,
      state: Option[String],
      updatedAt: Option[Long],
      leaseExpiresAt: Option[Long],
      now: Long,
      sourceLockFree: () => Boolean,
      acquireGraceMillis: Long = DefaultAcquireGraceMillis,
      draining: Boolean = false): CaptureOwnership = {
    if (draining) CaptureOwnership.Draining
    else if (locallyActive) CaptureOwnership.ActiveLocally
    else
      state match {
        case None                                         => CaptureOwnership.Takeable
        case Some("STOPPED") | Some("RELEASED")           => CaptureOwnership.Takeable
        // A drain that carries no deadline can only come from a version that cleared the expiry while
        // handing over. It means the owner announced its exit and then died; waiting on its source lock is
        // pointless because MySQL keeps a silently dead session (and its `GET_LOCK`) for hours.
        case Some("DRAINING") if leaseExpiresAt.isEmpty     => CaptureOwnership.Takeable
        case Some("ACQUIRING") if ageMs(updatedAt, now).exists(_ < acquireGraceMillis) =>
          CaptureOwnership.Initializing(ageMs(updatedAt, now).getOrElse(0L))
        case Some(_) if leaseExpiresAt.exists(_ <= now)   => CaptureOwnership.Takeable
        case Some(_) =>
          if (sourceLockFree()) CaptureOwnership.Takeable else CaptureOwnership.HeldByLiveOwner
      }
  }

  private def ageMs(updatedAt: Option[Long], now: Long): Option[Long] =
    updatedAt.map(stamp => math.max(0L, now - stamp))
}
