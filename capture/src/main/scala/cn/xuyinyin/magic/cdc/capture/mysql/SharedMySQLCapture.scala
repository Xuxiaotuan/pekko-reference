package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.capture.guard.{
  CaptureCheckpoint,
  CaptureCloseBudget,
  CaptureRecoveryFacts,
  CaptureReleaseGuard,
  CaptureResourceObserver,
  CaptureServerRelease,
  CaptureSnapshotMonitor,
  CaptureStartupGuard,
  CaptureStartupState
}
import cn.xuyinyin.magic.cdc.config.{MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.model.{
  CdcCapturedBatch,
  CdcExecutionException,
  ExecutionFailure,
  MySQLCdcGroup,
  PushedCaptureGroup
}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureWake
import cn.xuyinyin.magic.cdc.sharedlog.client.{CaptureControlClient, CaptureTableGraphAccess}
import cn.xuyinyin.magic.cdc.sharedlog.store.{
  CaptureAdmissionException,
  CaptureFence,
  CapturePoint,
  CaptureReleaseEvidence,
  CaptureStartupEvidence,
  CaptureSubscription,
  MySQLCaptureStore
}
import cn.xuyinyin.magic.cdc.spi.SourceCaptureEngine

import org.apache.kafka.connect.data.Struct
import org.apache.kafka.connect.source.SourceRecord
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.nio.charset.StandardCharsets.UTF_8
import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.regex.Pattern
import scala.collection.mutable
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters._
import scala.util.Failure
import scala.util.control.NonFatal

private object SharedMySQLCapture {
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
}

/**
 * Single shared Debezium MySQL binlog reader per source MySQL instance (runs on `pekko-cdc-capture`).
 *
 * Core architectural invariants:
 *   1. Exclusively owns one capture domain via session-scoped MySQL `GET_LOCK` (`stateUuid != sourceUuid`).
 *   2. Buffers ordered Debezium `SourceRecord` callbacks inside a bounded `Pending` prefix barrier
 *      (`max 8 callbacks / 16 MiB`, analogous to InnoDB's redo `Link_buf`).
 *   3. Appends complete `MySQLCdcGroup` frames, schema versions, and control fences (`B / K / LOW / HIGH / F`)
 *      into durable `pekko_capture_log` (`L`), emitting Artery push hints without waiting on slow consumers.
 *   4. Advances Debezium callback offsets (`D`) strictly along the contiguous covered prefix of `L`.
 */
class SharedMySQLCapture(
    source: MySQLCdcSourceConfig,
    state: MySQLCdcStateConfig,
    val store: MySQLCaptureStore,
    factory: DebeziumEngineFactory = DebeziumEngineFactory.real,
    observe: (String, JsObject) => Unit = (_, _) => (),
    snapshotMonitor: Option[CaptureSnapshotMonitor] = None,
    resourceObserver: Option[CaptureResourceObserver] = None,
    closeBudget: CaptureCloseBudget = CaptureCloseBudget(),
    authorizePendingB: Option[(String, Vector[String]) => Boolean] = None,
    ownerLockName: Option[String] = None,
    onGroupsAppended: Vector[PushedCaptureGroup] => Unit = _ => ())
    extends CaptureControlClient with SourceCaptureEngine {

  require(source.connectorId == store.captureId, "capture namespace mismatch")

  // ===========================================================================
  // 1. Internal State & Callback Data Structures
  // ===========================================================================

  import SharedMySQLCapture.{Marker, Pending}

  private val captureOwnerLock      = ownerLockName.getOrElse("pekko_capture_" + store.captureId)
  private val startup               = new CaptureStartupState(UUID.randomUUID().toString)
  private val snapshots             = snapshotMonitor.getOrElse(CaptureSnapshotMonitor.platform(store.captureId))
  private lazy val tableGraphAccess = new CaptureTableGraphAccess(store, source.database)

  private val started                = new AtomicBoolean(false)
  private val stopping               = new AtomicBoolean(false)
  private val closed                 = new AtomicBoolean(false)
  private val sharedLogOnly          = new AtomicBoolean(false)
  private val inside                 = new AtomicBoolean(false)
  private val callbackFailed         = new AtomicBoolean(false)
  private val localCloseFinished     = new AtomicBoolean(false)
  private val ownerCloseConfirmed    = new AtomicBoolean(false)
  private val sourceReleaseUncertain = new AtomicBoolean(false)
  private val gcFlights              = new AtomicInteger(0)
  private val error                  = new AtomicReference[Throwable]()

  private val commandLock      = new AnyRef
  private val closeLock        = new AnyRef
  private val localCloseSignal = Promise[Unit]()

  @volatile private var confirmedAckSequence = 0L
  @volatile private var owner: Connection    = null
  @volatile private var ownerId              = 0L

  private var engine: DebeziumEngineAccess = null
  private var completion: Future[Done]     = null
  private var closeFailure: Throwable      = null
  private var profileSequence              = 0L
  private var nextCallback                 = 0L

  private val pending            = mutable.Queue.empty[Pending]
  private val assemblers         = mutable.Map.empty[String, MySQLCdcGroupAssembler]
  private val markers            = mutable.Map.empty[String, Marker]
  private val stagedBuffer       = mutable.Map.empty[String, MySQLCdcGroup]
  private val lastPushedSeqBySub = mutable.Map.empty[String, Long]

  // ===========================================================================
  // 2. Table Stream & Startup Readiness Facade
  // ===========================================================================

  override def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) =
    if (getClass == classOf[SharedMySQLCapture]) {
      tableGraphAccess.tableSourceWithPush(
        subscriptionId,
        sourceNodeId,
        executionId,
        after,
        sequence,
        batchSize,
        consumerId)
    } else {
      super.tableSourceWithPush(subscriptionId, sourceNodeId, executionId, after, sequence, batchSize, consumerId)
    }

  override def tableSource(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] =
    tableGraphAccess.tableSource(subscriptionId, sourceNodeId, executionId, after, sequence, batchSize, consumerId)

  override def acknowledgeTableBatch(
      subscriptionId: String,
      sourceNodeId: String,
      consumerId: String,
      batch: CdcCapturedBatch,
      journalRevision: Long
    )(implicit ec: ExecutionContext): Future[Done] =
    tableGraphAccess.acknowledgeTableBatch(subscriptionId, sourceNodeId, consumerId, batch, journalRevision)

  /** Worker-side readers consume immutable `L` without opening a second Debezium binlog connection. */
  private[magic] def enableSharedLogOnly(): Unit = commandLock.synchronized {
    require(!started.get() && !closed.get() && !stopping.get(), "shared-log mode must be enabled before Reader start")
    sharedLogOnly.set(true)
  }

  def cachedStartupEvidence: CaptureStartupEvidence = {
    if (stopping.get() || closed.get()) startup.stop()
    else if (failure.nonEmpty) startup.fail()
    startup.evidence
  }

  def startupEvidence: CaptureStartupEvidence = commandLock.synchronized {
    if (stopping.get() || closed.get()) startup.stop()
    else if (failure.nonEmpty) startup.fail()
    else if (Set("STARTING", "ADMISSION_READY").contains(startup.evidence.phase)) {
      try {
        assertOwner()
        val checkpoint = readCheckpoint()
        if (checkpoint.status == "INVALID") throw new CaptureAdmissionException("CHECKPOINT_INVALID")
        val sequence = checkpoint.value
          .filter(_ => checkpoint.status == "COMPLETE")
          .map { value =>
            try store.verifiedOffsetSequence(value)
            catch {
              case NonFatal(e) if !store.releaseConfirmed              => throw releaseUnknown("capture-store", e)
              case NonFatal(_) if startup.evidence.phase == "STARTING" => 0L
            }
          }
          .getOrElse(0L)
        startup.observed(snapshots.status, checkpoint, sequence, confirmedAckSequence)
      } catch {
        case e: Throwable =>
          error.compareAndSet(null, e)
          startup.fail()
      }
    }
    startup.evidence
  }

  def bootstrapReady: Boolean =
    sharedLogOnly.get() || cachedStartupEvidence.phase == "ADMISSION_READY"

  def streamingConnected: Option[Boolean] =
    if (stopping.get() || closed.get() || failure.nonEmpty) Some(false) else snapshots.streamingConnected

  def failure: Option[Throwable] = Option(error.get())

  // ===========================================================================
  // 3. Engine Startup, Owner Lock & Recovery Admission
  // ===========================================================================

  def start(): Future[Done] = commandLock.synchronized {
    require(started.compareAndSet(false, true), "capture already started")
    if (stopping.get() || closed.get()) throw new CaptureAdmissionException("CAPTURE_STOPPING")
    try {
      val (sourceUuid, controlPresent) = inspectSourcePreconditions()
      acquireStateOwnerSession(sourceUuid)

      val pendingRecovery = evaluateStartupAdmission(controlPresent)
      if (!controlPresent) ensureSourceControlTable()

      snapshots.beforeStart()
      profileSequence = recordCaptureProfile(sourceUuid)

      val props = buildDebeziumProperties()
      if (stopping.get()) throw new CaptureAdmissionException("CAPTURE_STOPPING")
      engine = factory.create(props)
      if (stopping.get()) throw new CaptureAdmissionException("CAPTURE_STOPPING")
      assertOwner()

      val running = engine.start((rs: Vector[SourceRecord], h: CdcBatchCommitHandle) => accept(rs, h))
      completion = running

      pendingRecovery.foreach { id =>
        val pendingSub =
          store.subscription(id).getOrElse(throw new IllegalStateException("pending recovery subscription missing"))
        if (pendingSub.status == "B_PENDING") writeMarker(pendingSub, stop = false)
      }

      running.onComplete {
        case Failure(e) =>
          error.compareAndSet(null, e)
          startup.fail()
        case _ if !stopping.get() =>
          error.compareAndSet(null, new IllegalStateException("capture engine terminated unexpectedly"))
          startup.fail()
        case _ => ()
      }(ExecutionContext.parasitic)
      running
    } catch {
      case e: Throwable =>
        e match {
          case a: CaptureAdmissionException => startup.pause(a.code)
          case _                            => startup.fail()
        }
        var problem = if (!store.releaseConfirmed) releaseUnknown("capture-store", e) else e
        if (owner != null && !stopping.get() && !sourceReleaseUncertain.get()) {
          try {
            owner.close()
            owner = null
          } catch {
            case closeErr: Throwable =>
              problem = releaseUnknown("capture-start-owner-close", closeErr)
              problem.addSuppressed(e)
          }
        }
        error.compareAndSet(null, problem)
        throw problem
    }
  }

  private def inspectSourcePreconditions(): (String, Boolean) = withSourceConnection { conn =>
    val uuid = query(conn, "SELECT @@server_uuid").head
    require(uuid == store.lineage, "source lineage changed")
    require(
      query(conn, "SELECT @@binlog_format").head == "ROW" &&
        query(conn, "SELECT @@binlog_row_image").head == "FULL",
      "ROW/FULL required")
    val controlSql =
      "SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'pekko_capture_control' LIMIT 1"
    val controlPresent = query(conn, controlSql).nonEmpty
    (uuid, controlPresent)
  }

  private def acquireStateOwnerSession(sourceUuid: String): Unit = {
    owner = stateConnection()
    val stateUuid = query(owner, "SELECT @@server_uuid").head
    require(stateUuid != sourceUuid, "capture state must use a different MySQL instance: transaction metadata feedback")
    require(
      store.location == (stateUuid -> query(owner, "SELECT DATABASE()").head),
      "capture L must use the owner state server and database")
    require(
      query(owner, s"SELECT GET_LOCK('$captureOwnerLock', 0)").head == "1",
      "another shared Reader owns this capture")
    ownerId = query(owner, "SELECT CONNECTION_ID()").head.toLong
  }

  private def evaluateStartupAdmission(controlPresent: Boolean): Vector[String] = {
    val (existing, hasEvidence, hasBoundaries, unbound) = store.recoveryInventory
    val checkpoint                                      = readCheckpoint()
    val (_, historyTable) = MySQLDebeziumConnector.connectorStateTables(state, store.captureId)
    val historyPresent =
      stateTableExists(owner, historyTable) && query(owner, s"SELECT 1 FROM `$historyTable` LIMIT 1").nonEmpty
    val locallyCovered = checkpoint.value.exists { v =>
      try {
        store.verifyOffset(v)
        true
      } catch {
        case NonFatal(e) if !store.releaseConfirmed => throw releaseUnknown("capture-store", e)
        case NonFatal(_)                            => false
      }
    }

    startup.starting(checkpoint.status, store.lastAckSequence)

    val preconditions = CaptureRecoveryFacts(
      existing,
      hasEvidence,
      hasBoundaries,
      hasUnboundMarkers = false,
      controlPresent,
      historyPresent,
      checkpoint,
      locallyCovered)
    CaptureStartupGuard.classify(preconditions).foreach { reason =>
      startup.pause(reason)
      throw new CaptureAdmissionException(reason)
    }

    val pendingRecovery =
      if (authorizePendingB.nonEmpty && unbound && checkpoint.status == "COMPLETE" && checkpoint.value.nonEmpty) {
        val ids = store.recoverablePendingAt(checkpoint.value.get)
        if (ids.nonEmpty && authorizePendingB.get(checkpoint.value.get, ids)) ids else Vector.empty[String]
      } else Vector.empty[String]

    val finalFacts = preconditions.copy(hasUnboundMarkers = unbound && pendingRecovery.isEmpty)
    CaptureStartupGuard.classify(finalFacts).foreach { reason =>
      startup.pause(reason)
      throw new CaptureAdmissionException(reason)
    }

    if (existing && controlPresent) validateRetainedControls()
    resourceObserver.foreach(_.beforeStart(startup.evidence.runtimeAttemptId, ownerId))
    pendingRecovery
  }

  private def ensureSourceControlTable(): Unit = withSourceConnection { conn =>
    val ddl =
      """CREATE TABLE IF NOT EXISTS pekko_capture_control(
        |  operation_id VARCHAR(128) PRIMARY KEY,
        |  action       VARCHAR(32) NOT NULL,
        |  table_name   VARCHAR(128) NOT NULL,
        |  generation   VARCHAR(128) NOT NULL
        |)""".stripMargin
    update(conn, ddl)
  }

  private def recordCaptureProfile(sourceUuid: String): Long = {
    val profile = JsObject(
      "version"       -> JsNumber(1),
      "database"      -> JsString(source.database),
      "sourceLineage" -> JsString(sourceUuid),
      "stateLineage"  -> JsString(query(owner, "SELECT @@server_uuid").head),
      "offsetTable"   -> JsString(state.offsetTable),
      "historyTable"  -> JsString(state.historyTable),
      "maxLogBytes"   -> JsNumber(store.maxBytes),
      "decoder"       -> JsString("debezium-3.6.1/capture-v1")
    )
    store.rememberProfile(profile.compactPrint)
  }

  private def buildDebeziumProperties(): java.util.Properties = {
    val props = MySQLDebeziumConnector.connectorProperties(
      source.copy(table = "pekko_capture_control", groupProtocol = None),
      state)
    props.setProperty("snapshot.mode", "no_data")
    props.setProperty("table.include.list", Pattern.quote(source.database) + "\\..*")
    props.setProperty("include.schema.changes", "true")
    props.setProperty("provide.transaction.metadata", "true")
    props.setProperty("skipped.operations", "none")
    props.setProperty("offset.flush.timeout.ms", "2000")
    props.setProperty("max.queue.size.in.bytes", (16L * 1024 * 1024).toString)
    props.setProperty("schema.history.internal.store.only.captured.databases.ddl", "true")
    props.setProperty("heartbeat.interval.ms", "3000")
    props.setProperty("connect.keep.alive.interval.ms", "5000")
    props
  }

  // ===========================================================================
  // 4. Ordered Callback Pipeline & Prefix Barrier
  // ===========================================================================

  /**
   * Processes one ordered Debezium `SourceRecord` callback batch under the `commandLock` prefix barrier.
   *
   * Retains `handle` inside `pending` (`max 8 callbacks / 16 MiB`), stages assembled transaction groups
   * for single-transaction batch append into `L`, binds control-table markers on transaction `END`, and
   * advances Debezium's `D` offset strictly across the contiguous covered prefix at the head of `pending`.
   */
  private[cdc] def accept(records: Vector[SourceRecord], handle: CdcBatchCommitHandle): Unit =
    commandLock.synchronized {
      require(inside.compareAndSet(false, true), "concurrent shared callbacks unsupported")
      try {
        active()
        assertOwner()
        require(records.nonEmpty && pending.size < 8, "retained callback budget exceeded")

        val bytes = records.iterator
          .map(r => Option(r.value()).fold(0L)(_.toString.getBytes(UTF_8).length.toLong))
          .sum
        require(pending.map(_.bytes).sum + bytes <= 16L * 1024 * 1024, "retained callback bytes exceeded")

        val callbackEntry = Pending(
          nextCallback,
          MySQLDebeziumConnector.cursorValue(records.last),
          handle,
          records.size,
          bytes,
          mutable.Set(profileSequence))
        nextCallback += 1
        pending.enqueue(callbackEntry)
        observe(
          "RAW_CALLBACK",
          JsObject(
            "id"      -> JsNumber(callbackEntry.id),
            "records" -> JsNumber(records.size),
            "offset"  -> callbackEntry.offset.parseJson))

        val stagedGroups = mutable.ArrayBuffer.empty[(MySQLCdcGroup, () => Unit)]
        val routeCache   = mutable.Map.empty[String, Vector[CaptureSubscription]]

        def flushStagedGroups(): Unit =
          if (stagedGroups.nonEmpty) {
            val batch = stagedGroups.toVector
            stagedGroups.clear()
            val appended = store.appendBatchWithMeta(batch.map(_._1))
            val pushed   = Vector.newBuilder[PushedCaptureGroup]
            batch.zip(appended).foreach { case ((_, onCovered), (_, metaOpt)) =>
              val meta = metaOpt.getOrElse(throw new IllegalArgumentException("group lost its durable route"))
              val prev = lastPushedSeqBySub.getOrElse(meta.subscriptionId, 0L)
              lastPushedSeqBySub.update(meta.subscriptionId, meta.sequence)
              pushed += meta.copy(prevSubscriptionSeq = prev)
              callbackEntry.references += meta.sequence
              onCovered()
            }
            val toPush = pushed.result()
            if (toPush.nonEmpty) {
              try onGroupsAppended(toPush)
              catch { case NonFatal(_) => () }
            }
          }

        records.foreach(r =>
          processCallbackRecord(r, callbackEntry, stagedGroups, routeCache, () => flushStagedGroups()))
        flushStagedGroups()
        acknowledgeCoveredCallbacks()
      } catch {
        case e: Throwable =>
          val problem = if (!store.releaseConfirmed) releaseUnknown("capture-store", e) else e
          callbackFailed.set(true)
          error.compareAndSet(null, problem)
          throw problem
      } finally inside.set(false)
    }

  private def processCallbackRecord(
      record: SourceRecord,
      callback: Pending,
      stagedGroups: mutable.ArrayBuffer[(MySQLCdcGroup, () => Unit)],
      routeCache: mutable.Map[String, Vector[CaptureSubscription]],
      flushStaged: () => Unit): Unit = {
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
      flushStaged()
      routeCache.clear()
      callback.references ++= rememberSchemas(structOpt.get)
      markDone()
    } else if (schemaName == "io.debezium.connector.common.TransactionMetadataValue") {
      flushStaged()
      routeCache.clear()
      processTransactionMetadata(record, callback, structOpt.get, markDone)
    } else {
      val value = structOpt.get
      val src   = value.getStruct("source")
      require(src.getString("db") == source.database, "unexpected captured database")
      val table = src.getString("table")
      if (table == "pekko_capture_control") {
        flushStaged()
        routeCache.clear()
        processControlRecord(record, callback, value, markDone)
      } else if (value.getString("op") == "t") {
        flushStaged()
        require(!store.hasActive(table), "TRUNCATE requires explicit reinitialization; capture paused")
        markDone()
      } else {
        processDataRecord(record, src, table, markDone, stagedGroups, routeCache)
      }
    }
  }

  private def processDataRecord(
      record: SourceRecord,
      src: Struct,
      table: String,
      markDone: () => Unit,
      stagedGroups: mutable.ArrayBuffer[(MySQLCdcGroup, () => Unit)],
      routeCache: mutable.Map[String, Vector[CaptureSubscription]]): Unit = {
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

  /** Advances `D` strictly along the contiguous prefix of callbacks whose records are all durably covered in `L`. */
  private def acknowledgeCoveredCallbacks(): Unit =
    while (pending.headOption.exists(_.remaining == 0)) {
      val ready = pending.head
      assertOwner()
      val ack = store.coverSequence(ready.offset, ready.references.toVector)
      observe("RAW_ACK_BEGIN", JsObject("id" -> JsNumber(ready.id), "offset" -> ready.offset.parseJson))
      ready.handle.markProcessedAndFinished()
      confirmedAckSequence = ack
      pending.dequeue()
      observe("RAW_ACK_RETURNED", JsObject("id" -> JsNumber(ready.id)))
    }

  private def rememberSchemas(ddlStruct: Struct): Vector[Long] =
    if (ddlStruct.getString("databaseName") != source.database) Vector.empty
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

  protected def ignoreInternalSchema(table: String): Boolean = false

  // ===========================================================================
  // 5. Subscription, Fence & Idle-Wake Commands
  // ===========================================================================

  /**
   * Dynamically registers a new table subscription (`B_PENDING`) without restarting or interrupting
   * existing table streams, emitting a `SUBSCRIBE` control marker into `pekko_capture_control` so
   * the exact binlog lower boundary `B` is sealed when the marker transaction's `END` event arrives.
   */
  def subscribe(id: String, table: String, generation: String): CaptureSubscription = commandLock.synchronized {
    if (sharedLogOnly.get()) {
      store
        .subscription(id)
        .map { existing =>
          require(existing.table == table && existing.generation == generation, "subscription request conflict")
          existing
        }
        .getOrElse(throw new CaptureAdmissionException("CAPTURE_SUBSCRIPTION_NOT_READY"))
    } else {
      active()
      assertOwner()
      require(!ignoreInternalSchema(table), "internal source control table cannot be subscribed")
      store.subscription(id) match {
        case Some(existing) =>
          require(existing.table == table && existing.generation == generation, "subscription request conflict")
          existing
        case None =>
          requireAdmission()
          val schema =
            store.schema(table).getOrElse(throw new IllegalArgumentException("BLOCKED_SCHEMA: Reader schema not ready"))
          withSourceConnection { conn =>
            SourceMetadataValidator.verifyJdbcMatchesCapturedSchema(conn, source.database, table, schema.definition)
          }
          requireAdmission()
          observe("SUBSCRIBE_ADMITTED", JsObject("requestId" -> JsString(id)))
          val checkpoint = readCheckpoint()
          require(
            checkpoint.status == "COMPLETE" && checkpoint.value.nonEmpty,
            "completed checkpoint required for marker intent")
          val sub = store.registerAnchored(id, table, generation, schema.id, checkpoint.value.get)
          if (sub.status == "B_PENDING") writeMarker(sub, stop = false)
          sub
      }
    }
  }

  /**
   * Emits a `STOP` control marker to seal the subscription's upper boundary `K` in `pekko_capture_log`,
   * detaching the table cleanly while keeping all sibling subscriptions running uninterrupted.
   */
  def unsubscribe(id: String): Unit = commandLock.synchronized {
    active()
    assertOwner()
    val sub = store.subscription(id).get
    require(sub.status == "CAPTURE_READY" || sub.status == "CAPTURE_STOPPED", "subscription not ready to stop")
    if (sub.status == "CAPTURE_READY") {
      requireAdmission()
      writeMarker(sub, stop = true)
    }
  }

  def cancelPending(id: String): Unit = commandLock.synchronized {
    active()
    assertOwner()
    requireAdmission()
    store.cancelPending(id)
  }

  /**
   * Registers and emits an idempotent snapshot/cutover fence (`LOW`, `HIGH`, or `F`) on the source
   * database control table so `BootstrapRunner` can align lockless snapshot reads with binlog positions.
   */
  def requestFence(id: String, subscriptionId: String, action: String, context: String): CaptureFence =
    commandLock.synchronized {
      active()
      assertOwner()
      store.fence(id).filter(_.sequence.nonEmpty) match {
        case Some(existing) =>
          val canonicalCtx = MySQLCdcGroup.canonical(context.parseJson)
          require(
            existing.subscriptionId == subscriptionId && existing.action == action && existing.context == canonicalCtx,
            "fence request conflict")
          existing
        case None =>
          requireAdmission()
          val registered = store.registerFence(id, subscriptionId, action, context)
          if (registered.sequence.isEmpty) {
            val sub = store.subscription(subscriptionId).get
            writeControl(store.fenceOperation(id), action, sub.table, sub.generation)
          }
          registered
      }
    }

  /**
   * Emits a bounded, idempotent `WAKE` control marker when the source database has zero user traffic at startup,
   * advancing a real binlog transaction + `ACK` proof so `ADMISSION_READY` unlocks within seconds.
   */
  def pulseStartupWake(bootId: String, slot: Int): Boolean = commandLock.synchronized {
    if (!started.get() || stopping.get() || closed.get() || sharedLogOnly.get() || failure.nonEmpty) false
    else if (startupEvidence.phase != "STARTING" || slot < 0 || slot >= CaptureWake.MaxAttempts) false
    else {
      val cleanBoot = bootId.replaceAll("[^A-Za-z0-9-]", "").take(64)
      if (cleanBoot.isEmpty) false
      else {
        writeControl(
          CaptureWake.operation(store.captureId, cleanBoot, slot),
          "WAKE",
          CaptureWake.table(store.captureId),
          CaptureWake.generation(cleanBoot, slot))
        true
      }
    }
  }

  private def writeMarker(sub: CaptureSubscription, stop: Boolean): Unit =
    writeControl(store.markerId(sub.requestId, stop), if (stop) "STOP" else "SUBSCRIBE", sub.table, sub.generation)

  private def writeControl(operation: String, action: String, table: String, generation: String): Unit = {
    var stage = "NOT_STARTED"
    try {
      withSourceConnection { conn =>
        stage = "WRITING"
        conn.setAutoCommit(false)
        val sql =
          "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON DUPLICATE KEY UPDATE operation_id = operation_id"
        val ps = conn.prepareStatement(sql)
        ps.setQueryTimeout(5)
        try {
          ps.setString(1, operation)
          ps.setString(2, action)
          ps.setString(3, table)
          ps.setString(4, generation)
          ps.executeUpdate()
        } finally ps.close()
        stage = "COMMITTING"
        conn.commit()
        stage = "COMMITTED"
      }
    } catch {
      case e: Throwable =>
        sourceReleaseUncertain.set(true)
        val code =
          if (stage == "COMMITTING") "MARKER_COMMIT_UNKNOWN"
          else if (stage == "COMMITTED") "MARKER_COMMITTED_RELEASE_UNKNOWN"
          else "MARKER_WRITE_UNPROVEN"
        val unknown = releaseUnknown("source-marker:" + code, e)
        error.compareAndSet(null, unknown)
        startup.pause(code)
        throw unknown
    }
  }

  // ===========================================================================
  // 6. GC Lease Guard, Connection Helpers & Managed Resource Release
  // ===========================================================================

  private[cdc] def withGcTransaction[A](body: => A): A = {
    gcFlights.synchronized {
      require(!stopping.get() && failure.isEmpty && owner != null, "GC capture attempt is stopping or unhealthy")
      gcFlights.incrementAndGet()
    }
    var release = true
    try body
    catch {
      case NonFatal(e) =>
        if (!ExecutionFailure.from(e, "capture-gc").releaseConfirmed) {
          release = false
          error.compareAndSet(null, e)
          startup.fail()
        }
        throw e
    } finally if (release) gcFlights.decrementAndGet()
  }

  private[cdc] def verifyGcLease(conn: Connection, location: (String, String)): Unit = {
    require(
      !stopping.get() && error.get() == null && owner != null && startup.evidence.phase == "ADMISSION_READY",
      "GC requires the active, healthy capture attempt")
    val ps = conn.prepareStatement("SELECT @@server_uuid, DATABASE(), IS_USED_LOCK(?)")
    ps.setQueryTimeout(5)
    try {
      ps.setString(1, "pekko_capture_" + store.captureId)
      val rs = ps.executeQuery()
      try {
        val valid =
          rs.next() && (rs.getString(1), rs.getString(2)) == location && rs.getLong(3) == ownerId && !rs.wasNull()
        require(valid, "GC capture owner lease changed")
      } finally rs.close()
    } finally ps.close()
  }

  private lazy val releaseGuard = new CaptureReleaseGuard(
    startup.evidence.runtimeAttemptId,
    () => closeLocal(),
    () =>
      localCloseFinished.get() &&
        !inside.get() &&
        gcFlights.get() == 0 &&
        (engine == null || engine.localTerminationConfirmed),
    includeOwner =>
      if (!started.get()) CaptureServerRelease(startup.evidence.runtimeAttemptId, "CONFIRMED", None)
      else {
        resourceObserver
          .map { observer =>
            val release = observer.sample(startup.evidence.runtimeAttemptId, ownerId, includeOwner)
            diagnostic(
              "CAPTURE_SERVER_RELEASE_SAMPLE",
              JsObject(
                "status"         -> JsString(release.status),
                "includeOwner"   -> JsBoolean(includeOwner),
                "sourceSessions" -> JsArray(release.sourceSessions.map(JsNumber(_))),
                "stateSessions"  -> JsArray(release.stateSessions.map(JsNumber(_))),
                "transactions"   -> JsArray(release.transactions.map(JsNumber(_))),
                "reason"         -> release.reason.map(JsString(_)).getOrElse(JsNull)))
            release
          }
          .getOrElse(CaptureServerRelease(startup.evidence.runtimeAttemptId, "UNKNOWN", Some("OBSERVER_UNAVAILABLE")))
      },
    () => closeOwner(),
    () => ownerCloseConfirmed.get(),
    () => resourceObserver.foreach(_.close()),
    if (resourceObserver.isEmpty) closeBudget.copy(localMillis = 1) else closeBudget
  )

  def requestClose(): Future[CaptureReleaseEvidence] = {
    gcFlights.synchronized {
      if (stopping.compareAndSet(false, true)) observe("CAPTURE_STOP_REQUESTED", JsObject())
    }
    startup.stop()
    releaseGuard.request()
  }

  def refreshRelease(): Future[CaptureReleaseEvidence] = {
    requestClose()
    releaseGuard.refresh()
  }

  def releaseEvidence: CaptureReleaseEvidence =
    if (!stopping.get()) {
      CaptureReleaseEvidence(
        startup.evidence.runtimeAttemptId,
        "",
        cachedStartupEvidence.phase == "ADMISSION_READY",
        "IN_USE",
        "IN_USE",
        ownerReleased = false,
        reusable = false,
        Some("CLOSE_NOT_REQUESTED"),
        System.currentTimeMillis())
    } else {
      releaseGuard.evidence
    }

  override def close(): Unit = {
    requestClose()
    try Await.result(localCloseSignal.future, Duration(closeBudget.localMillis, "milliseconds"))
    catch { case NonFatal(e) => throw releaseUnknown("capture-local-close", e) }
  }

  private def closeLocal(): Unit = closeLock.synchronized {
    try {
      if (closed.get()) {
        if (closeFailure != null) throw closeFailure
      } else {
        try {
          commandLock.synchronized {
            closed.set(true)
            if (callbackFailed.get() && completion != null) {
              Await.ready(completion, Duration(5, "seconds"))
            }
            if (engine != null) engine.closeManaged()
            assemblers.values.foreach(_.close())
            assemblers.clear()
            pending.clear()
            markers.clear()
            if (resourceObserver.isEmpty && !sourceReleaseUncertain.get()) closeOwner()
            localCloseFinished.set(true)
          }
        } catch {
          case e: Throwable =>
            closeFailure = e
            throw e
        }
      }
      localCloseSignal.trySuccess(())
    } catch {
      case e: Throwable =>
        localCloseSignal.tryFailure(e)
        throw e
    }
  }

  private def closeOwner(): Unit =
    if (!ownerCloseConfirmed.get()) {
      if (owner != null) {
        owner.close()
        owner = null
      }
      ownerCloseConfirmed.set(true)
    }

  private def active(): Unit = {
    require(!closed.get(), "shared capture closed")
    if (!started.get() && !sharedLogOnly.get()) throw new CaptureAdmissionException("CAPTURE_STARTING")
    failure.foreach(throw _)
  }

  private def requireAdmission(): Unit = {
    active()
    failure.foreach(throw _)
    if (!sharedLogOnly.get()) {
      assertOwner()
      val evidence = startupEvidence
      if (evidence.phase != "ADMISSION_READY") {
        throw new CaptureAdmissionException(evidence.reasonCode.getOrElse("CAPTURE_STARTING"))
      }
    }
  }

  private def assertOwner(): Unit = synchronized {
    if (!sharedLogOnly.get()) {
      try {
        val lockOwner =
          if (owner == null) None
          else query(owner, s"SELECT IS_USED_LOCK('$captureOwnerLock')").headOption
        require(lockOwner.contains(ownerId.toString), "capture owner control lost")
      } catch {
        case NonFatal(e) =>
          val unknown = releaseUnknown("capture-owner-control", e)
          error.compareAndSet(null, unknown)
          startup.fail()
          throw unknown
      }
    }
  }

  protected def sourceConnection(): Connection = {
    val url =
      s"jdbc:mysql://${source.host}:${source.port}/${source.database}" +
        "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&connectTimeout=5000&socketTimeout=5000"
    DriverManager.getConnection(url, source.username, source.password)
  }

  private def stateConnection(): Connection =
    DriverManager.getConnection(state.jdbcUrl, state.username, state.password)

  private def withSourceConnection[A](f: Connection => A): A = {
    val conn               = sourceConnection()
    val connId             = connectionId(conn)
    var primary: Throwable = null
    diagnostic("CAPTURE_SOURCE_CONNECTION_OPEN", JsObject("connectionId" -> connId.map(JsNumber(_)).getOrElse(JsNull)))
    try f(conn)
    catch {
      case e: Throwable =>
        primary = e
        throw e
    } finally {
      try {
        diagnostic(
          "CAPTURE_SOURCE_CONNECTION_CLOSE_ATTEMPT",
          JsObject("connectionId" -> connId.map(JsNumber(_)).getOrElse(JsNull)))
        conn.close()
        diagnostic(
          "CAPTURE_SOURCE_CONNECTION_CLOSE_CONFIRMED",
          JsObject("connectionId" -> connId.map(JsNumber(_)).getOrElse(JsNull)))
      } catch {
        case releaseErr: Throwable =>
          sourceReleaseUncertain.set(true)
          diagnostic(
            "CAPTURE_SOURCE_CONNECTION_CLOSE_UNKNOWN",
            JsObject(
              "connectionId" -> connId.map(JsNumber(_)).getOrElse(JsNull),
              "error"        -> JsString(releaseErr.getClass.getName)))
          val unknown = releaseUnknown("capture-source-close", releaseErr)
          if (primary != null) unknown.addSuppressed(primary)
          error.compareAndSet(null, unknown)
          throw unknown
      }
    }
  }

  private def connectionId(conn: Connection): Option[Long] =
    try {
      val st = conn.createStatement()
      try {
        val rs = st.executeQuery("SELECT CONNECTION_ID()")
        try {
          if (rs.next()) Some(rs.getLong(1)) else None
        } finally rs.close()
      } finally st.close()
    } catch { case _: Throwable => None }

  private def stateTableExists(conn: Connection, name: String): Boolean = {
    require(name.matches("[A-Za-z0-9_]+"), "invalid checkpoint table")
    val sql =
      s"SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = '$name' LIMIT 1"
    query(conn, sql).nonEmpty
  }

  private def readCheckpoint(): CaptureCheckpoint = {
    val conn = stateConnection()
    try {
      val offsetTable = MySQLDebeziumConnector.connectorStateTables(state, store.captureId)._1
      if (!stateTableExists(conn, offsetTable)) CaptureCheckpoint.missing
      else {
        val st = conn.createStatement()
        st.setQueryTimeout(5)
        try {
          val rs =
            st.executeQuery(s"SELECT offset_key, offset_val FROM `$offsetTable` WHERE offset_val IS NOT NULL LIMIT 2")
          val rows = Vector.newBuilder[(String, String)]
          try {
            while (rs.next()) rows += rs.getString(1) -> rs.getString(2)
          } finally rs.close()
          CaptureCheckpoint.decode(store.captureId, rows.result())
        } finally st.close()
      }
    } finally {
      try conn.close()
      catch { case e: Throwable => throw releaseUnknown("capture-checkpoint-close", e) }
    }
  }

  private def validateRetainedControls(): Unit = withSourceConnection { conn =>
    var after = ""
    var more  = true
    while (more) {
      val page = store.requiredControls(after, 128)
      more = page.nonEmpty
      page.foreach { case (cursor, operation, action, table, generation) =>
        val ps = conn.prepareStatement(
          "SELECT action, table_name, generation FROM pekko_capture_control WHERE operation_id = ?")
        ps.setQueryTimeout(5)
        try {
          ps.setString(1, operation)
          val rs = ps.executeQuery()
          try {
            val matches =
              rs.next() && rs.getString(1) == action && rs.getString(2) == table && rs.getString(3) == generation
            if (!matches) throw new CaptureAdmissionException("CONTROL_ROW_MISSING_OR_CHANGED")
          } finally rs.close()
        } finally ps.close()
        after = cursor
      }
    }
  }

  private def query(conn: Connection, sql: String): Vector[String] = {
    val st = conn.createStatement()
    st.setQueryTimeout(5)
    try {
      val rs  = st.executeQuery(sql)
      val out = Vector.newBuilder[String]
      try {
        while (rs.next()) out += rs.getString(1)
        out.result()
      } finally rs.close()
    } finally st.close()
  }

  private def update(conn: Connection, sql: String): Unit = {
    val st = conn.createStatement()
    st.setQueryTimeout(5)
    try {
      st.executeUpdate(sql)
      ()
    } finally st.close()
  }

  private def releaseUnknown(stage: String, cause: Throwable): CdcExecutionException =
    new CdcExecutionException(ExecutionFailure(ExecutionFailure.ReleaseUnknown, stage, releaseConfirmed = false), cause)

  private def diagnostic(kind: String, data: JsObject): Unit =
    try observe(kind, data)
    catch { case _: Throwable => () }
}
