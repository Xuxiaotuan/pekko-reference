package cn.xuyinyin.magic.cdc.capture.guard

import cn.xuyinyin.magic.cdc.capture.mysql.SharedMySQLCapture
import cn.xuyinyin.magic.cdc.config.{MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore

import cn.xuyinyin.magic.testkit.STSpec
import java.util.concurrent.atomic.AtomicInteger

class CaptureReleaseInspectionSpec extends STSpec {
  "release inspection" should {
    "isolate a closing side reader from the replacement owner" in {
      val id = java.util.UUID.randomUUID().toString
      val store = new MySQLCaptureStore(() => throw new AssertionError("unexpected JDBC"), id, "lineage", 1024)
      val reader = new SharedMySQLCapture(
        MySQLCdcSourceConfig(id, "localhost", 3306, "db", "a", "user", "secret", 10001, 128, 100),
        MySQLCdcStateConfig("jdbc:h2:mem:inspect", "sa", "", "offsets", "history", 0),
        store)
      reader.enableSharedLogOnly()
      val previous = CaptureStartupState.begin(id, 0L)
      previous.stop()
      reader.cachedStartupEvidence.phase shouldBe "STOPPING"
      val current = CaptureStartupState.begin(id, 0L)
      current.starting("MISSING", 0L)
      val expected = current.evidence
      try {
        reader.startupEvidence shouldBe expected
        reader.failure shouldBe None
      } finally reader.close()
      reader.cachedStartupEvidence.phase shouldBe "STOPPING"
      reader.startupEvidence.phase shouldBe "STOPPING"
      CaptureStartupState.forCapture(id, 0L).evidence shouldBe expected
    }

    "read cached evidence without stopping a capture or opening JDBC" in {
      val stopped = new AtomicInteger(); val opened = new AtomicInteger()
      val store =
        new MySQLCaptureStore(
          () => { opened.incrementAndGet(); throw new AssertionError("inspection opened JDBC") },
          "inspect",
          "lineage",
          1024)
      val capture = new SharedMySQLCapture(
        MySQLCdcSourceConfig("inspect", "localhost", 3306, "db", "a", "user", "secret", 10001, 128, 100),
        MySQLCdcStateConfig("jdbc:h2:mem:inspect", "sa", "", "offsets", "history", 0),
        store,
        observe = (kind, _) => if (kind == "CAPTURE_STOP_REQUESTED") stopped.incrementAndGet())
      try {
        capture.releaseEvidence.reusable shouldBe false
        stopped.get() shouldBe 0
        opened.get() shouldBe 0
        capture.cachedStartupEvidence.phase shouldBe "NEW"
      } finally capture.close()
    }
  }
}
