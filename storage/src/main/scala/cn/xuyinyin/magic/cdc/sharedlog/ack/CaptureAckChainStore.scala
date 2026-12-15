package cn.xuyinyin.magic.cdc.sharedlog.ack

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureLogPartitionManager, CapturePoint}
import cn.xuyinyin.magic.cdc.model.JsonFields._

import spray.json._

import java.sql.Connection
import scala.collection.mutable
import scala.util.Try

/** Traverses the actual D ACK's immutable parent chain, with a bounded recovery budget. */
private[magic] object CaptureAckProof {

  final case class Result(
      anchorInChain: Boolean,
      barrierReferenced: Boolean,
      anchorOffsetMatches: Boolean,
      referenced: Set[Long])

  def inspect(
      head: Long,
      anchor: Long,
      barrier: Long,
      expectedOffset: String,
      read: Long => Map[String, String]): Result = {
    val deadline       = System.nanoTime() + 15000000000L
    var next           = Option(head)
    var count          = 0
    var referenceCount = 0
    var foundAnchor    = false
    var foundBarrier   = false
    var sameOffset     = false
    val referenced     = mutable.Set.empty[Long]

    while (next.nonEmpty) {
      require(count < 4096 && System.nanoTime() < deadline, "ACK proof budget exceeded")
      val seq     = next.get
      val current = read(seq)
      count += 1
      require(current("kind") == "ACK", "ACK parent is not an ACK")
      val payload = current("payload").parseJson.asJsObject.fields
      val offset  = MySQLCdcGroup.canonical(payload("offset"))
      require(current("table_name") == MySQLCdcGroup.hash(offset), "ACK offset binding conflict")
      if (seq == head) require(offset == expectedOffset, "actual D ACK offset conflict")
      if (seq == anchor) {
        foundAnchor = true
        sameOffset = offset == expectedOffset
      }

      def verifyRef(v: JsValue): Long = {
        require(System.nanoTime() < deadline, "ACK proof budget exceeded")
        val f = v.asJsObject.fields
        val n = f.long("sequence")
        require(n < seq, "capture proof cycle")
        val target = read(n)
        require(target("digest") == f.str("digest"), "capture proof digest conflict")
        n
      }

      payload.arr("references").foreach { value =>
        referenceCount += 1
        require(referenceCount <= 65536, "ACK reference proof budget exceeded")
        val n = verifyRef(value)
        referenced += n
        if (n == barrier) {
          require(read(n)("kind") == "BARRIER", "B reference is not a barrier")
          foundBarrier = true
        }
      }
      next = payload("parent") match {
        case JsNull => None
        case parent => Some(verifyRef(parent))
      }
    }
    Result(foundAnchor, foundBarrier, sameOffset, referenced.toSet)
  }
}

/**
 * Owns `ACK` coverage recording, checkpoint anchor chain verification (`pekko_capture_ack_checkpoints_v1`),
 * and online historical `GROUP` + `ACK` log garbage collection.
 */
