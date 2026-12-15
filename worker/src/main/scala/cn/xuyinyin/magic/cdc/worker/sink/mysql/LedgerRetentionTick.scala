package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.config.{CdcPlatformSettings, CdcTargetEndpointSettings}
import cn.xuyinyin.magic.cdc.worker.sink.postgres.PostgresSinkApplyEngine

import org.slf4j.LoggerFactory

import java.sql.{Connection, DriverManager}
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

/**
 * Drives group-ledger retention from the worker's periodic reconciler, so the ledger drains whether or
 * not rows are arriving.
 *
 * Why a second trigger is needed: [[LedgerRetentionGuard]] was only ever called from the apply path,
 * which is exactly the path that stops running when a table goes quiet. A deployment that served a
 * benchmark and then sat idle kept 8 hours of ledger rows against a 60-minute retention setting
 * (`cdc_ledger_trim_deleted_total = 0`), so the next burst would have started on a cold, oversized,
 * random-digest-keyed table — the measured `17x` random-page-read penalty that the retention fix was
 * supposed to remove.
 *
 * The trigger does not widen the retention contract: `maybeTrimAsync` still enforces one pass per target
 * database per minute and never runs two passes concurrently, and `ledger-retention-minutes = 0` still
 * means "never trim".
 */
private[cdc] object LedgerRetentionTick {

  private val logger = LoggerFactory.getLogger(getClass)

  /** `table` is unused by retention; it only has to satisfy the config's identifier validation. */
  private val PlaceholderTable = "cdc_ledger_retention_tick"

  private def open(config: MySQLCdcApplyConfig): Connection =
    DriverManager.getConnection(MySQLCdcApplyEngine.jdbcUrl(config), config.username, config.password)

  private def openPostgres(endpoint: CdcTargetEndpointSettings): Connection =
    DriverManager.getConnection(endpoint.jdbcUrl, endpoint.username, endpoint.password)

  /**
   * Schedules retention for every configured MySQL and PostgreSQL target endpoint.
   * MySQL targets delegate to [[LedgerRetentionGuard]]; PostgreSQL targets delegate to
   * [[PostgresSinkApplyEngine.maybeTrimAsync]] using PostgreSQL-compatible bounded row-value deletion.
   */
  def run(settings: CdcPlatformSettings, ec: ExecutionContext): Unit =
    try {
      val endpoints: Vector[(String, Option[CdcTargetEndpointSettings])] =
        settings.captures.headOption match {
          case Some(primary) if primary.bootstrapLimits.ledgerRetentionMinutes > 0 =>
            val defaults = Vector(primary.stateLineage -> None)
            val named = settings.targets.collect {
              case e if e.dialect == "mysql" || e.dialect == "postgres" => e.id -> Some(e)
            }
            (defaults ++ named).distinctBy(_._1)
          case _ => Vector.empty
        }
      val primary = settings.captures.headOption
      endpoints.foreach {
        case (_, None) =>
          primary.foreach { capture =>
            LedgerRetentionGuard.maybeTrimAsync(CdcTargetConfig.forTarget(capture, PlaceholderTable), open)(ec)
          }
        case (_, Some(endpoint)) if endpoint.dialect == "postgres" =>
          primary.foreach { capture =>
            PostgresSinkApplyEngine.maybeTrimAsync(
              endpoint,
              capture.bootstrapLimits.ledgerRetentionMinutes,
              openPostgres)(ec)
          }
        case (_, Some(endpoint)) =>
          primary.foreach { capture =>
            LedgerRetentionGuard.maybeTrimAsync(CdcTargetConfig.forEndpoint(endpoint, capture, PlaceholderTable), open)(ec)
          }
      }
    } catch {
      case NonFatal(error) =>
        // A retention tick must never take the reconciler down; the guard already surfaces a blocked
        // ledger through its own metric and WARN.
        logger.warn("CDC ledger retention tick skipped reason={}", error.toString)
    }
}
