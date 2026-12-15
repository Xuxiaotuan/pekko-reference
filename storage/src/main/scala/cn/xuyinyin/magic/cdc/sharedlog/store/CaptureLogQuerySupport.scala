package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.control.CdcTaskStore
import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, CdcFastJson, ExecutionFailure, MySQLCdcGroup, MySQLCdcGroupProtocol}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureAckChainStore
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec

import spray.json._

import java.sql.Connection

/**
 * Recovery inventory, bounded consumer log reads, offset verification, and JSON audit
 * evidence queries extracted from [[MySQLCaptureStore]] so `MySQLCaptureStore` focuses on
 * hot-path frame writes and collaborator wiring.
 */
final private[store] class CaptureLogQuerySupport(
    captureId: String,
    lineage: String,
    protocol: MySQLCdcGroupProtocol,
    jdbc: FencedJdbc,
    lockReaderLineage: Connection => Unit,
    ackChainStore: CaptureAckChainStore,
    subscriptionStore: => CaptureSubscriptionStore,
    checkedFrame: Map[String, String] => Map[String, String],
    findFence: String => Option[CaptureFence]) {

  private def connection[A](f: Connection => A): A = jdbc.connection(f)
  private def tx[A](f: Connection => A): A         = jdbc.transactionWithGuard(lockReaderLineage)(f)

  private val MaxCachedVerifiedRoutes = 32768
  private val verifiedRouteCache      = new java.util.concurrent.ConcurrentHashMap[String, String]()
  private val verifiedBarrierCache    = new java.util.concurrent.ConcurrentHashMap[String, String]()

  private def subFingerprint(r: Map[String, String]): String =
    s"${r("request_id")}|${r("table_name")}|${r("schema_id")}|${r("generation")}|${r("status")}|${Option(r("b_point")).getOrElse("")}|${Option(r("k_point")).getOrElse("")}|${Option(r("b_seq")).getOrElse("")}"

  private def barrierFingerprint(r: Map[String, String]): String =
    s"${r("seq")}|${r("source_key")}|${r("request_id")}|${r("table_name")}|${r("schema_id")}|${Option(r("digest")).getOrElse("")}|${Option(r("point_json")).getOrElse("")}"

  def frontier: Option[String] = connection { c =>
    jdbc
      .query(c, "SELECT frontier FROM pekko_capture_readers WHERE capture_id = ?", captureId)
      .headOption
      .flatMap(r => Option(r("frontier")))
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

  /** Check the catalog once per admission page, outside the reader lineage lock. */
  def verifyRouteTable(): Unit = connection(c => verifyRouteTableOn(c))

  private def verifyRouteTableOn(c: Connection): Unit = {
    // One statement sees a single catalog snapshot, including a partition being copied into pinned storage.
    // Reuse the point-lookup validators for digest, binding, B/K ordering and sequence checks.
    val sql =
      """SELECT request_id, table_name, schema_id, generation, status, b_point, k_point, b_seq,
        |       NULL AS seq, NULL AS source_key, NULL AS kind, NULL AS payload, NULL AS digest, NULL AS point_json
        |FROM pekko_capture_subscriptions WHERE capture_id = ?
        |UNION ALL
        |SELECT subscription_id, table_name, schema_id, NULL, NULL, NULL, NULL, NULL,
        |       seq, source_key, kind, payload, digest, point_json
        |FROM pekko_capture_log WHERE capture_id = ? AND kind = 'BARRIER'
        |UNION ALL
        |SELECT subscription_id, table_name, schema_id, NULL, NULL, NULL, NULL, NULL,
        |       seq, source_key, kind, payload, digest, point_json
        |FROM pekko_capture_log_pinned WHERE capture_id = ? AND kind = 'BARRIER'""".stripMargin
    val (subs, barriers) = jdbc.query(c, sql, captureId, captureId, captureId).partition(_("kind") == null)
    val registry = subs.iterator.map(r => r("request_id") -> r("table_name")).toMap
    require(barriers.forall(r => registry.get(r("request_id")).contains(r("table_name"))),
      "durable barrier lost its subscription registry")
    val frames = scala.collection.mutable.Map.empty[String, Map[String, String]]
    barriers.foreach { row =>
      val key = row("source_key")
      require(frames.put(key, row).forall(_ == row), "conflicting subscription barriers")
    }
    if (verifiedRouteCache.size() > MaxCachedVerifiedRoutes) verifiedRouteCache.clear()
    if (verifiedBarrierCache.size() > MaxCachedVerifiedRoutes * 2) verifiedBarrierCache.clear()

    def verifiedBarrierFrame(key: String, row: Map[String, String]): (Long, Map[String, String]) = {
      val bfp        = barrierFingerprint(row)
      val normalized = row.updated("subscription_id", row("request_id"))
      val cached     = verifiedBarrierCache.get(key)
      if (cached != null && cached == bfp) {
        row("seq").toLong -> normalized.updated("payload", CapturePayloadCodec.decodeStoredPayload(row("payload")))
      } else {
        val checked = checkedFrame(normalized)
        verifiedBarrierCache.put(key, bfp)
        row("seq").toLong -> checked
      }
    }

    subs.foreach { sub =>
      val reqId  = sub("request_id")
      val subFp  = subFingerprint(sub)
      val bKeyOpt = Option(sub("b_point")).map(_ => MySQLCdcGroup.hash("B:" + reqId))
      val kKeyOpt = Option(sub("k_point")).map(_ => MySQLCdcGroup.hash("K:" + reqId))
      val cachedHit =
        verifiedRouteCache.get(reqId) == subFp &&
          bKeyOpt.forall(k => frames.get(k).exists(r => verifiedBarrierCache.get(k) == barrierFingerprint(r))) &&
          kKeyOpt.forall(k => frames.get(k).exists(r => verifiedBarrierCache.get(k) == barrierFingerprint(r)))
      if (!cachedHit) {
        subscriptionStore.checkedWith(sub) { key =>
          val row = frames.getOrElse(key, throw new IllegalArgumentException("subscription barrier missing"))
          verifiedBarrierFrame(key, row)
        }
        verifiedRouteCache.put(reqId, subFp)
      }
    }

    // Any orphan barrier whose subscription had no matching b_point/k_point reference must still be checked.
    frames.foreach { case (key, row) =>
      if (verifiedBarrierCache.get(key) != barrierFingerprint(row)) {
        verifiedBarrierFrame(key, row)
        ()
      }
    }
  }

  def verifiedOffsetSequence(offset: String): Long = connection { c =>
    verifyRouteTableOn(c)
    verifiedAckOn(c, offset)
  }

  private[store] def verifiedAckOn(c: Connection, offset: String): Long = {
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

  def routeDigest: String = connection { c =>
    val sql =
      "SELECT request_id, table_name, generation, status, schema_id, b_point, k_point, b_seq FROM pekko_capture_subscriptions WHERE capture_id = ? ORDER BY request_id"
    val values = jdbc.query(c, sql, captureId)
    MySQLCdcGroup.hash(values.map(r => r.toVector.sortBy(_._1).mkString("|", "=", "|")).mkString("[", ",", "]"))
  }

  /** Status-only lookup for reconcile planning. Re-read through subscription before publishing a proof. */
  def subscriptionStatuses(ids: Vector[String]): Map[String, String] =
    if (ids.isEmpty) Map.empty
    else
      connection { c =>
        val placeholders = ids.map(_ => "?").mkString(",")
        val sql =
          s"SELECT request_id,status FROM pekko_capture_subscriptions WHERE capture_id=? AND request_id IN ($placeholders)"
        jdbc.query(c, sql, (captureId +: ids): _*).iterator.map(row => row("request_id") -> row("status")).toMap
      }

  def tableSetDigest: String = connection { c =>
    val sql =
      "SELECT request_id, table_name, generation FROM pekko_capture_subscriptions WHERE capture_id = ? AND status <> 'CANCELED' ORDER BY request_id"
    val values = jdbc.query(c, sql, captureId)
    MySQLCdcGroup.hash(
      values.map(r => s"${r("request_id")}|${r("table_name")}|${r("generation")}").mkString("[", ",", "]"))
  }

  /**
   * Page the directory before examining consumers and groups. A streaming table
   * can still use its BOOTSTRAP consumer; only this generation can speak for it.
   *
   * When `buckets` is non-empty, pushes the logical partition slice directly into SQL via
   * `sub_stream_bucket_v1(capture_id, status, activation_bucket, request_id)` (retaining legacy
   * `-1` rows until backfill completes and filtering them in memory alongside WAL-only candidates)
   * so `P` daemon partitions achieve a `1.0x` total scan instead of `P x`.
   */
  def pendingPage(
      after: String,
      limit: Int,
      extraLatestSeq: String => Long = _ => 0L,
      buckets: Set[Int] = Set.empty): (Set[String], Option[String]) =
    connection { c =>
      require(limit > 0 && limit <= 1000, "invalid pending page size")
      val sortedBuckets = buckets.toVector.sorted
      val (bucketClause, bucketParams) =
        if (sortedBuckets.isEmpty) ("", Vector.empty[Any])
        else {
          val placeholders = sortedBuckets.map(_ => "?").mkString(",")
          (s" AND (s.activation_bucket IN ($placeholders) OR s.activation_bucket = -1)", sortedBuckets.map(Int.box))
        }
      val sql =
        s"""SELECT s.request_id,s.generation,
           | CASE
           |   WHEN s.last_group_seq IS NOT NULL THEN s.last_group_seq
           |   ELSE COALESCE((SELECT MAX(l.seq) FROM pekko_capture_log l
           |     WHERE l.capture_id=s.capture_id AND l.subscription_id=s.request_id AND l.kind='GROUP'),0)
           | END AS latest,
           | COALESCE((SELECT MIN(GREATEST(w.observed_floor,w.journal_floor))
           |   FROM pekko_capture_consumers_v1 w WHERE w.capture_id=s.capture_id
           |   AND w.subscription_id=s.request_id AND w.consumer_kind='WORKFLOW'),-1) AS workflow_floor
           |FROM pekko_capture_subscriptions s
           |WHERE s.capture_id=? AND s.status='CAPTURE_READY'$bucketClause AND s.request_id>?
           |ORDER BY s.request_id LIMIT ?""".stripMargin
      val params: Vector[Any] = (Vector[Any](captureId) ++ bucketParams) :+ after :+ limit
      val rows = jdbc.query(c, sql, params: _*)
      val ownedRows =
        if (buckets.isEmpty) rows
        else rows.filter(r => buckets.contains(CdcTaskStore.activationBucketOf(r("request_id"))))
      val consumers = ownedRows.map { r =>
        val id = r("request_id")
        id -> cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity.bootstrap(captureId, id, r("generation"))
      }.toMap
      val floors = if (consumers.isEmpty) Map.empty[String, Long] else {
        val ids = consumers.values.toVector
        val consumerPlaceholders = ids.map(_ => "?").mkString(",")
        jdbc.query(c,
          s"SELECT subscription_id,consumer_id,observed_floor FROM pekko_capture_consumers_v1 " +
            s"WHERE capture_id=? AND consumer_kind='BOOTSTRAP' AND consumer_id IN ($consumerPlaceholders)",
          (captureId +: ids): _*).iterator.collect {
            case r if consumers.get(r("subscription_id")).contains(r("consumer_id")) =>
              r("subscription_id") -> r("observed_floor").toLong
          }.toMap
      }
      val pending = ownedRows.iterator.filter { r =>
        val subId     = r("request_id")
        val workflow  = r("workflow_floor").toLong
        val latest    = math.max(r("latest").toLong, extraLatestSeq(subId))
        val bootstrap = floors.get(subId)
        (workflow < 0L && bootstrap.isEmpty) || (workflow >= 0L && workflow < latest) || bootstrap.exists(_ < latest)
      }.map(_("request_id")).toSet
      pending -> Option.when(rows.size == limit)(rows.last("request_id"))
    }

  def subscriptionsWithPendingStreamWork(
      extraLatestSeq: String => Long = _ => 0L,
      buckets: Set[Int] = Set.empty): Set[String] = {
    var next = Option("")
    val ids = Set.newBuilder[String]
    while (next.isDefined) {
      val (page, cursor) = pendingPage(next.get, 200, extraLatestSeq, buckets)
      ids ++= page
      next = cursor
    }
    ids.result()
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
        any("SELECT 1 FROM pekko_capture_fences WHERE capture_id = ? AND seq IS NULL AND action NOT IN ('V_BEGIN', 'V_END') LIMIT 1")
    (domain, hasEv, bound, pending)
  }

  def readInternal(id: String, after: Long, limit: Int, consumer: Option[String]): Vector[CaptureLogEntry] = {
    require(limit > 0 && limit <= 1000)
    connection { c =>
      // Fast lock-free MVCC preflight for the 99%+ empty-poll path: verifies lineage, GC barrier,
      // consumer floor, and active `[B, K)` state alongside an indexed `deliveries` existence probe
      // in one auto-commit query without acquiring `pekko_capture_readers FOR SHARE`. Any pending
      // rows or failed invariant falls through to the full transactional validation path below.
      val preflightSql =
        """SELECT r.lineage AS r_lineage,
          |       g.discovery_status AS g_disc,
          |       g.barrier_status AS g_bar,
          |       CASE WHEN s.request_id IS NOT NULL AND s.b_point IS NOT NULL THEN 1 ELSE 0 END AS has_b,
          |       CASE WHEN s.k_point IS NOT NULL THEN 1 ELSE 0 END AS has_k,
          |       w.subscription_id AS c_sub,
          |       w.consumer_kind AS c_kind,
          |       w.audit_floor AS c_audit,
          |       CASE WHEN EXISTS(
          |         SELECT 1 FROM pekko_capture_log l
          |         WHERE l.capture_id = r.capture_id
          |           AND l.subscription_id = ?
          |           AND l.kind = 'GROUP'
          |           AND l.seq > ?
          |       ) THEN 1 ELSE 0 END AS has_rows
          |FROM pekko_capture_readers r
          |LEFT JOIN pekko_capture_gc_state_v1 g ON g.capture_id = r.capture_id
          |LEFT JOIN pekko_capture_subscriptions s ON s.capture_id = r.capture_id AND s.request_id = ?
          |LEFT JOIN pekko_capture_consumers_v1 w ON w.capture_id = r.capture_id AND w.consumer_id = ?
          |WHERE r.capture_id = ?""".stripMargin
      val preflight = jdbc.query(c, preflightSql, id, after, id, consumer.getOrElse(""), captureId).headOption
      val fastEmptyVerified = preflight.exists { pf =>
        pf("has_rows") == "0" &&
        pf("r_lineage") == lineage &&
        pf("g_disc") != null &&
        Set("UNKNOWN", "COMPLETE")(pf("g_disc")) &&
        pf("g_bar") == "OPEN" &&
        (pf("g_disc") != "COMPLETE" || consumer.nonEmpty) &&
        consumer.forall(_ => pf("c_sub") == id && pf("c_audit") != null && after >= pf("c_audit").toLong) &&
        pf("has_b") == "1" &&
        !(pf("has_k") == "1" && consumer.nonEmpty && pf("c_kind") == "WORKFLOW")
      }
      if (fastEmptyVerified) Vector.empty
      else {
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
          val registration = consumer.map { key =>
            val registered = jdbc.query(
              c,
              "SELECT subscription_id, consumer_kind, audit_floor FROM pekko_capture_consumers_v1 WHERE capture_id = ? AND consumer_id = ?",
              captureId,
              key)
            require(
              registered.size == 1 && registered.head("subscription_id") == id,
              "capture consumer missing or below retained floor")
            registered.head
          }
          val sub = subscriptionStore
            .find(c, id)
            .filter(_.b.nonEmpty)
            .getOrElse(throw new IllegalArgumentException("subscription not capture-ready"))
          if (sub.k.nonEmpty && registration.exists(_("consumer_kind") == "WORKFLOW")) {
            // K closes the subscribed interval. Only bootstrap can drain the retained prefix for cancellation.
            val (code, detail) = if (subscriptionStore.isDestructivelyFenced(c, id))
              ExecutionFailure.SchemaIncompatible -> "SCHEMA_EVOLUTION_REJECTED: SOURCE_TABLE_DROPPED_OR_TRUNCATED"
            else
              ExecutionFailure.CaptureResyncRequired -> "Capture subscription is sealed at K. Resync with a new generation."
            throw new CdcExecutionException(
              ExecutionFailure(code, "capture-log-read", detail = Some(detail)),
              new IllegalStateException(s"$code: $detail"))
          }
          registration.foreach { row =>
            require(after >= row("audit_floor").toLong, "capture consumer missing or below retained floor")
          }
          val sql =
            """SELECT * FROM pekko_capture_log
              |WHERE capture_id = ? AND subscription_id = ? AND kind = 'GROUP' AND seq > ?
              |ORDER BY seq LIMIT ?""".stripMargin
          jdbc.query(c, sql, captureId, id, after, limit).map { r =>
            val decoded = CapturePayloadCodec.decodeStoredPayload(r("payload"))
            val actual = CdcFastJson.computeFrameDigest(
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
  }

  def readThroughInternal(
      id: String,
      after: Long,
      fenceId: String,
      limit: Int,
      consumer: Option[String]): Vector[CaptureLogEntry] = {
    val f = findFence(fenceId).getOrElse(throw new IllegalArgumentException("unknown read fence"))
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
