package cn.xuyinyin.magic.cdc.capture.runtime

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Two properties of the reconcile tick, both learned from failures on 2026-12-10, asserted here against the SQL
 * the reconciler actually issues and against the offset arithmetic that decides what it sees.
 *
 * **Failure 1 - unbounded cost.** Without a `LIMIT`, a tick did one store read plus one projection write per row.
 * With 10,412 cancelled rows queued, one tick ran for 128 s (`reconcile appears wedged ... runningForMs=127993`)
 * and every heartbeat tick in that window was dropped, so nothing new could start.
 *
 * **Failure 2 - a fixed window blocks on the front of the queue.** My first fix bounded the batch *and* held the
 * watermark whenever it was truncated, reasoning that the remainder would be retried next tick. That reasoning
 * was wrong: the `OR state IN ('QUEUED','B_PENDING','CANCELING')` clause selects pending rows **without
 * consulting the watermark**, so the same first 256 rows came back every tick. The warning said so and I did not
 * read it as a bug: `batch was full processed=256 backlogPasses=6651`. Six thousand six hundred and fifty-one
 * ticks over one window of 256 rows, while three freshly registered tables never reached `STREAMING` at all.
 *
 * The fix is a **rotating** window: `LIMIT ? OFFSET ?`, where the offset advances every tick. Coverage is then
 * structural (every row is visited within `WindowSlots` ticks) rather than hopeful.
 */
class ReconcileBatchBoundSpec extends AnyWordSpec with Matchers {

  private val source =
    "capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CaptureSubscriptionReconciler.scala"

  private lazy val sourceText: String =
    scala.util
      .Try(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(source)), "UTF-8"))
      .getOrElse(fail(s"cannot read $source"))

  "the reconcile query" should {

    "be bounded by a LIMIT so one tick cannot cost O(backlog)" in {
      sourceText should include("LIMIT ?")
      sourceText should include("ReconcileBatchSize")
    }

    "rotate its window with OFFSET, because a fixed window blocks on the front of the queue" in {
      sourceText should include("OFFSET ?")
      sourceText should include("windowOffset(tick)")
    }

    "no longer claim the watermark is held, because holding it did nothing and hid the bug" in {
      (sourceText should not).include("watermark held so the remaining rows are retried next tick")
      sourceText should include("the window rotates each tick")
    }

    "still advance the watermark, which is what makes rows outside the window reachable later" in {
      sourceText should include("if (maxSeenUpdated > sinceUpdatedAt)")
      val start = sourceText.indexOf("if (truncated) {")
      val mid   = sourceText.indexOf("} else {", start)
      start should be > 0
      mid should be > start
      // The put must not live inside the `if (truncated)` branch: that is precisely the arrangement that made the
      // watermark stop advancing and turned a bounded batch into head-of-line blocking.
      sourceText.substring(start, mid) should not include "lastReconciledUpdatedAt.put"
    }

    "keep ordering by updated_at and task_id, which is stable across ticks" in {
      // A non-deterministic order plus OFFSET would skip rows: two ticks could see the same row twice and never
      // see a third. Ordering by that unique pair is what makes the rotation exact.
      sourceText should include("ORDER BY updated_at ASC, task_id ASC")
      (sourceText should not).include("WHEN state='CANCELING' THEN 1 ELSE 2 END")
    }

    "not put actionable rows at the front of a rotating window" in {
      // I tried this on 2026-12-10 and reverted it. The motivation was real: a brand-new subscription has the
      // newest `updated_at`, so `ORDER BY updated_at ASC` puts it last, and a new table measured ~69 s against a
      // worker budget of 42.3 s. But `OFFSET` skips the first N rows of the ordered result, so hoisting the
      // actionable rows to the front means every tick with `offset > 0` skips precisely the rows that must not be
      // skipped - the rotation and the ranking fight each other. The slow tick had a different cause (two store
      // reads per row plus a control connection per published row), and that is what was fixed.
      (sourceText should not).include("ORDER BY CASE WHEN state IN")
    }
  }

  "the rotating offset" should {

    "stride through every window slot and wrap" in {
      val slots = CaptureSubscriptionReconciler.WindowSlots
      val batch = CaptureSubscriptionReconciler.ReconcileBatchSize
      CaptureSubscriptionReconciler.windowOffset(0L) shouldBe 0L
      CaptureSubscriptionReconciler.windowOffset(1L) shouldBe batch.toLong
      CaptureSubscriptionReconciler.windowOffset(slots.toLong) shouldBe 0L
      (0L until slots.toLong).map(CaptureSubscriptionReconciler.windowOffset).distinct.size shouldBe slots
    }

    "cover the whole range within one cycle, which is the liveness bound" in {
      val slots = CaptureSubscriptionReconciler.WindowSlots
      val batch = CaptureSubscriptionReconciler.ReconcileBatchSize
      val offsets = (0L until slots.toLong).map(CaptureSubscriptionReconciler.windowOffset).sorted
      offsets.head shouldBe 0L
      offsets.last shouldBe (slots - 1).toLong * batch.toLong
    }

    "stay non-negative even if the tick counter were negative" in {
      CaptureSubscriptionReconciler.windowOffset(-1L) should be >= 0L
    }
  }

  "the batch size and window" should {
    "keep one cycle short enough that a stuck row delays a healthy one by under three minutes" in {
      val slots = CaptureSubscriptionReconciler.WindowSlots
      val batch = CaptureSubscriptionReconciler.ReconcileBatchSize
      batch should be > 0
      batch should be <= 1024
      slots should be > 1
      slots.toLong * 1500L should be <= 180000L
    }
  }
}
