package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.capture.mysql.{DebeziumEngineFactory, SharedMySQLCapture}
import cn.xuyinyin.magic.cdc.capture.postgres.{PostgresLogicalCaptureEngine, PostgresSlotWalStreamSource}
import cn.xuyinyin.magic.cdc.config.CdcCaptureSettings
import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureControlClient
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.spi.SourceCaptureEngine

/**
 * Dialect-routing `SourceCaptureEngine` SPI factory decoupling [[CdcCaptureRuntime]] from
 * concrete upstream replication protocols (`mysql` Binlog vs. `postgres` Logical WAL).
 */
object SourceCaptureEngineFactory {

  /**
   * Name of the session-scoped owner lock, and the one thing the recovery probe must agree with.
   *
   * The probe (`CdcCaptureRuntime.ownerSessionGone`) asks `IS_USED_LOCK(<name>)` to decide whether the
   * previous owner's session is still alive. Both sides therefore have to build the string the same
   * way, so they build it here instead of in two places - a mismatch silently reads as "lock is free",
   * which is indistinguishable from a dead owner.
   */
  def ownerLockName(dialect: String, captureId: String, ownerAttempt: String): String =
    if (dialect == "postgres") s"pekko_pg_capture_${captureId}_$ownerAttempt"
    else s"pekko_capture_${captureId}_$ownerAttempt"

  /**
   * Which server holds that lock.
   *
   * MySQL takes it on the **state** connection (`SharedMySQLCapture.acquireStateOwnerSession`), so
   * asking the source returns `NULL` and declares every owner dead. PostgreSQL uses a source-side
   * advisory lock, so there the probe does go to the source.
   */
  def ownerLockLivesOnState(dialect: String): Boolean = dialect != "postgres"

  def create(
      config: CdcCaptureSettings,
      store: MySQLCaptureStore,
      ownerAttempt: String,
      onGroupsAppended: Vector[PushedCaptureGroup] => Unit,
      onSubscriptionDecodeError: Option[(String, String, String) => Unit] = None,
      onSchemaDiscovered: (String, String) => Unit = (_, _) => (),
      onBound: (String, Long) => Unit = (_, _) => ()): SourceCaptureEngine with CaptureControlClient =
    config.sourceDialect match {
      case "mysql" =>
        new SharedMySQLCapture(
          config.source,
          config.sdkState,
          store,
          DebeziumEngineFactory.real,
          ownerLockName = Some(ownerLockName(config.sourceDialect, config.id, ownerAttempt)),
          onGroupsAppended = onGroupsAppended,
          onSubscriptionDecodeError = onSubscriptionDecodeError,
          onBound = onBound,
          onSchemaDiscovered = onSchemaDiscovered
        )
      case "postgres" =>
        val liveSlotSource = new PostgresSlotWalStreamSource(
          config.source,
          outputPlugin = if (config.postgresCtidSnapshot) "test_decoding" else "wal2json",
          strictFullImages = config.postgresCtidSnapshot)
        new PostgresLogicalCaptureEngine(
          source = config.source,
          store = store,
          walSource = liveSlotSource,
          ownerLockName = Some(ownerLockName(config.sourceDialect, config.id, ownerAttempt)),
          onGroupsAppended = onGroupsAppended,
          autoDiscoverSchemas = true,
          strictFullImages = config.postgresCtidSnapshot
        )
      case other =>
        throw new IllegalArgumentException(s"unsupported source capture dialect: $other")
    }
}
