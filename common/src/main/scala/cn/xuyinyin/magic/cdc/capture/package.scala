package cn.xuyinyin.magic.cdc

package object capture {
  type CdcCaptureCursor = cn.xuyinyin.magic.cdc.model.CdcCaptureCursor
  val CdcCaptureCursor = cn.xuyinyin.magic.cdc.model.CdcCaptureCursor

  type CdcCapturedBatch = cn.xuyinyin.magic.cdc.model.CdcCapturedBatch
  val CdcCapturedBatch = cn.xuyinyin.magic.cdc.model.CdcCapturedBatch

  type PushedCaptureGroup = cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
  val PushedCaptureGroup = cn.xuyinyin.magic.cdc.model.PushedCaptureGroup

  type CompressedPushBatch = cn.xuyinyin.magic.cdc.model.CompressedPushBatch
  val CompressedPushBatch = cn.xuyinyin.magic.cdc.model.CompressedPushBatch
}
