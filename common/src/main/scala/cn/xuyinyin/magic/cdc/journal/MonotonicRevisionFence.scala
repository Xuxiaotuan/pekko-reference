package cn.xuyinyin.magic.cdc.journal

import cn.xuyinyin.magic.cdc.spi.ConsumerFloorAck

import java.util.concurrent.ConcurrentHashMap

/**
 * Cross-store zombie-worker fence for Pekko-Native CDC v2 (Track A + Track C2).
 *
 * When Shared Log `L` moves out of `state-mysql` into the Capture 3-replica sequential WAL (C2),
 * a single-DB `SELECT ... FROM event_journal LIMIT 2 FOR SHARE` transaction spanning `J` and `L`
 * is no longer physically possible.
 *
 * Instead, because [[DurableStateBootstrapJournal]] guarantees strictly monotonic `revision` via
 * single-row DB CAS (`WHERE persistence_id=? AND revision=?`) and `floorSeq` never regresses for a
 * given `consumerId` (`Resync` allocates a brand-new `taskId`/`consumerId`), enforcing strict
 * `incomingRevision > storedRevision` mathematically fences out any delayed zombie Worker packet
 * without cross-store distributed transactions.
 */
final class MonotonicRevisionFence {

  private val state = new ConcurrentHashMap[String, MonotonicRevisionFence.Entry]()

  def advance(consumerId: String, floorSeq: Long, journalRevision: Long): ConsumerFloorAck = {
    require(consumerId.nonEmpty, "consumerId must be non-empty")
    require(floorSeq >= 0L && journalRevision >= 0L, "floorSeq and journalRevision must be non-negative")
    var result: ConsumerFloorAck = null
    state.compute(
      consumerId,
      (_, current) => {
        if (current != null && journalRevision <= current.revision) {
          result = ConsumerFloorAck(
            accepted = false,
            effectiveFloorSeq = current.floorSeq,
            effectiveJournalRevision = current.revision
          )
          current
        } else {
          val nextFloor = if (current == null) floorSeq else math.max(current.floorSeq, floorSeq)
          val updated   = MonotonicRevisionFence.Entry(nextFloor, journalRevision)
          result = ConsumerFloorAck(
            accepted = true,
            effectiveFloorSeq = nextFloor,
            effectiveJournalRevision = journalRevision
          )
          updated
        }
      }
    )
    result
  }

  def currentOf(consumerId: String): Option[(Long, Long)] =
    Option(state.get(consumerId)).map(e => e.floorSeq -> e.revision)

  def minActiveFloor(activeConsumers: Set[String]): Option[Long] =
    if (activeConsumers.isEmpty) None
    else {
      val floors = activeConsumers.iterator.flatMap(id => Option(state.get(id)).map(_.floorSeq)).toVector
      if (floors.size == activeConsumers.size) Some(floors.min) else None
    }
}

object MonotonicRevisionFence {
  private[journal] final case class Entry(floorSeq: Long, revision: Long)
}
