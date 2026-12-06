package cn.xuyinyin.magic.cdc.spi

import cn.xuyinyin.magic.cdc.model.{CdcCapturedBatch, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureControlClient

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source

import scala.concurrent.{ExecutionContext, Future}

/**
 * Service Provider Interface (SPI) for a single-source database change-capture engine.
 *
 * A `SourceCaptureEngine` connects to one physical upstream database instance (e.g., MySQL Binlog
 * via [[cn.xuyinyin.magic.cdc.capture.mysql.SharedMySQLCapture]] or PostgreSQL logical replication WAL
 * via `PostgresLogicalCaptureEngine`), assembles raw row events into deterministic transaction groups,
 * persists them into the shared capture log (`L`), and broadcasts fast-path push hints over Pekko Artery.
 *
 * Implementations must uphold two safety invariants:
 *   1. **Single-writer fencing**: never append to `L` or advance upstream offset checkpoints (`D`)
 *      after losing exclusive ownership of the capture domain.
 *   2. **Contiguous prefix acknowledgement**: upstream restart offsets (`D`) may only advance across
 *      the contiguous prefix of source callbacks whose records are 100% durably covered in `L`.
 */
trait SourceCaptureEngine extends CaptureControlClient {

  /**
   * Boots the capture engine asynchronously, acquiring domain ownership and verifying recovery preconditions.
   */
  def start(): Future[Done]

  /**
   * Emits a bounded, idempotent synthetic wake marker on an idle upstream database so the engine
   * can observe its first post-startup `ACK` and unlock `ADMISSION_READY` without waiting for user traffic.
   */
  def pulseStartupWake(bootId: String, slot: Int): Boolean

  /**
   * Guards three-tier shared-log GC transactions so `close()` / `CaptureReleaseGuard` never confirms
   * local resource release while a background GC transaction is still mid-flight.
   */
  def withGcTransaction[A](body: => A): A = body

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
