package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.schema.BootstrapSchemaCompatibility
import cn.xuyinyin.magic.cdc.spi.SnapshotSourceReader
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapStore

import java.util.Locale
import java.nio.charset.StandardCharsets.UTF_8

import java.sql.Connection
import spray.json._

/** One read view per window. Page offsets are never resumed in a replacement transaction. */
final class BootstrapSnapshot(
    open: () => Connection,
    val table: String,
    val codec: BootstrapRowCodec,
    maxRows: Int,
    maxBytes: Long,
    observe: (String, JsObject) => Unit = (_, _) => ())
    extends SnapshotSourceReader {
  require(table.matches("[A-Za-z_][A-Za-z0-9_]*") && maxRows > 0 && maxBytes > 0)
  private val jdbc = new BootstrapJdbc(open, 1)
  import jdbc._
  private val keyColsSql  = codec.primaryKeyColumns.map(k => s"`$k`").mkString(",")
  private val keyTupleSql = if (codec.isCompositeKey) s"($keyColsSql)" else keyColsSql

  private def one(rows: Vector[Map[String, String]], message: String): Map[String, String] =
    rows.headOption.getOrElse(throw new IllegalArgumentException(message))

  private def placeholderTuple: String =
    if (codec.isCompositeKey) "(" + codec.primaryKeyColumns.map(_ => "?").mkString(",") + ")" else "?"

  private def bounds(lower: Option[String], upper: String): (String, Seq[Any]) = {
    val upperArgs = codec.decodeCursorJdbcArgs(upper)
    lower match {
      case None =>
        (s"$keyTupleSql<=$placeholderTuple", upperArgs)
      case Some(l) =>
        val lowerArgs = codec.decodeCursorJdbcArgs(l)
        (s"$keyTupleSql>$placeholderTuple AND $keyTupleSql<=$placeholderTuple", lowerArgs ++ upperArgs)
    }
  }

  def validate(expectedLineage: Option[String] = None): Unit = connection { c =>
    require(
      expectedLineage.forall(
        _ == one(query(c, "SELECT @@server_uuid AS uuid"), "bootstrap source identity unavailable")("uuid")),
      "bootstrap source lineage changed")
    val f =
      one(
        query(c, "SELECT @@binlog_format AS f,@@binlog_row_image AS r,@@binlog_order_commits AS o"),
        "bootstrap source binlog profile unavailable")
    require(f("f") == "ROW" && f("r") == "FULL" && f("o") == "1", "unsupported bootstrap binlog profile")
    val sourceEngine = one(
      query(c, "SELECT engine FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?", table),
      "bootstrap source table not found: " + table)("engine")
    require(sourceEngine == "InnoDB", "bootstrap source requires InnoDB")
    require(
      query(
        c,
        "SELECT engine FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pekko_capture_control'").headOption
        .exists(_("engine") == "InnoDB"),
      "bootstrap control markers require InnoDB")
    val columns = c.getMetaData.getColumns(c.getCatalog, null, table, null)
    val b       = Vector.newBuilder[(String, Int)]
    try
      while (columns.next())
        if (columns.getString("TABLE_NAME") == table)
          b += columns.getString("COLUMN_NAME") -> columns.getInt("DATA_TYPE")
    finally columns.close()
    val expected = codec.schema.parseJson.asJsObject.fields("columns").asInstanceOf[JsArray].elements.map { x =>
      val f = x.asJsObject.fields
      (
        f("name").asInstanceOf[JsString].value,
        f("jdbcType").asInstanceOf[JsNumber].value.toInt,
        f.get("typeName").collect { case JsString(v) => v }.getOrElse(""))
    }
    require(
      BootstrapSchemaCompatibility.columnsCompatible(expected, b.result()),
      "source schema differs from sealed schema")
    codec.validateTable(c, table)
  }

  def maximum(): Option[String] = connection { c =>
    if (!codec.isCompositeKey) {
      Option(query(c, s"SELECT MAX($keyColsSql) AS n FROM `$table`").head("n"))
    } else {
      val descOrder = codec.primaryKeyColumns.map(k => s"`$k` DESC").mkString(",")
      query(c, s"SELECT $keyColsSql FROM `$table` ORDER BY $descOrder LIMIT 1").headOption
        .map(codec.encodeCursorFromMap)
    }
  }

  def nextUpper(lower: Option[String], upper: String, rows: Int): String = connection { c =>
    val (where, args) = bounds(lower, upper)
    val keys =
      query(c, s"SELECT $keyColsSql FROM `$table` WHERE $where ORDER BY $keyColsSql LIMIT ?", (args :+ rows): _*)
    if (keys.size < rows) upper else codec.encodeCursorFromMap(keys.last)
  }

  def scan(
      window: String,
      lower: Option[String],
      upper: String,
      pageRows: Int,
      store: BootstrapStore,
      canceled: () => Boolean): Unit = connection { c =>
    c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
    c.setReadOnly(true)
    c.setAutoCommit(false)
    val q = c.createStatement()
    try q.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
    finally q.close()
    val connectionId =
      one(query(c, "SELECT CONNECTION_ID() AS id"), "bootstrap source connection identity unavailable")("id")
    observe("READ_OPEN", JsObject("window" -> JsString(window), "connectionId" -> JsString(connectionId)))
    var cursor = lower
    var index  = 0
    var total  = 0
    var bytes  = 0L
    var done   = false
    val start  = System.nanoTime()
    try {
      while (!done) {
        require(!canceled(), "bootstrap canceled during source window")
        require(System.nanoTime() - start < 30000000000L, "bootstrap read window exceeded 30 seconds")
        val (where, args) = bounds(cursor, upper)
        val rows = statement(
          c,
          s"SELECT ${codec.columns.map(x => s"`${x._1}`").mkString(",")} FROM `$table` WHERE $where ORDER BY $keyColsSql LIMIT ?",
          args :+ pageRows) { p =>
          val r = p.executeQuery()
          val b = Vector.newBuilder[JsObject]
          try while (r.next()) b += codec.read(r)
          finally r.close()
          b.result()
        }
        total += rows.size
        bytes += MySQLCdcGroup
          .canonical(JsArray(rows))
          .getBytes(UTF_8)
          .length
        require(total <= maxRows && bytes <= maxBytes, "bootstrap source window capacity exceeded")
        store.rawPage(window, index, rows)
        observe(
          "RAW_PAGE",
          JsObject(
            "window"       -> JsString(window),
            "page"         -> JsNumber(index),
            "rows"         -> JsNumber(rows.size),
            "connectionId" -> JsString(connectionId)))
        index += 1
        done = rows.size < pageRows
        if (rows.nonEmpty) cursor = Some(codec.encodeCursorFromRow(rows.last))
      }
    } finally {
      c.rollback();
      observe("READ_ROLLED_BACK", JsObject("window" -> JsString(window), "connectionId" -> JsString(connectionId)))
    }
  }

  /**
   * Direct streaming chunk scan for parallel fast-snapshot mode:
   * reads one non-overlapping primary-key range inside an isolated REPEATABLE READ snapshot
   * and feeds each page directly to `onPage` without round-tripping through `pekko_bootstrap_pages`.
   */
  def scanDirect(
      window: String,
      lower: Option[String],
      upper: String,
      pageRows: Int,
      canceled: () => Boolean
    )(onPage: (Int, Vector[JsObject]) => Unit): Int = connection { c =>
    c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
    c.setReadOnly(true)
    c.setAutoCommit(false)
    if (c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")) {
      val q = c.createStatement()
      try q.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
      finally q.close()
    }
    var cursor = lower
    var index  = 0
    var total  = 0
    var done   = false
    val start  = System.nanoTime()
    try {
      while (!done) {
        require(!canceled(), "bootstrap canceled during parallel source window")
        require(System.nanoTime() - start < 120000000000L, "bootstrap parallel read window exceeded 120 seconds")
        val (where, args) = bounds(cursor, upper)
        val rows = statement(
          c,
          s"SELECT ${codec.columns.map(x => s"`${x._1}`").mkString(",")} FROM `$table` WHERE $where ORDER BY $keyColsSql LIMIT ?",
          args :+ pageRows) { p =>
          val r = p.executeQuery()
          val b = Vector.newBuilder[JsObject]
          try while (r.next()) b += codec.read(r)
          finally r.close()
          b.result()
        }
        if (rows.nonEmpty) {
          onPage(index, rows)
          total += rows.size
          cursor = Some(codec.encodeCursorFromRow(rows.last))
        }
        index += 1
        done = rows.size < pageRows
      }
      total
    } finally c.rollback()
  }
}
