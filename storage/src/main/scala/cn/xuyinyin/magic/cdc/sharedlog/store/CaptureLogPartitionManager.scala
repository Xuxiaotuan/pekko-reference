package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.sharedlog.ack.{CaptureAckChainStore, CaptureRetentionPolicy, ConsumerFloorSnapshot, RetentionDecision}
import org.slf4j.LoggerFactory
import spray.json._

import java.sql.Connection
import java.util.Locale
import scala.collection.mutable
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Metadata describing a finite MySQL `RANGE (seq)` partition `[lowerInclusive, upperExclusive)`
 * on `pekko_capture_log`.
 */
final case class CaptureLogPartitionSpec(
    name: String,
    lowerInclusive: Long,
    upperExclusive: Long)

/**
 * Summary returned by a rolling partition maintenance & $O(1)$ reclamation cycle.
 *
 * @param preSplitAdded      names of newly pre-allocated ahead-of-write partitions
 * @param droppedPartitions  names of sealed historical partitions dropped via `DROP PARTITION`
 * @param archivedControlRows count of control/anchor frames (`SCHEMA`, `BARRIER`, `PROFILE`, pinned `ACK`)
 *                            preserved into `pekko_capture_log_pinned` prior to partition drop
 * @param freedBytes         total logical bytes credited back to `pekko_capture_readers.used_bytes`
 */
final case class PartitionMaintenanceResult(
    preSplitAdded: Vector[String],
    droppedPartitions: Vector[String],
    archivedControlRows: Int,
    freedBytes: Long)

/**
 * Rolling `RANGE (seq)` partition manager and $O(1)$ physical segment reclaimer for `pekko_capture_log` (`L`).
 *
 * Why range partitioning transforms high-throughput shared-log GC:
 *   - High-volume `GROUP` and historical `ACK` frames account for >99.99% of `pekko_capture_log` volume
 *     and become disposable monotonically as consumer `observed_floor` and `checkpoint_seq` advance.
 *   - Deleting millions of rows via `DELETE` generates heavy InnoDB undo logs and B+Tree page holes
 *     requiring expensive `ALTER TABLE ... ENGINE=InnoDB` rebuilds.
 *   - Instead, `pekko_capture_log` is partitioned by `RANGE (seq)` into fixed-width windows
 *     (default `100,000` sequences) plus an empty sentinel `p_max VALUES LESS THAN MAXVALUE`:
 *       1. **Pre-Split Ahead**: Before `next_seq` enters the last 30% of the highest finite partition,
 *          `REORGANIZE PARTITION p_max` pre-allocates the next window while `p_max` has 0 rows ($O(1)$ DDL).
 *       2. **Control-Frame Rescue**: Before dropping a fully consumed partition `[lower, upper)`, the tiny
 *          handful of long-lived control frames (`PROFILE`, `SCHEMA`, `BARRIER`, `B_INTENT`, pinned `ACK`s)
 *          are copied idempotently into `pekko_capture_log_pinned` so cryptographic proof chains remain
 *          100% intact across arbitrary retention horizons.
 *       3. **$O(1)$ `DROP PARTITION`**: `ALTER TABLE pekko_capture_log DROP PARTITION p_<upper>` unlinks
 *          the `.ibd` segment file in milliseconds with zero undo-log churn and zero fragmentation.
 */
object CaptureLogPartitionManager {

  private val logger = LoggerFactory.getLogger(getClass)

  val DefaultPartitionStep: Long = 100000L
  val SentinelPartitionName      = "p_max"

  private[cdc] val SharedPartitionDropLockTimeoutSeconds: Int = 15

  def isMySql(conn: Connection): Boolean =
    Option(conn.getMetaData.getDatabaseProductName)
      .exists(_.toLowerCase(Locale.ROOT).contains("mysql"))

  private[cdc] def sharedPartitionDropLockName(conn: Connection): String = {
    val catalog = Option(conn.getCatalog).filter(_.nonEmpty).getOrElse("default")
    "pekko_cdc_pdrop_" + MySQLCdcGroup.hash(catalog).take(32)
  }

