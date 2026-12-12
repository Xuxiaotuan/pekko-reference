package cn.xuyinyin.magic.cdc.capture.guard

import cn.xuyinyin.magic.cdc.sharedlog.store.CaptureStartupEvidence

import scala.util.control.NonFatal

import java.lang.management.ManagementFactory
import java.util.UUID
import javax.management.ObjectName
import spray.json._
import scala.jdk.CollectionConverters._

/** Runtime-only observations. Existing persistence payloads and SDK offsets are unchanged. */
final case class CaptureCheckpoint(status: String, value: Option[String], reason: Option[String] = None)
object CaptureCheckpoint {
  val missing: CaptureCheckpoint = CaptureCheckpoint("MISSING", None)

  def decode(captureId: String, rows: Vector[(String, String)]): CaptureCheckpoint = {
    if (rows.isEmpty) return missing
    try {
      require(rows.size == 1, "checkpoint partition is not unique")
      val (key, value) = rows.head
      require(
        key.parseJson == JsArray(JsString(captureId), JsObject("server" -> JsString(captureId))),
        "checkpoint partition mismatch")
      val f = value.parseJson.asJsObject.fields
      require(
        f.get("file").exists { case JsString(s) => s.matches(".+\\.[0-9]+"); case _ => false },
        "checkpoint file missing")
      require(
        f.get("pos").exists { case JsNumber(n) => n.isValidLong && n >= 4; case _ => false },
        "checkpoint position invalid")
      Vector("row", "event").foreach(k =>
        require(
          f.get(k).forall { case JsNumber(n) => n.isValidLong && n >= 0; case _ => false },
          "checkpoint skip invalid"))
      val status = f.get("snapshot") match {
        case Some(JsString("INITIAL"))                               => "INITIAL"
        case None | Some(JsBoolean(false)) | Some(JsString("false")) => "COMPLETE"
        case _ => throw new IllegalArgumentException("unknown checkpoint snapshot state")
      }
      CaptureCheckpoint(status, Some(value))
    } catch { case NonFatal(_) => CaptureCheckpoint("INVALID", None, Some("CHECKPOINT_INVALID")) }
  }
}

final case class CaptureRecoveryFacts(
    existingDomain: Boolean,
    hasEvidence: Boolean,
    hasBoundaries: Boolean,
    hasUnboundMarkers: Boolean,
    controlPresent: Boolean,
    historyPresent: Boolean,
    checkpoint: CaptureCheckpoint,
    coverageVerified: Boolean)

object CaptureStartupGuard {
  /**
   * Cold-start liveness bound. After a full capture restart there may be no live consumer traffic
   * (all existing tables are idle), so `durableAck <= confirmedAck` can never be proven by a fresh
   * confirmation. The durable ACK chain is still cryptographically verified and replay from `D` is
   * idempotent, so admission falls back to `durableAck > floor` after this grace window instead of
   * blocking every new subscription forever.
   */
  val AdmissionGraceMillis: Long = 30000L

  /**
   * Start-up verdicts that mean "the platform is not ready yet", not "the state is inconsistent".
   *
   * These may be re-evaluated once the domain looks better; `CHECKPOINT_UNCOVERED` is deliberately absent, because
   * covering that again requires the data to be covered, not the clock to move.
   */
  val RetryableReasons: Set[String] = Set("CONTROL_TABLE_MISSING", "CHECKPOINT_MISSING", "CAPTURE_STARTING")

  def classify(f: CaptureRecoveryFacts): Option[String] = {
    if (f.existingDomain && !f.controlPresent) Some("CONTROL_TABLE_MISSING")
    else if (f.checkpoint.status == "INVALID") Some("CHECKPOINT_INVALID")
    else if (f.hasBoundaries && f.checkpoint.status == "INITIAL") Some("INITIAL_WITH_COMMITMENT")
    else if (f.hasUnboundMarkers) Some("UNBOUND_MARKER_UNPROVEN")
    else if ((f.hasEvidence || f.hasBoundaries) && f.checkpoint.status == "MISSING") Some("CHECKPOINT_MISSING")
    else if ((f.hasEvidence || f.hasBoundaries || f.checkpoint.status == "COMPLETE") && !f.historyPresent)
      Some("SCHEMA_HISTORY_MISSING")
    else if (f.checkpoint.status != "MISSING" && !f.coverageVerified) Some("CHECKPOINT_UNCOVERED")
    else None
  }

