package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.model.{MySQLCdcGroup, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.spi.{ConsumerFloorAck, SharedLogBackend, SharedLogFrame}

import java.util.concurrent.ConcurrentHashMap

/**
 * C1 (`state-mysql`) implementation of [[SharedLogBackend]] delegating to [[MySQLCaptureStore]].
 * Preserves full compatibility with existing range-partitioned `pekko_capture_log` deployments.
 */
final class MySqlSharedLogBackend(val store: MySQLCaptureStore, val captureId: String) extends SharedLogBackend {

  private val consumerState = new ConcurrentHashMap[String, (Long, Long)]()

  override def backendKind: String = "mysql"

  override def appendBatchAndCover(
      groups: Vector[MySQLCdcGroup],
      coverOffset: String,
      priorReferences: Vector[Long] = Vector.empty,
      alreadyValidated: Boolean = false,
      requireAllRouted: Boolean = false): (Vector[(String, Option[PushedCaptureGroup])], Long) =
    store.appendBatchAndCover(groups, coverOffset, priorReferences, alreadyValidated, requireAllRouted)

  override def fetchSubscriptionFrames(subscriptionId: String, afterSeq: Long, limit: Int): Vector[SharedLogFrame] =
    store.read(subscriptionId, afterSeq, limit).map { e =>
      val headEnv = e.group.members.head._2
      SharedLogFrame(
        seq = e.sequence,
        epoch = 0L,
        kind = "GROUP",
        table = headEnv.source.table,
        subscriptionId = e.subscriptionId,
        schemaId = e.schemaId,
        prevSubscriptionSeq = -1L,
        sourceKey = MySQLCdcGroup.hash("group:" + e.group.groupId),
        digest = "",
        payload = e.group.canonicalJson,
        pointJson = Some(CapturePoint.from(headEnv).json),
        resumeJson = None
      )
    }

  override def lookupFrame(seq: Long): Option[SharedLogFrame] =
    store.lookupFrameOption(seq).map { r =>
      SharedLogFrame(
        seq = r("seq").toLong,
        epoch = 0L,
        kind = r.getOrElse("kind", ""),
        table = r.getOrElse("table_name", ""),
        subscriptionId = r.getOrElse("subscription_id", ""),
        schemaId = r.getOrElse("schema_id", ""),
        prevSubscriptionSeq = -1L,
        sourceKey = r.getOrElse("source_key", ""),
        digest = r.getOrElse("digest", ""),
        payload = r.getOrElse("payload", ""),
        pointJson = r.get("point_json").filter(_.nonEmpty),
        resumeJson = r.get("resume_json").filter(_.nonEmpty)
      )
    }

  override def lookupBySourceKey(sourceKey: String): Option[(Long, String)] =
    store.lookupSourceKeyOption(sourceKey)

  override def advanceConsumerFloor(
      consumerId: String,
      subscriptionId: String,
      floorSeq: Long,
      journalRevision: Long): ConsumerFloorAck = synchronized {
    val prev = Option(consumerState.get(consumerId)).getOrElse((0L, -1L))
    if (journalRevision <= prev._2) {
      ConsumerFloorAck(accepted = false, effectiveFloorSeq = prev._1, effectiveJournalRevision = prev._2)
    } else {
      val nextFloor = math.max(prev._1, floorSeq)
      consumerState.put(consumerId, (nextFloor, journalRevision))
      store.projectConsumerJournal(
        consumer = consumerId,
        kind = "BOOTSTRAP",
        subscription = subscriptionId,
        node = "bootstrap",
        floor = nextFloor,
        revision = journalRevision,
        checkpointId = s"rev-$journalRevision"
      )
      ConsumerFloorAck(accepted = true, effectiveFloorSeq = nextFloor, effectiveJournalRevision = journalRevision)
    }
  }

  override def reclaimSafeSegments(globalSafeFloor: Long): Long =
    store.reclaimConsumedGroups(maxDeleteRows = 5000)._1.toLong
}
