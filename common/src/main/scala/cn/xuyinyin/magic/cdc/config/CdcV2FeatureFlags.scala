package cn.xuyinyin.magic.cdc.config

import com.typesafe.config.Config

/**
 * Strongly-typed, centralized feature-flag registry for Pekko-Native CDC v2 runtime switches.
 *
 * Consolidates all `pekko.cdc.*` opt-in capability flags previously parsed independently across
 * `CdcCaptureRuntimeMain`, `WorkerGuardian`, `CdcCaptureRegistry`, and `CdcTableSessionFactory`
 * so Capture and Worker nodes resolve identical defaults and log a single canonical startup summary.
 *
 * Backward-compatible defaults preserve zero-downtime upgrades for existing MySQL-backed clusters:
 *   - `pekko.cdc.shared-log.backend` = `"mysql"` (set `"pekko-wal"` for Track C2 WAL data plane)
 *   - `pekko.cdc.wal.dir` = `"/tmp/pekko-wal"`
 *   - `pekko.cdc.wal.shadow-dir` = unset (optional shadow WAL observer when `shared-log.backend = "mysql"`)
 *   - `pekko.cdc.journal.backend` = `"event-sourced"` (set `"durable-state"` for Track A `DurableStateBehavior`)
 *   - `pekko.cdc.snapshot.work-pulling` = `false` (set `true` for Track B work-pulling snapshot dispatch)
 *   - `pekko.cdc.sharding.external-allocation` = `false` (set `true` for Track B `HotShardLoadBalancer`)
 *   - `pekko.cdc.activator.daemon-partitions` = `1` (partitioned `ShardedDaemonTaskActivator` sweep)
 */
final case class CdcV2FeatureFlags(
    sharedLogBackend: String = CdcV2FeatureFlags.MySqlBackend,
    walDir: String = CdcV2FeatureFlags.DefaultWalDir,
    walShadowDir: Option[String] = None,
    walSyncOnAppend: Boolean = false,
    walQuorumSize: Int = 2,
    walAllowQuorumDowngrade: Boolean = false,
    journalBackend: String = CdcV2FeatureFlags.EventSourcedJournal,
    snapshotWorkPulling: Boolean = false,
    shardingExternalAllocation: Boolean = false,
    activatorDaemonPartitions: Int = 1) {

  require(
    sharedLogBackend == CdcV2FeatureFlags.MySqlBackend || sharedLogBackend == CdcV2FeatureFlags.PekkoWalBackend,
    s"Unsupported pekko.cdc.shared-log.backend '$sharedLogBackend' (expected 'mysql' or 'pekko-wal')"
  )
  require(
    journalBackend == CdcV2FeatureFlags.EventSourcedJournal || journalBackend == CdcV2FeatureFlags.DurableStateJournal,
    s"Unsupported pekko.cdc.journal.backend '$journalBackend' (expected 'event-sourced' or 'durable-state')"
  )
  require(walQuorumSize >= 1, s"pekko.cdc.wal.quorum-size must be >= 1, got $walQuorumSize")
  require(activatorDaemonPartitions >= 1, s"pekko.cdc.activator.daemon-partitions must be >= 1, got $activatorDaemonPartitions")

  def isPekkoWalPrimary: Boolean = sharedLogBackend == CdcV2FeatureFlags.PekkoWalBackend

  def useDurableStateJournal: Boolean = journalBackend == CdcV2FeatureFlags.DurableStateJournal

  /** Effective shadow WAL directory (automatically disabled when `pekko-wal` is already primary). */
  def effectiveWalShadowDir: Option[String] =
    if (isPekkoWalPrimary) None else walShadowDir.filter(_.nonEmpty)

  /** Compact single-line representation suitable for startup audit logs. */
  def summary: String =
    s"sharedLogBackend=$sharedLogBackend walDir=$walDir walShadowDir=${effectiveWalShadowDir.getOrElse("off")} " +
      s"walSyncOnAppend=$walSyncOnAppend walQuorumSize=$walQuorumSize walAllowQuorumDowngrade=$walAllowQuorumDowngrade " +
      s"journalBackend=$journalBackend snapshotWorkPulling=$snapshotWorkPulling " +
      s"shardingExternalAllocation=$shardingExternalAllocation activatorDaemonPartitions=$activatorDaemonPartitions"
}

object CdcV2FeatureFlags {

  val MySqlBackend        = "mysql"
  val PekkoWalBackend     = "pekko-wal"
  val DefaultWalDir       = "/tmp/pekko-wal"
  val EventSourcedJournal = "event-sourced"
  val DurableStateJournal = "durable-state"

  val Default: CdcV2FeatureFlags = CdcV2FeatureFlags()

  def fromConfig(config: Config): CdcV2FeatureFlags = {
    val sharedLogBackend =
      if (config.hasPath("pekko.cdc.shared-log.backend"))
        config.getString("pekko.cdc.shared-log.backend").trim.toLowerCase
      else MySqlBackend

    val walDir =
      if (config.hasPath("pekko.cdc.wal.dir")) config.getString("pekko.cdc.wal.dir").trim
      else DefaultWalDir

    val walShadowDir =
      if (sharedLogBackend != PekkoWalBackend && config.hasPath("pekko.cdc.wal.shadow-dir"))
        Option(config.getString("pekko.cdc.wal.shadow-dir")).map(_.trim).filter(_.nonEmpty)
      else None

    val walSyncOnAppend =
      config.hasPath("pekko.cdc.wal.sync-on-append") &&
        config.getBoolean("pekko.cdc.wal.sync-on-append")

    val walQuorumSize =
      if (config.hasPath("pekko.cdc.wal.quorum-size"))
        math.max(1, config.getInt("pekko.cdc.wal.quorum-size"))
      else 2

    val walAllowQuorumDowngrade =
      config.hasPath("pekko.cdc.wal.allow-quorum-downgrade") &&
        config.getBoolean("pekko.cdc.wal.allow-quorum-downgrade")

    val journalBackend =
      if (config.hasPath("pekko.cdc.journal.backend"))
        config.getString("pekko.cdc.journal.backend").trim.toLowerCase
      else EventSourcedJournal

    val snapshotWorkPulling =
      config.hasPath("pekko.cdc.snapshot.work-pulling") &&
        config.getBoolean("pekko.cdc.snapshot.work-pulling")

    val shardingExternalAllocation =
      config.hasPath("pekko.cdc.sharding.external-allocation") &&
        config.getBoolean("pekko.cdc.sharding.external-allocation")

    val activatorDaemonPartitions =
      if (config.hasPath("pekko.cdc.activator.daemon-partitions"))
        math.max(1, config.getInt("pekko.cdc.activator.daemon-partitions"))
      else 1

    CdcV2FeatureFlags(
      sharedLogBackend = sharedLogBackend,
      walDir = walDir,
      walShadowDir = walShadowDir,
      walSyncOnAppend = walSyncOnAppend,
      walQuorumSize = walQuorumSize,
      walAllowQuorumDowngrade = walAllowQuorumDowngrade,
      journalBackend = journalBackend,
      snapshotWorkPulling = snapshotWorkPulling,
      shardingExternalAllocation = shardingExternalAllocation,
      activatorDaemonPartitions = activatorDaemonPartitions
    )
  }
}
