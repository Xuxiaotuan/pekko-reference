package cn.xuyinyin.magic.cdc.capture.postgres

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.jdbc.CdcBlockingExecutors
import cn.xuyinyin.magic.cdc.model.{CdcOperation, MySQLCdcGroup}
import cn.xuyinyin.magic.cdc.schema.BootstrapSchemaCompatibility
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore

import org.apache.pekko.Done
import org.slf4j.LoggerFactory
import spray.json._

import java.sql.{Connection, DriverManager, Types}
import java.util.Locale
import java.util.concurrent.{CompletableFuture, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.control.NonFatal

/**
 * Live physical PostgreSQL logical-replication slot reader (`pg_logical_slot_peek_changes` +
 * `pg_replication_slot_advance`) implementing [[PostgresWalStreamSource]].
 *
 * Design invariants:
 *   - **Zero `ScheduledExecutorService` / zero `Thread.sleep`**: uses `CompletableFuture.delayedExecutor`
 *     dispatched onto `CdcBlockingExecutors` (Virtual Threads on JDK 21+, daemon pool on JDK 17).
 *   - **Prefix-ordered LSN advancement**: peeks bounded WAL changes via `pg_logical_slot_peek_changes`
 *     and executes `pg_replication_slot_advance` ONLY inside the `commitSlot` callback AFTER
 *     [[PostgresLogicalCaptureEngine]] has durably appended `L` and recorded `coverSequence`.
 *   - **Automatic catalog schema bootstrap**: discovers base-table column types and primary keys from
 *     `information_schema` at startup so `MySQLCaptureStore` schemas are ready immediately.
 */
final class PostgresSlotWalStreamSource(
    source: MySQLCdcSourceConfig,
    slotName: Option[String] = None,
    outputPlugin: String = "wal2json",
    openConnOverride: Option[() => Connection] = None,
    strictFullImages: Boolean = false)
    extends PostgresWalStreamSource {

  private val logger        = LoggerFactory.getLogger(getClass)
  private val closed        = new AtomicBoolean(false)
  private val donePromise   = Promise[Done]()
  private val effectiveSlot = slotName.getOrElse("pekko_cdc_" + source.connectorId.replaceAll("[^a-zA-Z0-9_]", "_"))
  private val blockingPool =
    CdcBlockingExecutors.create(s"pg-wal-slot-${source.connectorId.take(12)}", fallbackThreads = 2)
  implicit private val ec: ExecutionContext = blockingPool.ec
  @volatile private var pollConn: Connection = null
  private val pkColsByTable = new java.util.concurrent.ConcurrentHashMap[String, Vector[String]]()

  private def openConnection(): Connection = openConnOverride match {
    case Some(fn) => fn()
    case None =>
      val url = s"jdbc:postgresql://${source.host}:${source.port}/${source.database}?connectTimeout=5&socketTimeout=30"
      DriverManager.getConnection(url, source.username, source.password)
  }

  private def closePollConnQuietly(): Unit = synchronized {
    val cur = pollConn
    pollConn = null
    if (cur != null) {
      try cur.close()
      catch { case NonFatal(_) => () } // swallowed: closing the previous poll connection after it is detached from the field
    }
  }

  private def ensurePollConnection(): Connection = synchronized {
    if (pollConn == null || pollConn.isClosed) {
      pollConn = openConnection()
    }
    pollConn
  }

  private def resolvePrimaryKeys(conn: Connection, table: String): Vector[String] = {
    val cached = pkColsByTable.get(table)
    if (cached != null) cached
    else {
      val discovered =
        try PostgresSlotWalStreamSource.readOrderedPrimaryKeys(conn, table)
        catch { case NonFatal(_) => Vector.empty[String] }
      if (discovered.nonEmpty) pkColsByTable.put(table, discovered)
      discovered
    }
  }

  override def prepare(): Unit =
    PostgresSlotWalStreamSource.ensureLogicalSlot(ensurePollConnection(), effectiveSlot, outputPlugin, strictFullImages)

  override def start(onBatch: (Vector[PostgresWalEvent], () => Unit) => Unit): Future[Done] = {
    Future {
      prepare()
      scheduleNextPoll(onBatch, delayMs = 0L)
    }.failed.foreach { err =>
      closePollConnQuietly()
      if (!closed.get()) donePromise.tryFailure(err)
    }
    donePromise.future
  }

  private def scheduleNextPoll(onBatch: (Vector[PostgresWalEvent], () => Unit) => Unit, delayMs: Long): Unit =
    if (!closed.get() && !donePromise.isCompleted) {
      val delayedExec =
        if (delayMs <= 0L) blockingPool.executor
        else CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS, blockingPool.executor)
      delayedExec.execute(() => runSinglePollCycle(onBatch))
    }

  private def runSinglePollCycle(onBatch: (Vector[PostgresWalEvent], () => Unit) => Unit): Unit =
    if (!closed.get() && !donePromise.isCompleted) {
      try {
        val conn    = ensurePollConnection()
        val fetched = PostgresSlotWalStreamSource.peekSlotChanges(conn, effectiveSlot, math.max(16, source.maxBatchSize))

        if (fetched.isEmpty) {
          scheduleNextPoll(onBatch, math.max(25L, source.pollIntervalMillis.toLong))
        } else {
          val decoded = PostgresSlotWalStreamSource.decodeSlotChanges(
            fetched, tbl => resolvePrimaryKeys(conn, tbl), strictFullImages)
          val maxLsnText = fetched.last._1
          require(decoded.lastOption.exists {
            case PostgresWalEvent.TransactionCommit(lsn, _, _) => lsn == PostgresSlotWalStreamSource.parseLsn(maxLsnText)
            case _ => false
          }, "logical decoding must end at a complete transaction before advancing the slot")
          onBatch(
            decoded,
            () => {
              val advConn = ensurePollConnection()
              PostgresSlotWalStreamSource.advanceSlot(advConn, effectiveSlot, maxLsnText)
            }
          )
          scheduleNextPoll(onBatch, delayMs = 0L)
        }
      } catch {
        case NonFatal(err) =>
          closePollConnQuietly()
          if (closed.get()) {
            donePromise.trySuccess(Done)
          } else {
            logger.warn("PostgreSQL logical slot poll failed slot={} reason={}", effectiveSlot, err.getMessage)
            donePromise.tryFailure(err)
          }
      }
    }

  override def close(): Unit =
    if (closed.compareAndSet(false, true)) {
      closePollConnQuietly()
      donePromise.trySuccess(Done)
      blockingPool.close()
    }
}

