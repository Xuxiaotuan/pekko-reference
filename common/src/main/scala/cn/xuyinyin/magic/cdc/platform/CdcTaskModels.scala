package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.bootstrap.BootstrapProgress
import cn.xuyinyin.magic.cdc.platform.{CdcSavepointHeader, TableCheckpointRef}
import scala.concurrent.Future
import spray.json._

final class CdcPlatformException(val code: String) extends IllegalStateException(code)
final case class CdcTaskRequest(requestId: String, captureId: String, table: String, generation: String, targetTable: String) {
  def validate(): Unit = {
    def valid(value: String, pattern: String) = value != null && value.matches(pattern)
    if (!valid(requestId, "[A-Za-z0-9_-]{1,128}") || !valid(captureId, "[A-Za-z0-9_-]{1,64}") ||
      !valid(generation, "[A-Za-z0-9_-]{1,128}") || !valid(table, "[A-Za-z_][A-Za-z0-9_]{0,127}") ||
      !valid(targetTable, "[A-Za-z_][A-Za-z0-9_]{0,127}")) throw new CdcPlatformException("INVALID_DEFINITION")
  }

  def canonical: String = MySQLCdcGroup.canonical(
    JsObject(
      "version"     -> JsNumber(1),
      "requestId"   -> JsString(requestId),
      "captureId"   -> JsString(captureId),
      "table"       -> JsString(table),
      "generation"  -> JsString(generation),
      "targetTable" -> JsString(targetTable)))

  def fingerprint: String = MySQLCdcGroup.hash(canonical)

  def taskId: String      = MySQLCdcGroup.hash(captureId + "|" + requestId)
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
    cancellationEvidence: Option[String] = None)
final case class CdcTaskAcceptance(task: CdcTaskView, created: Boolean)
final case class CdcTaskPage(items: Vector[CdcTaskView], nextAfter: Option[String])
final case class CdcPlatformStatus(enabled: Boolean, ownerState: String, reason: Option[String], activeSteps: Int, maxActiveSteps: Int)
final case class CdcCaptureView(captureId: String, database: String, readiness: String, runtimeHealth: String, reason: Option[String])
trait CdcTaskService {
  def gcStatus(): Future[Vector[JsObject]] = Future.successful(Vector.empty)

  def status: CdcPlatformStatus

  def captures(): Future[Vector[CdcCaptureView]]

  def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance]

  def get(taskId: String): Future[Option[CdcTaskView]]

  def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage]

  def cancel(taskId: String): Future[CdcTaskView]

  def createSavepoint(captureId: String, savepointId: String): Future[CdcSavepointHeader] =
    Future.failed(new CdcPlatformException("SAVEPOINT_UNAVAILABLE"))

  def restoreSavepoint(savepointId: String): Future[Option[(CdcSavepointHeader, Vector[TableCheckpointRef])]] =
    Future.failed(new CdcPlatformException("SAVEPOINT_UNAVAILABLE"))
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
    grantId: Option[String],
    grantOwner: Option[String],
    dueAt: Long,
    continuation: Option[BootstrapProgress],
    workPool: String,
    schedulable: Boolean,
    wakeSequence: Long)
final private[cdc] case class CdcTaskGrant(id: String, owner: String, pool: String, task: CdcTaskRecord)
private[cdc] object CdcProgressJson extends DefaultJsonProtocol {
  implicit val progressFormat: RootJsonFormat[BootstrapProgress] = jsonFormat22(BootstrapProgress.apply)

  def encode(progress: BootstrapProgress): String                = progress.toJson.compactPrint

  def decode(value: String): BootstrapProgress                   = value.parseJson.convertTo[BootstrapProgress]
}

final case class CdcDispatchResult(frames: Int, caughtUp: Boolean)

final case class CdcKernelOutcome(
    progress: BootstrapProgress,
    releaseConfirmed: Boolean,
    didWork: Boolean,
    validationComplete: Boolean,
    nextDelayMillis: Long,
    initializationEvidence: Option[String])

final private[cdc] class CdcKernelDeferred extends IllegalStateException("bounded validation cache occupied")

trait CdcPlatformKernel {
  def gcEnabled: Boolean                                   = false

  def gcViews: Vector[spray.json.JsObject]                 = Vector.empty

  def maintainGc(owner: String, stop: () => Boolean): Unit = ()

  def start(): Unit

  def captures: Vector[CdcCaptureView]

  def run(
      task: CdcTaskRequest,
      id: String,
      cancel: Boolean,
      continuation: Option[BootstrapProgress],
      stop: () => Boolean,
      workPool: String): CdcKernelOutcome

  def runWithContinuation(
      task: CdcTaskRequest,
      id: String,
      cancel: Boolean,
      continuation: Option[BootstrapProgress],
      sameOwner: Boolean,
      stop: () => Boolean,
      workPool: String): CdcKernelOutcome = run(task, id, cancel, continuation, stop, workPool)

  def requestStop(): Unit = ()

  def closeAndVerify(): Boolean

  def admissibleTasks(pool: String): Option[Set[String]] = None

  def dispatchCaptureIds: Set[String]                    = Set.empty

  def createSavepoint(captureId: String, savepointId: String, ownerEpoch: String): CdcSavepointHeader =
    throw new CdcPlatformException("SAVEPOINT_UNAVAILABLE")

  def restoreSavepoint(savepointId: String): Option[(CdcSavepointHeader, Vector[TableCheckpointRef])] =
    throw new CdcPlatformException("SAVEPOINT_UNAVAILABLE")
}
