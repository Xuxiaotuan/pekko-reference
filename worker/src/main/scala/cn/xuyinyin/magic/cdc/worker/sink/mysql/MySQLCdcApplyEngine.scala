package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.algebra.CdcZSetBatchFolder
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  BatchCommitResult,
  BatchShapeDiagnostics,
  CdcExecutionException,
  CdcMetrics,
  CdcOperation,
  Committed,
  ExecutionFailure,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  SnapshotBoundary,
  SourceBatch
}

import java.util.concurrent.ConcurrentHashMap
import scala.util.control.NonFatal

import org.apache.pekko.Done
import spray.json._

import java.sql.{Connection, DriverManager, ResultSet, SQLException, Types}
import java.util.Locale
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.{ExecutionContext, Future}

/**
 * Idempotent, XA-free MySQL CDC target apply engine (the `T` evidence domain in `T < J < L < D`).
 *
 * Crash-determinism & concurrency invariants:
 *   1. **Co-Located Cryptographic Group Ledger (`pekko_sync_cdc_group_ledger`)**:
 *      Every mutation group's deterministic SHA-256 receipt (`I_g` + canonical `evidence`) is inserted
 *      inside the SAME local InnoDB ACID transaction as the business-row DML. If a network drop strikes
 *      during `COMMIT` (`SQLState 08S01` -> `CommitUnknown`), replaying from `J` queries `existing`
 *      receipts first: already-committed groups short-circuit as `AlreadyCommitted` with zero duplicate
 *      side effects, while rolled-back groups apply cleanly.
 *   2. **Disjoint Primary-Key Hash Bucket Parallelism (`applyGroupedBatchAsync`)**:
 *      When a batch contains multiple single-key groups (`all(|g.members| == 1)`), mutations are
 *      partitioned across up to 4 concurrent JDBC connections by `hash(primaryKey)`, preserving per-key
 *      program order ($B_u \cap B_v = \varnothing$). Whenever any cross-key primary-key migration group
 *      (`pk.d + pk.c`, `|g.members| == 2`) is present, execution falls back to a single serial ACID
 *      transaction so `DELETE(oldPk)` and `UPSERT(newPk)` remain strictly atomic.
 *
 * Collaborators:
 *   - [[TargetTableMetadata]] : JDBC metadata caching, `StreamIdentity` parsing, and compatibility rules.
 *   - [[MySQLRowValueBinder]] : Lossless JSON-to-JDBC value decoding and parameter binding.
 *   - [[GroupLedgerStore]]    : Atomic `pekko_sync_cdc_group_ledger` verification, inserts, and window trimming.
 */
class MySQLCdcApplyEngine {
  import MySQLCdcApplyEngine._

  protected[sink] def openConnection(config: MySQLCdcApplyConfig): Connection =
    DriverManager.getConnection(MySQLCdcApplyEngine.jdbcUrl(config), config.username, config.password)

  protected[sink] def beforeLedgerClaim(batchId: String): Unit = ()

  /** Invoked inside the target transaction before any group or row is written. */
  protected[magic] def beforeTargetWrite(
      connection: Connection,
      config: MySQLCdcApplyConfig,
      workflowId: String,
      batch: SourceBatch): Unit = ()

  protected[sink] def targetTypeName(rows: ResultSet): String =
    TargetTableMetadata.requiredMetadata(rows, "TYPE_NAME")

  private[magic] def validateReadyConfigured(
      config: MySQLCdcApplyConfig,
      onLog: String => Unit
    )(implicit blockingEc: ExecutionContext): Future[Done] =
    Future {
      var connection: Connection = null
      try {
        connection = openConnection(config)
        TargetTableMetadata.resolveTarget(connection, config, targetTypeName)
        GroupLedgerStore.validateBatchLedger(connection)
        safeLog(onLog, s"MySQL CDC apply target ready database=${config.database} table=${config.table}")
        Done
      } catch {
        case error: IllegalStateException => throw error
        case NonFatal(error) => throw new IllegalStateException("MySQL CDC apply readiness validation failed", error)
      } finally close(connection)
    }(blockingEc)