  def ready(
      snapshot: String,
      loaded: String,
      current: CaptureCheckpoint,
      floor: Long,
      durableAck: Long,
      confirmedAck: Long): Boolean =
    (snapshot == "COMPLETED" || (snapshot == "SKIPPED" && loaded == "COMPLETE")) && current.status == "COMPLETE" &&
      durableAck > floor && durableAck <= confirmedAck
}

/**
  * One start-up state per capture inside a JVM.
  *
  * Re-activation builds a new `SharedMySQLCapture`, and each used to carry its own state. The observable effect was
  * contradictory logs from the same pod: one instance reporting `admitted an empty domain`, while the reconciler -
  * which still held the previous instance - answered every subscription with `CAPTURE_STARTING`. Measured on
  * 2026-12-11 after the state database was recreated: `CaptureDomainActor activated`, admission repeatedly admitted,
  * and 500 tasks stayed `QUEUED` with `reconciliation deferred ... CAPTURE_STARTING`.
  *
  * A pod owns at most one capture domain, so the state belongs to the capture, not to whichever reader object
  * happens to be current. Keying by capture id makes the two views agree; a real restart is a new JVM, so nothing
  * stale survives.
  */
object CaptureStartupState {
  private val shared = new java.util.concurrent.ConcurrentHashMap[String, CaptureStartupState]()

  def forCapture(captureId: String, graceMillis: Long): CaptureStartupState =
    shared.computeIfAbsent(captureId, _ => new CaptureStartupState(UUID.randomUUID().toString, graceMillis))

  /**
   * Starts a new attempt, replacing whatever the previous activation left behind.
   *
   * Without this, `computeIfAbsent` hands every later reader the *first* state created in the JVM - the one owned by
   * an activation that no longer observes anything, which therefore stays `STARTING` forever. That is the mirror
   * image of the problem this object was introduced to fix, and it is what kept the reconciler refusing
   * subscriptions after the domain had already admitted.
   */
  def begin(captureId: String, graceMillis: Long): CaptureStartupState = {
    val fresh = new CaptureStartupState(UUID.randomUUID().toString, graceMillis)
    begin(captureId, fresh)
    fresh
  }

  /** Only publish the local attempt after the reader has acquired the owner lock. */
  private[capture] def begin(captureId: String, attempt: CaptureStartupState): Unit = {
    shared.put(captureId, attempt)
    ()
  }
}

final class CaptureStartupState(attempt: String, admissionGraceMillis: Long = CaptureStartupGuard.AdmissionGraceMillis) {
  private val log = org.slf4j.LoggerFactory.getLogger(classOf[CaptureStartupState])

  private var current    = CaptureStartupEvidence(attempt, "NEW", None, "MISSING", "UNKNOWN", "MISSING", 0, 0, 0)
  private var startingAt = System.currentTimeMillis()
  private var loggedStall = false

  def evidence: CaptureStartupEvidence = synchronized(current)

  def starting(loaded: String, floor: Long): Unit = synchronized {
    if (current.phase == "NEW") {
      startingAt = System.currentTimeMillis()
      current = current.copy(phase = "STARTING", loadedCheckpoint = loaded, ackFloor = floor)
    }
  }

  def pause(reason: String): Unit = synchronized {
    if (current.phase != "STOPPING") current = current.copy(phase = "PAUSED_UNPROVEN", reasonCode = Some(reason))
  }

  def fail(): Unit = synchronized {
    if (current.phase != "STOPPING" && current.phase != "PAUSED_UNPROVEN")
      current = current.copy(phase = "FAILED", reasonCode = Some("CAPTURE_FAILED"))
  }

  def stop(): Unit = synchronized { current = current.copy(phase = "STOPPING", reasonCode = Some("CAPTURE_STOPPING")) }

