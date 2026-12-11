package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import spray.json._

/**
 * Payload of a `SUBSCRIBE_BATCH` control marker: the whole page of subscriptions, carried in one control row.
 *
 * Why one row: the reader requires a control marker to be its own transaction with exactly one row event
 * (`event_count == 1`), and it seals each subscription's lower boundary `B` at that transaction's `END`. A multi-row
 * insert would produce several events and violate that; a single row carrying the page keeps one event, one `END`,
 * and therefore one shared `B`. The alternative - one marker per table - is what capped admission at tens per minute.
 */
object BatchMarker {

  /** Stable id for one page, so a retried write is the same marker rather than a second one. */
  def id(captureId: String, items: Vector[(String, String, String)]): String = {
    val canonical = items.map { case (id, table, generation) => s"$id|$table|$generation" }.mkString("\n")
    MySQLCdcGroup.hash(s"batch:$captureId:$canonical")
  }

  def encode(items: Vector[(String, String, String)]): String =
    JsArray(
      items.map { case (id, table, generation) =>
        JsObject(
          "id"         -> JsString(id),
          "table"      -> JsString(table),
          "generation" -> JsString(generation))
      }
    ).compactPrint

  def decode(payload: String): Vector[(String, String, String)] =
    payload.parseJson match {
      case JsArray(values) =>
        values.map {
          case JsObject(fields) =>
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