  private[magic] def validateSourceBoundaryConfigured(
      config: MySQLCdcApplyConfig,
      boundary: SnapshotBoundary,
      onLog: String => Unit
    )(implicit blockingEc: ExecutionContext): Future[Done] = {
    val identity = TargetTableMetadata.parseBoundary(boundary)
    Future {
      var connection: Connection = null
      val cacheKey = s"${config.host}:${config.port}/${config.database}/${config.table}/${identity.schemaFingerprint}"
      try {
        connection = openConnection(config)
        val target = resolveTargetCached(connection, config, cacheKey)
        TargetTableMetadata.validateCompatibility(identity, target)
        if (identity.groupProtocol.nonEmpty) GroupLedgerStore.validateGroupLedger(connection, target.name)
        safeLog(
          onLog,
          s"MySQL CDC apply source boundary validated database=${identity.database} table=${identity.table}")
        Done
      } catch {
        case error: IllegalStateException => throw error
        case NonFatal(error) => throw new IllegalStateException("MySQL CDC source boundary validation failed", error)
      } finally close(connection)
    }(blockingEc)
  }

  /**
   * Commits an ordered batch of captured CDC groups to the target MySQL table within an atomic
   * local transaction alongside `pekko_sync_cdc_group_ledger` (`T`).
   *
   * Execution guarantees:
   *   - Verifies target-table ownership and schema compatibility (`FOR UPDATE` on `pekko_bootstrap_targets`
   *     when bound through `BootstrapReplaySink`) prior to issuing any DML.
   *   - Deduplicates already-committed groups via `pekko_sync_cdc_group_ledger` and fails closed on
   *     canonical evidence mismatch (`ProtocolConflict`).
   *   - Automatically partitions single-member batches across `config.applyParallelism` deterministic
   *     primary-key hash buckets while falling back to a single serial connection whenever a primary-key
   *     update (`pk.d + pk.c`) is present.
   */
  private[magic] def commitBatchConfigured(
      config: MySQLCdcApplyConfig,
      workflowId: String,
      executionId: String,
      batch: SourceBatch,
      transformedRows: Vector[String],
      onLog: String => Unit,
      closeTracker: Option[ConnectionCloseTracker] = None
    )(implicit blockingEc: ExecutionContext): Future[BatchCommitResult] = {
    // `enqueuedNanos` is captured on the caller's thread; the delta to `bodyStartedNanos` is the time this
    // batch waited for a free `blockingEc` thread. That queue wait is invisible to the commit wall clock
    // measured by the caller but is part of the observed per-batch latency.
    val enqueuedNanos = System.nanoTime()
    Future {
      BatchShapeDiagnostics.onSegment(
        "queueWait",
        (System.nanoTime() - enqueuedNanos) / 1000000L)
      if (transformedRows.size != batch.rows.size) {
        throw new IllegalStateException("CDC transformed row count does not match source row count")
      }
      val identity = TargetTableMetadata.parseBatchIdentity(batch)
      val groups = identity.groupProtocol.map { protocol =>
        require(transformedRows == batch.rows, "CDC group transformations are not supported")
        if (transformedRows eq batch.rows) batch.parsedGroups(protocol)
        else transformedRows.map(MySQLCdcGroup.parse(_, protocol))
      }
      val envelopes = groups.map(_.flatMap(_.members.map(_._2))).getOrElse(transformedRows.map(parseEnvelope))
      var connection: Connection = null
      var handedOff              = false
      val cacheKey = s"${config.host}:${config.port}/${config.database}/${config.table}/${identity.schemaFingerprint}"
      try {
        val acquireStart = System.nanoTime()
        connection = openTracked(config, closeTracker)
        BatchShapeDiagnostics.onSegment("connAcquire", (System.nanoTime() - acquireStart) / 1000000L)
        val resolveStart = System.nanoTime()
        val target = resolveTargetCached(connection, config, cacheKey)
        BatchShapeDiagnostics.onSegment("resolveTarget", (System.nanoTime() - resolveStart) / 1000000L)
        TargetTableMetadata.validateCompatibility(identity, target)

        val strictOrder = config.preserveCrossKeyOrder ||
          !target.primaryKeys.forall(pk => Set(Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT)(pk.jdbcType))
        val shardableGroups = groups.exists { gs =>
          config.applyParallelism > 1 && !strictOrder && gs.size >= 16 && gs.forall(_.members.size == 1)
        }
        val planStart = System.nanoTime()
        val plannedGroups = groups.map { gs =>
          if (shardableGroups)
            gs.map(g => g -> g.members.map { case (_, env) => plan(env, identity, target) })
          else
            gs.map(g => g -> Vector.empty[PlannedEvent])
        }
        val planned = if (groups.isEmpty) envelopes.map(env => plan(env, identity, target)) else Vector.empty
        BatchShapeDiagnostics.onSegment("plan1", (System.nanoTime() - planStart) / 1000000L)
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
        val claimStart = System.nanoTime()
        beforeTargetWrite(connection, config, workflowId, batch)
        BatchShapeDiagnostics.onSegment("claim", (System.nanoTime() - claimStart) / 1000000L)

        if (groups.nonEmpty) {
          val fut = applyGroupedBatchAsync(
            connection,
            config,
            workflowId,
            batch,
            identity,
            target,
            cacheKey,
            plannedGroups.get,
            checkpoint,
            envelopes.size,
            onLog,
            closeTracker)(blockingEc)
          handedOff = true
          fut
        } else {
          val result = applyLegacyEnvelopeBatch(connection, batch, target, expected, planned, checkpoint)
          safeLog(onLog, s"MySQL CDC delivery covered batchId=${batch.batchId} events=${envelopes.size}")
          Future.successful(result)
        }
      } catch {
        case error: IllegalStateException =>
          invalidateMetadataCache(cacheKey)
          if (!handedOff) rollback(connection)
          throw error
        case NonFatal(error) =>
          invalidateMetadataCache(cacheKey)
          if (!handedOff) rollback(connection)
          throw new IllegalStateException("MySQL CDC batch apply failed", error)
      } finally if (!handedOff) closeTracked(connection, closeTracker)
    }(blockingEc).flatten
    }

