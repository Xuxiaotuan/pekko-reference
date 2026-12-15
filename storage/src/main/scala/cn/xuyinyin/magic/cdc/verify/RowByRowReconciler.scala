package cn.xuyinyin.magic.cdc.verify

import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection
import spray.json._

import java.math.{BigDecimal => JBigDecimal}
import java.sql.{Connection, ResultSet, ResultSetMetaData, Types}
import java.time.format.DateTimeFormatter
import java.util.Locale
import scala.collection.mutable.ArrayBuffer
import scala.util.Using
import scala.util.control.NonFatal

/**
 * Streaming JDBC row-by-row and field-by-field table reconciler (v1.0 production baseline B1.2).
 *
 * Compares a source table and target table using two forward-only `ORDER BY <pk>` cursors in a
 * single streaming merge-join pass ($O(1)$ row heap), canonicalizing SQL values while strictly
 * distinguishing SQL `NULL` from empty string `""`.
 */
object RowByRowReconciler {

  /** Canonical cell representation that strictly separates SQL NULL from empty string `""`. */
  sealed trait CellValue {
    def isNull: Boolean
    def toJsValue: JsValue
    def describe: String
  }

  case object SqlNull extends CellValue {
    override def isNull: Boolean    = true
    override def toJsValue: JsValue = JsNull
    override def describe: String   = "NULL"
  }

  final case class SqlValue(normalized: String, typeTag: String = "string") extends CellValue {
    override def isNull: Boolean = false
    override def toJsValue: JsValue = JsObject(
      "type"  -> JsString(typeTag),
      "value" -> JsString(normalized)
    )
    override def describe: String = s"$typeTag($normalized)"
  }

  /** Structured row or field discrepancy emitted by streaming reconciliation. */
  sealed trait RowDiff {
    def kind: String
    def pk: String
    def toJsObject: JsObject
  }

  final case class MissingInTarget(pk: String) extends RowDiff {
    override def kind: String = "MISSING_IN_TARGET"
    override def toJsObject: JsObject = JsObject(
      "kind" -> JsString(kind),
      "pk"   -> JsString(pk)
    )
  }

  final case class ExtraInTarget(pk: String) extends RowDiff {
    override def kind: String = "EXTRA_IN_TARGET"
    override def toJsObject: JsObject = JsObject(
      "kind" -> JsString(kind),
      "pk"   -> JsString(pk)
    )
  }

  final case class FieldMismatch(
      pk: String,
      column: String,
      sourceVal: CellValue,
      targetVal: CellValue) extends RowDiff {
    override def kind: String = "FIELD_MISMATCH"
    override def toJsObject: JsObject = JsObject(
      "kind"      -> JsString(kind),
      "pk"        -> JsString(pk),
      "column"    -> JsString(column),
      "sourceVal" -> sourceVal.toJsValue,
      "targetVal" -> targetVal.toJsValue
    )
  }

  /** Complete reconciliation summary suitable for `diff.json` archival. */
  final case class TableReconcileResult(
      sourceTable: String,
      targetTable: String,
      primaryKeyColumns: Vector[String],
      comparedColumns: Vector[String],
      sourceRowCount: Long,
      targetRowCount: Long,
      missingInTargetCount: Long,
      extraInTargetCount: Long,
      fieldMismatchCount: Long,
      firstDiff: Option[RowDiff],
      sampleDiffs: Vector[RowDiff],
      elapsedMs: Long,
      runId: Option[String] = None,
      cutMarker: Option[String] = None) {

    /** True ONLY when row counts match and all three discrepancy counters are strictly zero. */
    val matched: Boolean =
      sourceRowCount == targetRowCount &&
        missingInTargetCount == 0L &&
        extraInTargetCount == 0L &&
        fieldMismatchCount == 0L

    def toJsObject: JsObject = JsObject(
      "sourceTable"          -> JsString(sourceTable),
      "targetTable"          -> JsString(targetTable),
      "primaryKeyColumns"    -> JsArray(primaryKeyColumns.map(JsString(_))),
      "comparedColumns"      -> JsArray(comparedColumns.map(JsString(_))),
      "sourceRowCount"       -> JsNumber(sourceRowCount),
      "targetRowCount"       -> JsNumber(targetRowCount),
      "missingInTargetCount" -> JsNumber(missingInTargetCount),
      "extraInTargetCount"   -> JsNumber(extraInTargetCount),
      "fieldMismatchCount"   -> JsNumber(fieldMismatchCount),
      "matched"              -> JsBoolean(matched),
      "firstDiff"            -> firstDiff.map(_.toJsObject).getOrElse[JsValue](JsNull),
      "sampleDiffs"          -> JsArray(sampleDiffs.map(_.toJsObject)),
      "elapsedMs"            -> JsNumber(elapsedMs),
      "runId"                -> runId.map(JsString(_)).getOrElse[JsValue](JsNull),
      "cutMarker"            -> cutMarker.map(JsString(_)).getOrElse[JsValue](JsNull)
    )

    def toJson: String = toJsObject.prettyPrint
  }

