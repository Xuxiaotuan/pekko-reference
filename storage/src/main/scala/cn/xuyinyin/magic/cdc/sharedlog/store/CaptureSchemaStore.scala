package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup

import spray.json._

import java.sql.Connection

/**
 * Schema registry, verified-schema LRU cache, and destructive DDL fence coordinator for Shared Log `L`.
 *
 * Extracted from [[MySQLCaptureStore]] to isolate:
 *   - Content-addressed schema sealing (`SCHEMA` frames + `pekko_capture_schemas` upsert).
 *   - Bounded 16,384-entry LRU cache of digest-verified `(table, schemaId) -> CaptureSchema` entries.
 *   - Destructive DDL isolation (`DROP TABLE` / `TRUNCATE TABLE` -> `SCHEMA_DROP` fence frames).
 */
private[store] final class CaptureSchemaStore(
    captureId: String,
    jdbc: FencedJdbc,
    tx: (Connection => Long) => Long,
    txSchema: (Connection => CaptureSchema) => CaptureSchema,
    readFrame: (Connection, Long) => Map[String, String],
    appendRaw: (Connection, String, String, String, String, String, String, Option[CapturePoint], String) => Long,
    subscriptionStore: => CaptureSubscriptionStore,
    onSchemaMutated: () => Unit) {

  // Content-addressed cache of verified `(table, schemaId) -> CaptureSchema` frames (`schemaId == SHA-256(canonical)`).
  private val verifiedSchemasCache =
    new java.util.LinkedHashMap[(String, String), CaptureSchema](512, 0.75f, true) {
      override protected def removeEldestEntry(
          eldest: java.util.Map.Entry[(String, String), CaptureSchema]): Boolean = size() > 16384
    }

  private def lookupCachedSchema(table: String, id: String): Option[CaptureSchema] =
    verifiedSchemasCache.synchronized(Option(verifiedSchemasCache.get((table, id))))

  private def rememberVerifiedSchema(schema: CaptureSchema): CaptureSchema = {
    verifiedSchemasCache.synchronized {
      verifiedSchemasCache.put((schema.table, schema.id), schema)
    }
    schema
  }

  def schemaSequence(table: String, id: String): Long = jdbc.connection { c =>
    val keyHash = MySQLCdcGroup.hash(s"schema:$table:$id")
    CaptureLogPartitionManager
      .lookupBySourceKey(jdbc, c, captureId, keyHash)
      .getOrElse(throw new NoSuchElementException(s"missing schema sequence for $table:$id"))
      ._1
  }

  def dropSchema(table: String, fenceAt: Option[(CapturePoint, String)] = None): Long = {
    val seq = tx { c =>
      val affectedSub = subscriptionStore.isolateDestructiveDdl(c, table, fenceAt)
      val nextSeq =
        jdbc.query(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id = ?", captureId).head("next_seq")
      val s = appendRaw(c, s"drop:$table:$nextSeq", "SCHEMA_DROP", table, affectedSub, "", table, None, "")
      jdbc.update(c, "DELETE FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?", captureId, table)
      s
    }
    verifiedSchemasCache.synchronized {
      val it = verifiedSchemasCache.keySet().iterator()
      while (it.hasNext) {
        if (it.next()._1 == table) it.remove()
      }
    }
    onSchemaMutated()
    seq
  }

  def truncateTable(table: String, point: CapturePoint, resume: String): Long = {
    val seq = tx { c =>
      val affectedSub = subscriptionStore.isolateDestructiveDdl(c, table, Some((point, resume)))
      if (affectedSub.isEmpty) 0L
      else {
        val nextSeq =
          jdbc.query(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id = ?", captureId).head("next_seq")
        appendRaw(
          c,
          s"truncate:$table:$nextSeq",
          "SCHEMA_DROP",
          table,
          affectedSub,
          "",
          "TRUNCATE:" + table,
          None,
          "")
      }
    }
    onSchemaMutated()
    seq
  }

  def isDestructivelyFenced(subscriptionId: String): Boolean =
    jdbc.connection(c => subscriptionStore.isDestructivelyFenced(c, subscriptionId))

  def barrierSequence(id: String, stop: Boolean): Option[Long] = jdbc.connection { c =>
    val keyHash = MySQLCdcGroup.hash((if (stop) "K:" else "B:") + id)
    CaptureLogPartitionManager.lookupBySourceKey(jdbc, c, captureId, keyHash).map(_._1)
  }

  def rememberSchema(table: String, definition: String): CaptureSchema = {
    val saved = txSchema { c =>
      val canonical = MySQLCdcGroup.canonical(definition.parseJson)
      val id        = MySQLCdcGroup.hash(canonical)
      appendRaw(c, s"schema:$table:$id", "SCHEMA", table, "", id, canonical, None, "")
      val upsertSql =
        if (CaptureLogPartitionManager.isMySql(c))
          """INSERT INTO pekko_capture_schemas VALUES(?, ?, ?, ?)
            |ON DUPLICATE KEY UPDATE schema_id = VALUES(schema_id), definition = VALUES(definition)""".stripMargin
        else
          "MERGE INTO pekko_capture_schemas KEY(capture_id, table_name) VALUES(?, ?, ?, ?)"
      jdbc.update(c, upsertSql, captureId, table, id, canonical)
      CaptureSchema(table, id, canonical)
    }
    onSchemaMutated()
    rememberVerifiedSchema(saved)
  }

  private def schemaVersionOn(c: Connection, table: String, id: String): CaptureSchema =
    lookupCachedSchema(table, id).getOrElse {
      val keyHash = MySQLCdcGroup.hash(s"schema:$table:$id")
      val (seq, _) = CaptureLogPartitionManager
        .lookupBySourceKey(jdbc, c, captureId, keyHash)
        .getOrElse(throw new IllegalArgumentException("sealed capture schema missing"))
      val f = readFrame(c, seq)
      val valid =
        f("kind") == "SCHEMA" &&
          f("table_name") == table &&
          f("schema_id") == id &&
          MySQLCdcGroup.hash(f("payload")) == id
      require(valid, "sealed schema binding conflict")
      rememberVerifiedSchema(CaptureSchema(table, id, f("payload")))
    }

  def schemaVersion(table: String, id: String): CaptureSchema =
    lookupCachedSchema(table, id).getOrElse(jdbc.connection(schemaVersionOn(_, table, id)))

  def schema(table: String): Option[CaptureSchema] = jdbc.connection { c =>
    jdbc
      .query(c, "SELECT * FROM pekko_capture_schemas WHERE capture_id = ? AND table_name = ?", captureId, table)
      .headOption
      .map { r =>
        val sealedSchema = schemaVersionOn(c, table, r("schema_id"))
        require(sealedSchema.definition == r("definition"), "capture schema registry conflict")
        sealedSchema
      }
  }
}
