package cn.xuyinyin.magic.cdc.worker.bootstrap.postgres

import cn.xuyinyin.magic.cdc.schema.BootstrapSchemaCompatibility
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec
import spray.json.JsObject

import java.sql.Connection
import scala.util.Using

/** Physical heap ranges are meaningful only inside one stable PostgreSQL read view. */
object PostgresCtidSplitStrategy {
  private final case class Heap(oid: Long, fileNode: Long, pages: Long) {
    def cursor: String = s"postgres-ctid:$oid:$fileNode"
    def requireSame(expected: Option[String]): Unit =
      require(expected.forall(_ == cursor), "PostgreSQL CTID relation was replaced or rewritten during bootstrap")
  }

  final case class CtidBlockRange(index: Int, startPage: Long, endPageExclusive: Option[Long]) {
    require(startPage >= 0L, "startPage must be non-negative")
    require(endPageExclusive.forall(_ > startPage), "endPageExclusive must exceed startPage")

    def sqlWherePredicate: String = endPageExclusive match {
      case Some(endPage) => s"ctid >= '($startPage,1)'::tid AND ctid < '($endPage,1)'::tid"
      case None          => s"ctid >= '($startPage,1)'::tid"
    }
  }

  /** Adjacent physical ranges, with an unbounded tail for heap growth before snapshot creation. */
  def planBlockRanges(totalPages: Long, pagesPerChunk: Int = 1024): Vector[CtidBlockRange] = {
    require(totalPages >= 0L && totalPages <= 0xFFFFFFFFL && pagesPerChunk > 0, "invalid PostgreSQL CTID page count")
    val safeTotal = math.max(1L, totalPages)
    val step      = pagesPerChunk.toLong
    val out       = Vector.newBuilder[CtidBlockRange]
    var start     = 0L
    var index     = 0
    while (start < safeTotal) {
      val end = start + step
      out += CtidBlockRange(index, start, Option.when(end < safeTotal)(end))
      start = end
      index += 1
    }
    out.result()
  }

