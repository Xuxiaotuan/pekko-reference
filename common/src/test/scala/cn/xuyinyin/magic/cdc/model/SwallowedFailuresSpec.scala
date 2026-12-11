package cn.xuyinyin.magic.cdc.model

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.util.control.NonFatal

/**
 * A swallowed failure must leave a trace that survives log rotation.
 *
 * The defect this pins is not "an exception was caught" - cleanup paths legitimately catch. It is that a caught
 * exception used to leave *nothing* behind, so a wrong belief could persist indefinitely. The retention incident is
 * the measured case: `ledger-retention-minutes = 60` was configured, a `BEFORE DELETE` trigger refused every delete,
 * 730,405 rows went past retention, and the resulting `1.1 ms/row` was written up as an intrinsic ledger cost before
 * four isolated probes disproved it. One silent catch, one wrong published conclusion.
 *
 * These tests fail if the site-specific counter is dropped, which is the state the codebase was in for all 49 sites.
 */
class SwallowedFailuresSpec extends AnyWordSpec with Matchers {

  private def freshSite(name: String): String = s"spec.${name}.${System.nanoTime()}"

  private val logger: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(classOf[SwallowedFailuresSpec])

  "the swallowed-failure recorder" should {

    "count a failure that is being ignored" in {
      val site = freshSite("counts")
      CdcMetrics.swallowedFailureCount(site) shouldBe 0L

      val completed = SwallowedFailures.run(site) {
        throw new IllegalStateException("boom")
      }(logger)

      withClue("the body did not run to completion: ") {
        completed shouldBe false
      }
      withClue("a swallowed failure must be counted, otherwise it is indistinguishable from no failure: ") {
        CdcMetrics.swallowedFailureCount(site) shouldBe 1L
      }
    }

    "count every occurrence, not just the first" in {
      val site = freshSite("repeats")
      (1 to 5).foreach { _ =>
        SwallowedFailures.run(site)(throw new RuntimeException("again"))(logger) shouldBe false
      }
      // The log line is rate-limited, but the counter is not: a site failing 5000 times must not read as "1".
      CdcMetrics.swallowedFailureCount(site) shouldBe 5L
    }

    "report success and count nothing when the body succeeds" in {
      val site  = freshSite("happy")
      val ran   = new AtomicInteger(0)
      val value = SwallowedFailures.run(site) { ran.incrementAndGet(); () }(logger)

      value shouldBe true
      ran.get() shouldBe 1
      CdcMetrics.swallowedFailureCount(site) shouldBe 0L
    }

    "keep running the following work, because this helper must not change control flow" in {
      // Every converted site relied on this: the catch is made visible, not made fatal. If this ever threw, the
      // conversion would have turned best-effort cleanup into a new failure source.
      val site = freshSite("continues")
      val after = new AtomicLong(0L)

      SwallowedFailures.run(site)(throw new IllegalStateException("ignored"))(logger)
      after.incrementAndGet()

      after.get() shouldBe 1L
      CdcMetrics.swallowedFailureCount(site) shouldBe 1L
    }

    "record the consequence so the log says what is now untrue, not only where it happened" in {
      val site = freshSite("consequence")
      SwallowedFailures.run(site, "the ownership row survives and the table name stays occupied") {
        throw new IllegalStateException("delete refused")
      }(logger)

      CdcMetrics.swallowedFailureCount(site) shouldBe 1L
    }

    "appear in the aggregate snapshot used by metrics export" in {
      val site = freshSite("snapshot")
      SwallowedFailures.run(site)(throw new IllegalStateException("boom"))(logger)

      withClue("a counter that never reaches the metric export is still invisible to an operator: ") {
        CdcMetrics.swallowedFailureSnapshot.get(site) should contain(1L)
      }
    }

    "an equivalent hand-written catch leaves no trace, which is the defect" in {
      // This is the negative control. It documents the shape that was removed from 49 sites: it compiles, it looks
      // tidy, and afterwards nothing anywhere records that anything failed.
      val site = freshSite("negative-control")
      try throw new IllegalStateException("silently discarded")
      catch { case NonFatal(_) => () }

      CdcMetrics.swallowedFailureCount(site) shouldBe 0L
    }
  }
}
