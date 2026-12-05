package cn.xuyinyin.magic.cdc.spi

import cn.xuyinyin.magic.cdc.model.{CdcCapturedBatch, PushedCaptureGroup, TableGraphCapture}

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source

import scala.concurrent.{ExecutionContext, Future}

/**
 * Service Provider Interface (SPI) for a single-source database change-capture engine.
 *
 * A `SourceCaptureEngine` connects to one physical upstream database instance (e.g., MySQL Binlog,
 * PostgreSQL logical replication `pgoutput`, or Oracle LogMiner), assembles raw row events into
 * deterministic transaction groups, persists them into the shared capture log (`L`), and optionally
 * broadcasts fast-path push hints over Pekko Cluster.
 *
 * Implementations must uphold two safety invariants:
 *   1. **Single-writer fencing**: never append to `L` or advance upstream offset checkpoints (`D`)
 *      after losing exclusive ownership of the capture domain.
 *   2. **Contiguous prefix acknowledgement**: upstream restart offsets (`D`) may only advance across
 *      the contiguous prefix of source callbacks whose records are 100% durably covered in `L`.
 */
trait SourceCaptureEngine extends TableGraphCapture with AutoCloseable {

  /**
   * Boots the capture engine asynchronously, acquiring domain ownership and verifying recovery preconditions.
   *
   * @return a `Future` that remains active for the lifetime of the capture loop and fails if the
   *         underlying connector terminates unexpectedly.
   */
  def start(): Future[Done]

  /**
   * Emits a bounded, idempotent synthetic wake marker on an idle upstream database so the engine
   * can observe its first post-startup `ACK` and unlock `ADMISSION_READY` without waiting for user traffic.
   *
   * @param bootId unique identifier of the current runtime incarnation
   * @param slot   bounded retry slot index
   * @return `true` if a wake marker was written, `false` if skipped or already ready
   */
  def pulseStartupWake(bootId: String, slot: Int): Boolean

  /** Returns `true` once the engine has passed startup admission and can accept table subscriptions. */
  def bootstrapReady: Boolean

  /** Returns `Some(true)` when the live upstream replication stream is connected, `Some(false)` when disconnected. */
  def streamingConnected: Option[Boolean]

  /** Returns the terminal failure cause if the engine entered a failed state. */
  def failure: Option[Throwable]

  override def tableSource(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed]

  override def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit)
}
