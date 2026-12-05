package cn.xuyinyin.magic.cdc.control

import cn.xuyinyin.magic.cdc.config.{CdcCaptureLedgerSummary, CdcClusterSummary, CdcNodeHeartbeat}
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.CdcMetrics

import java.sql.{Connection, SQLException}
import java.util.Locale
import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}

/**
 * Durable cluster node heartbeat & telemetry registry (`pekko_cdc_cluster_nodes_v1`) enabling
 * the `pekko-cdc-capture` Master Web UI (`/ui`) and `/api/v1/cdc-cluster` to present accurate,
 * cluster-wide aggregated KPIs across all Capture Master and Worker TaskManager pods.
 */
final class CdcClusterTelemetryStore(val open: () => Connection) {

  private val jdbc = new BootstrapJdbc(open, 2)
  import jdbc._

  def initialize(): Unit = connection { c =>
    val mysql  = c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")
    val suffix = if (mysql) " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" else ""
    val createSql =
      """CREATE TABLE IF NOT EXISTS pekko_cdc_cluster_nodes_v1(
        |  node_id                    VARCHAR(128) PRIMARY KEY,
        |  role                       VARCHAR(16) NOT NULL,
        |  address                    VARCHAR(128) NOT NULL,
        |  started_at                 BIGINT NOT NULL,
        |  updated_at                 BIGINT NOT NULL,
        |  heap_used_bytes            BIGINT NOT NULL,
        |  heap_max_bytes             BIGINT NOT NULL,
        |  cpu_cores                  INT NOT NULL,
        |  active_entities            INT NOT NULL,
        |  rows_applied_total         BIGINT NOT NULL,
        |  snapshot_rows_total        BIGINT NOT NULL,
        |  direct_push_batches_total  BIGINT NOT NULL,
        |  log_poll_batches_total     BIGINT NOT NULL,
        |  journal_writes_coalesced   BIGINT NOT NULL,
        |  transient_retries_total    BIGINT NOT NULL,
        |  online_ddl_evolutions      BIGINT NOT NULL,
        |  quota_evictions_total      BIGINT NOT NULL,
        |  partitions_dropped_total   BIGINT NOT NULL,
        |  control_frames_archived    BIGINT NOT NULL,
        |  sink_commit_count          BIGINT NOT NULL
        |)""".stripMargin
    update(c, createSql + suffix)
    ()
  }

