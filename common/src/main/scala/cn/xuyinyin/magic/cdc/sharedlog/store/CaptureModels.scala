package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.model.{MySQLCdcEnvelope, MySQLCdcGroup}
import cn.xuyinyin.magic.cdc.model.JsonFields._

import spray.json._

/** Source occurrence, not the opaque SDK resume offset or a Journal cursor. */
final case class CapturePoint(file: String, position: Long, row: Int) {
  require(file.matches(".+\\.[0-9]+") && position >= 0 && row >= 0, "invalid source occurrence")

  def after(other: CapturePoint): Boolean = {
    val a = file.lastIndexOf('.')
    val b = other.file.lastIndexOf('.')
    require(file.take(a) == other.file.take(b), "incomparable binlog namespaces")
    val f = BigInt(file.drop(a + 1)).compare(BigInt(other.file.drop(b + 1)))
    f > 0 || (f == 0 && (position > other.position || (position == other.position && row > other.row)))
  }

  def json: String = MySQLCdcGroup.canonical(
    JsObject("file" -> JsString(file), "position" -> JsNumber(position), "row" -> JsNumber(row)))
}
object CapturePoint {
  def parse(s: String): CapturePoint = {
    val obj = s.parseJson.asJsObject
    CapturePoint(obj.str("file"), obj.long("position"), obj.int("row"))
  }

  def from(e: MySQLCdcEnvelope): CapturePoint =
    CapturePoint(e.source.file.get, e.source.position.get, e.source.row.get)
}
final case class CaptureSubscription(
    requestId: String,
    table: String,
    generation: String,
    status: String,
    schemaId: String,
    b: Option[CapturePoint],
    k: Option[CapturePoint],
    bSequence: Option[Long]) {
  def accepts(p: CapturePoint): Boolean = b.exists(p.after) && k.forall(end => !p.after(end))
  // Capturing changes is deliberately not evidence of a completed target initialization.
  def initialized: Boolean = false
}
final case class CaptureSchema(table: String, id: String, definition: String)
final case class CaptureLogEntry(sequence: Long, subscriptionId: String, schemaId: String, group: MySQLCdcGroup)

/** Independent initialization marker; sequence is not a GROUP cursor. */
final case class CaptureFence(
    id: String,
    subscriptionId: String,
    action: String,
    context: String,
    point: Option[CapturePoint],
    sequence: Option[Long],
    covered: Boolean,
    obsolete: Boolean = false)

final class AdmissionRejected(val requestId: String, cause: IllegalArgumentException)
    extends IllegalArgumentException(cause.getMessage, cause)

final class CaptureAdmissionException(val code: String, cause: Throwable = null)
    extends IllegalStateException(code, cause)

final case class CaptureStartupEvidence(
    runtimeAttemptId: String,
    phase: String,
    reasonCode: Option[String],
    loadedCheckpoint: String,
    snapshot: String,
    currentCheckpoint: String,
    ackFloor: Long,
    durableAck: Long,
    confirmedAck: Long)

final case class CaptureReleaseEvidence(
    runtimeAttemptId: String,
    operationId: String,
    acceptingCommands: Boolean,
    localTermination: String,
    serverRelease: String,
    ownerReleased: Boolean,
    reusable: Boolean,
    reasonCode: Option[String],
    observedAt: Long)
