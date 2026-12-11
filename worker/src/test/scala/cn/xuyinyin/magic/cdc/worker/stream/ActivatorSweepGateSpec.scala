package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.CdcMetrics
import cn.xuyinyin.magic.cdc.worker.cluster.ActivatorSweepGate
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.RejectedExecutionException
import scala.concurrent.ExecutionContext

class ActivatorSweepGateSpec extends AnyWordSpec with Matchers {
  "the production sweep gate" should {
    "drop ticks while queued and while running, without preventing a later pass" in {
      val gate = new ActivatorSweepGate
      val queue = scala.collection.mutable.Queue.empty[Runnable]
      val executor = ExecutionContext.fromExecutor(r => queue.enqueue(r))
      var ran = 0
      gate.trySchedule(executor) {
        ran += 1
        gate.trySchedule(executor)(fail("nested pass started")) shouldBe false
      } shouldBe true
      gate.trySchedule(executor)(fail("duplicate pass queued")) shouldBe false
      queue.size shouldBe 1
      queue.dequeue().run()
      ran shouldBe 1
      gate.trySchedule(executor)(ran += 1) shouldBe true
      queue.dequeue().run()
      ran shouldBe 2
    }

    "release the permit on task failure and on executor rejection" in {
      val gate = new ActivatorSweepGate
      val queue = scala.collection.mutable.Queue.empty[Runnable]
      val executor = ExecutionContext.fromExecutor(r => queue.enqueue(r))
      gate.trySchedule(executor)(throw new IllegalStateException("failed pass")) shouldBe true
      intercept[IllegalStateException](queue.dequeue().run())
      val rejecting = ExecutionContext.fromExecutor(_ => throw new RejectedExecutionException)
      intercept[RejectedExecutionException](gate.trySchedule(rejecting)(()))
      gate.trySchedule(executor)(()) shouldBe true
      queue.dequeue().run()
    }

    "expose liveness counters on the node metrics endpoint" in {
      CdcMetrics.recordReconcileSkip()
      CdcMetrics.recordStuckWakeHint()
      val rendered = CdcMetrics.renderPrometheus()
      rendered should include(s"cdc_activator_reconcile_skips_total ${CdcMetrics.reconcileSkipCount()}")
      rendered should include(s"cdc_activator_stuck_wake_hints_total ${CdcMetrics.stuckWakeHintCount()}")
    }
  }
}
