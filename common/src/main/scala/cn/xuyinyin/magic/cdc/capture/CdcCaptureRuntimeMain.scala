package cn.xuyinyin.magic.cdc.capture

import cn.xuyinyin.magic.cdc.platform.{CdcConnectionPool, CdcPlatformSettings, CdcPoolSettings}
import com.typesafe.config.ConfigFactory
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.Duration

/** Capture-only entry point. Worker scheduling remains in CdcRuntimeMain. */
object CdcCaptureRuntimeMain {
  def main(args: Array[String]): Unit = {
    require(args.isEmpty, "configure CaptureRuntime through the application configuration")
    val config                        = ConfigFactory.load()
    val settings                      = CdcPlatformSettings.load(config).getOrElse(throw new IllegalArgumentException("CDC platform must be enabled"))
    val state                         = settings.captures.head.controlState
    val leasePool                     = new CdcConnectionPool(CdcPoolSettings(maxPoolSize = 4, minIdle = 1, poolNamePrefix = "cdc-capture-lease"))
    val leases                        = new CdcRuntimeLeaseStore(leasePool.provider("control", state.jdbcUrl, state.username, state.password))
    implicit val ec: ExecutionContext = ExecutionContext.global
    val runtime                       = new CdcCaptureRuntime(settings, leases)
    runtime.start()
    sys.addShutdownHook {
      try Await.result(runtime.stop(), Duration.Inf)
      finally leasePool.close()
    }
    val logger = org.slf4j.LoggerFactory.getLogger(getClass)
    while (runtime.failedCaptures.isEmpty) {
      Thread.sleep(5000L)
    }
    runtime.failedCaptures.foreach { case (id, err) =>
      logger.error("Capture engine entered fatal state; exiting for K8s restart capture={}", id, err)
    }
    System.exit(1)
  }
}
