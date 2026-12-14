package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, CdcTargetEndpointSettings, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.jdbc.{BootstrapJdbc, CdcConnectionPool, CdcPoolSettings}

import java.sql.Connection

/**
 * Role-isolated HikariCP connection provider for state, source, captureLog and material roles.
 *
 * Uses zero-idle elastic pools (`minIdle = 0`, `idleTimeoutMs = 15s`) and role-specific maximum
 * concurrency caps so multi-replica K8s Worker scaling (e.g. 4+ Worker pods + 3 Capture pods)
 * stays well inside stock MySQL `max_connections = 151` even during parallel snapshots and failovers.
 */
final private[cdc] class CdcJdbcConnections(
    poolSettings: CdcPoolSettings = CdcPoolSettings(
      maxPoolSize = 16,
      minIdle = 0,
      connectionTimeoutMs = 15000L,
      idleTimeoutMs = 15000L,
      maxLifetimeMs = 120000L,
      poolNamePrefix = "cdc-runtime"))
    extends AutoCloseable {

  private val pool = new CdcConnectionPool(poolSettings)

  /**
   * Per-pod state-pool ceiling, matching the `maxPoolSize` passed to Hikari below. The same number
   * bounds the lease so a caller can never queue inside Hikari for its 15 s `connectionTimeout`:
   * the (cap + 1)-th borrower fails fast with a retryable `AdmissionBusy` instead.
   */
  private val statePoolCapacity = math.min(poolSettings.maxPoolSize, 12)

  private val stateAdmission =
    new InFlightAdmission("cdc-runtime-state", statePoolCapacity, waitMillis = 2000L)

  private[worker] def capturePoolStats = pool.stats.filter(_.role == "capture-log")

  def statePoolSize: Int = statePoolCapacity

  private[worker] def stateInFlight: Int = stateAdmission.inFlight

  private def tuneJdbcUrl(url: String): String = {
    var out = url
    if (out.startsWith("jdbc:mysql:")) {
      if (out.contains("connectionTimeZone=UTC") && !out.contains("forceConnectionTimeZoneToSession=")) {
        out = out + (if (out.contains("?")) "&" else "?") + "forceConnectionTimeZoneToSession=true"
      }
      if (!out.contains("rewriteBatchedStatements=")) {
        out = out + (if (out.contains("?")) "&" else "?") + "rewriteBatchedStatements=true"
      }
    } else if (out.startsWith("jdbc:postgresql:")) {
      if (!out.contains("stringtype=")) {
        out = out + (if (out.contains("?")) "&" else "?") + "stringtype=unspecified"
      }
      if (!out.contains("reWriteBatchedInserts=")) {
        out = out + (if (out.contains("?")) "&" else "?") + "reWriteBatchedInserts=true"
      }
    }
    out
  }

  private def ensureUtcSession(url: String): String = tuneJdbcUrl(url)

  def state(capture: CdcCaptureSettings): Connection = openState(capture.controlState)

  private[kernel] def openState(config: MySQLCdcStateConfig): Connection = {
    // Reserve before opening. The permit is released by LeasedConnection.close(), so it tracks the
    // physical connection and not just the pool call; nested `material` fallback borrows the same
    // pool and therefore the same permit. A full lease is a capacity condition, not a failure of
    // the table: TableActor retries AdmissionBusy after one second without burning its budget.
    stateAdmission.acquire()
    val opened =
      try {
        pool.open(
          "state",
          ensureUtcSession(config.jdbcUrl),
          config.username,
          config.password,
          // Per-pod ceiling. A lower configured pool limit still applies.
          maxPoolSize = statePoolCapacity)
      } catch {
        case error: Throwable =>
          stateAdmission.release()
          throw error
      }
    try LeasedConnection.wrap(opened, () => stateAdmission.release())
    catch {
      case error: Throwable =>
        try opened.close()
        catch { case scala.util.control.NonFatal(closeError) => error.addSuppressed(closeError) }
        finally stateAdmission.release()
        throw error
    }
  }

  def material(capture: CdcCaptureSettings): Connection = capture.materialState match {
    case Some(account) =>
      pool.open(
        "material",
        ensureUtcSession(account.jdbcUrl),
        account.username,
        account.password,
        maxPoolSize = math.min(poolSettings.maxPoolSize, 3))
    case None => state(capture)
  }

  def captureLog(capture: CdcCaptureSettings): Connection =
    pool.open(
      "capture-log",
      ensureUtcSession(capture.controlState.jdbcUrl),
      capture.sdkState.username,
      capture.sdkState.password,
      maxPoolSize = math.min(poolSettings.maxPoolSize, 3))

  def source(capture: CdcCaptureSettings, observer: Boolean = false): Connection = {
    val (role, username, password, maxConns) =
      if (observer)
        (
          "source-observer",
          capture.sourceObserverUsername.getOrElse(capture.source.username),
          capture.sourceObserverPassword.getOrElse(capture.source.password),
          math.min(poolSettings.maxPoolSize, 2))
      else ("source", capture.source.username, capture.source.password, poolSettings.maxPoolSize)

    val sourceUrl =
      if (capture.sourceDialect == "postgres")
        s"jdbc:postgresql://${capture.source.host}:${capture.source.port}/${capture.source.database}?connectTimeout=5&socketTimeout=30"
      else
        s"jdbc:mysql://${capture.source.host}:${capture.source.port}/${capture.source.database}?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000&socketTimeout=30000"

    pool.open(role, sourceUrl, username, password, maxPoolSize = maxConns)
  }

  def journal(url: String, username: String, password: String): Connection =
    pool.open("journal", ensureUtcSession(url), username, password, maxPoolSize = math.min(poolSettings.maxPoolSize, 2))

  def target(endpoint: CdcTargetEndpointSettings): Connection = {
    val url = tuneJdbcUrl(endpoint.jdbcUrl)
    pool.open(
      s"target-${endpoint.id}",
      url,
      endpoint.username,
      endpoint.password,
      maxPoolSize = math.min(poolSettings.maxPoolSize, 6))
  }

  def requireStateIdentity(capture: CdcCaptureSettings): Unit = {
    val jdbc = new BootstrapJdbc(() => state(capture), 1)
    jdbc.connection { connection =>
      require(
        jdbc.query(connection, "SELECT @@server_uuid AS uuid").head("uuid") == capture.stateLineage,
        "CDC platform state lineage changed")
    }
  }

  override def close(): Unit = pool.close()
}
