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
import org.apache.hadoop.conf.Configuration
import org.apache.iceberg.data.parquet.GenericParquetWriter
import org.apache.iceberg.data.{GenericRecord, IcebergGenerics, Record}
import org.apache.iceberg.deletes.EqualityDeleteWriter
import org.apache.iceberg.hadoop.HadoopTables
import org.apache.iceberg.io.DataWriter
import org.apache.iceberg.parquet.{Parquet, ParquetValueWriter}
import org.apache.iceberg.types.{Type, Types}
import org.apache.iceberg.{DataFile, DeleteFile, PartitionSpec, Schema, Snapshot, Table, TableProperties}
import org.apache.parquet.schema.MessageType
import spray.json._

import java.nio.channels.{FileChannel, OverlappingFileLockException}
import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.UUID
import java.util.function.{Function => JFunction}
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.jdk.CollectionConverters._

/**
 * Supported Iceberg primitive column types for [[StandardIcebergV2Config]].
 */
sealed trait IcebergColumnType extends Product with Serializable {
  def toIcebergType: Type
}

object IcebergColumnType {
  case object LongType extends IcebergColumnType {
    override def toIcebergType: Type = Types.LongType.get()
  }
  case object IntType extends IcebergColumnType {
    override def toIcebergType: Type = Types.IntegerType.get()
  }
  case object StringType extends IcebergColumnType {
    override def toIcebergType: Type = Types.StringType.get()
  }
  case object DoubleType extends IcebergColumnType {
    override def toIcebergType: Type = Types.DoubleType.get()
  }
  case object FloatType extends IcebergColumnType {
    override def toIcebergType: Type = Types.FloatType.get()
  }
  case object BooleanType extends IcebergColumnType {
    override def toIcebergType: Type = Types.BooleanType.get()
  }
  final case class DecimalType(precision: Int, scale: Int) extends IcebergColumnType {
    require(precision > 0 && precision <= 38, s"Decimal precision must be in 1..38, got $precision")
    require(scale >= 0 && scale <= precision, s"Decimal scale must be in 0..$precision, got $scale")
    override def toIcebergType: Type = Types.DecimalType.of(precision, scale)
  }
}

/**
 * Typed column definition mapped to an Apache Iceberg v2 `NestedField` with stable 1-based `field_id`.
 *
 * @param name       column name
 * @param columnType primitive Iceberg column type
 * @param nullable   whether SQL `NULL` is permitted (always forced to `false` for primary-key columns)
 */
final case class IcebergColumnDef(
    name: String,
    columnType: IcebergColumnType,
    nullable: Boolean = true) {
  require(name.nonEmpty, "IcebergColumnDef requires a non-empty column name")
}

/**
 * Configuration for the official Apache Iceberg v2 `SinkApplyEngine` ([[StandardIcebergV2ApplyEngine]]).
 *
 * @param tableRootDir      local or Hadoop-compatible root directory of the Iceberg v2 table
 * @param tableName         logical Iceberg table name recorded in table properties and ledger digests
 * @param columns           ordered typed column definitions (assigned stable 1-based Iceberg `field_id`s)
 * @param primaryKeyColumns ordered primary-key column names (stored as Iceberg `identifier-field-ids` and used as Equality-Delete keys)
 * @param overwriteOnCreate when `true`, emits Equality-Delete keys for `Create`/`Read` rows as well when prior snapshots exist
 */
final case class StandardIcebergV2Config(
    tableRootDir: Path,
    tableName: String,
    columns: Vector[IcebergColumnDef],
    primaryKeyColumns: Vector[String],
    overwriteOnCreate: Boolean = false) {
  require(tableName.nonEmpty, "StandardIcebergV2Config requires a non-empty tableName")
  require(columns.nonEmpty, "StandardIcebergV2Config requires non-empty columns")
  require(columns.map(_.name).distinct.size == columns.size, "StandardIcebergV2Config column names must be unique")
  require(
    primaryKeyColumns.nonEmpty && primaryKeyColumns.forall(pk => columns.exists(_.name == pk)),
    "primaryKeyColumns must be a non-empty subset of columns"
  )
}

