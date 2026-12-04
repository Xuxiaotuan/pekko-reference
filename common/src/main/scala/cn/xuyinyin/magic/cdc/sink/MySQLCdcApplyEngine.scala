package cn.xuyinyin.magic.cdc.sink

import cn.xuyinyin.magic.cdc.model.{AlreadyCommitted, BatchCheckpoint, BatchCommitResult, Committed, SnapshotBoundary, SourceBatch}
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}
import cn.xuyinyin.magic.cdc.model.{MySQLCdcEnvelope, MySQLCdcGroup, MySQLCdcGroupProtocol}
import cn.xuyinyin.magic.cdc.model.CdcOperation
import org.apache.pekko.Done
import spray.json._

import java.math.RoundingMode
import java.sql.{Connection, DatabaseMetaData, PreparedStatement, ResultSet, SQLException, Timestamp, Types}
import java.time.{Instant, LocalDate, LocalDateTime, LocalTime, OffsetDateTime, OffsetTime}
import java.util.{Calendar, Locale, TimeZone}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * Idempotent MySQL CDC target apply engine (the `T` evidence layer in `T / J / D`).
 *
 * Core exact-once / idempotent replay protocol:
 *   - Executes business DML (`INSERT` / `UPDATE` / `DELETE`) and inserts the deterministic group identity `I_g`
 *     into `pekko_sync_cdc_group_ledger` inside ONE atomic MySQL local transaction (no fragile 2PC/XA).
 *   - On replay after a crash between `T` and `J`, three outcomes are distinguished:
 *       1. Ledger hit with matching `payload_digest` -> rollback and return `AlreadyCommitted` (zero duplicate DML).
 *       2. Ledger hit with mismatched `payload_digest` -> fail-closed with `ProtocolConflict`.
 *       3. Ledger miss -> apply ordered row events, insert ledger row, and commit atomically.
 *   - Preserves exact source transaction event order (never collapses multi-row PK updates into an unordered Map).
 */
class MySQLCdcApplyEngine {
  import MySQLCdcApplyEngine._

  protected[sink] def openConnection(config: MySQLCdcApplyConfig): Connection =
    java.sql.DriverManager.getConnection(
      MySQLCdcApplyEngine.jdbcUrl(config),
      config.username,
      config.password
    )

  protected[sink] def beforeLedgerClaim(batchId: String): Unit = ()

  /** Invoked inside the target transaction before any group or row is written. */
  protected[magic] def beforeTargetWrite(connection: Connection, config: MySQLCdcApplyConfig, workflowId: String, batch: SourceBatch): Unit = ()

  protected[sink] def targetTypeName(rows: ResultSet): String = requiredMetadata(rows, "TYPE_NAME")

  private[magic] def validateReadyConfigured(
      config: MySQLCdcApplyConfig,
      onLog: String => Unit
    )(implicit blockingEc: ExecutionContext): Future[Done] = {
    Future {
      var connection: Connection = null
      try {
        connection = openConnection(config)
        resolveTarget(connection, config)
        validateLedger(connection)
        safeLog(onLog, s"MySQL CDC apply target ready database=${config.database} table=${config.table}")
        Done
      } catch {
        case error: IllegalStateException => throw error
        case NonFatal(error)              => throw new IllegalStateException("MySQL CDC apply readiness validation failed", error)
      } finally close(connection)
    }(blockingEc)
  }

  private[magic] def validateSourceBoundaryConfigured(
      config: MySQLCdcApplyConfig,
      boundary: SnapshotBoundary,
      onLog: String => Unit
    )(implicit blockingEc: ExecutionContext): Future[Done] = {
    val identity = parseBoundary(boundary)
    Future {
      var connection: Connection = null
      val cacheKey = s"${config.host}:${config.port}/${config.database}/${config.table}/${identity.schemaFingerprint}"
      try {
        connection = openConnection(config)
        val target = resolveTargetCached(connection, config, cacheKey)
        validateCompatibility(identity, target)
        if (identity.groupProtocol.nonEmpty) validateGroupLedger(connection, target.name)
        safeLog(onLog, s"MySQL CDC apply source boundary validated database=${identity.database} table=${identity.table}")
        Done
      } catch {
        case error: IllegalStateException => throw error
        case NonFatal(error)              => throw new IllegalStateException("MySQL CDC source boundary validation failed", error)
      } finally close(connection)
    }(blockingEc)
  }

