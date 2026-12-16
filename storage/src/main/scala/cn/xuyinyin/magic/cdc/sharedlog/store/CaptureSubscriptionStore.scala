package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.control.CdcTaskStore
import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureWake
import cn.xuyinyin.magic.cdc.model.JsonFields._

import org.slf4j.LoggerFactory
import spray.json._

import java.sql.Connection

/**
 * Manages capture subscription lifecycles (`B_PENDING` -> `CAPTURE_READY` -> `CAPTURE_STOPPED` / `CANCELED`),
 * source barrier bindings (`B` / `K`), per-table backlog quota inspection, and bootstrap `CaptureFence` rows.
 */
private[cdc] object CaptureSubscriptionStore {

  /**
   * True when the control-plane task that owns `taskId` can no longer drive it.
   *
   * "Terminal" deliberately excludes `FAILED`: a failed task stays schedulable and may be retried, and its
   * still-unbound subscription must survive that retry. Only an explicit cancel — or a task row that no longer
   * exists at all — proves nothing will ever bind the subscription.
   */
  def taskIsTerminalInControl(conn: Connection, taskId: String): Boolean =
    try {
      val st = conn.prepareStatement(
        "SELECT desired_state, phase FROM pekko_cdc_tasks_v1 WHERE task_id = ?")
      try {
        st.setString(1, taskId)
        val rs = st.executeQuery()
        try {
          if (!rs.next()) true
          else {
            val desired = Option(rs.getString("desired_state")).getOrElse("")
            val phase   = Option(rs.getString("phase")).getOrElse("")
            desired == "CANCELED" || phase == "CANCELED"
          }
        } finally rs.close()
      } finally st.close()
    } catch {
      // A capture database that predates the control catalog has no tasks table; nothing can be
      // proven terminal, so the safe answer is "still live" and the caller keeps the strict guard.
      case _: java.sql.SQLException => false
    }
}
final private[cdc] class CaptureSubscriptionStore(
    captureId: String,
    lineage: String,
    jdbc: FencedJdbc,
    readFrame: (Connection, Long) => Map[String, String],
    appendRaw: (Connection, String, String, String, String, String, String, Option[CapturePoint], String) => Long,
    protectGcAdmission: (Connection, String, String) => Unit,
    ackAncestor: (Connection, Long, Long) => Boolean,
    taskIsTerminal: (Connection, String) => Boolean = (_, _) => false) {

  private val logger = LoggerFactory.getLogger(getClass)

  private val ValidStatuses = Set("B_PENDING", "CAPTURE_READY", "CAPTURE_STOPPED", "CANCELED")

  def markerId(id: String, stop: Boolean): String =
    MySQLCdcGroup.hash(s"$captureId|${if (stop) "K" else "B"}|$id")

  def fenceOperation(id: String): String =
    MySQLCdcGroup.hash(s"$captureId|bootstrap|$id")

  private def decode(r: Map[String, String]): CaptureSubscription =
    CaptureSubscription(
      r("request_id"),
      r("table_name"),
      r("generation"),
      r("status"),
      r("schema_id"),
      Option(r("b_point")).map(CapturePoint.parse),
      Option(r("k_point")).map(CapturePoint.parse),
      Option(r("b_seq")).map(_.toLong))

  def checked(conn: Connection, r: Map[String, String]): CaptureSubscription =
    checkedWith(r) { key =>
      val (seq, _) = CaptureLogPartitionManager.lookupBySourceKey(jdbc, conn, captureId, key)
        .getOrElse(throw new IllegalArgumentException("subscription barrier missing"))
      seq -> readFrame(conn, seq)
    }

  private[store] def checkedWith(r: Map[String, String])(
      barrier: String => (Long, Map[String, String])): CaptureSubscription = {
    val s = decode(r)
    require(ValidStatuses.contains(s.status), "invalid capture subscription status")

    def verifyBarrier(stop: Boolean, point: CapturePoint): Unit = {
      val key = MySQLCdcGroup.hash((if (stop) "K:" else "B:") + s.requestId)
      val (seq, f) = barrier(key)
      val expected = MySQLCdcGroup.canonical(
        JsObject(
          "requestId"  -> JsString(s.requestId),
          "generation" -> JsString(s.generation),
          "point"      -> point.json.parseJson,
          "stop"       -> JsBoolean(stop)))
      val valid =
        f("kind") == "BARRIER" &&
          f("table_name") == s.table &&
          f("subscription_id") == s.requestId &&
          (stop || f("schema_id") == s.schemaId) &&
          f("payload") == expected &&
          f("point_json") == point.json
      require(valid, "subscription barrier binding conflict")
      if (!stop) require(s.bSequence.contains(seq), "subscription B sequence conflict")
    }

    s.b.foreach(verifyBarrier(stop = false, _))
    s.k.foreach(verifyBarrier(stop = true, _))
    require(s.b.isDefined == s.bSequence.isDefined, "incomplete subscription B")
    val stateMatchesBarriers =
      if (s.status == "CAPTURE_READY") s.b.nonEmpty && s.k.isEmpty
      else if (s.status == "CAPTURE_STOPPED") s.b.nonEmpty && s.k.nonEmpty
      else s.b.isEmpty && s.k.isEmpty
    require(stateMatchesBarriers, "subscription state conflicts with barriers")
    if (s.status == "CAPTURE_STOPPED") require(s.k.get.after(s.b.get), "subscription K precedes B")
    s
  }

  def find(conn: Connection, id: String): Option[CaptureSubscription] =
    jdbc
      .query(conn, "SELECT * FROM pekko_capture_subscriptions WHERE capture_id = ? AND request_id = ?", captureId, id)
      .headOption
      .map(checked(conn, _))

  def activeSubscription(conn: Connection, table: String): Option[CaptureSubscription] = {
    val sql =
      """SELECT * FROM pekko_capture_subscriptions
        |WHERE capture_id = ? AND table_name = ? AND status IN ('B_PENDING', 'CAPTURE_READY')
        |ORDER BY request_id LIMIT 1""".stripMargin
    jdbc.query(conn, sql, captureId, table).headOption.map(checked(conn, _))
  }

  def hasActive(conn: Connection, table: String): Boolean = {
    val sql =
      """SELECT request_id FROM pekko_capture_subscriptions
        |WHERE capture_id = ? AND table_name = ? AND status IN ('B_PENDING', 'CAPTURE_READY')
        |LIMIT 1""".stripMargin
    jdbc.query(conn, sql, captureId, table).nonEmpty
  }

  def pendingBIdsAtMostTwo(conn: Connection): Vector[String] = {
    val h =
      jdbc.query(conn, "SELECT lineage FROM pekko_capture_readers WHERE capture_id = ? FOR UPDATE", captureId).head
    require(h("lineage") == lineage, "capture source lineage conflict")
    val unfinishedFence =
      jdbc.query(conn, "SELECT 1 FROM pekko_capture_fences WHERE capture_id = ? AND seq IS NULL AND action NOT IN ('V_BEGIN', 'V_END') LIMIT 1", captureId)
    require(unfinishedFence.isEmpty, "unfinished capture fence prevents startup")
    val sql =
      "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id = ? AND status = 'B_PENDING' ORDER BY request_id LIMIT 2"
    jdbc.query(conn, sql, captureId).map(_("request_id"))
  }

  def cancelPending(conn: Connection, id: String): Unit = {
    val s = find(conn, id).getOrElse(throw new IllegalArgumentException("unknown subscription"))
    require(s.status == "B_PENDING" || s.status == "CANCELED", "capture already effective; K required")
    appendRaw(conn, "cancel:" + id, "CANCEL", s.table, id, s.schemaId, id, None, "")
    jdbc.update(
      conn,
      "UPDATE pekko_capture_subscriptions SET status = 'CANCELED' WHERE capture_id = ? AND request_id = ?",
      captureId,
      id)
  }

  def wakeOwner(conn: Connection, operation: String, table: String, generation: String): Option[String] = {
    val named = CaptureWake.decode(operation, table, generation)
    val legacy =
      if (table == "pekko_capture_control" && generation.matches("[A-Za-z0-9-]{1,128}")) {
        val captures =
          jdbc.query(conn, "SELECT capture_id FROM pekko_capture_readers WHERE lineage = ? LIMIT 33", lineage)
        require(captures.size <= 32, "wake capture inventory exceeds bound")
        captures
          .find(r => operation == MySQLCdcGroup.hash(s"${r("capture_id")}|wake|$generation"))
          .map(r => r("capture_id") -> generation)
      } else None

    named
      .orElse(legacy)
      .filter { case (cap, _) =>
        jdbc
          .query(conn, "SELECT 1 FROM pekko_capture_readers WHERE capture_id = ? AND lineage = ? LIMIT 1", cap, lineage)
          .nonEmpty
      }
      .map(_._2)
  }

  def markerIntent(
      conn: Connection,
      operationId: String,
      table: String,
      generation: String,
      stop: Boolean): Option[CaptureSubscription] =
    jdbc
      .query(
        conn,
        "SELECT * FROM pekko_capture_subscriptions WHERE capture_id = ? AND table_name = ? AND generation = ?",
        captureId,
        table,
        generation)
      .map(checked(conn, _))
      .find(s => markerId(s.requestId, stop) == operationId)

  /**
   * Closes "registration residue": an active subscription row that can never be sealed.
   *
   * A `B_PENDING` row with no `b_point` has never been bound to a source position, so no group can route to
   * it and no `K` marker will ever arrive for it. If the owning control task is already terminal
   * (cancelled / failed / deleted), nothing will ever bind it either. Such a row is not an active interval —
   * it is leftover state from a task that was registered and then cancelled before its BEGIN marker, and it
   * blocks every later subscription for the same table with `table already subscribed`.
   *
   * Reclaiming it to `CANCELED` is safe precisely because it owns no interval: `checked` already requires
   * `CANCELED` to carry no `B` and no `K`, which is exactly this row's shape. Rows that *do* own a `B`
   * interval are never touched here — closing one without a `K` seal would drop a live causal interval.
   */
  private def reclaimDeadRegistrations(conn: Connection, table: String): Int = {
    val candidates = jdbc.query(
      conn,
      """SELECT request_id FROM pekko_capture_subscriptions
        |WHERE capture_id = ? AND table_name = ? AND status IN ('B_PENDING', 'CAPTURE_READY')
        |  AND b_point IS NULL AND k_point IS NULL""".stripMargin,
      captureId,
      table).map(_("request_id"))
    candidates.count { requestId =>
      if (taskIsTerminal(conn, requestId)) {
        jdbc.update(
          conn,
          "UPDATE pekko_capture_subscriptions SET status = 'CANCELED' WHERE capture_id = ? AND request_id = ? AND status IN ('B_PENDING', 'CAPTURE_READY') AND b_point IS NULL",
          captureId,
          requestId)
        true
      } else false
    }
  }

  def register(
      conn: Connection,
      id: String,
      table: String,
      generation: String,
      schemaId: String,
      anchor: Option[(String, Long, String)]): CaptureSubscription = {
    require(
      id.matches("[A-Za-z0-9_-]{1,128}") &&
        table.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") &&
        generation.matches("[A-Za-z0-9_-]{1,128}"))
    find(conn, id) match {
      case Some(s) =>
        require(
          s.table == table && s.generation == generation && s.schemaId == schemaId,
          "subscription request conflict")
        s
      case None =>
        val genUsed = jdbc.query(
          conn,
          "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id = ? AND table_name = ? AND generation = ?",
          captureId,
          table,
          generation)
        if (genUsed.nonEmpty) throw new AdmissionRejected(id, new IllegalArgumentException("subscription generation already used"))

        val reclaimed = reclaimDeadRegistrations(conn, table)
        if (reclaimed > 0) {
          logger.info(
            "CDC capture reclaimed {} dead registration row(s) table={} capture={}",
            Int.box(reclaimed),
            table,
            captureId)
        }
        val stillActive = jdbc.query(
          conn,
          "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id = ? AND table_name = ? AND status IN ('B_PENDING', 'CAPTURE_READY')",
          captureId,
          table)
        if (stillActive.nonEmpty) throw new AdmissionRejected(id, new IllegalArgumentException("table already subscribed"))

        val schemaReady = jdbc
          .query(
            conn,
            "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?",
            captureId,
            table)
          .headOption
          .exists(_("schema_id") == schemaId)
        if (!schemaReady) throw new AdmissionRejected(id, new IllegalArgumentException("schema not ready"))

        val activationBucket = CdcTaskStore.activationBucketOf(id)
        val insertSql =
          """INSERT INTO pekko_capture_subscriptions(capture_id, request_id, table_name, generation, status, schema_id, last_group_seq, activation_bucket)
            |VALUES(?, ?, ?, ?, 'B_PENDING', ?, 0, ?)""".stripMargin
        jdbc.update(conn, insertSql, captureId, id, table, generation, schemaId, activationBucket)
        protectGcAdmission(conn, "subscription:" + id, "RECOVERY")

        anchor.foreach { case (offset, sequence, digest) =>
          val payload = MySQLCdcGroup.canonical(
            JsObject(
              "version"    -> JsNumber(1),
              "requestId"  -> JsString(id),
              "generation" -> JsString(generation),
              "offset"     -> offset.parseJson,
              "ack"        -> JsNumber(sequence),
              "digest"     -> JsString(digest)))
          appendRaw(conn, "B_INTENT:" + id, "B_INTENT", table, id, schemaId, payload, None, "")
        }
        find(conn, id).get
    }
  }

  def bind(conn: Connection, id: String, point: CapturePoint, resume: String, stop: Boolean): CaptureSubscription = {
    val s        = find(conn, id).getOrElse(throw new IllegalArgumentException("unknown marker intent"))
    val previous = if (stop) s.k else s.b
    if (s.status == "CANCELED") s
    else if (previous.nonEmpty) {
      // Idempotent replay. A marker transaction can be re-inspected after a capture restart or
      // while the reconciler races the callback path, and the re-observed END position may differ
      // from the durably recorded one. The persisted B/K frame is authoritative; rewriting it (or
      // failing the engine) would break every sibling table sharing this capture connection.
      s
    } else {
      require(if (stop) s.status == "CAPTURE_READY" else s.status == "B_PENDING", "invalid barrier state")
      val currentSchemaId = jdbc
        .query(
          conn,
          "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?",
          captureId,
          s.table)
        .headOption
        .map(_("schema_id"))
        .getOrElse(s.schemaId)
      if (!stop && currentSchemaId != s.schemaId) {
        cancelPending(conn, id)
        find(conn, id).get
      } else {
        val payload = MySQLCdcGroup.canonical(
          JsObject(
            "requestId"  -> JsString(id),
            "generation" -> JsString(s.generation),
            "point"      -> point.json.parseJson,
            "stop"       -> JsBoolean(stop)))
        val effectiveSchema = if (stop) currentSchemaId else s.schemaId
        val seq = appendRaw(
          conn,
          (if (stop) "K:" else "B:") + id,
          "BARRIER",
          s.table,
          id,
          effectiveSchema,
          payload,
          Some(point),
          resume)
        if (stop) {
          val kDigest = readFrame(conn, seq)("digest")
          val liveMaxGroup = jdbc
            .query(
              conn,
              """SELECT COALESCE(MAX(seq), 0) AS max_g
                |FROM pekko_capture_log
                |WHERE capture_id = ? AND subscription_id = ? AND kind = 'GROUP' AND seq < ?""".stripMargin,
              captureId,
              id,
              seq)
            .head("max_g")
            .toLong
          val trackedMaxGroup = jdbc
            .query(
              conn,
              "SELECT COALESCE(last_group_seq, 0) AS lg FROM pekko_capture_subscriptions WHERE capture_id = ? AND request_id = ?",
              captureId,
              id)
            .headOption
            .map(_("lg").toLong)
            .filter(_ < seq)
            .getOrElse(0L)
          val requiredGroupSeq = math.max(liveMaxGroup, trackedMaxGroup)
          jdbc.update(
            conn,
            "UPDATE pekko_capture_subscriptions SET status = 'CAPTURE_STOPPED', k_point = ? WHERE capture_id = ? AND request_id = ?",
            point.json,
            captureId,
            id)
          CaptureDrainStore.sealOnK(
            jdbc = jdbc,
            conn = conn,
            captureId = captureId,
            requestId = id,
            generation = s.generation,
            lineage = lineage,
            bSeq = s.bSequence,
            kSeq = seq,
            kDigest = kDigest,
            requiredGroupSeq = requiredGroupSeq)
        } else {
          jdbc.update(
            conn,
            "UPDATE pekko_capture_subscriptions SET status = 'CAPTURE_READY', b_point = ?, b_seq = ? WHERE capture_id = ? AND request_id = ?",
            point.json,
            seq,
            captureId,
            id)
        }
        find(conn, id).get
      }
    }
  }

  /**
   * Binds several subscriptions at one cursor point, inside the caller's transaction.
   *
   * Why: a page-wide `SUBSCRIBE_BATCH` marker has to give every subscription in the page the same lower boundary `B`.
   * Doing that with individual `bind` calls would commit them one by one, so a failure in the middle would leave
   * subscriptions whose marker is already consumed but which have no `B` - they can never reach `CAPTURE_READY` and
   * there is no marker left to replay. One transaction, or none.
   *
   * Per-row semantics are exactly `bind`'s: an already-bound subscription keeps its persisted barrier (idempotent
   * replay), and a schema change mid-flight cancels the pending row instead of binding it.
   *
   * The `B` frames are appended per subscription, so each still gets its own barrier sequence, which is what the ACK
   * chain records as covered.
   */
  def bindBatch(
      conn: Connection,
      ids: Vector[(String, CapturePoint, String)],
      stop: Boolean = false): Vector[(String, Option[Long])] =
    ids.map { case (id, point, resume) =>
      val bound = bind(conn, id, point, resume, stop)
      id -> bound.bSequence
    }

  def routes(conn: Connection, table: String): Vector[CaptureSubscription] = {
    val subscriptions = jdbc
      .query(
        conn,
        "SELECT * FROM pekko_capture_subscriptions WHERE capture_id = ? AND table_name = ?",
        captureId,
        table)
      .map(checked(conn, _))
    val bound = jdbc
      .query(
        conn,
        """SELECT DISTINCT subscription_id FROM pekko_capture_log WHERE capture_id = ? AND table_name = ? AND kind = 'BARRIER'
          |UNION
          |SELECT DISTINCT subscription_id FROM pekko_capture_log_pinned WHERE capture_id = ? AND table_name = ? AND kind = 'BARRIER'""".stripMargin,
        captureId,
        table,
        captureId,
        table)
      .map(_("subscription_id"))
      .toSet
    require(bound.subsetOf(subscriptions.map(_.requestId).toSet), "durable barrier lost its subscription registry")
    subscriptions
  }

  /**
   * Returns every `CAPTURE_READY` subscription whose retained `GROUP` backlog above its consumer
   * floor exceeds `perTableMaxBytes`.
   *
   * The floor and the backlog are computed in one statement. The previous shape ran the backlog sum
   * once per subscription, so a capture with 10k tables issued 10k round trips and the quota sweep
   * timed out every minute. This is a set query: `deliveries(capture_id, subscription_id, seq)`
   * serves the per-subscription range and `consumer_route(capture_id, subscription_id,
   * observed_floor)` serves the floor aggregation, both without touching unrelated subscriptions.
   */
  def overQuotaSubscriptions(conn: Connection, perTableMaxBytes: Long): Vector[(String, String, Long)] = {
    val sql =
      """SELECT q.request_id, q.table_name, q.bytes
        |FROM (
        |  SELECT f.request_id, f.table_name,
        |         COALESCE(SUM(OCTET_LENGTH(l.payload) + OCTET_LENGTH(COALESCE(l.resume_json, '')) + 256), 0) AS bytes
        |  FROM (
        |    SELECT s.capture_id, s.request_id, s.table_name, COALESCE(MIN(con.observed_floor), 0) AS floor_seq
        |    FROM pekko_capture_subscriptions s
        |    LEFT JOIN pekko_capture_consumers_v1 con
        |      ON con.capture_id = s.capture_id AND con.subscription_id = s.request_id
        |    WHERE s.capture_id = ? AND s.status = 'CAPTURE_READY'
        |    GROUP BY s.capture_id, s.request_id, s.table_name
        |  ) f
        |  LEFT JOIN pekko_capture_log l
        |    ON l.capture_id = f.capture_id
        |   AND l.subscription_id = f.request_id
        |   AND l.kind = 'GROUP'
        |   AND l.seq >= f.floor_seq
        |  GROUP BY f.request_id, f.table_name
        |) q
        |WHERE q.bytes > ?
        |ORDER BY q.request_id""".stripMargin
    jdbc.query(conn, sql, captureId, perTableMaxBytes).map { r =>
      (r("request_id"), r("table_name"), r("bytes").toLong)
    }
  }

  def recoverablePendingAt(conn: Connection, ack: Long, canonicalOffset: String): Vector[String] = {
    val unfinishedFence =
      jdbc.query(conn, "SELECT 1 FROM pekko_capture_fences WHERE capture_id = ? AND seq IS NULL AND action NOT IN ('V_BEGIN', 'V_END') LIMIT 1", captureId)
    if (unfinishedFence.nonEmpty) Vector.empty
    else {
      val pending = jdbc
        .query(
          conn,
          "SELECT * FROM pekko_capture_subscriptions WHERE capture_id = ? AND status = 'B_PENDING' ORDER BY request_id",
          captureId)
        .map(checked(conn, _))
      val valid = pending.forall { s =>
        val intentHash = MySQLCdcGroup.hash("B_INTENT:" + s.requestId)
        val record     = CaptureLogPartitionManager.lookupBySourceKey(jdbc, conn, captureId, intentHash)
        record.exists { case (intentSeq, _) =>
          val f        = readFrame(conn, intentSeq)
          val p        = f("payload").parseJson.asJsObject.fields
          val anchored = p.long("ack")
          val a        = readFrame(conn, anchored)
          val bExists =
            CaptureLogPartitionManager
              .lookupBySourceKey(jdbc, conn, captureId, MySQLCdcGroup.hash("B:" + s.requestId))
              .nonEmpty

          intentSeq > anchored &&
          a("kind") == "ACK" &&
          a("table_name") == MySQLCdcGroup.hash(canonicalOffset) &&
          ackAncestor(conn, ack, anchored) &&
          !bExists &&
          f("kind") == "B_INTENT" &&
          f("table_name") == s.table &&
          f("subscription_id") == s.requestId &&
          f("schema_id") == s.schemaId &&
          p.get("version").contains(JsNumber(1)) &&
          p.get("requestId").contains(JsString(s.requestId)) &&
          p.get("generation").contains(JsString(s.generation)) &&
          p.get("offset").contains(canonicalOffset.parseJson) &&
          p.get("digest").contains(JsString(a("digest")))
        }
      }
      if (valid) pending.map(_.requestId) else Vector.empty
    }
  }

  def requiredControls(
      conn: Connection,
      after: String,
      limit: Int): Vector[(String, String, String, String, String)] = {
    require(limit > 0 && limit <= 128)
    val sql =
      """SELECT * FROM (
        |  SELECT CONCAT('B:', request_id) AS cursor_key, request_id AS identity_key, 'SUBSCRIBE' AS action, table_name, generation
        |    FROM pekko_capture_subscriptions WHERE capture_id = ? AND b_point IS NOT NULL
        |  UNION ALL
        |  SELECT CONCAT('K:', request_id), request_id, 'STOP', table_name, generation
        |    FROM pekko_capture_subscriptions
        |    WHERE capture_id = ? AND k_point IS NOT NULL
        |      AND request_id NOT IN (
        |        SELECT subscription_id FROM pekko_capture_log
        |        WHERE capture_id = ? AND kind = 'SCHEMA_DROP' AND subscription_id <> ''
        |      )
        |      AND request_id NOT IN (
        |        SELECT subscription_id FROM pekko_capture_log_pinned
        |        WHERE capture_id = ? AND kind = 'SCHEMA_DROP' AND subscription_id <> ''
        |      )
        |  UNION ALL
        |  SELECT CONCAT('F:', f.fence_id), f.fence_id, f.action, s.table_name, s.generation
        |    FROM pekko_capture_fences f
        |    JOIN pekko_capture_subscriptions s ON f.capture_id = s.capture_id AND f.subscription_id = s.request_id
        |    WHERE f.capture_id = ? AND f.seq IS NOT NULL
        |) controls
        |WHERE cursor_key > ?
        |ORDER BY cursor_key
        |LIMIT ?""".stripMargin
    jdbc.query(conn, sql, captureId, captureId, captureId, captureId, captureId, after, limit).map { r =>
      val action = r("action")
      val operation =
        if (action == "SUBSCRIBE" || action == "STOP") markerId(r("identity_key"), action == "STOP")
        else fenceOperation(r("identity_key"))
      (r("cursor_key"), operation, action, r("table_name"), r("generation"))
    }
  }

  def registerFence(
      conn: Connection,
      id: String,
      subscriptionId: String,
      action: String,
      context: String): CaptureFence = {
    require(
      id.matches("[A-Za-z0-9_-]{1,128}") && Set("LOW", "HIGH", "F", "V_BEGIN", "V_END").contains(action),
      "invalid bootstrap fence")
    val sub = find(conn, subscriptionId).getOrElse(throw new IllegalArgumentException("unknown fence subscription"))
    require(sub.status == "CAPTURE_READY", "fence requires active capture")
    val payload = MySQLCdcGroup.canonical(context.parseJson)
    fenceOn(conn, id) match {
      case Some(f) =>
        require(
          f.subscriptionId == subscriptionId && f.action == action && f.context == payload,
          "bootstrap fence intent conflict")
        f
      case None =>
        val insertSql =
          """INSERT INTO pekko_capture_fences(capture_id, fence_id, operation_id, subscription_id, action, context_json)
            |VALUES(?, ?, ?, ?, ?, ?)""".stripMargin
        jdbc.update(conn, insertSql, captureId, id, fenceOperation(id), subscriptionId, action, payload)
        fenceOn(conn, id).get
    }
  }

  def fenceOn(conn: Connection, id: String): Option[CaptureFence] =
    jdbc
      .query(conn, "SELECT * FROM pekko_capture_fences WHERE capture_id = ? AND fence_id = ?", captureId, id)
      .headOption
      .map { r =>
        val seq   = Option(r("seq")).map(_.toLong)
        val point = Option(r("point_json")).map(CapturePoint.parse)
        require(seq.isDefined == point.isDefined, "incomplete bootstrap fence")
        seq.foreach { n =>
          val f = readFrame(conn, n)
          val expected = MySQLCdcGroup.canonical(
            JsObject("id" -> JsString(id), "action" -> JsString(r("action")), "context" -> r("context_json").parseJson))
          val matches =
            f("kind") == "FENCE" &&
              f("subscription_id") == r("subscription_id") &&
              f("payload") == expected &&
              f("point_json") == r("point_json")
          require(matches, "bootstrap fence binding conflict")
        }
        val covered = Option(r("covered_seq")).exists { a =>
          val ack = readFrame(conn, a.toLong)
          require(ack("kind") == "ACK", "bootstrap coverage is not an ACK proof")
          val refs = ack("payload").parseJson.asJsObject.arr("references")
          val hasRef = seq.exists { n =>
            val expectedDigest = JsString(readFrame(conn, n)("digest"))
            refs.exists { v =>
              val f = v.asJsObject.fields
              f.get("sequence").contains(JsNumber(n)) && f.get("digest").contains(expectedDigest)
            }
          }
          require(hasRef, "bootstrap coverage reference missing")
          true
        }
        val obsolete = point.exists(p => find(conn, r("subscription_id")).flatMap(_.k).exists(p.after))
        CaptureFence(
          id,
          r("subscription_id"),
          r("action"),
          r("context_json"),
          point,
          seq,
          covered && !obsolete,
          obsolete)
      }

  def fenceIntent(
      conn: Connection,
      operation: String,
      table: String,
      generation: String): Option[(CaptureFence, CaptureSubscription)] =
    jdbc
      .query(
        conn,
        "SELECT fence_id FROM pekko_capture_fences WHERE capture_id = ? AND operation_id = ?",
        captureId,
        operation)
      .headOption
      .flatMap(r => fenceOn(conn, r("fence_id")))
      .map { f =>
        val sub = find(conn, f.subscriptionId).get
        require(sub.table == table && sub.generation == generation, "bootstrap marker identity conflict")
        f -> sub
      }

  def registerFenceBatch(
      conn: Connection,
      requests: Vector[(String, String, String, String)]): Vector[CaptureFence] = {
    require(requests.size <= FenceBatchMarker.MaxItems, "fence batch exceeds limit")
    require(requests.map(_._1).distinct.size == requests.size, "duplicate fence batch request")
    requests.map { case (id, subscriptionId, action, context) =>
      registerFence(conn, id, subscriptionId, action, context)
    }
  }

  def fencesById(conn: Connection, ids: Vector[String]): Map[String, (CaptureFence, CaptureSubscription)] = {
    require(ids.size <= FenceBatchMarker.MaxItems, "fence batch exceeds limit")
    ids.flatMap { fid =>
      fenceOn(conn, fid).flatMap { f =>
        find(conn, f.subscriptionId).map(sub => fid -> (f -> sub))
      }
    }.toMap
  }

  def bindFenceBatch(
      conn: Connection,
      ids: Vector[String],
      point: CapturePoint,
      resume: String): Vector[(String, Long)] = {
    require(ids.size <= FenceBatchMarker.MaxItems, "fence batch exceeds limit")
    ids.map(id => id -> bindFence(conn, id, point, resume))
  }

  def bindFence(conn: Connection, id: String, point: CapturePoint, resume: String): Long = {
    val f   = fenceOn(conn, id).getOrElse(throw new IllegalArgumentException("unknown bootstrap fence"))
    val sub = find(conn, f.subscriptionId).get
    f.sequence match {
      case Some(n) =>
        require(f.point.contains(point), "bootstrap fence moved")
        n
      case None =>
        require(sub.b.exists(point.after), "bootstrap fence precedes capture interval")
        val payload = MySQLCdcGroup.canonical(
          JsObject("id" -> JsString(id), "action" -> JsString(f.action), "context" -> f.context.parseJson))
        val n =
          appendRaw(conn, "fence:" + id, "FENCE", sub.table, sub.requestId, sub.schemaId, payload, Some(point), resume)
        jdbc.update(
          conn,
          "UPDATE pekko_capture_fences SET point_json = ?, seq = ? WHERE capture_id = ? AND fence_id = ?",
          point.json,
          n,
          captureId,
          id)
        n
    }
  }

  /**
   * Isolates an active single-table subscription on upstream `DROP TABLE` or `TRUNCATE TABLE`
   * so `SharedMySQLCapture` never crashes with blast radius across sibling tables:
   *   - `B_PENDING` subscriptions are canceled immediately (`CANCELED`).
   *   - `CAPTURE_READY` subscriptions are sealed with a `K` barrier (`CAPTURE_STOPPED`) at the
   *     destructive DDL position, preserving all pre-DDL `[B, K)` frames while detaching future routes.
   */
  def isolateDestructiveDdl(
      conn: Connection,
      table: String,
      fenceAt: Option[(CapturePoint, String)]): String =
    activeSubscription(conn, table) match {
      case Some(s) if s.status == "B_PENDING" =>
        cancelPending(conn, s.requestId)
        s.requestId
      case Some(s) if s.status == "CAPTURE_READY" =>
        val b            = s.b.get
        val (pt, resume) = fenceAt.getOrElse((b.copy(row = b.row + 1), ""))
        val safePoint    = if (pt.after(b)) pt else b.copy(row = b.row + 1)
        bind(conn, s.requestId, safePoint, resume, stop = true)
        s.requestId
      case _ => ""
    }

  def isDestructivelyFenced(conn: Connection, subscriptionId: String): Boolean = {
    val activeSql =
      "SELECT 1 FROM pekko_capture_log WHERE capture_id = ? AND subscription_id = ? AND kind = 'SCHEMA_DROP' LIMIT 1"
    val pinnedSql =
      "SELECT 1 FROM pekko_capture_log_pinned WHERE capture_id = ? AND subscription_id = ? AND kind = 'SCHEMA_DROP' LIMIT 1"
    jdbc.query(conn, activeSql, captureId, subscriptionId).nonEmpty ||
    jdbc.query(conn, pinnedSql, captureId, subscriptionId).nonEmpty
  }

  /**
   * Prunes orphaned unbound fences (`seq IS NULL`) belonging to non-active subscriptions and
   * returns `(operationId, action, tableName, generation)` tuples for all in-flight `B_PENDING`
   * subscriptions and active unbound fences (`LOW` / `HIGH` / `F`) so startup recovery can
   * idempotently guarantee their presence in `pekko_capture_control` before resuming binlog read.
   * Verification markers are evidence for one request and are never reissued on recovery.
   */
  def reconcileUnboundControls(conn: Connection): Vector[(String, String, String, String)] = {
    val pruneStaleFencesSql =
      """DELETE FROM pekko_capture_fences
        |WHERE capture_id = ? AND seq IS NULL
        |  AND subscription_id NOT IN (
        |    SELECT request_id FROM pekko_capture_subscriptions
        |    WHERE capture_id = ? AND status = 'CAPTURE_READY'
        |  )""".stripMargin
    jdbc.update(conn, pruneStaleFencesSql, captureId, captureId)

    val pendingSubs = jdbc
      .query(
        conn,
        "SELECT request_id, table_name, generation FROM pekko_capture_subscriptions WHERE capture_id = ? AND status = 'B_PENDING' ORDER BY request_id",
        captureId)
      .map(r => (markerId(r("request_id"), stop = false), "SUBSCRIBE", r("table_name"), r("generation")))

    val pendingFences = jdbc
      .query(
        conn,
        """SELECT f.operation_id, f.action, s.table_name, s.generation
          |FROM pekko_capture_fences f
          |JOIN pekko_capture_subscriptions s
          |  ON f.capture_id = s.capture_id AND f.subscription_id = s.request_id
          |WHERE f.capture_id = ? AND f.seq IS NULL AND s.status = 'CAPTURE_READY'
          |  AND f.action NOT IN ('V_BEGIN', 'V_END')
          |ORDER BY f.fence_id""".stripMargin,
        captureId)
      .map(r => (r("operation_id"), r("action"), r("table_name"), r("generation")))

    pendingSubs ++ pendingFences
  }
}
