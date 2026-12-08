package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.model.{
  CdcCaptureCursor,
  CdcCapturedBatch,
  CdcOperation,
  ExecutionFailure,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol,
  MySQLCdcSourcePosition
}
import cn.xuyinyin.magic.cdc.schema.{BootstrapSchemaCompatibility, CdcColumnProjection, CdcTableSchema}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.math.{BigDecimal => JBigDecimal}
import java.sql.{DriverManager, Types}
import java.util.{Base64, UUID}

/**
 * Unit regression suite for kernel invariants uncovered and hardened during the
 * 102-experiment Kubernetes chaos & soak verification campaign:
 *   1. Lossless `BIGINT UNSIGNED` (`[0, 2^64 - 1]`) and `INT UNSIGNED` (`[0, 2^32 - 1]`) binding.
 *   2. Lossless `BLOB` / `VARBINARY` Base64 streaming parameter binding and size bounds.
 *   3. Zero-blast-radius single-table isolation on `DROP TABLE`, `TRUNCATE TABLE`, and
 *      incompatible `ALTER TABLE` inside `MySQLCaptureStore`.
 */
final class LiveChaosHardeningSpec extends AnyWordSpec with Matchers {

  private def h2MySqlStore(): MySQLCaptureStore = {
    val dbName = "chaos_hardening_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val store = new MySQLCaptureStore(() => DriverManager.getConnection(url, "sa", ""), "cap-chaos", "uuid-1", 1048576L)
    store.initialize()
    store
  }

  "MySQLRowValueBinder (UNSIGNED & Binary Fidelity)" should {

    "bind BIGINT UNSIGNED across full [0, 2^64 - 1] range and reject negative or 2^64 overflow" in {
      val col = TargetColumn(
        name = "u",
        jdbcType = Types.BIGINT,
        typeName = "BIGINT UNSIGNED",
        nullable = false,
        defaultValue = None,
        ordinal = 1,
        size = 20,
        scale = 0
      )

      val maxU64 = "18446744073709551615"
      val bound1 = MySQLRowValueBinder.bindValue(col, JsString(maxU64))
      bound1 shouldBe ObjectValue(Types.NUMERIC, new JBigDecimal(maxU64))

      val midU64 = BigDecimal("9223372036854775808")
      val bound2 = MySQLRowValueBinder.bindValue(col, JsNumber(midU64))
      bound2 shouldBe ObjectValue(Types.NUMERIC, new JBigDecimal("9223372036854775808"))

      intercept[IllegalStateException] {
        MySQLRowValueBinder.bindValue(col, JsNumber(-1))
      }
      intercept[IllegalStateException] {
        MySQLRowValueBinder.bindValue(col, JsString("18446744073709551616"))
      }
    }

    "bind BLOB and VARBINARY Base64 payloads losslessly and enforce VARBINARY length" in {
      val varbinCol = TargetColumn("raw", Types.VARBINARY, "VARBINARY", nullable = false, None, 1, size = 4, scale = 0)
      val blobCol   = TargetColumn("doc", Types.BLOB, "BLOB", nullable = false, None, 2, size = 65535, scale = 0)

      val payload = Array[Byte](0x00, 0x01, 0x7F, 0xFF.toByte)
      val encoded = JsString(Base64.getEncoder.encodeToString(payload))

      MySQLRowValueBinder.bindValue(varbinCol, encoded) match {
        case BinaryValue(Types.VARBINARY, actual) => actual should equal(payload)
        case other                                => fail(s"unexpected bound value: $other")
      }

      val tooLong = JsString(Base64.getEncoder.encodeToString(Array.fill[Byte](5)(1)))
      intercept[IllegalStateException] {
        MySQLRowValueBinder.bindValue(varbinCol, tooLong)
      }

      MySQLRowValueBinder.bindValue(blobCol, tooLong) match {
        case BinaryValue(Types.BLOB, actual) => actual.length shouldBe 5
        case other                           => fail(s"unexpected blob value: $other")
      }
    }
  }

