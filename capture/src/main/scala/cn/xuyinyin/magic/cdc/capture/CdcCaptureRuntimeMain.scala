package cn.xuyinyin.magic.cdc.capture

import cn.xuyinyin.magic.cdc.capture.api.{CdcCaptureControlService, CdcControlHttp, CdcControlReadiness, CdcTaskRoutes}
import cn.xuyinyin.magic.cdc.capture.cluster.CaptureGuardian
import cn.xuyinyin.magic.cdc.capture.runtime.{CdcAutoRouteEvaluator, CdcCaptureRuntime}
import cn.xuyinyin.magic.cdc.cluster.{CaptureRingProtocol, CdcBinaryWireSerializer, CdcRuntimeLeaseStore, TablePushProtocol}
import cn.xuyinyin.magic.cdc.cluster.ddata.CdcQosStateCache
import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, CdcPlatformSettings, CdcTaskService}
import cn.xuyinyin.magic.cdc.control.{CdcAutoRouteStore, CdcClusterTelemetryStore, CdcQosStore, CdcTaskStore}
import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcJdbc, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.{CdcMetrics, CompressedPushBatch, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
import cn.xuyinyin.magic.cdc.sharedlog.ring.{CaptureRingBuffer, CaptureRingResponder}
import cn.xuyinyin.magic.cdc.sharedlog.wal.{PekkoWalClusterCoordinator, PekkoWalPrimaryLog, PekkoWalSegmentStore}
import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
import org.apache.pekko.http.scaladsl.server.Directives._
import spray.json._

import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicLong

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import java.sql.Connection
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.util.control.NonFatal

import com.typesafe.config.{Config, ConfigFactory}
import org.apache.pekko.Done
import org.apache.pekko.actor.{ActorSystem => ClassicActorSystem, CoordinatedShutdown}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.MemberStatus
import org.apache.pekko.cluster.typed.Cluster
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.server.Route

/**
 * Global Master / Coordinator & Shared Binlog Capture entry point (`pekko-cdc-capture`).
 *
 * Boots `ActorSystem[CaptureGuardian.Command](CaptureGuardian(...))` directly (modeled after
 * `Prism-Pekko`'s `PrismServer` + `PrismGuardian`), binding the HTTP Control Plane & Runtime UI
 * onto the same typed ActorSystem.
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
    val clusterActive = isClusterMode(config)
    val bootstrapEnabled =
      config.hasPath("pekko.cdc.cluster-bootstrap.enabled") &&
        config.getBoolean("pekko.cdc.cluster-bootstrap.enabled")
    val clusterPushEnabled =
      clusterActive && config.hasPath("pekko.cdc.cluster-push.enabled") &&
        config.getBoolean("pekko.cdc.cluster-push.enabled")

    val state = settings.captures.head.controlState
    val masterPool = new CdcConnectionPool(
      CdcPoolSettings(
        maxPoolSize = 4,
        minIdle = 0,
        connectionTimeoutMs = 1500L,
        idleTimeoutMs = 15000L,
        maxLifetimeMs = 120000L,
        poolNamePrefix = "cdc-master-control"))
    val openControl =
      masterPool.provider("control", CdcJdbc.withTimeouts(state.jdbcUrl), state.username, state.password)
    val openRuntimeControl =
      masterPool.provider("runtime-control", CdcJdbc.withTimeouts(state.jdbcUrl), state.username, state.password, maxPoolSize = 2)
    val openReadiness =
      masterPool.provider("api-readiness", CdcJdbc.withTimeouts(state.jdbcUrl), state.username, state.password, maxPoolSize = 1)
    val releaseExternalTargetClaim: cn.xuyinyin.magic.cdc.config.CdcTaskView => Unit = { view =>
      view.targetId.flatMap(tid => settings.targets.find(_.id == tid)).foreach { ep =>
        val targetConn =
          masterPool.open(s"target-${ep.id}", CdcJdbc.withTimeouts(ep.jdbcUrl), ep.username, ep.password, maxPoolSize = 2)
        try {
          val ps = targetConn.prepareStatement("DELETE FROM pekko_bootstrap_targets WHERE bootstrap_id = ?")
          try {
            ps.setString(1, view.taskId)
            ps.executeUpdate()
          } finally ps.close()
        } finally targetConn.close()
      }
    }
    val leases = new CdcRuntimeLeaseStore(openRuntimeControl)
    val store = new CdcTaskStore(
      openControl,
      settings.limits,
      requireCaptureReadiness = true,
      releaseExternalTargetClaim = releaseExternalTargetClaim,
      defaultTargetId = settings.resolveTarget(None).map(_.id))
    store.initialize()
    val telemetryStore = new CdcClusterTelemetryStore(openControl)
    telemetryStore.initialize()
    val nodeTelemetryStore = new CdcClusterTelemetryStore(openRuntimeControl)
    val qosStore = new CdcQosStore(openControl)
    qosStore.initialize()
    qosStore.list().foreach(CdcQosStateCache.globalReadView.putLocal)
    val autoRouteStore = new CdcAutoRouteStore(openControl)
    autoRouteStore.initialize()

    val openTargetForRule: (String, Option[String]) => (Connection, String) = { (capId, targetIdOpt) =>
      settings.resolveTarget(targetIdOpt) match {
        case Some(ep) =>
          val c = masterPool.open(
            s"autoroute-target-${ep.id}",
            ep.jdbcUrl,
            ep.username,
            ep.password,
            maxPoolSize = 2)
          (c, ep.dialect)
        case None =>
          val cap = settings.captures.find(_.id == capId).getOrElse(settings.captures.head)
          val c = masterPool.open(
            s"autoroute-state-$capId",
            CdcJdbc.withTimeouts(cap.controlState.jdbcUrl),
            cap.controlState.username,
            cap.controlState.password,
            maxPoolSize = 2)
          (c, "mysql")
      }
    }

    val (nodeId, nodeAddress) = resolveNodeIdentity(config, "capture")
    val readyPromise          = Promise[CdcCaptureRuntime]()
    val qosCachePromise       = Promise[Option[org.apache.pekko.actor.typed.ActorRef[CdcQosStateCache.Command]]]()
    @volatile var evaluatorRef: CdcAutoRouteEvaluator = null
    val captureRingBuffer = new CaptureRingBuffer()
    val v2Flags           = cn.xuyinyin.magic.cdc.config.CdcV2FeatureFlags.fromConfig(config)
    logger.info("Capture runtime v2 feature flags: {}", v2Flags.summary)
    val sharedLogBackend: String = v2Flags.sharedLogBackend
    val primaryWalBaseDir: String = v2Flags.walDir
    val primaryWalByCapture: Map[String, PekkoWalPrimaryLog] =
      if (v2Flags.isPekkoWalPrimary) {
        settings.captures.map { cap =>
          val dir = Paths.get(primaryWalBaseDir, cap.id)
          logger.info("Pekko-Native v2 PRIMARY WAL backend enabled for capture={} at {}", cap.id, dir)
          val segStore =
            new PekkoWalSegmentStore(
              dir,
              maxSegmentBytes = 64L * 1024L * 1024L,
              maxFramesPerSegment = 100000,
              syncOnAppend = v2Flags.walSyncOnAppend)
          cap.id -> new PekkoWalPrimaryLog(segStore)
        }.toMap
      } else Map.empty
    val walShadowDirOpt: Option[String] = v2Flags.effectiveWalShadowDir
    val walShadowStoreOpt: Option[PekkoWalSegmentStore] = walShadowDirOpt.map { dir =>
      logger.info("Pekko-Native v2 WAL shadow segment store enabled at {}", dir)
      new PekkoWalSegmentStore(Paths.get(dir), maxSegmentBytes = 64L * 1024L * 1024L, maxFramesPerSegment = 100000)
    }
    val walShadowFrames  = new AtomicLong(0L)
    val walShadowNanos   = new AtomicLong(0L)
    val walShadowBatches = new AtomicLong(0L)
    val walShadowSeqGen  = new AtomicLong(walShadowStoreOpt.map(_.lastSeq).getOrElse(0L))

    val guardian = CaptureGuardian(
      clusterActive = clusterActive,
      bootstrapEnabled = bootstrapEnabled,
      nodeId = nodeId,
      nodeAddress = nodeAddress,
      settings = settings,
      telemetryStore = telemetryStore,
      nodeTelemetryStore = nodeTelemetryStore,
      buildRuntime = sys => {
        val autoEvaluator = new CdcAutoRouteEvaluator(
          autoRouteStore = autoRouteStore,
          taskStore = store,
          openTargetForRule = openTargetForRule
        )
        val onSubscriptionReady: String => Unit = taskId =>
          if (clusterActive) {
            try ClusterSharding(sys).entityRefFor(TablePushProtocol.TypeKey, taskId) ! TablePushProtocol.WakeStart()
            catch {
              case NonFatal(error) =>
                logger.debug("CDC ready task wake deferred task={}: {}", taskId, error.getMessage)
            }
          }
        evaluatorRef = autoEvaluator
        val ringResponders =
          if (clusterActive) {
            settings.captures.map { cap =>
              val ref = sys.systemActorOf(
                CaptureRingResponder(
                  cap.id,
                  captureRingBuffer,
                  primaryWalByCapture.get(cap.id),
                  startRegistered = false),
                s"cdc-ring-${cap.id}")
              cap.id -> ref
            }.toMap
          } else Map.empty[String, org.apache.pekko.actor.typed.ActorRef[CaptureRingProtocol.Command]]
        val walCoordinators =
          if (clusterActive) {
            primaryWalByCapture.map { case (capId, pw) =>
              val ref = sys.systemActorOf(
                PekkoWalClusterCoordinator(
                  capId,
                  nodeId,
                  pw,
                  configuredQuorum = v2Flags.walQuorumSize,
                  allowQuorumDowngrade = v2Flags.walAllowQuorumDowngrade),
                s"cdc-wal-coord-$capId")
              capId -> ref
            }
          } else Map.empty[String, org.apache.pekko.actor.typed.ActorRef[PekkoWalClusterCoordinator.Command]]
        val onCaptureLeaderAcquired: (String, Long) => Unit = { (capId, epoch) =>
          ringResponders.get(capId).foreach(_ ! CaptureRingProtocol.SetLeaderActive(true))
          walCoordinators.get(capId).foreach(_ ! PekkoWalClusterCoordinator.PromoteToLeader(epoch))
        }
        val onCaptureLeaderReleased: (String, Long) => Unit = { (capId, epoch) =>
          ringResponders.get(capId).foreach(_ ! CaptureRingProtocol.SetLeaderActive(false))
          walCoordinators.get(capId).foreach(_ ! PekkoWalClusterCoordinator.DemoteToFollower(epoch))
        }
        val onGroupsAppended: Vector[PushedCaptureGroup] => Unit = { groups =>
          captureRingBuffer.recordBatch(groups)
          walShadowStoreOpt.foreach { wal =>
            try {
              val t0 = System.nanoTime()
              val walFrames = groups.map { g =>
                val walSeq = walShadowSeqGen.incrementAndGet()
                SharedLogFrame(
                  seq = walSeq,
                  epoch = 1L,
                  kind = "GROUP",
                  table = g.table,
                  subscriptionId = g.subscriptionId,
                  schemaId = g.schemaId,
                  prevSubscriptionSeq = g.prevSubscriptionSeq,
                  sourceKey = s"w-${g.subscriptionId}-${g.sequence}",
                  digest = "",
                  payload = g.payload
                )
              }
              wal.appendBatch(walFrames)
              walShadowNanos.addAndGet(System.nanoTime() - t0)
              walShadowFrames.addAndGet(walFrames.size.toLong)
              walShadowBatches.incrementAndGet()
            } catch {
              case NonFatal(e) =>
                logger.warn("WAL shadow append skipped: {}", e.getMessage)
            }
          }
          if (clusterPushEnabled) {
            try {
              groups.groupBy(_.subscriptionId).foreach { case (subId, subGroups) =>
                val batchTp = subGroups.reverseIterator.flatMap(_.traceparent).nextOption()
                val packed  = CompressedPushBatch(subId, CapturePayloadCodec.packPushBatch(subGroups), batchTp)
                ClusterSharding(sys).entityRefFor(TablePushProtocol.TypeKey, subId) !
                TablePushProtocol.PushCompressedBatch(packed)
              }
            } catch {
              case NonFatal(e) =>
                logger.debug("Cluster push skipped (durable log fallback active): {}", e.getMessage)
            }
          }
        }
        val onRemotePauseTask: (String, String) => Unit =
          if (!clusterActive) (_, _) => ()
          else { (subId, detail) =>
            try {
              ClusterSharding(sys).entityRefFor(TablePushProtocol.TypeKey, subId) !
              TablePushProtocol.RemotePause(detail)
            } catch {
              case NonFatal(e) =>
                logger.debug("RemotePause dispatch skipped for subscription={}: {}", subId, e.getMessage)
            }
          }
        new CdcCaptureRuntime(
          settings,
          leases,
          onGroupsAppended = onGroupsAppended,
          onRemotePauseTask = onRemotePauseTask,
          autoRouteEvaluatorOpt = Some(autoEvaluator),
          onSubscriptionReady = onSubscriptionReady,
          primaryWalByCapture = primaryWalByCapture,
          onCaptureLeaderAcquired = onCaptureLeaderAcquired,
          onCaptureLeaderReleased = onCaptureLeaderReleased)(sys.executionContext)
      },
      readyPromise = readyPromise,
      qosCachePromiseOpt = Some(qosCachePromise)
    )

    val system: ActorSystem[CaptureGuardian.Command] = ActorSystem(guardian, sysName, config)
    implicit val ec: ExecutionContext                = system.executionContext
    implicit val classic: ClassicActorSystem         = system.classicSystem

    val runtime     = Await.result(readyPromise.future, 30.seconds)
    val qosCacheOpt = scala.util.Try(Await.result(qosCachePromise.future, 5.seconds)).toOption.flatten
    qosCacheOpt.foreach(_ ! CdcQosStateCache.SeedPolicies(qosStore.list()))

    def sourceJdbcUrl(cap: CdcCaptureSettings): String =
      if (cap.sourceDialect == "postgres")
        s"jdbc:postgresql://${cap.source.host}:${cap.source.port}/${cap.source.database}?connectTimeout=5&socketTimeout=5"
      else
        s"jdbc:mysql://${cap.source.host}:${cap.source.port}/${cap.source.database}" +
          "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&connectTimeout=5000&socketTimeout=5000"
    val openSourceForCapture: CdcCaptureSettings => Connection = cap =>
      masterPool.open("source-catalog", sourceJdbcUrl(cap), cap.source.username, cap.source.password, maxPoolSize = 2)

    val controlService = new CdcCaptureControlService(
      settings = settings,
      store = store,
      telemetryStore = telemetryStore,
      openSourceForCapture = openSourceForCapture,
      shardingSystemOpt = if (clusterActive) Some(system) else None,
      failedCapturesFn = () => runtime.failedCaptures.toMap,
      runtimeConfigOpt = Some(config),
      qosStoreOpt = Some(qosStore),
      qosCacheRefOpt = qosCacheOpt,
      autoRouteStoreOpt = Some(autoRouteStore),
      autoRouteEvaluatorOpt = Option(evaluatorRef),
      resolveCaptureStoreFn = cid => runtime.activeStore(cid),
      openVerificationSource = Some(cap => java.sql.DriverManager.getConnection(
        sourceJdbcUrl(cap), cap.source.username, cap.source.password)),
      primaryWalByCapture = primaryWalByCapture
    )

    val grace =
      if (config.hasPath("http.shutdown-grace")) config.getDuration("http.shutdown-grace").toMillis.millis
      else 5.seconds
    val readiness = new CdcControlReadiness(
      openReadiness,
      () => controlService.acceptsControlRequests && !runtime.isDraining &&
        (!clusterActive || Cluster(system).selfMember.status == MemberStatus.Up))
    val v2StatusRoute = path("api" / "v1" / "cdc-v2" / "status") {
      get {
        val (serMsgs, deserMsgs, serBytes, deserBytes) = CdcBinaryWireSerializer.wireStats
        val (rec, evict, hits, misses)                 = captureRingBuffer.stats
        val walBatches                                 = walShadowBatches.get()
        val avgMicros =
          if (walBatches > 0L) (walShadowNanos.get().toDouble / walBatches.toDouble) / 1000.0
          else 0.0
        val primaryWalSummary = primaryWalByCapture.headOption.map { case (_, pw) =>
          val (pf, pb, pAvgUs) = pw.stats
          JsObject(
            "enabled"         -> JsBoolean(true),
            "quorumEnabled"   -> JsBoolean(pw.isQuorumEnabled),
            "dir"             -> JsString(primaryWalBaseDir),
            "lastSeq"         -> JsNumber(pw.store.lastSeq),
            "segmentCount"    -> JsNumber(pw.store.segmentCount),
            "pinnedCount"     -> JsNumber(pw.store.pinnedCount),
            "indexedKeyCount" -> JsNumber(pw.store.indexedKeyCount),
            "reclaimedFrames" -> JsNumber(pw.totalReclaimedFrames),
            "totalFrames"     -> JsNumber(pf),
            "totalBatches"    -> JsNumber(pb),
            "avgBatchMicros"  -> JsNumber(BigDecimal(pAvgUs).setScale(2, BigDecimal.RoundingMode.HALF_UP))
          )
        }.getOrElse(JsObject("enabled" -> JsBoolean(false)))
        val body = JsObject(
          "sharedLogBackend" -> JsString(sharedLogBackend),
          "binaryWire" -> JsObject(
            "serializerId"      -> JsNumber(CdcBinaryWireSerializer.SerializerId),
            "serializedCount"   -> JsNumber(serMsgs),
            "deserializedCount" -> JsNumber(deserMsgs),
            "serializedBytes"   -> JsNumber(serBytes),
            "deserializedBytes" -> JsNumber(deserBytes)
          ),
          "captureRing" -> JsObject(
            "maxBytes"        -> JsNumber(captureRingBuffer.maxBytes),
            "currentFrames"   -> JsNumber(captureRingBuffer.currentFrames),
            "currentBytes"    -> JsNumber(captureRingBuffer.currentBytes),
            "evictedFloorSeq" -> JsNumber(captureRingBuffer.evictedFloorSeq),
            "highestSeq"      -> JsNumber(captureRingBuffer.highestRecordedSeq),
            "recorded"        -> JsNumber(rec),
            "evicted"         -> JsNumber(evict),
            "hits"            -> JsNumber(hits),
            "misses"          -> JsNumber(misses)
          ),
          "walPrimary" -> primaryWalSummary,
          "walShadow" -> JsObject(
            "enabled"         -> JsBoolean(walShadowStoreOpt.isDefined),
            "dir"             -> JsString(walShadowDirOpt.getOrElse("")),
            "lastSeq"         -> JsNumber(walShadowStoreOpt.map(_.lastSeq).getOrElse(0L)),
            "segmentCount"    -> JsNumber(walShadowStoreOpt.map(_.segmentCount).getOrElse(0)),
            "pinnedCount"     -> JsNumber(walShadowStoreOpt.map(_.pinnedCount).getOrElse(0)),
            "totalFrames"     -> JsNumber(walShadowFrames.get()),
            "totalBatches"    -> JsNumber(walBatches),
            "avgBatchMicros"  -> JsNumber(BigDecimal(avgMicros).setScale(2, BigDecimal.RoundingMode.HALF_UP))
          )
        )
        complete(StatusCodes.OK, HttpEntity(ContentTypes.`application/json`, body.compactPrint))
      }
    }
    val httpBinding = Await.result(
      Http()
        .newServerAt(httpHost, httpPort)
        .bind(CdcControlHttp(concat(v2StatusRoute, routes(controlService)), readiness))
        .map(_.addToCoordinatedShutdown(grace)),
      30.seconds
    )
    logger.info(
      "CDC Capture Guardian & Runtime Web UI bound at {}/ui (API: /api/v1/cdc-status, /api/v1/cdc-cluster, /metrics)",
      httpBinding.localAddress)

    val metricsPort =
      if (config.hasPath("pekko.cdc.metrics.port")) config.getInt("pekko.cdc.metrics.port") else 0
    val auxMetricsServerOpt = startAuxiliaryMetricsServer(metricsPort, httpPort, logger)

    // Hand over first, close second. CoordinatedShutdown's own phases (cluster leave in particular) cost
    // 1.3-2.6 s on the lab cluster, and while they run this pod still holds the lease. With local
    // election a successor is watching the row every 200 ms, so that window is now pure dead time.
    //
    // `beginDrain` marks the row `DRAINING` and closes the readers; the successor only takes over once
    // the session-scoped `GET_LOCK` actually disappears, so this publishes intent without ever allowing
    // a second binlog reader.
    CoordinatedShutdown(system).addTask(
      CoordinatedShutdown.PhaseBeforeClusterShutdown,
      "hand-over-cdc-captures") { () =>
      Future {
        runtime.beginDrain()
        Done
      }(scala.concurrent.ExecutionContext.parasitic)
    }

    // Runs last, and that is not the bottleneck - verified, not assumed.
    //
    // A takeover has three intervals, measured on a settled four-member cluster:
    //
    //   t0 delete -> member removed   ~2.1 s   cluster leave convergence (gossip)
    //   member removed -> lease back  ~0.25 s  shard re-allocation + `acquireLease` fallback
    //   lease back -> actually streaming ~2.5 s store init, startup GC, Debezium engine start
    //
    // Owned by the pod, not by cluster membership: every capture pod runs a local domain actor and
    // polls the lease row plus the source `GET_LOCK`, so a release is noticed within one probe
    // interval (~200 ms) instead of waiting for gossip to remove a dead member. Releasing earlier
    // still helps, because the successor's probe reads this row.
    CoordinatedShutdown(system).addTask(
      CoordinatedShutdown.PhaseBeforeActorSystemTerminate,
      "stop-cdc-capture-master") { () =>
      readiness.close()
      primaryWalByCapture.values.foreach(_.close())
      walShadowStoreOpt.foreach(_.close())
      controlService.close()
      auxMetricsServerOpt.foreach(_.stop(0))
      runtime.stop().map(_ => Done).andThen { case _ => masterPool.close() }
    }

    Await.result(system.whenTerminated, Duration.Inf)
    if (runtime.failedCaptures.nonEmpty) {
      System.exit(1)
    }
  }
}
