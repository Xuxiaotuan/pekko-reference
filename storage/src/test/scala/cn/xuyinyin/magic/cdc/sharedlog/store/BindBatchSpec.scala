package cn.xuyinyin.magic.cdc.sharedlog.store

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.DriverManager
import java.util.UUID

/**
 * A page-wide `SUBSCRIBE_BATCH` marker binds every subscription in the page to one lower boundary `B`.
 *
 * Why this exists: the reconciler admits a page of up to 256 candidates at once, and the cost that could not be shared
 * was the marker - the reader seals `B` at the marker transaction's `END`, so one marker per table was unavoidable.
 * With a batch marker all of them share one `END`, and therefore one `B`.
 *
 * The property that matters is atomicity. Binding one at a time and failing halfway leaves subscriptions whose marker
 * is already consumed but which have no `B`: they can never reach `CAPTURE_READY`, and there is no marker left to
 * replay. So a batch is one transaction: all bound, or none.
 */
final class BindBatchSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  private def freshStore(): MySQLCaptureStore = fixture()._1

  private def fixture(): (MySQLCaptureStore, String) = {
    val name = "bind_batch_" + UUID.randomUUID().toString.replace("-", "")
    val url  = s"jdbc:h2:mem:$name;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val store = new MySQLCaptureStore(
      () => DriverManager.getConnection(url, "sa", ""),
      "capture-" + name,
      "uuid",
      100000)
    store.initialize()
    store -> url
  }

  private def schemaFor(store: MySQLCaptureStore, table: String): CaptureSchema =
    store.rememberSchema(
      table,
      """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")

  private def point(pos: Long) = CapturePoint("mysql-bin.000001", pos, 0)

  private def twoPending(store: MySQLCaptureStore): Unit = {
    val s1 = schemaFor(store, "t1")
    val s2 = schemaFor(store, "t2")
    store.register("r1", "t1", "g1", s1.id).status shouldBe "B_PENDING"
    store.register("r2", "t2", "g1", s2.id).status shouldBe "B_PENDING"
  }

  "page lookups" should {
    "return checked intents and exclude inactive tables" in {
      val store = freshStore()
      twoPending(store)
      store.cancelPending("r2")
      store.activeTables(Vector("t1", "t2", "t3")) shouldBe Set("t1")
      store.subscriptionsById(Vector("r1", "r2", "missing")).keySet shouldBe Set("r1", "r2")
      store.activeTables(Vector.empty) shouldBe empty
      store.subscriptionsById(Vector.empty) shouldBe empty
    }
  }

  "catalog proof" should {
    "validate pinned and live barriers and fail closed on corruption or orphaned subscriptions" in {
      val (store, url) = fixture()
      val offset = """{"file":"mysql-bin.000001","pos":120}"""
      store.cover(offset)
      twoPending(store)
      store.bindBatch(Vector(("r1", point(100), "{}"), ("r2", point(100), "{}")))
      store.bind("r1", point(110), "{}", stop = true)
      scala.util.Using.resource(DriverManager.getConnection(url, "sa", "")) { c =>
        scala.util.Using.resource(c.createStatement()) { st =>
          val barrier = " WHERE kind='BARRIER' AND subscription_id='r1'"
          st.executeUpdate("INSERT INTO pekko_capture_log_pinned SELECT * FROM pekko_capture_log" + barrier)
          store.verifyOffset(offset)
          st.executeUpdate("DELETE FROM pekko_capture_log" + barrier)
          store.verifyOffset(offset)
          st.executeUpdate("UPDATE pekko_capture_log_pinned SET digest='broken'" + barrier)
          intercept[IllegalArgumentException](store.verifyOffset(offset)).getMessage should include("corrupted")
          st.executeUpdate("DELETE FROM pekko_capture_subscriptions WHERE request_id='r2'")
          intercept[IllegalArgumentException](store.verifyOffset(offset)).getMessage should include("registry")
        }
      }
    }
  }

  "registerAnchoredBatch" should {
    "roll back an earlier intent on a later conflict and allow a corrected replay" in {
      val store = freshStore()
      val a = schemaFor(store, "t1")
      val b = schemaFor(store, "t2")
      val offset = """{"file":"mysql-bin.000001","pos":110}"""
      store.cover(offset)
      val page = Vector(("r1", "t1", "g1", a.id), ("r2", "t2", "g1", b.id))
      intercept[IllegalArgumentException] {
        store.registerAnchoredBatch(page.updated(1, ("r2", "t2", "g1", "wrong")), offset)
      }
      store.subscription("r1") shouldBe None
      store.subscription("r2") shouldBe None
      val pending = store.registerAnchoredBatch(page, offset)
      pending.map(_.status) shouldBe Vector("B_PENDING", "B_PENDING")
      store.registerAnchoredBatch(page, offset) shouldBe pending
    }

    "reject the whole page without a durable proof" in {
      val store = freshStore()
      val s = schemaFor(store, "t1")
      intercept[IllegalArgumentException] {
        store.registerAnchoredBatch(Vector(("r1", "t1", "g1", s.id)), "{}")
      }
      store.subscription("r1") shouldBe None
    }
  }

  "bindBatch" should {

    "bind a whole page to the same point, each with its own barrier sequence" in {
      val store = freshStore()
      twoPending(store)

      val bound = store.bindBatch(Vector(("r1", point(100), "{}"), ("r2", point(100), "{}")))

      bound.map(_._1) shouldBe Vector("r1", "r2")
      bound.foreach { case (_, seq) => seq shouldBe defined }
      bound.map(_._2.get).distinct.size shouldBe 2

      Vector("r1", "r2").foreach { id =>
        val s = store.subscription(id).get
        s.status shouldBe "CAPTURE_READY"
        s.b shouldBe Some(point(100))
      }
    }

    "be idempotent on replay: the persisted barrier stays authoritative" in {
      val store = freshStore()
      twoPending(store)

      val first = store.bindBatch(Vector(("r1", point(100), "{}"), ("r2", point(100), "{}")))
      // A replayed marker observes a later END; it must not move an already-bound B.
      val again = store.bindBatch(Vector(("r1", point(220), "{}"), ("r2", point(220), "{}")))

      again.map(_._2) shouldBe first.map(_._2)
      store.subscription("r1").get.b shouldBe Some(point(100))
      store.subscription("r2").get.b shouldBe Some(point(100))
    }

    "leave nothing bound when one row in the batch is invalid" in {
      val store = freshStore()
      twoPending(store)

      intercept[IllegalArgumentException] {
        store.bindBatch(Vector(("r1", point(100), "{}"), ("missing", point(100), "{}")))
      }

      // The first row must not have been committed: no B, still pending, and replayable by the next page.
      val r1 = store.subscription("r1").get
      r1.status shouldBe "B_PENDING"
      r1.b shouldBe None
      r1.bSequence shouldBe None
    }
  }

  "registerFenceBatch and bindFenceBatch" should {
    "register and bind multiple F fences atomically in one batch while preserving incremental verifyRouteTable checks" in {
      val (store, url) = fixture()
      val offset       = """{"file":"mysql-bin.000001","pos":250}"""
      store.cover(offset)
      twoPending(store)
      store.bindBatch(Vector(("r1", point(100), "{}"), ("r2", point(100), "{}")))

      val ctx1 = """{"bootstrap":"r1","schema":"s1","window":"F"}"""
      val ctx2 = """{"bootstrap":"r2","schema":"s2","window":"F"}"""
      val registered = store.registerFenceBatch(
        Vector(("r1_F", "r1", "F", ctx1), ("r2_F", "r2", "F", ctx2)))
      registered.map(_.id) shouldBe Vector("r1_F", "r2_F")
      registered.forall(_.sequence.isEmpty) shouldBe true

      val items = Vector(
        FenceBatchMarker.Item("r1_F", "r1", "t1", "g1"),
        FenceBatchMarker.Item("r2_F", "r2", "t2", "g1"))
      val op      = FenceBatchMarker.id(store.captureId, items)
      val encoded = FenceBatchMarker.encode(items)
      FenceBatchMarker.validated(store.captureId, op, "_f_batch", encoded) shouldBe items

      val bound = store.bindFenceBatch(Vector("r1_F", "r2_F"), point(200), """{"pos":200}""")
      bound.map(_._1) shouldBe Vector("r1_F", "r2_F")
      bound.map(_._2).distinct.size shouldBe 2
      store.cover(offset, bound.map(_._2))
      store.fence("r1_F").get.covered shouldBe true
      store.fence("r2_F").get.covered shouldBe true

      // Incremental verifyRouteTable cache hits on repeated calls and still fails closed when a barrier is tampered.
      store.verifyOffset(offset)
      store.verifyOffset(offset)
      scala.util.Using.resource(DriverManager.getConnection(url, "sa", "")) { c =>
        scala.util.Using.resource(c.createStatement()) { st =>
          st.executeUpdate("UPDATE pekko_capture_log SET digest='tampered' WHERE kind='BARRIER' AND subscription_id='r2'")
        }
      }
      intercept[IllegalArgumentException](store.verifyOffset(offset)).getMessage should include("corrupted")
    }
  }
}
