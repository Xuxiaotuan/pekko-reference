package cn.xuyinyin.magic.cdc.config

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

final class CdcV2FeatureFlagsSpec extends AnyFunSuite with Matchers {

  test("CdcV2FeatureFlags resolves backward-compatible defaults on empty config") {
    val flags = CdcV2FeatureFlags.fromConfig(ConfigFactory.empty())
    flags shouldBe CdcV2FeatureFlags.Default
    flags.isPekkoWalPrimary shouldBe false
    flags.walSyncOnAppend shouldBe false
    flags.walQuorumSize shouldBe 2
    flags.walAllowQuorumDowngrade shouldBe false
    flags.useDurableStateJournal shouldBe false
    flags.effectiveWalShadowDir shouldBe None
    flags.snapshotWorkPulling shouldBe false
    flags.shardingExternalAllocation shouldBe false
    flags.activatorDaemonPartitions shouldBe 1
    flags.profile shouldBe CdcV2FeatureFlags.StableProfile
    flags.idlePassivateAfterSeconds shouldBe 180L
  }

  test("CdcV2FeatureFlags resolves Stable, Performance, and Experimental profiles with per-key overrides") {
    val perf = CdcV2FeatureFlags.fromConfig(ConfigFactory.parseString("""pekko.cdc.profile = "performance""""))
    perf.profile shouldBe "performance"
    perf.isPekkoWalPrimary shouldBe false
    perf.useDurableStateJournal shouldBe true
    perf.snapshotWorkPulling shouldBe true
    perf.shardingExternalAllocation shouldBe true
    perf.activatorDaemonPartitions shouldBe 4

    val exp = CdcV2FeatureFlags.fromConfig(ConfigFactory.parseString(
      """
        |pekko.cdc.profile = "experimental"
        |pekko.cdc.activator.daemon-partitions = 8
        |""".stripMargin))
    exp.profile shouldBe "experimental"
    exp.isPekkoWalPrimary shouldBe true
    exp.walSyncOnAppend shouldBe true
    exp.walQuorumSize shouldBe 2
    exp.walAllowQuorumDowngrade shouldBe false
    exp.useDurableStateJournal shouldBe true
    exp.activatorDaemonPartitions shouldBe 8
    exp.summary should include("profile=experimental")

    an[IllegalArgumentException] should be thrownBy {
      CdcV2FeatureFlags.fromConfig(ConfigFactory.parseString("""pekko.cdc.profile = "turbo""""))
    }
  }

  test("CdcV2FeatureFlags parses all v2 switches and suppresses shadow WAL when pekko-wal is primary") {
    val cfg = ConfigFactory.parseString(
      """
        |pekko.cdc.shared-log.backend = "PEKKO-WAL"
        |pekko.cdc.wal.dir = "/var/lib/pekko-wal"
        |pekko.cdc.wal.shadow-dir = "/tmp/should-ignore"
        |pekko.cdc.wal.sync-on-append = true
        |pekko.cdc.wal.quorum-size = 3
        |pekko.cdc.wal.allow-quorum-downgrade = true
        |pekko.cdc.journal.backend = "DURABLE-STATE"
        |pekko.cdc.snapshot.work-pulling = true
        |pekko.cdc.sharding.external-allocation = true
        |pekko.cdc.activator.daemon-partitions = 4
        |""".stripMargin)

    val flags = CdcV2FeatureFlags.fromConfig(cfg)
    flags.isPekkoWalPrimary shouldBe true
    flags.walDir shouldBe "/var/lib/pekko-wal"
    flags.effectiveWalShadowDir shouldBe None
    flags.walSyncOnAppend shouldBe true
    flags.walQuorumSize shouldBe 3
    flags.walAllowQuorumDowngrade shouldBe true
    flags.useDurableStateJournal shouldBe true
    flags.snapshotWorkPulling shouldBe true
    flags.shardingExternalAllocation shouldBe true
    flags.activatorDaemonPartitions shouldBe 4
    flags.summary should include("sharedLogBackend=pekko-wal")
    flags.summary should include("journalBackend=durable-state")
  }

  test("CdcV2FeatureFlags preserves shadow WAL in mysql mode and rejects invalid backends") {
    val shadowCfg = ConfigFactory.parseString(
      """
        |pekko.cdc.shared-log.backend = "mysql"
        |pekko.cdc.wal.shadow-dir = "/tmp/wal-shadow"
        |""".stripMargin)
    CdcV2FeatureFlags.fromConfig(shadowCfg).effectiveWalShadowDir shouldBe Some("/tmp/wal-shadow")

    an[IllegalArgumentException] should be thrownBy {
      CdcV2FeatureFlags.fromConfig(ConfigFactory.parseString("""pekko.cdc.shared-log.backend = "kafka""""))
    }
    an[IllegalArgumentException] should be thrownBy {
      CdcV2FeatureFlags.fromConfig(ConfigFactory.parseString("""pekko.cdc.journal.backend = "redis""""))
    }
  }
}
