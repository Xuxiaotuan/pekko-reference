package cn.xuyinyin.magic.cdc.model

import java.nio.charset.StandardCharsets.UTF_8
import java.util.HexFormat

import spray.json._
import java.security.MessageDigest

/** Versioned, streaming-only contract. A generation must outlive ordinary process recovery. */
final case class MySQLCdcGroupProtocol(replicationId: String, generation: String, sourceLineage: String) {
  def json: JsObject = JsObject(
    "version"       -> JsNumber(1),
    "replicationId" -> JsString(replicationId),
    "generation"    -> JsString(generation),
    "sourceLineage" -> JsString(sourceLineage))
}

object MySQLCdcGroupProtocol {
  val CursorKind = "mysql.binlog.groups.v1"

  def parse(value: JsValue): MySQLCdcGroupProtocol = {
    val f = value.asJsObject.fields
    require(
      f.keySet == Set("version", "replicationId", "generation", "sourceLineage") &&
        f("version") == JsNumber(1),
      "invalid CDC group protocol version or fields")
    def string(k: String): String = f(k) match {
      case JsString(s) if s.nonEmpty && s.length <= 255 => s
      case _ => throw new IllegalArgumentException(s"invalid CDC group protocol $k")
    }
    MySQLCdcGroupProtocol(string("replicationId"), string("generation"), string("sourceLineage"))
  }
}

/**
 * Immutable, transaction-ordered batch of CDC row envelopes with deterministic identity `I_g`.
 *
 * Why binlog `(file, pos)` alone is insufficient:
 *   - A single ROW event can carry multiple rows, PK updates split into `DELETE(old) + CREATE(new)`,
 *     and Debezium callback batch boundaries can shift across restarts.
 *   - `MySQLCdcGroup.canonical` recursively sorts JSON keys before SHA-256 hashing so replaying the
 *     same logical changes always yields the exact same `groupId` (`I_g`) and `payloadDigest`.
 */
final case class MySQLCdcGroup(groupId: String, members: Vector[(String, MySQLCdcEnvelope)]) {
  lazy val canonicalJson: String = {
    val quotedGroupId = JsString(groupId).compactPrint
    val memberJson = members.map { case (role, envelope) =>
      val eid        = MySQLCdcGroup.eventId(groupId, role)
      val quotedRole = JsString(role).compactPrint
      s"""{"envelope":${envelope.canonicalJson},"eventId":"$eid","role":$quotedRole}"""
    }
    s"""{"groupId":$quotedGroupId,"members":[${memberJson.mkString(",")}],"version":1}"""
  }
}

object MySQLCdcGroup extends DefaultJsonProtocol {
  def id(protocol: MySQLCdcGroupProtocol, e: MySQLCdcEnvelope): String = {
    require(!e.source.snapshot && e.op != CdcOperation.Read, "snapshot is not supported by CDC group protocol")
    val s = e.source
    require(
      s.file.exists(_.nonEmpty) && s.position.exists(_ >= 0) && s.row.exists(_ >= 0),
      "CDC group requires physical file/pos/row")
    hash(
      canonical(
        JsArray(
          Vector(
            protocol.json,
            JsString(s.database),
            JsString(s.table),
            JsString(s.file.get),
            JsNumber(s.position.get),
            JsNumber(s.row.get)))))
  }

  def eventId(groupId: String, role: String): String = hash(canonical(JsArray(JsString(groupId), JsString(role))))

  def parse(json: String, protocol: MySQLCdcGroupProtocol): MySQLCdcGroup = {
    val f = json.parseJson.asJsObject.fields
    require(f.keySet == Set("version", "groupId", "members") && f("version") == JsNumber(1), "invalid CDC group fields")
    val gid = f("groupId").convertTo[String]
    val members = f("members") match {
      case JsArray(values) =>
        values.map { value =>
          val m = value.asJsObject.fields
          require(m.keySet == Set("eventId", "role", "envelope"), "invalid CDC group member fields")
          val role = m("role").convertTo[String]
          val e = MySQLCdcEnvelope
            .parse(canonical(m("envelope")))
            .fold(error => throw new IllegalArgumentException(error.message), identity)
          require(id(protocol, e) == gid && m("eventId") == JsString(eventId(gid, role)), "CDC group identity mismatch")
          role -> e
        }.toVector
      case _ => throw new IllegalArgumentException("CDC group members must be an array")
    }
    members match {
      case Vector((role, e)) => require(role == "single." + e.op.code, "invalid single CDC group role")
      case Vector(("pk.d", d), ("pk.c", c)) =>
        require(
          d.op == CdcOperation.Delete && c.op == CdcOperation.Create && d.key != c.key,
          "invalid primary-key CDC group members")
        require(d.source == c.source, "primary-key CDC group source mismatch")
        val oldImage = d.before.getOrElse(throw new IllegalArgumentException("missing PK before image"))
        val newImage = c.after.getOrElse(throw new IllegalArgumentException("missing PK after image"))
        require(oldImage.fields.keySet == newImage.fields.keySet, "primary-key CDC group schema mismatch")
      case _ => throw new IllegalArgumentException("incomplete or unordered CDC group")
    }
    MySQLCdcGroup(gid, members)
  }

  def canonical(value: JsValue): String = value match {
    case JsObject(f) =>
      f.toVector
        .sortBy(_._1)
        .map { case (k, v) => JsString(k).compactPrint + ":" + canonical(v) }
        .mkString("{", ",", "}")
    case JsArray(v) => v.map(canonical).mkString("[", ",", "]")
    case v          => v.compactPrint
  }

  private val Hex = HexFormat.of()

  def hash(value: String): String = Hex.formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)))
}
