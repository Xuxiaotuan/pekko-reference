package cn.xuyinyin.magic.cdc.worker

import cn.xuyinyin.magic.cdc.capture.mysql.{CdcBatchCommitHandle, MySQLCdcGroupAssembler, MySQLSourceRecordDecoder}
import cn.xuyinyin.magic.cdc.capture.postgres.PostgresSlotWalStreamSource
import cn.xuyinyin.magic.cdc.config.{CdcPlatformLimits, CdcTaskRequest, MySQLCdcSourceConfig}
import cn.xuyinyin.magic.cdc.control.CdcTaskStore
import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{
  CdcCaptureCursor,
  CdcCapturedBatch,
  CdcOperation,
  MySQLCdcGroupProtocol
}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapTarget
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{BootstrapRowCodec, BootstrapSnapshot}
import cn.xuyinyin.magic.cdc.worker.sink.mysql.{MySQLRowValueBinder, TargetColumn}
import cn.xuyinyin.magic.cdc.worker.sink.postgres.{PostgresSinkApplyEngine, PostgresSinkConfig}
import org.apache.kafka.connect.data.{Schema, SchemaBuilder, Struct}
import org.apache.kafka.connect.header.ConnectHeaders
import org.apache.kafka.connect.source.SourceRecord
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.sql.{Connection, DriverManager, Types}
import java.util.{Base64, Collections, UUID}
import java.util.concurrent.atomic.AtomicReference
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration._

/**
 * End-to-end regression suite verifying critical cross-module fixes (#1–#26):
 *   - #5 : `BootstrapSnapshot.nextUpper` (`LIMIT 1 OFFSET`) + `planChunks` $O(1)$ uniform integer fast path.
 *   - #9 : Composite primary-key column updates (`pk.d + pk.c`) in `MySQLCdcGroupAssembler`.
 *   - #19: External `targetId` `pekko_bootstrap_targets` release on pre-activation `cancel`.
 *   - #20: PostgreSQL `KEY_SEQ` ordering + composite / non-first-column primary-key extraction in WAL decoding.
 *   - #23: Atomic `resync` target ownership handoff (`replacesBootstrapIdOpt`) over non-empty target tables.
 *   - #24: Lossless `BYTEA` Base64 binary decoding, `DECIMAL`/`TIMESTAMP` typing, and `UNNEST` SQL in PG sink,
 *          plus space-separated PostgreSQL timestamp parsing in `MySQLRowValueBinder`.
 *   - #25: Debezium `Enum`, `EnumSet`, `Year`, and `Bits` logical schema decoding in `MySQLSourceRecordDecoder`.
 */
final class EndToEndLifecycleAuditFixesSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  private def openH2MySql(prefix: String): () => Connection = {
    val db  = s"${prefix}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def openH2Postgres(prefix: String): () => Connection = {
    val db  = s"${prefix}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  "MySQLSourceRecordDecoder & MySQLCdcGroupAssembler (#9, #25)" should {

    "decode Debezium Enum, EnumSet, Year, and Bits logical schemas without crashing" in {
      val keySchema = SchemaBuilder.struct().field("id", Schema.INT64_SCHEMA).build()
      val rowSchema = SchemaBuilder
        .struct()
        .field("id", Schema.INT64_SCHEMA)
        .field("status", SchemaBuilder.string().name("io.debezium.data.Enum").build())
        .field("flags", SchemaBuilder.string().name("io.debezium.data.EnumSet").optional().build())
        .field("fiscal_year", SchemaBuilder.int32().name("io.debezium.time.Year").build())
        .field("bitmask", SchemaBuilder.bytes().name("io.debezium.data.Bits").build())
        .build()
      val sourceSchema = SchemaBuilder
        .struct()
        .field("db", Schema.STRING_SCHEMA)
        .field("table", Schema.STRING_SCHEMA)
        .field("snapshot", Schema.OPTIONAL_STRING_SCHEMA)
        .field("file", Schema.OPTIONAL_STRING_SCHEMA)
        .field("pos", Schema.OPTIONAL_INT64_SCHEMA)
        .field("row", Schema.OPTIONAL_INT32_SCHEMA)
        .field("ts_ms", Schema.OPTIONAL_INT64_SCHEMA)
        .build()
      val envSchema = SchemaBuilder
        .struct()
        .field("op", Schema.STRING_SCHEMA)
        .field("before", SchemaBuilder.struct().optional().build())
        .field("after", rowSchema)
        .field("source", sourceSchema)
        .build()

      // Rebuild envSchema with matching optional rowSchema for before/after
      val optRowSchema = SchemaBuilder
        .struct()
        .optional()
        .field("id", Schema.INT64_SCHEMA)
        .field("status", SchemaBuilder.string().name("io.debezium.data.Enum").build())
        .field("flags", SchemaBuilder.string().name("io.debezium.data.EnumSet").optional().build())
        .field("fiscal_year", SchemaBuilder.int32().name("io.debezium.time.Year").build())
        .field("bitmask", SchemaBuilder.bytes().name("io.debezium.data.Bits").build())
        .build()
      val fullEnvSchema = SchemaBuilder
        .struct()
        .field("op", Schema.STRING_SCHEMA)
        .field("before", optRowSchema)
        .field("after", optRowSchema)
        .field("source", sourceSchema)
        .build()
      val _ = envSchema

      val keyStruct = new Struct(keySchema).put("id", java.lang.Long.valueOf(7L))
      val afterStruct = new Struct(optRowSchema)
        .put("id", java.lang.Long.valueOf(7L))
        .put("status", "PAID")
        .put("flags", "VIP,URGENT")
        .put("fiscal_year", Integer.valueOf(2026))
        .put("bitmask", Array[Byte](0x0A, 0x0F))
      val srcStruct = new Struct(sourceSchema)
        .put("db", "shop")
        .put("table", "invoices")
        .put("snapshot", "false")
        .put("file", "mysql-bin.000001")
        .put("pos", java.lang.Long.valueOf(400L))
        .put("row", Integer.valueOf(0))
        .put("ts_ms", java.lang.Long.valueOf(1700000000000L))
      val valStruct = new Struct(fullEnvSchema)
        .put("op", "c")
        .put("after", afterStruct)
        .put("source", srcStruct)

      val record = new SourceRecord(
        Collections.singletonMap("server", "cap-1"),
        Collections.singletonMap("pos", java.lang.Long.valueOf(400L)),
        "cap-1.shop.invoices",
        keySchema,
        keyStruct,
        fullEnvSchema,
        valStruct
      )

      val decoded = MySQLSourceRecordDecoder.decode(record, "cap-1")
      decoded.isRight shouldBe true
      val afterFields = decoded.toOption.flatten.get.after.get.fields
      afterFields("status") shouldBe JsString("PAID")
      afterFields("flags") shouldBe JsString("VIP,URGENT")
      afterFields("fiscal_year") shouldBe JsNumber(2026)
      // Debezium io.debezium.data.Bits emits little-endian [0x0A, 0x0F], normalized to big-endian [0x0F, 0x0A]
      afterFields("bitmask") shouldBe JsString(Base64.getEncoder.encodeToString(Array[Byte](0x0F, 0x0A)))
    }

    "pair composite primary-key DELETE + CREATE updates across callbacks without throwing (#9)" in {
      val keySchema = SchemaBuilder
        .struct()
        .field("tenant_id", Schema.INT32_SCHEMA)
        .field("order_id", Schema.INT64_SCHEMA)
        .build()
      val optRowSchema = SchemaBuilder
        .struct()
        .optional()
        .field("tenant_id", Schema.INT32_SCHEMA)
        .field("order_id", Schema.INT64_SCHEMA)
        .field("note", Schema.STRING_SCHEMA)
        .build()
      val sourceSchema = SchemaBuilder
        .struct()
        .field("db", Schema.STRING_SCHEMA)
        .field("table", Schema.STRING_SCHEMA)
        .field("snapshot", Schema.OPTIONAL_STRING_SCHEMA)
        .field("file", Schema.OPTIONAL_STRING_SCHEMA)
        .field("pos", Schema.OPTIONAL_INT64_SCHEMA)
        .field("row", Schema.OPTIONAL_INT32_SCHEMA)
        .field("ts_ms", Schema.OPTIONAL_INT64_SCHEMA)
        .build()
      val envSchema = SchemaBuilder
        .struct()
        .field("op", Schema.STRING_SCHEMA)
        .field("before", optRowSchema)
        .field("after", optRowSchema)
        .field("source", sourceSchema)
        .build()

      val oldKey = new Struct(keySchema).put("tenant_id", Integer.valueOf(1)).put("order_id", java.lang.Long.valueOf(10L))
      val newKey = new Struct(keySchema).put("tenant_id", Integer.valueOf(1)).put("order_id", java.lang.Long.valueOf(20L))

      val delHeaders = new ConnectHeaders()
      delHeaders.add("__debezium.newkey", newKey, keySchema)
      val insHeaders = new ConnectHeaders()
      insHeaders.add("__debezium.oldkey", oldKey, keySchema)

      val srcStruct = new Struct(sourceSchema)
        .put("db", "shop")
        .put("table", "tenant_orders")
        .put("snapshot", "false")
        .put("file", "mysql-bin.000001")
        .put("pos", java.lang.Long.valueOf(800L))
        .put("row", Integer.valueOf(0))

      val delVal = new Struct(envSchema)
        .put("op", "d")
        .put(
          "before",
          new Struct(optRowSchema)
            .put("tenant_id", Integer.valueOf(1))
            .put("order_id", java.lang.Long.valueOf(10L))
            .put("note", "migrating"))
        .put("source", srcStruct)

      val insVal = new Struct(envSchema)
        .put("op", "c")
        .put(
          "after",
          new Struct(optRowSchema)
            .put("tenant_id", Integer.valueOf(1))
            .put("order_id", java.lang.Long.valueOf(20L))
            .put("note", "migrated"))
        .put("source", srcStruct)

      val delRec = new SourceRecord(
        Collections.singletonMap("server", "cap-pk"),
        Collections.singletonMap("pos", java.lang.Long.valueOf(800L)),
        "cap-pk.shop.tenant_orders",
        0,
        keySchema,
        oldKey,
        envSchema,
        delVal,
        1700000000000L,
        delHeaders)
      val insRec = new SourceRecord(
        Collections.singletonMap("server", "cap-pk"),
        Collections.singletonMap("pos", java.lang.Long.valueOf(800L)),
        "cap-pk.shop.tenant_orders",
        0,
        keySchema,
        newKey,
        envSchema,
        insVal,
        1700000000000L,
        insHeaders)

      val emitted = mutable.ArrayBuffer.empty[String]
      val proto   = MySQLCdcGroupProtocol("cap-pk", "g1", "uuid-pk")
      val cfg = MySQLCdcSourceConfig(
        "cap-pk",
        "localhost",
        3306,
        "shop",
        "tenant_orders",
        "u",
        "p",
        1L,
        128,
        50,
        groupProtocol = Some(proto))

      val assembler =
        new MySQLCdcGroupAssembler(cfg, (gs, _, h) => { emitted ++= gs; h.markProcessedAndFinished() }, _ => ())
      try {
        assembler.accept(Vector(delRec), new CdcBatchCommitHandle { override def markProcessedAndFinished(): Unit = () })
        emitted shouldBe empty
        assembler.accept(Vector(insRec), new CdcBatchCommitHandle { override def markProcessedAndFinished(): Unit = () })
        emitted.size shouldBe 1
        emitted.head should include("pk.d")
        emitted.head should include("pk.c")
      } finally assembler.close()
    }
  }