  def upsertHeartbeat(hb: CdcNodeHeartbeat): Unit = transaction { c =>
    val isH2 = c.getMetaData.getDatabaseProductName.equalsIgnoreCase("H2")
    val sql =
      if (isH2) {
        """MERGE INTO pekko_cdc_cluster_nodes_v1(
          |  node_id, role, address, started_at, updated_at,
          |  heap_used_bytes, heap_max_bytes, cpu_cores, active_entities,
          |  rows_applied_total, snapshot_rows_total, direct_push_batches_total, log_poll_batches_total,
          |  journal_writes_coalesced, transient_retries_total, online_ddl_evolutions, quota_evictions_total,
          |  partitions_dropped_total, control_frames_archived, sink_commit_count
          |) KEY(node_id) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin
      } else {
        """INSERT INTO pekko_cdc_cluster_nodes_v1(
          |  node_id, role, address, started_at, updated_at,
          |  heap_used_bytes, heap_max_bytes, cpu_cores, active_entities,
          |  rows_applied_total, snapshot_rows_total, direct_push_batches_total, log_poll_batches_total,
          |  journal_writes_coalesced, transient_retries_total, online_ddl_evolutions, quota_evictions_total,
          |  partitions_dropped_total, control_frames_archived, sink_commit_count
          |) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          |ON DUPLICATE KEY UPDATE
          |  role                      = VALUES(role),
          |  address                   = VALUES(address),
          |  started_at                = VALUES(started_at),
          |  updated_at                = VALUES(updated_at),
          |  heap_used_bytes           = VALUES(heap_used_bytes),
          |  heap_max_bytes            = VALUES(heap_max_bytes),
          |  cpu_cores                 = VALUES(cpu_cores),
          |  active_entities           = VALUES(active_entities),
          |  rows_applied_total        = VALUES(rows_applied_total),
          |  snapshot_rows_total       = VALUES(snapshot_rows_total),
          |  direct_push_batches_total = VALUES(direct_push_batches_total),
          |  log_poll_batches_total    = VALUES(log_poll_batches_total),
          |  journal_writes_coalesced  = VALUES(journal_writes_coalesced),
          |  transient_retries_total   = VALUES(transient_retries_total),
          |  online_ddl_evolutions     = VALUES(online_ddl_evolutions),
          |  quota_evictions_total     = VALUES(quota_evictions_total),
          |  partitions_dropped_total  = VALUES(partitions_dropped_total),
          |  control_frames_archived   = VALUES(control_frames_archived),
          |  sink_commit_count         = VALUES(sink_commit_count)""".stripMargin
      }
    update(
      c,
      sql,
      hb.nodeId,
      hb.role,
      hb.address,
      hb.startedAt,
      hb.updatedAt,
      hb.heapUsedBytes,
      hb.heapMaxBytes,
      hb.cpuCores,
      hb.activeEntities,
      hb.rowsAppliedTotal,
      hb.snapshotRowsTotal,
      hb.directPushBatchesTotal,
      hb.logPollBatchesTotal,
      hb.journalWritesCoalesced,
      hb.transientRetriesTotal,
      hb.onlineDdlEvolutionsTotal,
      hb.quotaEvictionsTotal,
      hb.partitionsDroppedTotal,
      hb.controlFramesArchivedTotal,
      hb.sinkCommitCount)
    ()
  }

  def removeNode(nodeId: String): Unit =
    try {
      transaction { c =>
        update(c, "DELETE FROM pekko_cdc_cluster_nodes_v1 WHERE node_id = ?", nodeId)
        ()
      }
    } catch {
      case _: Throwable => ()
    }

  def pruneStaleNodes(cutoffMillis: Long): Int = transaction { c =>
    update(c, "DELETE FROM pekko_cdc_cluster_nodes_v1 WHERE updated_at < ?", cutoffMillis)
  }

  def listActiveNodes(nowMillis: Long, activeWindowMillis: Long = 15000L): Vector[CdcNodeHeartbeat] = connection { c =>
    val minUpdated = nowMillis - math.max(1000L, activeWindowMillis)
    query(
      c,
      """SELECT node_id, role, address, started_at, updated_at,
        |       heap_used_bytes, heap_max_bytes, cpu_cores, active_entities,
        |       rows_applied_total, snapshot_rows_total, direct_push_batches_total, log_poll_batches_total,
        |       journal_writes_coalesced, transient_retries_total, online_ddl_evolutions, quota_evictions_total,
        |       partitions_dropped_total, control_frames_archived, sink_commit_count
        |FROM pekko_cdc_cluster_nodes_v1
        |WHERE updated_at >= ?
        |ORDER BY role ASC, node_id ASC""".stripMargin,
      minUpdated).map { r =>
      CdcNodeHeartbeat(
        nodeId = r("node_id"),
        role = r("role"),
        address = r("address"),
        startedAt = r("started_at").toLong,
        updatedAt = r("updated_at").toLong,
        heapUsedBytes = r("heap_used_bytes").toLong,
        heapMaxBytes = r("heap_max_bytes").toLong,
        cpuCores = r("cpu_cores").toInt,
        activeEntities = r("active_entities").toInt,
        rowsAppliedTotal = r("rows_applied_total").toLong,
        snapshotRowsTotal = r("snapshot_rows_total").toLong,
        directPushBatchesTotal = r("direct_push_batches_total").toLong,
        logPollBatchesTotal = r("log_poll_batches_total").toLong,
        journalWritesCoalesced = r("journal_writes_coalesced").toLong,
        transientRetriesTotal = r("transient_retries_total").toLong,
        onlineDdlEvolutionsTotal = r("online_ddl_evolutions").toLong,
        quotaEvictionsTotal = r("quota_evictions_total").toLong,
        partitionsDroppedTotal = r("partitions_dropped_total").toLong,
        controlFramesArchivedTotal = r("control_frames_archived").toLong,
        sinkCommitCount = r("sink_commit_count").toLong
      )
    }
  }

  def aggregate(
      nowMillis: Long,
      captureMaxBytes: Map[String, Long] = Map.empty,
      phaseCounts: Map[String, Long] = Map.empty,
      activeWindowMillis: Long = 15000L): CdcClusterSummary = connection { c =>
    val minUpdated = nowMillis - math.max(1000L, activeWindowMillis)
    val nodes = query(
      c,
      """SELECT node_id, role, address, started_at, updated_at,
        |       heap_used_bytes, heap_max_bytes, cpu_cores, active_entities,
        |       rows_applied_total, snapshot_rows_total, direct_push_batches_total, log_poll_batches_total,
        |       journal_writes_coalesced, transient_retries_total, online_ddl_evolutions, quota_evictions_total,
        |       partitions_dropped_total, control_frames_archived, sink_commit_count
        |FROM pekko_cdc_cluster_nodes_v1
        |WHERE updated_at >= ?
        |ORDER BY role ASC, node_id ASC""".stripMargin,
      minUpdated).map { r =>
      CdcNodeHeartbeat(
        nodeId = r("node_id"),
        role = r("role"),
        address = r("address"),
        startedAt = r("started_at").toLong,
        updatedAt = r("updated_at").toLong,
        heapUsedBytes = r("heap_used_bytes").toLong,
        heapMaxBytes = r("heap_max_bytes").toLong,
        cpuCores = r("cpu_cores").toInt,
        activeEntities = r("active_entities").toInt,
        rowsAppliedTotal = r("rows_applied_total").toLong,
        snapshotRowsTotal = r("snapshot_rows_total").toLong,
        directPushBatchesTotal = r("direct_push_batches_total").toLong,
        logPollBatchesTotal = r("log_poll_batches_total").toLong,
        journalWritesCoalesced = r("journal_writes_coalesced").toLong,
        transientRetriesTotal = r("transient_retries_total").toLong,
        onlineDdlEvolutionsTotal = r("online_ddl_evolutions").toLong,
        quotaEvictionsTotal = r("quota_evictions_total").toLong,
        partitionsDroppedTotal = r("partitions_dropped_total").toLong,
        controlFramesArchivedTotal = r("control_frames_archived").toLong,
        sinkCommitCount = r("sink_commit_count").toLong
      )
    }

    val ownersByCapture: Map[String, (String, String, Long)] =
      try {
        query(c, "SELECT capture_id, owner_attempt, state, owner_epoch FROM pekko_cdc_capture_owner_v1")
          .map(r => r("capture_id") -> ((r("owner_attempt"), r("state"), r("owner_epoch").toLong)))
          .toMap
      } catch {
        case _: SQLException => Map.empty
      }

    val readersByCapture: Map[String, (Long, Long)] =
      try {
        query(c, "SELECT capture_id, next_seq, used_bytes FROM pekko_capture_readers")
          .map(r => r("capture_id") -> ((r("next_seq").toLong, math.max(0L, r("used_bytes").toLong))))
          .toMap
      } catch {
        case _: SQLException => Map.empty
      }

    val allCaptureIds = (captureMaxBytes.keySet ++ ownersByCapture.keySet ++ readersByCapture.keySet).toVector.sorted
    val captureLedgers = allCaptureIds.map { cid =>
      val (nextSeq, usedBytes) = readersByCapture.getOrElse(cid, (1L, 0L))
      val ownerOpt             = ownersByCapture.get(cid)
      val maxBytes             = captureMaxBytes.getOrElse(cid, 1073741824L)
      CdcCaptureLedgerSummary(
        captureId = cid,
        nextSeq = nextSeq,
        usedBytes = usedBytes,
        maxBytes = maxBytes,
        ownerAttempt = ownerOpt.map(_._1),
        ownerState = ownerOpt.map(_._2),
        ownerEpoch = ownerOpt.map(_._3)
      )
    }

    val captureNodes = nodes.filter(_.role == "capture")
    val workerNodes  = nodes.filter(_.role == "worker")
    val pushTotal    = nodes.map(_.directPushBatchesTotal).sum
    val pollTotal    = nodes.map(_.logPollBatchesTotal).sum
    val batchTotal   = pushTotal + pollTotal
    val pushRatio =
      if (batchTotal > 0L)
        BigDecimal(pushTotal.toDouble / batchTotal.toDouble).setScale(4, BigDecimal.RoundingMode.HALF_UP)
      else BigDecimal(0)

    CdcClusterSummary(
      observedAt = nowMillis,
      captureMastersActive = captureNodes.size,
      workerNodesActive = workerNodes.size,
      workerActiveEntities = workerNodes.map(_.activeEntities).sum,
      rowsAppliedTotal = nodes.map(_.rowsAppliedTotal).sum,
      snapshotRowsTotal = nodes.map(_.snapshotRowsTotal).sum,
      directPushBatchesTotal = pushTotal,
      logPollBatchesTotal = pollTotal,
      directPushHitRatio = pushRatio,
      journalWritesCoalesced = nodes.map(_.journalWritesCoalesced).sum,
      transientRetriesTotal = nodes.map(_.transientRetriesTotal).sum,
      onlineDdlEvolutionsTotal = nodes.map(_.onlineDdlEvolutionsTotal).sum,
      quotaEvictionsTotal = nodes.map(_.quotaEvictionsTotal).sum,
      partitionsDroppedTotal = nodes.map(_.partitionsDroppedTotal).sum,
      controlFramesArchivedTotal = nodes.map(_.controlFramesArchivedTotal).sum,
      sinkCommitCount = nodes.map(_.sinkCommitCount).sum,
      totalHeapUsedBytes = nodes.map(_.heapUsedBytes).sum,
      totalHeapMaxBytes = nodes.map(_.heapMaxBytes).sum,
      totalCpuCores = nodes.map(_.cpuCores).sum,
      nodes = nodes,
      captureLedgers = captureLedgers,
      tasksByPhase = phaseCounts
    )
  }
}

/**
 * Background daemon pulsing a single JVM node's metrics and heap usage to `CdcClusterTelemetryStore`.
 */
final class CdcClusterNodeReporter(
    store: CdcClusterTelemetryStore,
    val nodeId: String,
    val role: String,
    val address: String,
    activeEntitiesFn: () => Int,
    countersFn: () => CdcMetrics.NodeCounterSnapshot = () => CdcMetrics.snapshotCounters(),
    intervalMillis: Long = 2000L)
    extends AutoCloseable {

  private val logger    = org.slf4j.LoggerFactory.getLogger(classOf[CdcClusterNodeReporter])
  private val startedAt = System.currentTimeMillis()
  @volatile private var schedulerOpt: Option[ScheduledExecutorService] = None

  def reportOnce(nowMillis: Long = System.currentTimeMillis()): CdcNodeHeartbeat = {
    val rt       = Runtime.getRuntime
    val heapUsed = math.max(0L, rt.totalMemory() - rt.freeMemory())
    val heapMax  = math.max(heapUsed, rt.maxMemory())
    val cores    = math.max(1, rt.availableProcessors())
    val snap     = countersFn()
    val hb = CdcNodeHeartbeat(
      nodeId = nodeId,
      role = role,
      address = address,
      startedAt = startedAt,
      updatedAt = nowMillis,
      heapUsedBytes = heapUsed,
      heapMaxBytes = heapMax,
      cpuCores = cores,
      activeEntities = math.max(0, activeEntitiesFn()),
      rowsAppliedTotal = snap.rowsAppliedTotal,
      snapshotRowsTotal = snap.snapshotRowsTotal,
      directPushBatchesTotal = snap.directPushBatchesTotal,
      logPollBatchesTotal = snap.logPollBatchesTotal,
      journalWritesCoalesced = snap.journalWritesCoalesced,
      transientRetriesTotal = snap.transientRetriesTotal,
      onlineDdlEvolutionsTotal = snap.onlineDdlEvolutionsTotal,
      quotaEvictionsTotal = snap.quotaEvictionsTotal,
      partitionsDroppedTotal = snap.partitionsDroppedTotal,
      controlFramesArchivedTotal = snap.controlFramesArchivedTotal,
      sinkCommitCount = snap.sinkCommitCount
    )
    store.upsertHeartbeat(hb)
    hb
  }

  def start(): CdcClusterNodeReporter = synchronized {
    if (schedulerOpt.isEmpty) {
      try reportOnce()
      catch {
        case e: Throwable =>
          logger.warn("Initial cluster node heartbeat failed for nodeId={}: {}", nodeId, e.getMessage)
      }
      val exec = Executors.newSingleThreadScheduledExecutor { r =>
        val t = new Thread(r, s"cdc-node-reporter-$role")
        t.setDaemon(true)
        t
      }
      val safeInterval = math.max(500L, intervalMillis)
      exec.scheduleWithFixedDelay(
        () => {
          try {
            val now = System.currentTimeMillis()
            reportOnce(now)
            if (role == "capture") {
              store.pruneStaleNodes(now - 60000L)
            }
          } catch {
            case e: Throwable =>
              logger.debug("Cluster node heartbeat tick skipped for nodeId={}: {}", nodeId, e.getMessage)
          }
        },
        safeInterval,
        safeInterval,
        TimeUnit.MILLISECONDS
      )
      schedulerOpt = Some(exec)
    }
    this
  }

  override def close(): Unit = synchronized {
    schedulerOpt.foreach { exec =>
      exec.shutdownNow()
    }
    schedulerOpt = None
    store.removeNode(nodeId)
  }
}