  private def applyGroupedBatchAsync(
      connection: Connection,
      config: MySQLCdcApplyConfig,
      workflowId: String,
      batch: SourceBatch,
      identity: StreamIdentity,
      target: TargetTable,
      cacheKey: String,
      plannedList: Vector[(MySQLCdcGroup, Vector[PlannedEvent])],
      checkpoint: BatchCheckpoint,
      totalEvents: Int,
      onLog: String => Unit,
      closeTracker: Option[ConnectionCloseTracker]
    )(implicit blockingEc: ExecutionContext): Future[BatchCommitResult] = {
    var connRef: Connection = connection
    try {
      val validateStart = System.nanoTime()
      validateGroupLedgerCached(connRef, target.name, cacheKey)
      BatchShapeDiagnostics.onSegment("ledgerValidate", (System.nanoTime() - validateStart) / 1000000L)
      val canonicalIdentity = TargetTableMetadata.canonicalStreamIdentity(batch.cursor.upperBound)
      val quotedTargetTable = JsString(target.name).compactPrint
      val expectedByGroup: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])] = plannedList.map {
        case (group, events) =>
          (group, groupEvidenceCanonical(group.canonicalJson, canonicalIdentity, quotedTargetTable), events)
      }

      def claim(c: Connection, entries: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])]) = {
        // Segments and buckets retain the parent cursor. Its end is a conservative
        // upper bound for every new receipt, never a per-group identity.
        val position = config.ledgerScope.flatMap { scope =>
          val replay = config.coalescePhase == cn.xuyinyin.magic.cdc.algebra.CoalescePhase.Replaying
          GroupLedgerStore.guardInterval(c, scope, workflowId, batch.cursor, replay)
        }
        val fresh = GroupLedgerStore.claimNewGroups(c, entries)
        position.foreach { case (scope, upper) =>
          GroupLedgerStore.recordPositions(c, scope, upper, fresh.map(_._1.groupId))
        }
        fresh
      }

      // Whether this batch may be sharded is decided **before** claiming, because in the sharded route the
      // claim has to happen inside each bucket's own transaction: de-duplication and business DML must commit
      // atomically together, or the ledger can end up ahead of the data.
      // SQL equality for text keys may differ from JVM equality (case, accents, or padding).
      // Until routing is collation-aware, use buckets only for integral primary keys.
      val strictOrder = config.preserveCrossKeyOrder ||
        !target.primaryKeys.forall(pk => Set(Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT)(pk.jdbcType))
      val shardable =
        config.applyParallelism > 1 && !strictOrder &&
          expectedByGroup.size >= 16 && expectedByGroup.forall(_._1.members.size == 1)

      /** Report what the batch actually covered. `appliedGroups` counts newly claimed groups only, so a replay
        * reports `AlreadyCommitted` even though the batch was re-delivered - which is the distinction the caller
        * needs to tell "nothing to do" from "wrote nothing because it was already there".
        */
      def completeApplied(appliedGroups: Int): BatchCommitResult = {
        safeLog(
          onLog,
          s"CDC complete groups covered batchId=${batch.batchId} newGroups=$appliedGroups replayedGroups=${plannedList.size - appliedGroups}")
        maybeTrimGroupLedgerAsync(config)(blockingEc)
        safeLog(onLog, s"MySQL CDC delivery covered batchId=${batch.batchId} events=$totalEvents")
        if (appliedGroups > 0) Committed(checkpoint) else AlreadyCommitted(checkpoint)
      }

      if (shardable) {
        // Release the primary JDBC connection BEFORE spawning PK-bucket futures onto `blockingEc`
        // so parent threads never block on `Await.result` or starve the pool.
        connRef.commit()
        closeTracked(connRef, closeTracker)
        connRef = null
        val buckets = partitionByPrimaryKeyHash(expectedByGroup, target, config.applyParallelism)
        val bucketFutures = buckets.map { bucket =>
          Future(scala.concurrent.blocking {
            var bucketConn: Connection = null
            try {
              bucketConn = openTracked(config, closeTracker)
              bucketConn.setAutoCommit(false)
              beforeTargetWrite(bucketConn, config, workflowId, batch)
              // Claim, fold, apply and COMMIT in one transaction on this bucket's own connection.
              //
              // These used to be split across two transactions: `claimNewGroups` ran on the primary
              // connection and `connRef.commit()` published the whole batch's ledger rows *before* any bucket
              // opened its connection. A failure in that gap left the ledger ahead of the data, and because
              // `claimNewGroups` is the only de-duplication decision, the retry saw every group as already
              // applied and skipped the business write entirely.
              //
              // Reproduced with 32 inserts and a failure injected when the buckets open their connections:
              // after the failure the ledger held 32 rows and the target table 0, and the clean retry returned
              // `AlreadyCommitted` with the table still at 0. Per-bucket atomicity is what makes the retry
              // rewrite exactly the buckets that did not commit.
              val toApply = claim(bucketConn, bucket)
              using(new JdbcStatementScope(bucketConn)) { statements =>
                val (foldedEnvs, stats) = CdcZSetBatchFolder.foldWithStats(
                  toApply.flatMap(_._1.members.map(_._2)),
                  config.coalescePhase,
                  config.preserveCrossKeyOrder)
                CdcMetrics.recordZSetCoalesced(stats.coalescedSaved, stats.zeroAnnihilatedKeys)
                if (foldedEnvs.nonEmpty) {
                  val eventsToApply =
                    if (stats.coalescedSaved == 0 && stats.zeroAnnihilatedKeys == 0 && foldedEnvs.size == toApply.size)
                      toApply.flatMap(_._3)
                    else foldedEnvs.map(e => plan(e, identity, target))
                  applyEventsBatched(statements, target, eventsToApply)
                }
              }
              commitOrUnknown(bucketConn, batch.batchId, "target-parallel-bucket-commit")
              // Report what this bucket actually claimed, not its size; a replay claims nothing and must not
              // be counted as progress.
              toApply.size
            } catch {
              case NonFatal(err) =>
                rollback(bucketConn)
                throw err
            } finally closeTracked(bucketConn, closeTracker)
          })(blockingEc)
        }
        Future
          .sequence(bucketFutures.map(_.transform(r => scala.util.Success(r))(ExecutionContext.parasitic)))
          .map { results =>
            // Do not return connection permits while a sibling is still inside its transaction.
            val failures = results.collect { case scala.util.Failure(e) => e }
            failures.headOption.foreach { first =>
              failures.tail.filterNot(_ eq first).foreach(first.addSuppressed)
              throw first
            }
            completeApplied(results.map(_.get).sum)
          }(blockingEc)
          .recoverWith { case NonFatal(error) =>
            invalidateMetadataCache(cacheKey)
            Future.failed(
              new IllegalStateException(
                "MySQL CDC batch apply failed",
                new CdcExecutionException(
                  ExecutionFailure(ExecutionFailure.CommitUnknown, "target-parallel-commit", Some(batch.batchId)),
                  error)))
          }(blockingEc)
      } else {
        val claimStart = System.nanoTime()
        val toApply    = claim(connRef, expectedByGroup)
        BatchShapeDiagnostics.onSegment("ledgerClaim", (System.nanoTime() - claimStart) / 1000000L)
        if (toApply.isEmpty) {
          commitOrUnknown(connRef, batch.batchId, "target-commit")
          closeTracked(connRef, closeTracker)
          connRef = null
          Future.successful(completeApplied(0))
        } else {
          // The ledger rows were already inserted by `claimNewGroups`, so this branch only folds and applies.
          using(new JdbcStatementScope(connRef)) { statements =>
            val foldStart = System.nanoTime()
            val original = toApply.flatMap(_._1.members.map(_._2))
            val (foldedEnvs, stats) =
              if (strictOrder) (original, CdcZSetBatchFolder.FoldStats(original.size, original.size, 0))
              else CdcZSetBatchFolder.foldWithStats(original, config.coalescePhase)
            BatchShapeDiagnostics.onSegment("fold", (System.nanoTime() - foldStart) / 1000000L)
            CdcMetrics.recordZSetCoalesced(stats.coalescedSaved, stats.zeroAnnihilatedKeys)
            if (foldedEnvs.nonEmpty) {
              val applyStart = System.nanoTime()
              val replanStart = System.nanoTime()
              val replanned   = foldedEnvs.map(e => plan(e, identity, target))
              BatchShapeDiagnostics.onSegment("plan2", (System.nanoTime() - replanStart) / 1000000L)
              applyEventsBatched(statements, target, replanned)
              BatchShapeDiagnostics.onSegment("applyEvents", (System.nanoTime() - applyStart) / 1000000L)
            }
          }
          val commitStart = System.nanoTime()
          commitOrUnknown(connRef, batch.batchId, "target-commit")
          BatchShapeDiagnostics.onSegment("commit", (System.nanoTime() - commitStart) / 1000000L)
          val closeStart = System.nanoTime()
          closeTracked(connRef, closeTracker)
          BatchShapeDiagnostics.onSegment("close", (System.nanoTime() - closeStart) / 1000000L)
          connRef = null
          Future.successful(completeApplied(toApply.size))
        }
      }
    } catch {
      case error: IllegalStateException =>
        invalidateMetadataCache(cacheKey)
        rollback(connRef)
        closeTracked(connRef, closeTracker)
        throw error
      case NonFatal(error) =>
        invalidateMetadataCache(cacheKey)
        rollback(connRef)
        closeTracked(connRef, closeTracker)
        throw new IllegalStateException("MySQL CDC batch apply failed", error)
    }
  }

  private def applyLegacyEnvelopeBatch(
      connection: Connection,
      batch: SourceBatch,
      target: TargetTable,
      expected: LedgerRecord,
      planned: Vector[PlannedEvent],
      checkpoint: BatchCheckpoint): BatchCommitResult =
    GroupLedgerStore.findBatchLedger(connection, batch.batchId) match {
      case Some(existing) =>
        connection.rollback()
        if (existing == expected) AlreadyCommitted(existing.checkpoint)
        else throw conflictingLedger(batch.batchId)
      case None =>
        beforeLedgerClaim(batch.batchId)
        val duplicate =
          try {
            GroupLedgerStore.insertBatchLedger(connection, expected)
            None
          } catch {
            case sql: SQLException if GroupLedgerStore.isDuplicateKey(sql) =>
              connection.rollback()
              Some(sql)
          }
        duplicate match {
          case Some(sql) =>
            GroupLedgerStore.findBatchLedger(connection, expected.batchId) match {
              case Some(existing) if existing == expected => AlreadyCommitted(existing.checkpoint)
              case Some(_)                                => throw conflictingLedger(expected.batchId)
              case None => throw new IllegalStateException("MySQL CDC ledger claim failed", sql)
            }
          case None =>
            using(new JdbcStatementScope(connection)) { statements =>
              applyEventsBatched(statements, target, planned)
            }
            connection.commit()
            Committed(checkpoint)
        }
    }

  private def commitOrUnknown(connection: Connection, batchId: String, component: String): Unit =
    try connection.commit()
    catch {
      case NonFatal(error) =>
        throw new CdcExecutionException(
          ExecutionFailure(ExecutionFailure.CommitUnknown, component, Some(batchId)),
          error)
    }

  private def maybeTrimGroupLedgerAsync(config: MySQLCdcApplyConfig)(implicit ec: ExecutionContext): Unit =
    LedgerRetentionGuard.maybeTrimAsync(config, openConnection)

  private def plan(envelope: MySQLCdcEnvelope, identity: StreamIdentity, target: TargetTable): PlannedEvent = {
    if (envelope.version != 1) throw new IllegalStateException("unsupported CDC envelope version")
    val sameSource =
      envelope.source.connectorId == identity.connectorId &&
        envelope.source.database == identity.database &&
        envelope.source.table == identity.table
    if (!sameSource) {
      throw new IllegalStateException("CDC envelope source does not match batch stream identity")
    }
    val keyValues = identity.primaryKeys.map(pk => pk -> exactField(envelope.key, pk, "key"))
    val boundKeys =
      target.primaryKeys.zip(keyValues).map { case (tCol, (_, kv)) => MySQLRowValueBinder.bindValue(tCol, kv) }

    def checkedImage(image: JsObject, path: String): Vector[(TargetColumn, BoundValue)] = {
      val expected = identity.columns.map(_.lowerName).toSet
      val actual   = image.fields.keys.map(_.toLowerCase(Locale.ROOT)).toSet
      if (actual != expected) {
        throw new IllegalStateException(s"CDC $path image is not a complete source row")
      }
      identity.columns.map { source =>
        val column = target.byLowerName(source.lowerName)
        column -> MySQLRowValueBinder.bindValue(column, exactField(image, source.name, path))
      }
    }

    def requireSameKey(image: JsObject, path: String): Unit =
      keyValues.foreach { case (pk, kv) =>
        if (exactField(image, pk, path) != kv) {
          throw new IllegalStateException(s"CDC $path primary key $pk does not match event key")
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

  /**
   * Primary-key values of an event, in target primary-key order, extracted **the same way for both
   * operations**.
   *
   * Inserts used to fold over the bound PK values while deletes hashed the raw `Vector[BoundValue]`, so the
   * two operations hashed different shapes of the same row and could route it to two different buckets. With
   * `applyParallelism > 1` the bucket that finished last then decided the final state. Reproduced with 32 keys,
   * each inserted and then deleted: parallelism `1` left `0` rows, parallelism `4` left `15`.
   *
   * Routing must depend on the key alone, never on which operation is being routed.
   */
  private def primaryKeyValues(event: PlannedEvent, target: TargetTable): Vector[BoundValue] =
    event match {
      case Upsert(values) =>
        target.primaryKeys.map { pk =>
          values
            .collectFirst { case (column, value) if column.lowerName == pk.lowerName => value }
            .getOrElse(
              throw new IllegalStateException(
                s"CDC upsert is missing primary key ${pk.name}; cannot route it to a bucket"))
        }
      case Delete(keys) =>
        if (keys.size != target.primaryKeys.size) {
          throw new IllegalStateException(
            s"CDC delete carries ${keys.size} key value(s) for ${target.primaryKeys.size} primary key(s)")
        }
        keys
    }

  /**
   * Structure-free rendering of one bound key value.
   *
   * `BoundValue` is a case-class hierarchy, but `BinaryValue` wraps `Array[Byte]`, whose `hashCode` is the
   * *identity* hash: two arrays with equal contents hash differently, so a binary primary key would still be
   * split across buckets - the same defect as the mixed insert/delete hashing, one layer down. Rendering to a
   * string removes that dependence. Numeric widening is harmless here (`1` and `1L` render alike), which is
   * what we want.
   */
  private def canonicalKeyPart(value: BoundValue): String = value match {
    case NullValue(jdbcType)          => s"\u0000$jdbcType"
    case InstantValue(instant)        => instant.toString
    case IntegralValue(jdbcType, v)   => s"$jdbcType:$v"
    case ObjectValue(jdbcType, v)     => s"$jdbcType:$v"
    case BinaryValue(jdbcType, bytes) =>
      val hex = new StringBuilder(bytes.length * 2)
      bytes.foreach(b => hex.append(f"${b & 0xff}%02x"))
      s"$jdbcType:$hex"
  }

  private def bucketOf(event: PlannedEvent, target: TargetTable, parallelism: Int): Int = {
    val hash = primaryKeyValues(event, target).foldLeft(1) { (acc, value) =>
      val part = canonicalKeyPart(value)
      var h    = acc
      var i    = 0
      while (i < part.length) {
        h = 31 * h + part.charAt(i)
        i += 1
      }
      h
    }
    math.floorMod(hash, parallelism)
  }

  private def partitionByPrimaryKeyHash(
      entries: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])],
      target: TargetTable,
      parallelism: Int): Vector[Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])]] = {
    val buckets = Array.fill(parallelism)(Vector.newBuilder[(MySQLCdcGroup, String, Vector[PlannedEvent])])
    entries.foreach { case item @ (_, _, events) =>
      // One event per group is enforced by the caller's guard, so an empty group here would mean the guard and
      // this function disagree. Throw instead of silently routing it to bucket 0, which would look like order.
      val event = events.headOption.getOrElse(
        throw new IllegalStateException("CDC parallel apply requires exactly one event per group"))
      buckets(bucketOf(event, target, parallelism)) += item
    }
    buckets.iterator.map(_.result()).filter(_.nonEmpty).toVector
  }

  private def upsertSql(target: TargetTable, columns: Vector[TargetColumn], rowCount: Int = 1): String = {
    val pkLower = target.primaryKeys.map(_.lowerName).toSet
    val nonKey  = columns.filterNot(c => pkLower.contains(c.lowerName))
    val assignments =
      if (nonKey.nonEmpty) nonKey.map(c => s"${target.quoted(c.name)}=VALUES(${target.quoted(c.name)})")
      else
        Vector(s"${target.quoted(target.primaryKeys.head.name)}=VALUES(${target.quoted(target.primaryKeys.head.name)})")
    val rowTuple = s"(${Vector.fill(columns.size)("?").mkString(", ")})"
    val values   = if (rowCount <= 1) rowTuple else Array.fill(rowCount)(rowTuple).mkString(", ")
    s"INSERT INTO ${target.quoted(target.name)} (${columns.map(c => target.quoted(c.name)).mkString(", ")}) " +
    s"VALUES $values ON DUPLICATE KEY UPDATE ${assignments.mkString(", ")}"
  }

  private def deleteSql(target: TargetTable): String =
    s"DELETE FROM ${target.quoted(target.name)} WHERE ${target.primaryKeys.map(pk => s"${target.quoted(pk.name)} = ?").mkString(" AND ")}"

  private def multiDeleteInSql(target: TargetTable, keyCount: Int): String = {
    val pk = target.quoted(target.primaryKey.name)
    s"DELETE FROM ${target.quoted(target.name)} WHERE $pk IN (${Array.fill(keyCount)("?").mkString(", ")})"
  }

  private def canonicalPrimaryKeySignature(event: PlannedEvent, target: TargetTable): String =
    primaryKeyValues(event, target).map(canonicalKeyPart).mkString("|")

  private def applyEventsBatched(
      statements: JdbcStatementScope,
      target: TargetTable,
      events: Vector[PlannedEvent]): Unit = {
    var i = 0
    val n = events.size
    while (i < n) {
      events(i) match {
        case Upsert(firstCols) =>
          val cols        = firstCols.map(_._1)
          val singleSql   = upsertSql(target, cols, 1)
          val maxRows     = math.max(1, math.min(256, 4096 / math.max(1, cols.size)))
          val seenKeys    = scala.collection.mutable.HashSet.empty[String]
          var j           = i
          var sameColsAndDisjointKeys = true
          while (j < n && (j - i) < maxRows && sameColsAndDisjointKeys && events(j).isInstanceOf[Upsert]) {
            val u    = events(j).asInstanceOf[Upsert]
            val uSql = if (j == i) singleSql else upsertSql(target, u.values.map(_._1), 1)
            if (uSql != singleSql) {
              sameColsAndDisjointKeys = false
            } else {
              val pkSig = canonicalPrimaryKeySignature(u, target)
              if (!seenKeys.add(pkSig)) {
                sameColsAndDisjointKeys = false
              } else {
                j += 1
              }
            }
          }
          val rowCount  = j - i
          val batchSql  = if (rowCount == 1) singleSql else upsertSql(target, cols, rowCount)
          val statement = statements.prepare(batchSql)
          var paramIdx  = 1
          var k         = i
          while (k < j) {
            val u = events(k).asInstanceOf[Upsert]
            var c = 0
            val m = u.values.size
            while (c < m) {
              MySQLRowValueBinder.setParameter(statement, paramIdx, u.values(c)._2)
              paramIdx += 1
              c += 1
            }
            k += 1
          }
          statement.executeUpdate()
          i = j
        case Delete(_) if target.primaryKeys.size == 1 =>
          var j = i
          while (j < n && (j - i) < 256 && events(j).isInstanceOf[Delete]) {
            j += 1
          }
          val keyCount  = j - i
          val statement = statements.prepare(if (keyCount == 1) deleteSql(target) else multiDeleteInSql(target, keyCount))
          var paramIdx  = 1
          var k         = i
          while (k < j) {
            val d = events(k).asInstanceOf[Delete]
            MySQLRowValueBinder.setParameter(statement, paramIdx, d.keys.head)
            paramIdx += 1
            k += 1
          }
          statement.executeUpdate()
          i = j
        case Delete(_) =>
          val statement = statements.prepare(deleteSql(target))
          var j         = i
          while (j < n && events(j).isInstanceOf[Delete]) {
            val d = events(j).asInstanceOf[Delete]
            d.keys.zipWithIndex.foreach { case (kv, idx) => MySQLRowValueBinder.setParameter(statement, idx + 1, kv) }
            statement.addBatch()
            j += 1
          }
          statement.executeBatch()
          i = j
      }
    }
  }

  private def resolveTargetCached(connection: Connection, config: MySQLCdcApplyConfig, key: String): TargetTable = {
    val now    = System.currentTimeMillis()
    val cached = targetCache.get(key)
    if (cached != null && (now - cached._1) < MetadataCacheTtlMs) cached._2
    else {
      val resolved = TargetTableMetadata.resolveTarget(connection, config, targetTypeName)
      targetCache.put(key, (now, resolved))
      resolved
    }
  }

  private def validateGroupLedgerCached(connection: Connection, targetTable: String, key: String): Unit = {
    val now    = System.currentTimeMillis()
    val cached = groupLedgerCache.get(key)
    if (cached == null || (now - cached.longValue()) >= MetadataCacheTtlMs) {
      GroupLedgerStore.validateGroupLedger(connection, targetTable)
      groupLedgerCache.put(key, java.lang.Long.valueOf(now))
      ()
    }
  }

  private def invalidateMetadataCache(key: String): Unit = {
    targetCache.remove(key)
    groupLedgerCache.remove(key)
    ()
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

  private def parseEnvelope(json: String): MySQLCdcEnvelope = MySQLCdcEnvelope.parse(json) match {
    case Right(envelope) => envelope
    case Left(failure)   => throw new IllegalStateException(s"invalid CDC envelope: ${failure.message}")
  }

  private def exactField(value: JsObject, name: String, path: String): JsValue = {
    val matches = value.fields.collect { case (field, v) if field.equalsIgnoreCase(name) => v }.toVector
    if (matches.size != 1) throw new IllegalStateException(s"CDC $path must contain exactly one $name field")
    matches.head
  }

  private def conflictingLedger(batchId: String): IllegalStateException =
    new IllegalStateException(s"conflicting MySQL CDC ledger identity for batch $batchId")

  private def rollback(connection: Connection): Unit =
    if (connection != null)
      try connection.rollback()
      catch { case NonFatal(_) => () } // swallowed: rollback helper used while unwinding; the caller throws the original failure

  private def close(connection: Connection): Unit =
    if (connection != null)
      try connection.close()
      catch { case NonFatal(_) => () } // swallowed: close helper used in finally blocks; an unclosed connection is returned by the pool's own eviction

  private def safeLog(onLog: String => Unit, message: String): Unit =
    try onLog(message)
    catch { case NonFatal(_) => () } // swallowed: logging callback failure must never replace the error being reported

  private def using[A <: AutoCloseable, B](resource: A)(body: A => B): B =
    try body(resource)
    finally if (resource != null) resource.close()
}

