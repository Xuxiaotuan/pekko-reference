package cn.xuyinyin.magic.cdc.worker

import cn.xuyinyin.magic.cdc.config.{CdcPlatformSettings, CdcTaskService, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcJdbc, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.worker.api.{CdcTaskRoutes, CdcTaskStore}
import cn.xuyinyin.magic.cdc.worker.kernel.CdcBootstrapKernel
import cn.xuyinyin.magic.cdc.worker.stream.ShardedCdcWorkerService

import scala.util.control.NonFatal

import com.typesafe.config.{Config, ConfigFactory}
import com.typesafe.scalalogging.Logger
import org.apache.pekko.actor.{ActorSystem => ClassicActorSystem, CoordinatedShutdown}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.management.cluster.bootstrap.ClusterBootstrap
import org.apache.pekko.management.scaladsl.PekkoManagement

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

/**
 * Unified Pekko-native CDC Worker runtime entry point.
 *
 * Boots Pekko Cluster + Cluster Bootstrap + TableCdcSharding (ShardedCdcWorkerService)
 * and binds the HTTP control API.
 */
object CdcRuntime {
  private val logger = Logger(getClass)

  final case class Running(system: ActorSystem[Nothing], service: CdcTaskService, binding: Http.ServerBinding)

  private[magic] def routes(service: CdcTaskService)(implicit ec: ExecutionContext): Route =
    new CdcTaskRoutes(Some(service)).routes

  private[magic] def isClusterMode(config: Config): Boolean =
    config.hasPath("pekko.actor.provider") && config.getString("pekko.actor.provider") == "cluster"

  private[magic] def httpAddress(config: Config): (String, Int) = {
    val prefix = "pekko.cdc-standalone.http."
    val host   = if (config.hasPath(prefix + "host")) config.getString(prefix + "host") else "127.0.0.1"
    if (!isClusterMode(config))
      require(Set("127.0.0.1", "localhost", "::1").contains(host), "CDC standalone API requires a loopback host")
    require(config.hasPath(prefix + "port"), "CDC standalone API port must be configured")
    val port = config.getInt(prefix + "port")
    require(port >= 0 && port <= 65535, "invalid CDC standalone API port")
    host -> port
  }

  def start(config: Config): Future[Running] = {
    val settings =
      CdcPlatformSettings.load(config).getOrElse(throw new IllegalArgumentException("CDC platform must be enabled"))
    val (host, port) = httpAddress(config)
    val grace        = config.getDuration("http.shutdown-grace").toMillis.millis
    val phase = config.getDuration("pekko.coordinated-shutdown.phases.service-requests-done.timeout").toMillis.millis
    require(grace.length > 0 && grace < phase, "HTTP shutdown grace must be less than the coordinated shutdown timeout")

    val phaseDefault =
      ConfigFactory.parseString("pekko.coordinated-shutdown.phases.before-actor-system-terminate.timeout = 20s")
    val resolved = config.withFallback(phaseDefault).resolve()
    val system   = ActorSystem[Nothing](Behaviors.empty, config.getString("pekko.pekko-sys"), resolved)

    implicit val ec: ExecutionContext        = system.executionContext
    implicit val classic: ClassicActorSystem = system.classicSystem

    try {
      if (isClusterMode(resolved)) {
        PekkoManagement(system).start()
        if (resolved.hasPath("pekko.cdc.cluster-bootstrap.enabled") && resolved.getBoolean(
            "pekko.cdc.cluster-bootstrap.enabled")) {
          ClusterBootstrap(system).start()
        }
      }

      val state = MySQLCdcStateConfig.load(resolved)
      val controlPool = new CdcConnectionPool(
        CdcPoolSettings(maxPoolSize = 8, minIdle = 1, poolNamePrefix = "cdc-worker-control"))
      val openControl =
        controlPool.provider("control", CdcJdbc.withTimeouts(state.jdbcUrl), state.username, state.password)

      val store = new CdcTaskStore(openControl, settings.limits, requireCaptureReadiness = true)
      val observe: (String, spray.json.JsObject) => Unit = {
        case (kind, data)
            if Set(
              "WINDOW_REGISTERED",
              "BASELINE_T",
              "WINDOW_COMPLETE",
              "PARALLEL_SNAPSHOT_COMPLETE",
              "DISTRIBUTED_SNAPSHOT_COMPLETE",
              "F_READY",
              "REPLAY_T",
              "ACTIVATION_T",
              "STREAMING",
              "ONLINE_DDL_EVOLVED",
              "FAILURE").contains(kind) =>
          logger.info("CDC event={} detail={}", kind, data.compactPrint)
        case _ => ()
      }
      val kernel  = new CdcBootstrapKernel(settings, system, observe = observe, captureEnabled = false)
      val service = new ShardedCdcWorkerService(system, store, kernel, settings)

      CoordinatedShutdown(system).addTask(
        CoordinatedShutdown.PhaseBeforeActorSystemTerminate,
        "stop-sharded-cdc-worker") { () =>
        service.stop().andThen { case _ => controlPool.close() }
      }

      Http()
        .newServerAt(host, port)
        .bind(routes(service))
        .map(binding => Running(system, service, binding.addToCoordinatedShutdown(grace)))
        .recoverWith { case NonFatal(error) =>
          controlPool.close()
          system.terminate()
          Future.failed(error)
        }
    } catch {
      case NonFatal(error) =>
        system.terminate()
        throw error
    }
  }

  def main(args: Array[String]): Unit = {
    require(args.isEmpty, "configure CDC runtime through the application configuration")
    val running = Await.result(start(ConfigFactory.load()), Duration.Inf)
    logger.info(
      "CDC Worker API bound at {}; runtime status is available at /api/v1/cdc-status",
      running.binding.localAddress)
    try Await.result(running.system.whenTerminated, Duration.Inf)
    catch { case _: InterruptedException => running.system.terminate() }
  }
}
