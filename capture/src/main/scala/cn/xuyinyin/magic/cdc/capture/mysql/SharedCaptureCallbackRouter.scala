package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.{CdcMetrics, MySQLCdcGroup, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.telemetry.WormholeHeartbeatDatamarker
import cn.xuyinyin.magic.cdc.sharedlog.store.{
  BatchMarker,
  CaptureFence,
  CapturePoint,
  CaptureSubscription,
  FenceBatchMarker,
  MySQLCaptureStore
}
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
 *   - **Control Transactions**: Markers are queued by transaction id and bound only on their matching `END`.
 */
final private[mysql] class SharedCaptureCallbackRouter(
    source: MySQLCdcSourceConfig,
    store: MySQLCaptureStore,
    ignoreInternalSchema: String => Boolean,
    observe: (String, JsObject) => Unit,
    onGroupsAppended: Vector[PushedCaptureGroup] => Unit,
    onSubscriptionDecodeError: Option[(String, String, String) => Unit] = None,
    onSchemaDiscovered: (String, String) => Unit = (_, _) => (),
    onBound: (String, Long) => Unit = (_, _) => ()) {

  import SharedCaptureCallbackRouter.{Marker, Pending, StagedGroup}

  private val assemblers         = mutable.Map.empty[String, MySQLCdcGroupAssembler]
  private val markers            = mutable.Map.empty[String, mutable.ArrayBuffer[Marker]]
  private val stagedGroups       = mutable.LinkedHashMap.empty[String, StagedGroup]
  private val lastPushedSeqBySub = mutable.Map.empty[String, Long]
  private val quarantinedSubs    = mutable.Set.empty[String]

  /**
   * Routes an ordered Debezium callback batch into `L` and emits Artery fast-path push hints.
   *
   * When `singleCallbackCover` (`Some((beforeCover, onCovered))`) is supplied for the sole queued
   * callback and the trailing staged groups satisfy all remaining record coverage (`callback.remaining`),
   * fuses the `GROUP` append and covering cryptographic `ACK` into a single `state-mysql` transaction.
   */
  def routeCallbackBatch(
      records: Vector[SourceRecord],
      callback: Pending,
      singleCallbackCover: Option[(() => Unit, Long => Unit)] = None): Unit = {
    val routeCache = mutable.Map.empty[String, Vector[CaptureSubscription]]

    records.foreach { record =>
      processRecord(record, callback, routeCache)
    }
    flushFinalStagedGroups(callback, singleCallbackCover)
  }

  /** Closes all per-table PK assemblers and clears transient callback state during engine shutdown. */
  def closeAndClear(): Unit = {
    assemblers.values.foreach(_.close())
    assemblers.clear()
    markers.clear()
    stagedGroups.clear()
  }

  private def flushFinalStagedGroups(
      callback: Pending,
      singleCallbackCover: Option[(() => Unit, Long => Unit)]): Unit =
    if (stagedGroups.nonEmpty) {
      val stagedHookCount = stagedGroups.valuesIterator.map(_.onDurable.size).sum
      singleCallbackCover match {
        case Some((beforeCover, onCovered)) if stagedHookCount > 0 && callback.remaining == stagedHookCount =>
          beforeCover()
          val batch = stagedGroups.values.toVector
          stagedGroups.clear()
          val (appended, ackSeq) = store.appendBatchAndCover(
            batch.map(_.group),
            callback.offset,
            callback.references.toVector,
            alreadyValidated = true,
            requireAllRouted = true)
          emitAppendedGroups(batch, appended)
          require(callback.remaining == 0, "fused callback coverage incomplete")
          onCovered(ackSeq)
        case _ =>
          flushStagedGroups()
      }
    }

  private def flushStagedGroups(): Unit =
    if (stagedGroups.nonEmpty) {
      val batch = stagedGroups.values.toVector
      stagedGroups.clear()
      val appended = store.appendBatchWithMeta(batch.map(_.group), alreadyValidated = true)
      emitAppendedGroups(batch, appended)
    }

  private def emitAppendedGroups(
      batch: Vector[StagedGroup],
      appended: Vector[(String, Option[PushedCaptureGroup])]): Unit = {
    val traceTp = Some(CdcTraceContext.newTraceparent())
    val pushed  = Vector.newBuilder[PushedCaptureGroup]
    batch.zip(appended).foreach { case (staged, (_, metaOpt)) =>
      val meta = metaOpt.getOrElse(throw new IllegalArgumentException("group lost its durable route"))
      val prev =
        if (meta.prevSubscriptionSeq > 0L) meta.prevSubscriptionSeq
        else lastPushedSeqBySub.getOrElse(meta.subscriptionId, 0L)
      lastPushedSeqBySub.update(meta.subscriptionId, meta.sequence)
      pushed += meta.copy(prevSubscriptionSeq = prev, traceparent = traceTp)
      staged.onDurable.foreach(hook => hook(meta.sequence))
    }
    val toPush = pushed.result()
    if (toPush.nonEmpty) {
      try onGroupsAppended(toPush)
      catch { case NonFatal(_) => () } // swallowed: push hint; the reader falls back to polling L when a push is missed
    }
  }

  private def processRecord(
      record: SourceRecord,
      callback: Pending,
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
      flushStagedGroups()
      routeCache.clear()
      val (refs, droppedTables) = SharedCaptureCallbackRouter.rememberSchemasWithDrops(
        structOpt.get,
        source.database,
        store,
        ignoreInternalSchema,
        scala.util.Try(MySQLDebeziumConnector.cursorValue(record)).toOption.getOrElse(""),
        onSchemaDiscovered
      )
      droppedTables.foreach(t => assemblers.remove(t).foreach(_.close()))
      callback.references ++= refs
      markDone()
    } else if (schemaName == "io.debezium.connector.common.TransactionMetadataValue") {
      val meta = structOpt.get
      if (meta.getString("status") == "END" && markers.contains(meta.getString("id"))) {
        flushStagedGroups()
        routeCache.clear()
      }
      processTransactionMetadata(record, callback, meta, markDone)
    } else {
      val value = structOpt.get
      val src   = value.getStruct("source")
      require(src.getString("db") == source.database, "unexpected captured database")
      val table = src.getString("table")
      if (table == "pekko_capture_control") {
        flushStagedGroups()
        routeCache.clear()
        processControlRecord(record, callback, value, markDone)
      } else if (value.getString("op") == "t") {
        flushStagedGroups()
        routeCache.clear()
        assemblers.remove(table).foreach(_.close())
        val point  = CapturePoint(src.getString("file"), src.getInt64("pos"), src.getInt32("row"))
        val resume = MySQLDebeziumConnector.cursorValue(record)
        val seq    = store.truncateTable(table, point, resume)
        if (seq > 0L) callback.references += seq
        markDone()
      } else {
        processDataRecord(record, callback, src, table, routeCache, markDone)
      }
    }
  }

  private def processDataRecord(
      record: SourceRecord,
      callback: Pending,
      src: Struct,
      table: String,
      routeCache: mutable.Map[String, Vector[CaptureSubscription]],
      markDone: () => Unit): Unit = {
    val point         = CapturePoint(src.getString("file"), src.getInt64("pos"), src.getInt32("row"))
    val matchedRoutes = routeCache.getOrElseUpdate(table, store.routesFor(table)).filter(_.accepts(point))
    require(matchedRoutes.size <= 1, "overlapping routing intervals")

    if (matchedRoutes.isEmpty || matchedRoutes.forall(s => quarantinedSubs.contains(s.requestId))) {
      markDone()
    } else {
      val targetSub = matchedRoutes.head
      val hasPkMigrationHeader =
        record.headers() != null &&
          (record.headers().lastWithName("__debezium.newkey") != null ||
            record.headers().lastWithName("__debezium.oldkey") != null)
      val pendingPkHalf = assemblers.get(table).exists(_.hasPendingDelete)

      MySQLSourceRecordDecoder.decode(record, source.connectorId) match {
        case Left(err) if onSubscriptionDecodeError.isDefined =>
          quarantinedSubs += targetSub.requestId
          assemblers.remove(table).foreach(_.close())
          routeCache.remove(table)
          try onSubscriptionDecodeError.get(targetSub.requestId, table, err.message)
          catch { case NonFatal(_) => () } // swallowed: quarantine notification; the subscription is already marked quarantined in durable state
          markDone()
        case Left(err) =>
          throw new IllegalArgumentException(err.message)
        case Right(None) =>
          markDone()
        case Right(Some(envelope)) =>
          val groupId = MySQLCdcGroup.id(store.protocol, envelope)
          val onGroupDurable: Long => Unit = { seq =>
            callback.references += seq
            markDone()
          }

          if (!hasPkMigrationHeader && !pendingPkHalf) {
            val singleGroup = MySQLCdcGroup(groupId, Vector(("single." + envelope.op.code) -> envelope))
            val staged      = stagedGroups.getOrElseUpdate(groupId, StagedGroup(singleGroup, mutable.ArrayBuffer.empty))
            staged.onDurable += onGroupDurable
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
            val assembler = assemblers.getOrElseUpdate(
              table,
              new MySQLCdcGroupAssembler(
                source.copy(table = table, groupProtocol = Some(store.protocol)),
                (groups, _, _) =>
                  groups.foreach { g =>
                    val parsed = MySQLCdcGroup.parse(g, store.protocol)
                    stagedGroups.put(parsed.groupId, StagedGroup(parsed, mutable.ArrayBuffer.empty))
                  },
                _ => ()
              ))

            assembler.accept(
              Vector(normalizedRecord),
              new CdcBatchCommitHandle {
                override def markProcessedAndFinished(): Unit = {
                  val staged = stagedGroups.getOrElse(
                    groupId,
                    throw new IllegalStateException("staged capture group missing: " + groupId))
                  staged.onDurable += onGroupDurable
                }
              })
          }
      }
    }
  }

  private def processTransactionMetadata(
      record: SourceRecord,
      callback: Pending,
      value: Struct,
      markDone: () => Unit): Unit = {
    if (value.getString("status") == "END") {
      markers.remove(value.getString("id")).foreach { pending =>
        // A source transaction may legitimately contain more than one control insert - a writer that batches them, or a
        // manual repair. Refusing that used to be fatal for the whole capture (one shared binlog connection serves
        // every table), and a replayed transaction could take the engine down permanently. Each marker still seals its
        // own boundary at this transaction's END.
        pending.foreach { marker =>
          if (marker.action == "SUBSCRIBE_BATCH") {
            val bound = SharedCaptureCallbackRouter.finishBatch(
              marker,
              MySQLDebeziumConnector.cursorValue(record),
              callback.references,
              store.subscriptionsById,
              rows => store.bindBatch(rows),
              onBound)
            marker.items.foreach { case (_, table, _) => assemblers.remove(table).foreach(_.close()) }
            bound.foreach { case (id, sequence) =>
              observe(
                if (sequence.isDefined) "B_BOUND" else "MARKER_IGNORED_CANCELED",
                JsObject("requestId" -> JsString(id), "point" -> marker.point.json.parseJson))
            }
          } else if (marker.action == "F_BATCH") {
            val boundFences = SharedCaptureCallbackRouter.finishFenceBatch(
              marker,
              MySQLDebeziumConnector.cursorValue(record),
              callback.references,
              store.fencesById,
              (ids, pt, cur) => store.bindFenceBatch(ids, pt, cur))
            boundFences.foreach { case (fid, _) =>
              observe("F_BOUND", JsObject("requestId" -> JsString(fid), "point" -> marker.point.json.parseJson))
            }
          } else {
            val isSubscriptionBarrier = marker.action == "SUBSCRIBE" || marker.action == "STOP"
            val barrierSeqOpt =
              if (isSubscriptionBarrier) {
                val sub =
                  store.subscription(marker.id).getOrElse(throw new IllegalArgumentException("marker without intent"))
                require(sub.table == marker.table && sub.generation == marker.generation, "marker intent conflict")
                // A single marker anomaly must never escalate into a capture-wide fatal exit: the shared
                // binlog connection serves every table on this instance.
                try store.bind(marker.id, marker.point, MySQLDebeziumConnector.cursorValue(record), marker.action == "STOP")
                catch {
                  case e: IllegalArgumentException if Option(e.getMessage).exists(_.contains("barrier changed")) =>
                    observe(
                      "MARKER_REPLAY_IGNORED",
                      JsObject("requestId" -> JsString(marker.id), "detail" -> JsString(e.getMessage)))
                }
                assemblers.remove(marker.table).foreach(_.close())
                store.barrierSequence(marker.id, marker.action == "STOP")
              } else {
                Some(store.bindFence(marker.id, marker.point, MySQLDebeziumConnector.cursorValue(record)))
              }

            barrierSeqOpt.foreach(callback.references.add)
            marker.done(barrierSeqOpt.getOrElse(0L))

            if (marker.action == "SUBSCRIBE")
              barrierSeqOpt.foreach(seq => SharedCaptureCallbackRouter.notifyBound(marker.id, seq, onBound))
            val eventName =
              if (isSubscriptionBarrier && barrierSeqOpt.isEmpty) "MARKER_IGNORED_CANCELED"
              else if (isSubscriptionBarrier) { if (marker.action == "STOP") "K_BOUND" else "B_BOUND" }
              else marker.action + "_BOUND"
            observe(eventName, JsObject("requestId" -> JsString(marker.id), "point" -> marker.point.json.parseJson))
          }
        }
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
    require(
      Set("SUBSCRIBE", "SUBSCRIBE_BATCH", "F_BATCH", "STOP", "LOW", "HIGH", "F", "WAKE", "HEARTBEAT", "V_BEGIN", "V_END")
        .contains(action),
      "unknown control action")

    if (action == "WAKE") {
      require(store.validWake(operationId, tableName, generation), "invalid wake marker")
      markDone()
    } else if (action == "SUBSCRIBE_BATCH") {
      // One control row, one transaction, one `B` for every subscription in the page. Each item is validated against
      // its anchor row here, so the END handler can bind them together without a second lookup per table.
      val items = SharedCaptureCallbackRouter.readBatch(
        store.captureId, operationId, tableName, generation, store.subscriptionsById)
      val txId = value.getStruct("transaction").getString("id")
      markers.getOrElseUpdate(txId, mutable.ArrayBuffer.empty) += Marker(
        id = operationId,
        table = tableName,
        generation = generation,
        action = action,
        point = CapturePoint.from(envelope),
        done = seq => {
          if (seq > 0) callback.references += seq
          markDone()
        },
        items = items,
        rowReferences = callback.references
      )
    } else if (action == "F_BATCH") {
      val fenceItems = SharedCaptureCallbackRouter.readFenceBatch(
        store.captureId,
        operationId,
        tableName,
        generation,
        store.fencesById)
      val txId = value.getStruct("transaction").getString("id")
      markers.getOrElseUpdate(txId, mutable.ArrayBuffer.empty) += Marker(
        id = operationId,
        table = tableName,
        generation = generation,
        action = action,
        point = CapturePoint.from(envelope),
        done = seq => {
          if (seq > 0) callback.references += seq
          markDone()
        },
        fenceItems = fenceItems,
        rowReferences = callback.references
      )
    } else if (action == "HEARTBEAT") {
      val decoded = WormholeHeartbeatDatamarker
        .decodeEpochMs(operationId, tableName, generation)
        .getOrElse(throw new IllegalArgumentException("invalid heartbeat datamarker"))
      CdcMetrics.recordFreshnessWatermark(decoded._1, decoded._2)
      observe("HEARTBEAT_DATAMARKER", JsObject("captureId" -> JsString(decoded._1), "sourceEpochMs" -> JsNumber(decoded._2)))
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
          markers.getOrElseUpdate(txId, mutable.ArrayBuffer.empty) += Marker(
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

  final case class StagedGroup(
      group: MySQLCdcGroup,
      onDurable: mutable.ArrayBuffer[Long => Unit])

  final case class Marker(
      id: String,
      table: String,
      generation: String,
      action: String,
      point: CapturePoint,
      done: Long => Unit,
      items: Vector[(String, String, String)] = Vector.empty,
      rowReferences: mutable.Set[Long] = mutable.Set.empty[Long],
      fenceItems: Vector[FenceBatchMarker.Item] = Vector.empty)

  def readFenceBatch(
      captureId: String,
      operationId: String,
      tableName: String,
      payload: String,
      lookup: Vector[String] => Map[String, (CaptureFence, CaptureSubscription)]): Vector[FenceBatchMarker.Item] = {
    val items   = FenceBatchMarker.validated(captureId, operationId, tableName, payload)
    val found   = lookup(items.map(_.fenceId))
    items.foreach { item =>
      val (fence, sub) = found.getOrElse(item.fenceId, throw new IllegalArgumentException("fence batch without intent"))
      require(
        fence.action == "F" &&
          fence.subscriptionId == item.subscriptionId &&
          sub.requestId == item.subscriptionId &&
          sub.table == item.table &&
          sub.generation == item.generation,
        "fence batch intent conflict")
    }
    items
  }

  def finishFenceBatch(
      marker: Marker,
      cursor: String,
      endReferences: mutable.Set[Long],
      lookup: Vector[String] => Map[String, (CaptureFence, CaptureSubscription)],
      bind: (Vector[String], CapturePoint, String) => Vector[(String, Long)]): Vector[(String, Long)] = {
    val found = lookup(marker.fenceItems.map(_.fenceId))
    marker.fenceItems.foreach { item =>
      val (fence, sub) = found.getOrElse(item.fenceId, throw new IllegalArgumentException("fence batch without intent"))
      require(
        fence.action == "F" &&
          fence.subscriptionId == item.subscriptionId &&
          sub.requestId == item.subscriptionId &&
          sub.table == item.table &&
          sub.generation == item.generation,
        "fence batch intent conflict")
    }
    val bound     = bind(marker.fenceItems.map(_.fenceId), marker.point, cursor)
    val sequences = bound.map(_._2)
    marker.rowReferences ++= sequences
    endReferences ++= sequences
    marker.done(0L)
    bound
  }

  def readBatch(
      captureId: String,
      operationId: String,
      tableName: String,
      payload: String,
      lookup: Vector[String] => Map[String, CaptureSubscription]): Vector[(String, String, String)] = {
    val items = BatchMarker.validated(captureId, operationId, tableName, payload)
    val intents = lookup(items.map(_._1))
    items.foreach { case (id, table, gen) =>
      val intent = intents.getOrElse(id, throw new IllegalArgumentException("marker without intent"))
      require(intent.requestId == id && intent.table == table && intent.generation == gen, "marker intent conflict")
    }
    items
  }

  private def notifyBound(id: String, seq: Long, onBound: (String, Long) => Unit): Unit =
    try onBound(id, seq)
    catch { case NonFatal(_) => () } // swallowed: the periodic sweep repairs missed projections

  def finishBatch(
      marker: Marker,
      cursor: String,
      endReferences: mutable.Set[Long],
      lookup: Vector[String] => Map[String, CaptureSubscription],
      bind: Vector[(String, CapturePoint, String)] => Vector[(String, Option[Long])],
      onBound: (String, Long) => Unit = (_, _) => ()): Vector[(String, Option[Long])] = {
    // The page was validated when the control row arrived; the intent may have been replaced before END.
    val found = lookup(marker.items.map(_._1))
    marker.items.foreach { case (id, table, gen) =>
      val intent = found.getOrElse(id, throw new IllegalArgumentException("marker without intent"))
      require(intent.table == table && intent.generation == gen, "marker intent conflict")
    }
    val bound = bind(marker.items.map { case (id, _, _) => (id, marker.point, cursor) })
    // Debezium may split the control row and END across two independently covered callbacks.
    val sequences = bound.flatMap(_._2)
    marker.rowReferences ++= sequences
    endReferences ++= sequences
    marker.done(0L)
    bound.foreach { case (id, sequence) => sequence.foreach(seq => notifyBound(id, seq, onBound)) }
    bound
  }

  def rememberSchemas(
      ddlStruct: Struct,
      database: String,
      store: MySQLCaptureStore,
      ignoreInternalSchema: String => Boolean): Vector[Long] =
    rememberSchemasWithDrops(ddlStruct, database, store, ignoreInternalSchema, "")._1

  def rememberSchemasWithDrops(
      ddlStruct: Struct,
      database: String,
      store: MySQLCaptureStore,
      ignoreInternalSchema: String => Boolean,
      resumeCursor: String,
      onSchemaDiscovered: (String, String) => Unit = (_, _) => ()): (Vector[Long], Vector[String]) =
    if (ddlStruct.getString("databaseName") != database) (Vector.empty, Vector.empty)
    else {
      val references = Vector.newBuilder[Long]
      val dropped    = Vector.newBuilder[String]
      val srcOpt     = Option(ddlStruct.getStruct("source"))
      val fenceOpt = for {
        src  <- srcOpt
        file <- Option(src.get("file")).map(_.toString).filter(_.nonEmpty)
        pos  <- Option(src.get("pos")).flatMap(v => scala.util.Try(v.toString.toLong).toOption)
      } yield (CapturePoint(file, pos, 0), resumeCursor)

      ddlStruct.getArray[Struct]("tableChanges").asScala.foreach { change =>
        val rawId = change.getString("id")
        val table = rawId.split("\\.").last.replace("\"", "").replace("`", "")
        if (!ignoreInternalSchema(table)) {
          val changeType = change.getString("type")
          if (changeType != "DROP") {
            val schemaJson = SourceMetadataValidator.structToJson(change.getStruct("table")).compactPrint
            val schema     = store.rememberSchema(table, schemaJson)
            references += store.schemaSequence(table, schema.id)
            if (changeType == "CREATE") {
              try onSchemaDiscovered(table, schemaJson)
              catch { case NonFatal(_) => () } // swallowed: auto-route hint; the schema itself is already persisted by rememberSchema above
            }
          } else if (srcOpt.flatMap(s => Option(s.get("snapshot"))).forall(_.toString == "false")) {
            dropped += table
            references += store.dropSchema(table, fenceOpt)
          }
        }
      }
      (references.result(), dropped.result())
    }
}
