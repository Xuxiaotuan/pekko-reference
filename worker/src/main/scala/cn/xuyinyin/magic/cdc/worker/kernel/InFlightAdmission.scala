package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, CdcFailure, ExecutionFailure}

import java.util.ArrayDeque
import java.util.concurrent.{Semaphore, TimeUnit}
import scala.concurrent.{Future, Promise}

/**
 * Bounded, fair permit pool for work that must never occupy more than a fixed number of JDBC
 * connections on one Worker pod.
 *
 * A rolling restart wakes every table entity at once. Without a per-pod bound, each graph build
 * (which queries target metadata) and each streaming commit competes for the same 12-connection
 * `cdc-runtime-state` Hikari pool; the losers sit in Hikari for its full 15 s `connectionTimeout`
 * and then retry, which is the `timed out after 15000ms` storm seen after cluster rollovers.
 *
 * This admission rejects with a typed [[ExecutionFailure.AdmissionBusy]] instead. `TableActor`
 * already treats that code as a capacity condition: it retries after one second without burning
 * the transient-retry budget or parking the table, so a full permit pool cannot kill a table.
 */
final class InFlightAdmission(val name: String, val limit: Int, waitMillis: Long = 0L) {
  require(limit > 0, "admission limit must be positive")
  require(waitMillis >= 0L, "admission wait must be non-negative")

  private val permits = new Semaphore(limit, true)

  /** Acquires one permit or throws a typed, retryable `AdmissionBusy` failure. */
  def acquire(): Unit = {
    val admitted =
      if (waitMillis <= 0L) permits.tryAcquire()
      else permits.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)
    if (!admitted) throw busy()
  }

  /** Non-blocking probe used by guards that prefer to report capacity instead of waiting. */
  def tryAcquire(): Boolean = permits.tryAcquire()

  def release(): Unit = permits.release()

  def inFlight: Int = limit - permits.availablePermits()

  def available: Int = permits.availablePermits()

  private def busy(): CdcExecutionException = {
    val detail =
      s"$name in-flight admission is full (${inFlight.toString}/$limit, wait=${waitMillis.toString}ms)"
    new CdcExecutionException(
      ExecutionFailure.of(CdcFailure.AdmissionBusy, s"$name-admission", detail = Some(detail)),
      new IllegalStateException(detail))
  }
}

/**
 * Non-blocking weighted admission for streaming sink commits.
 *
 * Sink commits are already asynchronous (`Future`), so waiting on a monitor or a semaphore would
 * park one of the few `cdc-graph-blocking` threads per waiting table. Waiters therefore queue as
 * promises and are completed by a releasing commit; at most `limit` connection-equivalents are in
 * flight, while any number of tables can be suspended without consuming a thread.
 *
 * The permit weight is the number of target connections the delegate opens for one commit:
 * `1` for a serial/sub-span lane and `applyParallelism` for a `Bucketed` engine.
 */
final class AsyncInFlightAdmission(val name: String, val limit: Int) {
  require(limit > 0, "admission limit must be positive")

  private final class Waiter(val weight: Int, val promise: Promise[Unit])

  private val waiters                = new ArrayDeque[Waiter]()
  private var inFlightPermits        = 0
  private var closed                 = false

  private def normalize(weight: Int): Int = math.max(1, math.min(weight, limit))

  /**
   * Reserves `weight` connection-equivalents. The returned future completes when the reservation
   * is granted; it is never failed for capacity, so a busy pod applies backpressure instead of
   * tearing down every streaming graph and forcing a full journal replay.
   */
  def acquire(weight: Int = 1): Future[Unit] = {
    val request = normalize(weight)
    synchronized {
      if (closed) {
        Future.failed(new IllegalStateException(s"$name admission is closed"))
      } else if (waiters.isEmpty && inFlightPermits + request <= limit) {
        inFlightPermits += request
        Future.successful(())
      } else {
        val promise = Promise[Unit]()
        waiters.addLast(new Waiter(request, promise))
        promise.future
      }
    }
  }

  /** Releases exactly the weight that was acquired and hands permits to FIFO waiters. */
  def release(weight: Int = 1): Unit = {
    val request = normalize(weight)
    val ready = synchronized {
      if (inFlightPermits > 0) inFlightPermits = math.max(0, inFlightPermits - request)
      val granted = Vector.newBuilder[Promise[Unit]]
      var continue = true
      while (continue && !waiters.isEmpty) {
        val head = waiters.peekFirst()
        if (inFlightPermits + head.weight <= limit) {
          waiters.removeFirst()
          inFlightPermits += head.weight
          granted += head.promise
        } else {
          continue = false
        }
      }
      granted.result()
    }
    // Complete outside the monitor: promise callbacks often schedule the next JDBC task.
    ready.foreach(_.trySuccess(()))
  }

  def inFlight: Int = synchronized(inFlightPermits)

  def queued: Int = synchronized(waiters.size())

  def available: Int = synchronized(limit - inFlightPermits)

  /** Fails queued acquire futures; used only when the owning kernel is shutting down. */
  def close(): Unit = {
    val pending = synchronized {
      closed = true
      val out = Vector.newBuilder[Promise[Unit]]
      while (!waiters.isEmpty) out += waiters.removeFirst().promise
      out.result()
    }
    pending.foreach(_.tryFailure(new IllegalStateException(s"$name admission is closed")))
  }
}
