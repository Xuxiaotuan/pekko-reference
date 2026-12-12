package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.capture.mysql.SharedMySQLCapture
import cn.xuyinyin.magic.cdc.cluster.CaptureLease
import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CapturePoint, MySQLCaptureStore}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.DriverManager
import java.util.UUID
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.util.Using

class BoundSubscriptionProjectionsSpec extends AnyWordSpec with Matchers {
  "bound projections" should {
    "defer IO, cap the backlog and wake only once for a matching durable B under the active owner" in {
      val work = mutable.Queue.empty[Runnable]
      val ec = ExecutionContext.fromExecutor(job => work.enqueue(job))
      val url = s"jdbc:h2:mem:${UUID.randomUUID()};MODE=MySQL;DATABASE_TO_LOWER=TRUE"
      def open() = DriverManager.getConnection(url, "sa", "")
      Using.Manager { use =>
        val sql = use(use(open()).createStatement())
        sql.execute("""CREATE TABLE pekko_cdc_capture_subscription_v1(capture_id VARCHAR, task_id VARCHAR,
          state VARCHAR, capture_readiness VARCHAR, owner_attempt VARCHAR, capture_owner_epoch BIGINT,
          capture_lease_id VARCHAR, control_revision BIGINT, updated_at BIGINT)""")
        sql.execute("CREATE TABLE pekko_cdc_tasks_v1(task_id VARCHAR, capture_readiness VARCHAR, desired_state VARCHAR, phase VARCHAR)")
        val store = new MySQLCaptureStore(() => open(), "cap", "uuid", 100000)
        store.initialize()
        val source = MySQLCdcSourceConfig("cap", "localhost", 3306, "db", "a", "user", "secret", 10001, 128, 100)
        val state = MySQLCdcStateConfig("jdbc:mysql://localhost/state", "sdk", "test", "offsets", "history", 0)
        val reader = use(new SharedMySQLCapture(source, state, store))
        val entry = CdcCaptureRuntime.Entry(CdcCaptureSettings("cap", source, state, state.copy(username = "control"), "uuid", "state"),
          CaptureLease("cap", "uuid", "owner", 1L, "inc"), store, reader)
        val ids = Vector("a", "b", "c")
        ids.foreach { id =>
          val schema = store.rememberSchema(id,
            """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
          store.register(id, id, "g", schema.id)
          sql.execute(s"INSERT INTO pekko_cdc_capture_subscription_v1 VALUES ('cap','$id','QUEUED','B_PENDING',NULL,NULL,NULL,0,0)")
          sql.execute(s"INSERT INTO pekko_cdc_tasks_v1 VALUES ('$id','B_PENDING','RUNNING','QUEUED')")
        }
        val wakes = mutable.ArrayBuffer.empty[String]
        val reconciler = new CaptureSubscriptionReconciler("inc", _ => open(), onSubscriptionReady = id => wakes += id)(ec)
        var active = true
        val hints = new BoundSubscriptionProjections(() => Option.when(active)(entry), reconciler.publishSubscription, 2)(ec)
        hints.offer("a", 1L)
        work.dequeue().run()
        wakes shouldBe empty
        val seq = store.bindBatch(ids.map(id => (id, CapturePoint("mysql-bin.000001", 100L, 0), "{}"))).toMap
        def offer(id: String): Unit = hints.offer(id, seq(id).get)
        offer("a")
        hints.offer("b", -1L)
        offer("c")
        work.size shouldBe 1
        wakes shouldBe empty
        work.dequeue().run()
        wakes.toVector shouldBe Vector("a")
        offer("a")
        offer("b")
        work.dequeue().run()
        wakes.toVector shouldBe Vector("a", "b")
        offer("c")
        active = false
        work.dequeue().run()
        wakes.toVector shouldBe Vector("a", "b")
        val rows = use(sql.executeQuery("SELECT task_id FROM pekko_cdc_tasks_v1 WHERE capture_readiness='CAPTURE_READY' ORDER BY task_id"))
        Iterator.continually(rows.next()).takeWhile(identity).map(_ => rows.getString(1)).toVector shouldBe Vector("a", "b")
      }.get
    }
  }
}
