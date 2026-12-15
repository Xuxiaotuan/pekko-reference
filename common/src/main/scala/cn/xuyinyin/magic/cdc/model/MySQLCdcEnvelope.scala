package cn.xuyinyin.magic.cdc.model

import spray.json._

import scala.util.control.NonFatal

/**
 * Canonical MySQL CDC operation discriminator matching Debezium `op` codes.
 *
 * Truncate (`t`) is explicitly rejected at the row-envelope layer because table-level truncation
 * must be fenced via a `TRUNCATE` control frame in Shared Log `L` rather than an ordinary row DML.
 */
sealed trait CdcOperation { def code: String }
object CdcOperation {
  case object Read   extends CdcOperation { val code = "r" }
  case object Create extends CdcOperation { val code = "c" }
  case object Update extends CdcOperation { val code = "u" }
  case object Delete extends CdcOperation { val code = "d" }

  private[cdc] def parse(code: String): CdcOperation = code match {
    case "r"   => Read
    case "c"   => Create
    case "u"   => Update
    case "d"   => Delete
    case "t"   => MySQLCdcEnvelope.fail("truncate operation is not supported")
    case other => MySQLCdcEnvelope.fail(s"unsupported CDC operation: $other")
  }
}

/** Source binlog/snapshot coordinates attached to every normalized [[MySQLCdcEnvelope]]. */
final case class MySQLCdcSourcePosition(
    connectorId: String,
    database: String,
    table: String,
    snapshot: Boolean,
    file: Option[String],
    position: Option[Long],
    row: Option[Int],
    eventTimestampMillis: Option[Long])

/** Structured decode failure surfaced when a raw upstream record violates the CDC envelope contract. */
final case class CdcDecodeFailure(message: String)

/**
 * Storage- and transport-neutral normalized representation of a single row-level change event.
 *
 * Contract invariants:
 *   - `Read` (`r`) and `Create` (`c`) always carry `after: Some(...)`.
 *   - `Delete` (`d`) always carries `before: Some(...)`.
 *   - `Update` (`u`) always carries `after: Some(...)` (and `before` when full row image is enabled).
 *   - `canonicalJson` is encoded with lexicographically sorted keys via [[CdcFastJson]] so SHA-256
 *     group digests and idempotency receipts are byte-identical across JVMs and replays.
 */
final case class MySQLCdcEnvelope(
    version: Int,
    op: CdcOperation,
    key: JsObject,
    before: Option[JsObject],
    after: Option[JsObject],
    source: MySQLCdcSourcePosition) {
  lazy val canonicalJson: String = CdcFastJson.encodeCanonicalEnvelope(this)
}

object MySQLCdcEnvelope {
  private[cdc] val Version = 1

  def parse(json: String): Either[CdcDecodeFailure, MySQLCdcEnvelope] =
    attempt(parseJson(json))

  private[cdc] def parseFromObject(value: JsValue): Either[CdcDecodeFailure, MySQLCdcEnvelope] =
    attempt(parseRootValue(value))

  private[cdc] def attempt[A](body: => A): Either[CdcDecodeFailure, A] =
    try Right(body)
    catch {
      case error: DecodeException => Left(CdcDecodeFailure(error.getMessage))
      case NonFatal(error) =>
        Left(
          CdcDecodeFailure(s"malformed CDC value: ${Option(error.getMessage).getOrElse(error.getClass.getSimpleName)}"))
    }

  private[cdc] def requireImages(op: CdcOperation, before: Option[JsObject], after: Option[JsObject]): Unit = op match {
    case CdcOperation.Read if after.isEmpty    => fail("operation r requires after image")
    case CdcOperation.Create if after.isEmpty  => fail("operation c requires after image")
    case CdcOperation.Update if before.isEmpty => fail("operation u requires before image")
    case CdcOperation.Update if after.isEmpty  => fail("operation u requires after image")
    case CdcOperation.Delete if before.isEmpty => fail("operation d requires before image")
    case _                                     => ()
  }

  private def parseJson(json: String): MySQLCdcEnvelope =
    parseRootValue(CdcFastJson.parseJsValue(json))