  "MySQLCaptureStore (Single-Table Destructive DDL Blast-Radius Isolation)" should {

    "seal dropped or truncated active tables to CAPTURE_STOPPED without disturbing healthy sibling subscriptions" in {
      val store = h2MySqlStore()
      val schemaJson =
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}"""

      val doomedSchema  = store.rememberSchema("doomed_orders", schemaJson)
      val healthySchema = store.rememberSchema("healthy_orders", schemaJson)

      store.register("sub-doomed", "doomed_orders", "g1", doomedSchema.id)
      store.register("sub-healthy", "healthy_orders", "g1", healthySchema.id)

      store.bind("sub-doomed", CapturePoint("binlog.000001", 100L, 0), "{}", stop = false)
      store.bind("sub-healthy", CapturePoint("binlog.000001", 120L, 0), "{}", stop = false)

      // Upstream DBA drops doomed_orders mid-stream: must NOT throw, must fence sub-doomed, and leave sub-healthy intact!
      store.dropSchema("doomed_orders", Some((CapturePoint("binlog.000001", 500L, 0), "{}")))

      store.subscription("sub-doomed").get.status shouldBe "CAPTURE_STOPPED"
      store.isDestructivelyFenced("sub-doomed") shouldBe true
      store.hasActive("doomed_orders") shouldBe false

      store.subscription("sub-healthy").get.status shouldBe "CAPTURE_READY"
      store.isDestructivelyFenced("sub-healthy") shouldBe false
      store.hasActive("healthy_orders") shouldBe true

      // Startup control audit must NOT demand a synthetic pekko_capture_control STOP row for DDL-dropped K!
      val requiredKeys = store.requiredControls("", 128).map(_._1)
      requiredKeys should contain("B:sub-doomed")
      requiredKeys should contain("B:sub-healthy")
      requiredKeys should not contain "K:sub-doomed"
    }

    "reconcile Debezium vs MySQL Connector/J JDBC type codes for TIMESTAMP, JSON, and BLOB" in {
      BootstrapSchemaCompatibility.compatible(Types.TIMESTAMP_WITH_TIMEZONE, "TIMESTAMP", Types.TIMESTAMP) shouldBe true
      BootstrapSchemaCompatibility.compatible(Types.OTHER, "JSON", Types.LONGVARCHAR) shouldBe true
      BootstrapSchemaCompatibility.compatible(Types.OTHER, "JSON", Types.CHAR) shouldBe true
      BootstrapSchemaCompatibility.compatible(Types.BLOB, "BLOB", Types.LONGVARBINARY) shouldBe true

      val jsonAndTimeSchema =
        """{"columns":[
          |  {"name":"id","jdbcType":-5,"typeName":"BIGINT"},
          |  {"name":"doc","jdbcType":1111,"typeName":"JSON"},
          |  {"name":"tm","jdbcType":92,"typeName":"TIME"}
          |],"primaryKeyColumnNames":["id"]}""".stripMargin
      val codec = new BootstrapRowCodec(jsonAndTimeSchema)
      codec.columns.map(_._1) shouldBe Vector("id", "doc", "tm")
    }

    "preserve JsString primaryKey wire format in CdcColumnProjection.rewriteBatch and parse Debezium defaultValueExpression" in {
      val debSchemaJson =
        """{"columns":[
          |  {"name":"id","jdbcType":-5,"typeName":"BIGINT","optional":false},
          |  {"name":"secret_col","jdbcType":12,"typeName":"VARCHAR","optional":true},
          |  {"name":"full_name","jdbcType":12,"typeName":"VARCHAR","optional":false,"defaultValueExpression":"anon"}
          |],"primaryKeyColumnNames":["id"]}""".stripMargin
      val parsed = CdcTableSchema.parse(debSchemaJson)
      parsed.columns.find(_.name == "full_name").flatMap(_.defaultValue) shouldBe Some("anon")

      val proj = CdcColumnProjection(
        dropColumns = Set("secret_col"),
        renameColumns = Map("full_name" -> "user_name"),
        computedDefaults = Map("tenant_id" -> JsString("t-01")),
        protectedPrimaryKeys = Set("id")
      )
      val projectedSchema = proj.projectSchema(parsed)
      projectedSchema.columns.map(_.name) shouldBe Vector("id", "user_name", "tenant_id")

      val env = MySQLCdcEnvelope(
        version = 1,
        op = CdcOperation.Create,
        key = JsObject("id" -> JsNumber(1)),
        before = None,
        after = Some(JsObject("id" -> JsNumber(1), "secret_col" -> JsString("pii"), "full_name" -> JsString("Alice"))),
        source = MySQLCdcSourcePosition(
          connectorId = "c1",
          database = "db",
          table = "t",
          snapshot = false,
          file = Some("binlog.000001"),
          position = Some(100L),
          row = Some(0),
          eventTimestampMillis = Some(1000L)
        )
      )
      val rewrittenEnv = proj.rewriteEnvelope(env)
      val afterObj     = rewrittenEnv.after.get.asJsObject
      afterObj.fields.keySet shouldBe Set("id", "user_name", "tenant_id")
      afterObj.fields("user_name") shouldBe JsString("Alice")
      afterObj.fields("tenant_id") shouldBe JsString("t-01")

      val rawUpper = s"""{"schemaFingerprint":"${parsed.schemaId}"}"""
      val batch = CdcCapturedBatch(
        sourceNodeId = "n1",
        partitionId = "p1",
        batchSequence = 1L,
        batchId = "b1",
        cursor = CdcCaptureCursor("mysql-binlog", "binlog.000001:100", rawUpper),
        rows = Vector.empty
      )
      val rewritten = proj.rewriteBatch(batch, Some(projectedSchema))
      val upperObj  = rewritten.cursor.upperBound.parseJson.asJsObject
      upperObj.fields("primaryKey") shouldBe JsString("id")
      upperObj.fields("schemaFingerprint") shouldBe JsString(projectedSchema.schemaId)
      upperObj.fields("sourceSchemaFingerprint") shouldBe JsString(parsed.schemaId)

      // Verify TargetTableMetadata.parseIdentity accepts sourceSchemaFingerprint on MySQL targets
      val fullUpper = JsObject(
        "version"           -> JsNumber(2),
        "connectorId"       -> JsString("primary"),
        "database"          -> JsString("db"),
        "table"             -> JsString("t"),
        "primaryKey"        -> JsString("id"),
        "columns"           -> JsArray(JsObject("name" -> JsString("id"), "jdbcType" -> JsNumber(-5), "typeName" -> JsString("BIGINT"))),
        "schemaFingerprint" -> JsString(parsed.schemaId),
        "groupProtocol"     -> MySQLCdcGroupProtocol("sub-1", "g1", "uuid-1").json
      ).compactPrint
      val fullBatch = batch.copy(cursor = CdcCaptureCursor(MySQLCdcGroupProtocol.CursorKind, "binlog.000001:100", fullUpper))
      val fullRewritten = proj.rewriteBatch(fullBatch, Some(projectedSchema))
      val parsedId      = TargetTableMetadata.parseIdentity(fullRewritten.cursor.upperBound)
      parsedId.schemaFingerprint shouldBe projectedSchema.schemaId
      parsedId.columns.map(_.name) shouldBe Vector("id", "user_name", "tenant_id")

      // Verify BootstrapReplaySink.beforeTargetWrite accepts sourceSchemaFingerprint matching pekko_bootstrap_targets
      val dbName  = "replay_proj_" + UUID.randomUUID().toString.replace("-", "")
      val h2Url   = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val setupCn = DriverManager.getConnection(h2Url, "sa", "")
      try {
        val st = setupCn.createStatement()
        st.execute(
          "CREATE TABLE pekko_bootstrap_targets(target_key CHAR(64) PRIMARY KEY, bootstrap_id VARCHAR(128) NOT NULL, table_name VARCHAR(128) NOT NULL, schema_id CHAR(64) NOT NULL)"
        )
        st.execute(
          "CREATE TABLE pekko_sync_cdc_group_ledger(group_id CHAR(64) PRIMARY KEY, evidence LONGTEXT NOT NULL, committed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL)"
        )
        st.execute(
          "CREATE TABLE t_tgt(id BIGINT PRIMARY KEY, user_name VARCHAR(64) NOT NULL, tenant_id VARCHAR(32) NOT NULL)"
        )
        val ps = setupCn.prepareStatement("INSERT INTO pekko_bootstrap_targets VALUES(?,?,?,?)")
        ps.setString(1, MySQLCdcGroup.hash("t_tgt"))
        ps.setString(2, "sub-1")
        ps.setString(3, "t_tgt")
        ps.setString(4, parsed.schemaId) // Source unprojected schema_id!
        ps.executeUpdate()
        ps.close()
        st.close()
      } finally setupCn.close()

      val proto  = MySQLCdcGroupProtocol("sub-1", "g1", "uuid-1")
      val rawEnv = env.copy(source = env.source.copy(connectorId = "primary", database = "db", table = "t"))
      val rawGrp = MySQLCdcGroup(MySQLCdcGroup.id(proto, rawEnv), Vector("single.c" -> rawEnv))
      val liveBatch = CdcCapturedBatch(
        sourceNodeId = "n1",
        partitionId = "mysql-cdc:primary",
        batchSequence = 1L,
        batchId = "b-live-1",
        cursor = CdcCaptureCursor(MySQLCdcGroupProtocol.CursorKind, "binlog.000001:100", fullUpper),
        rows = Vector(rawGrp.canonicalJson)
      )
      val projectedLiveBatch = proj.rewriteBatch(liveBatch, Some(projectedSchema))
      val replaySink = new BootstrapReplaySink(_ => DriverManager.getConnection(h2Url, "sa", ""))
        .bind(MySQLCdcApplyConfig("127.0.0.1", 3306, "public", "t_tgt", "sa", "", ledgerRetentionMinutes = 0))
      import scala.concurrent.Await
      import scala.concurrent.ExecutionContext.Implicits.global
      import scala.concurrent.duration._
      Await.result(replaySink.commitBatch("sub-1", "exec-1", projectedLiveBatch, _ => ()), 10.seconds)

      val verifyCn = DriverManager.getConnection(h2Url, "sa", "")
      try {
        val rs = verifyCn.createStatement().executeQuery("SELECT id, user_name, tenant_id FROM t_tgt")
        rs.next() shouldBe true
        rs.getLong(1) shouldBe 1L
        rs.getString(2) shouldBe "Alice"
        rs.getString(3) shouldBe "t-01"
        rs.close()
      } finally verifyCn.close()
    }

    "classify bootstrap contention and admission lock waits as retryable transient failures" in {
      val f1 = ExecutionFailure.from(new IllegalArgumentException("requirement failed: bootstrap already running"), "step")
      f1.code shouldBe ExecutionFailure.Transient
      ExecutionFailure.Retryable.contains(f1.code) shouldBe true

      val f2 = ExecutionFailure.from(new IllegalStateException("bootstrap registry admission timed out"), "init")
      f2.code shouldBe ExecutionFailure.Transient
      ExecutionFailure.Retryable.contains(f2.code) shouldBe true
    }

    "reconcile unbound F fences on active subscriptions and survive ACK checkpoint GC advancing past older offsets" in {
      val store = h2MySqlStore()
      val schemaJson =
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}"""
      val s = store.rememberSchema("orders_f", schemaJson)
      store.register("sub-active", "orders_f", "g1", s.id)
      store.bind("sub-active", CapturePoint("binlog.000001", 100L, 0), "{}", stop = false)
      store.registerFence("sub-active_F", "sub-active", "F", """{"window":"F"}""")

      val intents = store.reconcileUnboundControls()
      intents.map(_._2) should contain("F")

      // Append 40 ACKs, compact with retainRecentAcks = 32, and verify offset at an ACK <= checkpoint_seq still verifies!
      val offsets = (1 to 40).map { i =>
        val off = s"""{"file":"binlog.000001","pos":${200 + i * 10}}"""
        store.cover(off)
        off
      }
      store.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 32, maxDeleteRows = 100)
      noException should be thrownBy {
        store.verifiedOffsetSequence(offsets.last)
        store.verifiedOffsetSequence(offsets(8))
      }
    }
  }
}
