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

import java.nio.channels.{FileChannel, OverlappingFileLockException}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}
import java.util.UUID
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, blocking}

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
 * Experimental local-filesystem Lakehouse prototype (`P8`, modeled on Apache Iceberg v2 concepts).
 *
 * Current scope and known interoperability gaps (see `docs/releases/v2.0-four-tracks-assessment.md`):
 *   1. **DBSP Z-Set Pre-Folding (`P4` Integration)**: Coalesces hot-key updates and annihilates
 *      transient `Create(k) -> ... -> Delete(k)` cycles before writing Parquet bytes.
 *   2. **Prototype Parquet & Metadata Layout**: Writes `PAR1` data and equality-delete files via
 *      [[MiniParquetCodec]] (`REQUIRED` `BYTE_ARRAY` strings with a custom null sentinel and no Parquet
 *      `field_id`s) and publishes a custom JSON `manifests` array via local `version-hint.text`.
 *      It does **not** emit official Apache Iceberg Avro manifest-lists/manifests, partition/sort specs,
 *      or Catalog CAS commits, so standard Iceberg readers (e.g., DuckDB `iceberg_scan`, Spark, Trino)
 *      cannot load tables produced by this prototype.
 */
final class IcebergParquetApplyEngine(
    val config: IcebergSinkConfig,
    explicitProtocol: Option[CdcGroupProtocol] = None)
    extends SinkApplyEngine {

  private val metadataDir                                      = config.tableRootDir.resolve("metadata")
  private val dataDir                                          = config.tableRootDir.resolve("data")
  private val hintPath                                         = metadataDir.resolve("version-hint.text")
  private val legacyLedgerPath                                 = metadataDir.resolve("pekko-cdc-ledger-v2.json")
  private val ledgerBaseProperty                               = "pekko.cdc.ledger-base-version"
  private var cachedLedger: Option[(Int, Map[String, String])] = None

  private lazy val commitLock = IcebergParquetApplyEngine.writerLock(metadataDir.toRealPath())

  private val equalityFieldIds: Vector[Int] =
    config.primaryKeyColumns.map(pk => config.columns.indexOf(pk) + 1)

  initializeIfAbsent()

  private def withWriterLock[A](operation: => A): A = commitLock.synchronized {
    val channel = FileChannel.open(
      metadataDir.resolve("pekko-cdc-writer.lock"),
      StandardOpenOption.CREATE,
      StandardOpenOption.WRITE)
    try {
      val lock =
        try Option(channel.tryLock())
        catch { case _: OverlappingFileLockException => None }
      val acquired = lock.getOrElse(
        throw new CdcExecutionException(
          ExecutionFailure(ExecutionFailure.Transient, "iceberg-writer-busy"),
          new IllegalStateException("another writer is publishing an Iceberg snapshot")))
      try operation
      finally acquired.release()
    } finally channel.close()
  }

  private def initializeIfAbsent(): Unit = {
    Files.createDirectories(metadataDir)
    Files.createDirectories(dataDir)
    if (!Files.exists(hintPath)) withWriterLock {
      if (!Files.exists(hintPath)) initializeTable()
    }
  }

  private def initializeTable(): Unit = {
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
          "type"                 -> JsString("struct"),
          "schema-id"            -> JsNumber(0),
          "identifier-field-ids" -> JsArray(equalityFieldIds.map(JsNumber(_))),
          "fields"               -> JsArray(schemaFields)
        )
      ),
      "current-snapshot-id" -> JsNumber(-1),
      "snapshots"           -> JsArray(),
      "manifests"           -> JsArray()
    )
    writeAtomically(versionPath(1), v1Meta.prettyPrint)
    publishVersion(1)
  }

  private def resolveProtocol(batch: CdcCapturedBatch): CdcGroupProtocol =
    explicitProtocol.getOrElse {
      val fields = batch.cursor.upperBound.parseJson.asJsObject.fields
      val pVal   = fields.getOrElse("groupProtocol", throw new IllegalArgumentException("missing groupProtocol"))
      CdcGroupProtocol.parse(pVal)
    }

  private def readCurrentVersion(): Int =
    new String(Files.readAllBytes(hintPath), StandardCharsets.UTF_8).trim.toInt

  private def versionPath(version: Int): Path = metadataDir.resolve(s"v$version.metadata.json")

  private def readJson(path: Path): JsObject =
    new String(Files.readAllBytes(path), StandardCharsets.UTF_8).parseJson.asJsObject

  private def properties(metadata: JsObject): JsObject =
    metadata.fields.getOrElse("properties", JsObject()).asJsObject

  private def ledgerFile(version: Int): String = s"pekko-cdc-ledger-$version.json"

  private def ledgerBase(metadata: JsObject): Option[Int] =
    properties(metadata).fields.get(ledgerBaseProperty).map {
      case JsString(value) => value.toInt
      case _               => throw new IllegalStateException("invalid Iceberg ledger base version")
    }

  private def readLedger(path: Path): Map[String, String] =
    readJson(path).fields.map {
      case (gid, JsString(hash)) => gid -> hash
      case (gid, other)          => gid -> other.compactPrint
    }

  private def loadLedgerMap(version: Int, base: Option[Int]): Map[String, String] =
    base match {
      case Some(start) =>
        require(start >= 2 && start <= version, "Iceberg ledger does not match the active snapshot version")
        val (loadedVersion, loaded) =
          cachedLedger
            .filter { case (v, _) => v >= start && v <= version }
            .getOrElse((start - 1, Map.empty[String, String]))
        val ledger = ((loadedVersion + 1) to version).foldLeft(loaded) { (entries, v) =>
          entries ++ readLedger(metadataDir.resolve(ledgerFile(v)))
        }
        cachedLedger = Some(version -> ledger)
        ledger
      case None if version == 1 => Map.empty
      case None                 =>
        // The legacy writer updated one shared ledger before publishing its snapshot.
        // A staged legacy successor makes that ledger ambiguous. Stop before trusting it.
        val successor = versionPath(version + 1)
        require(
          !Files.exists(successor) || ledgerBase(readJson(successor)).nonEmpty,
          "Iceberg legacy ledger may include an unpublished snapshot")
        readLedger(legacyLedgerPath)
    }

  private def writeAtomically(path: Path, content: String): Unit = {
    val temp = path.resolveSibling(path.getFileName.toString + ".tmp")
    Files.write(temp, content.getBytes(StandardCharsets.UTF_8))
    Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    ()
  }

  private def publishVersion(version: Int): Unit = {
    val tmpHint = metadataDir.resolve(s"version-hint-$version.tmp")
    Files.write(tmpHint, version.toString.getBytes(StandardCharsets.UTF_8))
    Files.move(tmpHint, hintPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    ()
  }

  override def commit(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] = Future(blocking {
    withWriterLock {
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
        val baseVersion        = readCurrentVersion()
        val prevMetaObj        = readJson(versionPath(baseVersion))
        val previousLedgerBase = ledgerBase(prevMetaObj)
        val existingLedger     = loadLedgerMap(baseVersion, previousLedgerBase)
        val identityCanonical  = CdcGroup.canonical(batch.cursor.upperBound.parseJson)
        val unapplied          = Vector.newBuilder[(CdcGroup, String)]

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
          val nextSeqNum  = prevMetaObj.fields("last-sequence-number").asInstanceOf[JsNumber].value.toLong + 1L
          val snapshotId  = System.currentTimeMillis() * 1000L + (nextSeqNum % 1000L)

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

          val newReceipts   = pending.map { case (g, hash) => g.groupId -> hash }.toMap
          val updatedLedger = existingLedger ++ newReceipts
          val ledgerDigest =
            CdcGroup.hash(JsObject(pending.map { case (g, h) => g.groupId -> JsString(h) }.toMap).compactPrint)

          val snapSummary = JsObject(
            "operation"                  -> JsString(if (deleteRows.nonEmpty) "overwrite" else "append"),
            "pekko.cdc.subscription-id"  -> JsString(subscriptionId),
            "pekko.cdc.execution-id"     -> JsString(executionId),
            "pekko.cdc.batch-seq"        -> JsString(batch.batchSequence.toString),
            "pekko.cdc.cursor"           -> JsString(batch.cursor.upperBound),
            "pekko.cdc.ledger-digest"    -> JsString(ledgerDigest),
            "pekko.cdc.added-data-rows"  -> JsString(upsertRows.size.toString),
            "pekko.cdc.added-eq-deletes" -> JsString(deleteRows.size.toString),
            "pekko.cdc.zset-annihilated" -> JsString(stats.zeroAnnihilatedKeys.toString)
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
              "properties" -> JsObject(properties(prevMetaObj).fields +
                (ledgerBaseProperty -> JsString(previousLedgerBase.getOrElse(nextVersion).toString))),
              "last-sequence-number" -> JsNumber(nextSeqNum),
              "last-updated-ms"      -> JsNumber(System.currentTimeMillis()),
              "current-snapshot-id"  -> JsNumber(snapshotId),
              "snapshots"            -> JsArray(prevSnaps :+ snapObj),
              "manifests"            -> JsArray(prevManifests ++ manifestEntries.result())
            )
          )

          // Store a baseline once for legacy tables, then just the new receipts per version.
          val receipts   = if (previousLedgerBase.isEmpty) updatedLedger else newReceipts
          val nextLedger = JsObject(receipts.map { case (gid, hash) => gid -> JsString(hash) })
          writeAtomically(metadataDir.resolve(ledgerFile(nextVersion)), nextLedger.compactPrint)
          writeAtomically(versionPath(nextVersion), nextMetaObj.prettyPrint)
          publishVersion(nextVersion)
          cachedLedger = Some(nextVersion -> updatedLedger)

          Committed(checkpoint)
        }
      }
    }
  })(ec)

  /** Reads the active Iceberg v2 metadata JSON (`metadata/v<current>.metadata.json`). */
  def currentMetadataJson(): JsObject = readJson(versionPath(readCurrentVersion()))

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

private object IcebergParquetApplyEngine {
  // Serialize local instances opening the same lock file before asking the OS for the interprocess lock.
  private val writerLocks = Array.fill(64)(new AnyRef)

  def writerLock(dir: Path): AnyRef = writerLocks(Math.floorMod(dir.hashCode(), writerLocks.length))
}
