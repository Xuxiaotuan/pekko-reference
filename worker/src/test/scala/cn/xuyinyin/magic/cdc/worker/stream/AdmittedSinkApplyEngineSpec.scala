package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  SourceCursor
}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import cn.xuyinyin.magic.cdc.worker.kernel.AsyncInFlightAdmission

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise}

final class AdmittedSinkApplyEngineSpec extends AnyWordSpec with Matchers {

  private implicit val ec: ExecutionContext = ExecutionContext.parasitic

  private def batch(sequence: Long): CdcCapturedBatch =
    CdcCapturedBatch("src", "p", sequence, s"b$sequence", CdcCaptureCursor("k", "v", "{}"), Vector.empty)

  private def checkpoint(sequence: Long): BatchCheckpoint =
    BatchCheckpoint("src", "p", sequence, s"b$sequence", SourceCursor("k", "v", "{}"), 0L, 0L)

  private def awaitCondition(clue: String, timeoutMillis: Long = 5000L)(condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMillis * 1000000L
    while (!condition && System.nanoTime() < deadline) Thread.sleep(10L)
    withClue(s"$clue: ") { condition shouldBe true }
  }

  /** Delegate whose commits stay in flight until the test releases them. */
  private final class FakeEngine extends SinkApplyEngine {
    val entered: AtomicInteger        = new AtomicInteger(0)
    val maxActive: AtomicInteger      = new AtomicInteger(0)
    val throwOnNext: AtomicBoolean    = new AtomicBoolean(false)
    private val active                = new AtomicInteger(0)
    private val gates                 = new ConcurrentLinkedQueue[Promise[BatchCommitResult]]()

    override def commit(
        subscriptionId: String,
        executionId: String,
        batch: CdcCapturedBatch
      )(implicit ec: ExecutionContext): Future[BatchCommitResult] = {
      if (throwOnNext.getAndSet(false)) throw new IllegalStateException("sync-boom")
      entered.incrementAndGet()
      val current = active.incrementAndGet()
      maxActive.updateAndGet(previous => math.max(previous, current))
      val gate = Promise[BatchCommitResult]()
      gates.add(gate)
      gate.future.andThen { case _ => active.decrementAndGet() }(ExecutionContext.parasitic)
    }

    def pending: Int = gates.size()

    def completeNext(result: BatchCommitResult = AlreadyCommitted(checkpoint(0L))): Unit =
      gates.poll().success(result)

    def failNext(error: Throwable): Unit = gates.poll().failure(error)
  }

  "AdmittedSinkApplyEngine" should {
    "bound concurrent commits to the per-pod admission limit" in {
      val admission = new AsyncInFlightAdmission("apply", 2)
      val delegate  = new FakeEngine
      val engine    = new AdmittedSinkApplyEngine(delegate, admission)

      val results = (1L to 4L).map(sequence => engine.commit("sub", "exec", batch(sequence)))

      delegate.entered.get() shouldBe 2
      admission.inFlight shouldBe 2

      delegate.completeNext(AlreadyCommitted(checkpoint(1L)))
      Await.result(results.head, 5.seconds) shouldBe AlreadyCommitted(checkpoint(1L))
      awaitCondition("third commit admitted")(delegate.pending == 2)
      delegate.entered.get() shouldBe 3

      delegate.completeNext(AlreadyCommitted(checkpoint(2L)))
      Await.result(results(1), 5.seconds)
      awaitCondition("fourth commit admitted")(delegate.pending == 2)
      delegate.entered.get() shouldBe 4

      delegate.completeNext(AlreadyCommitted(checkpoint(3L)))
      delegate.completeNext(AlreadyCommitted(checkpoint(4L)))
      results.foreach(result => Await.result(result, 5.seconds) shouldBe a[AlreadyCommitted])

      delegate.maxActive.get() shouldBe 2
      admission.inFlight shouldBe 0
      admission.queued shouldBe 0
    }

    "reserve one connection-equivalent per bucketed target connection" in {
      val admission = new AsyncInFlightAdmission("weighted-apply", 4)
      val delegate  = new FakeEngine
      val engine    = new AdmittedSinkApplyEngine(delegate, admission, connectionWeight = 4)

      val first  = engine.commit("sub", "exec", batch(1L))
      val second = engine.commit("sub", "exec", batch(2L))

      delegate.entered.get() shouldBe 1
      admission.inFlight shouldBe 4
      admission.queued shouldBe 1

      delegate.completeNext()
      Await.result(first, 5.seconds)
      awaitCondition("weighted waiter admitted after the full weight is returned")(
        delegate.entered.get() == 2)
      admission.inFlight shouldBe 4

      delegate.completeNext()
      Await.result(second, 5.seconds)
      admission.inFlight shouldBe 0
    }

    "release the reservation when the delegate future fails" in {
      val admission = new AsyncInFlightAdmission("apply-failure", 1)
      val delegate  = new FakeEngine
      val engine    = new AdmittedSinkApplyEngine(delegate, admission)

      val first  = engine.commit("sub", "exec", batch(1L))
      val second = engine.commit("sub", "exec", batch(2L))
      delegate.pending shouldBe 1

      delegate.failNext(new RuntimeException("commit-boom"))
      Await.result(first.failed, 5.seconds).getMessage shouldBe "commit-boom"
      awaitCondition("queued commit admitted after a failed future")(delegate.entered.get() == 2)

      delegate.completeNext()
      Await.result(second, 5.seconds)
      admission.inFlight shouldBe 0
    }

    "release the reservation when the delegate throws synchronously" in {
      val admission = new AsyncInFlightAdmission("apply-sync-failure", 1)
      val delegate  = new FakeEngine
      val engine    = new AdmittedSinkApplyEngine(delegate, admission)

      delegate.throwOnNext.set(true)
      val failed = engine.commit("sub", "exec", batch(1L))

      Await.result(failed.failed, 5.seconds).getMessage shouldBe "sync-boom"
      admission.inFlight shouldBe 0
      admission.queued shouldBe 0

      val next = engine.commit("sub", "exec", batch(2L))
      awaitCondition("commit after synchronous failure entered")(delegate.pending == 1)
      delegate.completeNext()
      Await.result(next, 5.seconds)
      admission.inFlight shouldBe 0
    }
  }
}
