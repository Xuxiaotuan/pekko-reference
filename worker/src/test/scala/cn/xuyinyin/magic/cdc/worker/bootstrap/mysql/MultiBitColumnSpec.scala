package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.{Connection, DriverManager}
import spray.json._

/**
 * Multi-bit `BIT(n)` must survive both the snapshot read and the write-back.
 *
 * The defect: MySQL reports `BIT(1)` and `BIT(8)` with the same `jdbcType` (`Types.BIT`), the same type name and the
 * same `columnClassName` (`java.lang.Boolean`); only `getPrecision` distinguishes them. The codec matched
 * `Types.BOOLEAN | Types.BIT` and called `getBoolean`, which maps `1`, `2`, `7` and `255` all to `true`. A bitmap
 * drifting from `2` to `7` would therefore read back identically, so a checksum comparison would report "consistent"
 * for data that is not.
 *
 * **H2 cannot express this case**, which is why the existing suites never caught it: H2's `BIT` is an alias for
 * `BOOLEAN`, so it has no width to lose. These tests need a real MySQL and are skipped unless `CDC_TEST_MYSQL_URL` is
 * set, e.g. against the deployment's own target:
 *
 * {{{
 *   CDC_TEST_MYSQL_URL="jdbc:mysql://host:3306/db?useSSL=false&allowPublicKeyRetrieval=true" \
 *   CDC_TEST_MYSQL_USER=... CDC_TEST_MYSQL_PASSWORD=... \
 *     sbt 'pekko-cdc-worker/testOnly *MultiBitColumnSpec'
 * }}}
 */
class MultiBitColumnSpec extends AnyWordSpec with Matchers {

  private def env(name: String): Option[String] = sys.env.get(name).filter(_.nonEmpty)

  private def withMySql(table: String)(test: Connection => Unit): Unit =
    env("CDC_TEST_MYSQL_URL") match {
      case None =>
        cancel("CDC_TEST_MYSQL_URL is not configured; multi-bit BIT needs real MySQL (H2's BIT is BOOLEAN)")
      case Some(url) =>
        Class.forName("com.mysql.cj.jdbc.Driver")
        val user = env("CDC_TEST_MYSQL_USER").getOrElse("root")
        val pass = env("CDC_TEST_MYSQL_PASSWORD").getOrElse("")
        val c    = DriverManager.getConnection(url, user, pass)
        try {
          val st = c.createStatement()
          st.execute(s"DROP TABLE IF EXISTS `$table`")
          st.execute(s"CREATE TABLE `$table`(id INT PRIMARY KEY, b1 BIT(1), b8 BIT(8)) ENGINE=InnoDB")
          st.execute(s"INSERT INTO `$table` VALUES (1,0,0),(2,1,1),(3,1,2),(4,1,7),(5,1,255)")
          st.close()
          test(c)
        } finally {
          val st = c.createStatement()
          st.execute(s"DROP TABLE IF EXISTS `$table`")
          st.execute(s"DROP TABLE IF EXISTS `${table}_mirror`")
          st.close()
          c.close()
        }
    }

  /** The sealed schema a bootstrap would carry, read from the live catalog so the widths are real. */
  private def schemaFor(conn: Connection, table: String): String = {
    val md   = conn.getMetaData
    val rs   = md.getColumns(null, null, table, null)
    val cols = Vector.newBuilder[JsObject]
    while (rs.next()) {
      cols += JsObject(
        "name"     -> JsString(rs.getString("COLUMN_NAME")),
        "jdbcType" -> JsNumber(rs.getInt("DATA_TYPE")),
        "typeName" -> JsString(rs.getString("TYPE_NAME")))
    }
    rs.close()
    val pk = md.getPrimaryKeys(null, null, table)
    val pks = Vector.newBuilder[String]
    while (pk.next()) pks += pk.getString("COLUMN_NAME")
    pk.close()
    JsObject(
      "columns"               -> JsArray(cols.result()),
      "primaryKeyColumnNames" -> JsArray(pks.result().map(JsString(_)))).compactPrint
  }

  "a multi-bit column" should {

    "keep its exact value through the snapshot codec, not collapse to a boolean" in {
      withMySql("bit_codec_probe") { conn =>
        val codec = new BootstrapRowCodec(schemaFor(conn, "bit_codec_probe"))
        val rs    = conn.createStatement().executeQuery("SELECT id, b1, b8 FROM bit_codec_probe ORDER BY id")
        val rows  = Vector.newBuilder[JsObject]
        while (rs.next()) rows += codec.read(rs)
        rs.close()

        val byId = rows.result().map(r => r.fields("id").asInstanceOf[JsNumber].value.toInt -> r).toMap

        // BIT(1) stays a boolean: that is the documented narrowing for a single bit, and callers rely on it.
        byId(1).fields("b1") shouldBe JsBoolean(false)
        byId(2).fields("b1") shouldBe JsBoolean(true)

        // BIT(8) must keep its width. Before the fix, all five of these read back as JsBoolean(true).
        val b8 = (1 to 5).map(id => byId(id).fields("b8"))
        withClue("a multi-bit column must not be reported as a boolean: ") {
          b8.collect { case JsBoolean(_) => "boolean" } shouldBe empty
        }
        withClue(s"0,1,2,7,255 must stay five distinct values, got $b8: ") {
          b8.distinct.size shouldBe 5
        }
        // The exact pair the reviewer named: 2 versus 7 reads identically under getBoolean.
        b8(2) should not be b8(3)
      }
    }

    "round-trip through bind without collapsing the value" in {
      withMySql("bit_bind_probe") { conn =>
        val schema = schemaFor(conn, "bit_bind_probe")
        val codec  = new BootstrapRowCodec(schema)
        val read   = conn.createStatement().executeQuery("SELECT id, b1, b8 FROM bit_bind_probe ORDER BY id")
        val rows   = Vector.newBuilder[JsObject]
        while (read.next()) rows += codec.read(read)
        read.close()

        val st = conn.createStatement()
        st.execute("DROP TABLE IF EXISTS bit_bind_probe_mirror")
        st.execute("CREATE TABLE bit_bind_probe_mirror(id INT PRIMARY KEY, b1 BIT(1), b8 BIT(8)) ENGINE=InnoDB")
        st.close()

        val ins = conn.prepareStatement("INSERT INTO bit_bind_probe_mirror(id, b1, b8) VALUES (?,?,?)")
        try
          rows.result().foreach { r =>
            codec.bind(ins, r)
            ins.executeUpdate() // bind() only sets parameters; it does not execute
          }
        finally ins.close()

        // The mirror must hold the same numbers, not 0/1.
        val cmp = conn.createStatement().executeQuery(
          "SELECT s.id, s.b8+0, m.b8+0 FROM bit_bind_probe s JOIN bit_bind_probe_mirror m ON m.id = s.id ORDER BY s.id")
        var checked = 0
        while (cmp.next()) {
          withClue(s"id=${cmp.getInt(1)} source=${cmp.getInt(2)} mirror=${cmp.getInt(3)}: ") {
            cmp.getInt(3) shouldBe cmp.getInt(2)
          }
          checked += 1
        }
        cmp.close()
        checked shouldBe 5
      }
    }
  }
}
