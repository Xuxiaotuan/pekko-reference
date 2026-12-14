package cn.xuyinyin.magic.cdc.worker

import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcPoolStats}
import org.scalatest.wordspec.AnyWordSpec

class CapturePoolMetricsSpec extends AnyWordSpec {
  "capture pool metrics" should {
    "sum only capture-log and expose no dynamic identity" in {
      val output = CdcRuntime.renderCapturePool(Vector(
        CdcPoolStats("jdbc:user:password", "capture-log", 1, 2, 3, 4),
        CdcPoolStats("taskId", "capture-log", 2, 3, 5, 6),
        CdcPoolStats("other", "target-private", 9, 9, 9, 9)))
      val expected = Vector("active" -> 3, "idle" -> 5, "total" -> 8, "waiters" -> 10)
      assert(output.linesIterator.filterNot(_.startsWith("#")).toVector == expected.map { case (name, n) =>
        s"""cdc_worker_pool_$name{role="capture-log"} $n"""
      })
    }
    "reflect live Hikari stats and reset to zero after close" in {
      val pool = new CdcConnectionPool()
      def render = CdcRuntime.renderCapturePool(pool.stats)
      try {
        val conn = pool.open("capture-log", "jdbc:h2:mem:poolStats", "sa", "")
        try assert(render.contains("""cdc_worker_pool_active{role="capture-log"} 1"""))
        finally conn.close()
        assert(render.contains("""cdc_worker_pool_active{role="capture-log"} 0"""))
      } finally pool.close()
      assert(render.linesIterator.count(_.endsWith(" 0")) == 4)
    }
  }
}
