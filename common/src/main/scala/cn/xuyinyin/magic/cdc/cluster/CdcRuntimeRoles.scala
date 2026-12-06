package cn.xuyinyin.magic.cdc.cluster

import scala.concurrent.Future

final case class CaptureLease(
    captureId: String,
    sourceLineage: String,
    ownerAttempt: String,
    ownerEpoch: Long,
    incarnation: String,
    leaseId: Option[String] = None)

final case class CaptureOwnerSnapshot(
    lease: CaptureLease,
    state: String,
    updatedAt: Long,
    leaseExpiresAt: Option[Long])

final case class CaptureSubscriptionRequest(
    captureId: String,
    requestId: String,
    tableName: String,
    generation: String)

final case class CaptureSubscriptionResult(
    captureId: String,
    requestId: String,
    tableName: String,
    generation: String,
    status: String)

/** Single-owner capture lease & subscription lifecycle contract. */
trait CaptureRuntimeControl {
  def acquire(captureId: String, sourceLineage: String, incarnation: String): Future[CaptureLease]

  def ensureSubscription(request: CaptureSubscriptionRequest): Future[CaptureSubscriptionResult]

  def cancelSubscription(captureId: String, requestId: String, reason: String): Future[CaptureSubscriptionResult]

  def renew(lease: CaptureLease): Future[Boolean]

  def release(lease: CaptureLease): Future[Boolean]
}