  /** Options controlling streaming fetch size, sample cap, and snapshot transaction setup. */
  final case class ReconcileOptions(
      primaryKeyColumns: Option[Vector[String]] = None,
      projection: Option[CdcColumnProjection] = None,
      fetchSize: Int = 1000,
      queryTimeoutSeconds: Int = 60,
      maxSampleDiffs: Int = 50,
      configureSnapshotTransaction: Boolean = true,
      runId: Option[String] = None,
      cutMarker: Option[String] = None) {
    require(fetchSize > 0, "fetchSize must be positive")
    require(queryTimeoutSeconds > 0, "queryTimeoutSeconds must be positive")
    require(maxSampleDiffs >= 0, "maxSampleDiffs must be non-negative")
  }

  /**
   * Opens source and target connections, optionally sets read-only `REPEATABLE READ` transactions,
   * and performs a streaming primary-key merge-join comparison.
   */
  def reconcile(
      openSource: () => Connection,
      sourceTable: String,
      openTarget: () => Connection,
      targetTable: String,
      options: ReconcileOptions = ReconcileOptions()): TableReconcileResult =
    Using.resource(openSource()) { srcConn =>
      Using.resource(openTarget()) { tgtConn =>
        if (options.configureSnapshotTransaction) {
          configureReadOnlySnapshot(srcConn)
          configureReadOnlySnapshot(tgtConn)
        }
        reconcileConnections(srcConn, sourceTable, tgtConn, targetTable, options)
      }
    }

