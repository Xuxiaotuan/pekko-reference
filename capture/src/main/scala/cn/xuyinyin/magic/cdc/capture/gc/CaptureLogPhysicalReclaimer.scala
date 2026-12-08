package cn.xuyinyin.magic.cdc.capture.gc

import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc

import java.util.Locale
import scala.util.control.NonFatal

import java.sql.Connection
import java.util.UUID

final case class PhysicalReclaimPolicy(
    minReclaimedBytes: Long = 64L * 1024 * 1024,
    minFreeBytes: Long = 32L * 1024 * 1024,
    minFragmentationRatio: Double = 0.25,
    cooldownMillis: Long = 30L * 60 * 1000L,
    dryRun: Boolean = false) {
  require(minReclaimedBytes >= 0 && minFreeBytes >= 0, "physical reclaim byte thresholds must be non-negative")
  require(minFragmentationRatio >= 0.0 && minFragmentationRatio <= 1.0, "fragmentation ratio must be within [0, 1]")
  require(cooldownMillis >= 0L, "cooldown must be non-negative")
}

final case class TableSpaceMetrics(
    dataBytes: Long,
    indexBytes: Long,
    freeBytes: Long) {
  def totalAllocatedBytes: Long = dataBytes + indexBytes + freeBytes

  def fragmentationRatio: Double =
    if (totalAllocatedBytes <= 0L) 0.0 else freeBytes.toDouble / totalAllocatedBytes.toDouble
}

final case class PhysicalReclaimDecision(
    eligible: Boolean,
    reason: String,
    metrics: TableSpaceMetrics,
    logicalReclaimedBytes: Long,
    activeGcOperations: Int)

final case class PhysicalReclaimResult(
    compactionId: String,
    status: String,
    reason: String,
    beforeMetrics: TableSpaceMetrics,
    afterMetrics: TableSpaceMetrics,
    executedAt: Long)

object CaptureLogPhysicalReclaimer {
  val DefaultTableName = "pekko_capture_log"

  def inspectMySqlTableSpace(tableName: String = DefaultTableName)(c: Connection): TableSpaceMetrics = {
    val q = c.prepareStatement(
      "SELECT COALESCE(DATA_LENGTH,0) AS d, COALESCE(INDEX_LENGTH,0) AS i, COALESCE(DATA_FREE,0) AS f FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?")
    try {
      q.setString(1, tableName)
      val rs = q.executeQuery()
      try
        if (rs.next()) TableSpaceMetrics(rs.getLong("d"), rs.getLong("i"), rs.getLong("f"))
        else TableSpaceMetrics(0L, 0L, 0L)
      finally rs.close()
    } finally q.close()
  }

  /** Online InnoDB rebuild (or per-partition optimize when `RANGE` partitioned) without `ERROR 1846`. */
  def compactInnoDbTable(tableName: String = DefaultTableName)(c: Connection): Unit = {
    require(tableName.matches("[A-Za-z_][A-Za-z0-9_]*"), "invalid capture log table name")
    val partitions = Vector.newBuilder[String]
    val check = c.prepareStatement(
      "SELECT PARTITION_NAME FROM information_schema.partitions WHERE table_schema=DATABASE() AND table_name=? AND PARTITION_NAME IS NOT NULL AND DATA_FREE > 0")
    try {
      check.setString(1, tableName)
      val rs = check.executeQuery()
      try while (rs.next()) {
        val p = rs.getString(1)
        if (p != null && p.matches("[A-Za-z0-9_]+")) partitions += p
      } finally rs.close()
    } finally check.close()

    val partCheck = c.prepareStatement(
      "SELECT COUNT(*) FROM information_schema.partitions WHERE table_schema=DATABASE() AND table_name=? AND PARTITION_NAME IS NOT NULL")
    val isPartitioned =
      try {
        partCheck.setString(1, tableName)
        val rs = partCheck.executeQuery()
        try rs.next() && rs.getLong(1) > 0L
        finally rs.close()
      } finally partCheck.close()

    val s = c.createStatement()
    try {
      if (isPartitioned) {
        val targets = partitions.result()
        if (targets.nonEmpty) {
          s.execute(s"ALTER TABLE `$tableName` OPTIMIZE PARTITION ${targets.map(p => s"`$p`").mkString(",")}")
        }
      } else {
        s.execute(s"ALTER TABLE `$tableName` ENGINE=InnoDB, ALGORITHM=INPLACE, LOCK=NONE")
      }
      ()
    } finally s.close()
  }
}

