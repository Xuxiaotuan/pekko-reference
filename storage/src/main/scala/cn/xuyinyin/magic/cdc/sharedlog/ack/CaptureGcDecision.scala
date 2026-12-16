package cn.xuyinyin.magic.cdc.sharedlog.ack

import java.sql.Connection

/**
 * Unified retention decision shared by GROUP GC, ACK folding, RANGE partition DROP, and WAL segment GC.
 * Unknown or missing proof always maps to [[RetentionDecision.Blocked]] (fail-closed).
 */
private[cdc] sealed trait RetentionDecision

private[cdc] object RetentionDecision {
  final case class Blocked(reason: String) extends RetentionDecision
  final case class KeepFrom(seq: Long)     extends RetentionDecision
  final case class Retired(proof: String)  extends RetentionDecision
}

/**
 * Authoritative Debezium durable offset (`D`) lookup verdict on the caller's state transaction.
 */
private[cdc] sealed trait DurableOffsetLookupResult

private[cdc] object DurableOffsetLookupResult {
  final case class Verified(offsetJson: String) extends DurableOffsetLookupResult
  case object Missing                           extends DurableOffsetLookupResult
  final case class Invalid(reason: String)      extends DurableOffsetLookupResult
  final case class Unreadable(reason: String)   extends DurableOffsetLookupResult
}

/**
 * Structured result of one historical ACK folding & reclaim pass.
 * When `blocked` is true, no ACK frames were deleted and callers MUST also skip partition DROP on this cycle.
 */
final case class AckReclaimResult(
    deletedRows: Int,
    freedBytes: Long,
    remainingUsedBytes: Long,
    blocked: Boolean,
    blockReason: Option[String] = None,
    anchorSeq: Option[Long] = None,
    durableOffsetSeq: Option[Long] = None) {
  def tuple: (Int, Long, Long) = (deletedRows, freedBytes, remainingUsedBytes)
}

/**
 * Consumer progress row projected into the shared retention truth table.
 */
private[cdc] final case class ConsumerFloorSnapshot(
    consumerKind: String,
    observedFloor: Long,
    journalFloor: Long,
    auditFloor: Long)

/**
 * Single source of truth for per-subscription log retention across MySQL GROUP GC,
 * RANGE partition DROP, and experimental Pekko WAL segment GC.
 */
private[cdc] object CaptureRetentionPolicy {

  /**
   * Computes the conservative retention boundary for a single consumer row.
   *
   * Rules:
   *  - For `BOOTSTRAP` consumers, ALWAYS require verified journal progress (`min(observed_floor, journal_floor)`),
   *    even when `discovery_status == 'UNKNOWN'`. Unverified `observed_floor` MUST NEVER authorize physical deletion
   *    while `journal_floor == 0`.
   *  - Whenever `audit_floor > 0`, the boundary is additionally clamped by `audit_floor` so recovery audits
   *    never lose frames they still need to verify.
   */
  def effectiveConsumerFloor(consumer: ConsumerFloorSnapshot, discoveryStatus: String): Long = {
    val _ = discoveryStatus
    val base =
      if (consumer.consumerKind == "BOOTSTRAP")
        math.min(consumer.observedFloor, consumer.journalFloor)
      else consumer.observedFloor
    if (consumer.auditFloor > 0L) math.min(base, consumer.auditFloor) else base
  }

  /**
   * Evaluates whether a subscription's GROUP frames can be reclaimed, kept from a safe sequence, or blocked.
   *
   *  - `B_PENDING`: always `Blocked` (has not bound `B` yet).
   *  - `CANCELED`: `Retired` ONLY when `b_seq` was never established or drain proof is `RELEASED`.
   *  - `CAPTURE_STOPPED`: `Retired` ONLY when a matching drain proof row in `pekko_capture_drain_v1`
   *    has `state == "RELEASED"`. Otherwise, while draining (or legacy `CAPTURE_STOPPED` lacking a proof),
   *    it is protected at least as strictly as `CAPTURE_READY` (`KeepFrom(minFloor)` or `Blocked`).
   *  - `CAPTURE_READY`: `Blocked` if no consumer is registered or any consumer floor is `<= 0`;
   *    otherwise `KeepFrom(minFloor)`.
   */
  def evaluateSubscription(
      status: String,
      hasB: Boolean,
      drainState: Option[String],
      discoveryStatus: String,
      consumers: Vector[ConsumerFloorSnapshot]): RetentionDecision =
    status match {
      case "B_PENDING" =>
        RetentionDecision.Blocked("b_pending")
      case "CANCELED" =>
        if (!hasB || drainState.contains("RELEASED")) RetentionDecision.Retired("canceled_safe")
        else RetentionDecision.Blocked("canceled_with_b_missing_release_proof")
      case "CAPTURE_STOPPED" =>
        if (drainState.contains("RELEASED")) {
          RetentionDecision.Retired("drain_released")
        } else if (consumers.isEmpty) {
          RetentionDecision.Blocked(
            s"capture_stopped_awaiting_release_proof(drainState=${drainState.getOrElse("ABSENT")})")
        } else {
          val minFloor = consumers.map(effectiveConsumerFloor(_, discoveryStatus)).min
          if (minFloor <= 0L) RetentionDecision.Blocked("capture_stopped_floor_zero")
          else RetentionDecision.KeepFrom(minFloor)
        }
      case "CAPTURE_READY" =>
        if (consumers.isEmpty) {
          RetentionDecision.Blocked("capture_ready_no_consumers")
        } else {
          val minFloor = consumers.map(effectiveConsumerFloor(_, discoveryStatus)).min
          if (minFloor <= 0L) RetentionDecision.Blocked("capture_ready_floor_zero")
          else RetentionDecision.KeepFrom(minFloor)
        }
      case other =>
        RetentionDecision.Blocked(s"unknown_subscription_status:$other")
    }

  type DurableOffsetResolver = Connection => DurableOffsetLookupResult
}
