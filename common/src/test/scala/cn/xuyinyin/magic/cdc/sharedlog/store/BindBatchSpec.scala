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

  private def freshStore(): MySQLCaptureStore = {
    val name = "bind_batch_" + UUID.randomUUID().toString.replace("-", "")
    val url  = s"jdbc:h2:mem:$name;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val store = new MySQLCaptureStore(
      () => DriverManager.getConnection(url, "sa", ""),
      "capture-" + name,
      "uuid",
      100000)
    store.initialize()
    store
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
}
