package cn.xuyinyin.magic.cdc.control

import scala.util.control.NonFatal

import cn.xuyinyin.magic.cdc.config.{CdcCaptureLedgerSummary, CdcClusterSummary, CdcNodeHeartbeat}
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.CdcMetrics

import java.lang.management.ManagementFactory
import java.sql.{Connection, SQLException}
import java.util.Locale
import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import scala.jdk.CollectionConverters._

import spray.json._
import DefaultJsonProtocol._

/**
 * Durable cluster node heartbeat & telemetry registry (`pekko_cdc_cluster_nodes_v1`) enabling
 * `pekko-cdc-capture` (`/ui`, `/api/v1/cdc-cluster`, `/api/v1/cdc-topology`, and `/metrics`)
 * to present accurate, cluster-wide Pekko Actor, JVM, and shared-log telemetry across all
 * `Capture` and `Worker` pods.
 */
final class CdcClusterTelemetryStore(
    val open: () => Connection,
    @volatile private var ddataNodesProvider: Option[Long => Vector[CdcNodeHeartbeat]] = None) {

  private val jdbc = new BootstrapJdbc(open, 2)
  import jdbc._

  /** Binds a Pekko Distributed Data (`LWWMap` CRDT) local read view so cluster telemetry avoids SQL polling. */
  def bindLiveNodesProvider(provider: Long => Vector[CdcNodeHeartbeat]): Unit =
    ddataNodesProvider = Some(provider)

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
        |  sink_commit_count          BIGINT NOT NULL,
        |  non_heap_used_bytes        BIGINT NOT NULL DEFAULT 0,
        |  live_threads               INT NOT NULL DEFAULT 0,
        |  gc_count                   BIGINT NOT NULL DEFAULT 0,
        |  gc_time_ms                 BIGINT NOT NULL DEFAULT 0,
        |  hosted_shards              INT NOT NULL DEFAULT 0,
        |  incarnation                VARCHAR(128) NOT NULL DEFAULT '',
        |  active_entities_json       LONGTEXT NULL,
        |  capture_groups_total       BIGINT NOT NULL DEFAULT 0,
        |  capture_freed_bytes        BIGINT NOT NULL DEFAULT 0,
        |  sink_p50_ms                DOUBLE NOT NULL DEFAULT 0,
        |  sink_p95_ms                DOUBLE NOT NULL DEFAULT 0,
        |  sink_p99_ms                DOUBLE NOT NULL DEFAULT 0
        |)""".stripMargin
    update(c, createSql + suffix)

    def ensureColumn(column: String, ddlType: String): Unit = {
      val rs    = c.getMetaData.getColumns(c.getCatalog, null, "pekko_cdc_cluster_nodes_v1", null)
      var found = false
      try while (rs.next()) if (Option(rs.getString("COLUMN_NAME")).exists(_.equalsIgnoreCase(column))) found = true
      finally rs.close()
      if (!found) {
        try update(c, s"ALTER TABLE pekko_cdc_cluster_nodes_v1 ADD COLUMN $column $ddlType")
        catch { case _: SQLException => () }
      }
    }

    ensureColumn("non_heap_used_bytes", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn("live_threads", "INT NOT NULL DEFAULT 0")
    ensureColumn("gc_count", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn("gc_time_ms", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn("hosted_shards", "INT NOT NULL DEFAULT 0")
    ensureColumn("incarnation", "VARCHAR(128) NOT NULL DEFAULT ''")
    ensureColumn("active_entities_json", "LONGTEXT NULL")
    ensureColumn("capture_groups_total", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn("capture_freed_bytes", "BIGINT NOT NULL DEFAULT 0")
    ensureColumn("sink_p50_ms", "DOUBLE NOT NULL DEFAULT 0")
    ensureColumn("sink_p95_ms", "DOUBLE NOT NULL DEFAULT 0")
    ensureColumn("sink_p99_ms", "DOUBLE NOT NULL DEFAULT 0")
    ()
  }

  def upsertHeartbeat(hb: CdcNodeHeartbeat): Unit = transaction { c =>
    val isH2         = c.getMetaData.getDatabaseProductName.equalsIgnoreCase("H2")
    val entitiesJson = hb.activeEntityIds.toJson.compactPrint
    val sql =
      if (isH2) {
        """MERGE INTO pekko_cdc_cluster_nodes_v1(
          |  node_id, role, address, started_at, updated_at,
          |  heap_used_bytes, heap_max_bytes, cpu_cores, active_entities,
          |  rows_applied_total, snapshot_rows_total, direct_push_batches_total, log_poll_batches_total,
          |  journal_writes_coalesced, transient_retries_total, online_ddl_evolutions, quota_evictions_total,
          |  partitions_dropped_total, control_frames_archived, sink_commit_count,
          |  non_heap_used_bytes, live_threads, gc_count, gc_time_ms, hosted_shards,
          |  incarnation, active_entities_json, capture_groups_total, capture_freed_bytes,
          |  sink_p50_ms, sink_p95_ms, sink_p99_ms
          |) KEY(node_id) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin
      } else {
        """INSERT INTO pekko_cdc_cluster_nodes_v1(
          |  node_id, role, address, started_at, updated_at,
          |  heap_used_bytes, heap_max_bytes, cpu_cores, active_entities,
          |  rows_applied_total, snapshot_rows_total, direct_push_batches_total, log_poll_batches_total,
          |  journal_writes_coalesced, transient_retries_total, online_ddl_evolutions, quota_evictions_total,
          |  partitions_dropped_total, control_frames_archived, sink_commit_count,
          |  non_heap_used_bytes, live_threads, gc_count, gc_time_ms, hosted_shards,
          |  incarnation, active_entities_json, capture_groups_total, capture_freed_bytes,
          |  sink_p50_ms, sink_p95_ms, sink_p99_ms
          |) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
          |  sink_commit_count         = VALUES(sink_commit_count),
          |  non_heap_used_bytes       = VALUES(non_heap_used_bytes),
          |  live_threads              = VALUES(live_threads),
          |  gc_count                  = VALUES(gc_count),
          |  gc_time_ms                = VALUES(gc_time_ms),
          |  hosted_shards             = VALUES(hosted_shards),
          |  incarnation               = VALUES(incarnation),
          |  active_entities_json      = VALUES(active_entities_json),
          |  capture_groups_total      = VALUES(capture_groups_total),
          |  capture_freed_bytes       = VALUES(capture_freed_bytes),
          |  sink_p50_ms               = VALUES(sink_p50_ms),
          |  sink_p95_ms               = VALUES(sink_p95_ms),
          |  sink_p99_ms               = VALUES(sink_p99_ms)""".stripMargin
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
      hb.sinkCommitCount,
      hb.nonHeapUsedBytes,
      hb.liveThreads,
      hb.gcCount,
      hb.gcTimeMs,
      hb.hostedShards,
      Option(hb.incarnation).getOrElse(""),
      entitiesJson,
      hb.captureGroupsAppendedTotal,
      hb.captureGcFreedBytesTotal,
      hb.sinkP50Ms,
      hb.sinkP95Ms,
      hb.sinkP99Ms
    )
    ()
  }

  def removeNode(nodeId: String): Unit =
    try {
      transaction { c =>
        update(c, "DELETE FROM pekko_cdc_cluster_nodes_v1 WHERE node_id = ?", nodeId)
        ()
      }
    } catch {
      case NonFatal(_) => ()
    }

  def pruneStaleNodes(cutoffMillis: Long): Int = transaction { c =>
    update(c, "DELETE FROM pekko_cdc_cluster_nodes_v1 WHERE updated_at < ?", cutoffMillis)
  }

  private def decodeNodeRow(r: Map[String, String]): CdcNodeHeartbeat = {
    val entityIds = Option(r.getOrElse("active_entities_json", null))
      .map(_.trim)
      .filter(_.startsWith("["))
      .flatMap(raw => scala.util.Try(raw.parseJson.convertTo[Vector[String]]).toOption)
      .getOrElse(Vector.empty)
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
      sinkCommitCount = r("sink_commit_count").toLong,
      nonHeapUsedBytes = r.get("non_heap_used_bytes").flatMap(v => scala.util.Try(v.toLong).toOption).getOrElse(0L),
      liveThreads = r.get("live_threads").flatMap(v => scala.util.Try(v.toInt).toOption).getOrElse(0),
      gcCount = r.get("gc_count").flatMap(v => scala.util.Try(v.toLong).toOption).getOrElse(0L),
      gcTimeMs = r.get("gc_time_ms").flatMap(v => scala.util.Try(v.toLong).toOption).getOrElse(0L),
      hostedShards = r.get("hosted_shards").flatMap(v => scala.util.Try(v.toInt).toOption).getOrElse(0),
      incarnation = Option(r.getOrElse("incarnation", "")).getOrElse(""),
      activeEntityIds = entityIds,
      captureGroupsAppendedTotal =
        r.get("capture_groups_total").flatMap(v => scala.util.Try(v.toLong).toOption).getOrElse(0L),
      captureGcFreedBytesTotal =
        r.get("capture_freed_bytes").flatMap(v => scala.util.Try(v.toLong).toOption).getOrElse(0L),
      sinkP50Ms = r.get("sink_p50_ms").flatMap(v => scala.util.Try(v.toDouble).toOption).getOrElse(0.0),
      sinkP95Ms = r.get("sink_p95_ms").flatMap(v => scala.util.Try(v.toDouble).toOption).getOrElse(0.0),
      sinkP99Ms = r.get("sink_p99_ms").flatMap(v => scala.util.Try(v.toDouble).toOption).getOrElse(0.0)
    )
  }

  def listActiveNodes(nowMillis: Long, activeWindowMillis: Long = 15000L): Vector[CdcNodeHeartbeat] =
    ddataNodesProvider.map(_(nowMillis)).filter(_.nonEmpty).getOrElse {
      connection { c =>
        val minUpdated = nowMillis - math.max(1000L, activeWindowMillis)
        query(
          c,
          "SELECT * FROM pekko_cdc_cluster_nodes_v1 WHERE updated_at >= ? ORDER BY role ASC, node_id ASC",
          minUpdated).map(decodeNodeRow)
      }
    }

  def aggregate(
      nowMillis: Long,
      captureMaxBytes: Map[String, Long] = Map.empty,
      phaseCounts: Map[String, Long] = Map.empty,
      activeWindowMillis: Long = 7500L): CdcClusterSummary = connection { c =>
    val ddataNodes = ddataNodesProvider.map(_(nowMillis)).getOrElse(Vector.empty)
    val nodes =
      if (ddataNodes.nonEmpty) ddataNodes
      else {
        val minUpdated = nowMillis - math.max(1000L, activeWindowMillis)
        query(
          c,
          "SELECT * FROM pekko_cdc_cluster_nodes_v1 WHERE updated_at >= ? ORDER BY role ASC, node_id ASC",
          minUpdated).map(decodeNodeRow)
      }

    val ownersByCapture: Map[String, (String, String, Long, String)] =
      try {
        query(c, "SELECT capture_id, owner_attempt, state, owner_epoch, incarnation FROM pekko_cdc_capture_owner_v1")
          .map(r =>
            r("capture_id") -> ((
              r("owner_attempt"),
              r("state"),
              r("owner_epoch").toLong,
              Option(r.getOrElse("incarnation", "")).getOrElse(""))))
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

    val ackCheckpointsByCapture: Map[String, Long] =
      try {
        query(c, "SELECT capture_id, checkpoint_seq FROM pekko_capture_ack_checkpoints_v1")
          .map(r => r("capture_id") -> r("checkpoint_seq").toLong)
          .toMap
      } catch {
        case _: SQLException => Map.empty
      }

    val openSubsByCapture: Map[String, Int] =
      try {
        query(
          c,
          "SELECT capture_id, COUNT(*) AS cnt FROM pekko_capture_subscriptions WHERE status <> 'STOPPED' GROUP BY capture_id")
          .map(r => r("capture_id") -> r("cnt").toInt)
          .toMap
      } catch {
        case _: SQLException => Map.empty
      }

    val consumerFloors: Map[String, Long] =
      try {
        query(
          c,
          "SELECT subscription_id, MAX(journal_floor) AS jf FROM pekko_capture_consumers_v1 GROUP BY subscription_id")
          .map(r => r("subscription_id") -> r("jf").toLong)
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
        ownerEpoch = ownerOpt.map(_._3),
        incarnation = ownerOpt.map(_._4).filter(_.nonEmpty),
        ackCheckpointSeq = ackCheckpointsByCapture.getOrElse(cid, 0L),
        activeSubscriptions = openSubsByCapture.getOrElse(cid, 0)
      )
    }

    val activeIncarnations = captureLedgers.flatMap(_.incarnation).toSet
    val adjustedNodes = nodes.map { n =>
      if (n.role == "capture" && activeIncarnations.nonEmpty && n.incarnation.nonEmpty) {
        n.copy(activeEntities = if (activeIncarnations.contains(n.incarnation)) 1 else 0)
      } else n
    }

    val captureNodes = adjustedNodes.filter(_.role == "capture")
    val workerNodes  = adjustedNodes.filter(_.role == "worker")
    val pushTotal    = adjustedNodes.map(_.directPushBatchesTotal).sum
    val pollTotal    = adjustedNodes.map(_.logPollBatchesTotal).sum
    val batchTotal   = pushTotal + pollTotal
    val pushRatio =
      if (batchTotal > 0L)
        BigDecimal(pushTotal.toDouble / batchTotal.toDouble).setScale(4, BigDecimal.RoundingMode.HALF_UP)
      else BigDecimal(0)

    val committingWorkers = workerNodes.filter(_.sinkCommitCount > 0L)
    val p50               = if (committingWorkers.nonEmpty) committingWorkers.map(_.sinkP50Ms).max else 0.0
    val p95               = if (committingWorkers.nonEmpty) committingWorkers.map(_.sinkP95Ms).max else 0.0
    val p99               = if (committingWorkers.nonEmpty) committingWorkers.map(_.sinkP99Ms).max else 0.0

    CdcClusterSummary(
      observedAt = nowMillis,
      captureMastersActive = captureNodes.size,
      workerNodesActive = workerNodes.size,
      workerActiveEntities = workerNodes.map(_.activeEntities).sum,
      rowsAppliedTotal = adjustedNodes.map(_.rowsAppliedTotal).sum,
      snapshotRowsTotal = adjustedNodes.map(_.snapshotRowsTotal).sum,
      directPushBatchesTotal = pushTotal,
      logPollBatchesTotal = pollTotal,
      directPushHitRatio = pushRatio,
      journalWritesCoalesced = adjustedNodes.map(_.journalWritesCoalesced).sum,
      transientRetriesTotal = adjustedNodes.map(_.transientRetriesTotal).sum,
      onlineDdlEvolutionsTotal = adjustedNodes.map(_.onlineDdlEvolutionsTotal).sum,
      quotaEvictionsTotal = adjustedNodes.map(_.quotaEvictionsTotal).sum,
      partitionsDroppedTotal = adjustedNodes.map(_.partitionsDroppedTotal).sum,
      controlFramesArchivedTotal = adjustedNodes.map(_.controlFramesArchivedTotal).sum,
      sinkCommitCount = adjustedNodes.map(_.sinkCommitCount).sum,
      totalHeapUsedBytes = adjustedNodes.map(_.heapUsedBytes).sum,
      totalHeapMaxBytes = adjustedNodes.map(_.heapMaxBytes).sum,
      totalCpuCores = adjustedNodes.map(_.cpuCores).sum,
      nodes = adjustedNodes,
      captureLedgers = captureLedgers,
      tasksByPhase = phaseCounts,
      captureGroupsAppendedTotal = adjustedNodes.map(_.captureGroupsAppendedTotal).sum,
      captureGcFreedBytesTotal = adjustedNodes.map(_.captureGcFreedBytesTotal).sum,
      sinkP50Ms = p50,
      sinkP95Ms = p95,
      sinkP99Ms = p99,
      consumerFloors = consumerFloors
    )
  }
}

