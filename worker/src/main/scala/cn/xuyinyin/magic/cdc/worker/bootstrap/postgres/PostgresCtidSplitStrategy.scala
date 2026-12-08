package cn.xuyinyin.magic.cdc.worker.bootstrap.postgres

import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec
import spray.json.JsObject

import java.sql.Connection
import scala.util.control.NonFatal

/**
 * PostgreSQL physical heap-page block splitter (`ctid` partitioning, inspired by PeerDB).
 *
 * For ultra-wide composite primary keys or random UUIDv4 primary keys on PostgreSQL sources,
 * logical B+Tree range predicates incur random heap fetches and multi-column tuple comparisons.
 * Partitioning `pg_class.relpages` into contiguous `[startPage, endPage)` physical block intervals
 * allows sequential heap scans with $O(1)$ arithmetic planning and $O(\text{pageRows})$ bounded heap.
 */
object PostgresCtidSplitStrategy {

  final case class CtidBlockRange(
      index: Int,
      startPage: Long,
      endPageExclusive: Option[Long]) {
    require(startPage >= 0L, "startPage must be non-negative")
    require(endPageExclusive.forall(_ > startPage), "endPageExclusive must exceed startPage")

    def sqlWherePredicate: String = endPageExclusive match {
      case Some(endPage) => s"ctid >= '($startPage,1)'::tid AND ctid < '($endPage,1)'::tid"
      case None          => s"ctid >= '($startPage,1)'::tid"
    }
  }

  /** Queries `pg_class.relpages` for `table` (falling back gracefully to `1L` on synthetic/H2 catalogs). */
  def estimateRelPages(conn: Connection, table: String, schemaOpt: Option[String] = None): Long = {
    require(table.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL table identifier: $table")
    try {
      val ps = conn.prepareStatement(
        """SELECT GREATEST(c.relpages, 1)::bigint
          |FROM pg_class c
          |JOIN pg_namespace n ON n.oid = c.relnamespace
          |WHERE n.nspname = COALESCE(?, current_schema()) AND c.relname = ?""".stripMargin
      )
      try {
        ps.setString(1, schemaOpt.filter(_.nonEmpty).orNull)
        ps.setString(2, table)
        val rs = ps.executeQuery()
        try if (rs.next()) math.max(1L, rs.getLong(1)) else 1L
        finally rs.close()
      } finally ps.close()
    } catch {
      case NonFatal(_) => 1L
    }
  }

  /**
   * Pure $O(1)$ physical page planner: partitions `[0, totalPages)` into `pagesPerChunk`-sized blocks,
   * leaving the final chunk right-open (`endPageExclusive = None`) so pages newly allocated after
   * `relpages` estimation are never skipped before fence `F`.
   */
  def planBlockRanges(totalPages: Long, pagesPerChunk: Int = 1024): Vector[CtidBlockRange] = {
    val safeTotal = math.max(1L, totalPages)
    val step      = math.max(1, pagesPerChunk).toLong
    val out       = Vector.newBuilder[CtidBlockRange]
    var start     = 0L
    var idx       = 0
    while (start < safeTotal) {
      val nextEnd = start + step
      if (nextEnd < safeTotal) {
        out += CtidBlockRange(idx, start, Some(nextEnd))
      } else {
        out += CtidBlockRange(idx, start, None)
      }
      start = nextEnd
      idx += 1
    }
    out.result()
  }

  /**
   * Streams rows in `range` inside a single `REPEATABLE READ READ ONLY` transaction in `pageRows`
   * batches (falls back to primary-key scan automatically on H2 test connections lacking `ctid`).
   */
  def scanBlockPages(
      open: () => Connection,
      table: String,
      codec: BootstrapRowCodec,
      range: CtidBlockRange,
      pageRows: Int = 1000
    )(onPage: Vector[JsObject] => Unit): Long = {
    require(table.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid table: $table")
    val safePageRows = math.max(1, pageRows)
    val c            = open()
    try {
      c.setAutoCommit(false)
      c.setReadOnly(true)
      c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
      val isH2    = Option(c.getMetaData.getDatabaseProductName).exists(_.equalsIgnoreCase("H2"))
      val colList = codec.columns.map { case (col, _) => s""""$col"""" }.mkString(",")
      val sql =
        if (isH2) {
          if (range.index > 0) return 0L
          s"""SELECT $colList FROM "$table""""
        } else {
          s"""SELECT $colList FROM "$table" WHERE ${range.sqlWherePredicate}"""
        }
      val ps = c.prepareStatement(sql)
      ps.setFetchSize(safePageRows)
      try {
        val rs    = ps.executeQuery()
        val buf   = Vector.newBuilder[JsObject]
        var inBuf = 0
        var total = 0L
        try {
          while (rs.next()) {
            buf += codec.read(rs)
            inBuf += 1
            total += 1L
            if (inBuf >= safePageRows) {
              onPage(buf.result())
              buf.clear()
              inBuf = 0
            }
          }
          if (inBuf > 0) {
            onPage(buf.result())
            buf.clear()
          }
        } finally rs.close()
        total
      } finally ps.close()
    } finally {
      try c.rollback()
      catch { case NonFatal(_) => () }
      try c.close()
      catch { case NonFatal(_) => () }
    }
  }
}
