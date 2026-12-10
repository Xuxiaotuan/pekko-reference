package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.config.{
  CdcBatchTaskRequest,
  CdcBatchTaskResult,
  CdcCaptureLedgerSummary,
  CdcCaptureView,
  CdcClusterSummary,
  CdcNodeHeartbeat,
  CdcPlatformException,
  CdcPlatformStatus,
  CdcSourceTableInfo,
  CdcTaskAcceptance,
  CdcTaskBatchItem,
  CdcTaskBatchPage,
  CdcTaskBatchStatus,
  CdcTaskRequest,
  CdcTaskView
}
import cn.xuyinyin.magic.cdc.model.CdcMetrics
import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection

import scala.util.control.NonFatal

import org.apache.pekko.http.scaladsl.model.{StatusCode, StatusCodes}
import spray.json._

/**
 * Strongly-typed `DefaultJsonProtocol` codecs, request validators, and HTTP error mappers for `CdcTaskRoutes`.
 */
private[api] object CdcApiJsonCodecs extends DefaultJsonProtocol {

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

  final case class SourceTableViewDto(
      table: String,
      primaryKeyColumns: Vector[String],
      hasPrimaryKey: Boolean,
      estimatedRows: Long)

  final case class ClusterMetricsViewDto(
      rowsAppliedTotal: Long,
      snapshotRowsTotal: Long,
      directPushBatchesTotal: Long,
      logPollBatchesTotal: Long,
      directPushHitRatio: BigDecimal,
      journalWritesCoalesced: Long,
      transientRetriesTotal: Long,
      onlineDdlEvolutionsTotal: Long,
      quotaEvictionsTotal: Long,
      partitionsDroppedTotal: Long,
      controlFramesArchivedTotal: Long,
      workerActiveEntities: Int,
      sinkCommitCount: Long,
      captureLogUsedBytes: Map[String, Long],
      tasksByPhase: Map[String, Long])

  final case class ApiErrorBodyDto(code: String, message: String)
  final case class ApiErrorEnvelopeDto(error: ApiErrorBodyDto)

  implicit val platformStatusFormat: RootJsonFormat[CdcPlatformStatus]        = jsonFormat5(CdcPlatformStatus)
  implicit val captureViewFormat: RootJsonFormat[CdcCaptureView]              = jsonFormat5(CdcCaptureView)
  implicit val sourceTableDtoFormat: RootJsonFormat[SourceTableViewDto]       = jsonFormat4(SourceTableViewDto)
  implicit val batchActionErrFormat: RootJsonFormat[BatchActionErrorDto]      = jsonFormat2(BatchActionErrorDto)
  implicit val batchActionResultFormat: RootJsonFormat[BatchActionResultDto]  = jsonFormat5(BatchActionResultDto)
  implicit val clusterMetricsDtoFormat: RootJsonFormat[ClusterMetricsViewDto] = jsonFormat15(ClusterMetricsViewDto)
  implicit val apiErrorBodyFormat: RootJsonFormat[ApiErrorBodyDto]            = jsonFormat2(ApiErrorBodyDto)
  implicit val apiErrorEnvelopeFormat: RootJsonFormat[ApiErrorEnvelopeDto]    = jsonFormat1(ApiErrorEnvelopeDto)

  implicit val taskViewFormat: RootJsonFormat[CdcTaskView] = new RootJsonFormat[CdcTaskView] {
    override def write(task: CdcTaskView): JsValue = JsObject(
      "taskId"                 -> task.taskId.toJson,
      "requestId"              -> task.requestId.toJson,
      "captureId"              -> task.captureId.toJson,
      "table"                  -> task.table.toJson,
      "generation"             -> task.generation.toJson,
      "targetTable"            -> task.targetTable.toJson,
      "targetId"               -> task.targetId.toJson,
      "columnProjection"       -> task.columnProjection.filterNot(_.isIdentity).map(_.toJson).getOrElse(JsNull),
      "definitionFingerprint"  -> task.definitionFingerprint.toJson,
      "desiredState"           -> task.desiredState.toJson,
      "controlRevision"        -> task.controlRevision.toJson,
      "phase"                  -> task.phase.toJson,
      "journalRevision"        -> task.journalRevision.toJson,
      "executionId"            -> task.executionId.toJson,
      "captureReadiness"       -> task.captureReadiness.toJson,
      "initializationEvidence" -> task.initializationEvidence.toJson,
      "runtimeHealth"          -> task.runtimeHealth.toJson,
      "releaseStatus"          -> task.releaseStatus.toJson,
      "failureCode"            -> task.failureCode.toJson,
      "failureDetail"          -> task.failureDetail.toJson,
      "retryCount"             -> task.retryCount.toJson,
      "observedAt"             -> task.observedAt.toJson,
      "lastVerifiedAt"         -> task.lastVerifiedAt.toJson,
      "cancelAllowed"          -> task.cancelAllowed.toJson,
      "cancellationEvidence"   -> task.cancellationEvidence.toJson
    )
    override def read(json: JsValue): CdcTaskView =
      deserializationError("CdcTaskView is write-only on API layer")
  }

  implicit val taskAcceptanceFormat: RootJsonFormat[CdcTaskAcceptance]   = jsonFormat2(CdcTaskAcceptance)
  implicit val batchTaskResultFormat: RootJsonFormat[CdcBatchTaskResult] = jsonFormat4(CdcBatchTaskResult)

  val batchRequestFormat: RootJsonFormat[CdcBatchTaskRequest] = jsonFormat8(CdcBatchTaskRequest)
  implicit val batchStatusFormat: RootJsonFormat[CdcTaskBatchStatus] = jsonFormat12(CdcTaskBatchStatus)
  private implicit val batchItemFormat: RootJsonFormat[CdcTaskBatchItem] = jsonFormat5(CdcTaskBatchItem)

  def batchPageJson(page: CdcTaskBatchPage): JsObject =
    JsObject(page.job.toJson.asJsObject.fields ++ Map(
      "items" -> page.items.toJson, "nextAfter" -> page.nextAfter.toJson))

  def optional(value: Option[String]): JsValue = value.toJson

  def view(task: CdcTaskView): JsObject = task.toJson.asJsObject

  def status(value: CdcPlatformStatus): JsObject = value.toJson.asJsObject

  def capture(value: CdcCaptureView): JsObject = value.toJson.asJsObject

  def sourceTable(info: CdcSourceTableInfo): JsObject =
    SourceTableViewDto(info.table, info.primaryKeyColumns, info.hasPrimaryKey, info.estimatedRows).toJson.asJsObject

  def acceptanceJson(accepted: CdcTaskAcceptance): JsObject = accepted.toJson.asJsObject

  def batchResultJson(result: CdcBatchTaskResult): JsObject = result.toJson.asJsObject

  def nodeJson(node: CdcNodeHeartbeat): JsObject = JsObject(
    "nodeId"                     -> node.nodeId.toJson,
    "role"                       -> node.role.toJson,
    "address"                    -> node.address.toJson,
    "startedAt"                  -> node.startedAt.toJson,
    "updatedAt"                  -> node.updatedAt.toJson,
    "heapUsedBytes"              -> node.heapUsedBytes.toJson,
    "heapMaxBytes"               -> node.heapMaxBytes.toJson,
    "nonHeapUsedBytes"           -> node.nonHeapUsedBytes.toJson,
    "liveThreads"                -> node.liveThreads.toJson,
    "gcCount"                    -> node.gcCount.toJson,
    "gcTimeMs"                   -> node.gcTimeMs.toJson,
    "hostedShards"               -> node.hostedShards.toJson,
    "cpuCores"                   -> node.cpuCores.toJson,
    "activeEntities"             -> node.activeEntities.toJson,
    "activeEntityIds"            -> node.activeEntityIds.toJson,
    "rowsAppliedTotal"           -> node.rowsAppliedTotal.toJson,
    "snapshotRowsTotal"          -> node.snapshotRowsTotal.toJson,
    "directPushBatchesTotal"     -> node.directPushBatchesTotal.toJson,
    "logPollBatchesTotal"        -> node.logPollBatchesTotal.toJson,
    "journalWritesCoalesced"     -> node.journalWritesCoalesced.toJson,
    "transientRetriesTotal"      -> node.transientRetriesTotal.toJson,
    "onlineDdlEvolutionsTotal"   -> node.onlineDdlEvolutionsTotal.toJson,
    "quotaEvictionsTotal"        -> node.quotaEvictionsTotal.toJson,
    "partitionsDroppedTotal"     -> node.partitionsDroppedTotal.toJson,
    "controlFramesArchivedTotal" -> node.controlFramesArchivedTotal.toJson,
    "sinkCommitCount"            -> node.sinkCommitCount.toJson,
    "captureGroupsAppendedTotal" -> node.captureGroupsAppendedTotal.toJson,
    "captureGcFreedBytesTotal"   -> node.captureGcFreedBytesTotal.toJson,
    "sinkP50Ms"                  -> node.sinkP50Ms.toJson,
    "sinkP95Ms"                  -> node.sinkP95Ms.toJson,
    "sinkP99Ms"                  -> node.sinkP99Ms.toJson
  )

  def ledgerJson(ledger: CdcCaptureLedgerSummary): JsObject = JsObject(
    "captureId"           -> ledger.captureId.toJson,
    "nextSeq"             -> ledger.nextSeq.toJson,
    "ackCheckpointSeq"    -> ledger.ackCheckpointSeq.toJson,
    "activeSubscriptions" -> ledger.activeSubscriptions.toJson,
    "usedBytes"           -> ledger.usedBytes.toJson,
    "maxBytes"            -> ledger.maxBytes.toJson,
    "ownerAttempt"        -> ledger.ownerAttempt.toJson,
    "ownerState"          -> ledger.ownerState.toJson,
    "ownerEpoch"          -> ledger.ownerEpoch.toJson
  )

  def clusterSummaryJson(summary: CdcClusterSummary): JsObject = JsObject(
    "observedAt"                 -> summary.observedAt.toJson,
    "captureMastersActive"       -> summary.captureMastersActive.toJson,
    "captureNodesActive"         -> summary.captureMastersActive.toJson,
    "workerNodesActive"          -> summary.workerNodesActive.toJson,
    "workerActiveEntities"       -> summary.workerActiveEntities.toJson,
    "rowsAppliedTotal"           -> summary.rowsAppliedTotal.toJson,
    "snapshotRowsTotal"          -> summary.snapshotRowsTotal.toJson,
    "directPushBatchesTotal"     -> summary.directPushBatchesTotal.toJson,
    "logPollBatchesTotal"        -> summary.logPollBatchesTotal.toJson,
    "directPushHitRatio"         -> summary.directPushHitRatio.toJson,
    "journalWritesCoalesced"     -> summary.journalWritesCoalesced.toJson,
    "transientRetriesTotal"      -> summary.transientRetriesTotal.toJson,
    "onlineDdlEvolutionsTotal"   -> summary.onlineDdlEvolutionsTotal.toJson,
    "quotaEvictionsTotal"        -> summary.quotaEvictionsTotal.toJson,
    "partitionsDroppedTotal"     -> summary.partitionsDroppedTotal.toJson,
    "controlFramesArchivedTotal" -> summary.controlFramesArchivedTotal.toJson,
    "captureGroupsAppendedTotal" -> summary.captureGroupsAppendedTotal.toJson,
    "captureGcFreedBytesTotal"   -> summary.captureGcFreedBytesTotal.toJson,
    "sinkCommitCount"            -> summary.sinkCommitCount.toJson,
    "sinkP50Ms"                  -> summary.sinkP50Ms.toJson,
    "sinkP95Ms"                  -> summary.sinkP95Ms.toJson,
    "sinkP99Ms"                  -> summary.sinkP99Ms.toJson,
    "totalHeapUsedBytes"         -> summary.totalHeapUsedBytes.toJson,
    "totalHeapMaxBytes"          -> summary.totalHeapMaxBytes.toJson,
    "totalCpuCores"              -> summary.totalCpuCores.toJson,
    "nodes"                      -> JsArray(summary.nodes.map(nodeJson)),
    "captureLedgers"             -> JsArray(summary.captureLedgers.map(ledgerJson)),
    "tasksByPhase"               -> summary.tasksByPhase.toJson
  )

  def fallbackClusterSummary(counts: Map[String, Long]): CdcClusterSummary = {
    val snap  = CdcMetrics.snapshotCounters()
    val total = snap.directPushBatchesTotal + snap.logPollBatchesTotal
    val ratio =
      if (total > 0L)
        BigDecimal(snap.directPushBatchesTotal.toDouble / total.toDouble).setScale(4, BigDecimal.RoundingMode.HALF_UP)
      else BigDecimal(0)
    val rt       = Runtime.getRuntime
    val heapUsed = math.max(0L, rt.totalMemory() - rt.freeMemory())
    val heapMax  = math.max(heapUsed, rt.maxMemory())
    CdcClusterSummary(
      observedAt = System.currentTimeMillis(),
      captureMastersActive = 1,
      workerNodesActive = 0,
      workerActiveEntities = snap.workerActiveEntities,
      rowsAppliedTotal = snap.rowsAppliedTotal,
      snapshotRowsTotal = snap.snapshotRowsTotal,
      directPushBatchesTotal = snap.directPushBatchesTotal,
      logPollBatchesTotal = snap.logPollBatchesTotal,
      directPushHitRatio = ratio,
      journalWritesCoalesced = snap.journalWritesCoalesced,
      transientRetriesTotal = snap.transientRetriesTotal,
      onlineDdlEvolutionsTotal = snap.onlineDdlEvolutionsTotal,
      quotaEvictionsTotal = snap.quotaEvictionsTotal,
      partitionsDroppedTotal = snap.partitionsDroppedTotal,
      controlFramesArchivedTotal = snap.controlFramesArchivedTotal,
      sinkCommitCount = snap.sinkCommitCount,
      totalHeapUsedBytes = heapUsed,
      totalHeapMaxBytes = heapMax,
      totalCpuCores = math.max(1, rt.availableProcessors()),
      nodes = Vector.empty,
      captureLedgers = Vector.empty,
      tasksByPhase = counts
    )
  }

  def clusterAggregatedMetricsJson(summary: CdcClusterSummary): JsObject =
    ClusterMetricsViewDto(
      rowsAppliedTotal = summary.rowsAppliedTotal,
      snapshotRowsTotal = summary.snapshotRowsTotal,
      directPushBatchesTotal = summary.directPushBatchesTotal,
      logPollBatchesTotal = summary.logPollBatchesTotal,
      directPushHitRatio = summary.directPushHitRatio,
      journalWritesCoalesced = summary.journalWritesCoalesced,
      transientRetriesTotal = summary.transientRetriesTotal,
      onlineDdlEvolutionsTotal = summary.onlineDdlEvolutionsTotal,
      quotaEvictionsTotal = summary.quotaEvictionsTotal,
      partitionsDroppedTotal = summary.partitionsDroppedTotal,
      controlFramesArchivedTotal = summary.controlFramesArchivedTotal,
      workerActiveEntities = summary.workerActiveEntities,
      sinkCommitCount = summary.sinkCommitCount,
      captureLogUsedBytes = summary.captureLedgers.map(l => l.captureId -> l.usedBytes).toMap,
      tasksByPhase = summary.tasksByPhase
    ).toJson.asJsObject

  private val invalid =
    Set("INVALID_DEFINITION", "INVALID_PAGE", "INVALID_TASK_ID", "CAPTURE_NOT_CONFIGURED", "TARGET_NOT_CONFIGURED")
  private val conflicts = Set("CONFLICT", "CANCEL_NOT_PERMITTED")
  private val unavailable = Set(
    "OWNER_RELEASE_UNPROVEN",
    "CDC_PLATFORM_STOPPING",
    "CDC_PLATFORM_BUSY",
    "RELEASE_UNKNOWN",
    "STORAGE_UNAVAILABLE",
    "CDC_PLATFORM_DISABLED"
  )

  def failure(error: Throwable): (StatusCode, JsValue) = {
    val code = error match {
      case e: CdcPlatformException
          if invalid(e.code) || conflicts(e.code) || unavailable(e.code) || e.code == "NOT_FOUND" =>
        e.code
      case _ => "STORAGE_UNAVAILABLE"
    }
    val http =
      if (invalid(code)) StatusCodes.BadRequest
      else if (conflicts(code)) StatusCodes.Conflict
      else if (code == "NOT_FOUND") StatusCodes.NotFound
      else StatusCodes.ServiceUnavailable
    val message =
      if (invalid(code)) "Invalid CDC request parameters or capture domain"
      else if (conflicts(code)) "Request conflicts with an existing task or active operation permit"
      else if (code == "NOT_FOUND") "CDC task not found"
      else "CDC platform temporarily unavailable; retain and retry the original requestId if acceptance is uncertain"
    http -> ApiErrorEnvelopeDto(ApiErrorBodyDto(code, message)).toJson
  }

  def identifier(value: String): Unit =
    if (!value.matches("[A-Za-z0-9_-]{1,128}")) throw new CdcPlatformException("INVALID_TASK_ID")

  def definition(value: JsValue): CdcTaskRequest = {
    val fields = value match {
      case o: JsObject => o.fields
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val required = Set("requestId", "captureId", "table", "generation", "targetTable")
    val allowed  = required ++ Set("targetId", "columnProjection")
    if (!required.subsetOf(fields.keySet) || !fields.keySet.subsetOf(allowed))
      throw new CdcPlatformException("INVALID_DEFINITION")
    def string(name: String): String = fields(name) match {
      case JsString(v) => v
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val targetIdOpt: Option[String] = fields.get("targetId") match {
      case None | Some(JsNull) => None
      case Some(JsString(v))   => Some(v)
      case _                   => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val projectionOpt: Option[CdcColumnProjection] = fields.get("columnProjection") match {
      case None | Some(JsNull) => None
      case Some(rawProj) =>
        try Some(CdcColumnProjection.fromJson(rawProj)).filterNot(_.isIdentity)
        catch { case NonFatal(_) => throw new CdcPlatformException("INVALID_DEFINITION") }
    }
    val request = CdcTaskRequest(
      string("requestId"),
      string("captureId"),
      string("table"),
      string("generation"),
      string("targetTable"),
      targetIdOpt,
      projectionOpt)
    request.validate()
    request
  }

  def batchDefinition(value: JsValue): CdcBatchTaskRequest = {
    val fields = value match {
      case o: JsObject => o.fields
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val allowed = Set(
      "captureId",
      "generation",
      "tablePattern",
      "tables",
      "targetPrefix",
      "targetSuffix",
      "requestPrefix",
      "targetId"
    )
    if (!fields.keySet.subsetOf(allowed))
      throw new CdcPlatformException("INVALID_DEFINITION")

    def requiredString(name: String): String =
      fields.get(name) match {
        case Some(JsString(v)) => v
        case _                 => throw new CdcPlatformException("INVALID_DEFINITION")
      }

    def optionalString(name: String): Option[String] =
      fields.get(name) match {
        case None | Some(JsNull) => None
        case Some(JsString(v))   => Some(v)
        case _                   => throw new CdcPlatformException("INVALID_DEFINITION")
      }

    val tables: Vector[String] = fields.get("tables") match {
      case None | Some(JsNull) => Vector.empty
      case Some(JsArray(elems)) =>
        elems.map {
          case JsString(v) => v
          case _           => throw new CdcPlatformException("INVALID_DEFINITION")
        }
      case _ => throw new CdcPlatformException("INVALID_DEFINITION")
    }

    val req = CdcBatchTaskRequest(
      captureId = requiredString("captureId"),
      generation = requiredString("generation"),
      tablePattern = optionalString("tablePattern"),
      tables = tables,
      targetPrefix = optionalString("targetPrefix").getOrElse(""),
      targetSuffix = optionalString("targetSuffix").getOrElse(""),
      requestPrefix = optionalString("requestPrefix"),
      targetId = optionalString("targetId")
    )
    req.validate()
    req
  }

  def batchActionDefinition(body: JsValue): (String, Vector[String], Option[String]) = {
    val fields = body match {
      case o: JsObject => o.fields
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val action = fields.get("action") match {
      case Some(JsString(v)) => v
      case _                 => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val taskIds = fields.get("taskIds") match {
      case Some(JsArray(arr)) =>
        arr.map {
          case JsString(id) =>
            identifier(id)
            id
          case _ => throw new CdcPlatformException("INVALID_DEFINITION")
        }
      case _ => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val reason = fields.get("reason") match {
      case None | Some(JsNull) => None
      case Some(JsString(r))   => Some(r)
      case _                   => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    (action, taskIds, reason)
  }

  def optionalFieldFromRawJson(rawBody: String, fieldName: String): Option[String] = {
    val trimmed = Option(rawBody).map(_.trim).getOrElse("")
    if (trimmed.isEmpty) None
    else {
      val fields =
        try trimmed.parseJson.asJsObject.fields
        catch { case NonFatal(_) => throw new CdcPlatformException("INVALID_DEFINITION") }
      if (!fields.keySet.subsetOf(Set(fieldName)))
        throw new CdcPlatformException("INVALID_DEFINITION")
      fields.get(fieldName) match {
        case None | Some(JsNull) => None
        case Some(JsString(v))   => Some(v)
        case _                   => throw new CdcPlatformException("INVALID_DEFINITION")
      }
    }
  }
}
