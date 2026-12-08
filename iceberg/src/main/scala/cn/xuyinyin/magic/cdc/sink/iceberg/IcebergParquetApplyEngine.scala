package cn.xuyinyin.magic.cdc.sink.iceberg

import cn.xuyinyin.magic.cdc.algebra.{CdcZSetBatchFolder, CoalescePhase}
import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcGroup, CdcGroupProtocol}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  BatchCommitResult,
  CdcCapturedBatch,
  CdcExecutionException,
  CdcMetrics,
  CdcOperation,
  Committed,
  ExecutionFailure
}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import spray.json._

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.UUID
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}

/**
 * Configuration for the Open Lakehouse Apache Iceberg v2 + Parquet `SinkApplyEngine` (`P8`).
 *
 * @param tableRootDir      filesystem / object-store staging root directory of the Iceberg v2 table
 * @param tableName         logical Iceberg table name
 * @param columns           ordered table column names
 * @param primaryKeyColumns ordered primary-key column names (mapped to Iceberg v2 `equality-ids` for Equality-Delete files)
 */
final case class IcebergSinkConfig(
    tableRootDir: Path,
    tableName: String,
    columns: Vector[String],
    primaryKeyColumns: Vector[String]) {
  require(columns.nonEmpty, "IcebergSinkConfig requires non-empty columns")
  require(
    primaryKeyColumns.nonEmpty && primaryKeyColumns.forall(columns.contains),
    "primaryKeyColumns must be a non-empty subset of columns"
  )
}

/**
 * Open Lakehouse `IcebergParquetApplyEngine` (`P8`, inspired by OLake & Apache Iceberg Format v2).
 *
 * Architectural highlights:
 *   1. **DBSP $\mathbb{Z}$-Set Pre-Folding (`P4` Integration)**: Coalesces hot-key updates and annihilates
 *      transient `Create(k) -> ... -> Delete(k)` cycles to $0_{\mathbb{Z}}$ before writing any Parquet bytes.
 *   2. **Iceberg v2 Row-Level Deletes**: Writes `PAR1` Parquet **Data Files** (`content = 0`) for folded
 *      `Create / Update` rows and **Equality-Delete Files** (`content = 2`, `equality-ids`) for `Delete / pk.d` keys.
 *   3. **XA-Free Atomic Catalog Commit (Assumption A6 without an RDBMS)**: Embeds deterministic `group_ledger`
 *      SHA-256 receipts inside Iceberg Snapshot Summary metadata (`pekko.cdc.*`) and commits `v<N>.metadata.json`
 *      via optimistic concurrency CAS on `metadata/version-hint.text` (`ATOMIC_MOVE`).
 */
