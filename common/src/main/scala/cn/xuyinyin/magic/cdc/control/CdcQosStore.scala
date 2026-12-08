package cn.xuyinyin.magic.cdc.control

import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcQosPolicy}
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc

import java.sql.Connection
import java.util.Locale

/**
 * Durable control-plane store (`pekko_cdc_qos_policies_v1`) backing dynamic three-tier QoS limits
 * across Capture restarts and seeding [[cn.xuyinyin.magic.cdc.cluster.ddata.CdcQosStateCache]] at boot.
 */
final class CdcQosStore(val open: () => Connection) {
  private val jdbc = new BootstrapJdbc(open, 2)
  import jdbc._

  def initialize(): Unit = connection { c =>
    val mysql  = c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")
    val suffix = if (mysql) " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" else ""
    update(
      c,
      """CREATE TABLE IF NOT EXISTS pekko_cdc_qos_policies_v1(
        |  scope                        VARCHAR(128) PRIMARY KEY,
        |  max_snapshot_rows_per_sec    BIGINT NOT NULL DEFAULT 0,
        |  max_snapshot_bytes_per_sec   BIGINT NOT NULL DEFAULT 0,
        |  max_stream_rows_per_sec      BIGINT NOT NULL DEFAULT 0,
        |  updated_at                   BIGINT NOT NULL
        |)""".stripMargin + suffix
    )
    ()
  }

  private def decode(r: Map[String, String]): CdcQosPolicy =
    CdcQosPolicy(
      scope = r("scope"),
      maxSnapshotRowsPerSec = r("max_snapshot_rows_per_sec").toLong,
      maxSnapshotBytesPerSec = r("max_snapshot_bytes_per_sec").toLong,
      maxStreamRowsPerSec = r("max_stream_rows_per_sec").toLong,
      updatedAt = r("updated_at").toLong
    )

  def list(): Vector[CdcQosPolicy] = connection { c =>
    query(c, "SELECT * FROM pekko_cdc_qos_policies_v1 ORDER BY scope").map(decode)
  }

  def get(scope: String): Option[CdcQosPolicy] = {
    if (!CdcQosPolicy.isValidScope(scope)) throw new CdcPlatformException("INVALID_DEFINITION")
    connection { c =>
      query(c, "SELECT * FROM pekko_cdc_qos_policies_v1 WHERE scope = ?", scope).headOption.map(decode)
    }
  }

  def upsert(policy: CdcQosPolicy): CdcQosPolicy = {
    policy.validate()
    val stamped = if (policy.updatedAt > 0L) policy else policy.copy(updatedAt = System.currentTimeMillis())
    transaction { c =>
      if (stamped.isUnlimited) {
        update(c, "DELETE FROM pekko_cdc_qos_policies_v1 WHERE scope = ?", stamped.scope)
      } else {
        val mysql = c.getMetaData.getDatabaseProductName.toLowerCase(Locale.ROOT).contains("mysql")
        val sql =
          if (mysql)
            """INSERT INTO pekko_cdc_qos_policies_v1 VALUES(?, ?, ?, ?, ?)
              |ON DUPLICATE KEY UPDATE
              |  max_snapshot_rows_per_sec  = VALUES(max_snapshot_rows_per_sec),
              |  max_snapshot_bytes_per_sec = VALUES(max_snapshot_bytes_per_sec),
              |  max_stream_rows_per_sec    = VALUES(max_stream_rows_per_sec),
              |  updated_at                 = VALUES(updated_at)""".stripMargin
          else
            "MERGE INTO pekko_cdc_qos_policies_v1 KEY(scope) VALUES(?, ?, ?, ?, ?)"
        update(
          c,
          sql,
          stamped.scope,
          stamped.maxSnapshotRowsPerSec,
          stamped.maxSnapshotBytesPerSec,
          stamped.maxStreamRowsPerSec,
          stamped.updatedAt
        )
      }
      stamped
    }
  }

  def delete(scope: String): Boolean = {
    if (!CdcQosPolicy.isValidScope(scope)) throw new CdcPlatformException("INVALID_DEFINITION")
    transaction { c =>
      update(c, "DELETE FROM pekko_cdc_qos_policies_v1 WHERE scope = ?", scope) > 0
    }
  }
}
