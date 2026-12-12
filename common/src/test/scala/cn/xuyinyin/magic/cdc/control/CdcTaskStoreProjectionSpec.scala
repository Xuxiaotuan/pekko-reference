package cn.xuyinyin.magic.cdc.control

import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcPlatformLimits, CdcTaskRequest}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * The start-up projection must work in batches, and the batches must be correct across their boundaries.
 *
 * Why this test exists: on 2026-12-11 both capture pods stopped after `persistence schema ensured` and were killed
 * by the liveness probe every 66 s while the catalog held 10,000 rows. The cause was that start-up projected the
 * catalog into `pekko_cdc_capture_subscription_v1` one row at a time - two statements per task, 20,000 round trips
 * per pod - so two pods starting together spent the whole liveness budget waiting on each other's row locks.
 *
 * The projection is now one statement per [[CdcTaskStore]] `SubscriptionProjectionBatch` rows, which makes the
 * boundary the interesting part: 450 rows must produce 450 projected rows across three statements, with the
 * capture-owned fields copied exactly.
 */
final class CdcTaskStoreProjectionSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  private def freshDb(): (String, () => Connection) = {
    val name = "proj_spec_" + UUID.randomUUID().toString.replace("-", "")
    val url  = s"jdbc:h2:mem:$name;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    url -> (() => DriverManager.getConnection(url, "sa", ""))
  }

  private def id(n: Int): String = f"$n%064x"

  private def insertTasks(open: () => Connection, rows: Seq[(String, String)]): Unit = {
    val c = open()
    try {
      val ps = c.prepareStatement(
        """INSERT INTO pekko_cdc_tasks_v1(
          |  task_id, capture_id, request_id, table_name, generation, target_table, definition_hash,
          |  desired_state, control_revision, phase, journal_revision, capture_readiness,
          |  runtime_health, release_status, observed_at, due_at, work_pool, schedulable
          |) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""".stripMargin)
      try {
        rows.foreach { case (taskId, table) =>
          ps.setString(1, taskId)
          ps.setString(2, "primary")
          ps.setString(3, "req-" + taskId.takeRight(8))
          ps.setString(4, table)
          ps.setString(5, "gen-1")
          ps.setString(6, table + "_mirror")
          ps.setString(7, "f" * 64)
          ps.setString(8, "RUNNING")
          ps.setLong(9, 1L)
          ps.setString(10, "QUEUED")
          ps.setLong(11, 0L)
          ps.setString(12, "UNKNOWN")
          ps.setString(13, "WAITING")
          ps.setString(14, "RELEASED")
          ps.setLong(15, System.currentTimeMillis())
          ps.setLong(16, System.currentTimeMillis())
          ps.setString(17, "DEFAULT")
          ps.setBoolean(18, true)
          ps.executeUpdate()
        }
      } finally ps.close()
    } finally c.close()
  }

  "Catalog admission" should {
    "bind explicit bootstrap resume to a single control revision and retain rejected diagnoses" in {
      val (_, open) = freshDb()
      val store = new CdcTaskStore(open, CdcPlatformLimits())
      store.initialize()
      val task = CdcTaskRequest("retry", "primary", "src", "g1", "dst")
      store.submitPages(Vector(task), 1000L)
      val paused = cn.xuyinyin.magic.cdc.journal.BootstrapProgress(revision = 8, phase = "PAUSED",
        definition = "sealed", executionId = "exec", recoveryAttempts = 3, exhaustedPhase = Some("QUEUED"),
        failure = Some("automatic_recovery_exhausted"))
      val detail = Some("transient_infrastructure | timeout")
      store.updatePhase(task.taskId, "PAUSED", "PAUSED", paused.failure, 1200L, detail, exhausted = Some(paused))
      val beforeRetry = store.get(task.taskId)
      store.incrementRetry(task.taskId, "late", "late retry", 1201L)
      store.updatePhase(task.taskId, "QUEUED", "RETRYING", Some("late"), 1202L)
      store.get(task.taskId) shouldBe beforeRetry
      val pending = store.resume(task.taskId, 1300L)
      store.updatePhase(task.taskId, "PAUSED", "PAUSED", paused.failure, 1301L, Some("late"), actorPause = true)
      store.incrementRetry(task.taskId, "late", "late retry", 1302L)
      store.get(task.taskId).get shouldBe pending
      pending.failureDetail shouldBe detail
      pending.runtimeHealth shouldBe "RESUME_PENDING"
      val restored = paused.copy(revision = 9, phase = "QUEUED", recoveryAttempts = 0, failure = None, exhaustedPhase = None)
      intercept[CdcPlatformException](store.consumeBootstrapResume(task.copy(generation = "g2"), pending.controlRevision, paused)(restored))
      intercept[CdcPlatformException](store.consumeBootstrapResume(task, pending.controlRevision, paused.copy(revision = 7))(restored))
      intercept[CdcPlatformException](store.consumeBootstrapResume(task, pending.controlRevision, restored)(fail("wrong phase")))
      store.rejectBootstrapResume(task.taskId, pending.controlRevision)
      store.get(task.taskId).get.failureDetail shouldBe detail
      val next = store.resume(task.taskId, 1400L)
      intercept[CdcPlatformException](store.consumeBootstrapResume(task, pending.controlRevision, paused)(restored))
      store.consumeBootstrapResume(task, next.controlRevision, paused)(restored) shouldBe restored
      store.get(task.taskId).get.failureDetail shouldBe None
      intercept[CdcPlatformException](store.consumeBootstrapResume(task, next.controlRevision, paused)(restored))
      store.updatePhase(task.taskId, "PAUSED", "PAUSED", Some("commit_outcome_unknown"), 1500L, detail)
      intercept[CdcPlatformException](store.resume(task.taskId, 1600L))
      store.get(task.taskId).get.failureDetail shouldBe detail
    }

    "preserve order, idempotency and definition conflicts across pages" in {
      val (_, open) = freshDb()
      val store = new CdcTaskStore(open, CdcPlatformLimits())
      store.initialize()
      val requests = Vector.tabulate(450)(i => CdcTaskRequest(s"req-$i", "primary", s"src_$i", "g1", s"dst_$i"))
      val accepted = store.submitPages(requests, 1000L)
      accepted.map(_.task.taskId) shouldBe requests.map(_.taskId)
      accepted.count(_.created) shouldBe 450
      store.submitPages(requests.reverse, 2000L).count(_.created) shouldBe 0
      val fresh = CdcTaskRequest("extra", "primary", "extra", "g1", "dst_extra")
      val clash = requests.head.copy(targetTable = "different")
      intercept[CdcPlatformException](store.submitPages(Vector(fresh, clash), 3000L))
      store.get(fresh.taskId) shouldBe None
      store.submitPages(Vector(requests.head, fresh), 4000L).map(_.created) shouldBe Vector(false, true)
    }
  }

  "CdcTaskStore.startup projection" should {

    "project every task across batch boundaries, copying the capture-owned fields" in {
      val (_, open) = freshDb()
      val store     = new CdcTaskStore(open, CdcPlatformLimits())
      store.initialize()

      // 450 crosses the 200-row batch boundary twice, which is where an off-by-one in the chunking would show up.
      val tasks = (1 to 450).map(n => id(n) -> f"tbl_$n%05d")
      insertTasks(open, tasks)

      store.initialize()

      val c = open()
      try {
        val rs = c.createStatement().executeQuery(
          "SELECT task_id, table_name, state, capture_readiness FROM pekko_cdc_capture_subscription_v1")
        val projected = scala.collection.mutable.Map.empty[String, (String, String, String)]
        while (rs.next())
          projected += rs.getString(1) -> ((rs.getString(2), rs.getString(3), rs.getString(4)))
        rs.close()

        projected.size shouldBe tasks.size
        tasks.foreach { case (taskId, table) =>
          projected.get(taskId) shouldBe Some((table, "QUEUED", "UNKNOWN"))
        }
      } finally c.close()
    }

    "re-project an existing row without duplicating it" in {
      val (_, open) = freshDb()
      val store     = new CdcTaskStore(open, CdcPlatformLimits())
      store.initialize()

      val task = id(7) -> "tbl_00007"
      insertTasks(open, Seq(task))
      store.initialize()

      // Task moved on; the projection must follow it in place, not insert a second row.
      val c = open()
      try c.createStatement().executeUpdate("UPDATE pekko_cdc_tasks_v1 SET phase='STREAMING'")
      finally c.close()

      store.initialize()

      val check = open()
      try {
        val rs = check.createStatement().executeQuery(
          "SELECT task_id, state FROM pekko_cdc_capture_subscription_v1")
        val rows = scala.collection.mutable.ArrayBuffer.empty[(String, String)]
        while (rs.next()) rows += ((rs.getString(1), rs.getString(2)))
        rs.close()
        rows.toList shouldBe List((task._1, "STREAMING"))
      } finally check.close()
    }
  }
  "Pre-initialization cancellation" should {
    "route implicit and explicit claims without deleting matching control rows" in {
      val (_, open) = freshDb()
      var released = Vector.empty[(String, Option[String])]
      val store = new CdcTaskStore(open, CdcPlatformLimits(),
        releaseExternalTargetClaim = v => released :+= (v.taskId -> v.targetId),
        defaultTargetId = Some("business"))
      store.initialize()
      val c = open()
      try {
        val st = c.createStatement()
        try {
          st.execute("CREATE TABLE pekko_bootstrap_targets(bootstrap_id VARCHAR(64))")
          Seq(None, Some("other")).zipWithIndex.foreach { case (target, i) =>
            val req = CdcTaskRequest(s"req-$i", "primary", s"orders$i", "g1", s"sink$i", targetId = target)
            val task = store.submit(req, 1000L).task
            st.executeUpdate(s"INSERT INTO pekko_bootstrap_targets VALUES ('${task.taskId}')")
            store.cancel(task.taskId, 1010L).targetId shouldBe target
            released.last shouldBe (task.taskId -> target.orElse(Some("business")))
          }
          released.size shouldBe 2
          val rs = st.executeQuery("SELECT COUNT(*) FROM pekko_bootstrap_targets")
          try { rs.next() shouldBe true; rs.getInt(1) shouldBe 2 } finally rs.close()
        } finally st.close()
      } finally c.close()
    }
  }
}