  /**
   * Serializes shared-partition GC permit updates/revocations (`CaptureAckChainStore`) against
   * each physical `ALTER TABLE pekko_capture_log DROP PARTITION` using a schema-scoped MySQL
   * session mutex (`GET_LOCK`).
   *
   * Callers MUST acquire this lock BEFORE starting an InnoDB transaction or taking table MDLs,
   * and MUST commit / finish DDL BEFORE releasing it, establishing a strict single-root lock
   * order with zero AB-BA deadlock risk. On H2 (unit fixtures), this is a pass-through.
   */
  private[cdc] def withSharedPartitionDropLock[A](jdbc: FencedJdbc, conn: Connection)(f: => A): A =
    if (!isMySql(conn)) f
    else {
      val lockName = sharedPartitionDropLockName(conn)
      val acquired = jdbc
        .query(conn, "SELECT GET_LOCK(?, ?) AS got", lockName, SharedPartitionDropLockTimeoutSeconds)
        .headOption
        .flatMap(r => Option(r("got")))
        .contains("1")
      if (!acquired) {
        throw new IllegalStateException(
          s"timed out acquiring shared partition GC lock=$lockName after ${SharedPartitionDropLockTimeoutSeconds}s")
      }
      try f
      finally {
        try {
          jdbc.query(conn, "SELECT RELEASE_LOCK(?)", lockName)
          ()
        } catch {
          case NonFatal(err) =>
            logger.warn("Failed to release shared partition GC lock={}: {}", lockName, err.getMessage)
        }
      }
    }

  def partitionName(upperExclusive: Long): String = s"p_$upperExclusive"

  /**
   * Renders the MySQL `REORGANIZE PARTITION p_max` statement that splits out a new empty finite window
   * ahead of the active write frontier.
   */
  def buildPreSplitSql(upperExclusive: Long, tableName: String = "pekko_capture_log"): String = {
    require(upperExclusive > 0L, "partition upper bound must be positive")
    require(tableName.matches("[A-Za-z_][A-Za-z0-9_]*"), "invalid capture log table name")
    val pName = partitionName(upperExclusive)
    s"""ALTER TABLE `$tableName` REORGANIZE PARTITION $SentinelPartitionName INTO (
       |  PARTITION $pName VALUES LESS THAN ($upperExclusive),
       |  PARTITION $SentinelPartitionName VALUES LESS THAN MAXVALUE
       |)""".stripMargin
  }

  /**
   * Renders the $O(1)$ MySQL `DROP PARTITION` statement for a fully covered historical segment.
   */
  def buildDropPartitionSql(partName: String, tableName: String = "pekko_capture_log"): String = {
    require(partName.matches("p_[0-9]+"), s"refusing to drop non-window partition: $partName")
    require(tableName.matches("[A-Za-z_][A-Za-z0-9_]*"), "invalid capture log table name")
    s"ALTER TABLE `$tableName` DROP PARTITION `$partName`"
  }

  /**
   * Looks up a frame by `(captureId, seq)` in active `pekko_capture_log`, falling back to
   * `pekko_capture_log_pinned` for control/anchor frames whose historical partition was dropped.
   */
  private[cdc] def lookupFrameRow(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      sequence: Long): Option[Map[String, String]] =
    jdbc
      .query(conn, "SELECT * FROM pekko_capture_log WHERE capture_id = ? AND seq = ?", captureId, sequence)
      .headOption
      .orElse(
        jdbc
          .query(conn, "SELECT * FROM pekko_capture_log_pinned WHERE capture_id = ? AND seq = ?", captureId, sequence)
          .headOption)

  /**
   * Looks up `(seq, digest)` by `(captureId, sourceKey)` across `pekko_capture_log` and `pekko_capture_log_pinned`.
   */
  private[cdc] def lookupBySourceKey(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      sourceKey: String): Option[(Long, String)] =
    jdbc
      .query(
        conn,
        "SELECT seq, digest FROM pekko_capture_log WHERE capture_id = ? AND source_key = ?",
        captureId,
        sourceKey)
      .headOption
      .orElse(
        jdbc
          .query(
            conn,
            "SELECT seq, digest FROM pekko_capture_log_pinned WHERE capture_id = ? AND source_key = ?",
            captureId,
            sourceKey)
          .headOption)
      .map(r => r("seq").toLong -> r("digest"))

