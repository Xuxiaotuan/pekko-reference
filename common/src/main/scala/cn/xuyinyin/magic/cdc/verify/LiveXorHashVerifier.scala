package cn.xuyinyin.magic.cdc.verify

import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import spray.json._

import java.sql.{Connection, ResultSet, Types}
import java.util.{Base64, Locale}
import scala.util.control.NonFatal

/**
 * Dual-fence online lock-free incremental checksum verifier (`P7`: `LiveXorHashVerifier`).
 *
 * Verifies cryptographic row-by-row equivalence between an active OLTP source table and its
 * replicated target table in $O(1)$ JVM heap (`pageSize = 1,000` streaming cursor) with zero table locks:
 *
 * $$\mathcal{H}_{\text{src}}(R) \oplus \Delta \mathcal{H}_{(R, V_{\text{END}}]} \stackrel{?}{=} \mathcal{H}_{\text{tgt}}(V_{\text{END}})$$
 */
object LiveXorHashVerifier {

  final case class LiveChecksumReport(
      taskId: String,
      sourceTable: String,
      targetTable: String,
      sourceRowsScanned: Long,
      targetRowsScanned: Long,
      deltaGroupsCompensated: Int,
      compensatedSourceDigestHex: String,
      targetDigestHex: String,
      consistent: Boolean,
      elapsedMs: Long) {
    def toJson: JsObject = JsObject(
      "taskId"                     -> JsString(taskId),
      "sourceTable"                -> JsString(sourceTable),
      "targetTable"                -> JsString(targetTable),
      "sourceRowsScanned"          -> JsNumber(sourceRowsScanned),
      "targetRowsScanned"          -> JsNumber(targetRowsScanned),
      "deltaGroupsCompensated"     -> JsNumber(deltaGroupsCompensated),
      "compensatedSourceDigestHex" -> JsString(compensatedSourceDigestHex),
      "targetDigestHex"            -> JsString(targetDigestHex),
      "consistent"                 -> JsBoolean(consistent),
      "elapsedMs"                  -> JsNumber(elapsedMs)
    )
  }

