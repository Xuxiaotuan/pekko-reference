package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import spray.json._

/**
 * Payload of a `SUBSCRIBE_BATCH` control marker: the whole page of subscriptions, carried in one control row.
 *
 * A page occupies one control row. The reader binds its subscriptions at the transaction's END using the same
 * source point and resume cursor, so a page requires only one source insert.
 */
object BatchMarker {

  val MaxItems = 256
  // Three VARCHAR(128) fields, six bytes per JSON escape, plus object keys, separators and array brackets.
  val MaxPayloadBytes: Int = MaxItems * (3 * 128 * 6 + 64) + 2

  def validated(captureId: String, operationId: String, table: String, payload: String): Vector[(String, String, String)] = {
    require(table == "_batch", "invalid batch table")
    require(payload.length <= MaxPayloadBytes && payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MaxPayloadBytes, "subscription batch payload too large")
    val items = decode(payload)
    require(items.nonEmpty && items.size <= MaxItems, "invalid subscription batch size")
    require(items.map(_._1).distinct.size == items.size, "duplicate batch request")
    items.foreach { case (request, name, generation) =>
      require(Vector(request, name, generation).forall(s =>
        s.nonEmpty && s.length <= 128 && !s.exists(ch => ch == '|' || ch == '\n' || ch == '\r')),
        "invalid subscription batch field")
    }
    require(operationId == id(captureId, items), "batch operation mismatch")
    items
  }

  /** Stable id for one page, so a retried write is the same marker rather than a second one. */
  def id(captureId: String, items: Vector[(String, String, String)]): String = {
    check(items)
    val canonical = items.map { case (id, table, generation) => s"$id|$table|$generation" }.mkString("\n")
    MySQLCdcGroup.hash(s"batch:$captureId:$canonical")
  }

  def encode(items: Vector[(String, String, String)]): String = {
    check(items)
    JsArray(
      items.map { case (id, table, generation) =>
        JsObject(
          "id"         -> JsString(id),
          "table"      -> JsString(table),
          "generation" -> JsString(generation))
      }
    ).compactPrint
  }

  private def check(items: Vector[(String, String, String)]): Unit =
    require(items.nonEmpty && items.size <= MaxItems, "invalid subscription batch size")

  def decode(payload: String): Vector[(String, String, String)] =
    payload.parseJson match {
      case JsArray(values) =>
        values.map {
          case JsObject(fields) =>
            require(fields.keySet == Set("id", "table", "generation"), "unexpected subscription batch fields")
            val id         = fields.get("id").collect { case JsString(v) => v }.getOrElse(throw invalid("id"))
            val table      = fields.get("table").collect { case JsString(v) => v }.getOrElse(throw invalid("table"))
            val generation = fields.get("generation").collect { case JsString(v) => v }.getOrElse(throw invalid("generation"))
            (id, table, generation)
          case _ => throw invalid("item")
        }
      case _ => throw invalid("payload")
    }

  private def invalid(what: String): IllegalArgumentException =
    new IllegalArgumentException(s"invalid subscription batch payload: $what")
}