/**
 * Auditable, fail-closed physical tablespace reclaimer for the durable capture log L.
 *
 * Logical GC (CaptureGcRetention) deletes proven-safe GROUP rows and updates used_bytes,
 * while InnoDB retains freed pages in DATA_FREE until an online rebuild runs. This reclaimer
 * only triggers compaction when no logical GC operation is active, cooldown has elapsed, and
 * both logical reclaimed bytes and physical fragmentation exceed configured thresholds.
 */
final class CaptureLogPhysicalReclaimer(
    open: () => Connection,
    captureId: String,
    policy: PhysicalReclaimPolicy = PhysicalReclaimPolicy(),
    inspectTableSpace: Connection => TableSpaceMetrics = CaptureLogPhysicalReclaimer.inspectMySqlTableSpace(),
    compactTable: Connection => Unit = CaptureLogPhysicalReclaimer.compactInnoDbTable()) {
  require(captureId.matches("[A-Za-z0-9_-]{1,64}"), "invalid captureId")

  private val jdbc = new BootstrapJdbc(open, 2)
  import jdbc._

  def initialize(): Unit = connection { c =>
    val mysql  = c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")
    val suffix = if (mysql) " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" else ""
    update(
      c,
      "CREATE TABLE IF NOT EXISTS pekko_capture_gc_compactions_v1(" +
        "compaction_id VARCHAR(64) PRIMARY KEY," +
        "capture_id VARCHAR(64) NOT NULL," +
        "before_data_bytes BIGINT NOT NULL," +
        "before_free_bytes BIGINT NOT NULL," +
        "after_data_bytes BIGINT NOT NULL," +
        "after_free_bytes BIGINT NOT NULL," +
        "logical_reclaimed_bytes BIGINT NOT NULL," +
        "status VARCHAR(24) NOT NULL," +
        "reason VARCHAR(128) NOT NULL," +
        "executed_at BIGINT NOT NULL)" + suffix)
  }

  def inspect(now: Long = System.currentTimeMillis()): PhysicalReclaimDecision = connection { c =>
    evaluateOn(c, now)
  }

  def reclaim(now: Long = System.currentTimeMillis()): PhysicalReclaimResult = connection { c =>
    val decision     = evaluateOn(c, now)
    val compactionId = UUID.randomUUID().toString
    if (!decision.eligible) {
      PhysicalReclaimResult(compactionId, "SKIPPED", decision.reason, decision.metrics, decision.metrics, now)
    } else if (policy.dryRun) {
      recordAudit(
        c,
        compactionId,
        decision.metrics,
        decision.metrics,
        decision.logicalReclaimedBytes,
        "DRY_RUN",
        "DRY_RUN_ELIGIBLE",
        now)
      PhysicalReclaimResult(compactionId, "DRY_RUN", "DRY_RUN_ELIGIBLE", decision.metrics, decision.metrics, now)
    } else {
      try {
        compactTable(c)
        val after = inspectTableSpace(c)
        recordAudit(c, compactionId, decision.metrics, after, decision.logicalReclaimedBytes, "COMPACTED", "OK", now)
        PhysicalReclaimResult(compactionId, "COMPACTED", "OK", decision.metrics, after, now)
      } catch {
        case NonFatal(e) =>
          val reason = (e.getClass.getSimpleName + ":" + Option(e.getMessage).getOrElse("")).take(128)
          val after  = scala.util.Try(inspectTableSpace(c)).getOrElse(decision.metrics)
          recordAudit(c, compactionId, decision.metrics, after, decision.logicalReclaimedBytes, "FAILED", reason, now)
          PhysicalReclaimResult(compactionId, "FAILED", reason, decision.metrics, after, now)
      }
    }
  }

  def history(limit: Int = 20): Vector[PhysicalReclaimResult] = connection { c =>
    require(limit > 0 && limit <= 200)
    query(
      c,
      "SELECT compaction_id,status,reason,before_data_bytes,before_free_bytes,after_data_bytes,after_free_bytes,executed_at FROM pekko_capture_gc_compactions_v1 WHERE capture_id=? ORDER BY executed_at DESC LIMIT ?",
      captureId,
      limit).map { r =>
      PhysicalReclaimResult(
        compactionId = r("compaction_id"),
        status = r("status"),
        reason = r("reason"),
        beforeMetrics = TableSpaceMetrics(r("before_data_bytes").toLong, 0L, r("before_free_bytes").toLong),
        afterMetrics = TableSpaceMetrics(r("after_data_bytes").toLong, 0L, r("after_free_bytes").toLong),
        executedAt = r("executed_at").toLong)
    }
  }

  private def evaluateOn(c: Connection, now: Long): PhysicalReclaimDecision = {
    val metrics = inspectTableSpace(c)
    val isPartitioned =
      c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql") &&
        query(
          c,
          "SELECT COUNT(*) AS cnt FROM information_schema.partitions WHERE table_schema=DATABASE() AND table_name='pekko_capture_log' AND partition_name IS NOT NULL"
        ).headOption.exists(r => r("cnt").toInt > 0)

    if (isPartitioned)
      return PhysicalReclaimDecision(eligible = false, "PARTITIONED_DROP_MANAGED", metrics, 0L, 0)

    val activeOps =
      if (tableExists(c, "pekko_capture_gc_operations_v1"))
        query(
          c,
          "SELECT COUNT(*) AS n FROM pekko_capture_gc_operations_v1 WHERE capture_id=? AND phase<>'DONE'",
          captureId).head("n").toInt
      else 0
    val lastCompactedAt =
      query(
        c,
        "SELECT MAX(executed_at) AS ts FROM pekko_capture_gc_compactions_v1 WHERE capture_id=? AND status='COMPACTED'",
        captureId).headOption.flatMap(_.get("ts")).flatMap(Option(_)).map(_.toLong).getOrElse(0L)
    val logicalReclaimed =
      if (tableExists(c, "pekko_capture_gc_operations_v1"))
        query(
          c,
          "SELECT COALESCE(SUM(reclaimed_bytes),0) AS total FROM pekko_capture_gc_operations_v1 WHERE capture_id=? AND phase='DONE'",
          captureId).head("total").toLong
      else 0L

    if (activeOps > 0)
      PhysicalReclaimDecision(eligible = false, "GC_OPERATION_ACTIVE", metrics, logicalReclaimed, activeOps)
    else if (lastCompactedAt > 0L && now - lastCompactedAt < policy.cooldownMillis)
      PhysicalReclaimDecision(eligible = false, "COOLDOWN_ACTIVE", metrics, logicalReclaimed, activeOps)
    else if (logicalReclaimed < policy.minReclaimedBytes)
      PhysicalReclaimDecision(
        eligible = false,
        "LOGICAL_RECLAIMED_BELOW_THRESHOLD",
        metrics,
        logicalReclaimed,
        activeOps)
    else if (metrics.freeBytes < policy.minFreeBytes)
      PhysicalReclaimDecision(eligible = false, "FREE_BYTES_BELOW_THRESHOLD", metrics, logicalReclaimed, activeOps)
    else if (metrics.fragmentationRatio < policy.minFragmentationRatio)
      PhysicalReclaimDecision(eligible = false, "FRAGMENTATION_BELOW_THRESHOLD", metrics, logicalReclaimed, activeOps)
    else
      PhysicalReclaimDecision(eligible = true, "ELIGIBLE", metrics, logicalReclaimed, activeOps)
  }

  private def tableExists(c: Connection, tableName: String): Boolean = {
    val rs = c.getMetaData.getTables(c.getCatalog, null, "%", Array("TABLE"))
    try {
      var found = false
      while (rs.next() && !found)
        if (rs.getString("TABLE_NAME").equalsIgnoreCase(tableName)) found = true
      found
    } finally rs.close()
  }

  private def recordAudit(
      c: Connection,
      compactionId: String,
      before: TableSpaceMetrics,
      after: TableSpaceMetrics,
      logicalReclaimed: Long,
      status: String,
      reason: String,
      now: Long): Unit = {
    update(
      c,
      "INSERT INTO pekko_capture_gc_compactions_v1 VALUES(?,?,?,?,?,?,?,?,?,?)",
      compactionId,
      captureId,
      before.dataBytes,
      before.freeBytes,
      after.dataBytes,
      after.freeBytes,
      logicalReclaimed,
      status,
      reason,
      now)
    ()
  }
}
