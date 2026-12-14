package cn.xuyinyin.magic.cdc.model

import com.fasterxml.jackson.core.{JsonFactory, JsonFactoryBuilder, JsonParser, JsonToken, StreamReadFeature}
import spray.json._

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Low-allocation canonical JSON serializer, Jackson streaming parser, and `ThreadLocal` SHA-256
 * digest helper for the high-throughput Capture (`L`) and Worker (`T`) hot paths.
 *
 * Guarantees 100% byte-for-byte identical canonical JSON and SHA-256 hex digests compared to
 * `spray-json` recursive AST sorting while avoiding per-row JCA lookups, Parboiled parser stacks,
 * and intermediate `JsObject` / `Vector` allocations.
 */
object CdcFastJson {

  private val Hex = HexFormat.of()

  private val DigestLocal: ThreadLocal[MessageDigest] =
    ThreadLocal.withInitial(() => MessageDigest.getInstance("SHA-256"))

  private val BuilderLocal: ThreadLocal[java.lang.StringBuilder] =
    ThreadLocal.withInitial(() => new java.lang.StringBuilder(1024))

  private val StrictJsonFactory: JsonFactory = new JsonFactoryBuilder()
    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
    .build()

  /**
   * Computes the lowercase 64-char SHA-256 hex digest using a thread-cached `MessageDigest`.
   */
  def sha256Hex(value: String): String = {
    val md = DigestLocal.get()
    md.reset()
    Hex.formatHex(md.digest(value.getBytes(UTF_8)))
  }

  /**
   * Acquires a thread-local `StringBuilder` (shrinking oversized buffers > 256 KiB) to build
   * canonical JSON strings without temporary `String` concatenations.
   */
  private def withBuilder[A](f: java.lang.StringBuilder => A): A = {
    val sb = BuilderLocal.get()
    if (sb.capacity() > 262144) {
      val fresh = new java.lang.StringBuilder(4096)
      BuilderLocal.set(fresh)
      f(fresh)
    } else {
      sb.setLength(0)
      f(sb)
    }
  }

  /**
   * Appends a JSON-quoted string matching `spray.json.CompactPrinter` escaping rules byte-for-byte.
   */
  def appendQuoted(sb: java.lang.StringBuilder, s: String): Unit = {
    sb.append('"')
    var i   = 0
    val len = s.length
    while (i < len) {
      val c = s.charAt(i)
      (c: @scala.annotation.switch) match {
        case '"'  => sb.append("\\\"")
        case '\\' => sb.append("\\\\")
        case '\b' => sb.append("\\b")
        case '\f' => sb.append("\\f")
        case '\n' => sb.append("\\n")
        case '\r' => sb.append("\\r")
        case '\t' => sb.append("\\t")
        case _ =>
          if (c >= '\u0000' && c <= '\u001f') {
            sb.append("\\u")
            val hex = Integer.toHexString(c.toInt)
            var pad = 4 - hex.length
            while (pad > 0) {
              sb.append('0')
              pad -= 1
            }
            sb.append(hex)
          } else {
            sb.append(c)
          }
      }
      i += 1
    }
    sb.append('"')
    ()
  }

  def appendJsValueCanonical(sb: java.lang.StringBuilder, value: JsValue): Unit = value match {
    case JsNull        => sb.append("null"); ()
    case JsTrue        => sb.append("true"); ()
    case JsFalse       => sb.append("false"); ()
    case JsNumber(num) => sb.append(num.toString); ()
    case JsString(str) => appendQuoted(sb, str)
    case JsArray(values) =>
      sb.append('[')
      var i = 0
      while (i < values.length) {
        if (i > 0) sb.append(',')
        appendJsValueCanonical(sb, values(i))
        i += 1
      }
      sb.append(']')
      ()
    case JsObject(fields) =>
      appendJsObjectCanonical(sb, fields)
  }

  def appendJsObjectCanonical(sb: java.lang.StringBuilder, fields: Map[String, JsValue]): Unit = {
    sb.append('{')
    val size = fields.size
    if (size == 1) {
      val (k, v) = fields.head
      appendQuoted(sb, k)
      sb.append(':')
      appendJsValueCanonical(sb, v)
    } else if (size > 1) {
      val keys = new Array[String](size)
      var idx  = 0
      val it   = fields.keysIterator
      while (it.hasNext) {
        keys(idx) = it.next()
        idx += 1
      }
      java.util.Arrays.sort(keys.asInstanceOf[Array[AnyRef]])
      var i = 0
      while (i < size) {
        if (i > 0) sb.append(',')
        val k = keys(i)
        appendQuoted(sb, k)
        sb.append(':')
        appendJsValueCanonical(sb, fields(k))
        i += 1
      }
    }
    sb.append('}')
    ()
  }

  def canonical(value: JsValue): String =
    withBuilder { sb =>
      appendJsValueCanonical(sb, value)
      sb.toString
    }