final class IcebergParquetApplyEngine(
    val config: IcebergSinkConfig,
    explicitProtocol: Option[CdcGroupProtocol] = None)
    extends SinkApplyEngine {

  private val commitLock  = new AnyRef
  private val metadataDir = config.tableRootDir.resolve("metadata")
  private val dataDir     = config.tableRootDir.resolve("data")
  private val hintPath    = metadataDir.resolve("version-hint.text")
  private val ledgerPath  = metadataDir.resolve("pekko-cdc-ledger-v2.json")

  private val equalityFieldIds: Vector[Int] =
    config.primaryKeyColumns.map(pk => config.columns.indexOf(pk) + 1)

  initializeIfAbsent()

  private def initializeIfAbsent(): Unit = commitLock.synchronized {
    Files.createDirectories(metadataDir)
    Files.createDirectories(dataDir)
    if (!Files.exists(hintPath)) {
      val schemaFields = config.columns.zipWithIndex.map { case (col, idx) =>
        JsObject(
          "id"       -> JsNumber(idx + 1),
          "name"     -> JsString(col),
          "required" -> JsBoolean(config.primaryKeyColumns.contains(col)),
          "type"     -> JsString("string")
        )
      }
      val v1Meta = JsObject(
        "format-version"       -> JsNumber(2),
        "table-uuid"           -> JsString(UUID.randomUUID().toString),
        "location"             -> JsString(config.tableRootDir.toAbsolutePath.toString),
        "last-sequence-number" -> JsNumber(0),
        "last-updated-ms"      -> JsNumber(System.currentTimeMillis()),
        "last-column-id"       -> JsNumber(config.columns.size),
        "current-schema-id"    -> JsNumber(0),
        "schemas" -> JsArray(
          JsObject(
            "type"                  -> JsString("struct"),
            "schema-id"             -> JsNumber(0),
            "identifier-field-ids"  -> JsArray(equalityFieldIds.map(JsNumber(_))),
            "fields"                -> JsArray(schemaFields)
          )
        ),
        "current-snapshot-id" -> JsNumber(-1),
        "snapshots"           -> JsArray(),
        "manifests"           -> JsArray()
      )
      Files.write(metadataDir.resolve("v1.metadata.json"), v1Meta.prettyPrint.getBytes(StandardCharsets.UTF_8))
      Files.write(ledgerPath, JsObject().compactPrint.getBytes(StandardCharsets.UTF_8))
      Files.write(hintPath, "1".getBytes(StandardCharsets.UTF_8))
      ()
    }
  }

  private def resolveProtocol(batch: CdcCapturedBatch): CdcGroupProtocol =
    explicitProtocol.getOrElse {
      val fields = batch.cursor.upperBound.parseJson.asJsObject.fields
      val pVal   = fields.getOrElse("groupProtocol", throw new IllegalArgumentException("missing groupProtocol"))
      CdcGroupProtocol.parse(pVal)
    }

  private def readCurrentVersion(): Int =
    new String(Files.readAllBytes(hintPath), StandardCharsets.UTF_8).trim.toInt

  private def loadLedgerMap(): Map[String, String] =
    if (!Files.exists(ledgerPath)) Map.empty
    else
      new String(Files.readAllBytes(ledgerPath), StandardCharsets.UTF_8).parseJson.asJsObject.fields.map {
        case (gid, JsString(hash)) => gid -> hash
        case (gid, other)          => gid -> other.compactPrint
      }

  override def commit(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] = Future {
    commitLock.synchronized {
      val proto       = resolveProtocol(batch)
      val groups      = batch.rows.map(CdcGroup.parse(_, proto))
      val totalEvents = groups.iterator.map(_.members.size.toLong).sum
      val checkpoint = BatchCheckpoint(
        batch.sourceNodeId,
        batch.partitionId,
        batch.batchSequence,
        batch.batchId,
        batch.cursor.toSourceCursor,
        totalEvents,
        totalEvents
      )

      if (groups.isEmpty) Committed(checkpoint)
      else {
        val baseVersion       = readCurrentVersion()
        val existingLedger    = loadLedgerMap()
        val identityCanonical = CdcGroup.canonical(batch.cursor.upperBound.parseJson)
        val unapplied         = Vector.newBuilder[(CdcGroup, String)]

        groups.foreach { g =>
          val evHash = CdcGroup.hash(
            CdcGroup.canonical(
              JsObject(
                "group"       -> g.canonicalJson.parseJson,
                "identity"    -> identityCanonical.parseJson,
                "targetTable" -> JsString(config.tableName)
              )
            )
          )
          existingLedger.get(g.groupId) match {
            case Some(recorded) =>
              if (recorded != evHash) {
                throw new CdcExecutionException(
                  ExecutionFailure(
                    ExecutionFailure.ProtocolConflict,
                    "iceberg-ledger-conflict",
                    Some(batch.batchId),
                    releaseConfirmed = true),
                  new IllegalStateException(s"Iceberg snapshot ledger evidence mismatch for ${g.groupId}")
                )
              }
            case None =>
              unapplied += (g -> evHash)
          }
        }

        val pending = unapplied.result()
        if (pending.isEmpty) AlreadyCommitted(checkpoint)
        else {
          val rawEnvs         = pending.flatMap(_._1.members.map(_._2))
          val (folded, stats) = CdcZSetBatchFolder.foldWithStats(rawEnvs, CoalescePhase.Streaming)
          CdcMetrics.recordZSetCoalesced(stats.coalescedSaved, stats.zeroAnnihilatedKeys)

          val deleteRows = folded.collect { case e if e.op == CdcOperation.Delete => e.key }
          val upsertRows = folded.collect {
            case e if e.op != CdcOperation.Delete => e.after.getOrElse(e.key)
          }

          val nextVersion = baseVersion + 1
          val prevMetaObj = new String(
            Files.readAllBytes(metadataDir.resolve(s"v$baseVersion.metadata.json")),
            StandardCharsets.UTF_8).parseJson.asJsObject
          val nextSeqNum = prevMetaObj.fields("last-sequence-number").asInstanceOf[JsNumber].value.toLong + 1L
          val snapshotId = System.currentTimeMillis() * 1000L + (nextSeqNum % 1000L)

          val manifestEntries = Vector.newBuilder[JsObject]

          if (deleteRows.nonEmpty) {
            val eqPath = dataDir.resolve(s"eq-del-s$nextSeqNum-${UUID.randomUUID().toString.take(8)}.parquet")
            val fBytes = MiniParquetCodec.writeParquetFile(
              eqPath,
              config.primaryKeyColumns,
              deleteRows,
              Map(
                "iceberg.content"      -> "EQUALITY_DELETES",
                "iceberg.equality-ids" -> equalityFieldIds.mkString(",")
              )
            )
            manifestEntries += JsObject(
              "content"         -> JsNumber(2), // Iceberg v2 EQUALITY_DELETES
              "sequence-number" -> JsNumber(nextSeqNum),
              "file-path"       -> JsString(config.tableRootDir.relativize(eqPath).toString),
              "file-format"     -> JsString("PARQUET"),
              "record-count"    -> JsNumber(deleteRows.size),
              "file-size-bytes" -> JsNumber(fBytes),
              "equality-ids"    -> JsArray(equalityFieldIds.map(JsNumber(_)))
            )
          }

          if (upsertRows.nonEmpty) {
            val dataPath = dataDir.resolve(s"data-s$nextSeqNum-${UUID.randomUUID().toString.take(8)}.parquet")
            val fBytes = MiniParquetCodec.writeParquetFile(
              dataPath,
              config.columns,
              upsertRows,
              Map("iceberg.content" -> "DATA")
            )
            manifestEntries += JsObject(
              "content"         -> JsNumber(0), // Iceberg v2 DATA
              "sequence-number" -> JsNumber(nextSeqNum),
              "file-path"       -> JsString(config.tableRootDir.relativize(dataPath).toString),
              "file-format"     -> JsString("PARQUET"),
              "record-count"    -> JsNumber(upsertRows.size),
              "file-size-bytes" -> JsNumber(fBytes)
            )
          }

          val updatedLedger = existingLedger ++ pending.map { case (g, h) => g.groupId -> h }
          val ledgerDigest  = CdcGroup.hash(JsObject(pending.map { case (g, h) => g.groupId -> JsString(h) }.toMap).compactPrint)

          val snapSummary = JsObject(
            "operation"                    -> JsString(if (deleteRows.nonEmpty) "overwrite" else "append"),
            "pekko.cdc.subscription-id"    -> JsString(subscriptionId),
            "pekko.cdc.execution-id"       -> JsString(executionId),
            "pekko.cdc.batch-seq"          -> JsString(batch.batchSequence.toString),
            "pekko.cdc.cursor"             -> JsString(batch.cursor.upperBound),
            "pekko.cdc.ledger-digest"      -> JsString(ledgerDigest),
            "pekko.cdc.added-data-rows"    -> JsString(upsertRows.size.toString),
            "pekko.cdc.added-eq-deletes"   -> JsString(deleteRows.size.toString),
            "pekko.cdc.zset-annihilated"   -> JsString(stats.zeroAnnihilatedKeys.toString)
          )

          val snapObj = JsObject(
            "snapshot-id"     -> JsNumber(snapshotId),
            "sequence-number" -> JsNumber(nextSeqNum),
            "timestamp-ms"    -> JsNumber(System.currentTimeMillis()),
            "summary"         -> snapSummary
          )

          val prevSnaps     = prevMetaObj.fields("snapshots").asInstanceOf[JsArray].elements
          val prevManifests = prevMetaObj.fields("manifests").asInstanceOf[JsArray].elements
          val nextMetaObj = JsObject(
            prevMetaObj.fields ++ Map(
              "last-sequence-number" -> JsNumber(nextSeqNum),
              "last-updated-ms"      -> JsNumber(System.currentTimeMillis()),
              "current-snapshot-id"  -> JsNumber(snapshotId),
              "snapshots"            -> JsArray(prevSnaps :+ snapObj),
              "manifests"            -> JsArray(prevManifests ++ manifestEntries.result())
            )
          )

          // Optimistic concurrency CAS verification before atomic `version-hint.text` swap
          if (readCurrentVersion() != baseVersion) {
            throw new CdcExecutionException(
              ExecutionFailure(ExecutionFailure.Transient, "iceberg-cas-conflict", Some(batch.batchId)),
              new IllegalStateException(s"Iceberg optimistic concurrency conflict on v$baseVersion")
            )
          }

          val nextMetaPath = metadataDir.resolve(s"v$nextVersion.metadata.json")
          Files.write(nextMetaPath, nextMetaObj.prettyPrint.getBytes(StandardCharsets.UTF_8))

          val tmpLedger = metadataDir.resolve(s"ledger-$nextVersion.tmp")
          Files.write(
            tmpLedger,
            JsObject(updatedLedger.map { case (k, v) => k -> JsString(v) }).compactPrint.getBytes(StandardCharsets.UTF_8))
          Files.move(tmpLedger, ledgerPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)

          val tmpHint = metadataDir.resolve(s"version-hint-$nextVersion.tmp")
          Files.write(tmpHint, nextVersion.toString.getBytes(StandardCharsets.UTF_8))
          Files.move(tmpHint, hintPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)

          Committed(checkpoint)
        }
      }
    }
  }(ec)

  /** Reads the active Iceberg v2 metadata JSON (`metadata/v<current>.metadata.json`). */
  def currentMetadataJson(): JsObject = commitLock.synchronized {
    val v = readCurrentVersion()
    new String(Files.readAllBytes(metadataDir.resolve(s"v$v.metadata.json")), StandardCharsets.UTF_8).parseJson.asJsObject
  }

  /**
   * Replays all committed Iceberg v2 Data Parquet files (`content = 0`) and Equality-Delete Parquet files
   * (`content = 2`) in `sequence-number` order to materialize the current Lakehouse table snapshot.
   */
  def materializeTableState(): Map[String, JsObject] = commitLock.synchronized {
    val meta      = currentMetadataJson()
    val manifests = meta.fields("manifests").asInstanceOf[JsArray].elements.map(_.asJsObject)
    val state     = mutable.LinkedHashMap.empty[String, JsObject]

    manifests.foreach { entry =>
      val content  = entry.fields("content").asInstanceOf[JsNumber].value.toInt
      val relPath  = entry.fields("file-path").asInstanceOf[JsString].value
      val fullPath = config.tableRootDir.resolve(relPath)
      if (content == 2) {
        val delKeys = MiniParquetCodec.readParquetFile(fullPath, config.primaryKeyColumns)
        delKeys.foreach { kObj =>
          state.remove(CdcGroup.canonical(kObj))
        }
      } else {
        val dataRows = MiniParquetCodec.readParquetFile(fullPath, config.columns)
        dataRows.foreach { rObj =>
          val pkObj = JsObject(config.primaryKeyColumns.map(pk => pk -> rObj.fields.getOrElse(pk, JsNull)).toMap)
          state.put(CdcGroup.canonical(pkObj), rObj)
        }
      }
    }
    state.toMap
  }
}
