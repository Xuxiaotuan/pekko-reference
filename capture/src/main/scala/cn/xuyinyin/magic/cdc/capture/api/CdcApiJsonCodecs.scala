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
  CdcTaskRequest,
  CdcTaskView
}
import cn.xuyinyin.magic.cdc.model.CdcMetrics

import org.apache.pekko.http.scaladsl.model.{StatusCode, StatusCodes}
import spray.json._

/**
 * Pure JSON serializers, request payload parsers, and error-status mappers for `CdcTaskRoutes`.
 */
private[api] object CdcApiJsonCodecs {

  def optional(value: Option[String]): JsValue = value.map(JsString(_)).getOrElse(JsNull)

  def view(task: CdcTaskView): JsObject = JsObject(
    "taskId"                 -> JsString(task.taskId),
    "requestId"              -> JsString(task.requestId),
    "captureId"              -> JsString(task.captureId),
    "table"                  -> JsString(task.table),
    "generation"             -> JsString(task.generation),
    "targetTable"            -> JsString(task.targetTable),
    "targetId"               -> optional(task.targetId),
    "definitionFingerprint"  -> JsString(task.definitionFingerprint),
    "desiredState"           -> JsString(task.desiredState),
    "controlRevision"        -> JsNumber(task.controlRevision),
    "phase"                  -> JsString(task.phase),
    "journalRevision"        -> JsNumber(task.journalRevision),
    "executionId"            -> optional(task.executionId),
    "captureReadiness"       -> JsString(task.captureReadiness),
    "initializationEvidence" -> optional(task.initializationEvidence),
    "runtimeHealth"          -> JsString(task.runtimeHealth),
    "releaseStatus"          -> JsString(task.releaseStatus),
    "failureCode"            -> optional(task.failureCode),
    "failureDetail"          -> optional(task.failureDetail),
    "retryCount"             -> JsNumber(task.retryCount),
    "observedAt"             -> JsNumber(task.observedAt),
    "lastVerifiedAt"         -> task.lastVerifiedAt.map(JsNumber(_)).getOrElse(JsNull),
    "cancelAllowed"          -> JsBoolean(task.cancelAllowed),
    "cancellationEvidence"   -> optional(task.cancellationEvidence)
  )

  def status(value: CdcPlatformStatus): JsObject = JsObject(
    "enabled"        -> JsBoolean(value.enabled),
    "ownerState"     -> JsString(value.ownerState),
    "reason"         -> optional(value.reason),
    "activeSteps"    -> JsNumber(value.activeSteps),
    "maxActiveSteps" -> JsNumber(value.maxActiveSteps)
  )

  def capture(value: CdcCaptureView): JsObject = JsObject(
    "captureId"     -> JsString(value.captureId),
    "database"      -> JsString(value.database),
    "readiness"     -> JsString(value.readiness),
    "runtimeHealth" -> JsString(value.runtimeHealth),
    "reason"        -> optional(value.reason)
  )

  def sourceTable(info: CdcSourceTableInfo): JsObject = JsObject(
    "table"             -> JsString(info.table),
    "primaryKeyColumns" -> JsArray(info.primaryKeyColumns.map(JsString(_))),
    "hasPrimaryKey"     -> JsBoolean(info.hasPrimaryKey),
    "estimatedRows"     -> JsNumber(info.estimatedRows)
  )

  def nodeJson(node: CdcNodeHeartbeat): JsObject = JsObject(
    "nodeId"                     -> JsString(node.nodeId),
    "role"                       -> JsString(node.role),
    "address"                    -> JsString(node.address),
    "startedAt"                  -> JsNumber(node.startedAt),
    "updatedAt"                  -> JsNumber(node.updatedAt),
    "heapUsedBytes"              -> JsNumber(node.heapUsedBytes),
    "heapMaxBytes"               -> JsNumber(node.heapMaxBytes),
    "nonHeapUsedBytes"           -> JsNumber(node.nonHeapUsedBytes),
    "liveThreads"                -> JsNumber(node.liveThreads),
    "gcCount"                    -> JsNumber(node.gcCount),
    "gcTimeMs"                   -> JsNumber(node.gcTimeMs),
    "hostedShards"               -> JsNumber(node.hostedShards),
    "cpuCores"                   -> JsNumber(node.cpuCores),
    "activeEntities"             -> JsNumber(node.activeEntities),
    "activeEntityIds"            -> JsArray(node.activeEntityIds.map(JsString(_))),
    "rowsAppliedTotal"           -> JsNumber(node.rowsAppliedTotal),
    "snapshotRowsTotal"          -> JsNumber(node.snapshotRowsTotal),
    "directPushBatchesTotal"     -> JsNumber(node.directPushBatchesTotal),
    "logPollBatchesTotal"        -> JsNumber(node.logPollBatchesTotal),
    "journalWritesCoalesced"     -> JsNumber(node.journalWritesCoalesced),
    "transientRetriesTotal"      -> JsNumber(node.transientRetriesTotal),
    "onlineDdlEvolutionsTotal"   -> JsNumber(node.onlineDdlEvolutionsTotal),
    "quotaEvictionsTotal"        -> JsNumber(node.quotaEvictionsTotal),
    "partitionsDroppedTotal"     -> JsNumber(node.partitionsDroppedTotal),
    "controlFramesArchivedTotal" -> JsNumber(node.controlFramesArchivedTotal),
    "sinkCommitCount"            -> JsNumber(node.sinkCommitCount),
    "captureGroupsAppendedTotal" -> JsNumber(node.captureGroupsAppendedTotal),
    "captureGcFreedBytesTotal"   -> JsNumber(node.captureGcFreedBytesTotal),
    "sinkP50Ms"                  -> JsNumber(node.sinkP50Ms),
    "sinkP95Ms"                  -> JsNumber(node.sinkP95Ms),
    "sinkP99Ms"                  -> JsNumber(node.sinkP99Ms)
  )

  def ledgerJson(ledger: CdcCaptureLedgerSummary): JsObject = JsObject(
    "captureId"           -> JsString(ledger.captureId),
    "nextSeq"             -> JsNumber(ledger.nextSeq),
    "ackCheckpointSeq"    -> JsNumber(ledger.ackCheckpointSeq),
    "activeSubscriptions" -> JsNumber(ledger.activeSubscriptions),
    "usedBytes"           -> JsNumber(ledger.usedBytes),
    "maxBytes"            -> JsNumber(ledger.maxBytes),
    "ownerAttempt"        -> optional(ledger.ownerAttempt),
    "ownerState"          -> optional(ledger.ownerState),
    "ownerEpoch"          -> ledger.ownerEpoch.map(JsNumber(_)).getOrElse(JsNull)
  )

  def clusterSummaryJson(summary: CdcClusterSummary): JsObject = JsObject(
    "observedAt"                 -> JsNumber(summary.observedAt),
    "captureMastersActive"       -> JsNumber(summary.captureMastersActive),
    "captureNodesActive"         -> JsNumber(summary.captureMastersActive),
    "workerNodesActive"          -> JsNumber(summary.workerNodesActive),
    "workerActiveEntities"       -> JsNumber(summary.workerActiveEntities),
    "rowsAppliedTotal"           -> JsNumber(summary.rowsAppliedTotal),
    "snapshotRowsTotal"          -> JsNumber(summary.snapshotRowsTotal),
    "directPushBatchesTotal"     -> JsNumber(summary.directPushBatchesTotal),
    "logPollBatchesTotal"        -> JsNumber(summary.logPollBatchesTotal),
    "directPushHitRatio"         -> JsNumber(summary.directPushHitRatio),
    "journalWritesCoalesced"     -> JsNumber(summary.journalWritesCoalesced),
    "transientRetriesTotal"      -> JsNumber(summary.transientRetriesTotal),
    "onlineDdlEvolutionsTotal"   -> JsNumber(summary.onlineDdlEvolutionsTotal),
    "quotaEvictionsTotal"        -> JsNumber(summary.quotaEvictionsTotal),
    "partitionsDroppedTotal"     -> JsNumber(summary.partitionsDroppedTotal),
    "controlFramesArchivedTotal" -> JsNumber(summary.controlFramesArchivedTotal),
    "captureGroupsAppendedTotal" -> JsNumber(summary.captureGroupsAppendedTotal),
    "captureGcFreedBytesTotal"   -> JsNumber(summary.captureGcFreedBytesTotal),
    "sinkCommitCount"            -> JsNumber(summary.sinkCommitCount),
    "sinkP50Ms"                  -> JsNumber(summary.sinkP50Ms),
    "sinkP95Ms"                  -> JsNumber(summary.sinkP95Ms),
    "sinkP99Ms"                  -> JsNumber(summary.sinkP99Ms),
    "totalHeapUsedBytes"         -> JsNumber(summary.totalHeapUsedBytes),
    "totalHeapMaxBytes"          -> JsNumber(summary.totalHeapMaxBytes),
    "totalCpuCores"              -> JsNumber(summary.totalCpuCores),
    "nodes"                      -> JsArray(summary.nodes.map(nodeJson)),
    "captureLedgers"             -> JsArray(summary.captureLedgers.map(ledgerJson)),
    "tasksByPhase"               -> JsObject(summary.tasksByPhase.map { case (k, v) => k -> JsNumber(v) })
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

  def clusterAggregatedMetricsJson(summary: CdcClusterSummary): JsObject = JsObject(
    "rowsAppliedTotal"           -> JsNumber(summary.rowsAppliedTotal),
    "snapshotRowsTotal"          -> JsNumber(summary.snapshotRowsTotal),
    "directPushBatchesTotal"     -> JsNumber(summary.directPushBatchesTotal),
    "logPollBatchesTotal"        -> JsNumber(summary.logPollBatchesTotal),
    "directPushHitRatio"         -> JsNumber(summary.directPushHitRatio),
    "journalWritesCoalesced"     -> JsNumber(summary.journalWritesCoalesced),
    "transientRetriesTotal"      -> JsNumber(summary.transientRetriesTotal),
    "onlineDdlEvolutionsTotal"   -> JsNumber(summary.onlineDdlEvolutionsTotal),
    "quotaEvictionsTotal"        -> JsNumber(summary.quotaEvictionsTotal),
    "partitionsDroppedTotal"     -> JsNumber(summary.partitionsDroppedTotal),
    "controlFramesArchivedTotal" -> JsNumber(summary.controlFramesArchivedTotal),
    "workerActiveEntities"       -> JsNumber(summary.workerActiveEntities),
    "sinkCommitCount"            -> JsNumber(summary.sinkCommitCount),
    "captureLogUsedBytes" -> JsObject(summary.captureLedgers.map(l => l.captureId -> JsNumber(l.usedBytes)).toMap),
    "tasksByPhase"        -> JsObject(summary.tasksByPhase.map { case (k, v) => k -> JsNumber(v) })
  )

  def acceptanceJson(accepted: CdcTaskAcceptance): JsObject = JsObject(
    "task"    -> view(accepted.task),
    "created" -> JsBoolean(accepted.created)
  )

  def batchResultJson(result: CdcBatchTaskResult): JsObject = JsObject(
    "submitted"           -> JsNumber(result.submitted),
    "created"             -> JsNumber(result.created),
    "skippedNoPrimaryKey" -> JsArray(result.skippedNoPrimaryKey.map(JsString(_))),
    "tasks"               -> JsArray(result.tasks.map(acceptanceJson))
  )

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
    http -> JsObject("error" -> JsObject("code" -> JsString(code), "message" -> JsString(message)))
  }

  def identifier(value: String): Unit =
    if (!value.matches("[A-Za-z0-9_-]{1,128}")) throw new CdcPlatformException("INVALID_TASK_ID")

  def definition(value: JsValue): CdcTaskRequest = {
    val fields = value match {
      case o: JsObject => o.fields
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val required = Set("requestId", "captureId", "table", "generation", "targetTable")
    val allowed  = required + "targetId"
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
    val request = CdcTaskRequest(
      string("requestId"),
      string("captureId"),
      string("table"),
      string("generation"),
      string("targetTable"),
      targetIdOpt)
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
        catch { case _: Throwable => throw new CdcPlatformException("INVALID_DEFINITION") }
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
