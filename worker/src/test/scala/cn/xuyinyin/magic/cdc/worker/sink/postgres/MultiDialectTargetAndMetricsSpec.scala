package cn.xuyinyin.magic.cdc.worker.sink.postgres

import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcPlatformSettings, CdcTaskRequest}
import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{CdcCaptureCursor, CdcCapturedBatch, CdcMetrics, CdcOperation, Committed}
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapTarget
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec
import cn.xuyinyin.magic.testkit.STSpec
import com.typesafe.config.ConfigFactory
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

class MultiDialectTargetAndMetricsSpec extends STSpec {

  private def newPgModeDb(): () => Connection = {
    val dbName = "pg_multi_dialect_" + UUID.randomUUID().toString.replace("-", "")
    val url =
      s"jdbc:h2:mem:$dbName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  "Multi-dialect target configuration & end-to-end PostgreSQL bootstrap/replay/metrics" should {

    "parse named mysql and postgres target endpoints and preserve backward-compatible task fingerprints" in {
      val hocon =
        """
          |pekko.cdc.mysql-cdc.state-jdbc {
          |  url = "jdbc:mysql://127.0.0.1:3306/cdc_state"
          |  username = "cdc_control"
          |  password = "secret"
          |  offset-table = "capture_offsets"
          |  history-table = "capture_history"
          |  offset-flush-interval-ms = 1000
          |}
          |pekko.cdc.cdc-platform {
          |  enabled = true
          |  runtime-role = "worker"
          |  captures = [
          |    {
          |      id = "primary"
          |      host = "127.0.0.1"
          |      port = 3306
          |      database = "shop"
          |      username = "cdc_source"
          |      password = "secret"
          |      server-id = 18501
          |      source-lineage = "11111111-1111-1111-1111-111111111111"
          |      state-lineage = "22222222-2222-2222-2222-222222222222"
          |      exclusive-sdk-accounts = true
          |      sdk-state-username = "cdc_sdk"
          |      sdk-state-password = "secret"
          |    }
          |  ]
          |  targets = [
          |    {
          |      id = "pg-warehouse"
          |      dialect = "postgres"
          |      url = "jdbc:postgresql://127.0.0.1:5432/analytics"
          |      username = "pg_writer"
          |      password = "pg_secret"
          |    },
          |    {
          |      id = "mysql-dr"
          |      dialect = "mysql"
          |      url = "jdbc:mysql://127.0.0.1:3307/shop_dr"
          |      username = "dr_writer"
          |      password = "dr_secret"
          |    }
          |  ]
          |}
          |""".stripMargin

      val settings = CdcPlatformSettings.load(ConfigFactory.parseString(hocon)).get
      settings.targets.map(_.id) shouldBe Vector("pg-warehouse", "mysql-dr")
      settings.target("pg-warehouse").dialect shouldBe "postgres"
      settings.target("pg-warehouse").toString should include("<credentials-redacted>")

      intercept[CdcPlatformException] {
        settings.target("unknown-sink")
      }.code shouldBe "TARGET_NOT_CONFIGURED"

      val defaultTask = CdcTaskRequest("req-1", "primary", "orders", "gen-1", "orders_mirror")
      val pgTask      = defaultTask.copy(targetId = Some("pg-warehouse"))

      defaultTask.canonical should not include "targetId"
      pgTask.canonical should include(""""targetId":"pg-warehouse"""")
      defaultTask.fingerprint should not be pgTask.fingerprint
    }

    "drive BootstrapTarget(dialect=postgres) snapshot pages, PostgresSinkApplyEngine replay, and verifyGroup proof" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      val open                          = newPgModeDb()
      val init                          = open()
      try {
        init
          .createStatement()
          .execute("""CREATE TABLE "orders_pg_full" ("id" BIGINT PRIMARY KEY, "customer" VARCHAR(64) NOT NULL)""")
      } finally init.close()

      val schemaDef =
        """{"primaryKeyColumnNames":["id"],"columns":[
          |  {"name":"id","jdbcType":-5,"typeName":"BIGINT","optional":false},
          |  {"name":"customer","jdbcType":12,"typeName":"VARCHAR","optional":false}
          |]}""".stripMargin
      val codec  = new BootstrapRowCodec(schemaDef)
      val target = new BootstrapTarget(open, "orders_pg_full", codec, "boot-pg-1", dialect = "postgres")

      // 1. Claim empty PostgreSQL target table and apply a baseline snapshot page
      target.claim()
      val snapRows = Vector(
        JsObject("id" -> JsNumber(1), "customer" -> JsString("alice")),
        JsObject("id" -> JsNumber(2), "customer" -> JsString("bob"))
      )
      target.applyPage("win-0", 0, "manifest-0", snapRows) shouldBe true
      target.verifyPage("win-0", 0, "manifest-0", snapRows)

      // 2. Apply incremental (B, F] replay group via PostgresSinkApplyEngine using embedded cursor groupProtocol
      val protocol = CdcGroupProtocol("boot-pg-1", "gen-1", "11111111-1111-1111-1111-111111111111")
      val env = CdcEnvelope(
        version = 1,
        op = CdcOperation.Update,
        key = JsObject("id" -> JsNumber(1)),
        before = Some(JsObject("id" -> JsNumber(1), "customer" -> JsString("alice"))),
        after = Some(JsObject("id" -> JsNumber(1), "customer" -> JsString("alice-updated"))),
        source = CdcSourcePosition(
          "primary",
          "shop",
          "orders",
          snapshot = false,
          Some("mysql-bin.000001"),
          Some(500L),
          Some(0),
          Some(1700000000000L))
      )
      val group        = CdcGroup(CdcGroup.id(protocol, env), Vector("single.u" -> env))
      val identityJson = JsObject("sequence" -> JsNumber(1), "groupProtocol" -> protocol.json).compactPrint
      val batch = CdcCapturedBatch(
        sourceNodeId = "primary",
        partitionId = "boot-pg-1",
        batchSequence = 0L,
        batchId = "replay-0",
        cursor = CdcCaptureCursor("mysql.binlog.groups.v1", identityJson, identityJson),
        rows = Vector(group.canonicalJson)
      )

      val pgSink = new PostgresSinkApplyEngine(open, PostgresSinkConfig("orders_pg_full", Vector("id")))
      Await.result(pgSink.commit("boot-pg-1", "exec-1", batch), 5.seconds) shouldBe a[Committed]

      // 3. BootstrapTarget.verifyGroup must validate the exact co-committed evidence in pekko_sync_cdc_group_ledger!
      target.verifyGroup(group.canonicalJson, identityJson)
      target.activate("""{"activated":true}""")
      target.activation shouldBe Some("""{"activated":true}""")

      val check = open()
      try {
        val rs =
          check.createStatement().executeQuery("""SELECT "customer" FROM "orders_pg_full" WHERE "id" = 1""")
        rs.next() shouldBe true
        rs.getString(1) shouldBe "alice-updated"
      } finally check.close()
    }

    "expose Prometheus sink commit latency histogram and active entity gauges" in {
      CdcMetrics.updateWorkerActiveEntities(12)
      CdcMetrics.recordSinkCommitDurationNanos(8L * 1000000L) // 8ms -> falls into <=0.01s bucket
      CdcMetrics.recordCaptureAppended("primary", groups = 5, binlogLagMs = 14L)

      val prom = CdcMetrics.renderPrometheus(Map("STREAMING" -> 120L, "PAUSED" -> 1L))
      prom should include("cdc_worker_active_entities 12")
      prom should include("""cdc_sink_commit_duration_seconds_bucket{le="0.01"}""")
      prom should include("cdc_sink_commit_duration_seconds_count")
      prom should include("""cdc_capture_groups_appended_total{capture="primary"}""")
      prom should include("""cdc_capture_binlog_lag_ms{capture="primary"} 14""")
      prom should include("""cdc_tasks_by_phase{phase="STREAMING"} 120""")
    }
  }
}
