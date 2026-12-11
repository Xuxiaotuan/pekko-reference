package cn.xuyinyin.magic.cdc.jdbc

import java.util.concurrent.ConcurrentHashMap
import scala.util.control.NonFatal

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}

import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters._

final case class CdcPoolSettings(
    maxPoolSize: Int = 8,
    minIdle: Int = 1,
    connectionTimeoutMs: Long = 5000L,
    idleTimeoutMs: Long = 60000L,
    maxLifetimeMs: Long = 300000L,
    poolNamePrefix: String = "cdc-pool") {
  require(maxPoolSize > 0 && minIdle >= 0 && minIdle <= maxPoolSize, "invalid CDC pool sizing")
  require(
    connectionTimeoutMs >= 250L && idleTimeoutMs >= 10000L && maxLifetimeMs >= 30000L,
    "invalid CDC pool timeouts")
}

final case class CdcPoolStats(
    poolName: String,
    role: String,
    activeConnections: Int,
    idleConnections: Int,
    totalConnections: Int,
    threadsAwaitingConnection: Int)

private object CdcConnectionPool {
  final case class PoolKey(role: String, jdbcUrl: String, username: String)
}

/**
 * Role-isolated HikariCP registry for CDC control, capture state, source and target connections.
 *
 * Distinct roles and database accounts never share a HikariDataSource so Debezium callbacks,
 * capture control reconciliation, and per-table graphs preserve strict connection isolation.
 */
final class CdcConnectionPool(
    defaults: CdcPoolSettings = CdcPoolSettings(),
    managed: Boolean = false)
    extends AutoCloseable {

  import CdcConnectionPool.PoolKey

  private val pools  = new ConcurrentHashMap[PoolKey, HikariDataSource]()
  private val closed = new AtomicBoolean(false)

  def open(
      role: String,
      jdbcUrl: String,
      username: String,
      password: String,
      maxPoolSize: Int = defaults.maxPoolSize): Connection =
    dataSource(role, jdbcUrl, username, password, maxPoolSize).getConnection

  def provider(
      role: String,
      jdbcUrl: String,
      username: String,
      password: String,
      maxPoolSize: Int = defaults.maxPoolSize): () => Connection = { () =>
    open(role, jdbcUrl, username, password, maxPoolSize)
  }

  def dataSource(
      role: String,
      jdbcUrl: String,
      username: String,
      password: String,
      maxPoolSize: Int = defaults.maxPoolSize): HikariDataSource = {
    require(!closed.get(), "CDC connection pool is closed")
    require(role != null && role.nonEmpty, "pool role must be non-empty")
    require(jdbcUrl != null && jdbcUrl.nonEmpty, "JDBC URL must be non-empty")
    require(maxPoolSize > 0, "maxPoolSize must be positive")
    val effectiveUrl = if (jdbcUrl.startsWith("jdbc:mysql:")) CdcJdbc.withTimeouts(jdbcUrl) else jdbcUrl
    val key          = PoolKey(role, effectiveUrl, Option(username).getOrElse(""))
    pools.computeIfAbsent(
      key,
      _ => {
        val cfg = new HikariConfig()
        cfg.setJdbcUrl(effectiveUrl)
        if (effectiveUrl.startsWith("jdbc:mysql:")) cfg.setDriverClassName("com.mysql.cj.jdbc.Driver")
        else if (effectiveUrl.startsWith("jdbc:postgresql:")) cfg.setDriverClassName("org.postgresql.Driver")
        else if (effectiveUrl.startsWith("jdbc:h2:")) cfg.setDriverClassName("org.h2.Driver")
        if (username != null) cfg.setUsername(username)
        if (password != null) cfg.setPassword(password)
        cfg.setMaximumPoolSize(maxPoolSize)
        cfg.setMinimumIdle(math.min(defaults.minIdle, maxPoolSize))
        cfg.setConnectionTimeout(defaults.connectionTimeoutMs)
        cfg.setIdleTimeout(defaults.idleTimeoutMs)
        cfg.setMaxLifetime(defaults.maxLifetimeMs)
        cfg.setPoolName(s"${defaults.poolNamePrefix}-$role-${Integer.toHexString(key.hashCode())}")
        new HikariDataSource(cfg)
      })
  }

  def poolCount: Int = pools.size()

  def stats: Vector[CdcPoolStats] = pools.asScala.toVector.map { case (key, ds) =>
    val mx = Option(ds.getHikariPoolMXBean)
    CdcPoolStats(
      poolName = ds.getPoolName,
      role = key.role,
      activeConnections = mx.map(_.getActiveConnections).getOrElse(0),
      idleConnections = mx.map(_.getIdleConnections).getOrElse(0),
      totalConnections = mx.map(_.getTotalConnections).getOrElse(0),
      threadsAwaitingConnection = mx.map(_.getThreadsAwaitingConnection).getOrElse(0))
  }

  override def close(): Unit = {
    if (closed.compareAndSet(false, true)) {
      val snapshot = pools.values().asScala.toVector
      pools.clear()
      snapshot.foreach { ds =>
        try ds.close()
        catch { case NonFatal(_) => () } // swallowed: closing a pool during shutdown; the pool is already removed from the map
      }
    }
  }
}