  /**
   * Reconciles `sourceTable` and `targetTable` on caller-managed connections (e.g., already bound
   * to a proven cut snapshot).
   */
  def reconcileConnections(
      srcConn: Connection,
      sourceTable: String,
      tgtConn: Connection,
      targetTable: String,
      options: ReconcileOptions = ReconcileOptions()): TableReconcileResult = {
    val startedNanos = System.nanoTime()
    val srcTableNorm = validateIdentifier(sourceTable, "sourceTable")
    val tgtTableNorm = validateIdentifier(targetTable, "targetTable")

    val srcColumns = discoverColumns(srcConn, srcTableNorm)
    val tgtColumns = discoverColumns(tgtConn, tgtTableNorm)
    require(srcColumns.nonEmpty, s"no columns discovered for source table $srcTableNorm")
    require(tgtColumns.nonEmpty, s"no columns discovered for target table $tgtTableNorm")

    val projection = options.projection.filterNot(_.isIdentity)
    val srcToTgtCol: Map[String, String] = projection match {
      case Some(proj) =>
        val dropLower = proj.dropColumns.map(_.toLowerCase(Locale.ROOT))
        val renameLower = proj.renameColumns.map { case (k, v) =>
          k.toLowerCase(Locale.ROOT) -> v.toLowerCase(Locale.ROOT)
        }
        srcColumns
          .filterNot(c => dropLower.contains(c.toLowerCase(Locale.ROOT)))
          .map { col =>
            val lower = col.toLowerCase(Locale.ROOT)
            lower -> renameLower.getOrElse(lower, lower)
          }
          .toMap
      case None =>
        srcColumns.map(c => c.toLowerCase(Locale.ROOT) -> c.toLowerCase(Locale.ROOT)).toMap
    }

    val srcColLookup = srcColumns.map(c => c.toLowerCase(Locale.ROOT) -> c).toMap
    val tgtColLookup = tgtColumns.map(c => c.toLowerCase(Locale.ROOT) -> c).toMap

    val srcPkColsLower: Vector[String] = options.primaryKeyColumns match {
      case Some(explicit) if explicit.nonEmpty =>
        explicit.map(c => validateIdentifier(c, "primaryKeyColumn").toLowerCase(Locale.ROOT))
      case _ =>
        val discovered = discoverPrimaryKeys(srcConn, srcTableNorm)
        require(discovered.nonEmpty, s"source table $srcTableNorm has no primary key; specify primaryKeyColumns explicitly")
        discovered
    }

    val tgtPkColsLower = srcPkColsLower.map(pk => srcToTgtCol.getOrElse(pk, pk))
    srcPkColsLower.foreach { pk =>
      require(srcColLookup.contains(pk), s"primary key column $pk not found in source table $srcTableNorm")
    }
    tgtPkColsLower.foreach { pk =>
      require(tgtColLookup.contains(pk), s"primary key column $pk not found in target table $tgtTableNorm")
    }

    val orderedPairs: Vector[(String, String)] = srcColumns.flatMap { srcActual =>
      val srcLower = srcActual.toLowerCase(Locale.ROOT)
      srcToTgtCol.get(srcLower).map { tgtLower =>
        val tgtActual = tgtColLookup.getOrElse(
          tgtLower,
          throw new IllegalArgumentException(s"projected column $tgtLower missing from target table $tgtTableNorm"))
        srcLower -> tgtActual
      }
    }
    require(orderedPairs.nonEmpty, s"no comparable columns selected between $srcTableNorm and $tgtTableNorm")

    val srcSelectCols = orderedPairs.map { case (srcLower, _) => srcColLookup(srcLower) }
    val tgtSelectCols = orderedPairs.map { case (_, tgtActual) => tgtActual }
    val logicalCols   = orderedPairs.map { case (_, tgtActual) => tgtActual.toLowerCase(Locale.ROOT) }
    val srcPkIndices  = srcPkColsLower.map(pk => orderedPairs.indexWhere(_._1 == pk))
    val tgtPkIndices  = tgtPkColsLower.map(pk => logicalCols.indexOf(pk))
    require(!srcPkIndices.contains(-1) && !tgtPkIndices.contains(-1), "primary key columns must be included in comparison")

    val srcOrderBy = srcPkColsLower.map(pk => quoteIdentifier(srcConn, srcColLookup(pk))).mkString(", ")
    val tgtOrderBy = tgtPkColsLower.map(pk => quoteIdentifier(tgtConn, tgtColLookup(pk))).mkString(", ")

    val srcSql =
      s"SELECT ${srcSelectCols.map(c => quoteIdentifier(srcConn, c)).mkString(", ")} " +
        s"FROM ${quoteIdentifier(srcConn, srcTableNorm)} ORDER BY $srcOrderBy"
    val tgtSql =
      s"SELECT ${tgtSelectCols.map(c => quoteIdentifier(tgtConn, c)).mkString(", ")} " +
        s"FROM ${quoteIdentifier(tgtConn, tgtTableNorm)} ORDER BY $tgtOrderBy"

    Using.resource(prepareStreamingStatement(srcConn, srcSql, options)) { srcPs =>
      Using.resource(prepareStreamingStatement(tgtConn, tgtSql, options)) { tgtPs =>
        Using.resource(srcPs.executeQuery()) { srcRs =>
          Using.resource(tgtPs.executeQuery()) { tgtRs =>
            val srcMeta = srcRs.getMetaData
            val tgtMeta = tgtRs.getMetaData

            var sourceRowCount       = 0L
            var targetRowCount       = 0L
            var missingInTargetCount = 0L
            var extraInTargetCount   = 0L
            var fieldMismatchCount   = 0L
            var firstDiff            = Option.empty[RowDiff]
            val samples              = new ArrayBuffer[RowDiff](math.min(options.maxSampleDiffs, 64))

            def recordDiff(diff: RowDiff): Unit = {
              if (firstDiff.isEmpty) firstDiff = Some(diff)
              if (samples.size < options.maxSampleDiffs) samples += diff
              ()
            }

            def readRow(rs: ResultSet, meta: ResultSetMetaData, pkIndices: Vector[Int]): Option[StreamRow] =
              if (!rs.next()) None
              else {
                val width  = logicalCols.size
                val cells  = new Array[CellValue](width)
                val pkVals = new Array[PkAtom](pkIndices.size)
                var idx    = 0
                while (idx < width) {
                  cells(idx) = extractCell(rs, meta, idx + 1)
                  idx += 1
                }
                var p = 0
                while (p < pkIndices.size) {
                  val colIdx = pkIndices(p)
                  pkVals(p) = extractPkAtom(rs, meta, colIdx + 1, cells(colIdx))
                  p += 1
                }
                Some(StreamRow(PkTuple(tgtPkColsLower, pkVals.toVector), cells))
              }

            var srcOpt = readRow(srcRs, srcMeta, srcPkIndices)
            var tgtOpt = readRow(tgtRs, tgtMeta, tgtPkIndices)
            var prevSrcPk = Option.empty[PkTuple]
            var prevTgtPk = Option.empty[PkTuple]

            while (srcOpt.isDefined || tgtOpt.isDefined) {
              (srcOpt, tgtOpt) match {
                case (Some(sRow), None) =>
                  ensureMonotonic("source", prevSrcPk, sRow.pk)
                  prevSrcPk = Some(sRow.pk)
                  sourceRowCount += 1L
                  missingInTargetCount += 1L
                  recordDiff(MissingInTarget(sRow.pk.render))
                  srcOpt = readRow(srcRs, srcMeta, srcPkIndices)

                case (None, Some(tRow)) =>
                  ensureMonotonic("target", prevTgtPk, tRow.pk)
                  prevTgtPk = Some(tRow.pk)
                  targetRowCount += 1L
                  extraInTargetCount += 1L
                  recordDiff(ExtraInTarget(tRow.pk.render))
                  tgtOpt = readRow(tgtRs, tgtMeta, tgtPkIndices)

                case (Some(sRow), Some(tRow)) =>
                  ensureMonotonic("source", prevSrcPk, sRow.pk)
                  ensureMonotonic("target", prevTgtPk, tRow.pk)
                  val cmp = PkTuple.compare(sRow.pk, tRow.pk)
                  if (cmp < 0) {
                    prevSrcPk = Some(sRow.pk)
                    sourceRowCount += 1L
                    missingInTargetCount += 1L
                    recordDiff(MissingInTarget(sRow.pk.render))
                    srcOpt = readRow(srcRs, srcMeta, srcPkIndices)
                  } else if (cmp > 0) {
                    prevTgtPk = Some(tRow.pk)
                    targetRowCount += 1L
                    extraInTargetCount += 1L
                    recordDiff(ExtraInTarget(tRow.pk.render))
                    tgtOpt = readRow(tgtRs, tgtMeta, tgtPkIndices)
                  } else {
                    prevSrcPk = Some(sRow.pk)
                    prevTgtPk = Some(tRow.pk)
                    sourceRowCount += 1L
                    targetRowCount += 1L
                    var cIdx = 0
                    while (cIdx < logicalCols.size) {
                      val sv = sRow.cells(cIdx)
                      val tv = tRow.cells(cIdx)
                      if (sv != tv) {
                        fieldMismatchCount += 1L
                        recordDiff(FieldMismatch(sRow.pk.render, logicalCols(cIdx), sv, tv))
                      }
                      cIdx += 1
                    }
                    srcOpt = readRow(srcRs, srcMeta, srcPkIndices)
                    tgtOpt = readRow(tgtRs, tgtMeta, tgtPkIndices)
                  }

                case (None, None) =>
                  ()
              }
            }

            val elapsedMs = math.max(1L, (System.nanoTime() - startedNanos) / 1000000L)
            TableReconcileResult(
              sourceTable = srcTableNorm,
              targetTable = tgtTableNorm,
              primaryKeyColumns = tgtPkColsLower,
              comparedColumns = logicalCols,
              sourceRowCount = sourceRowCount,
              targetRowCount = targetRowCount,
              missingInTargetCount = missingInTargetCount,
              extraInTargetCount = extraInTargetCount,
              fieldMismatchCount = fieldMismatchCount,
              firstDiff = firstDiff,
              sampleDiffs = samples.toVector,
              elapsedMs = elapsedMs,
              runId = options.runId,
              cutMarker = options.cutMarker
            )
          }
        }
      }
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Internal streaming row, primary key comparison, and canonical SQL cell extraction
  // -----------------------------------------------------------------------------------------------

  private final case class StreamRow(pk: PkTuple, cells: Array[CellValue])

  private sealed trait PkAtom
  private case object PkNull extends PkAtom
  private final case class PkNumber(value: JBigDecimal) extends PkAtom
  private final case class PkBoolean(value: Boolean) extends PkAtom
  private final case class PkBinary(bytes: Array[Byte]) extends PkAtom
  private final case class PkText(value: String) extends PkAtom

  private final case class PkTuple(columns: Vector[String], values: Vector[PkAtom]) {
    def render: String =
      columns.zip(values).map { case (col, atom) =>
        val rendered = atom match {
          case PkNull       => "NULL"
          case PkNumber(n)  => normalizeDecimal(n)
          case PkBoolean(b) => b.toString
          case PkBinary(bs) => toHex(bs)
          case PkText(s)    => s
        }
        s"$col=$rendered"
      }.mkString(",")
  }

  private object PkTuple {
    def compare(left: PkTuple, right: PkTuple): Int = {
      var i = 0
      val len = math.min(left.values.size, right.values.size)
      while (i < len) {
        val c = compareAtom(left.values(i), right.values(i))
        if (c != 0) return c
        i += 1
      }
      Integer.compare(left.values.size, right.values.size)
    }

    private def compareAtom(a: PkAtom, b: PkAtom): Int = (a, b) match {
      case (PkNull, PkNull)             => 0
      case (PkNull, _)                  => -1
      case (_, PkNull)                  => 1
      case (PkNumber(x), PkNumber(y))   => x.compareTo(y)
      case (PkBoolean(x), PkBoolean(y)) => java.lang.Boolean.compare(x, y)
      case (PkBinary(x), PkBinary(y))   => compareUnsignedBytes(x, y)
      case (PkText(x), PkText(y))       => x.compareTo(y)
      case (x, y)                       => atomFallbackString(x).compareTo(atomFallbackString(y))
    }

    private def compareUnsignedBytes(x: Array[Byte], y: Array[Byte]): Int = {
      val len = math.min(x.length, y.length)
      var i = 0
      while (i < len) {
        val c = Integer.compare(x(i) & 0xff, y(i) & 0xff)
        if (c != 0) return c
        i += 1
      }
      Integer.compare(x.length, y.length)
    }

    private def atomFallbackString(atom: PkAtom): String = atom match {
      case PkNull       => ""
      case PkNumber(n)  => normalizeDecimal(n)
      case PkBoolean(b) => b.toString
      case PkBinary(bs) => toHex(bs)
      case PkText(s)    => s
    }
  }

  private def ensureMonotonic(side: String, prev: Option[PkTuple], current: PkTuple): Unit =
    prev.foreach { p =>
      val cmp = PkTuple.compare(p, current)
      require(
        cmp < 0,
        s"non-monotonic primary key order on $side cursor: previous=${p.render}, current=${current.render}"
      )
    }

  private def configureReadOnlySnapshot(conn: Connection): Unit = {
    conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
    conn.setReadOnly(true)
    conn.setAutoCommit(false)
  }

  private def isMySql(conn: Connection): Boolean =
    Option(conn.getMetaData.getDatabaseProductName).exists(_.equalsIgnoreCase("MySQL"))

  private def prepareStreamingStatement(
      conn: Connection,
      sql: String,
      options: ReconcileOptions): java.sql.PreparedStatement = {
    val ps = conn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)
    ps.setFetchSize(if (isMySql(conn)) Integer.MIN_VALUE else options.fetchSize)
    ps.setQueryTimeout(options.queryTimeoutSeconds)
    ps
  }

  private def validateIdentifier(id: String, label: String): String = {
    require(id != null && id.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid $label identifier: $id")
    id
  }

  private def quoteIdentifier(conn: Connection, id: String): String = {
    val q = Option(conn.getMetaData.getIdentifierQuoteString).map(_.trim).filter(_.nonEmpty).getOrElse("\"")
    s"$q$id$q"
  }

  private def discoverPrimaryKeys(conn: Connection, table: String): Vector[String] = {
    val candidates = Vector(table, table.toLowerCase(Locale.ROOT), table.toUpperCase(Locale.ROOT)).distinct
    candidates.iterator
      .map { name =>
        Using.resource(conn.getMetaData.getPrimaryKeys(conn.getCatalog, conn.getSchema, name)) { rs =>
          val builder = Vector.newBuilder[(Int, String)]
          while (rs.next()) {
            builder += (rs.getInt("KEY_SEQ") -> rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT))
          }
          builder.result().sortBy(_._1).map(_._2)
        }
      }
      .find(_.nonEmpty)
      .getOrElse(Vector.empty)
  }

  private def discoverColumns(conn: Connection, table: String): Vector[String] =
    Using.resource(conn.prepareStatement(s"SELECT * FROM ${quoteIdentifier(conn, table)} WHERE 1 = 0")) { ps =>
      Using.resource(ps.executeQuery()) { rs =>
        val meta = rs.getMetaData
        val count = meta.getColumnCount
        val builder = Vector.newBuilder[String]
        var i = 1
        while (i <= count) {
          builder += meta.getColumnLabel(i)
          i += 1
        }
        builder.result()
      }
    }

  private[verify] def extractCell(rs: ResultSet, meta: ResultSetMetaData, columnIndex: Int): CellValue = {
    val raw = rs.getObject(columnIndex)
    if (raw == null || rs.wasNull()) return SqlNull

    val jdbcType = meta.getColumnType(columnIndex)
    val isMultiBit =
      jdbcType == Types.BIT && (try meta.getPrecision(columnIndex) > 1
      catch { case NonFatal(_) => false })

    if (isMultiBit) {
      val bytes = rs.getBytes(columnIndex)
      if (bytes == null) SqlNull else SqlValue(toHex(bytes), "binary")
    } else {
      jdbcType match {
        case Types.BOOLEAN | Types.BIT =>
          SqlValue(rs.getBoolean(columnIndex).toString, "boolean")

        case Types.TINYINT | Types.SMALLINT | Types.INTEGER | Types.BIGINT | Types.NUMERIC | Types.DECIMAL =>
          val bd = rs.getBigDecimal(columnIndex)
          if (bd == null) SqlNull else SqlValue(normalizeDecimal(bd), "number")

        case Types.FLOAT | Types.REAL | Types.DOUBLE =>
          val d = rs.getDouble(columnIndex)
          val normalized =
            if (d.isNaN) "NaN"
            else if (d.isPosInfinity) "Infinity"
            else if (d.isNegInfinity) "-Infinity"
            else normalizeDecimal(JBigDecimal.valueOf(d))
          SqlValue(normalized, "number")

        case Types.BINARY | Types.VARBINARY | Types.LONGVARBINARY | Types.BLOB =>
          val bytes = rs.getBytes(columnIndex)
          if (bytes == null) SqlNull else SqlValue(toHex(bytes), "binary")

        case Types.TIMESTAMP | Types.TIMESTAMP_WITH_TIMEZONE =>
          val ts = rs.getTimestamp(columnIndex)
          if (ts == null) SqlNull
          else SqlValue(ts.toLocalDateTime.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME), "timestamp")

        case Types.DATE =>
          val d = rs.getDate(columnIndex)
          if (d == null) SqlNull else SqlValue(d.toLocalDate.toString, "date")

        case Types.TIME | Types.TIME_WITH_TIMEZONE =>
          val t = rs.getTime(columnIndex)
          if (t == null) SqlNull else SqlValue(t.toLocalTime.toString, "time")

        case Types.CHAR | Types.VARCHAR | Types.LONGVARCHAR | Types.NCHAR | Types.NVARCHAR | Types.LONGNVARCHAR |
            Types.CLOB | Types.NCLOB =>
          val str = rs.getString(columnIndex)
          if (str == null) SqlNull else SqlValue(str, "string")

        case _ =>
          raw match {
            case b: Array[Byte]       => SqlValue(toHex(b), "binary")
            case b: java.lang.Boolean => SqlValue(b.booleanValue().toString, "boolean")
            case n: JBigDecimal       => SqlValue(normalizeDecimal(n), "number")
            case n: java.lang.Number  => SqlValue(normalizeDecimal(new JBigDecimal(n.toString)), "number")
            case other                => SqlValue(other.toString, "string")
          }
      }
    }
  }

