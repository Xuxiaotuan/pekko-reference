package cn.xuyinyin.magic.cdc.capture

import cn.xuyinyin.magic.cdc.capture.runtime.{CaptureDomainSharding, CdcCaptureRuntime}
import cn.xuyinyin.magic.cdc.cluster.{CdcRuntimeLeaseStore, TablePushProtocol}
import cn.xuyinyin.magic.cdc.config.CdcPlatformSettings
import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.{CompressedPushBatch, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec

import scala.util.control.NonFatal

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity}
import org.apache.pekko.management.cluster.bootstrap.ClusterBootstrap
import org.apache.pekko.management.scaladsl.PekkoManagement

import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.Duration

/** Capture-only entry point. Worker scheduling remains in CdcRuntimeMain. */
object CdcCaptureRuntimeMain {
  def main(args: Array[String]): Unit = {
    require(args.isEmpty, "configure CaptureRuntime through the application configuration")
    val logger = org.slf4j.LoggerFactory.getLogger(getClass)
    val config = ConfigFactory.load()
    val settings =
      CdcPlatformSettings.load(config).getOrElse(throw new IllegalArgumentException("CDC platform must be enabled"))
    val state = settings.captures.head.controlState
    val leasePool = new CdcConnectionPool(
      CdcPoolSettings(maxPoolSize = 4, minIdle = 1, poolNamePrefix = "cdc-capture-lease"))
    val leases = new CdcRuntimeLeaseStore(leasePool.provider("control", state.jdbcUrl, state.username, state.password))

    val clusterPushEnabled =
      config.hasPath("pekko.cdc.cluster-push.enabled") && config.getBoolean("pekko.cdc.cluster-push.enabled") &&
        config.hasPath("pekko.actor.provider") && config.getString("pekko.actor.provider") == "cluster"

    val pushSystemOpt: Option[ActorSystem[Nothing]] =
      if (!clusterPushEnabled) None
      else {
        val sysName = config.getString("pekko.pekko-sys")
        val system  = ActorSystem[Nothing](Behaviors.empty, sysName, config)
        PekkoManagement(system).start()
        if (config.hasPath("pekko.cdc.cluster-bootstrap.enabled") && config.getBoolean(
            "pekko.cdc.cluster-bootstrap.enabled")) {
          ClusterBootstrap(system).start()
        }
        // Initialize Sharding proxy (role="worker") so Capture pushes directly to sharded TableActors over Artery TCP.
        ClusterSharding(system).init(
          Entity(TablePushProtocol.TypeKey)(_ => Behaviors.empty[TablePushProtocol.Command]).withRole("worker"))
        logger.info("Capture Pekko Cluster push proxy initialized (system={}, targetRole=worker)", sysName)
        Some(system)
      }

    val onGroupsAppended: Vector[PushedCaptureGroup] => Unit = pushSystemOpt match {
      case None => _ => ()
      case Some(system) =>
        groups =>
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

    implicit val ec: ExecutionContext = ExecutionContext.global
    val runtime                       = new CdcCaptureRuntime(settings, leases, onGroupsAppended = onGroupsAppended)
    pushSystemOpt match {
      case Some(system) =>
        // Cluster Sharding routes each `captureId` across `role = "capture"` pods for warm-standby HA.
        CaptureDomainSharding.init(system, settings, runtime)
        logger.info("CaptureDomainSharding initialized (sharded multi-pod HA active, role=capture)")
      case None =>
        runtime.start()
    }
    sys.addShutdownHook {
      try Await.result(runtime.stop(), Duration.Inf)
      finally {
        pushSystemOpt.foreach(_.terminate())
        leasePool.close()
      }
    }
    while (runtime.failedCaptures.isEmpty) {
      Thread.sleep(5000L)
    }
    runtime.failedCaptures.foreach { case (id, err) =>
      logger.error("Capture engine entered fatal state; exiting for K8s restart capture={}", id, err)
    }
    pushSystemOpt.foreach(_.terminate())
    System.exit(1)
  }
}
