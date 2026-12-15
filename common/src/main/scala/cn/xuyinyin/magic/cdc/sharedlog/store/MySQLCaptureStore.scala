package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.{DeadlockRetry, FencedJdbc}
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalProgressVerifier}
import cn.xuyinyin.magic.cdc.model.{CdcFastJson, CdcMetrics, MySQLCdcGroup, MySQLCdcGroupProtocol, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.ack.{CaptureAckChainStore, CaptureConsumerStore, CaptureWake}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
import cn.xuyinyin.magic.cdc.sharedlog.wal.PekkoWalPrimaryLog
import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import spray.json._

import java.nio.charset.StandardCharsets
import java.sql.Connection
import scala.collection.mutable

/**
 * Durable, `RANGE(seq)`-partitioned append-only shared capture log (`L`: `pekko_capture_log`).
 *
 * Serves as the decoupling backbone between the single upstream binlog/WAL capture session (`D`)
 * and independent per-table virtual-actor consumers (`TableActor`), upholding the four-domain
 * recovery partial order (`T < J < L < D`) without distributed XA or cross-table barriers:
 *   - [[CaptureStoreSchema]]        : DDL initialization, rolling `RANGE(seq)` sentinel partition, and lineage checks.
 *   - [[CaptureSubscriptionStore]]  : Dynamic per-table intervals `[B, K)`, quotas, and snapshot fences (`LOW/HIGH/F`).
 *   - [[CaptureAckChainStore]]      : Cryptographic `ACK` ancestry proofs, $O(1)$ startup anchor folding, and GC.
 *   - [[CaptureConsumerStore]]      : Per-table watermarks (`observed_floor` / `journal_floor`) and Zombie-Worker fencing.
 */
final class MySQLCaptureStore(
    open: () => Connection,
    val captureId: String,
    val lineage: String,
    val maxBytes: Long,
    val partitionStep: Long = CaptureLogPartitionManager.DefaultPartitionStep,
    val primaryWal: Option[PekkoWalPrimaryLog] = None,
    val walBacked: Boolean = false) {
  require(captureId.matches("[A-Za-z0-9_-]{1,64}") && lineage.nonEmpty && maxBytes > 0 && partitionStep >= 16L)

  val protocol: MySQLCdcGroupProtocol = MySQLCdcGroupProtocol(captureId, "capture-v1", lineage)
  private val lastSubSeqCache         = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()
  private val walTableMetaCache       = new java.util.concurrent.ConcurrentHashMap[String, MySQLCaptureStore.WalTableMeta]()
  private val walAppendLock           = new AnyRef

  private def invalidateWalMeta(): Unit =
    if (primaryWal.isDefined) walTableMetaCache.clear()

  private val jdbc = new FencedJdbc(
    open = open,
    slots = 8,
    statementTimeoutSeconds = 30,
    closeComponent = "capture-store-close",
    wrapCommitUnknown = false,
    acquireErrorMessage = "capture store connection admission timed out"
  )

  private def lockReaderLineage(conn: Connection): Unit = {
    val head =
      jdbc.query(conn, "SELECT lineage FROM pekko_capture_readers WHERE capture_id = ? FOR UPDATE", captureId).head
    require(head("lineage") == lineage, "capture source lineage conflict")
  }

  private def connection[A](f: Connection => A): A = jdbc.connection(f)
  private def tx[A](f: Connection => A): A = DeadlockRetry(jdbc.transactionWithGuard(lockReaderLineage)(f))

  private val ackChainStore = new CaptureAckChainStore(
    captureId = captureId,
    jdbc = jdbc,
    readFrame = frame,
    appendRaw = (c, key, kind, tbl, sub, schema, payload, pt, resume) =>
      appendRaw(c, key, kind, tbl, sub, schema, payload, pt, resume),
    frameDigest = frameDigest
  )

  private val consumerStore: CaptureConsumerStore = new CaptureConsumerStore(
    captureId = captureId,
    lineage = lineage,
    jdbc = jdbc,
    lockReaderLineage = lockReaderLineage,
    findSubscription = (c, id) => subscriptionStore.find(c, id),
    frame = frame,
    walBacked = walBacked || primaryWal.isDefined
  )

  private lazy val subscriptionStore: CaptureSubscriptionStore = new CaptureSubscriptionStore(
    captureId = captureId,
    lineage = lineage,
    jdbc = jdbc,
    readFrame = frame,
    appendRaw = (c, key, kind, tbl, sub, schema, payload, pt, resume) =>
      appendRaw(c, key, kind, tbl, sub, schema, payload, pt, resume),
    protectGcAdmission = consumerStore.protectGcAdmission,
    ackAncestor = ackChainStore.ackAncestor, taskIsTerminal = CaptureSubscriptionStore.taskIsTerminalInControl
  )

  private lazy val querySupport = new CaptureLogQuerySupport(
    captureId = captureId,
    lineage = lineage,
    protocol = protocol,
    jdbc = jdbc,
    lockReaderLineage = lockReaderLineage,
    ackChainStore = ackChainStore,
    subscriptionStore = subscriptionStore,
    checkedFrame = checkedFrame,
    findFence = fence
  )

  def releaseConfirmed: Boolean = jdbc.isReleaseConfirmed

  def location: (String, String) = connection { c =>
    val r = jdbc.query(c, "SELECT @@server_uuid AS uuid, DATABASE() AS db").head
    r("uuid") -> r("db")
  }

  /**
   * Ensures all shared-log tables (`pekko_capture_log`, `pekko_capture_subscriptions`, `pekko_capture_fences`,
   * `pekko_capture_consumers_v1`, `pekko_capture_ack_checkpoints_v1`) exist and match `lineage`.
   */
  def initialize(): Unit = connection { c =>
    CaptureStoreSchema.initialize(jdbc, c, captureId, lineage, partitionStep)
    primaryWal.foreach { wal =>
      val nextSeq = jdbc
        .query(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id = ?", captureId)
        .headOption
        .map(_("next_seq").toLong)
        .getOrElse(1L)
      wal.advanceMinNextSeq(nextSeq)
    }
  }

  private def frameDigest(
      kind: String,
      table: String,
      sub: String,
      schema: String,
      payload: String,
      point: Option[String]): String =
    CdcFastJson.computeFrameDigest(kind, table, sub, schema, payload, point)

  private def advanceLastGroupSeqBatch(c: Connection, updates: Iterable[(String, Long)]): Unit = {
    val nonEmpty = updates.iterator.filter { case (subId, seq) => subId.nonEmpty && seq > 0L }.toVector
    if (nonEmpty.nonEmpty) {
      nonEmpty.grouped(256).foreach { chunk =>
        val cases = chunk
          .map(_ => "WHEN ? THEN CASE WHEN COALESCE(last_group_seq, 0) < ? THEN ? ELSE last_group_seq END")
          .mkString(" ")
        val ids = chunk.map(_ => "?").mkString(",")
        val sql =
          s"UPDATE pekko_capture_subscriptions SET last_group_seq = CASE request_id $cases ELSE last_group_seq END WHERE capture_id = ? AND request_id IN ($ids)"
        val args: Seq[Any] =
          chunk.flatMap { case (subId, m) => Vector[Any](subId, m, m) } ++ Vector[Any](captureId) ++ chunk.map(_._1)
        jdbc.update(c, sql, args: _*)
      }
    }
  }

  private def appendRaw(
      c: Connection,
      key: String,
      kind: String,
      table: String,
      sub: String,
      schema: String,
      payload: String,
      point: Option[CapturePoint] = None,
      resume: String = ""): Long = {
    val digest  = frameDigest(kind, table, sub, schema, payload, point.map(_.json))
    val keyHash = MySQLCdcGroup.hash(key)
    CaptureLogPartitionManager.lookupBySourceKey(jdbc, c, captureId, keyHash) match {
      case Some((seq, existingDigest)) =>
        require(existingDigest == digest, "capture occurrence content conflict")
        if (kind == "GROUP") {
          require(frame(c, seq)("payload") == payload, "capture occurrence payload conflict")
          if (sub.nonEmpty) advanceLastGroupSeqBatch(c, Vector(sub -> seq))
        }
        seq
      case None =>
        val storedPayload = CapturePayloadCodec.encodeStoredPayload(kind, payload)
        val h =
          jdbc.query(c, "SELECT next_seq, used_bytes FROM pekko_capture_readers WHERE capture_id = ?", captureId).head
        val seq   = math.max(h("next_seq").toLong, primaryWal.map(_.currentNextSeq).getOrElse(0L))
        val bytes = storedPayload.getBytes(StandardCharsets.UTF_8).length.toLong + resume.length + 256L
        require(BigInt(h("used_bytes").toLong) + BigInt(bytes) <= BigInt(maxBytes), "capture log capacity exhausted")
        jdbc.update(
          c,
          "INSERT INTO pekko_capture_log VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
          captureId,
          seq,
          keyHash,
          kind,
          table,
          sub,
          schema,
          storedPayload,
          digest,
          point.map(_.json).orNull,
          resume)
        jdbc.update(
          c,
          "UPDATE pekko_capture_readers SET next_seq = ?, used_bytes = used_bytes + ? WHERE capture_id = ?",
          seq + 1L,
          bytes,
          captureId)
        primaryWal.foreach(_.advanceMinNextSeq(seq + 1L))
        if (kind == "GROUP" && sub.nonEmpty) advanceLastGroupSeqBatch(c, Vector(sub -> seq))
        seq
    }
  }

  private def frame(c: Connection, sequence: Long): Map[String, String] = {
    val raw = CaptureLogPartitionManager
      .lookupFrameRow(jdbc, c, captureId, sequence)
      .getOrElse(throw new IllegalArgumentException(CaptureAckChainStore.MissingFrameMessage))
    checkedFrame(raw)
  }

  private def checkedFrame(raw: Map[String, String]): Map[String, String] = {
    val decoded = raw.updated("payload", CapturePayloadCodec.decodeStoredPayload(raw("payload")))
    val actual = frameDigest(
      decoded("kind"),
      decoded("table_name"),
      decoded("subscription_id"),
      decoded("schema_id"),
      decoded("payload"),
      Option(decoded("point_json")))
    require(actual == decoded("digest"), "capture frame corrupted")
    decoded
  }

  def rememberProfile(profile: String): Long = tx { c =>
    val canonical  = MySQLCdcGroup.canonical(profile.parseJson)
    val legacyHash = MySQLCdcGroup.hash("capture-profile")
    val legacyOpt  = CaptureLogPartitionManager.lookupBySourceKey(jdbc, c, captureId, legacyHash)
    legacyOpt.foreach { case (seq, _) =>
      val prevFields = frame(c, seq)("payload").parseJson.asJsObject.fields - "maxLogBytes"
      val currFields = canonical.parseJson.asJsObject.fields - "maxLogBytes"
      require(prevFields == currFields, "capture occurrence content conflict")
    }
    val key = legacyOpt match {
      case None                                                    => "capture-profile"
      case Some((seq, _)) if frame(c, seq)("payload") == canonical => "capture-profile"
      case Some(_)                                                 => "capture-profile:" + MySQLCdcGroup.hash(canonical)
    }
    appendRaw(c, key, "PROFILE", "", "", "", canonical)
  }

  private[cdc] def captureDecoder: Option[String] = connection { c =>
    CaptureLogPartitionManager.lookupBySourceKey(jdbc, c, captureId, MySQLCdcGroup.hash("capture-profile"))
      .flatMap { case (sequence, _) =>
        frame(c, sequence)("payload").parseJson.asJsObject.fields.get("decoder").collect { case JsString(decoder) => decoder }
      }
  }

  private[cdc] def proofFrame(c: Connection, sequence: Long): Map[String, String] = frame(c, sequence)
  private[cdc] def proofOffsetKey(offset: String): String                         = ackChainStore.offsetKey(offset)

  // --- Consumer Watermark Delegation ---
  private[magic] def registerConsumer(
      consumer: String,
      kind: String,
      subscription: String,
      node: String,
      resume: Long): Unit =
    consumerStore.registerConsumer(consumer, kind, subscription, node, resume)
  private[magic] def projectConsumerJournal(
      consumer: String,
      kind: String,
      subscription: String,
      node: String,
      floor: Long,
      revision: Long,
      checkpointId: String): Unit =
    consumerStore.projectConsumerJournal(consumer, kind, subscription, node, floor, revision, checkpointId)
  private[magic] def discoveryComplete: Boolean = consumerStore.discoveryComplete
  private[magic] def projectBootstrapVerified(
      consumer: String,
      subscription: String,
      generation: String,
      definition: String,
      receipt: BootstrapJournal.PersistedProgress,
      verifier: BootstrapJournalProgressVerifier): Unit =
    consumerStore.projectBootstrapVerified(consumer, subscription, generation, definition, receipt, verifier)

  // --- Schema Version Management ---

  def schemaSequence(table: String, id: String): Long = connection { c =>
    val keyHash = MySQLCdcGroup.hash(s"schema:$table:$id")
    CaptureLogPartitionManager
      .lookupBySourceKey(jdbc, c, captureId, keyHash)
      .getOrElse(throw new NoSuchElementException(s"missing schema sequence for $table:$id"))
      ._1
  }

  def validatePosition(id: String, sequence: Long): Unit =
    if (walBacked || primaryWal.isDefined) {
      require(id.nonEmpty && sequence > 0L, "checkpoint does not reference a valid WAL subscription sequence")
    } else {
      connection { c =>
        val r = frame(c, sequence)
        require(
          r("kind") == "GROUP" && r("subscription_id") == id,
          "checkpoint does not reference a retained subscription group")
      }
    }

  def dropSchema(table: String, fenceAt: Option[(CapturePoint, String)] = None): Long = {
    val seq = tx { c =>
      val affectedSub = subscriptionStore.isolateDestructiveDdl(c, table, fenceAt)
      val nextSeq =
        jdbc.query(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id = ?", captureId).head("next_seq")
      val s = appendRaw(c, s"drop:$table:$nextSeq", "SCHEMA_DROP", table, affectedSub, "", table)
      jdbc.update(c, "DELETE FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?", captureId, table)
      s
    }
    verifiedSchemasCache.synchronized {
      val it = verifiedSchemasCache.keySet().iterator()
      while (it.hasNext) {
        if (it.next()._1 == table) it.remove()
      }
    }
    invalidateWalMeta()
    seq
  }

  def truncateTable(table: String, point: CapturePoint, resume: String): Long = {
    val seq = tx { c =>
      val affectedSub = subscriptionStore.isolateDestructiveDdl(c, table, Some((point, resume)))
      if (affectedSub.isEmpty) 0L
      else {
        val nextSeq =
          jdbc.query(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id = ?", captureId).head("next_seq")
        appendRaw(c, s"truncate:$table:$nextSeq", "SCHEMA_DROP", table, affectedSub, "", "TRUNCATE:" + table)
      }
    }
    invalidateWalMeta()
    seq
  }

  def isDestructivelyFenced(subscriptionId: String): Boolean =
    connection(c => subscriptionStore.isDestructivelyFenced(c, subscriptionId))

  def barrierSequence(id: String, stop: Boolean): Option[Long] = connection { c =>
    val keyHash = MySQLCdcGroup.hash((if (stop) "K:" else "B:") + id)
    CaptureLogPartitionManager.lookupBySourceKey(jdbc, c, captureId, keyHash).map(_._1)
  }

  // Content-addressed cache of verified `(table, schemaId) -> CaptureSchema` frames (`schemaId == SHA-256(canonical)`).
  private val verifiedSchemasCache =
    new java.util.LinkedHashMap[(String, String), CaptureSchema](512, 0.75f, true) {
      override protected def removeEldestEntry(
          eldest: java.util.Map.Entry[(String, String), CaptureSchema]): Boolean = size() > 16384
    }

  private def lookupCachedSchema(table: String, id: String): Option[CaptureSchema] =
    verifiedSchemasCache.synchronized(Option(verifiedSchemasCache.get((table, id))))

  private def rememberVerifiedSchema(schema: CaptureSchema): CaptureSchema = {
    verifiedSchemasCache.synchronized {
      verifiedSchemasCache.put((schema.table, schema.id), schema)
    }
    schema
  }

  def rememberSchema(table: String, definition: String): CaptureSchema = {
    val saved = tx { c =>
      val canonical = MySQLCdcGroup.canonical(definition.parseJson)
      val id        = MySQLCdcGroup.hash(canonical)
      appendRaw(c, s"schema:$table:$id", "SCHEMA", table, "", id, canonical)
      val upsertSql =
        if (CaptureLogPartitionManager.isMySql(c))
          """INSERT INTO pekko_capture_schemas VALUES(?, ?, ?, ?)
            |ON DUPLICATE KEY UPDATE schema_id = VALUES(schema_id), definition = VALUES(definition)""".stripMargin
        else
          "MERGE INTO pekko_capture_schemas KEY(capture_id, table_name) VALUES(?, ?, ?, ?)"
      jdbc.update(c, upsertSql, captureId, table, id, canonical)
      CaptureSchema(table, id, canonical)
    }
    invalidateWalMeta()
    rememberVerifiedSchema(saved)
  }

  private def schemaVersionOn(c: Connection, table: String, id: String): CaptureSchema =
    lookupCachedSchema(table, id).getOrElse {
      val keyHash = MySQLCdcGroup.hash(s"schema:$table:$id")
      val (seq, _) = CaptureLogPartitionManager
        .lookupBySourceKey(jdbc, c, captureId, keyHash)
        .getOrElse(throw new IllegalArgumentException("sealed capture schema missing"))
      val f = frame(c, seq)
      val valid =
        f("kind") == "SCHEMA" &&
          f("table_name") == table &&
          f("schema_id") == id &&
          MySQLCdcGroup.hash(f("payload")) == id
      require(valid, "sealed schema binding conflict")
      rememberVerifiedSchema(CaptureSchema(table, id, f("payload")))
    }

  def schemaVersion(table: String, id: String): CaptureSchema =
    lookupCachedSchema(table, id).getOrElse(connection(schemaVersionOn(_, table, id)))

  def schema(table: String): Option[CaptureSchema] = connection { c =>
    jdbc
      .query(c, "SELECT * FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?", captureId, table)
      .headOption
      .map { r =>
        val sealedSchema = schemaVersionOn(c, table, r("schema_id"))
        require(sealedSchema.definition == r("definition"), "capture schema registry conflict")
        sealedSchema
      }
  }

  // --- Subscription & Fence Delegation ---

  private[cdc] def subscriptionStatuses(ids: Vector[String]): Map[String, String] =
    querySupport.subscriptionStatuses(ids)
  private[cdc] def subscriptionsById(ids: Vector[String]): Map[String, CaptureSubscription] = {
    require(ids.size <= BatchMarker.MaxItems, "admission page exceeds limit")
    if (ids.isEmpty) Map.empty
    else connection { c =>
      val keys = ids.map(_ => "?").mkString(",")
      val sql = s"SELECT * FROM pekko_capture_subscriptions WHERE capture_id = ? AND request_id IN ($keys)"
      jdbc.query(c, sql, (captureId +: ids): _*).iterator.map { row =>
        row("request_id") -> subscriptionStore.checked(c, row)
      }.toMap
    }
  }

  /** Screening only. Reconciliation rechecks conflicts and registration rechecks ownership in its transaction. */
  private[cdc] def activeTables(tables: Vector[String]): Set[String] = {
    require(tables.size <= BatchMarker.MaxItems, "admission page exceeds limit")
    if (tables.isEmpty) Set.empty
    else connection { c =>
      val keys = tables.map(_ => "?").mkString(",")
      val sql = s"""SELECT table_name FROM pekko_capture_subscriptions WHERE capture_id = ?
                   |AND table_name IN ($keys) AND status IN ('B_PENDING','CAPTURE_READY')""".stripMargin
      jdbc.query(c, sql, (captureId +: tables): _*).iterator.map(_("table_name")).toSet
    }
  }

  def subscription(id: String): Option[CaptureSubscription] = connection(subscriptionStore.find(_, id))
  def activeSubscription(table: String): Option[CaptureSubscription] = connection(
    subscriptionStore.activeSubscription(_, table))
  def hasActive(table: String): Boolean = connection(subscriptionStore.hasActive(_, table))

  def pendingBIdsAtMostTwo: Vector[String] = connection { c =>
    c.setAutoCommit(false)
    try subscriptionStore.pendingBIdsAtMostTwo(c)
    finally c.rollback()
  }

  private[cdc] def cancelPending(id: String): Unit = {
    tx(subscriptionStore.cancelPending(_, id))
    lastSubSeqCache.remove(id)
    invalidateWalMeta()
    ()
  }

  def markerId(id: String, stop: Boolean): String = subscriptionStore.markerId(id, stop)
  def wakeId(ownerBoot: String): String           = MySQLCdcGroup.hash(s"$captureId|wake|$ownerBoot")

  def validWake(operation: String, table: String, generation: String): Boolean =
    CaptureWake.decode(operation, table, generation).nonEmpty ||
      connection(c => subscriptionStore.wakeOwner(c, operation, table, generation).nonEmpty)

  def markerIntent(operationId: String, table: String, generation: String, stop: Boolean): Option[CaptureSubscription] =
    connection(subscriptionStore.markerIntent(_, operationId, table, generation, stop))

  def register(id: String, table: String, generation: String, schemaId: String): CaptureSubscription = {
    val out = tx(subscriptionStore.register(_, id, table, generation, schemaId, None))
    lastSubSeqCache.remove(id)
    invalidateWalMeta()
    out
  }

  def registerAnchored(
      id: String,
      table: String,
      generation: String,
      schemaId: String,
      offset: String): CaptureSubscription =
    registerAnchoredBatch(Vector((id, table, generation, schemaId)), offset).head

  /** Validate one checkpoint under the lineage lock. A failed page cannot leave a prefix of intents. */
  def registerAnchoredBatch(
      requests: Vector[(String, String, String, String)],
      offset: String): Vector[CaptureSubscription] = {
    require(requests.size <= BatchMarker.MaxItems, "admission page exceeds limit")
    require(requests.map(_._1).distinct.size == requests.size, "duplicate batch request")
    if (requests.isEmpty) Vector.empty
    else {
      querySupport.verifyRouteTable()
      val res = tx { c =>
        val sequence = querySupport.verifiedAckOn(c, offset)
        val key = ackChainStore.offsetKey(offset)
        val ack = frame(c, sequence)
        require(ack("kind") == "ACK" && ack("table_name") == MySQLCdcGroup.hash(key), "anchor ACK changed")
        val anchor = Some((key, sequence, ack("digest")))
        val out = requests.map { case (id, table, generation, schemaId) =>
          subscriptionStore.register(c, id, table, generation, schemaId, anchor)
        }
        out
      }
      requests.foreach { case (id, _, _, _) => lastSubSeqCache.remove(id) }
      invalidateWalMeta()
      res
    }
  }

  def bind(id: String, point: CapturePoint, resume: String, stop: Boolean): CaptureSubscription = {
    val out = tx(subscriptionStore.bind(_, id, point, resume, stop))
    lastSubSeqCache.remove(id)
    invalidateWalMeta()
    out
  }

  /** One transaction for a whole page of subscriptions: see CaptureSubscriptionStore.bindBatch. */
  def bindBatch(
      ids: Vector[(String, CapturePoint, String)],
      stop: Boolean = false): Vector[(String, Option[Long])] = {
    val out = tx(subscriptionStore.bindBatch(_, ids, stop))
    ids.foreach { case (id, _, _) => lastSubSeqCache.remove(id) }
    invalidateWalMeta()
    out
  }

  def route(table: String, p: CapturePoint): Option[CaptureSubscription] = connection { c =>
    val found = subscriptionStore.routes(c, table).filter(_.accepts(p))
    require(found.size <= 1, "overlapping routing intervals")
    found.headOption
  }

  def routesFor(table: String): Vector[CaptureSubscription] =
    connection(subscriptionStore.routes(_, table))

  def fenceOperation(id: String): String = subscriptionStore.fenceOperation(id)

  def registerFence(id: String, subscriptionId: String, action: String, context: String): CaptureFence =
    tx(subscriptionStore.registerFence(_, id, subscriptionId, action, context))

  def registerFenceBatch(requests: Vector[(String, String, String, String)]): Vector[CaptureFence] =
    if (requests.isEmpty) Vector.empty
    else tx(subscriptionStore.registerFenceBatch(_, requests))

  def fencesById(ids: Vector[String]): Map[String, (CaptureFence, CaptureSubscription)] =
    if (ids.isEmpty) Map.empty
    else connection(subscriptionStore.fencesById(_, ids))

  def bindFenceBatch(ids: Vector[String], point: CapturePoint, resume: String): Vector[(String, Long)] =
    if (ids.isEmpty) Vector.empty
    else {
      val out = tx(subscriptionStore.bindFenceBatch(_, ids, point, resume))
      lastSubSeqCache.clear()
      invalidateWalMeta()
      out
    }

  def fence(id: String): Option[CaptureFence] =
    connection(subscriptionStore.fenceOn(_, id))

  /** A covered source marker and durable target progress for all retained groups before it. */
  private[cdc] def verificationCut(
      id: String, subscriptionId: String, consumerId: Option[String] = None): Option[Long] = connection { c =>
    subscriptionStore.fenceOn(c, id)
      .filter(f => f.subscriptionId == subscriptionId && f.action == "V_END" && f.covered)
      .flatMap(_.sequence)
      .filter { cut =>
        val subReady = jdbc
          .query(
            c,
            "SELECT 1 FROM pekko_capture_subscriptions WHERE capture_id=? AND request_id=? AND status='CAPTURE_READY'",
            captureId,
            subscriptionId)
          .nonEmpty
        if (!subReady) false
        else {
          val mysqlMax = jdbc
            .query(
              c,
              """SELECT COALESCE(MAX(l.seq), 0) AS m FROM pekko_capture_log l
                |WHERE l.capture_id=? AND l.subscription_id=? AND l.kind='GROUP' AND l.seq<=?""".stripMargin,
              captureId,
              subscriptionId,
              cut)
            .headOption
            .map(_("m").toLong)
            .getOrElse(0L)
          val walMax = primaryWal.map(_.maxGroupSeqAtOrBefore(subscriptionId, cut)).getOrElse(0L)
          val maxGroupAtCut = math.max(mysqlMax, walMax)
          val observedFloor = jdbc
            .query(
              c,
              """SELECT COALESCE(MAX(p.observed_floor), -1) AS m FROM pekko_capture_consumers_v1 p
                |WHERE p.capture_id=? AND p.subscription_id=? AND p.consumer_kind IN ('BOOTSTRAP','WORKFLOW')
                |AND (?='' OR p.consumer_id=?)""".stripMargin,
              captureId,
              subscriptionId,
              consumerId.getOrElse(""),
              consumerId.getOrElse(""))
            .headOption
            .map(_("m").toLong)
            .getOrElse(-1L)
          maxGroupAtCut <= observedFloor
        }
      }
  }

  /**
   * Reclaims sealed WAL segments strictly below the minimum active consumer `journal_floor` across
   * all non-terminal subscriptions on this capture (P0-2 WAL disk & per-segment RAM GC).
   */
  def reclaimPrimaryWalSegments(): Long =
    primaryWal match {
      case None => 0L
      case Some(wal) =>
        val safeFloorOpt = connection { c =>
          val activeSubs = jdbc
            .query(
              c,
              "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id=? AND status IN ('B_PENDING','CAPTURE_READY')",
              captureId)
            .map(_("request_id"))
          if (activeSubs.isEmpty) {
            Some(wal.store.lastSeq + 1L)
          } else {
            val row = jdbc
              .query(
                c,
                """SELECT COUNT(DISTINCT s.request_id) AS total_subs,
                  |       COUNT(DISTINCT p.subscription_id) AS tracked_subs,
                  |       COALESCE(MIN(p.journal_floor), 0) AS min_floor
                  |FROM pekko_capture_subscriptions s
                  |LEFT JOIN pekko_capture_consumers_v1 p
                  |  ON p.capture_id = s.capture_id AND p.subscription_id = s.request_id
                  |  AND p.consumer_kind IN ('BOOTSTRAP','WORKFLOW')
                  |WHERE s.capture_id = ? AND s.status IN ('B_PENDING','CAPTURE_READY')""".stripMargin,
                captureId)
              .headOption
            row.flatMap { r =>
              val total   = r("total_subs").toLong
              val tracked = r("tracked_subs").toLong
              val minFl   = r("min_floor").toLong
              if (tracked >= total && minFl > 0L) Some(minFl) else None
            }
          }
        }
        safeFloorOpt.map(wal.reclaimUpTo).getOrElse(0L)
    }

  def fenceIntent(operation: String, table: String, generation: String): Option[(CaptureFence, CaptureSubscription)] =
    connection(subscriptionStore.fenceIntent(_, operation, table, generation))

  def bindFence(id: String, point: CapturePoint, resume: String): Long = {
    val out = tx(subscriptionStore.bindFence(_, id, point, resume))
    lastSubSeqCache.clear()
    invalidateWalMeta()
    out
  }

  // --- Group Ingestion (`append` / `appendBatchWithMeta`) ---

  def append(group: MySQLCdcGroup): Option[Long] = {
    var touchedSub = Option.empty[String]
    val out = tx { c =>
      MySQLCdcGroup.validateInMemory(group, protocol)
      val e        = group.members.head._2
      val p        = CapturePoint.from(e)
      val selected = subscriptionStore.routes(c, e.source.table).filter(_.accepts(p))
      require(selected.size <= 1, "overlapping capture intervals")
      selected.headOption.map { s =>
        touchedSub = Some(s.requestId)
        val currentSchemaId = jdbc
          .query(
            c,
            "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?",
            captureId,
            s.table)
          .headOption
          .map(_("schema_id"))
          .getOrElse(s.schemaId)
        appendRaw(
          c,
          "group:" + group.groupId,
          "GROUP",
          s.table,
          s.requestId,
          currentSchemaId,
          group.canonicalJson,
          Some(p))
      }
    }
    touchedSub.foreach(subId => out.foreach(seq => lastSubSeqCache.put(subId, java.lang.Long.valueOf(seq))))
    out
  }

  def appendBatch(groups: Vector[MySQLCdcGroup]): Vector[(String, Option[Long])] =
    appendBatchWithMeta(groups).map { case (gid, opt) => gid -> opt.map(_.sequence) }

  /**
   * Appends a micro-batch of assembled `MySQLCdcGroup` frames into `pekko_capture_log` within a single
   * fenced JDBC transaction, compressing payloads (`Z1:`) and returning push metadata linked via
   * per-subscription `prevSubscriptionSeq` pointers.
   *
   * @param groups ordered batch of complete transaction groups emitted by `MySQLCdcGroupAssembler`
   * @return vector pairing each `groupId` with `Some(PushedCaptureGroup)` when matched by an active
   *         subscription `[B, K]` interval, or `None` when outside active routing intervals
   */
  def appendBatchWithMeta(
      groups: Vector[MySQLCdcGroup],
      alreadyValidated: Boolean = false): Vector[(String, Option[PushedCaptureGroup])] =
    if (groups.isEmpty) Vector.empty
    else appendBatchInternal(groups, alreadyValidated, coverOpt = None)._1

  /**
   * Atomically appends `groups` into `pekko_capture_log`, updates per-subscription `last_group_seq`,
   * records the covering cryptographic `ACK` frame (`priorReferences ++ appendedGroupSeqs`), and
   * advances `(next_seq, used_bytes, frontier)` on `pekko_capture_readers` within a single fenced
   * `state-mysql` transaction.
   */
  def appendBatchAndCover(
      groups: Vector[MySQLCdcGroup],
      coverOffset: String,
      priorReferences: Vector[Long] = Vector.empty,
      alreadyValidated: Boolean = false,
      requireAllRouted: Boolean = false): (Vector[(String, Option[PushedCaptureGroup])], Long) =
    if (groups.isEmpty) {
      require(!requireAllRouted, "group lost its durable route")
      Vector.empty -> tx(ackChainStore.coverSequence(_, coverOffset, priorReferences))
    } else {
      val (out, ackOpt) =
        appendBatchInternal(groups, alreadyValidated, Some((coverOffset, priorReferences, requireAllRouted)))
      out -> ackOpt.get
    }

  private def loadWalTableMeta(table: String): MySQLCaptureStore.WalTableMeta =
    walTableMetaCache.computeIfAbsent(
      table,
      t =>
        connection { c =>
          val routes = subscriptionStore.routes(c, t)
          val schemaIdOpt = jdbc
            .query(
              c,
              "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?",
              captureId,
              t)
            .headOption
            .map(_("schema_id"))
          val subIds = routes.map(_.requestId).distinct
          val fMaxBySub = mutable.Map.empty[String, Long]
          val gMaxBySub = mutable.Map.empty[String, Long]
          if (subIds.nonEmpty) {
            val ph = subIds.map(_ => "?").mkString(",")
            jdbc
              .query(
                c,
                s"SELECT subscription_id, COALESCE(MAX(seq), 0) AS m FROM pekko_capture_fences WHERE capture_id = ? AND action = 'F' AND seq IS NOT NULL AND subscription_id IN ($ph) GROUP BY subscription_id",
                (captureId +: subIds): _*)
              .foreach { r =>
                val m = r("m").toLong
                if (m > 0L) fMaxBySub.update(r("subscription_id"), m)
              }
            jdbc
              .query(
                c,
                s"SELECT request_id, COALESCE(last_group_seq, 0) AS m FROM pekko_capture_subscriptions WHERE capture_id = ? AND request_id IN ($ph)",
                (captureId +: subIds): _*)
              .foreach { r =>
                val m = r("m").toLong
                if (m > 0L) gMaxBySub.update(r("request_id"), m)
              }
          }
          val floors = routes.map { s =>
            val f = math.max(
              gMaxBySub.getOrElse(s.requestId, 0L),
              math.max(fMaxBySub.getOrElse(s.requestId, 0L), s.bSequence.getOrElse(0L)))
            s.requestId -> f
          }.toMap
          MySQLCaptureStore.WalTableMeta(
            routes = routes,
            schemaIdOpt = schemaIdOpt,
            streamingSubs = fMaxBySub.keySet.toSet,
            initialFloors = floors)
        }
    )

  private def appendBatchViaPrimaryWal(
      wal: PekkoWalPrimaryLog,
      groups: Vector[MySQLCdcGroup],
      alreadyValidated: Boolean,
      coverOpt: Option[(String, Vector[Long], Boolean)])
      : Option[(Vector[(String, Option[PushedCaptureGroup])], Option[Long])] = {
    final case class WalRouted(
        groupId: String,
        sub: CaptureSubscription,
        effectiveSchemaId: String,
        sourceKeyHash: String,
        preboundPayload: String,
        digest: String)

    val metas = mutable.Map.empty[String, MySQLCaptureStore.WalTableMeta]
    val subProtocolCache = mutable.Map.empty[String, MySQLCdcGroupProtocol]

    val resolved = Vector.newBuilder[(String, Option[WalRouted])]
    var allStreaming = true

    val it = groups.iterator
    while (it.hasNext && allStreaming) {
      val group = it.next()
      if (!alreadyValidated) MySQLCdcGroup.validateInMemory(group, protocol)
      val e     = group.members.head._2
      val p     = CapturePoint.from(e)
      val meta  = metas.getOrElseUpdate(e.source.table, loadWalTableMeta(e.source.table))
      val selected = meta.routes.filter(_.accepts(p))
      require(selected.size <= 1, "overlapping capture intervals")
      selected.headOption match {
        case None =>
          resolved += (group.groupId -> None)
        case Some(s) =>
          if (!meta.streamingSubs.contains(s.requestId)) {
            // Mid-bootstrap `[B, F)` subscription: fall through to MySQL L so BootstrapRunLoop reads `(B, F]` seamlessly.
            allStreaming = false
          } else {
            val payload           = group.canonicalJson
            val effectiveSchemaId = meta.schemaIdOpt.getOrElse(s.schemaId)
            val subProto =
              subProtocolCache.getOrElseUpdate(s.requestId, MySQLCdcGroupProtocol(s.requestId, s.generation, lineage))
            val preboundPayload =
              CdcFastJson.rebindCanonicalGroup(payload, MySQLCdcGroup.id(subProto, e), group.members)
            val digest        = frameDigest("GROUP", s.table, s.requestId, effectiveSchemaId, payload, Some(p.json))
            val sourceKeyHash = MySQLCdcGroup.hash("group:" + group.groupId)
            resolved += (group.groupId -> Some(
              WalRouted(group.groupId, s, effectiveSchemaId, sourceKeyHash, preboundPayload, digest)))
          }
      }
    }

    if (!allStreaming) {
      None
    } else {
      val resolvedVec = resolved.result()
      val routedItems = resolvedVec.flatMap(_._2)
      if (coverOpt.exists(_._3)) {
        require(routedItems.size == groups.size, "group lost its durable route")
      }

      walAppendLock.synchronized {
        val subCursor = mutable.Map.empty[String, Long]
        routedItems.foreach { item =>
          val subId = item.sub.requestId
          if (!subCursor.contains(subId)) {
            val cached = Option(lastSubSeqCache.get(subId)).map(_.longValue()).getOrElse(0L)
            val floor =
              if (cached > 0L) cached
              else metas.get(item.sub.table).flatMap(_.initialFloors.get(subId)).getOrElse(0L)
            subCursor.update(subId, floor)
          }
        }

        val assigned   = mutable.Map.empty[String, Long]
        val prevByKey  = mutable.Map.empty[String, Long]
        val walFrames  = Vector.newBuilder[SharedLogFrame]
        var newGroupCount = 0

        routedItems.foreach { item =>
          wal.store.lookupBySourceKey(item.sourceKeyHash) match {
            case Some((existingSeq, existingDigest)) =>
              require(existingDigest == item.digest, "capture occurrence content conflict")
              assigned += (item.sourceKeyHash -> existingSeq)
            case None =>
              if (!assigned.contains(item.sourceKeyHash)) {
                val seq  = wal.allocateSeq()
                val prev = subCursor(item.sub.requestId)
                subCursor.update(item.sub.requestId, seq)
                assigned += (item.sourceKeyHash -> seq)
                prevByKey += (item.sourceKeyHash -> prev)
                newGroupCount += 1
                walFrames += SharedLogFrame(
                  seq = seq,
                  epoch = 1L,
                  kind = "GROUP",
                  table = item.sub.table,
                  subscriptionId = item.sub.requestId,
                  schemaId = item.effectiveSchemaId,
                  prevSubscriptionSeq = prev,
                  sourceKey = item.sourceKeyHash,
                  digest = item.digest,
                  payload = item.preboundPayload)
              }
          }
        }

        val ackOpt: Option[Long] = coverOpt.map { case (coverOffset, _, _) =>
          val ackSeq = wal.allocateSeq()
          walFrames += SharedLogFrame(
            seq = ackSeq,
            epoch = 1L,
            kind = "ACK",
            table = "",
            subscriptionId = "",
            schemaId = "",
            prevSubscriptionSeq = 0L,
            sourceKey = MySQLCdcGroup.hash(s"ack:$ackSeq:$coverOffset"),
            digest = MySQLCdcGroup.hash(coverOffset),
            payload = coverOffset)
          ackSeq
        }

        val framesToWrite = walFrames.result()
        if (framesToWrite.nonEmpty) {
          wal.appendBatchWithStats(framesToWrite)
        }

        subCursor.foreach { case (subId, lastSeq) =>
          if (lastSeq > 0L) lastSubSeqCache.put(subId, java.lang.Long.valueOf(lastSeq))
        }
        if (newGroupCount > 0) {
          val nowMs = System.currentTimeMillis()
          val latestTsOpt = groups.iterator
            .flatMap(_.members.headOption.flatMap(_._2.source.eventTimestampMillis))
            .toVector
            .lastOption
          val lagMs = latestTsOpt.map(ts => math.max(0L, nowMs - ts)).getOrElse(-1L)
          CdcMetrics.recordCaptureAppended(captureId, newGroupCount, lagMs)
        }

        val outVec = resolvedVec.map { case (gid, opt) =>
          gid -> opt.map { item =>
            val seq = assigned(item.sourceKeyHash)
            PushedCaptureGroup(
              item.sub.requestId,
              item.sub.table,
              item.effectiveSchemaId,
              seq,
              prevByKey.getOrElse(item.sourceKeyHash, 0L),
              item.preboundPayload,
              prebound = true)
          }
        }
        Some(outVec -> ackOpt)
      }
    }
  }

  private def appendBatchInternal(
      groups: Vector[MySQLCdcGroup],
      alreadyValidated: Boolean,
      coverOpt: Option[(String, Vector[Long], Boolean)])
      : (Vector[(String, Option[PushedCaptureGroup])], Option[Long]) = {
    primaryWal.flatMap(wal => appendBatchViaPrimaryWal(wal, groups, alreadyValidated, coverOpt)) match {
      case Some(walResult) => return walResult
      case None            => ()
    }
    // Pre-validate and pre-compute canonical JSON + Z1 Deflate + sourceKeyHash OUTSIDE the `tx` reader lock.
    final case class PreparedGroup(
        group: MySQLCdcGroup,
        headEnvelope: cn.xuyinyin.magic.cdc.model.MySQLCdcEnvelope,
        point: CapturePoint,
        sourceKeyHash: String,
        payload: String,
        storedPayload: String,
        bytes: Long)

    val preparedGroups: Vector[PreparedGroup] = groups.map { group =>
      if (!alreadyValidated) MySQLCdcGroup.validateInMemory(group, protocol)
      val e             = group.members.head._2
      val p             = CapturePoint.from(e)
      val payload       = group.canonicalJson
      val storedPayload = CapturePayloadCodec.encodeStoredPayload("GROUP", payload)
      val sourceKeyHash = MySQLCdcGroup.hash("group:" + group.groupId)
      val bytes         = CdcFastJson.utf8ByteLength(storedPayload) + 256L
      PreparedGroup(group, e, p, sourceKeyHash, payload, storedPayload, bytes)
    }

    val (resultOut, ackOut, committedDigests, committedSubSeqs) = tx { c =>
      final case class RoutedGroup(
          groupId: String,
          sub: CaptureSubscription,
          effectiveSchemaId: String,
          point: CapturePoint,
          sourceKeyHash: String,
          payload: String,
          storedPayload: String,
          preboundPayload: String,
          digest: String,
          bytes: Long)

      val routeCache       = mutable.Map.empty[String, Vector[CaptureSubscription]]
      val schemaCache      = mutable.Map.empty[String, String]
      val subProtocolCache = mutable.Map.empty[String, MySQLCdcGroupProtocol]

      val resolved: Vector[(String, Option[RoutedGroup])] = preparedGroups.map { prep =>
        val e           = prep.headEnvelope
        val p           = prep.point
        val tableRoutes = routeCache.getOrElseUpdate(e.source.table, subscriptionStore.routes(c, e.source.table))
        val selected    = tableRoutes.filter(_.accepts(p))
        require(selected.size <= 1, "overlapping capture intervals")
        val routed = selected.headOption.map { s =>
          val effectiveSchemaId = schemaCache.getOrElseUpdate(
            s.table,
            jdbc
              .query(
                c,
                "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?",
                captureId,
                s.table)
              .headOption
              .map(_("schema_id"))
              .getOrElse(s.schemaId))
          val subProto =
            subProtocolCache.getOrElseUpdate(s.requestId, MySQLCdcGroupProtocol(s.requestId, s.generation, lineage))
          val preboundPayload =
            CdcFastJson.rebindCanonicalGroup(prep.payload, MySQLCdcGroup.id(subProto, e), prep.group.members)
          val digest = frameDigest("GROUP", s.table, s.requestId, effectiveSchemaId, prep.payload, Some(p.json))
          RoutedGroup(
            prep.group.groupId,
            s,
            effectiveSchemaId,
            p,
            prep.sourceKeyHash,
            prep.payload,
            prep.storedPayload,
            preboundPayload,
            digest,
            prep.bytes)
        }
        prep.group.groupId -> routed
      }

      val routedItems = resolved.flatMap(_._2)
      if (coverOpt.exists(_._3)) {
        require(routedItems.size == preparedGroups.size, "group lost its durable route")
      }

      if (routedItems.isEmpty) {
        val ackOpt = coverOpt.map { case (coverOffset, priorReferences, _) =>
          ackChainStore.coverSequence(c, coverOffset, priorReferences)
        }
        (
          resolved.map { case (gid, _) => gid -> None },
          ackOpt,
          Vector.empty[(Long, String)],
          Vector.empty[(String, Long)])
      } else {
        val uncachedSubs  = routedItems.map(_.sub.requestId).distinct.filterNot(lastSubSeqCache.containsKey)
        val maxGroupBySub = mutable.Map.empty[String, Long]
        val maxFenceBySub = mutable.Map.empty[String, Long]
        uncachedSubs.grouped(256).foreach { subs =>
          val ph               = subs.map(_ => "?").mkString(",")
          val missingLastGroup = Vector.newBuilder[String]
          jdbc
            .query(
              c,
              s"SELECT request_id, last_group_seq FROM pekko_capture_subscriptions WHERE capture_id = ? AND request_id IN ($ph)",
              (captureId +: subs): _*)
            .foreach { r =>
              Option(r("last_group_seq")) match {
                case Some(v) => maxGroupBySub.update(r("request_id"), v.toLong)
                case None    => missingLastGroup += r("request_id")
              }
            }
          val fallbackSubs = missingLastGroup.result()
          if (fallbackSubs.nonEmpty) {
            val fph = fallbackSubs.map(_ => "?").mkString(",")
            jdbc
              .query(
                c,
                s"SELECT subscription_id, COALESCE(MAX(seq), 0) AS m FROM pekko_capture_log WHERE capture_id = ? AND kind = 'GROUP' AND subscription_id IN ($fph) GROUP BY subscription_id",
                (captureId +: fallbackSubs): _*)
              .foreach(r => maxGroupBySub.update(r("subscription_id"), r("m").toLong))
          }
          jdbc
            .query(
              c,
              s"SELECT subscription_id, COALESCE(MAX(seq), 0) AS m FROM pekko_capture_fences WHERE capture_id = ? AND action = 'F' AND seq IS NOT NULL AND subscription_id IN ($ph) GROUP BY subscription_id",
              (captureId +: subs): _*)
            .foreach(r => maxFenceBySub.update(r("subscription_id"), r("m").toLong))
        }
        val subCursor = mutable.Map.empty[String, Long]
        routedItems.foreach { item =>
          val subId = item.sub.requestId
          if (!subCursor.contains(subId)) {
            val cached = Option(lastSubSeqCache.get(subId)).map(_.longValue()).getOrElse(0L)
            val floor =
              if (cached > 0L) cached
              else
                math.max(
                  maxGroupBySub.getOrElse(subId, 0L),
                  math.max(maxFenceBySub.getOrElse(subId, 0L), item.sub.bSequence.getOrElse(0L)))
            subCursor.update(subId, floor)
          }
        }

        val existing = mutable.Map.empty[String, (Long, String)]
        routedItems.map(_.sourceKeyHash).distinct.grouped(256).foreach { keys =>
          val placeholders = keys.map(_ => "?").mkString(",")
          val sql =
            s"SELECT source_key, seq, digest FROM pekko_capture_log WHERE capture_id = ? AND source_key IN ($placeholders)"
          val ps = c.prepareStatement(sql)
          ps.setQueryTimeout(10)
          try {
            ps.setString(1, captureId)
            keys.zipWithIndex.foreach { case (k, i) => ps.setString(i + 2, k) }
            val rs = ps.executeQuery()
            try {
              while (rs.next()) {
                existing += (rs.getString(1) -> (rs.getLong(2), rs.getString(3)))
              }
            } finally rs.close()
          } finally ps.close()
        }

        val h =
          jdbc.query(c, "SELECT next_seq, used_bytes FROM pekko_capture_readers WHERE capture_id = ?", captureId).head
        var nextSeq    = math.max(h("next_seq").toLong, primaryWal.map(_.currentNextSeq).getOrElse(0L))
        val usedBytes  = h("used_bytes").toLong
        var addedBytes = 0L
        val toInsert   = Vector.newBuilder[(Long, RoutedGroup)]
        val assigned   = mutable.Map.empty[String, Long]
        val prevByKey  = mutable.Map.empty[String, Long]

        routedItems.foreach { item =>
          existing.get(item.sourceKeyHash) match {
            case Some((seq, oldDigest)) =>
              require(oldDigest == item.digest, "capture occurrence content conflict")
              require(frame(c, seq)("payload") == item.payload, "capture occurrence payload conflict")
              assigned += (item.sourceKeyHash -> seq)
            case None =>
              if (!assigned.contains(item.sourceKeyHash)) {
                addedBytes += item.bytes
                require(BigInt(usedBytes) + BigInt(addedBytes) <= BigInt(maxBytes), "capture log capacity exhausted")
                val seq = nextSeq
                nextSeq += 1L
                assigned += (item.sourceKeyHash -> seq)
                prevByKey += (item.sourceKeyHash -> subCursor(item.sub.requestId))
                subCursor.update(item.sub.requestId, seq)
                toInsert += ((seq, item))
              }
          }
        }

        val newRows = toInsert.result()
        if (newRows.nonEmpty) {
          newRows.grouped(512).foreach { chunk =>
            val valuesSql = chunk.map(_ => "(?,?,?,?,?,?,?,?,?,?,?)").mkString(",")
            val ps        = c.prepareStatement(s"INSERT INTO pekko_capture_log VALUES $valuesSql")
            ps.setQueryTimeout(30)
            try {
              var idx = 1
              chunk.foreach { case (seq, item) =>
                ps.setString(idx, captureId); idx += 1
                ps.setLong(idx, seq); idx += 1
                ps.setString(idx, item.sourceKeyHash); idx += 1
                ps.setString(idx, "GROUP"); idx += 1
                ps.setString(idx, item.sub.table); idx += 1
                ps.setString(idx, item.sub.requestId); idx += 1
                ps.setString(idx, item.effectiveSchemaId); idx += 1
                ps.setString(idx, item.storedPayload); idx += 1
                ps.setString(idx, item.digest); idx += 1
                ps.setString(idx, item.point.json); idx += 1
                ps.setString(idx, ""); idx += 1
              }
              ps.executeUpdate()
            } finally ps.close()
          }
          val maxNewSeqBySub = mutable.LinkedHashMap.empty[String, Long]
          newRows.foreach { case (seq, item) =>
            val subId = item.sub.requestId
            val prev  = maxNewSeqBySub.getOrElse(subId, 0L)
            if (seq > prev) maxNewSeqBySub.update(subId, seq)
          }
          advanceLastGroupSeqBatch(c, maxNewSeqBySub)
        }

        def recordGroupAppendMetrics(): Unit =
          if (newRows.nonEmpty) {
            val nowMs = System.currentTimeMillis()
            val latestTsOpt = groups.iterator
              .flatMap(_.members.headOption.flatMap(_._2.source.eventTimestampMillis))
              .toVector
              .lastOption
            val lagMs = latestTsOpt.map(ts => math.max(0L, nowMs - ts)).getOrElse(-1L)
            CdcMetrics.recordCaptureAppended(captureId, newRows.size, lagMs)
          }

        val (ackOpt, extraAckDigestOpt) = coverOpt match {
          case None =>
            if (newRows.nonEmpty) {
              jdbc.update(
                c,
                "UPDATE pekko_capture_readers SET next_seq = ?, used_bytes = used_bytes + ? WHERE capture_id = ?",
                nextSeq,
                addedBytes,
                captureId)
              recordGroupAppendMetrics()
              CdcMetrics.updateCaptureLogUsage(captureId, usedBytes + addedBytes, maxBytes)
            }
            (None, None)

          case Some((coverOffset, priorReferences, _)) =>
            val matchedSeqs = resolved.flatMap(_._2.map(item => assigned(item.sourceKeyHash)))
            val inTxDigests =
              (existing.valuesIterator ++ newRows.iterator.map { case (seq, item) => seq -> item.digest }).toMap
            val (ackSeq, totalAddedBytes, ackDigestOpt) = ackChainStore.coverSequenceInBatchTx(
              c,
              coverOffset,
              priorReferences ++ matchedSeqs,
              inTxDigests,
              nextSeq,
              usedBytes,
              addedBytes,
              maxBytes)
            recordGroupAppendMetrics()
            if (totalAddedBytes > 0L) {
              CdcMetrics.updateCaptureLogUsage(captureId, usedBytes + totalAddedBytes, maxBytes)
            }
            (Some(ackSeq), ackDigestOpt)
        }

        val outVec = resolved.map { case (gid, opt) =>
          gid -> opt.map { item =>
            val seq = assigned(item.sourceKeyHash)
            PushedCaptureGroup(
              item.sub.requestId,
              item.sub.table,
              item.effectiveSchemaId,
              seq,
              prevByKey.getOrElse(item.sourceKeyHash, 0L),
              item.preboundPayload,
              prebound = true)
          }
        }
        (
          outVec,
          ackOpt,
          newRows.map { case (seq, item) => seq -> item.digest } ++ extraAckDigestOpt.toVector,
          subCursor.toVector)
      }
    }
    committedDigests.foreach { case (seq, digest) => ackChainStore.rememberDigest(seq, digest) }
    committedSubSeqs.foreach { case (subId, lastSeq) =>
      if (lastSeq > 0L) lastSubSeqCache.put(subId, java.lang.Long.valueOf(lastSeq))
    }
    val maxCommitted = (committedDigests.iterator.map(_._1) ++ ackOut.iterator).foldLeft(0L)(math.max)
    if (maxCommitted > 0L) primaryWal.foreach(_.advanceMinNextSeq(maxCommitted + 1L))
    resultOut -> ackOut
  }

  // --- ACK Coverage, Recovery Inspection & Purge ---

  def cover(offset: String, references: Vector[Long] = Vector.empty): Unit = {
    coverSequence(offset, references)
    ()
  }

  def coverSequence(offset: String, references: Vector[Long] = Vector.empty): Long =
    primaryWal match {
      case Some(wal) if references.nonEmpty && references.forall(seq => wal.store.lookupFrame(seq).isDefined) =>
        walAppendLock.synchronized {
          val ackSeq = wal.allocateSeq()
          val ackFrame = SharedLogFrame(
            seq = ackSeq,
            epoch = 1L,
            kind = "ACK",
            table = "",
            subscriptionId = "",
            schemaId = "",
            prevSubscriptionSeq = 0L,
            sourceKey = MySQLCdcGroup.hash(s"ack:$ackSeq:$offset"),
            digest = MySQLCdcGroup.hash(offset),
            payload = offset)
          wal.appendBatchWithStats(Vector(ackFrame))
          ackSeq
        }
      case Some(wal) if references.exists(seq => wal.store.lookupFrame(seq).isDefined) =>
        val (_, mysqlRefs) = references.partition(seq => wal.store.lookupFrame(seq).isDefined)
        val mysqlAckOpt =
          if (mysqlRefs.nonEmpty) Some(tx(ackChainStore.coverSequence(_, offset, mysqlRefs)))
          else None
        walAppendLock.synchronized {
          mysqlAckOpt.foreach(s => wal.advanceMinNextSeq(s + 1L))
          val ackSeq = wal.allocateSeq()
          val ackFrame = SharedLogFrame(
            seq = ackSeq,
            epoch = 1L,
            kind = "ACK",
            table = "",
            subscriptionId = "",
            schemaId = "",
            prevSubscriptionSeq = 0L,
            sourceKey = MySQLCdcGroup.hash(s"ack:$ackSeq:$offset"),
            digest = MySQLCdcGroup.hash(offset),
            payload = offset)
          wal.appendBatchWithStats(Vector(ackFrame))
          ackSeq
        }
      case _ =>
        val seq = tx(ackChainStore.coverSequence(_, offset, references))
        primaryWal.foreach(_.advanceMinNextSeq(seq + 1L))
        seq
    }

  def hasEvidence: Boolean = connection { c =>
    jdbc
      .query(
        c,
        "SELECT seq FROM pekko_capture_log WHERE capture_id = ? AND kind IN ('ACK', 'BARRIER', 'GROUP') LIMIT 1",
        captureId)
      .nonEmpty
  }

  def verifyOffset(offset: String): Unit           = { verifiedOffsetSequence(offset); () }
  def verifiedOffsetSequence(offset: String): Long = querySupport.verifiedOffsetSequence(offset)
  def lastAckSequence: Long                        = querySupport.lastAckSequence
  def frontier: Option[String]                     = querySupport.frontier
  def routeDigest: String                          = querySupport.routeDigest
  def tableSetDigest: String                       = querySupport.tableSetDigest

  def pendingStreamPage(after: String, limit: Int): (Set[String], Option[String]) =
    querySupport.pendingPage(after, limit)

  def subscriptionsWithPendingStreamWork(): Set[String] = querySupport.subscriptionsWithPendingStreamWork()

  def reclaimConsumedGroups(maxDeleteRows: Int = 5000): (Int, Long, Long) = {
    require(maxDeleteRows > 0 && maxDeleteRows <= 20000, "invalid GC batch size")
    tx(ackChainStore.reclaimConsumedGroups(_, maxDeleteRows))
  }

  def overQuotaSubscriptions(perTableMaxBytes: Long): Vector[(String, String, Long)] =
    if (perTableMaxBytes <= 0L) Vector.empty
    else connection(subscriptionStore.overQuotaSubscriptions(_, perTableMaxBytes))

  /**
   * Pre-splits ahead-of-write `RANGE (seq)` partitions on `pekko_capture_log` and drops sealed
   * historical partitions below the cluster-wide consumer/ACK safe ceiling in $O(1)$ metadata time.
   */
  def maintainPartitions(): PartitionMaintenanceResult = tx { c =>
    CaptureLogPartitionManager.maintainPartitions(jdbc, c, partitionStep)
  }

  def checkpointAndReclaimHistoricalAcks(retainRecentAcks: Int = 256, maxDeleteRows: Int = 10000): (Int, Long, Long) = {
    require(retainRecentAcks >= 32 && maxDeleteRows > 0 && maxDeleteRows <= 50000, "invalid ACK GC bounds")
    tx(ackChainStore.checkpointAndReclaimHistoricalAcks(_, retainRecentAcks, maxDeleteRows))
  }

  def nextCaptureEpoch(): Long = querySupport.nextCaptureEpoch()

  def recoverablePendingAt(offset: String): Vector[String] = {
    val ack       = verifiedOffsetSequence(offset)
    val canonical = ackChainStore.offsetKey(offset)
    connection(subscriptionStore.recoverablePendingAt(_, ack, canonical))
  }

  def recoveryInventory: (Boolean, Boolean, Boolean, Boolean) = querySupport.recoveryInventory

  def reconcileUnboundControls(): Vector[(String, String, String, String)] =
    tx(subscriptionStore.reconcileUnboundControls)

  def requiredControls(after: String, limit: Int): Vector[(String, String, String, String, String)] =
    connection(subscriptionStore.requiredControls(_, after, limit))

  // --- Bounded Consumer Log Reads ---

  def read(id: String, after: Long, limit: Int): Vector[CaptureLogEntry] =
    querySupport.readInternal(id, after, limit, None)

  private[magic] def readForConsumer(id: String, after: Long, limit: Int, consumer: String): Vector[CaptureLogEntry] =
    querySupport.readInternal(id, after, limit, Some(consumer))

  def readThrough(id: String, after: Long, fenceId: String, limit: Int): Vector[CaptureLogEntry] =
    querySupport.readThroughInternal(id, after, fenceId, limit, None)

  private[magic] def readThroughForConsumer(
      id: String,
      after: Long,
      fenceId: String,
      limit: Int,
      consumer: String): Vector[CaptureLogEntry] =
    querySupport.readThroughInternal(id, after, fenceId, limit, Some(consumer))

  def evidence: JsObject = querySupport.evidence

  private[store] def lookupFrameOption(sequence: Long): Option[Map[String, String]] =
    connection { c =>
      CaptureLogPartitionManager.lookupFrameRow(jdbc, c, captureId, sequence).map(checkedFrame)
    }

  private[store] def lookupSourceKeyOption(sourceKey: String): Option[(Long, String)] =
    connection { c =>
      CaptureLogPartitionManager.lookupBySourceKey(jdbc, c, captureId, sourceKey)
    }
}

object MySQLCaptureStore {
  private[store] final case class WalTableMeta(
      routes: Vector[CaptureSubscription],
      schemaIdOpt: Option[String],
      streamingSubs: Set[String],
      initialFloors: Map[String, Long])
}
