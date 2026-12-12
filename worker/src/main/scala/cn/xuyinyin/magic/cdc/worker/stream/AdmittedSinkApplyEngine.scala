package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.{BatchCommitResult, CdcCapturedBatch}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import cn.xuyinyin.magic.cdc.worker.kernel.AsyncInFlightAdmission

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * Per-pod admission decorator for the streaming sink.
 *
 * It is deliberately installed *below* `SubSpanBatchPipeline` (or as the sink itself for a serial
 * strategy), so every lane commit and every bucketed commit reserves the number of target
 * connections it is about to open. The reservation is asynchronous: a table waiting for capacity
 * suspends its `mapAsync` slot instead of occupying a `cdc-graph-blocking` thread inside Hikari.
 *
 * `AdmissionBusy` is never thrown here for capacity. Tearing down a stream to retry it after one
 * second would rebuild the graph and replay the journal, which is exactly the storm admission is
 * meant to stop; queued futures provide backpressure without changing stream identity.
 */
final class AdmittedSinkApplyEngine(
    underlying: SinkApplyEngine,
    admission: AsyncInFlightAdmission,
    connectionWeight: Int = 1)
    extends SinkApplyEngine {

  require(connectionWeight > 0 && connectionWeight <= admission.limit, "sink weight exceeds admission capacity")
  private val weight = connectionWeight

  override def commit(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
    commitWhile(subscriptionId, executionId, batch, () => true)

  private[stream] def commitWhile(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch,
      active: () => Boolean
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
    admission.acquire(weight).flatMap { _ =>
      val started =
        try {
          if (active()) underlying.commit(subscriptionId, executionId, batch)(ec)
          else Future.failed(new IllegalStateException("stream epoch ended while awaiting admission"))
        }
        catch { case NonFatal(error) => Future.failed(error) }
      started.transform { result =>
        admission.release(weight)
        result
      }
    }(ec)
}
