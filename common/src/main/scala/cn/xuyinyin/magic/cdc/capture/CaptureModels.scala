package cn.xuyinyin.magic.cdc.capture

import cn.xuyinyin.magic.cdc.model.{MySQLCdcEnvelope, MySQLCdcGroup}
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

  def json: String = MySQLCdcGroup.canonical(JsObject("file" -> JsString(file), "position" -> JsNumber(position), "row" -> JsNumber(row)))
}
object CapturePoint {
  def parse(s: String): CapturePoint = {
    val f = s.parseJson.asJsObject.fields
    CapturePoint(
      f("file").asInstanceOf[JsString].value,
      f("position").asInstanceOf[JsNumber].value.toLongExact,
      f("row").asInstanceOf[JsNumber].value.toIntExact)
  }

  def from(e: MySQLCdcEnvelope): CapturePoint = CapturePoint(e.source.file.get, e.source.position.get, e.source.row.get)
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

/**
 * In-memory fast-path push message sent from Capture to the sharded TableActor over Pekko Cluster.
 * `prevSubscriptionSeq` forms a per-subscription causal link so Workers detect any gap across
 * interleaved tables/ACKs and transparently fall back to durable `pekko_capture_log`.
 */
final case class PushedCaptureGroup(
    subscriptionId: String,
    table: String,
    schemaId: String,
    sequence: Long,
    prevSubscriptionSeq: Long,
    payload: String,
    prebound: Boolean = false)
    extends cn.xuyinyin.magic.cdc.model.CborSerializable

/** Phase 6: Binary Deflate-compressed batch envelope sent from Capture to TableActor over Artery TCP. */
final case class CompressedPushBatch(
    subscriptionId: String,
    compressedBytes: Array[Byte])
    extends cn.xuyinyin.magic.cdc.model.CborSerializable
