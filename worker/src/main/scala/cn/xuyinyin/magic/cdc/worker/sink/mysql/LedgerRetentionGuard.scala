package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.model.CdcMetrics

import org.slf4j.LoggerFactory

import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * Drives group-ledger retention, and makes a *refused* retention pass impossible to mistake for an empty queue.
 *
 * Why this is not just housekeeping: the ledger's primary key is a random SHA-256 digest, so every inserted row
 * lands on a different B+tree leaf page. Measured on the same table with the same 277 rows — only the key
 * distribution different — sequential keys cost `12 ms` and random digest keys cost `205 ms` (`17x`). Once the
 * table stops fitting in what the instance can keep readable, that difference turns into one disk read per row.
 *
 * A deployment had `ledger-retention-minutes = 60` configured alongside a `BEFORE DELETE` trigger raising
 * `SQLSTATE 45000 'ledger immutable'`. The apply engine wrapped every pass in `NonFatal => ()`, so 730,405 rows
 * with 100% past retention looked exactly like a healthy empty ledger.
 *
 * Invariants kept here:
 *   - at most one pass per target database at a time, and at most one pass per [[TrimIntervalMs]];
 *   - a pass is bounded work (see [[GroupLedgerStore.trimExpiredGroupLedger]]), never an unbounded delete;
 *   - the "blocked" WARN is emitted on state *transition* only, so a permanently blocked ledger logs once.
 */
private[cdc] object LedgerRetentionGuard {

  private val logger = LoggerFactory.getLogger(getClass)

  /** Minimum spacing between passes per target database. */
  private val TrimIntervalMs = 60000L

  private val lastTrimAt   = new ConcurrentHashMap[String, java.lang.Long]()
  private val trimInFlight = ConcurrentHashMap.newKeySet[String]()
  private val indexReady   = ConcurrentHashMap.newKeySet[String]()
  private val lastBlocked  = new ConcurrentHashMap[String, java.lang.Boolean]()

  def clear(): Unit = {
    lastTrimAt.clear()
    trimInFlight.clear()
    indexReady.clear()
    lastBlocked.clear()
  }

  /**
   * Schedules one retention pass if the interval has elapsed and none is running for this target.
   *
   * `open` and `close` are supplied by the caller so this object never owns connection policy — the apply engine
   * already has a tracker that fails closed when a close is unconfirmed.
   */
  def maybeTrimAsync(config: MySQLCdcApplyConfig, open: MySQLCdcApplyConfig => Connection)(
      implicit ec: ExecutionContext): Unit =
    if (config.ledgerRetentionMinutes > 0) {
      val dbKey = s"${config.host}:${config.port}/${config.database}"
      val now   = System.currentTimeMillis()
      val prev  = lastTrimAt.get(dbKey)
      if ((prev == null || (now - prev.longValue()) >= TrimIntervalMs) && trimInFlight.add(dbKey)) {
        lastTrimAt.put(dbKey, java.lang.Long.valueOf(now))
        Future(scala.concurrent.blocking {
          var trimConn: Connection = null
          try {
            trimConn = open(config)
            trimConn.setAutoCommit(true)
            val outcome = GroupLedgerStore.trimExpiredGroupLedger(
              trimConn,
              config.ledgerRetentionMinutes,
              indexReady.contains(dbKey))
            CdcMetrics.recordLedgerTrim(outcome.deleted, outcome.blockedReason.isDefined)
            if (outcome.indexReady) indexReady.add(dbKey)
            report(dbKey, config.ledgerRetentionMinutes, outcome, trimConn)
          } catch {
            case NonFatal(error) =>
              CdcMetrics.recordLedgerTrim(0L, failed = true)
              report(
                dbKey,
                config.ledgerRetentionMinutes,
                GroupLedgerStore.LedgerTrimOutcome(indexReady = false, deleted = 0L, Some(error.toString), failed = true),
                null)
          } finally {
            trimInFlight.remove(dbKey)
            closeQuietly(trimConn)
          }
        })(ec)
        ()
      }
    }

  private def report(
      dbKey: String,
      retentionMinutes: Int,
      outcome: GroupLedgerStore.LedgerTrimOutcome,
      trimConn: Connection): Unit = {
    val blocked    = outcome.blockedReason
    val wasBlocked = lastBlocked.get(dbKey)
    if (blocked.isDefined && !java.lang.Boolean.TRUE.equals(wasBlocked)) {
      lastBlocked.put(dbKey, java.lang.Boolean.TRUE)
      logger.warn(
        "CDC group ledger retention is not working: target={} retentionMinutes={} error={}. " +
          "The ledger is growing without bound, and because its primary key is a random digest every insert " +
          "eventually costs a random B+tree page touch. Drop the DELETE-blocking trigger or set " +
          "ledger-retention-minutes=0 deliberately.",
        dbKey,
        Int.box(retentionMinutes),
        blocked.getOrElse(""))
    } else if (blocked.isEmpty && java.lang.Boolean.TRUE.equals(wasBlocked)) {
      lastBlocked.remove(dbKey)
      logger.info(
        "CDC group ledger retention recovered target={} deletedRows={}",
        dbKey,
        Long.box(outcome.deleted))
    }
    if (trimConn != null) {
      GroupLedgerStore
        .ledgerGrowth(trimConn, retentionMinutes)
        .foreach(g => CdcMetrics.recordLedgerGrowth(g.rowCount, g.overdueRows, g.oldestAgeSeconds))
    }
  }

  private def closeQuietly(connection: Connection): Unit =
    if (connection != null) {
      try connection.close()
      catch { case NonFatal(_) => () } // swallowed: closing the retention connection; failures here are already reported as a failed trim pass
    }
}
