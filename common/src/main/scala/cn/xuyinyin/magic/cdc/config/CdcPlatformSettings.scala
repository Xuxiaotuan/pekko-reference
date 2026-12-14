package cn.xuyinyin.magic.cdc.config

import java.util.Locale

import com.typesafe.config.Config
import java.net.URI
import scala.jdk.CollectionConverters._

final case class CdcCaptureSettings(
    id: String,
    source: MySQLCdcSourceConfig,
    sdkState: MySQLCdcStateConfig,
    controlState: MySQLCdcStateConfig,
    sourceLineage: String,
    stateLineage: String,
    maxLogBytes: Long = 128L * 1024 * 1024,
    maxSpoolBytes: Long = 64L * 1024 * 1024,
    bootstrapLimits: BootstrapLimits = BootstrapLimits(),
    sourceObserverUsername: Option[String] = None,
    sourceObserverPassword: Option[String] = None,
    sourceFenceV2: Boolean = false,
    sourceControllerUsername: Option[String] = None,
    sourceControllerPassword: Option[String] = None,
    materialState: Option[MySQLCdcStateConfig] = None,
    perTableMaxLogBytes: Long = 128L * 1024 * 1024,
    sourceDialect: String = "mysql",
    postgresCtidSnapshot: Boolean = false) {
  require(Set("mysql", "postgres").contains(sourceDialect), s"unsupported source dialect: $sourceDialect")
  require(
    !postgresCtidSnapshot || (sourceDialect == "postgres" && bootstrapLimits.fastSnapshot),
    "postgres-ctid-snapshot requires source-dialect=postgres and fast-snapshot=true")
  override def toString: String = s"CdcCaptureSettings($id,${source.database},<credentials-redacted>)"
  if (sourceObserverUsername.isDefined != sourceObserverPassword.isDefined || sourceObserverUsername.exists(
      _.isEmpty) || sourceObserverPassword
      .exists(_.isEmpty))
    throw new CdcPlatformException("INVALID_OBSERVER_ACCOUNT")
  if (sourceControllerUsername.isDefined != sourceControllerPassword.isDefined || sourceControllerUsername.exists(
      _.isEmpty) || sourceControllerPassword.exists(_.isEmpty))
    throw new CdcPlatformException("INVALID_CONTROLLER_ACCOUNT")
  if (sourceFenceV2 && (sourceObserverUsername.isEmpty || sourceObserverUsername.contains(source.username)))
    throw new CdcPlatformException("INVALID_OBSERVER_ACCOUNT")
  if (sdkState.password.isEmpty || sdkState.username == controlState.username)
    throw new CdcPlatformException("INVALID_EXCLUSIVE_SDK_ACCOUNT")
  if (materialState.exists(m =>
      m.jdbcUrl != controlState.jdbcUrl || m.username.trim.isEmpty || m.password.isEmpty ||
        m.username == controlState.username || m.username == sdkState.username))
    throw new CdcPlatformException("INVALID_EXCLUSIVE_MATERIAL_ACCOUNT")
  private val stateUri       = URI.create(controlState.jdbcUrl.stripPrefix("jdbc:"))
  val targetHost: String     = Option(stateUri.getHost).getOrElse(throw new CdcPlatformException("INVALID_STATE_JDBC"))
  val targetPort: Int        = if (stateUri.getPort > 0) stateUri.getPort else 3306
  val targetDatabase: String = Option(stateUri.getPath).getOrElse("").stripPrefix("/")
  if (!targetDatabase.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new CdcPlatformException("INVALID_STATE_JDBC")
}

object CdcCaptureSettings {
  private[cdc] val PostgresCtidDecoder = "postgres-test-decoding/full-images-v1"
}

/**
 * Named target database endpoint configured under `pekko.cdc.cdc-platform.targets`, allowing
 * per-task routing to external `mysql` or `postgres` target sinks via `cdc.spi`.
 */
final case class CdcTargetEndpointSettings(
    id: String,
    dialect: String,
    jdbcUrl: String,
    username: String,
    password: String) {
  require(id != null && id.matches("[A-Za-z0-9_-]{1,64}"), s"invalid target id: $id")
  require(Set("mysql", "postgres").contains(dialect), s"unsupported target dialect '$dialect' for target '$id'")
  require(jdbcUrl != null && jdbcUrl.nonEmpty && username != null && username.nonEmpty, s"invalid JDBC target '$id'")

  override def toString: String = s"CdcTargetEndpointSettings($id,$dialect,<credentials-redacted>)"
}

final case class CdcPlatformSettings(
    captures: Vector[CdcCaptureSettings],
    limits: CdcPlatformLimits,
    pollIntervalMillis: Long = 100L,
    runtimeRole: String = "combined",
    targets: Vector[CdcTargetEndpointSettings] = Vector.empty) {
  require(Set("combined", "capture", "worker").contains(runtimeRole), "invalid CDC runtime role")
  require(targets.map(_.id).distinct.size == targets.size, "duplicate CDC target endpoint id")

  /**
   * Refuses a target endpoint that resolves to the same MySQL instance as the state endpoint.
   *
   * The state domain (`L` capture log, `J` actor journal, `D` source anchors) and the target domain (`T` mirror
   * tables plus the group ledger) were served by one instance with the default 128 MB buffer pool while holding
   * ~1.1 GB of live data. Page replacement became the steady state, the two access patterns evicted each other, and
   * the resulting per-insert random-page cost was published as an intrinsic ledger cost before four isolated probes
   * showed it was cache pressure. Keeping them on one instance is therefore not a neutral default: it silently caps
   * throughput and makes any variance measurement an artifact of the other domain's workload.
   *
   * Only *explicitly configured* endpoints are checked, because the implicit path derives the target from the state
   * endpoint by construction (see `CdcTargetConfig.forTarget`). That implicit coupling is reported at load time
   * instead - a hard failure there would break every existing deployment without offering a way to comply.
   */
  targets.filter(_.dialect == "mysql").foreach { endpoint =>
    val endpointUri = URI.create(endpoint.jdbcUrl.stripPrefix("jdbc:").takeWhile(_ != '?'))
    val stateUri    = URI.create(controlStateUri)
    val sameHost =
      Option(endpointUri.getHost).exists(h => Option(stateUri.getHost).exists(_.equalsIgnoreCase(h)))
    val endpointPort = if (endpointUri.getPort > 0) endpointUri.getPort else 3306
    val statePort    = if (stateUri.getPort > 0) stateUri.getPort else 3306
    if (sameHost && endpointPort == statePort) {
      throw new CdcPlatformException("STATE_AND_TARGET_SHARE_AN_INSTANCE")
    }
  }

  private def controlStateUri: String =
    // `jdbc:` must be stripped, otherwise `URI.getHost` is null for a scheme-specific part and every comparison below
    // silently matches nothing - a guard that cannot fire is worse than no guard, because it looks like one.
    captures.headOption.map(_.controlState.jdbcUrl.stripPrefix("jdbc:")).getOrElse("")

  def target(targetId: String): CdcTargetEndpointSettings =
    targets.find(_.id == targetId).getOrElse(throw new CdcPlatformException("TARGET_NOT_CONFIGURED"))

  /** The same destination for initialisation, distributed chunks and verification. */
  def resolveTarget(targetId: Option[String]): Option[CdcTargetEndpointSettings] =
    targetId.map(target).orElse(if (targets.size == 1) targets.headOption else None)

  require(
    captures.nonEmpty && captures.size <= 32 && captures.map(_.id).distinct.size == captures.size &&
      captures.map(_.controlState.jdbcUrl).distinct.size == 1 && pollIntervalMillis > 0)

  private def duplicate[A](values: Vector[A]) = values.distinct.size != values.size
  if (duplicate(captures.map(c => (c.source.host.toLowerCase(Locale.ROOT), c.source.port, c.source.username))) ||
    duplicate(captures.map(c => (c.sourceLineage.toLowerCase(Locale.ROOT), c.source.username))) ||
    duplicate(captures.map(c => (c.targetHost.toLowerCase(Locale.ROOT), c.targetPort, c.sdkState.username))) ||
    duplicate(captures.map(c => (c.stateLineage.toLowerCase(Locale.ROOT), c.sdkState.username))))
    throw new CdcPlatformException("INVALID_EXCLUSIVE_SDK_ACCOUNT")
  private val stateAccounts =
    captures.flatMap(c => Vector(c.sdkState.username) ++ c.materialState.toVector.map(_.username))
  if (duplicate(stateAccounts)) throw new CdcPlatformException("INVALID_EXCLUSIVE_MATERIAL_ACCOUNT")
  // The source and state can be the same MySQL instance through different hostnames.
  // Managed startup separately verifies both configured lineages against @@server_uuid.
  if (captures.exists { owner =>
      owner.materialState.exists { material =>
        captures.exists { other =>
          val sameEndpoint =
            owner.targetHost.equalsIgnoreCase(other.source.host) && owner.targetPort == other.source.port
          val sameInstance = owner.stateLineage.equalsIgnoreCase(other.sourceLineage)
          (sameEndpoint || sameInstance) && (Set(
            other.source.username) ++ other.sourceObserverUsername ++ other.sourceControllerUsername) (
            material.username)
        }
      }
    }) throw new CdcPlatformException("INVALID_EXCLUSIVE_MATERIAL_ACCOUNT")

  private[cdc] def requireMaterialInfrastructureIsolation(accounts: Vector[(String, String)]): Unit = {
    if (captures.exists(c =>
        c.materialState.exists(m =>
          accounts.exists { case (uuid, user) =>
            c.stateLineage.equalsIgnoreCase(uuid) && m.username == user
          }))) throw new CdcPlatformException("INVALID_EXCLUSIVE_MATERIAL_ACCOUNT")
  }
}
object CdcPlatformSettings {
  def load(root: Config): Option[CdcPlatformSettings] = {
    val path = "pekko.cdc.cdc-platform"
    if (!root.hasPath(path + ".enabled") || !root.getBoolean(path + ".enabled")) None
    else {
      require(!root.hasPath("cdc.stream.sub-span-parallelism") && !root.hasPath("cdc.stream.pipeline-window"),
        "legacy process-wide write overrides are unsupported; configure each capture's write-strategy")
      val cfg                                  = root.getConfig(path)
      val control                              = MySQLCdcStateConfig.load(root)
      def number(c: Config, k: String, d: Int) = if (c.hasPath(k)) c.getInt(k) else d
      def long(c: Config, k: String, d: Long)  = if (c.hasPath(k)) c.getLong(k) else d
      val captures = cfg.getConfigList("captures").asScala.toVector.map { c =>
        val id = c.getString("id")
        def uuid(k: String): String = {
          val v = c.getString(k)
          if (!v.matches("[a-fA-F0-9-]{36}")) throw new CdcPlatformException("INVALID_SOURCE_LINEAGE")
          v
        }
        val sdkUser = c.getString("sdk-state-username")
        if (!c.hasPath("exclusive-sdk-accounts") || !c.getBoolean(
            "exclusive-sdk-accounts") || sdkUser == control.username)
          throw new CdcPlatformException("INVALID_EXCLUSIVE_SDK_ACCOUNT")
        val tableBatchSize = number(c, "batch-size", 512)
        val source = MySQLCdcSourceConfig(
          id,
          c.getString("host"),
          number(c, "port", 3306),
          c.getString("database"),
          "pekko_capture_control",
          c.getString("username"),
          c.getString("password"),
          c.getLong("server-id"),
          number(c, "capture-batch-size", math.max(tableBatchSize, 2048)),
          number(c, "capture-poll-interval-ms", 15))
        if (!id.matches("[A-Za-z0-9_-]{1,64}") || !source.database.matches(
            "[A-Za-z_][A-Za-z0-9_]*") || source.host.isEmpty ||
          source.port < 1 || source.port > 65535 || source.serverId <= 0 || source.serverId > 4294967295L || source.username.isEmpty || source.password.isEmpty)
          throw new CdcPlatformException("INVALID_CAPTURE_CONFIGURATION")
        val hasMaterialUser     = c.hasPath("material-state-username")
        val hasMaterialPassword = c.hasPath("material-state-password")
        val hasMaterialFlag     = c.hasPath("exclusive-material-account")
        if (hasMaterialUser != hasMaterialPassword || (hasMaterialUser && (!hasMaterialFlag || !c.getBoolean(
            "exclusive-material-account"))) ||
          (!hasMaterialUser && hasMaterialFlag && c.getBoolean("exclusive-material-account")))
          throw new CdcPlatformException("INVALID_EXCLUSIVE_MATERIAL_ACCOUNT")
        val material =
          if (hasMaterialUser)
            Some(
              control.copy(
                username = c.getString("material-state-username"),
                password = c.getString("material-state-password")))
          else None
        CdcCaptureSettings(
          id,
          source,
          control.copy(username = sdkUser, password = c.getString("sdk-state-password")),
          control,
          uuid("source-lineage"),
          uuid("state-lineage"),
          long(c, "max-log-bytes", 128L * 1024 * 1024),
          long(c, "max-spool-bytes", 64L * 1024 * 1024),
          BootstrapLimits(
            chunkRows = number(c, "chunk-rows", 32),
            pageRows = number(c, "page-rows", 8),
            groupBatch = tableBatchSize,
            snapshotParallelism = number(c, "snapshot-parallelism", 1),
            fastSnapshot = if (c.hasPath("fast-snapshot")) c.getBoolean("fast-snapshot") else false,
            ledgerRetentionMinutes = number(c, "ledger-retention-minutes", 0),
            coalesceAckBatches = number(c, "coalesce-ack-batches", 8),
            writeStrategy = IncrementalWriteStrategy.load(c)),
          if (c.hasPath("source-observer-username")) Some(c.getString("source-observer-username")) else None,
          if (c.hasPath("source-observer-password")) Some(c.getString("source-observer-password")) else None,
          if (c.hasPath("source-fence-v2")) c.getBoolean("source-fence-v2") else false,
          if (c.hasPath("source-controller-username")) Some(c.getString("source-controller-username")) else None,
          if (c.hasPath("source-controller-password")) Some(c.getString("source-controller-password")) else None,
          material,
          long(c, "per-table-max-log-bytes", 128L * 1024 * 1024),
          if (c.hasPath("source-dialect")) c.getString("source-dialect").trim.toLowerCase(Locale.ROOT) else "mysql",
          c.hasPath("postgres-ctid-snapshot") && c.getBoolean("postgres-ctid-snapshot"))
      }
      val targets: Vector[CdcTargetEndpointSettings] =
        if (!cfg.hasPath("targets")) Vector.empty
        else
          // Filter the *raw* config before constructing, because the endpoint's own `require` correctly rejects an
          // empty url - and it runs before any post-construction filter could drop the entry. An unset optional
          // substitution yields an empty string, so this is the only place that can treat "not supplied" as "no
          // target" while still refusing a half-configured one.
          cfg
            .getConfigList("targets")
            .asScala
            .toVector
            .filter(tc => tc.hasPath("url") && tc.getString("url").trim.nonEmpty)
            .map { tc =>
              CdcTargetEndpointSettings(
                id = tc.getString("id"),
                dialect = tc.getString("dialect").trim.toLowerCase(Locale.ROOT),
                jdbcUrl = tc.getString("url"),
                username = tc.getString("username"),
                password = tc.getString("password")
              )
            }
      val runtimeRole = if (cfg.hasPath("runtime-role")) cfg.getString("runtime-role") else "combined"
      if (targets.isEmpty) {
        // Say it out loud instead of leaving it implicit. On this path the target tables are written to the same
        // MySQL instance that holds the capture log and the actor journal, so `T`'s bulk upserts and `L/J`'s short
        // high-concurrency transactions share one buffer pool and one restart. Every number measured in this mode
        // inherits that coupling.
        org.slf4j.LoggerFactory
          .getLogger("CdcPlatformSettings")
          .warn(
            "CDC target domain is not configured: business tables will be written to the same MySQL instance as the " +
              "state domain (capture log `L`, journal `J`, anchors `D`). They will share one buffer pool and one " +
              "restart. Configure `pekko.cdc.cdc-platform.targets` and submit tasks with `targetId` to separate them.")
      }
      Some(
        CdcPlatformSettings(
          captures,
          CdcPlatformLimits(
            snapshotSteps = number(cfg, "snapshot-steps", 2),
            tailSteps = number(cfg, "tail-steps", 2),
            candidatePage = number(cfg, "candidate-page", 32),
            maxPendingOperations = number(cfg, "max-pending-operations", 64),
            tailDelayMillis = long(cfg, "tail-delay-ms", 500L)),
          long(cfg, "poll-interval-ms", 100L),
          runtimeRole,
          targets))
    }
  }
}
