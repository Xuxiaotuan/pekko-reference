package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.{MySQLCdcGroup, SwallowedFailures}
import cn.xuyinyin.magic.cdc.schema.{BootstrapSchemaCompatibility, CdcColumnProjection, CdcTableSchema, CdcTargetTableProvisioner}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec
import cn.xuyinyin.magic.cdc.worker.sink.mysql.{GroupLedgerStore, MySQLCdcApplyEngine}
import cn.xuyinyin.magic.cdc.worker.sink.postgres.PostgresSinkApplyEngine

import org.slf4j.LoggerFactory

import java.sql.Connection
import java.util.Locale
import spray.json._

/** Initialization receipts have a separate namespace from original CDC complete groups. */
final class BootstrapTarget(
    open: () => Connection,
    val table: String,
    codec: BootstrapRowCodec,
    val id: String,
    val dialect: String = "mysql",
    val projectionOpt: Option[CdcColumnProjection] = None,
    val replacesBootstrapIdOpt: Option[String] = None) {
  require(table.matches("[A-Za-z_][A-Za-z0-9_]*"))
  require(Set("mysql", "postgres").contains(dialect), s"unsupported bootstrap target dialect: $dialect")
  private val jdbc  = new BootstrapJdbc(open)
  private val log   = LoggerFactory.getLogger(classOf[BootstrapTarget])
  import jdbc._

  private val isPostgres: Boolean = dialect == "postgres"
  private val activeProjOpt       = projectionOpt.filterNot(_.isIdentity)
  private val targetCodec: BootstrapRowCodec = activeProjOpt match {
    case None       => codec
    case Some(proj) => new BootstrapRowCodec(proj.toCanonicalSchemaJson(CdcTableSchema.parse(codec.schema)))
  }
  @volatile private var evolvedSchemaId: String                        = codec.schemaId
  @volatile private var detectedSecondaryUks: Vector[Vector[String]] = Vector.empty

  def secondaryUniqueKeys: Vector[Vector[String]] = detectedSecondaryUks

  /** Queries JDBC `DatabaseMetaData.getIndexInfo` to discover all non-primary secondary `UNIQUE` key column sets. */
  def discoverSecondaryUniqueKeys(): Vector[Vector[String]] = {
    try {
      connection { c =>
        val schemaName = if (isPostgres) Option(c.getSchema).filter(_.nonEmpty).orNull else null
        val pkLower    = targetCodec.primaryKeyColumns.map(_.toLowerCase(Locale.ROOT)).toSet
        val indexes    = c.getMetaData.getIndexInfo(c.getCatalog, schemaName, table, true, false)
        val byIdx      = scala.collection.mutable.LinkedHashMap.empty[String, scala.collection.mutable.ArrayBuffer[(Int, String)]]
        try {
          while (indexes.next()) {
            val idxName = Option(indexes.getString("INDEX_NAME")).getOrElse("")
            val colName = Option(indexes.getString("COLUMN_NAME")).getOrElse("")
            val ord     = indexes.getInt("ORDINAL_POSITION")
            if (idxName.nonEmpty && !idxName.equalsIgnoreCase("PRIMARY") && colName.nonEmpty) {
              byIdx.getOrElseUpdate(idxName, scala.collection.mutable.ArrayBuffer.empty) += (ord -> colName)
            }
          }
        } finally indexes.close()
        val uks = byIdx.valuesIterator
          .map(_.sortBy(_._1).map(_._2).toVector)
          .filter(cols => cols.map(_.toLowerCase(Locale.ROOT)).toSet != pkLower)
          .toVector
        detectedSecondaryUks = uks
        uks
      }
    } catch {
      case scala.util.control.NonFatal(_) => Vector.empty
    }
  }

  def recordSchemaEvolution(newSchemaId: String): Unit = {
    if (newSchemaId != null && newSchemaId.nonEmpty) evolvedSchemaId = newSchemaId
  }

  private def matchesAcceptedSchema(actualSchemaId: String): Boolean =
    actualSchemaId == codec.schemaId || actualSchemaId == targetCodec.schemaId || actualSchemaId == evolvedSchemaId

  private def rewriteSnapshotRows(rows: Vector[JsObject]): Vector[JsObject] =
    activeProjOpt.fold(rows)(proj => rows.map(proj.rewriteRowObject(_, isKey = false)))

  private def canonical(v: JsValue) = MySQLCdcGroup.canonical(v)

  private def hash(s: String) = MySQLCdcGroup.hash(s)
  private val targetKey       = hash(table)

  /**
   * Releases this attempt's ownership of the target table, if it still holds it.
   *
   * Ownership was previously **only ever claimed**: cancelling a task left its `pekko_bootstrap_targets`
   * row behind, so the table could not be subscribed again until someone deleted the row by hand. That is
   * exactly what "target already belongs to another initialization" meant when a benchmark re-used a table
   * name after a cancel.
   *
   * The delete matches on `bootstrap_id` as well as `target_key`, so it can never remove a row that a
   * different initialization now owns — the failure mode that would be far worse than the leftover.
   */
  def releaseOwnership(): Boolean =
    try
      transaction { c =>
        // A claim is only worth something while the target holds rows: an emptied target can be
        // initialized again by whoever comes first, and keeping the row would force an operator to edit
        // the state database. A populated target keeps its owner, because taking that over must stay an
        // explicit `replacesTaskId` decision.
        targetRowCount(c).forall(_ == "0") && update(
          c,
          "DELETE FROM pekko_bootstrap_targets WHERE target_key=? AND bootstrap_id=?",
          targetKey,
          id) == 1
      }
    catch {
      // The ownership table only exists once something has claimed this target, and a release is best
      // effort: a cancel must not fail because its cleanup could not run. Both "no table" and "no row"
      // mean the same thing here — this attempt holds nothing.
      case scala.util.control.NonFatal(_) => false
    }

  /** Rows currently in the target table, or `None` when the table does not exist (yet). */
  private def targetRowCount(c: Connection): Option[String] =
    try {
      val quoted = if (isPostgres) s"""SELECT COUNT(*) AS n FROM "$table"""" else s"SELECT COUNT(*) AS n FROM `$table`"
      Some(query(c, quoted).head("n"))
    } catch { case scala.util.control.NonFatal(_) => None }

  /**
   * Takes over a claim left behind by a different initialization, when the target still holds nothing.
   *
   * `pekko_bootstrap_targets` is written before the first snapshot page lands, so every bootstrap that is
   * cancelled, killed or loses its worker leaves an owner row behind while the target is still empty. That
   * row is not property: it used to make the next initialization of the same table fail with "target
   * already belongs to another initialization" until someone deleted it by hand.
   *
   * An empty target cannot be corrupted, the claim row is already locked `FOR UPDATE`, and a populated
   * target keeps its owner, so this cannot silently overwrite an initialization that produced data.
   */
  private def adoptClaim(c: Connection, owner: String): Boolean = {
    val empty = targetRowCount(c).forall(_ == "0")
    if (empty && owner != id) {
      update(
        c,
        "UPDATE pekko_bootstrap_targets SET bootstrap_id=?, table_name=?, schema_id=? WHERE target_key=?",
        id,
        table,
        codec.schemaId,
        targetKey)
      log.warn(
        "bootstrap claim taken over table={} previousBootstrap={} newBootstrap={} reason=empty-target",
        table,
        owner,
        id)
    }
    empty
  }

  def claim(): Unit =
    if (isPostgres) claimPostgres()
    else claimMySql()

  private def claimPostgres(): Unit = {
    connection { c =>
      PostgresSinkApplyEngine.ensureLedgerSchema(c)
      Vector(
        "CREATE TABLE IF NOT EXISTS pekko_bootstrap_targets(target_key CHAR(64) PRIMARY KEY,bootstrap_id VARCHAR(128) NOT NULL,table_name VARCHAR(128) NOT NULL,schema_id CHAR(64) NOT NULL)",
        "CREATE TABLE IF NOT EXISTS pekko_bootstrap_receipts(bootstrap_id VARCHAR(128),operation_id VARCHAR(160),payload TEXT NOT NULL,digest CHAR(64) NOT NULL,PRIMARY KEY(bootstrap_id,operation_id))"
      ).foreach(q => update(c, q))

      val schemaName   = Option(c.getSchema).filter(_.nonEmpty).orNull
      val rs           = c.getMetaData.getPrimaryKeys(c.getCatalog, schemaName, table)
      val pkSeqAndName = Vector.newBuilder[(Int, String)]
      try { while (rs.next()) pkSeqAndName += (rs.getInt("KEY_SEQ") -> rs.getString("COLUMN_NAME")) }
      finally rs.close()
      val orderedTargetPks = pkSeqAndName.result().sortBy(_._1).map(_._2)
      require(orderedTargetPks.nonEmpty, s"bootstrap PostgreSQL target table not found or missing PK: $table")
      require(
        orderedTargetPks.map(_.toLowerCase(Locale.ROOT)) == targetCodec.primaryKeyColumns.map(
          _.toLowerCase(Locale.ROOT)),
        "bootstrap target key mismatch")
      val pkNameSetLower = orderedTargetPks.map(_.toLowerCase(Locale.ROOT)).toSet
      val indexes        = c.getMetaData.getIndexInfo(c.getCatalog, schemaName, table, true, false)
      val uniqueColsByIdx = scala.collection.mutable.LinkedHashMap
        .empty[String, scala.collection.mutable.ArrayBuffer[(Int, String)]]
      try {
        while (indexes.next()) {
          val idxName = Option(indexes.getString("INDEX_NAME")).getOrElse("")
          val colName = Option(indexes.getString("COLUMN_NAME")).getOrElse("")
          val ord     = indexes.getInt("ORDINAL_POSITION")
          if (idxName.nonEmpty && colName.nonEmpty) {
            uniqueColsByIdx
              .getOrElseUpdate(idxName, scala.collection.mutable.ArrayBuffer.empty[(Int, String)]) += (ord -> colName)
          }
        }
      } finally indexes.close()
      detectedSecondaryUks = uniqueColsByIdx.valuesIterator
        .map(_.sortBy(_._1).map(_._2).toVector)
        .filter(cols => cols.map(_.toLowerCase(Locale.ROOT)).toSet != pkNameSetLower)
        .toVector
    }
    transaction { c =>
      val isH2 = Option(c.getMetaData.getDatabaseProductName).exists(_.equalsIgnoreCase("H2"))
      val existingRowOpt =
        query(c, "SELECT * FROM pekko_bootstrap_targets WHERE target_key=? FOR UPDATE", targetKey).headOption
      existingRowOpt match {
        case None =>
          val insertClaimSql =
            if (isH2) "MERGE INTO pekko_bootstrap_targets KEY(target_key) VALUES(?,?,?,?)"
            else "INSERT INTO pekko_bootstrap_targets VALUES(?,?,?,?) ON CONFLICT (target_key) DO NOTHING"
          update(c, insertClaimSql, targetKey, id, table, codec.schemaId)
          val r = query(c, "SELECT * FROM pekko_bootstrap_targets WHERE target_key=? FOR UPDATE", targetKey).head
          require(
            r("bootstrap_id") == id && r("table_name") == table && matchesAcceptedSchema(r("schema_id")),
            "target already belongs to another initialization")
          require(
            query(c, s"""SELECT COUNT(*) AS n FROM "$table"""").head("n") == "0",
            "bootstrap requires an initially empty target")
        case Some(r) if replacesBootstrapIdOpt.contains(r("bootstrap_id")) && r("bootstrap_id") != id =>
          val prevId = r("bootstrap_id")
          update(c, s"""DELETE FROM "$table"""")
          update(c, "DELETE FROM pekko_bootstrap_receipts WHERE bootstrap_id=?", prevId)
          try update(c, """DELETE FROM "pekko_sync_pg_group_ledger" WHERE subscription_id=?""", prevId)
          catch {
            case scala.util.control.NonFatal(error) =>
              // The previous owner's receipts must go before the row is reassigned. If they survive, the next
              // replay sees a group it believes it already applied and skips the write - the same failure shape as
              // the parallel-apply P0, one domain over.
              SwallowedFailures.run(
                "worker.bootstrap-target.clear-previous-pg-ledger",
                "the previous owner's group receipts survive the takeover and can make the next replay skip data"
              )(throw error)(org.slf4j.LoggerFactory.getLogger(getClass))
          }
          update(
            c,
            "UPDATE pekko_bootstrap_targets SET bootstrap_id=?, table_name=?, schema_id=? WHERE target_key=?",
            id,
            table,
            codec.schemaId,
            targetKey)
        case Some(r) =>
          val adopted = adoptClaim(c, r("bootstrap_id"))
          if (!adopted || r("bootstrap_id") == id) {
            require(
              r("bootstrap_id") == id && r("table_name") == table && matchesAcceptedSchema(r("schema_id")),
              "target already belongs to another initialization")
          }
      }
    }
  }

  private def claimMySql(): Unit = {
    connection { c =>
      // Create the target table before inspecting it.
      //
      // `claimMySql` requires the target to exist, be InnoDB and be empty - the last part deliberately, so a claim
      // can never overwrite an initialization that produced data. But "must exist" quietly assumed somebody had
      // created it beforehand: on the co-located deployment the mirror tables were simply there, and on a freshly
      // provisioned *target* instance the very first table failed with `bootstrap target table not found` (which was
      // only legible at all after `HaltDiagnosis` stopped discarding the message).
      //
      // `CREATE TABLE IF NOT EXISTS` is idempotent, so this changes nothing when the table is pre-created, and
      // `targetRowCount` still refuses a populated target immediately below.
      if (targetRowCount(c).isEmpty) {
        CdcTargetTableProvisioner.ensureTargetTable(c, table, CdcTableSchema.parse(codec.schema), dialect, activeProjOpt)
        log.info("bootstrap created missing target table table={} dialect={}", table, dialect)
      }
      Vector(
        "CREATE TABLE IF NOT EXISTS pekko_bootstrap_targets(target_key CHAR(64) PRIMARY KEY,bootstrap_id VARCHAR(128) NOT NULL,table_name VARCHAR(128) NOT NULL,schema_id CHAR(64) NOT NULL)",
        "CREATE TABLE IF NOT EXISTS pekko_bootstrap_receipts(bootstrap_id VARCHAR(128),operation_id VARCHAR(160),payload LONGTEXT NOT NULL,digest CHAR(64) NOT NULL,PRIMARY KEY(bootstrap_id,operation_id))"
      ).foreach(q => update(c, q + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin"))
      require(
        query(
          c,
          "SELECT COUNT(*) AS n FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('pekko_bootstrap_targets','pekko_bootstrap_receipts') AND engine='InnoDB'")
          .head("n") == "2",
        "bootstrap target receipts require InnoDB")
      val targetEngine = query(
        c,
        "SELECT engine FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?",
        table).headOption
        .map(_("engine"))
        .getOrElse(throw new IllegalArgumentException("bootstrap target table not found: " + table))
      require(targetEngine == "InnoDB", "bootstrap target requires InnoDB")
      val indexes = c.getMetaData.getIndexInfo(c.getCatalog, null, table, true, false)
      val ukByIdx = scala.collection.mutable.LinkedHashMap.empty[String, scala.collection.mutable.ArrayBuffer[(Int, String)]]
      try {
        while (indexes.next()) {
          val idxName = Option(indexes.getString("INDEX_NAME")).getOrElse("")
          val colName = Option(indexes.getString("COLUMN_NAME")).getOrElse("")
          if (idxName.nonEmpty && !idxName.equalsIgnoreCase("PRIMARY") && colName.nonEmpty) {
            ukByIdx.getOrElseUpdate(idxName, scala.collection.mutable.ArrayBuffer.empty) +=
              (indexes.getInt("ORDINAL_POSITION") -> colName)
          }
        }
      } finally indexes.close()
      detectedSecondaryUks = ukByIdx.valuesIterator.map(_.sortBy(_._1).map(_._2).toVector).toVector
      require(
        query(
          c,
          "SELECT COUNT(*) AS n FROM information_schema.triggers WHERE event_object_schema=DATABASE() AND event_object_table=?",
          table).head("n") == "0",
        "bootstrap v1 forbids target business triggers")
      val keys = c.getMetaData.getImportedKeys(c.getCatalog, null, table)
      try require(!keys.next(), "bootstrap v1 forbids target foreign keys")
      finally keys.close()
      val rs           = c.getMetaData.getPrimaryKeys(c.getCatalog, null, table)
      val pkSeqAndName = Vector.newBuilder[(Int, String)]
      try { while (rs.next()) pkSeqAndName += (rs.getInt("KEY_SEQ") -> rs.getString("COLUMN_NAME")) }
      finally rs.close()
      val orderedTargetPks = pkSeqAndName.result().sortBy(_._1).map(_._2)
      require(orderedTargetPks == targetCodec.primaryKeyColumns, "bootstrap target key mismatch")
      val metadata = c.getMetaData.getColumns(c.getCatalog, null, table, null)
      val cols     = Vector.newBuilder[(String, Int)]
      try {
        while (metadata.next())
          if (metadata.getString("TABLE_NAME") == table)
            cols += metadata.getString("COLUMN_NAME") -> metadata.getInt("DATA_TYPE")
      } finally metadata.close()
      val expected = targetCodec.schema.parseJson.asJsObject.fields("columns").asInstanceOf[JsArray].elements.map { x =>
        val f = x.asJsObject.fields
        (
          f("name").asInstanceOf[JsString].value,
          f("jdbcType").asInstanceOf[JsNumber].value.toInt,
          f.get("typeName").collect { case JsString(v) => v }.getOrElse(""))
      }
      require(
        BootstrapSchemaCompatibility.columnsCompatible(expected, cols.result()),
        "bootstrap target columns differ from source")
      if (activeProjOpt.isEmpty) {
        codec.validateTable(c, table)
      }
    }
    transaction { c =>
      val inserted = update(
        c,
        "INSERT IGNORE INTO pekko_bootstrap_targets VALUES(?,?,?,?)",
        targetKey,
        id,
        table,
        codec.schemaId) == 1
      val r = query(c, "SELECT * FROM pekko_bootstrap_targets WHERE target_key=? FOR UPDATE", targetKey).head
      if (!inserted && replacesBootstrapIdOpt.contains(r("bootstrap_id")) && r("bootstrap_id") != id) {
        val prevId = r("bootstrap_id")
        update(c, s"DELETE FROM `$table`")
        update(c, "DELETE FROM pekko_bootstrap_receipts WHERE bootstrap_id=?", prevId)
        update(
          c,
          "UPDATE pekko_bootstrap_targets SET bootstrap_id=?, table_name=?, schema_id=? WHERE target_key=?",
          id,
          table,
          codec.schemaId,
          targetKey)
      } else {
        val adopted = adoptClaim(c, r("bootstrap_id"))
        if (!adopted || r("bootstrap_id") == id) {
          require(
            r("bootstrap_id") == id && r("table_name") == table && matchesAcceptedSchema(r("schema_id")),
            "target already belongs to another initialization")
          if (inserted)
            require(adopted, "bootstrap requires an initially empty target")
        }
      }
    }
  }

  private def payload(window: String, index: Int, manifest: String, rows: Vector[JsObject]): String = canonical(
    JsObject(
      "version"  -> JsNumber(1),
      "schema"   -> JsString(codec.schemaId),
      "table"    -> JsString(table),
      "window"   -> JsString(window),
      "page"     -> JsNumber(index),
      "manifest" -> JsString(hash(manifest)),
      "rows"     -> JsArray(rows)))

  private def receipt(c: Connection, operation: String, proof: String)(effect: => Unit): Boolean = {
    query(
      c,
      "SELECT bootstrap_id,table_name,schema_id FROM pekko_bootstrap_targets WHERE target_key=? FOR UPDATE",
      targetKey).headOption match {
      case Some(r) =>
        require(
          r("bootstrap_id") == id && r("table_name") == table && matchesAcceptedSchema(r("schema_id")),
          "target claim lost or identity changed")
      case None => throw new IllegalArgumentException("target not claimed")
    }
    query(
      c,
      "SELECT payload,digest FROM pekko_bootstrap_receipts WHERE bootstrap_id=? AND operation_id=?",
      id,
      operation).headOption match {
      case Some(r) =>
        require(r("payload") == proof && r("digest") == hash(proof), "bootstrap target receipt conflict")
        false
      case None =>
        effect
        update(c, "INSERT INTO pekko_bootstrap_receipts VALUES(?,?,?,?)", id, operation, proof, hash(proof))
        true
    }
  }

  private def buildBatchUpsertSql(c: Connection): String =
    if (isPostgres) {
      val colNames = targetCodec.columns.map(_._1)
      val isH2     = Option(c.getMetaData.getDatabaseProductName).exists(_.equalsIgnoreCase("H2"))
      if (isH2) PostgresSinkApplyEngine.buildH2MergeSql(table, colNames, targetCodec.primaryKeyColumns)
      else PostgresSinkApplyEngine.buildOnConflictUpsertSql(table, colNames, targetCodec.primaryKeyColumns)
    } else {
      val names = targetCodec.columns.map(x => s"`${x._1}`")
      s"INSERT INTO `$table` (${names.mkString(",")}) VALUES (${names
          .map(_ => "?")
          .mkString(",")}) ON DUPLICATE KEY UPDATE ${names.map(n => s"$n=VALUES($n)").mkString(",")}"
    }

  def applyPage(window: String, index: Int, manifest: String, rows: Vector[JsObject]): Boolean = transaction { c =>
    receipt(c, window + ":" + index, payload(window, index, manifest, rows)) {
      val projectedRows = rewriteSnapshotRows(rows)
      val sql           = buildBatchUpsertSql(c)
      val q             = c.prepareStatement(sql)
      q.setQueryTimeout(30)
      try {
        projectedRows.foreach { row => targetCodec.bind(q, row); q.addBatch() }
        if (projectedRows.nonEmpty) q.executeBatch()
      } finally q.close()
    }
  }

  /**
   * Lock-free direct JDBC batch upsert for parallel fast-snapshot chunks.
   * Ownership is verified at `claim()` and `activate()`; disjoint PK ranges write without
   * contending on the single `pekko_bootstrap_targets` row lock or writing per-page JSON receipts.
   */
  def applyPageDirect(rows: Vector[JsObject]): Unit = if (rows.nonEmpty) transaction { c =>
    val projectedRows = rewriteSnapshotRows(rows)
    val sql           = buildBatchUpsertSql(c)
    val q             = c.prepareStatement(sql)
    q.setQueryTimeout(30)
    try {
      projectedRows.foreach { row => targetCodec.bind(q, row); q.addBatch() }
      q.executeBatch()
      ()
    } finally q.close()
  }

  /**
   * Reuses a single JDBC transaction & PreparedStatement across all pages of one parallel snapshot chunk,
   * reducing target commits from N pages to 1 commit per chunk.
   */
  def withDirectWriter[A](f: (Vector[JsObject] => Unit) => A): A = transaction { c =>
    val sql = buildBatchUpsertSql(c)
    val q   = c.prepareStatement(sql)
    q.setQueryTimeout(60)
    try {
      f { rows =>
        if (rows.nonEmpty) {
          val projectedRows = rewriteSnapshotRows(rows)
          projectedRows.foreach { row => targetCodec.bind(q, row); q.addBatch() }
          q.executeBatch()
          ()
        }
      }
    } finally q.close()
  }

  /** Reset an exclusively claimed target before rebuilding a pre-F baseline. */
  def resetForRescan(epoch: Int): Unit = transaction { c =>
    val proof = canonical(
      JsObject(
        "version"   -> JsNumber(1),
        "bootstrap" -> JsString(id),
        "table"     -> JsString(table),
        "epoch"     -> JsNumber(epoch)))
    val delSql = if (isPostgres) s"""DELETE FROM "$table"""" else s"DELETE FROM `$table`"
    receipt(c, "RESET:" + epoch, proof) { update(c, delSql) }
    ()
  }

  def verifyPage(window: String, index: Int, manifest: String, rows: Vector[JsObject]): Unit = connection { c =>
    val expected = payload(window, index, manifest, rows)
    val r = query(
      c,
      "SELECT payload,digest FROM pekko_bootstrap_receipts WHERE bootstrap_id=? AND operation_id=?",
      id,
      window + ":" + index).head
    require(r("payload") == expected && r("digest") == hash(expected), "bootstrap target proof missing/corrupted")
  }

  def activate(proof: String): Unit = transaction(c => { receipt(c, "ACTIVATE", proof)(()); () })

  def activation: Option[String] = connection(c =>
    query(
      c,
      "SELECT payload,digest FROM pekko_bootstrap_receipts WHERE bootstrap_id=? AND operation_id='ACTIVATE'",
      id).headOption.map { r =>
      require(hash(r("payload")) == r("digest"))
      r("payload")
    })

  def verifyGroup(group: String, identity: String): Unit = connection { c =>
    val g   = group.parseJson.asJsObject
    val gid = g.fields("groupId").asInstanceOf[JsString].value
    val r   = query(c, "SELECT evidence FROM pekko_sync_cdc_group_ledger WHERE group_id=?", gid).head
    val expected = MySQLCdcApplyEngine.groupEvidenceCanonical(
      canonical(g),
      canonical(identity.parseJson),
      JsString(table).compactPrint)
    require(
      GroupLedgerStore.evidenceMatches(r("evidence"), expected),
      "replay target group proof missing/conflicting")
  }

  def evidence: JsArray = connection(c =>
    JsArray(query(c, "SELECT * FROM pekko_bootstrap_receipts WHERE bootstrap_id=? ORDER BY operation_id", id).map(r =>
      JsObject(r.map { case (k, v) => k -> JsString(v) }))))
}
