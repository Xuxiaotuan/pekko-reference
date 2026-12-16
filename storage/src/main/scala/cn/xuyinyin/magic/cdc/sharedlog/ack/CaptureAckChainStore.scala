package cn.xuyinyin.magic.cdc.sharedlog.ack

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureDrainStore, CaptureLogPartitionManager, CapturePoint}
import cn.xuyinyin.magic.cdc.model.JsonFields._
import org.slf4j.LoggerFactory

import spray.json._

import java.sql.Connection
import scala.collection.mutable
import scala.util.Try
import scala.util.control.NonFatal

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

  private val logger = LoggerFactory.getLogger(getClass)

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
    val discoveryStatus = jdbc
      .query(conn, "SELECT discovery_status FROM pekko_capture_gc_state_v1 WHERE capture_id = ?", captureId)
      .headOption
      .flatMap(r => Option(r("discovery_status")))
      .getOrElse("UNKNOWN")

    val subs = jdbc.query(
      conn,
      "SELECT request_id, generation, status, b_seq FROM pekko_capture_subscriptions WHERE capture_id = ?",
      captureId)

    val consumersBySub: Map[String, Vector[ConsumerFloorSnapshot]] = jdbc
      .query(
        conn,
        """SELECT subscription_id, consumer_kind, observed_floor, journal_floor, audit_floor
          |FROM pekko_capture_consumers_v1
          |WHERE capture_id = ?""".stripMargin,
        captureId)
      .groupBy(_("subscription_id"))
      .view
      .mapValues(_.map { r =>
        ConsumerFloorSnapshot(
          consumerKind = r("consumer_kind"),
          observedFloor = r("observed_floor").toLong,
          journalFloor = r("journal_floor").toLong,
          auditFloor = r("audit_floor").toLong)
      })
      .toMap

    val drainStates = CaptureDrainStore.drainStatesBySubscription(jdbc, conn, captureId)

    val boundedDeletes = Vector.newBuilder[(String, Long)]
    val retiredSubs    = Vector.newBuilder[String]

    subs.foreach { sub =>
      val subId      = sub("request_id")
      val generation = sub("generation")
      val status     = sub("status")
      val hasB       = Option(sub("b_seq")).exists(_.nonEmpty)
      val drainState = drainStates.get((subId, generation))
      val consumers  = consumersBySub.getOrElse(subId, Vector.empty)
      CaptureRetentionPolicy.evaluateSubscription(status, hasB, drainState, discoveryStatus, consumers) match {
        case RetentionDecision.KeepFrom(keepSeq) if keepSeq > 1L =>
          boundedDeletes += (subId -> (keepSeq - 1L))
        case RetentionDecision.Retired(_) =>
          retiredSubs += subId
        case _ =>
          ()
      }
    }

    var remainingBudget = maxDeleteRows
    val allSeqs         = Vector.newBuilder[Long]
    var totalFreedBytes = 0L

    boundedDeletes.result().foreach { case (subId, safeFloor) =>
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

    val retired = retiredSubs.result()
    retired.foreach { subId =>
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
    releaseTerminalConsumers(conn, retired.toSet)
    deleted
  }

  /**
   * Drops consumer rows belonging strictly to terminally retired subscriptions (`CANCELED` without `B`
   * or `CAPTURE_STOPPED` with durable `RELEASED` drain proof).
   */
  private def releaseTerminalConsumers(conn: Connection, retiredSubscriptions: Set[String]): Int =
    if (retiredSubscriptions.isEmpty) 0
    else {
      var removed = 0
      retiredSubscriptions.toVector.grouped(256).foreach { chunk =>
        val placeholders = chunk.map(_ => "?").mkString(",")
        val sql =
          s"DELETE FROM pekko_capture_consumers_v1 WHERE capture_id = ? AND subscription_id IN ($placeholders)"
        val args: Vector[Any] = Vector[Any](captureId) ++ chunk
        removed += Try(jdbc.update(conn, sql, args: _*)).getOrElse(0)
      }
      removed
    }

  private def defaultScopedOffsetLookup(conn: Connection): Option[DurableOffsetLookupResult] =
    CaptureAckChainStore.lookupScopedOffsetOn(conn, captureId)

  private def findVerifiedAckSeqForOffset(conn: Connection, offsetJson: String): Option[Long] =
    CaptureAckChainStore.findVerifiedAckSeqForOffsetOn(jdbc, conn, captureId, offsetJson)

  /**
   * Folds the historical `ACK` hash chain by sealing a monotonic checkpoint anchor in
   * `pekko_capture_ack_checkpoints_v1`, then deletes older `ACK` frames while preserving any `ACK`
   * still referenced by `D`, `pekko_capture_fences.covered_seq`, or `B_INTENT`.
   *
   * When `resolveDurableOffset` is supplied (all production Capture GC paths), missing, unreadable,
   * invalid, uncovered, or behind-anchor `D` fails closed (`blocked = true`, 0 deletes) so callers
   * also halt partition `DROP` on the same cycle.
   */
  def checkpointAndReclaimHistoricalAcksChecked(
      conn: Connection,
      retainRecentAcks: Int,
      maxDeleteRows: Int,
      resolveDurableOffset: Option[Connection => DurableOffsetLookupResult] = None,
      ownerContext: GcOwnerContext = GcOwnerContext.StandaloneCompat): AckReclaimResult = {
    val existingCkptRow = jdbc
      .query(
        conn,
        """SELECT checkpoint_seq,
          |       checkpoint_digest,
          |       COALESCE(gc_permit_epoch, 0) AS gc_permit_epoch,
          |       gc_permit_owner_attempt
          |FROM pekko_capture_ack_checkpoints_v1
          |WHERE capture_id = ?""".stripMargin,
        captureId)
      .headOption

    val existingBinding: Option[String] =
      existingCkptRow.flatMap(r => Option(r("gc_permit_owner_attempt")).filter(_.nonEmpty))

    def persistGcBlock(reasonOpt: Option[String]): Unit =
      if (existingCkptRow.nonEmpty) {
        val now = System.currentTimeMillis()
        // Never clear or overwrite gc_permit_owner_attempt on revocation/block so a bound capture
        // can NEVER degrade from bound -> unbound (A1).
        val updated = jdbc.update(
          conn,
          """UPDATE pekko_capture_ack_checkpoints_v1
            |SET gc_blocked = 1,
            |    gc_block_reason = ?,
            |    gc_permit_expires_at = 0,
            |    updated_at = ?
            |WHERE capture_id = ?""".stripMargin,
          reasonOpt.map(_.take(255)).orNull,
          now,
          captureId)
        require(
          updated == 1,
          s"failed to persist shared-partition GC block for capture=$captureId (updated=$updated)")
      }

    def persistGcGrant(targetOwnerAttempt: Option[String], offsetVerified: Boolean): Unit =
      if (existingCkptRow.nonEmpty) {
        val now       = System.currentTimeMillis()
        val nextEpoch = existingCkptRow.get("gc_permit_epoch").toLong + 1L
        val expiresAt = now + CaptureAckChainStore.DefaultGcPermitTtlMillis
        val updated = jdbc.update(
          conn,
          """UPDATE pekko_capture_ack_checkpoints_v1
            |SET gc_blocked = 0,
            |    gc_block_reason = NULL,
            |    gc_permit_epoch = ?,
            |    gc_permit_expires_at = ?,
            |    gc_permit_owner_attempt = ?,
            |    gc_permit_offset_verified = ?,
            |    updated_at = ?
            |WHERE capture_id = ?""".stripMargin,
          nextEpoch,
          expiresAt,
          targetOwnerAttempt.orNull,
          if (offsetVerified) 1 else 0,
          now,
          captureId)
        require(
          updated == 1,
          s"failed to persist shared-partition GC permit grant for capture=$captureId (updated=$updated)")
      }

    def blocked(reason: String, dSeq: Option[Long] = None): AckReclaimResult = {
      persistGcBlock(Some(reason))
      logger.warn(
        "CDC historical ACK GC blocked capture={} reason={} durableOffsetSeq={}",
        captureId,
        reason,
        dSeq.map(_.toString).getOrElse("none"))
      AckReclaimResult(
        deletedRows = 0,
        freedBytes = 0L,
        remainingUsedBytes = currentUsedBytes(conn),
        blocked = true,
        blockReason = Some(reason),
        anchorSeq = None,
        durableOffsetSeq = dSeq)
    }

    def refusedWithoutRevoking(reason: String): AckReclaimResult = {
      logger.warn(
        "CDC historical ACK GC refused without mutating permit capture={} reason={}",
        captureId,
        reason)
      AckReclaimResult(
        deletedRows = 0,
        freedBytes = 0L,
        remainingUsedBytes = currentUsedBytes(conn),
        blocked = true,
        blockReason = Some(reason),
        anchorSeq = None,
        durableOffsetSeq = None)
    }

    // Unified ownership gate shared by BOTH short-tail renewal and full checkpoint anchor upsert (A1).
    // Evaluated BEFORE touching D, checkpoints, or deleting any historical ACKs.
    val targetOwnerAttempt: Option[String] =
      CaptureAckChainStore.evaluateOwnerForPermitIssuance(
        jdbc,
        conn,
        captureId,
        existingBinding,
        ownerContext,
        System.currentTimeMillis()) match {
        case CaptureAckChainStore.OwnerPermitDecision.Permitted(boundAttempt) =>
          boundAttempt
        case CaptureAckChainStore.OwnerPermitDecision.BlockAndPreserveBinding(reason) =>
          return blocked(reason)
        case CaptureAckChainStore.OwnerPermitDecision.RefuseWithoutRevoking(reason) =>
          return refusedWithoutRevoking(reason)
      }

    val recentSql =
      "SELECT seq, digest FROM pekko_capture_log WHERE capture_id = ? AND kind = 'ACK' ORDER BY seq DESC LIMIT ?"
    val recentAcks = jdbc.query(conn, recentSql, captureId, retainRecentAcks)

    // Validate durable offset D BEFORE the short-tail early return so missing/corrupted D
    // always reports blocked=true and revokes the shared-partition GC permit even when recentAcks < retainRecentAcks.
    val lookupOpt: Option[DurableOffsetLookupResult] = resolveDurableOffset match {
      case Some(resolver) => Some(resolver(conn))
      case None           => defaultScopedOffsetLookup(conn)
    }

    val dSeqOpt: Option[Long] = lookupOpt match {
      case None =>
        // Standalone storage unit fixtures without any Debezium offset table in the schema.
        None
      case Some(DurableOffsetLookupResult.Missing) =>
        if (recentAcks.nonEmpty || existingCkptRow.nonEmpty) return blocked("durable_offset_missing")
        else return AckReclaimResult(0, 0L, currentUsedBytes(conn), blocked = false)
      case Some(DurableOffsetLookupResult.Invalid(reason)) =>
        return blocked(s"durable_offset_invalid:$reason")
      case Some(DurableOffsetLookupResult.Unreadable(reason)) =>
        return blocked(s"durable_offset_unreadable:$reason")
      case Some(DurableOffsetLookupResult.Verified(offsetJson)) =>
        findVerifiedAckSeqForOffset(conn, offsetJson) match {
          case Some(seq) => Some(seq)
          case None      => return blocked("durable_offset_uncovered")
        }
    }

    // Verify existing checkpoint anchor integrity and refuse to proceed if it already exceeded D.
    existingCkptRow.foreach { row =>
      val prevSeq    = row("checkpoint_seq").toLong
      val prevDigest = row("checkpoint_digest")
      val prevValid = Try {
        val frame = readFrame(conn, prevSeq)
        frame("kind") == "ACK" && frame("digest") == prevDigest
      }.getOrElse(false)
      if (!prevValid) {
        return blocked(s"existing_checkpoint_corrupted:$prevSeq", dSeqOpt)
      }
      if (dSeqOpt.exists(_ < prevSeq)) {
        return blocked(s"durable_offset_behind_checkpoint(d=${dSeqOpt.get},ckpt=$prevSeq)", dSeqOpt)
      }
    }

    if (recentAcks.size < retainRecentAcks) {
      dSeqOpt.foreach { dSeq =>
        try verifyChain(conn, dSeq)
        catch {
          case NonFatal(err) =>
            return blocked(s"ack_chain_corrupted:${Option(err.getMessage).getOrElse(err.getClass.getSimpleName)}", dSeqOpt)
        }
      }
      persistGcGrant(targetOwnerAttempt, offsetVerified = lookupOpt.isDefined)
      return AckReclaimResult(0, 0L, currentUsedBytes(conn), blocked = false, durableOffsetSeq = dSeqOpt)
    }

    val anchorRow    = recentAcks.last
    val rawAnchorSeq = anchorRow("seq").toLong
    val anchorSeq = dSeqOpt match {
      case Some(dSeq) if dSeq < rawAnchorSeq => dSeq
      case _                                 => rawAnchorSeq
    }

    val verifiedAnchor = Try(readFrame(conn, anchorSeq)).toOption.getOrElse {
      return blocked(s"anchor_frame_missing:$anchorSeq", dSeqOpt)
    }
    val anchorDigest = verifiedAnchor("digest")
    if (verifiedAnchor("kind") != "ACK" || (anchorSeq == rawAnchorSeq && anchorDigest != anchorRow("digest"))) {
      return blocked(s"anchor_frame_corrupted:$anchorSeq", dSeqOpt)
    }

    // Verify the COMPLETE predecessor proof chain down to the previous checkpoint (or genesis)
    // BEFORE sealing a new checkpoint anchor or deleting any historical ACK frames (A04).
    try verifyChain(conn, anchorSeq)
    catch {
      case NonFatal(err) =>
        return blocked(s"ack_chain_corrupted:${Option(err.getMessage).getOrElse(err.getClass.getSimpleName)}", dSeqOpt)
    }

    val effectiveAnchorSeq = existingCkptRow.map(_("checkpoint_seq").toLong).filter(_ > anchorSeq).getOrElse(anchorSeq)
    val effectiveAnchorDigest =
      if (effectiveAnchorSeq == anchorSeq) anchorDigest
      else existingCkptRow.get("checkpoint_digest")

    val now                = System.currentTimeMillis()
    val nextPermitEpoch    = existingCkptRow.map(_("gc_permit_epoch").toLong).getOrElse(0L) + 1L
    val permitExpiresAt    = now + CaptureAckChainStore.DefaultGcPermitTtlMillis
    val permitOwnerAttempt = targetOwnerAttempt.orNull
    val permitOffsetFlag   = if (lookupOpt.isDefined) 1 else 0
    val upsertCkptSql =
      if (CaptureLogPartitionManager.isMySql(conn))
        """INSERT INTO pekko_capture_ack_checkpoints_v1(
          |  capture_id, checkpoint_seq, checkpoint_digest, updated_at,
          |  gc_blocked, gc_block_reason, gc_permit_epoch, gc_permit_expires_at,
          |  gc_permit_owner_attempt, gc_permit_offset_verified
          |) VALUES(?, ?, ?, ?, 0, NULL, ?, ?, ?, ?)
          |ON DUPLICATE KEY UPDATE
          |  checkpoint_seq            = GREATEST(checkpoint_seq, VALUES(checkpoint_seq)),
          |  checkpoint_digest         = IF(VALUES(checkpoint_seq) >= checkpoint_seq, VALUES(checkpoint_digest), checkpoint_digest),
          |  updated_at                = VALUES(updated_at),
          |  gc_blocked                = 0,
          |  gc_block_reason           = NULL,
          |  gc_permit_epoch           = VALUES(gc_permit_epoch),
          |  gc_permit_expires_at      = VALUES(gc_permit_expires_at),
          |  gc_permit_owner_attempt   = VALUES(gc_permit_owner_attempt),
          |  gc_permit_offset_verified = VALUES(gc_permit_offset_verified)""".stripMargin
      else
        """MERGE INTO pekko_capture_ack_checkpoints_v1(
          |  capture_id, checkpoint_seq, checkpoint_digest, updated_at,
          |  gc_blocked, gc_block_reason, gc_permit_epoch, gc_permit_expires_at,
          |  gc_permit_owner_attempt, gc_permit_offset_verified
          |) KEY(capture_id) VALUES(?, ?, ?, ?, 0, NULL, ?, ?, ?, ?)""".stripMargin
    val upserted = jdbc.update(
      conn,
      upsertCkptSql,
      captureId,
      effectiveAnchorSeq,
      effectiveAnchorDigest,
      now,
      nextPermitEpoch,
      permitExpiresAt,
      permitOwnerAttempt,
      permitOffsetFlag)
    require(
      upserted >= 1,
      s"failed to persist ACK checkpoint and GC permit for capture=$captureId (upserted=$upserted)")

    val ckpt = jdbc
      .query(conn, "SELECT checkpoint_seq FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id = ?", captureId)
      .head("checkpoint_seq")
      .toLong

    val pinned = mutable.Set[Long](ckpt)
    dSeqOpt.foreach(pinned += _)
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

    // Keyset scan past pinned pages so a page full of pinned ACKs never hides eligible older ACKs.
    val collectedSeqs = Vector.newBuilder[Long]
    var collectedCnt  = 0
    var freedBytes    = 0L
    var cursorSeq     = 0L
    val pageLimit     = math.min(2000, math.max(256, maxDeleteRows))
    var scanMore      = true
    val candidateSql =
      """SELECT seq, OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json, '')) + 256 AS sz
        |FROM pekko_capture_log
        |WHERE capture_id = ? AND kind = 'ACK' AND seq > ? AND seq < ?
        |ORDER BY seq ASC LIMIT ?""".stripMargin
    while (scanMore && collectedCnt < maxDeleteRows) {
      val page = jdbc.query(conn, candidateSql, captureId, cursorSeq, ckpt, pageLimit)
      if (page.isEmpty) {
        scanMore = false
      } else {
        cursorSeq = page.last("seq").toLong
        page.foreach { r =>
          val s = r("seq").toLong
          if (collectedCnt < maxDeleteRows && !pinned.contains(s)) {
            collectedSeqs += s
            freedBytes += r("sz").toLong
            collectedCnt += 1
          }
        }
        if (page.size < pageLimit) scanMore = false
      }
    }

    val (deleted, actualFreed, remaining) =
      deleteFramesAndAdjustBytes(conn, "ACK", collectedSeqs.result(), freedBytes, batchChunk = 1000)
    AckReclaimResult(
      deletedRows = deleted,
      freedBytes = actualFreed,
      remainingUsedBytes = remaining,
      blocked = false,
      blockReason = None,
      anchorSeq = Some(ckpt),
      durableOffsetSeq = dSeqOpt)
  }

  def checkpointAndReclaimHistoricalAcks(
      conn: Connection,
      retainRecentAcks: Int,
      maxDeleteRows: Int): (Int, Long, Long) =
    checkpointAndReclaimHistoricalAcksChecked(conn, retainRecentAcks, maxDeleteRows, None).tuple

  private def deleteFramesAndAdjustBytes(
      conn: Connection,
      kind: String,
      seqs: Vector[Long],
      freedBytes: Long,
      batchChunk: Int): (Int, Long, Long) =
    if (seqs.isEmpty) {
      (0, 0L, currentUsedBytes(conn))
    } else {
      var actualDeleted = 0
      seqs.grouped(batchChunk).foreach { chunk =>
        val placeholders = chunk.map(_ => "?").mkString(",")
        val ps = conn.prepareStatement(
          s"DELETE FROM pekko_capture_log WHERE capture_id = ? AND kind = ? AND seq IN ($placeholders)")
        ps.setQueryTimeout(30)
        try {
          ps.setString(1, captureId)
          ps.setString(2, kind)
          chunk.zipWithIndex.foreach { case (s, i) => ps.setLong(i + 3, s) }
          actualDeleted += ps.executeUpdate()
        } finally ps.close()
      }
      val effectiveFreed =
        if (actualDeleted <= 0) 0L
        else if (actualDeleted == seqs.size) freedBytes
        else (freedBytes * actualDeleted) / seqs.size
      if (effectiveFreed > 0L) {
        jdbc.update(
          conn,
          "UPDATE pekko_capture_readers SET used_bytes = GREATEST(0, used_bytes - ?) WHERE capture_id = ?",
          effectiveFreed,
          captureId)
      }
      (actualDeleted, effectiveFreed, currentUsedBytes(conn))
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

  /** Default validity window for a positive per-capture shared-partition GC permit. */
  val DefaultGcPermitTtlMillis: Long = 5L * 60L * 1000L

  private def tableExists(conn: Connection, tableName: String): Boolean = {
    val rs = conn.getMetaData.getTables(conn.getCatalog, null, tableName, Array("TABLE"))
    try rs.next()
    finally rs.close()
  }

  sealed private[cdc] trait OwnerPermitDecision
  private[cdc] object OwnerPermitDecision {
    final case class Permitted(targetOwnerAttempt: Option[String]) extends OwnerPermitDecision
    final case class BlockAndPreserveBinding(reason: String)       extends OwnerPermitDecision
    final case class RefuseWithoutRevoking(reason: String)         extends OwnerPermitDecision
  }

  private final case class OwnerLeaseRow(
      ownerAttempt: String,
      ownerEpoch: Long,
      incarnation: String,
      leaseId: Option[String],
      state: String,
      leaseExpiresAt: Long)

  private def readOwnerRowOn(jdbc: FencedJdbc, conn: Connection, captureId: String): Option[OwnerLeaseRow] =
    if (!tableExists(conn, "pekko_cdc_capture_owner_v1")) None
    else
      jdbc
        .query(
          conn,
          """SELECT owner_attempt, owner_epoch, incarnation, lease_id, state, lease_expires_at
            |FROM pekko_cdc_capture_owner_v1
            |WHERE capture_id = ?""".stripMargin,
          captureId)
        .headOption
        .map { r =>
          OwnerLeaseRow(
            ownerAttempt = Option(r("owner_attempt")).getOrElse(""),
            ownerEpoch = Option(r("owner_epoch")).map(_.toLong).getOrElse(0L),
            incarnation = Option(r("incarnation")).getOrElse(""),
            leaseId = Option(r("lease_id")).filter(_.nonEmpty),
            state = Option(r("state")).getOrElse(""),
            leaseExpiresAt = Option(r("lease_expires_at")).map(_.toLong).getOrElse(0L)
          )
        }

  /**
   * Single unified ownership gate shared by BOTH short-tail permit renewal and full checkpoint
   * anchor upsert (A1). Guarantees:
   *  - A previously bound permit (`existingBinding.isDefined`) can NEVER degrade to `unbound`.
   *  - A managed caller (`GcOwnerContext.Managed`) NEVER degrades to unmanaged and NEVER borrows
   *    another owner's row; stale callers are refused WITHOUT revoking a newer active owner's permit.
   *  - Startup `ACQUIRING` leases defer GC cleanly without blocking startup or corrupting state.
   *  - A legitimate new active owner (`Managed` matching current `ACTIVE` row with valid TTL) may
   *    re-bind the permit only after full `D`, checkpoint anchor, and ACK chain verification.
   */
  private[cdc] def evaluateOwnerForPermitIssuance(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      existingBinding: Option[String],
      ownerContext: GcOwnerContext,
      nowMillis: Long): OwnerPermitDecision = {
    val ownerRowOpt = readOwnerRowOn(jdbc, conn, captureId)
    ownerContext match {
      case GcOwnerContext.Managed(callerAttempt, callerEpoch, callerLeaseId, callerIncarnation) =>
        ownerRowOpt match {
          case None =>
            OwnerPermitDecision.BlockAndPreserveBinding("gc_owner_missing")
          case Some(row) =>
            val identityMatches =
              row.ownerAttempt == callerAttempt &&
                row.ownerEpoch == callerEpoch &&
                callerLeaseId.forall(id => row.leaseId.isEmpty || row.leaseId.contains(id)) &&
                callerIncarnation.forall(_ == row.incarnation)
            if (!identityMatches) {
              OwnerPermitDecision.RefuseWithoutRevoking(
                s"gc_owner_superseded(caller=$callerAttempt@$callerEpoch,current=${row.ownerAttempt}@${row.ownerEpoch})")
            } else if (row.state == "ACQUIRING") {
              OwnerPermitDecision.RefuseWithoutRevoking("gc_owner_acquiring_deferred")
            } else if (row.state != "ACTIVE") {
              OwnerPermitDecision.BlockAndPreserveBinding(s"gc_owner_state_not_active:${row.state}")
            } else if (row.leaseExpiresAt <= nowMillis) {
              OwnerPermitDecision.BlockAndPreserveBinding("gc_owner_lease_expired")
            } else {
              OwnerPermitDecision.Permitted(Some(row.ownerAttempt))
            }
        }

      case GcOwnerContext.StandaloneCompat =>
        ownerRowOpt match {
          case None =>
            if (existingBinding.isDefined) {
              // Previously bound capture lost its owner row: preserve binding and block GC (never degrade!).
              OwnerPermitDecision.BlockAndPreserveBinding("gc_bound_owner_missing")
            } else {
              // Truly unmanaged standalone storage fixture (never bound, no owner row).
              OwnerPermitDecision.Permitted(None)
            }
          case Some(row) =>
            if (existingBinding.exists(_ != row.ownerAttempt)) {
              // Compat caller cannot prove it is the new owner generation; refuse without revoking new owner's permit.
              OwnerPermitDecision.RefuseWithoutRevoking(
                s"gc_owner_superseded(bound=${existingBinding.get},current=${row.ownerAttempt})")
            } else if (row.state == "ACQUIRING") {
              OwnerPermitDecision.RefuseWithoutRevoking("gc_owner_acquiring_deferred")
            } else if (row.state != "ACTIVE") {
              OwnerPermitDecision.BlockAndPreserveBinding(s"gc_owner_state_not_active:${row.state}")
            } else if (row.leaseExpiresAt <= nowMillis) {
              OwnerPermitDecision.BlockAndPreserveBinding("gc_owner_lease_expired")
            } else {
              OwnerPermitDecision.Permitted(Some(row.ownerAttempt))
            }
        }
    }
  }

  private[cdc] def verifyOwnerPermitOn(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      recordedOwnerAttempt: Option[String],
      nowMillis: Long): Boolean =
    if (!tableExists(conn, "pekko_cdc_capture_owner_v1")) {
      // Standalone storage fixture without ownership table: only valid if no owner attempt was ever bound.
      recordedOwnerAttempt.isEmpty
    } else {
      jdbc
        .query(
          conn,
          "SELECT owner_attempt, state, lease_expires_at FROM pekko_cdc_capture_owner_v1 WHERE capture_id = ?",
          captureId)
        .headOption match {
        case None =>
          // If the permit was bound to an owner attempt and the owner row later disappeared, fail closed (C14-2).
          recordedOwnerAttempt.isEmpty
        case Some(row) =>
          val active  = row("state") == "ACTIVE"
          val validTo = Option(row("lease_expires_at")).map(_.toLong).getOrElse(0L)
          active && validTo > nowMillis && recordedOwnerAttempt.contains(row("owner_attempt"))
      }
    }

  /**
   * Re-verifies that the checkpoint anchor recorded in `pekko_capture_ack_checkpoints_v1` still
   * points to an intact `ACK` frame with a matching SHA-256 digest in `pekko_capture_log` or
   * `pekko_capture_log_pinned` (C14-3). Prevents shared partition `DROP` even if a peer capture
   * detected anchor corruption and its `gc_blocked=1` revocation SQL failed.
   */
  private[cdc] def verifyCheckpointAnchorOn(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      ckptSeq: Long,
      ckptDigest: String): Boolean =
    ckptSeq > 0L && ckptDigest != null && ckptDigest.nonEmpty && Try {
      CaptureLogPartitionManager.lookupFrameRow(jdbc, conn, captureId, ckptSeq).exists { frame =>
        frame("kind") == "ACK" && frame("digest") == ckptDigest
      }
    }.getOrElse(false)

  private[cdc] def lookupScopedOffsetOn(conn: Connection, captureId: String): Option[DurableOffsetLookupResult] = {
    val suffix      = MySQLCdcGroup.hash(captureId).take(32)
    val scopedTable = s"capture_offsets_$suffix"
    def readOffsetTable(tableName: String, checkPartition: Boolean): DurableOffsetLookupResult =
      try {
        val st = conn.createStatement()
        st.setQueryTimeout(5)
        try {
          val rs =
            st.executeQuery(s"SELECT offset_key, offset_val FROM `$tableName` WHERE offset_val IS NOT NULL LIMIT 2")
          val rows = Vector.newBuilder[(String, String)]
          try while (rs.next()) rows += (Option(rs.getString(1)).getOrElse("") -> rs.getString(2))
          finally rs.close()
          val fetched = rows.result()
          if (fetched.isEmpty) DurableOffsetLookupResult.Missing
          else if (fetched.size > 1) DurableOffsetLookupResult.Invalid("CHECKPOINT_MULTIPLE_ROWS")
          else {
            val (k, v) = fetched.head
            if (checkPartition) {
              val parsedKey = Try(k.parseJson).toOption
              val expected  = JsArray(JsString(captureId), JsObject("server" -> JsString(captureId)))
              if (!parsedKey.contains(expected))
                return DurableOffsetLookupResult.Invalid("CHECKPOINT_PARTITION_MISMATCH")
            }
            val parsedVal = Try(v.parseJson.asJsObject.fields).toOption
            parsedVal match {
              case None => DurableOffsetLookupResult.Invalid("CHECKPOINT_JSON_INVALID")
              case Some(fields) =>
                fields.get("snapshot") match {
                  case Some(JsString("INITIAL")) => DurableOffsetLookupResult.Invalid("INITIAL")
                  case None | Some(JsBoolean(false)) | Some(JsString("false")) =>
                    DurableOffsetLookupResult.Verified(v)
                  case _ => DurableOffsetLookupResult.Invalid("CHECKPOINT_SNAPSHOT_INVALID")
                }
            }
          }
        } finally st.close()
      } catch {
        case NonFatal(err) =>
          DurableOffsetLookupResult.Unreadable(Option(err.getMessage).getOrElse(err.getClass.getSimpleName))
      }

    if (tableExists(conn, scopedTable)) Some(readOffsetTable(scopedTable, checkPartition = true))
    else if (tableExists(conn, "capture_offsets")) Some(readOffsetTable("capture_offsets", checkPartition = false))
    else None
  }

  private[cdc] def findVerifiedAckSeqForOffsetOn(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      offsetJson: String): Option[Long] = {
    val canonical = Try(MySQLCdcGroup.canonical(offsetJson.parseJson)).toOption.getOrElse(return None)
    val hash      = MySQLCdcGroup.hash(canonical)
    val liveOpt = jdbc
      .query(
        conn,
        "SELECT seq FROM pekko_capture_log WHERE capture_id = ? AND kind = 'ACK' AND table_name = ? ORDER BY seq DESC LIMIT 1",
        captureId,
        hash)
      .headOption
      .map(_("seq").toLong)
    val pinnedOpt = jdbc
      .query(
        conn,
        "SELECT seq FROM pekko_capture_log_pinned WHERE capture_id = ? AND kind = 'ACK' AND table_name = ? ORDER BY seq DESC LIMIT 1",
        captureId,
        hash)
      .headOption
      .map(_("seq").toLong)
    val seqOpt = Vector(liveOpt, pinnedOpt).flatten.maxOption
    seqOpt.filter { seq =>
      Try {
        CaptureLogPartitionManager.lookupFrameRow(jdbc, conn, captureId, seq).exists { frame =>
          val payload = frame("payload").parseJson.asJsObject.fields
          frame("kind") == "ACK" &&
            frame("table_name") == hash &&
            MySQLCdcGroup.canonical(payload("offset")) == canonical
        }
      }.getOrElse(false)
    }
  }

  /**
   * Live state-DB verification used by [[CaptureLogPartitionManager.computeGlobalSafeDropCeiling]]
   * so that even if a peer capture fails to persist `gc_blocked = 1` (e.g. DB write rejection or
   * crash), shared physical partition `DROP` still fails closed whenever any capture's durable
   * offset `D` in the shared state DB is missing, invalid, unreadable, or behind `ckptSeq`.
   */
  private[cdc] def verifyDurableOffsetPermitOn(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      ckptSeq: Long,
      requireOffsetPresent: Boolean): Boolean =
    lookupScopedOffsetOn(conn, captureId) match {
      case None =>
        !requireOffsetPresent
      case Some(DurableOffsetLookupResult.Verified(offsetJson)) =>
        findVerifiedAckSeqForOffsetOn(jdbc, conn, captureId, offsetJson).exists(_ >= ckptSeq)
      case Some(_) =>
        false
    }
}
