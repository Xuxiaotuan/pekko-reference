package cn.xuyinyin.magic.cdc.model

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source

import scala.concurrent.{ExecutionContext, Future}

final case class CdcCaptureCursor(kind: String, value: String, upperBound: String) {
  def toSourceCursor: SourceCursor = SourceCursor(kind, value, upperBound)
}

final case class CdcCapturedBatch(
    sourceNodeId: String,
    partitionId: String,
    batchSequence: Long,
    batchId: String,
    cursor: CdcCaptureCursor,
    rows: Vector[String],
    traceparent: Option[String] = None) {
  def toSourceBatch: SourceBatch =
    SourceBatch(sourceNodeId, partitionId, batchSequence, batchId, cursor.toSourceCursor, rows)
}

/**
 * In-memory fast-path push message sent from Capture to the sharded TableActor over Pekko Cluster.
 * `prevSubscriptionSeq` forms a per-subscription causal link so Workers detect any gap across
 * interleaved tables/ACKs and transparently fall back to durable `pekko_capture_log`.
 */
final case class PushedCaptureGroup(
    subscriptionId: String,
    table: String,
    schemaId: String,
    sequence: Long,
    prevSubscriptionSeq: Long,
    payload: String,
    prebound: Boolean = false,
    traceparent: Option[String] = None)
    extends CborSerializable

/** Binary Deflate-compressed batch envelope sent from Capture to TableActor over Artery TCP. */
final case class CompressedPushBatch(
    subscriptionId: String,
    compressedBytes: Array[Byte],
    traceparent: Option[String] = None)
    extends CborSerializable

/** Capture read/acknowledge contract consumed by per-table streams without coupling to Reader internals. */
trait TableGraphCapture {
  def tableSource(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed]

  def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) =
    (tableSource(subscriptionId, sourceNodeId, executionId, after, sequence, batchSize, consumerId), _ => ())

  def acknowledgeTableBatch(
      subscriptionId: String,
      sourceNodeId: String,
      consumerId: String,
      batch: CdcCapturedBatch,
      journalRevision: Long
    )(implicit ec: ExecutionContext): Future[Done]
}
