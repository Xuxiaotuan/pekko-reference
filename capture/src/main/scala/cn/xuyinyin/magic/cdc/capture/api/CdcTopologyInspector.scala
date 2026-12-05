package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcPlatformSettings, CdcTaskView}
import cn.xuyinyin.magic.cdc.control.{CdcClusterTelemetryStore, CdcTaskStore}

import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.cluster.typed.Cluster
import org.apache.pekko.util.Timeout
import spray.json._

/**
 * Assembles the Two-Layer Pekko Cluster Topology (`/api/v1/cdc-topology`) and executes
 * non-waking cross-pod Artery `InspectActor` queries (`/api/v1/cdc-tasks/{id}/actor-detail`).
 */
final private[api] class CdcTopologyInspector(
    settings: CdcPlatformSettings,
    store: CdcTaskStore,
    telemetryStore: CdcClusterTelemetryStore,
    captureMaxBytes: Map[String, Long],
    shardingSystemOpt: Option[ActorSystem[_]],
    systemNameFn: () => String,
    numberOfShardsFn: () => Int
  )(implicit ec: ExecutionContext) {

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

  private def buildPekkoClusterJson(sysName: String): JsObject = shardingSystemOpt match {
    case Some(sys) =>
      try {
        val state = Cluster(sys).state
        val members =
          state.members.toVector.sorted(org.apache.pekko.cluster.Member.ageOrdering).zipWithIndex.map { case (m, idx) =>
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

  def topologyJson(): Future[JsObject] = Future {
    val now              = System.currentTimeMillis()
    val counts           = store.counts
    val summary          = telemetryStore.aggregate(now, captureMaxBytes, counts)
    val tasks            = listAllTasksInternal()
    val shards           = numberOfShardsFn()
    val sysName          = systemNameFn()
    val pekkoClusterJson = buildPekkoClusterJson(sysName)

    val captureNodes = summary.nodes.filter(_.role == "capture")
    val workerNodes  = summary.nodes.filter(_.role == "worker")
    val ledgerByCap  = summary.captureLedgers.map(l => l.captureId -> l).toMap

    val entityOwnerMap: Map[String, (String, String)] = (for {
      w   <- workerNodes
      eid <- w.activeEntityIds
    } yield eid -> (w.nodeId -> w.address)).toMap

    val oldestWorkerOpt = workerNodes.sortBy(_.startedAt).headOption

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
        "taskId"           -> JsString(t.taskId),
        "captureId"        -> JsString(t.captureId),
        "captureShardId"   -> JsNumber(capShardId),
        "captureNode"      -> capOwnerOpt.map(o => JsString(o._1)).getOrElse(JsNull),
        "captureAddress"   -> capOwnerOpt.map(o => JsString(o._2)).getOrElse(JsNull),
        "sourceEndpoint"   -> JsString(srcEndpoint),
        "sharedLogUri"     -> JsString(sharedLogUri),
        "targetEndpoint"   -> JsString(targetLabel),
        "table"            -> JsString(t.table),
        "targetTable"      -> JsString(t.targetTable),
        "generation"       -> JsString(t.generation),
        "phase"            -> JsString(t.phase),
        "captureReadiness" -> JsString(t.captureReadiness),
        "runtimeHealth"    -> JsString(t.runtimeHealth),
        "retryCount"       -> JsNumber(t.retryCount),
        "failureCode"      -> t.failureCode.map(JsString(_)).getOrElse(JsNull),
        "failureDetail"    -> t.failureDetail.map(JsString(_)).getOrElse(JsNull),
        "hasInitEvidence"  -> JsBoolean(t.initializationEvidence.nonEmpty),
        "shardId"          -> JsNumber(shardId),
        "residency"        -> JsString(residency),
        "workerNode"       -> ownerOpt.map(o => JsString(o._1)).getOrElse(JsNull),
        "workerAddress"    -> ownerOpt.map(o => JsString(o._2)).getOrElse(JsNull),
        "actorPath" -> JsString(
          s"pekko://$sysName@$resolvedHostAddr/system/sharding/pekko-cdc-table/$shardId/${t.taskId}"),
        "journalPersistenceId" -> JsString(s"bootstrap-v1-${t.taskId}"),
        "consumerAckSeq"       -> JsNumber(ackFloor),
        "captureHeadSeq"       -> JsNumber(headSeq),
        "seqLag"               -> JsNumber(seqLag),
        "journalRevision"      -> JsNumber(t.journalRevision)
      )
    }

    val placementByTaskId = tablePlacements.flatMap { obj =>
      obj.fields.get("taskId").collect { case JsString(tid) => tid -> obj }
    }.toMap

    val capturePodContainers: Vector[JsObject] = captureNodes.map { node =>
      val domainSlots = settings.captures.map { cap =>
        val ledgerOpt   = ledgerByCap.get(cap.id)
        val shardId     = math.abs(cap.id.hashCode % shards)
        val isOwnerHere = activeCapNodeById.get(cap.id).exists(_._1 == node.nodeId)
        val ownerState  = if (isOwnerHere) ledgerOpt.flatMap(_.ownerState).getOrElse("ACTIVE") else "STANDBY"
        JsObject(
          "captureId"         -> JsString(cap.id),
          "shardId"           -> JsNumber(shardId),
          "mode"              -> JsString(if (isOwnerHere) "ACTIVE_OWNER" else "WARM_STANDBY"),
          "ownerState"        -> JsString(ownerState),
          "ownerEpoch"        -> JsNumber(ledgerOpt.flatMap(_.ownerEpoch).getOrElse(0L)),
          "nextSeq"           -> JsNumber(ledgerOpt.map(_.nextSeq).getOrElse(0L)),
          "ackCheckpointSeq"  -> JsNumber(ledgerOpt.map(_.ackCheckpointSeq).getOrElse(0L)),
          "openSubscriptions" -> JsNumber(ledgerOpt.map(_.activeSubscriptions).getOrElse(0)),
          "sourceDatabase"    -> JsString(s"${cap.source.host}:${cap.source.port}/${cap.source.database}"),
          "actorPath" -> JsString(
            s"pekko://$sysName@${node.address}/system/sharding/pekko-cdc-capture-domain/$shardId/${cap.id}")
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
      val singletonPath =
        if (isSingleton) JsString(s"pekko://$sysName@${node.address}/user/pekko-cdc-sharded-activator")
        else JsNull
      val hotActorsOnPod: Vector[JsObject] = node.activeEntityIds.map { eid =>
        placementByTaskId.getOrElse(
          eid, {
            val shardId = math.abs(eid.hashCode % shards)
            JsObject(
              "taskId"      -> JsString(eid),
              "table"       -> JsString(eid.take(12)),
              "targetTable" -> JsString("unknown"),
              "generation"  -> JsString("g1"),
              "phase"       -> JsString("STREAMING"),
              "shardId"     -> JsNumber(shardId),
              "residency"   -> JsString("HOT_IN_HEAP"),
              "workerNode"  -> JsString(node.nodeId),
              "actorPath" -> JsString(
                s"pekko://$sysName@${node.address}/system/sharding/pekko-cdc-table/$shardId/$eid"),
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
        "singletonActorPath"     -> singletonPath,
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
      "totalColdCount" -> JsNumber(coldPlacements.size),
      "streamingPassivatedCount" -> JsNumber(
        coldPlacements.count(_.fields.get("phase").contains(JsString("STREAMING")))),
      "pausedColdCount"    -> JsNumber(coldPlacements.count(_.fields.get("phase").contains(JsString("PAUSED")))),
      "queuedColdCount"    -> JsNumber(coldPlacements.count(_.fields.get("phase").contains(JsString("QUEUED")))),
      "passivateIdleAfter" -> JsString("30m")
    )

    JsObject(
      "observedAt"     -> JsNumber(now),
      "numberOfShards" -> JsNumber(shards),
      "pekkoCluster"   -> pekkoClusterJson,
      "clusterPods" -> JsObject("captures" -> JsArray(capturePodContainers), "workers" -> JsArray(workerPodContainers)),
      "coldCatalog" -> coldCatalog,
      "actors"      -> JsArray(allActors),
      "edges"       -> JsArray(edges),
      "tablePlacements" -> JsArray(tablePlacements)
    )
  }

  private def readCaptureSubscriptionAndJournalMeta(taskId: String): (JsObject, JsObject) = {
    val conn = store.open()
    try {
      def strOrNull(v: String): JsValue = Option(v).filter(_.nonEmpty).map(JsString(_)).getOrElse(JsNull)

      val subObj: JsObject = {
        val st =
          conn.prepareStatement("""SELECT state, desired_state, capture_readiness, owner_attempt, capture_owner_epoch,
                                  |       capture_lease_id, b_offset, high_offset, f_offset, k_offset, updated_at
                                  |FROM pekko_cdc_capture_subscription_v1 WHERE task_id = ?""".stripMargin)
        try {
          st.setString(1, taskId)
          val rs = st.executeQuery()
          try {
            if (rs.next()) {
              val epochVal =
                Option(rs.getObject("capture_owner_epoch")).map(x => JsNumber(x.toString.toLong)).getOrElse(JsNull)
              JsObject(
                "state"             -> strOrNull(rs.getString("state")),
                "desiredState"      -> strOrNull(rs.getString("desired_state")),
                "captureReadiness"  -> strOrNull(rs.getString("capture_readiness")),
                "ownerAttempt"      -> strOrNull(rs.getString("owner_attempt")),
                "captureOwnerEpoch" -> epochVal,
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

  def taskActorDetailJson(taskId: String): Future[JsObject] = {
    val baseF = Future {
      val task                   = store.get(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      val now                    = System.currentTimeMillis()
      val sum                    = telemetryStore.aggregate(now, captureMaxBytes, store.counts)
      val (subMeta, journalMeta) = readCaptureSubscriptionAndJournalMeta(taskId)
      (task, now, sum, subMeta, journalMeta)
    }

    baseF.flatMap { case (t, now, summary, subMeta, journalMeta) =>
      val shards       = numberOfShardsFn()
      val sysName      = systemNameFn()
      val shardId      = math.abs(t.taskId.hashCode % shards)
      val capShardId   = math.abs(t.captureId.hashCode % shards)
      val workerNodes  = summary.nodes.filter(_.role == "worker")
      val captureNodes = summary.nodes.filter(_.role == "capture")
      val ledgerByCap  = summary.captureLedgers.map(l => l.captureId -> l).toMap
      val capById      = settings.captures.map(c => c.id -> c).toMap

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
          val sys                          = shardingSystemOpt.get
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
          "observedAt"  -> JsNumber(now),
          "taskId"      -> JsString(t.taskId),
          "table"       -> JsString(t.table),
          "targetTable" -> JsString(t.targetTable),
          "generation"  -> JsString(t.generation),
          "phase"       -> JsString(t.phase),
          "sharding" -> JsObject(
            "systemName"     -> JsString(sysName),
            "entityTypeKey"  -> JsString(TablePushProtocol.TypeKey.name),
            "shardId"        -> JsNumber(shardId),
            "numberOfShards" -> JsNumber(shards),
            "residency"      -> JsString(if (isHot) "HOT_IN_HEAP" else "COLD_PASSIVATED"),
            "workerNode"     -> ownerWorkerOpt.map(w => JsString(w.nodeId)).getOrElse(JsNull),
            "workerAddress"  -> ownerWorkerOpt.map(w => JsString(w.address)).getOrElse(JsNull),
            "actorPath" -> JsString(
              s"pekko://$sysName@$resolvedAddr/system/sharding/pekko-cdc-table/$shardId/${t.taskId}"),
            "captureId"      -> JsString(t.captureId),
            "captureShardId" -> JsNumber(capShardId),
            "captureNode"    -> activeCapOpt.map(c => JsString(c.nodeId)).getOrElse(JsNull),
            "captureAddress" -> activeCapOpt.map(c => JsString(c.address)).getOrElse(JsNull),
            "sourceEndpoint" -> JsString(srcEndpoint),
            "sharedLogUri"   -> JsString(sharedLogUri),
            "targetEndpoint" -> JsString(targetLabel)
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
}
