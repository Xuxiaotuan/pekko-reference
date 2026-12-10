package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}
import org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class AdmissionRetryPolicySpec extends AnyWordSpec with Matchers {
  import TableActorSupport._

  private def error(code: String, released: Boolean = true): CdcExecutionException =
    new CdcExecutionException(
      ExecutionFailure(code, "bootstrap-admission", releaseConfirmed = released, detail = Some("test fixture")),
      new IllegalStateException("test fixture"))

  "Table actor admission waits" should {
    "retry a full pool after the ordinary budget without counting or persisting the wait" in {
      var transientRetries = Vector.empty[Int]
      var permanentPauses  = Vector.empty[String]
      val policy = TableActorPolicy(
        maxTransientRetries = 1,
        onTransientRetry = (attempt, _, _) => transientRetries :+= attempt,
        onPermanentPause = (code, _) => permanentPauses :+= code
      )
      val actor = BehaviorTestKit(Behaviors.receive[String] { (context, code) =>
        val decision = classifyFailure(error(code), "bootstrap", 1, context, policy)
        if (code == ExecutionFailure.AdmissionBusy)
          decision shouldBe ScheduleRetry(1, 1L, code, "test fixture")
        else
          decision shouldBe PermanentPause(ExecutionFailure.BudgetExhausted, "test fixture")
        Behaviors.same
      })

      (1 to 12).foreach(_ => actor.run(ExecutionFailure.AdmissionBusy))
      transientRetries shouldBe empty
      permanentPauses shouldBe empty
      actor.run(ExecutionFailure.Transient)
      permanentPauses shouldBe Vector(ExecutionFailure.BudgetExhausted)
    }

    "park on uncertain release even when the failure carries an admission code" in {
      val actor = BehaviorTestKit(Behaviors.receive[Unit] { (context, _) =>
        classifyFailure(
          error(ExecutionFailure.AdmissionBusy, released = false),
          "bootstrap",
          0,
          context,
          TableActorPolicy()
        ) shouldBe PermanentPause(ExecutionFailure.AdmissionBusy, "test fixture")
        Behaviors.same
      })
      actor.run(())
    }
  }
}
