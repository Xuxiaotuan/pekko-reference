package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.config.CdcPlatformSettings

import java.lang.management.ManagementFactory
import java.util.TimeZone
import scala.jdk.CollectionConverters._

import com.typesafe.config.Config
import spray.json._

/**
 * Builds a credential-redacted runtime configuration view (`/api/v1/cdc-config`)
 * covering Pekko Cluster/Artery, Sharding, Platform limits, Capture domains, Target Sinks, and JVM runtime.
 */
private[api] object CdcRuntimeConfigView {

  def render(
      settings: CdcPlatformSettings,
      runtimeConfigOpt: Option[Config],
      systemName: String,
      numberOfShards: Int): JsObject = {
    def cfgStr(path: String, fallback: String): String =
      runtimeConfigOpt.filter(_.hasPath(path)).map(_.getValue(path).unwrapped().toString).getOrElse(fallback)

    val rt = Runtime.getRuntime
    val gcNames = scala.util
      .Try(ManagementFactory.getGarbageCollectorMXBeans.asScala.map(_.getName).mkString(", "))
      .getOrElse("G1GC")

    val pekkoSection = Vector(
      "pekko.pekko-sys"                        -> systemName,
      "pekko.actor.provider"                   -> cfgStr("pekko.actor.provider", "cluster"),
      "pekko.cluster.roles"                    -> cfgStr("pekko.cluster.roles", "[capture]"),
      "pekko.remote.artery.transport"          -> cfgStr("pekko.remote.artery.transport", "tcp"),
      "pekko.remote.artery.canonical.hostname" -> cfgStr("pekko.remote.artery.canonical.hostname", "127.0.0.1"),
      "pekko.remote.artery.canonical.port"     -> cfgStr("pekko.remote.artery.canonical.port", "2551"),
      "pekko.remote.artery.advanced.maximum-frame-size" -> cfgStr(
        "pekko.remote.artery.advanced.maximum-frame-size",
        "256 KiB"),
      "pekko.remote.artery.advanced.maximum-large-frame-size" -> cfgStr(
        "pekko.remote.artery.advanced.maximum-large-frame-size",
        "2 MiB"),
      "pekko.cluster.downing-provider-class" -> cfgStr(
        "pekko.cluster.downing-provider-class",
        "SplitBrainResolverProvider"),
      "pekko.cluster.split-brain-resolver.active-strategy" -> cfgStr(
        "pekko.cluster.split-brain-resolver.active-strategy",
        "keep-majority"),
      "pekko.cdc.cluster-push.enabled" -> cfgStr("pekko.cdc.cluster-push.enabled", "true")
    )

    val shardingSection = Vector(
      "entity.capture-domain.type-key"          -> "pekko-cdc-capture-domain (role=capture)",
      "entity.table.type-key"                   -> s"${TablePushProtocol.TypeKey.name} (role=worker)",
      "receptionist.snapshot-worker.key"        -> "pekko-cdc-snapshot-chunk-worker",
      "singleton.task-activator.name"           -> "pekko-cdc-sharded-activator",
      "pekko.cluster.sharding.number-of-shards" -> numberOfShards.toString,
      "pekko.cluster.sharding.state-store-mode" -> cfgStr("pekko.cluster.sharding.state-store-mode", "ddata"),
      "pekko.cluster.sharding.passivate-idle-entity-after" -> cfgStr(
        "pekko.cluster.sharding.passivate-idle-entity-after",
        "30m"),
      "pekko.cluster.sharding.least-shard-allocation-strategy.rebalance-threshold" ->
        cfgStr("pekko.cluster.sharding.least-shard-allocation-strategy.rebalance-threshold", "1"),
      "pekko.cluster.sharding.least-shard-allocation-strategy.max-simultaneous-rebalance" ->
        cfgStr("pekko.cluster.sharding.least-shard-allocation-strategy.max-simultaneous-rebalance", "5")
    )

    val platformSection = Vector(
      "pekko.cdc.cdc-platform.runtime-role"           -> settings.runtimeRole,
      "pekko.cdc.cdc-platform.poll-interval-ms"       -> s"${settings.pollIntervalMillis} ms",
      "pekko.cdc.cdc-platform.snapshot-steps"         -> settings.limits.snapshotSteps.toString,
      "pekko.cdc.cdc-platform.tail-steps"             -> settings.limits.tailSteps.toString,
      "pekko.cdc.cdc-platform.candidate-page"         -> settings.limits.candidatePage.toString,
      "pekko.cdc.cdc-platform.max-pending-operations" -> settings.limits.maxPendingOperations.toString,
      "pekko.cdc.cdc-platform.tail-delay-ms"          -> s"${settings.limits.tailDelayMillis} ms"
    )

    val captureSections = settings.captures.flatMap { c =>
      val bl           = c.bootstrapLimits
      val redactedJdbc = c.controlState.jdbcUrl.replaceAll("(?i)(password=)[^&]*", "$1********")
      Vector(
        s"capture.${c.id}.source" -> s"${c.source.host}:${c.source.port}/${c.source.database} (user=${c.source.username}, password=********)",
        s"capture.${c.id}.server-id"         -> c.source.serverId.toString,
        s"capture.${c.id}.state-jdbc"        -> s"$redactedJdbc (user=${c.controlState.username})",
        s"capture.${c.id}.sdk-state-account" -> s"${c.sdkState.username} (password=********)",
        s"capture.${c.id}.max-log-bytes"     -> s"${c.maxLogBytes} (${c.maxLogBytes / (1024 * 1024)} MiB)",
        s"capture.${c.id}.max-spool-bytes"   -> s"${c.maxSpoolBytes} (${c.maxSpoolBytes / (1024 * 1024)} MiB)",
        s"capture.${c.id}.per-table-max-log-bytes" -> s"${c.perTableMaxLogBytes} (${c.perTableMaxLogBytes / (1024 * 1024)} MiB)",
        s"capture.${c.id}.chunk-rows"               -> bl.chunkRows.toString,
        s"capture.${c.id}.page-rows"                -> bl.pageRows.toString,
        s"capture.${c.id}.batch-size"               -> bl.groupBatch.toString,
        s"capture.${c.id}.snapshot-parallelism"     -> bl.snapshotParallelism.toString,
        s"capture.${c.id}.apply-parallelism"        -> bl.applyParallelism.toString,
        s"capture.${c.id}.coalesce-ack-batches"     -> bl.coalesceAckBatches.toString,
        s"capture.${c.id}.ledger-retention-minutes" -> s"${bl.ledgerRetentionMinutes} min",
        s"capture.${c.id}.fast-snapshot"            -> bl.fastSnapshot.toString
      )
    }

    val targetSections =
      if (settings.targets.isEmpty)
        Vector("targets.default" -> "State/Target MySQL (MySQLCdcApplyEngine + pekko_sync_cdc_group_ledger)")
      else
        settings.targets.map { t =>
          val cleanUrl = t.jdbcUrl.replaceAll("(?i)(password=)[^&]*", "$1********")
          s"targets.${t.id}" -> s"dialect=${t.dialect}, url=$cleanUrl, user=${t.username}, password=********"
        }

    val jvmSection = Vector(
      "java.runtime.version" -> System.getProperty("java.runtime.version", System.getProperty("java.version", "")),
      "java.vm.name"         -> System.getProperty("java.vm.name", ""),
      "os.name / os.arch"    -> s"${System.getProperty("os.name", "")} / ${System.getProperty("os.arch", "")}",
      "jvm.processors"       -> rt.availableProcessors().toString,
      "jvm.max-heap"         -> s"${rt.maxMemory() / (1024 * 1024)} MiB",
      "jvm.gc.collectors"    -> gcNames,
      "user.timezone"        -> TimeZone.getDefault.getID
    )

    def kvArray(entries: Vector[(String, String)]): JsArray =
      JsArray(entries.map { case (k, v) => JsObject("key" -> JsString(k), "value" -> JsString(v)) })

    JsObject(
      "sections" -> JsArray(
        JsObject(
          "id"    -> JsString("pekko-cluster"),
          "title" -> JsString("Pekko Cluster & Artery TCP"),
          "items" -> kvArray(pekkoSection)),
        JsObject(
          "id"    -> JsString("sharding"),
          "title" -> JsString("Pekko Sharding, Singleton & Receptionist"),
          "items" -> kvArray(shardingSection)),
        JsObject(
          "id"    -> JsString("platform"),
          "title" -> JsString("CDC Control & Scheduling Limits"),
          "items" -> kvArray(platformSection)),
        JsObject(
          "id"    -> JsString("captures"),
          "title" -> JsString("Capture Domains, Shared Log (L) & Snapshot Tuning"),
          "items" -> kvArray(captureSections)),
        JsObject(
          "id"        -> JsString("targets"),
          "title"     -> JsString("Target Sink Endpoints (SPI)"),
          "items"     -> kvArray(targetSections)),
        JsObject("id" -> JsString("jvm"), "title" -> JsString("JVM & Operating System"), "items" -> kvArray(jvmSection))
      )
    )
  }
}
