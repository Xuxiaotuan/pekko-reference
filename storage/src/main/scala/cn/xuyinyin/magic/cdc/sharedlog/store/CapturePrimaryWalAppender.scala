package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.sharedlog.ack.{CaptureRetentionPolicy, ConsumerFloorSnapshot, RetentionDecision}
import cn.xuyinyin.magic.cdc.model.{CdcFastJson, CdcMetrics, MySQLCdcGroup, MySQLCdcGroupProtocol, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.wal.PekkoWalPrimaryLog
import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import java.util.concurrent.{ConcurrentHashMap, Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.collection.mutable
import scala.util.control.NonFatal

/**
 * Primary `pekko-wal` data-plane appender, table-routing cache, and segment GC coordinator (RFC-001 Track C2).
 *
 * Extracted from [[MySQLCaptureStore]] so all `pekko-wal` streaming fast-path logic (`GROUP` / `ACK`
 * sequential WAL appends, zero-JDBC steady-state table routing cache, and consumer-floor WAL GC) lives
 * in one dedicated collaborator rather than interleaving with MySQL `pekko_capture_log` SQL code.
 */
object CapturePrimaryWalAppender {
  private val WatermarkFlushDebounceMs      = 100L
  private val WatermarkFlushMaxRetryDelayMs = 5000L
  private val sharedWatermarkFlusher: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { r =>
      val t = new Thread(r, "cdc-wal-watermark-flusher")
      t.setDaemon(true)
      t
    }

  private[store] final case class WalTableMeta(
      routes: Vector[CaptureSubscription],
      schemaIdOpt: Option[String],
      streamingSubs: Set[String],
      initialFloors: Map[String, Long])

  /** Identifies an active subscription whose unconsumed WAL range pins sealed segments from reclamation. */
  final case class LaggingWalBlocker(
      subscriptionId: String,
      consumerFloor: Long,
      latestSeq: Long) {
    def lagSeqs: Long = math.max(0L, latestSeq - consumerFloor)
  }

  /** Structured outcome of a WAL segment reclamation pass including slow-table budget diagnostics. */
  final case class WalReclaimReport(
      reclaimedFrames: Long,
      globalSafeFloor: Long,
      retainedBytes: Long,
      overBudget: Boolean,
      laggingBlockers: Vector[LaggingWalBlocker])
}

private[store] final class CapturePrimaryWalAppender(
    captureId: String,
    lineage: String,
    protocol: MySQLCdcGroupProtocol,
    wal: PekkoWalPrimaryLog,
    jdbc: FencedJdbc,
    subscriptionStore: => CaptureSubscriptionStore,
    lastSubSeqCache: ConcurrentHashMap[String, java.lang.Long],
    frameDigest: (String, String, String, String, String, Option[String]) => String) {
  import CapturePrimaryWalAppender.WalTableMeta

  private val tableMetaCache     = new ConcurrentHashMap[String, WalTableMeta]()
  private val dirtyWalWatermarks = new ConcurrentHashMap[String, java.lang.Long]()
  private val flushScheduled     = new AtomicBoolean(false)
  private val flushRetryAttempts = new AtomicInteger(0)
  private val appendLock         = new AnyRef

  def invalidateMeta(): Unit = tableMetaCache.clear()

  /**
   * Rehydrates hybrid MySQL fallback watermarks strictly from `pekko_capture_log` on Capture startup/restart
   * (so restarted Capture never forgets MySQL fallback frames), and publishes any already-committed WAL
   * subscription watermarks into `pekko_capture_subscriptions.last_group_seq` for independent Workers.
   */
  def hydrateFromDurableState(): Unit = {
    jdbc.connection { c =>
      jdbc
        .query(
          c,
          """SELECT subscription_id, MAX(seq) AS max_seq
            |FROM pekko_capture_log
            |WHERE capture_id = ? AND kind = 'GROUP' AND subscription_id <> ''
            |GROUP BY subscription_id""".stripMargin,
          captureId)
        .foreach { r =>
          val subId  = r("subscription_id")
          val maxSeq = r("max_seq").toLong
          if (subId.nonEmpty && maxSeq > 0L) {
            wal.recordExternalFallback(subId, maxSeq)
          }
        }
    }
    wal.store.committedGroupSeqsBySub().foreach { case (subId, seq) =>
      dirtyWalWatermarks.merge(
        subId,
        java.lang.Long.valueOf(seq),
        (oldVal, newVal) => java.lang.Long.valueOf(math.max(oldVal.longValue(), newVal.longValue())))
    }
    flushCommittedWatermarks()
    ()
  }

  private def hasFlushableDirtyWatermark(): Boolean = {
    val commitCap = wal.store.persistedCommitSeq
    if (commitCap <= 0L || dirtyWalWatermarks.isEmpty) return false
    val it = dirtyWalWatermarks.values().iterator()
    while (it.hasNext) {
      if (it.next().longValue() <= commitCap) return true
    }
    false
  }

  private def scheduleWatermarkFlush(delayMs: Long = CapturePrimaryWalAppender.WatermarkFlushDebounceMs): Unit =
    if (flushScheduled.compareAndSet(false, true)) {
      CapturePrimaryWalAppender.sharedWatermarkFlusher.schedule(
        new Runnable {
          override def run(): Unit = {
            flushScheduled.set(false)
            try {
              flushCommittedWatermarks()
              flushRetryAttempts.set(0)
              if (hasFlushableDirtyWatermark()) {
                scheduleWatermarkFlush(CapturePrimaryWalAppender.WatermarkFlushDebounceMs)
              }
            } catch {
              case NonFatal(err) =>
                val attempt = flushRetryAttempts.incrementAndGet()
                val retryDelayMs = math.min(
                  CapturePrimaryWalAppender.WatermarkFlushMaxRetryDelayMs,
                  CapturePrimaryWalAppender.WatermarkFlushDebounceMs * (1L << math.min(attempt, 6)))
                org.slf4j.LoggerFactory
                  .getLogger(classOf[CapturePrimaryWalAppender])
                  .debug(
                    "Deferred WAL watermark flush failed for capture={} (attempt={}, retryInMs={}): {}",
                    captureId,
                    Int.box(attempt),
                    Long.box(retryDelayMs),
                    err.getMessage)
                if (hasFlushableDirtyWatermark()) {
                  scheduleWatermarkFlush(retryDelayMs)
                }
            }
          }
        },
        delayMs,
        TimeUnit.MILLISECONDS)
      ()
    }

  /**
   * Flushes coalesced, quorum-committed (`seq <= persistedCommitSeq`) WAL subscription watermarks into
   * `pekko_capture_subscriptions.last_group_seq` so independent Worker pods (`walBacked = true, primaryWal = None`)
   * reliably discover dormant WAL backlogs even after dropped Artery push packets.
   *
   * Entries are removed via CAS (`remove(subId, boxedSeq)`) ONLY after the DB update succeeds, so transient DB
   * failures never drop pending wakeup hints and concurrent newer watermarks are preserved.
   */
  def flushCommittedWatermarks(): Int = {
    val commitCap = wal.store.persistedCommitSeq
    if (commitCap <= 0L || dirtyWalWatermarks.isEmpty) return 0
    val candidates = Vector.newBuilder[(String, java.lang.Long)]
    val it         = dirtyWalWatermarks.entrySet().iterator()
    while (it.hasNext) {
      val e = it.next()
      if (e.getValue.longValue() <= commitCap) {
        candidates += (e.getKey -> e.getValue)
      }
    }
    val updates = candidates.result()
    var flushed = 0
    if (updates.nonEmpty) {
      jdbc.connection { c =>
        updates.grouped(256).foreach { chunk =>
          val cases = chunk
            .map(_ => "WHEN ? THEN CASE WHEN COALESCE(last_group_seq, 0) < ? THEN ? ELSE last_group_seq END")
            .mkString(" ")
          val ids = chunk.map(_ => "?").mkString(",")
          val sql =
            s"UPDATE pekko_capture_subscriptions SET last_group_seq = CASE request_id $cases ELSE last_group_seq END WHERE capture_id = ? AND request_id IN ($ids)"
          val args: Seq[Any] =
            chunk.flatMap { case (subId, m) =>
              val v = m.longValue()
              Vector[Any](subId, v, v)
            } ++ Vector[Any](captureId) ++ chunk.map(_._1)
          jdbc.update(c, sql, args: _*)
          chunk.foreach { case (subId, boxedSeq) =>
            dirtyWalWatermarks.remove(subId, boxedSeq)
            flushed += 1
          }
        }
      }
    }
    flushed
  }

  private def loadTableMeta(table: String): WalTableMeta =
    tableMetaCache.computeIfAbsent(
      table,
      t =>
        jdbc.connection { c =>
          val routes = subscriptionStore.routes(c, t)
          val schemaIdOpt = jdbc
            .query(
              c,
              "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?",
              captureId,
              t)
            .headOption
            .map(_("schema_id"))
          val subIds    = routes.map(_.requestId).distinct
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
          WalTableMeta(
            routes = routes,
            schemaIdOpt = schemaIdOpt,
            streamingSubs = fMaxBySub.keySet.toSet,
            initialFloors = floors)
        }
    )

  /**
   * Attempts to append a batch of streaming-phase groups directly into [[PekkoWalPrimaryLog]].
   *
   * Returns `None` if any matched subscription is still mid-bootstrap (`[B, F)` without `F`),
   * seamlessly falling back to MySQL `pekko_capture_log` so `BootstrapRunLoop` reads `(B, F]` via SQL.
   */
  def tryAppendBatch(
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

    val metas            = mutable.Map.empty[String, WalTableMeta]
    val subProtocolCache = mutable.Map.empty[String, MySQLCdcGroupProtocol]
    val resolved         = Vector.newBuilder[(String, Option[WalRouted])]
    var allStreaming     = true

    val it = groups.iterator
    while (it.hasNext && allStreaming) {
      val group    = it.next()
      if (!alreadyValidated) MySQLCdcGroup.validateInMemory(group, protocol)
      val e        = group.members.head._2
      val p        = CapturePoint.from(e)
      val meta     = metas.getOrElseUpdate(e.source.table, loadTableMeta(e.source.table))
      val selected = meta.routes.filter(_.accepts(p))
      require(selected.size <= 1, "overlapping capture intervals")
      selected.headOption match {
        case None =>
          resolved += (group.groupId -> None)
        case Some(s) =>
          if (!meta.streamingSubs.contains(s.requestId)) {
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

      appendLock.synchronized {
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

        val assigned      = mutable.Map.empty[String, Long]
        val prevByKey     = mutable.Map.empty[String, Long]
        val walFrames     = Vector.newBuilder[SharedLogFrame]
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
          walFrames += ackFrame(ackSeq, coverOffset)
          ackSeq
        }

        val framesToWrite = walFrames.result()
        if (framesToWrite.nonEmpty) {
          wal.appendBatchWithStats(framesToWrite)
        }

        val committedCap = wal.store.persistedCommitSeq
        var markedDirty  = false
        subCursor.foreach { case (subId, lastSeq) =>
          if (lastSeq > 0L) {
            lastSubSeqCache.put(subId, java.lang.Long.valueOf(lastSeq))
            if (lastSeq <= committedCap) {
              dirtyWalWatermarks.merge(
                subId,
                java.lang.Long.valueOf(lastSeq),
                (oldVal, newVal) => java.lang.Long.valueOf(math.max(oldVal.longValue(), newVal.longValue())))
              markedDirty = true
            }
          }
        }
        if (markedDirty) scheduleWatermarkFlush()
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

  /** Covers WAL-resident references (and any hybrid MySQL + WAL references) with a monotonic WAL `ACK` frame. */
  def coverSequence(
      offset: String,
      references: Vector[Long],
      coverMysqlRefs: (String, Vector[Long]) => Long): Long =
    if (references.nonEmpty && references.forall(seq => wal.store.lookupFrame(seq).isDefined)) {
      appendLock.synchronized {
        val ackSeq = wal.allocateSeq()
        wal.appendBatchWithStats(Vector(ackFrame(ackSeq, offset)))
        ackSeq
      }
    } else if (references.exists(seq => wal.store.lookupFrame(seq).isDefined)) {
      val (_, mysqlRefs) = references.partition(seq => wal.store.lookupFrame(seq).isDefined)
      val mysqlAckOpt    = if (mysqlRefs.nonEmpty) Some(coverMysqlRefs(offset, mysqlRefs)) else None
      appendLock.synchronized {
        mysqlAckOpt.foreach(s => wal.advanceMinNextSeq(s + 1L))
        val ackSeq = wal.allocateSeq()
        wal.appendBatchWithStats(Vector(ackFrame(ackSeq, offset)))
        ackSeq
      }
    } else {
      val seq = coverMysqlRefs(offset, references)
      wal.advanceMinNextSeq(seq + 1L)
      seq
    }

  /**
   * Reclaims sealed WAL segments strictly below the effective safe floor across all non-terminal
   * subscriptions on this capture (P1-3 zero-event cold-table floor advancement + slow-table retention diagnostics).
   *
   * Safety invariant:
   *   - A `CAPTURE_READY` subscription whose durable `journal_floor >= latestKnownSeq(sub)` has ZERO unconsumed
   *     events in any sealed WAL segment, so its quiet historical floor does not pin global WAL GC.
   *   - Any genuinely lagging subscription (`journal_floor < latestKnownSeq(sub)`) or `B_PENDING` subscription
   *     strictly pins segments from its `journal_floor` upward — we NEVER delete recoverable data to free space.
   *   - When retained WAL bytes exceed `maxRetainedBytes`, offending slow subscriptions are surfaced in
   *     `WalReclaimReport.laggingBlockers` so operators or isolation policies can pause them cleanly.
   */
  def reclaimSegments(maxRetainedBytes: Long = 4L * 1024L * 1024L * 1024L): Long =
    reclaimSegmentsWithReport(maxRetainedBytes).reclaimedFrames

  def reclaimSegmentsWithReport(
      maxRetainedBytes: Long = 4L * 1024L * 1024L * 1024L): CapturePrimaryWalAppender.WalReclaimReport = {
    val walTailFloor = wal.store.lastSeq + 1L
    val (safeFloorOpt, blockers) = jdbc.connection { c =>
      val discoveryStatus = jdbc
        .query(c, "SELECT discovery_status FROM pekko_capture_gc_state_v1 WHERE capture_id = ?", captureId)
        .headOption
        .flatMap(g => Option(g("discovery_status")))
        .getOrElse("UNKNOWN")

      val subs = jdbc.query(
        c,
        """SELECT request_id, generation, status, b_seq, COALESCE(last_group_seq, 0) AS mysql_last_seq
          |FROM pekko_capture_subscriptions
          |WHERE capture_id = ?""".stripMargin,
        captureId)

      val consumersBySub: Map[String, Vector[ConsumerFloorSnapshot]] = jdbc
        .query(
          c,
          """SELECT subscription_id, consumer_kind, observed_floor, journal_floor, audit_floor
            |FROM pekko_capture_consumers_v1
            |WHERE capture_id = ? AND consumer_kind IN ('BOOTSTRAP','WORKFLOW')""".stripMargin,
          captureId)
        .groupBy(_("subscription_id"))
        .view
        .mapValues(_.map { p =>
          ConsumerFloorSnapshot(
            consumerKind = p("consumer_kind"),
            observedFloor = p("observed_floor").toLong,
            journalFloor = p("journal_floor").toLong,
            auditFloor = p("audit_floor").toLong)
        })
        .toMap

      val drainStates = CaptureDrainStore.drainStatesBySubscription(jdbc, c, captureId)

      if (subs.isEmpty) {
        (Some(walTailFloor), Vector.empty[CapturePrimaryWalAppender.LaggingWalBlocker])
      } else {
        var minEffectiveFloor = Long.MaxValue
        var allSafe           = true
        val lagBuf            = Vector.newBuilder[CapturePrimaryWalAppender.LaggingWalBlocker]

        subs.foreach { r =>
          val subId      = r("request_id")
          val generation = r("generation")
          val status     = r("status")
          val hasB       = Option(r("b_seq")).exists(_.nonEmpty)
          val drainState = drainStates.get((subId, generation))
          val consumers  = consumersBySub.getOrElse(subId, Vector.empty)
          val latestSeq  = math.max(r("mysql_last_seq").toLong, wal.latestKnownSeq(subId))

          CaptureRetentionPolicy.evaluateSubscription(status, hasB, drainState, discoveryStatus, consumers) match {
            case RetentionDecision.Retired(_) =>
              // Safely retired (CANCELED without B or CAPTURE_STOPPED with durable RELEASED drain proof).
              if (walTailFloor < minEffectiveFloor) minEffectiveFloor = walTailFloor
            case RetentionDecision.Blocked(_) =>
              allSafe = false
              lagBuf += CapturePrimaryWalAppender.LaggingWalBlocker(subId, consumerFloor = 0L, latestSeq = latestSeq)
            case RetentionDecision.KeepFrom(floor) =>
              if (status == "CAPTURE_READY" && floor >= latestSeq) {
                // Provably caught-up cold table: zero unconsumed events in (floor, wal.lastSeq].
                if (walTailFloor < minEffectiveFloor) minEffectiveFloor = walTailFloor
              } else {
                // Lagging CAPTURE_READY or draining CAPTURE_STOPPED: strictly preserve from `floor` upward.
                if (floor < minEffectiveFloor) minEffectiveFloor = floor
                if (floor < latestSeq) {
                  lagBuf += CapturePrimaryWalAppender.LaggingWalBlocker(subId, consumerFloor = floor, latestSeq = latestSeq)
                }
              }
          }
        }

        val effectiveOpt =
          if (allSafe && minEffectiveFloor > 0L && minEffectiveFloor < Long.MaxValue) Some(minEffectiveFloor)
          else None
        (effectiveOpt, lagBuf.result().sortBy(_.consumerFloor))
      }
    }

    val reclaimed     = safeFloorOpt.map(wal.reclaimUpTo).getOrElse(0L)
    val retainedBytes = wal.store.totalBytesOnDisk
    val overBudget    = maxRetainedBytes > 0L && retainedBytes > maxRetainedBytes
    if (overBudget && blockers.nonEmpty) {
      val top = blockers.take(5).map(b => s"${b.subscriptionId}(floor=${b.consumerFloor},latest=${b.latestSeq})").mkString(", ")
      org.slf4j.LoggerFactory
        .getLogger(getClass)
        .warn(
          "WAL retention budget exceeded for capture={}: retainedBytes={} > budgetBytes={} (never deleting recoverable data); top lagging blockers=[{}]",
          captureId,
          Long.box(retainedBytes),
          Long.box(maxRetainedBytes),
          top)
    }
    CapturePrimaryWalAppender.WalReclaimReport(
      reclaimedFrames = reclaimed,
      globalSafeFloor = safeFloorOpt.getOrElse(0L),
      retainedBytes = retainedBytes,
      overBudget = overBudget,
      laggingBlockers = blockers)
  }

  private def ackFrame(ackSeq: Long, offset: String): SharedLogFrame =
    SharedLogFrame(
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
}
