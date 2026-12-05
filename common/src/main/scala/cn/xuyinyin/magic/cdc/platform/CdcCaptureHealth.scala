package cn.xuyinyin.magic.cdc.platform

import java.util.concurrent.TimeUnit

private[cdc] object CdcCaptureHealth {
  val MaxObservationAgeNanos: Long = TimeUnit.SECONDS.toNanos(5L)

  def current(
      value: CdcCaptureView,
      observedNanos: Option[Long],
      nowNanos: Long,
      maxAgeNanos: Long = MaxObservationAgeNanos): CdcCaptureView = {
    val fresh = observedNanos.exists(t => nowNanos >= t && nowNanos - t <= maxAgeNanos)
    if (value.runtimeHealth == "HEALTHY" && !fresh)
      value.copy(runtimeHealth = "STALE", reason = Some("CAPTURE_OBSERVATION_STALE"))
    else value
  }
}
