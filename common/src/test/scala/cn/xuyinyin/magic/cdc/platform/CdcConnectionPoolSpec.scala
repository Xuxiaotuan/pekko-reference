package cn.xuyinyin.magic.cdc.platform

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.UUID

class CdcConnectionPoolSpec extends AnyFlatSpec with Matchers {

  private def h2Url(name: String): String = s"jdbc:h2:mem:$name;DB_CLOSE_DELAY=-1"

  "CdcConnectionPool" should "reuse physical connections within the same role and account" in {
    val url  = h2Url("cdc_pool_reuse_" + UUID.randomUUID().toString.replace("-", "_"))
    val pool = new CdcConnectionPool(CdcPoolSettings(maxPoolSize = 2, minIdle = 1, poolNamePrefix = "test-reuse"))
    try {
      val ids = (1 to 10).map { _ =>
        val c = pool.open("control", url, "sa", "")
        try {
          val q  = c.createStatement()
          val rs = q.executeQuery("SELECT SESSION_ID()")
          try { rs.next(); rs.getInt(1) }
          finally { rs.close(); q.close() }
        } finally c.close()
      }
      ids.distinct.size should be <= 2
      pool.poolCount shouldBe 1
      pool.stats.map(_.role) shouldBe Vector("control")
    } finally pool.close()
  }

  it should "isolate pools across distinct roles even on the same JDBC URL" in {
    val url  = h2Url("cdc_pool_iso_" + UUID.randomUUID().toString.replace("-", "_"))
    val pool = new CdcConnectionPool(CdcPoolSettings(maxPoolSize = 2, minIdle = 1, poolNamePrefix = "test-iso"))
    try {
      val c1 = pool.open("control", url, "sa", "")
      val c2 = pool.open("sdk-state", url, "sa", "")
      try {
        pool.poolCount shouldBe 2
        pool.stats.map(_.role).toSet shouldBe Set("control", "sdk-state")
      } finally {
        c1.close()
        c2.close()
      }
    } finally pool.close()
  }

  it should "reject new borrows after close" in {
    val url  = h2Url("cdc_pool_close_" + UUID.randomUUID().toString.replace("-", "_"))
    val pool = new CdcConnectionPool(CdcPoolSettings(maxPoolSize = 2, minIdle = 1))
    val c    = pool.open("control", url, "sa", "")
    c.close()
    pool.close()
    assertThrows[IllegalArgumentException] {
      pool.open("control", url, "sa", "")
    }
  }
}
