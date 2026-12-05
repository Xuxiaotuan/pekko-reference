package cn.xuyinyin.magic.cdc

/**
 * Shared single-source MySQL Binlog capture domain (`L` and `D`).
 *
 * Re-exports shared batch and cursor value types from `cdc.model` so callers of the capture
 * layer can work with a cohesive API without introducing cyclic package dependencies.
 */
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