  "PostgresSlotWalStreamSource & PostgresSinkApplyEngine (#2, #20, #24)" should {

    "extract composite and non-leading primary keys in test_decoding and wal2json v1 (#20)" in {
      val rawTestDecoding = Vector(
        ("0/2000010", 77L, "BEGIN 77"),
        (
          "0/2000050",
          77L,
          "table public.line_items: INSERT: note[text]:'first-col-not-pk' tenant_id[integer]:9 item_id[bigint]:42"),
        ("0/2000090", 77L, "COMMIT 77")
      )
      val pkLookup: String => Vector[String] = {
        case "line_items" => Vector("tenant_id", "item_id")
        case _            => Vector.empty
      }
      val events = PostgresSlotWalStreamSource.decodeSlotChanges(rawTestDecoding, pkLookup)
      val rowEv  = events.collectFirst { case r: cn.xuyinyin.magic.cdc.capture.postgres.PostgresWalEvent.RowChange => r }.get
      rowEv.key shouldBe JsObject("tenant_id" -> JsNumber(9), "item_id" -> JsNumber(42))

      // Verify KEY_SEQ ordering when composite PK column names are reverse-alphabetical (`z_tenant`, `a_id`)
      val openPgSrc = openH2Postgres("pg_pk_order")
      val openL     = openH2MySql("pg_pk_l")
      val store     = new MySQLCaptureStore(openL, "pg-ord", "pg-lineage", 16L * 1024 * 1024)
      store.initialize()
      val c = openPgSrc()
      try {
        val st = c.createStatement()
        try {
          st.execute("CREATE SCHEMA IF NOT EXISTS public")
          st.execute("CREATE TABLE public.rev_pk (z_tenant INT NOT NULL, a_id BIGINT NOT NULL, payload TEXT, PRIMARY KEY (z_tenant, a_id))")
        } finally st.close()
        PostgresSlotWalStreamSource.discoverCatalogSchemas(c, store) should be >= 1
      } finally c.close()

      val discovered = store.schema("rev_pk").get.definition.parseJson.asJsObject
      discovered.fields("primaryKeyColumnNames") shouldBe JsArray(JsString("z_tenant"), JsString("a_id"))
    }

    "decode Base64 BYTEA payloads into raw bytes, coalesce same-PK batch updates, and parse space timestamps (#2, #24)" in {
      val openPg = openH2Postgres("pg_bytea_spec")
      val c      = openPg()
      try {
        PostgresSinkApplyEngine.ensureLedgerSchema(c)
        val st = c.createStatement()
        try {
          st.execute("""CREATE TABLE "binary_docs" (
                       |  "id" BIGINT PRIMARY KEY,
                       |  "raw_bytes" BYTEA NOT NULL,
                       |  "price" NUMERIC(12, 2) NOT NULL,
                       |  "updated_at" TIMESTAMP NOT NULL
                       |)""".stripMargin)
        } finally st.close()
      } finally c.close()

      val proto = CdcGroupProtocol("pg-bin-1", "g1", "22222222-2222-2222-2222-222222222222")
      val sink  = new PostgresSinkApplyEngine(openPg, PostgresSinkConfig("binary_docs", Vector("id")), Some(proto))

      val raw1 = Array[Byte](0x00, 0x11, 0x22, 0x7F, 0xFF.toByte)
      val raw2 = Array[Byte](0xCA.toByte, 0xFE.toByte, 0xBA.toByte, 0xBE.toByte)

      def mkGroup(pos: Long, bytes: Array[Byte], price: String, ts: String): String = {
        val env = CdcEnvelope(
          1,
          CdcOperation.Create,
          JsObject("id" -> JsNumber(1)),
          None,
          Some(
            JsObject(
              "id"         -> JsNumber(1),
              "raw_bytes"  -> JsString(Base64.getEncoder.encodeToString(bytes)),
              "price"      -> JsString(price),
              "updated_at" -> JsString(ts)
            )),
          CdcSourcePosition("pg-1", "shop", "binary_docs", snapshot = false, Some("wal.1"), Some(pos), Some(0), None)
        )
        CdcGroup(CdcGroup.id(proto, env), Vector("single.c" -> env)).canonicalJson
      }

      implicit val ec: ExecutionContext = ExecutionContext.global
      // Two updates to the SAME primary key `id = 1` in one batch + space-separated PG timestamp!
      val protoJson = JsObject(
        "replicationId" -> JsString(proto.replicationId),
        "generation"    -> JsString(proto.generation),
        "sourceLineage" -> JsString(proto.sourceLineage)
      )
      val cursorJson = JsObject("groupProtocol" -> protoJson, "sequence" -> JsNumber(2)).compactPrint
      val batch = CdcCapturedBatch(
        sourceNodeId = "source",
        partitionId = "binary_docs",
        batchSequence = 0L,
        batchId = "b-1",
        cursor = CdcCaptureCursor("capture-log", cursorJson, cursorJson),
        rows = Vector(
          mkGroup(100L, raw1, "10.50", "2026-12-06 12:30:00"),
          mkGroup(101L, raw2, "99.95", "2026-12-06 12:31:45")
        )
      )

      Await.result(sink.commit("pg-bin-1", "exec-1", batch), 10.seconds)

      val verifyConn = openPg()
      try {
        val ps = verifyConn.prepareStatement("""SELECT "raw_bytes", "price" FROM "binary_docs" WHERE "id" = 1""")
        try {
          val rs = ps.executeQuery()
          try {
            rs.next() shouldBe true
            rs.getBytes(1) should equal(raw2)
            rs.getBigDecimal(2) shouldBe new java.math.BigDecimal("99.95")
          } finally rs.close()
        } finally ps.close()
      } finally verifyConn.close()

      // Verify UNNEST SQL builder shape
      PostgresSinkApplyEngine.buildUnnestUpsertSql(
        "binary_docs",
        Vector("id" -> "int8", "price" -> "numeric", "raw_bytes" -> "bytea"),
        Vector("id")
      ) should include("SELECT * FROM UNNEST(?::int8[], ?::numeric[], ?::bytea[]) ON CONFLICT (\"id\") DO UPDATE")

      // Verify MySQLRowValueBinder space-separated PG timestamp compatibility
      val tsCol = TargetColumn("updated_at", Types.TIMESTAMP, "DATETIME", nullable = false, None, 1, size = 6, scale = 6)
      noException should be thrownBy MySQLRowValueBinder.bindValue(tsCol, JsString("2026-12-06 12:31:45.123456+00"))
    }
  }