object PostgresSlotWalStreamSource {
  import DefaultJsonProtocol._

  /** Parses PostgreSQL `'X/YYYYYYYY'` LSN notation into a monotonic 64-bit integer. */
  def parseLsn(lsnText: String): Long = {
    val clean = lsnText.trim
    val slash = clean.indexOf('/')
    require(slash > 0 && slash < clean.length - 1, s"invalid PostgreSQL LSN: $lsnText")
    val hi = java.lang.Long.parseUnsignedLong(clean.substring(0, slash), 16)
    val lo = java.lang.Long.parseUnsignedLong(clean.substring(slash + 1), 16)
    (hi << 32) | (lo & 0xFFFFFFFFL)
  }

  def formatLsn(lsn: Long): String =
    f"${(lsn >>> 32).toInt}%X/${(lsn & 0xFFFFFFFFL)}%08X"

  /** Logical decoding plugins explicitly supported by `pg_logical_slot_peek_changes` + `decodeSlotChanges`. */
  val SupportedPlugins: Set[String] = Set("wal2json", "test_decoding")

  def ensureLogicalSlot(conn: Connection, slotName: String, plugin: String, strictFullImages: Boolean = false): Unit = {
    require(
      SupportedPlugins.contains(plugin),
      s"unsupported PostgreSQL logical decoding plugin '$plugin' (supported: ${SupportedPlugins.toVector.sorted.mkString(", ")}; binary pgoutput is not implemented)"
    )
    require(!strictFullImages || plugin == "test_decoding", "PostgreSQL CTID requires test_decoding")
    val dbProd = conn.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT)
    if (dbProd.contains("postgresql")) {
      val check = conn.prepareStatement("SELECT plugin, database FROM pg_replication_slots WHERE slot_name = ?")
      val exists =
        try {
          check.setString(1, slotName)
          val rs = check.executeQuery()
          try {
            val found = rs.next()
            if (found) {
              val existingPlugin = rs.getString(1)
              val existingDb     = rs.getString(2)
              require(
                SupportedPlugins.contains(existingPlugin),
                s"existing logical slot '$slotName' uses unsupported plugin '$existingPlugin' (supported: ${SupportedPlugins.toVector.sorted.mkString(", ")})"
              )
              if (strictFullImages) {
                require(
                  existingPlugin == plugin && existingDb == conn.getCatalog,
                  "PostgreSQL CTID requires an existing logical slot for this database using test_decoding")
              }
            }
            found
          } finally rs.close()
        } finally check.close()
      if (!exists) {
        def createWithPlugin(plug: String): Unit = {
          val create = conn.prepareStatement("SELECT pg_create_logical_replication_slot(?, ?)")
          try {
            create.setString(1, slotName)
            create.setString(2, plug)
            val rs = create.executeQuery()
            try rs.next()
            finally rs.close()
          } finally create.close()
        }
        try createWithPlugin(plugin)
        catch {
          case e: java.sql.SQLException if !strictFullImages && plugin != "test_decoding" =>
            LoggerFactory
              .getLogger(getClass)
              .warn(
                "Logical plugin '{}' unavailable ({}); falling back to built-in 'test_decoding'",
                plugin,
                e.getMessage)
            createWithPlugin("test_decoding")
        }
      }
    }
  }

  def peekSlotChanges(conn: Connection, slotName: String, limit: Int): Vector[(String, Long, String)] = {
    val ps = conn.prepareStatement("SELECT lsn::text, xid::text::bigint, data FROM pg_logical_slot_peek_changes(?, NULL, ?)")
    try {
      ps.setString(1, slotName)
      ps.setInt(2, limit)
      val rs  = ps.executeQuery()
      val out = Vector.newBuilder[(String, Long, String)]
      try {
        while (rs.next()) {
          out += ((rs.getString(1), rs.getLong(2), rs.getString(3)))
        }
        out.result()
      } finally rs.close()
    } finally ps.close()
  }

  def advanceSlot(conn: Connection, slotName: String, uptoLsnText: String): Unit = {
    val ps = conn.prepareStatement("SELECT pg_replication_slot_advance(?, ?::pg_lsn)")
    try {
      ps.setString(1, slotName)
      ps.setString(2, uptoLsnText)
      val rs = ps.executeQuery()
      try rs.next()
      finally rs.close()
    } finally ps.close()
  }

  /**
   * Decodes `wal2json` v2 per-message JSON objects (`{"action":"I"/"U"/"D"/"C", ...}`) or v1
   * transaction arrays (`{"change":[...]}`) into ordered [[PostgresWalEvent]] entries.
   */
  def decodeSlotChanges(
      rawRows: Vector[(String, Long, String)],
      primaryKeysByTable: String => Vector[String] = _ => Vector.empty,
      strictFullImages: Boolean = false): Vector[PostgresWalEvent] = {
    val out      = Vector.newBuilder[PostgresWalEvent]
    val txCounts = scala.collection.mutable.Map.empty[Long, Long].withDefaultValue(0L)
    // Row identity must not depend on how many earlier transactions fit in a peek.
    // Count the original mutations before filtering schemas, including marker siblings.
    def nextOrdinal(xid: Long): Int = {
      val value = Math.toIntExact(txCounts(xid))
      txCounts(xid) = value.toLong + 1L
      value
    }

    rawRows.foreach { case (lsnStr, xid, data) =>
      val lsn     = parseLsn(lsnStr)
      val trimmed = Option(data).map(_.trim).getOrElse("")
      if (trimmed.startsWith("{")) {
        require(!strictFullImages, "PostgreSQL CTID expected test_decoding output")
        val obj = trimmed.parseJson.asJsObject.fields
        obj.get("action").collect { case JsString(act) => act } match {
          case Some("B") =>
            txCounts(xid) = 0L
          case Some("C") =>
            out += PostgresWalEvent.TransactionCommit(lsn, xid, txCounts(xid))
            txCounts.remove(xid)
          case Some(act @ ("I" | "U" | "D")) =>
            val (tbl, inScope) = scopedTable(obj)
            val ordinal = nextOrdinal(xid)
            if (inScope) out += parseWal2JsonV2Mutation(lsn, xid, ordinal, act, tbl, obj, primaryKeysByTable(tbl))
          case None if obj.contains("change") =>
            val arr = obj("change").asInstanceOf[JsArray].elements
            arr.zipWithIndex.foreach { case (elem, ordinal) =>
              val ch          = elem.asJsObject.fields
              val knd         = ch("kind").asInstanceOf[JsString].value
              val (tbl, inScope) = scopedTable(ch)
              if (inScope && knd == "truncate") out += PostgresWalEvent.Truncate(lsn, xid, ordinal, Vector(tbl))
              else if (inScope) out += parseWal2JsonV1Mutation(lsn, xid, ordinal, knd, tbl, ch, primaryKeysByTable(tbl))
            }
            out += PostgresWalEvent.TransactionCommit(lsn, xid, arr.size.toLong)
          case Some("T") =>
            val (tbl, inScope) = scopedTable(obj)
            val ordinal = nextOrdinal(xid)
            if (inScope) out += PostgresWalEvent.Truncate(lsn, xid, ordinal, Vector(tbl))
          case _ => throw new IllegalArgumentException("unsupported wal2json change; refusing slot advance")
        }
      } else if (trimmed.startsWith("BEGIN")) {
        txCounts(xid) = 0L
      } else if (trimmed.startsWith("COMMIT")) {
        out += PostgresWalEvent.TransactionCommit(lsn, xid, txCounts(xid))
        txCounts.remove(xid)
      } else if (trimmed.startsWith("table ")) {
        parseTestDecodingLine(lsn, xid, nextOrdinal(xid), trimmed, primaryKeysByTable, strictFullImages)
          .foreach(out += _)
      } else {
        throw new IllegalArgumentException(
          s"unrecognized PostgreSQL logical slot payload at LSN $lsnStr; refusing slot advance"
        )
      }
    }
    out.result()
  }

  private def extractKeyFromRow(row: JsObject, pkCols: Vector[String]): JsObject =
    if (pkCols.nonEmpty && pkCols.forall(row.fields.contains)) {
      JsObject(pkCols.map(k => k -> row.fields(k)).toMap)
    } else {
      JsObject(row.fields.headOption.toMap)
    }

  /**
   * Parses PostgreSQL built-in `test_decoding` output lines:
   *   - `table public.orders: INSERT: id[bigint]:101 note[character varying]:'a''b'`
   *   - `table public.orders: UPDATE: old-key: id[bigint]:1 new-tuple: id[bigint]:2 note[text]:'v'`
   *   - `table public.orders: DELETE: id[bigint]:101`
   */
  /**
   * Resolves a `wal2json` mutation to the table name this capture subscribes to, and reports whether the change is
   * in scope at all.
   *
   * Catalogue discovery only registers tables under `public`, but plain `wal2json` routes by the short table name
   * alone: a change to `reporting.orders` arrives as `{"schema":"reporting","table":"orders"}`, so without this
   * check a subscriber of `public.orders` would absorb a different schema's rows. Every decode mode now applies the
   * same `public` scope as discovery, which is the invariant the reviewer asked for.
   */
  private def scopedTable(fields: Map[String, JsValue]): (String, Boolean) = {
    val tbl    = fields.get("table").collect { case JsString(v) => v }.getOrElse("")
    val schema = fields.get("schema").collect { case JsString(v) => v }
    schema match {
      // A payload that names no schema keeps the previous behaviour: trust the short name. Strict CTID decoding
      // rejects those earlier, and for the plain modes refusing them would silently drop every change if a server
      // omits the field.
      case None                 => (tbl, true)
      case Some(s) if s == "public" => (tbl, true)
      case Some(other)          => (tbl, false)
    }
  }

  private def parseTestDecodingLine(
      lsn: Long,
      xid: Long,
      ordinal: Int,
      line: String,
      primaryKeysByTable: String => Vector[String],
      strictFullImages: Boolean): Option[PostgresWalEvent] = {
    val firstColon = indexOfUnquoted(line, ": ", '"')
    if (firstColon < 6) throw new IllegalArgumentException("malformed logical change: missing table delimiter")
    else {
      val rawQualTable = line.substring(6, firstColon).trim
      val strictTable = publicTableName(rawQualTable)
      // Only tables under `public` are in scope, matching catalogue discovery.
      //
      // This used to fall back to the bare table name, so `reporting.orders` decoded as `orders` and a subscriber of
      // `public.orders` would absorb another schema's rows. TRUNCATE is the one event whose table list is resolved
      // separately below, so it is evaluated before this gate.
      val isTruncateByShape = rawQualTable.nonEmpty && line.contains(": TRUNCATE: ")
      if (strictTable.isEmpty && !isTruncateByShape) return None
      val table = strictTable.getOrElse {
        val dot = rawQualTable.lastIndexOf('.')
        val t   = if (dot >= 0) rawQualTable.substring(dot + 1) else rawQualTable
        t.stripPrefix("\"").stripSuffix("\"")
      }
      val rest        = line.substring(firstColon + 2)
      val secondColon = rest.indexOf(": ")
      if (secondColon <= 0) throw new IllegalArgumentException("malformed logical change")
      else {
        val opStr   = rest.substring(0, secondColon).trim
        val payload = rest.substring(secondColon + 2)
        if (strictFullImages && opStr != "TRUNCATE" && strictTable.isEmpty) return None
        opStr match {
          case "INSERT" =>
            val cols = parseTestDecodingTuple(payload, strictFullImages = strictFullImages)
            if (table == "pekko_capture_control") {
              Some(
                PostgresWalEvent.ControlInsert(
                  lsn,
                  xid,
                  ordinal,
                  cols.fields("operation_id").convertTo[String],
                  cols.fields("action").convertTo[String],
                  cols.fields("table_name").convertTo[String],
                  cols.fields("generation").convertTo[String]))
            } else {
              val key = extractKeyFromRow(cols, primaryKeysByTable(table))
              Some(PostgresWalEvent.RowChange(lsn, xid, ordinal, table, CdcOperation.Create, key, None, Some(cols)))
            }
          case "UPDATE" =>
            val newMarker = "new-tuple: "
            val newIdx    = indexOfUnquoted(payload, newMarker, '\'', wordStart = true)
            val (oldObjOpt, newObj) =
              if (newIdx >= 0) {
                val oldPart = payload.substring(0, newIdx).trim.stripPrefix("old-key:").stripPrefix("old-tuple:").trim
                val newPart = payload.substring(newIdx + newMarker.length)
                val oldRow = parseTestDecodingTuple(oldPart, strictFullImages = strictFullImages)
                (Some(oldRow), parseTestDecodingTuple(newPart, strictFullImages, oldRow.fields))
              } else {
                (None, parseTestDecodingTuple(payload, strictFullImages))
              }
            val pks = primaryKeysByTable(table)
            val key =
              if (pks.nonEmpty) extractKeyFromRow(newObj, pks)
              else oldObjOpt.filter(_.fields.nonEmpty).map(old => extractKeyFromRow(newObj, old.fields.keys.toVector)).getOrElse(extractKeyFromRow(newObj, Vector.empty))
            val beforeImg = if (strictFullImages) oldObjOpt else oldObjOpt
              .map { old =>
                JsObject(newObj.fields ++ old.fields)
              }
              .orElse(Some(newObj))
            Some(
              PostgresWalEvent.RowChange(lsn, xid, ordinal, table, CdcOperation.Update, key, beforeImg, Some(newObj)))
          case "DELETE" =>
            val cleaned = payload.stripPrefix("old-key:").stripPrefix("old-tuple:").trim
            val oldCols = parseTestDecodingTuple(cleaned, strictFullImages = strictFullImages)
            val pks     = primaryKeysByTable(table)
            val key     = if (pks.nonEmpty) extractKeyFromRow(oldCols, pks) else oldCols
            Some(PostgresWalEvent.RowChange(lsn, xid, ordinal, table, CdcOperation.Delete, key, Some(oldCols), None))
          case "TRUNCATE" =>
            // TRUNCATE is a real data-changing event and must be propagated in every mode, not only under strict CTID
            // decoding. A plain `test_decoding` batch used to decode it to nothing but `TransactionCommit`, so the
            // truncation was lost while the slot advanced - the subscription reported progress across an event it had
            // silently dropped.
            val tables = truncateTables(rawQualTable)
            if (tables.nonEmpty) Some(PostgresWalEvent.Truncate(lsn, xid, ordinal, tables)) else None
          case _ => throw new IllegalArgumentException("unsupported logical change")
        }
      }
    }
  }

  private def publicTableName(qualified: String): Option[String] = Option.when(qualified.startsWith("public.")) {
    qualified.stripPrefix("public.").stripPrefix("\"").stripSuffix("\"")
  }.filter(_.matches("[A-Za-z_][A-Za-z0-9_]*"))

  private def truncateTables(tableList: String): Vector[String] = {
    val qualified = Vector.newBuilder[String]
    var rest      = tableList
    var comma     = indexOfUnquoted(rest, ", ", '"')
    while (comma >= 0) {
      qualified += rest.substring(0, comma)
      rest = rest.substring(comma + 2)
      comma = indexOfUnquoted(rest, ", ", '"')
    }
    qualified += rest
    qualified.result().flatMap(publicTableName)
  }

  private def indexOfUnquoted(payload: String, marker: String, quote: Char, wordStart: Boolean = false): Int = {
    var quoted = false
    var i = 0
    while (i < payload.length) {
      if (payload.charAt(i) == quote) quoted = !quoted
      else if (!quoted && (!wordStart || i == 0 || payload.charAt(i - 1).isWhitespace) && payload.startsWith(marker, i))
        return i
      i += 1
    }
    -1
  }

  private def parseTestDecodingTuple(
      tupleStr: String,
      strictFullImages: Boolean,
      unchanged: Map[String, JsValue] = Map.empty): JsObject = {
    val fields = scala.collection.mutable.LinkedHashMap.empty[String, JsValue]
    val n      = tupleStr.length
    var i      = 0
    while (i < n) {
      while (i < n && tupleStr.charAt(i).isWhitespace) i += 1
      if (i < n) {
        val (colName, afterName) =
          if (tupleStr.charAt(i) == '"') {
            var j      = i + 1
            val sb     = new StringBuilder
            var closed = false
            while (j < n && !closed) {
              if (tupleStr.charAt(j) == '"') {
                if (j + 1 < n && tupleStr.charAt(j + 1) == '"') { sb.append('"'); j += 2 }
                else { closed = true; j += 1 }
              } else { sb.append(tupleStr.charAt(j)); j += 1 }
            }
            if (!closed) {
              throw new IllegalArgumentException(s"unterminated quoted column name in test_decoding tuple at offset $i")
            }
            (sb.toString(), j)
          } else {
            val br = tupleStr.indexOf('[', i)
            if (br < 0) ("", n) else (tupleStr.substring(i, br), br)
          }
        if (colName.isEmpty || afterName >= n || tupleStr.charAt(afterName) != '[') {
          throw new IllegalArgumentException(s"malformed test_decoding tuple near offset $i")
        } else {
          val closeBr = tupleStr.indexOf("]:", afterName)
          if (closeBr < 0) {
            throw new IllegalArgumentException(s"malformed test_decoding type tag for column '$colName'")
          } else {
            val typeName = tupleStr.substring(afterName + 1, closeBr).toLowerCase(Locale.ROOT)
            val vStart   = closeBr + 2
            if (vStart < n && tupleStr.charAt(vStart) == '\'') {
              var j    = vStart + 1
              val sb   = new StringBuilder
              var done = false
              while (j < n && !done) {
                if (tupleStr.charAt(j) == '\'') {
                  if (j + 1 < n && tupleStr.charAt(j + 1) == '\'') { sb.append('\''); j += 2 }
                  else { done = true; j += 1 }
                } else if (strictFullImages && tupleStr.charAt(j) == '\\' && j + 1 < n && tupleStr.charAt(j + 1) == '\\') {
                  sb.append('\\')
                  j += 2
                } else {
                  sb.append(tupleStr.charAt(j))
                  j += 1
                }
              }
              if (!done) {
                throw new IllegalArgumentException(s"unterminated quoted value for column '$colName' in test_decoding tuple")
              }
              fields(colName) = JsString(sb.toString())
              i = j
            } else {
              var j = vStart
              while (j < n && !tupleStr.charAt(j).isWhitespace) j += 1
              val rawVal = tupleStr.substring(vStart, j)
              if (rawVal.isEmpty) {
                throw new IllegalArgumentException(s"missing value for column '$colName' in test_decoding tuple")
              }
              val jsVal: Option[JsValue] =
                if (rawVal == "unchanged-toast-datum") {
                  unchanged.get(colName) match {
                    case Some(prevVal) => Some(prevVal)
                    case None =>
                      throw new IllegalArgumentException(
                        s"unresolvable unchanged-toast-datum for column '$colName'; refusing to coerce to NULL or advance slot (requires REPLICA IDENTITY FULL)"
                      )
                  }
                } else if (rawVal == "null") Some(JsNull)
                else if (typeName.contains("bool")) Some(JsBoolean(rawVal == "true" || rawVal == "t"))
                else if (typeName.contains("int") || typeName.contains("serial") || typeName.contains("numeric") ||
                  typeName.contains("decimal") || typeName.contains("float") || typeName.contains("double") ||
                  typeName.contains("real")) {
                  Some(scala.util.Try(JsNumber(BigDecimal(rawVal))).getOrElse(JsString(rawVal)))
                } else Some(JsString(rawVal))
              jsVal.foreach(value => fields(colName) = value)
              i = j
            }
          }
        }
      }
    }
    JsObject(fields.toMap)
  }

  private def columnsArrayToObject(arrOpt: Option[JsValue]): Option[JsObject] =
    arrOpt.collect {
      case JsArray(cols) if cols.nonEmpty =>
        val fields = cols.map { c =>
          val f = c.asJsObject.fields
          f("name").asInstanceOf[JsString].value -> f.getOrElse("value", JsNull)
        }.toMap
        JsObject(fields)
    }

  private def parseWal2JsonV2Mutation(
      lsn: Long,
      xid: Long,
      ordinal: Int,
      act: String,
      table: String,
      fields: Map[String, JsValue],
      knownPks: Vector[String]): PostgresWalEvent = {
    val afterObj = columnsArrayToObject(fields.get("columns"))
    val idObj    = columnsArrayToObject(fields.get("identity"))
    if (table == "pekko_capture_control" && act == "I") {
      val a = afterObj.getOrElse(throw new IllegalArgumentException("control insert missing columns")).fields
      PostgresWalEvent.ControlInsert(
        lsn,
        xid,
        ordinal,
        a("operation_id").convertTo[String],
        a("action").convertTo[String],
        a("table_name").convertTo[String],
        a("generation").convertTo[String])
    } else {
      val op = act match {
        case "I" => CdcOperation.Create
        case "U" => CdcOperation.Update
        case "D" => CdcOperation.Delete
      }
      val keyObj = act match {
        case "I" =>
          val pkNames = fields
            .get("pk")
            .collect { case JsArray(pks) => pks.map(_.asJsObject.fields("name").convertTo[String]).toVector }
            .filter(_.nonEmpty)
            .getOrElse(knownPks)
          extractKeyFromRow(afterObj.get, pkNames)
        case "U" =>
          if (knownPks.nonEmpty && afterObj.exists(a => knownPks.forall(a.fields.contains)))
            extractKeyFromRow(afterObj.get, knownPks)
          else idObj.orElse(afterObj).get
        case "D" =>
          idObj.getOrElse(throw new IllegalArgumentException(s"DELETE on $table missing REPLICA IDENTITY key"))
      }
      val beforeImg = if (act == "I") None else idObj
      val afterImg  = if (act == "D") None else afterObj
      PostgresWalEvent.RowChange(lsn, xid, ordinal, table, op, keyObj, beforeImg, afterImg)
    }
  }

  private def parseWal2JsonV1Mutation(
      lsn: Long,
      xid: Long,
      ordinal: Int,
      kind: String,
      table: String,
      ch: Map[String, JsValue],
      knownPks: Vector[String]): PostgresWalEvent = {
    def zipCols(namesKey: String, valsKey: String): Option[JsObject] =
      for {
        case JsArray(names) <- ch.get(namesKey)
        case JsArray(vals) <- ch.get(valsKey)
      } yield JsObject(names.map(_.convertTo[String]).zip(vals).toMap)

    val afterObj = zipCols("columnnames", "columnvalues")
    val oldKeys  = ch.get("oldkeys").map(_.asJsObject.fields)
    val idObj = for {
      ok <- oldKeys
      case JsArray(names) <- ok.get("keynames")
      case JsArray(vals) <- ok.get("keyvalues")
    } yield JsObject(names.map(_.convertTo[String]).zip(vals).toMap)

    if (table == "pekko_capture_control" && kind == "insert") {
      val a = afterObj.get.fields
      PostgresWalEvent.ControlInsert(
        lsn,
        xid,
        ordinal,
        a("operation_id").convertTo[String],
        a("action").convertTo[String],
        a("table_name").convertTo[String],
        a("generation").convertTo[String])
    } else {
      val op = kind match {
        case "insert" => CdcOperation.Create
        case "update" => CdcOperation.Update
        case "delete" => CdcOperation.Delete
        case other =>
          throw new IllegalArgumentException(s"unsupported wal2json v1 kind '$other'; refusing slot advance")
      }
      val keyObj =
        if (kind != "delete" && knownPks.nonEmpty && afterObj.exists(a => knownPks.forall(a.fields.contains)))
          extractKeyFromRow(afterObj.get, knownPks)
        else idObj.orElse(afterObj.map(o => extractKeyFromRow(o, knownPks))).get
      val beforeImg = if (kind == "insert") None else idObj.orElse(afterObj)
      val afterImg  = if (kind == "delete") None else afterObj
      PostgresWalEvent.RowChange(lsn, xid, ordinal, table, op, keyObj, beforeImg, afterImg)
    }
  }

  private[postgres] def readOrderedPrimaryKeys(conn: Connection, table: String): Vector[String] = {
    val meta     = conn.getMetaData
    val schema   = Option(conn.getSchema).filter(_.nonEmpty).getOrElse("public")
    val rsPk     = meta.getPrimaryKeys(conn.getCatalog, schema, table)
    val seqPairs = Vector.newBuilder[(Int, String)]
    try while (rsPk.next()) seqPairs += (rsPk.getInt("KEY_SEQ") -> rsPk.getString("COLUMN_NAME"))
    finally rsPk.close()
    seqPairs.result().sortBy(_._1).map(_._2).distinct
  }

  /** Discovers user base tables from PostgreSQL/JDBC metadata and registers canonical schemas into `store`. */
  def discoverCatalogSchemas(conn: Connection, store: MySQLCaptureStore, includeNumericScale: Boolean = false): Int = {
    val meta       = conn.getMetaData
    val rsTables   = meta.getTables(conn.getCatalog, "public", "%", Array("TABLE"))
    val tableNames = Vector.newBuilder[String]
    try {
      while (rsTables.next()) {
        val name = rsTables.getString("TABLE_NAME")
        if (name != null && !name.toLowerCase(Locale.ROOT).startsWith("pekko_")) {
          tableNames += name
        }
      }
    } finally rsTables.close()

    var registered = 0
    tableNames.result().foreach { tbl =>
      val orderedPks = readOrderedPrimaryKeys(conn, tbl)

      if (orderedPks.nonEmpty) {
        val cols  = Vector.newBuilder[JsValue]
        val rsCol = meta.getColumns(conn.getCatalog, "public", tbl, "%")
        try {
          while (rsCol.next()) {
            val colName  = rsCol.getString("COLUMN_NAME")
            val dataType = rsCol.getInt("DATA_TYPE")
            val typeName = Option(rsCol.getString("TYPE_NAME")).getOrElse("VARCHAR")
            val jdbcType = BootstrapSchemaCompatibility.normalizePostgresJdbcType(dataType, typeName)
            val nullable = rsCol.getInt("NULLABLE") != java.sql.DatabaseMetaData.columnNoNulls
            val size     = rsCol.getInt("COLUMN_SIZE")
            val base = Map[String, JsValue](
              "name"     -> JsString(colName),
              "jdbcType" -> JsNumber(jdbcType),
              "typeName" -> JsString(typeName.toUpperCase(Locale.ROOT)),
              "optional" -> JsBoolean(nullable)
            )
            val withLen = if (size > 0 && size < 10485760) base + ("length" -> JsNumber(size)) else base
            val shape = if (includeNumericScale && jdbcType == Types.DECIMAL && withLen.contains("length")) {
              val scale = rsCol.getInt("DECIMAL_DIGITS")
              if (rsCol.wasNull()) withLen else withLen + ("scale" -> JsNumber(scale))
            } else withLen
            cols += JsObject(shape)
          }
        } finally rsCol.close()

        val builtCols = cols.result()
        if (builtCols.nonEmpty) {
          val canonical = MySQLCdcGroup.canonical(
            JsObject(
              "columns"               -> JsArray(builtCols),
              "primaryKeyColumnNames" -> JsArray(orderedPks.map(JsString(_)))
            )
          )
          store.rememberSchema(tbl, canonical)
          registered += 1
        }
      }
    }
    registered
  }

}
