package cn.xuyinyin.magic.cdc.config

import com.typesafe.config.Config

/**
 * Strongly-typed, centralized feature-flag and profile registry for Pekko-Native CDC v2.
 *
 * Converges runtime knobs onto three explicit named profiles (`pekko.cdc.profile`) so operators do not
 * have to reason over arbitrary combinations of individual toggles:
 *   - `"stable"` (default): MySQL Shared Log + EventSourced journal + safe single-partition reconciler
 *   - `"performance"`: MySQL Shared Log + DurableState journal + WorkPulling + ExternalAllocation + 4-way bucketed daemon
 *   - `"experimental"`: Pekko WAL primary (strict quorum=2, syncOnAppend=true) + DurableState + 4-way bucketed daemon
 *
 * Explicit individual `pekko.cdc.*` keys always override the base profile defaults for fine-grained control.
 */
final case class CdcV2FeatureFlags(
    profile: String = CdcV2FeatureFlags.StableProfile,
    sharedLogBackend: String = CdcV2FeatureFlags.MySqlBackend,
    walDir: String = CdcV2FeatureFlags.DefaultWalDir,
    walShadowDir: Option[String] = None,
    walSyncOnAppend: Boolean = false,
    walQuorumSize: Int = 2,
    walAllowQuorumDowngrade: Boolean = false,
    walMaxRetainedBytes: Long = CdcV2FeatureFlags.DefaultWalMaxRetainedBytes,
    journalBackend: String = CdcV2FeatureFlags.EventSourcedJournal,
    snapshotWorkPulling: Boolean = false,
    shardingExternalAllocation: Boolean = false,
    activatorDaemonPartitions: Int = 1,
    idlePassivateAfterSeconds: Long = CdcV2FeatureFlags.DefaultIdlePassivateAfterSeconds) {

  require(
    CdcV2FeatureFlags.ValidProfiles.contains(profile),
    s"Unsupported pekko.cdc.profile '$profile' (expected one of: ${CdcV2FeatureFlags.ValidProfiles.mkString(", ")})"
  )
  require(
    sharedLogBackend == CdcV2FeatureFlags.MySqlBackend || sharedLogBackend == CdcV2FeatureFlags.PekkoWalBackend,
    s"Unsupported pekko.cdc.shared-log.backend '$sharedLogBackend' (expected 'mysql' or 'pekko-wal')"
  )
  require(
    journalBackend == CdcV2FeatureFlags.EventSourcedJournal || journalBackend == CdcV2FeatureFlags.DurableStateJournal,
    s"Unsupported pekko.cdc.journal.backend '$journalBackend' (expected 'event-sourced' or 'durable-state')"
  )
  require(walQuorumSize >= 1, s"pekko.cdc.wal.quorum-size must be >= 1, got $walQuorumSize")
  require(walMaxRetainedBytes > 0L, s"pekko.cdc.wal.max-retained-bytes must be > 0, got $walMaxRetainedBytes")
  require(activatorDaemonPartitions >= 1, s"pekko.cdc.activator.daemon-partitions must be >= 1, got $activatorDaemonPartitions")
  require(idlePassivateAfterSeconds >= 0L, s"idlePassivateAfterSeconds must be >= 0, got $idlePassivateAfterSeconds")

  def isPekkoWalPrimary: Boolean = sharedLogBackend == CdcV2FeatureFlags.PekkoWalBackend

  def useDurableStateJournal: Boolean = journalBackend == CdcV2FeatureFlags.DurableStateJournal

  /** Effective shadow WAL directory (automatically disabled when `pekko-wal` is already primary). */
  def effectiveWalShadowDir: Option[String] =
    if (isPekkoWalPrimary) None else walShadowDir.filter(_.nonEmpty)

  /** Compact single-line representation suitable for startup audit logs. */
  def summary: String =
    s"profile=$profile sharedLogBackend=$sharedLogBackend walDir=$walDir walShadowDir=${effectiveWalShadowDir.getOrElse("off")} " +
      s"walSyncOnAppend=$walSyncOnAppend walQuorumSize=$walQuorumSize walAllowQuorumDowngrade=$walAllowQuorumDowngrade " +
      s"walMaxRetainedBytes=$walMaxRetainedBytes journalBackend=$journalBackend snapshotWorkPulling=$snapshotWorkPulling " +
      s"shardingExternalAllocation=$shardingExternalAllocation activatorDaemonPartitions=$activatorDaemonPartitions " +
      s"idlePassivateAfterSeconds=$idlePassivateAfterSeconds"
}

object CdcV2FeatureFlags {

  val StableProfile       = "stable"
  val PerformanceProfile  = "performance"
  val ExperimentalProfile = "experimental"
  val ValidProfiles: Set[String] = Set(StableProfile, PerformanceProfile, ExperimentalProfile)

  val MySqlBackend                       = "mysql"
  val PekkoWalBackend                    = "pekko-wal"
  val DefaultWalDir                      = "/tmp/pekko-wal"
  val DefaultWalMaxRetainedBytes: Long   = 4L * 1024L * 1024L * 1024L // 4 GiB
  val DefaultIdlePassivateAfterSeconds: Long = 180L // 3 minutes (P1-2 fast cold-table dormancy)
  val EventSourcedJournal                = "event-sourced"
  val DurableStateJournal                = "durable-state"

