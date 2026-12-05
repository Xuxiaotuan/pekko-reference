package cn.xuyinyin.magic.cdc.capture

import cn.xuyinyin.magic.cdc.capture.api.{CdcCaptureControlService, CdcTaskRoutes}
import cn.xuyinyin.magic.cdc.capture.runtime.{CaptureDomainSharding, CdcCaptureRuntime}
import cn.xuyinyin.magic.cdc.cluster.{CdcRuntimeLeaseStore, TablePushProtocol}
import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, CdcPlatformSettings, CdcTaskService}
import cn.xuyinyin.magic.cdc.control.{CdcClusterNodeReporter, CdcClusterTelemetryStore, CdcTaskStore}
import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcJdbc, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.{CdcMetrics, CompressedPushBatch, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import java.sql.Connection
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}
import scala.util.control.NonFatal

import com.typesafe.config.{Config, ConfigFactory}
import org.apache.pekko.actor.{ActorSystem => ClassicActorSystem, CoordinatedShutdown}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity}
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.management.cluster.bootstrap.ClusterBootstrap
import org.apache.pekko.management.scaladsl.PekkoManagement

/**
 * Global Master / Coordinator & Shared Binlog Capture entry point (`pekko-cdc-capture`).
 *
 * Aligns with Flink JobManager / Spark Master architecture:
 *   - Hosts global REST Control Plane (`/api/v1/cdc-*`), Cluster-Aggregated Runtime Web UI (`:8080/ui`),
 *     and Prometheus `/metrics`.
 *   - Hosts warm-standby sharded Binlog Capture (`D`) + Range-Partitioned Shared Log (`L`).
 *   - Dispatches control commands and Artery compressed push batches to headless `pekko-cdc-worker`
 *     TaskManager pods over Pekko Cluster Sharding.
 */
object CdcCaptureRuntimeMain {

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

  private def resolveMasterBindAddress(config: Config): (String, Int) =
    if (config.hasPath("pekko.cdc-standalone.http.port")) httpAddress(config)
    else if (isClusterMode(config)) "0.0.0.0" -> 8080
    else "127.0.0.1"                          -> 8080

  private def resolveNodeIdentity(config: Config, role: String): (String, String) = {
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
    s"$role-$host-$pid" -> s"$host:$port"
  }

