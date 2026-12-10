package cn.xuyinyin.magic.cdc.worker.bootstrap.postgres

import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json.JsNumber

import java.sql.{Connection, DriverManager, SQLException}
import java.util.UUID
import scala.util.Using

final class PostgresCtidSplitStrategySpec extends AnyWordSpec with Matchers {
  private val codec = new BootstrapRowCodec(
    """{"columns":[{"name":"id","jdbcType":-5,"optional":false},{"name":"payload","jdbcType":12,"optional":false}],"primaryKeyColumnNames":["id"]}""")

  "PostgreSQL physical snapshot" should {
    "plan an unbounded last range even for an empty heap and reject invalid sizes" in {
      PostgresCtidSplitStrategy.planBlockRanges(0L) shouldBe
        Vector(PostgresCtidSplitStrategy.CtidBlockRange(0, 0L, None))
      intercept[IllegalArgumentException](PostgresCtidSplitStrategy.planBlockRanges(1L, 0))
    }

    "use the same read view across ranges while concurrent DML moves rows and fence against a heap rewrite" in {
      val url = sys.env.getOrElse("CDC_TEST_POSTGRES_URL", cancel("CDC_TEST_POSTGRES_URL is not configured"))
      val user = sys.env("CDC_TEST_POSTGRES_USER")
      val password = sys.env("CDC_TEST_POSTGRES_PASSWORD")
      Class.forName("org.postgresql.Driver")
      def open(): Connection = DriverManager.getConnection(url, user, password)
      val table = "ctid_spec_" + UUID.randomUUID().toString.replace("-", "")
      def sql(command: String): Unit = Using.resource(open()) { c =>
        Using.resource(c.createStatement()) { st => st.execute(command); () }
      }
      sql(s"CREATE TABLE public.$table (id bigint PRIMARY KEY, payload text NOT NULL)")
      try {
        val capability = intercept[IllegalArgumentException](PostgresCtidSplitStrategy.boundary(() => open(), table, codec))
        capability.getMessage should include("REPLICA IDENTITY FULL")
        sql(s"ALTER TABLE public.$table REPLICA IDENTITY FULL")
        sql(s"ALTER TABLE public.$table ALTER COLUMN payload SET STORAGE PLAIN")
        sql(s"INSERT INTO public.$table SELECT i, repeat('x', 4200) FROM generate_series(1, 16) i")
        val boundary = PostgresCtidSplitStrategy.boundary(() => open(), table, codec)
        val seen = Vector.newBuilder[Int]
        val counts = PostgresCtidSplitStrategy.scanStable(
          () => open(), table, codec, pageRows = 2, canceled = () => false, pagesPerChunk = 1, expected = Some(boundary)
        ) { (range, read) =>
          val scanned = read { page =>
            page.size should be <= 2
            seen ++= page.map(_.fields("id").asInstanceOf[JsNumber].value.toInt)
          }
          if (range.index == 0) {
            Using.resource(open()) { c =>
              Using.resource(c.createStatement()) { st =>
                st.execute("SET lock_timeout = '100ms'")
                intercept[SQLException](st.execute(s"TRUNCATE public.$table")).getSQLState shouldBe "55P03"
              }
            }
            sql(s"UPDATE public.$table SET id = id + 1000 WHERE id IN (1, 2)")
            sql(s"DELETE FROM public.$table WHERE id = 3")
            sql(s"INSERT INTO public.$table VALUES (99, repeat('x', 4200))")
          }
          scanned
        }
        counts.size should be > 1
        counts.sum shouldBe 16
        seen.result().sorted shouldBe (1 to 16).toVector
        sql(s"TRUNCATE public.$table")
        val rewritten = intercept[IllegalArgumentException](
          PostgresCtidSplitStrategy.boundary(() => open(), table, codec, Some(boundary)))
        rewritten.getMessage should include("replaced or rewritten")
      } finally sql(s"DROP TABLE public.$table")
    }
  }
}
