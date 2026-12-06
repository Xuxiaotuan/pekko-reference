package cn.xuyinyin.magic.cdc.capture.api

import spray.json._

/**
 * Strongly-typed immutable DTOs for `/api/v1/cdc-topology`, `/api/v1/cdc-tasks/{id}/actor-detail`,
 * `/api/v1/cdc-config`, and `/api/v1/cdc-tasks/batch-action`.
 *
 * Replaces untyped `JsObject(...)` map construction with compile-time checked Scala case classes.
 */
final private[api] case class ConfigItemDto(key: String, value: String)
final private[api] case class ConfigSectionDto(id: String, title: String, items: Vector[ConfigItemDto])
final private[api] case class ConfigResponseDto(sections: Vector[ConfigSectionDto])

final private[api] case class BatchActionErrorDto(taskId: String, error: String)
final private[api] case class BatchActionResultDto(
    action: String,
    requested: Int,
    succeeded: Int,
    failed: Int,
    errors: Vector[BatchActionErrorDto])

final private[api] case class ClusterMemberDto(
    address: String,
    roles: Vector[String],
    status: String,
    upNumber: Int)

final private[api] case class PekkoClusterDto(
    systemName: String,
    mode: String,
    leader: Option[String],
    unreachable: Vector[String],
    members: Vector[ClusterMemberDto])

final private[api] case class ActorNodeDto(
    id: String,
    name: String,
    actorType: String,
    role: String,
    state: String,
    hostNode: String,
    standbyNodes: Vector[String],
    actorPath: String,
    shardId: Int,
    metrics: Map[String, JsValue])

final private[api] case class ProtocolEdgeDto(
    from: String,
    to: String,
    protocol: String,
    transport: String,
    volume: Long,
    unit: String)

final private[api] case class CaptureDomainSlotDto(
    captureId: String,
    shardId: Int,
    mode: String,
    ownerState: String,
    ownerEpoch: Long,
    nextSeq: Long,
    ackCheckpointSeq: Long,
    openSubscriptions: Int,
    sourceDatabase: String,
    actorPath: String)

final private[api] case class CapturePodDto(
    nodeId: String,
    role: String,
    address: String,
    isActiveCapture: Boolean,
    heapUsedBytes: Long,
    heapMaxBytes: Long,
    liveThreads: Int,
    cpuCores: Int,
    hostedShards: Int,
    gcCount: Long,
    gcTimeMs: Long,
    captureDomains: Vector[CaptureDomainSlotDto])

final private[api] case class WorkerPodDto(
    nodeId: String,
    role: String,
    address: String,
    isSingletonHost: Boolean,
    singletonActorPath: Option[String],
    receptionistKey: String,
    heapUsedBytes: Long,
    heapMaxBytes: Long,
    liveThreads: Int,
    cpuCores: Int,
    hostedShards: Int,
    hotShardIds: Vector[Int],
    activeEntities: Int,
    rowsAppliedTotal: Long,
    snapshotRowsTotal: Long,
    directPushBatchesTotal: Long,
    logPollBatchesTotal: Long,
    sinkP95Ms: Double,
    hotTableActors: Vector[TablePlacementDto])

final private[api] case class ColdCatalogDto(
    totalColdCount: Int,
    streamingPassivatedCount: Int,
    pausedColdCount: Int,
    queuedColdCount: Int,
    passivateIdleAfter: String)

final private[api] case class ClusterPodsDto(
    captures: Vector[CapturePodDto],
    workers: Vector[WorkerPodDto])

final private[api] case class TablePlacementDto(
    taskId: String,
    captureId: String,
    captureShardId: Int,
    captureNode: Option[String],
    captureAddress: Option[String],
    sourceEndpoint: String,
    sharedLogUri: String,
    targetEndpoint: String,
    table: String,
    targetTable: String,
    generation: String,
    phase: String,
    captureReadiness: String,
    runtimeHealth: String,
    retryCount: Int,
    failureCode: Option[String],
    failureDetail: Option[String],
    hasInitEvidence: Boolean,
    shardId: Int,
    residency: String,
    workerNode: Option[String],
    workerAddress: Option[String],
    actorPath: String,
    journalPersistenceId: String,
    consumerAckSeq: Long,
    captureHeadSeq: Long,
    seqLag: Long,
    journalRevision: Long)

