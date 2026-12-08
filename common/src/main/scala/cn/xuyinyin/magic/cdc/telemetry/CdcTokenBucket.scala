package cn.xuyinyin.magic.cdc.telemetry

import cn.xuyinyin.magic.cdc.config.CdcQosPolicy

import org.apache.pekko.Done
import org.apache.pekko.actor.Scheduler
import org.apache.pekko.pattern.after

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}

/**
 * Lock-free, zero-thread smooth token bucket modeled on virtual ticket timestamps (`nextFreeTicketNanos`).
 *
 * Design invariants:
 *   - **Single `AtomicLong` CAS**: Zero mutexes, zero background refill timers.
 *   - **Bounded `500 ms` burst credit (`maxBurstWindowNanos`)**: Idle streams accumulate at most
 *     half a second of burst tokens so waking cold tables never flood source IOPS.
 *   - **Dynamic hot rate updates**: Changing `ratePerSec` on the next call takes effect immediately
 *     without resetting or reallocating the bucket.
 */
final class CdcTokenBucket(maxBurstWindowNanos: Long = 500000000L) {
  require(maxBurstWindowNanos >= 0L, "maxBurstWindowNanos must be non-negative")

  private val nextFreeTicketNanos = new AtomicLong(0L)

  def reserveDelayNanos(permits: Long, ratePerSec: Long, nowNanos: Long = System.nanoTime()): Long =
    if (permits <= 0L || ratePerSec <= 0L) 0L
    else {
      val intervalNanos = {
        val raw = (BigInt(permits) * BigInt(1000000000L)) / BigInt(ratePerSec)
        raw.min(BigInt(60000000000L)).toLong.max(1L)
      }
      reserveCas(intervalNanos, nowNanos)
    }

  @tailrec
  private def reserveCas(intervalNanos: Long, nowNanos: Long): Long = {
    val cur       = nextFreeTicketNanos.get()
    val minTicket = nowNanos - maxBurstWindowNanos
    val base      = if (cur == 0L) nowNanos else math.max(cur, minTicket)
    val waitNanos = math.max(0L, base - nowNanos)
    val next      = base + intervalNanos
    if (nextFreeTicketNanos.compareAndSet(cur, next)) waitNanos
    else reserveCas(intervalNanos, nowNanos)
  }

  def reset(): Unit = nextFreeTicketNanos.set(0L)
}

/**
 * Hierarchical three-tier (`task:<taskId>` -> `capture:<captureId>` -> `global`) non-blocking QoS limiter.
 *
 * Evaluates all active scopes in lockstep and returns the maximum required backpressure delay across tiers:
 *   - Snapshot chunk threads park on their dedicated blocking/virtual threads while discounting the parked
 *     duration from per-page liveness timeouts.
 *   - Pekko Stream `TableCdcGraph` stages suspend asynchronously via `org.apache.pekko.pattern.after`
 *     with **zero blocked ForkJoinPool threads**.
 */
final class CdcThreeTierQosLimiter(
    policyLookup: String => Option[CdcQosPolicy],
    maxBurstWindowNanos: Long = 500000000L) {

  private val buckets = new ConcurrentHashMap[String, CdcTokenBucket]()

  private def bucketFor(key: String): CdcTokenBucket =
    buckets.computeIfAbsent(key, _ => new CdcTokenBucket(maxBurstWindowNanos))

  private def scopesFor(taskId: String, captureId: String): Vector[String] =
    Vector(s"task:$taskId", s"capture:$captureId", "global")

  def reserveSnapshotDelayNanos(
      taskId: String,
      captureId: String,
      rows: Int,
      bytes: Long,
      nowNanos: Long = System.nanoTime()): Long = {
    if (rows <= 0 && bytes <= 0L) 0L
    else {
      var maxWait = 0L
      scopesFor(taskId, captureId).foreach { sc =>
        policyLookup(sc).foreach { p =>
          if (rows > 0 && p.maxSnapshotRowsPerSec > 0L) {
            val w = bucketFor(sc + "|snapRows").reserveDelayNanos(rows.toLong, p.maxSnapshotRowsPerSec, nowNanos)
            if (w > maxWait) maxWait = w
          }
          if (bytes > 0L && p.maxSnapshotBytesPerSec > 0L) {
            val w = bucketFor(sc + "|snapBytes").reserveDelayNanos(bytes, p.maxSnapshotBytesPerSec, nowNanos)
            if (w > maxWait) maxWait = w
          }
        }
      }
      maxWait
    }
  }

  def reserveStreamDelayNanos(
      taskId: String,
      captureId: String,
      rows: Int,
      nowNanos: Long = System.nanoTime()): Long = {
    if (rows <= 0) 0L
    else {
      var maxWait = 0L
      scopesFor(taskId, captureId).foreach { sc =>
        policyLookup(sc).foreach { p =>
          if (p.maxStreamRowsPerSec > 0L) {
            val w = bucketFor(sc + "|streamRows").reserveDelayNanos(rows.toLong, p.maxStreamRowsPerSec, nowNanos)
            if (w > maxWait) maxWait = w
          }
        }
      }
      maxWait
    }
  }

  def acquireStreamAsync(
      taskId: String,
      captureId: String,
      rows: Int,
      scheduler: Scheduler
    )(implicit ec: ExecutionContext): Future[Done] = {
    val waitNanos = reserveStreamDelayNanos(taskId, captureId, rows)
    if (waitNanos <= 0L) Future.successful(Done)
    else after(waitNanos.nanos, scheduler)(Future.successful(Done))
  }

  def clearBucket(scope: String): Unit = {
    buckets.remove(scope + "|snapRows")
    buckets.remove(scope + "|snapBytes")
    buckets.remove(scope + "|streamRows")
    ()
  }
}