  private def extractPkAtom(
      rs: ResultSet,
      meta: ResultSetMetaData,
      columnIndex: Int,
      cell: CellValue): PkAtom = cell match {
    case SqlNull => PkNull
    case SqlValue(norm, "number") =>
      try PkNumber(new JBigDecimal(norm))
      catch { case NonFatal(_) => PkText(norm) }
    case SqlValue(norm, "boolean") =>
      PkBoolean(norm == "true")
    case SqlValue(_, "binary") =>
      val bytes = rs.getBytes(columnIndex)
      if (bytes == null) PkNull else PkBinary(bytes)
    case SqlValue(norm, _) =>
      val jdbcType = meta.getColumnType(columnIndex)
      jdbcType match {
        case Types.TINYINT | Types.SMALLINT | Types.INTEGER | Types.BIGINT | Types.NUMERIC | Types.DECIMAL =>
          val bd = rs.getBigDecimal(columnIndex)
          if (bd == null) PkNull else PkNumber(bd)
        case _ =>
          PkText(norm)
      }
  }

  private[verify] def normalizeDecimal(bd: JBigDecimal): String = {
    val stripped = bd.stripTrailingZeros()
    if (stripped.compareTo(JBigDecimal.ZERO) == 0) "0"
    else stripped.toPlainString
  }

