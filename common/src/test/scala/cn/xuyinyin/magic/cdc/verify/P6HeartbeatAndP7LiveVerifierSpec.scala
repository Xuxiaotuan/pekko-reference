package cn.xuyinyin.magic.cdc.verify

import cn.xuyinyin.magic.cdc.model.{CdcMetrics, CdcOperation, MySQLCdcEnvelope, MySQLCdcGroup, MySQLCdcSourcePosition}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.telemetry.WormholeHeartbeatDatamarker
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID

final class P6HeartbeatAndP7LiveVerifierSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  "WormholeHeartbeatDatamarker (P6 Zero-Write Freshness SLA)" should {
    "pulse immutable HEARTBEAT datamarkers into pekko_capture_control and export cdc_replication_freshness_lag_ms" in {
      val dbName = "hb_spec_" + UUID.randomUUID().toString.replace("-", "")
      val url    = s"jdbc:h2:mem:$dbName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val open: () => Connection = () => DriverManager.getConnection(url, "sa", "")

      val c = open()
      try {
        val st = c.createStatement()
        try {
          st.execute("""CREATE TABLE pekko_capture_control(operation_id VARCHAR(128) PRIMARY KEY, action VARCHAR(32) NOT NULL, table_name VARCHAR(128) NOT NULL, generation VARCHAR(128) NOT NULL)""")
        } finally st.close()
      } finally c.close()

      val t0      = System.currentTimeMillis() - 12L
      val pulsed  = WormholeHeartbeatDatamarker.pulseSourceHeartbeat(open, "cap-idle-1", t0)
      pulsed shouldBe t0

      val check = open()
      try {
        val rs = check.createStatement().executeQuery("SELECT operation_id, action, table_name, generation FROM pekko_capture_control")
        rs.next() shouldBe true
        val decoded = WormholeHeartbeatDatamarker.decodeEpochMs(rs.getString(1), rs.getString(3), rs.getString(4))
        decoded shouldBe Some(("cap-idle-1", t0))
        CdcMetrics.recordFreshnessWatermark("cap-idle-1", decoded.get._2, t0 + 18L)
        CdcMetrics.latestFreshnessLagMs("cap-idle-1") shouldBe Some(18L)
        CdcMetrics.renderPrometheus() should include("""cdc_replication_freshness_lag_ms{capture_id="cap-idle-1"} 18""")
        rs.close()
      } finally check.close()
    }
  }

  "LiveXorHashVerifier (P7 Dual-Fence Abelian Homomorphic Checksum)" should {
    "prove exact row-by-row equivalence across skewed source snapshot R_i + (R_i, V_END] log delta without locking" in {
      val dbName = "xor_spec_" + UUID.randomUUID().toString.replace("-", "")
      val srcUrl = s"jdbc:h2:mem:${dbName}_src;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val tgtUrl = s"jdbc:h2:mem:${dbName}_tgt;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val stUrl  = s"jdbc:h2:mem:${dbName}_state;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"

      val openSrc   = () => DriverManager.getConnection(srcUrl, "sa", "")
      val openTgt   = () => DriverManager.getConnection(tgtUrl, "sa", "")
      val openState = () => DriverManager.getConnection(stUrl, "sa", "")

      // 1. Source table at snapshot read view R_i holds rows (1 -> 100), (2 -> 200), (3 -> 300)
      val cs = openSrc()
      try {
        val s = cs.createStatement()
        try {
          s.execute("""CREATE TABLE "ledger_accts" ("id" BIGINT PRIMARY KEY, "balance" DECIMAL(14,2) NOT NULL, "tier" VARCHAR(16) NOT NULL)""")
          s.execute("""INSERT INTO "ledger_accts" VALUES (1, 100.00, 'silver'), (2, 200.00, 'gold'), (3, 300.00, 'bronze')""")
        } finally s.close()
      } finally cs.close()

      // 2. Between R_i (seq=0) and V_END (seq=3), 3 mutations commit to Shared Log L:
      //    - Update id=2: 200 -> 550 ('platinum')
      //    - Delete id=3
      //    - Create id=4: 900 ('vip')
      val store = new MySQLCaptureStore(openState, "cap-verify", "uuid-verify", 64L * 1024 * 1024)
      store.initialize()
      val sc = store.rememberSchema(
        "ledger_accts",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"},{"name":"balance","jdbcType":3,"typeName":"DECIMAL"},{"name":"tier","jdbcType":12,"typeName":"VARCHAR"}],"primaryKeyColumnNames":["id"]}"""
      )
      store.register("sub-v1", "ledger_accts", "g1", sc.id)
      store.bind("sub-v1", CapturePoint("bin.1", 1L, 0), """{"pos":1}""", stop = false)

      def pos(p: Long) =
        MySQLCdcSourcePosition("cap-verify", "db", "ledger_accts", snapshot = false, Some("bin.1"), Some(p), Some(0), None)
      def rowObj(id: Long, bal: String, tier: String) =
        JsObject("id" -> JsNumber(id), "balance" -> JsString(bal), "tier" -> JsString(tier))

      val e1 = MySQLCdcEnvelope(1, CdcOperation.Update, JsObject("id" -> JsNumber(2)), Some(rowObj(2, "200.00", "gold")), Some(rowObj(2, "550.00", "platinum")), pos(10L))
      val e2 = MySQLCdcEnvelope(1, CdcOperation.Delete, JsObject("id" -> JsNumber(3)), Some(rowObj(3, "300.00", "bronze")), None, pos(11L))
      val e3 = MySQLCdcEnvelope(1, CdcOperation.Create, JsObject("id" -> JsNumber(4)), None, Some(rowObj(4, "900.00", "vip")), pos(12L))

      val appended = store.appendBatchWithMeta(
        Vector(
          MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, e1), Vector("single.u" -> e1)),
          MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, e2), Vector("single.d" -> e2)),
          MySQLCdcGroup(MySQLCdcGroup.id(store.protocol, e3), Vector("single.c" -> e3))
        )
      )
      val vEndSeq = appended.flatMap(_._2.map(_.sequence)).max

      // 3. Target table at V_END reflects the exact post-V_END state {(1, 100, 'silver'), (2, 550, 'platinum'), (4, 900, 'vip')}
      //    while `openSrc` STILL holds the older snapshot state R_i!
      val ct = openTgt()
      try {
        val s = ct.createStatement()
        try {
          s.execute("""CREATE TABLE "ledger_accts" ("id" BIGINT PRIMARY KEY, "balance" DECIMAL(14,2) NOT NULL, "tier" VARCHAR(16) NOT NULL)""")
          s.execute("""INSERT INTO "ledger_accts" VALUES (1, 100.00, 'silver'), (2, 550.00, 'platinum'), (4, 900.00, 'vip')""")
        } finally s.close()
      } finally ct.close()

      // Without delta compensation, R_i != S(V_END) (detects skew!)
      val uncompensated = LiveXorHashVerifier.verifyOnline("t-1", openSrc, "ledger_accts", openTgt, "ledger_accts")
      uncompensated.consistent shouldBe false

      // With homomorphic delta (R_i, V_END], H_src(R_i) XOR Delta_H == H_tgt(V_END) matches bit-for-bit!
      val compensated = LiveXorHashVerifier.verifyOnline(
        "t-1",
        openSrc,
        "ledger_accts",
        openTgt,
        "ledger_accts",
        deltaWindowOpt = Some((store, "sub-v1", 0L, vEndSeq))
      )
      compensated.consistent shouldBe true
      compensated.deltaGroupsCompensated shouldBe 3
      compensated.compensatedSourceDigestHex shouldBe compensated.targetDigestHex

      // Tamper 1 cent on target -> immediately detected (`consistent = false`)!
      val tamper = openTgt()
      try tamper.createStatement().execute("""UPDATE "ledger_accts" SET "balance" = 550.01 WHERE "id" = 2""")
      finally tamper.close()

      val tamperedReport = LiveXorHashVerifier.verifyOnline(
        "t-1",
        openSrc,
        "ledger_accts",
        openTgt,
        "ledger_accts",
        deltaWindowOpt = Some((store, "sub-v1", 0L, vEndSeq))
      )
      tamperedReport.consistent shouldBe false
    }
  }
}