  /** Streams `table` inside a read-only `REPEATABLE READ` snapshot in $O(1)$ heap and computes `(rowCount, XorDigest128)`. */
  def computeStreamingTableDigest(
      openConn: () => Connection,
      table: String,
      projectionOpt: Option[CdcColumnProjection] = None,
      pageSize: Int = 1000): (Long, XorDigest128) = {
    require(table.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid table identifier: $table")
    val conn = openConn()
    try {
      conn.setAutoCommit(false)
      conn.setReadOnly(true)
      try conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
      catch { case NonFatal(_) => () }

      val quote = Option(conn.getMetaData.getIdentifierQuoteString).map(_.trim).filter(_.nonEmpty).getOrElse("\"")
      val ps    = conn.prepareStatement(s"SELECT * FROM $quote$table$quote")
      ps.setFetchSize(math.max(1, pageSize))
      try {
        val rs   = ps.executeQuery()
        val meta = rs.getMetaData
        val nCol = meta.getColumnCount
        var cnt  = 0L
        var acc  = XorDigest128.Zero
        try {
          while (rs.next()) {
            val rowObj = resultSetRowToJson(rs, nCol)
            acc = acc ^ CdcXorHash128.rowDigest(rowObj, projectionOpt)
            cnt += 1L
          }
        } finally rs.close()
        (cnt, acc)
      } finally ps.close()
    } finally {
      try conn.rollback()
      catch { case NonFatal(_) => () }
      try conn.close()
      catch { case NonFatal(_) => () }
    }
  }

  /**
   * Accumulates the homomorphic log delta $\Delta \mathcal{H} = \bigoplus_{g \in (afterSeq, throughSeq]} \Delta h(g)$
   * from `MySQLCaptureStore` (`L`) for `subscriptionId`.
   */
  def computeLogDeltaDigest(
      store: MySQLCaptureStore,
      subscriptionId: String,
      afterSeq: Long,
      throughSeq: Long,
      projectionOpt: Option[CdcColumnProjection] = None): (Int, XorDigest128) =
    if (throughSeq <= afterSeq) (0, XorDigest128.Zero)
    else {
      var cursor = afterSeq
      var groups = 0
      var acc    = XorDigest128.Zero
      var done   = false
      while (!done && cursor < throughSeq) {
        val entries = store.read(subscriptionId, cursor, limit = 256).takeWhile(_.sequence <= throughSeq)
        if (entries.isEmpty) {
          done = true
        } else {
          entries.foreach { entry =>
            entry.group.members.foreach { case (_, env) =>
              acc = acc ^ CdcXorHash128.envelopeDelta(env, projectionOpt)
            }
            groups += 1
            cursor = entry.sequence
          }
          if (entries.size < 256) done = true
        }
      }
      (groups, acc)
    }

  /**
   * Executes online lock-free verification between `sourceTable` (compensated by `(srcReadSeq, targetAppliedSeq]`
   * log delta when provided) and `targetTable`.
   */
  def verifyOnline(
      taskId: String,
      openSource: () => Connection,
      sourceTable: String,
      openTarget: () => Connection,
      targetTable: String,
      projectionOpt: Option[CdcColumnProjection] = None,
      deltaWindowOpt: Option[(MySQLCaptureStore, String, Long, Long)] = None): LiveChecksumReport = {
    val t0                   = System.nanoTime()
    val (srcRows, srcDigest) = computeStreamingTableDigest(openSource, sourceTable, projectionOpt)
    val (deltaGroups, deltaDigest) = deltaWindowOpt match {
      case Some((store, subId, afterSeq, throughSeq)) =>
        computeLogDeltaDigest(store, subId, afterSeq, throughSeq, projectionOpt)
      case None =>
        (0, XorDigest128.Zero)
    }
    val compensated         = srcDigest ^ deltaDigest
    val (tgtRows, tgtDigest) = computeStreamingTableDigest(openTarget, targetTable, None)
    val elapsedMs           = math.max(1L, (System.nanoTime() - t0) / 1000000L)
    LiveChecksumReport(
      taskId = taskId,
      sourceTable = sourceTable,
      targetTable = targetTable,
      sourceRowsScanned = srcRows,
      targetRowsScanned = tgtRows,
      deltaGroupsCompensated = deltaGroups,
      compensatedSourceDigestHex = compensated.toHex,
      targetDigestHex = tgtDigest.toHex,
      consistent = compensated == tgtDigest,
      elapsedMs = elapsedMs
    )
  }

  private def resultSetRowToJson(rs: ResultSet, colCount: Int): JsObject = {
    val meta   = rs.getMetaData
    val fields = Map.newBuilder[String, JsValue]
    var i      = 1
    while (i <= colCount) {
      val name     = meta.getColumnLabel(i)
      val jdbcType = meta.getColumnType(i)
      val raw      = rs.getObject(i)
      val jsVal: JsValue =
        if (raw == null || rs.wasNull()) JsNull
        else
          jdbcType match {
            case Types.BOOLEAN | Types.BIT =>
              JsBoolean(rs.getBoolean(i))
            case Types.TINYINT | Types.SMALLINT | Types.INTEGER | Types.BIGINT =>
              JsNumber(BigDecimal(rs.getBigDecimal(i)))
            case Types.NUMERIC | Types.DECIMAL | Types.FLOAT | Types.REAL | Types.DOUBLE =>
              JsNumber(BigDecimal(rs.getBigDecimal(i)))
            case Types.BINARY | Types.VARBINARY | Types.LONGVARBINARY | Types.BLOB =>
              val bytes = rs.getBytes(i)
              JsString(Base64.getEncoder.encodeToString(bytes))
            case _ =>
              raw match {
                case b: Array[Byte] => JsString(Base64.getEncoder.encodeToString(b))
                case b: java.lang.Boolean => JsBoolean(b.booleanValue())
                case n: java.math.BigDecimal => JsNumber(BigDecimal(n))
                case n: java.lang.Number => JsNumber(BigDecimal(n.toString))
                case other => JsString(other.toString)
              }
          }
      fields += (name.toLowerCase(Locale.ROOT) -> jsVal)
      i += 1
    }
    JsObject(fields.result())
  }
}