  private[magic] def commitBatchConfigured(
      config: MySQLCdcApplyConfig,
      workflowId: String,
      executionId: String,
      batch: SourceBatch,
      transformedRows: Vector[String],
      onLog: String => Unit,
      closeTracker: Option[ConnectionCloseTracker] = None
    )(implicit blockingEc: ExecutionContext): Future[BatchCommitResult] = {
    Future {
      if (transformedRows.size != batch.rows.size) {
        throw new IllegalStateException("CDC transformed row count does not match source row count")
      }
      val identity = parseBatchIdentity(batch)
      val groups = identity.groupProtocol.map { protocol =>
        require(transformedRows == batch.rows, "CDC group transformations are not supported")
        transformedRows.map(MySQLCdcGroup.parse(_, protocol))
      }
      val envelopes              = groups.map(_.flatMap(_.members.map(_._2))).getOrElse(transformedRows.map(parseEnvelope))
      var connection: Connection = null
      val cacheKey = s"${config.host}:${config.port}/${config.database}/${config.table}/${identity.schemaFingerprint}"
      try {
        connection = openTracked(config, closeTracker)
        val target = resolveTargetCached(connection, config, cacheKey)
        validateCompatibility(identity, target)
        // Validate every event before any ledger claim, including replayed groups.
        val plannedGroups = groups.map(_.map(group => group -> group.members.map { case (_, envelope) => plan(envelope, identity, target) }))
        val planned       = if (groups.isEmpty) envelopes.map(envelope => plan(envelope, identity, target)) else Vector.empty
        val checkpoint = BatchCheckpoint(
          batch.sourceNodeId,
          batch.partitionId,
          batch.batchSequence,
          batch.batchId,
          batch.cursor,
          envelopes.size.toLong,
          envelopes.size.toLong
        )
        val expected = LedgerRecord(batch.batchId, workflowId, executionId, checkpoint)
        connection.setAutoCommit(false)
        beforeTargetWrite(connection, config, workflowId, batch)
        val result = if (groups.nonEmpty) {
          validateGroupLedgerCached(connection, target.name, cacheKey)
          val plannedList       = plannedGroups.get
          val canonicalIdentity = MySQLCdcGroup.canonical(batch.cursor.upperBound.parseJson)
          val quotedTargetTable = JsString(target.name).compactPrint
          val expectedByGroup: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])] = plannedList.map { case (group, events) =>
            val evidence = groupEvidenceCanonical(group.canonicalJson, canonicalIdentity, quotedTargetTable)
            (group, evidence, events)
          }
          val existingMap = fetchExistingGroupLedger(connection, expectedByGroup.map(_._1.groupId))
          val newGroups = Vector.newBuilder[(MySQLCdcGroup, String, Vector[PlannedEvent])]
          expectedByGroup.foreach { case item @ (group, evidence, _) =>
            existingMap.get(group.groupId) match {
              case Some(value) =>
                if (value != evidence)
                  throw new CdcExecutionException(
                    ExecutionFailure(ExecutionFailure.ProtocolConflict, "group-evidence", Some(batch.batchId)),
                    new IllegalStateException(s"conflicting CDC group evidence: ${group.groupId}"))
              case None =>
                newGroups += item
            }
          }
          val toApply = newGroups.result()
          val appliedGroups =
            if (toApply.isEmpty) {
              try connection.commit()
              catch {
                case NonFatal(error) =>
                  throw new CdcExecutionException(ExecutionFailure(ExecutionFailure.CommitUnknown, "target-commit", Some(batch.batchId)), error)
              }
              0
            } else if (config.applyParallelism > 1 && toApply.size >= 16 && toApply.forall(_._3.size == 1)) {
              // Opt 4: PK-hash bucketed parallel batch write.
              // Every bucket owns strictly disjoint primary keys and disjoint group_ids,
              // preserving exact same-PK causal order while parallelizing JDBC executeBatch().
              connection.commit()
              val buckets = partitionByPrimaryKeyHash(toApply, target, config.applyParallelism)
              val bucketFutures = buckets.map { bucket =>
                Future {
                  var bucketConn: Connection = null
                  try {
                    bucketConn = openTracked(config, closeTracker)
                    bucketConn.setAutoCommit(false)
                    using(new JdbcStatementScope(bucketConn)) { statements =>
                      insertGroupLedgerBatch(statements, bucket)
                      applyEventsBatched(statements, target, bucket.flatMap(_._3))
                    }
                    bucketConn.commit()
                    bucket.size
                  } catch {
                    case NonFatal(err) =>
                      rollback(bucketConn)
                      throw err
                  } finally closeTracked(bucketConn, closeTracker)
                }(blockingEc)
              }
              try scala.concurrent.Await.result(Future.sequence(bucketFutures), scala.concurrent.duration.Duration(60, "seconds")).sum
              catch {
                case NonFatal(error) =>
                  throw new CdcExecutionException(ExecutionFailure(ExecutionFailure.CommitUnknown, "target-parallel-commit", Some(batch.batchId)), error)
              }
            } else {
              // Opt 1: Single-transaction JDBC batch ledger insert + batched DML executeBatch().
              using(new JdbcStatementScope(connection)) { statements =>
                insertGroupLedgerBatch(statements, toApply)
                applyEventsBatched(statements, target, toApply.flatMap(_._3))
              } // All statements close before COMMIT; a close failure still rolls this transaction back.
              try connection.commit()
              catch {
                case NonFatal(error) =>
                  throw new CdcExecutionException(ExecutionFailure(ExecutionFailure.CommitUnknown, "target-commit", Some(batch.batchId)), error)
              }
              toApply.size
            }
          safeLog(
            onLog,
            s"CDC complete groups covered batchId=${batch.batchId} newGroups=$appliedGroups replayedGroups=${groups.get.size - appliedGroups}")
          maybeTrimGroupLedger(config, closeTracker)
          if (appliedGroups > 0) Committed(checkpoint) else AlreadyCommitted(checkpoint)
        } else
          findLedger(connection, batch.batchId) match {
            case Some(existing) =>
              connection.rollback()
              if (existing == expected) AlreadyCommitted(existing.checkpoint)
              else throw conflictingLedger(batch.batchId)
            case None =>
              beforeLedgerClaim(batch.batchId)
              val duplicate =
                try {
                  insertLedger(connection, expected)
                  None
                } catch {
                  case sql: SQLException if isDuplicateKey(sql) =>
                    connection.rollback()
                    Some(sql)
                }
              duplicate match {
                case Some(sql) =>
                  findLedger(connection, expected.batchId) match {
                    case Some(existing) if existing == expected => AlreadyCommitted(existing.checkpoint)
                    case Some(_)                                => throw conflictingLedger(expected.batchId)
                    case None                                   => throw new IllegalStateException("MySQL CDC ledger claim failed", sql)
                  }
                case None =>
                  using(new JdbcStatementScope(connection)) { statements =>
                    applyEventsBatched(statements, target, planned)
                  }
                  connection.commit()
                  Committed(checkpoint)
              }
          }
        safeLog(onLog, s"MySQL CDC delivery covered batchId=${batch.batchId} events=${envelopes.size}")
        result
      } catch {
        case error: IllegalStateException =>
          invalidateMetadataCache(cacheKey)
          rollback(connection)
          throw error
        case NonFatal(error) =>
          invalidateMetadataCache(cacheKey)
          rollback(connection)
          throw new IllegalStateException("MySQL CDC batch apply failed", error)
      } finally closeTracked(connection, closeTracker)
    }(blockingEc)
  }

  /**
   * Phase 2 Architecture Optimization: Sliding-window automatic trimming for `pekko_sync_cdc_group_ledger`.
   * Bounds ledger size to O(active retention window) instead of growing unboundedly with historical CDC rows.
   */
  private def maybeTrimGroupLedger(config: MySQLCdcApplyConfig, closeTracker: Option[ConnectionCloseTracker]): Unit = {
    if (config.ledgerRetentionMinutes <= 0) return
    val dbKey = s"${config.host}:${config.port}/${config.database}"
    val now   = System.currentTimeMillis()
    val prev  = lastLedgerTrimAt.get(dbKey)
    if (prev != null && (now - prev.longValue()) < LedgerTrimIntervalMs) return
    lastLedgerTrimAt.put(dbKey, java.lang.Long.valueOf(now))
    var trimConn: Connection = null
    try {
      trimConn = openTracked(config, closeTracker)
      trimConn.setAutoCommit(true)
      if (!ledgerIndexReady.contains(dbKey)) {
        try {
          using(trimConn.prepareStatement(
            "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='pekko_sync_cdc_group_ledger' AND index_name='idx_group_ledger_committed_at'")) { q =>
            val hasIdx = using(q.executeQuery())(rs => rs.next() && rs.getInt(1) > 0)
            if (!hasIdx) {
              using(trimConn.createStatement()) { s =>
                s.execute("ALTER TABLE pekko_sync_cdc_group_ledger ADD INDEX idx_group_ledger_committed_at (committed_at), ALGORITHM=INPLACE, LOCK=NONE")
              }
            }
          }
          ledgerIndexReady.add(dbKey)
        } catch {
          case NonFatal(_) => ledgerIndexReady.add(dbKey)
        }
      }
      using(trimConn.prepareStatement(
        "DELETE FROM pekko_sync_cdc_group_ledger WHERE committed_at < (UTC_TIMESTAMP(6) - INTERVAL ? MINUTE) LIMIT 5000")) { del =>
        del.setInt(1, config.ledgerRetentionMinutes)
        del.executeUpdate()
      }
    } catch {
      case NonFatal(_) => ()
    } finally closeTracked(trimConn, closeTracker)
  }

  private def openTracked(config: MySQLCdcApplyConfig, tracker: Option[ConnectionCloseTracker]): Connection = {
    val c = openConnection(config)
    tracker.foreach(_.openCount.incrementAndGet())
    c
  }

  private def closeTracked(connection: Connection, tracker: Option[ConnectionCloseTracker]): Unit =
    if (connection != null) {
      try {
        connection.close()
        tracker.foreach(_.closeCount.incrementAndGet())
      } catch {
        case NonFatal(err) =>
          tracker.foreach(_.closeError.compareAndSet(null, err))
      }
    }

  private def invalidateMetadataCache(key: String): Unit = {
    targetCache.remove(key)
    groupLedgerCache.remove(key)
    ()
  }

  private def resolveTargetCached(connection: Connection, config: MySQLCdcApplyConfig, key: String): TargetTable = {
    val now    = System.currentTimeMillis()
    val cached = targetCache.get(key)
    if (cached != null && (now - cached._1) < MetadataCacheTtlMs) cached._2
    else {
      val resolved = resolveTarget(connection, config)
      targetCache.put(key, (now, resolved))
      resolved
    }
  }

  private def validateGroupLedgerCached(connection: Connection, targetTable: String, key: String): Unit = {
    val now    = System.currentTimeMillis()
    val cached = groupLedgerCache.get(key)
    if (cached != null && (now - cached.longValue()) < MetadataCacheTtlMs) ()
    else {
      validateGroupLedger(connection, targetTable)
      groupLedgerCache.put(key, java.lang.Long.valueOf(now))
      ()
    }
  }

  private def resolveTarget(connection: Connection, config: MySQLCdcApplyConfig): TargetTable = {
    val metadata  = connection.getMetaData
    val catalog   = Option(connection.getCatalog).filter(_.nonEmpty).getOrElse(config.database)
    val schema    = Option(connection.getSchema).filter(_.nonEmpty)
    val tableName = metadataIdentifier(metadata, config.table)
    val columns = using(metadata.getColumns(catalog, schema.orNull, escapePattern(metadata, tableName), null)) { rows =>
      val builder = Vector.newBuilder[TargetColumn]
      while (rows.next()) {
        if (matches(rows, catalog, schema, tableName)) {
          builder += TargetColumn(
            name = requiredMetadata(rows, "COLUMN_NAME"),
            jdbcType = rows.getInt("DATA_TYPE"),
            typeName = targetTypeName(rows),
            nullable = rows.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls,
            defaultValue = Option(rows.getString("COLUMN_DEF")),
            ordinal = rows.getInt("ORDINAL_POSITION"),
            size = rows.getInt("COLUMN_SIZE"),
            scale = rows.getInt("DECIMAL_DIGITS")
          )
        }
      }
      builder.result().sortBy(_.ordinal)
    }
    if (columns.isEmpty) throw new IllegalStateException("MySQL CDC target table metadata was not found")
    if (columns.map(_.lowerName).distinct.size != columns.size || columns.exists(_.ordinal <= 0)) {
      throw new IllegalStateException("MySQL CDC target column metadata is ambiguous or unordered")
    }
    columns.foreach { column =>
      requireIdentifier(column.name, "target column")
      if (!supportedTarget(column)) {
        throw new IllegalStateException(s"unsupported target column type ${column.name}: ${column.typeName}")
      }
    }
    val primaryKeys = using(metadata.getPrimaryKeys(catalog, schema.orNull, tableName)) { rows =>
      val builder = Vector.newBuilder[(Int, String)]
      while (rows.next()) {
        if (matches(rows, catalog, schema, tableName)) {
          builder += rows.getInt("KEY_SEQ") -> requiredMetadata(rows, "COLUMN_NAME")
        }
      }
      builder.result().sortBy(_._1).map(_._2)
    }
    if (primaryKeys.isEmpty) {
      throw new IllegalStateException("MySQL CDC apply target requires at least one primary key")
    }
    val resolvedPrimaryKeys = primaryKeys.map { pkName =>
      columns
        .find(_.name.equalsIgnoreCase(pkName))
        .getOrElse(throw new IllegalStateException(s"MySQL CDC target primary key metadata is missing for $pkName"))
    }
    val quote = Option(metadata.getIdentifierQuoteString)
      .map(_.trim)
      .filter(_.nonEmpty)
      .getOrElse(
        throw new IllegalStateException("JDBC target does not support quoted identifiers")
      )
    TargetTable(tableName, columns, resolvedPrimaryKeys, quote)
  }

  private def validateCompatibility(identity: StreamIdentity, target: TargetTable): Unit = {
    if (target.primaryKeys.size != identity.primaryKeys.size ||
      target.primaryKeys.zip(identity.primaryKeys).exists { case (tPk, sPk) => !tPk.name.equalsIgnoreCase(sPk) }) {
      throw new IllegalStateException(
        s"source primary keys (${identity.primaryKeys.mkString(",")}) do not match target primary keys (${target.primaryKeys.map(_.name).mkString(",")})"
      )
    }
    val sourceNames = identity.columns.map(_.lowerName).toSet
    identity.columns.foreach { source =>
      val targetColumn = target.byLowerName.getOrElse(
        source.lowerName, {
          throw new IllegalStateException(s"target is missing source column ${source.name}")
        })
      if (!compatibleType(source, targetColumn)) {
        throw new IllegalStateException(
          s"source type ${source.typeName} (${source.jdbcType}) for ${source.name} cannot be applied losslessly " +
            s"to target type ${targetColumn.typeName} (${targetColumn.jdbcType})"
        )
      }
    }
    target.columns
      .find(column => !sourceNames.contains(column.lowerName) && !column.nullable && column.defaultValue.isEmpty)
      .foreach(column =>
        throw new IllegalStateException(
          s"required extra target column ${column.name} has no default"
        ))
  }

  private def plan(envelope: MySQLCdcEnvelope, identity: StreamIdentity, target: TargetTable): PlannedEvent = {
    if (envelope.version != 1) throw new IllegalStateException("unsupported CDC envelope version")
    if (envelope.source.connectorId != identity.connectorId ||
      envelope.source.database != identity.database || envelope.source.table != identity.table) {
      throw new IllegalStateException("CDC envelope source does not match batch stream identity")
    }
    val keyValues = identity.primaryKeys.map(pk => pk -> exactField(envelope.key, pk, "key"))
    val boundKeys = target.primaryKeys.zip(keyValues).map { case (tCol, (_, kv)) => bindValue(tCol, kv) }
    def checkedImage(image: JsObject, path: String): Vector[(TargetColumn, BoundValue)] = {
      val expected = identity.columns.map(_.lowerName).toSet
      val actual   = image.fields.keys.map(_.toLowerCase(Locale.ROOT)).toSet
      if (actual != expected) {
        throw new IllegalStateException(s"CDC $path image is not a complete source row")
      }
      identity.columns.map { source =>
        val column = target.byLowerName(source.lowerName)
        column -> bindValue(column, exactField(image, source.name, path))
      }
    }
    def requireSameKey(image: JsObject, path: String): Unit = {
      keyValues.foreach { case (pk, kv) =>
        if (exactField(image, pk, path) != kv) {
          throw new IllegalStateException(s"CDC $path primary key $pk does not match event key")
        }
      }
    }
    envelope.op match {
      case CdcOperation.Read | CdcOperation.Create =>
        val after = envelope.after.getOrElse(throw new IllegalStateException("CDC upsert requires after image"))
        requireSameKey(after, "after")
        Upsert(checkedImage(after, "after"))
      case CdcOperation.Update =>
        val before = envelope.before.getOrElse(throw new IllegalStateException("CDC update requires before image"))
        val after  = envelope.after.getOrElse(throw new IllegalStateException("CDC update requires after image"))
        requireSameKey(before, "before")
        requireSameKey(after, "after")
        Upsert(checkedImage(after, "after"))
      case CdcOperation.Delete =>
        val before = envelope.before.getOrElse(throw new IllegalStateException("CDC delete requires before image"))
        requireSameKey(before, "before")
        Delete(boundKeys)
    }
  }

  private def fetchExistingGroupLedger(connection: Connection, groupIds: Vector[String]): Map[String, String] = {
    if (groupIds.isEmpty) return Map.empty
    val result = Map.newBuilder[String, String]
    groupIds.distinct.grouped(500).foreach { chunk =>
      val placeholders = chunk.map(_ => "?").mkString(",")
      val sql          = s"SELECT group_id, evidence FROM pekko_sync_cdc_group_ledger WHERE group_id IN ($placeholders) FOR UPDATE"
      using(connection.prepareStatement(sql)) { stmt =>
        chunk.zipWithIndex.foreach { case (gid, idx) => stmt.setString(idx + 1, gid) }
        using(stmt.executeQuery()) { rows =>
          while (rows.next()) result += (rows.getString(1) -> rows.getString(2))
        }
      }
    }
    result.result()
  }

  private def insertGroupLedgerBatch(
      statements: JdbcStatementScope,
      entries: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])]): Unit = {
    if (entries.isEmpty) return
    val insert = statements.prepare("INSERT INTO pekko_sync_cdc_group_ledger(group_id,evidence) VALUES (?,?)")
    entries.foreach { case (group, evidence, _) =>
      insert.setString(1, group.groupId)
      insert.setString(2, evidence)
      insert.addBatch()
    }
    insert.executeBatch()
    ()
  }

  private def partitionByPrimaryKeyHash(
      entries: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])],
      target: TargetTable,
      parallelism: Int): Vector[Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])]] = {
    val buckets = Array.fill(parallelism)(Vector.newBuilder[(MySQLCdcGroup, String, Vector[PlannedEvent])])
    entries.foreach { case item @ (_, _, events) =>
      val keyHash = events.headOption match {
        case Some(Upsert(values)) =>
          target.primaryKeys.foldLeft(1) { (acc, pkCol) =>
            31 * acc + values.find(_._1.name.equalsIgnoreCase(pkCol.name)).map(_._2.hashCode()).getOrElse(0)
          }
        case Some(Delete(keys)) => keys.hashCode()
        case None               => 0
      }
      val idx = Math.floorMod(keyHash, parallelism)
      buckets(idx) += item
    }
    buckets.iterator.map(_.result()).filter(_.nonEmpty).toVector
  }

  private def upsertSql(target: TargetTable, columns: Vector[TargetColumn]): String = {
    val pkLower = target.primaryKeys.map(_.lowerName).toSet
    val nonKey  = columns.filterNot(c => pkLower.contains(c.lowerName))
    val assignments =
      if (nonKey.nonEmpty) nonKey.map(column => s"${target.quoted(column.name)}=VALUES(${target.quoted(column.name)})")
      else Vector(s"${target.quoted(target.primaryKeys.head.name)}=VALUES(${target.quoted(target.primaryKeys.head.name)})")
    s"INSERT INTO ${target.quoted(target.name)} (${columns.map(c => target.quoted(c.name)).mkString(", ")}) " +
      s"VALUES (${Vector.fill(columns.size)("?").mkString(", ")}) ON DUPLICATE KEY UPDATE ${assignments.mkString(", ")}"
  }

  private def deleteSql(target: TargetTable): String =
    s"DELETE FROM ${target.quoted(target.name)} WHERE ${target.primaryKeys.map(pk => s"${target.quoted(pk.name)} = ?").mkString(" AND ")}"

  /**
   * Batches consecutive identical-SQL Upsert or Delete events via JDBC addBatch()/executeBatch()
   * while preserving exact causal order whenever Upsert and Delete interleave.
   */
  private def applyEventsBatched(statements: JdbcStatementScope, target: TargetTable, events: Vector[PlannedEvent]): Unit = {
    if (events.isEmpty) return
    var i = 0
    val n = events.size
    while (i < n) {
      events(i) match {
        case Upsert(firstCols) =>
          val sql       = upsertSql(target, firstCols.map(_._1))
          val statement = statements.prepare(sql)
          var j         = i
          var sameSql   = true
          while (j < n && sameSql && events(j).isInstanceOf[Upsert]) {
            val u    = events(j).asInstanceOf[Upsert]
            val uSql = if (j == i) sql else upsertSql(target, u.values.map(_._1))
            if (uSql != sql) {
              sameSql = false
            } else {
              u.values.zipWithIndex.foreach { case ((_, value), index) => set(statement, index + 1, value) }
              statement.addBatch()
              j += 1
            }
          }
          statement.executeBatch()
          i = j
        case Delete(_) =>
          val statement = statements.prepare(deleteSql(target))
          var j         = i
          while (j < n && events(j).isInstanceOf[Delete]) {
            val d = events(j).asInstanceOf[Delete]
            d.keys.zipWithIndex.foreach { case (kv, kIdx) => set(statement, kIdx + 1, kv) }
            statement.addBatch()
            j += 1
          }
          statement.executeBatch()
          i = j
      }
    }
  }

  private def bindValue(column: TargetColumn, value: JsValue): BoundValue = {
    if (value == JsNull) {
      if (!column.nullable) throw new IllegalStateException(s"target column ${column.name} does not allow null")
      NullValue(column.jdbcType)
    } else
      column.jdbcType match {
        case Types.BOOLEAN | Types.BIT =>
          value match {
            case JsBoolean(v) => ObjectValue(column.jdbcType, Boolean.box(v))
            case _            => conversion(column)
          }
        case Types.TINYINT | Types.SMALLINT | Types.INTEGER | Types.BIGINT if column.typeName.toUpperCase(Locale.ROOT).contains("UNSIGNED") =>
          val bd = value match {
            case JsNumber(number) if number.isWhole && number >= 0 => number.bigDecimal
            case JsString(text)                                    => parseDecimal(text, column)
            case _                                                 => conversion(column)
          }
          ObjectValue(Types.NUMERIC, bd)
        case Types.TINYINT =>
          val number = exactLong(value, column)
          if (number < Byte.MinValue || number > Byte.MaxValue) conversion(column)
          IntegralValue(column.jdbcType, number.toByte)
        case Types.SMALLINT =>
          val number = exactLong(value, column)
          if (number < Short.MinValue || number > Short.MaxValue) conversion(column)
          IntegralValue(column.jdbcType, number.toShort)
        case Types.INTEGER =>
          val number = exactLong(value, column)
          if (number < Int.MinValue || number > Int.MaxValue) conversion(column)
          IntegralValue(column.jdbcType, number.toInt)
        case Types.BIGINT => IntegralValue(column.jdbcType, exactLong(value, column))
        case Types.NUMERIC | Types.DECIMAL =>
          val decimal = value match {
            case JsString(text)   => parseDecimal(text, column)
            case JsNumber(number) => number.bigDecimal
            case _                => conversion(column)
          }
          val scaled =
            try decimal.setScale(column.scale, RoundingMode.UNNECESSARY)
            catch { case _: ArithmeticException => conversion(column) }
          if (column.size > 0 && scaled.precision() > column.size) conversion(column)
          ObjectValue(column.jdbcType, scaled)
        case Types.REAL =>
          val original  = jsonNumber(value, column)
          val converted = original.toFloat
          if (!java.lang.Float.isFinite(converted) || BigDecimal.decimal(converted) != original) conversion(column)
          ObjectValue(column.jdbcType, Float.box(converted))
        case Types.FLOAT | Types.DOUBLE =>
          val original  = jsonNumber(value, column)
          val converted = original.toDouble
          if (!java.lang.Double.isFinite(converted) || BigDecimal.decimal(converted) != original) conversion(column)
          ObjectValue(column.jdbcType, Double.box(converted))
        case Types.CHAR | Types.VARCHAR | Types.LONGVARCHAR | Types.NCHAR | Types.NVARCHAR | Types.LONGNVARCHAR =>
          val text = value match { case JsString(v) => v; case _ => conversion(column) }
          if (column.size > 0 && text.length > column.size) conversion(column)
          ObjectValue(column.jdbcType, text)
        case Types.DATE =>
          val text = string(value, column)
          ObjectValue(column.jdbcType, java.sql.Date.valueOf(parseDate(text, column)))
        case Types.TIME =>
          val text = string(value, column)
          val time = parseTime(text, column)
          requireFractionalPrecision(time.getNano, column)
          ObjectValue(column.jdbcType, time)
        case Types.TIME_WITH_TIMEZONE =>
          val text = string(value, column)
          val time = parseOffsetTime(text, column)
          requireFractionalPrecision(time.getNano, column)
          ObjectValue(column.jdbcType, time)
        case Types.TIMESTAMP =>
          val text = string(value, column)
          parseTimestamp(text, column)
        case Types.TIMESTAMP_WITH_TIMEZONE =>
          val text = string(value, column)
          ObjectValue(column.jdbcType, parseOffsetTimestamp(text, column))
        case Types.OTHER if column.typeName.equalsIgnoreCase("JSON") =>
          ObjectValue(column.jdbcType, string(value, column))
        case _ => throw new IllegalStateException(s"unsupported target column type ${column.name}: ${column.typeName}")
      }
  }

  private def exactLong(value: JsValue, column: TargetColumn): Long = value match {
    case JsNumber(number) if number.isWhole && number.isValidLong => number.toLong
    case _                                                        => conversion(column)
  }

  private def jsonNumber(value: JsValue, column: TargetColumn): BigDecimal = value match {
    case JsNumber(number) => number
    case _                => conversion(column)
  }

  private def parseDecimal(value: String, column: TargetColumn): java.math.BigDecimal =
    try new java.math.BigDecimal(value)
    catch { case _: NumberFormatException => conversion(column) }

  private def string(value: JsValue, column: TargetColumn): String = value match {
    case JsString(text) => text
    case _              => conversion(column)
  }

  private def parseDate(value: String, column: TargetColumn): LocalDate =
    try LocalDate.parse(value)
    catch { case NonFatal(_) => conversion(column) }

  private def parseTime(value: String, column: TargetColumn): LocalTime =
    try LocalTime.parse(value)
    catch { case NonFatal(_) => conversion(column) }

  private def parseOffsetTime(value: String, column: TargetColumn): OffsetTime =
    try OffsetTime.parse(value)
    catch { case NonFatal(_) => conversion(column) }

  private def parseTimestamp(value: String, column: TargetColumn): BoundValue = {
    try InstantValue(Instant.parse(value))
    catch {
      case NonFatal(_) =>
        // MySQL DATETIME is a local value. Timestamp.valueOf would apply the JVM
        // default zone before Connector/J writes it through the UTC session.
        try ObjectValue(column.jdbcType, LocalDateTime.parse(value))
        catch { case NonFatal(_) => conversion(column) }
    }
  }

  private def parseOffsetTimestamp(value: String, column: TargetColumn): OffsetDateTime =
    try OffsetDateTime.parse(value)
    catch { case NonFatal(_) => conversion(column) }

  private def requireFractionalPrecision(nanos: Int, column: TargetColumn): Unit = {
    if (column.scale < 0 || column.scale > 9) {
      throw new IllegalStateException(s"target column ${column.name} has unsupported fractional precision ${column.scale}")
    }
    val quantum = TenPowers(9 - column.scale)
    if (nanos % quantum != 0) conversion(column)
  }

  private def conversion(column: TargetColumn): Nothing =
    throw new IllegalStateException(s"CDC value cannot be converted losslessly for target column ${column.name}")

  private def set(statement: PreparedStatement, index: Int, value: BoundValue): Unit = value match {
    case NullValue(jdbcType)                     => statement.setNull(index, jdbcType)
    case IntegralValue(Types.TINYINT, v: Byte)   => statement.setByte(index, v)
    case IntegralValue(Types.SMALLINT, v: Short) => statement.setShort(index, v)
    case IntegralValue(Types.INTEGER, v: Int)    => statement.setInt(index, v)
    case IntegralValue(Types.BIGINT, v: Long)    => statement.setLong(index, v)
    case InstantValue(v)                         => statement.setTimestamp(index, Timestamp.from(v), Calendar.getInstance(UtcTimeZone))
    case ObjectValue(jdbcType, v)                => statement.setObject(index, v, jdbcType)
    case other                                   => statement.setObject(index, other.value, other.jdbcType)
  }

  private def validateGroupLedger(connection: Connection, targetTable: String): Unit = {
    require(connection.getMetaData.supportsTransactions(), "CDC group protocol requires transactional storage")
    val pk = using(connection.getMetaData.getPrimaryKeys(connection.getCatalog, connection.getSchema, "pekko_sync_cdc_group_ledger")) { rows =>
      val keys = Vector.newBuilder[(Int, String)]
      while (rows.next()) keys += rows.getInt("KEY_SEQ") -> rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT)
      keys.result().sortBy(_._1).map(_._2)
    }
    if (pk != Vector("group_id"))
      throw new CdcExecutionException(
        ExecutionFailure(ExecutionFailure.ProtocolConflict, "group-ledger"),
        new IllegalStateException("CDC group ledger requires group_id as its single PRIMARY KEY"))
    if (connection.getMetaData.getDatabaseProductName.equalsIgnoreCase("MySQL")) {
      Vector(targetTable, "pekko_sync_cdc_group_ledger").foreach { table =>
        using(connection.prepareStatement("SELECT ENGINE FROM information_schema.tables WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
          statement =>
            statement.setString(1, table)
            using(statement.executeQuery()) { rows =>
              if (!rows.next() || !"InnoDB".equalsIgnoreCase(rows.getString(1)))
                throw new IllegalStateException(s"CDC group protocol requires InnoDB for $table")
            }
        }
      }
    }
    using(
      connection.prepareStatement(
        "SELECT group_id,evidence,committed_at FROM pekko_sync_cdc_group_ledger WHERE 1 = 0"
      ))(_.executeQuery().close())
  }

  private def validateLedger(connection: Connection): Unit = using(
    connection.prepareStatement(
      s"SELECT batch_id, workflow_id, execution_id, source_node_id, partition_id, batch_sequence, " +
        s"cursor_kind, cursor_value, upper_bound, source_rows, target_rows, committed_at FROM $LedgerTable WHERE 1 = 0"
    ))(_.executeQuery().close())

  private def findLedger(connection: Connection, batchId: String): Option[LedgerRecord] = using(
    connection.prepareStatement(
      s"SELECT workflow_id, execution_id, source_node_id, partition_id, batch_sequence, cursor_kind, " +
        s"cursor_value, upper_bound, source_rows, target_rows FROM $LedgerTable WHERE batch_id = ?"
    )
  ) { statement =>
    statement.setString(1, batchId)
    using(statement.executeQuery()) { rows =>
      Option.when(rows.next()) {
        LedgerRecord(
          batchId,
          rows.getString("workflow_id"),
          rows.getString("execution_id"),
          BatchCheckpoint(
            rows.getString("source_node_id"),
            rows.getString("partition_id"),
            rows.getLong("batch_sequence"),
            batchId,
            cn.xuyinyin.magic.cdc.model.SourceCursor(
              rows.getString("cursor_kind"),
              rows.getString("cursor_value"),
              rows.getString("upper_bound")
            ),
            rows.getLong("source_rows"),
            rows.getLong("target_rows")
          )
        )
      }
    }
  }

  private def insertLedger(connection: Connection, record: LedgerRecord): Unit = using(
    connection.prepareStatement(
      s"INSERT INTO $LedgerTable (batch_id, workflow_id, execution_id, source_node_id, partition_id, " +
        s"batch_sequence, cursor_kind, cursor_value, upper_bound, source_rows, target_rows) " +
        s"VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )
  ) { statement =>
    val checkpoint = record.checkpoint
    statement.setString(1, record.batchId)
    statement.setString(2, record.workflowId)
    statement.setString(3, record.executionId)
    statement.setString(4, checkpoint.sourceNodeId)
    statement.setString(5, checkpoint.partitionId)
    statement.setLong(6, checkpoint.batchSequence)
    statement.setString(7, checkpoint.cursor.kind)
    statement.setString(8, checkpoint.cursor.value)
    statement.setString(9, checkpoint.cursor.upperBound)
    statement.setLong(10, checkpoint.sourceRowsScanned)
    statement.setLong(11, checkpoint.targetRowsWritten)
    statement.executeUpdate()
  }

  private def parseBatchIdentity(batch: SourceBatch): StreamIdentity = {
    val groupedKinds = Set(MySQLCdcGroupProtocol.CursorKind, "mysql.capture.groups.v1")
    if (!batch.partitionId.startsWith("mysql-cdc:") || !(groupedKinds + "mysql.binlog.v1").contains(batch.cursor.kind)) {
      throw new IllegalStateException("CDC batch partition or cursor kind is unsupported")
    }
    if (batch.cursor.upperBound.isEmpty) throw new IllegalStateException("CDC batch stream identity is missing")
    val identity = parseIdentity(batch.cursor.upperBound)
    if (groupedKinds.contains(batch.cursor.kind) != identity.groupProtocol.nonEmpty) {
      throw new IllegalStateException("CDC cursor protocol does not match stream identity")
    }
    if (batch.partitionId != s"mysql-cdc:${identity.connectorId}") {
      throw new IllegalStateException("CDC batch partition does not match connector")
    }
    identity
  }

  private def parseBoundary(boundary: SnapshotBoundary): StreamIdentity = {
    if (!boundary.partitionId.startsWith("mysql-cdc:")) {
      throw new IllegalStateException("CDC boundary partition is unsupported")
    }
    val identity = parseIdentity(
      boundary.upperBound.getOrElse(
        throw new IllegalStateException("CDC boundary stream identity is missing")
      ))
    if (boundary.partitionId != s"mysql-cdc:${identity.connectorId}") {
      throw new IllegalStateException("CDC boundary partition does not match connector")
    }
    identity
  }

  private def parseIdentity(json: String): StreamIdentity = {
    val fields =
      try json.parseJson.asJsObject.fields
      catch { case NonFatal(_) => throw new IllegalStateException("CDC stream identity is malformed") }
    val grouped = fields.get("version").contains(JsNumber(2))
    val baseExpected = Set("version", "connectorId", "database", "table", "primaryKey", "columns", "schemaFingerprint") ++
      (if (grouped) Set("groupProtocol") else Set.empty[String])
    val allowed = baseExpected + "primaryKeys"
    if (!baseExpected.subsetOf(fields.keySet) || !(fields.keySet subsetOf allowed) || (!grouped && fields.get("version") != Some(JsNumber(1)))) {
      throw new IllegalStateException("CDC stream identity version or fields are invalid")
    }
    def required(name: String): String = fields.get(name) match {
      case Some(JsString(value)) if value.nonEmpty => value
      case _                                       => throw new IllegalStateException(s"CDC stream identity $name is invalid")
    }
    val columns = fields("columns") match {
      case JsArray(values) if values.nonEmpty =>
        values.map {
          case JsObject(column) if column.keySet == Set("name", "jdbcType", "typeName") =>
            val name = column.get("name") match {
              case Some(JsString(value)) => requireIdentifier(value, "source column")
              case _                     => throw new IllegalStateException("CDC stream identity column name is invalid")
            }
            val jdbcType = column.get("jdbcType") match {
              case Some(JsNumber(value)) if value.isValidInt && SupportedSourceTypes.contains(value.toInt) => value.toInt
              case _ => throw new IllegalStateException("CDC stream identity column type is invalid")
            }
            val typeName = column.get("typeName") match {
              case Some(JsString(value)) if value.nonEmpty => value
              case _                                       => throw new IllegalStateException("CDC stream identity column type name is invalid")
            }
            SourceColumn(name, jdbcType, typeName)
          case _ => throw new IllegalStateException("CDC stream identity columns are invalid")
        }.toVector
      case _ => throw new IllegalStateException("CDC stream identity columns are missing")
    }
    if (columns.map(_.lowerName).distinct.size != columns.size) {
      throw new IllegalStateException("CDC stream identity column names are ambiguous")
    }
    val primaryKey = requireIdentifier(required("primaryKey"), "source primary key")
    val primaryKeys = fields.get("primaryKeys") match {
      case Some(JsArray(elems)) if elems.nonEmpty =>
        elems.map {
          case JsString(v) if v.nonEmpty => requireIdentifier(v, "source primary key")
          case _                         => throw new IllegalStateException("CDC stream identity primaryKeys element is invalid")
        }.toVector
      case None => Vector(primaryKey)
      case _    => throw new IllegalStateException("CDC stream identity primaryKeys is invalid")
    }
    primaryKeys.foreach { pk =>
      if (!columns.exists(_.name.equalsIgnoreCase(pk))) {
        throw new IllegalStateException(s"CDC stream identity primary key $pk is not a source column")
      }
    }
    val fingerprint = required("schemaFingerprint")
    if (!fingerprint.matches("[0-9a-f]{64}")) {
      throw new IllegalStateException("CDC stream identity schema fingerprint is invalid")
    }
    StreamIdentity(
      required("connectorId"),
      requireIdentifier(required("database"), "source database"),
      requireIdentifier(required("table"), "source table"),
      primaryKeys,
      columns,
      fingerprint,
      if (grouped) Some(MySQLCdcGroupProtocol.parse(fields("groupProtocol"))) else None
    )
  }

  private def parseEnvelope(json: String): MySQLCdcEnvelope = MySQLCdcEnvelope.parse(json) match {
    case Right(envelope) => envelope
    case Left(failure)   => throw new IllegalStateException(s"invalid CDC envelope: ${failure.message}")
  }

  private def exactField(value: JsObject, name: String, path: String): JsValue = {
    val matches = value.fields.collect { case (field, fieldValue) if field.equalsIgnoreCase(name) => fieldValue }.toVector
    if (matches.size != 1) throw new IllegalStateException(s"CDC $path must contain exactly one $name field")
    matches.head
  }

  private def conflictingLedger(batchId: String): IllegalStateException =
    new IllegalStateException(s"conflicting MySQL CDC ledger identity for batch $batchId")

  private def isDuplicateKey(error: SQLException): Boolean =
    error.getErrorCode == 1062 || Option(error.getSQLState).exists(state => state == "23505" || state == "23000")

  private def supportedTarget(column: TargetColumn): Boolean = column.jdbcType match {
    case Types.BOOLEAN | Types.BIT | Types.TINYINT | Types.SMALLINT | Types.INTEGER | Types.BIGINT | Types.NUMERIC | Types.DECIMAL | Types.REAL |
        Types.FLOAT | Types.DOUBLE | Types.CHAR | Types.VARCHAR | Types.LONGVARCHAR | Types.NCHAR | Types.NVARCHAR | Types.LONGNVARCHAR | Types.DATE |
        Types.TIME | Types.TIME_WITH_TIMEZONE | Types.TIMESTAMP | Types.TIMESTAMP_WITH_TIMEZONE =>
      true
    case Types.OTHER if column.typeName.equalsIgnoreCase("JSON") => true
    case _                                                       => false
  }

  private def compatibleType(source: SourceColumn, target: TargetColumn): Boolean = {
    (IntegralRanks.get(source.jdbcType), IntegralRanks.get(target.jdbcType)) match {
      case (Some(sourceRank), Some(targetRank))                   => targetRank >= sourceRank
      case (Some(_), None) | (None, Some(_))                      => false
      case (None, None) if BooleanTypes.contains(source.jdbcType) => BooleanTypes.contains(target.jdbcType)
      case (None, None) if DecimalTypes.contains(source.jdbcType) => DecimalTypes.contains(target.jdbcType)
      case (None, None)
          if TextTypeNames(source.typeName.toUpperCase(Locale.ROOT)) &&
            TextTypeNames(target.typeName.toUpperCase(Locale.ROOT)) =>
        true
      case (None, None) => source.jdbcType == target.jdbcType
    }
  }

  private def matches(rows: ResultSet, catalog: String, schema: Option[String], table: String): Boolean =
    Option(rows.getString("TABLE_CAT")).forall(_.equalsIgnoreCase(catalog)) &&
      schema.forall(expected => Option(rows.getString("TABLE_SCHEM")).exists(_.equalsIgnoreCase(expected))) &&
      Option(rows.getString("TABLE_NAME")).exists(_.equalsIgnoreCase(table))

  private def metadataIdentifier(metadata: DatabaseMetaData, value: String): String =
    if (metadata.storesUpperCaseIdentifiers) value.toUpperCase(Locale.ROOT)
    else if (metadata.storesLowerCaseIdentifiers) value.toLowerCase(Locale.ROOT)
    else value

  private def escapePattern(metadata: DatabaseMetaData, value: String): String = {
    val escape = Option(metadata.getSearchStringEscape).getOrElse("")
    if (escape.isEmpty) value
    else value.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%")
  }

  private def requiredMetadata(rows: ResultSet, name: String): String =
    Option(rows.getString(name))
      .filter(_.nonEmpty)
      .getOrElse(
        throw new IllegalStateException(s"JDBC target metadata $name is missing")
      )

  private def requireIdentifier(value: String, label: String): String = {
    if (value.matches("[A-Za-z_][A-Za-z0-9_]*")) value
    else throw new IllegalStateException(s"$label must be a valid identifier")
  }

  private def rollback(connection: Connection): Unit =
    if (connection != null)
      try connection.rollback()
      catch { case NonFatal(_) => () }

  private def close(connection: Connection): Unit =
    if (connection != null)
      try connection.close()
      catch { case NonFatal(_) => () }

  private def safeLog(onLog: String => Unit, message: String): Unit =
    try onLog(message)
    catch { case NonFatal(_) => () }

  private def using[A <: AutoCloseable, B](resource: A)(body: A => B): B =
    try body(resource)
    finally if (resource != null) resource.close()
}