  /**
   * Encodes `MySQLCdcEnvelope` directly into its lexicographically sorted canonical JSON form
   * (`after`, `before`, `key`, `op`, `source`, `version`) without allocating intermediate `JsObject`s.
   */
  def encodeCanonicalEnvelope(env: MySQLCdcEnvelope): String =
    withBuilder { sb =>
      appendCanonicalEnvelope(sb, env)
      sb.toString
    }

  def appendCanonicalEnvelope(sb: java.lang.StringBuilder, env: MySQLCdcEnvelope): Unit = {
    sb.append("""{"after":""")
    env.after match {
      case Some(obj) => appendJsObjectCanonical(sb, obj.fields)
      case None      => sb.append("null")
    }
    sb.append(""","before":""")
    env.before match {
      case Some(obj) => appendJsObjectCanonical(sb, obj.fields)
      case None      => sb.append("null")
    }
    sb.append(""","key":""")
    appendJsObjectCanonical(sb, env.key.fields)
    sb.append(""","op":""")
    appendQuoted(sb, env.op.code)
    val s = env.source
    sb.append(""","source":{"connectorId":""")
    appendQuoted(sb, s.connectorId)
    sb.append(""","database":""")
    appendQuoted(sb, s.database)
    sb.append(""","eventTimestampMillis":""")
    s.eventTimestampMillis match {
      case Some(ts) => sb.append(ts)
      case None     => sb.append("null")
    }
    sb.append(""","file":""")
    s.file match {
      case Some(f) => appendQuoted(sb, f)
      case None    => sb.append("null")
    }
    sb.append(""","position":""")
    s.position match {
      case Some(pos) => sb.append(pos)
      case None      => sb.append("null")
    }
    sb.append(""","row":""")
    s.row match {
      case Some(r) => sb.append(r)
      case None    => sb.append("null")
    }
    sb.append(""","snapshot":""")
    sb.append(s.snapshot)
    sb.append(""","table":""")
    appendQuoted(sb, s.table)
    sb.append("""},"version":""")
    sb.append(env.version)
    sb.append('}')
    ()
  }

  /**
   * Computes `MySQLCdcGroup.id(protocol, envelope)` without allocating intermediate `JsArray` / `JsObject`.
   */
  def computeGroupId(
      protocol: MySQLCdcGroupProtocol,
      database: String,
      table: String,
      file: String,
      position: Long,
      row: Int): String =
    withBuilder { sb =>
      // Sorted keys of protocol.json: generation, replicationId, sourceLineage, version
      sb.append("""[{"generation":""")
      appendQuoted(sb, protocol.generation)
      sb.append(""","replicationId":""")
      appendQuoted(sb, protocol.replicationId)
      sb.append(""","sourceLineage":""")
      appendQuoted(sb, protocol.sourceLineage)
      sb.append(""","version":1},""")
      appendQuoted(sb, database)
      sb.append(',')
      appendQuoted(sb, table)
      sb.append(',')
      appendQuoted(sb, file)
      sb.append(',')
      sb.append(position)
      sb.append(',')
      sb.append(row)
      sb.append(']')
      sha256Hex(sb.toString)
    }

  /**
   * Computes `MySQLCdcGroup.eventId(groupId, role)` without allocating `JsArray`.
   */
  def computeEventId(groupId: String, role: String): String =
    withBuilder { sb =>
      sb.append('[')
      appendQuoted(sb, groupId)
      sb.append(',')
      appendQuoted(sb, role)
      sb.append(']')
      sha256Hex(sb.toString)
    }

  /**
   * Computes `MySQLCaptureStore.frameDigest` without allocating `JsArray` or `Vector`.
   */
  def computeFrameDigest(
      kind: String,
      table: String,
      sub: String,
      schema: String,
      payload: String,
      point: Option[String]): String =
    withBuilder { sb =>
      sb.append('[')
      appendQuoted(sb, kind)
      sb.append(',')
      appendQuoted(sb, table)
      sb.append(',')
      appendQuoted(sb, sub)
      sb.append(',')
      appendQuoted(sb, schema)
      sb.append(',')
      appendQuoted(sb, payload)
      sb.append(',')
      appendQuoted(sb, point.getOrElse(""))
      sb.append(']')
      sha256Hex(sb.toString)
    }

  /**
   * Encodes `MySQLCdcGroup` into canonical JSON in a single pass.
   */
  def encodeCanonicalGroup(groupId: String, members: Vector[(String, MySQLCdcEnvelope)]): String = {
    // Pre-compute eventIds before entering withBuilder (since computeEventId also uses BuilderLocal)
    val eventIds = new Array[String](members.length)
    var idx      = 0
    while (idx < members.length) {
      eventIds(idx) = computeEventId(groupId, members(idx)._1)
      idx += 1
    }
    withBuilder { sb =>
      sb.append("""{"groupId":""")
      appendQuoted(sb, groupId)
      sb.append(""","members":[""")
      var i = 0
      while (i < members.length) {
        if (i > 0) sb.append(',')
        val (role, env) = members(i)
        sb.append("""{"envelope":""")
        appendCanonicalEnvelope(sb, env)
        sb.append(""","eventId":""")
        appendQuoted(sb, eventIds(i))
        sb.append(""","role":""")
        appendQuoted(sb, role)
        sb.append('}')
        i += 1
      }
      sb.append("""],"version":1}""")
      sb.toString
    }
  }

