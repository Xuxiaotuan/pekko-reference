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
  @transient private var cachedParsed: (MySQLCdcGroupProtocol, Vector[String], Vector[MySQLCdcGroup]) = _
  @transient private var canonicalRowsHint: Boolean = false

  def withCanonicalRowsHint(): this.type = {
    canonicalRowsHint = true
    this
  }

  def withParsedGroups(protocol: MySQLCdcGroupProtocol, groups: Vector[MySQLCdcGroup]): this.type = {
    if (groups.size == rows.size) cachedParsed = (protocol, rows, groups)
    this
  }

  def peekParsedGroups: Option[(MySQLCdcGroupProtocol, Vector[MySQLCdcGroup])] = {
    val c = cachedParsed
    if ((c ne null) && (c._2 eq rows)) Some((c._1, c._3)) else None
  }

  def parsedGroups(protocol: MySQLCdcGroupProtocol): Vector[MySQLCdcGroup] = {
    val c = cachedParsed
    if ((c ne null) && c._1 == protocol && (c._2 eq rows)) c._3
    else {
      val parsed =
        if (canonicalRowsHint) rows.map(MySQLCdcGroup.parsePreboundCanonical(_, protocol))
        else rows.map(MySQLCdcGroup.parse(_, protocol))
      cachedParsed = (protocol, rows, parsed)
      parsed
    }
  }

  def toSourceBatch: SourceBatch = {
    val sb = SourceBatch(sourceNodeId, partitionId, batchSequence, batchId, cursor.toSourceCursor, rows)
    if (canonicalRowsHint) sb.withCanonicalRowsHint()
    val c = cachedParsed
    if ((c ne null) && (c._2 eq rows)) sb.withParsedGroups(c._1, c._3)
    else sb
  }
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