final private[api] case class TopologyResponseDto(
    observedAt: Long,
    numberOfShards: Int,
    pekkoCluster: PekkoClusterDto,
    clusterPods: ClusterPodsDto,
    coldCatalog: ColdCatalogDto,
    actors: Vector[ActorNodeDto],
    edges: Vector[ProtocolEdgeDto],
    tablePlacements: Vector[TablePlacementDto])

final private[api] case class ActorShardingDetailDto(
    systemName: String,
    entityTypeKey: String,
    shardId: Int,
    numberOfShards: Int,
    residency: String,
    workerNode: Option[String],
    workerAddress: Option[String],
    actorPath: String,
    captureId: String,
    captureShardId: Int,
    captureNode: Option[String],
    captureAddress: Option[String],
    sourceEndpoint: String,
    sharedLogUri: String,
    targetEndpoint: String)

final private[api] case class LiveActorDetailDto(
    actorPath: String,
    actorUid: Long,
    behaviorState: String,
    dispatcherId: String,
    createdAtMs: Long,
    uptimeMs: Long,
    lastActivityAtMs: Long,
    idleForMs: Long,
    passivateIdleAfterMs: Long,
    passivateRemainingMs: Long,
    messagesProcessed: Long,
    arteryPushBatches: Long,
    arteryCompressedBytes: Long,
    pushedGroupsOffered: Long,
    batchesCommitted: Long,
    groupsCommitted: Long,
    coalescedJournalSaves: Long,
    lastBatchSeq: Long,
    lastCursorBound: String,
    lastCommitDurationMs: Double,
    lastCommitAtMs: Long,
    retryAttempt: Int,
    maxTransientRetries: Int,
    lastDiagnostic: Option[String],
    childActors: Vector[String],
    lastTraceparent: Option[String] = None)

final private[api] case class CaptureSubMetaDto(
    state: Option[String],
    desiredState: Option[String],
    captureReadiness: Option[String],
    ownerAttempt: Option[String],
    captureOwnerEpoch: Option[Long],
    captureLeaseId: Option[String],
    bOffset: Option[String],
    highOffset: Option[String],
    fOffset: Option[String],
    kOffset: Option[String],
    updatedAt: Long)

final private[api] case class JournalMetaDto(
    persistenceId: String,
    journalPlugin: String,
    snapshotPlugin: String,
    persistedEventsCount: Long,
    maxSequenceNr: Long)

final private[api] case class TaskWatermarksDto(
    consumerAckSeq: Long,
    captureHeadSeq: Long,
    seqLag: Long,
    journalRevision: Long,
    hasInitEvidence: Boolean,
    retryCount: Int,
    failureCode: Option[String],
    failureDetail: Option[String])

final private[api] case class TaskActorDetailResponseDto(
    observedAt: Long,
    taskId: String,
    table: String,
    targetTable: String,
    generation: String,
    phase: String,
    sharding: ActorShardingDetailDto,
    liveActor: Option[LiveActorDetailDto],
    captureSubscription: Option[CaptureSubMetaDto],
    watermarks: TaskWatermarksDto,
    journal: JournalMetaDto)

