package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  BatchCommitResult,
  CdcCapturedBatch,
  CdcExecutionException,
  CdcOperation,
  CompressedPushBatch,
  ExecutionFailure,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcSourcePosition
}
import cn.xuyinyin.magic.cdc.schema.{CdcColumnProjection, CdcTableSchema, ProjectedSinkApplyEngine}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureTableGraphAccess
import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import cn.xuyinyin.magic.cdc.telemetry.CdcTraceContext
import cn.xuyinyin.magic.cdc.worker.sink.postgres.{PostgresSinkApplyEngine, PostgresSinkConfig}

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import spray.json._

import java.sql.{Connection, DriverManager, SQLException}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._

class CdcMultiWaveChaosSoakSpec extends AnyFlatSpec with Matchers with Eventually {
  Class.forName("org.h2.Driver")

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(8, Seconds), interval = Span(40, Millis))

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

  "Multi-wave chaos soak" should "preserve zero data loss/duplication, column projection, cold-actor auto-wake, and W3C traceparent spans across Artery drops and Sink 08S01 faults" in {
    CdcTraceContext.resetForTest()
    val system = ActorSystem[Nothing](
      Behaviors.empty,
      "chaos-soak-system",
      ConfigFactory.parseString("pekko.actor.provider = local")
    )
    implicit val ec: ExecutionContext = system.executionContext
    implicit val mat: Materializer    = SystemMaterializer(system).materializer

    val openL      = openH2MySql("chaos_l")
    val openTarget = openH2Postgres("chaos_pg_target")
    val store      = new MySQLCaptureStore(openL, "chaos-cap-1", "chaos-uuid-001", maxBytes = 64L * 1024 * 1024)
    store.initialize()

    val sourceSchemaJson =
      """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT","optional":false},{"name":"amount","jdbcType":-5,"typeName":"BIGINT","optional":false},{"name":"secret_note","jdbcType":12,"typeName":"VARCHAR","optional":true}],"primaryKeyColumnNames":["id"]}"""
    val schemaRecord       = store.rememberSchema("orders", sourceSchemaJson)
    val parsedSourceSchema = CdcTableSchema.parse(schemaRecord.definition)

    // Initialize projected PostgreSQL target (`amount -> total_cents`, drop `secret_note`, inject `region`)
    val projection = CdcColumnProjection(
      renameColumns = Map("amount" -> "total_cents"),
      dropColumns = Set("secret_note"),
      computedDefaults = Map("region" -> JsString("ap-east")),
      protectedPrimaryKeys = Set("id")
    )

    val initConn = openTarget()
    try {
      PostgresSinkApplyEngine.ensureLedgerSchema(initConn)
      val st = initConn.createStatement()
      try {
        st.execute(
          """CREATE TABLE "orders_projected" (
            |  "id" BIGINT PRIMARY KEY,
            |  "total_cents" BIGINT NOT NULL,
            |  "region" VARCHAR(64) NOT NULL
            |)""".stripMargin
        )
      } finally st.close()
    } finally initConn.close()

    val subId      = "chaos-sub-orders"
    val generation = "gen-chaos-1"
    val profileSeq = store.rememberProfile("""{"database":"shop"}""")
    val anchor     = """{"server":"chaos-cap-1","lsn":0}"""
    store.coverSequence(anchor, Vector(profileSeq))
    store.registerAnchored(subId, "orders", generation, schemaRecord.id, anchor)
    store.bind(subId, CapturePoint("mysql-bin.000001", 10L, 0), anchor, stop = false)
    val bSeq = store.barrierSequence(subId, stop = false).toVector
    store.coverSequence(anchor, profileSeq +: bSeq)
    store.subscription(subId).get.status shouldBe "CAPTURE_READY"

    val basePgSink = new PostgresSinkApplyEngine(
      openTarget,
      PostgresSinkConfig(targetTable = "orders_projected", primaryKeyColumns = Vector("id"))
    )
    val projectedSink = new ProjectedSinkApplyEngine(
      basePgSink,
      projection,
      resolveTargetSchema = Some(_ => Some(parsedSourceSchema))
    )

    val injectTransientFault = new AtomicBoolean(false)
    val faultInjectedCount   = new AtomicLong(0L)
    val chaosSink = new SinkApplyEngine {
      override def commit(
          sId: String,
          execId: String,
          batch: CdcCapturedBatch
        )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
        if (injectTransientFault.compareAndSet(true, false)) {
          faultInjectedCount.incrementAndGet()
          val sqlErr = new SQLException("link failure", "08S01")
          Future.failed(
            new CdcExecutionException(
              ExecutionFailure(
                ExecutionFailure.CommitUnknown,
                "postgres-sink-commit",
                Some(batch.batchId),
                releaseConfirmed = true
              ),
              sqlErr
            )
          )
        } else {
          projectedSink.commit(sId, execId, batch)
        }
    }

    val latestCp = new AtomicReference[Option[BatchCheckpoint]](None)
    val journal = new TableGraphJournal {
      override def persist(cp: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
        latestCp.set(Some(cp))
        Future.successful(cp.batchSequence + 1L)
      }
      override def latest: Option[BatchCheckpoint] = latestCp.get()
    }

    val captureAccess = new CaptureTableGraphAccess(store, "shop")
    val consumerId    = CaptureConsumerIdentity.workflow("chaos-cap-1", subId, "chaos-cap-1", "chaos-exec")
    def buildGraph(): TableCdcGraph =
      new TableCdcGraph(
        captureAccess,
        TableGraphSettings(subId, "chaos-cap-1", "chaos-exec", consumerId, batchSize = 8),
        chaosSink,
        journal
      )

    val shardProbe = TestProbe[ClusterSharding.ShardCommand]()(system)
    val actor = system.systemActorOf(
      TableActor.sharded(
        tableId = subId,
        shard = shardProbe.ref,
        graph = () => buildGraph(),
        idlePassivateAfter = Some(30.seconds),
        autoRecoverOnPush = Some(() => Future.successful(store.subscriptionsWithPendingStreamWork().contains(subId))),
        maxTransientRetries = 6
      ),
      "chaos-table-actor"
    )

    val replyProbe = TestProbe[TableActor.Reply]()(system)
    val lastPushed = new AtomicLong(0L)

    def appendAndMaybePush(wave: Int, rowId: Long, amount: Long, dropArteryPacket: Boolean): String = {
      val pos      = 100L + wave * 10L
      val tp       = CdcTraceContext.newTraceparent(System.currentTimeMillis() - 5L)
      val isUpdate = wave == 10
      val env = MySQLCdcEnvelope(
        version = 1,
        op = if (isUpdate) CdcOperation.Update else CdcOperation.Create,
        key = JsObject("id" -> JsNumber(rowId)),
        before =
          if (isUpdate)
            Some(
              JsObject(
                "id"          -> JsNumber(rowId),
                "amount"      -> JsNumber(rowId * 100L),
                "secret_note" -> JsString("prev")
              )
            )
          else None,
        after = Some(
          JsObject(
            "id"          -> JsNumber(rowId),
            "amount"      -> JsNumber(amount),
            "secret_note" -> JsString(s"pii-$wave")
          )
        ),
        source = MySQLCdcSourcePosition(
          "chaos-cap-1",
          "shop",
          "orders",
          snapshot = false,
          Some("mysql-bin.000001"),
          Some(pos),
          Some(0),
          Some(1000L + wave)
        )
      )
      val gid   = MySQLCdcGroup.id(store.protocol, env)
      val group = MySQLCdcGroup(gid, Vector(("single." + env.op.code) -> env))
      val meta = store
        .appendBatchWithMeta(Vector(group))
        .head
        ._2
        .getOrElse(throw new IllegalStateException("missing appended route metadata"))
      store.coverSequence(s"""{"server":"chaos-cap-1","lsn":$pos}""", profileSeq +: bSeq :+ meta.sequence)
      val prevSeq = lastPushed.getAndSet(meta.sequence)

      if (!dropArteryPacket) {
        val childTp = CdcTraceContext.childTraceparent(tp)
        val pushed  = meta.copy(prevSubscriptionSeq = prevSeq, traceparent = Some(childTp))
        val packed  = CapturePayloadCodec.packPushBatch(Vector(pushed))
        actor ! TableActor.PushCompressedBatch(CompressedPushBatch(subId, packed, Some(childTp)))
      }
      tp
    }

    try {
      actor ! TableActor.Start(replyProbe.ref)
      replyProbe.expectMessage(TableActor.Started)

      // Waves 1..5: mixed Artery pushes + deliberate Artery packet drops (forcing L fallback)
      for (w <- 1 to 5) {
        appendAndMaybePush(w, rowId = w.toLong, amount = w * 100L, dropArteryPacket = (w % 2 == 0))
      }

      // Wave 6: inject transient 08S01 Sink failure -> automatic exponential retry recovery
      injectTransientFault.set(true)
      appendAndMaybePush(6, rowId = 6L, amount = 600L, dropArteryPacket = false)

      eventually {
        faultInjectedCount.get() shouldBe 1L
        val seqVal = latestCp
          .get()
          .map(_.cursor.value.parseJson.asJsObject.fields("sequence").asInstanceOf[JsNumber].value.toLong)
          .getOrElse(0L)
        seqVal should be >= 6L
      }

      // Cold-table idle stop -> Wave 7..12 wake actor automatically via PushCompressedBatch + autoRecoverOnPush!
      actor ! TableActor.Stop(replyProbe.ref)
      replyProbe.expectMessage(TableActor.Stopped)

      for (w <- 7 to 12) {
        val rowId = if (w == 10) 2L else w.toLong // wave 10 updates row 2 to 9999
        val amt   = if (w == 10) 9999L else w * 100L
        appendAndMaybePush(w, rowId = rowId, amount = amt, dropArteryPacket = (w == 9))
      }

      eventually {
        val conn = openTarget()
        try {
          val rs =
            conn.createStatement().executeQuery("""SELECT COUNT(*), SUM("total_cents") FROM "orders_projected"""")
          try {
            rs.next() shouldBe true
            // Rows 1, 2(updated to 9999), 3, 4, 5, 6, 7, 8, 9, 11, 12 => 11 distinct rows!
            rs.getLong(1) shouldBe 11L
            val expectedSum = (1L + 3 + 4 + 5 + 6 + 7 + 8 + 9 + 11 + 12) * 100L + 9999L
            rs.getLong(2) shouldBe expectedSum
          } finally rs.close()

          val r2 = conn
            .createStatement()
            .executeQuery("""SELECT "total_cents", "region" FROM "orders_projected" WHERE "id" = 2""")
          try {
            r2.next() shouldBe true
            r2.getLong(1) shouldBe 9999L
            r2.getString(2) shouldBe "ap-east"
          } finally r2.close()
        } finally conn.close()
      }

      // Verify end-to-end W3C traceparent spans & live ActorInspection telemetry
      CdcTraceContext.completedSpanCount should be > 0L
      val recentSpans = CdcTraceContext.recentCompletedSpans(8)
      recentSpans should not be empty
      recentSpans.head.subscriptionId shouldBe subId
      CdcTraceContext.isValid(recentSpans.head.traceparent) shouldBe true

      val inspectProbe = TestProbe[TableActor.ActorInspectionReply]()(system)
      actor ! TableActor.InspectActor(inspectProbe.ref)
      val detail = inspectProbe.receiveMessage(3.seconds)
      detail.behaviorState shouldBe "StreamingActive"
      detail.lastTraceparent.isDefined shouldBe true
      CdcTraceContext.isValid(detail.lastTraceparent.get) shouldBe true
    } finally {
      system.terminate()
    }
  }
}
