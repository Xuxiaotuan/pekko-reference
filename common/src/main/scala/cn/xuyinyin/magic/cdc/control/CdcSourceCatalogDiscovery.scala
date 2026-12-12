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

  def discover(openSource: () => Connection, pattern: Option[String] = None,
      includeEstimates: Boolean = true): Vector[CdcSourceTableInfo] = {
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
        if (!includeEstimates) Map.empty
        else try {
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

      // One catalog read instead of one JDBC round trip per table. Preserve composite key order.
      val names = candidates.result().distinct.sorted
      val keys = scala.collection.mutable.Map.empty[String, Vector[(Int, String)]]
      val mysql = meta.getDatabaseProductName == "MySQL"
      if (names.nonEmpty && (mysql || meta.getDatabaseProductName == "H2")) {
        val predicate = if (mysql) "TABLE_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'PRIMARY'"
        else "TABLE_SCHEMA = CURRENT_SCHEMA AND CONSTRAINT_NAME IN (SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = CURRENT_SCHEMA AND CONSTRAINT_TYPE = 'PRIMARY KEY')"
        val stmt = conn.prepareStatement(
          "SELECT TABLE_NAME, ORDINAL_POSITION, COLUMN_NAME FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE WHERE " + predicate)
        try {
          val rs = stmt.executeQuery()
          try {
            while (rs.next()) {
              val name = rs.getString(1)
              keys(name) = keys.getOrElse(name, Vector.empty) :+ (rs.getInt(2) -> rs.getString(3))
            }
          } finally rs.close()
        } finally stmt.close()
      } else names.foreach { name =>
        val rs = meta.getPrimaryKeys(catalog, schema, name)
        try {
          while (rs.next()) {
            keys(name) = keys.getOrElse(name, Vector.empty) :+ (rs.getInt("KEY_SEQ") -> rs.getString("COLUMN_NAME"))
          }
        } finally rs.close()
      }
      names.map { tableName =>
        val orderedPks = keys.getOrElse(tableName, Vector.empty).sortBy(_._1).map(_._2)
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
