package cn.xuyinyin.magic.cdc.verify

import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import spray.json._

import java.sql.{Connection, ResultSet, Types}
import java.util.{Base64, Locale}
import java.util.concurrent.{CompletableFuture, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.Using
import scala.util.control.NonFatal

/** Independent JDBC checksum scans and digest algebra for retained capture log intervals. */
object LiveXorHashVerifier {

  final case class LiveChecksumReport(
      taskId: String,
      sourceTable: String,
      targetTable: String,
      sourceRowsScanned: Long,
      targetRowsScanned: Long,
      sourceDigestHex: String,
      targetDigestHex: String,
      elapsedMs: Long,
      cut: Option[(String, Long)] = None,
      differences: Option[JsObject] = None) {
    private val consistent = sourceRowsScanned == targetRowsScanned && sourceDigestHex == targetDigestHex
    def toJson: JsObject = JsObject(
      "taskId"                     -> JsString(taskId),
      "sourceTable"                -> JsString(sourceTable),
      "targetTable"                -> JsString(targetTable),
      "sourceRowsScanned"          -> JsNumber(sourceRowsScanned),
      "targetRowsScanned"          -> JsNumber(targetRowsScanned),
      "deltaGroupsCompensated"     -> JsNumber(0),
      "sourceDigestHex"            -> JsString(sourceDigestHex),
      "compensatedSourceDigestHex" -> JsNull,
      "targetDigestHex"            -> JsString(targetDigestHex),
      "status"                     -> JsString(if (cut.isDefined) "verified" else "evidence_incomplete"),
      "reason"                     -> (if (cut.isDefined) JsNull else JsString("SAME_CUT_NOT_ESTABLISHED")),
      "consistent"                 -> cut.fold[JsValue](JsNull)(_ => JsBoolean(consistent)),
      "fenceId"                    -> cut.fold[JsValue](JsNull)(x => JsString(x._1)),
      "fenceSequence"              -> cut.fold[JsValue](JsNull)(x => JsNumber(x._2)),
      "differences"                -> differences.getOrElse[JsValue](JsNull),
      "elapsedMs"                  -> JsNumber(elapsedMs)
    )
  }

  /** Streams `table` inside a read-only `REPEATABLE READ` snapshot in $O(1)$ heap and computes `(rowCount, XorDigest128)`. */
  def computeStreamingTableDigest(
      openConn: () => Connection,
      table: String,
      projectionOpt: Option[CdcColumnProjection] = None,
      pageSize: Int = 1000): (Long, XorDigest128) = {
    Using.resource(openConn()) { conn =>
      configureSnapshot(conn)
      scan(conn, quoted(conn, table), projectionOpt, pageSize, CdcXorHash128.rowDigest)
    }
  }

  private def quoted(conn: Connection, table: String): String = {
    require(table.matches("[A-Za-z_][A-Za-z0-9_]*"), s"invalid table identifier: $table")
    val quote = conn.getMetaData.getIdentifierQuoteString.trim
    s"$quote$table$quote"
  }

  private def mysql(conn: Connection): Boolean = conn.getMetaData.getDatabaseProductName == "MySQL"

  private def configureSnapshot(conn: Connection): Unit = {
    conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
    conn.setReadOnly(true)
    conn.setAutoCommit(false)
  }

  private def execute(conn: Connection, sql: String): Unit =
    Using.resource(conn.createStatement()) { statement =>
      statement.setQueryTimeout(4)
      statement.execute(sql)
      ()
    }

  private def scan(
      conn: Connection,
      table: String,
      projection: Option[CdcColumnProjection],
      pageSize: Int,
      hash: (JsObject, Option[CdcColumnProjection]) => XorDigest128): (Long, XorDigest128) =
    Using.resource(conn.prepareStatement(s"SELECT * FROM $table", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) { ps =>
      ps.setFetchSize(if (mysql(conn)) Integer.MIN_VALUE else math.max(1, pageSize))
      ps.setQueryTimeout(30)
      Using.resource(ps.executeQuery()) { rs =>
        val columns = rs.getMetaData.getColumnCount
        var count = 0L
        var digest = XorDigest128.Zero
        while (rs.next()) {
          digest = digest ^ hash(resultSetRowToJson(rs, columns), projection)
          count += 1L
        }
        (count, digest)
      }
    }

  // Only diagnose bounded mismatches while BOTH original views are open. Compare
  // exact projected keys rather than imposing a JVM sort on database collations.
  // Return aggregate counts, never raw keys or column values.
  private[verify] def diagnose(
      src: Connection, tgt: Connection, source: String, target: String,
      projection: Option[CdcColumnProjection]): JsObject = {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
    var remaining = 4L * 1024 * 1024
    def keys(c: Connection, table: String): Vector[String] =
      Using.resource(c.getMetaData.getPrimaryKeys(c.getCatalog, c.getSchema, table)) { rs =>
        val names = Vector.newBuilder[(Int, String)]
        while (rs.next()) names += rs.getInt("KEY_SEQ") -> rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT)
        names.result().sortBy(_._1).map(_._2)
      }
    val pk = keys(tgt, target)
    val expected = keys(src, source).map(name => projection.flatMap(_.renameColumns.get(name))
      .getOrElse(name).toLowerCase(Locale.ROOT))
    require(pk.nonEmpty && expected == pk, "incompatible verification keys")
    def read(c: Connection, table: String, proj: Option[CdcColumnProjection]): Map[Vector[JsValue], JsObject] =
      Using.resource(c.prepareStatement("SELECT * FROM " + quoted(c, table),
        ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) { q =>
        q.setQueryTimeout(5)
        q.setFetchSize(if (mysql(c)) Integer.MIN_VALUE else 128)
        Using.resource(q.executeQuery()) { rs =>
          val rows = scala.collection.mutable.Map.empty[Vector[JsValue], JsObject]
          val width = rs.getMetaData.getColumnCount
          while (rs.next()) {
            require(rows.size < 4096 && System.nanoTime() < deadline, "verification diagnostic limit")
            val row = CdcXorHash128.snapshotRow(resultSetRowToJson(rs, width), proj)
            remaining -= row.compactPrint.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
            require(remaining >= 0L, "verification diagnostic byte limit")
            require(rows.put(pk.map(row.fields), row).isEmpty, "ambiguous verification key")
          }
          rows.toMap
        }
      }
    val left = read(src, source, projection)
    val right = read(tgt, target, None)
    val changed = left.keySet.intersect(right.keySet).filter(k => left(k) != right(k))
    val columns = changed.iterator.flatMap { k =>
      val a = left(k).fields
      val b = right(k).fields
      (a.keySet ++ b.keySet).filter(col => a.get(col) != b.get(col))
    }.toSet.toVector.sorted
    JsObject("complete" -> JsBoolean(true),
      "missing" -> JsNumber((left.keySet -- right.keySet).size),
      "extra" -> JsNumber((right.keySet -- left.keySet).size),
      "changed" -> JsNumber(changed.size),
      "changedColumns" -> JsArray(columns.take(64).map(JsString(_))),
      "columnsTruncated" -> JsBoolean(columns.size > 64))
  }

  private def requireSnapshotTable(conn: Connection, table: String): Unit = {
    val sql =
      if (mysql(conn))
        "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=? AND engine='InnoDB'"
      else {
        require(conn.getMetaData.getDatabaseProductName == "PostgreSQL" && conn.getSchema == "public",
          "verification requires a public PostgreSQL relation")
        """SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
          |WHERE n.nspname='public' AND c.relname=? AND c.relkind='r' AND c.relpersistence='p'
          |AND NOT EXISTS (SELECT 1 FROM pg_inherits i WHERE c.oid IN (i.inhparent,i.inhrelid))""".stripMargin
      }
    Using.resource(conn.prepareStatement(sql)) { ps =>
      ps.setQueryTimeout(4)
      ps.setString(1, table)
      Using.resource(ps.executeQuery())(rs => require(rs.next(), "verification requires a transactional base table"))
    }
  }

  /**
   * Block writes to the source table only while binding the two MVCC readers to a covered source marker.
   * Source and target scans run after the lock connection is physically closed.
   */
  private[cdc] def verifyAtCut(
      taskId: String,
      sourceTable: String,
      targetTable: String,
      openSource: () => Connection,
      openTarget: () => Connection,
      projection: Option[CdcColumnProjection],
      fenceId: String,
      requestFence: () => Unit,
      appliedCut: () => Option[Long],
      stillCurrent: () => Boolean): Option[LiveChecksumReport] = {
    val started = System.nanoTime()
    Using.resource(openSource()) { src =>
      Using.resource(openTarget()) { tgt =>
        val srcTable = quoted(src, sourceTable)
        val tgtTable = quoted(tgt, targetTable)
        requireSnapshotTable(src, sourceTable)
        requireSnapshotTable(tgt, targetTable)
        val cut = Using.resource(openSource()) { lock =>
          val alive = new AtomicBoolean(true)
          val watchdog = new CompletableFuture[Unit]()
          watchdog.completeOnTimeout((), 5L, TimeUnit.SECONDS).thenRun(() => {
            if (alive.compareAndSet(true, false)) lock.abort((r: Runnable) => r.run())
          })
          try {
            val isMysql = mysql(lock)
            if (isMysql) execute(lock, "SET SESSION lock_wait_timeout=2, innodb_lock_wait_timeout=2")
            lock.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
            lock.setAutoCommit(false)
            if (isMysql) {
              // A complete primary-index locking read takes InnoDB shared next-key locks,
              // including the final gap. Consume the cursor before opening the source snapshot.
              requireSnapshotTable(lock, sourceTable)
              Using.resource(lock.createStatement()) { statement =>
                statement.setQueryTimeout(4)
                statement.setFetchSize(Integer.MIN_VALUE)
                Using.resource(statement.executeQuery(s"SELECT 1 FROM $srcTable FORCE INDEX (PRIMARY) FOR SHARE")) { rows =>
                  while (rows.next() && alive.get()) ()
                }
              }
              requireSnapshotTable(lock, sourceTable)
            } else {
              execute(lock, "SET LOCAL lock_timeout='2s'")
              execute(lock, s"LOCK TABLE $srcTable IN SHARE MODE")
            }
            if (!alive.get()) throw new java.sql.SQLTimeoutException("source snapshot lock expired")
            configureSnapshot(src)
            execute(src, s"SELECT 1 FROM $srcTable LIMIT 1")
            requireSnapshotTable(src, sourceTable)
            requestFence()
            var position = appliedCut()
            while (alive.get() && position.isEmpty) {
              Thread.sleep(25)
              position = appliedCut()
            }
            if (position.nonEmpty && alive.get() && stillCurrent()) {
              configureSnapshot(tgt)
              execute(tgt, s"SELECT 1 FROM $tgtTable LIMIT 1")
              requireSnapshotTable(tgt, targetTable)
              execute(lock, "SELECT 1")
              if (stillCurrent() && alive.compareAndSet(true, false)) position else None
            } else None
          } finally {
            alive.set(false)
            watchdog.cancel(false)
          }
        }
        cut.map { sequence =>
          val (srcRows, srcDigest) = scan(src, srcTable, projection, 1000, CdcXorHash128.snapshotRowDigest)
          val (tgtRows, tgtDigest) = scan(tgt, tgtTable, None, 1000, CdcXorHash128.snapshotRowDigest)
          def incomplete(reason: String) = JsObject("complete" -> JsBoolean(false), "reason" -> JsString(reason))
          val differences =
            if (srcRows == tgtRows && srcDigest == tgtDigest) None
            else if (math.max(srcRows, tgtRows) > 4096L) Some(incomplete("ROW_LIMIT"))
            else Some(try diagnose(src, tgt, sourceTable, targetTable, projection)
              catch { case NonFatal(_) => incomplete("DIAGNOSTIC_UNAVAILABLE") })
          require(stillCurrent(), "task changed during verification")
          LiveChecksumReport(taskId, sourceTable, targetTable, srcRows, tgtRows, srcDigest.toHex, tgtDigest.toHex,
            math.max(1L, (System.nanoTime() - started) / 1000000L), Some(fenceId -> sequence), differences)
        }
      }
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

  /** The two JDBC read views have no shared replication position. Their digests are diagnostic only. */
  def verifyOnline(
      taskId: String,
      openSource: () => Connection,
      sourceTable: String,
      openTarget: () => Connection,
      targetTable: String,
      projectionOpt: Option[CdcColumnProjection] = None): LiveChecksumReport = {
    val t0                   = System.nanoTime()
    val (srcRows, srcDigest) = computeStreamingTableDigest(openSource, sourceTable, projectionOpt)
    val (tgtRows, tgtDigest) = computeStreamingTableDigest(openTarget, targetTable, None)
    val elapsedMs           = math.max(1L, (System.nanoTime() - t0) / 1000000L)
    LiveChecksumReport(
      taskId = taskId,
      sourceTable = sourceTable,
      targetTable = targetTable,
      sourceRowsScanned = srcRows,
      targetRowsScanned = tgtRows,
      sourceDigestHex = srcDigest.toHex,
      targetDigestHex = tgtDigest.toHex,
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
      // A multi-bit `BIT(n)` column must not be read as a boolean: MySQL reports `BIT(1)` and `BIT(8)` with the same
      // `jdbcType`, type name and `columnClassName`, and only the precision differs. Reading with `getBoolean` maps
      // 1, 2, 7 and 255 all to `true`, so a bitmap drifting from 2 to 7 would verify as unchanged - the checksum
      // would confirm the wrong thing. Confirmed against the real server: `BIT(8)` holding those four values reads
      // back as `true` four times.
      //
      // Carrying the bytes keeps the width and matches the convention used for binary columns below.
      val isMultiBit =
        jdbcType == Types.BIT && (try meta.getPrecision(i) catch { case NonFatal(_) => 1 }) > 1
      val raw      = rs.getObject(i)
      val jsVal: JsValue =
        if (raw == null || rs.wasNull()) JsNull
        else if (isMultiBit) JsString(Base64.getEncoder.encodeToString(rs.getBytes(i)))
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
