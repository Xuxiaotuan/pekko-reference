package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.sharedlog.store.{BatchMarker, CapturePoint, CaptureSubscription}
import cn.xuyinyin.magic.testkit.STSpec

import scala.collection.mutable

class BatchMarkerReaderSpec extends STSpec {
  private val items = Vector(("a", "orders", "g1"), ("b", "users", "g2"))
  private val point = CapturePoint("bin.000001", 100L, 0)
  private val intents = items.map { case (id, table, gen) =>
    id -> CaptureSubscription(id, table, gen, "B_PENDING", "schema", None, None, None)
  }.toMap
  private val operation = BatchMarker.id("capture", items)

  "SUBSCRIBE_BATCH" should {
    "reject a mismatched id, table, payload or subscription before binding" in {
      def check(page: Vector[(String, String, String)], id: String, table: String = "_batch"): Unit = {
        intercept[IllegalArgumentException] {
          SharedCaptureCallbackRouter.readBatch("capture", id, table, BatchMarker.encode(page), _ => intents)
        }
      }
      check(items.reverse, operation)
      check(items, BatchMarker.id("other", items))
      check(items, operation, "orders")
      Vector(Vector.empty, items ++ items, items :+ (("c", "new", "g")),
        Vector(("a", "users", "g1")), Vector(("b", "users", "bad"))).foreach { page =>
        check(page, BatchMarker.id("capture", page))
      }
    }

    "bind the page once per END and cover both callbacks with durable sequences on replay" in {
      val rowRefs = mutable.Set.empty[Long]
      val endRefs = mutable.Set.empty[Long]
      var completed = 0
      var calls = 0
      val page = SharedCaptureCallbackRouter.readBatch("capture", operation, "_batch", BatchMarker.encode(items), _ => intents)
      val marker = SharedCaptureCallbackRouter.Marker(operation, "_batch", BatchMarker.encode(items), "SUBSCRIBE_BATCH",
        point, _ => completed += 1, page, rowRefs)
      def finish(): Unit = {
        SharedCaptureCallbackRouter.finishBatch(marker, "cursor", endRefs, rows => {
          calls += 1
          assert(rows == Vector(("a", point, "cursor"), ("b", point, "cursor")))
          Vector("a" -> Some(11L), "b" -> Some(12L))
        })
      }
      assert(completed == 0)
      finish()
      assert(calls == 1 && completed == 1)
      rowRefs.clear()
      endRefs.clear()
      finish()
      assert(completed == 2 && calls == 2)
      assert(rowRefs == Set(11L, 12L) && endRefs == rowRefs)
    }
  }
}