/**
 * Background daemon pulsing a single JVM node's Pekko, JVM, GC, and CDC counters to `CdcClusterTelemetryStore`.
 */
final class CdcClusterNodeReporter(
    store: CdcClusterTelemetryStore,
    val nodeId: String,
    val role: String,
    val address: String,
    activeEntitiesFn: () => Int,
    countersFn: () => CdcMetrics.NodeCounterSnapshot = () => CdcMetrics.snapshotCounters(),
    intervalMillis: Long = 2000L,
    hostedShardsFn: () => Int = () => 0,
    activeEntityIdsFn: () => Vector[String] = () => Vector.empty,
    incarnationFn: () => String = () => "")
    extends AutoCloseable {

  private val logger    = org.slf4j.LoggerFactory.getLogger(classOf[CdcClusterNodeReporter])
  private val startedAt = System.currentTimeMillis()
  @volatile private var schedulerOpt: Option[ScheduledExecutorService] = None

  def reportOnce(nowMillis: Long = System.currentTimeMillis()): CdcNodeHeartbeat = {
    val rt       = Runtime.getRuntime
    val heapUsed = math.max(0L, rt.totalMemory() - rt.freeMemory())
    val heapMax  = math.max(heapUsed, rt.maxMemory())
    val cores    = math.max(1, rt.availableProcessors())
    val nonHeap =
      scala.util.Try(math.max(0L, ManagementFactory.getMemoryMXBean.getNonHeapMemoryUsage.getUsed)).getOrElse(0L)
    val threads  = scala.util.Try(math.max(1, ManagementFactory.getThreadMXBean.getThreadCount)).getOrElse(1)
    val gcBeans  = scala.util.Try(ManagementFactory.getGarbageCollectorMXBeans.asScala.toVector).getOrElse(Vector.empty)
    val gcCount  = gcBeans.map(b => math.max(0L, b.getCollectionCount)).sum
    val gcTimeMs = gcBeans.map(b => math.max(0L, b.getCollectionTime)).sum
    val snap     = countersFn()
    val ids      = scala.util.Try(activeEntityIdsFn().take(256)).getOrElse(Vector.empty)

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
      sinkCommitCount = snap.sinkCommitCount,
      nonHeapUsedBytes = nonHeap,
      liveThreads = threads,
      gcCount = gcCount,
      gcTimeMs = gcTimeMs,
      hostedShards = math.max(0, scala.util.Try(hostedShardsFn()).getOrElse(0)),
      incarnation = scala.util.Try(incarnationFn()).getOrElse(""),
      activeEntityIds = ids,
      captureGroupsAppendedTotal = snap.captureGroupsAppendedTotal,
      captureGcFreedBytesTotal = snap.captureGcFreedBytesTotal,
      sinkP50Ms = snap.sinkP50Ms,
      sinkP95Ms = snap.sinkP95Ms,
      sinkP99Ms = snap.sinkP99Ms
    )
    store.upsertHeartbeat(hb)
    hb
  }

  def start(): CdcClusterNodeReporter = synchronized {
    if (schedulerOpt.isEmpty) {
      try reportOnce()
      catch {
        case NonFatal(e) =>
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
            case NonFatal(e) =>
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