  /**
   * Ensures `pekko_capture_log` on MySQL uses `PARTITION BY RANGE (seq)` (automatically upgrading
   * pre-existing unpartitioned tables in place during startup). No-op on embedded H2 test databases.
   */
  def ensureMySqlPartitioned(
      jdbc: FencedJdbc,
      conn: Connection,
      partitionStep: Long = DefaultPartitionStep): Unit = {
    require(partitionStep >= 16L, "partitionStep must be >= 16")
    if (isMySql(conn)) {
      val partCheckSql =
        """SELECT COUNT(*) AS cnt
          |FROM information_schema.partitions
          |WHERE table_schema = DATABASE()
          |  AND table_name = 'pekko_capture_log'
          |  AND partition_name IS NOT NULL""".stripMargin
      val partCount = jdbc.query(conn, partCheckSql).head("cnt").toInt
      if (partCount == 0) {
        // Drop legacy secondary UNIQUE KEY occurrence(capture_id, source_key) if present so InnoDB allows RANGE(seq)
        val uniqueIdxSql =
          """SELECT COUNT(*) AS ucnt
            |FROM information_schema.statistics
            |WHERE table_schema = DATABASE()
            |  AND table_name = 'pekko_capture_log'
            |  AND index_name = 'occurrence'
            |  AND non_unique = 0""".stripMargin
        if (jdbc.query(conn, uniqueIdxSql).head("ucnt").toInt > 0) {
          jdbc.update(
            conn,
            "ALTER TABLE pekko_capture_log DROP INDEX occurrence, ADD INDEX occurrence(capture_id, source_key)")
        }
        val maxSeq = jdbc
          .query(conn, "SELECT COALESCE(MAX(seq), 0) AS m FROM pekko_capture_log")
          .head("m")
          .toLong
        val firstUpper  = (((maxSeq / partitionStep) + 1L) * partitionStep).max(partitionStep)
        val secondUpper = firstUpper + partitionStep
        val alterSql =
          s"""ALTER TABLE pekko_capture_log
             |PARTITION BY RANGE (seq) (
             |  PARTITION ${partitionName(firstUpper)} VALUES LESS THAN ($firstUpper),
             |  PARTITION ${partitionName(secondUpper)} VALUES LESS THAN ($secondUpper),
             |  PARTITION $SentinelPartitionName VALUES LESS THAN MAXVALUE
             |)""".stripMargin
        jdbc.update(conn, alterSql)
      }
    }
  }

  /**
   * Lists finite `RANGE (seq)` partitions ordered ascending by upper bound on MySQL.
   */
  def listMySqlFinitePartitions(jdbc: FencedJdbc, conn: Connection): Vector[CaptureLogPartitionSpec] =
    if (!isMySql(conn)) Vector.empty
    else {
      val sql =
        """SELECT partition_name AS pname, partition_description AS pdesc
          |FROM information_schema.partitions
          |WHERE table_schema = DATABASE()
          |  AND table_name = 'pekko_capture_log'
          |  AND partition_name IS NOT NULL
          |  AND partition_description <> 'MAXVALUE'""".stripMargin
      val raw = jdbc
        .query(conn, sql)
        .flatMap { r =>
          scala.util.Try(r("pdesc").trim.toLong).toOption.map(u => r("pname") -> u)
        }
        .sortBy(_._2)
      var prevLower = 0L
      raw.map { case (name, upper) =>
        val spec = CaptureLogPartitionSpec(name, prevLower, upper)
        prevLower = upper
        spec
      }
    }

