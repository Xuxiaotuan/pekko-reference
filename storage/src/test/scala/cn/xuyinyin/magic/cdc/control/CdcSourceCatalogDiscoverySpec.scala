package cn.xuyinyin.magic.cdc.control

import java.sql.DriverManager
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class CdcSourceCatalogDiscoverySpec extends AnyWordSpec with Matchers {
  "Catalog discovery" should {
    "select primary keys without reading row estimates for batch submission" in {
      val conn = DriverManager.getConnection("jdbc:h2:mem:catalog_batch;MODE=MySQL")
      val stmt = conn.createStatement()
      try {
        stmt.execute("CREATE TABLE example(id INT PRIMARY KEY)")
        stmt.execute("INSERT INTO example VALUES (1)")
      } finally stmt.close()
      val tables = CdcSourceCatalogDiscovery.discover(() => conn, includeEstimates = false)
      tables.map(t => (t.table, t.hasPrimaryKey, t.estimatedRows)) shouldBe Vector(("EXAMPLE", true, 0L))
    }

    "preserve composite key order, exclude internal tables and distinguish unique keys" in {
      val conn = DriverManager.getConnection("jdbc:h2:mem:catalog;MODE=MySQL")
      val stmt = conn.createStatement()
      try {
        stmt.execute("CREATE TABLE app_a(a INT, b INT, PRIMARY KEY(b,a))")
        stmt.execute("CREATE TABLE app_b(id INT UNIQUE)")
        stmt.execute("CREATE TABLE pekko_internal(id INT PRIMARY KEY)")
        stmt.execute("CREATE TABLE other(id INT PRIMARY KEY)")
      } finally stmt.close()
      val tables = CdcSourceCatalogDiscovery.discover(() => conn, Some("APP_.*|PEKKO_.*"))
      tables.map(_.table) shouldBe Vector("APP_A", "APP_B")
      tables.map(_.primaryKeyColumns) shouldBe Vector(Vector("B", "A"), Vector.empty)
      conn.isClosed shouldBe true
    }
  }
}
