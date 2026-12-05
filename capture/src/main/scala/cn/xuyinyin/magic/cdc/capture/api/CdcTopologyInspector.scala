package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.capture.api.CdcTopologyJsonProtocol._
import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcPlatformSettings, CdcTaskView}
import cn.xuyinyin.magic.cdc.control.{CdcClusterTelemetryStore, CdcTaskStore}
import cn.xuyinyin.magic.cdc.model.CdcLifecycleTypes.{DesiredState, TaskPhase}

import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.util.control.NonFatal

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.cluster.typed.Cluster
import org.apache.pekko.util.Timeout
import spray.json._

/**
 * Strongly-typed assembler for Two-Layer Pekko Cluster Topology (`/api/v1/cdc-topology`) and
 * non-waking cross-pod Artery `InspectActor` queries (`/api/v1/cdc-tasks/{id}/actor-detail`).
 */
final private[api] class CdcTopologyInspector(
    settings: CdcPlatformSettings,
    store: CdcTaskStore,
    telemetryStore: CdcClusterTelemetryStore,
    captureMaxBytes: Map[String, Long],
    shardingSystemOpt: Option[ActorSystem[_]],
    systemNameFn: () => String,
    numberOfShardsFn: () => Int,
    blockingEc: ExecutionContext
  )(implicit ec: ExecutionContext) {

  private def blockingFuture[A](thunk: => A): Future[A] =
    Future(blocking(thunk))(blockingEc)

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

  private def buildPekkoClusterDto(sysName: String): PekkoClusterDto = shardingSystemOpt match {
    case Some(sys) =>
      try {
        val state = Cluster(sys).state
        val members =
          state.members.toVector.sorted(org.apache.pekko.cluster.Member.ageOrdering).zipWithIndex.map { case (m, idx) =>
            ClusterMemberDto(
              address = m.address.toString,
              roles = m.roles.toVector.sorted,
              status = m.status.toString,
              upNumber = idx + 1
            )
          }
        PekkoClusterDto(
          systemName = sysName,
          mode = "cluster",
          leader = state.leader.map(_.toString),
          unreachable = state.unreachable.toVector.map(_.address.toString),
          members = members
        )
      } catch {
        case NonFatal(_) =>
          PekkoClusterDto(sysName, "standalone", None, Vector.empty, Vector.empty)
      }
    case None =>
      PekkoClusterDto(sysName, "standalone", None, Vector.empty, Vector.empty)
  }

  def topologyJson(): Future[JsObject] = blockingFuture {
    val now             = System.currentTimeMillis()
    val counts          = store.counts
    val summary         = telemetryStore.aggregate(now, captureMaxBytes, counts)
    val tasks           = listAllTasksInternal()
    val shards          = numberOfShardsFn()
    val sysName         = systemNameFn()
    val pekkoClusterDto = buildPekkoClusterDto(sysName)

    val captureNodes = summary.nodes.filter(_.role == "capture")
    val workerNodes  = summary.nodes.filter(_.role == "worker")
    val ledgerByCap  = summary.captureLedgers.map(l => l.captureId -> l).toMap

    val entityOwnerMap: Map[String, (String, String)] = (for {
      w   <- workerNodes
      eid <- w.activeEntityIds
    } yield eid -> (w.nodeId -> w.address)).toMap

    val oldestWorkerOpt = workerNodes.sortBy(_.startedAt).headOption

    val captureActors: Vector[ActorNodeDto] = settings.captures.flatMap { cap =>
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

      val activeDomainActor = ActorNodeDto(
        id = s"capture-domain-${cap.id}",
        name = s"CaptureDomainActor[${cap.id}]",
        actorType = "ShardedEntity (Capture)",
        role = "capture",
        state = ledgerOpt.flatMap(_.ownerState).getOrElse("STARTING"),
        hostNode = activeNodeOpt.map(_.nodeId).getOrElse("unassigned"),
        standbyNodes = standbyNodes.map(_.nodeId),
        actorPath = actorPath,
        shardId = shardId,
        metrics = Map(
          "sourceDatabase"      -> JsString(s"${cap.source.host}:${cap.source.port}/${cap.source.database}"),
          "ownerEpoch"          -> JsNumber(ledgerOpt.flatMap(_.ownerEpoch).getOrElse(0L)),
          "nextSeq"             -> JsNumber(ledgerOpt.map(_.nextSeq).getOrElse(0L)),
          "ackCheckpointSeq"    -> JsNumber(ledgerOpt.map(_.ackCheckpointSeq).getOrElse(0L)),
          "openSubscriptions"   -> JsNumber(ledgerOpt.map(_.activeSubscriptions).getOrElse(0)),
          "groupsAppendedTotal" -> JsNumber(summary.captureGroupsAppendedTotal)
        )
      )

      val sharedLogNode = ActorNodeDto(
        id = s"shared-log-${cap.id}",
        name = s"SharedLog L (${cap.id})",
        actorType = "RangePartitionedLog (MySQL L)",
        role = "storage",
        state = "READY",
        hostNode = s"${cap.targetHost}:${cap.targetPort}/${cap.targetDatabase}",
        standbyNodes = Vector.empty,
        actorPath = s"jdbc:mysql://${cap.targetHost}:${cap.targetPort}/${cap.targetDatabase}#pekko_capture_log",
        shardId = -1,
        metrics = Map(
          "usedBytes"              -> JsNumber(ledgerOpt.map(_.usedBytes).getOrElse(0L)),
          "maxBytes"               -> JsNumber(ledgerOpt.map(_.maxBytes).getOrElse(cap.maxLogBytes)),
          "partitionsDroppedTotal" -> JsNumber(summary.partitionsDroppedTotal),
          "controlArchivedTotal"   -> JsNumber(summary.controlFramesArchivedTotal),
          "gcFreedBytesTotal"      -> JsNumber(summary.captureGcFreedBytesTotal)
        )
      )

      Vector(activeDomainActor, sharedLogNode)
    }

    val singletonHostAddr   = oldestWorkerOpt.map(_.address).getOrElse("local")
    val runningDesiredCount = tasks.count(t => DesiredState.fromWire(t.desiredState).contains(DesiredState.Running))

    val activatorActor = ActorNodeDto(
      id = "sharded-task-activator",
      name = "ShardedTaskActivator",
      actorType = "ClusterSingleton (Worker)",
      role = "worker",
      state = if (workerNodes.nonEmpty) "ACTIVE" else "WAITING",
      hostNode = oldestWorkerOpt.map(_.nodeId).getOrElse("unassigned"),
      standbyNodes = workerNodes.drop(1).map(_.nodeId),
      actorPath = s"pekko://$sysName@$singletonHostAddr/user/pekko-cdc-sharded-activator",
      shardId = -1,
      metrics = Map(
        "reconcileInterval" -> JsString("30s"),
        "catalogTasksTotal" -> JsNumber(tasks.size),
        "runningDesired"    -> JsNumber(runningDesiredCount)
      )
    )

    val streamingCount = summary.tasksByPhase.getOrElse(TaskPhase.Streaming.wire, 0L)
    val passivatedCold = math.max(0L, streamingCount - summary.workerActiveEntities.toLong)
    val tableShardingActor = ActorNodeDto(
      id = "table-cdc-sharding",
      name = "TableCdcSharding (TableActor)",
      actorType = "ShardRegion (Worker)",
      role = "worker",
      state = if (workerNodes.nonEmpty) "ACTIVE" else "WAITING",
      hostNode = s"${workerNodes.size} Worker node(s)",
      standbyNodes = Vector.empty,
      actorPath = s"pekko://$sysName/system/sharding/pekko-cdc-table",
      shardId = shards,
      metrics = Map(
        "numberOfShards"       -> JsNumber(shards),
        "hotEntitiesInHeap"    -> JsNumber(summary.workerActiveEntities),
        "coldPassivatedTables" -> JsNumber(passivatedCold),
        "idlePassivateAfter"   -> JsString("30m"),
        "pausedTables"         -> JsNumber(summary.tasksByPhase.getOrElse(TaskPhase.Paused.wire, 0L)),
        "transientRetries"     -> JsNumber(summary.transientRetriesTotal)
      )
    )

    val chunkWorkerActor = ActorNodeDto(
      id = "snapshot-chunk-worker",
      name = "SnapshotChunkWorker Pool",
      actorType = "ReceptionistPool (Worker)",
      role = "worker",
      state = if (workerNodes.nonEmpty) "REGISTERED" else "WAITING",
      hostNode = s"${workerNodes.size} Worker node(s)",
      standbyNodes = Vector.empty,
      actorPath = s"pekko://$sysName/system/pekko-cdc-snapshot-chunk-worker",
      shardId = -1,
      metrics = Map(
        "serviceKey"          -> JsString("pekko-cdc-snapshot-chunk-worker"),
        "registeredWorkers"   -> JsNumber(workerNodes.size),
        "snapshotRowsScanned" -> JsNumber(summary.snapshotRowsTotal)
      )
    )

    val journalActor = ActorNodeDto(
      id = "bootstrap-journal",
      name = "BootstrapJournal (J)",
      actorType = "EventSourcedBehavior",
      role = "worker",
      state = "READY",
      hostNode = "Per-Table Child Actor",
      standbyNodes = Vector.empty,
      actorPath = s"pekko://$sysName/system/sharding/pekko-cdc-table/*/journal",
      shardId = -1,
      metrics = Map(
        "plugin"                 -> JsString("pekko-persistence-jdbc"),
        "journalWritesCoalesced" -> JsNumber(summary.journalWritesCoalesced)
      )
    )

    val sinkEngineNode = ActorNodeDto(
      id = "sink-apply-engine",
      name = "SinkApplyEngine (T)",
      actorType = "AtomicBatchSink + Ledger",
      role = "sink",
      state = "READY",
      hostNode = s"${1 + settings.targets.size} Target Endpoint(s)",
      standbyNodes = Vector.empty,
      actorPath = "spi://cn.xuyinyin.magic.cdc.spi.SinkApplyEngine",
      shardId = -1,
      metrics = Map(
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
      ProtocolEdgeDto(
        s"capture-domain-$primaryCapId",
        "table-cdc-sharding",
        "TablePushProtocol.PushCompressedBatch",
        "Artery TCP Fast-Path",
        summary.directPushBatchesTotal,
        "batches"
      ),
      ProtocolEdgeDto(
        s"capture-domain-$primaryCapId",
        s"shared-log-$primaryCapId",
        "MySQLCaptureStore.append (Z1 + Link_buf)",
        "Fenced JDBC",
        ledgerByCap.get(primaryCapId).map(_.nextSeq).getOrElse(0L),
        "seq"
      ),
      ProtocolEdgeDto(
        s"shared-log-$primaryCapId",
        "table-cdc-sharding",
        "CapturedLogReader.poll",
        "Gap-Healing Pull Fallback",
        summary.logPollBatchesTotal,
        "batches"
      ),
      ProtocolEdgeDto(
        "sharded-task-activator",
        "table-cdc-sharding",
        "TableActor.Start / StartRecovered",
        "Cluster Sharding",
        runningDesiredCount.toLong,
        "subscriptions"
      ),
      ProtocolEdgeDto(
        "table-cdc-sharding",
        "snapshot-chunk-worker",
        "SnapshotChunkWorker.ExecuteChunk",
        "Pekko Receptionist Scatter-Gather",
        summary.snapshotRowsTotal,
        "rows"
      ),
      ProtocolEdgeDto(
        "table-cdc-sharding",
        "bootstrap-journal",
        "BootstrapJournal.Persist",
        "EventSourced Coalesced",
        summary.journalWritesCoalesced,
        "coalesced"
      ),
      ProtocolEdgeDto(
        "table-cdc-sharding",
        "sink-apply-engine",
        "SinkApplyEngine.commit",
        "Atomic DML + Group Ledger",
        summary.rowsAppliedTotal,
        "groups"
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

    val tablePlacements: Vector[TablePlacementDto] = tasks
      .filterNot(t => TaskPhase.fromWire(t.phase).contains(TaskPhase.Canceled))
      .map { t =>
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

        TablePlacementDto(
          taskId = t.taskId,
          captureId = t.captureId,
          captureShardId = capShardId,
          captureNode = capOwnerOpt.map(_._1),
          captureAddress = capOwnerOpt.map(_._2),
          sourceEndpoint = srcEndpoint,
          sharedLogUri = sharedLogUri,
          targetEndpoint = targetLabel,
          table = t.table,
          targetTable = t.targetTable,
          generation = t.generation,
          phase = t.phase,
          captureReadiness = t.captureReadiness,
          runtimeHealth = t.runtimeHealth,
          retryCount = t.retryCount,
          failureCode = t.failureCode,
          failureDetail = t.failureDetail,
          hasInitEvidence = t.initializationEvidence.nonEmpty,
          shardId = shardId,
          residency = residency,
          workerNode = ownerOpt.map(_._1),
          workerAddress = ownerOpt.map(_._2),
          actorPath = s"pekko://$sysName@$resolvedHostAddr/system/sharding/pekko-cdc-table/$shardId/${t.taskId}",
          journalPersistenceId = s"bootstrap-v1-${t.taskId}",
          consumerAckSeq = ackFloor,
          captureHeadSeq = headSeq,
          seqLag = seqLag,
          journalRevision = t.journalRevision
        )
      }

    val placementByTaskId = tablePlacements.map(p => p.taskId -> p).toMap

    val capturePodContainers: Vector[CapturePodDto] = captureNodes.map { node =>
      val domainSlots = settings.captures.map { cap =>
        val ledgerOpt   = ledgerByCap.get(cap.id)
        val shardId     = math.abs(cap.id.hashCode % shards)
        val isOwnerHere = activeCapNodeById.get(cap.id).exists(_._1 == node.nodeId)
        val ownerState  = if (isOwnerHere) ledgerOpt.flatMap(_.ownerState).getOrElse("ACTIVE") else "STANDBY"
        CaptureDomainSlotDto(
          captureId = cap.id,
          shardId = shardId,
          mode = if (isOwnerHere) "ACTIVE_OWNER" else "WARM_STANDBY",
          ownerState = ownerState,
          ownerEpoch = ledgerOpt.flatMap(_.ownerEpoch).getOrElse(0L),
          nextSeq = ledgerOpt.map(_.nextSeq).getOrElse(0L),
          ackCheckpointSeq = ledgerOpt.map(_.ackCheckpointSeq).getOrElse(0L),
          openSubscriptions = ledgerOpt.map(_.activeSubscriptions).getOrElse(0),
          sourceDatabase = s"${cap.source.host}:${cap.source.port}/${cap.source.database}",
          actorPath = s"pekko://$sysName@${node.address}/system/sharding/pekko-cdc-capture-domain/$shardId/${cap.id}"
        )
      }
      CapturePodDto(
        nodeId = node.nodeId,
        role = "capture",
        address = node.address,
        isActiveCapture = domainSlots.exists(_.mode == "ACTIVE_OWNER"),
        heapUsedBytes = node.heapUsedBytes,
        heapMaxBytes = node.heapMaxBytes,
        liveThreads = node.liveThreads,
        cpuCores = node.cpuCores,
        hostedShards = node.hostedShards,
        gcCount = node.gcCount,
        gcTimeMs = node.gcTimeMs,
        captureDomains = domainSlots
      )
    }

    val workerPodContainers: Vector[WorkerPodDto] = workerNodes.map { node =>
      val isSingleton = oldestWorkerOpt.exists(_.nodeId == node.nodeId)
      val singletonPath =
        if (isSingleton) Some(s"pekko://$sysName@${node.address}/user/pekko-cdc-sharded-activator")
        else None
      val hotActorsOnPod: Vector[TablePlacementDto] = node.activeEntityIds.map { eid =>
        placementByTaskId.getOrElse(
          eid, {
            val shardId = math.abs(eid.hashCode % shards)
            TablePlacementDto(
              taskId = eid,
              captureId = primaryCapId,
              captureShardId = math.abs(primaryCapId.hashCode % shards),
              captureNode = None,
              captureAddress = None,
              sourceEndpoint = primaryCapId,
              sharedLogUri = "pekko_capture_log",
              targetEndpoint = "default (mysql)",
              table = eid.take(12),
              targetTable = "unknown",
              generation = "g1",
              phase = TaskPhase.Streaming.wire,
              captureReadiness = "CAPTURE_READY",
              runtimeHealth = "HEALTHY",
              retryCount = 0,
              failureCode = None,
              failureDetail = None,
              hasInitEvidence = true,
              shardId = shardId,
              residency = "HOT_IN_HEAP",
              workerNode = Some(node.nodeId),
              workerAddress = Some(node.address),
              actorPath = s"pekko://$sysName@${node.address}/system/sharding/pekko-cdc-table/$shardId/$eid",
              journalPersistenceId = s"bootstrap-v1-$eid",
              consumerAckSeq = summary.consumerFloors.getOrElse(eid, 0L),
              captureHeadSeq = 0L,
              seqLag = 0L,
              journalRevision = 0L
            )
          }
        )
      }
      val hotShardIds = node.activeEntityIds.map(eid => math.abs(eid.hashCode % shards)).distinct.sorted
      WorkerPodDto(
        nodeId = node.nodeId,
        role = "worker",
        address = node.address,
        isSingletonHost = isSingleton,
        singletonActorPath = singletonPath,
        receptionistKey = "pekko-cdc-snapshot-chunk-worker",
        heapUsedBytes = node.heapUsedBytes,
        heapMaxBytes = node.heapMaxBytes,
        liveThreads = node.liveThreads,
        cpuCores = node.cpuCores,
        hostedShards = node.hostedShards,
        hotShardIds = hotShardIds,
        activeEntities = node.activeEntities,
        rowsAppliedTotal = node.rowsAppliedTotal,
        snapshotRowsTotal = node.snapshotRowsTotal,
        directPushBatchesTotal = node.directPushBatchesTotal,
        logPollBatchesTotal = node.logPollBatchesTotal,
        sinkP95Ms = node.sinkP95Ms,
        hotTableActors = hotActorsOnPod
      )
    }

    val coldPlacements = tablePlacements.filter(_.residency == "COLD_PASSIVATED")
    val coldCatalog = ColdCatalogDto(
      totalColdCount = coldPlacements.size,
      streamingPassivatedCount = coldPlacements.count(p => TaskPhase.fromWire(p.phase).contains(TaskPhase.Streaming)),
      pausedColdCount = coldPlacements.count(p => TaskPhase.fromWire(p.phase).contains(TaskPhase.Paused)),
      queuedColdCount = coldPlacements.count(p => TaskPhase.fromWire(p.phase).contains(TaskPhase.Queued)),
      passivateIdleAfter = "30m"
    )

    val response = TopologyResponseDto(
      observedAt = now,
      numberOfShards = shards,
      pekkoCluster = pekkoClusterDto,
      clusterPods = ClusterPodsDto(capturePodContainers, workerPodContainers),
      coldCatalog = coldCatalog,
      actors = allActors,
      edges = edges,
      tablePlacements = tablePlacements
    )

    response.toJson.asJsObject
  }

  private def readCaptureSubscriptionAndJournalMeta(
      taskId: String): (Option[CaptureSubMetaDto], JournalMetaDto) = {
    val conn = store.open()
    try {
      def nonEmptyOpt(v: String): Option[String] = Option(v).filter(_.nonEmpty)

      val subOpt: Option[CaptureSubMetaDto] = {
        val st =
          conn.prepareStatement("""SELECT state, desired_state, capture_readiness, owner_attempt, capture_owner_epoch,
                                  |       capture_lease_id, b_offset, high_offset, f_offset, k_offset, updated_at
                                  |FROM pekko_cdc_capture_subscription_v1 WHERE task_id = ?""".stripMargin)
        try {
          st.setString(1, taskId)
          val rs = st.executeQuery()
          try {
            if (rs.next()) {
              Some(
                CaptureSubMetaDto(
                  state = nonEmptyOpt(rs.getString("state")),
                  desiredState = nonEmptyOpt(rs.getString("desired_state")),
                  captureReadiness = nonEmptyOpt(rs.getString("capture_readiness")),
                  ownerAttempt = nonEmptyOpt(rs.getString("owner_attempt")),
                  captureOwnerEpoch = Option(rs.getObject("capture_owner_epoch")).map(_.toString.toLong),
                  captureLeaseId = nonEmptyOpt(rs.getString("capture_lease_id")),
                  bOffset = nonEmptyOpt(rs.getString("b_offset")),
                  highOffset = nonEmptyOpt(rs.getString("high_offset")),
                  fOffset = nonEmptyOpt(rs.getString("f_offset")),
                  kOffset = nonEmptyOpt(rs.getString("k_offset")),
                  updatedAt = rs.getLong("updated_at")
                )
              )
            } else None
          } finally rs.close()
        } catch {
          case NonFatal(_) => None
        } finally st.close()
      }

      val persistenceId = s"bootstrap-v1-$taskId"
      val journalMeta: JournalMetaDto = {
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
          case NonFatal(_) => ()
        }
        JournalMetaDto(
          persistenceId = persistenceId,
          journalPlugin = "jdbc-journal (pekko-persistence-jdbc)",
          snapshotPlugin = "jdbc-snapshot-store",
          persistedEventsCount = eventCount,
          maxSequenceNr = maxSeqNr
        )
      }

      (subOpt, journalMeta)
    } finally conn.close()
  }

  def taskActorDetailJson(taskId: String): Future[JsObject] = {
    val baseF = blockingFuture {
      val task                  = store.get(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      val now                   = System.currentTimeMillis()
      val sum                   = telemetryStore.aggregate(now, captureMaxBytes, store.counts)
      val (subOpt, journalMeta) = readCaptureSubscriptionAndJournalMeta(taskId)
      (task, now, sum, subOpt, journalMeta)
    }

    baseF.flatMap { case (t, now, summary, subOpt, journalMeta) =>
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
              .recover { case NonFatal(_) => None }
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

        val liveActorDto: Option[LiveActorDetailDto] = liveOpt.map { r =>
          val idleMs = math.max(0L, now - r.lastActivityAtMs)
          val passivateRemMs =
            if (r.passivateIdleAfterMs > 0L) math.max(0L, r.passivateIdleAfterMs - idleMs) else 0L
          LiveActorDetailDto(
            actorPath = r.actorPath,
            actorUid = r.actorUid,
            behaviorState = r.behaviorState,
            dispatcherId = r.dispatcherId,
            createdAtMs = r.createdAtMs,
            uptimeMs = math.max(0L, now - r.createdAtMs),
            lastActivityAtMs = r.lastActivityAtMs,
            idleForMs = idleMs,
            passivateIdleAfterMs = r.passivateIdleAfterMs,
            passivateRemainingMs = passivateRemMs,
            messagesProcessed = r.messagesProcessed,
            arteryPushBatches = r.arteryPushBatches,
            arteryCompressedBytes = r.arteryCompressedBytes,
            pushedGroupsOffered = r.pushedGroupsOffered,
            batchesCommitted = r.batchesCommitted,
            groupsCommitted = r.groupsCommitted,
            coalescedJournalSaves = r.coalescedJournalSaves,
            lastBatchSeq = r.lastBatchSeq,
            lastCursorBound = r.lastCursorBound,
            lastCommitDurationMs = r.lastCommitDurationMs,
            lastCommitAtMs = r.lastCommitAtMs,
            retryAttempt = r.retryAttempt,
            maxTransientRetries = r.maxTransientRetries,
            lastDiagnostic = r.lastDiagnostic,
            childActors = r.childActors
          )
        }

        val response = TaskActorDetailResponseDto(
          observedAt = now,
          taskId = t.taskId,
          table = t.table,
          targetTable = t.targetTable,
          generation = t.generation,
          phase = t.phase,
          sharding = ActorShardingDetailDto(
            systemName = sysName,
            entityTypeKey = TablePushProtocol.TypeKey.name,
            shardId = shardId,
            numberOfShards = shards,
            residency = if (isHot) "HOT_IN_HEAP" else "COLD_PASSIVATED",
            workerNode = ownerWorkerOpt.map(_.nodeId),
            workerAddress = ownerWorkerOpt.map(_.address),
            actorPath = s"pekko://$sysName@$resolvedAddr/system/sharding/pekko-cdc-table/$shardId/${t.taskId}",
            captureId = t.captureId,
            captureShardId = capShardId,
            captureNode = activeCapOpt.map(_.nodeId),
            captureAddress = activeCapOpt.map(_.address),
            sourceEndpoint = srcEndpoint,
            sharedLogUri = sharedLogUri,
            targetEndpoint = targetLabel
          ),
          liveActor = liveActorDto,
          captureSubscription = subOpt,
          watermarks = TaskWatermarksDto(
            consumerAckSeq = ackFloor,
            captureHeadSeq = headSeq,
            seqLag = seqLag,
            journalRevision = t.journalRevision,
            hasInitEvidence = t.initializationEvidence.nonEmpty,
            retryCount = t.retryCount,
            failureCode = t.failureCode,
            failureDetail = t.failureDetail
          ),
          journal = journalMeta
        )

        response.toJson.asJsObject
      }
    }
  }
}