  private[verify] def toHex(bytes: Array[Byte]): String = {
    val chars = new Array[Char](bytes.length * 2)
    val hex   = "0123456789abcdef"
    var i     = 0
    while (i < bytes.length) {
      val v = bytes(i) & 0xff
      chars(i * 2) = hex.charAt(v >>> 4)
      chars(i * 2 + 1) = hex.charAt(v & 0x0f)
      i += 1
    }
    new String(chars)
  }
}

/**
 * Deterministic test fixture generator for repeatable v1.0 baseline workloads (B1.1).
 *
 * All key layouts, probe increments, same-key multi-updates, and cross-range key migrations are
 * derived purely from `(seed, runId)` so independent runs change only `runId` and any committed
 * transaction's before/after row image can be reconstructed offline.
 */
object ReconcileDatasetGenerator {

  sealed trait MutationKind {
    def wire: String
  }
  case object Seed               extends MutationKind { override val wire = "SEED" }
  case object ProbeInsert        extends MutationKind { override val wire = "PROBE_INSERT" }
  case object Insert             extends MutationKind { override val wire = "INSERT" }
  case object Update             extends MutationKind { override val wire = "UPDATE" }
  case object Delete             extends MutationKind { override val wire = "DELETE" }
  case object SameKeyMultiUpdate extends MutationKind { override val wire = "SAME_KEY_MULTI_UPDATE" }
  case object KeyMigration       extends MutationKind { override val wire = "KEY_MIGRATION" }
  case object TerminalNoFollowUp extends MutationKind { override val wire = "TERMINAL_NO_FOLLOW_UP" }