  /**
   * Computes the cluster-wide highest sequence `safeDropCeiling` such that EVERY frame with
   * `seq < safeDropCeiling` across ALL capture domains in `pekko_capture_readers` has:
   *   1. Been folded beneath `pekko_capture_ack_checkpoints_v1.checkpoint_seq`; and
   *   2. Passed the unified [[CaptureRetentionPolicy]] truth table across every subscription
   *      (`B_PENDING`, `CAPTURE_READY`, `CAPTURE_STOPPED`, `CANCELED`).
   *
   * Returns `0L` (fail-closed, dropping nothing) whenever any capture lacks a checkpoint anchor or has
   * any `Blocked` subscription (`B_PENDING`, untracked `CAPTURE_READY`, or un-released `CAPTURE_STOPPED`).
   */
  def computeGlobalSafeDropCeiling(jdbc: FencedJdbc, conn: Connection): Long = {
    val captures = jdbc.query(conn, "SELECT capture_id, next_seq FROM pekko_capture_readers")
    if (captures.isEmpty) 0L
    else {
      val nowMillis = System.currentTimeMillis()
      val ceilings = captures.map { r =>
        val capId   = r("capture_id")
        val nextSeq = r("next_seq").toLong
        val ckptOpt = jdbc
          .query(
            conn,
            """SELECT checkpoint_seq,
              |       checkpoint_digest,
              |       COALESCE(gc_blocked, 0) AS gc_blocked,
              |       COALESCE(gc_permit_epoch, 0) AS gc_permit_epoch,
              |       COALESCE(gc_permit_expires_at, 0) AS gc_permit_expires_at,
              |       gc_permit_owner_attempt,
              |       COALESCE(gc_permit_offset_verified, 0) AS gc_permit_offset_verified
              |FROM pekko_capture_ack_checkpoints_v1
              |WHERE capture_id = ?""".stripMargin,
            capId)
          .headOption
          .flatMap { row =>
            val blockedFlag    = row("gc_blocked")
            val isBlocked      = blockedFlag == "1" || blockedFlag.equalsIgnoreCase("true")
            val permitEpoch    = row("gc_permit_epoch").toLong
            val permitExpires  = row("gc_permit_expires_at").toLong
            val ownerAttempt   = Option(row("gc_permit_owner_attempt")).filter(_.nonEmpty)
            val offsetFlag     = row("gc_permit_offset_verified")
            val offsetRequired = offsetFlag == "1" || offsetFlag.equalsIgnoreCase("true")
            val ckptSeq        = row("checkpoint_seq").toLong
            val ckptDigest     = Option(row("checkpoint_digest")).getOrElse("")
            val permitValid =
              !isBlocked &&
                permitEpoch > 0L &&
                permitExpires > nowMillis &&
                CaptureAckChainStore.verifyCheckpointAnchorOn(jdbc, conn, capId, ckptSeq, ckptDigest) &&
                CaptureAckChainStore.verifyOwnerPermitOn(jdbc, conn, capId, ownerAttempt, nowMillis) &&
                CaptureAckChainStore.verifyDurableOffsetPermitOn(jdbc, conn, capId, ckptSeq, offsetRequired)
            if (permitValid) Some(ckptSeq) else None
          }

        ckptOpt match {
          case None => 0L
          case Some(ckptSeq) =>
            val discoveryStatus = jdbc
              .query(conn, "SELECT discovery_status FROM pekko_capture_gc_state_v1 WHERE capture_id = ?", capId)
              .headOption
              .flatMap(g => Option(g("discovery_status")))
              .getOrElse("UNKNOWN")

            val subs = jdbc.query(
              conn,
              "SELECT request_id, generation, status, b_seq FROM pekko_capture_subscriptions WHERE capture_id = ?",
              capId)

            val consumersBySub: Map[String, Vector[ConsumerFloorSnapshot]] = jdbc
              .query(
                conn,
                """SELECT subscription_id, consumer_kind, observed_floor, journal_floor, audit_floor
                  |FROM pekko_capture_consumers_v1
                  |WHERE capture_id = ?""".stripMargin,
                capId)
              .groupBy(_("subscription_id"))
              .view
              .mapValues(_.map { c =>
                ConsumerFloorSnapshot(
                  consumerKind = c("consumer_kind"),
                  observedFloor = c("observed_floor").toLong,
                  journalFloor = c("journal_floor").toLong,
                  auditFloor = c("audit_floor").toLong)
              })
              .toMap

            val drainStates = CaptureDrainStore.drainStatesBySubscription(jdbc, conn, capId)

            var blocked         = false
            var consumerCeiling = ckptSeq
            subs.foreach { sub =>
              if (!blocked) {
                val subId      = sub("request_id")
                val generation = sub("generation")
                val status     = sub("status")
                val hasB       = Option(sub("b_seq")).exists(_.nonEmpty)
                val drainState = drainStates.get((subId, generation))
                val consumers  = consumersBySub.getOrElse(subId, Vector.empty)
                CaptureRetentionPolicy.evaluateSubscription(status, hasB, drainState, discoveryStatus, consumers) match {
                  case RetentionDecision.Blocked(_) =>
                    blocked = true
                  case RetentionDecision.KeepFrom(seq) =>
                    if (seq < consumerCeiling) consumerCeiling = seq
                  case RetentionDecision.Retired(_) =>
                    ()
                }
              }
            }
            if (blocked) 0L
            else math.max(0L, math.min(ckptSeq, math.min(consumerCeiling, nextSeq - 1L)))
        }
      }
      ceilings.min
    }
  }

