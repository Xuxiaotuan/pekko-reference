package cn.xuyinyin.magic.cdc.control

import scala.util.control.NonFatal

import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcSourceTableInfo}

import java.sql.Connection
import java.util.Locale

/**
 * Upstream JDBC catalog discovery utility shared by Capture Master (`CdcCaptureControlService`)
 * and Worker kernels.
 */
object CdcSourceCatalogDiscovery {

  private val InternalTablePrefixes = Vector("pekko_")
  private val InternalTableNames =
    Set("capture_offsets", "capture_history", "event_journal", "event_tag", "snapshot")

  def discover(openSource: () => Connection, pattern: Option[String] = None): Vector[CdcSourceTableInfo] = {
    val compiledPattern = pattern.map(_.trim).filter(_.nonEmpty).map { raw =>
      try java.util.regex.Pattern.compile(raw)
      catch { case _: java.util.regex.PatternSyntaxException => throw new CdcPlatformException("INVALID_DEFINITION") }
    }
    val conn = openSource()
    try {
      val meta    = conn.getMetaData
      val catalog = Option(conn.getCatalog).filter(_.nonEmpty).orNull
      val schema  = Option(conn.getSchema).filter(_.nonEmpty).orNull

      val estimatedByTable: Map[String, Long] =
        try {
          val ps = conn.prepareStatement(
            "SELECT TABLE_NAME, COALESCE(TABLE_ROWS, 0) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE()")
          try {
            val rs  = ps.executeQuery()
            val buf = Map.newBuilder[String, Long]
            try {
              while (rs.next()) {
                buf += (rs.getString(1) -> math.max(0L, rs.getLong(2)))
              }
            } finally rs.close()
            buf.result()
          } finally ps.close()
        } catch {
          case NonFatal(_) => Map.empty
        }

      val candidates = Vector.newBuilder[String]
      val tablesRs   = meta.getTables(catalog, schema, "%", Array("TABLE"))
      try {
        while (tablesRs.next()) {
          val name  = tablesRs.getString("TABLE_NAME")
          val lower = name.toLowerCase(Locale.ROOT)
          val isInternal =
            InternalTablePrefixes.exists(lower.startsWith) || InternalTableNames.contains(lower)
          if (!isInternal && compiledPattern.forall(_.matcher(name).matches())) {
            candidates += name
          }
        }
      } finally tablesRs.close()

      candidates.result().distinct.sorted.map { tableName =>
        val pkRs   = meta.getPrimaryKeys(catalog, schema, tableName)
        val pkCols = Vector.newBuilder[(Int, String)]
        try {
          while (pkRs.next()) {
            pkCols += (pkRs.getInt("KEY_SEQ") -> pkRs.getString("COLUMN_NAME"))
          }
        } finally pkRs.close()
        val orderedPks = pkCols.result().sortBy(_._1).map(_._2)
        CdcSourceTableInfo(
          table = tableName,
          primaryKeyColumns = orderedPks,
          estimatedRows = estimatedByTable.getOrElse(tableName, 0L))
      }
    } finally {
      try conn.close()
      catch { case NonFatal(_) => () } // swallowed: closing a discovery connection in a finally; the result is already built
    }
  }
}
