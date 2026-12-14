package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.sharedlog.store.{
  BatchMarker,
  CaptureFence,
  CapturePoint,
  CaptureSubscription,
  FenceBatchMarker,
  MySQLCaptureStore
}
import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.testkit.STSpec
import org.apache.kafka.connect.data.{Schema, SchemaBuilder, Struct}
import org.apache.kafka.connect.source.SourceRecord

import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.jdk.CollectionConverters._

class BatchMarkerReaderSpec extends STSpec {
  private val items = Vector(("a", "orders", "g1"), ("b", "users", "g2"))
  private val point = CapturePoint("bin.000001", 100L, 0)
  private val intents = items.map { case (id, table, gen) =>
    id -> CaptureSubscription(id, table, gen, "B_PENDING", "schema", None, None, None)
  }.toMap
  private val operation = BatchMarker.id("capture", items)

  "SUBSCRIBE_BATCH" should {
    "reject a mismatched id, table, payload or subscription before binding" in {
      def lookup(ids: Vector[String]): Map[String, CaptureSubscription] =
        intents.filter { case (id, _) => ids.contains(id) }
      def check(payload: String, id: String, table: String = "_batch"): Unit =
        intercept[IllegalArgumentException] {
          SharedCaptureCallbackRouter.readBatch("capture", id, table, payload, lookup)
        }

      check(BatchMarker.encode(items.reverse), operation) // page order is part of the id
      check(BatchMarker.encode(items), BatchMarker.id("other", items))
      check(BatchMarker.encode(items), operation, "orders")
      val ambiguous = Vector(("a|b", "orders", "g1"))
      check(BatchMarker.encode(ambiguous), BatchMarker.id("capture", ambiguous))
      val oversized = Vector(("a", "orders", "g" * 129))
      check(BatchMarker.encode(oversized), BatchMarker.id("capture", oversized))
      check("[]", operation) // the reader rejects an empty payload even if the id is valid
      check(" " * (BatchMarker.MaxPayloadBytes + 1), operation) // bounded before parsing
      check(BatchMarker.encode(items ++ items), BatchMarker.id("capture", items ++ items))
      Vector(items :+ (("c", "new", "g")), Vector(("a", "users", "g1")), Vector(("b", "users", "bad")))
        .foreach(page => check(BatchMarker.encode(page), BatchMarker.id("capture", page)))
    }

    "resolve the whole page with one lookup and bind it once per END" in {
      var lookups = 0
      val lookup: Vector[String] => Map[String, CaptureSubscription] = ids => {
        lookups += 1
        assert(ids == items.map(_._1), "one batch lookup, in page order")
        intents.filter { case (id, _) => ids.contains(id) }
      }
      val rowRefs = mutable.Set.empty[Long]
      val endRefs = mutable.Set.empty[Long]
      var completed = 0
      var binds  = 0

      val page = SharedCaptureCallbackRouter.readBatch("capture", operation, "_batch", BatchMarker.encode(items), lookup)
      assert(lookups == 1)
      val marker = SharedCaptureCallbackRouter.Marker(
        operation,
        "_batch",
        BatchMarker.encode(items),
        "SUBSCRIBE_BATCH",
        point,
        _ => completed += 1,
        page,
        rowRefs)
      def finish(): Unit =
        SharedCaptureCallbackRouter.finishBatch(marker, "cursor", endRefs, lookup, rows => {
          binds += 1
          assert(rows == Vector(("a", point, "cursor"), ("b", point, "cursor")))
          Vector("a" -> Some(11L), "b" -> Some(12L))
        })

      assert(completed == 0)
      finish()
      assert(lookups == 2, "control row plus END each validate once")
      assert(binds == 1 && completed == 1)
      // A replay re-reads the persisted B and must still cover both callbacks with its sequences.
      rowRefs.clear()
      endRefs.clear()
      finish()
      assert(lookups == 3 && binds == 2 && completed == 2)
      assert(rowRefs == Set(11L, 12L) && endRefs == rowRefs)
    }

    "notify only committed B sequences and tolerate rejected hints" in {
      val marker = SharedCaptureCallbackRouter.Marker(
        operation, "_batch", BatchMarker.encode(items), "SUBSCRIBE_BATCH", point, _ => (), items)
      var notified = Vector.empty[(String, Long)]
      def finish(fail: Boolean) = SharedCaptureCallbackRouter.finishBatch(
        marker, "cursor", mutable.Set.empty[Long], _ => intents, _ => {
          if (fail) throw new java.sql.SQLException("rollback")
          Vector("a" -> Some(11L), "b" -> None)
        }, (id, seq) => {
          notified :+= (id -> seq)
          throw new java.util.concurrent.RejectedExecutionException()
        })
      intercept[java.sql.SQLException](finish(true))
      notified shouldBe empty
      finish(false)
      notified shouldBe Vector("a" -> 11L)
    }

    "reject an intent replaced between the control row and END before binding" in {
      val lookup: Vector[String] => Map[String, CaptureSubscription] =
        ids => intents.filter { case (id, _) => ids.contains(id) }
      val page = SharedCaptureCallbackRouter.readBatch("capture", operation, "_batch", BatchMarker.encode(items), lookup)
      val marker = SharedCaptureCallbackRouter.Marker(
        operation, "_batch", BatchMarker.encode(items), "SUBSCRIBE_BATCH", point, _ => (), page)
      val replaced = intents.updated("a", intents("a").copy(generation = "g2"))
      var binds = 0
      intercept[IllegalArgumentException] {
        SharedCaptureCallbackRouter.finishBatch(
          marker, "cursor", mutable.Set.empty[Long], ids => ids.map(id => id -> replaced(id)).toMap,
          rows => { binds += 1; rows.map(_._1 -> Some(1L)) })
      }
      assert(binds == 0)
    }
  }

