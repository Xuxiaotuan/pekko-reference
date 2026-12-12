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
      def lookup(ids: Vector[String]): Map[String, CaptureSubscription] =
        intents.filter { case (id, _) => ids.contains(id) }
      def check(payload: String, id: String, table: String = "_batch"): Unit =
        intercept[IllegalArgumentException] {
          SharedCaptureCallbackRouter.readBatch("capture", id, table, payload, lookup)
        }

      check(BatchMarker.encode(items.reverse), operation) // page order is part of the id
      check(BatchMarker.encode(items), BatchMarker.id("other", items))
      check(BatchMarker.encode(items), operation, "orders")
      val ambiguous = Vector(("a|b", "orders", "g1"))
      check(BatchMarker.encode(ambiguous), BatchMarker.id("capture", ambiguous))
      val oversized = Vector(("a", "orders", "g" * 129))
      check(BatchMarker.encode(oversized), BatchMarker.id("capture", oversized))
      check("[]", operation) // the reader rejects an empty payload even if the id is valid
      check(" " * (BatchMarker.MaxPayloadBytes + 1), operation) // bounded before parsing
      check(BatchMarker.encode(items ++ items), BatchMarker.id("capture", items ++ items))
      Vector(items :+ (("c", "new", "g")), Vector(("a", "users", "g1")), Vector(("b", "users", "bad")))
        .foreach(page => check(BatchMarker.encode(page), BatchMarker.id("capture", page)))
    }

    "resolve the whole page with one lookup and bind it once per END" in {
      var lookups = 0
      val lookup: Vector[String] => Map[String, CaptureSubscription] = ids => {
        lookups += 1
        assert(ids == items.map(_._1), "one batch lookup, in page order")
        intents.filter { case (id, _) => ids.contains(id) }
      }
      val rowRefs = mutable.Set.empty[Long]
      val endRefs = mutable.Set.empty[Long]
      var completed = 0
      var binds  = 0

      val page = SharedCaptureCallbackRouter.readBatch("capture", operation, "_batch", BatchMarker.encode(items), lookup)
      assert(lookups == 1)
      val marker = SharedCaptureCallbackRouter.Marker(
        operation,
        "_batch",
        BatchMarker.encode(items),
        "SUBSCRIBE_BATCH",
        point,
        _ => completed += 1,
        page,
        rowRefs)
      def finish(): Unit =
        SharedCaptureCallbackRouter.finishBatch(marker, "cursor", endRefs, lookup, rows => {
          binds += 1
          assert(rows == Vector(("a", point, "cursor"), ("b", point, "cursor")))
          Vector("a" -> Some(11L), "b" -> Some(12L))
        })

      assert(completed == 0)
      finish()
      assert(lookups == 2, "control row plus END each validate once")
      assert(binds == 1 && completed == 1)
      // A replay re-reads the persisted B and must still cover both callbacks with its sequences.
      rowRefs.clear()
      endRefs.clear()
      finish()
      assert(lookups == 3 && binds == 2 && completed == 2)
      assert(rowRefs == Set(11L, 12L) && endRefs == rowRefs)
    }

    "notify only committed B sequences and tolerate rejected hints" in {
      val marker = SharedCaptureCallbackRouter.Marker(
        operation, "_batch", BatchMarker.encode(items), "SUBSCRIBE_BATCH", point, _ => (), items)
      var notified = Vector.empty[(String, Long)]
      def finish(fail: Boolean) = SharedCaptureCallbackRouter.finishBatch(
        marker, "cursor", mutable.Set.empty[Long], _ => intents, _ => {
          if (fail) throw new java.sql.SQLException("rollback")
          Vector("a" -> Some(11L), "b" -> None)
        }, (id, seq) => {
          notified :+= (id -> seq)
          throw new java.util.concurrent.RejectedExecutionException()
        })
      intercept[java.sql.SQLException](finish(true))
      notified shouldBe empty
      finish(false)
      notified shouldBe Vector("a" -> 11L)
    }

    "reject an intent replaced between the control row and END before binding" in {
      val lookup: Vector[String] => Map[String, CaptureSubscription] =
        ids => intents.filter { case (id, _) => ids.contains(id) }
      val page = SharedCaptureCallbackRouter.readBatch("capture", operation, "_batch", BatchMarker.encode(items), lookup)
      val marker = SharedCaptureCallbackRouter.Marker(
        operation, "_batch", BatchMarker.encode(items), "SUBSCRIBE_BATCH", point, _ => (), page)
      val replaced = intents.updated("a", intents("a").copy(generation = "g2"))
      var binds = 0
      intercept[IllegalArgumentException] {
        SharedCaptureCallbackRouter.finishBatch(
          marker, "cursor", mutable.Set.empty[Long], ids => ids.map(id => id -> replaced(id)).toMap,
          rows => { binds += 1; rows.map(_._1 -> Some(1L)) })
      }
      assert(binds == 0)
    }
  }
}