object MySQLCdcApplyEngine {
  private val targetCache      = new ConcurrentHashMap[String, (Long, TargetTable)]()
  private val groupLedgerCache = new ConcurrentHashMap[String, java.lang.Long]()
  private val MetadataCacheTtlMs = 30000L

  final private[magic] class ConnectionCloseTracker {
    val openCount  = new AtomicInteger(0)
    val closeCount = new AtomicInteger(0)
    val closeError = new AtomicReference[Throwable]()
    def hasUnconfirmedClose: Boolean =
      openCount.get() > 0 && (closeCount.get() < openCount.get() || closeError.get() != null)
  }

  /**
   * Canonical evidence for one group, reduced to a fixed-length SHA-256 digest.
   *
   * The ledger is only ever asked "has this exact group already been applied?", i.e. equality, so keeping the
   * whole canonical JSON (`group` + `identity` + `targetTable`, measured at ~1.25 KiB per row and 550k rows
   * in the benchmark database) buys nothing but write amplification: every segment pays an off-page LONGTEXT
   * write for a payload that is stored and never read back except to compare. Hashing keeps the conflict
   * semantics identical while making the row 64 bytes.
   */
  private[cdc] def groupEvidenceCanonical(
      groupCanonicalJson: String,
      canonicalIdentity: String,
      quotedTargetTable: String): String =
    MySQLCdcGroup.hash(
      s"""{"group":$groupCanonicalJson,"identity":$canonicalIdentity,"targetTable":$quotedTargetTable}""")

  private[cdc] def cachedTargetCount: Int = targetCache.size()

  private[cdc] def clearMetadataCaches(): Unit = {
    targetCache.clear()
    groupLedgerCache.clear()
    LedgerRetentionGuard.clear()
  }

  private[cdc] def jdbcUrl(config: MySQLCdcApplyConfig): String =
    s"jdbc:mysql://${config.host}:${config.port}/${config.database}" +
      "?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&rewriteBatchedStatements=true&connectTimeout=5000&socketTimeout=30000"
}
