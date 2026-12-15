package cn.xuyinyin.magic.cdc.model

import spray.json._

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
  @transient @volatile private var cachedCanonical: String = _

  private[cdc] def seedCanonicalJson(canonical: String): MySQLCdcGroup = {
    if (canonical != null && canonical.nonEmpty) cachedCanonical = canonical
    this
  }

  def canonicalJson: String = {
    val c = cachedCanonical
    if (c ne null) c
    else {
      val computed = CdcFastJson.encodeCanonicalGroup(groupId, members)
      cachedCanonical = computed
      computed
    }
  }
}

object MySQLCdcGroup extends DefaultJsonProtocol {
  def id(protocol: MySQLCdcGroupProtocol, e: MySQLCdcEnvelope): String = {
    require(!e.source.snapshot && e.op != CdcOperation.Read, "snapshot is not supported by CDC group protocol")
    val s = e.source
    require(
      s.file.exists(_.nonEmpty) && s.position.exists(_ >= 0) && s.row.exists(_ >= 0),
      "CDC group requires physical file/pos/row")
    CdcFastJson.computeGroupId(protocol, s.database, s.table, s.file.get, s.position.get, s.row.get)
  }

  def eventId(groupId: String, role: String): String = CdcFastJson.computeEventId(groupId, role)

  /**
   * Validates an already-decoded `MySQLCdcGroup` in memory without serializing and re-parsing JSON.
   */
  def validateInMemory(group: MySQLCdcGroup, protocol: MySQLCdcGroupProtocol): Unit = {
    group.members.foreach { case (_, e) =>
      MySQLCdcEnvelope.requireImages(e.op, e.before, e.after)
      require(id(protocol, e) == group.groupId, "CDC group identity mismatch")
    }
    validateMemberTopology(group.members)
  }

  private def validateMemberTopology(members: Vector[(String, MySQLCdcEnvelope)]): Unit =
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

  def parse(json: String, protocol: MySQLCdcGroupProtocol): MySQLCdcGroup = {
    val f = CdcFastJson.parseJsValue(json).asJsObject.fields
    require(f.keySet == Set("version", "groupId", "members") && f("version") == JsNumber(1), "invalid CDC group fields")
    val gid = f("groupId").convertTo[String]
    val members = f("members") match {
      case JsArray(values) =>
        values.map { value =>
          val m = value.asJsObject.fields
          require(m.keySet == Set("eventId", "role", "envelope"), "invalid CDC group member fields")
          val role = m("role").convertTo[String]
          val e = MySQLCdcEnvelope
            .parseFromObject(m("envelope"))
            .fold(error => throw new IllegalArgumentException(error.message), identity)
          require(id(protocol, e) == gid && m("eventId") == JsString(eventId(gid, role)), "CDC group identity mismatch")
          role -> e
        }.toVector
      case _ => throw new IllegalArgumentException("CDC group members must be an array")
    }
    validateMemberTopology(members)
    MySQLCdcGroup(gid, members)
  }

  def parsePreboundCanonical(json: String, protocol: MySQLCdcGroupProtocol): MySQLCdcGroup =
    parse(json, protocol).seedCanonicalJson(json)

  def canonical(value: JsValue): String = CdcFastJson.canonical(value)

  def hash(value: String): String = CdcFastJson.sha256Hex(value)
}
