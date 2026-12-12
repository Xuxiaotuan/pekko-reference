package cn.xuyinyin.magic.cdc.worker.stream

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * The activator used to wake every eligible table in one pass. At 10k tables that asked ~3,000 TableActors to open a
 * state connection in the same instant, exhausted the 12-connection per-pod pool, and turned the catalog into a
 * `timed out after 15000ms` retry storm - the sweep logged `routed=3025` while almost nothing reached `SCANNING`.
 *
 * These cases pin the two properties that make the bounded batch safe: it never exceeds the budget, and repeated
 * passes cover the whole catalog instead of re-waking the same prefix.
 */
class WakeOrderSpec extends AnyWordSpec with Matchers {

  import ShardedCdcWorkerService.WakeOrder

  import ShardedCdcWorkerService.WakeWindow

  "the activator window" should {
    "drain multiple SQL pages alongside a continuously busy streaming backlog" in {
      val window = new WakeWindow(12)
      val catalog = (1 to 417).map(i => f"t$i%04d").toVector
      val pending = (1 to 100).map(i => f"s$i%04d").toVector
      var seen = Set.empty[String]
      for (_ <- 1 to 70) {
        val page = catalog.dropWhile(id => window.cursor.exists(c => id <= c)).take(200)
        val batch = window.reserve(page, pending, 200)
        batch.size should be <= 12
        seen ++= batch
        batch.foreach(window.complete)
      }
      seen shouldBe (catalog ++ pending).toSet
    }

    "cap each burst independently of the cross-tick limit" in {
      val window = new WakeWindow(3, 2)
      window.reserve(ids, Vector.empty, 5) shouldBe Vector("a", "b")
      window.reserve(ids.drop(2), Vector.empty, 5) shouldBe Vector("c")
      window.full shouldBe true
      window.complete("b")
      window.reserve(ids.drop(3), Vector.empty, 5) shouldBe Vector("d")
    }

    "respect outstanding asks and alternate sources even with one free slot" in {
      val window = new WakeWindow(1)
      window.reserve(Vector("a", "b"), Vector("s"), 2) shouldBe Vector("a")
      window.reserve(Vector("b"), Vector("s"), 2) shouldBe empty
      window.cursor shouldBe Some("a")
      window.complete("a")
      window.reserve(Vector("b"), Vector("s"), 2) shouldBe Vector("s")
      window.complete("s")
      window.reserve(Vector("b"), Vector("s"), 2) shouldBe Vector("b")
      window.cursor shouldBe None
    }
  }

  private val ids = Vector("a", "b", "c", "d", "e")

  "the bounded wake order" should {

    "never exceed the budget and never repeat inside one batch" in {
      val (batch, _) = WakeOrder.next(ids, None, 2)
      batch shouldBe Vector("a", "b")
      batch.distinct shouldBe batch
    }

    "never repeat inside one batch even when the budget exceeds the candidate count" in {
      val (batch, cursor) = WakeOrder.next(ids, None, 7)
      batch shouldBe ids
      cursor shouldBe Some("e")
    }

    "resume after the cursor so the next pass wakes different tables" in {
      val (first, cursor)  = WakeOrder.next(ids, None, 2)
      val (second, cursor2) = WakeOrder.next(ids, cursor, 2)
      first shouldBe Vector("a", "b")
      second shouldBe Vector("c", "d")
      cursor2 shouldBe Some("d")
    }

    "restart from the beginning once the cursor passes the end" in {
      val (batch, cursor) = WakeOrder.next(ids, Some("e"), 2)
      batch shouldBe Vector("a", "b")
      cursor shouldBe Some("b")
    }

    "drain a catalog in ceil(n / budget) passes without starving any id" in {
      val all = (1 to 97).map(i => f"t$i%03d").toVector
      var cursor = Option.empty[String]
      var seen   = Vector.empty[String]
      var passes = 0
      while (seen.distinct.size < all.size) {
        val (batch, next) = WakeOrder.next(all, cursor, 10)
        batch.size should be <= 10
        seen ++= batch
        cursor = next
        passes += 1
        passes should be <= 11
      }
      seen.distinct.sorted shouldBe all
    }

    "return nothing for an empty catalog or zero budget" in {
      WakeOrder.next(Vector.empty, Some("a"), 4) shouldBe ((Vector.empty, Some("a")))
      WakeOrder.next(ids, Some("a"), 0) shouldBe ((Vector.empty, Some("a")))
    }
  }
}
