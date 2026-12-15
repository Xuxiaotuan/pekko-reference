package cn.xuyinyin.magic.cdc.capture.postgres

import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, MySQLCdcSourceConfig}
import cn.xuyinyin.magic.cdc.model.{
  CdcCapturedBatch,
  CdcMetrics,
  CdcOperation,
  ExecutionFailure,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcSourcePosition,
  PushedCaptureGroup
}
import cn.xuyinyin.magic.cdc.schema.CdcTableSchema
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureWake
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureTableGraphAccess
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
import cn.xuyinyin.magic.cdc.telemetry.{CdcTraceContext, WormholeHeartbeatDatamarker}

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.control.NonFatal

/**
 * Normalized logical-replication WAL event consumed by [[PostgresLogicalCaptureEngine]].
 */
sealed trait PostgresWalEvent {
  def lsn: Long
  def xid: Long
}

object PostgresWalEvent {
  final case class RowChange(
      lsn: Long,
      xid: Long,
      rowOrdinal: Int,
      table: String,
      op: CdcOperation,
      key: JsObject,
      before: Option[JsObject],
      after: Option[JsObject],
      tsMillis: Option[Long] = None)
      extends PostgresWalEvent

  final case class ControlInsert(
      lsn: Long,
      xid: Long,
      rowOrdinal: Int,
      operationId: String,
      action: String,
      tableName: String,
      generation: String)
      extends PostgresWalEvent

  final case class TransactionCommit(lsn: Long, xid: Long, eventCount: Long) extends PostgresWalEvent
  final case class Truncate(lsn: Long, xid: Long, rowOrdinal: Int, tables: Vector[String]) extends PostgresWalEvent
}

/** Pluggable WAL slot feeder (backed by `pg_logical_slot_peek_changes` in production or deterministic test streams). */
trait PostgresWalStreamSource extends AutoCloseable {
  def prepare(): Unit = ()
  def start(onBatch: (Vector[PostgresWalEvent], () => Unit) => Unit): Future[Done]
}

object PostgresWalStreamSource {
  val idle: PostgresWalStreamSource = new PostgresWalStreamSource {
    private val done                                                                          = Promise[Done]()
    override def start(onBatch: (Vector[PostgresWalEvent], () => Unit) => Unit): Future[Done] = done.future
    override def close(): Unit = { done.trySuccess(Done); () }
  }
}

/**
 * Multi-source `SourceCaptureEngine` implementation for PostgreSQL Logical Replication WAL
 * (`wal2json` / `test_decoding` logical slot via `pg_logical_slot_peek_changes`; binary `pgoutput` is not implemented).
 *
 * Upholds the exact same `L` + Artery fast-path + prefix `ACK` invariants as [[cn.xuyinyin.magic.cdc.capture.mysql.SharedMySQLCapture]]:
 *   1. **Single-writer fencing**: acquires session-scoped PostgreSQL advisory lock (`pg_try_advisory_lock`).
 *   2. **Unified `L` & Artery frames**: encodes WAL row changes (including primary-key migrations `pk.d + pk.c`)
 *      and `pekko_capture_control` fences (`B / K / LOW / HIGH / F`) into `MySQLCaptureStore`, emitting
 *      `PushedCaptureGroup` fast-path batches with `prevSubscriptionSeq` pointers to `TableActor` shards.
 *   3. **Prefix-ordered LSN advancement**: invokes the WAL slot's commit callback (`pg_replication_slot_advance`)
 *      strictly after `store.coverSequence` persists the contiguous `ACK` chain in `L`.
 */
