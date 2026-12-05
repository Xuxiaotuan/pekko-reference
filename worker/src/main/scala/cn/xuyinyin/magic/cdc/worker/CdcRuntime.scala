package cn.xuyinyin.magic.cdc.worker

import cn.xuyinyin.magic.cdc.config.{CdcPlatformSettings, CdcTaskService, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.control.{CdcClusterNodeReporter, CdcClusterTelemetryStore, CdcTaskStore}
import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcJdbc, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.CdcMetrics
import cn.xuyinyin.magic.cdc.worker.kernel.CdcBootstrapKernel
import cn.xuyinyin.magic.cdc.worker.stream.ShardedCdcWorkerService

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.control.NonFatal

import com.typesafe.config.{Config, ConfigFactory}
import com.typesafe.scalalogging.Logger
import org.apache.pekko.Done
import org.apache.pekko.actor.CoordinatedShutdown
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.management.cluster.bootstrap.ClusterBootstrap
import org.apache.pekko.management.scaladsl.PekkoManagement

/**
 * Headless elastic TaskManager / Executor entry point (`pekko-cdc-worker`).
 *
 * Aligns with Flink TaskManager / Spark Executor architecture:
 *   - Carries zero `io.debezium` dependencies and zero `pekko-http` control-plane dependencies.
 *   - Hosts sharded `TableActor` entities (`TableCdcSharding`, `role = "worker"`) and `SnapshotChunkWorker`.
 *   - Reports live JVM & sharding counters every 2s to `CdcClusterTelemetryStore` so the Capture Master
 *     Web UI (`:8080/ui`) displays unified cluster-wide telemetry.
 *   - Exposes only `:2551` (Artery TCP), `:8558` (Pekko Management probes), and `:9090/metrics` (JDK Prometheus).
 */
object CdcRuntime {
  private val logger = Logger(getClass)

  final case class Running(system: ActorSystem[Nothing], service: CdcTaskService, metricsPort: Int)

  private[magic] def isClusterMode(config: Config): Boolean =
    config.hasPath("pekko.actor.provider") && config.getString("pekko.actor.provider") == "cluster"

  private def resolveNodeIdentity(config: Config): (String, String) = {
    val host =
      sys.env
        .get("HOSTNAME")
        .orElse(
          if (config.hasPath("pekko.remote.artery.canonical.hostname"))
            Some(config.getString("pekko.remote.artery.canonical.hostname"))
          else None)
        .filter(_.nonEmpty)
        .getOrElse(scala.util.Try(InetAddress.getLocalHost.getHostName).getOrElse("localhost"))
    val port =
      if (config.hasPath("pekko.remote.artery.canonical.port")) config.getInt("pekko.remote.artery.canonical.port")
      else 2551
    val pid = ProcessHandle.current().pid()
    s"worker-$host-$pid" -> s"$host:$port"
  }

  private def startWorkerMetricsServer(port: Int, store: CdcTaskStore): (Option[HttpServer], Int) =
    if (port < 0) (None, 0)
    else {
      val server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0)
      server.createContext(
        "/metrics",
        (exchange: HttpExchange) => {
          val counts =
            try store.counts
            catch { case _: Throwable => Map.empty[String, Long] }
          val body = CdcMetrics.renderPrometheus(counts).getBytes(StandardCharsets.UTF_8)
          exchange.getResponseHeaders.set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
          exchange.sendResponseHeaders(200, body.length.toLong)
          val out = exchange.getResponseBody
          try out.write(body)
          finally out.close()
        }
      )
      server.setExecutor(null)
      server.start()
      val boundPort = server.getAddress.getPort
      logger.info("CDC Worker Prometheus exporter bound at 0.0.0.0:{}/metrics", Int.box(boundPort))
      (Some(server), boundPort)
    }

  def start(config: Config): Future[Running] = {
    val settings =
      CdcPlatformSettings.load(config).getOrElse(throw new IllegalArgumentException("CDC platform must be enabled"))

    val phaseDefault =
      ConfigFactory.parseString("pekko.coordinated-shutdown.phases.before-actor-system-terminate.timeout = 20s")
    val resolved = config.withFallback(phaseDefault).resolve()
    val system   = ActorSystem[Nothing](Behaviors.empty, config.getString("pekko.pekko-sys"), resolved)

    implicit val ec: ExecutionContext = system.executionContext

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

      val store          = new CdcTaskStore(openControl, settings.limits, requireCaptureReadiness = true)
      val telemetryStore = new CdcClusterTelemetryStore(openControl)
      telemetryStore.initialize()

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

      val numShards =
        if (resolved.hasPath("pekko.cluster.sharding.number-of-shards"))
          math.max(1, resolved.getInt("pekko.cluster.sharding.number-of-shards"))
        else 100
      val (nodeId, nodeAddress) = resolveNodeIdentity(resolved)
      val nodeReporter = new CdcClusterNodeReporter(
        store = telemetryStore,
        nodeId = nodeId,
        role = "worker",
        address = nodeAddress,
        activeEntitiesFn = () => service.activeLocalEntityCount,
        hostedShardsFn = () => service.activeLocalEntityIds.map(id => math.abs(id.hashCode % numShards)).distinct.size,
        activeEntityIdsFn = () => service.activeLocalEntityIds
      ).start()

      val configuredMetricsPort =
        if (resolved.hasPath("pekko.cdc.metrics.port")) resolved.getInt("pekko.cdc.metrics.port")
        else if (isClusterMode(resolved)) 9090
        else -1
      val (metricsServerOpt, boundMetricsPort) = startWorkerMetricsServer(configuredMetricsPort, store)

      CoordinatedShutdown(system).addTask(
        CoordinatedShutdown.PhaseBeforeActorSystemTerminate,
        "stop-sharded-cdc-worker") { () =>
        nodeReporter.close()
        metricsServerOpt.foreach(_.stop(0))
        service.stop().map(_ => Done).andThen { case _ => controlPool.close() }
      }

      Future.successful(Running(system, service, boundMetricsPort))
    } catch {
      case NonFatal(error) =>
        system.terminate()
        throw error
    }
  }

  def main(args: Array[String]): Unit = {
    require(args.isEmpty, "configure CDC worker runtime through the application configuration")
    val running = Await.result(start(ConfigFactory.load()), Duration.Inf)
    logger.info(
      "CDC Worker TaskManager active (system={}, metricsPort={}); global Web UI is served by Capture Master",
      running.system.name,
      Int.box(running.metricsPort))
    try Await.result(running.system.whenTerminated, Duration.Inf)
    catch { case _: InterruptedException => running.system.terminate() }
  }
}
