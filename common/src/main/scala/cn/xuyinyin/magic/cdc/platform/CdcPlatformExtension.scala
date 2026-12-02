package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.connectors.mysql.source.MySQLCdcStateConfig
import org.apache.pekko.Done
import org.apache.pekko.actor.CoordinatedShutdown
import org.apache.pekko.actor.typed.{ActorSystem, Extension, ExtensionId}

import java.sql.DriverManager
import scala.concurrent.ExecutionContext

/** Pekko Extension exposing the CDC platform runtime for this ActorSystem. */
final class CdcPlatformExtension(system: ActorSystem[_]) extends Extension {
  val service: Option[CdcTaskService] = CdcPlatformSettings.load(system.settings.config).map { settings =>
    val state = MySQLCdcStateConfig.load(system.settings.config)
    val openControl = () =>
      DriverManager.getConnection(CdcJdbc.withTimeouts(state.jdbcUrl), state.username, state.password)

    val store = new CdcTaskStore(
      openControl,
      settings.limits,
      requireCaptureReadiness = settings.runtimeRole == "worker")
    val runtimeLeases = new cn.xuyinyin.magic.cdc.runtime.CdcRuntimeLeaseStore(openControl)
    val diagnostics: (String, spray.json.JsObject) => Unit = (kind, data) => {
      if (Set("FAILURE", "KERNEL_FAILURE", "GC_NAMESPACE_BLOCKED", "GC_PUBLICATION_DEFERRED")(kind))
        org.slf4j.LoggerFactory.getLogger(classOf[CdcPlatformExtension]).warn("CDC {} {}", kind, data.compactPrint)
    }
    val kernel = new CdcBootstrapKernel(
      settings,
      system,
      observe = diagnostics,
      savepointTasks = Some(store),
      captureEnabled = settings.runtimeRole != "worker")
    val runtime = new CdcPlatformRuntime(
      store,
      kernel,
      settings.limits,
      polling = true,
      pollIntervalMillis = settings.pollIntervalMillis,
      runtimeLeases = if (settings.runtimeRole == "worker") Some(runtimeLeases) else None)
    CoordinatedShutdown(system).addTask(CoordinatedShutdown.PhaseBeforeActorSystemTerminate, "stop-cdc-platform") { () =>
      runtime.stopRuntime().map(_ => Done)(ExecutionContext.parasitic)
    }
    runtime
  }
}

object CdcPlatformExtension extends ExtensionId[CdcPlatformExtension] {
  override def createExtension(system: ActorSystem[_]): CdcPlatformExtension = new CdcPlatformExtension(system)
}
