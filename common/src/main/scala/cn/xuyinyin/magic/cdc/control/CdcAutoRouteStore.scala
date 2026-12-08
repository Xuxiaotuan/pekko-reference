package cn.xuyinyin.magic.cdc.control

import cn.xuyinyin.magic.cdc.config.{CdcAutoRouteRule, CdcPlatformException}
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection

import spray.json._

import java.sql.Connection
import java.util.Locale

/**
 * Durable control-plane catalog (`pekko_cdc_auto_routes_v1`) for database-level regex
 * auto-onboarding and `CREATE TABLE` automatic target provisioning (`P2`).
 */
final class CdcAutoRouteStore(val open: () => Connection) {
  private val jdbc = new BootstrapJdbc(open, 2)
  import jdbc._

  def initialize(): Unit = connection { c =>
    val mysql  = c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")
    val suffix = if (mysql) " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" else ""
    update(
      c,
      """CREATE TABLE IF NOT EXISTS pekko_cdc_auto_routes_v1(
        |  route_id            VARCHAR(64) PRIMARY KEY,
        |  capture_id          VARCHAR(64) NOT NULL,
        |  table_pattern       VARCHAR(256) NOT NULL,
        |  target_prefix       VARCHAR(32) NOT NULL DEFAULT '',
        |  target_suffix       VARCHAR(32) NOT NULL DEFAULT '',
        |  target_id           VARCHAR(64) NULL,
        |  projection_json     LONGTEXT NULL,
        |  auto_create_target  BOOLEAN NOT NULL DEFAULT TRUE,
        |  enabled             BOOLEAN NOT NULL DEFAULT TRUE,
        |  created_at          BIGINT NOT NULL
        |)""".stripMargin + suffix
    )
    ()
  }

  private def decode(r: Map[String, String]): CdcAutoRouteRule = {
    val projOpt = Option(r.getOrElse("projection_json", null))
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap(raw => scala.util.Try(CdcColumnProjection.fromJson(raw.parseJson)).toOption)
    val tidOpt = Option(r.getOrElse("target_id", null)).map(_.trim).filter(_.nonEmpty)
    CdcAutoRouteRule(
      routeId = r("route_id"),
      captureId = r("capture_id"),
      tablePattern = r("table_pattern"),
      targetPrefix = Option(r.getOrElse("target_prefix", "")).getOrElse(""),
      targetSuffix = Option(r.getOrElse("target_suffix", "")).getOrElse(""),
      targetId = tidOpt,
      columnProjection = projOpt,
      autoCreateTarget = Set("1", "TRUE", "true")(r("auto_create_target")),
      enabled = Set("1", "TRUE", "true")(r("enabled")),
      createdAt = r("created_at").toLong
    )
  }

  def list(captureId: Option[String] = None): Vector[CdcAutoRouteRule] = connection { c =>
    captureId match {
      case Some(cid) =>
        query(c, "SELECT * FROM pekko_cdc_auto_routes_v1 WHERE capture_id = ? ORDER BY route_id", cid).map(decode)
      case None =>
        query(c, "SELECT * FROM pekko_cdc_auto_routes_v1 ORDER BY route_id").map(decode)
    }
  }

  def enabledRoutesFor(captureId: String): Vector[CdcAutoRouteRule] =
    list(Some(captureId)).filter(_.enabled)

  def get(routeId: String): Option[CdcAutoRouteRule] = {
    if (routeId == null || !routeId.matches("[A-Za-z0-9_-]{1,64}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    connection { c =>
      query(c, "SELECT * FROM pekko_cdc_auto_routes_v1 WHERE route_id = ?", routeId).headOption.map(decode)
    }
  }

  def upsert(rule: CdcAutoRouteRule): CdcAutoRouteRule = {
    rule.validate()
    val stamped  = if (rule.createdAt > 0L) rule else rule.copy(createdAt = System.currentTimeMillis())
    val projJson = stamped.columnProjection.filterNot(_.isIdentity).map(_.toJson.compactPrint).orNull
    transaction { c =>
      val mysql = c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")
      val sql =
        if (mysql)
          """INSERT INTO pekko_cdc_auto_routes_v1 VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            |ON DUPLICATE KEY UPDATE
            |  capture_id         = VALUES(capture_id),
            |  table_pattern      = VALUES(table_pattern),
            |  target_prefix      = VALUES(target_prefix),
            |  target_suffix      = VALUES(target_suffix),
            |  target_id          = VALUES(target_id),
            |  projection_json    = VALUES(projection_json),
            |  auto_create_target = VALUES(auto_create_target),
            |  enabled            = VALUES(enabled)""".stripMargin
        else
          "MERGE INTO pekko_cdc_auto_routes_v1 KEY(route_id) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
      update(
        c,
        sql,
        stamped.routeId,
        stamped.captureId,
        stamped.tablePattern,
        stamped.targetPrefix,
        stamped.targetSuffix,
        stamped.targetId.orNull,
        projJson,
        stamped.autoCreateTarget,
        stamped.enabled,
        stamped.createdAt
      )
      stamped
    }
  }

  def delete(routeId: String): Boolean = {
    if (routeId == null || !routeId.matches("[A-Za-z0-9_-]{1,64}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    transaction { c =>
      update(c, "DELETE FROM pekko_cdc_auto_routes_v1 WHERE route_id = ?", routeId) > 0
    }
  }
}
