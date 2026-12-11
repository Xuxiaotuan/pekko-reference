package cn.xuyinyin.magic.cdc.telemetry

import java.sql.Connection
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.util.Try
import scala.util.control.NonFatal

/**
 * Meta Wormhole-inspired inline `Heartbeat Datamarker` (`P6`: USENIX NSDI '15).
 *
 * Traditional CDC monitors compute lag from the timestamp of the last business-table mutation;
 * when a low-traffic OLTP instance has 0 user writes for hours overnight, operators cannot
 * distinguish *"source database is legitimately quiet"* from *"capture/replication pipeline is hung"*.
 *
 * Every active `CaptureDomainActor` periodically inserts an immutable `HEARTBEAT` marker row
 * carrying `sourceEpochMs` into `pekko_capture_control`. As the marker flows through physical
 * MySQL Binlog / PostgreSQL WAL into the capture callback, `CdcMetrics.recordFreshnessWatermark`
 * exports `cdc_replication_freshness_lag_ms{capture_id="..."}` — proving sub-second physical
 * replication freshness with zero business-table writes and zero wakeups of passivated `TableActor`s.
 */
object WormholeHeartbeatDatamarker {

  val Action: String       = "HEARTBEAT"
  val ControlTable: String = "pekko_capture_control"

  private val lastPulseAtByCapture = new ConcurrentHashMap[String, AtomicLong]()

  def encodeOperationId(captureId: String, epochMs: Long): String =
    s"hb:$captureId:$epochMs"

  /** Validates and extracts `(captureId, sourceEpochMs)` from a captured `HEARTBEAT` control row. */
  def decodeEpochMs(operationId: String, tableName: String, generation: String): Option[(String, Long)] =
    if (tableName != ControlTable || !operationId.startsWith("hb:")) None
    else {
      val suffix = operationId.stripPrefix("hb:")
      val sepIdx = suffix.lastIndexOf(':')
      if (sepIdx <= 0) None
      else {
        val cid   = suffix.substring(0, sepIdx)
        val tsStr = suffix.substring(sepIdx + 1)
        if (tsStr != generation) None
        else Try(tsStr.toLong).toOption.filter(_ > 0L).map(ts => cid -> ts)
      }
    }

  /** Inserts an immutable idempotent `HEARTBEAT` datamarker into `pekko_capture_control`. */
  def pulseSourceHeartbeat(
      openSource: () => Connection,
      captureId: String,
      epochMs: Long = System.currentTimeMillis()): Long = {
    require(captureId != null && captureId.nonEmpty, "captureId must be non-empty")
    val opId = encodeOperationId(captureId, epochMs)
    val conn = openSource()
    try {
      val prod = Option(conn.getMetaData.getDatabaseProductName).getOrElse("").toLowerCase(Locale.ROOT)
      val sql =
        if (prod.contains("postgresql"))
          "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON CONFLICT (operation_id) DO NOTHING"
        else if (prod.contains("h2"))
          "MERGE INTO pekko_capture_control KEY(operation_id) VALUES(?, ?, ?, ?)"
        else
          "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON DUPLICATE KEY UPDATE operation_id = operation_id"
      val ps = conn.prepareStatement(sql)
      try {
        ps.setString(1, opId)
        ps.setString(2, Action)
        ps.setString(3, ControlTable)
        ps.setString(4, epochMs.toString)
        ps.executeUpdate()
      } finally ps.close()
      if (!conn.getAutoCommit) conn.commit()
      epochMs
    } finally {
      try conn.close()
      catch { case NonFatal(_) => () } // swallowed: closing the heartbeat connection in a finally; the epoch was already returned
    }
  }

  /** Throttled helper invoked from `CdcCaptureRuntime.tickDomainHeartbeatAsync` every `intervalMs` (default `5s`). */
  def pulseIfDue(
      captureId: String,
      openSource: () => Connection,
      intervalMs: Long = 5000L,
      nowMs: Long = System.currentTimeMillis()): Option[Long] = {
    val slot = lastPulseAtByCapture.computeIfAbsent(captureId, _ => new AtomicLong(0L))
    val prev = slot.get()
    if ((nowMs - prev) >= intervalMs && slot.compareAndSet(prev, nowMs)) {
      try Some(pulseSourceHeartbeat(openSource, captureId, nowMs))
      catch { case NonFatal(_) => None }
    } else None
  }
}
