package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.model.{
  CdcExecutionException,
  CdcFastJson,
  CdcOperation,
  ExecutionFailure,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol,
  MySQLCdcSourcePosition
}
import cn.xuyinyin.magic.testkit.STSpec
import spray.json._

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.sql.{Connection, DriverManager}
import java.util.{HexFormat, UUID}

class CaptureLogPartitionAndFastCodecSpec extends STSpec {

  private def referenceCanonical(value: JsValue): String = value match {
    case JsObject(fields) =>
      fields.toVector
        .sortBy(_._1)
        .map { case (k, v) => JsString(k).compactPrint + ":" + referenceCanonical(v) }
        .mkString("{", ",", "}")
    case JsArray(elems) => elems.map(referenceCanonical).mkString("[", ",", "]")
    case scalar         => scalar.compactPrint
  }

  private def referenceSha256(value: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)))

  private def newH2MySqlModeDb(): () => Connection = {
    val dbName = "cdc_part_spec_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  "Capture log consumers" should {
    "require resync for an active workflow after K and preserve retained groups for bootstrap drain" in {
      val store = new MySQLCaptureStore(newH2MySqlModeDb(), "cap-stop", "lineage", maxBytes = 1024L * 1024)
      store.initialize()
      val schema = store.rememberSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      val subscription = "sub-orders"
      store.register(subscription, "orders", "g1", schema.id)
      val file = "mysql-bin.000001"
      val bSeq = store.bind(subscription, CapturePoint(file, 100L, 0), "{}", stop = false).bSequence.get
      val workflow = "c" * 64
      val bootstrap = "b" * 64
      store.registerConsumer(workflow, "WORKFLOW", subscription, "worker", bSeq)
      store.registerConsumer(bootstrap, "BOOTSTRAP", subscription, "bootstrap", bSeq)

      val row = JsObject("id" -> JsNumber(1))
      val env = MySQLCdcEnvelope(
        1,
        CdcOperation.Create,
        row,
        None,
        Some(row),
        MySQLCdcSourcePosition("cap-stop", "shop", "orders", false, Some(file), Some(110L), Some(0), None))
      val group = MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, env), Vector("single.c" -> env))
      val groupSeq = store.append(group).get
      store.readForConsumer(subscription, bSeq, 10, workflow).map(_.sequence) shouldBe Vector(groupSeq)
      store.readForConsumer(subscription, groupSeq, 10, workflow) shouldBe empty

      store.bind(subscription, CapturePoint(file, 120L, 0), "{}", stop = true).status shouldBe "CAPTURE_STOPPED"
      for (after <- Vector(bSeq, groupSeq)) {
        val thrown = intercept[CdcExecutionException] {
          store.readForConsumer(subscription, after, 10, workflow)
        }
        val failure = ExecutionFailure.from(new RuntimeException(thrown), "stream")
        failure.code shouldBe "capture_subscription_resync_required"
        ExecutionFailure.Retryable should not contain failure.code
      }
      store.readForConsumer(subscription, bSeq, 10, bootstrap).map(_.sequence) shouldBe Vector(groupSeq)
      store.readForConsumer(subscription, groupSeq, 10, bootstrap) shouldBe empty
    }
  }

  "CdcFastJson hot-path codec" should {

    "produce byte-for-byte identical canonical JSON and SHA-256 digests against spray-json reference" in {
      val protocol   = MySQLCdcGroupProtocol("cap-primary", "gen-7", "lineage-uuid-01")
      val trickyText = "quote\" slash\\ tab\t newline\n ctrl\u0007 unicode-\u96ea-\u200b-end"
      val env = MySQLCdcEnvelope(
        version = 1,
        op = CdcOperation.Update,
        key = JsObject("tenant_id" -> JsNumber(9), "id" -> JsNumber(9007199254740993L)),
        before = Some(
          JsObject(
            "z_note"    -> JsString(trickyText),
            "amount"    -> JsString("999999999999.99"),
            "active"    -> JsBoolean(false),
            "nullable"  -> JsNull,
            "id"        -> JsNumber(9007199254740993L),
            "tenant_id" -> JsNumber(9)
          )),
        after = Some(
          JsObject(
            "z_note"    -> JsString(trickyText + "!"),
            "amount"    -> JsString("1000000000000.00"),
            "active"    -> JsBoolean(true),
            "nullable"  -> JsString("filled"),
            "id"        -> JsNumber(9007199254740993L),
            "tenant_id" -> JsNumber(9)
          )),
        source = MySQLCdcSourcePosition(
          connectorId = "cap-primary",
          database = "shop",
          table = "orders",
          snapshot = false,
          file = Some("mysql-bin.000042"),
          position = Some(839201L),
          row = Some(3),
          eventTimestampMillis = Some(1704164645123L)
        )
      )

      val expectedEnvJson = referenceCanonical(
        JsObject(
          "version" -> JsNumber(1),
          "op"      -> JsString("u"),
          "key"     -> env.key,
          "before"  -> env.before.get,
          "after"   -> env.after.get,
          "source" -> JsObject(
            "connectorId"          -> JsString("cap-primary"),
            "database"             -> JsString("shop"),
            "table"                -> JsString("orders"),
            "snapshot"             -> JsBoolean(false),
            "file"                 -> JsString("mysql-bin.000042"),
            "position"             -> JsNumber(839201L),
            "row"                  -> JsNumber(3),
            "eventTimestampMillis" -> JsNumber(1704164645123L)
          )
        ))

      env.canonicalJson shouldBe expectedEnvJson

      val expectedGid = referenceSha256(
        referenceCanonical(
          JsArray(
            Vector(
              protocol.json,
              JsString("shop"),
              JsString("orders"),
              JsString("mysql-bin.000042"),
              JsNumber(839201L),
              JsNumber(3)))))
      val actualGid = MySQLCdcGroup.id(protocol, env)
      actualGid shouldBe expectedGid

      val group  = MySQLCdcGroup(actualGid, Vector("single.u" -> env))
      val parsed = MySQLCdcGroup.parse(group.canonicalJson, protocol)
      parsed shouldBe group

      val reboundProtocol = MySQLCdcGroupProtocol("sub-rebound-99", "gen-99", protocol.sourceLineage)
      val reboundGid      = MySQLCdcGroup.id(reboundProtocol, env)
      val reboundJson     = CdcFastJson.rebindCanonicalGroup(group.canonicalJson, reboundGid, group.members)
      reboundJson shouldBe MySQLCdcGroup(reboundGid, group.members).canonicalJson
      CdcFastJson.utf8ByteLength(reboundJson) shouldBe reboundJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong

      // Duplicate JSON keys must be rejected by strict Jackson streaming parser
      intercept[Exception] {
        CdcFastJson.parseJsValue("""{"a":1,"a":2}""")
      }
    }
  }

  "CaptureLogPartitionManager (Rolling RANGE Partitioning & Control-Frame Rescue)" should {

    "render valid MySQL REORGANIZE PARTITION and DROP PARTITION DDL statements" in {
      CaptureLogPartitionManager.buildPreSplitSql(200000L) should include("REORGANIZE PARTITION p_max INTO")
      CaptureLogPartitionManager.buildPreSplitSql(200000L) should include(
        "PARTITION p_200000 VALUES LESS THAN (200000)")
      CaptureLogPartitionManager.buildDropPartitionSql("p_100000") shouldBe
      "ALTER TABLE `pekko_capture_log` DROP PARTITION `p_100000`"

      intercept[IllegalArgumentException] {
        CaptureLogPartitionManager.buildDropPartitionSql("p_max")
      }
    }

    "preserve SCHEMA, BARRIER, PROFILE, and ACK proofs in pekko_capture_log_pinned after historical partitions drop" in {
      val open  = newH2MySqlModeDb()
      val store = new MySQLCaptureStore(open, "cap-1", "uuid-1", maxBytes = 64L * 1024 * 1024, partitionStep = 32L)
      store.initialize()

      // 1. Seal early metadata frames in window [0, 32): PROFILE (seq=1), SCHEMA (seq=2), BARRIER B (seq=3)
      store.rememberProfile("""{"database":"shop","protocol":1}""") shouldBe 1L
      val schema = store.rememberSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      store.register("sub-orders", "orders", "gen-1", schema.id)
      val bPoint = CapturePoint("mysql-bin.000001", 100L, 0)
      store.bind("sub-orders", bPoint, "{}", stop = false)

      val consumerId = "c" * 64
      store.registerConsumer(consumerId, "WORKFLOW", "sub-orders", "worker-1", 0L)

      val protocol   = store.protocol
      var lastOffset = ""
      var lastSeq    = 0L
      val groupSeqs  = Vector.newBuilder[Long]

      // 2. Append 80 GROUP + ACK pairs (crossing partition windows p_32, p_64, p_96, p_128, p_160)
      for (i <- 1 to 80) {
        val pos = 100L + i * 10L
        val env = MySQLCdcEnvelope(
          version = 1,
          op = CdcOperation.Create,
          key = JsObject("id" -> JsNumber(i)),
          before = None,
          after = Some(JsObject("id" -> JsNumber(i))),
          source = MySQLCdcSourcePosition(
            "cap-1",
            "shop",
            "orders",
            snapshot = false,
            Some("mysql-bin.000001"),
            Some(pos),
            Some(0),
            Some(1700000000000L + i))
        )
        val group = MySQLCdcGroup(MySQLCdcGroup.id(protocol, env), Vector("single.c" -> env))
        val gSeq  = store.append(group).get
        groupSeqs += gSeq
        lastSeq = gSeq
        lastOffset = s"""{"offset":{"file":"mysql-bin.000001","pos":$pos,"row":1}}"""
        store.cover(lastOffset, Vector(gSeq))
      }

      val recordedGroupSeqs = groupSeqs.result()

      // 3. Advance consumer floor to the 60th GROUP sequence and fold ACK checkpoint anchor retaining recent 32 ACKs
      store.projectConsumerJournal(
        consumer = consumerId,
        kind = "WORKFLOW",
        subscription = "sub-orders",
        node = "worker-1",
        floor = recordedGroupSeqs(59),
        revision = 10L,
        checkpointId = "ckpt-10"
      )
      store.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 32, maxDeleteRows = 5000)

      // 4. Execute rolling partition drop: windows [0, 32), [32, 64), [64, 96) must be dropped,
      //    while PROFILE, SCHEMA, and BARRIER B from [0, 32) are rescued into pekko_capture_log_pinned!
      val maint = store.maintainPartitions()
      maint.droppedPartitions should contain("p_32")
      maint.droppedPartitions should contain("p_64")
      maint.archivedControlRows should be >= 3
      maint.freedBytes should be > 0L

      // 5. Verify early GROUP rows in [0, 64) are physically gone from pekko_capture_log,
      //    while pinned metadata & active tail proofs remain 100% cryptographically valid!
      val checkConn = open()
      try {
        val rs = checkConn.createStatement().executeQuery("SELECT COUNT(*) FROM pekko_capture_log WHERE seq < 64")
        rs.next() shouldBe true
        rs.getInt(1) shouldBe 0
        rs.close()

        val pinnedRs = checkConn.createStatement().executeQuery("SELECT COUNT(*) FROM pekko_capture_log_pinned")
        pinnedRs.next() shouldBe true
        pinnedRs.getInt(1) should be >= 3
        pinnedRs.close()
      } finally checkConn.close()

      store.schema("orders").map(_.id) shouldBe Some(schema.id)
      store.subscription("sub-orders").flatMap(_.b) shouldBe Some(bPoint)
      store.verifyOffset(lastOffset)
      store.recoveryInventory._1 shouldBe true

      val tailEntries = store.read("sub-orders", after = 140L, limit = 50)
      tailEntries should not be empty
      tailEntries.last.sequence shouldBe lastSeq
    }
  }

  "Lock-free preflight and durable prevSubscriptionSeq warmup" should {
    "preserve fail-closed checks on empty reads and re-registrations while seeding prevSubscriptionSeq across B, F, and restarts" in {
      val open  = newH2MySqlModeDb()
      val store = new MySQLCaptureStore(open, "cap-fast", "lineage-fast", maxBytes = 1024L * 1024)
      store.initialize()
      val schema = store.rememberSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      val subId = "sub-fast-1"
      store.register(subId, "orders", "g1", schema.id)
      val file = "mysql-bin.000001"
      val bSeq = store.bind(subId, CapturePoint(file, 100L, 0), "{}", stop = false).bSequence.get

      val consumer = "e" * 64
      store.registerConsumer(consumer, "BOOTSTRAP", subId, "bootstrap", bSeq)
      // Idempotent lock-free re-registration on CAPTURE_READY subscription succeeds
      store.registerConsumer(consumer, "BOOTSTRAP", subId, "bootstrap", bSeq)
      // Conflicting consumer_kind must still fail closed
      intercept[IllegalArgumentException] {
        store.registerConsumer(consumer, "WORKFLOW", subId, "bootstrap", bSeq)
      }
      // Lock-free empty preflight returns empty without error
      store.readForConsumer(subId, bSeq, 16, consumer) shouldBe empty
      // Unregistered consumer must still fail closed on empty read
      intercept[IllegalArgumentException] {
        store.readForConsumer(subId, bSeq, 16, "f" * 64)
      }

      def mkGroup(pk: Long, pos: Long): MySQLCdcGroup = {
        val row = JsObject("id" -> JsNumber(pk))
        val env = MySQLCdcEnvelope(
          1,
          CdcOperation.Create,
          row,
          None,
          Some(row),
          MySQLCdcSourcePosition("cap-fast", "shop", "orders", false, Some(file), Some(pos), Some(0), None))
        MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, env), Vector("single.c" -> env))
      }

      // 1. First group right after B (no F yet) carries prevSubscriptionSeq == bSeq
      val g1 = mkGroup(1L, 110L)
      val r1 = store.appendBatchWithMeta(Vector(g1))
      val m1 = r1.head._2.get
      m1.prevSubscriptionSeq shouldBe bSeq

      // 2. Bind F fence after g1 (simulating snapshot completion): next group must switch prevSubscriptionSeq to fSeq
      store.registerFence(subId + "_F", subId, "F", """{"window":"F"}""")
      val fSeq = store.bindFence(subId + "_F", CapturePoint(file, 120L, 0), "{}")
      fSeq should be > m1.sequence

      val g2 = mkGroup(2L, 130L)
      val r2 = store.appendBatchWithMeta(Vector(g2))
      val m2 = r2.head._2.get
      m2.prevSubscriptionSeq shouldBe fSeq

      // 3. Brand-new MySQLCaptureStore instance (cold in-memory cache after Capture failover/restart)
      //    must recover prevSubscriptionSeq == m2.sequence and chain consecutive groups in the same batch!
      val restartedStore = new MySQLCaptureStore(open, "cap-fast", "lineage-fast", maxBytes = 1024L * 1024)
      val g3             = mkGroup(3L, 140L)
      val g4             = mkGroup(4L, 150L)
      val r34            = restartedStore.appendBatchWithMeta(Vector(g3, g4))
      val m3             = r34(0)._2.get
      val m4             = r34(1)._2.get
      m3.prevSubscriptionSeq shouldBe m2.sequence
      m4.prevSubscriptionSeq shouldBe m3.sequence

      // 4. Batched pendingStreamPage must identify unacknowledged groups and clear once consumer floor catches up
      val bootConsumer = cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity.bootstrap("cap-fast", subId, "g1")
      restartedStore.registerConsumer(bootConsumer, "BOOTSTRAP", subId, "bootstrap", bSeq)
      restartedStore.subscriptionsWithPendingStreamWork() should contain(subId)
      restartedStore.projectConsumerJournal(bootConsumer, "BOOTSTRAP", subId, "bootstrap", m4.sequence, 1L, "ckpt-1")
      restartedStore.subscriptionsWithPendingStreamWork() should not contain subId
    }

    "fuse GROUP batch append, last_group_seq, and cryptographic ACK coverage into one atomic commit via appendBatchAndCover" in {
      val rawOpen = newH2MySqlModeDb()
      val commits = new java.util.concurrent.atomic.AtomicInteger(0)
      val open: () => java.sql.Connection = () => {
        val underlying = rawOpen()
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

      val store = new MySQLCaptureStore(open, "cap-fused", "lineage-fused", maxBytes = 1024L * 1024)
      store.initialize()
      val profileSeq = store.rememberProfile("""{"database":"shop","protocol":1}""")
      val schema = store.rememberSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      val commitsAfterSchema = commits.get()
      store.schemaVersion("orders", schema.id) shouldBe schema
      commits.get() shouldBe commitsAfterSchema
      val subId = "sub-fused-1"
      store.register(subId, "orders", "g1", schema.id)
      val file = "mysql-bin.000001"
      val bSeq = store.bind(subId, CapturePoint(file, 100L, 0), "{}", stop = false).bSequence.get

      def mkGroup(pk: Long, pos: Long, valueIdOpt: Option[Long] = None): MySQLCdcGroup = {
        val keyRow = JsObject("id" -> JsNumber(pk))
        val valRow = JsObject("id" -> JsNumber(valueIdOpt.getOrElse(pk)))
        val env = MySQLCdcEnvelope(
          1,
          CdcOperation.Create,
          keyRow,
          None,
          Some(valRow),
          MySQLCdcSourcePosition("cap-fused", "shop", "orders", false, Some(file), Some(pos), Some(0), None))
        MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, env), Vector("single.c" -> env))
      }

      val g1      = mkGroup(1L, 110L)
      val g2      = mkGroup(2L, 120L)
      val offset1 = """{"offset":{"file":"mysql-bin.000001","pos":120,"row":1}}"""

      commits.set(0)
      val (appended1, ackSeq1) = store.appendBatchAndCover(
        Vector(g1, g2),
        offset1,
        priorReferences = Vector(profileSeq, bSeq),
        alreadyValidated = true,
        requireAllRouted = true)
      commits.get() shouldBe 1

      val m1 = appended1(0)._2.get
      val m2 = appended1(1)._2.get
      m1.prevSubscriptionSeq shouldBe bSeq
      m2.prevSubscriptionSeq shouldBe m1.sequence
      ackSeq1 shouldBe (m2.sequence + 1L)
      store.frontier shouldBe Some(offset1)
      store.lastAckSequence shouldBe ackSeq1
      store.verifyOffset(offset1)

      // Idempotent replay deduplicates GROUP sequences and chains a new covering ACK link -> parent ackSeq1
      val (replayed, replayAck) = store.appendBatchAndCover(
        Vector(g1, g2),
        offset1,
        priorReferences = Vector(profileSeq, bSeq),
        alreadyValidated = true,
        requireAllRouted = true)
      replayed.map(_._2.get.sequence) shouldBe Vector(m1.sequence, m2.sequence)
      replayAck shouldBe (ackSeq1 + 1L)
      store.lastAckSequence shouldBe replayAck
      store.verifyOffset(offset1)

      // Conflicting payload under the same group_id must still fail closed
      val conflicting = mkGroup(1L, 110L, valueIdOpt = Some(999L))
      intercept[IllegalArgumentException] {
        store.appendBatchAndCover(Vector(conflicting), offset1, Vector(profileSeq, bSeq))
      }

      // Unrouted table with requireAllRouted = true must roll back without advancing lastAckSequence or frontier
      val unroutedEnv = MySQLCdcEnvelope(
        1,
        CdcOperation.Create,
        JsObject("id" -> JsNumber(1)),
        None,
        Some(JsObject("id" -> JsNumber(1))),
        MySQLCdcSourcePosition("cap-fused", "shop", "unsubscribed_tbl", false, Some(file), Some(200L), Some(0), None))
      val unroutedGroup = MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, unroutedEnv), Vector("single.c" -> unroutedEnv))
      val badOffset     = """{"offset":{"file":"mysql-bin.000001","pos":200,"row":1}}"""
      intercept[IllegalArgumentException] {
        store.appendBatchAndCover(Vector(unroutedGroup), badOffset, Vector(profileSeq), requireAllRouted = true)
      }
      store.lastAckSequence shouldBe replayAck
      store.frontier shouldBe Some(offset1)
    }
  }
}