  final case class RowImage(
      id: Long,
      runId: String,
      tag: String,
      amount: BigDecimal,
      note: Option[String],
      active: Boolean) {
    def toJsObject: JsObject = JsObject(
      "id"     -> JsNumber(id),
      "runId"  -> JsString(runId),
      "tag"    -> JsString(tag),
      "amount" -> JsString(amount.bigDecimal.stripTrailingZeros().toPlainString),
      "note"   -> note.map(JsString(_)).getOrElse[JsValue](JsNull),
      "active" -> JsBoolean(active)
    )
  }

  final case class DatasetOperation(
      txSeq: Long,
      table: String,
      kind: MutationKind,
      key: Long,
      newKey: Option[Long],
      before: Option[RowImage],
      after: Option[RowImage],
      marker: String) {
    def toJsObject: JsObject = JsObject(
      "txSeq"  -> JsNumber(txSeq),
      "table"  -> JsString(table),
      "kind"   -> JsString(kind.wire),
      "key"    -> JsNumber(key),
      "newKey" -> newKey.map(JsNumber(_)).getOrElse[JsValue](JsNull),
      "before" -> before.map(_.toJsObject).getOrElse[JsValue](JsNull),
      "after"  -> after.map(_.toJsObject).getOrElse[JsValue](JsNull),
      "marker" -> JsString(marker)
    )
  }