  private def startAuxiliaryMetricsServer(port: Int, httpPort: Int, logger: org.slf4j.Logger): Option[HttpServer] =
    if (port <= 0 || port == httpPort) None
    else {
      val server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0)
      server.createContext(
        "/metrics",
        (exchange: HttpExchange) => {
          val body = CdcMetrics.renderPrometheus().getBytes(StandardCharsets.UTF_8)
          exchange.getResponseHeaders.set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
          exchange.sendResponseHeaders(200, body.length.toLong)
          val out = exchange.getResponseBody
          try out.write(body)
          finally out.close()
        }
      )
      server.setExecutor(null)
      server.start()
      logger.info("Capture auxiliary Prometheus metrics server bound at 0.0.0.0:{}/metrics", Int.box(port))
      Some(server)
    }

  def main(args: Array[String]): Unit = {
    require(args.isEmpty, "configure CaptureRuntime through the application configuration")
    val logger  = org.slf4j.LoggerFactory.getLogger(getClass)
    val rawConf = ConfigFactory.load()
    val settings =
      CdcPlatformSettings.load(rawConf).getOrElse(throw new IllegalArgumentException("CDC platform must be enabled"))
    val (httpHost, httpPort) = resolveMasterBindAddress(rawConf)

    val phaseDefault =
      ConfigFactory.parseString("pekko.coordinated-shutdown.phases.before-actor-system-terminate.timeout = 20s")
    val config  = rawConf.withFallback(phaseDefault).resolve()
    val sysName = if (config.hasPath("pekko.pekko-sys")) config.getString("pekko.pekko-sys") else "pekko-cdc-master"
    val system  = ActorSystem[Nothing](Behaviors.empty, sysName, config)

    implicit val ec: ExecutionContext        = system.executionContext
    implicit val classic: ClassicActorSystem = system.classicSystem

    val clusterActive = isClusterMode(config)
    if (clusterActive) {
      PekkoManagement(system).start()
      if (config.hasPath("pekko.cdc.cluster-bootstrap.enabled") && config.getBoolean(
          "pekko.cdc.cluster-bootstrap.enabled")) {
        ClusterBootstrap(system).start()
      }
      // Initialize Sharding proxy (role="worker") for both Artery direct push and Master lifecycle control commands.
      ClusterSharding(system).init(
        Entity(TablePushProtocol.TypeKey)(_ => Behaviors.empty[TablePushProtocol.Command]).withRole("worker"))
      logger.info("Capture Master initialized ClusterSharding proxy (system={}, targetRole=worker)", sysName)
    }

    val state = settings.captures.head.controlState
    val masterPool = new CdcConnectionPool(
      CdcPoolSettings(maxPoolSize = 8, minIdle = 1, poolNamePrefix = "cdc-master-control"))
    val openControl =
      masterPool.provider("control", CdcJdbc.withTimeouts(state.jdbcUrl), state.username, state.password)
    val leases = new CdcRuntimeLeaseStore(openControl)

    val store = new CdcTaskStore(openControl, settings.limits, requireCaptureReadiness = true)
    store.initialize()

    val telemetryStore = new CdcClusterTelemetryStore(openControl)
    telemetryStore.initialize()

    val (nodeId, nodeAddress) = resolveNodeIdentity(config, "capture")

    val clusterPushEnabled =
      clusterActive && config.hasPath("pekko.cdc.cluster-push.enabled") && config.getBoolean(
        "pekko.cdc.cluster-push.enabled")

    val onGroupsAppended: Vector[PushedCaptureGroup] => Unit =
      if (!clusterPushEnabled) _ => ()
      else { groups =>
        try {
          groups.groupBy(_.subscriptionId).foreach { case (subId, subGroups) =>
            val packed = CompressedPushBatch(subId, CapturePayloadCodec.packPushBatch(subGroups))
            ClusterSharding(system).entityRefFor(TablePushProtocol.TypeKey, subId) !
            TablePushProtocol.PushCompressedBatch(packed)
          }
        } catch {
          case NonFatal(e) =>
            logger.debug("Cluster push skipped (durable log fallback active): {}", e.getMessage)
        }
      }

    val openSourceForCapture: CdcCaptureSettings => Connection = { cap =>
      val sourceUrl =
        s"jdbc:mysql://${cap.source.host}:${cap.source.port}/${cap.source.database}" +
          "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&connectTimeout=5000&socketTimeout=5000"
      masterPool.open("source-catalog", sourceUrl, cap.source.username, cap.source.password, maxPoolSize = 2)
    }

    val runtime = new CdcCaptureRuntime(settings, leases, onGroupsAppended = onGroupsAppended)
    if (clusterActive) {
      CaptureDomainSharding.init(system, settings, runtime)
      logger.info("CaptureDomainSharding initialized (sharded multi-pod HA active, role=capture)")
    } else {
      runtime.start()
    }

    val nodeReporter = new CdcClusterNodeReporter(
      store = telemetryStore,
      nodeId = nodeId,
      role = "capture",
      address = nodeAddress,
      activeEntitiesFn = () => settings.captures.size,
      hostedShardsFn = () => settings.captures.size,
      incarnationFn = () => runtime.runtimeIncarnation
    ).start()

    val controlService = new CdcCaptureControlService(
      settings = settings,
      store = store,
      telemetryStore = telemetryStore,
      openSourceForCapture = openSourceForCapture,
      shardingSystemOpt = if (clusterActive) Some(system) else None,
      failedCapturesFn = () => runtime.failedCaptures.toMap,
      runtimeConfigOpt = Some(config)
    )

    val grace =
      if (config.hasPath("http.shutdown-grace")) config.getDuration("http.shutdown-grace").toMillis.millis
      else 5.seconds
    val httpBinding = Await.result(
      Http()
        .newServerAt(httpHost, httpPort)
        .bind(routes(controlService))
        .map(_.addToCoordinatedShutdown(grace)),
      30.seconds
    )
    logger.info(
      "CDC Master Control Plane & Runtime Web UI bound at {}/ui (API: /api/v1/cdc-status, /api/v1/cdc-cluster, /metrics)",
      httpBinding.localAddress)

    val metricsPort =
      if (config.hasPath("pekko.cdc.metrics.port")) config.getInt("pekko.cdc.metrics.port") else 0
    val auxMetricsServerOpt = startAuxiliaryMetricsServer(metricsPort, httpPort, logger)

    CoordinatedShutdown(system).addTask(
      CoordinatedShutdown.PhaseBeforeActorSystemTerminate,
      "stop-cdc-capture-master") { () =>
      controlService.close()
      nodeReporter.close()
      auxMetricsServerOpt.foreach(_.stop(0))
      runtime.stop().map(_ => org.apache.pekko.Done).andThen { case _ => masterPool.close() }
    }

    while (runtime.failedCaptures.isEmpty) {
      Thread.sleep(5000L)
    }
    runtime.failedCaptures.foreach { case (id, err) =>
      logger.error("Capture engine entered fatal state; exiting for K8s restart capture={}", id, err)
    }
    nodeReporter.close()
    system.terminate()
    System.exit(1)
  }
}
