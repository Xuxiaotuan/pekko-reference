package cn.xuyinyin.magic.cdc.model

import cn.xuyinyin.magic.cdc.config.CdcClusterSummary

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Pins the always-on sink phase timings to the Prometheus exposition.
 *
 * The 2026-12-09 single-table investigation spent three wrong hypotheses on a bottleneck that segment-level
 * data answered immediately. Those numbers must therefore be part of the product surface — scrapeable without
 * a redeploy and without the verbose diagnostic logger — not an artifact of a temporary code path.
 */
final class CdcSinkPhaseMetricsSpec extends AnyWordSpec with Matchers {

  private def summary: CdcClusterSummary =
    CdcClusterSummary(
      observedAt = 0L,
      captureMastersActive = 0,
      workerNodesActive = 0,
      workerActiveEntities = 0,
      rowsAppliedTotal = 0L,
      snapshotRowsTotal = 0L,
      directPushBatchesTotal = 0L,
      logPollBatchesTotal = 0L,
      directPushHitRatio = BigDecimal(0),
      journalWritesCoalesced = 0L,
      transientRetriesTotal = 0L,
      onlineDdlEvolutionsTotal = 0L,
      quotaEvictionsTotal = 0L,
      partitionsDroppedTotal = 0L,
      controlFramesArchivedTotal = 0L,
      sinkCommitCount = 0L,
      totalHeapUsedBytes = 0L,
      totalHeapMaxBytes = 0L,
      totalCpuCores = 0,
      nodes = Vector.empty,
      captureLedgers = Vector.empty,
      tasksByPhase = Map.empty)

  "always-on sink phase metrics" should {

    "expose per-phase quantiles and sample counts through the Prometheus renderer" in {
      CdcMetrics.resetSinkPhases()
      (1 to 100).foreach(i => CdcMetrics.recordSinkPhase("ledgerClaim", i.toLong))
      (1 to 100).foreach(_ => CdcMetrics.recordSinkPhase("applyEvents", 1L))

      val text = CdcMetrics.renderClusterPrometheus(summary)
      text should include("""cdc_sink_phase_ms{phase="ledgerClaim",quantile="0.50"}""")
      text should include("""cdc_sink_phase_ms{phase="ledgerClaim",quantile="0.95"}""")
      text should include("""cdc_sink_phase_events_total{phase="ledgerClaim"} 100""")
      text should include("""cdc_sink_phase_events_total{phase="applyEvents"} 100""")

      // A worker only renders its own node view (`renderPrometheus`), so the same gauges must appear there.
      val node = CdcMetrics.renderPrometheus()
      node should include("""cdc_sink_phase_ms{phase="ledgerClaim",quantile="0.50"}""")
      node should include("""cdc_sink_phase_events_total{phase="ledgerClaim"} 100""")

      val snapshot = CdcMetrics.sinkPhaseSnapshot().map(p => p._1 -> (p._2, p._3, p._4, p._5, p._6)).toMap
      snapshot("ledgerClaim")._3 shouldBe 50L
      snapshot("ledgerClaim")._4 shouldBe 95L
      snapshot("applyEvents")._4 shouldBe 1L
    }

    "keep the newest samples only, so a long run cannot grow memory" in {
      CdcMetrics.resetSinkPhases()
      (1 to 5000).foreach(i => CdcMetrics.recordSinkPhase("commit", i.toLong))
      val ring                   = CdcMetrics.sinkPhaseSnapshot().head
      val retained               = ring._2
      val p95                    = ring._5
      retained shouldBe 5000L
      // The ring keeps the last 1024 samples: 3977..5000, so the p50 sits near the top of that window.
      p95 should be >= 4900L
    }

    "isolate phases from each other" in {
      CdcMetrics.resetSinkPhases()
      CdcMetrics.recordSinkPhase("a", 10L)
      CdcMetrics.recordSinkPhase("b", 20L)
      val byName = CdcMetrics.sinkPhaseSnapshot().map(p => p._1 -> p._3).toMap
      byName("a") shouldBe 10L
      byName("b") shouldBe 20L
    }
  }
}
