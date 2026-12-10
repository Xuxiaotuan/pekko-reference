package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import cn.xuyinyin.magic.cdc.cluster.ddata.CdcQosStateCache
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.schema.BootstrapSchemaCompatibility
import cn.xuyinyin.magic.cdc.spi.SnapshotSourceReader
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapStore
import cn.xuyinyin.magic.cdc.worker.bootstrap.postgres.PostgresCtidSplitStrategy

import java.util.Locale
import java.util.concurrent.locks.LockSupport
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
    observe: (String, JsObject) => Unit = (_, _) => (),
    qosTaskId: String = "",
    qosCaptureId: String = "",
    private[bootstrap] val postgresCtid: Boolean = false)
    extends SnapshotSourceReader {
  require(table.matches("[A-Za-z_][A-Za-z0-9_]*") && maxRows > 0 && maxBytes > 0)
  private val jdbc = new BootstrapJdbc(open, 1)
  import jdbc._
  private def isPostgres(c: Connection): Boolean =
    c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("postgresql")

  private def qIdent(c: Connection, name: String): String =
    if (isPostgres(c)) s""""$name"""" else s"`$name`"

  private def keyColsSqlFor(c: Connection): String =
    codec.primaryKeyColumns.map(k => qIdent(c, k)).mkString(",")

  private def keyTupleSqlFor(c: Connection): String = {
    val cols = keyColsSqlFor(c)
    if (codec.isCompositeKey) s"($cols)" else cols
  }

  private def one(rows: Vector[Map[String, String]], message: String): Map[String, String] =
    rows.headOption.getOrElse(throw new IllegalArgumentException(message))

  private def placeholderTuple: String =
    if (codec.isCompositeKey) "(" + codec.primaryKeyColumns.map(_ => "?").mkString(",") + ")" else "?"

  private def boundsFor(c: Connection, lower: Option[String], upper: String): (String, Seq[Any]) = {
    val kt        = keyTupleSqlFor(c)
    val upperArgs = codec.decodeCursorJdbcArgs(upper)
    lower match {
      case None =>
        (s"$kt<=$placeholderTuple", upperArgs)
      case Some(l) =>
        val lowerArgs = codec.decodeCursorJdbcArgs(l)
        (s"$kt>$placeholderTuple AND $kt<=$placeholderTuple", lowerArgs ++ upperArgs)
    }
  }

  def validate(expectedLineage: Option[String] = None): Unit = {
    if (postgresCtid) validatePostgresCtid()
    connection { c => validateJdbcSource(c, expectedLineage) }
  }

  private[bootstrap] def validatePostgresCtid(expected: Option[String] = None): Unit = {
    PostgresCtidSplitStrategy.boundary(open, table, codec, expected)
    ()
  }

  private def validateJdbcSource(c: Connection, expectedLineage: Option[String]): Unit = {
    if (isPostgres(c)) {
      val st = c.createStatement()
      val walLevel =
        try {
          val rs = st.executeQuery("SHOW wal_level")
          try { rs.next(); rs.getString(1) }
          finally rs.close()
        } finally st.close()
      require(walLevel.equalsIgnoreCase("logical"), s"PostgreSQL source requires wal_level=logical, got $walLevel")
      require(
        query(
          c,
          "SELECT 1 AS n FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = 'pekko_capture_control'").nonEmpty,
        "bootstrap PostgreSQL control table missing")
      codec.validateTable(c, table)
    } else {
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
  }

  private[bootstrap] def scanPostgresCtid[A](boundary: String, pageRows: Int, canceled: () => Boolean)(
      onChunk: (PostgresCtidSplitStrategy.CtidBlockRange, (Vector[JsObject] => Unit) => Int) => A): Vector[A] =
    PostgresCtidSplitStrategy.scanStable(open, table, codec, pageRows, canceled, expected = Some(boundary)) { (range, scan) =>
      onChunk(range, onPage => scan { rows =>
        onPage(rows)
        throttleDirectPage(rows.size)
      })
    }

  def maximum(): Option[String] =
    if (postgresCtid) Some(PostgresCtidSplitStrategy.boundary(open, table, codec))
    else connection { c =>
      val kc  = keyColsSqlFor(c)
      val tbl = qIdent(c, table)
      if (!codec.isCompositeKey) {
        Option(query(c, s"SELECT MAX($kc) AS n FROM $tbl").head("n"))
      } else {
        val descOrder = codec.primaryKeyColumns.map(k => s"${qIdent(c, k)} DESC").mkString(",")
        query(c, s"SELECT $kc FROM $tbl ORDER BY $descOrder LIMIT 1").headOption
          .map(codec.encodeCursorFromMap)
      }
    }

  /**
   * Splits `(-inf, frozenUpper]` into primary-key ranges.
   *
   * `waveWidth` is the number of chunks the cluster can execute at once (pods x per-pod chunk
   * parallelism). When it is greater than one the plan is *aligned* to it: a partial last wave is folded
   * into the preceding chunks instead of being executed as its own wave.
   *
   * Why this matters: 128,000 rows in 10,000-row chunks is 13 chunks. At four chunks in flight that is
   * four waves, and the last wave carries a single 8,000-row chunk - pure tail. Measured `CHUNKS_DONE` for
   * exactly this table ranged `954 .. 3,393 ms` across repetitions with identical row counts, and the
   * spread was wave quantisation, not throughput: the same work executed in three waves instead of four.
   * Aligning to 12 chunks makes every run three full waves, which removes that variance without changing
   * the row count, the page size, or the concurrency.
   */
  def planChunks(frozenUpper: String, chunkRows: Int, waveWidth: Int = 1): Vector[ChunkRange] = {
    val fastOpt =
      if (codec.isCompositeKey) None
      else {
        val pkType = codec.columns.toMap.getOrElse(codec.primaryKey, java.sql.Types.OTHER)
        val isInt = Set(
          java.sql.Types.BIGINT,
          java.sql.Types.INTEGER,
          java.sql.Types.SMALLINT,
          java.sql.Types.TINYINT).contains(pkType)
        if (!isInt) None
        else {
          scala.util.Try {
            connection { c =>
              val kc  = keyColsSqlFor(c)
              val tbl = qIdent(c, table)
              val minStrOpt = Option(
                query(c, s"SELECT MIN($kc) AS lo FROM $tbl WHERE $kc <= ?", codec.decodeCursorJdbcArgs(frozenUpper): _*)
                  .head("lo"))
              minStrOpt.flatMap { loStr =>
                val minVal = BigInt(loStr)
                val maxVal = BigInt(frozenUpper)
                val span   = maxVal - minVal + 1
                if (span <= BigInt(chunkRows)) {
                  Some(Vector(ChunkRange(0L, None, frozenUpper)))
                } else {
                  val approxRows: BigInt =
                    if (!isPostgres(c) && c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")) {
                      val est = query(
                        c,
                        "SELECT COALESCE(table_rows, 0) AS r FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?",
                        table).headOption.map(m => BigInt(m("r"))).getOrElse(BigInt(0))
                      if (est > 0) est
                      else BigInt(query(c, s"SELECT COUNT(*) AS r FROM $tbl").head("r"))
                    } else {
                      BigInt(query(c, s"SELECT COUNT(*) AS r FROM $tbl").head("r"))
                    }
                  val ratio = if (approxRows > 0) span.toDouble / approxRows.toDouble else 999.0
                  if (approxRows >= chunkRows && ratio >= 0.5 && ratio <= 2.0) {
                    val buf                   = Vector.newBuilder[ChunkRange]
                    var curMin                = minVal
                    var lower: Option[String] = None
                    var idx                   = 0L
                    val step                  = alignedStep(span, BigInt(chunkRows), waveWidth)
                    while (curMin <= maxVal) {
                      val bound = (curMin + step - 1).min(maxVal)
                      val upStr = bound.toString
                      buf += ChunkRange(idx, lower, upStr)
                      lower = Some(upStr)
                      curMin = bound + 1
                      idx += 1L
                    }
                    Some(buf.result())
                  } else None
                }
              }
            }
          }.toOption.flatten
        }
      }
    fastOpt.getOrElse(ParallelChunkSnapshotExecutor.planRanges(frozenUpper, chunkRows, nextUpper))
  }

  /**
   * Chunk width aligned to the execution wave width.
   *
   * `span` is the key range and `chunkRows` the configured chunk size. The natural chunk count is
   * `ceil(span / chunkRows)`; when that leaves a partial wave (`n % waveWidth != 0`) the count is rounded
   * *down* to a whole number of waves and the width widened to cover the same span, so rows are still
   * fully covered while the wave count becomes deterministic. At least one wave is always kept.
   */
  private[bootstrap] def alignedStep(span: BigInt, chunkRows: BigInt, waveWidth: Int): BigInt =
    BootstrapSnapshot.alignedChunkStep(span, chunkRows, waveWidth)

  def nextUpper(lower: Option[String], upper: String, rows: Int): String = connection { c =>
    require(rows > 0, "snapshot chunk rows must be positive")
    val kc            = keyColsSqlFor(c)
    val tbl           = qIdent(c, table)
    val (where, args) = boundsFor(c, lower, upper)
    val nthRow = query(
      c,
      s"SELECT $kc FROM $tbl WHERE $where ORDER BY $kc LIMIT 1 OFFSET ?",
      (args :+ (rows - 1)): _*
    ).headOption
    nthRow match {
      case None => upper
      case Some(rowMap) =>
        val candidate = codec.encodeCursorFromMap(rowMap)
        if (lower.contains(candidate)) {
          val (stepWhere, stepArgs) = boundsFor(c, Some(candidate), upper)
          query(c, s"SELECT $kc FROM $tbl WHERE $stepWhere ORDER BY $kc LIMIT 1", stepArgs: _*).headOption
            .map(codec.encodeCursorFromMap)
            .getOrElse(upper)
        } else candidate
    }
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
    val isPg = isPostgres(c)
    if (!isPg) {
      val q = c.createStatement()
      try q.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
      finally q.close()
    }
    val connectionId =
      if (isPg) one(query(c, "SELECT pg_backend_pid()::text AS id"), "pg pid unavailable")("id")
      else one(query(c, "SELECT CONNECTION_ID() AS id"), "bootstrap source connection identity unavailable")("id")
    observe("READ_OPEN", JsObject("window" -> JsString(window), "connectionId" -> JsString(connectionId)))
    val kc       = keyColsSqlFor(c)
    val tbl      = qIdent(c, table)
    val projCols = codec.columns.map(x => qIdent(c, x._1)).mkString(",")
    var cursor   = lower
    var index    = 0
    var total    = 0
    var bytes    = 0L
    var done         = false
    var lastProgress = System.nanoTime()
    try {
      while (!done) {
        require(!canceled(), "bootstrap canceled during source window")
        require(System.nanoTime() - lastProgress < 30000000000L, "bootstrap read window exceeded 30 seconds")
        val (where, args) = boundsFor(c, cursor, upper)
        val rows = statement(
          c,
          s"SELECT $projCols FROM $tbl WHERE $where ORDER BY $kc LIMIT ?",
          args :+ pageRows) { p =>
          val r = p.executeQuery()
          val b = Vector.newBuilder[JsObject]
          try while (r.next()) b += codec.read(r)
          finally r.close()
          b.result()
        }
        val pageBytes = MySQLCdcGroup
          .canonical(JsArray(rows))
          .getBytes(UTF_8)
          .length
        total += rows.size
        bytes += pageBytes
        require(total <= maxRows && bytes <= maxBytes, "bootstrap source window capacity exceeded")
        store.rawPage(window, index, rows)
        if (rows.nonEmpty && (qosTaskId.nonEmpty || qosCaptureId.nonEmpty)) {
          val waitNanos =
            CdcQosStateCache.globalLimiter.reserveSnapshotDelayNanos(qosTaskId, qosCaptureId, rows.size, pageBytes.toLong)
          if (waitNanos > 0L) LockSupport.parkNanos(waitNanos)
        }
        lastProgress = System.nanoTime()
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
    val kc       = keyColsSqlFor(c)
    val tbl      = qIdent(c, table)
    val projCols = codec.columns.map(x => qIdent(c, x._1)).mkString(",")
    var cursor   = lower
    var index    = 0
    var total    = 0
    var done         = false
    var lastProgress = System.nanoTime()
    try {
      while (!done) {
        require(!canceled(), "bootstrap canceled during parallel source window")
        require(
          System.nanoTime() - lastProgress < 120000000000L,
          "bootstrap parallel read window exceeded 120 seconds")
        val (where, args) = boundsFor(c, cursor, upper)
        val rows = statement(
          c,
          s"SELECT $projCols FROM $tbl WHERE $where ORDER BY $kc LIMIT ?",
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
          throttleDirectPage(rows.size)
        }
        lastProgress = System.nanoTime()
        index += 1
        done = rows.size < pageRows
      }
      total
    } finally c.rollback()
  }

  private def throttleDirectPage(rows: Int): Unit = {
    if (qosTaskId.nonEmpty || qosCaptureId.nonEmpty) {
      val waitNanos = CdcQosStateCache.globalLimiter
        .reserveSnapshotDelayNanos(qosTaskId, qosCaptureId, rows, rows.toLong * 256L)
      if (waitNanos > 0L) LockSupport.parkNanos(waitNanos)
    }
  }
}

/** Pure planning arithmetic, kept out of the JDBC-bound class so it can be asserted directly. */
object BootstrapSnapshot {

  /**
   * Chunk width aligned to the execution wave width.
   *
   * See `BootstrapSnapshot.alignedStep`: the wave count is rounded down to a whole number of waves and the
   * width widened to keep the same coverage, which bounds the number of sequential waves deterministically.
   */
  private[bootstrap] def alignedChunkStep(span: BigInt, chunkRows: BigInt, waveWidth: Int): BigInt = {
    if (waveWidth <= 1 || chunkRows <= 0 || span <= 0) chunkRows
    else {
      val natural = (span + chunkRows - 1) / chunkRows
      val waves   = natural / waveWidth
      if (waves <= 0) chunkRows
      else {
        val aligned = BigInt(waveWidth) * waves
        (span + aligned - 1) / aligned
      }
    }
  }
}
