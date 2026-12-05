package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, CdcTargetEndpointSettings}
import cn.xuyinyin.magic.cdc.jdbc.{BootstrapJdbc, CdcConnectionPool, CdcPoolSettings}

import java.sql.Connection

/**
 * Role-isolated HikariCP connection provider for state, source, captureLog and material roles.
 * Reuses pooled TCP/MySQL connections instead of opening a new DriverManager handshake per query.
 */
final private[cdc] class CdcJdbcConnections(
    poolSettings: CdcPoolSettings = CdcPoolSettings(maxPoolSize = 32, minIdle = 4, poolNamePrefix = "cdc-runtime"))
    extends AutoCloseable {

  private val pool = new CdcConnectionPool(poolSettings)

  def state(capture: CdcCaptureSettings): Connection =
    pool.open("state", capture.controlState.jdbcUrl, capture.controlState.username, capture.controlState.password)

  def material(capture: CdcCaptureSettings): Connection = capture.materialState match {
    case Some(account) => pool.open("material", account.jdbcUrl, account.username, account.password)
    case None          => state(capture)
  }

  def captureLog(capture: CdcCaptureSettings): Connection =
    pool.open("capture-log", capture.controlState.jdbcUrl, capture.sdkState.username, capture.sdkState.password)

  def source(capture: CdcCaptureSettings, observer: Boolean = false): Connection = {
    val (role, username, password) =
      if (observer)
        (
          "source-observer",
          capture.sourceObserverUsername.getOrElse(capture.source.username),
          capture.sourceObserverPassword.getOrElse(capture.source.password))
      else ("source", capture.source.username, capture.source.password)

    pool.open(
      role,
      s"jdbc:mysql://${capture.source.host}:${capture.source.port}/${capture.source.database}?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&connectTimeout=5000&socketTimeout=30000",
      username,
      password)
  }

  def journal(url: String, username: String, password: String): Connection =
    pool.open("journal", url, username, password)

  def target(endpoint: CdcTargetEndpointSettings): Connection =
    pool.open(s"target-${endpoint.id}", endpoint.jdbcUrl, endpoint.username, endpoint.password)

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
