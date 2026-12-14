package cn.xuyinyin.magic.cdc.worker

import cn.xuyinyin.magic.cdc.config.{CdcPlatformSettings, CdcTaskService, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.control.{CdcClusterTelemetryStore, CdcTaskStore}
import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcJdbc, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.CdcMetrics
import cn.xuyinyin.magic.cdc.worker.cluster.WorkerGuardian
import cn.xuyinyin.magic.cdc.worker.kernel.CdcBootstrapKernel
import cn.xuyinyin.magic.cdc.worker.stream.ShardedCdcWorkerService

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration._
import scala.util.control.NonFatal

import com.typesafe.config.{Config, ConfigFactory}
import com.typesafe.scalalogging.Logger
import org.apache.pekko.Done
import org.apache.pekko.actor.CoordinatedShutdown
import org.apache.pekko.actor.typed.ActorSystem

/**
 * Headless elastic TaskManager / Executor entry point (`pekko-cdc-worker`).
 *
 * Boots an explicit `ActorSystem[WorkerGuardian.Command](WorkerGuardian(...))` supervision hierarchy
 * (zero `Behaviors.empty`, zero `io.debezium` dependencies, zero `pekko-http` control-plane dependencies).
 */
object CdcRuntime {
  private val logger = Logger(getClass)

  final case class Running(system: ActorSystem[WorkerGuardian.Command], service: CdcTaskService, metricsPort: Int)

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

  private[worker] def renderCapturePool(stats: Vector[cn.xuyinyin.magic.cdc.jdbc.CdcPoolStats]): String = {
    val pools = stats.filter(_.role == "capture-log")
    Vector(
      "active" -> pools.map(_.activeConnections).sum,
      "idle" -> pools.map(_.idleConnections).sum,
      "total" -> pools.map(_.totalConnections).sum,
      "waiters" -> pools.map(_.threadsAwaitingConnection).sum
    ).map { case (field, value) =>
      val name = s"cdc_worker_pool_$field"
      s"# TYPE $name gauge\n$name{role=\"capture-log\"} $value\n"
    }.mkString
  }

  private def startWorkerMetricsServer(port: Int, store: CdcTaskStore, service: ShardedCdcWorkerService): (Option[HttpServer], Int) =
    if (port < 0) (None, 0)
    else {
      val server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0)
      server.createContext(
        "/metrics",
        (exchange: HttpExchange) => {
          val counts =
            try store.counts
            catch { case NonFatal(_) => Map.empty[String, Long] }
          val body = (CdcMetrics.renderPrometheus(counts) + renderCapturePool(service.capturePoolStats)).getBytes(StandardCharsets.UTF_8)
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

  private val notableEvents: Set[String] = Set(
    "WINDOW_REGISTERED",
    "BASELINE_T",
    "WINDOW_COMPLETE",
    "PARALLEL_SNAPSHOT_COMPLETE",
    "POSTGRES_CTID_SNAPSHOT_COMPLETE",
    "DISTRIBUTED_SNAPSHOT_COMPLETE",
    "F_READY",
    "FENCE_RESEND",
    "REPLAY_T",
    "ACTIVATION_T",
    "STREAMING",
    "ONLINE_DDL_EVOLVED",
    "FAILURE",
    "RECOVERY_EXHAUSTED",
    "SNAPSHOT_MARK",
    "SNAPSHOT_TIMELINE"
  )

  def start(config: Config): Future[Running] = {
    val settings =
      CdcPlatformSettings.load(config).getOrElse(throw new IllegalArgumentException("CDC platform must be enabled"))

    val phaseDefault =
      ConfigFactory.parseString("pekko.coordinated-shutdown.phases.before-actor-system-terminate.timeout = 20s")
    val resolved      = config.withFallback(phaseDefault).resolve()
    val state         = MySQLCdcStateConfig.load(resolved)
    val clusterActive = isClusterMode(resolved)
    val bootstrapEnabled =
      resolved.hasPath("pekko.cdc.cluster-bootstrap.enabled") &&
        resolved.getBoolean("pekko.cdc.cluster-bootstrap.enabled")
    val numShards =
      if (resolved.hasPath("pekko.cluster.sharding.number-of-shards"))
        math.max(1, resolved.getInt("pekko.cluster.sharding.number-of-shards"))
      else 100
    val (nodeId, nodeAddress) = resolveNodeIdentity(resolved)

    val controlPool = new CdcConnectionPool(
      CdcPoolSettings(
        maxPoolSize = 3,
        minIdle = 0,
        connectionTimeoutMs = 15000L,
        idleTimeoutMs = 15000L,
        maxLifetimeMs = 120000L,
        poolNamePrefix = "cdc-worker-control"))
    val openControl =
      controlPool.provider("control", CdcJdbc.withTimeouts(state.jdbcUrl), state.username, state.password)

    val releaseExternalTargetClaim: cn.xuyinyin.magic.cdc.config.CdcTaskView => Unit = { view =>
      view.targetId.flatMap(tid => settings.targets.find(_.id == tid)).foreach { ep =>
        val targetConn = controlPool.open(
          s"target-${ep.id}",
          ep.jdbcUrl,
          ep.username,
          ep.password,
          maxPoolSize = 2)
        try {
          val ps = targetConn.prepareStatement("DELETE FROM pekko_bootstrap_targets WHERE bootstrap_id = ?")
          try {
            ps.setString(1, view.taskId)
            ps.executeUpdate()
          } finally ps.close()
        } finally targetConn.close()
      }
    }
    val store = new CdcTaskStore(
      openControl,
      settings.limits,
      requireCaptureReadiness = true,
      releaseExternalTargetClaim = releaseExternalTargetClaim,
      defaultTargetId = settings.resolveTarget(None).map(_.id))
    val telemetryStore = new CdcClusterTelemetryStore(openControl)
    telemetryStore.initialize()

    val observe: (String, spray.json.JsObject) => Unit = {
      case (kind, data) if notableEvents.contains(kind) =>
        logger.info("CDC event={} detail={}", kind, data.compactPrint)
      case _ => ()
    }

    val readyPromise = Promise[ShardedCdcWorkerService]()
    val guardian = WorkerGuardian(
      clusterActive = clusterActive,
      bootstrapEnabled = bootstrapEnabled,
      nodeId = nodeId,
      nodeAddress = nodeAddress,
      numShards = numShards,
      settings = settings,
      telemetryStore = telemetryStore,
      buildServices = sys => {
        val kernel  = new CdcBootstrapKernel(settings, sys, observe = observe)
        val service = new ShardedCdcWorkerService(sys, store, kernel, settings)
        (kernel, service)
      },
      readyPromise = readyPromise
    )

    val system = ActorSystem[WorkerGuardian.Command](guardian, config.getString("pekko.pekko-sys"), resolved)
    implicit val ec: ExecutionContext = system.executionContext

    readyPromise.future
      .map { service =>
        val configuredMetricsPort =
          if (resolved.hasPath("pekko.cdc.metrics.port")) resolved.getInt("pekko.cdc.metrics.port")
          else if (clusterActive) 9090
          else -1
        val (metricsServerOpt, boundMetricsPort) = startWorkerMetricsServer(configuredMetricsPort, store, service)

        CoordinatedShutdown(system).addTask(
          CoordinatedShutdown.PhaseBeforeActorSystemTerminate,
          "stop-sharded-cdc-worker") { () =>
          metricsServerOpt.foreach(_.stop(0))
          service.stop().map(_ => Done).andThen { case _ => controlPool.close() }
        }

        Running(system, service, boundMetricsPort)
      }
      .recoverWith { case NonFatal(err) =>
        controlPool.close()
        system.terminate()
        Future.failed(err)
      }
  }

  def main(args: Array[String]): Unit = {
    require(args.isEmpty, "configure CDC worker runtime through the application configuration")
    val running = Await.result(start(ConfigFactory.load()), 60.seconds)
    logger.info(
      "CDC Worker Guardian active (system={}, metricsPort={}); global Web UI is served by Capture Master",
      running.system.name,
      Int.box(running.metricsPort))
    try Await.result(running.system.whenTerminated, Duration.Inf)
    catch { case _: InterruptedException => running.system.terminate() }
  }
}
