package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.config.{
  CdcBatchTaskRequest,
  CdcBatchTaskResult,
  CdcCaptureSettings,
  CdcCaptureView,
  CdcClusterSummary,
  CdcPlatformException,
  CdcPlatformSettings,
  CdcPlatformStatus,
  CdcSourceTableInfo,
  CdcTaskAcceptance,
  CdcTaskPage,
  CdcTaskRequest,
  CdcTaskService,
  CdcTaskView
}
import cn.xuyinyin.magic.cdc.control.{
  CdcClusterTelemetryStore,
  CdcLegacySchemaReclaimer,
  CdcSourceCatalogDiscovery,
  CdcTaskStore
}

import java.lang.management.ManagementFactory
import java.sql.Connection
import java.util.TimeZone
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

import com.typesafe.config.Config
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.cluster.typed.Cluster
import org.apache.pekko.util.Timeout
import org.slf4j.LoggerFactory
import spray.json._

/**
 * Control-Plane service hosted on `pekko-cdc-capture`.
 *
 * Coordinates:
 *   - Durable task catalog mutations (`CdcTaskStore`) and upstream table discovery (`CdcSourceCatalogDiscovery`).
 *   - Artery TCP sharding control dispatch (`WakeStart`, `RemotePause`, `RemoteResume`, `RemoteStop`)
 *     to `pekko-cdc-worker` nodes (`TablePushProtocol.TypeKey`, `role = "worker"`).
 *   - Live Pekko Actor hierarchy & sharding topology introspection (`/api/v1/cdc-topology`),
 *     redacted runtime configuration inspection (`/api/v1/cdc-config`), and cluster-wide telemetry.
 */
