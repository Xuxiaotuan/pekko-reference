package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.{DeadlockRetry, FencedJdbc}
import cn.xuyinyin.magic.cdc.model.{
  CdcFastJson,
  CdcMetrics,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol,
  PushedCaptureGroup
}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureAckChainStore
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
import cn.xuyinyin.magic.cdc.sharedlog.wal.PekkoWalPrimaryLog

import java.nio.charset.StandardCharsets
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import scala.collection.mutable

/**
 * MySQL `pekko_capture_log` frame and micro-batch appender.
 *
 * Extracted from [[MySQLCaptureStore]] to encapsulate:
 *   - Raw single-frame insertion (`appendRaw`) with content-digest verification and capacity enforcement.
 *   - Batched `last_group_seq` subscription cursor updates (`advanceLastGroupSeqBatch`).
 *   - Lock-free pre-encoding (`CdcFastJson` + `Z1:` Deflate) followed by a single fenced transaction
 *     performing multi-row `INSERT INTO pekko_capture_log`, optional `coverSequenceInBatchTx`, and
 *     per-subscription `prevSubscriptionSeq` linking.
 */
private[store] final class CaptureMySqlBatchAppender(
    captureId: String,
    lineage: String,
    maxBytes: Long,
    protocol: MySQLCdcGroupProtocol,
    jdbc: FencedJdbc,
    lockReaderLineage: Connection => Unit,
    primaryWal: Option[PekkoWalPrimaryLog],
    ackChainStore: => CaptureAckChainStore,
    subscriptionStore: => CaptureSubscriptionStore,
    lastSubSeqCache: ConcurrentHashMap[String, java.lang.Long],
    readFrame: (Connection, Long) => Map[String, String],
    frameDigest: (String, String, String, String, String, Option[String]) => String) {

  private def tx[A](f: Connection => A): A =
    DeadlockRetry(jdbc.transactionWithGuard(lockReaderLineage)(f))

  def advanceLastGroupSeqBatch(c: Connection, updates: Iterable[(String, Long)]): Unit = {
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

  def appendRaw(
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
          require(readFrame(c, seq)("payload") == payload, "capture occurrence payload conflict")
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

  def appendSingle(group: MySQLCdcGroup): Option[Long] = {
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

  def appendBatch(
      groups: Vector[MySQLCdcGroup],
      alreadyValidated: Boolean,
      coverOpt: Option[(String, Vector[Long], Boolean)])
      : (Vector[(String, Option[PushedCaptureGroup])], Option[Long]) = {
    // Pre-validate and pre-compute canonical JSON + Z1 Deflate + sourceKeyHash OUTSIDE the `tx` reader lock.
    final case class PreparedGroup(
        group: MySQLCdcGroup,
        headEnvelope: MySQLCdcEnvelope,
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
              require(readFrame(c, seq)("payload") == item.payload, "capture occurrence payload conflict")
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
}