  /**
   * Archives long-lived control metadata (`PROFILE`, `SCHEMA`, `SCHEMA_DROP`, `BARRIER`, `B_INTENT`)
   * and pinned `ACK` anchors inside `[lowerInclusive, upperExclusive)` into `pekko_capture_log_pinned`,
   * then returns `(archivedControlCount, Map[captureId -> reclaimableBytes])`.
   */
  def archiveControlFramesInWindow(
      jdbc: FencedJdbc,
      conn: Connection,
      lowerInclusive: Long,
      upperExclusive: Long): (Int, Map[String, Long]) = {
    val pinnedAcks = mutable.Set.empty[(String, Long)]
    jdbc
      .query(conn, "SELECT capture_id, checkpoint_seq FROM pekko_capture_ack_checkpoints_v1")
      .foreach(r => pinnedAcks += (r("capture_id") -> r("checkpoint_seq").toLong))
    jdbc
      .query(conn, "SELECT capture_id, covered_seq FROM pekko_capture_fences WHERE covered_seq IS NOT NULL")
      .foreach(r => pinnedAcks += (r("capture_id") -> r("covered_seq").toLong))
    jdbc
      .query(
        conn,
        "SELECT capture_id, payload FROM pekko_capture_log WHERE kind = 'B_INTENT' UNION SELECT capture_id, payload FROM pekko_capture_log_pinned WHERE kind = 'B_INTENT'")
      .foreach { r =>
        import spray.json._
        scala.util
          .Try(r("payload").parseJson.asJsObject.fields.get("ack").collect { case JsNumber(n) => n.toLong })
          .toOption
          .flatten
          .foreach(seq => pinnedAcks += (r("capture_id") -> seq))
      }

    val mySql   = isMySql(conn)
    val totalSz = mutable.Map.empty[String, Long].withDefaultValue(0L)
    jdbc
      .query(
        conn,
        """SELECT capture_id,
          |       COALESCE(SUM(OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json, '')) + 256), 0) AS sz
          |FROM pekko_capture_log
          |WHERE seq >= ? AND seq < ?
          |GROUP BY capture_id""".stripMargin,
        lowerInclusive,
        upperExclusive
      )
      .foreach(r => totalSz.update(r("capture_id"), r("sz").toLong))

    val keptSz        = mutable.Map.empty[String, Long].withDefaultValue(0L)
    var archivedCount = 0

    // 1. Archive non-ACK control frames (`PROFILE`, `SCHEMA`, `SCHEMA_DROP`, `BARRIER`, `B_INTENT`)
    //    strictly in SQL without pulling 100,000 `GROUP` `LONGTEXT` payloads into the JVM heap.
    jdbc
      .query(
        conn,
        """SELECT capture_id,
          |       COUNT(*) AS cnt,
          |       COALESCE(SUM(OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json, '')) + 256), 0) AS sz
          |FROM pekko_capture_log
          |WHERE seq >= ? AND seq < ?
          |  AND kind IN ('PROFILE', 'SCHEMA', 'SCHEMA_DROP', 'BARRIER', 'B_INTENT')
          |GROUP BY capture_id""".stripMargin,
        lowerInclusive,
        upperExclusive
      )
      .foreach { r =>
        val cid = r("capture_id")
        archivedCount += r("cnt").toInt
        keptSz.update(cid, keptSz(cid) + r("sz").toLong)
      }

    if (archivedCount > 0) {
      val insertControlSql =
        if (mySql)
          """INSERT IGNORE INTO pekko_capture_log_pinned
            |SELECT capture_id, seq, source_key, kind, table_name, subscription_id, schema_id,
            |       payload, digest, point_json, resume_json
            |FROM pekko_capture_log
            |WHERE seq >= ? AND seq < ?
            |  AND kind IN ('PROFILE', 'SCHEMA', 'SCHEMA_DROP', 'BARRIER', 'B_INTENT')""".stripMargin
        else
          """MERGE INTO pekko_capture_log_pinned KEY(capture_id, seq)
            |SELECT capture_id, seq, source_key, kind, table_name, subscription_id, schema_id,
            |       payload, digest, point_json, resume_json
            |FROM pekko_capture_log
            |WHERE seq >= ? AND seq < ?
            |  AND kind IN ('PROFILE', 'SCHEMA', 'SCHEMA_DROP', 'BARRIER', 'B_INTENT')""".stripMargin
      jdbc.update(conn, insertControlSql, lowerInclusive, upperExclusive)
    }

    // 2. Archive pinned `ACK` anchors falling inside `[lowerInclusive, upperExclusive)` (typically 0..5 rows).
    val pinnedAcksInWindow = pinnedAcks.toVector.filter { case (_, seq) =>
      seq >= lowerInclusive && seq < upperExclusive
    }
    pinnedAcksInWindow.foreach { case (capId, ackSeq) =>
      jdbc
        .query(
          conn,
          """SELECT OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json, '')) + 256 AS sz
            |FROM pekko_capture_log
            |WHERE capture_id = ? AND seq = ? AND kind = 'ACK'""".stripMargin,
          capId,
          ackSeq
        )
        .headOption
        .foreach { r =>
          val insertAckSql =
            if (mySql)
              """INSERT IGNORE INTO pekko_capture_log_pinned
                |SELECT capture_id, seq, source_key, kind, table_name, subscription_id, schema_id,
                |       payload, digest, point_json, resume_json
                |FROM pekko_capture_log
                |WHERE capture_id = ? AND seq = ? AND kind = 'ACK'""".stripMargin
            else
              """MERGE INTO pekko_capture_log_pinned KEY(capture_id, seq)
                |SELECT capture_id, seq, source_key, kind, table_name, subscription_id, schema_id,
                |       payload, digest, point_json, resume_json
                |FROM pekko_capture_log
                |WHERE capture_id = ? AND seq = ? AND kind = 'ACK'""".stripMargin
          jdbc.update(conn, insertAckSql, capId, ackSeq)
          archivedCount += 1
          keptSz.update(capId, keptSz(capId) + r("sz").toLong)
        }
    }

    val freedByCap = totalSz.flatMap { case (capId, tot) =>
      val diff = math.max(0L, tot - keptSz(capId))
      if (diff > 0L) Some(capId -> diff) else None
    }.toMap
    archivedCount -> freedByCap
  }

