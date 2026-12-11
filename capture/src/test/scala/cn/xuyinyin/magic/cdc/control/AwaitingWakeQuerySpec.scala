package cn.xuyinyin.magic.cdc.control

import cn.xuyinyin.magic.cdc.config.CdcPlatformLimits
import cn.xuyinyin.magic.cdc.config.CdcTaskRequest
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * The activator's fallback must cost `O(stale)`, not `O(catalog)`.
 *
 * Before this query the sweep paged the whole task table (`listAfter`) and filtered in memory, so a 10,000-table
 * registration cost 100 pages per pass every 30 s - and that is the *settled* case the platform is supposed to be in.
 * The measured shape was `QUEUED 9,992` with the pass itself reporting `runningForMs=13998 droppedSoFar=51`.
 *
 * These cases pin the predicates that make the query narrow: only RUNNING + schedulable + still-moving phases, and
 * only rows untouched since `staleBefore`.
 */
class AwaitingWakeQuerySpec extends AnyWordSpec with Matchers {

  private def openDatabase(): () => Connection = {
    val url = s"jdbc:h2:mem:${UUID.randomUUID()};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def store(): CdcTaskStore = {
    val s = new CdcTaskStore(openDatabase(), CdcPlatformLimits())
    s.initialize()
    s
  }

  private def request(n: String): CdcTaskRequest =
    CdcTaskRequest(s"req-$n", "cap", s"tbl_$n", s"gen-$n", s"mirror_$n")

  private def ready(s: CdcTaskStore, name: String): String = {
    val id = s.submit(request(name), 10L).task.taskId
    val c = s.open()
    try {
      val st = c.prepareStatement("UPDATE pekko_cdc_capture_subscription_v1 SET capture_readiness='CAPTURE_READY' WHERE task_id=?")
      try { st.setString(1, id); st.executeUpdate() shouldBe 1 }
      finally st.close()
    } finally c.close()
    id
  }

  /** `observed_at` is written by the store; the query compares against an explicit instant. */
  private val FarFuture = System.currentTimeMillis() + 3600000L

  "listAwaitingWake" should {

    "return a newly queued task once it is stale, and nothing before that" in {
      val s = store()
      ready(s, "a")

      withClue("a task touched just now must not be re-woken by the fallback sweep: ") {
        s.listAwaitingWake(10L, 100) shouldBe empty
      }
      withClue("once stale, it is a candidate: ") {
        s.listAwaitingWake(FarFuture, 100).map(_.table) shouldBe Vector("tbl_a")
      }
    }

    "exclude tasks that are not supposed to move" in {
      val s  = store()
      val a  = ready(s, "a")
      ready(s, "b")

      s.cancel(a, System.currentTimeMillis())

      withClue("a canceled task must never be a wake candidate, however stale: ") {
        s.listAwaitingWake(FarFuture, 100).map(_.table) should contain only "tbl_b"
      }
    }

    "exclude a task that has already reached STREAMING" in {
      // STREAMING tasks are woken only when the capture log says they have unconsumed frames, which arrives through
      // `tasksForSubscriptionIds`. Sweeping them would re-stamp every settled table on every pass.
      val s  = store()
      val t  = s.submit(request("a"), System.currentTimeMillis())
      s.updatePhase(t.task.taskId, "STREAMING", "HEALTHY", None, System.currentTimeMillis(), None, Some(0))

      s.listAwaitingWake(FarFuture, 100) shouldBe empty
    }

    "respect its limit so one pass cannot become a full scan" in {
      val s = store()
      (1 to 5).foreach(n => ready(s, s"x$n"))

      val first = s.listAwaitingWake(FarFuture, 2)
      first should have size 2
      val second = s.listAwaitingWake(FarFuture, 2, first.lastOption.map(_.taskId))
      second should have size 2
      (first ++ second).map(_.taskId).distinct should have size 4
    }

    "reject a limit that would defeat the point of the query" in {
      val s = store()
      intercept[cn.xuyinyin.magic.cdc.config.CdcPlatformException] {
        s.listAwaitingWake(FarFuture, 5000)
      }
    }
  }

  "tasksForSubscriptionIds" should {

    "fetch exactly the named tasks and nothing else" in {
      val s = store()
      val a = s.submit(request("a"), System.currentTimeMillis())
      s.submit(request("b"), System.currentTimeMillis())

      s.updatePhase(a.task.taskId, "STREAMING", "HEALTHY", None, 20L, None, Some(0))
      s.tasksForSubscriptionIds(Vector(a.task.taskId)).map(_.table) shouldBe Vector("tbl_a")
    }

    "cost nothing when nothing is pending, which is the steady state" in {
      // This is the branch that makes a settled 10,000-table deployment cheap: an empty pending set means no query at
      // all rather than a full catalog pass.
      val s = store()
      s.submit(request("a"), System.currentTimeMillis())
      s.tasksForSubscriptionIds(Vector.empty) shouldBe empty
      s.tasksForSubscriptionIds(Vector("", "  ")) shouldBe empty
    }
  }
}
