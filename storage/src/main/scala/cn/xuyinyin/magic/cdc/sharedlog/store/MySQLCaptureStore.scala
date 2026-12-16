package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.{DeadlockRetry, FencedJdbc}
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalProgressVerifier}
import cn.xuyinyin.magic.cdc.model.{CdcFastJson, MySQLCdcGroup, MySQLCdcGroupProtocol, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.ack.{CaptureAckChainStore, CaptureConsumerStore, CaptureWake, GcOwnerContext}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
import cn.xuyinyin.magic.cdc.sharedlog.wal.PekkoWalPrimaryLog

import spray.json._

import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable, `RANGE(seq)`-partitioned append-only shared capture log (`L`: `pekko_capture_log`)
 * and facade coordinating its specialized single-responsibility collaborators:
 *   - [[CaptureStoreSchema]]        : DDL initialization, rolling `RANGE(seq)` sentinel partition, and lineage checks.
 *   - [[CaptureSchemaStore]]        : Content-addressed schema registry, verified LRU cache, and DDL isolation fences.
 *   - [[CaptureMySqlBatchAppender]] : MySQL `pekko_capture_log` frame/micro-batch appends and `last_group_seq` tracking.
 *   - [[CapturePrimaryWalAppender]] : Optional `pekko-wal` primary data-plane fast path, routing cache, and segment GC.
 *   - [[CaptureSubscriptionStore]]  : Dynamic per-table intervals `[B, K)`, quotas, and snapshot fences (`LOW/HIGH/F`).
 *   - [[CaptureAckChainStore]]      : Cryptographic `ACK` ancestry proofs, `O(1)` startup anchor folding, and GC.
 *   - [[CaptureConsumerStore]]      : Per-table watermarks (`observed_floor` / `journal_floor`) and Zombie-Worker fencing.
 *   - [[CaptureLogQuerySupport]]    : Bounded consumer log reads, recovery inventory, and evidence queries.
 */
final class MySQLCaptureStore(
    open: () => Connection,
    val captureId: String,
    val lineage: String,
    val maxBytes: Long,
    val partitionStep: Long = CaptureLogPartitionManager.DefaultPartitionStep,
    val primaryWal: Option[PekkoWalPrimaryLog] = None,
    val walBacked: Boolean = false,
    val defaultOwnerContext: GcOwnerContext = GcOwnerContext.StandaloneCompat) {
  require(captureId.matches("[A-Za-z0-9_-]{1,64}") && lineage.nonEmpty && maxBytes > 0 && partitionStep >= 16L)

  val protocol: MySQLCdcGroupProtocol = MySQLCdcGroupProtocol(captureId, "capture-v1", lineage)
  private val lastSubSeqCache         = new ConcurrentHashMap[String, java.lang.Long]()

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
  private def tx[A](f: Connection => A): A         = DeadlockRetry(jdbc.transactionWithGuard(lockReaderLineage)(f))

  private def frameDigest(
      kind: String,
      table: String,
      sub: String,
      schema: String,
      payload: String,
      point: Option[String]): String =
    CdcFastJson.computeFrameDigest(kind, table, sub, schema, payload, point)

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

  private val ackChainStore = new CaptureAckChainStore(
    captureId = captureId,
    jdbc = jdbc,
    readFrame = frame,
    appendRaw = (c, key, kind, tbl, sub, schema, payload, pt, resume) =>
      mysqlAppender.appendRaw(c, key, kind, tbl, sub, schema, payload, pt, resume),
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
      mysqlAppender.appendRaw(c, key, kind, tbl, sub, schema, payload, pt, resume),
    protectGcAdmission = consumerStore.protectGcAdmission,
    ackAncestor = ackChainStore.ackAncestor,
    taskIsTerminal = CaptureSubscriptionStore.taskIsTerminalInControl
  )

  private lazy val mysqlAppender: CaptureMySqlBatchAppender = new CaptureMySqlBatchAppender(
    captureId = captureId,
    lineage = lineage,
    maxBytes = maxBytes,
    protocol = protocol,
    jdbc = jdbc,
    lockReaderLineage = lockReaderLineage,
    primaryWal = primaryWal,
    ackChainStore = ackChainStore,
    subscriptionStore = subscriptionStore,
    lastSubSeqCache = lastSubSeqCache,
    readFrame = frame,
    frameDigest = frameDigest
  )

  private lazy val walAppenderOpt: Option[CapturePrimaryWalAppender] =
    primaryWal.map { wal =>
      new CapturePrimaryWalAppender(
        captureId = captureId,
        lineage = lineage,
        protocol = protocol,
        wal = wal,
        jdbc = jdbc,
        subscriptionStore = subscriptionStore,
        lastSubSeqCache = lastSubSeqCache,
        frameDigest = frameDigest
      )
    }

  private def invalidateWalMeta(): Unit =
    walAppenderOpt.foreach(_.invalidateMeta())

  private lazy val schemaStore = new CaptureSchemaStore(
    captureId = captureId,
    jdbc = jdbc,
    tx = tx[Long],
    txSchema = tx[CaptureSchema],
    readFrame = frame,
    appendRaw = mysqlAppender.appendRaw,
    subscriptionStore = subscriptionStore,
    onSchemaMutated = () => invalidateWalMeta()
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
  def initialize(): Unit = {
    connection { c =>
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
    walAppenderOpt.foreach(_.hydrateFromDurableState())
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
    mysqlAppender.appendRaw(c, key, "PROFILE", "", "", "", canonical)
  }

  private[cdc] def captureDecoder: Option[String] = connection { c =>
    CaptureLogPartitionManager
      .lookupBySourceKey(jdbc, c, captureId, MySQLCdcGroup.hash("capture-profile"))
      .flatMap { case (sequence, _) =>
        frame(c, sequence)("payload").parseJson.asJsObject.fields.get("decoder").collect { case JsString(decoder) =>
          decoder
        }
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

  private[magic] def tryCompleteConsumerDiscovery(): Boolean = consumerStore.tryCompleteConsumerDiscovery()

  def drainRecord(requestId: String, generation: String): Option[CaptureDrainRecord] =
    connection(CaptureDrainStore.find(jdbc, _, captureId, requestId, generation))

  def latestDrainRecord(requestId: String): Option[CaptureDrainRecord] =
    connection(CaptureDrainStore.findLatestForSubscription(jdbc, _, captureId, requestId))

  def markDrainDrained(
      requestId: String,
      generation: String,
      executionId: String,
      verifiedFloor: Long,
      now: Long = System.currentTimeMillis()): Option[CaptureDrainRecord] =
    tx(CaptureDrainStore.markDrained(jdbc, _, captureId, requestId, generation, executionId, verifiedFloor, now))

  def markDrainReleased(
      requestId: String,
      generation: String,
      releaseProofRef: String,
      allowPreInitDirect: Boolean = false,
      now: Long = System.currentTimeMillis()): Option[CaptureDrainRecord] =
    tx(
      CaptureDrainStore
        .markReleased(jdbc, _, captureId, requestId, generation, releaseProofRef, allowPreInitDirect, now))

  private[magic] def projectBootstrapVerified(
      consumer: String,
      subscription: String,
      generation: String,
      definition: String,
      receipt: BootstrapJournal.PersistedProgress,
      verifier: BootstrapJournalProgressVerifier): Unit =
    consumerStore.projectBootstrapVerified(consumer, subscription, generation, definition, receipt, verifier)

  // --- Schema Version & Destructive DDL Fence Delegation ---

  def schemaSequence(table: String, id: String): Long = schemaStore.schemaSequence(table, id)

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

  def dropSchema(table: String, fenceAt: Option[(CapturePoint, String)] = None): Long =
    schemaStore.dropSchema(table, fenceAt)

  def truncateTable(table: String, point: CapturePoint, resume: String): Long =
    schemaStore.truncateTable(table, point, resume)

  def isDestructivelyFenced(subscriptionId: String): Boolean =
    schemaStore.isDestructivelyFenced(subscriptionId)

  def barrierSequence(id: String, stop: Boolean): Option[Long] =
    schemaStore.barrierSequence(id, stop)

  def rememberSchema(table: String, definition: String): CaptureSchema =
    schemaStore.rememberSchema(table, definition)

  def schemaVersion(table: String, id: String): CaptureSchema =
    schemaStore.schemaVersion(table, id)

  def schema(table: String): Option[CaptureSchema] =
    schemaStore.schema(table)

  // --- Subscription & Fence Delegation ---

  private[cdc] def subscriptionStatuses(ids: Vector[String]): Map[String, String] =
    querySupport.subscriptionStatuses(ids)

  private[cdc] def subscriptionsById(ids: Vector[String]): Map[String, CaptureSubscription] = {
    require(ids.size <= BatchMarker.MaxItems, "admission page exceeds limit")
    if (ids.isEmpty) Map.empty
    else
      connection { c =>
        val keys = ids.map(_ => "?").mkString(",")
        val sql  = s"SELECT * FROM pekko_capture_subscriptions WHERE capture_id = ? AND request_id IN ($keys)"
        jdbc
          .query(c, sql, (captureId +: ids): _*)
          .iterator
          .map { row =>
            row("request_id") -> subscriptionStore.checked(c, row)
          }
          .toMap
      }
  }

  /** Screening only. Reconciliation rechecks conflicts and registration rechecks ownership in its transaction. */
  private[cdc] def activeTables(tables: Vector[String]): Set[String] = {
    require(tables.size <= BatchMarker.MaxItems, "admission page exceeds limit")
    if (tables.isEmpty) Set.empty
    else
      connection { c =>
        val keys = tables.map(_ => "?").mkString(",")
        val sql = s"""SELECT table_name FROM pekko_capture_subscriptions WHERE capture_id = ?
                     |AND table_name IN ($keys) AND status IN ('B_PENDING','CAPTURE_READY')""".stripMargin
        jdbc.query(c, sql, (captureId +: tables): _*).iterator.map(_("table_name")).toSet
      }
  }

  def subscription(id: String): Option[CaptureSubscription] = connection(subscriptionStore.find(_, id))
  def activeSubscription(table: String): Option[CaptureSubscription] =
    connection(subscriptionStore.activeSubscription(_, table))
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
        val key      = ackChainStore.offsetKey(offset)
        val ack      = frame(c, sequence)
        require(ack("kind") == "ACK" && ack("table_name") == MySQLCdcGroup.hash(key), "anchor ACK changed")
        val anchor = Some((key, sequence, ack("digest")))
        requests.map { case (id, table, generation, schemaId) =>
          subscriptionStore.register(c, id, table, generation, schemaId, anchor)
        }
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

  /** One transaction for a whole page of subscriptions: see [[CaptureSubscriptionStore.bindBatch]]. */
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
      id: String,
      subscriptionId: String,
      consumerId: Option[String] = None): Option[Long] = connection { c =>
    subscriptionStore
      .fenceOn(c, id)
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
          val walMax        = primaryWal.map(_.maxGroupSeqAtOrBefore(subscriptionId, cut)).getOrElse(0L)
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

  /** Flushes coalesced, quorum-committed WAL subscription watermarks into `pekko_capture_subscriptions.last_group_seq`. */
  def flushPrimaryWalWatermarks(): Int =
    walAppenderOpt.map(_.flushCommittedWatermarks()).getOrElse(0)

  /** Reclaims sealed WAL segments using zero-event cold-table advancement while preserving lagging subscriptions. */
  def reclaimPrimaryWalSegments(maxRetainedBytes: Long = 4L * 1024L * 1024L * 1024L): Long =
    walAppenderOpt.map(_.reclaimSegments(maxRetainedBytes)).getOrElse(0L)

  /** Reclaims sealed WAL segments and returns budget & slow-table blocker diagnostics. */
  def reclaimPrimaryWalSegmentsWithReport(
      maxRetainedBytes: Long = 4L * 1024L * 1024L * 1024L): CapturePrimaryWalAppender.WalReclaimReport =
    walAppenderOpt
      .map(_.reclaimSegmentsWithReport(maxRetainedBytes))
      .getOrElse(CapturePrimaryWalAppender.WalReclaimReport(0L, 0L, 0L, overBudget = false, Vector.empty))

  def fenceIntent(operation: String, table: String, generation: String): Option[(CaptureFence, CaptureSubscription)] =
    connection(subscriptionStore.fenceIntent(_, operation, table, generation))

  def bindFence(id: String, point: CapturePoint, resume: String): Long = {
    val out = tx(subscriptionStore.bindFence(_, id, point, resume))
    lastSubSeqCache.clear()
    invalidateWalMeta()
    out
  }

  // --- Group Ingestion (`append` / `appendBatchWithMeta` / `appendBatchAndCover`) ---

  def append(group: MySQLCdcGroup): Option[Long] =
    mysqlAppender.appendSingle(group)

  def appendBatch(groups: Vector[MySQLCdcGroup]): Vector[(String, Option[Long])] =
    appendBatchWithMeta(groups).map { case (gid, opt) => gid -> opt.map(_.sequence) }

  def appendBatchWithMeta(
      groups: Vector[MySQLCdcGroup],
      alreadyValidated: Boolean = false): Vector[(String, Option[PushedCaptureGroup])] =
    if (groups.isEmpty) Vector.empty
    else appendBatchInternal(groups, alreadyValidated, coverOpt = None)._1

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

  private def appendBatchInternal(
      groups: Vector[MySQLCdcGroup],
      alreadyValidated: Boolean,
      coverOpt: Option[(String, Vector[Long], Boolean)])
      : (Vector[(String, Option[PushedCaptureGroup])], Option[Long]) =
    walAppenderOpt
      .flatMap(_.tryAppendBatch(groups, alreadyValidated, coverOpt))
      .getOrElse {
        val out = mysqlAppender.appendBatch(groups, alreadyValidated, coverOpt)
        primaryWal.foreach { wal =>
          out._1.foreach {
            case (_, Some(pg)) => wal.recordExternalFallback(pg.subscriptionId, pg.sequence)
            case _             => ()
          }
          out._2.foreach(ackSeq => wal.advanceMinNextSeq(ackSeq + 1L))
        }
        out
      }

  // --- ACK Coverage, Recovery Inspection & Purge ---

  def cover(offset: String, references: Vector[Long] = Vector.empty): Unit = {
    coverSequence(offset, references)
    ()
  }

  def coverSequence(offset: String, references: Vector[Long] = Vector.empty): Long =
    walAppenderOpt match {
      case Some(walAppender) =>
        walAppender.coverSequence(offset, references, (off, refs) => tx(ackChainStore.coverSequence(_, off, refs)))
      case None =>
        tx(ackChainStore.coverSequence(_, offset, references))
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

  private val walLatestSeqLookup: String => Long = subId =>
    primaryWal.map(_.latestKnownSeq(subId)).getOrElse(0L)

  def pendingStreamPage(
      after: String,
      limit: Int,
      buckets: Set[Int] = Set.empty): (Set[String], Option[String]) =
    querySupport.pendingPage(after, limit, walLatestSeqLookup, buckets)

  def subscriptionsWithPendingStreamWork(buckets: Set[Int] = Set.empty): Set[String] =
    querySupport.subscriptionsWithPendingStreamWork(walLatestSeqLookup, buckets)

  def reclaimConsumedGroups(maxDeleteRows: Int = 5000): (Int, Long, Long) = {
    require(maxDeleteRows > 0 && maxDeleteRows <= 20000, "invalid GC batch size")
    tx(ackChainStore.reclaimConsumedGroups(_, maxDeleteRows))
  }

  def overQuotaSubscriptions(perTableMaxBytes: Long): Vector[(String, String, Long)] =
    if (perTableMaxBytes <= 0L) Vector.empty
    else connection(subscriptionStore.overQuotaSubscriptions(_, perTableMaxBytes))

  /**
   * Pre-splits ahead-of-write `RANGE (seq)` partitions on `pekko_capture_log` and drops sealed
   * historical partitions below the cluster-wide consumer/ACK safe ceiling in `O(1)` metadata time.
   */
  def maintainPartitions(): PartitionMaintenanceResult = tx { c =>
    CaptureLogPartitionManager.maintainPartitions(jdbc, c, partitionStep)
  }

  def checkpointAndReclaimHistoricalAcksChecked(
      retainRecentAcks: Int = 256,
      maxDeleteRows: Int = 10000,
      resolveDurableOffset: Option[Connection => cn.xuyinyin.magic.cdc.sharedlog.ack.DurableOffsetLookupResult] = None,
      ownerContext: GcOwnerContext = defaultOwnerContext)
      : cn.xuyinyin.magic.cdc.sharedlog.ack.AckReclaimResult = {
    require(retainRecentAcks >= 32 && maxDeleteRows > 0 && maxDeleteRows <= 50000, "invalid ACK GC bounds")
    jdbc.connection { conn =>
      CaptureLogPartitionManager.withSharedPartitionDropLock(jdbc, conn) {
        jdbc.transactionOnWithGuard(conn, lockReaderLineage) { c =>
          ackChainStore.checkpointAndReclaimHistoricalAcksChecked(
            c,
            retainRecentAcks,
            maxDeleteRows,
            resolveDurableOffset,
            ownerContext)
        }
      }
    }
  }

  def checkpointAndReclaimHistoricalAcks(retainRecentAcks: Int = 256, maxDeleteRows: Int = 10000): (Int, Long, Long) =
    checkpointAndReclaimHistoricalAcksChecked(retainRecentAcks, maxDeleteRows, None).tuple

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