private[api] object CdcTopologyJsonProtocol extends DefaultJsonProtocol {
  // Explicit null rendering (`JsNull`) for `Option[A]` fields so UI JSON contracts stay explicit
  implicit override def optionFormat[T: JsonFormat]: JsonFormat[Option[T]] = new OptionFormat[T] {
    override def write(option: Option[T]): JsValue = option match {
      case Some(x) => x.toJson
      case None    => JsNull
    }
    override def read(value: JsValue): Option[T] = value match {
      case JsNull => None
      case x      => Some(x.convertTo[T])
    }
  }

  implicit val configItemFormat: RootJsonFormat[ConfigItemDto]         = jsonFormat2(ConfigItemDto)
  implicit val configSectionFormat: RootJsonFormat[ConfigSectionDto]   = jsonFormat3(ConfigSectionDto)
  implicit val configResponseFormat: RootJsonFormat[ConfigResponseDto] = jsonFormat1(ConfigResponseDto)

  implicit val batchActionErrorFormat: RootJsonFormat[BatchActionErrorDto]   = jsonFormat2(BatchActionErrorDto)
  implicit val batchActionResultFormat: RootJsonFormat[BatchActionResultDto] = jsonFormat5(BatchActionResultDto)

  implicit val clusterMemberFormat: RootJsonFormat[ClusterMemberDto]         = jsonFormat4(ClusterMemberDto)
  implicit val pekkoClusterFormat: RootJsonFormat[PekkoClusterDto]           = jsonFormat5(PekkoClusterDto)
  implicit val actorNodeFormat: RootJsonFormat[ActorNodeDto]                 = jsonFormat10(ActorNodeDto)
  implicit val protocolEdgeFormat: RootJsonFormat[ProtocolEdgeDto]           = jsonFormat6(ProtocolEdgeDto)
  implicit val captureDomainSlotFormat: RootJsonFormat[CaptureDomainSlotDto] = jsonFormat10(CaptureDomainSlotDto)
  implicit val capturePodFormat: RootJsonFormat[CapturePodDto]               = jsonFormat12(CapturePodDto)
  implicit val coldCatalogFormat: RootJsonFormat[ColdCatalogDto]             = jsonFormat5(ColdCatalogDto)

  implicit val tablePlacementWriter: RootJsonWriter[TablePlacementDto] = p =>
    JsObject(
      "taskId"               -> p.taskId.toJson,
      "captureId"            -> p.captureId.toJson,
      "captureShardId"       -> p.captureShardId.toJson,
      "captureNode"          -> p.captureNode.toJson,
      "captureAddress"       -> p.captureAddress.toJson,
      "sourceEndpoint"       -> p.sourceEndpoint.toJson,
      "sharedLogUri"         -> p.sharedLogUri.toJson,
      "targetEndpoint"       -> p.targetEndpoint.toJson,
      "table"                -> p.table.toJson,
      "targetTable"          -> p.targetTable.toJson,
      "generation"           -> p.generation.toJson,
      "phase"                -> p.phase.toJson,
      "captureReadiness"     -> p.captureReadiness.toJson,
      "runtimeHealth"        -> p.runtimeHealth.toJson,
      "retryCount"           -> p.retryCount.toJson,
      "failureCode"          -> p.failureCode.toJson,
      "failureDetail"        -> p.failureDetail.toJson,
      "hasInitEvidence"      -> p.hasInitEvidence.toJson,
      "shardId"              -> p.shardId.toJson,
      "residency"            -> p.residency.toJson,
      "workerNode"           -> p.workerNode.toJson,
      "workerAddress"        -> p.workerAddress.toJson,
      "actorPath"            -> p.actorPath.toJson,
      "journalPersistenceId" -> p.journalPersistenceId.toJson,
      "consumerAckSeq"       -> p.consumerAckSeq.toJson,
      "captureHeadSeq"       -> p.captureHeadSeq.toJson,
      "seqLag"               -> p.seqLag.toJson,
      "journalRevision"      -> p.journalRevision.toJson
    )

  implicit val tablePlacementFormat: RootJsonFormat[TablePlacementDto] = new RootJsonFormat[TablePlacementDto] {
    override def write(obj: TablePlacementDto): JsValue = tablePlacementWriter.write(obj)
    override def read(json: JsValue): TablePlacementDto =
      deserializationError("TablePlacementDto is write-only")
  }

  implicit val workerPodFormat: RootJsonFormat[WorkerPodDto]               = jsonFormat19(WorkerPodDto)
  implicit val clusterPodsFormat: RootJsonFormat[ClusterPodsDto]           = jsonFormat2(ClusterPodsDto)
  implicit val topologyResponseFormat: RootJsonFormat[TopologyResponseDto] = jsonFormat8(TopologyResponseDto)

  implicit val actorShardingDetailFormat: RootJsonFormat[ActorShardingDetailDto] = jsonFormat15(ActorShardingDetailDto)

  implicit val liveActorDetailFormat: RootJsonFormat[LiveActorDetailDto] = new RootJsonFormat[LiveActorDetailDto] {
    override def write(r: LiveActorDetailDto): JsValue = JsObject(
      "actorPath"             -> r.actorPath.toJson,
      "actorUid"              -> r.actorUid.toJson,
      "behaviorState"         -> r.behaviorState.toJson,
      "dispatcherId"          -> r.dispatcherId.toJson,
      "createdAtMs"           -> r.createdAtMs.toJson,
      "uptimeMs"              -> r.uptimeMs.toJson,
      "lastActivityAtMs"      -> r.lastActivityAtMs.toJson,
      "idleForMs"             -> r.idleForMs.toJson,
      "passivateIdleAfterMs"  -> r.passivateIdleAfterMs.toJson,
      "passivateRemainingMs"  -> r.passivateRemainingMs.toJson,
      "messagesProcessed"     -> r.messagesProcessed.toJson,
      "arteryPushBatches"     -> r.arteryPushBatches.toJson,
      "arteryCompressedBytes" -> r.arteryCompressedBytes.toJson,
      "pushedGroupsOffered"   -> r.pushedGroupsOffered.toJson,
      "batchesCommitted"      -> r.batchesCommitted.toJson,
      "groupsCommitted"       -> r.groupsCommitted.toJson,
      "coalescedJournalSaves" -> r.coalescedJournalSaves.toJson,
      "lastBatchSeq"          -> r.lastBatchSeq.toJson,
      "lastCursorBound"       -> r.lastCursorBound.toJson,
      "lastCommitDurationMs"  -> r.lastCommitDurationMs.toJson,
      "lastCommitAtMs"        -> r.lastCommitAtMs.toJson,
      "retryAttempt"          -> r.retryAttempt.toJson,
      "maxTransientRetries"   -> r.maxTransientRetries.toJson,
      "lastDiagnostic"        -> r.lastDiagnostic.toJson,
      "lastTraceparent"       -> r.lastTraceparent.toJson,
      "childActors"           -> r.childActors.toJson
    )
    override def read(json: JsValue): LiveActorDetailDto =
      deserializationError("LiveActorDetailDto is write-only")
  }

  implicit val captureSubMetaFormat: RootJsonFormat[CaptureSubMetaDto] = jsonFormat11(CaptureSubMetaDto)
  implicit val journalMetaFormat: RootJsonFormat[JournalMetaDto]       = jsonFormat5(JournalMetaDto)
  implicit val taskWatermarksFormat: RootJsonFormat[TaskWatermarksDto] = jsonFormat8(TaskWatermarksDto)

  implicit val taskActorDetailResponseFormat: RootJsonFormat[TaskActorDetailResponseDto] =
    new RootJsonFormat[TaskActorDetailResponseDto] {
      override def write(r: TaskActorDetailResponseDto): JsValue = JsObject(
        "observedAt"          -> r.observedAt.toJson,
        "taskId"              -> r.taskId.toJson,
        "table"               -> r.table.toJson,
        "targetTable"         -> r.targetTable.toJson,
        "generation"          -> r.generation.toJson,
        "phase"               -> r.phase.toJson,
        "sharding"            -> r.sharding.toJson,
        "liveActor"           -> r.liveActor.toJson,
        "captureSubscription" -> r.captureSubscription.map(_.toJson).getOrElse(JsObject.empty),
        "watermarks"          -> r.watermarks.toJson,
        "journal"             -> r.journal.toJson
      )
      override def read(json: JsValue): TaskActorDetailResponseDto =
        deserializationError("TaskActorDetailResponseDto is write-only")
    }
}