  /**
   * Computes exact UTF-8 encoded byte length of `s` without allocating a `byte[]`.
   */
  def utf8ByteLength(s: String): Long = {
    var bytes = 0L
    var i     = 0
    val len   = s.length
    while (i < len) {
      val c = s.charAt(i)
      if (c <= 0x007f) {
        bytes += 1L
        i += 1
      } else if (c <= 0x07ff) {
        bytes += 2L
        i += 1
      } else if (Character.isHighSurrogate(c) && (i + 1) < len && Character.isLowSurrogate(s.charAt(i + 1))) {
        bytes += 4L
        i += 2
      } else {
        bytes += 3L
        i += 1
      }
    }
    bytes
  }

  /**
   * Rebinds an already-canonical `MySQLCdcGroup` JSON string to `newGroupId` without re-sorting or
   * re-serializing its `MySQLCdcEnvelope` member payload on the single-member hot path.
   */
  def rebindCanonicalGroup(
      canonicalGroupJson: String,
      newGroupId: String,
      members: Vector[(String, MySQLCdcEnvelope)]): String =
    if (members.length == 1 && newGroupId.length == 64) {
      val role         = members.head._1
      val suffix       = ""","role":"""" + role + """"}],"version":1}"""
      val eventIdEnd   = canonicalGroupJson.length - suffix.length
      val eventIdStart = eventIdEnd - 64
      if (eventIdStart > 88 &&
        canonicalGroupJson.startsWith("""{"groupId":"""") &&
        canonicalGroupJson.charAt(76) == '"' &&
        canonicalGroupJson.regionMatches(eventIdStart - 12, ""","eventId":"""", 0, 12) &&
        canonicalGroupJson.endsWith(suffix)) {
        val newEventId = computeEventId(newGroupId, role)
        val sb         = new java.lang.StringBuilder(canonicalGroupJson.length)
        sb.append("""{"groupId":"""")
        sb.append(newGroupId)
        sb.append(canonicalGroupJson, 76, eventIdStart)
        sb.append(newEventId)
        sb.append(suffix)
        sb.toString
      } else encodeCanonicalGroup(newGroupId, members)
    } else encodeCanonicalGroup(newGroupId, members)

  /**
   * Parses a JSON string into a `JsValue` using Jackson's streaming pull parser (3-5x faster and
   * far fewer allocations than `spray-json`'s Parboiled1 parser, with strict duplicate-key detection).
   */
  def parseJsValue(json: String): JsValue = {
    val parser = StrictJsonFactory.createParser(json)
    try {
      val first = parser.nextToken()
      if (first == null) throw new IllegalArgumentException("Unexpected end-of-input")
      val value = readValue(parser, first)
      if (parser.nextToken() != null) {
        throw new IllegalArgumentException("Unexpected trailing JSON tokens")
      }
      value
    } finally parser.close()
  }

  private def readValue(parser: JsonParser, token: JsonToken): JsValue =
    token match {
      case JsonToken.VALUE_NULL         => JsNull
      case JsonToken.VALUE_TRUE         => JsTrue
      case JsonToken.VALUE_FALSE        => JsFalse
      case JsonToken.VALUE_STRING       => JsString(parser.getText)
      case JsonToken.VALUE_NUMBER_INT   => JsNumber(BigDecimal(parser.getText))
      case JsonToken.VALUE_NUMBER_FLOAT => JsNumber(BigDecimal(parser.getText))
      case JsonToken.START_ARRAY =>
        val buf = Vector.newBuilder[JsValue]
        var t   = parser.nextToken()
        while (t != JsonToken.END_ARRAY) {
          if (t == null) throw new IllegalArgumentException("Unclosed JSON array")
          buf += readValue(parser, t)
          t = parser.nextToken()
        }
        JsArray(buf.result())
      case JsonToken.START_OBJECT =>
        val map = Map.newBuilder[String, JsValue]
        var t   = parser.nextToken()
        while (t != JsonToken.END_OBJECT) {
          if (t != JsonToken.FIELD_NAME) throw new IllegalArgumentException("Expected JSON object field name")
          val name = parser.currentName()
          val valT = parser.nextToken()
          if (valT == null) throw new IllegalArgumentException(s"Unexpected EOF after field '$name'")
          map += (name -> readValue(parser, valT))
          t = parser.nextToken()
        }
        JsObject(map.result())
      case other =>
        throw new IllegalArgumentException(s"Unexpected JSON token: $other")
    }
}
