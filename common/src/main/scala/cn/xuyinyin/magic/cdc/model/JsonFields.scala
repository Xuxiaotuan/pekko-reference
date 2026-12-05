package cn.xuyinyin.magic.cdc.model

import spray.json._

/**
 * Zero-allocation safe extractors over Spray-JSON `JsObject` / field maps.
 *
 * Replaces verbose `.asInstanceOf[JsString].value` / `.asInstanceOf[JsNumber].value.toLongExact`
 * chains with concise, descriptive helpers that fail with the offending field name.
 */
private[cdc] object JsonFields {

  implicit final class RichJsObject(private val obj: JsObject) extends AnyVal {
    def str(name: String): String            = obj.fields.str(name)
    def optStr(name: String): Option[String] = obj.fields.optStr(name)
    def long(name: String): Long             = obj.fields.long(name)
    def optLong(name: String): Option[Long]  = obj.fields.optLong(name)
    def int(name: String): Int               = obj.fields.int(name)
    def bool(name: String): Boolean          = obj.fields.bool(name)
    def arr(name: String): Vector[JsValue]   = obj.fields.arr(name)
    def jsObj(name: String): JsObject        = obj.fields.jsObj(name)
  }

  implicit final class RichJsFieldMap(private val fields: Map[String, JsValue]) extends AnyVal {

    private def requiredField(name: String): JsValue =
      fields.getOrElse(name, throw new IllegalArgumentException(s"missing required JSON field '$name'"))

    def str(name: String): String = requiredField(name) match {
      case JsString(v) => v
      case other =>
        throw new IllegalArgumentException(
          s"expected string for JSON field '$name', got ${other.getClass.getSimpleName}")
    }

    def optStr(name: String): Option[String] = fields.get(name) match {
      case None | Some(JsNull) => None
      case Some(JsString(v))   => Some(v)
      case Some(other) =>
        throw new IllegalArgumentException(s"expected optional string for '$name', got ${other.getClass.getSimpleName}")
    }

    def long(name: String): Long = requiredField(name) match {
      case JsNumber(v) => v.toLongExact
      case other =>
        throw new IllegalArgumentException(s"expected integral number for '$name', got ${other.getClass.getSimpleName}")
    }

    def optLong(name: String): Option[Long] = fields.get(name) match {
      case None | Some(JsNull) => None
      case Some(JsNumber(v))   => Some(v.toLongExact)
      case Some(other) =>
        throw new IllegalArgumentException(s"expected optional number for '$name', got ${other.getClass.getSimpleName}")
    }

    def int(name: String): Int = requiredField(name) match {
      case JsNumber(v) => v.toIntExact
      case other => throw new IllegalArgumentException(s"expected int for '$name', got ${other.getClass.getSimpleName}")
    }

    def bool(name: String): Boolean = requiredField(name) match {
      case JsBoolean(v) => v
      case other =>
        throw new IllegalArgumentException(s"expected boolean for '$name', got ${other.getClass.getSimpleName}")
    }

    def arr(name: String): Vector[JsValue] = requiredField(name) match {
      case JsArray(elements) => elements
      case other =>
        throw new IllegalArgumentException(s"expected array for '$name', got ${other.getClass.getSimpleName}")
    }

    def jsObj(name: String): JsObject = requiredField(name) match {
      case o: JsObject => o
      case other =>
        throw new IllegalArgumentException(s"expected object for '$name', got ${other.getClass.getSimpleName}")
    }
  }
}