  "BootstrapTarget resync handoff, CdcTaskStore external cancel & Snapshot LIMIT 1 OFFSET (#5, #19, #23)" should {

    "atomically transfer target ownership and wipe stale rows during resync (#23) and release external target on cancel (#19)" in {
      val openCtrl = openH2MySql("ctrl_resync")
      val releasedExternal = new AtomicReference[Option[String]](None)
      val taskStore = new CdcTaskStore(
        openCtrl,
        CdcPlatformLimits(),
        releaseExternalTargetClaim = v => releasedExternal.set(Some(s"${v.taskId}:${v.targetId.getOrElse("")}"))
      )
      taskStore.initialize()

      // 1. Pre-activation cancel with external targetId invokes releaseExternalTargetClaim (#19)
      val extReq = CdcTaskRequest("req-ext-g1", "cap1", "orders", "g1", "orders_ext", targetId = Some("pg-dw"))
      val extAcc = taskStore.submit(extReq, 1000L)
      taskStore.cancel(extAcc.task.taskId, 1010L)
      releasedExternal.get() shouldBe Some(s"${extAcc.task.taskId}:pg-dw")

      // 2. Resync records `replacesTaskId = Some(oldTaskId)` (#23)
      val streamReq = CdcTaskRequest("req-ord-g1", "cap1", "orders_b", "g1", "orders_sink")
      val streamAcc = taskStore.submit(streamReq, 2000L)
      val (_, resyncedAcc) = taskStore.resync(streamAcc.task.taskId, None, 2050L)
      resyncedAcc.task.replacesTaskId shouldBe Some(streamAcc.task.taskId)

      // 3. BootstrapTarget.claim() with `replacesBootstrapIdOpt` takes over non-empty target table cleanly (#23)
      val openPgTarget = openH2Postgres("pg_resync_target")
      val c            = openPgTarget()
      try {
        val st = c.createStatement()
        try {
          st.execute("""CREATE TABLE "orders_sink" ("id" BIGINT PRIMARY KEY, "v" VARCHAR(64) NOT NULL)""")
        } finally st.close()
      } finally c.close()

      val schemaJson =
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT","optional":false},{"name":"v","jdbcType":12,"typeName":"VARCHAR","length":64,"optional":false}],"primaryKeyColumnNames":["id"]}"""
      val codec = new BootstrapRowCodec(schemaJson)

      val gen1Target = new BootstrapTarget(openPgTarget, "orders_sink", codec, streamAcc.task.taskId, dialect = "postgres")
      gen1Target.claim()
      gen1Target.applyPageDirect(Vector(JsObject("id" -> JsNumber(1), "v" -> JsString("stale-gen1-row"))))
      gen1Target.activate("""{"gen":1}""")

      // Without replacesBootstrapIdOpt, claiming the same non-empty target for gen2 MUST fail:
      val unauthorizedTarget =
        new BootstrapTarget(openPgTarget, "orders_sink", codec, resyncedAcc.task.taskId, dialect = "postgres")
      intercept[IllegalArgumentException](unauthorizedTarget.claim()).getMessage should include(
        "target already belongs to another initialization")

      // With replacesBootstrapIdOpt = Some(gen1TaskId), claim atomically wipes stale rows & transfers ownership!
      val authorizedGen2Target = new BootstrapTarget(
        openPgTarget,
        "orders_sink",
        codec,
        resyncedAcc.task.taskId,
        dialect = "postgres",
        replacesBootstrapIdOpt = resyncedAcc.task.replacesTaskId
      )
      authorizedGen2Target.claim()
      val checkConn = openPgTarget()
      try {
        val st = checkConn.createStatement()
        try {
          val rs = st.executeQuery("""SELECT COUNT(*) FROM "orders_sink"""")
          rs.next() shouldBe true
          rs.getLong(1) shouldBe 0L
          rs.close()
        } finally st.close()
      } finally checkConn.close()
    }

    "compute exact chunk upper bounds via LIMIT 1 OFFSET and arithmetic fast-path (#5)" in {
      val openSrc = openH2Postgres("snap_offset_src")
      val c       = openSrc()
      try {
        val st = c.createStatement()
        try {
          st.execute("""CREATE TABLE "items" ("id" BIGINT PRIMARY KEY, "name" VARCHAR(32) NOT NULL)""")
          (1 to 25).foreach { idx =>
            st.execute(s"""INSERT INTO "items" VALUES ($idx, 'item-$idx')""")
          }
        } finally st.close()
      } finally c.close()

      val schemaJson =
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT","optional":false},{"name":"name","jdbcType":12,"typeName":"VARCHAR","length":32,"optional":false}],"primaryKeyColumnNames":["id"]}"""
      val snap = new BootstrapSnapshot(openSrc, "items", new BootstrapRowCodec(schemaJson), 1000, 1024 * 1024)

      snap.nextUpper(None, "25", 10) shouldBe "10"
      snap.nextUpper(Some("10"), "25", 10) shouldBe "20"
      snap.nextUpper(Some("20"), "25", 10) shouldBe "25"

      val planned = snap.planChunks("25", 10)
      planned.map(r => (r.lower, r.upper)) shouldBe Vector(
        (None, "10"),
        (Some("10"), "20"),
        (Some("20"), "25")
      )
    }
  }
}
