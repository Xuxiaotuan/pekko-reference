package cn.xuyinyin.magic.cdc.config

import cn.xuyinyin.magic.cdc.journal.BootstrapProgress
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection

import scala.concurrent.Future
import spray.json._

final class CdcPlatformException(val code: String) extends IllegalStateException(code)
final case class CdcTaskRequest(
    requestId: String,
    captureId: String,
    table: String,
    generation: String,
    targetTable: String,
    targetId: Option[String] = None,
    columnProjection: Option[CdcColumnProjection] = None,
    replacesTaskId: Option[String] = None) {
  def validate(): Unit = {
    def valid(value: String, pattern: String) = value != null && value.matches(pattern)
    if (!valid(requestId, "[A-Za-z0-9_-]{1,128}") || !valid(captureId, "[A-Za-z0-9_-]{1,64}") ||
      !valid(generation, "[A-Za-z0-9_-]{1,128}") || !valid(table, "[A-Za-z_][A-Za-z0-9_]{0,127}") ||
      !valid(targetTable, "[A-Za-z_][A-Za-z0-9_]{0,127}") ||
      targetId.exists(tid => !valid(tid, "[A-Za-z0-9_-]{1,64}")) ||
      replacesTaskId.exists(rid => !valid(rid, "[a-f0-9]{64}"))) throw new CdcPlatformException("INVALID_DEFINITION")
  }

  def canonical: String = {
    val base = Map[String, JsValue](
      "version"     -> JsNumber(1),
      "requestId"   -> JsString(requestId),
      "captureId"   -> JsString(captureId),
      "table"       -> JsString(table),
      "generation"  -> JsString(generation),
      "targetTable" -> JsString(targetTable)
    )
    val withTarget = targetId.fold(base)(tid => base.updated("targetId", JsString(tid)))
    val allFields = columnProjection.filterNot(_.isIdentity).fold(withTarget) { proj =>
      withTarget.updated("columnProjection", proj.toJson)
    }
    MySQLCdcGroup.canonical(JsObject(allFields))
  }

  def fingerprint: String = MySQLCdcGroup.hash(canonical)

  def taskId: String = MySQLCdcGroup.hash(captureId + "|" + requestId)
}
final case class CdcTaskView(
    taskId: String,
    requestId: String,
    captureId: String,
    table: String,
    generation: String,
    targetTable: String,
    definitionFingerprint: String,
    desiredState: String,
    controlRevision: Long,
    phase: String,
    journalRevision: Long,
    executionId: Option[String],
    captureReadiness: String,
    initializationEvidence: Option[String],
    runtimeHealth: String,
    releaseStatus: String,
    failureCode: Option[String],
    observedAt: Long,
    lastVerifiedAt: Option[Long],
    cancelAllowed: Boolean,
    cancellationEvidence: Option[String] = None,
    failureDetail: Option[String] = None,
    retryCount: Int = 0,
    targetId: Option[String] = None,
    columnProjection: Option[CdcColumnProjection] = None,
    replacesTaskId: Option[String] = None) {
  private[cdc] def healthWithCaptureOwner(active: Boolean): String =
    if (runtimeHealth == "HEALTHY" && !active) "WAITING" else runtimeHealth
}
final case class CdcTaskAcceptance(task: CdcTaskView, created: Boolean)
final case class CdcTaskPage(items: Vector[CdcTaskView], nextAfter: Option[String])
final case class CdcPlatformStatus(
    enabled: Boolean,
    ownerState: String,
    reason: Option[String],
    activeSteps: Int,
    maxActiveSteps: Int)
final case class CdcCaptureView(
    captureId: String,
    database: String,
    readiness: String,
    runtimeHealth: String,
    reason: Option[String])

/** Metadata for a candidate upstream table discovered from source catalog metadata. */
final case class CdcSourceTableInfo(
    table: String,
    primaryKeyColumns: Vector[String],
    estimatedRows: Long) {
  def hasPrimaryKey: Boolean = primaryKeyColumns.nonEmpty
}

