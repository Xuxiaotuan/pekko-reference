package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

final class InFlightAdmissionSpec extends AnyWordSpec with Matchers {

  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  "InFlightAdmission" should {
    "reject the borrower above the limit with a retryable AdmissionBusy failure" in {
      val admission = new InFlightAdmission("test-state", 2)

      admission.acquire()
      admission.acquire()
      admission.inFlight shouldBe 2
      admission.available shouldBe 0

      val error = intercept[CdcExecutionException](admission.acquire())
      val failure = ExecutionFailure.from(error, "test")
      failure.code shouldBe ExecutionFailure.AdmissionBusy
      failure.releaseConfirmed shouldBe true

      admission.release()
      admission.inFlight shouldBe 1
      admission.acquire()
      admission.inFlight shouldBe 2
    }

    "be reusable after every permit is returned" in {
      val admission = new InFlightAdmission("test-reuse", 1)
      admission.acquire()
      admission.release()
      admission.inFlight shouldBe 0
      admission.acquire()
      admission.inFlight shouldBe 1
      admission.release()
    }
  }

  "AsyncInFlightAdmission" should {
    "queue waiters FIFO and wake only the head" in {
      val admission = new AsyncInFlightAdmission("test-apply", 1)
      await(admission.acquire())

      val second = admission.acquire()
      val third  = admission.acquire()
      admission.queued shouldBe 2
      second.isCompleted shouldBe false
      third.isCompleted shouldBe false

      admission.release()
      await(second)
      third.isCompleted shouldBe false
      admission.inFlight shouldBe 1

      admission.release()
      await(third)
      admission.inFlight shouldBe 1
      admission.release()
      admission.inFlight shouldBe 0
      admission.queued shouldBe 0
    }

    "account for weighted connection reservations" in {
      val admission = new AsyncInFlightAdmission("test-weighted", 4)
      await(admission.acquire(3))

      val queued = admission.acquire(3)
      admission.queued shouldBe 1
      queued.isCompleted shouldBe false

      // Three permits were held and only one was returned: a weight-3 waiter still cannot fit.
      admission.release(1)
      queued.isCompleted shouldBe false

      admission.release(2)
      await(queued)
      admission.inFlight shouldBe 3

      admission.release(3)
      admission.inFlight shouldBe 0
    }

    "never grant more than the configured limit" in {
      val admission = new AsyncInFlightAdmission("test-cap", 2)
      // A single request heavier than the pool is clamped to the pool size, not rejected.
      await(admission.acquire(99))
      admission.inFlight shouldBe 2

      val queued = admission.acquire(1)
      queued.isCompleted shouldBe false
      admission.release(2)
      await(queued)
      admission.inFlight shouldBe 1
      admission.release(1)
    }

    "fail queued waiters when the owning kernel closes" in {
      val admission = new AsyncInFlightAdmission("test-close", 1)
      await(admission.acquire())
      val queued = admission.acquire()

      admission.close()

      intercept[IllegalStateException](await(queued)).getMessage should include("closed")
      intercept[IllegalStateException](await(admission.acquire())).getMessage should include("closed")
    }
  }

  "GraphActivationGuard" should {
    "release its permit when graph construction throws" in {
      val guard = new GraphActivationGuard(new InFlightAdmission("test-guard", 1))

      guard.build(42) shouldBe 42
      guard.inFlight shouldBe 0

      intercept[IllegalStateException](guard.build[Int](throw new IllegalStateException("boom")))
      guard.inFlight shouldBe 0
      guard.build(7) shouldBe 7
    }

    "report a retryable AdmissionBusy instead of waiting when the pool is full" in {
      val admission = new InFlightAdmission("test-guard-full", 1)
      val guard     = new GraphActivationGuard(admission)
      admission.acquire()

      val error = intercept[CdcExecutionException](guard.build(1))
      ExecutionFailure.from(error, "test").code shouldBe ExecutionFailure.AdmissionBusy
      guard.inFlight shouldBe 1

      admission.release()
      guard.build(2) shouldBe 2
      guard.inFlight shouldBe 0
    }
  }
}
