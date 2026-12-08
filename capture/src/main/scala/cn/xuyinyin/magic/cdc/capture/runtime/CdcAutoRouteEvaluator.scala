package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcTaskAcceptance, CdcTaskRequest}
import cn.xuyinyin.magic.cdc.control.{CdcAutoRouteStore, CdcTaskStore}
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.schema.{CdcTableSchema, CdcTargetTableProvisioner}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore

import org.slf4j.LoggerFactory

import java.sql.Connection
import java.util.regex.Pattern
import scala.util.control.NonFatal

/**
 * Evaluates active [[CdcAutoRouteRule]] patterns whenever an upstream `CREATE TABLE` DDL event
 * arrives in `L` (or when an operator registers a rule with `onboardExisting = true`), provisioning
 * the downstream MySQL/PostgreSQL target table outside `SharedMySQLCapture.commandLock` and
 * idempotently submitting the sharded `CdcTaskRequest`.
 */
final class CdcAutoRouteEvaluator(
    autoRouteStore: CdcAutoRouteStore,
    taskStore: CdcTaskStore,
    openTargetForRule: (String, Option[String]) => (Connection, String),
    onTaskCreated: String => Unit = _ => ()) {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Evaluates one newly created or discovered upstream table against all enabled rules for `captureId`.
   * Returns all newly accepted or matched tasks.
   */
  def evaluateTable(
      captureId: String,
      sourceTable: String,
      schemaJson: String,
      now: Long = System.currentTimeMillis()): Vector[CdcTaskAcceptance] = {
    if (sourceTable == null || sourceTable.startsWith("pekko_")) return Vector.empty
    val parsedSchema =
      try CdcTableSchema.parse(schemaJson)
      catch {
        case NonFatal(e) =>
          logger.debug("Skipping auto-route for unparseable schema table={}: {}", sourceTable, e.getMessage)
          return Vector.empty
      }
    if (parsedSchema.primaryKeyColumns.isEmpty || parsedSchema.columns.exists(_.generated)) {
      return Vector.empty
    }

    val rules = autoRouteStore.enabledRoutesFor(captureId)
    val out   = Vector.newBuilder[CdcTaskAcceptance]

    rules.foreach { rule =>
      val matched =
        try Pattern.compile(rule.tablePattern).matcher(sourceTable).matches()
        catch { case NonFatal(_) => false }

      if (matched) {
        try {
          val targetTable = rule.targetTableFor(sourceTable)
          if (rule.autoCreateTarget) {
            val (targetConn, dialect) = openTargetForRule(captureId, rule.targetId)
            try {
              CdcTargetTableProvisioner.ensureTargetTable(
                targetConn,
                targetTable,
                parsedSchema,
                dialect,
                rule.columnProjection
              )
            } finally targetConn.close()
          }

          val rawReqId = s"autoroute-${rule.routeId}-$sourceTable"
          val reqId =
            if (rawReqId.length <= 128 && rawReqId.matches("[A-Za-z0-9_-]{1,128}")) rawReqId
            else s"auto-${MySQLCdcGroup.hash(s"${rule.routeId}|$captureId|$sourceTable").take(32)}"

          val rawGen = s"auto-${rule.routeId}-g1"
          val genId =
            if (rawGen.length <= 96 && rawGen.matches("[A-Za-z0-9_-]{1,96}")) rawGen
            else s"auto-${MySQLCdcGroup.hash(rule.routeId).take(16)}-g1"

          val req = CdcTaskRequest(
            requestId = reqId,
            captureId = captureId,
            table = sourceTable,
            generation = genId,
            targetTable = targetTable,
            targetId = rule.targetId,
            columnProjection = rule.columnProjection
          )
          val acceptance = taskStore.submit(req, now)
          if (acceptance.created) {
            logger.info(
              "Auto-route rule={} onboarded newly matched table={}.{} -> target={} taskId={}",
              rule.routeId,
              captureId,
              sourceTable,
              targetTable,
              acceptance.task.taskId.take(12)
            )
            onTaskCreated(acceptance.task.taskId)
          }
          out += acceptance
        } catch {
          case _: CdcPlatformException =>
            // Already subscribed under another generation or requestId -> idempotently skip
            ()
          case NonFatal(err) =>
            logger.warn(
              "Auto-route rule={} deferred onboarding table={}.{}: {}",
              rule.routeId,
              captureId,
              sourceTable,
              err.getMessage
            )
        }
      }
    }
    out.result()
  }

  /** Evaluates a rule against all currently sealed schemas in `captureStore` (for `onboardExisting = true`). */
  def evaluateExistingSchemas(
      captureId: String,
      captureStore: MySQLCaptureStore,
      tableNames: Vector[String]): Vector[CdcTaskAcceptance] = {
    val now = System.currentTimeMillis()
    tableNames.flatMap { tbl =>
      captureStore.schema(tbl).toVector.flatMap { s =>
        evaluateTable(captureId, tbl, s.definition, now)
      }
    }
  }
}
