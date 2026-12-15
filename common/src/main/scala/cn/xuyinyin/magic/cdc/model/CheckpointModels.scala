package cn.xuyinyin.magic.cdc.model

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

final case class SourceCursor(
    kind: String,
    value: String,
    upperBound: String)
    extends CborSerializable

final case class SnapshotBoundary(
    sourceNodeId: String,
    partitionId: String,
    upperBound: Option[String])
    extends CborSerializable

final case class SourceBatch(
    sourceNodeId: String,
    partitionId: String,
    batchSequence: Long,
    batchId: String,
    cursor: SourceCursor,
    rows: Vector[String],
    // Reader-session capability, deliberately absent from durable BatchCheckpoint/SourceCursor.
    acknowledgementId: Option[String] = None) {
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
}

final case class BatchCheckpoint(
    sourceNodeId: String,
    partitionId: String,
    batchSequence: Long,
    batchId: String,
    cursor: SourceCursor,
    sourceRowsScanned: Long,
    targetRowsWritten: Long)
    extends CborSerializable

sealed trait BatchCommitResult
final case class Committed(checkpoint: BatchCheckpoint)        extends BatchCommitResult
final case class AlreadyCommitted(checkpoint: BatchCheckpoint) extends BatchCommitResult

object BatchId {
  def sha256(executionId: String, sourceNodeId: String, partitionId: String, sequence: Long): String = {
    val bytes = s"$executionId|$sourceNodeId|$partitionId|$sequence".getBytes(StandardCharsets.UTF_8)
    MessageDigest.getInstance("SHA-256").digest(bytes).map(byte => f"${byte & 0xFF}%02x").mkString
  }
}
