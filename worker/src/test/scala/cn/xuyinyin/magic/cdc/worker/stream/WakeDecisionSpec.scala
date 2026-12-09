package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.testkit.STSpec

/**
 * After a capture failover every streaming table used to end up `PAUSED` with
 * `bootstrap replay target claim missing or changed`, and stayed there.
 *
 * The cause was this decision: waking a task chose between `Start` (full bootstrap) and `StartRecovered`
 * (resume from the journal) based on the task's *current phase*. A failover leaves tables no longer
 * `STREAMING`, so they were sent `Start` — which re-runs the snapshot and `(B, F]` replay into a target that
 * already holds data, and `BootstrapReplaySink.beforeTargetWrite` refuses that because the
 * `pekko_bootstrap_targets` claim was released when the first bootstrap completed.
 *
 * Bootstrap has to be once-per-table, so the predicate is `initializationEvidence`, not the phase.
 */
class WakeDecisionSpec extends STSpec {

  private val evidence = Some("""{"snapshot":"complete"}""")

  "wake decision" should {

    "recover rather than re-bootstrap once a table has been initialised" in {
      // Every phase a failover can leave behind, all with evidence present.
      Vector("PAUSED", "QUEUED", "SCANNING", "REPLAYING", "STREAMING", "CATCHING_UP", "VERIFYING").foreach { phase =>
        withClue(s"phase=$phase should resume: ") {
          ShardedCdcWorkerService.wakeWithRecovery(phase, evidence) shouldBe true
        }
      }
    }

    "bootstrap the first time, when there is no evidence yet" in {
      Vector("QUEUED", "PAUSED", "SCANNING", "INITIALIZING").foreach { phase =>
        withClue(s"phase=$phase should bootstrap: ") {
          ShardedCdcWorkerService.wakeWithRecovery(phase, None) shouldBe false
        }
      }
    }

    "still recover a streaming table with no evidence row, for rows written before the column existed" in {
      ShardedCdcWorkerService.wakeWithRecovery("STREAMING", None) shouldBe true
    }
  }
}
