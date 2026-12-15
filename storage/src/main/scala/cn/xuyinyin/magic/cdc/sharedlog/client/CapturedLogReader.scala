package cn.xuyinyin.magic.cdc.sharedlog.client

import cn.xuyinyin.magic.cdc.model.{
  CdcCaptureCursor,
  CdcCapturedBatch,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol,
  PushedCaptureGroup
}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureSubscription, MySQLCaptureStore}

import java.util.concurrent.ConcurrentHashMap

import spray.json._

/** Bounded reads from L supporting dynamic schema evolution (`schemaId` per batch) and composite PKs. */
final class CapturedLogReader(store: MySQLCaptureStore, database: String) {
  private val kind = "mysql.capture.groups.v1"
  private val subCache =
    new ConcurrentHashMap[String, (CaptureSubscription, MySQLCdcGroupProtocol)]()
  private val identityCache = new ConcurrentHashMap[String, String]() // key: s"$id|$schemaId"

  private def cachedSub(id: String): (CaptureSubscription, MySQLCdcGroupProtocol) =
    subCache.computeIfAbsent(
      id,
      _ => {
        val sub = store.subscription(id).getOrElse(throw new IllegalArgumentException("unknown capture subscription"))
        require(sub.b.nonEmpty, "subscription not capture-ready")
        val protocol = MySQLCdcGroupProtocol(id, sub.generation, store.lineage)
        (sub, protocol)
      })

  private def identityForSchema(id: String, sub: CaptureSubscription, schemaId: String): String =
    identityCache.computeIfAbsent(
      s"$id|$schemaId",
      _ => {
        val schema = store.schemaVersion(sub.table, schemaId)
        val f      = schema.definition.parseJson.asJsObject.fields
        val pk     = f("primaryKeyColumnNames").asInstanceOf[JsArray].elements
        require(pk.nonEmpty, "at least one primary key required")
        val columns = JsArray(
          f("columns")
            .asInstanceOf[JsArray]
            .elements
            .map(c =>
              JsObject(c.asJsObject.fields.filter { case (k, _) => Set("name", "jdbcType", "typeName").contains(k) })))
        val baseFields = Map[String, JsValue](
          "version"           -> JsNumber(2),
          "connectorId"       -> JsString(store.captureId),
          "database"          -> JsString(database),
          "table"             -> JsString(sub.table),
          "primaryKey"        -> pk.head,
          "columns"           -> columns,
          "schemaFingerprint" -> JsString(schemaId),
          "groupProtocol"     -> MySQLCdcGroupProtocol(id, sub.generation, store.lineage).json)
        val allFields = if (pk.size > 1) baseFields + ("primaryKeys" -> JsArray(pk)) else baseFields
        MySQLCdcGroup.canonical(JsObject(allFields))
      })

  /** Builds a CdcCapturedBatch directly from cluster-pushed groups without querying pekko_capture_log. */
  def batchFromPushed(
      id: String,
      pushed: Vector[PushedCaptureGroup],
      sourceNodeId: String,
      executionId: String,
      sequence: Long): CdcCapturedBatch = {
    require(pushed.nonEmpty, "pushed batch must be non-empty")
    require(pushed.iterator.zip(pushed.iterator.drop(1)).forall { case (a, b) => a.sequence < b.sequence },
      "pushed groups out of order")
    val (sub, protocol) = cachedSub(id)
    val batchSchemaId   = pushed.head.schemaId
    require(pushed.forall(_.schemaId == batchSchemaId), "mixed-schema pushed batch must be split at schema boundary")
    val idJson      = identityForSchema(id, sub, batchSchemaId)
    val allPrebound = pushed.forall(_.prebound)
    val (groups, parsedOpt) =
      if (allPrebound) {
        (pushed.map(_.payload), None)
      } else {
        val groupObjs = pushed.map { p =>
          if (p.prebound) MySQLCdcGroup.parse(p.payload, protocol)
          else {
            val parsed = MySQLCdcGroup.parse(p.payload, store.protocol)
            MySQLCdcGroup(MySQLCdcGroup.id(protocol, parsed.members.head._2), parsed.members)
          }
        }
        (groupObjs.map(_.canonicalJson), Some(groupObjs))
      }
    val cursor = CdcCaptureCursor(
      kind,
      MySQLCdcGroup.canonical(
        JsObject(
          "version"        -> JsNumber(1),
          "captureId"      -> JsString(store.captureId),
          "subscriptionId" -> JsString(id),
          "firstSequence"  -> JsNumber(pushed.head.sequence),
          "sequence"       -> JsNumber(pushed.last.sequence))),
      idJson)
    val part    = s"mysql-cdc:${store.captureId}"
    val batchId = MySQLCdcGroup.hash(s"$executionId|$sourceNodeId|$part|$sequence")
    val out = CdcCapturedBatch(sourceNodeId, part, sequence, batchId, cursor, groups)
    if (allPrebound) out.withCanonicalRowsHint()
    parsedOpt.fold(out)(out.withParsedGroups(protocol, _))
  }

