package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalProgressVerifier}
import cn.xuyinyin.magic.cdc.model.{CdcFastJson, CdcMetrics, MySQLCdcGroup, MySQLCdcGroupProtocol, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.schema.{CdcSchemaEvolution, CdcTableSchema, SchemaEvolutionResult}
import cn.xuyinyin.magic.cdc.sharedlog.ack.{CaptureAckChainStore, CaptureConsumerStore, CaptureWake}
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec

import spray.json._

import java.nio.charset.StandardCharsets
import java.sql.Connection
import scala.collection.mutable

/**
 * Durable append-only MySQL capture log (`L`: `pekko_capture_log`).
 *
 * Composes focused collaborators so each protocol concern stays isolated and readable:
 *   - [[CaptureStoreSchema]]        : DDL initialization and InnoDB/lineage invariants.
 *   - [[CaptureSubscriptionStore]]  : Subscription lifecycles (`B` / `K`), routing, quotas, and bootstrap fences.
 *   - [[CaptureAckChainStore]]      : `ACK` ancestry proofs, checkpoint anchors, and online `GROUP`/`ACK` Purge.
 *   - [[CaptureConsumerStore]]      : Per-table consumer watermarks (`observed_floor` / `audit_floor`).
 */
final class MySQLCaptureStore(
    open: () => Connection,
    val captureId: String,
    val lineage: String,
    val maxBytes: Long,
    val partitionStep: Long = CaptureLogPartitionManager.DefaultPartitionStep) {
  require(captureId.matches("[A-Za-z0-9_-]{1,64}") && lineage.nonEmpty && maxBytes > 0 && partitionStep >= 16L)

  val protocol: MySQLCdcGroupProtocol = MySQLCdcGroupProtocol(captureId, "capture-v1", lineage)

  private val jdbc = new FencedJdbc(
    open = open,
    slots = 4,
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
  private def tx[A](f: Connection => A): A         = jdbc.transactionWithGuard(lockReaderLineage)(f)

  private val ackChainStore = new CaptureAckChainStore(
    captureId = captureId,
    jdbc = jdbc,
    readFrame = frame,
    appendRaw = (c, key, kind, tbl, sub, schema, payload, pt, resume) =>
      appendRaw(c, key, kind, tbl, sub, schema, payload, pt, resume),
    frameDigest = frameDigest
  )

  private val consumerStore: CaptureConsumerStore = new CaptureConsumerStore(
    captureId,
    lineage,
    f => connection(f),
    f => tx(f),
    (c, sql, args) => jdbc.query(c, sql, args: _*),
    (c, sql, args) => jdbc.update(c, sql, args: _*),
    (c, id) => subscriptionStore.find(c, id),
    frame
  )

  private lazy val subscriptionStore: CaptureSubscriptionStore = new CaptureSubscriptionStore(
    captureId = captureId,
    lineage = lineage,
    jdbc = jdbc,
    readFrame = frame,
    appendRaw = (c, key, kind, tbl, sub, schema, payload, pt, resume) =>
      appendRaw(c, key, kind, tbl, sub, schema, payload, pt, resume),
    protectGcAdmission = consumerStore.protectGcAdmission,
    verifyChain = ackChainStore.verifyChain,
    ackAncestor = ackChainStore.ackAncestor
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
  }

  private def frameDigest(
      kind: String,
      table: String,
      sub: String,
      schema: String,
      payload: String,
      point: Option[String]): String =
    CdcFastJson.computeFrameDigest(kind, table, sub, schema, payload, point)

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
        if (kind == "GROUP") require(frame(c, seq)("payload") == payload, "capture occurrence payload conflict")
        seq
      case None =>
        val storedPayload = CapturePayloadCodec.encodeStoredPayload(kind, payload)
        val h =
          jdbc.query(c, "SELECT next_seq, used_bytes FROM pekko_capture_readers WHERE capture_id = ?", captureId).head
        val seq   = h("next_seq").toLong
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
        seq
    }
  }

  private def frame(c: Connection, sequence: Long): Map[String, String] = {
    val raw = CaptureLogPartitionManager
      .lookupFrameRow(jdbc, c, captureId, sequence)
      .getOrElse(throw new IllegalArgumentException("capture proof references a missing frame"))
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
    appendRaw(c, "capture-profile", "PROFILE", "", "", "", MySQLCdcGroup.canonical(profile.parseJson))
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

  def validatePosition(id: String, sequence: Long): Unit = connection { c =>
    val r = frame(c, sequence)
    require(
      r("kind") == "GROUP" && r("subscription_id") == id,
      "checkpoint does not reference a retained subscription group")
  }

  def dropSchema(table: String): Long = tx { c =>
    require(!subscriptionStore.hasActive(c, table), "active captured table dropped; pause required")
    val nextSeq =
      jdbc.query(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id = ?", captureId).head("next_seq")
    val seq = appendRaw(c, s"drop:$table:$nextSeq", "SCHEMA_DROP", table, "", "", table)
    jdbc.update(c, "DELETE FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?", captureId, table)
    seq
  }

  def barrierSequence(id: String, stop: Boolean): Option[Long] = connection { c =>
    val keyHash = MySQLCdcGroup.hash((if (stop) "K:" else "B:") + id)
    CaptureLogPartitionManager.lookupBySourceKey(jdbc, c, captureId, keyHash).map(_._1)
  }

  def rememberSchema(table: String, definition: String): CaptureSchema = tx { c =>
    val canonical = MySQLCdcGroup.canonical(definition.parseJson)
    val id        = MySQLCdcGroup.hash(canonical)
    val old = jdbc
      .query(
        c,
        "SELECT schema_id, definition FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?",
        captureId,
        table)
      .headOption
    old.filter(_("schema_id") != id).foreach { prev =>
      val pendingB = jdbc.query(
        c,
        "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id = ? AND table_name = ? AND status = 'B_PENDING'",
        captureId,
        table)
      require(pendingB.isEmpty, "active B_PENDING capture schema changed; pause required")
      val activeReady = jdbc.query(
        c,
        "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id = ? AND table_name = ? AND status = 'CAPTURE_READY'",
        captureId,
        table)
      if (activeReady.nonEmpty) {
        val fromSchema = CdcTableSchema.parse(prev("definition"))
        val toSchema   = CdcTableSchema.parse(canonical)
        CdcSchemaEvolution.plan(table, fromSchema, toSchema) match {
          case SchemaEvolutionResult.NoChange(_)         => ()
          case SchemaEvolutionResult.EvolutionPlanned(_) => ()
          case SchemaEvolutionResult.EvolutionRejected(rs) =>
            throw new IllegalArgumentException("SCHEMA_EVOLUTION_REJECTED: " + rs.mkString("; "))
        }
      }
    }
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

  private def schemaVersionOn(c: Connection, table: String, id: String): CaptureSchema = {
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
    CaptureSchema(table, id, f("payload"))
  }

  def schemaVersion(table: String, id: String): CaptureSchema =
    connection(schemaVersionOn(_, table, id))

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

  private[cdc] def subscriptionOn(c: Connection, id: String): Option[CaptureSubscription] =
    subscriptionStore.find(c, id)
  def subscription(id: String): Option[CaptureSubscription] = connection(subscriptionStore.find(_, id))
  def activeSubscription(table: String): Option[CaptureSubscription] = connection(
    subscriptionStore.activeSubscription(_, table))
  def hasActive(table: String): Boolean = connection(subscriptionStore.hasActive(_, table))

  def pendingBIdsAtMostTwo: Vector[String] = connection { c =>
    c.setAutoCommit(false)
    try subscriptionStore.pendingBIdsAtMostTwo(c)
    finally c.rollback()
  }

  private[cdc] def cancelPending(id: String): Unit = tx(subscriptionStore.cancelPending(_, id))

  def markerId(id: String, stop: Boolean): String = subscriptionStore.markerId(id, stop)
  def wakeId(ownerBoot: String): String           = MySQLCdcGroup.hash(s"$captureId|wake|$ownerBoot")

  def validWake(operation: String, table: String, generation: String): Boolean =
    CaptureWake.decode(operation, table, generation).nonEmpty ||
      connection(c => subscriptionStore.wakeOwner(c, operation, table, generation).nonEmpty)

  def markerIntent(operationId: String, table: String, generation: String, stop: Boolean): Option[CaptureSubscription] =
    connection(subscriptionStore.markerIntent(_, operationId, table, generation, stop))

  def register(id: String, table: String, generation: String, schemaId: String): CaptureSubscription =
    tx(subscriptionStore.register(_, id, table, generation, schemaId, None))

  def registerAnchored(
      id: String,
      table: String,
      generation: String,
      schemaId: String,
      offset: String): CaptureSubscription = {
    val ack = verifiedOffsetSequence(offset)
    tx(subscriptionStore.register(_, id, table, generation, schemaId, Some(ackChainStore.offsetKey(offset) -> ack)))
  }

  def bind(id: String, point: CapturePoint, resume: String, stop: Boolean): CaptureSubscription =
    tx(subscriptionStore.bind(_, id, point, resume, stop))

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

  def fence(id: String): Option[CaptureFence] =
    connection(subscriptionStore.fenceOn(_, id))

  def fenceIntent(operation: String, table: String, generation: String): Option[(CaptureFence, CaptureSubscription)] =
    connection(subscriptionStore.fenceIntent(_, operation, table, generation))

  def bindFence(id: String, point: CapturePoint, resume: String): Long =
    tx(subscriptionStore.bindFence(_, id, point, resume))

  // --- Group Ingestion (`append` / `appendBatchWithMeta`) ---

  def append(group: MySQLCdcGroup): Option[Long] = tx { c =>
    MySQLCdcGroup.validateInMemory(group, protocol)
    val e        = group.members.head._2
    val p        = CapturePoint.from(e)
    val selected = subscriptionStore.routes(c, e.source.table).filter(_.accepts(p))
    require(selected.size <= 1, "overlapping capture intervals")
    selected.headOption.map { s =>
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
  def appendBatchWithMeta(groups: Vector[MySQLCdcGroup]): Vector[(String, Option[PushedCaptureGroup])] =
    if (groups.isEmpty) Vector.empty
    else
      tx { c =>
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

        val resolved: Vector[(String, Option[RoutedGroup])] = groups.map { group =>
          MySQLCdcGroup.validateInMemory(group, protocol)
          val e           = group.members.head._2
          val p           = CapturePoint.from(e)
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
            val payload       = group.canonicalJson
            val storedPayload = CapturePayloadCodec.encodeStoredPayload("GROUP", payload)
            val subProto =
              subProtocolCache.getOrElseUpdate(s.requestId, MySQLCdcGroupProtocol(s.requestId, s.generation, lineage))
            val preboundPayload = MySQLCdcGroup(MySQLCdcGroup.id(subProto, e), group.members).canonicalJson
            val sourceKeyHash   = MySQLCdcGroup.hash("group:" + group.groupId)
            val digest          = frameDigest("GROUP", s.table, s.requestId, effectiveSchemaId, payload, Some(p.json))
            val bytes           = storedPayload.getBytes(StandardCharsets.UTF_8).length.toLong + 256L
            RoutedGroup(
              group.groupId,
              s,
              effectiveSchemaId,
              p,
              sourceKeyHash,
              payload,
              storedPayload,
              preboundPayload,
              digest,
              bytes)
          }
          group.groupId -> routed
        }

        val routedItems = resolved.flatMap(_._2)
        if (routedItems.isEmpty) {
          resolved.map { case (gid, _) => gid -> None }
        } else {
          val existing = mutable.Map.empty[String, (Long, String, String)]
          routedItems.map(_.sourceKeyHash).distinct.grouped(256).foreach { keys =>
            val placeholders = keys.map(_ => "?").mkString(",")
            val sql =
              s"SELECT source_key, seq, digest, payload FROM pekko_capture_log WHERE capture_id = ? AND source_key IN ($placeholders)"
            val ps = c.prepareStatement(sql)
            ps.setQueryTimeout(10)
            try {
              ps.setString(1, captureId)
              keys.zipWithIndex.foreach { case (k, i) => ps.setString(i + 2, k) }
              val rs = ps.executeQuery()
              try {
                while (rs.next()) {
                  val decoded = CapturePayloadCodec.decodeStoredPayload(rs.getString(4))
                  existing += (rs.getString(1) -> (rs.getLong(2), rs.getString(3), decoded))
                }
              } finally rs.close()
            } finally ps.close()
          }

          val h =
            jdbc.query(c, "SELECT next_seq, used_bytes FROM pekko_capture_readers WHERE capture_id = ?", captureId).head
          var nextSeq    = h("next_seq").toLong
          val usedBytes  = h("used_bytes").toLong
          var addedBytes = 0L
          val toInsert   = Vector.newBuilder[(Long, RoutedGroup)]
          val assigned   = mutable.Map.empty[String, Long]

          routedItems.foreach { item =>
            existing.get(item.sourceKeyHash) match {
              case Some((seq, oldDigest, oldPayload)) =>
                require(oldDigest == item.digest, "capture occurrence content conflict")
                require(oldPayload == item.payload, "capture occurrence payload conflict")
                assigned += (item.sourceKeyHash -> seq)
              case None =>
                if (!assigned.contains(item.sourceKeyHash)) {
                  addedBytes += item.bytes
                  require(BigInt(usedBytes) + BigInt(addedBytes) <= BigInt(maxBytes), "capture log capacity exhausted")
                  val seq = nextSeq
                  nextSeq += 1L
                  assigned += (item.sourceKeyHash -> seq)
                  toInsert += ((seq, item))
                }
            }
          }

          val newRows = toInsert.result()
          if (newRows.nonEmpty) {
            newRows.grouped(128).foreach { chunk =>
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
            jdbc.update(
              c,
              "UPDATE pekko_capture_readers SET next_seq = ?, used_bytes = used_bytes + ? WHERE capture_id = ?",
              nextSeq,
              addedBytes,
              captureId)
            val nowMs = System.currentTimeMillis()
            val latestTsOpt = groups.iterator
              .flatMap(_.members.headOption.flatMap(_._2.source.eventTimestampMillis))
              .toVector
              .lastOption
            val lagMs = latestTsOpt.map(ts => math.max(0L, nowMs - ts)).getOrElse(-1L)
            CdcMetrics.recordCaptureAppended(captureId, newRows.size, lagMs)
            CdcMetrics.updateCaptureLogUsage(captureId, usedBytes + addedBytes, maxBytes)
          }

          resolved.map { case (gid, opt) =>
            gid -> opt.map { item =>
              val seq = assigned(item.sourceKeyHash)
              PushedCaptureGroup(
                item.sub.requestId,
                item.sub.table,
                item.effectiveSchemaId,
                seq,
                0L,
                item.preboundPayload,
                prebound = true)
            }
          }
        }
      }

  // --- ACK Coverage, Recovery Inspection & Purge ---

  def cover(offset: String, references: Vector[Long] = Vector.empty): Unit = {
    coverSequence(offset, references)
    ()
  }

  def coverSequence(offset: String, references: Vector[Long] = Vector.empty): Long =
    tx(ackChainStore.coverSequence(_, offset, references))

  def hasEvidence: Boolean = connection { c =>
    jdbc
      .query(
        c,
        "SELECT seq FROM pekko_capture_log WHERE capture_id = ? AND kind IN ('ACK', 'BARRIER', 'GROUP') LIMIT 1",
        captureId)
      .nonEmpty
  }

  def verifyOffset(offset: String): Unit = {
    verifiedOffsetSequence(offset)
    ()
  }

  def verifiedOffsetSequence(offset: String): Long = connection { c =>
    val unionSql =
      """SELECT table_name FROM pekko_capture_subscriptions WHERE capture_id = ?
        |UNION
        |SELECT table_name FROM pekko_capture_log WHERE capture_id = ? AND kind = 'BARRIER'
        |UNION
        |SELECT table_name FROM pekko_capture_log_pinned WHERE capture_id = ? AND kind = 'BARRIER'""".stripMargin
    jdbc
      .query(c, unionSql, captureId, captureId, captureId)
      .map(_("table_name"))
      .foreach(subscriptionStore.routes(c, _))
    val offsetHash = MySQLCdcGroup.hash(ackChainStore.offsetKey(offset))
    val ackSql =
      """SELECT seq FROM (
        |  SELECT seq FROM pekko_capture_log WHERE capture_id = ? AND kind = 'ACK' AND table_name = ?
        |  UNION ALL
        |  SELECT seq FROM pekko_capture_log_pinned WHERE capture_id = ? AND kind = 'ACK' AND table_name = ?
        |) acks ORDER BY seq DESC LIMIT 1""".stripMargin
    val proof = jdbc
      .query(c, ackSql, captureId, offsetHash, captureId, offsetHash)
      .headOption
      .getOrElse(throw new IllegalArgumentException("D has no durable capture coverage"))
    val seq = proof("seq").toLong
    ackChainStore.verifyChain(c, seq)
    seq
  }

  def lastAckSequence: Long = connection { c =>
    jdbc
      .query(
        c,
        """SELECT GREATEST(
          |  (SELECT COALESCE(MAX(seq), 0) FROM pekko_capture_log WHERE capture_id = ? AND kind = 'ACK'),
          |  (SELECT COALESCE(MAX(seq), 0) FROM pekko_capture_log_pinned WHERE capture_id = ? AND kind = 'ACK')
          |) AS n""".stripMargin,
        captureId,
        captureId)
      .head("n")
      .toLong
  }

  def frontier: Option[String] = connection { c =>
    jdbc
      .query(c, "SELECT frontier FROM pekko_capture_readers WHERE capture_id = ?", captureId)
      .headOption
      .flatMap(r => Option(r("frontier")))
  }

  def routeDigest: String = connection { c =>
    val sql =
      "SELECT request_id, table_name, generation, status, schema_id, b_point, k_point, b_seq FROM pekko_capture_subscriptions WHERE capture_id = ? ORDER BY request_id"
    val values = jdbc.query(c, sql, captureId)
    MySQLCdcGroup.hash(values.map(r => r.toVector.sortBy(_._1).mkString("|", "=", "|")).mkString("[", ",", "]"))
  }

  def tableSetDigest: String = connection { c =>
    val sql =
      "SELECT request_id, table_name, generation FROM pekko_capture_subscriptions WHERE capture_id = ? AND status <> 'CANCELED' ORDER BY request_id"
    val values = jdbc.query(c, sql, captureId)
    MySQLCdcGroup.hash(
      values.map(r => s"${r("request_id")}|${r("table_name")}|${r("generation")}").mkString("[", ",", "]"))
  }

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

  def nextCaptureEpoch(): Long = tx { c =>
    val current = jdbc
      .query(c, "SELECT next_epoch FROM pekko_capture_epochs_v1 WHERE capture_id = ? FOR UPDATE", captureId)
      .head("next_epoch")
      .toLong
    val next = Math.addExact(current, 1L)
    jdbc.update(c, "UPDATE pekko_capture_epochs_v1 SET next_epoch = ? WHERE capture_id = ?", next, captureId)
    next
  }

  def recoverablePendingAt(offset: String): Vector[String] = {
    val ack       = verifiedOffsetSequence(offset)
    val canonical = ackChainStore.offsetKey(offset)
    connection(subscriptionStore.recoverablePendingAt(_, ack, canonical))
  }

  def recoveryInventory: (Boolean, Boolean, Boolean, Boolean) = connection { c =>
    def any(sql: String): Boolean = jdbc.query(c, sql, captureId).nonEmpty

    val head = jdbc
      .query(c, "SELECT next_seq, used_bytes, frontier FROM pekko_capture_readers WHERE capture_id = ?", captureId)
      .head
    val maxSql =
      """SELECT GREATEST(
        |  (SELECT COALESCE(MAX(seq), 0) FROM pekko_capture_log WHERE capture_id = ?),
        |  (SELECT COALESCE(MAX(seq), 0) FROM pekko_capture_log_pinned WHERE capture_id = ?)
        |) AS maximum""".stripMargin
    val maxSeq  = jdbc.query(c, maxSql, captureId, captureId).head("maximum").toLong
    val nextSeq = head("next_seq").toLong
    if ((maxSeq > 0L && nextSeq != maxSeq + 1L) || (maxSeq == 0L && nextSeq < 1L)) {
      throw new CaptureAdmissionException("CAPTURE_LOG_HEAD_INCONSISTENT")
    }
    val priorHead = nextSeq > 1 || head("used_bytes").toLong > 0 || head("frontier") != null
    val domain =
      priorHead ||
        any("SELECT 1 FROM pekko_capture_log WHERE capture_id = ? LIMIT 1") ||
        any("SELECT 1 FROM pekko_capture_subscriptions WHERE capture_id = ? LIMIT 1") ||
        any("SELECT 1 FROM pekko_capture_fences WHERE capture_id = ? LIMIT 1") ||
        any("SELECT 1 FROM pekko_capture_schemas WHERE capture_id = ? LIMIT 1")
    val hasEv =
      head("frontier") != null ||
        any("SELECT 1 FROM pekko_capture_log WHERE capture_id = ? AND kind IN ('ACK', 'BARRIER', 'GROUP') LIMIT 1")
    val bound =
      any("SELECT 1 FROM pekko_capture_subscriptions WHERE capture_id = ? AND b_point IS NOT NULL LIMIT 1") ||
        any("SELECT 1 FROM pekko_capture_log WHERE capture_id = ? AND kind IN ('BARRIER', 'GROUP') LIMIT 1")
    val pending =
      any("SELECT 1 FROM pekko_capture_subscriptions WHERE capture_id = ? AND status = 'B_PENDING' LIMIT 1") ||
        any("SELECT 1 FROM pekko_capture_fences WHERE capture_id = ? AND seq IS NULL LIMIT 1")
    (domain, hasEv, bound, pending)
  }

  def requiredControls(after: String, limit: Int): Vector[(String, String, String, String, String)] =
    connection(subscriptionStore.requiredControls(_, after, limit))

  // --- Bounded Consumer Log Reads ---

  def read(id: String, after: Long, limit: Int): Vector[CaptureLogEntry] =
    readInternal(id, after, limit, None)

  private[magic] def readForConsumer(id: String, after: Long, limit: Int, consumer: String): Vector[CaptureLogEntry] =
    readInternal(id, after, limit, Some(consumer))

  private def readInternal(id: String, after: Long, limit: Int, consumer: Option[String]): Vector[CaptureLogEntry] = {
    require(limit > 0 && limit <= 1000)
    connection { c =>
      c.setAutoCommit(false)
      try {
        val shareLock = if (CaptureLogPartitionManager.isMySql(c)) " FOR SHARE" else ""
        val head =
          jdbc.query(c, s"SELECT lineage FROM pekko_capture_readers WHERE capture_id = ?$shareLock", captureId).head
        require(head("lineage") == lineage, "capture source lineage conflict")
        val state = jdbc
          .query(
            c,
            "SELECT discovery_status, barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id = ?",
            captureId)
          .head
        require(
          Set("UNKNOWN", "COMPLETE")(state("discovery_status")) && state("barrier_status") == "OPEN",
          "capture read fenced")
        require(state("discovery_status") != "COMPLETE" || consumer.nonEmpty, "capture consumer registration required")
        consumer.foreach { key =>
          val registered = jdbc.query(
            c,
            "SELECT subscription_id, audit_floor FROM pekko_capture_consumers_v1 WHERE capture_id = ? AND consumer_id = ?",
            captureId,
            key)
          require(
            registered.size == 1 && registered
              .head("subscription_id") == id && after >= registered.head("audit_floor").toLong,
            "capture consumer missing or below retained floor")
        }
        require(subscriptionStore.find(c, id).exists(_.b.nonEmpty), "subscription not capture-ready")
        val sql =
          """SELECT * FROM pekko_capture_log
            |WHERE capture_id = ? AND subscription_id = ? AND kind = 'GROUP' AND seq > ?
            |ORDER BY seq LIMIT ?""".stripMargin
        jdbc.query(c, sql, captureId, id, after, limit).map { r =>
          val decoded = CapturePayloadCodec.decodeStoredPayload(r("payload"))
          val actual = frameDigest(
            r("kind"),
            r("table_name"),
            r("subscription_id"),
            r("schema_id"),
            decoded,
            Option(r("point_json")))
          require(actual == r("digest"), "capture frame corrupted")
          CaptureLogEntry(r("seq").toLong, id, r("schema_id"), MySQLCdcGroup.parse(decoded, protocol))
        }
      } finally c.rollback()
    }
  }

  def readThrough(id: String, after: Long, fenceId: String, limit: Int): Vector[CaptureLogEntry] =
    readThroughInternal(id, after, fenceId, limit, None)

  private[magic] def readThroughForConsumer(
      id: String,
      after: Long,
      fenceId: String,
      limit: Int,
      consumer: String): Vector[CaptureLogEntry] =
    readThroughInternal(id, after, fenceId, limit, Some(consumer))

  private def readThroughInternal(
      id: String,
      after: Long,
      fenceId: String,
      limit: Int,
      consumer: Option[String]): Vector[CaptureLogEntry] = {
    val f = fence(fenceId).getOrElse(throw new IllegalArgumentException("unknown read fence"))
    require(f.subscriptionId == id && f.covered, "bootstrap fence not covered")
    readInternal(id, after, limit, consumer).takeWhile(_.sequence < f.sequence.get).map { entry =>
      require(!CapturePoint.from(entry.group.members.head._2).after(f.point.get), "L order exceeds bootstrap fence")
      entry
    }
  }

  def evidence: JsObject = connection { c =>
    def json(sql: String): JsArray =
      JsArray(
        jdbc
          .query(c, sql, captureId)
          .map(r => JsObject(r.map { case (k, v) => k -> Option(v).fold[JsValue](JsNull)(JsString(_)) })))
    val log = JsArray(
      jdbc
        .query(c, "SELECT * FROM pekko_capture_log WHERE capture_id = ? ORDER BY seq", captureId)
        .map { raw =>
          val r = raw.updated("payload", CapturePayloadCodec.decodeStoredPayload(raw("payload")))
          JsObject(r.map { case (k, v) => k -> Option(v).fold[JsValue](JsNull)(JsString(_)) })
        })
    JsObject(
      "reader"        -> json("SELECT * FROM pekko_capture_readers WHERE capture_id = ?"),
      "subscriptions" -> json("SELECT * FROM pekko_capture_subscriptions WHERE capture_id = ?"),
      "schemas"       -> json("SELECT * FROM pekko_capture_schemas WHERE capture_id = ?"),
      "fences"        -> json("SELECT * FROM pekko_capture_fences WHERE capture_id = ?"),
      "log"           -> log)
  }
}
