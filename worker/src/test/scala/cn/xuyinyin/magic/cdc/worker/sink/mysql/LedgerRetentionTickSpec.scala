package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.config.{
  BootstrapLimits,
  CdcCaptureSettings,
  CdcPlatformLimits,
  CdcPlatformSettings,
  MySQLCdcSourceConfig,
  MySQLCdcStateConfig
}
import cn.xuyinyin.magic.testkit.STSpec

import scala.concurrent.ExecutionContext

/**
 * The ledger tick runs from the periodic reconciler, so it must be inert when retention is disabled and
 * must never propagate a database failure into the reconciler that also drives task scheduling.
 */
class LedgerRetentionTickSpec extends STSpec {

  private implicit val ec: ExecutionContext = ExecutionContext.global

  private def settings(ledgerRetentionMinutes: Int, port: Int): CdcPlatformSettings = {
    val source = MySQLCdcSourceConfig(
      "first",
      "127.0.0.1",
      14375,
      "source",
      "pekko_capture_control",
      "source_sdk",
      "source-secret",
      4810,
      128,
      100)
    val state = MySQLCdcStateConfig(
      s"jdbc:mysql://127.0.0.1:$port/state",
      "control",
      "control-secret",
      "offsets",
      "history",
      0)
    val capture = CdcCaptureSettings(
      "first",
      source,
      state.copy(username = "sdk", password = "sdk-secret"),
      state,
      "11111111-1111-1111-1111-111111111111",
      "22222222-2222-2222-2222-222222222222",
      bootstrapLimits = BootstrapLimits(ledgerRetentionMinutes = ledgerRetentionMinutes))
    CdcPlatformSettings(Vector(capture), CdcPlatformLimits())
  }

  "ledger retention tick" should {

    "do nothing when retention is disabled" in {
      noException should be thrownBy LedgerRetentionTick.run(settings(0, 1), ec)
    }

    "swallow an unreachable target instead of failing the reconciler" in {
      // Port 1 has nothing listening; the failure must stay inside the tick.
      noException should be thrownBy LedgerRetentionTick.run(settings(60, 1), ec)
    }
  }
}