  val Default: CdcV2FeatureFlags = forProfile(StableProfile)

  /** Canonical base defaults for each supported operational profile. */
  def forProfile(profile: String): CdcV2FeatureFlags = profile.trim.toLowerCase match {
    case StableProfile =>
      CdcV2FeatureFlags(profile = StableProfile)
    case PerformanceProfile =>
      CdcV2FeatureFlags(
        profile = PerformanceProfile,
        sharedLogBackend = MySqlBackend,
        journalBackend = DurableStateJournal,
        snapshotWorkPulling = true,
        shardingExternalAllocation = true,
        activatorDaemonPartitions = 4,
        idlePassivateAfterSeconds = DefaultIdlePassivateAfterSeconds
      )
    case ExperimentalProfile =>
      CdcV2FeatureFlags(
        profile = ExperimentalProfile,
        sharedLogBackend = PekkoWalBackend,
        walSyncOnAppend = true,
        walQuorumSize = 2,
        walAllowQuorumDowngrade = false,
        journalBackend = DurableStateJournal,
        snapshotWorkPulling = true,
        shardingExternalAllocation = true,
        activatorDaemonPartitions = 4,
        idlePassivateAfterSeconds = DefaultIdlePassivateAfterSeconds
      )
    case other =>
      throw new IllegalArgumentException(
        s"Unsupported pekko.cdc.profile '$other' (expected one of: ${ValidProfiles.mkString(", ")})"
      )
  }

  def fromConfig(config: Config): CdcV2FeatureFlags = {
    val profile =
      if (config.hasPath("pekko.cdc.profile"))
        config.getString("pekko.cdc.profile").trim.toLowerCase
      else StableProfile
    val base = forProfile(profile)

    val sharedLogBackend =
      if (config.hasPath("pekko.cdc.shared-log.backend"))
        config.getString("pekko.cdc.shared-log.backend").trim.toLowerCase
      else base.sharedLogBackend

    val walDir =
      if (config.hasPath("pekko.cdc.wal.dir")) config.getString("pekko.cdc.wal.dir").trim
      else base.walDir

    val walShadowDir =
      if (sharedLogBackend != PekkoWalBackend && config.hasPath("pekko.cdc.wal.shadow-dir"))
        Option(config.getString("pekko.cdc.wal.shadow-dir")).map(_.trim).filter(_.nonEmpty)
      else None

    val walSyncOnAppend =
      if (config.hasPath("pekko.cdc.wal.sync-on-append"))
        config.getBoolean("pekko.cdc.wal.sync-on-append")
      else base.walSyncOnAppend

    val walQuorumSize =
      if (config.hasPath("pekko.cdc.wal.quorum-size"))
        math.max(1, config.getInt("pekko.cdc.wal.quorum-size"))
      else base.walQuorumSize

    val walAllowQuorumDowngrade =
      if (config.hasPath("pekko.cdc.wal.allow-quorum-downgrade"))
        config.getBoolean("pekko.cdc.wal.allow-quorum-downgrade")
      else base.walAllowQuorumDowngrade

    val walMaxRetainedBytes: Long =
      if (config.hasPath("pekko.cdc.wal.max-retained-bytes"))
        config.getBytes("pekko.cdc.wal.max-retained-bytes").longValue()
      else base.walMaxRetainedBytes

    val journalBackend =
      if (config.hasPath("pekko.cdc.journal.backend"))
        config.getString("pekko.cdc.journal.backend").trim.toLowerCase
      else base.journalBackend

    val snapshotWorkPulling =
      if (config.hasPath("pekko.cdc.snapshot.work-pulling"))
        config.getBoolean("pekko.cdc.snapshot.work-pulling")
      else base.snapshotWorkPulling

    val shardingExternalAllocation =
      if (config.hasPath("pekko.cdc.sharding.external-allocation"))
        config.getBoolean("pekko.cdc.sharding.external-allocation")
      else base.shardingExternalAllocation

    val activatorDaemonPartitions =
      if (config.hasPath("pekko.cdc.activator.daemon-partitions"))
        math.max(1, config.getInt("pekko.cdc.activator.daemon-partitions"))
      else base.activatorDaemonPartitions

    val idlePassivateAfterSeconds =
      if (config.hasPath("pekko.cdc.cdc-platform.idle-passivate-after"))
        math.max(0L, config.getDuration("pekko.cdc.cdc-platform.idle-passivate-after").getSeconds)
      else base.idlePassivateAfterSeconds

    CdcV2FeatureFlags(
      profile = profile,
      sharedLogBackend = sharedLogBackend,
      walDir = walDir,
      walShadowDir = walShadowDir,
      walSyncOnAppend = walSyncOnAppend,
      walQuorumSize = walQuorumSize,
      walAllowQuorumDowngrade = walAllowQuorumDowngrade,
      walMaxRetainedBytes = walMaxRetainedBytes,
      journalBackend = journalBackend,
      snapshotWorkPulling = snapshotWorkPulling,
      shardingExternalAllocation = shardingExternalAllocation,
      activatorDaemonPartitions = activatorDaemonPartitions,
      idlePassivateAfterSeconds = idlePassivateAfterSeconds
    )
  }
}