object MySQLCdcApplyEngine {
  private val UtcTimeZone          = TimeZone.getTimeZone("UTC")
  private val targetCache          = new java.util.concurrent.ConcurrentHashMap[String, (Long, TargetTable)]()
  private val groupLedgerCache     = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()
  private val ledgerIndexReady     = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
  private val lastLedgerTrimAt     = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Long]()
  private val MetadataCacheTtlMs   = 30000L
  private val LedgerTrimIntervalMs = 60000L

  final private[magic] class ConnectionCloseTracker {
    val openCount  = new java.util.concurrent.atomic.AtomicInteger(0)
    val closeCount = new java.util.concurrent.atomic.AtomicInteger(0)
    val closeError = new java.util.concurrent.atomic.AtomicReference[Throwable]()
    def hasUnconfirmedClose: Boolean =
      openCount.get() > 0 && (closeCount.get() < openCount.get() || closeError.get() != null)
  }

  /**
   * Builds byte-identical canonical JSON for `pekko_sync_cdc_group_ledger` evidence in O(1)
   * without per-row `.parseJson` AST roundtrips (`"group" < "identity" < "targetTable"`).
   */
  private[cdc] def groupEvidenceCanonical(
      groupCanonicalJson: String,
      canonicalIdentity: String,
      quotedTargetTable: String): String =
    s"""{"group":$groupCanonicalJson,"identity":$canonicalIdentity,"targetTable":$quotedTargetTable}"""

  private[cdc] def cachedTargetCount: Int = targetCache.size()

  private[cdc] def clearMetadataCaches(): Unit = {
    targetCache.clear()
    groupLedgerCache.clear()
    ledgerIndexReady.clear()
    lastLedgerTrimAt.clear()
  }

  private[cdc] def jdbcUrl(config: MySQLCdcApplyConfig): String =
    s"jdbc:mysql://${config.host}:${config.port}/${config.database}" +
      "?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000&socketTimeout=30000"

  private val LedgerTable   = "pekko_sync_batch_ledger"
  private val IntegralRanks = Map(Types.TINYINT -> 1, Types.SMALLINT -> 2, Types.INTEGER -> 3, Types.BIGINT -> 4)
  private val IntegralTypes = IntegralRanks.keySet
  private val BooleanTypes  = Set(Types.BOOLEAN, Types.BIT)
  private val DecimalTypes  = Set(Types.NUMERIC, Types.DECIMAL)
  private val TextTypeNames = Set("TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT")
  private val SupportedSourceTypes = BooleanTypes ++ IntegralTypes ++ DecimalTypes ++ Set(
    Types.REAL,
    Types.FLOAT,
    Types.DOUBLE,
    Types.CHAR,
    Types.VARCHAR,
    Types.LONGVARCHAR,
    Types.NCHAR,
    Types.NVARCHAR,
    Types.LONGNVARCHAR,
    Types.DATE,
    Types.TIME,
    Types.TIME_WITH_TIMEZONE,
    Types.TIMESTAMP,
    Types.TIMESTAMP_WITH_TIMEZONE
  )
  private val TenPowers = Array(1, 10, 100, 1000, 10000, 100000, 1000000, 10000000, 100000000, 1000000000)

  final private case class SourceColumn(name: String, jdbcType: Int, typeName: String) {
    val lowerName: String = name.toLowerCase(Locale.ROOT)
  }

  final private case class StreamIdentity(
      connectorId: String,
      database: String,
      table: String,
      primaryKeys: Vector[String],
      columns: Vector[SourceColumn],
      schemaFingerprint: String,
      groupProtocol: Option[MySQLCdcGroupProtocol]) {
    def primaryKey: String = primaryKeys.head
  }

  final private case class TargetColumn(
      name: String,
      jdbcType: Int,
      typeName: String,
      nullable: Boolean,
      defaultValue: Option[String],
      ordinal: Int,
      size: Int,
      scale: Int) {
    val lowerName: String = name.toLowerCase(Locale.ROOT)
  }

  final private case class TargetTable(
      name: String,
      columns: Vector[TargetColumn],
      primaryKeys: Vector[TargetColumn],
      quote: String) {
    def primaryKey: TargetColumn               = primaryKeys.head
    val byLowerName: Map[String, TargetColumn] = columns.map(column => column.lowerName -> column).toMap
    def quoted(identifier: String): String     = s"$quote$identifier$quote"
  }

  sealed private trait BoundValue { def jdbcType: Int; def value: Any }

  final private case class NullValue(jdbcType: Int)                 extends BoundValue { val value: Any = null               }

  final private case class IntegralValue(jdbcType: Int, value: Any) extends BoundValue

  final private case class InstantValue(value: Instant)             extends BoundValue { val jdbcType: Int = Types.TIMESTAMP }

  final private case class ObjectValue(jdbcType: Int, value: Any)   extends BoundValue

  sealed private trait PlannedEvent

  final private case class Upsert(values: Vector[(TargetColumn, BoundValue)]) extends PlannedEvent

  final private case class Delete(keys: Vector[BoundValue])                   extends PlannedEvent

  final private case class LedgerRecord(
      batchId: String,
      workflowId: String,
      executionId: String,
      checkpoint: BatchCheckpoint)

}
