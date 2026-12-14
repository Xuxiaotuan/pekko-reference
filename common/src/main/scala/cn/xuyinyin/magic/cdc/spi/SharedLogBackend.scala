package cn.xuyinyin.magic.cdc.spi

import cn.xuyinyin.magic.cdc.model.{MySQLCdcGroup, PushedCaptureGroup}

/**
 * Storage-agnostic logical frame stored in Shared Log `L`.
 * Shared by both C1 (`MySqlSharedLogBackend`) and C2 (`PekkoWalSharedLogBackend`).
 */
final case class SharedLogFrame(
    seq: Long,
    epoch: Long,
    kind: String,
    table: String,
    subscriptionId: String,
    schemaId: String,
    prevSubscriptionSeq: Long,
    sourceKey: String,
    digest: String,
    payload: String,
    pointJson: Option[String] = None,
    resumeJson: Option[String] = None)

/** Result of a monotonic `(consumerId, journalRevision)` consumer watermark advancement. */
final case class ConsumerFloorAck(
    accepted: Boolean,
    effectiveFloorSeq: Long,
    effectiveJournalRevision: Long)

/**
 * Pluggable Shared Log (`L`) storage SPI decoupling upstream capture & downstream workers
 * from the physical durability backend:
 *   - C1 (`MySqlSharedLogBackend`): stateless Capture pods backed by range-partitioned `state-mysql`.
 *   - C2 (`PekkoWalSharedLogBackend`): Pekko 3-replica Artery Quorum sequential segment WAL with
 *     4 KB per-segment Bloom Filters, `.subidx` subscription skip index, and `pinned_control.wal`.
 */
trait SharedLogBackend {

  def captureId: String

  def backendKind: String

  /** Appends a batch of assembled groups and records the covering ACK atomically. */
  def appendBatchAndCover(
      groups: Vector[MySQLCdcGroup],
      coverOffset: String,
      priorReferences: Vector[Long] = Vector.empty,
      alreadyValidated: Boolean = false,
      requireAllRouted: Boolean = false): (Vector[(String, Option[PushedCaptureGroup])], Long)

  /** Fetches up to `limit` ordered frames strictly after `afterSeq` for a single subscription. */
  def fetchSubscriptionFrames(subscriptionId: String, afterSeq: Long, limit: Int): Vector[SharedLogFrame]

  /** Looks up a single frame by global sequence across active segments and pinned control archive. */
  def lookupFrame(seq: Long): Option[SharedLogFrame]

  /** Idempotency probe by `sourceKey`, returning `(seq, digest)` if already durably recorded. */
  def lookupBySourceKey(sourceKey: String): Option[(Long, String)]

  /**
   * Advances the durable consumer watermark fenced by strictly monotonic `journalRevision`.
   * Stale zombie workers carrying `journalRevision <= storedRevision` are rejected without mutating floor.
   */
  def advanceConsumerFloor(
      consumerId: String,
      subscriptionId: String,
      floorSeq: Long,
      journalRevision: Long): ConsumerFloorAck

  /** Reclaims sealed segments strictly below `globalSafeFloor` after rescuing control frames. */
  def reclaimSafeSegments(globalSafeFloor: Long): Long
}
