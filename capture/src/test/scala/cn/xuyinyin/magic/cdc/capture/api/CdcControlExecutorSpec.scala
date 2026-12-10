package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.config.CdcPlatformException

import java.util.concurrent.CountDownLatch

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.Await
import scala.concurrent.duration._

final class CdcControlExecutorSpec extends AnyWordSpec with Matchers {
  "the control API executor" should {
    "fail fast when its worker and waiting slot are occupied" in {
      val executor = new CdcControlExecutor("test-cdc-api", workers = 1, waiting = 1)
      val occupied = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      try {
        val first = executor.submit {
          occupied.countDown()
          release.await()
        }
        occupied.await(3, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
        val second = executor.submit(2)
        val error = intercept[CdcPlatformException](Await.result(executor.submit(3), 1.second))
        error.code shouldBe "CDC_PLATFORM_BUSY"
        release.countDown()
        Await.result(first, 3.seconds)
        Await.result(second, 3.seconds) shouldBe 2
      } finally {
        release.countDown()
        executor.close()
      }
    }
  }
}
