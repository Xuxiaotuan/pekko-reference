package cn.xuyinyin.magic.cdc.capture.postgres

import cn.xuyinyin.magic.cdc.model.CdcOperation

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Scope and completeness of WAL decoding.
 *
 * Two defects, both reported from a real decode of `reporting.orders` / `public.orders`:
 *
 * 1. **Same-named tables in different schemas were conflated.** Catalogue discovery only registers tables under
 *    `public`, but plain `wal2json` routes by the short table name, so a `reporting.orders` insert decoded as
 *    `RowChange(..., orders, ...)` - the schema was gone, and a subscriber of `public.orders` would absorb it.
 *
 * 2. **`TRUNCATE` was dropped by the `test_decoding` fallback.** Only strict CTID decoding produced a `Truncate`
 *    event; the plain mode decoded it to nothing but `TransactionCommit`, so the truncation was lost *while the slot
 *    advanced*. Progress was reported across an event that had been silently dropped - worse than failing.
 *
 * Both are pinned here at the decode layer, which is where the routing decision is made. The engine-level
 * consequence (subscription state and slot position) is asserted only where the decoder alone can carry it.
 */
class PostgresWalScopeSpec extends AnyWordSpec with Matchers {

  private def v2(action: String, schema: String, table: String): (String, Long, String) =
    (
      "0/1000010",
      11L,
      s"""{"action":"$action","schema":"$schema","table":"$table","columns":[{"name":"id","value":7}],"pk":[{"name":"id"}]}"""
    )

  private def v1(kind: String, schema: String, table: String): (String, Long, String) =
    (
      "0/2000010",
      22L,
      s"""{"change":[{"kind":"$kind","schema":"$schema","table":"$table","columnnames":["id"],"columnvalues":[7]}]}"""
    )

  private def rowChanges(events: Vector[PostgresWalEvent]): Vector[PostgresWalEvent.RowChange] =
    events.collect { case r: PostgresWalEvent.RowChange => r }

  "wal2json decoding" should {
    "keep transaction-local row identities stable across peek boundaries" in {
      val a = v1("insert", "public", "orders")
      val b = a.copy(_1 = "0/2000020", _2 = 23L)
      def decode(raw: Vector[(String, Long, String)]) = PostgresSlotWalStreamSource.decodeSlotChanges(raw)
      rowChanges(decode(Vector(a, b))).last shouldBe rowChanges(decode(Vector(b))).head
      val begin = ("0/20", 24L, "BEGIN 24")
      val row = ("0/21", 24L, "table public.orders: INSERT: id[integer]:7")
      val commit = ("0/22", 24L, "COMMIT 24")
      val tx = Vector(begin, row, row, commit)
      rowChanges(decode(a +: tx)).takeRight(2) shouldBe rowChanges(decode(tx))
      rowChanges(decode(tx)).map(_.rowOrdinal) shouldBe Vector(0, 1)
      val hidden = row.copy(_3 = "table reporting.orders: INSERT: id[integer]:8")
      val both = decode(Vector(begin, hidden, row, commit))
      rowChanges(both).head.rowOrdinal shouldBe 1
      both.last shouldBe PostgresWalEvent.TransactionCommit(34L, 24L, 2L)
    }


    "keep a change in the public schema" in {
      val decoded = PostgresSlotWalStreamSource.decodeSlotChanges(Vector(v2("I", "public", "orders")))
      val rows    = rowChanges(decoded)
      rows should have size 1
      rows.head.table shouldBe "orders"
      rows.head.op shouldBe CdcOperation.Create
    }

    "ignore a same-named table in another schema, whatever the decode mode" in {
      // The reported reproduction: an insert into `reporting.orders` used to arrive as `orders`.
      val v2Out = rowChanges(PostgresSlotWalStreamSource.decodeSlotChanges(Vector(v2("I", "reporting", "orders"))))
      withClue("wal2json v2 must not route a non-public schema into the public subscription: ") {
        v2Out shouldBe empty
      }

      val v1Out = rowChanges(PostgresSlotWalStreamSource.decodeSlotChanges(Vector(v1("insert", "reporting", "orders"))))
      withClue("wal2json v1 must apply the same scope: ") {
        v1Out shouldBe empty
      }

      // And the reverse direction, so the test cannot pass by dropping everything.
      rowChanges(PostgresSlotWalStreamSource.decodeSlotChanges(Vector(v1("insert", "public", "orders")))) should have size 1
    }

    "decode TRUNCATE in the plain test_decoding mode, not only under strict CTID" in {
      val line = """table public.orders: TRUNCATE: (no-flags)"""
      val rows = Vector(("0/3000010", 33L, line))

      val plain = PostgresSlotWalStreamSource.decodeSlotChanges(rows, strictFullImages = false)
      withClue("a plain-mode truncate used to decode to nothing but a commit, losing the event: ") {
        plain.collect { case t: PostgresWalEvent.Truncate => t } should have size 1
      }
      plain.collect { case t: PostgresWalEvent.Truncate => t }.head.tables shouldBe Vector("orders")

      val strict = PostgresSlotWalStreamSource.decodeSlotChanges(rows, strictFullImages = true)
      strict.collect { case t: PostgresWalEvent.Truncate => t } should have size 1

      // Both modes must agree, otherwise the content of a replica depends on the decode flavour.
      strict.collect { case t: PostgresWalEvent.Truncate => t.tables } shouldBe
        plain.collect { case t: PostgresWalEvent.Truncate => t.tables }
    }

    "not let a non-public TRUNCATE advance the slot as if it were handled" in {
      // `test_decoding` writes the qualified name, so the schema is visible here. A truncate of another schema's
      // table must produce no event - and therefore no appeared progress attributable to it.
      val rows = Vector(("0/4000010", 44L, """table reporting.orders: TRUNCATE: (no-flags)"""))
      PostgresSlotWalStreamSource
        .decodeSlotChanges(rows, strictFullImages = false)
        .collect { case t: PostgresWalEvent.Truncate => t } shouldBe empty
    }

    "still decode a public table insert in plain test_decoding" in {
      val line = """table public.orders: INSERT: id[bigint]:7"""
      val decoded = PostgresSlotWalStreamSource.decodeSlotChanges(Vector(("0/5000010", 55L, line)))
      val rows    = rowChanges(decoded)
      rows should have size 1
      rows.head.table shouldBe "orders"
      rows.head.op shouldBe CdcOperation.Create
    }

    "drop a plain test_decoding change for a non-public schema instead of mis-routing it" in {
      val line = """table reporting.orders: INSERT: id[bigint]:7"""
      rowChanges(PostgresSlotWalStreamSource.decodeSlotChanges(Vector(("0/6000010", 66L, line)))) shouldBe empty
    }
  }
}
