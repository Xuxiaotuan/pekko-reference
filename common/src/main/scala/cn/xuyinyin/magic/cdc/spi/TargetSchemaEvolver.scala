package cn.xuyinyin.magic.cdc.spi

import cn.xuyinyin.magic.cdc.model.CdcCapturedBatch

import org.apache.pekko.Done

import scala.concurrent.{ExecutionContext, Future}

/**
 * Service Provider Interface (SPI) for fail-closed online DDL schema evolution on a target store.
 *
 * Invoked by `TableCdcGraph` immediately before `SinkApplyEngine.commit` for every ordered batch.
 * Because `CapturedLogReader` and `CaptureTableGraphAccess` split batches cleanly at `schemaId`
 * boundaries, implementations can compare the batch's schema fingerprint against the target's active
 * schema, execute compatible DDL (e.g., `ADD COLUMN`, lossless type widening) idempotently, and throw
 * a non-retryable schema-incompatibility exception to safely pause only the affected table on narrowings
 * or destructive changes.
 */
trait TargetSchemaEvolver {

  /**
   * Ensures the target table schema is compatible with `batch` before its DML changes are applied.
   *
   * @param subscriptionId table subscription identifier
   * @param batch          upcoming batch whose rows share a uniform captured `schemaId`
   */
  def ensureSchema(subscriptionId: String, batch: CdcCapturedBatch)(implicit ec: ExecutionContext): Future[Done]
}

object TargetSchemaEvolver {

  /** Default no-op evolver preserving strict fixed-schema validation when online DDL is disabled. */
  val NoOp: TargetSchemaEvolver = new TargetSchemaEvolver {
    override def ensureSchema(
        subscriptionId: String,
        batch: CdcCapturedBatch
      )(implicit ec: ExecutionContext): Future[Done] =
      Future.successful(Done)
  }
}