  /** Generates `count` strictly increasing non-contiguous keys (default 30,001 for B1.1 table `orders_06`). */
  def generateNonContiguousKeys(seed: Long, count: Int = 30001, startKey: Long = 1000L): Vector[Long] = {
    require(count > 0, "count must be positive")
    val rng = new scala.util.Random(seed)
    val builder = Vector.newBuilder[Long]
    builder.sizeHint(count)
    var cursor = startKey
    var i = 0
    while (i < count) {
      builder += cursor
      cursor += (2L + rng.nextInt(16).toLong)
      i += 1
    }
    builder.result()
  }

  /** Builds deterministic initial seed rows for a table, varying only `runId` across executions. */
  def generateSeedRows(runId: String, seed: Long, keys: Vector[Long]): Vector[RowImage] = {
    val rng = new scala.util.Random(seed ^ 0x517cc1b727220a95L)
    keys.map { k =>
      val cents = 100 + rng.nextInt(99000)
      val amount = BigDecimal(cents) / BigDecimal(100)
      val note: Option[String] = (rng.nextInt(4)) match {
        case 0 => None
        case 1 => Some("")
        case _ => Some(s"seed-$k")
      }
      RowImage(
        id = k,
        runId = runId,
        tag = s"seed:$runId:$k",
        amount = amount,
        note = note,
        active = rng.nextBoolean()
      )
    }
  }

  /** Builds monotonically increasing per-second probe operations (B1.1 tables `orders_04` / `orders_05`). */
  def generateProbeSequence(
      runId: String,
      table: String,
      startKey: Long,
      count: Int): Vector[DatasetOperation] = {
    require(count > 0, "count must be positive")
    (0 until count).map { idx =>
      val key = startKey + idx.toLong
      val seq = idx.toLong + 1L
      val row = RowImage(
        id = key,
        runId = runId,
        tag = s"probe:$runId:$table:$seq",
        amount = BigDecimal(seq) + BigDecimal("0.25"),
        note = Some(s"probe-$seq"),
        active = true
      )
      DatasetOperation(
        txSeq = seq,
        table = table,
        kind = ProbeInsert,
        key = key,
        newKey = None,
        before = None,
        after = Some(row),
        marker = s"probe:$runId:$table:$seq"
      )
    }.toVector
  }

