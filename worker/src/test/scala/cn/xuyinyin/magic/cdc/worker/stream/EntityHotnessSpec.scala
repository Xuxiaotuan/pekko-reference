package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.testkit.STSpec

import java.util.concurrent.atomic.AtomicInteger

/**
 * The gauge this feeds (`cdc_worker_active_entities`) was observed reporting `0`/`1` while four tables
 * were `STREAMING`, which made the console and the paper's cold-table story look false. The cause was
 * overlapping ownership: bootstrap releases the table when its future completes, and the streaming graph
 * takes its own reference at almost the same moment, so a plain set lost the entry whenever the release
 * landed last.
 *
 * These cases pin the reference-counting contract that replaces that set.
 */
class EntityHotnessSpec extends STSpec {

  private def harness: (EntityHotness, AtomicInteger) = {
    val last = new AtomicInteger(-1)
    (new EntityHotness(last.set), last)
  }

  "hot-entity reference counting" should {

    "count a table once while two owners hold it" in {
      val (h, last) = harness
      h.hot("orders")
      h.hot("orders")
      h.count shouldBe 1
      last.get() shouldBe 1
    }

    "keep the table hot when bootstrap releases while the graph still holds it" in {
      val (h, _) = harness
      h.hot("orders") // bootstrap snapshot
      h.hot("orders") // streaming graph materialized
      h.closed("orders") // bootstrap future completed
      h.count shouldBe 1
      h.ids shouldBe Vector("orders")
    }

    "drop the table once every owner has released it" in {
      val (h, last) = harness
      h.hot("orders")
      h.hot("orders")
      h.closed("orders")
      h.closed("orders")
      h.count shouldBe 0
      h.ids shouldBe empty
      last.get() shouldBe 0
    }

    "never go negative on a stray release" in {
      val (h, _) = harness
      h.closed("orders")
      h.count shouldBe 0
      h.hot("orders")
      h.count shouldBe 1
    }

    "track several tables independently" in {
      val (h, last) = harness
      Vector("a", "b", "c").foreach(h.hot)
      h.count shouldBe 3
      h.ids shouldBe Vector("a", "b", "c")
      last.get() shouldBe 3
      h.closed("b")
      h.count shouldBe 2
      h.ids shouldBe Vector("a", "c")
    }
  }
}