final private[cdc] class CaptureAckChainStore(
    captureId: String,
    jdbc: FencedJdbc,
    readFrame: (Connection, Long) => Map[String, String],
    appendRaw: (Connection, String, String, String, String, String, String, Option[CapturePoint], String) => Long,
    frameDigest: (String, String, String, String, String, Option[String]) => String) {

  private val recentFrameDigests = new java.util.LinkedHashMap[java.lang.Long, String](2048, 0.75f, true) {
    override protected def removeEldestEntry(eldest: java.util.Map.Entry[java.lang.Long, String]): Boolean =
      size() > 16384
  }

  def rememberDigest(seq: Long, digest: String): Unit =
    recentFrameDigests.synchronized { recentFrameDigests.put(java.lang.Long.valueOf(seq), digest); () }

  private def lookupCachedDigest(seq: Long): Option[String] =
    recentFrameDigests.synchronized(Option(recentFrameDigests.get(java.lang.Long.valueOf(seq))))

  def offsetKey(offset: String): String = {
    val root   = offset.parseJson.asJsObject
    val target = root.fields.get("offset").getOrElse(root).asJsObject.fields
    val kept   = target.filter { case (k, _) => Set("file", "pos", "event", "row", "gtids", "snapshot").contains(k) }
    MySQLCdcGroup.canonical(JsObject(kept))
  }

  /**
   * Appends a cryptographic `ACK` frame linking `offset` to the previous `ACK` parent and all newly
   * covered `GROUP` / `BARRIER` / `SCHEMA` frame sequences, advancing the capture reader frontier.
   *
   * @param conn       active fenced state-database connection
   * @param offset     serialized Debezium restart offset payload
   * @param references sequence numbers of `pekko_capture_log` frames covered by this callback
   * @return assigned monotonic sequence number of the newly appended `ACK` frame
   */
  def coverSequence(conn: Connection, offset: String, references: Vector[Long]): Long = {
    val distinctRefs                      = references.distinct.sorted
    val (canonicalOffset, payload, _, _, _) = buildAckFrame(conn, offset, distinctRefs, Map.empty)
    val ack =
      appendRaw(conn, "ack:" + payload, "ACK", MySQLCdcGroup.hash(canonicalOffset), "", "", payload, None, offset)
    coverUncoveredFences(conn, distinctRefs, ack)
    jdbc.update(conn, "UPDATE pekko_capture_readers SET frontier = ? WHERE capture_id = ?", offset, captureId)
    ack
  }

  /**
   * Appends or deduplicates the covering `ACK` frame inside the same fenced JDBC transaction as
   * `MySQLCaptureStore.appendBatchAndCover`, collapsing reader-head (`next_seq`, `used_bytes`) and
   * `frontier` advancement into a single `UPDATE pekko_capture_readers` statement.
   */
  private[cdc] def coverSequenceInBatchTx(
      conn: Connection,
      offset: String,
      references: Vector[Long],
      inTxDigests: Map[Long, String],
      nextSeqStart: Long,
      usedBytesStart: Long,
      addedGroupBytes: Long,
      maxBytes: Long): (Long, Long, Option[(Long, String)]) = {
    val distinctRefs                                    = references.distinct.sorted
    val (_, payload, tableHash, ackKeyHash, ackDigest) = buildAckFrame(conn, offset, distinctRefs, inTxDigests)
    CaptureLogPartitionManager.lookupBySourceKey(jdbc, conn, captureId, ackKeyHash) match {
      case Some((existingAckSeq, existingDigest)) =>
        require(existingDigest == ackDigest, "capture occurrence content conflict")
        coverUncoveredFences(conn, distinctRefs, existingAckSeq)
        if (addedGroupBytes > 0L) {
          jdbc.update(
            conn,
            "UPDATE pekko_capture_readers SET next_seq = ?, used_bytes = used_bytes + ?, frontier = ? WHERE capture_id = ?",
            nextSeqStart,
            addedGroupBytes,
            offset,
            captureId)
        } else {
          jdbc.update(conn, "UPDATE pekko_capture_readers SET frontier = ? WHERE capture_id = ?", offset, captureId)
        }
        (existingAckSeq, addedGroupBytes, None)

      case None =>
        val storedAckPayload = CapturePayloadCodec.encodeStoredPayload("ACK", payload)
        val ackBytes =
          storedAckPayload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + offset.length + 256L
        val totalAddedBytes = addedGroupBytes + ackBytes
        require(BigInt(usedBytesStart) + BigInt(totalAddedBytes) <= BigInt(maxBytes), "capture log capacity exhausted")
        val ackSeq = nextSeqStart
        jdbc.update(
          conn,
          "INSERT INTO pekko_capture_log VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
          captureId,
          ackSeq,
          ackKeyHash,
          "ACK",
          tableHash,
          "",
          "",
          storedAckPayload,
          ackDigest,
          null,
          offset)
        coverUncoveredFences(conn, distinctRefs, ackSeq)
        jdbc.update(
          conn,
          "UPDATE pekko_capture_readers SET next_seq = ?, used_bytes = used_bytes + ?, frontier = ? WHERE capture_id = ?",
          ackSeq + 1L,
          totalAddedBytes,
          offset,
          captureId)
        (ackSeq, totalAddedBytes, Some(ackSeq -> ackDigest))
    }
  }

  private def buildAckFrame(
      conn: Connection,
      offset: String,
      distinctRefs: Vector[Long],
      inTxDigests: Map[Long, String]): (String, String, String, String, String) = {
    def refJsonObj(seq: Long, digest: String): JsValue =
      JsObject("sequence" -> JsNumber(seq), "digest" -> JsString(digest))

    val parentSql =
      "SELECT seq, digest FROM pekko_capture_log WHERE capture_id = ? AND kind = 'ACK' ORDER BY seq DESC LIMIT 1"
    val parent = jdbc
      .query(conn, parentSql, captureId)
      .headOption
      .orElse(
        jdbc
          .query(
            conn,
            "SELECT seq, digest FROM pekko_capture_log_pinned WHERE capture_id = ? AND kind = 'ACK' ORDER BY seq DESC LIMIT 1",
            captureId)
          .headOption)
    val refFrames =
      if (distinctRefs.isEmpty) Map.empty[Long, String]
      else loadAndVerifyRefDigests(conn, distinctRefs, inTxDigests)

    val refJson = distinctRefs.map { n =>
      val digest =
        refFrames.getOrElse(
          n,
          throw new IllegalArgumentException(
            s"${CaptureAckChainStore.MissingFrameMessage} phase=cover missingSeq=$n references=${distinctRefs.size}"))
      refJsonObj(n, digest)
    }
    val canonicalOffset = offsetKey(offset)
    val payload = MySQLCdcGroup.canonical(
      JsObject(
        "offset"     -> canonicalOffset.parseJson,
        "parent"     -> parent.map(r => refJsonObj(r("seq").toLong, r("digest"))).getOrElse(JsNull),
        "references" -> JsArray(refJson)))
    val tableHash  = MySQLCdcGroup.hash(canonicalOffset)
    val ackKeyHash = MySQLCdcGroup.hash("ack:" + payload)
    val ackDigest  = frameDigest("ACK", tableHash, "", "", payload, None)
    (canonicalOffset, payload, tableHash, ackKeyHash, ackDigest)
  }

  private def coverUncoveredFences(conn: Connection, distinctRefs: Vector[Long], ackSeq: Long): Unit =
    if (distinctRefs.nonEmpty) {
      val hasUncoveredFences = jdbc
        .query(
          conn,
          "SELECT 1 FROM pekko_capture_fences WHERE capture_id = ? AND seq IS NOT NULL AND covered_seq IS NULL LIMIT 1",
          captureId)
        .nonEmpty
      if (hasUncoveredFences) {
        distinctRefs.grouped(256).foreach { chunk =>
          val placeholders = chunk.map(_ => "?").mkString(",")
          val updateFenceSql =
            s"UPDATE pekko_capture_fences SET covered_seq = COALESCE(covered_seq, ?) WHERE capture_id = ? AND seq IN ($placeholders)"
          val ps = conn.prepareStatement(updateFenceSql)
          ps.setQueryTimeout(10)
          try {
            ps.setLong(1, ackSeq)
            ps.setString(2, captureId)
            chunk.zipWithIndex.foreach { case (s, i) => ps.setLong(i + 3, s) }
            ps.executeUpdate()
          } finally ps.close()
        }
      }
    }

  private def loadAndVerifyRefDigests(
      conn: Connection,
      distinctRefs: Vector[Long],
      inTxDigests: Map[Long, String]): Map[Long, String] = {
    val found = mutable.Map.empty[Long, String]
    distinctRefs.foreach { seq =>
      inTxDigests.get(seq).orElse(lookupCachedDigest(seq)).foreach(d => found.update(seq, d))
    }
    def scanTable(tableName: String, seqs: Vector[Long]): Unit =
      seqs.grouped(256).foreach { chunk =>
        val placeholders = chunk.map(_ => "?").mkString(",")
        val sql =
          s"""SELECT seq, kind, table_name, subscription_id, schema_id, payload, digest, point_json
             |FROM $tableName
             |WHERE capture_id = ? AND seq IN ($placeholders)""".stripMargin
        val ps = conn.prepareStatement(sql)
        ps.setQueryTimeout(10)
        try {
          ps.setString(1, captureId)
          chunk.zipWithIndex.foreach { case (s, i) => ps.setLong(i + 2, s) }
          val rs = ps.executeQuery()
          try {
            while (rs.next()) {
              val seq     = rs.getLong(1)
              val kind    = rs.getString(2)
              val tbl     = rs.getString(3)
              val sub     = rs.getString(4)
              val schema  = rs.getString(5)
              val payload = CapturePayloadCodec.decodeStoredPayload(rs.getString(6))
              val digest  = rs.getString(7)
              val point   = Option(rs.getString(8))
              require(frameDigest(kind, tbl, sub, schema, payload, point) == digest, "capture frame corrupted")
              found.update(seq, digest)
              rememberDigest(seq, digest)
            }
          } finally rs.close()
        } finally ps.close()
      }

    val uncached = distinctRefs.filterNot(found.contains)
    if (uncached.nonEmpty) {
      scanTable("pekko_capture_log", uncached)
      val missing = uncached.filterNot(found.contains)
      if (missing.nonEmpty) {
        scanTable("pekko_capture_log_pinned", missing)
      }
    }
    found.toMap
  }

  def verifyChain(conn: Connection, head: Long): Unit = {
    var ckptOpt = readCheckpointAnchor(conn)
    val floor   = oldestRetainedAckSeq(conn)

    /**
     * Is `seq` old enough that its absence is explained by retention rather than by corruption?
     *
     * Two independent reasons, both of which the reclaim paths guarantee:
     *   - `seq < floor`: the frame is older than everything still retained, and every reclaim path
     *     deletes from the bottom of the log, so the surviving prefix is contiguous;
     *   - `seq < ckptSeq` with a readable, digest-matching anchor: checkpoint folding only seals an
     *     anchor after the whole prefix below it verified, so the anchor itself attests that region.
     */
    def verifyGap(seq: Long, from: Long): Unit = {
      // GC can commit after anchorCovers but before the frame lookup. Re-read once on a miss,
      // keeping the original retention floor so a new hole cannot move its own acceptance boundary.
      if (seq >= floor) {
        ckptOpt = readCheckpointAnchor(conn)
        require(
          anchorAttests(seq),
          s"${CaptureAckChainStore.MissingFrameMessage} phase=verifyChain head=$head from=$from missingSeq=$seq " +
            s"floor=$floor checkpoint=${ckptOpt.map(_._1.toString).getOrElse("none")}")
      }
    }

    def anchorAttests(seq: Long): Boolean =
      ckptOpt.exists { case (ckptSeq, ckptDigest) =>
        seq < ckptSeq && frameOrMiss(conn, ckptSeq).exists { anchorFrame =>
          anchorFrame("kind") == "ACK" && anchorFrame("digest") == ckptDigest
        }
      }

    def anchorCovers(seq: Long): Boolean = {
      if (ckptOpt.forall(_._1 < seq)) ckptOpt = readCheckpointAnchor(conn)
      ckptOpt.exists { case (ckptSeq, ckptDigest) =>
        seq <= ckptSeq && {
          frameOrMiss(conn, ckptSeq).exists { anchorFrame =>
            anchorFrame("kind") == "ACK" && anchorFrame("digest") == ckptDigest
          }
        }
      }
    }

    var next = Option(head)
    while (next.nonEmpty) {
      val seq = next.get
      frameOrMiss(conn, seq) match {
        case None =>
          verifyGap(seq, seq)
          next = None
        case Some(current) =>
          require(current("kind") == "ACK", "invalid capture proof chain")
          if (anchorCovers(seq)) {
            next = None
          } else {
            val p = current("payload").parseJson.asJsObject.fields
            p.arr("references").foreach(v => verifyReferencedFrame(conn, seq, v))
            next = p("parent") match {
              case JsNull => None
              case parent =>
                val parentSeq = parent.asJsObject.fields.long("sequence")
                require(parentSeq < seq, "capture proof cycle")
                if (anchorCovers(parentSeq)) None
                else
                  frameOrMiss(conn, parentSeq) match {
                    case None =>
                      verifyGap(parentSeq, seq)
                      None
                    case Some(parentFrame) =>
                      require(parentFrame("digest") == parent.asJsObject.fields.str("digest"), "capture proof digest conflict")
                      Some(parentSeq)
                  }
            }
          }
      }
    }
  }

  /**
   * Reads a chain link, distinguishing "this frame was reclaimed" from "the database is broken".
   * Only the retention message is turned into `None`; any other failure still propagates.
   */
  private def frameOrMiss(conn: Connection, seq: Long): Option[Map[String, String]] =
    try Some(readFrame(conn, seq))
    catch {
      case e: IllegalArgumentException
          if Option(e.getMessage).contains(CaptureAckChainStore.MissingFrameMessage) =>
        None
    }

  /**
   * Oldest `ACK` still present in `L` (live or pinned); `Long.MaxValue` when no ACK survives.
   *
   * Scoped to `ACK` on purpose: the proof chain is made of `ACK` links only, so a surviving `GROUP`
   * or `PROFILE` frame at a lower sequence says nothing about where the chain was truncated.
   */
  private def oldestRetainedAckSeq(conn: Connection): Long = {
    val live = jdbc
      .query(conn, "SELECT MIN(seq) AS m FROM pekko_capture_log WHERE capture_id = ? AND kind = 'ACK'", captureId)
      .headOption
      .flatMap(r => Option(r("m")))
      .map(_.toLong)
    val pinned = jdbc
      .query(
        conn,
        "SELECT MIN(seq) AS m FROM pekko_capture_log_pinned WHERE capture_id = ? AND kind = 'ACK'",
        captureId)
      .headOption
      .flatMap(r => Option(r("m")))
      .map(_.toLong)
    Vector(live, pinned).flatten.foldLeft(Long.MaxValue)(math.min)
  }

  private def verifyReferencedFrame(conn: Connection, ackSeq: Long, refJson: JsValue): Unit = {
    val f = refJson.asJsObject.fields
    val n = f.long("sequence")
    require(n < ackSeq, "capture proof cycle")
    CaptureLogPartitionManager.lookupFrameRow(jdbc, conn, captureId, n).foreach { r =>
      val decoded = CapturePayloadCodec.decodeStoredPayload(r("payload"))
      val actual =
        frameDigest(r("kind"), r("table_name"), r("subscription_id"), r("schema_id"), decoded, Option(r("point_json")))
      require(actual == r("digest"), "capture frame corrupted")
      require(r("digest") == f.str("digest"), "capture proof digest conflict")
    }
  }

  def ackAncestor(conn: Connection, latest: Long, ancestor: Long): Boolean = {
    val ckptOpt = readCheckpointAnchor(conn)
    var next    = Option(latest)
    var found   = false
    while (!found && next.nonEmpty && next.get >= ancestor) {
      val cur = next.get
      frameOrMiss(conn, cur) match {
        case None =>
          // The link was reclaimed, so ancestry cannot be proven from frames alone. Stop rather than
          // throw: an unprovable intent must be refused, not turned into a capture-wide failure.
          next = None
        case Some(current) if cur == ancestor =>
          found = true
        case Some(current) =>
          if (ckptOpt.exists { case (ckptSeq, ckptDigest) =>
              cur == ckptSeq && current("digest") == ckptDigest && ancestor < ckptSeq
            }) {
            found = frameOrMiss(conn, ancestor).exists(_("kind") == "ACK")
            next = None
          } else {
            val fields = current("payload").parseJson.asJsObject.fields
            next = fields("parent") match {
              case JsNull => None
              case value  => Some(value.asJsObject.long("sequence"))
            }
          }
      }
    }
    found
  }

  private def readCheckpointAnchor(conn: Connection): Option[(Long, String)] =
    Try {
      val sql = "SELECT checkpoint_seq, checkpoint_digest FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id = ?"
      jdbc.query(conn, sql, captureId).headOption.map(r => r("checkpoint_seq").toLong -> r("checkpoint_digest"))
    }.getOrElse(None)

  /**
   * Reclaims `GROUP` frames per subscription up to `MIN(safe_floor) - 1` across active consumers,
   * and unconditionally reclaims orphaned `GROUP` frames belonging to `CANCELED` or `CAPTURE_STOPPED` subscriptions.
   *
   * Safety invariant (A2.4 / B6.3): for `BOOTSTRAP` consumers with verified retention active
   * (`journal_floor > 0` or `pekko_capture_gc_state_v1.discovery_status = 'COMPLETE'`), physical deletion
   * strictly uses `LEAST(observed_floor, journal_floor)` so frames in `[journal_floor, observed_floor)`
   * are NEVER reclaimed before `BootstrapJournalProgressVerifier` proves durable `event_journal` state.
   *
   * @param conn          active fenced state-database connection
   * @param maxDeleteRows upper bound on rows deleted in one sweep to avoid long InnoDB write locks
   * @return `(deletedFrameCount, freedBytes, remainingUsedBytes)`
   */
  def reclaimConsumedGroups(conn: Connection, maxDeleteRows: Int): (Int, Long, Long) = {
    val activeFloorSql =
      """SELECT s.request_id AS sub_id,
        |       MIN(CASE
        |         WHEN c.consumer_kind = 'BOOTSTRAP' AND (c.journal_floor > 0 OR COALESCE(g.discovery_status, 'UNKNOWN') = 'COMPLETE')
        |           THEN LEAST(c.observed_floor, c.journal_floor)
        |         ELSE c.observed_floor
        |       END) AS floor_seq
        |FROM pekko_capture_subscriptions s
        |JOIN pekko_capture_consumers_v1 c
        |  ON c.capture_id = s.capture_id AND c.subscription_id = s.request_id
        |LEFT JOIN pekko_capture_gc_state_v1 g
        |  ON g.capture_id = s.capture_id
        |WHERE s.capture_id = ? AND s.status = 'CAPTURE_READY'
        |GROUP BY s.request_id""".stripMargin
    val activeFloors = jdbc.query(conn, activeFloorSql, captureId).flatMap { r =>
      val floor = r("floor_seq").toLong - 1L
      if (floor > 0L) Some(r("sub_id") -> floor) else None
    }

    val stoppedSql =
      "SELECT request_id AS sub_id FROM pekko_capture_subscriptions WHERE capture_id = ? AND status IN ('CANCELED', 'CAPTURE_STOPPED')"
    val stoppedSubs = jdbc.query(conn, stoppedSql, captureId).map(_("sub_id"))

    var remainingBudget = maxDeleteRows
    val allSeqs         = Vector.newBuilder[Long]
    var totalFreedBytes = 0L

    activeFloors.foreach { case (subId, safeFloor) =>
      if (remainingBudget > 0) {
        val sql =
          """SELECT seq, OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json, '')) + 256 AS sz
            |FROM pekko_capture_log
            |WHERE capture_id = ? AND subscription_id = ? AND kind = 'GROUP' AND seq <= ?
            |ORDER BY seq ASC LIMIT ?""".stripMargin
        val candidates = jdbc.query(conn, sql, captureId, subId, safeFloor, remainingBudget)
        candidates.foreach { r =>
          allSeqs += r("seq").toLong
          totalFreedBytes += r("sz").toLong
        }
        remainingBudget -= candidates.size
      }
    }

    stoppedSubs.foreach { subId =>
      if (remainingBudget > 0) {
        val sql =
          """SELECT seq, OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json, '')) + 256 AS sz
            |FROM pekko_capture_log
            |WHERE capture_id = ? AND subscription_id = ? AND kind = 'GROUP'
            |ORDER BY seq ASC LIMIT ?""".stripMargin
        val candidates = jdbc.query(conn, sql, captureId, subId, remainingBudget)
        candidates.foreach { r =>
          allSeqs += r("seq").toLong
          totalFreedBytes += r("sz").toLong
        }
        remainingBudget -= candidates.size
      }
    }

    val deleted = deleteFramesAndAdjustBytes(conn, "GROUP", allSeqs.result(), totalFreedBytes, batchChunk = 500)
    releaseTerminalConsumers(conn)
    deleted
  }

  /**
   * Drops consumer rows belonging to terminally cancelled subscriptions.
   *
   * Why this is not just housekeeping: a consumer row pins `journal_floor`, and once the log GC has
   * reclaimed the frames below that floor the row can neither resume nor be verified — every
   * re-subscription of that table then deferred forever with `capture proof references a missing
   * frame`. 29 of 74 rows were in that state on a long-running deployment, and the only recovery was
   * a hand-written DELETE. Released at the terminal transition instead, the rows never accumulate.
   *
   * `CAPTURE_STOPPED` is deliberately excluded: a stopped subscription may still have a worker
   * draining its last batch, and deleting the row mid-flight would fail that ack.
   */
  private def releaseTerminalConsumers(conn: Connection): Int = {
    val sql =
      """DELETE c FROM pekko_capture_consumers_v1 c
        |JOIN pekko_capture_subscriptions s
        |  ON s.capture_id = c.capture_id AND s.request_id = c.subscription_id
        |WHERE c.capture_id = ? AND s.status = 'CANCELED'""".stripMargin
    Try(jdbc.update(conn, sql, captureId)).getOrElse(0)
  }

  /**
   * Folds the historical `ACK` hash chain by sealing a monotonic checkpoint anchor in
   * `pekko_capture_ack_checkpoints_v1`, then deletes older `ACK` frames while preserving any `ACK`
   * still referenced by an active `pekko_capture_fences.covered_seq` proof.
   *
   * @param conn             active fenced state-database connection
   * @param retainRecentAcks minimum tail of recent `ACK` frames retained above the folded anchor
   * @param maxDeleteRows    maximum `ACK` rows deleted per transaction batch
   * @return `(deletedAckCount, freedBytes, remainingUsedBytes)`
   */
  def checkpointAndReclaimHistoricalAcks(
      conn: Connection,
      retainRecentAcks: Int,
      maxDeleteRows: Int): (Int, Long, Long) = {
    val recentSql =
      "SELECT seq, digest FROM pekko_capture_log WHERE capture_id = ? AND kind = 'ACK' ORDER BY seq DESC LIMIT ?"
    val recentAcks = jdbc.query(conn, recentSql, captureId, retainRecentAcks)
    if (recentAcks.size < retainRecentAcks) {
      (0, 0L, currentUsedBytes(conn))
    } else {
      val anchorRow    = recentAcks.last
      val rawAnchorSeq = anchorRow("seq").toLong
      val dOffsetFloorOpt: Option[Long] = Try {
        jdbc
          .query(conn, "SELECT offset_val FROM capture_offsets WHERE offset_val IS NOT NULL")
          .flatMap { r =>
            val hash = MySQLCdcGroup.hash(offsetKey(r("offset_val")))
            jdbc
              .query(
                conn,
                "SELECT seq FROM pekko_capture_log WHERE capture_id = ? AND kind = 'ACK' AND table_name = ? ORDER BY seq DESC LIMIT 1",
                captureId,
                hash)
              .headOption
              .map(_("seq").toLong)
          }
          .minOption
      }.toOption.flatten
      val anchorSeq = dOffsetFloorOpt match {
        case Some(dSeq) if dSeq < rawAnchorSeq => dSeq
        case _                                 => rawAnchorSeq
      }
      val anchorDigest =
        if (anchorSeq == rawAnchorSeq) anchorRow("digest")
        else readFrame(conn, anchorSeq)("digest")
      val verifiedAnchor = readFrame(conn, anchorSeq)
      require(
        verifiedAnchor("kind") == "ACK" && verifiedAnchor("digest") == anchorDigest,
        "ACK checkpoint anchor corrupted")

      val upsertCkptSql =
        if (CaptureLogPartitionManager.isMySql(conn))
          """INSERT INTO pekko_capture_ack_checkpoints_v1(capture_id, checkpoint_seq, checkpoint_digest, updated_at)
            |VALUES(?, ?, ?, ?)
            |ON DUPLICATE KEY UPDATE
            |  checkpoint_seq    = GREATEST(checkpoint_seq, VALUES(checkpoint_seq)),
            |  checkpoint_digest = IF(VALUES(checkpoint_seq) >= checkpoint_seq, VALUES(checkpoint_digest), checkpoint_digest),
            |  updated_at        = VALUES(updated_at)""".stripMargin
        else
          """MERGE INTO pekko_capture_ack_checkpoints_v1(capture_id, checkpoint_seq, checkpoint_digest, updated_at)
            |KEY(capture_id) VALUES(?, ?, ?, ?)""".stripMargin
      jdbc.update(conn, upsertCkptSql, captureId, anchorSeq, anchorDigest, System.currentTimeMillis())

      val ckpt = jdbc
        .query(conn, "SELECT checkpoint_seq FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id = ?", captureId)
        .head("checkpoint_seq")
        .toLong

      val pinned = mutable.Set[Long](ckpt)
      jdbc
        .query(
          conn,
          "SELECT DISTINCT covered_seq FROM pekko_capture_fences WHERE capture_id = ? AND covered_seq IS NOT NULL",
          captureId)
        .foreach(r => pinned += r("covered_seq").toLong)
      jdbc
        .query(
          conn,
          """SELECT payload FROM pekko_capture_log WHERE capture_id = ? AND kind = 'B_INTENT'
            |UNION
            |SELECT payload FROM pekko_capture_log_pinned WHERE capture_id = ? AND kind = 'B_INTENT'""".stripMargin,
          captureId,
          captureId)
        .foreach { r =>
          r("payload").parseJson.asJsObject.optLong("ack").foreach(pinned += _)
        }

      val candidateSql =
        """SELECT seq, OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json, '')) + 256 AS sz
          |FROM pekko_capture_log
          |WHERE capture_id = ? AND kind = 'ACK' AND seq < ?
          |ORDER BY seq ASC LIMIT ?""".stripMargin
      val candidates = jdbc
        .query(conn, candidateSql, captureId, ckpt, maxDeleteRows)
        .filterNot(r => pinned.contains(r("seq").toLong))

      val seqs       = candidates.map(_("seq").toLong)
      val freedBytes = candidates.map(_("sz").toLong).sum
      deleteFramesAndAdjustBytes(conn, "ACK", seqs, freedBytes, batchChunk = 1000)
    }
  }

  private def deleteFramesAndAdjustBytes(
      conn: Connection,
      kind: String,
      seqs: Vector[Long],
      freedBytes: Long,
      batchChunk: Int): (Int, Long, Long) =
    if (seqs.isEmpty) {
      (0, 0L, currentUsedBytes(conn))
    } else {
      seqs.grouped(batchChunk).foreach { chunk =>
        val placeholders = chunk.map(_ => "?").mkString(",")
        val ps = conn.prepareStatement(
          s"DELETE FROM pekko_capture_log WHERE capture_id = ? AND kind = ? AND seq IN ($placeholders)")
        ps.setQueryTimeout(30)
        try {
          ps.setString(1, captureId)
          ps.setString(2, kind)
          chunk.zipWithIndex.foreach { case (s, i) => ps.setLong(i + 3, s) }
          ps.executeUpdate()
        } finally ps.close()
      }
      jdbc.update(
        conn,
        "UPDATE pekko_capture_readers SET used_bytes = GREATEST(0, used_bytes - ?) WHERE capture_id = ?",
        freedBytes,
        captureId)
      (seqs.size, freedBytes, currentUsedBytes(conn))
    }

  private def currentUsedBytes(conn: Connection): Long =
    jdbc
      .query(conn, "SELECT used_bytes FROM pekko_capture_readers WHERE capture_id = ?", captureId)
      .headOption
      .map(_("used_bytes").toLong)
      .getOrElse(0L)
}

/**
 * Names the one retention-shaped failure that recovery has to recognise, so that a reclaimed chain
 * link can be told apart from a corrupt or unreachable one.
 */
private[cdc] object CaptureAckChainStore {

  /** Raised by the frame reader when a sequence is in neither `L` nor the pinned rescue table. */
  val MissingFrameMessage = "capture proof references a missing frame"
}