object StandardIcebergV2Config {

  /** Builds a string-typed [[StandardIcebergV2Config]] from an existing [[IcebergSinkConfig]]. */
  def fromLegacyConfig(
      legacy: IcebergSinkConfig,
      overwriteOnCreate: Boolean = false): StandardIcebergV2Config = {
    val pkSet = legacy.primaryKeyColumns.toSet
    StandardIcebergV2Config(
      tableRootDir = legacy.tableRootDir,
      tableName = legacy.tableName,
      columns = legacy.columns.map(c => IcebergColumnDef(c, IcebergColumnType.StringType, nullable = !pkSet.contains(c))),
      primaryKeyColumns = legacy.primaryKeyColumns,
      overwriteOnCreate = overwriteOnCreate
    )
  }
}

/**
 * Production-grade Apache Iceberg v2 `SinkApplyEngine` powered by official `org.apache.iceberg` libraries.
 *
 * Capabilities and interoperability guarantees:
 *   1. **Official Apache Iceberg v2 Table Format (`format-version = 2`)**: Uses `HadoopTables` to emit standard
 *      `metadata/v*.metadata.json`, Avro `snap-*.avro` manifest-lists, and Avro `*-m*.avro` manifest files readable
 *      by DuckDB (`iceberg_scan`), Apache Spark, Trino, Flink, and PyIceberg.
 *   2. **Real Typed Parquet Data Files (`content = 0`)**: Uses `Parquet.writeData(...).forTable(table)` with
 *      `GenericParquetWriter.buildWriter`, writing genuine Parquet `field_id`s, native primitive types, and real
 *      SQL `NULL` definition levels (never a sentinel string).
 *   3. **Real Iceberg v2 Equality-Delete Files (`content = 2`)**: Uses `Parquet.writeDeletes(...).forTable(table)`
 *      with `equalityFieldIds` and `rowSchema(pkSchema)` for `Update`, `Delete`, and optional `Create` overwrites.
 *   4. **Atomic `RowDelta` Commits & Idempotent `CommitUnknown` Replay**: Commits data files and equality-delete
 *      files in a single `table.newRowDelta()` transaction, stamping snapshot summary properties
 *      (`pekko.cdc.group_ids`, `pekko.cdc.group_ids_sha256`, `pekko.cdc.ledger_receipts`). Before writing any file,
 *      existing Iceberg snapshot summaries are inspected so replayed batches return [[AlreadyCommitted]] with zero
 *      duplicate Parquet files and zero new snapshots.
 */
