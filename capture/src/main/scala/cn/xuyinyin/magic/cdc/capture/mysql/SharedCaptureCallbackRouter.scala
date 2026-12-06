package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.{MySQLCdcGroup, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, CaptureSubscription, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.telemetry.CdcTraceContext

import org.apache.kafka.connect.data.Struct
import org.apache.kafka.connect.source.SourceRecord
import spray.json._

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/**
 * Stateful, session-scoped Debezium `SourceRecord` callback router owned by [[SharedMySQLCapture]].
 *
 * Encapsulates per-table cross-callback primary-key update assemblers (`assemblers`), in-flight
 * control-marker transactions (`markers`), staged group buffers (`stagedBuffer`), and per-subscription
 * causal sequence pointers (`lastPushedSeqBySub`) so callback routing requires only `(records, callback)`
 * rather than threading 12 mutable parameters per record.
 *
 * Protocol invariants:
 *   - **DDL & Control Flush**: Any `SchemaChangeValue`, `TransactionMetadataValue`, `pekko_capture_control`
 *     row, or `TRUNCATE` immediately flushes staged row groups into `L` and invalidates `routeCache`
 *     so schema versions and `[B, K)` / `LOW / HIGH / F` fences bind at exact binlog boundaries.
 *   - **Cross-Callback PK Update Pairing**: `MySQLCdcGroupAssembler` pairs split `DELETE(oldPk) + CREATE(newPk)`
 *     events into an atomic `pk.d + pk.c` group even when Debezium splits them across adjacent callbacks;
 *     `callback.remaining` is decremented only when the completed group is durably appended to `L`.
 *   - **Dedicated Control Transactions**: Control markers (`SUBSCRIBE / STOP / LOW / HIGH / F`) require
 *     `event_count == 1` on transaction `END`, preventing user DML from mixing with fence boundaries.
 */
final private[mysql] class SharedCaptureCallbackRouter(
    source: MySQLCdcSourceConfig,
    store: MySQLCaptureStore,
    ignoreInternalSchema: String => Boolean,
    observe: (String, JsObject) => Unit,
    onGroupsAppended: Vector[PushedCaptureGroup] => Unit) {

  import SharedCaptureCallbackRouter.{Marker, Pending}

  private val assemblers         = mutable.Map.empty[String, MySQLCdcGroupAssembler]
  private val markers            = mutable.Map.empty[String, Marker]
  private val stagedBuffer       = mutable.Map.empty[String, MySQLCdcGroup]
  private val lastPushedSeqBySub = mutable.Map.empty[String, Long]

  /** Routes an ordered Debezium callback batch into `L` and emits Artery fast-path push hints. */
  def routeCallbackBatch(records: Vector[SourceRecord], callback: Pending): Unit = {
    val stagedGroups = mutable.ArrayBuffer.empty[(MySQLCdcGroup, () => Unit)]
    val routeCache   = mutable.Map.empty[String, Vector[CaptureSubscription]]

    records.foreach { record =>
      processRecord(record, callback, stagedGroups, routeCache)
    }
    flushStagedGroups(stagedGroups, callback)
  }

  /** Closes all per-table PK assemblers and clears transient callback state during engine shutdown. */
  def closeAndClear(): Unit = {
    assemblers.values.foreach(_.close())
    assemblers.clear()
    markers.clear()
    stagedBuffer.clear()
  }

  private def flushStagedGroups(
      stagedGroups: mutable.ArrayBuffer[(MySQLCdcGroup, () => Unit)],
      callback: Pending): Unit =
    if (stagedGroups.nonEmpty) {
      val batch = stagedGroups.toVector
      stagedGroups.clear()
      val appended = store.appendBatchWithMeta(batch.map(_._1))
      val traceTp  = Some(CdcTraceContext.newTraceparent())
      val pushed   = Vector.newBuilder[PushedCaptureGroup]
      batch.zip(appended).foreach { case ((_, onCovered), (_, metaOpt)) =>
        val meta = metaOpt.getOrElse(throw new IllegalArgumentException("group lost its durable route"))
        val prev = lastPushedSeqBySub.getOrElse(meta.subscriptionId, 0L)
        lastPushedSeqBySub.update(meta.subscriptionId, meta.sequence)
        pushed += meta.copy(prevSubscriptionSeq = prev, traceparent = traceTp)
        callback.references += meta.sequence
        onCovered()
      }
      val toPush = pushed.result()
      if (toPush.nonEmpty) {
        try onGroupsAppended(toPush)
        catch { case NonFatal(_) => () }
      }
    }

  private def processRecord(
      record: SourceRecord,
      callback: Pending,
      stagedGroups: mutable.ArrayBuffer[(MySQLCdcGroup, () => Unit)],
      routeCache: mutable.Map[String, Vector[CaptureSubscription]]): Unit = {
    require(record.sourcePartition().asScala.toMap == Map("server" -> source.connectorId), "source partition changed")
    val markDone = () => {
      callback.remaining -= 1
      require(callback.remaining >= 0, "duplicate record coverage")
    }
    val structOpt = record.value() match {
      case s: Struct => Some(s)
      case null      => None
      case _         => throw new IllegalArgumentException("unsupported source record")
    }
    val schemaName = Option(record.valueSchema()).flatMap(s => Option(s.name())).getOrElse("")

    if (structOpt.isEmpty || schemaName == "io.debezium.connector.common.Heartbeat") {
      markDone()
    } else if (schemaName == "io.debezium.connector.mysql.SchemaChangeValue") {
      flushStagedGroups(stagedGroups, callback)
      routeCache.clear()
      callback.references ++= SharedCaptureCallbackRouter.rememberSchemas(
        structOpt.get,
        source.database,
        store,
        ignoreInternalSchema)
      markDone()
    } else if (schemaName == "io.debezium.connector.common.TransactionMetadataValue") {
      flushStagedGroups(stagedGroups, callback)
      routeCache.clear()
      processTransactionMetadata(record, callback, structOpt.get, markDone)
    } else {
      val value = structOpt.get
      val src   = value.getStruct("source")
      require(src.getString("db") == source.database, "unexpected captured database")
      val table = src.getString("table")
      if (table == "pekko_capture_control") {
        flushStagedGroups(stagedGroups, callback)
        routeCache.clear()
        processControlRecord(record, callback, value, markDone)
      } else if (value.getString("op") == "t") {
        flushStagedGroups(stagedGroups, callback)
        require(!store.hasActive(table), "TRUNCATE requires explicit reinitialization; capture paused")
        markDone()
      } else {
        processDataRecord(record, src, table, stagedGroups, routeCache, markDone)
      }
    }
  }

  private def processDataRecord(
      record: SourceRecord,
      src: Struct,
      table: String,
      stagedGroups: mutable.ArrayBuffer[(MySQLCdcGroup, () => Unit)],
      routeCache: mutable.Map[String, Vector[CaptureSubscription]],
      markDone: () => Unit): Unit = {
    val point         = CapturePoint(src.getString("file"), src.getInt64("pos"), src.getInt32("row"))
    val matchedRoutes = routeCache.getOrElseUpdate(table, store.routesFor(table)).filter(_.accepts(point))
    require(matchedRoutes.size <= 1, "overlapping routing intervals")

    if (matchedRoutes.isEmpty) {
      markDone()
    } else {
      val normalizedOffset = record
        .sourceOffset()
        .asScala
        .filterNot { case (k, _) => k.startsWith("transaction_data_collection_order_") }
        .toMap
        .asJava
      val normalizedRecord = new SourceRecord(
        record.sourcePartition(),
        normalizedOffset,
        record.topic(),
        record.kafkaPartition(),
        record.keySchema(),
        record.key(),
        record.valueSchema(),
        record.value(),
        record.timestamp(),
        record.headers())

      val envelope = MySQLSourceRecordDecoder
        .decode(normalizedRecord, source.connectorId)
        .fold(err => throw new IllegalArgumentException(err.message), _.get)
      val groupId = MySQLCdcGroup.id(store.protocol, envelope)

      val assembler = assemblers.getOrElseUpdate(
        table,
        new MySQLCdcGroupAssembler(
          source.copy(table = table, groupProtocol = Some(store.protocol)),
          (groups, _, _) =>
            groups.foreach { g =>
              val parsed = MySQLCdcGroup.parse(g, store.protocol)
              stagedBuffer(parsed.groupId) = parsed
            },
          _ => ()
        ))

      assembler.accept(
        Vector(normalizedRecord),
        new CdcBatchCommitHandle {
          override def markProcessedAndFinished(): Unit = {
            val group = stagedBuffer
              .remove(groupId)
              .getOrElse(throw new IllegalStateException("staged capture group missing: " + groupId))
            stagedGroups += (group -> markDone)
          }
        })
    }
  }

  private def processTransactionMetadata(
      record: SourceRecord,
      callback: Pending,
      value: Struct,
      markDone: () => Unit): Unit = {
    if (value.getString("status") == "END") {
      markers.remove(value.getString("id")).foreach { marker =>
        require(value.getInt64("event_count") == 1L, "control marker requires its own transaction")
        val isSubscriptionBarrier = marker.action == "SUBSCRIBE" || marker.action == "STOP"
        val barrierSeqOpt =
          if (isSubscriptionBarrier) {
            val sub =
              store.subscription(marker.id).getOrElse(throw new IllegalArgumentException("marker without intent"))
            require(sub.table == marker.table && sub.generation == marker.generation, "marker intent conflict")
            store.bind(marker.id, marker.point, MySQLDebeziumConnector.cursorValue(record), marker.action == "STOP")
            assemblers.remove(marker.table).foreach(_.close())
            store.barrierSequence(marker.id, marker.action == "STOP")
          } else {
            Some(store.bindFence(marker.id, marker.point, MySQLDebeziumConnector.cursorValue(record)))
          }

        barrierSeqOpt.foreach(callback.references.add)
        marker.done(barrierSeqOpt.getOrElse(0L))

        val eventName =
          if (isSubscriptionBarrier && barrierSeqOpt.isEmpty) "MARKER_IGNORED_CANCELED"
          else if (isSubscriptionBarrier) { if (marker.action == "STOP") "K_BOUND" else "B_BOUND" }
          else marker.action + "_BOUND"
        observe(eventName, JsObject("requestId" -> JsString(marker.id), "point" -> marker.point.json.parseJson))
      }
    }
    markDone()
  }

  private def processControlRecord(
      record: SourceRecord,
      callback: Pending,
      value: Struct,
      markDone: () => Unit): Unit = {
    val envelope = MySQLSourceRecordDecoder
      .decode(record, source.connectorId)
      .fold(err => throw new IllegalArgumentException(err.message), _.get)
    require(value.getString("op") == "c", "control markers are immutable inserts")

    val afterStruct = value.getStruct("after")
    val operationId = afterStruct.getString("operation_id")
    val action      = afterStruct.getString("action")
    val tableName   = afterStruct.getString("table_name")
    val generation  = afterStruct.getString("generation")
    require(Set("SUBSCRIBE", "STOP", "LOW", "HIGH", "F", "WAKE").contains(action), "unknown control action")

    if (action == "WAKE") {
      require(store.validWake(operationId, tableName, generation), "invalid wake marker")
      markDone()
    } else {
      val resolvedIntentId =
        if (action == "SUBSCRIBE" || action == "STOP") {
          store.markerIntent(operationId, tableName, generation, action == "STOP").map(_.requestId)
        } else {
          store.fenceIntent(operationId, tableName, generation).map { case (f, _) =>
            require(f.action == action, "bootstrap action changed")
            f.id
          }
        }

      resolvedIntentId match {
        case None =>
          markDone()
        case Some(intentId) =>
          val txId = value.getStruct("transaction").getString("id")
          require(!markers.contains(txId), "multiple markers in one transaction")
          markers(txId) = Marker(
            id = intentId,
            table = tableName,
            generation = generation,
            action = action,
            point = CapturePoint.from(envelope),
            done = seq => {
              if (seq > 0) callback.references += seq
              markDone()
            }
          )
      }
    }
  }
}

private[mysql] object SharedCaptureCallbackRouter {

  final case class Pending(
      id: Long,
      offset: String,
      handle: CdcBatchCommitHandle,
      var remaining: Int,
      bytes: Long,
      references: mutable.Set[Long])

  final case class Marker(
      id: String,
      table: String,
      generation: String,
      action: String,
      point: CapturePoint,
      done: Long => Unit)

  def rememberSchemas(
      ddlStruct: Struct,
      database: String,
      store: MySQLCaptureStore,
      ignoreInternalSchema: String => Boolean): Vector[Long] =
    if (ddlStruct.getString("databaseName") != database) Vector.empty
    else {
      val references = Vector.newBuilder[Long]
      ddlStruct.getArray[Struct]("tableChanges").asScala.foreach { change =>
        val rawId = change.getString("id")
        val table = rawId.split("\\.").last.replace("\"", "").replace("`", "")
        if (!ignoreInternalSchema(table)) {
          if (change.getString("type") != "DROP") {
            val schemaJson = SourceMetadataValidator.structToJson(change.getStruct("table")).compactPrint
            val schema     = store.rememberSchema(table, schemaJson)
            references += store.schemaSequence(table, schema.id)
          } else if (Option(ddlStruct.getStruct("source").get("snapshot")).forall(_.toString == "false")) {
            references += store.dropSchema(table)
          }
        }
      }
      references.result()
    }
}