  /**
   * Generates a deterministic transaction log covering insert, update, delete, same-key
   * multi-update, primary-key migration to an unoccupied key, and a terminal marker with no
   * follow-up writes.
   */
  def generateMutationFixture(
      runId: String,
      table: String,
      seed: Long,
      seedRows: Vector[RowImage]): Vector[DatasetOperation] = {
    require(seedRows.size >= 5, "mutation fixture requires at least 5 seed rows")
    val rng = new scala.util.Random(seed ^ 0x9e3779b97f4a7c15L)
    val state = scala.collection.mutable.LinkedHashMap.from(seedRows.map(r => r.id -> r))
    val maxSeedKey = seedRows.iterator.map(_.id).max
    val ops = Vector.newBuilder[DatasetOperation]
    var txSeq = 0L

    def nextSeq(): Long = {
      txSeq += 1L
      txSeq
    }

    // 1. Fresh INSERT on an unoccupied key above the seed range.
    val insertKey = maxSeedKey + 10L
    val insertedRow = RowImage(
      id = insertKey,
      runId = runId,
      tag = s"insert:$runId:$insertKey",
      amount = BigDecimal("415.75"),
      note = Some(""),
      active = true
    )
    state.put(insertKey, insertedRow)
    val s1 = nextSeq()
    ops += DatasetOperation(s1, table, Insert, insertKey, None, None, Some(insertedRow), s"ins:$runId:$s1")

    // 2. Single UPDATE toggling NULL -> non-empty note.
    val updateTarget = seedRows(0)
    val updatedRow = updateTarget.copy(
      tag = s"update:$runId:${updateTarget.id}",
      amount = updateTarget.amount + BigDecimal("12.50"),
      note = if (updateTarget.note.isEmpty) Some("updated-from-null") else None,
      active = !updateTarget.active
    )
    state.put(updateTarget.id, updatedRow)
    val s2 = nextSeq()
    ops += DatasetOperation(
      s2,
      table,
      Update,
      updateTarget.id,
      None,
      Some(updateTarget),
      Some(updatedRow),
      s"upd:$runId:$s2"
    )

    // 3. Same-key multi-update (3 consecutive deterministic updates on the same primary key).
    val multiKey = seedRows(1).id
    var currentMulti = state(multiKey)
    (1 to 3).foreach { step =>
      val nextMulti = currentMulti.copy(
        tag = s"multi:$runId:$multiKey:step$step",
        amount = currentMulti.amount + BigDecimal(step * 10 + rng.nextInt(5)),
        note = Some(s"multi-step-$step"),
        active = step % 2 == 1
      )
      state.put(multiKey, nextMulti)
      val seq = nextSeq()
      ops += DatasetOperation(
        seq,
        table,
        SameKeyMultiUpdate,
        multiKey,
        None,
        Some(currentMulti),
        Some(nextMulti),
        s"multi:$runId:$multiKey:$step"
      )
      currentMulti = nextMulti
    }

    // 4. Primary-key migration from an existing key to a guaranteed unoccupied destination key.
    val migrateSource = state(seedRows(2).id)
    val migrateDestKey = maxSeedKey + 25L
    require(!state.contains(migrateDestKey), s"migration target key $migrateDestKey is already occupied")
    val migratedRow = migrateSource.copy(
      id = migrateDestKey,
      tag = s"migrate:$runId:${migrateSource.id}->$migrateDestKey",
      note = Some(s"migrated-from-${migrateSource.id}")
    )
    state.remove(migrateSource.id)
    state.put(migrateDestKey, migratedRow)
    val sMig = nextSeq()
    ops += DatasetOperation(
      sMig,
      table,
      KeyMigration,
      migrateSource.id,
      Some(migrateDestKey),
      Some(migrateSource),
      Some(migratedRow),
      s"mig:$runId:${migrateSource.id}:$migrateDestKey"
    )

    // 5. DELETE an existing seed row.
    val deleteTarget = state(seedRows(3).id)
    state.remove(deleteTarget.id)
    val sDel = nextSeq()
    ops += DatasetOperation(
      sDel,
      table,
      Delete,
      deleteTarget.id,
      None,
      Some(deleteTarget),
      None,
      s"del:$runId:$sDel"
    )

    // 6. Terminal marker write with no follow-up mutations.
    val terminalKey = maxSeedKey + 100L
    val terminalRow = RowImage(
      id = terminalKey,
      runId = runId,
      tag = s"terminal:$runId:$terminalKey",
      amount = BigDecimal("0.00"),
      note = None,
      active = false
    )
    state.put(terminalKey, terminalRow)
    val sTerm = nextSeq()
    ops += DatasetOperation(
      sTerm,
      table,
      TerminalNoFollowUp,
      terminalKey,
      None,
      None,
      Some(terminalRow),
      s"term:$runId:$sTerm"
    )

    ops.result()
  }

  /** Replays `ops` onto `seedRows` to compute the authoritative expected post-workload state. */
  def replayExpectedState(seedRows: Vector[RowImage], ops: Vector[DatasetOperation]): Map[Long, RowImage] = {
    val state = scala.collection.mutable.HashMap.from(seedRows.map(r => r.id -> r))
    ops.foreach { op =>
      op.kind match {
        case Delete =>
          state.remove(op.key)
          ()
        case KeyMigration =>
          state.remove(op.key)
          op.after.foreach(row => state.put(row.id, row))
        case _ =>
          op.after.foreach(row => state.put(row.id, row))
      }
    }
    state.toMap
  }

  /** Serializes a deterministic dataset receipt for archival alongside `diff.json`. */
  def toReceiptJson(runId: String, seed: Long, ops: Vector[DatasetOperation]): String =
    JsObject(
      "runId"          -> JsString(runId),
      "seed"           -> JsNumber(seed),
      "operationCount" -> JsNumber(ops.size),
      "operations"     -> JsArray(ops.map(_.toJsObject))
    ).prettyPrint
}
