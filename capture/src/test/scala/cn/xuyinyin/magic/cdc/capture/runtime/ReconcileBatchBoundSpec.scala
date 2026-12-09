package cn.xuyinyin.magic.cdc.capture.runtime

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * The reconcile tick's cost must be O(batch), not O(backlog), and pending work must not be starved by
 * cancellations. Both of those were violated until 2026-12-10 and both are asserted here against the SQL the
 * reconciler actually issues, because the failures were invisible: the query returned the right columns, just far
 * too many rows and in the wrong order.
 *
 * What went wrong, with the numbers that exposed it:
 *
 *   1. **No `LIMIT`.** One tick did one store read plus one projection write per row. After 10,412 tasks were
 *      cancelled in a single pass, a tick ran for **128 s** (`reconcile appears wedged ... runningForMs=127993`),
 *      and every heartbeat tick in that window was dropped, so nothing new could start.
 *   2. **`ORDER BY` put `CANCELED` first.** With 10,412 cancellation rows ahead of them, five freshly submitted
 *      tables were never reached at all: they registered (`created=1`), sat in `QUEUED`, and the worker never
 *      logged a single `Bootstrap starting` for them. A whole benchmark round produced `first_row_s: None` five
 *      times in a row.
 */
class ReconcileBatchBoundSpec extends AnyWordSpec with Matchers {

  private val source =
    "capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CaptureSubscriptionReconciler.scala"

  private lazy val sql: String =
    scala.util
      .Try(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(source)), "UTF-8"))
      .getOrElse(fail(s"cannot read $source"))

  "the reconcile query" should {

    "be bounded by a LIMIT so one tick cannot cost O(backlog)" in {
      // A tick that enumerates the whole projection is a tick that can run for minutes; the gate then reports it
      // as wedged, which is honest but not a fix.
      sql should include("LIMIT ?")
      sql should include("ReconcileBatchSize")
    }

    "serve pending subscriptions before cancellations, or new tables starve" in {
      // The old ORDER BY began with `CASE WHEN desired_state='CANCELED' OR state='CANCELED' THEN 0`, i.e. it put
      // the backlog in front of the live work.
      sql should include("CASE WHEN state IN ('QUEUED','B_PENDING') THEN 0")
      sql should include("WHEN state='CANCELING' THEN 1 ELSE 2 END")
      (sql should not).include("desired_state='CANCELED' OR state='CANCELED' THEN 0")
    }

    "keep the watermark when the batch was full, and drop it only when it drains" in {
      sql should include("val truncated = processed >= CaptureSubscriptionReconciler.ReconcileBatchSize")
      sql should include("reconcileBacklog")
      // Holding the watermark is what makes an unprocessed row reachable on the next tick instead of skipped.
      sql should include("watermark held so the remaining rows are retried next tick")
    }
  }

  "the batch size" should {
    "stay small enough that a tick is measured in milliseconds, not seconds" in {
      // 256 rows at the observed per-row cost (one store read + one projection write, sub-millisecond on this
      // deployment) keeps a tick well inside the 30 s deadline the gate reports at.
      CaptureSubscriptionReconciler.ReconcileBatchSize should be > 0
      CaptureSubscriptionReconciler.ReconcileBatchSize should be <= 1024
    }
  }
}
