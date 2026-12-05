package cn.xuyinyin.magic.cdc.spi

import cn.xuyinyin.magic.cdc.model.{BatchCommitResult, CdcCapturedBatch}

import scala.concurrent.{ExecutionContext, Future}

/**
 * Service Provider Interface (SPI) for applying ordered CDC transaction-group batches to a target store (`T`).
 *
 * Implementations (e.g., MySQL transactional upsert + deduplication ledger, PostgreSQL, StarRocks, or ClickHouse)
 * must guarantee **idempotent replay** for any previously committed `batch`: if a Worker crashes after target
 * commit (`T`) but before advancing the per-table Event Journal (`J`), re-submitting the same batch on recovery
 * must either atomically apply unapplied groups (`Committed`) or recognize prior completion (`AlreadyCommitted`)
 * without corrupting target state.
 */
trait SinkApplyEngine {

  /**
   * Applies an ordered batch of captured CDC transaction groups to the target table.
   *
   * @param subscriptionId unique table subscription / task identifier
   * @param executionId    current execution generation identifier
   * @param batch          ordered batch of serialized `MySQLCdcGroup` payloads and upper-bound cursor
   * @return `Committed` when new changes were written, or `AlreadyCommitted` when deduplicated by the target ledger
   */
  def commit(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[BatchCommitResult]
}
