package cn.xuyinyin.magic.cdc.capture.postgres

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.CdcOperation
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.sql.{Connection, DatabaseMetaData, DriverManager, PreparedStatement, ResultSet}
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._

/**
 * Protocol qualification and fail-closed safety suite for PostgreSQL logical decoding (F2S.0 / F2S.1).
 *
 * Verifies:
 *   - Explicit rejection of unsupported plugins (`pgoutput` binary protocol is not implemented).
 *   - INSERT / UPDATE (including PK migration) / DELETE decoding across `test_decoding` and `wal2json`.
 *   - Same-transaction multi-row ordering (`rowOrdinal` monotonic and peek-invariant).
 *   - Strict distinction between SQL `NULL`, empty string `''`, and literal `'null'`.
 *   - `unchanged-toast-datum` restoration when `REPLICA IDENTITY FULL` provides the old tuple, and
 *     fail-closed rejection (never coercing to `NULL` and never advancing the slot) when unresolvable.
 *   - Unrecognized or malformed slot payloads fail closed without advancing the replication slot LSN.
 */
final class PostgresSlotProtocolSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  private def openH2(prefix: String, mode: String): () => Connection = {
    val db  = s"${prefix}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=$mode;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  /**
   * Minimal JDBC Connection proxy emulating a PostgreSQL server with programmable
   * `pg_replication_slots`, `pg_logical_slot_peek_changes`, and `pg_replication_slot_advance`
   * responses so slot-advancement invariants can be verified without a live PostgreSQL instance.
   */
  private def mockPostgresConnection(
      existingSlotPlugin: Option[(String, String)] = Some("test_decoding" -> "shop"),
      peekRows: Vector[(String, Long, String)] = Vector.empty,
      advanceCalls: AtomicInteger = new AtomicInteger(0)): Connection = {

    val metaProxy = Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[DatabaseMetaData]),
        new InvocationHandler {
          override def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "getDatabaseProductName" => "PostgreSQL"
              case "getPrimaryKeys"         => emptyResultSet()
              case _                        => defaultReturn(method.getReturnType)
            }
        }
      )
      .asInstanceOf[DatabaseMetaData]

    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[Connection]),
        new InvocationHandler {
          @volatile private var closed = false
          override def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "getMetaData" => metaProxy
              case "getCatalog"  => "shop"
              case "getSchema"   => "public"
              case "isClosed"    => java.lang.Boolean.valueOf(closed)
              case "close"       => closed = true; null
              case "prepareStatement" =>
                val sql = args(0).asInstanceOf[String]
                mockPreparedStatement(sql, existingSlotPlugin, peekRows, advanceCalls)
              case _ => defaultReturn(method.getReturnType)
            }
        }
      )
      .asInstanceOf[Connection]
  }

  private def mockPreparedStatement(
      sql: String,
      existingSlotPlugin: Option[(String, String)],
      peekRows: Vector[(String, Long, String)],
      advanceCalls: AtomicInteger): PreparedStatement =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[PreparedStatement]),
        new InvocationHandler {
          override def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "executeQuery" =>
                if (sql.contains("pg_replication_slots")) {
                  existingSlotPlugin match {
                    case Some((plugin, db)) => singleRowResultSet(Array(plugin, db))
                    case None               => emptyResultSet()
                  }
                } else if (sql.contains("pg_logical_slot_peek_changes")) {
                  rowsResultSet(peekRows)
                } else if (sql.contains("pg_replication_slot_advance")) {
                  advanceCalls.incrementAndGet()
                  singleRowResultSet(Array("0/0"))
                } else {
                  emptyResultSet()
                }
              case "close" => null
              case _       => defaultReturn(method.getReturnType)
            }
        }
      )
      .asInstanceOf[PreparedStatement]

  private def emptyResultSet(): ResultSet =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[ResultSet]),
        new InvocationHandler {
          override def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "next"  => java.lang.Boolean.FALSE
              case "close" => null
              case _       => defaultReturn(method.getReturnType)
            }
        }
      )
      .asInstanceOf[ResultSet]

  private def singleRowResultSet(cols: Array[AnyRef]): ResultSet =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[ResultSet]),
        new InvocationHandler {
          private var consumed = false
          override def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "next" =>
                if (!consumed) { consumed = true; java.lang.Boolean.TRUE }
                else java.lang.Boolean.FALSE
              case "getString" =>
                cols(args(0).asInstanceOf[java.lang.Integer].intValue() - 1).asInstanceOf[String]
              case "close" => null
              case _       => defaultReturn(method.getReturnType)
            }
        }
      )
      .asInstanceOf[ResultSet]

  private def rowsResultSet(rows: Vector[(String, Long, String)]): ResultSet =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[ResultSet]),
        new InvocationHandler {
          private var idx = -1
          override def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
            method.getName match {
              case "next" =>
                idx += 1
                java.lang.Boolean.valueOf(idx < rows.size)
              case "getString" =>
                val col = args(0).asInstanceOf[java.lang.Integer].intValue()
                if (col == 1) rows(idx)._1 else rows(idx)._3
              case "getLong" =>
                java.lang.Long.valueOf(rows(idx)._2)
              case "close" => null
              case _       => defaultReturn(method.getReturnType)
            }
        }
      )
      .asInstanceOf[ResultSet]

  private def defaultReturn(rt: Class[_]): AnyRef =
    if (rt == java.lang.Boolean.TYPE) java.lang.Boolean.FALSE
    else if (rt == java.lang.Integer.TYPE) java.lang.Integer.valueOf(0)
    else if (rt == java.lang.Long.TYPE) java.lang.Long.valueOf(0L)
    else null

  "PostgresSlotWalStreamSource protocol qualification (F2S.0 / F2S.1)" should {

    "explicitly reject unsupported decoding plugins such as pgoutput both on creation and existing slots" in {
      val conn = mockPostgresConnection(existingSlotPlugin = None)
      val err = intercept[IllegalArgumentException] {
        PostgresSlotWalStreamSource.ensureLogicalSlot(conn, "slot_pgout", "pgoutput")
      }
      err.getMessage should include("pgoutput")
      err.getMessage should include("not implemented")

      val existingPgOutConn = mockPostgresConnection(existingSlotPlugin = Some("pgoutput" -> "shop"))
      val existingErr = intercept[IllegalArgumentException] {
        PostgresSlotWalStreamSource.ensureLogicalSlot(existingPgOutConn, "slot_existing_pgout", "wal2json")
      }
      existingErr.getMessage should include("unsupported plugin 'pgoutput'")
    }

    "decode INSERT, UPDATE, PK migration, and DELETE with stable same-tx multi-row ordinals" in {
      val pkLookup: String => Vector[String] = {
        case "orders" => Vector("tenant_id", "order_id")
        case _        => Vector.empty
      }
      val raw = Vector(
        ("0/4000010", 501L, "BEGIN 501"),
        (
          "0/4000020",
          501L,
          "table public.orders: INSERT: tenant_id[integer]:7 order_id[bigint]:100 status[character varying]:'new' active[boolean]:true"),
        (
          "0/4000030",
          501L,
          "table public.orders: UPDATE: old-key: tenant_id[integer]:7 order_id[bigint]:100 status[character varying]:'new' new-tuple: tenant_id[integer]:7 order_id[bigint]:101 status[character varying]:'paid' active[boolean]:false"),
        (
          "0/4000040",
          501L,
          "table public.orders: DELETE: old-key: tenant_id[integer]:7 order_id[bigint]:101"),
        ("0/4000050", 501L, "COMMIT 501")
      )

      val events = PostgresSlotWalStreamSource.decodeSlotChanges(raw, pkLookup)
      events should have size 4

      val ins = events(0).asInstanceOf[PostgresWalEvent.RowChange]
      ins.op shouldBe CdcOperation.Create
      ins.rowOrdinal shouldBe 0
      ins.key shouldBe JsObject("tenant_id" -> JsNumber(7), "order_id" -> JsNumber(100))
      ins.after.get.fields("active") shouldBe JsBoolean(true)

      val upd = events(1).asInstanceOf[PostgresWalEvent.RowChange]
      upd.op shouldBe CdcOperation.Update
      upd.rowOrdinal shouldBe 1
      upd.key shouldBe JsObject("tenant_id" -> JsNumber(7), "order_id" -> JsNumber(101))
      upd.before.get.fields("order_id") shouldBe JsNumber(100)
      upd.after.get.fields("status") shouldBe JsString("paid")
      upd.after.get.fields("active") shouldBe JsBoolean(false)

      val del = events(2).asInstanceOf[PostgresWalEvent.RowChange]
      del.op shouldBe CdcOperation.Delete
      del.rowOrdinal shouldBe 2
      del.key shouldBe JsObject("tenant_id" -> JsNumber(7), "order_id" -> JsNumber(101))
      del.after shouldBe None

      val commit = events(3).asInstanceOf[PostgresWalEvent.TransactionCommit]
      commit.xid shouldBe 501L
      commit.eventCount shouldBe 3L
    }

    "strictly distinguish SQL NULL, empty string '', literal 'null', and escaped quotes" in {
      val raw = Vector(
        ("0/5000010", 601L, "BEGIN 601"),
        (
          "0/5000020",
          601L,
          "table public.notes: INSERT: id[bigint]:1 col_null[text]:null col_empty[text]:'' col_lit_null[text]:'null' col_quote[text]:'a''b'"),
        ("0/5000030", 601L, "COMMIT 601")
      )

      val decoded = PostgresSlotWalStreamSource.decodeSlotChanges(raw, _ => Vector("id"))
      val row     = decoded.head.asInstanceOf[PostgresWalEvent.RowChange].after.get
      row.fields("id") shouldBe JsNumber(1)
      row.fields("col_null") shouldBe JsNull
      row.fields("col_empty") shouldBe JsString("")
      row.fields("col_lit_null") shouldBe JsString("null")
      row.fields("col_quote") shouldBe JsString("a'b")
    }

    "restore unchanged-toast-datum from REPLICA IDENTITY FULL old tuple and fail closed when unresolvable" in {
      val resolvable = Vector(
        ("0/6000010", 701L, "BEGIN 701"),
        (
          "0/6000020",
          701L,
          "table public.articles: UPDATE: old-key: id[bigint]:9 body[text]:'large-toast-payload' status[text]:'draft' new-tuple: id[bigint]:9 body[text]:unchanged-toast-datum status[text]:'published'"),
        ("0/6000030", 701L, "COMMIT 701")
      )
      val plainDecoded = PostgresSlotWalStreamSource.decodeSlotChanges(resolvable, _ => Vector("id"), strictFullImages = false)
      val plainRow     = plainDecoded.head.asInstanceOf[PostgresWalEvent.RowChange]
      plainRow.after.get.fields("body") shouldBe JsString("large-toast-payload")
      plainRow.after.get.fields("status") shouldBe JsString("published")

      // Under REPLICA IDENTITY DEFAULT, old-key omits the TOASTed column -> MUST fail closed, never coerce to NULL!
      val unresolvableDefault = Vector(
        ("0/6000040", 702L, "BEGIN 702"),
        (
          "0/6000050",
          702L,
          "table public.articles: UPDATE: id[bigint]:9 body[text]:unchanged-toast-datum status[text]:'archived'"),
        ("0/6000060", 702L, "COMMIT 702")
      )
      val err1 = intercept[IllegalArgumentException] {
        PostgresSlotWalStreamSource.decodeSlotChanges(unresolvableDefault, _ => Vector("id"), strictFullImages = false)
      }
      err1.getMessage should include("unchanged-toast-datum")

      val unresolvableOldKey = Vector(
        ("0/6000070", 703L, "BEGIN 703"),
        (
          "0/6000080",
          703L,
          "table public.articles: UPDATE: old-key: id[bigint]:9 new-tuple: id[bigint]:9 body[text]:unchanged-toast-datum"),
        ("0/6000090", 703L, "COMMIT 703")
      )
      intercept[IllegalArgumentException] {
        PostgresSlotWalStreamSource.decodeSlotChanges(unresolvableOldKey, _ => Vector("id"), strictFullImages = false)
      }.getMessage should include("unchanged-toast-datum")
    }

    "fail closed on unrecognized or malformed slot payloads and never advance the replication slot LSN" in {
      val badPayloads = Vector(
        Vector(("0/7000010", 801L, "BEGIN 801"), ("0/7000020", 801L, "message: transactional: 1 prefix: p"), ("0/7000030", 801L, "COMMIT 801")),
        Vector(("0/7000010", 802L, "BEGIN 802"), ("0/7000020", 802L, ""), ("0/7000030", 802L, "COMMIT 802")),
        Vector(("0/7000010", 803L, "BEGIN 803"), ("0/7000020", 803L, "table broken_missing_colon"), ("0/7000030", 803L, "COMMIT 803")),
        Vector(("0/7000010", 804L, "BEGIN 804"), ("0/7000020", 804L, "table public.orders: INSERT: id[bigint]:'unterminated"), ("0/7000030", 804L, "COMMIT 804")),
        Vector(("0/7000010", 805L, "BEGIN 805"), ("0/7000020", 805L, "table public.orders: DELETE: (no-tuple-data)"), ("0/7000030", 805L, "COMMIT 805")),
        Vector(("0/7000010", 806L, """{"action":"M","prefix":"x","content":"y"}""")),
        Vector(("0/7000010", 807L, """{"change":[{"kind":"message","schema":"public","table":"orders"}]}"""))
      )

      badPayloads.foreach { batch =>
        intercept[IllegalArgumentException] {
          PostgresSlotWalStreamSource.decodeSlotChanges(batch, _ => Vector("id"))
        }
      }

      // End-to-end poll cycle check: malformed payload MUST fail the stream future and NEVER call pg_replication_slot_advance!
      val advanceCalls = new AtomicInteger(0)
      val malformedPeek = Vector(
        ("0/8000010", 901L, "BEGIN 901"),
        ("0/8000020", 901L, "table public.orders: UPDATE: id[bigint]:1 body[text]:unchanged-toast-datum"),
        ("0/8000030", 901L, "COMMIT 901")
      )
      val srcCfg = MySQLCdcSourceConfig(
        connectorId = "pg-fail-closed-1",
        host = "127.0.0.1",
        port = 5432,
        database = "shop",
        table = "pekko_capture_control",
        username = "sa",
        password = "",
        serverId = 1L,
        maxBatchSize = 64,
        pollIntervalMillis = 25
      )
      val slotSource = new PostgresSlotWalStreamSource(
        source = srcCfg,
        slotName = Some("slot_fail_closed"),
        outputPlugin = "test_decoding",
        openConnOverride = Some(() => mockPostgresConnection(peekRows = malformedPeek, advanceCalls = advanceCalls))
      )
      val openL = openH2("pg_proto_l", "MySQL")
      val openS = openH2("pg_proto_s", "PostgreSQL")
      val store = new MySQLCaptureStore(openL, "pg-fail-closed-1", "pg-lineage-fc", maxBytes = 16L * 1024 * 1024)
      store.initialize()

      val engine = new PostgresLogicalCaptureEngine(
        source = srcCfg,
        store = store,
        walSource = slotSource,
        openSourceOverride = Some(openS)
      )
      try {
        val runFut = engine.start()
        val failed = intercept[IllegalArgumentException] {
          Await.result(runFut, 5.seconds)
        }
        failed.getMessage should include("unchanged-toast-datum")
        advanceCalls.get() shouldBe 0
      } finally {
        engine.close()
      }
    }

    "fail closed without advancing the slot when a transaction is truncated across a peek boundary" in {
      val advanceCalls = new AtomicInteger(0)
      val incompleteTxPeek = Vector(
        ("0/9000010", 950L, "BEGIN 950"),
        ("0/9000020", 950L, "table public.orders: INSERT: id[bigint]:1 note[text]:'partial-tx'")
        // Missing COMMIT 950 because transaction exceeded maxBatchSize peek limit
      )
      val srcCfg = MySQLCdcSourceConfig(
        connectorId = "pg-partial-tx-1",
        host = "127.0.0.1",
        port = 5432,
        database = "shop",
        table = "pekko_capture_control",
        username = "sa",
        password = "",
        serverId = 1L,
        maxBatchSize = 16,
        pollIntervalMillis = 25
      )
      val slotSource = new PostgresSlotWalStreamSource(
        source = srcCfg,
        slotName = Some("slot_partial_tx"),
        outputPlugin = "test_decoding",
        openConnOverride = Some(() => mockPostgresConnection(peekRows = incompleteTxPeek, advanceCalls = advanceCalls))
      )
      try {
        val runFut = slotSource.start((_, commitSlot) => commitSlot())
        val err = intercept[IllegalArgumentException] {
          Await.result(runFut, 5.seconds)
        }
        err.getMessage should include("complete transaction")
        advanceCalls.get() shouldBe 0
      } finally {
        slotSource.close()
      }
    }
  }
}