/** Batch onboarding request supporting explicit table lists or regex pattern discovery. */
final case class CdcBatchTaskRequest(
    captureId: String,
    generation: String,
    tablePattern: Option[String] = None,
    tables: Vector[String] = Vector.empty,
    targetPrefix: String = "",
    targetSuffix: String = "",
    requestPrefix: Option[String] = None,
    targetId: Option[String] = None) {

  def validate(): Unit = {
    def valid(value: String, pattern: String) = value != null && value.matches(pattern)
    if (!valid(captureId, "[A-Za-z0-9_-]{1,64}") || !valid(generation, "[A-Za-z0-9_-]{1,96}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (targetId.exists(tid => !valid(tid, "[A-Za-z0-9_-]{1,64}")))
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (!targetPrefix.matches("[A-Za-z0-9_]{0,32}") || !targetSuffix.matches("[A-Za-z0-9_]{0,32}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (requestPrefix.exists(p => !valid(p, "[A-Za-z0-9_-]{1,48}")))
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (tablePattern.isEmpty && tables.isEmpty)
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (tables.exists(t => !valid(t, "[A-Za-z_][A-Za-z0-9_]{0,127}")))
      throw new CdcPlatformException("INVALID_DEFINITION")
    tablePattern.foreach { pat =>
      if (pat.trim.isEmpty || pat.length > 256) throw new CdcPlatformException("INVALID_DEFINITION")
      try java.util.regex.Pattern.compile(pat)
      catch { case _: java.util.regex.PatternSyntaxException => throw new CdcPlatformException("INVALID_DEFINITION") }
    }
  }

  def targetTableFor(sourceTable: String): String = {
    val candidate = s"$targetPrefix$sourceTable$targetSuffix"
    if (!candidate.matches("[A-Za-z_][A-Za-z0-9_]{0,127}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    candidate
  }

  def requestIdFor(sourceTable: String): String = {
    val prefix  = requestPrefix.getOrElse("batch")
    val rawName = s"$prefix-$sourceTable-$generation"
    if (rawName.length <= 128 && rawName.matches("[A-Za-z0-9_-]{1,128}")) rawName
    else s"$prefix-${MySQLCdcGroup.hash(s"$captureId|$sourceTable|$generation").take(24)}"
  }
}

/** Summary of a batch table onboarding operation. */
final case class CdcBatchTaskResult(
    submitted: Int,
    created: Int,
    skippedNoPrimaryKey: Vector[String],
    tasks: Vector[CdcTaskAcceptance])

final case class CdcTaskBatchStatus(
    jobId: String,
    captureId: String,
    generation: String,
    state: String,
    selected: Int,
    submitted: Int,
    created: Int,
    skippedNoPrimaryKey: Int,
    failed: Int,
    failureCode: Option[String],
    createdAt: Long,
    updatedAt: Long)

final case class CdcTaskBatchItem(
    ordinal: Int,
    table: String,
    state: String,
    taskId: Option[String],
    failureCode: Option[String])

final case class CdcTaskBatchPage(
    job: CdcTaskBatchStatus,
    items: Vector[CdcTaskBatchItem],
    nextAfter: Option[Int])

/** Live telemetry pulse reported by a single Capture or Worker node (replicated via Pekko DData LWWMap). */
final case class CdcNodeHeartbeat(
    nodeId: String,
    role: String,
    address: String,
    startedAt: Long,
    updatedAt: Long,
    heapUsedBytes: Long,
    heapMaxBytes: Long,
    cpuCores: Int,
    activeEntities: Int,
    rowsAppliedTotal: Long,
    snapshotRowsTotal: Long,
    directPushBatchesTotal: Long,
    logPollBatchesTotal: Long,
    journalWritesCoalesced: Long,
    transientRetriesTotal: Long,
    onlineDdlEvolutionsTotal: Long,
    quotaEvictionsTotal: Long,
    partitionsDroppedTotal: Long,
    controlFramesArchivedTotal: Long,
    sinkCommitCount: Long,
    nonHeapUsedBytes: Long = 0L,
    liveThreads: Int = 0,
    gcCount: Long = 0L,
    gcTimeMs: Long = 0L,
    hostedShards: Int = 0,
    incarnation: String = "",
    activeEntityIds: Vector[String] = Vector.empty,
    captureGroupsAppendedTotal: Long = 0L,
    captureGcFreedBytesTotal: Long = 0L,
    sinkP50Ms: Double = 0.0,
    sinkP95Ms: Double = 0.0,
    sinkP99Ms: Double = 0.0)
    extends cn.xuyinyin.magic.cdc.model.CborSerializable

/** Authoritative shared-log (`L`) capacity and owner lease state per upstream capture domain. */
final case class CdcCaptureLedgerSummary(
    captureId: String,
    nextSeq: Long,
    usedBytes: Long,
    maxBytes: Long,
    ownerAttempt: Option[String],
    ownerState: Option[String],
    ownerEpoch: Option[Long],
    incarnation: Option[String] = None,
    ackCheckpointSeq: Long = 0L,
    activeSubscriptions: Int = 0)

/** Cluster-wide aggregated telemetry served by the Capture control plane (`/api/v1/cdc-cluster`). */
final case class CdcClusterSummary(
    observedAt: Long,
    captureMastersActive: Int,
    workerNodesActive: Int,
    workerActiveEntities: Int,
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
    sinkCommitCount: Long,
    totalHeapUsedBytes: Long,
    totalHeapMaxBytes: Long,
    totalCpuCores: Int,
    nodes: Vector[CdcNodeHeartbeat],
    captureLedgers: Vector[CdcCaptureLedgerSummary],
    tasksByPhase: Map[String, Long],
    captureGroupsAppendedTotal: Long = 0L,
    captureGcFreedBytesTotal: Long = 0L,
    sinkP50Ms: Double = 0.0,
    sinkP95Ms: Double = 0.0,
    sinkP99Ms: Double = 0.0,
    consumerFloors: Map[String, Long] = Map.empty)

trait CdcTaskService {
  def status: CdcPlatformStatus

  def captures(): Future[Vector[CdcCaptureView]]

  def clusterSummary(): Future[Option[CdcClusterSummary]] =
    Future.successful(None)

  def topologyJson(): Future[JsObject] =
    Future.successful(JsObject.empty)

  def configJson(): Future[JsObject] =
    Future.successful(JsObject.empty)

  def discoverTables(captureId: String, pattern: Option[String] = None): Future[Vector[CdcSourceTableInfo]] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance]

  def submitBatch(request: CdcBatchTaskRequest): Future[CdcBatchTaskResult] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def enqueueBatch(request: CdcBatchTaskRequest, idempotencyKey: String): Future[CdcTaskBatchStatus] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def getBatch(jobId: String, after: Int, limit: Int): Future[Option[CdcTaskBatchPage]] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def get(taskId: String): Future[Option[CdcTaskView]]

  def taskActorDetailJson(taskId: String): Future[JsObject] =
    Future.failed(new CdcPlatformException("NOT_FOUND"))

  def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage]

  def cancel(taskId: String): Future[CdcTaskView]

  def pause(taskId: String, reason: Option[String] = None): Future[CdcTaskView] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def resume(taskId: String): Future[CdcTaskView] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def resync(taskId: String, nextGeneration: Option[String] = None): Future[CdcTaskAcceptance] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def batchLifecycle(action: String, taskIds: Vector[String], reason: Option[String] = None): Future[JsObject] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def phaseCounts(): Future[Map[String, Long]] =
    Future.successful(Map.empty)

  def listQosPolicies(): Future[Vector[CdcQosPolicy]] =
    Future.successful(Vector.empty)

  def upsertQosPolicy(@scala.annotation.unused policy: CdcQosPolicy): Future[CdcQosPolicy] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def deleteQosPolicy(@scala.annotation.unused scope: String): Future[Boolean] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def listAutoRoutes(@scala.annotation.unused captureId: Option[String] = None): Future[Vector[CdcAutoRouteRule]] =
    Future.successful(Vector.empty)

  def upsertAutoRoute(
      @scala.annotation.unused rule: CdcAutoRouteRule,
      @scala.annotation.unused onboardExisting: Boolean = false): Future[(CdcAutoRouteRule, Vector[CdcTaskAcceptance])] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def deleteAutoRoute(@scala.annotation.unused routeId: String): Future[Boolean] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))

  def verifyTaskChecksum(@scala.annotation.unused taskId: String): Future[JsObject] =
    Future.failed(new CdcPlatformException("CDC_PLATFORM_DISABLED"))
}
final case class CdcPlatformLimits(
    snapshotSteps: Int = 2,
    tailSteps: Int = 2,
    candidatePage: Int = 32,
    maxPendingOperations: Int = 64,
    tailDelayMillis: Long = 500L,
    snapshotDelayMillis: Long = 10L) {
  require(
    snapshotSteps > 0 && tailSteps > 0 && snapshotSteps + tailSteps <= 32 && candidatePage > 0 && candidatePage <= 128 &&
      maxPendingOperations > 0 && tailDelayMillis > 0 && snapshotDelayMillis >= 0)
}
final private[cdc] case class CdcTaskRecord(
    view: CdcTaskView,
    definition: CdcTaskRequest,
    dueAt: Long,
    continuation: Option[BootstrapProgress],
    schedulable: Boolean,
    wakeSequence: Long)
private[cdc] object CdcProgressJson extends DefaultJsonProtocol {
  // spray-json's generated product formats stop at 22 fields. Preserve the original flat
  // representation, including missing optional fields in pre-resume catalog rows.
  implicit val progressFormat: RootJsonFormat[BootstrapProgress] = new RootJsonFormat[BootstrapProgress] {
    override def write(p: BootstrapProgress): JsValue = JsObject(Vector(
      "revision" -> p.revision.toJson,
      "phase" -> p.phase.toJson,
      "definition" -> p.definition.toJson,
      "executionId" -> p.executionId.toJson,
      "upper" -> p.upper.toJson,
      "planned" -> p.planned.toJson,
      "nextLower" -> p.nextLower.toJson,
      "index" -> p.index.toJson,
      "attempt" -> p.attempt.toJson,
      "window" -> p.window.toJson,
      "manifest" -> p.manifest.toJson,
      "appliedPage" -> p.appliedPage.toJson,
      "fence" -> p.fence.toJson,
      "deltaAfter" -> p.deltaAfter.toJson,
      "batchSequence" -> p.batchSequence.toJson,
      "completionRoot" -> p.completionRoot.toJson,
      "recoveryAttempts" -> p.recoveryAttempts.toJson,
      "cancelRequested" -> p.cancelRequested.toJson,
      "failure" -> p.failure.toJson,
      "recoveryPermit" -> p.recoveryPermit.toJson,
      "recoveryReceiptDigest" -> p.recoveryReceiptDigest.toJson,
      "gcCheckpoint" -> p.gcCheckpoint.toJson,
      "exhaustedPhase" -> p.exhaustedPhase.toJson).filterNot(_._2 == JsNull).toMap)

    override def read(json: JsValue): BootstrapProgress = {
      val fields = json.asJsObject.fields
      BootstrapProgress(
        revision = fields.getOrElse("revision", JsNull).convertTo[Long],
        phase = fields.getOrElse("phase", JsNull).convertTo[String],
        definition = fields.getOrElse("definition", JsNull).convertTo[String],
        executionId = fields.getOrElse("executionId", JsNull).convertTo[String],
        upper = fields.getOrElse("upper", JsNull).convertTo[Option[String]],
        planned = fields.getOrElse("planned", JsNull).convertTo[Boolean],
        nextLower = fields.getOrElse("nextLower", JsNull).convertTo[Option[String]],
        index = fields.getOrElse("index", JsNull).convertTo[Long],
        attempt = fields.getOrElse("attempt", JsNull).convertTo[Int],
        window = fields.getOrElse("window", JsNull).convertTo[Option[String]],
        manifest = fields.getOrElse("manifest", JsNull).convertTo[Option[String]],
        appliedPage = fields.getOrElse("appliedPage", JsNull).convertTo[Int],
        fence = fields.getOrElse("fence", JsNull).convertTo[Option[String]],
        deltaAfter = fields.getOrElse("deltaAfter", JsNull).convertTo[Long],
        batchSequence = fields.getOrElse("batchSequence", JsNull).convertTo[Long],
        completionRoot = fields.getOrElse("completionRoot", JsNull).convertTo[String],
        recoveryAttempts = fields.getOrElse("recoveryAttempts", JsNull).convertTo[Int],
        cancelRequested = fields.getOrElse("cancelRequested", JsNull).convertTo[Boolean],
        failure = fields.getOrElse("failure", JsNull).convertTo[Option[String]],
        recoveryPermit = fields.getOrElse("recoveryPermit", JsNull).convertTo[Option[String]],
        recoveryReceiptDigest = fields.getOrElse("recoveryReceiptDigest", JsNull).convertTo[Option[String]],
        gcCheckpoint = fields.getOrElse("gcCheckpoint", JsNull).convertTo[Option[String]],
        exhaustedPhase = fields.getOrElse("exhaustedPhase", JsNull).convertTo[Option[String]])
    }
  }

  def encode(progress: BootstrapProgress): String = progress.toJson.compactPrint

  def decode(value: String): BootstrapProgress = value.parseJson.convertTo[BootstrapProgress]
}