final class StandardIcebergV2ApplyEngine(
    val config: StandardIcebergV2Config,
    explicitProtocol: Option[CdcGroupProtocol] = None,
    hadoopConf: Configuration = new Configuration())
    extends SinkApplyEngine {

  private val tableLocation: String = config.tableRootDir.toAbsolutePath.normalize().toString
  private val tables: HadoopTables  = new HadoopTables(hadoopConf)
  private val lockFilePath: Path    = config.tableRootDir.toAbsolutePath.normalize().resolve(".pekko-cdc-writer.lock")
  private val pkSet: Set[String]    = config.primaryKeyColumns.toSet

  private lazy val commitLock: AnyRef =
    StandardIcebergV2ApplyEngine.writerLock(config.tableRootDir.toAbsolutePath.normalize())

  private val table: Table = initializeOrLoadTable()

  private val pkSchema: Schema = table.schema().select(config.primaryKeyColumns: _*)

  private val pkFieldIds: Array[Int] =
    config.primaryKeyColumns.map(pk => table.schema().findField(pk).fieldId()).toArray

  private val writerFunc: JFunction[MessageType, ParquetValueWriter[_]] =
    (fileSchema: MessageType) => GenericParquetWriter.buildWriter(fileSchema)

  private def buildInitialSchema(): Schema = {
    val fields = config.columns.zipWithIndex.map { case (col, idx) =>
      val fieldId  = idx + 1
      val required = pkSet.contains(col.name) || !col.nullable
      if (required) Types.NestedField.required(fieldId, col.name, col.columnType.toIcebergType)
      else Types.NestedField.optional(fieldId, col.name, col.columnType.toIcebergType)
    }
    val identifierIds: java.util.Set[Integer] = config.primaryKeyColumns
      .map(pk => Integer.valueOf(config.columns.indexWhere(_.name == pk) + 1))
      .toSet
      .asJava
    new Schema(fields.asJava, identifierIds)
  }

  private def withWriterLock[A](operation: => A): A = commitLock.synchronized {
    Files.createDirectories(config.tableRootDir.toAbsolutePath.normalize())
    val channel = FileChannel.open(
      lockFilePath,
      StandardOpenOption.CREATE,
      StandardOpenOption.WRITE
    )
    try {
      val lock =
        try Option(channel.tryLock())
        catch { case _: OverlappingFileLockException => None }
      val acquired = lock.getOrElse(
        throw new CdcExecutionException(
          ExecutionFailure(ExecutionFailure.Transient, "iceberg-writer-busy"),
          new IllegalStateException("another writer is committing to the Iceberg v2 table")
        )
      )
      try operation
      finally acquired.release()
    } finally channel.close()
  }

  private def initializeOrLoadTable(): Table = withWriterLock {
    if (tables.exists(tableLocation)) {
      tables.load(tableLocation)
    } else {
      val schema = buildInitialSchema()
      val props = Map(
        TableProperties.FORMAT_VERSION      -> "2",
        TableProperties.DEFAULT_FILE_FORMAT -> "parquet",
        "pekko.cdc.table-name"              -> config.tableName
      ).asJava
      tables.create(schema, PartitionSpec.unpartitioned(), props, tableLocation)
    }
  }

  private def resolveProtocol(batch: CdcCapturedBatch): CdcGroupProtocol =
    explicitProtocol.getOrElse {
      val fields = batch.cursor.upperBound.parseJson.asJsObject.fields
      val pVal   = fields.getOrElse("groupProtocol", throw new IllegalArgumentException("missing groupProtocol"))
      CdcGroupProtocol.parse(pVal)
    }

  private def loadCommittedReceipts(activeTable: Table): (Map[String, String], Set[String]) = {
    val receipts = mutable.HashMap.empty[String, String]
    val groupIds = mutable.HashSet.empty[String]
    activeTable.snapshots().asScala.foreach { snapshot =>
      val summary = snapshot.summary()
      if (summary != null) {
        Option(summary.get(StandardIcebergV2ApplyEngine.SummaryLedgerReceipts)).foreach { raw =>
          raw.parseJson.asJsObject.fields.foreach {
            case (gid, JsString(hash)) =>
              receipts.put(gid, hash)
              groupIds.add(gid)
            case (gid, other) =>
              receipts.put(gid, other.compactPrint)
              groupIds.add(gid)
          }
        }
        Option(summary.get(StandardIcebergV2ApplyEngine.SummaryGroupIds)).foreach { raw =>
          raw.split(",").iterator.map(_.trim).filter(_.nonEmpty).foreach(groupIds.add)
        }
      }
    }
    (receipts.toMap, groupIds.toSet)
  }

  private def writeDataFile(activeTable: Table, rows: Vector[JsObject]): DataFile = {
    val schema = activeTable.schema()
    writeRecordsToDataFile(activeTable, rows.map(jsonToRecord(_, schema)))
  }

  private def writeRecordsToDataFile(activeTable: Table, records: Vector[Record]): DataFile = {
    val dataLocation = activeTable.locationProvider().newDataLocation(s"data-${UUID.randomUUID()}.parquet")
    val outFile      = activeTable.io().newOutputFile(dataLocation)
    val writer: DataWriter[Record] = Parquet
      .writeData(outFile)
      .forTable(activeTable)
      .createWriterFunc(writerFunc)
      .build[Record]()
    var closed = false
    try {
      records.foreach(writer.write)
      writer.close()
      closed = true
      writer.toDataFile()
    } finally {
      if (!closed) {
        writer.close()
      }
    }
  }

  private def writeEqualityDeleteFile(activeTable: Table, keys: Vector[JsObject]): DeleteFile = {
    val delLocation = activeTable.locationProvider().newDataLocation(s"eq-del-${UUID.randomUUID()}.parquet")
    val outFile     = activeTable.io().newOutputFile(delLocation)
    val writer: EqualityDeleteWriter[Record] = Parquet
      .writeDeletes(outFile)
      .forTable(activeTable)
      .equalityFieldIds(pkFieldIds: _*)
      .rowSchema(pkSchema)
      .createWriterFunc(writerFunc)
      .buildEqualityWriter[Record]()
    var closed = false
    try {
      keys.foreach { keyObj =>
        writer.write(jsonToRecord(keyObj, pkSchema))
      }
      writer.close()
      closed = true
      writer.toDeleteFile()
    } finally {
      if (!closed) {
        writer.close()
      }
    }
  }

  private def jsonToRecord(obj: JsObject, schema: Schema): GenericRecord = {
    val record = GenericRecord.create(schema)
    schema.columns().asScala.foreach { field =>
      val raw = obj.fields.getOrElse(field.name(), JsNull)
      record.setField(field.name(), jsValueToIceberg(raw, field))
    }
    record
  }

  private def jsValueToIceberg(value: JsValue, field: Types.NestedField): AnyRef = value match {
    case JsNull =>
      if (field.isRequired) {
        throw new IllegalArgumentException(s"Required Iceberg field '${field.name()}' cannot be null")
      }
      null
    case nonNull =>
      field.`type`() match {
        case _: Types.LongType =>
          nonNull match {
            case JsNumber(n) => java.lang.Long.valueOf(n.toLongExact)
            case JsString(s) => java.lang.Long.valueOf(s.toLong)
            case other =>
              throw new IllegalArgumentException(s"Cannot convert $other to Iceberg Long for field '${field.name()}'")
          }
        case _: Types.IntegerType =>
          nonNull match {
            case JsNumber(n) => java.lang.Integer.valueOf(n.toIntExact)
            case JsString(s) => java.lang.Integer.valueOf(s.toInt)
            case other =>
              throw new IllegalArgumentException(s"Cannot convert $other to Iceberg Int for field '${field.name()}'")
          }
        case _: Types.DoubleType =>
          nonNull match {
            case JsNumber(n) => java.lang.Double.valueOf(n.toDouble)
            case JsString(s) => java.lang.Double.valueOf(s.toDouble)
            case other =>
              throw new IllegalArgumentException(s"Cannot convert $other to Iceberg Double for field '${field.name()}'")
          }
        case _: Types.FloatType =>
          nonNull match {
            case JsNumber(n) => java.lang.Float.valueOf(n.toFloat)
            case JsString(s) => java.lang.Float.valueOf(s.toFloat)
            case other =>
              throw new IllegalArgumentException(s"Cannot convert $other to Iceberg Float for field '${field.name()}'")
          }
        case _: Types.BooleanType =>
          nonNull match {
            case JsBoolean(b) => java.lang.Boolean.valueOf(b)
            case JsNumber(n)  => java.lang.Boolean.valueOf(n != BigDecimal(0))
            case JsString(s)  => java.lang.Boolean.valueOf(s.toBoolean)
            case other =>
              throw new IllegalArgumentException(
                s"Cannot convert $other to Iceberg Boolean for field '${field.name()}'"
              )
          }
        case _: Types.StringType =>
          nonNull match {
            case JsString(s)  => s
            case JsNumber(n)  => n.toString()
            case JsBoolean(b) => b.toString
            case other =>
              throw new IllegalArgumentException(s"Cannot convert $other to Iceberg String for field '${field.name()}'")
          }
        case dec: Types.DecimalType =>
          nonNull match {
            case JsNumber(n) => n.bigDecimal.setScale(dec.scale())
            case JsString(s) => new java.math.BigDecimal(s).setScale(dec.scale())
            case other =>
              throw new IllegalArgumentException(
                s"Cannot convert $other to Iceberg Decimal(${dec.precision()}, ${dec.scale()}) for field '${field.name()}'"
              )
          }
        case otherType =>
          throw new IllegalArgumentException(s"Unsupported Iceberg field type $otherType for field '${field.name()}'")
      }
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
        table.refresh()
        val (committedReceipts, committedGroupIds) = loadCommittedReceipts(table)
        val identityCanonical                      = CdcGroup.canonical(batch.cursor.upperBound.parseJson)
        val unapplied                              = Vector.newBuilder[(CdcGroup, String)]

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
          committedReceipts.get(g.groupId) match {
            case Some(recorded) =>
              if (recorded != evHash) {
                throw new CdcExecutionException(
                  ExecutionFailure(
                    ExecutionFailure.ProtocolConflict,
                    "iceberg-ledger-conflict",
                    Some(batch.batchId),
                    releaseConfirmed = true
                  ),
                  new IllegalStateException(s"Iceberg snapshot ledger evidence mismatch for ${g.groupId}")
                )
              }
            case None if committedGroupIds.contains(g.groupId) =>
              ()
            case None =>
              unapplied += (g -> evHash)
          }
        }

        val pending = unapplied.result()
        if (pending.isEmpty) AlreadyCommitted(checkpoint)
        else {
          val rawEnvs = pending.flatMap(_._1.members.map(_._2))
          val phase   = if (config.overwriteOnCreate) CoalescePhase.Replaying else CoalescePhase.Streaming
          val (folded, stats) = CdcZSetBatchFolder.foldWithStats(rawEnvs, phase)
          CdcMetrics.recordZSetCoalesced(stats.coalescedSaved, stats.zeroAnnihilatedKeys)

          val hasPriorSnapshots = table.currentSnapshot() != null
          val deleteKeys        = Vector.newBuilder[JsObject]
          val dataRows          = Vector.newBuilder[JsObject]

          folded.foreach { env =>
            env.op match {
              case CdcOperation.Delete =>
                deleteKeys += env.key
              case CdcOperation.Update =>
                // Iceberg v2 equality deletes at sequence number S delete rows from prior snapshots (< S)
                // without deleting the replacement row written at sequence number S in the same RowDelta.
                if (hasPriorSnapshots) {
                  deleteKeys += env.key
                }
                dataRows += env.after.getOrElse(env.key)
              case CdcOperation.Create | CdcOperation.Read =>
                if (config.overwriteOnCreate && hasPriorSnapshots) {
                  deleteKeys += env.key
                }
                dataRows += env.after.getOrElse(env.key)
            }
          }

          val keysToDelete = deleteKeys.result()
          val rowsToWrite  = dataRows.result()

          val groupIdCsv    = pending.map(_._1.groupId).mkString(",")
          val groupIdDigest = CdcGroup.hash(groupIdCsv)
          val receiptsJson =
            JsObject(pending.map { case (g, h) => g.groupId -> JsString(h) }.toMap).compactPrint

          val rowDelta = table.newRowDelta()
          rowDelta.set("pekko.cdc.subscription-id", subscriptionId)
          rowDelta.set("pekko.cdc.execution-id", executionId)
          rowDelta.set("pekko.cdc.batch-id", batch.batchId)
          rowDelta.set("pekko.cdc.batch-seq", batch.batchSequence.toString)
          rowDelta.set("pekko.cdc.cursor", batch.cursor.upperBound)
          rowDelta.set(StandardIcebergV2ApplyEngine.SummaryGroupIds, groupIdCsv)
          rowDelta.set(StandardIcebergV2ApplyEngine.SummaryGroupIdsSha256, groupIdDigest)
          rowDelta.set(StandardIcebergV2ApplyEngine.SummaryLedgerReceipts, receiptsJson)
          rowDelta.set("pekko.cdc.added-data-rows", rowsToWrite.size.toString)
          rowDelta.set("pekko.cdc.added-eq-deletes", keysToDelete.size.toString)
          rowDelta.set("pekko.cdc.zset-annihilated", stats.zeroAnnihilatedKeys.toString)

          if (keysToDelete.nonEmpty) {
            rowDelta.addDeletes(writeEqualityDeleteFile(table, keysToDelete))
          }
          if (rowsToWrite.nonEmpty) {
            rowDelta.addRows(writeDataFile(table, rowsToWrite))
          }

          rowDelta.commit()
          Committed(checkpoint)
        }
      }
    }
  })(ec)

  /** Refreshes and returns the underlying official Apache Iceberg [[Table]]. */
  def currentTable(): Table = commitLock.synchronized {
    table.refresh()
    table
  }

  /** Returns all snapshots currently recorded in the Iceberg v2 table metadata. */
  def snapshots(): Vector[Snapshot] = commitLock.synchronized {
    table.refresh()
    table.snapshots().asScala.toVector
  }

  /**
   * Reads all currently live rows from the Iceberg v2 table via official [[IcebergGenerics]],
   * automatically applying all committed Equality-Delete files according to Iceberg v2 sequence numbers.
   */
  def readLiveRecords(): Vector[Record] = commitLock.synchronized {
    table.refresh()
    val iterable = IcebergGenerics.read(table).build()
    try iterable.asScala.toVector
    finally iterable.close()
  }

  /**
   * Compacts all active Data files and Equality-Delete files in the current Iceberg v2 snapshot
   * into a single clean Data file via official `table.newRewrite()`.
   *
   * This materializes Equality Deletes for engines whose Iceberg reader does not yet support
   * Equality-Delete merge-on-read (e.g., DuckDB 1.2.1 `iceberg_scan`, which only supports Position
   * Deletes), while preserving prior snapshots and idempotency receipts.
   */
  def compact(): Snapshot = withWriterLock {
    table.refresh()
    val currentSnap = table.currentSnapshot()
    require(currentSnap != null, "Cannot compact an Iceberg table with no committed snapshots")

    val dataFilesToRemove   = mutable.LinkedHashSet.empty[DataFile]
    val deleteFilesToRemove = mutable.LinkedHashSet.empty[DeleteFile]
    val tasks               = table.newScan().planFiles()
    try {
      tasks.asScala.foreach { task =>
        dataFilesToRemove.add(task.file())
        task.deletes().asScala.foreach(deleteFilesToRemove.add)
      }
    } finally tasks.close()

    val liveRecords = {
      val iter = IcebergGenerics.read(table).build()
      try iter.asScala.toVector
      finally iter.close()
    }

    val rewrite = table.newRewrite().validateFromSnapshot(currentSnap.snapshotId())
    dataFilesToRemove.foreach(rewrite.deleteFile)
    deleteFilesToRemove.foreach(rewrite.deleteFile)
    if (liveRecords.nonEmpty) {
      rewrite.addFile(writeRecordsToDataFile(table, liveRecords))
    }
    rewrite.set("pekko.cdc.operation", "compact")
    rewrite.set("pekko.cdc.compacted-live-rows", liveRecords.size.toString)
    rewrite.commit()
    table.refresh()
    table.currentSnapshot()
  }
}

object StandardIcebergV2ApplyEngine {
  val SummaryGroupIds       = "pekko.cdc.group_ids"
  val SummaryGroupIdsSha256 = "pekko.cdc.group_ids_sha256"
  val SummaryLedgerReceipts = "pekko.cdc.ledger_receipts"

  private val writerLocks = Array.fill(64)(new AnyRef)

  private def writerLock(dir: Path): AnyRef =
    writerLocks(Math.floorMod(dir.hashCode(), writerLocks.length))
}
