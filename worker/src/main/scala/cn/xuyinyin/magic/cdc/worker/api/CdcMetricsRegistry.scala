package cn.xuyinyin.magic.cdc.worker.api

import cn.xuyinyin.magic.cdc.model.CdcMetrics

import spray.json.JsObject

/** Platform-layer façade delegating directly to `cdc.model.CdcMetrics`. */
object CdcMetricsRegistry {
  def recordRowsApplied(subscriptionId: String, rows: Int, lagMs: Long = -1L): Unit =
    CdcMetrics.recordRowsApplied(subscriptionId, rows, lagMs)

  def recordSnapshotRows(rows: Int): Unit =
    CdcMetrics.recordSnapshotRows(rows)

  def recordBatchSource(fromDirectPush: Boolean): Unit =
    CdcMetrics.recordBatchSource(fromDirectPush)

  def recordJournalWriteCoalesced(): Unit =
    CdcMetrics.recordJournalWriteCoalesced()

  def recordTransientRetry(): Unit =
    CdcMetrics.recordTransientRetry()

  def recordOnlineDdlEvolution(): Unit =
    CdcMetrics.recordOnlineDdlEvolution()

  def recordQuotaEviction(): Unit =
    CdcMetrics.recordQuotaEviction()

  def updateCaptureLogUsage(captureId: String, usedBytes: Long, maxBytes: Long, newlyFreedBytes: Long = 0L): Unit =
    CdcMetrics.updateCaptureLogUsage(captureId, usedBytes, maxBytes, newlyFreedBytes)

  def renderPrometheus(phaseCounts: Map[String, Long] = Map.empty): String =
    CdcMetrics.renderPrometheus(phaseCounts)

  def renderJson(phaseCounts: Map[String, Long] = Map.empty): JsObject =
    CdcMetrics.renderJson(phaseCounts)
}
