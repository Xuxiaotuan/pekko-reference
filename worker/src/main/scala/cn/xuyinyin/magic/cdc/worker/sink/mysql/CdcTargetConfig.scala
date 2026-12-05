package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, CdcTargetEndpointSettings}

import java.net.URI

/** CDC runtime settings without a Workflow Node. */
private[cdc] object CdcTargetConfig {
  def forTarget(settings: CdcCaptureSettings, table: String): MySQLCdcApplyConfig =
    MySQLCdcApplyConfig
      .trusted(
        settings.targetHost,
        settings.targetPort,
        settings.targetDatabase,
        table,
        settings.controlState.username,
        settings.controlState.password)
      .copy(
        applyParallelism = settings.bootstrapLimits.applyParallelism,
        ledgerRetentionMinutes = settings.bootstrapLimits.ledgerRetentionMinutes)

  def forEndpoint(
      endpoint: CdcTargetEndpointSettings,
      settings: CdcCaptureSettings,
      table: String): MySQLCdcApplyConfig = {
    val rawUri = endpoint.jdbcUrl.stripPrefix("jdbc:").takeWhile(_ != '?')
    val uri    = URI.create(rawUri)
    val host   = Option(uri.getHost).filter(_.nonEmpty).getOrElse("127.0.0.1")
    val port   = if (uri.getPort > 0) uri.getPort else 3306
    val db     = Option(uri.getPath).getOrElse("").stripPrefix("/")
    MySQLCdcApplyConfig
      .trusted(host, port, db, table, endpoint.username, endpoint.password)
      .copy(
        applyParallelism = settings.bootstrapLimits.applyParallelism,
        ledgerRetentionMinutes = settings.bootstrapLimits.ledgerRetentionMinutes)
  }
}
