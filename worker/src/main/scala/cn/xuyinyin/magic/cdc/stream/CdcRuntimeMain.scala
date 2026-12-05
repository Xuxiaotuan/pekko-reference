package cn.xuyinyin.magic.cdc.stream

import com.typesafe.config.{Config, ConfigFactory}
import scala.concurrent.Future

/**
 * Worker runtime entry point (`pekko-cdc-worker`).
 *
 * Capture nodes boot via `cn.xuyinyin.magic.cdc.capture.CaptureMain` (`CdcCaptureRuntimeMain`)
 * in the dedicated `capture` module.
 */
object CdcRuntimeMain {
  def main(args: Array[String]): Unit = {
    require(args.isEmpty, "configure CDC runtime through the application configuration")
    val config = ConfigFactory.load()
    require(
      !(config.hasPath("pekko.cdc.cdc-platform.runtime-role") &&
        config.getString("pekko.cdc.cdc-platform.runtime-role") == "capture"),
      "capture role must be launched via pekko-cdc-capture (cn.xuyinyin.magic.cdc.capture.CaptureMain)"
    )
    CdcRuntime.main(args)
  }

  def start(config: Config): Future[CdcRuntime.Running] = CdcRuntime.start(config)
}