  private def parseRootValue(raw: JsValue): MySQLCdcEnvelope = {
    val root = raw match {
      case v: JsObject => v
      case _           => fail("envelope must be an object")
    }
    exact(root, Set("version", "op", "key", "before", "after", "source"), "envelope")
    val version = int(root, "version", "envelope")
    if (version != Version) fail(s"unsupported CDC envelope version: $version")
    val op  = CdcOperation.parse(jsonString(root, "op", "envelope"))
    val key = jsonObject(root, "key", "envelope")
    if (key.fields.isEmpty) fail("envelope.key must contain at least one field")
    scalars(key, "envelope.key")
    key.fields.collectFirst { case (name, JsNull) => name }.foreach(name => fail(s"envelope.key.$name is required"))
    val before = optionalObject(root, "before", "envelope")
    val after  = optionalObject(root, "after", "envelope")
    before.foreach(scalars(_, "envelope.before"))
    after.foreach(scalars(_, "envelope.after"))
    requireImages(op, before, after)
    val source = jsonObject(root, "source", "envelope")
    exact(
      source,
      Set("connectorId", "database", "table", "snapshot", "file", "position", "row", "eventTimestampMillis"),
      "envelope.source")
    val result = MySQLCdcSourcePosition(
      jsonString(source, "connectorId", "envelope.source"),
      jsonString(source, "database", "envelope.source"),
      jsonString(source, "table", "envelope.source"),
      boolean(source, "snapshot", "envelope.source"),
      optionalJsonString(source, "file", "envelope.source"),
      optionalJsonLong(source, "position", "envelope.source"),
      optionalJsonInt(source, "row", "envelope.source"),
      optionalJsonLong(source, "eventTimestampMillis", "envelope.source")
    )
    MySQLCdcEnvelope(version, op, key, before, after, result)
  }

  private[cdc] def nonEmpty(value: String, path: String): String = {
    if (value == null || value.isEmpty) fail(s"$path must not be empty")
    value
  }

  private def exact(v: JsObject, expected: Set[String], path: String): Unit =
    if (v.fields.keySet != expected) fail(s"$path fields must be exactly ${expected.toVector.sorted.mkString(", ")}")

  private def jsonObject(v: JsObject, name: String, path: String): JsObject = v.fields.get(name) match {
    case Some(result: JsObject) => result
    case _                      => fail(s"$path.$name must be an object")
  }

  private def optionalObject(v: JsObject, name: String, path: String): Option[JsObject] = v.fields.get(name) match {
    case Some(JsNull)           => None
    case Some(result: JsObject) => Some(result)
    case _                      => fail(s"$path.$name must be an object or null")
  }

  private def jsonString(v: JsObject, name: String, path: String): String = v.fields.get(name) match {
    case Some(JsString(result)) => nonEmpty(result, s"$path.$name")
    case _                      => fail(s"$path.$name must be a non-empty string")
  }

  private def optionalJsonString(v: JsObject, name: String, path: String): Option[String] = v.fields.get(name) match {
    case Some(JsNull)           => None
    case Some(JsString(result)) => Some(result)
    case _                      => fail(s"$path.$name must be a string or null")
  }

  private def boolean(v: JsObject, name: String, path: String): Boolean = v.fields.get(name) match {
    case Some(JsBoolean(result)) => result
    case _                       => fail(s"$path.$name must be a boolean")
  }

  private def int(v: JsObject, name: String, path: String): Int = v.fields.get(name) match {
    case Some(JsNumber(n)) =>
      try n.toIntExact
      catch { case NonFatal(_) => fail(s"$path.$name must be an Int") }
    case _ => fail(s"$path.$name must be an Int")
  }

  private def optionalJsonLong(v: JsObject, name: String, path: String): Option[Long] = v.fields.get(name) match {
    case Some(JsNull) => None
    case Some(JsNumber(n)) =>
      try Some(n.toLongExact)
      catch { case NonFatal(_) => fail(s"$path.$name must be a Long or null") }
    case _ => fail(s"$path.$name must be a Long or null")
  }

  private def optionalJsonInt(v: JsObject, name: String, path: String): Option[Int] =
    optionalJsonLong(v, name, path).map(n =>
      try Math.toIntExact(n)
      catch { case _: ArithmeticException => fail(s"$path.$name must be an Int or null") })

  private def scalars(v: JsObject, path: String): Unit = v.fields.foreach {
    case (_, JsNull | _: JsBoolean | _: JsNumber | _: JsString) => ()
    case (name, _)                                              => fail(s"$path.$name must be a scalar JSON value")
  }

  private[cdc] def canonicalJson(value: JsValue): String = CdcFastJson.canonical(value)

  private[cdc] def fail(message: String): Nothing = throw new DecodeException(message)

  final private[cdc] class DecodeException(message: String) extends RuntimeException(message)
}
