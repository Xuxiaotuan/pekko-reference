package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.capture.gc.{CaptureLogPhysicalReclaimer, PhysicalReclaimPolicy}
import cn.xuyinyin.magic.cdc.capture.mysql.SharedCaptureStartupSupport
import cn.xuyinyin.magic.cdc.capture.runtime.CdcCaptureRuntime.Entry
import cn.xuyinyin.magic.cdc.cluster.CaptureLease
import cn.xuyinyin.magic.cdc.config.CdcCaptureSettings
import cn.xuyinyin.magic.cdc.model.CdcMetrics
import cn.xuyinyin.magic.cdc.sharedlog.ack.GcOwnerContext
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureSubscription, MySQLCaptureStore}

import org.slf4j.LoggerFactory

import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import scala.util.control.NonFatal

/**
 * Owns per-domain three-tier shared-log (`L`) garbage collection and slow-table quota circuit breaking:
 *   1. ACK checkpoint anchor folding (`checkpointAndReclaimHistoricalAcks`).
 *   2. Ahead-of-write partition pre-splitting & `O(1)` `DROP PARTITION` (`maintainPartitions`).
 *   3. Intra-partition consumed group reclaim + periodic InnoDB physical tablespace compaction.
 */
final private[runtime] class CaptureGarbageCollector(
    openState: CdcCaptureSettings => Connection,
    openControl: CdcCaptureSettings => Connection,
    publishSubscription: (Entry, CaptureSubscription) => Unit,
    onSubscriptionPaused: (String, String) => Unit = (_, _) => ()) {

  private val logger                = LoggerFactory.getLogger(getClass)
  private val lastPhysicalReclaimAt = new ConcurrentHashMap[String, Long]()

  def runStartupGarbageCollection(
      config: CdcCaptureSettings,
      store: MySQLCaptureStore,
      lease: CaptureLease): Unit =
    try {
      val dResolver       = SharedCaptureStartupSupport.durableOffsetResolver(config.sdkState, config.id)
      val ownerCtx        = GcOwnerContext.fromLease(lease)
      var totalAckDeleted = 0
      var totalAckFreed   = 0L
      var ackRound        = 0
      var moreAcks        = true
      var ackBlocked      = false
      var ackBlockReason  = Option.empty[String]
      while (moreAcks && ackRound < 25) {
        val ackRes =
          store.checkpointAndReclaimHistoricalAcksChecked(
            retainRecentAcks = 256,
            maxDeleteRows = 10000,
            resolveDurableOffset = Some(dResolver),
            ownerContext = ownerCtx)
        if (ackRes.blocked) {
          ackBlocked = true
          ackBlockReason = ackRes.blockReason
          moreAcks = false
        } else {
          totalAckDeleted += ackRes.deletedRows
          totalAckFreed += ackRes.freedBytes
          ackRound += 1
          moreAcks = ackRes.deletedRows >= 5000
        }
      }

      val partFreedBytes =
        if (ackBlocked) {
          logger.warn(
            "CDC capture startup partition maintenance skipped because ACK GC is blocked capture={} reason={}",
            config.id,
            ackBlockReason.getOrElse("unknown"))
          0L
        } else {
          val partRes = store.maintainPartitions()
          if (partRes.preSplitAdded.nonEmpty || partRes.droppedPartitions.nonEmpty) {
            CdcMetrics.recordPartitionMaintenance(partRes.droppedPartitions.size, partRes.archivedControlRows)
            logger.info(
              "CDC capture startup partition maintenance capture={} preSplit={} dropped={} archivedControls={} freedBytes={}",
              config.id,
              partRes.preSplitAdded.mkString(","),
              partRes.droppedPartitions.mkString(","),
              Int.box(partRes.archivedControlRows),
              Long.box(partRes.freedBytes))
          }
          partRes.freedBytes
        }

      val (deleted, freed, remaining) = store.reclaimConsumedGroups(maxDeleteRows = 20000)
      if (deleted > 0 || totalAckDeleted > 0) {
        logger.info(
          "CDC capture startup GC reclaimed capture={} deletedGroups={} deletedAcks={} freedBytes={} remainingUsedBytes={}",
          config.id,
          Int.box(deleted),
          Int.box(totalAckDeleted),
          Long.box(freed + totalAckFreed + partFreedBytes),
          Long.box(remaining))
      }
    } catch {
      case NonFatal(error) => logger.warn("CDC capture startup GC skipped capture={}", config.id, error)
    }

  def runDomainCycle(entry: Entry): Unit = {
    enforcePerTableQuota(entry)
    entry.reader.withGcTransaction {
      reclaimConsumedAndHistoricalLogs(entry)
    }
    maybeReclaimPhysicalTablespace(entry)
  }

  private def enforcePerTableQuota(entry: Entry): Unit =
    try {
      val offenders = entry.store.overQuotaSubscriptions(entry.config.perTableMaxLogBytes)
      offenders.foreach { case (subId, tbl, backlogBytes) =>
        logger.error(
          "CDC slow-table circuit breaker triggered capture={} subscription={} table={} backlogBytes={} quotaBytes={}; stopping single subscription to protect cluster",
          entry.config.id,
          subId,
          tbl,
          Long.box(backlogBytes),
          Long.box(entry.config.perTableMaxLogBytes))
        try {
          entry.reader.unsubscribe(subId)
          CdcMetrics.recordQuotaEviction()
          entry.store.subscription(subId).foreach(publishSubscription(entry, _))

          val ctrl = openControl(entry.config)
          try {
            val now = System.currentTimeMillis()
            val detail =
              s"SUBSCRIPTION_LOG_QUOTA_EXCEEDED: table=$tbl unconsumed backlog=${backlogBytes / 1048576}MiB exceeded quota=${entry.config.perTableMaxLogBytes / 1048576}MiB"
            val quotaPauseSql =
              """UPDATE pekko_cdc_tasks_v1
                |SET phase = 'PAUSED',
                |    runtime_health = 'PAUSED',
                |    failure_code = 'subscription_log_quota_exceeded',
                |    failure_detail = ?,
                |    observed_at = ?,
                |    schedulable = FALSE
                |WHERE task_id = ?""".stripMargin
            val q = ctrl.prepareStatement(quotaPauseSql)
            try {
              q.setString(1, detail)
              q.setLong(2, now)
              q.setString(3, subId)
              q.executeUpdate()
            } finally q.close()
            try onSubscriptionPaused(subId, detail)
            catch { case NonFatal(_) => () } // swallowed: pause notification; the subscription row is already written by the statement above
          } finally ctrl.close()
        } catch {
          case NonFatal(err) =>
            logger.warn(
              "CDC slow-table circuit breaker deferred capture={} subscription={} reason={}",
              entry.config.id,
              subId,
              err.getMessage)
        }
      }
    } catch {
      case NonFatal(err) =>
        logger.warn("CDC over-quota check skipped capture={} reason={}", entry.config.id, err.getMessage)
    }

  private def reclaimConsumedAndHistoricalLogs(entry: Entry): Unit = {
    val dResolver = SharedCaptureStartupSupport.durableOffsetResolver(entry.config.sdkState, entry.config.id)
    val ackRes =
      entry.store.checkpointAndReclaimHistoricalAcksChecked(
        retainRecentAcks = 256,
        maxDeleteRows = 10000,
        resolveDurableOffset = Some(dResolver),
        ownerContext = GcOwnerContext.fromLease(entry.lease))
    val ackDeleted = ackRes.deletedRows
    val ackFreed   = ackRes.freedBytes

    val partResOpt =
      if (ackRes.blocked) {
        logger.warn(
          "CDC capture partition maintenance skipped because ACK GC is blocked capture={} reason={}",
          entry.config.id,
          ackRes.blockReason.getOrElse("unknown"))
        None
      } else {
        val partRes = entry.store.maintainPartitions()
        if (partRes.preSplitAdded.nonEmpty || partRes.droppedPartitions.nonEmpty) {
          CdcMetrics.recordPartitionMaintenance(partRes.droppedPartitions.size, partRes.archivedControlRows)
          logger.info(
            "CDC capture partition maintenance capture={} preSplit={} dropped={} archivedControls={} freedBytes={}",
            entry.config.id,
            partRes.preSplitAdded.mkString(","),
            partRes.droppedPartitions.mkString(","),
            Int.box(partRes.archivedControlRows),
            Long.box(partRes.freedBytes))
        }
        Some(partRes)
      }

    var totalDeleted = 0
    var totalFreed   = 0L
    var remaining    = 0L
    var round        = 0
    var more         = true
    while (more && round < 4) {
      val (deleted, freed, used) = entry.store.reclaimConsumedGroups(maxDeleteRows = 5000)
      totalDeleted += deleted
      totalFreed += freed
      remaining = used
      round += 1
      more = deleted >= 5000
    }

    entry.store.flushPrimaryWalWatermarks()
    val walReclaimed = entry.store.reclaimPrimaryWalSegments()
    if (walReclaimed > 0L) {
      logger.info(
        "CDC capture primary WAL GC reclaimed capture={} reclaimedFrames={}",
        entry.config.id,
        Long.box(walReclaimed))
    }

    val totalCycleFreed = partResOpt.map(_.freedBytes).getOrElse(0L) + ackFreed + totalFreed
    CdcMetrics.updateCaptureLogUsage(entry.config.id, remaining, entry.config.maxLogBytes, totalCycleFreed)
    if (totalDeleted > 0 || ackDeleted > 0) {
      logger.info(
        "CDC capture intra-window GC reclaimed capture={} deletedGroups={} deletedAcks={} freedBytes={} remainingUsedBytes={}",
        entry.config.id,
        Int.box(totalDeleted),
        Int.box(ackDeleted),
        Long.box(totalFreed + ackFreed),
        Long.box(remaining))
    }
  }

  private def maybeReclaimPhysicalTablespace(entry: Entry): Unit = {
    val now      = System.currentTimeMillis()
    val lastPhys = Option(lastPhysicalReclaimAt.get(entry.config.id)).getOrElse(0L)
    if (now - lastPhys >= 10L * 60L * 1000L) {
      lastPhysicalReclaimAt.put(entry.config.id, now)
      try {
        val reclaimer = new CaptureLogPhysicalReclaimer(
          () => openState(entry.config),
          entry.config.id,
          PhysicalReclaimPolicy(minReclaimedBytes = 0L, minFreeBytes = 32L * 1024 * 1024, minFragmentationRatio = 0.25))
        reclaimer.initialize()
        val res = reclaimer.reclaim(now)
        if (res.status != "SKIPPED") {
          logger.info(
            "CDC capture physical tablespace reclaim capture={} status={} reason={} beforeFree={} afterFree={}",
            entry.config.id,
            res.status,
            res.reason,
            Long.box(res.beforeMetrics.freeBytes),
            Long.box(res.afterMetrics.freeBytes))
        }
      } catch {
        case NonFatal(error) =>
          logger.warn("CDC capture physical reclaim deferred capture={} reason={}", entry.config.id, error.getMessage)
      }
    }
  }
}
