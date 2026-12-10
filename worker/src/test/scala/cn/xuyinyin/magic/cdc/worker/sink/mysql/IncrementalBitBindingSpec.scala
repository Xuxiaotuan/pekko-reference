package cn.xuyinyin.magic.cdc.worker.sink.mysql

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.{Connection, DriverManager, Types}
import spray.json._

/**
 * The tail must be able to place a multi-bit `BIT(n)` value that the snapshot already handles.
 *
 * The snapshot read, the write-back and `/verify` were fixed to keep `BIT(n>1)` as a bitmap, but the incremental
 * binder (`MySQLRowValueBinder.bindValue`) still required `JsBoolean` for `Types.BOOLEAN | Types.BIT`. The capture
 * encodes a bitmap as base64 of its big-endian bytes (Debezium `io.debezium.data.Bits`), so every change to such a
 * column threw `IllegalStateException: CDC value cannot be converted losslessly for target column b8`.
 *
 * That is not a theoretical path. On the live cluster a `BIT(8)` table bootstrapped all five rows and then parked
 * in `PAUSED`, with two post-bootstrap inserts sitting unapplied in `pekko_capture_log` as `GROUP` frames
 * `1731170`/`1731171`: the payload carried `"b8":"CQ=="` and the tail rejected it. A snapshot-only test therefore
 * proves nothing about the streaming half of the same table.
 *
 * The first group of cases is pure and always runs. The round-trip cases need real MySQL because H2's `BIT` is an
 * alias for `BOOLEAN` and has no width to lose; they are skipped unless `CDC_TEST_MYSQL_URL` is set.
 */
class IncrementalBitBindingSpec extends AnyWordSpec with Matchers {

  private def env(name: String): Option[String] = sys.env.get(name).filter(_.nonEmpty)

  private def column(name: String, jdbcType: Int, typeName: String, size: Int): TargetColumn =
    TargetColumn(
      name = name,
      jdbcType = jdbcType,
      typeName = typeName,
      nullable = true,
      defaultValue = None,
      ordinal = 1,
      size = size,
      scale = 0)

  private val bit8 = column("b8", Types.BIT, "BIT", 8)
  private val bit1 = column("b1", Types.BIT, "BIT", 1)

  private def bytesOf(value: BoundValue): Vector[Byte] = value match {
    case BinaryValue(_, bytes) => bytes.toVector
    case other                 => fail(s"expected a binary value, got $other")
  }

  "the incremental binder" should {

    "accept the base64 bitmap the capture produces for BIT(8)" in {
      // `CQ==` is 0x09, i.e. 9, which is what the live payload carried for `bv3.id = 6`.
      val bound = MySQLRowValueBinder.bindValue(bit8, JsString("CQ=="))
      bytesOf(bound) shouldBe Vector(0x09.toByte)
    }

    "keep values that only differ above the first bit distinguishable" in {
      // The whole point: 2 and 7 must not collapse. Under the old boolean path neither was accepted at all, and
      // under a boolean read both would have been `true`.
      val two   = bytesOf(MySQLRowValueBinder.bindValue(bit8, JsString("Ag==")))
      val seven = bytesOf(MySQLRowValueBinder.bindValue(bit8, JsString("Bw==")))
      two shouldBe Vector(0x02.toByte)
      seven shouldBe Vector(0x07.toByte)
      two should not be seven
    }

    "accept a whole number and lay it out big-endian at the declared width" in {
      bytesOf(MySQLRowValueBinder.bindValue(bit8, JsNumber(255))) shouldBe Vector(0xff.toByte)
      bytesOf(MySQLRowValueBinder.bindValue(bit8, JsNumber(0))) shouldBe Vector(0x00.toByte)

      val bit12 = column("b12", Types.BIT, "BIT", 12)
      // 0x0ABC needs two bytes; the capture would send "Crw=". The number form must produce the same layout.
      bytesOf(MySQLRowValueBinder.bindValue(bit12, JsNumber(0xabc))) shouldBe Vector(0x0a.toByte, 0xbc.toByte)
      bytesOf(MySQLRowValueBinder.bindValue(bit12, JsString("Crw="))) shouldBe Vector(0x0a.toByte, 0xbc.toByte)
    }

    "refuse a value wider than the declared column instead of masking it" in {
      val tooWide = intercept[IllegalStateException](MySQLRowValueBinder.bindValue(bit8, JsString("Ab8="))) // 0x01B9
      tooWide.getMessage should include("b8")

      val numberTooLarge = intercept[IllegalStateException](MySQLRowValueBinder.bindValue(bit8, JsNumber(256)))
      numberTooLarge.getMessage should include("b8")

      // A 12-bit column cannot hold 0x1ABC: the top nibble would be silently dropped by MySQL.
      val bit12 = column("b12", Types.BIT, "BIT", 12)
      intercept[IllegalStateException](MySQLRowValueBinder.bindValue(bit12, JsString("Gvw="))) // 0x1AFC
    }

    "still treat BIT(1) as the boolean the capture sends" in {
      MySQLRowValueBinder.bindValue(bit1, JsBoolean(true)) shouldBe ObjectValue(Types.BIT, Boolean.box(true))
      MySQLRowValueBinder.bindValue(bit1, JsBoolean(false)) shouldBe ObjectValue(Types.BIT, Boolean.box(false))
    }

    "reject a non-boolean for BIT(1) rather than inventing a value" in {
      intercept[IllegalStateException](MySQLRowValueBinder.bindValue(bit1, JsString("CQ==")))
    }
  }

  "a multi-bit column written through the binder" should {

    "round-trip on real MySQL, including a value the boolean path would have flattened" in {
      env("CDC_TEST_MYSQL_URL") match {
        case None =>
          cancel("CDC_TEST_MYSQL_URL is not configured; BIT(n>1) needs real MySQL (H2's BIT is BOOLEAN)")
        case Some(url) =>
          val user = env("CDC_TEST_MYSQL_USER").getOrElse("root")
          val pass = env("CDC_TEST_MYSQL_PASSWORD").getOrElse("")
          val conn: Connection = DriverManager.getConnection(url, user, pass)
          try {
            val st = conn.createStatement()
            st.execute("DROP TABLE IF EXISTS bit_tail_probe")
            st.execute("CREATE TABLE bit_tail_probe(id INT PRIMARY KEY, b8 BIT(8)) ENGINE=InnoDB")
            st.close()

            // Exactly the shape the capture emits, per primary key.
            val payloads = Vector(1 -> "AA==", 2 -> "AQ==", 3 -> "Ag==", 4 -> "Bw==", 5 -> "/w==")
            val ins      = conn.prepareStatement("INSERT INTO bit_tail_probe(id, b8) VALUES (?, ?)")
            try
              payloads.foreach { case (id, b64) =>
                ins.setInt(1, id)
                MySQLRowValueBinder.setParameter(ins, 2, MySQLRowValueBinder.bindValue(bit8, JsString(b64)))
                ins.executeUpdate()
              }
            finally ins.close()

            val rs = conn.createStatement().executeQuery("SELECT id, b8+0 FROM bit_tail_probe ORDER BY id")
            val got = Vector.newBuilder[(Int, Int)]
            while (rs.next()) got += rs.getInt(1) -> rs.getInt(2)
            rs.close()
            got.result() shouldBe Vector(1 -> 0, 2 -> 1, 3 -> 2, 4 -> 7, 5 -> 255)

            val cleanup = conn.createStatement()
            cleanup.execute("DROP TABLE IF EXISTS bit_tail_probe")
            cleanup.close()
          } finally conn.close()
      }
    }
  }
}
