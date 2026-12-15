package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.DriverManager
import java.util.UUID

/**
 * Regression suite for "registration residue": an unbound `B_PENDING` subscription row left behind by a task
 * that was registered and then cancelled before its BEGIN marker.
 *
 * Such a row blocks every later subscription for the same table with `table already subscribed`, which used to
 * force operators (and the benchmark harness) to invent a new table name for every re-run. The row owns no
 * source interval — no `B`, no `K` — so closing it cannot drop causality; but it must only be closed when
 * nothing can still bind it, i.e. when the owning control task is provably terminal.
 */
final class CaptureRegistrationResidueSpec extends AnyWordSpec with Matchers {

  private def jdbcFor(): (FencedJdbc, String) = {
    val db  = "residue_" + UUID.randomUUID().toString.replace("-", "")
    val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    (new FencedJdbc(() => DriverManager.getConnection(url, "sa", "")), url)
  }

  private def ddl(url: String): Unit = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val st = c.createStatement()
      try {
        st.execute(
          "CREATE TABLE pekko_capture_subscriptions(capture_id VARCHAR(64), request_id VARCHAR(128), " +
            "table_name VARCHAR(128), generation VARCHAR(128), status VARCHAR(32), schema_id VARCHAR(128), " +
            "b_point VARCHAR(256), k_point VARCHAR(256), b_seq BIGINT, last_group_seq BIGINT, " +
            "activation_bucket SMALLINT NOT NULL DEFAULT -1)")
        st.execute("CREATE TABLE pekko_capture_schemas(capture_id VARCHAR(64), table_name VARCHAR(128), schema_id VARCHAR(128))")
        st.execute("CREATE TABLE pekko_cdc_tasks_v1(task_id VARCHAR(128), desired_state VARCHAR(32), phase VARCHAR(32))")
      } finally st.close()
    } finally c.close()
  }

  private def store(jdbc: FencedJdbc): CaptureSubscriptionStore =
    new CaptureSubscriptionStore(
      captureId = "cap-1",
      lineage = "uuid-1",
      jdbc = jdbc,
      readFrame = (_, _) => Map.empty,
      protectGcAdmission = (_, _, _) => (),
      appendRaw = (_, _, _, _, _, _, _, _, _) => 0L,
      ackAncestor = (_, _, _) => true,
      taskIsTerminal = CaptureSubscriptionStore.taskIsTerminalInControl
    )

  private def seed(url: String, jdbc: FencedJdbc, table: String, schemaId: String, residue: String, taskState: String): Unit = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val st = c.createStatement()
      try {
        st.execute(s"INSERT INTO pekko_capture_schemas VALUES('cap-1','$table','$schemaId')")
        st.execute(
          s"INSERT INTO pekko_capture_subscriptions(capture_id, request_id, table_name, generation, status, schema_id) " +
            s"VALUES('cap-1','$residue','$table','g-old','B_PENDING','$schemaId')")
        if (taskState.nonEmpty) {
          val parts = taskState.split('|')
          st.execute(s"INSERT INTO pekko_cdc_tasks_v1 VALUES('$residue','${parts(0)}','${parts(1)}')")
        }
      } finally st.close()
    } finally c.close()
  }

  "capture registration" should {

    "reclaim an unbound B_PENDING row whose task was cancelled, so the table can be subscribed again" in {
      val (jdbc, url) = jdbcFor()
      ddl(url)
      seed(url, jdbc, "bench_t", "s1", "old-req", "CANCELED|CANCELED")
      val s = store(jdbc)

      val registered = jdbc.connection(c => s.register(c, "new-req", "bench_t", "g-new", "s1", None))
      registered.requestId shouldBe "new-req"
      registered.status shouldBe "B_PENDING"

      val statuses = jdbc.connection { c =>
        val st = c.createStatement()
        try {
          val rs = st.executeQuery(
            "SELECT request_id, status FROM pekko_capture_subscriptions ORDER BY request_id")
          val b = Vector.newBuilder[(String, String)]
          while (rs.next()) b += (rs.getString(1) -> rs.getString(2))
          b.result()
        } finally st.close()
      }
      statuses shouldBe Vector("new-req" -> "B_PENDING", "old-req" -> "CANCELED")
    }

    "reclaim an unbound B_PENDING row whose task row no longer exists at all" in {
      val (jdbc, url) = jdbcFor()
      ddl(url)
      seed(url, jdbc, "bench_t", "s1", "ghost", "")
      val s = store(jdbc)
      jdbc.connection(c => s.register(c, "new-req", "bench_t", "g-new", "s1", None)).status shouldBe "B_PENDING"
    }

    "keep the strict guard when the predecessor task is still live" in {
      val (jdbc, url) = jdbcFor()
      ddl(url)
      seed(url, jdbc, "bench_t", "s1", "live-req", "RUNNING|QUEUED")
      val s = store(jdbc)
      val error = intercept[IllegalArgumentException] {
        jdbc.connection(c => s.register(c, "new-req", "bench_t", "g-new", "s1", None))
      }
      error.getMessage should include("table already subscribed")
    }

    "never reclaim a row that owns a B interval" in {
      val (jdbc, url) = jdbcFor()
      ddl(url)
      seed(url, jdbc, "bench_t", "s1", "bound-req", "CANCELED|CANCELED")
      val c = DriverManager.getConnection(url, "sa", "")
      try {
        val st = c.createStatement()
        try st.execute("UPDATE pekko_capture_subscriptions SET b_point = 'B@mysql-bin.000001:100:0' WHERE request_id = 'bound-req'")
        finally st.close()
      } finally c.close()
      val s = store(jdbc)
      intercept[IllegalArgumentException] {
        jdbc.connection(cn => s.register(cn, "new-req", "bench_t", "g-new", "s1", None))
      }
    }
  }
}