  def observed(snapshot: String, checkpoint: CaptureCheckpoint, durable: Long, confirmed: Long): Unit = synchronized {
    /**
     * A start-up verdict taken while the state domain was still being created must not be permanent.
     *
     * `classify` runs against whatever exists at that instant. When the state schema is being created (or a table is
     * still missing for a moment) it returns `CONTROL_TABLE_MISSING` / `CHECKPOINT_MISSING`, which calls `pause`.
     * That phase was terminal for `observed`, so the domain stayed `PAUSED_UNPROVEN` - and every subscription was
     * rejected with `CAPTURE_STARTING` - even after the table showed up a second later. Observed on 2026-12-11 after
     * recreating the state database: pods ready, HTTP 200, domain stuck for >10 minutes, restarting the pods did not
     * help because the same transient verdict landed in the same instant.
     *
     * Only reasons that describe "not yet", never "inconsistent": a coverage failure (`CHECKPOINT_UNCOVERED`) still
     * pins the domain, because resuming there would skip data.
     */
    val retryable = current.phase == "PAUSED_UNPROVEN" &&
      CaptureStartupGuard.RetryableReasons.contains(current.reasonCode.getOrElse(""))
    if (Set("STARTING", "ADMISSION_READY").contains(current.phase) || retryable) {
      val strict =
        CaptureStartupGuard.ready(snapshot, current.loadedCheckpoint, checkpoint, current.ackFloor, durable, confirmed)
      val graceElapsed = (System.currentTimeMillis() - startingAt) >= admissionGraceMillis
      val progressed          = durable > current.ackFloor
      val noConsumersAtFloor   = durable == current.ackFloor && durable > 0L && confirmed == 0L
      val durableOnly =
        !strict && current.phase == "STARTING" && (progressed || noConsumersAtFloor) && graceElapsed
      /**
       * Why `noConsumersAtFloor` exists: when a reader is already streaming and no consumer has ever confirmed
       * anything, the floor and the checkpoint are sampled from the same ACK head - measured on 2026-12-11:
       * `durableAck=27237 ackFloor=27237 confirmedAck=0 snapshot=SKIPPED`. Waiting for `durable > floor` there waits
       * for a consumer that cannot exist until a subscription is admitted, which is the empty-domain deadlock one
       * level up. A consumer that *does* exist but has not confirmed past the floor is a different situation and is
       * still refused (see EmptyDomainAdmissionSpec).
       */
      /**
       * Why `>=` and not `>`: a live reader samples the floor and the checkpoint from the same ACK head, so they are
       * equal - measured on 2026-12-11: `durableAck=27237 ackFloor=27237 confirmedAck=0 snapshot=SKIPPED`. With a
       * strict `>` nothing could ever be admitted: no consumer confirmed the position, and the position cannot exceed
       * the floor it was sampled at. Equality means "the verified chain covers exactly where we started", which is
       * consistent; a lower durable would be a rollback and is still refused.
       */
      /**
       * A brand-new domain has nothing to be consistent with.
       *
       * `durable > ackFloor` is the right test when there is history: it proves some consumer has confirmed a position
       * past the point this attempt started from. On an empty deployment both are `0`, so the test is `0 > 0` and
       * admission can never become ready - and because the *first* subscription is what makes a snapshot run and a
       * consumer exist, the system deadlocks before it can accept its first table. Observed on a freshly initialised
       * state instance: `subs=0 consumers=0 log=0` while the reconciler logged `CAPTURE_STARTING` indefinitely.
       *
       * The grace window is still required, so a domain that is momentarily empty because it is *starting* is not
       * admitted ahead of its first observation.
       */
    val emptyDomain = current.ackFloor == 0L && durable == 0L
      val freshDomain = !strict && (current.phase == "STARTING" || retryable) && emptyDomain && graceElapsed
      val allowed     = strict || durableOnly || freshDomain
      /*
       * Admission is a latch, not a per-sample verdict.
       *
       * Every observation used to recompute `allowed` and write the phase back, so a single non-matching sample - and
       * there is one on every heartbeat while the snapshot is `UNKNOWN` and no checkpoint exists yet - put the phase
       * back to `STARTING`. The domain then admitted and un-admitted many times a second: the logs showed
       * `admitted an empty domain` over and over while the reconciler kept catching the collapsed phase and refused
       * every subscription with `CAPTURE_STARTING`. `requireAdmission` is a sample of this field, so admission has to
       * be stable once granted.
       *
       * Revoking admission stays explicit: `pause`, `fail` and `stop` set their own phases, and a later observation
       * cannot silently take it back.
       */
      val staysAdmitted = current.phase == "ADMISSION_READY"
      if (!allowed && !staysAdmitted && !loggedStall) {
        loggedStall = true
        log.warn(
          "CDC capture admission still starting: phase={} snapshot={} loadedCheckpoint={} currentCheckpoint={} " +
            "ackFloor={} durable={} confirmed={} graceElapsed={} strict={} durableOnly={} freshDomain={}",
          current.phase,
          snapshot,
          current.loadedCheckpoint,
          checkpoint.status,
          Long.box(current.ackFloor),
          Long.box(durable),
          Long.box(confirmed),
          Boolean.box(graceElapsed),
          Boolean.box(strict),
          Boolean.box(durableOnly),
          Boolean.box(freshDomain))
      }
      if (freshDomain)
        log.warn(
          "CDC capture admission admitted an empty domain after {}ms: ackFloor=0 durable=0, so there is no history " +
            "this attempt could be inconsistent with. snapshot={} checkpoint={}",
          Long.box(System.currentTimeMillis() - startingAt),
          snapshot,
          checkpoint.status)
      if (durableOnly)
        log.warn(
          "CDC capture admission used the durable ACK chain after {}ms without a live consumer confirmation: " +
            "snapshot={} checkpoint={} entryFloor={} durable={} confirmed={}",
          Long.box(System.currentTimeMillis() - startingAt),
          snapshot,
          checkpoint.status,
          Long.box(current.ackFloor),
          Long.box(durable),
          Long.box(confirmed))
      current = current.copy(
        phase = if (allowed || staysAdmitted) "ADMISSION_READY" else "STARTING",
        reasonCode = if (allowed || staysAdmitted) None else Some("CAPTURE_STARTING"),
        snapshot = snapshot,
        currentCheckpoint = checkpoint.status,
        durableAck = durable,
        confirmedAck = confirmed)
    }
  }
}

