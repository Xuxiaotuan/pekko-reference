package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.capture.mysql.{DebeziumEngineFactory, SharedMySQLCapture}
import cn.xuyinyin.magic.cdc.capture.postgres.{PostgresLogicalCaptureEngine, PostgresSlotWalStreamSource}
import cn.xuyinyin.magic.cdc.config.CdcCaptureSettings
import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.spi.SourceCaptureEngine

/**
 * Dialect-routing `SourceCaptureEngine` SPI factory decoupling [[CdcCaptureRuntime]] from
 * concrete upstream replication protocols (`mysql` Binlog vs. `postgres` Logical WAL).
 */
object SourceCaptureEngineFactory {

  def create(
      config: CdcCaptureSettings,
      store: MySQLCaptureStore,
      ownerAttempt: String,
      onGroupsAppended: Vector[PushedCaptureGroup] => Unit,
      onSubscriptionDecodeError: Option[(String, String, String) => Unit] = None,
      onSchemaDiscovered: (String, String) => Unit = (_, _) => ()): SourceCaptureEngine =
    config.sourceDialect match {
      case "mysql" =>
        new SharedMySQLCapture(
          config.source,
          config.sdkState,
          store,
          DebeziumEngineFactory.real,
          ownerLockName = Some(s"pekko_capture_${config.id}_$ownerAttempt"),
          onGroupsAppended = onGroupsAppended,
          onSubscriptionDecodeError = onSubscriptionDecodeError,
          onSchemaDiscovered = onSchemaDiscovered
        )
      case "postgres" =>
        val liveSlotSource = new PostgresSlotWalStreamSource(config.source)
        new PostgresLogicalCaptureEngine(
          source = config.source,
          store = store,
          walSource = liveSlotSource,
          ownerLockName = Some(s"pekko_pg_capture_${config.id}_$ownerAttempt"),
          onGroupsAppended = onGroupsAppended,
          autoDiscoverSchemas = true
        )
      case other =>
        throw new IllegalArgumentException(s"unsupported source capture dialect: $other")
    }
}