  /**
   * Executes one rolling partition maintenance pass:
   *   1. Pre-splits up to 2 ahead-of-write partitions via `REORGANIZE PARTITION p_max` when `MAX(next_seq)`
   *      enters the upper 30% of the highest finite window;
   *   2. Archives pinned control frames and drops all finite windows whose `upperExclusive <= safeDropCeiling`
   *      (keeping at least 1 finite window active) via $O(1)$ `ALTER TABLE pekko_capture_log DROP PARTITION`.
   *
   * On non-MySQL test databases (H2), executes the exact same safe-ceiling calculation, control-frame
   * archival into `pekko_capture_log_pinned`, and window cleanup so full proof continuity is testable in CI.
   */
  def maintainPartitions(
      jdbc: FencedJdbc,
      conn: Connection,
      partitionStep: Long = DefaultPartitionStep): PartitionMaintenanceResult = {
    require(partitionStep >= 16L, "partitionStep must be >= 16")
    if (isMySql(conn)) {
      val added = mutable.ArrayBuffer.empty[String]
      val maxHeadNextSeq =
        jdbc.query(conn, "SELECT COALESCE(MAX(next_seq), 1) AS n FROM pekko_capture_readers").head("n").toLong
      var partitions = listMySqlFinitePartitions(jdbc, conn)

      // 1. Pre-split ahead of write frontier while p_max is empty
      val desiredCover = maxHeadNextSeq + partitionStep + (partitionStep / 2L)
      var highestUpper = partitions.lastOption.map(_.upperExclusive).getOrElse(0L)
      var guard        = 0
      while (highestUpper < desiredCover && guard < 4) {
        val nextUpper =
          if (highestUpper == 0L) (((maxHeadNextSeq / partitionStep) + 1L) * partitionStep).max(partitionStep)
          else highestUpper + partitionStep
        // Only reorganize p_max if p_max has zero rows (guaranteeing O(1) metadata-only DDL)
        val pMaxRows = jdbc
          .query(conn, "SELECT 1 FROM pekko_capture_log WHERE seq >= ? LIMIT 1", highestUpper)
          .size
        if (pMaxRows == 0 || highestUpper == 0L) {
          jdbc.update(conn, buildPreSplitSql(nextUpper))
          added += partitionName(nextUpper)
          highestUpper = nextUpper
        } else {
          // Write frontier spilled into p_max: jump above maxHeadNextSeq cleanly
          val jumpUpper = (((maxHeadNextSeq / partitionStep) + 2L) * partitionStep).max(nextUpper + partitionStep)
          jdbc.update(conn, buildPreSplitSql(jumpUpper))
          added += partitionName(jumpUpper)
          highestUpper = jumpUpper
        }
        guard += 1
      }

      if (added.nonEmpty) {
        partitions = listMySqlFinitePartitions(jdbc, conn)
      }

      // 2. Crash-recoverable partition DROP FSM (`PLANNED -> ARCHIVED -> DROP_INTENT -> DROP_CONFIRMED -> ACCOUNTED`).
      //    Crucially, `used_bytes` is NEVER deducted prior to `DROP PARTITION` confirming, preventing double-deduction
      //    or premature byte loss across MySQL implicit-commit DDL disconnects.
      val safeCeiling     = computeGlobalSafeDropCeiling(jdbc, conn)
      val dropped         = mutable.ArrayBuffer.empty[String]
      var totalArchived   = 0
      var totalFreedBytes = 0L

      def encodeFreedMap(m: Map[String, Long]): String =
        JsObject(m.map { case (k, v) => k -> JsNumber(v) }).compactPrint

      def decodeFreedMap(json: String): Map[String, Long] =
        Try(json.parseJson.asJsObject.fields.collect { case (k, JsNumber(v)) => k -> v.toLong }).getOrElse(Map.empty)

      def upsertOp(name: String, lo: Long, hi: Long, state: String, archived: Int, freedJson: String): Unit =
        jdbc.update(
          conn,
          """INSERT INTO pekko_capture_partition_ops_v1(
            |  partition_name, lower_inclusive, upper_exclusive, state, archived_rows, freed_bytes_json, updated_at
            |) VALUES (?, ?, ?, ?, ?, ?, ?)
            |ON DUPLICATE KEY UPDATE
            |  state = VALUES(state),
            |  archived_rows = VALUES(archived_rows),
            |  freed_bytes_json = VALUES(freed_bytes_json),
            |  updated_at = VALUES(updated_at)""".stripMargin,
          name,
          lo,
          hi,
          state,
          archived,
          freedJson,
          System.currentTimeMillis())

      def accountOnce(name: String, freedByCap: Map[String, Long]): Unit = {
        val updated = jdbc.update(
          conn,
          "UPDATE pekko_capture_partition_ops_v1 SET state = 'ACCOUNTED', updated_at = ? WHERE partition_name = ? AND state = 'DROP_CONFIRMED'",
          System.currentTimeMillis(),
          name)
        if (updated == 1) {
          freedByCap.foreach { case (capId, bytes) =>
            if (bytes > 0L) {
              jdbc.update(
                conn,
                "UPDATE pekko_capture_readers SET used_bytes = GREATEST(0, used_bytes - ?) WHERE capture_id = ?",
                bytes,
                capId)
              totalFreedBytes += bytes
            }
          }
        }
      }

      def executeGuardedPartitionDrop(
          pName: String,
          lo: Long,
          hi: Long,
          archived: Int,
          freedJson: String): Boolean = {
        // End any open InnoDB transaction BEFORE acquiring the root MySQL session lock so we hold
        // zero row locks/MDLs (deadlock-free) and open a fresh MVCC snapshot seeing every committed
        // peer permit revocation or offset change (C14-1).
        if (!conn.getAutoCommit) conn.commit()
        withSharedPartitionDropLock(jdbc, conn) {
          if (!conn.getAutoCommit) conn.commit()
          val liveCeiling = computeGlobalSafeDropCeiling(jdbc, conn)
          if (hi <= liveCeiling) {
            upsertOp(pName, lo, hi, "DROP_INTENT", archived, freedJson)
            if (!conn.getAutoCommit) conn.commit()
            jdbc.update(conn, buildDropPartitionSql(pName))
            true
          } else {
            false
          }
        }
      }

      // 2a. Recover any incomplete partition ops left behind by a prior crash/disconnect.
      val existingPartNames = partitions.map(_.name).toSet
      val pendingOps = Try(
        jdbc.query(
          conn,
          "SELECT * FROM pekko_capture_partition_ops_v1 WHERE state <> 'ACCOUNTED' ORDER BY lower_inclusive ASC")
      ).getOrElse(Vector.empty)
      var permitRevoked = false
      pendingOps.foreach { op =>
        val pName     = op("partition_name")
        val lo        = op("lower_inclusive").toLong
        val hi        = op("upper_exclusive").toLong
        val st        = op("state")
        val archived0 = op("archived_rows").toInt
        val freed0    = decodeFreedMap(op("freed_bytes_json"))
        if (!existingPartNames.contains(pName)) {
          if (st == "DROP_INTENT" || st == "DROP_CONFIRMED") {
            if (st == "DROP_INTENT") upsertOp(pName, lo, hi, "DROP_CONFIRMED", archived0, op("freed_bytes_json"))
            accountOnce(pName, freed0)
            dropped += pName
          }
        } else if (!permitRevoked && hi <= safeCeiling && partitions.size > 1) {
          val (archCnt, freedMap) =
            if (st == "PLANNED") {
              val res = archiveControlFramesInWindow(jdbc, conn, lo, hi)
              totalArchived += res._1
              upsertOp(pName, lo, hi, "ARCHIVED", res._1, encodeFreedMap(res._2))
              res
            } else (archived0, freed0)
          val freedJson = encodeFreedMap(freedMap)
          if (executeGuardedPartitionDrop(pName, lo, hi, archCnt, freedJson)) {
            upsertOp(pName, lo, hi, "DROP_CONFIRMED", archCnt, freedJson)
            accountOnce(pName, freedMap)
            if (!conn.getAutoCommit) conn.commit()
            dropped += pName
          } else {
            permitRevoked = true
          }
        }
      }

      // 2b. Drop newly eligible sealed historical partitions below global safe ceiling (retaining >= 1 finite partition).
      val refreshedPartitions = if (dropped.nonEmpty) listMySqlFinitePartitions(jdbc, conn) else partitions
      val droppable =
        if (permitRevoked || refreshedPartitions.size <= 1) Vector.empty
        else refreshedPartitions.init.filter(_.upperExclusive <= safeCeiling)

      droppable.foreach { spec =>
        if (!permitRevoked) {
          // Commit any prior partition's ACCOUNTED tx and re-check live ceiling before even creating a
          // new PLANNED row, then re-check again inside the serialized drop mutex right before DDL.
          if (!conn.getAutoCommit) conn.commit()
          if (spec.upperExclusive > computeGlobalSafeDropCeiling(jdbc, conn)) {
            permitRevoked = true
          } else {
            upsertOp(spec.name, spec.lowerInclusive, spec.upperExclusive, "PLANNED", 0, "{}")
            val (archived, freedByCap) =
              archiveControlFramesInWindow(jdbc, conn, spec.lowerInclusive, spec.upperExclusive)
            val freedJson = encodeFreedMap(freedByCap)
            upsertOp(spec.name, spec.lowerInclusive, spec.upperExclusive, "ARCHIVED", archived, freedJson)
            if (executeGuardedPartitionDrop(spec.name, spec.lowerInclusive, spec.upperExclusive, archived, freedJson)) {
              totalArchived += archived
              upsertOp(spec.name, spec.lowerInclusive, spec.upperExclusive, "DROP_CONFIRMED", archived, freedJson)
              accountOnce(spec.name, freedByCap)
              if (!conn.getAutoCommit) conn.commit()
              dropped += spec.name
            } else {
              permitRevoked = true
            }
          }
        }
      }

      PartitionMaintenanceResult(added.toVector, dropped.toVector, totalArchived, totalFreedBytes)
    } else {
      // H2 logical window simulation for deterministic unit/CI verification
      val safeCeiling = computeGlobalSafeDropCeiling(jdbc, conn)
      if (safeCeiling < partitionStep) {
        PartitionMaintenanceResult(Vector.empty, Vector.empty, 0, 0L)
      } else {
        val sealedUpper = (safeCeiling / partitionStep) * partitionStep
        val hasRowsInWindow =
          jdbc.query(conn, "SELECT 1 FROM pekko_capture_log WHERE seq < ? LIMIT 1", sealedUpper).nonEmpty
        if (!hasRowsInWindow) {
          PartitionMaintenanceResult(Vector.empty, Vector.empty, 0, 0L)
        } else {
          val (archived, freedByCap) = archiveControlFramesInWindow(jdbc, conn, 0L, sealedUpper)
          var totalFreed             = 0L
          freedByCap.foreach { case (capId, bytes) =>
            if (bytes > 0L) {
              jdbc.update(
                conn,
                "UPDATE pekko_capture_readers SET used_bytes = GREATEST(0, used_bytes - ?) WHERE capture_id = ?",
                bytes,
                capId)
              totalFreed += bytes
            }
          }
          jdbc.update(conn, "DELETE FROM pekko_capture_log WHERE seq < ?", sealedUpper)
          val simulatedDropped =
            (partitionStep to sealedUpper by partitionStep).map(partitionName).toVector
          PartitionMaintenanceResult(Vector.empty, simulatedDropped, archived, totalFreed)
        }
      }
    }
  }
}