/** Debezium 3.6.1 metrics, scoped to a namespace absent before this single Engine attempt. */
trait CaptureSnapshotMonitor {
  def beforeStart(): Unit

  def status: String

  def streamingConnected: Option[Boolean] = None
}
object CaptureSnapshotMonitor {
  def platform(captureId: String): CaptureSnapshotMonitor = new CaptureSnapshotMonitor {
    private val server = ManagementFactory.getPlatformMBeanServer
    private def names = server
      .queryNames(new ObjectName("debezium.mysql:*"), null)
      .asScala
      .toVector
      .filter(n => Option(n.getKeyProperty("server")).contains(captureId))
    def beforeStart(): Unit = {
      // Unregister any stale MBeans left behind by a prior shard incarnation in the same JVM
      // (called only after exclusive MySQL GET_LOCK ownership has already been proven).
      names.foreach { n =>
        try server.unregisterMBean(n)
        catch { case NonFatal(_) => () } // swallowed: unregistering a stale MBean left by a prior incarnation; absence is the normal case
      }
    }
    override def streamingConnected: Option[Boolean] = try {
      val streaming = names.filter(n => Option(n.getKeyProperty("context")).contains("streaming"))
      if (streaming.size != 1) None
      else
        server.getAttribute(streaming.head, "Connected") match {
          case v: java.lang.Boolean => Some(v.booleanValue())
          case _                    => None
        }
    } catch { case NonFatal(_) => None }
    def status: String = try {
      val snapshot = names.filter(n => Option(n.getKeyProperty("context")).contains("snapshot"))
      if (snapshot.size != 1) "UNKNOWN"
      else {
        def flag(name: String) = server.getAttribute(snapshot.head, name) == java.lang.Boolean.TRUE
        if (flag("SnapshotAborted")) "ABORTED"
        else if (flag("SnapshotRunning")) "RUNNING"
        else if (flag("SnapshotCompleted")) "COMPLETED"
        else if (flag("SnapshotSkipped")) "SKIPPED"
        else "UNKNOWN"
      }
    } catch { case NonFatal(_) => "UNKNOWN" }
  }
}