  "F_BATCH and cross-transaction callback batching" should {
    "validate and bind an entire F_BATCH marker in one transaction END" in {
      val fItems = Vector(
        FenceBatchMarker.Item("a_F", "a", "orders", "g1"),
        FenceBatchMarker.Item("b_F", "b", "users", "g2"))
      val fOp = FenceBatchMarker.id("capture", fItems)
      val readySubs = intents.map { case (k, v) => k -> v.copy(status = "CAPTURE_READY", b = Some(point), bSequence = Some(1L)) }
      val fenceMap: Map[String, (CaptureFence, CaptureSubscription)] = fItems.map { item =>
        item.fenceId -> (CaptureFence(item.fenceId, item.subscriptionId, "F", "{}", None, None, covered = false) -> readySubs(item.subscriptionId))
      }.toMap

      val parsed = SharedCaptureCallbackRouter.readFenceBatch(
        "capture",
        fOp,
        "_f_batch",
        FenceBatchMarker.encode(fItems),
        ids => fenceMap.filter { case (k, _) => ids.contains(k) })
      parsed shouldBe fItems

      val rowRefs = mutable.Set.empty[Long]
      val endRefs = mutable.Set.empty[Long]
      val marker = SharedCaptureCallbackRouter.Marker(
        fOp,
        "_f_batch",
        FenceBatchMarker.encode(fItems),
        "F_BATCH",
        CapturePoint("bin.000001", 200L, 0),
        _ => (),
        rowReferences = rowRefs,
        fenceItems = parsed)
      val bound = SharedCaptureCallbackRouter.finishFenceBatch(
        marker,
        "cursor-f",
        endRefs,
        ids => fenceMap.filter { case (k, _) => ids.contains(k) },
        (ids, _, _) => ids.zipWithIndex.map { case (fid, idx) => fid -> (21L + idx) })
      bound shouldBe Vector("a_F" -> 21L, "b_F" -> 22L)
      rowRefs shouldBe Set(21L, 22L)
      endRefs shouldBe Set(21L, 22L)
    }

    "coalesce ordinary business BEGIN/END transactions into a single durable append + push batch" in {
      val dbName = "tx_coalesce_" + UUID.randomUUID().toString.replace("-", "")
      val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val pushPackets = new AtomicInteger(0)
      val pushedGroups = mutable.ArrayBuffer.empty[PushedCaptureGroup]
      val store = new MySQLCaptureStore(() => DriverManager.getConnection(url, "sa", ""), "cap-tx", "uuid-tx", 1048576L)
      store.initialize()
      val schema = store.rememberSchema(
        "rows",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      store.register("sub-rows", "rows", "g1", schema.id)
      store.bind("sub-rows", CapturePoint("mysql-bin.000003", 50L, 0), "{}", stop = false)

      val srcCfg = MySQLCdcSourceConfig("orders", "localhost", 3306, "db", "rows", "u", "p", 1L, 16, 100)
      val router = new SharedCaptureCallbackRouter(
        srcCfg,
        store,
        _ => false,
        (_, _) => (),
        groups => {
          pushPackets.incrementAndGet()
          pushedGroups ++= groups
        })

      val txSchema = SchemaBuilder
        .struct()
        .name("io.debezium.connector.common.TransactionMetadataValue")
        .field("status", Schema.STRING_SCHEMA)
        .field("id", Schema.STRING_SCHEMA)
        .build()
      val keySchema = SchemaBuilder.struct().name("db.rows.Key").field("id", Schema.INT64_SCHEMA).build()
      val imgSchema = SchemaBuilder.struct().name("db.rows.Value").optional().field("id", Schema.INT64_SCHEMA).build()
      val srcSchema = SchemaBuilder
        .struct()
        .name("io.debezium.connector.mysql.Source")
        .field("db", Schema.STRING_SCHEMA)
        .field("table", Schema.STRING_SCHEMA)
        .field("snapshot", Schema.STRING_SCHEMA)
        .field("file", Schema.STRING_SCHEMA)
        .field("pos", Schema.INT64_SCHEMA)
        .field("row", Schema.INT32_SCHEMA)
        .field("ts_ms", Schema.INT64_SCHEMA)
        .build()
      val envSchema = SchemaBuilder
        .struct()
        .name("db.rows.Envelope")
        .field("op", Schema.STRING_SCHEMA)
        .field("source", srcSchema)
        .field("before", imgSchema)
        .field("after", imgSchema)
        .build()
      val part = Map[String, AnyRef]("server" -> "orders").asJava

      def txRecord(status: String, txId: String, pos: Long): SourceRecord =
        new SourceRecord(
          part,
          Map[String, AnyRef]("file" -> "mysql-bin.000003", "pos" -> Long.box(pos)).asJava,
          "orders.transaction",
          null,
          null,
          txSchema,
          new Struct(txSchema).put("status", status).put("id", txId))

      def rowRecord(id: Long, pos: Long): SourceRecord = {
        val v = new Struct(envSchema)
          .put("op", "c")
          .put(
            "source",
            new Struct(srcSchema)
              .put("db", "db")
              .put("table", "rows")
              .put("snapshot", "false")
              .put("file", "mysql-bin.000003")
              .put("pos", pos)
              .put("row", 0)
              .put("ts_ms", 1700000000000L))
          .put("before", null)
          .put("after", new Struct(imgSchema).put("id", id))
        new SourceRecord(
          part,
          Map[String, AnyRef]("file" -> "mysql-bin.000003", "pos" -> Long.box(pos)).asJava,
          "orders.db.rows",
          keySchema,
          new Struct(keySchema).put("id", id),
          envSchema,
          v)
      }

      val records = Vector(
        txRecord("BEGIN", "tx-1", 100L),
        rowRecord(1L, 110L),
        txRecord("END", "tx-1", 120L),
        txRecord("BEGIN", "tx-2", 130L),
        rowRecord(2L, 140L),
        txRecord("END", "tx-2", 150L))
      val pending = SharedCaptureCallbackRouter.Pending(
        1L,
        """{"file":"mysql-bin.000003","pos":150}""",
        new CdcBatchCommitHandle { override def markProcessedAndFinished(): Unit = () },
        records.size,
        256L,
        mutable.Set.empty[Long])
      router.routeCallbackBatch(records, pending)

      pending.remaining shouldBe 0
      pushPackets.get() shouldBe 1
      pushedGroups.size shouldBe 2
      pushedGroups(1).prevSubscriptionSeq shouldBe pushedGroups(0).sequence
      router.closeAndClear()
    }

    "fuse single-callback data + ACK into 1 JDBC commit while falling back when a PK migration delete half straddles callbacks" in {
      val dbName  = "tx_fused_" + UUID.randomUUID().toString.replace("-", "")
      val url     = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val commits = new AtomicInteger(0)
      val open: () => java.sql.Connection = () => {
        val underlying = DriverManager.getConnection(url, "sa", "")
        java.lang.reflect.Proxy
          .newProxyInstance(
            classOf[java.sql.Connection].getClassLoader,
            Array(classOf[java.sql.Connection]),
            (_: AnyRef, method: java.lang.reflect.Method, args: Array[AnyRef]) => {
              if (method.getName == "commit") commits.incrementAndGet()
              try {
                if (args == null) method.invoke(underlying) else method.invoke(underlying, args: _*)
              } catch {
                case e: java.lang.reflect.InvocationTargetException => throw e.getTargetException
              }
            }
          )
          .asInstanceOf[java.sql.Connection]
      }

      val events = mutable.ArrayBuffer.empty[String]
      val store  = new MySQLCaptureStore(open, "cap-fused-cb", "uuid-fused-cb", 1048576L)
      store.initialize()
      val profileSeq = store.rememberProfile("""{"database":"db","protocol":1}""")
      val schema = store.rememberSchema(
        "rows",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      store.register("sub-rows", "rows", "g1", schema.id)
      val bSeq = store.bind("sub-rows", CapturePoint("mysql-bin.000003", 50L, 0), "{}", stop = false).bSequence.get

      val srcCfg = MySQLCdcSourceConfig("orders", "localhost", 3306, "db", "rows", "u", "p", 1L, 16, 100)
      val router = new SharedCaptureCallbackRouter(
        srcCfg,
        store,
        _ => false,
        (_, _) => (),
        groups => events += s"PUSH:${groups.size}")

      val keySchema = SchemaBuilder.struct().name("db.rows.Key").field("id", Schema.INT64_SCHEMA).build()
      val imgSchema = SchemaBuilder.struct().name("db.rows.Value").optional().field("id", Schema.INT64_SCHEMA).build()
      val srcSchema = SchemaBuilder
        .struct()
        .name("io.debezium.connector.mysql.Source")
        .field("db", Schema.STRING_SCHEMA)
        .field("table", Schema.STRING_SCHEMA)
        .field("snapshot", Schema.STRING_SCHEMA)
        .field("file", Schema.STRING_SCHEMA)
        .field("pos", Schema.INT64_SCHEMA)
        .field("row", Schema.INT32_SCHEMA)
        .field("ts_ms", Schema.INT64_SCHEMA)
        .build()
      val envSchema = SchemaBuilder
        .struct()
        .name("db.rows.Envelope")
        .field("op", Schema.STRING_SCHEMA)
        .field("source", srcSchema)
        .field("before", imgSchema)
        .field("after", imgSchema)
        .build()
      val part = Map[String, AnyRef]("server" -> "orders").asJava

      def mkRow(op: String, id: Long, pos: Long, newKeyOpt: Option[Long] = None): SourceRecord = {
        val v = new Struct(envSchema)
          .put("op", op)
          .put(
            "source",
            new Struct(srcSchema)
              .put("db", "db")
              .put("table", "rows")
              .put("snapshot", "false")
              .put("file", "mysql-bin.000003")
              .put("pos", pos)
              .put("row", 0)
              .put("ts_ms", 1700000000000L))
          .put("before", if (op == "d") new Struct(imgSchema).put("id", id) else null)
          .put("after", if (op == "c") new Struct(imgSchema).put("id", id) else null)
        val headers = new org.apache.kafka.connect.header.ConnectHeaders()
        newKeyOpt.foreach { nk =>
          headers.addStruct("__debezium.newkey", new Struct(keySchema).put("id", nk))
        }
        new SourceRecord(
          part,
          Map[String, AnyRef]("file" -> "mysql-bin.000003", "pos" -> Long.box(pos), "row" -> Int.box(0)).asJava,
          "orders.db.rows",
          null,
          keySchema,
          new Struct(keySchema).put("id", id),
          envSchema,
          v,
          Long.box(1700000000000L),
          headers)
      }

      // 1. Complete single-callback batch fuses GROUPs + ACK in 1 JDBC commit and orders PUSH strictly before COVER
      val offset1 = """{"offset":{"file":"mysql-bin.000003","pos":120,"row":0}}"""
      val cb1 = SharedCaptureCallbackRouter.Pending(
        1L,
        offset1,
        new CdcBatchCommitHandle { override def markProcessedAndFinished(): Unit = events += "DEBZ_MARK" },
        2,
        128L,
        mutable.Set(profileSeq, bSeq))

      commits.set(0)
      var coveredAck = 0L
      router.routeCallbackBatch(
        Vector(mkRow("c", 10L, 110L), mkRow("c", 11L, 120L)),
        cb1,
        Some(
          (
            () => events += "BEFORE_COVER",
            ackSeq => {
              coveredAck = ackSeq
              cb1.handle.markProcessedAndFinished()
              events += s"COVERED:$ackSeq"
            })))

      commits.get() shouldBe 1
      cb1.remaining shouldBe 0
      coveredAck shouldBe store.lastAckSequence
      store.frontier shouldBe Some(offset1)
      store.verifyOffset(offset1)
      events.toVector shouldBe Vector("BEFORE_COVER", "PUSH:2", "DEBZ_MARK", s"COVERED:$coveredAck")

      // 2. Callback ending with an open PK-migration delete half must NOT trigger fused cover
      events.clear()
      val offset2 = """{"offset":{"file":"mysql-bin.000003","pos":140,"row":0}}"""
      val cb2 = SharedCaptureCallbackRouter.Pending(
        2L,
        offset2,
        new CdcBatchCommitHandle { override def markProcessedAndFinished(): Unit = events += "DEBZ_MARK_2" },
        2,
        128L,
        mutable.Set(profileSeq))
      router.routeCallbackBatch(
        Vector(mkRow("c", 12L, 130L), mkRow("d", 10L, 140L, newKeyOpt = Some(20L))),
        cb2,
        Some((() => events += "UNEXPECTED_BEFORE_COVER", _ => events += "UNEXPECTED_COVERED")))

      cb2.remaining shouldBe 1
      events.toVector shouldBe Vector("PUSH:1")
      store.frontier shouldBe Some(offset1)
      router.closeAndClear()
    }
  }
}
