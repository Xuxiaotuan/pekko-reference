package cn.xuyinyin.magic.cdc.worker.bootstrap

import spray.json._

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-initialization phase clock, used to answer one question that aggregate latency cannot:
 * *which* phase moved when a snapshot took 7.5 s in one run and 11.7 s in the next?
 *
 * Why a registry keyed by bootstrap id instead of a field on [[BootstrapRunner]]
 *
 * The runner is deliberately kept under the 700-line invariant, and every phase that has to be timed
 * lives in a different collaborator (the run loop, the snapshot strategy, the chunk executor). Threading
 * an extra parameter through all of them would touch four signatures for a diagnostic that is only read
 * at `STREAMING`. A bootstrap id is unique per task, so a process-local registry cannot mix two runs up,
 * and the entry is dropped as soon as the timeline has been emitted.
 *
 * The phases are ordered, and each delta is measured against the *previous* phase that was actually
 * marked, so a skipped phase (for example a resumed run with no `B` step) shortens the chain instead of
 * producing a fabricated zero.
 *
 * `SUBMITTED` is marked by the task service, not by the runner: it is the moment the caller's request was
 * accepted and the sharded actor was asked to start. Everything between it and `REGISTERED` (actor spawn,
 * kernel build, journal supervision, JDBC pool warm-up) is latency the caller pays but no bootstrap phase
 * accounts for, which is why a `1.7 s` bootstrap can sit inside a `9 s` end-to-end measurement.
 */
final class SnapshotTimeline private (val bootstrapId: String) {

  /** Ordered phase names. A delta is only emitted between two phases that both exist. */
  val phases: Vector[String] = Vector(
    "ACCEPTED",
    "SUBMITTED",
    "REGISTERED",
    "B_READY",
    "PLAN_START",
    "PLAN_DONE",
    "CHUNKS_DONE",
    "F_READY",
    "ACTIVATED",
    "STREAMING")

  private val origin = System.nanoTime()
  private val marks  = new ConcurrentHashMap[String, Long]()
  private val wall   = new ConcurrentHashMap[String, Long]()

  /** Records the first time this phase is reached; a repeated mark never overwrites the earlier one. */
  def mark(phase: String): Long = {
    val now = System.nanoTime()
    marks.putIfAbsent(phase, now)
    wall.putIfAbsent(phase, System.currentTimeMillis())
    (now - origin) / 1000000L
  }

  /**
   * Wall-clock instant of a phase, in epoch millis.
   *
   * The task API is served by the capture pods while the table entity lives on a worker pod, so the first
   * phases (`ACCEPTED`, `SUBMITTED`) are marked in a *different JVM* from the rest. A `nanoTime` delta
   * cannot cross that boundary; an epoch millisecond can, and these pods share the node's kernel clock.
   * That is what makes "how long did the request sit in `QUEUED`" answerable at all.
   */
  def wallClock(phase: String): Option[Long] = Option(wall.get(phase))

  def wallClockJson: JsObject =
    JsObject(phases.flatMap(p => Option(wall.get(p)).map(v => p -> (JsNumber(v): JsValue))).toMap)

  /** Milliseconds from the first mark to now, for callers that want a running total. */
  def elapsedMillis: Long = (System.nanoTime() - origin) / 1000000L

  def has(phase: String): Boolean = marks.containsKey(phase)

  /** `phase -> millis since the previous marked phase` in declaration order, plus the total. */
  def deltas: Vector[(String, Long)] = {
    val present = phases.filter(marks.containsKey)
    if (present.isEmpty) Vector.empty
    else {
      val first = present.head
      val head  = first -> ((marks.get(first) - origin) / 1000000L)
      head +: present.sliding(2).collect { case Vector(a, b) => b -> ((marks.get(b) - marks.get(a)) / 1000000L) }.toVector
    }
  }

  def toJson: JsObject = JsObject(
    "bootstrapId" -> JsString(bootstrapId),
    "totalMillis" -> JsNumber(elapsedMillis),
    "deltas"      -> JsObject(deltas.map { case (k, v) => k -> (JsNumber(v): JsValue) }.toMap),
    "wallClock"   -> wallClockJson)

  /** The single largest phase delta, which is what a "which phase is the outlier" triage reads first. */
  def slowest: Option[(String, Long)] = deltas.sortBy(-_._2).headOption
}

object SnapshotTimeline {

  private val registry = new ConcurrentHashMap[String, SnapshotTimeline]()

  def of(bootstrapId: String): SnapshotTimeline =
    registry.computeIfAbsent(bootstrapId, id => new SnapshotTimeline(id))

  /** Called once the timeline has been emitted, so a long-lived worker does not accumulate entries. */
  def drop(bootstrapId: String): Unit = registry.remove(bootstrapId)

  def activeCount: Int = registry.size
}