  def identity(id: String): String = {
    val (sub, _)        = cachedSub(id)
    val currentSchemaId = store.schema(sub.table).map(_.id).getOrElse(sub.schemaId)
    identityForSchema(id, sub, currentSchemaId)
  }

  def resumePosition(id: String, cursor: CdcCaptureCursor): Long = {
    val (sub, _) = cachedSub(id)
    val cursorSchemaId = cursor.upperBound.parseJson.asJsObject.fields
      .get("schemaFingerprint")
      .collect { case JsString(s) => s }
      .getOrElse(sub.schemaId)
    require(
      cursor.kind == kind && cursor.upperBound == identityForSchema(id, sub, cursorSchemaId),
      "capture checkpoint identity mismatch")
    val f = cursor.value.parseJson.asJsObject.fields
    require(
      f("captureId") == JsString(store.captureId) && f("subscriptionId") == JsString(id) && f("version") == JsNumber(1),
      "capture cursor namespace mismatch")
    val n = f("sequence").asInstanceOf[JsNumber].value.toLongExact
    require(n > 0)
    store.validatePosition(id, n)
    n
  }

  def readBatch(
      id: String,
      after: Long,
      limit: Int,
      sourceNodeId: String,
      executionId: String,
      sequence: Long,
      consumer: Option[String] = None): Option[CdcCapturedBatch] = {
    val (sub, protocol) = cachedSub(id)
    val allEntries = consumer.map(store.readForConsumer(id, after, limit, _)).getOrElse(store.read(id, after, limit))
    if (allEntries.isEmpty) None
    else {
      // Split cleanly at schema boundaries so OnlineDdlTableGraphEvolver evolves target DDL right before the new-schema batch!
      val batchSchemaId = allEntries.head.schemaId
      val entries       = allEntries.takeWhile(_.schemaId == batchSchemaId)
      val idJson = identityForSchema(id, sub, batchSchemaId)
      val groupObjs = entries.map { r =>
        MySQLCdcGroup(MySQLCdcGroup.id(protocol, r.group.members.head._2), r.group.members)
      }
      val groups = groupObjs.map(_.canonicalJson)
      val cursor = CdcCaptureCursor(
        kind,
        MySQLCdcGroup.canonical(
          JsObject(
            "version"        -> JsNumber(1),
            "captureId"      -> JsString(store.captureId),
            "subscriptionId" -> JsString(id),
            "firstSequence"  -> JsNumber(entries.head.sequence),
            "sequence"       -> JsNumber(entries.last.sequence))),
        idJson)
      val part    = s"mysql-cdc:${store.captureId}"
      val batchId = MySQLCdcGroup.hash(s"$executionId|$sourceNodeId|$part|$sequence")
      Some(CdcCapturedBatch(sourceNodeId, part, sequence, batchId, cursor, groups).withParsedGroups(protocol, groupObjs))
    }
  }
}