final class CdcCaptureControlService(
    settings: CdcPlatformSettings,
    val store: CdcTaskStore,
    val telemetryStore: CdcClusterTelemetryStore,
    openSourceForCapture: CdcCaptureSettings => Connection,
    shardingSystemOpt: Option[ActorSystem[_]] = None,
    failedCapturesFn: () => Map[String, Throwable] = () => Map.empty,
    runtimeConfigOpt: Option[Config] = None
  )(implicit ec: ExecutionContext)
    extends CdcTaskService with AutoCloseable {

  private val logger                   = LoggerFactory.getLogger(getClass)
  private val captureMaxBytes          = settings.captures.map(c => c.id -> c.maxLogBytes).toMap
  @volatile private var stopping       = false
  @volatile private var cachedActiveHw = 0

  private def numberOfShards: Int =
    runtimeConfigOpt
      .filter(_.hasPath("pekko.cluster.sharding.number-of-shards"))
      .map(c => math.max(1, c.getInt("pekko.cluster.sharding.number-of-shards")))
      .getOrElse(100)

  private def systemName: String =
    shardingSystemOpt
      .map(_.name)
      .orElse(
        runtimeConfigOpt
          .filter(_.hasPath("pekko.pekko-sys"))
          .map(_.getString("pekko.pekko-sys")))
      .getOrElse("pekko-cluster-system-prod")

  private def sendToWorkerEntity(taskId: String, cmd: TablePushProtocol.Command): Unit =
    shardingSystemOpt.foreach { sys =>
      try {
        ClusterSharding(sys).entityRefFor(TablePushProtocol.TypeKey, taskId) ! cmd
      } catch {
        case NonFatal(e) =>
          logger.debug(
            "Deferred sharding command {} for taskId={} (worker reconciler fallback active): {}",
            cmd.getClass.getSimpleName,
            taskId,
            e.getMessage)
      }
    }

  private def dispatchWakeWhenReady(taskId: String, attempt: Int): Unit =
    if (!stopping && shardingSystemOpt.isDefined) {
      try {
        store.get(taskId) match {
          case Some(view) if view.desiredState == "RUNNING" && view.phase != "CANCELED" && view.phase != "PAUSED" =>
            if (view.phase != "QUEUED" || view.captureReadiness == "CAPTURE_READY") {
              sendToWorkerEntity(taskId, TablePushProtocol.WakeStart())
            } else if (attempt < 60) {
              shardingSystemOpt.foreach { sys =>
                sys.scheduler.scheduleOnce(1.second, () => dispatchWakeWhenReady(taskId, attempt + 1))(ec)
              }
            }
          case _ => ()
        }
      } catch {
        case NonFatal(_) => ()
      }
    }

  override def status: CdcPlatformStatus = {
    val failed = failedCapturesFn()
    val state =
      if (stopping) "STOPPING"
      else if (failed.nonEmpty) "DEGRADED"
      else "ACTIVE"
    val reasonOpt = failed.headOption.map { case (cid, err) => s"capture $cid failed: ${err.getMessage}" }
    CdcPlatformStatus(
      enabled = true,
      ownerState = state,
      reason = reasonOpt,
      activeSteps = cachedActiveHw,
      maxActiveSteps = settings.limits.snapshotSteps + settings.limits.tailSteps
    )
  }

  override def captures(): Future[Vector[CdcCaptureView]] = Future {
    val summary     = telemetryStore.aggregate(System.currentTimeMillis(), captureMaxBytes)
    val ledgerByCap = summary.captureLedgers.map(l => l.captureId -> l).toMap
    val failed      = failedCapturesFn()
    settings.captures.map { c =>
      failed.get(c.id) match {
        case Some(err) =>
          CdcCaptureView(
            captureId = c.id,
            database = c.source.database,
            readiness = "FAILED",
            runtimeHealth = "FAILED",
            reason = Option(err.getMessage))
        case None =>
          val ledgerOpt = ledgerByCap.get(c.id)
          val active    = ledgerOpt.flatMap(_.ownerState).contains("ACTIVE")
          CdcCaptureView(
            captureId = c.id,
            database = c.source.database,
            readiness = if (active) "ADMISSION_READY" else ledgerOpt.flatMap(_.ownerState).getOrElse("STARTING"),
            runtimeHealth = if (active) "HEALTHY" else "WAITING",
            reason = None
          )
      }
    }
  }

  override def clusterSummary(): Future[Option[CdcClusterSummary]] = Future {
    val counts  = store.counts
    val summary = telemetryStore.aggregate(System.currentTimeMillis(), captureMaxBytes, counts)
    cachedActiveHw = summary.workerActiveEntities
    Some(summary)
  }

  private def listAllTasksInternal(): Vector[CdcTaskView] = {
    val buf                   = Vector.newBuilder[CdcTaskView]
    var after: Option[String] = None
    var pages                 = 0
    var done                  = false
    while (!done && pages < 20) {
      val p = store.listAfter(after, 100)
      buf ++= p.items
      after = p.nextAfter
      pages += 1
      if (after.isEmpty) done = true
    }
    buf.result()
  }

  override def topologyJson(): Future[JsObject] = Future {
    val now     = System.currentTimeMillis()
    val counts  = store.counts
    val summary = telemetryStore.aggregate(now, captureMaxBytes, counts)
    val tasks   = listAllTasksInternal()
    val shards  = numberOfShards
    val sysName = systemName

    // 1. Live Pekko Cluster membership state from Cluster(system)
    val pekkoClusterJson: JsObject = shardingSystemOpt match {
      case Some(sys) =>
        try {
          val state = Cluster(sys).state
          val members =
            state.members.toVector.sorted(org.apache.pekko.cluster.Member.ageOrdering).zipWithIndex.map {
              case (m, idx) =>
                JsObject(
                  "address"  -> JsString(m.address.toString),
                  "roles"    -> JsArray(m.roles.toVector.sorted.map(JsString(_))),
                  "status"   -> JsString(m.status.toString),
                  "upNumber" -> JsNumber(idx + 1)
                )
            }
          JsObject(
            "systemName"  -> JsString(sysName),
            "mode"        -> JsString("cluster"),
            "leader"      -> state.leader.map(a => JsString(a.toString)).getOrElse(JsNull),
            "unreachable" -> JsArray(state.unreachable.toVector.map(m => JsString(m.address.toString))),
            "members"     -> JsArray(members)
          )
        } catch {
          case NonFatal(_) =>
            JsObject("systemName" -> JsString(sysName), "mode" -> JsString("standalone"), "members" -> JsArray())
        }
      case None =>
        JsObject("systemName" -> JsString(sysName), "mode" -> JsString("standalone"), "members" -> JsArray())
    }

    val captureNodes = summary.nodes.filter(_.role == "capture")
    val workerNodes  = summary.nodes.filter(_.role == "worker")
    val ledgerByCap  = summary.captureLedgers.map(l => l.captureId -> l).toMap

    // Map materialized entityId -> hosting worker node
    val entityOwnerMap: Map[String, (String, String)] = (for {
      w   <- workerNodes
      eid <- w.activeEntityIds
    } yield eid -> (w.nodeId -> w.address)).toMap

    val oldestWorkerOpt = workerNodes.sortBy(_.startedAt).headOption

    // 2. Build Pekko Actor Hierarchy & Sharding Graph Nodes
    val captureActors: Vector[JsObject] = settings.captures.flatMap { cap =>
      val ledgerOpt = ledgerByCap.get(cap.id)
      val activeNodeOpt = ledgerOpt
        .flatMap(_.incarnation)
        .flatMap(inc => captureNodes.find(_.incarnation == inc))
        .orElse(captureNodes.find(_.activeEntities > 0))
        .orElse(captureNodes.headOption)
      val standbyNodes = captureNodes.filterNot(n => activeNodeOpt.exists(_.nodeId == n.nodeId))
      val shardId      = math.abs(cap.id.hashCode % shards)
      val hostAddr     = activeNodeOpt.map(_.address).getOrElse("local")
      val actorPath    = s"pekko://$sysName@$hostAddr/system/sharding/pekko-cdc-capture-domain/$shardId/${cap.id}"

      val activeDomainActor = JsObject(
        "id"           -> JsString(s"capture-domain-${cap.id}"),
        "name"         -> JsString(s"CaptureDomainActor[${cap.id}]"),
        "actorType"    -> JsString("ShardedEntity (Capture)"),
        "role"         -> JsString("capture"),
        "state"        -> JsString(ledgerOpt.flatMap(_.ownerState).getOrElse("STARTING")),
        "hostNode"     -> JsString(activeNodeOpt.map(_.nodeId).getOrElse("unassigned")),
        "standbyNodes" -> JsArray(standbyNodes.map(s => JsString(s.nodeId))),
        "actorPath"    -> JsString(actorPath),
        "shardId"      -> JsNumber(shardId),
        "metrics" -> JsObject(
          "sourceDatabase"      -> JsString(s"${cap.source.host}:${cap.source.port}/${cap.source.database}"),
          "ownerEpoch"          -> JsNumber(ledgerOpt.flatMap(_.ownerEpoch).getOrElse(0L)),
          "nextSeq"             -> JsNumber(ledgerOpt.map(_.nextSeq).getOrElse(0L)),
          "ackCheckpointSeq"    -> JsNumber(ledgerOpt.map(_.ackCheckpointSeq).getOrElse(0L)),
          "openSubscriptions"   -> JsNumber(ledgerOpt.map(_.activeSubscriptions).getOrElse(0)),
          "groupsAppendedTotal" -> JsNumber(summary.captureGroupsAppendedTotal)
        )
      )

      val sharedLogNode = JsObject(
        "id"           -> JsString(s"shared-log-${cap.id}"),
        "name"         -> JsString(s"SharedLog L (${cap.id})"),
        "actorType"    -> JsString("RangePartitionedLog (MySQL L)"),
        "role"         -> JsString("storage"),
        "state"        -> JsString("READY"),
        "hostNode"     -> JsString(s"${cap.targetHost}:${cap.targetPort}/${cap.targetDatabase}"),
        "standbyNodes" -> JsArray(),
        "actorPath" -> JsString(
          s"jdbc:mysql://${cap.targetHost}:${cap.targetPort}/${cap.targetDatabase}#pekko_capture_log"),
        "shardId" -> JsNumber(-1),
        "metrics" -> JsObject(
          "usedBytes"              -> JsNumber(ledgerOpt.map(_.usedBytes).getOrElse(0L)),
          "maxBytes"               -> JsNumber(ledgerOpt.map(_.maxBytes).getOrElse(cap.maxLogBytes)),
          "partitionsDroppedTotal" -> JsNumber(summary.partitionsDroppedTotal),
          "controlArchivedTotal"   -> JsNumber(summary.controlFramesArchivedTotal),
          "gcFreedBytesTotal"      -> JsNumber(summary.captureGcFreedBytesTotal)
        )
      )

      Vector(activeDomainActor, sharedLogNode)
    }

    val singletonHostAddr = oldestWorkerOpt.map(_.address).getOrElse("local")
    val activatorActor = JsObject(
      "id"           -> JsString("sharded-task-activator"),
      "name"         -> JsString("ShardedTaskActivator"),
      "actorType"    -> JsString("ClusterSingleton (Worker)"),
      "role"         -> JsString("worker"),
      "state"        -> JsString(if (workerNodes.nonEmpty) "ACTIVE" else "WAITING"),
      "hostNode"     -> JsString(oldestWorkerOpt.map(_.nodeId).getOrElse("unassigned")),
      "standbyNodes" -> JsArray(workerNodes.drop(1).map(w => JsString(w.nodeId))),
      "actorPath"    -> JsString(s"pekko://$sysName@$singletonHostAddr/user/pekko-cdc-sharded-activator"),
      "shardId"      -> JsNumber(-1),
      "metrics" -> JsObject(
        "reconcileInterval" -> JsString("30s"),
        "catalogTasksTotal" -> JsNumber(tasks.size),
        "runningDesired"    -> JsNumber(tasks.count(_.desiredState == "RUNNING"))
      )
    )

    val streamingCount = summary.tasksByPhase.getOrElse("STREAMING", 0L)
    val passivatedCold = math.max(0L, streamingCount - summary.workerActiveEntities.toLong)
    val tableShardingActor = JsObject(
      "id"           -> JsString("table-cdc-sharding"),
      "name"         -> JsString("TableCdcSharding (TableActor)"),
      "actorType"    -> JsString("ShardRegion (Worker)"),
      "role"         -> JsString("worker"),
      "state"        -> JsString(if (workerNodes.nonEmpty) "ACTIVE" else "WAITING"),
      "hostNode"     -> JsString(s"${workerNodes.size} Worker node(s)"),
      "standbyNodes" -> JsArray(),
      "actorPath"    -> JsString(s"pekko://$sysName/system/sharding/pekko-cdc-table"),
      "shardId"      -> JsNumber(shards),
      "metrics" -> JsObject(
        "numberOfShards"       -> JsNumber(shards),
        "hotEntitiesInHeap"    -> JsNumber(summary.workerActiveEntities),
        "coldPassivatedTables" -> JsNumber(passivatedCold),
        "idlePassivateAfter"   -> JsString("30m"),
        "pausedTables"         -> JsNumber(summary.tasksByPhase.getOrElse("PAUSED", 0L)),
        "transientRetries"     -> JsNumber(summary.transientRetriesTotal)
      )
    )

    val chunkWorkerActor = JsObject(
      "id"           -> JsString("snapshot-chunk-worker"),
      "name"         -> JsString("SnapshotChunkWorker Pool"),
      "actorType"    -> JsString("ReceptionistPool (Worker)"),
      "role"         -> JsString("worker"),
      "state"        -> JsString(if (workerNodes.nonEmpty) "REGISTERED" else "WAITING"),
      "hostNode"     -> JsString(s"${workerNodes.size} Worker node(s)"),
      "standbyNodes" -> JsArray(),
      "actorPath"    -> JsString(s"pekko://$sysName/system/pekko-cdc-snapshot-chunk-worker"),
      "shardId"      -> JsNumber(-1),
      "metrics" -> JsObject(
        "serviceKey"          -> JsString("pekko-cdc-snapshot-chunk-worker"),
        "registeredWorkers"   -> JsNumber(workerNodes.size),
        "snapshotRowsScanned" -> JsNumber(summary.snapshotRowsTotal)
      )
    )

    val journalActor = JsObject(
      "id"           -> JsString("bootstrap-journal"),
      "name"         -> JsString("BootstrapJournal (J)"),
      "actorType"    -> JsString("EventSourcedBehavior"),
      "role"         -> JsString("worker"),
      "state"        -> JsString("READY"),
      "hostNode"     -> JsString("Per-Table Child Actor"),
      "standbyNodes" -> JsArray(),
      "actorPath"    -> JsString(s"pekko://$sysName/system/sharding/pekko-cdc-table/*/journal"),
      "shardId"      -> JsNumber(-1),
      "metrics" -> JsObject(
        "plugin"                 -> JsString("pekko-persistence-jdbc"),
        "journalWritesCoalesced" -> JsNumber(summary.journalWritesCoalesced)
      )
    )

    val sinkEngineNode = JsObject(
      "id"           -> JsString("sink-apply-engine"),
      "name"         -> JsString("SinkApplyEngine (T)"),
      "actorType"    -> JsString("AtomicBatchSink + Ledger"),
      "role"         -> JsString("sink"),
      "state"        -> JsString("READY"),
      "hostNode"     -> JsString(s"${1 + settings.targets.size} Target Endpoint(s)"),
      "standbyNodes" -> JsArray(),
      "actorPath"    -> JsString("spi://cn.xuyinyin.magic.cdc.spi.SinkApplyEngine"),
      "shardId"      -> JsNumber(-1),
      "metrics" -> JsObject(
        "rowsAppliedTotal" -> JsNumber(summary.rowsAppliedTotal),
        "sinkCommitCount"  -> JsNumber(summary.sinkCommitCount),
        "latencyP50Ms"     -> JsNumber(summary.sinkP50Ms),
        "latencyP95Ms"     -> JsNumber(summary.sinkP95Ms),
        "latencyP99Ms"     -> JsNumber(summary.sinkP99Ms),
        "onlineDdlTotal"   -> JsNumber(summary.onlineDdlEvolutionsTotal)
      )
    )

    val allActors = captureActors ++ Vector(
      activatorActor,
      tableShardingActor,
      chunkWorkerActor,
      journalActor,
      sinkEngineNode
    )

    // 3. Actor Message Protocol Edges
    val primaryCapId = settings.captures.headOption.map(_.id).getOrElse("primary")
    val edges = Vector(
      JsObject(
        "from"      -> JsString(s"capture-domain-$primaryCapId"),
        "to"        -> JsString("table-cdc-sharding"),
        "protocol"  -> JsString("TablePushProtocol.PushCompressedBatch"),
        "transport" -> JsString("Artery TCP Fast-Path"),
        "volume"    -> JsNumber(summary.directPushBatchesTotal),
        "unit"      -> JsString("batches")
      ),
      JsObject(
        "from"      -> JsString(s"capture-domain-$primaryCapId"),
        "to"        -> JsString(s"shared-log-$primaryCapId"),
        "protocol"  -> JsString("MySQLCaptureStore.append (Z1 + Link_buf)"),
        "transport" -> JsString("Fenced JDBC"),
        "volume"    -> JsNumber(ledgerByCap.get(primaryCapId).map(_.nextSeq).getOrElse(0L)),
        "unit"      -> JsString("seq")
      ),
      JsObject(
        "from"      -> JsString(s"shared-log-$primaryCapId"),
        "to"        -> JsString("table-cdc-sharding"),
        "protocol"  -> JsString("CapturedLogReader.poll"),
        "transport" -> JsString("Gap-Healing Pull Fallback"),
        "volume"    -> JsNumber(summary.logPollBatchesTotal),
        "unit"      -> JsString("batches")
      ),
      JsObject(
        "from"      -> JsString("sharded-task-activator"),
        "to"        -> JsString("table-cdc-sharding"),
        "protocol"  -> JsString("TableActor.Start / StartRecovered"),
        "transport" -> JsString("Cluster Sharding"),
        "volume"    -> JsNumber(tasks.count(_.desiredState == "RUNNING")),
        "unit"      -> JsString("subscriptions")
      ),
      JsObject(
        "from"      -> JsString("table-cdc-sharding"),
        "to"        -> JsString("snapshot-chunk-worker"),
        "protocol"  -> JsString("SnapshotChunkWorker.ExecuteChunk"),
        "transport" -> JsString("Pekko Receptionist Scatter-Gather"),
        "volume"    -> JsNumber(summary.snapshotRowsTotal),
        "unit"      -> JsString("rows")
      ),
      JsObject(
        "from"      -> JsString("table-cdc-sharding"),
        "to"        -> JsString("bootstrap-journal"),
        "protocol"  -> JsString("BootstrapJournal.Persist"),
        "transport" -> JsString("EventSourced Coalesced"),
        "volume"    -> JsNumber(summary.journalWritesCoalesced),
        "unit"      -> JsString("coalesced")
      ),
      JsObject(
        "from"      -> JsString("table-cdc-sharding"),
        "to"        -> JsString("sink-apply-engine"),
        "protocol"  -> JsString("SinkApplyEngine.commit"),
        "transport" -> JsString("Atomic DML + Group Ledger"),
        "volume"    -> JsNumber(summary.rowsAppliedTotal),
        "unit"      -> JsString("groups")
      )
    )

    // 4. Per-Table Actor Placement & Four-Domain Closed-Loop Metadata (Layer 2 Drill-Down)
    val capById = settings.captures.map(c => c.id -> c).toMap
    val activeCapNodeById: Map[String, (String, String)] = settings.captures.flatMap { cap =>
      val ledgerOpt = ledgerByCap.get(cap.id)
      val activeNodeOpt = ledgerOpt
        .flatMap(_.incarnation)
        .flatMap(inc => captureNodes.find(_.incarnation == inc))
        .orElse(captureNodes.find(_.activeEntities > 0))
        .orElse(captureNodes.headOption)
      activeNodeOpt.map(n => cap.id -> (n.nodeId -> n.address))
    }.toMap

    val tablePlacements = tasks.filter(_.phase != "CANCELED").map { t =>
      val shardId          = math.abs(t.taskId.hashCode % shards)
      val capShardId       = math.abs(t.captureId.hashCode % shards)
      val ownerOpt         = entityOwnerMap.get(t.taskId)
      val capOwnerOpt      = activeCapNodeById.get(t.captureId)
      val capCfgOpt        = capById.get(t.captureId)
      val headSeq          = ledgerByCap.get(t.captureId).map(_.nextSeq).getOrElse(0L)
      val ackFloor         = summary.consumerFloors.getOrElse(t.taskId, 0L)
      val seqLag           = if (ackFloor > 0L && headSeq > ackFloor) headSeq - ackFloor else 0L
      val residency        = if (ownerOpt.isDefined) "HOT_IN_HEAP" else "COLD_PASSIVATED"
      val resolvedHostAddr = ownerOpt.map(_._2).getOrElse("sharded")
      val srcEndpoint = capCfgOpt
        .map(c => s"${c.source.host}:${c.source.port}/${c.source.database}")
        .getOrElse(t.captureId)
      val sharedLogUri = capCfgOpt
        .map(c => s"${c.targetHost}:${c.targetPort}/${c.targetDatabase}#pekko_capture_log")
        .getOrElse("pekko_capture_log")
      val targetLabel = t.targetId
        .flatMap(tid => settings.targets.find(_.id == tid).map(ep => s"${ep.id} (${ep.dialect})"))
        .getOrElse("default (mysql)")

      JsObject(
        "taskId"               -> JsString(t.taskId),
        "captureId"            -> JsString(t.captureId),
        "captureShardId"       -> JsNumber(capShardId),
        "captureNode"          -> capOwnerOpt.map(o => JsString(o._1)).getOrElse(JsNull),
        "captureAddress"       -> capOwnerOpt.map(o => JsString(o._2)).getOrElse(JsNull),
        "sourceEndpoint"       -> JsString(srcEndpoint),
        "sharedLogUri"         -> JsString(sharedLogUri),
        "targetEndpoint"       -> JsString(targetLabel),
        "table"                -> JsString(t.table),
        "targetTable"          -> JsString(t.targetTable),
        "generation"           -> JsString(t.generation),
        "phase"                -> JsString(t.phase),
        "captureReadiness"     -> JsString(t.captureReadiness),
        "runtimeHealth"        -> JsString(t.runtimeHealth),
        "retryCount"           -> JsNumber(t.retryCount),
        "failureCode"          -> t.failureCode.map(JsString(_)).getOrElse(JsNull),
        "failureDetail"        -> t.failureDetail.map(JsString(_)).getOrElse(JsNull),
        "hasInitEvidence"      -> JsBoolean(t.initializationEvidence.nonEmpty),
        "shardId"              -> JsNumber(shardId),
        "residency"            -> JsString(residency),
        "workerNode"           -> ownerOpt.map(o => JsString(o._1)).getOrElse(JsNull),
        "workerAddress"        -> ownerOpt.map(o => JsString(o._2)).getOrElse(JsNull),
        "actorPath"            -> JsString(s"pekko://$sysName@$resolvedHostAddr/system/sharding/pekko-cdc-table/$shardId/${t.taskId}"),
        "journalPersistenceId" -> JsString(s"bootstrap-v1-${t.taskId}"),
        "consumerAckSeq"       -> JsNumber(ackFloor),
        "captureHeadSeq"       -> JsNumber(headSeq),
        "seqLag"               -> JsNumber(seqLag),
        "journalRevision"      -> JsNumber(t.journalRevision)
      )
    }

    // 5. Layer 1 Physical Cluster Pod Containers (Capture Pods + Worker Pods + Cold Passivated Catalog)
    val placementByTaskId = tablePlacements.flatMap { obj =>
      obj.fields.get("taskId").collect { case JsString(tid) => tid -> obj }
    }.toMap

    val capturePodContainers: Vector[JsObject] = captureNodes.map { node =>
      val domainSlots = settings.captures.map { cap =>
        val ledgerOpt   = ledgerByCap.get(cap.id)
        val shardId     = math.abs(cap.id.hashCode % shards)
        val isOwnerHere = activeCapNodeById.get(cap.id).exists(_._1 == node.nodeId)
        JsObject(
          "captureId"         -> JsString(cap.id),
          "shardId"           -> JsNumber(shardId),
          "mode"              -> JsString(if (isOwnerHere) "ACTIVE_OWNER" else "WARM_STANDBY"),
          "ownerState"        -> JsString(if (isOwnerHere) ledgerOpt.flatMap(_.ownerState).getOrElse("ACTIVE") else "STANDBY"),
          "ownerEpoch"        -> JsNumber(ledgerOpt.flatMap(_.ownerEpoch).getOrElse(0L)),
          "nextSeq"           -> JsNumber(ledgerOpt.map(_.nextSeq).getOrElse(0L)),
          "ackCheckpointSeq"  -> JsNumber(ledgerOpt.map(_.ackCheckpointSeq).getOrElse(0L)),
          "openSubscriptions" -> JsNumber(ledgerOpt.map(_.activeSubscriptions).getOrElse(0)),
          "sourceDatabase"    -> JsString(s"${cap.source.host}:${cap.source.port}/${cap.source.database}"),
          "actorPath"         -> JsString(s"pekko://$sysName@${node.address}/system/sharding/pekko-cdc-capture-domain/$shardId/${cap.id}")
        )
      }
      val isAnyActive = domainSlots.exists(_.fields.get("mode").contains(JsString("ACTIVE_OWNER")))
      JsObject(
        "nodeId"          -> JsString(node.nodeId),
        "role"            -> JsString("capture"),
        "address"         -> JsString(node.address),
        "isActiveCapture" -> JsBoolean(isAnyActive),
        "heapUsedBytes"   -> JsNumber(node.heapUsedBytes),
        "heapMaxBytes"    -> JsNumber(node.heapMaxBytes),
        "liveThreads"     -> JsNumber(node.liveThreads),
        "cpuCores"        -> JsNumber(node.cpuCores),
        "hostedShards"    -> JsNumber(node.hostedShards),
        "gcCount"         -> JsNumber(node.gcCount),
        "gcTimeMs"        -> JsNumber(node.gcTimeMs),
        "captureDomains"  -> JsArray(domainSlots)
      )
    }

    val workerPodContainers: Vector[JsObject] = workerNodes.map { node =>
      val isSingleton = oldestWorkerOpt.exists(_.nodeId == node.nodeId)
      val hotActorsOnPod: Vector[JsObject] = node.activeEntityIds.map { eid =>
        placementByTaskId.getOrElse(
          eid, {
            val shardId = math.abs(eid.hashCode % shards)
            JsObject(
              "taskId"               -> JsString(eid),
              "table"                -> JsString(eid.take(12)),
              "targetTable"          -> JsString("unknown"),
              "generation"           -> JsString("g1"),
              "phase"                -> JsString("STREAMING"),
              "shardId"              -> JsNumber(shardId),
              "residency"            -> JsString("HOT_IN_HEAP"),
              "workerNode"           -> JsString(node.nodeId),
              "actorPath"            -> JsString(s"pekko://$sysName@${node.address}/system/sharding/pekko-cdc-table/$shardId/$eid"),
              "journalPersistenceId" -> JsString(s"bootstrap-v1-$eid"),
              "consumerAckSeq"       -> JsNumber(summary.consumerFloors.getOrElse(eid, 0L)),
              "seqLag"               -> JsNumber(0L)
            )
          }
        )
      }
      val hotShardIds = node.activeEntityIds.map(eid => math.abs(eid.hashCode % shards)).distinct.sorted
      JsObject(
        "nodeId"                 -> JsString(node.nodeId),
        "role"                   -> JsString("worker"),
        "address"                -> JsString(node.address),
        "isSingletonHost"        -> JsBoolean(isSingleton),
        "singletonActorPath"     -> (if (isSingleton) JsString(s"pekko://$sysName@${node.address}/user/pekko-cdc-sharded-activator") else JsNull),
        "receptionistKey"        -> JsString("pekko-cdc-snapshot-chunk-worker"),
        "heapUsedBytes"          -> JsNumber(node.heapUsedBytes),
        "heapMaxBytes"           -> JsNumber(node.heapMaxBytes),
        "liveThreads"            -> JsNumber(node.liveThreads),
        "cpuCores"               -> JsNumber(node.cpuCores),
        "hostedShards"           -> JsNumber(node.hostedShards),
        "hotShardIds"            -> JsArray(hotShardIds.map(JsNumber(_))),
        "activeEntities"         -> JsNumber(node.activeEntities),
        "rowsAppliedTotal"       -> JsNumber(node.rowsAppliedTotal),
        "snapshotRowsTotal"      -> JsNumber(node.snapshotRowsTotal),
        "directPushBatchesTotal" -> JsNumber(node.directPushBatchesTotal),
        "logPollBatchesTotal"    -> JsNumber(node.logPollBatchesTotal),
        "sinkP95Ms"              -> JsNumber(node.sinkP95Ms),
        "hotTableActors"         -> JsArray(hotActorsOnPod)
      )
    }

    val coldPlacements = tablePlacements.filter(_.fields.get("residency").contains(JsString("COLD_PASSIVATED")))
    val coldCatalog = JsObject(
      "totalColdCount"           -> JsNumber(coldPlacements.size),
      "streamingPassivatedCount" -> JsNumber(coldPlacements.count(_.fields.get("phase").contains(JsString("STREAMING")))),
      "pausedColdCount"          -> JsNumber(coldPlacements.count(_.fields.get("phase").contains(JsString("PAUSED")))),
      "queuedColdCount"          -> JsNumber(coldPlacements.count(_.fields.get("phase").contains(JsString("QUEUED")))),
      "passivateIdleAfter"       -> JsString("30m")
    )

    JsObject(
      "observedAt"       -> JsNumber(now),
      "numberOfShards"   -> JsNumber(shards),
      "pekkoCluster"     -> pekkoClusterJson,
      "clusterPods"      -> JsObject("captures" -> JsArray(capturePodContainers), "workers" -> JsArray(workerPodContainers)),
      "coldCatalog"      -> coldCatalog,
      "actors"           -> JsArray(allActors),
      "edges"            -> JsArray(edges),
      "tablePlacements"  -> JsArray(tablePlacements)
    )
  }

  override def configJson(): Future[JsObject] = Future {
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
      val bl = c.bootstrapLimits
      Vector(
        s"capture.${c.id}.source" -> s"${c.source.host}:${c.source.port}/${c.source.database} (user=${c.source.username}, password=********)",
        s"capture.${c.id}.server-id" -> c.source.serverId.toString,
        s"capture.${c.id}.state-jdbc" -> s"${c.controlState.jdbcUrl
            .replaceAll("(?i)(password=)[^&]*", "$1********")} (user=${c.controlState.username})",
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
          s"targets.${t.id}" -> s"dialect=${t.dialect}, url=${t.jdbcUrl.replaceAll("(?i)(password=)[^&]*", "$1********")}, user=${t.username}, password=********"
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

  override def discoverTables(captureId: String, pattern: Option[String]): Future[Vector[CdcSourceTableInfo]] = Future {
    if (captureId == null || !captureId.matches("[A-Za-z0-9_-]{1,64}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    val cap =
      settings.captures.find(_.id == captureId).getOrElse(throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
    CdcSourceCatalogDiscovery.discover(() => openSourceForCapture(cap), pattern)
  }

  override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance] = Future {
    request.validate()
    if (!settings.captures.exists(_.id == request.captureId))
      throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED")
    request.targetId.foreach(settings.target)
    val acceptance = store.submit(request, System.currentTimeMillis())
    dispatchWakeWhenReady(acceptance.task.taskId, 0)
    acceptance
  }

  override def submitBatch(request: CdcBatchTaskRequest): Future[CdcBatchTaskResult] = {
    try {
      request.validate()
      if (!settings.captures.exists(_.id == request.captureId))
        throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED")
      request.targetId.foreach(settings.target)
    } catch { case e: Throwable => return Future.failed(e) }

    discoverTables(request.captureId, None).map { catalogTables =>
      val byName        = catalogTables.map(t => t.table -> t).toMap
      val compiledRegex = request.tablePattern.map(java.util.regex.Pattern.compile)
      val regexMatched = compiledRegex
        .map(re => catalogTables.filter(t => re.matcher(t.table).matches()).map(_.table))
        .getOrElse(Vector.empty)

      val unknownExplicit = request.tables.filterNot(byName.contains)
      if (unknownExplicit.nonEmpty) {
        throw new CdcPlatformException("INVALID_DEFINITION")
      }

      val selectedNames           = (request.tables ++ regexMatched).distinct.sorted
      val (pkTables, nonPkTables) = selectedNames.partition(name => byName.get(name).exists(_.hasPrimaryKey))
      val now                     = System.currentTimeMillis()
      val acceptances = pkTables.map { srcTable =>
        val singleReq = CdcTaskRequest(
          requestId = request.requestIdFor(srcTable),
          captureId = request.captureId,
          table = srcTable,
          generation = request.generation,
          targetTable = request.targetTableFor(srcTable),
          targetId = request.targetId
        )
        val acc = store.submit(singleReq, now)
        dispatchWakeWhenReady(acc.task.taskId, 0)
        acc
      }

      CdcBatchTaskResult(
        submitted = acceptances.size,
        created = acceptances.count(_.created),
        skippedNoPrimaryKey = nonPkTables,
        tasks = acceptances
      )
    }
  }

  override def get(taskId: String): Future[Option[CdcTaskView]] =
    Future(store.get(taskId))

  private def readCaptureSubscriptionAndJournalMeta(taskId: String): (JsObject, JsObject) = {
    val conn = store.open()
    try {
      def strOrNull(v: String): JsValue = Option(v).filter(_.nonEmpty).map(JsString(_)).getOrElse(JsNull)

      val subObj: JsObject = {
        val st = conn.prepareStatement(
          """SELECT state, desired_state, capture_readiness, owner_attempt, capture_owner_epoch,
            |       capture_lease_id, b_offset, high_offset, f_offset, k_offset, updated_at
            |FROM pekko_cdc_capture_subscription_v1 WHERE task_id = ?""".stripMargin)
        try {
          st.setString(1, taskId)
          val rs = st.executeQuery()
          try {
            if (rs.next()) {
              JsObject(
                "state"             -> strOrNull(rs.getString("state")),
                "desiredState"      -> strOrNull(rs.getString("desired_state")),
                "captureReadiness"  -> strOrNull(rs.getString("capture_readiness")),
                "ownerAttempt"      -> strOrNull(rs.getString("owner_attempt")),
                "captureOwnerEpoch" -> Option(rs.getObject("capture_owner_epoch")).map(x => JsNumber(x.toString.toLong)).getOrElse(JsNull),
                "captureLeaseId"    -> strOrNull(rs.getString("capture_lease_id")),
                "bOffset"           -> strOrNull(rs.getString("b_offset")),
                "highOffset"        -> strOrNull(rs.getString("high_offset")),
                "fOffset"           -> strOrNull(rs.getString("f_offset")),
                "kOffset"           -> strOrNull(rs.getString("k_offset")),
                "updatedAt"         -> JsNumber(rs.getLong("updated_at"))
              )
            } else JsObject.empty
          } finally rs.close()
        } catch {
          case _: Throwable => JsObject.empty
        } finally st.close()
      }

      val persistenceId = s"bootstrap-v1-$taskId"
      val journalMeta: JsObject = {
        var eventCount = 0L
        var maxSeqNr   = 0L
        try {
          val jst = conn.prepareStatement(
            "SELECT COUNT(*) AS cnt, COALESCE(MAX(sequence_number), 0) AS max_seq FROM event_journal WHERE persistence_id = ?")
          try {
            jst.setString(1, persistenceId)
            val jrs = jst.executeQuery()
            try {
              if (jrs.next()) {
                eventCount = jrs.getLong("cnt")
                maxSeqNr = jrs.getLong("max_seq")
              }
            } finally jrs.close()
          } finally jst.close()
        } catch {
          case _: Throwable => ()
        }
        JsObject(
          "persistenceId"        -> JsString(persistenceId),
          "journalPlugin"        -> JsString("jdbc-journal (pekko-persistence-jdbc)"),
          "snapshotPlugin"       -> JsString("jdbc-snapshot-store"),
          "persistedEventsCount" -> JsNumber(eventCount),
          "maxSequenceNr"        -> JsNumber(maxSeqNr)
        )
      }

      (subObj, journalMeta)
    } finally conn.close()
  }

  override def taskActorDetailJson(taskId: String): Future[JsObject] = {
    val baseF = Future {
      val task = store.get(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      val now  = System.currentTimeMillis()
      val sum  = telemetryStore.aggregate(now, captureMaxBytes, store.counts)
      val (subMeta, journalMeta) = readCaptureSubscriptionAndJournalMeta(taskId)
      (task, now, sum, subMeta, journalMeta)
    }

    baseF.flatMap { case (t, now, summary, subMeta, journalMeta) =>
      val shards      = numberOfShards
      val sysName     = systemName
      val shardId     = math.abs(t.taskId.hashCode % shards)
      val capShardId  = math.abs(t.captureId.hashCode % shards)
      val workerNodes = summary.nodes.filter(_.role == "worker")
      val captureNodes = summary.nodes.filter(_.role == "capture")
      val ledgerByCap = summary.captureLedgers.map(l => l.captureId -> l).toMap
      val capById     = settings.captures.map(c => c.id -> c).toMap

      val ownerWorkerOpt = workerNodes.find(_.activeEntityIds.contains(t.taskId))
      val isHot          = ownerWorkerOpt.isDefined

      val activeCapOpt = ledgerByCap
        .get(t.captureId)
        .flatMap(_.incarnation)
        .flatMap(inc => captureNodes.find(_.incarnation == inc))
        .orElse(captureNodes.find(_.activeEntities > 0))
        .orElse(captureNodes.headOption)

      val headSeq  = ledgerByCap.get(t.captureId).map(_.nextSeq).getOrElse(0L)
      val ackFloor = summary.consumerFloors.getOrElse(t.taskId, 0L)
      val seqLag   = if (ackFloor > 0L && headSeq > ackFloor) headSeq - ackFloor else 0L

      val liveInspectF: Future[Option[TablePushProtocol.ActorInspectionReply]] =
        if (isHot && shardingSystemOpt.isDefined) {
          val sys = shardingSystemOpt.get
          implicit val askTimeout: Timeout = Timeout(1200.millis)
          try {
            ClusterSharding(sys)
              .entityRefFor(TablePushProtocol.TypeKey, t.taskId)
              .ask(TablePushProtocol.InspectActor(_))
              .map(Some(_))
              .recover { case _ => None }
          } catch {
            case NonFatal(_) => Future.successful(None)
          }
        } else Future.successful(None)

      liveInspectF.map { liveOpt =>
        val capCfgOpt = capById.get(t.captureId)
        val srcEndpoint = capCfgOpt
          .map(c => s"${c.source.host}:${c.source.port}/${c.source.database}")
          .getOrElse(t.captureId)
        val sharedLogUri = capCfgOpt
          .map(c => s"${c.targetHost}:${c.targetPort}/${c.targetDatabase}#pekko_capture_log")
          .getOrElse("pekko_capture_log")
        val targetLabel = t.targetId
          .flatMap(tid => settings.targets.find(_.id == tid).map(ep => s"${ep.id} (${ep.dialect})"))
          .getOrElse("default (mysql)")
        val resolvedAddr = ownerWorkerOpt.map(_.address).getOrElse("sharded")

        val liveActorJson: JsValue = liveOpt match {
          case Some(r) =>
            val idleMs = math.max(0L, now - r.lastActivityAtMs)
            val passivateRemMs =
              if (r.passivateIdleAfterMs > 0L) math.max(0L, r.passivateIdleAfterMs - idleMs) else 0L
            JsObject(
              "actorPath"             -> JsString(r.actorPath),
              "actorUid"              -> JsNumber(r.actorUid),
              "behaviorState"         -> JsString(r.behaviorState),
              "dispatcherId"          -> JsString(r.dispatcherId),
              "createdAtMs"           -> JsNumber(r.createdAtMs),
              "uptimeMs"              -> JsNumber(math.max(0L, now - r.createdAtMs)),
              "lastActivityAtMs"      -> JsNumber(r.lastActivityAtMs),
              "idleForMs"             -> JsNumber(idleMs),
              "passivateIdleAfterMs"  -> JsNumber(r.passivateIdleAfterMs),
              "passivateRemainingMs"  -> JsNumber(passivateRemMs),
              "messagesProcessed"     -> JsNumber(r.messagesProcessed),
              "arteryPushBatches"     -> JsNumber(r.arteryPushBatches),
              "arteryCompressedBytes" -> JsNumber(r.arteryCompressedBytes),
              "pushedGroupsOffered"   -> JsNumber(r.pushedGroupsOffered),
              "batchesCommitted"      -> JsNumber(r.batchesCommitted),
              "groupsCommitted"       -> JsNumber(r.groupsCommitted),
              "coalescedJournalSaves" -> JsNumber(r.coalescedJournalSaves),
              "lastBatchSeq"          -> JsNumber(r.lastBatchSeq),
              "lastCursorBound"       -> JsString(r.lastCursorBound),
              "lastCommitDurationMs"  -> JsNumber(r.lastCommitDurationMs),
              "lastCommitAtMs"        -> JsNumber(r.lastCommitAtMs),
              "retryAttempt"          -> JsNumber(r.retryAttempt),
              "maxTransientRetries"   -> JsNumber(r.maxTransientRetries),
              "lastDiagnostic"        -> r.lastDiagnostic.map(JsString(_)).getOrElse(JsNull),
              "childActors"           -> JsArray(r.childActors.map(JsString(_)))
            )
          case None =>
            JsNull
        }

        JsObject(
          "observedAt" -> JsNumber(now),
          "taskId"     -> JsString(t.taskId),
          "table"      -> JsString(t.table),
          "targetTable"-> JsString(t.targetTable),
          "generation" -> JsString(t.generation),
          "phase"      -> JsString(t.phase),
          "sharding" -> JsObject(
            "systemName"           -> JsString(sysName),
            "entityTypeKey"        -> JsString(TablePushProtocol.TypeKey.name),
            "shardId"              -> JsNumber(shardId),
            "numberOfShards"       -> JsNumber(shards),
            "residency"            -> JsString(if (isHot) "HOT_IN_HEAP" else "COLD_PASSIVATED"),
            "workerNode"           -> ownerWorkerOpt.map(w => JsString(w.nodeId)).getOrElse(JsNull),
            "workerAddress"        -> ownerWorkerOpt.map(w => JsString(w.address)).getOrElse(JsNull),
            "actorPath"            -> JsString(s"pekko://$sysName@$resolvedAddr/system/sharding/pekko-cdc-table/$shardId/${t.taskId}"),
            "captureId"            -> JsString(t.captureId),
            "captureShardId"       -> JsNumber(capShardId),
            "captureNode"          -> activeCapOpt.map(c => JsString(c.nodeId)).getOrElse(JsNull),
            "captureAddress"       -> activeCapOpt.map(c => JsString(c.address)).getOrElse(JsNull),
            "sourceEndpoint"       -> JsString(srcEndpoint),
            "sharedLogUri"         -> JsString(sharedLogUri),
            "targetEndpoint"       -> JsString(targetLabel)
          ),
          "liveActor"           -> liveActorJson,
          "captureSubscription" -> subMeta,
          "watermarks" -> JsObject(
            "consumerAckSeq"  -> JsNumber(ackFloor),
            "captureHeadSeq"  -> JsNumber(headSeq),
            "seqLag"          -> JsNumber(seqLag),
            "journalRevision" -> JsNumber(t.journalRevision),
            "hasInitEvidence" -> JsBoolean(t.initializationEvidence.nonEmpty),
            "retryCount"      -> JsNumber(t.retryCount),
            "failureCode"     -> t.failureCode.map(JsString(_)).getOrElse(JsNull),
            "failureDetail"   -> t.failureDetail.map(JsString(_)).getOrElse(JsNull)
          ),
          "journal" -> journalMeta
        )
      }
    }
  }

  override def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage] =
    Future(store.listAfter(after, limit))

  override def cancel(taskId: String): Future[CdcTaskView] = Future {
    val view = store.cancel(taskId, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemoteStop())
    view
  }

  override def pause(taskId: String, reason: Option[String]): Future[CdcTaskView] = Future {
    val cleanReason = reason.map(_.trim).filter(_.nonEmpty).getOrElse("Paused by operator")
    val view        = store.pause(taskId, cleanReason, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemotePause(cleanReason))
    view
  }

  override def resume(taskId: String): Future[CdcTaskView] = Future {
    val view = store.resume(taskId, System.currentTimeMillis())
    sendToWorkerEntity(taskId, TablePushProtocol.RemoteResume())
    view
  }

  override def resync(taskId: String, nextGeneration: Option[String]): Future[CdcTaskAcceptance] = Future {
    val (canceledView, acceptance) = store.resync(taskId, nextGeneration, System.currentTimeMillis())
    sendToWorkerEntity(canceledView.taskId, TablePushProtocol.RemoteStop())
    dispatchWakeWhenReady(acceptance.task.taskId, 0)
    acceptance
  }

  override def batchLifecycle(action: String, taskIds: Vector[String], reason: Option[String]): Future[JsObject] =
    Future {
      val cleanAction = Option(action).map(_.trim.toLowerCase).getOrElse("")
      if (!Set("resume", "pause", "cancel").contains(cleanAction))
        throw new CdcPlatformException("INVALID_DEFINITION")
      val uniqueIds = taskIds.map(_.trim).filter(_.nonEmpty).distinct.take(200)
      if (uniqueIds.isEmpty)
        throw new CdcPlatformException("INVALID_DEFINITION")

      val now       = System.currentTimeMillis()
      var succeeded = 0
      val errors    = Vector.newBuilder[JsObject]

      uniqueIds.foreach { tid =>
        try {
          cleanAction match {
            case "resume" =>
              store.resume(tid, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemoteResume())
              dispatchWakeWhenReady(tid, 0)
              succeeded += 1
            case "pause" =>
              val r = reason.map(_.trim).filter(_.nonEmpty).getOrElse("Batch paused by operator")
              store.pause(tid, r, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemotePause(r))
              succeeded += 1
            case "cancel" =>
              store.cancel(tid, now)
              sendToWorkerEntity(tid, TablePushProtocol.RemoteStop())
              succeeded += 1
          }
        } catch {
          case NonFatal(e) =>
            errors += JsObject(
              "taskId" -> JsString(tid),
              "error"  -> JsString(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
            )
        }
      }

      val errVec = errors.result()
      JsObject(
        "action"    -> JsString(cleanAction),
        "requested" -> JsNumber(uniqueIds.size),
        "succeeded" -> JsNumber(succeeded),
        "failed"    -> JsNumber(errVec.size),
        "errors"    -> JsArray(errVec)
      )
    }

  override def phaseCounts(): Future[Map[String, Long]] =
    Future(store.counts)

  override def reclaimLegacyTables(): Future[Vector[String]] =
    Future(CdcLegacySchemaReclaimer.reclaimRetiredTables(store.open))

  override def close(): Unit =
    stopping = true
}