final class PostgresLogicalCaptureEngine(
    source: MySQLCdcSourceConfig,
    val store: MySQLCaptureStore,
    walSource: PostgresWalStreamSource = PostgresWalStreamSource.idle,
    openSourceOverride: Option[() => Connection] = None,
    ownerLockName: Option[String] = None,
    onGroupsAppended: Vector[PushedCaptureGroup] => Unit = _ => (),
    autoDiscoverSchemas: Boolean = false,
    strictFullImages: Boolean = false)
    extends cn.xuyinyin.magic.cdc.sharedlog.client.CaptureControlClient with SourceCaptureEngine {

  require(source.connectorId == store.captureId, "postgres capture namespace mismatch")

  private val attemptId        = UUID.randomUUID().toString
  private val lockKey          = ownerLockName.getOrElse("pekko_pg_capture_" + store.captureId)
  private val tableGraphAccess = new CaptureTableGraphAccess(store, source.database)

  private val started     = new AtomicBoolean(false)
  private val ready       = new AtomicBoolean(false)
  private val stopping    = new AtomicBoolean(false)
  private val closed      = new AtomicBoolean(false)
  private val gcFlights   = new AtomicInteger(0)
  private val error       = new AtomicReference[Throwable](null)
  private val commandLock = new AnyRef

  @volatile private var ownerConn: Connection = null
  @volatile private var profileSeq: Long      = 0L
  @volatile private var lastAckSeq: Long      = 0L

  private val pendingMarkers     = mutable.Map.empty[Long, (String, String, String, String, CapturePoint)]
  private val lastPushedSeqBySub = mutable.Map.empty[String, Long]

  private def openSource(): Connection = openSourceOverride match {
    case Some(f) => f()
    case None =>
      val url = s"jdbc:postgresql://${source.host}:${source.port}/${source.database}?connectTimeout=5&socketTimeout=30"
      DriverManager.getConnection(url, source.username, source.password)
  }

  private def walPoint(lsn: Long, ordinal: Int): CapturePoint =
    CapturePoint(f"pg-wal.${lsn >>> 32}%010d", lsn, ordinal)

  private def lsnOffsetJson(lsn: Long): String =
    MySQLCdcGroup.canonical(
      JsObject("server" -> JsString(source.connectorId), "lsn" -> JsNumber(lsn), "dialect" -> JsString("postgres")))

  override def start(): Future[Done] = commandLock.synchronized {
    require(started.compareAndSet(false, true), "postgres capture already started")
    try {
      ownerConn = openSource()
      acquireAdvisoryFence(ownerConn)
      ensureControlTable(ownerConn)
      if (strictFullImages) walSource.prepare()
      if (autoDiscoverSchemas) {
        PostgresSlotWalStreamSource.discoverCatalogSchemas(ownerConn, store, includeNumericScale = strictFullImages)
      }
      val profile = JsObject(
        "version"       -> JsNumber(1),
        "dialect"       -> JsString("postgres"),
        // A v1 poll-relative ordinal must never be silently mixed with the new identity.
        // rememberProfile rejects a conflicting lineage before any new WAL is consumed.
        "rowOrdinal"    -> JsString("transaction-before-filter-v2"),
        "database"      -> JsString(source.database),
        "sourceLineage" -> JsString(store.lineage),
        "maxLogBytes"   -> JsNumber(store.maxBytes),
        "decoder" -> JsString(
          if (strictFullImages) CdcCaptureSettings.PostgresCtidDecoder else "postgres-logical-wal/capture-v1")
      )
      profileSeq = store.rememberProfile(profile.compactPrint)
      val initOffset = lsnOffsetJson(0L)
      lastAckSeq = store.coverSequence(initOffset, Vector(profileSeq))
      ready.set(true)

      val running = walSource.start((events, commitSlot) => acceptWalBatch(events, commitSlot))
      running.failed.foreach { err =>
        error.compareAndSet(null, err)
        ready.set(false)
      }(ExecutionContext.parasitic)
      running
    } catch {
      case e: Throwable =>
        error.compareAndSet(null, e)
        if (strictFullImages) walSource.close()
        closeOwnerQuietly()
        throw e
    }
  }

  private def acquireAdvisoryFence(conn: Connection): Unit = {
    val dbProd = conn.getMetaData.getDatabaseProductName.toLowerCase
    if (dbProd.contains("postgresql")) {
      val ps = conn.prepareStatement("SELECT pg_try_advisory_lock(hashtext(?))")
      try {
        ps.setString(1, lockKey)
        val rs = ps.executeQuery()
        try {
          require(rs.next() && rs.getBoolean(1), s"another PostgresLogicalCaptureEngine owns $lockKey")
        } finally rs.close()
      } finally ps.close()
    }
  }

  private def ensureControlTable(conn: Connection): Unit = {
    val st = conn.createStatement()
    try {
      st.executeUpdate("""CREATE TABLE IF NOT EXISTS pekko_capture_control(
                         |  operation_id VARCHAR(128) PRIMARY KEY,
                         |  action       VARCHAR(32) NOT NULL,
                         |  table_name   VARCHAR(128) NOT NULL,
                         |  generation   VARCHAR(128) NOT NULL
                         |)""".stripMargin)
      ()
    } finally st.close()
  }

  def rememberTableSchema(table: String, canonicalSchemaJson: String): String = commandLock.synchronized {
    store.rememberSchema(table, canonicalSchemaJson).id
  }

  private[cdc] def acceptWalBatch(events: Vector[PostgresWalEvent], commitSlot: () => Unit): Unit =
    commandLock.synchronized {
      require(!closed.get() && !stopping.get(), "postgres capture stopping or closed")
      failure.foreach(throw _)
      if (events.isEmpty) {
        commitSlot()
      } else {
        val refs         = mutable.Set[Long](profileSeq)
        val stagedGroups = Vector.newBuilder[MySQLCdcGroup]
        val routeCache   = mutable.Map.empty[String, Vector[CaptureSubscription]]
        val pkColsCache  = mutable.Map.empty[String, Vector[String]]
        val strictSchemas = mutable.Map.empty[(String, String), CdcTableSchema]

        def routesAt(table: String, point: CapturePoint): Vector[CaptureSubscription] =
          routeCache.getOrElseUpdate(table, store.routesFor(table)).filter(_.accepts(point))

        def normalizeFullImages(
            table: String,
            schemaId: String,
            op: CdcOperation,
            before: Option[JsObject],
            after: Option[JsObject]): Option[JsObject] = {
          val schema = strictSchemas.getOrElseUpdate(
            table -> schemaId, CdcTableSchema.parse(store.schemaVersion(table, schemaId).definition))
          if (op != CdcOperation.Delete) {
            require(
              after.exists(image => image.fields.keySet == schema.byName.keySet &&
                schema.columns.forall(c => c.optional || image.fields(c.name) != JsNull)),
              s"PostgreSQL CTID requires a complete WAL after image for $table")
          }
          if (op == CdcOperation.Create) None
          else {
            val old = before.getOrElse(throw new IllegalArgumentException(s"PostgreSQL CTID missing WAL before image for $table"))
            require(
              old.fields.keySet.subsetOf(schema.byName.keySet) && schema.columns.forall(c =>
                (c.optional && !schema.primaryKeyColumns.contains(c.name)) || old.fields.get(c.name).exists(_ != JsNull)),
              s"PostgreSQL CTID requires REPLICA IDENTITY FULL WAL before images for $table")
            // test_decoding omits NULL attributes from the logged old tuple.
            Some(JsObject(schema.columns.map(c => c.name -> old.fields.getOrElse(c.name, JsNull)).toMap))
          }
        }

        def resolveSchemaPks(tbl: String): Vector[String] =
          pkColsCache.getOrElseUpdate(
            tbl,
            store
              .schema(tbl)
              .flatMap { s =>
                scala.util
                  .Try(
                    s.definition.parseJson.asJsObject
                      .fields("primaryKeyColumnNames")
                      .asInstanceOf[JsArray]
                      .elements
                      .collect { case JsString(col) if col.nonEmpty => col }
                      .toVector)
                  .toOption
              }
              .getOrElse(Vector.empty))

        def flushStaged(): Unit = {
          val batch = stagedGroups.result()
          if (batch.nonEmpty) {
            stagedGroups.clear()
            val appended = store.appendBatchWithMeta(batch)
            val traceTp  = Some(CdcTraceContext.newTraceparent())
            val pushed   = Vector.newBuilder[PushedCaptureGroup]
            appended.foreach { case (_, metaOpt) =>
              val meta = metaOpt.getOrElse(throw new IllegalStateException("postgres group lost durable route"))
              val prev = lastPushedSeqBySub.getOrElse(meta.subscriptionId, 0L)
              lastPushedSeqBySub.update(meta.subscriptionId, meta.sequence)
              pushed += meta.copy(prevSubscriptionSeq = prev, traceparent = traceTp)
              refs += meta.sequence
            }
            val toPush = pushed.result()
            if (toPush.nonEmpty) {
              try onGroupsAppended(toPush)
              catch { case NonFatal(_) => () } // swallowed: push hint; the reader falls back to polling the slot
            }
          }
        }

        events.foreach {
          case PostgresWalEvent.RowChange(lsn, _, ord, table, op, key, beforeImage, after, ts) =>
            val pt      = walPoint(lsn, ord)
            val matched = routesAt(table, pt)
            require(matched.size <= 1, "overlapping postgres routing intervals")
            if (matched.nonEmpty) {
              val before = if (strictFullImages) normalizeFullImages(table, matched.head.schemaId, op, beforeImage, after)
                else beforeImage
              val pos = MySQLCdcSourcePosition(
                source.connectorId,
                source.database,
                table,
                snapshot = false,
                Some(pt.file),
                Some(pt.position),
                Some(pt.row),
                ts
              )
              val schemaPks = resolveSchemaPks(table)
              val effectiveKey =
                if (schemaPks.nonEmpty) {
                  val keySource = if (op == CdcOperation.Delete) before.getOrElse(key) else after.getOrElse(key)
                  if (schemaPks.forall(keySource.fields.contains))
                    JsObject(schemaPks.map(k => k -> keySource.fields(k)).toMap)
                  else key
                } else key
              if (op == CdcOperation.Update && before.nonEmpty && after.nonEmpty && {
                  val pkFields = effectiveKey.fields.keySet
                  val oldKey   = JsObject(before.get.fields.view.filterKeys(pkFields.contains).toMap)
                  oldKey != effectiveKey
                }) {
                val pkFields = effectiveKey.fields.keySet
                val oldKey   = JsObject(before.get.fields.view.filterKeys(pkFields.contains).toMap)
                val delEnv   = MySQLCdcEnvelope(1, CdcOperation.Delete, oldKey, before, None, pos)
                val crtEnv   = MySQLCdcEnvelope(1, CdcOperation.Create, effectiveKey, None, after, pos)
                val gid      = MySQLCdcGroup.id(store.protocol, delEnv)
                stagedGroups += MySQLCdcGroup(gid, Vector("pk.d" -> delEnv, "pk.c" -> crtEnv))
              } else {
                val env = MySQLCdcEnvelope(1, op, effectiveKey, before, after, pos)
                val gid = MySQLCdcGroup.id(store.protocol, env)
                stagedGroups += MySQLCdcGroup(gid, Vector(("single." + op.code) -> env))
              }
            }

          case PostgresWalEvent.Truncate(lsn, _, ord, tables) =>
            val point = walPoint(lsn, ord)
            val routed = tables.filter(table => routesAt(table, point).nonEmpty)
            require(routed.isEmpty, s"PostgreSQL CTID cannot replay TRUNCATE for ${routed.mkString(", ")}")

          case PostgresWalEvent.ControlInsert(lsn, xid, ord, opId, action, tbl, gen) =>
            flushStaged()
            routeCache.clear()
            require(
              Set("SUBSCRIBE", "STOP", "LOW", "HIGH", "F", "WAKE", "HEARTBEAT", "V_BEGIN", "V_END").contains(action),
              s"unknown action: $action")
            if (action == "WAKE") {
              require(store.validWake(opId, tbl, gen), "invalid postgres wake marker")
            } else if (action == "HEARTBEAT") {
              val decoded = WormholeHeartbeatDatamarker
                .decodeEpochMs(opId, tbl, gen)
                .getOrElse(throw new IllegalArgumentException("invalid postgres heartbeat datamarker"))
              CdcMetrics.recordFreshnessWatermark(decoded._1, decoded._2)
            } else {
              val intentOpt =
                if (action == "SUBSCRIBE" || action == "STOP")
                  store.markerIntent(opId, tbl, gen, action == "STOP").map(_.requestId)
                else
                  store.fenceIntent(opId, tbl, gen).map { case (f, _) =>
                    require(f.action == action, "fence action mismatch")
                    f.id
                  }
              intentOpt.foreach { intentId =>
                pendingMarkers(xid) = (intentId, tbl, gen, action, walPoint(lsn, ord))
              }
            }

          case PostgresWalEvent.TransactionCommit(lsn, xid, eventCount) =>
            flushStaged()
            routeCache.clear()
            pendingMarkers.remove(xid).foreach { case (intentId, tbl, gen, action, pt) =>
              require(eventCount == 1L, "postgres control marker requires dedicated transaction")
              val cursor = lsnOffsetJson(lsn)
              if (action == "SUBSCRIBE" || action == "STOP") {
                val sub = store.subscription(intentId).getOrElse(throw new IllegalArgumentException("missing intent"))
                require(sub.table == tbl && sub.generation == gen, "postgres marker intent conflict")
                store.bind(intentId, pt, cursor, action == "STOP")
                store.barrierSequence(intentId, action == "STOP").foreach(refs.add)
              } else {
                refs += store.bindFence(intentId, pt, cursor)
              }
            }
        }

        flushStaged()
        val endLsn = events.last.lsn
        lastAckSeq = store.coverSequence(lsnOffsetJson(endLsn), refs.toVector)
        commitSlot()
      }
    }

  override def subscribe(id: String, table: String, generation: String): CaptureSubscription =
    commandLock.synchronized {
      requireReady()
      store.subscription(id) match {
        case Some(existing) =>
          require(existing.table == table && existing.generation == generation, "subscription conflict")
          existing
        case None =>
          val schema = store
            .schema(table)
            .orElse {
              val conn = openSource()
              try PostgresSlotWalStreamSource.discoverCatalogSchemas(conn, store, includeNumericScale = strictFullImages)
              catch { case NonFatal(_) => 0 }
              finally conn.close()
              store.schema(table)
            }
            .getOrElse(throw new IllegalArgumentException(s"BLOCKED_SCHEMA: $table not ready"))
          val anchor = store.frontier.getOrElse(lsnOffsetJson(0L))
          val sub    = store.registerAnchored(id, table, generation, schema.id, anchor)
          if (sub.status == "B_PENDING") {
            writeControl(store.markerId(sub.requestId, stop = false), "SUBSCRIBE", sub.table, sub.generation)
          }
          sub
      }
    }

  override def unsubscribe(id: String): Unit = commandLock.synchronized {
    requireReady()
    val sub = store.subscription(id).get
    if (sub.status == "CAPTURE_READY") {
      writeControl(store.markerId(sub.requestId, stop = true), "STOP", sub.table, sub.generation)
    }
  }

  override def cancelPending(id: String): Unit = commandLock.synchronized {
    requireReady()
    store.cancelPending(id)
  }

  override def requestFence(id: String, subscriptionId: String, action: String, context: String): CaptureFence =
    commandLock.synchronized {
      requireReady()
      store.fence(id).filter(_.sequence.nonEmpty).getOrElse {
        val reg = store.registerFence(id, subscriptionId, action, context)
        if (reg.sequence.isEmpty) {
          val sub = store.subscription(subscriptionId).get
          writeControl(store.fenceOperation(id), action, sub.table, sub.generation)
        }
        reg
      }
    }

  override def pulseStartupWake(bootId: String, slot: Int): Boolean = commandLock.synchronized {
    if (!started.get() || stopping.get() || closed.get() || ready.get() || slot < 0 || slot >= CaptureWake.MaxAttempts)
      false
    else {
      val clean = bootId.replaceAll("[^A-Za-z0-9-]", "").take(64)
      if (clean.isEmpty) false
      else {
        writeControl(
          CaptureWake.operation(store.captureId, clean, slot),
          "WAKE",
          CaptureWake.table(store.captureId),
          CaptureWake.generation(clean, slot))
        true
      }
    }
  }

  private def writeControl(operation: String, action: String, table: String, generation: String): Unit = {
    val conn = openSource()
    try {
      conn.setAutoCommit(false)
      val dbProd = conn.getMetaData.getDatabaseProductName.toLowerCase
      val sql =
        if (dbProd.contains("mysql"))
          "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON DUPLICATE KEY UPDATE operation_id = operation_id"
        else if (dbProd.contains("h2"))
          "MERGE INTO pekko_capture_control KEY(operation_id) VALUES(?, ?, ?, ?)"
        else
          "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON CONFLICT (operation_id) DO NOTHING"
      val ps = conn.prepareStatement(sql)
      try {
        ps.setString(1, operation)
        ps.setString(2, action)
        ps.setString(3, table)
        ps.setString(4, generation)
        ps.executeUpdate()
      } finally ps.close()
      conn.commit()
    } finally conn.close()
  }

  private def requireReady(): Unit = {
    require(!closed.get() && !stopping.get(), "postgres capture closed")
    failure.foreach(throw _)
    if (!ready.get()) throw new CaptureAdmissionException("CAPTURE_STARTING")
  }

  override def withGcTransaction[A](body: => A): A = {
    gcFlights.synchronized {
      require(!stopping.get() && failure.isEmpty, "GC capture attempt is stopping or unhealthy")
      gcFlights.incrementAndGet()
    }
    var release = true
    try body
    catch {
      case NonFatal(e) =>
        if (!ExecutionFailure.from(e, "postgres-capture-gc").releaseConfirmed) {
          release = false
          error.compareAndSet(null, e)
        }
        throw e
    } finally if (release) gcFlights.decrementAndGet()
  }

  override def bootstrapReady: Boolean             = ready.get() && !stopping.get() && !closed.get() && failure.isEmpty
  override def streamingConnected: Option[Boolean] = Some(bootstrapReady)
  override def failure: Option[Throwable]          = Option(error.get())

  override def cachedStartupEvidence: CaptureStartupEvidence = startupEvidence

  override def startupEvidence: CaptureStartupEvidence = {
    val phase =
      if (stopping.get() || closed.get()) "STOPPING"
      else if (failure.nonEmpty) "FAILED"
      else if (ready.get()) "ADMISSION_READY"
      else "STARTING"
    CaptureStartupEvidence(
      runtimeAttemptId = attemptId,
      phase = phase,
      reasonCode = if (phase == "ADMISSION_READY") None else Some(phase),
      loadedCheckpoint = "COMPLETE",
      snapshot = "NOT_RUNNING",
      currentCheckpoint = "COMPLETE",
      ackFloor = lastAckSeq,
      durableAck = lastAckSeq,
      confirmedAck = lastAckSeq
    )
  }

  override def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) =
    tableGraphAccess.tableSourceWithPush(
      subscriptionId,
      sourceNodeId,
      executionId,
      after,
      sequence,
      batchSize,
      consumerId)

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

  override def requestClose(): Future[CaptureReleaseEvidence] = {
    stopping.set(true)
    ready.set(false)
    walSource.close()
    closeOwnerQuietly()
    closed.set(true)
    Future.successful(releaseEvidence)
  }

  override def refreshRelease(): Future[CaptureReleaseEvidence] = requestClose()

  override def releaseEvidence: CaptureReleaseEvidence = {
    val done = closed.get() && gcFlights.get() == 0
    CaptureReleaseEvidence(
      attemptId,
      "",
      bootstrapReady,
      if (done) "CONFIRMED" else "IN_USE",
      if (done) "CONFIRMED" else "IN_USE",
      ownerReleased = done,
      reusable = done,
      if (done) None else Some("CLOSE_NOT_REQUESTED"),
      System.currentTimeMillis()
    )
  }

  private def closeOwnerQuietly(): Unit =
    if (ownerConn != null) {
      try ownerConn.close()
      catch { case NonFatal(_) => () } // swallowed: closing the owner connection; the reference is nulled either way so it cannot be reused
      ownerConn = null
    }

  override def close(): Unit = {
    requestClose()
    ()
  }
}
