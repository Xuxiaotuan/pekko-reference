package cn.xuyinyin.magic.cdc.config

import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}

import spray.json._

import java.util.concurrent.{Semaphore, TimeUnit}

/** Explicit service admission budget guarding concurrent snapshot readers, writers, and active runners. */
final class BootstrapAdmission(readers: Int = 2, writers: Int = 2, runners: Int = 8) {
  require(readers > 0 && writers > 0 && runners > 0)

  private val read  = new Semaphore(readers)
  private val write = new Semaphore(writers)
  private val run   = new Semaphore(runners)

  def reserveRun(): Unit =
    // Typed, not `require`: see `ExecutionFailure.admissionPhrases`. A bare IllegalArgumentException carries no
    // code, so a full runner budget classified as `unclassified_failure` and parked the table instead of waiting.
    if (!run.tryAcquire()) reject("bootstrap active session budget exhausted; leave request in durable scheduler")

  private def reject(message: String): Nothing =
    throw new CdcExecutionException(
      ExecutionFailure(ExecutionFailure.AdmissionBusy, "bootstrap-admission", detail = Some(message)),
      new IllegalStateException(message))

  def releaseRun(): Unit = run.release()

  def evidence: JsObject = JsObject(
    "readAvailable"  -> JsNumber(read.availablePermits()),
    "writeAvailable" -> JsNumber(write.availablePermits()),
    "runAvailable"   -> JsNumber(run.availablePermits())
  )

  private def use[A](s: Semaphore)(f: => A): A = {
    if (!s.tryAcquire(5, TimeUnit.SECONDS)) reject("bootstrap admission timed out")
    var release = true
    try f
    catch {
      case e: Throwable =>
        if (!ExecutionFailure.from(e, "bootstrap").releaseConfirmed) release = false
        throw e
    } finally if (release) s.release()
  }

  def reading[A](f: => A): A = use(read)(f)
  def writing[A](f: => A): A = use(write)(f)
}

final case class BootstrapLimits(
    chunkRows: Int = 32,
    pageRows: Int = 8,
    groupBatch: Int = 128,
    windowRows: Int = 10000,
    windowBytes: Long = 8L * 1024 * 1024,
    snapshotParallelism: Int = 1,
    fastSnapshot: Boolean = false,
    applyParallelism: Int = 1,
    ledgerRetentionMinutes: Int = 0,
    coalesceAckBatches: Int = 1,
    subSpanParallelism: Int = 4) {
  require(
    chunkRows > 0 &&
      pageRows > 0 &&
      groupBatch > 0 && groupBatch <= 1000 &&
      windowRows >= chunkRows &&
      windowBytes > 0 &&
      snapshotParallelism >= 1 && snapshotParallelism <= 16 &&
      applyParallelism >= 1 && applyParallelism <= 16 &&
      ledgerRetentionMinutes >= 0 &&
      coalesceAckBatches >= 1 && coalesceAckBatches <= 64 &&
      subSpanParallelism >= 1 && subSpanParallelism <= 16
  )
}

/** Persisted phase names kept in one place without altering wire values. */
private[cdc] object BootstrapPhase {
  val Paused          = "PAUSED"
  val Canceled        = "CANCELED"
  val RecoveryPending = "RECOVERY_PENDING"
  val Streaming       = "STREAMING"
  val Scanning        = "SCANNING"
  val Replaying       = "REPLAYING"
  val Activating      = "ACTIVATING"
  val BPending        = "B_PENDING"
  val CaptureReady    = "CAPTURE_READY"
}