  private def qualifiedTable(table: String): String = {
    require(table.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid PostgreSQL table identifier: $table")
    s"""public."$table""""
  }

  // Match the physical relation and schema that Capture discovers and decodes. These built-in
  // types have an exact snapshot/WAL representation on both target write paths.
  private val supportedTypes = Set("int2", "int4", "int8", "text", "varchar", "bpchar", "bool", "numeric")

  private def validateLocked(c: Connection, table: String, codec: BootstrapRowCodec): Heap = {
    val rel = qualifiedTable(table)
    val sql = """SELECT c.relkind = 'r' AND c.relpersistence = 'p' AND c.relreplident = 'f'
                |    AND am.amname = 'heap' AND NOT c.relrowsecurity AND NOT pg_is_in_recovery()
                |    AND current_schema() = 'public'
                |    AND NOT EXISTS (SELECT FROM pg_inherits WHERE inhrelid = c.oid OR inhparent = c.oid),
                |    c.oid::bigint, pg_relation_filenode(c.oid)::bigint,
                |    pg_relation_size(c.oid) / current_setting('block_size')::bigint
                |FROM pg_class c JOIN pg_am am ON am.oid = c.relam WHERE c.oid = to_regclass(?)""".stripMargin
    val heap = Using.resource(c.prepareStatement(sql)) { ps =>
      ps.setString(1, rel)
      Using.resource(ps.executeQuery()) { rs =>
        require(
          rs.next() && rs.getBoolean(1),
          "PostgreSQL CTID requires a permanent public heap with REPLICA IDENTITY FULL and without inheritance or row-level security")
        Heap(rs.getLong(2), rs.getLong(3), rs.getLong(4))
      }
    }
    codec.validateTable(c, table)
    Using.resource(c.getMetaData.getPrimaryKeys(c.getCatalog, "public", table)) { rs =>
      val primaryKeys = Iterator.continually(rs.next()).takeWhile(identity)
        .map(_ => rs.getInt("KEY_SEQ") -> rs.getString("COLUMN_NAME")).toVector.sortBy(_._1).map(_._2)
      require(primaryKeys == codec.primaryKeyColumns, "PostgreSQL CTID source primary key differs from sealed schema")
    }
    Using.resource(c.prepareStatement(
      """SELECT attname, t.typname, t.typnamespace = 'pg_catalog'::regnamespace AND a.attgenerated = ''
        |FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
        |WHERE attrelid = to_regclass(?) AND attnum > 0 AND NOT attisdropped ORDER BY attnum""".stripMargin)) { ps =>
      ps.setString(1, rel)
      Using.resource(ps.executeQuery()) { rs =>
        while (rs.next()) {
          require(rs.getBoolean(3) && supportedTypes(rs.getString(2)),
            s"PostgreSQL CTID unsupported WAL column ${rs.getString(1)} (${rs.getString(2)})")
        }
      }
    }
    Using.resource(c.getMetaData.getColumns(c.getCatalog, "public", table, null)) { rs =>
      val columnTypes = Iterator.continually(rs.next()).takeWhile(identity).filter(_ => rs.getString("TABLE_NAME") == table)
        .map { _ =>
          rs.getString("COLUMN_NAME") -> BootstrapSchemaCompatibility.normalizePostgresJdbcType(
            rs.getInt("DATA_TYPE"), rs.getString("TYPE_NAME"))
        }.toMap
      require(codec.columns.toMap == columnTypes, "PostgreSQL CTID JDBC types differ from sealed schema")
    }
    heap
  }

  private def withSnapshot[A](open: () => Connection, table: String, codec: BootstrapRowCodec)(body: (Connection, Heap) => A): A =
    Using.resource(open()) { c =>
      require(c.getMetaData.getDatabaseProductName == "PostgreSQL" && c.getMetaData.getDatabaseMajorVersion >= 14,
        "PostgreSQL CTID requires PostgreSQL 14 or newer")
      c.setReadOnly(true)
      c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
      c.setAutoCommit(false)
      try {
        // Acquire ACCESS SHARE before the first MVCC read so a completed heap rewrite or truncate
        // cannot invalidate this view. Writers using ROW EXCLUSIVE can continue during the scan.
        Using.resource(c.createStatement()) { st =>
          st.setQueryTimeout(10)
          st.execute(s"LOCK TABLE ONLY ${qualifiedTable(table)} IN ACCESS SHARE MODE")
        }
        body(c, validateLocked(c, table, codec))
      } finally c.rollback()
    }

  private[bootstrap] def boundary(
      open: () => Connection,
      table: String,
      codec: BootstrapRowCodec,
      expected: Option[String] = None): String =
    withSnapshot(open, table, codec) { (_, heap) =>
      heap.requireSame(expected)
      heap.cursor
    }

  def scanStable[A](
      open: () => Connection,
      table: String,
      codec: BootstrapRowCodec,
      pageRows: Int,
      canceled: () => Boolean,
      pagesPerChunk: Int = 1024,
      expected: Option[String] = None
    )(onChunk: (CtidBlockRange, (Vector[JsObject] => Unit) => Int) => A): Vector[A] =
    withSnapshot(open, table, codec) { (c, heap) =>
      heap.requireSame(expected)
      require(pageRows > 0, "invalid PostgreSQL CTID page row count")
      planBlockRanges(heap.pages, pagesPerChunk).map { range =>
        require(!canceled(), "PostgreSQL CTID snapshot canceled")
        onChunk(range, onPage => scanBlockPages(c, table, codec, range, pageRows, canceled)(onPage))
      }
    }

  private def scanBlockPages(
      c: Connection,
      table: String,
      codec: BootstrapRowCodec,
      range: CtidBlockRange,
      pageRows: Int,
      canceled: () => Boolean
    )(onPage: Vector[JsObject] => Unit): Int = {
    val cols = codec.columns.map { case (col, _) => s""""$col"""" }.mkString(",")
    val sql  = s"SELECT $cols FROM ONLY ${qualifiedTable(table)} WHERE ${range.sqlWherePredicate}"
    Using.resource(c.prepareStatement(sql)) { ps =>
      ps.setFetchSize(pageRows)
      Using.resource(ps.executeQuery()) { rs =>
        val page   = Vector.newBuilder[JsObject]
        var inPage = 0
        var total  = 0
        def emitPage(): Unit = {
          require(!canceled(), "PostgreSQL CTID snapshot canceled")
          onPage(page.result())
          page.clear()
          inPage = 0
        }
        while (rs.next()) {
          page += codec.read(rs)
          inPage += 1
          total = Math.addExact(total, 1)
          if (inPage == pageRows) emitPage()
        }
        if (inPage > 0) emitPage()
        total
      }
    }
  }
}
