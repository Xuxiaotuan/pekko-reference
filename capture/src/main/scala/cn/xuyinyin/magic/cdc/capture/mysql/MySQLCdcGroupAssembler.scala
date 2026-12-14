package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.{CdcOperation, MySQLCdcEnvelope, MySQLCdcGroup}

import org.apache.kafka.connect.data.Struct
import org.apache.kafka.connect.source.SourceRecord
import spray.json._

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable
import scala.jdk.CollectionConverters._

private object MySQLCdcGroupAssembler {
  final case class DecodedMember(
      record: SourceRecord,
      envelope: MySQLCdcEnvelope,
      groupId: String,
      newKey: Option[JsObject],
      oldKey: Option[JsObject])

  final case class RetainedCallback(
      id: Long,
      groups: Set[String],
      handle: CdcBatchCommitHandle,
      bytes: Long)
}

/**
 * Assembles ordered Debezium `SourceRecord` streams into deterministic `MySQLCdcGroup` units (`I_g`).
 *
 * Primary-key updates in MySQL ROW binlog are emitted by Debezium as two consecutive records
 * (`DELETE` old key with `__debezium.newkey` header, followed by `CREATE` new key with `__debezium.oldkey`
 * header) that may straddle two separate SDK callbacks:
 * {{{
 *   Callback #0: [ ..., DELETE(k1, newkey=k2) ]  --> retained in `pendingDelete`, Callback #0 held un-ACKed
 *   Callback #1: [ CREATE(k2, oldkey=k1), ... ]  --> paired into group [pk.d, pk.c], both callbacks eligible for ACK
 * }}}
 */
final private[magic] class MySQLCdcGroupAssembler(
    config: MySQLCdcSourceConfig,
    publish: (Vector[String], String, CdcBatchCommitHandle) => Unit,
    onLog: String => Unit,
    maxRetainedBytes: Long = 16L * 1024 * 1024)
    extends AutoCloseable {

  import MySQLCdcGroupAssembler.{DecodedMember, RetainedCallback}

  private val protocol = config.groupProtocol.get

  private val pendingCallbacks = mutable.Queue.empty[RetainedCallback]
  private val coveredGroups    = mutable.Set.empty[String]
  private var pendingDelete    = Option.empty[DecodedMember]
  private var callbackSequence = 0L

  private val closed  = new AtomicBoolean(false)
  private val inside  = new AtomicBoolean(false)
  private val ackLock = new AnyRef

  private val NoOpCommitHandle: CdcBatchCommitHandle = new CdcBatchCommitHandle {
    override def markProcessedAndFinished(): Unit = ()
  }

  def accept(records: Vector[SourceRecord], handle: CdcBatchCommitHandle): Unit = {
    require(inside.compareAndSet(false, true), "concurrent CDC callbacks are unsupported")
    try {
      ensureOpen()
      require(records.nonEmpty && records.size <= config.maxBatchSize, "invalid CDC callback size")

      val callbackId = nextCallbackId()
      val decoded    = records.map(decodeRecord)
      retainCallbackWithinBudget(callbackId, records.size, decoded, handle)

      val (readyGroups, lastCompleteRecord) = assembleCompleteGroups(callbackId, decoded)
      if (readyGroups.nonEmpty) {
        publish(
          readyGroups.map(_.canonicalJson),
          MySQLDebeziumConnector.cursorValue(lastCompleteRecord.get),
          NoOpCommitHandle)
        ensureOpen()
        coveredGroups ++= readyGroups.map(_.groupId)
      }

      acknowledgeCoveredPrefix()
    } finally {
      inside.set(false)
      if (closed.get()) clearRetained()
    }
  }

  override def close(): Unit = ackLock.synchronized {
    closed.set(true)
    if (!inside.get()) clearRetained()
  }

  private[mysql] def hasPendingDelete: Boolean = pendingDelete.nonEmpty

  // --- Step 1: Record Validation & Header Extraction ---

  private def nextCallbackId(): Long = {
    val id = callbackSequence
    callbackSequence += 1
    id
  }

  private def decodeRecord(record: SourceRecord): Option[DecodedMember] =
    MySQLSourceRecordDecoder.decode(record, config.connectorId) match {
      case Right(Some(envelope)) =>
        require(
          record.sourcePartition().asScala.toMap == Map("server" -> config.connectorId),
          "CDC source partition does not match configured connector")
        require(
          envelope.source.database == config.database && envelope.source.table == config.table,
          "CDC source does not match configured table")
        Some(
          DecodedMember(
            record = record,
            envelope = envelope,
            groupId = MySQLCdcGroup.id(protocol, envelope),
            newKey = extractKeyHeader(record, "__debezium.newkey"),
            oldKey = extractKeyHeader(record, "__debezium.oldkey")
          ))
      case Right(None) =>
        None // Ignored metadata still participates in original callback prefix ordering
      case Left(error) =>
        throw new IllegalArgumentException(error.message)
    }

  private def retainCallbackWithinBudget(
      callbackId: Long,
      rawRecordCount: Int,
      decoded: Vector[Option[DecodedMember]],
      handle: CdcBatchCommitHandle): Unit = {
    val members = decoded.flatten
    val batchBytes = members.map { m =>
      m.envelope.canonicalJson.getBytes(UTF_8).length.toLong +
      m.record.valueSchema().toString.getBytes(UTF_8).length +
      m.record.sourceOffset().toString.getBytes(UTF_8).length
    }.sum

    val currentRetainedBytes = pendingCallbacks.map(_.bytes).sum
    require(
      pendingCallbacks.size < 2 && currentRetainedBytes + batchBytes <= maxRetainedBytes,
      "CDC retained callback budget exceeded")

    pendingCallbacks.enqueue(RetainedCallback(callbackId, members.map(_.groupId).toSet, handle, batchBytes))
    onLog(s"CDC raw callback retained callback=$callbackId records=$rawRecordCount pending=${pendingCallbacks.size}")
  }

  // --- Step 2: Cross-Callback Primary-Key Pairing State Machine ---

  private def assembleCompleteGroups(
      callbackId: Long,
      decoded: Vector[Option[DecodedMember]]): (Vector[MySQLCdcGroup], Option[SourceRecord]) = {
    val ready        = Vector.newBuilder[MySQLCdcGroup]
    var lastComplete = Option.empty[SourceRecord]

    decoded.foreach {
      case None =>
        require(pendingDelete.isEmpty, "metadata interrupted primary-key CDC group")

      case Some(candidate) =>
        pendingDelete match {
          case Some(deleteHalf) =>
            val keysMatch =
              candidate.envelope.op == CdcOperation.Create &&
                candidate.groupId == deleteHalf.groupId &&
                deleteHalf.newKey.contains(candidate.envelope.key) &&
                candidate.oldKey.contains(deleteHalf.envelope.key) &&
                candidate.newKey.isEmpty &&
                deleteHalf.oldKey.isEmpty
            require(keysMatch, "unmatched primary-key CDC group")

            val contextMatch =
              deleteHalf.record.sourceOffset() == candidate.record.sourceOffset() &&
                deleteHalf.record.sourcePartition() == candidate.record.sourcePartition() &&
                deleteHalf.record.valueSchema() == candidate.record.valueSchema()
            require(contextMatch, "primary-key CDC group restart context mismatch")

            val group =
              MySQLCdcGroup(candidate.groupId, Vector("pk.d" -> deleteHalf.envelope, "pk.c" -> candidate.envelope))
            MySQLCdcGroup.parse(group.canonicalJson, protocol)
            ready += group
            lastComplete = Some(candidate.record)
            pendingDelete = None
            onLog(s"CDC primary-key group assembled groupId=${candidate.groupId}")

          case None if candidate.envelope.op == CdcOperation.Delete && candidate.newKey.nonEmpty =>
            require(candidate.oldKey.isEmpty, "ambiguous primary-key CDC headers")
            pendingDelete = Some(candidate)
            onLog(s"CDC primary-key half retained groupId=${candidate.groupId} callback=$callbackId")

          case None =>
            require(candidate.newKey.isEmpty && candidate.oldKey.isEmpty, "orphan primary-key CDC component")
            val role = "single." + candidate.envelope.op.code
            ready += MySQLCdcGroup(candidate.groupId, Vector(role -> candidate.envelope))
            lastComplete = Some(candidate.record)
        }
    }

    (ready.result(), lastComplete)
  }

  // --- Step 3: Prefix-Ordered Callback Acknowledgment ---

  private def acknowledgeCoveredPrefix(): Unit =
    while (pendingCallbacks.headOption.exists(_.groups.subsetOf(coveredGroups.toSet))) {
      val readyCallback = pendingCallbacks.dequeue()
      ackLock.synchronized {
        ensureOpen()
        readyCallback.handle.markProcessedAndFinished()
      }
      onLog(s"CDC raw callback acknowledged callback=${readyCallback.id}")

      val stillReferenced = pendingCallbacks.iterator.flatMap(_.groups).toSet
      coveredGroups.filterInPlace(stillReferenced.contains)
    }

  private def extractKeyHeader(record: SourceRecord, headerName: String): Option[JsObject] = {
    val headers = record.headers().allWithName(headerName).asScala.toVector
    require(headers.size <= 1, "duplicate primary-key CDC header")
    headers.headOption.map { header =>
      val headerStruct = header.value() match {
        case s: Struct if s.schema() == record.keySchema() => s
        case _ => throw new IllegalArgumentException("invalid primary-key CDC header schema")
      }
      require(!headerStruct.schema().fields().isEmpty, "CDC group requires at least one primary key")
      val keyStruct = record.key() match {
        case s: Struct => s
        case _         => throw new IllegalArgumentException("invalid CDC key")
      }
      val syntheticRecord = new SourceRecord(
        record.sourcePartition(),
        record.sourceOffset(),
        record.topic(),
        record.keySchema(),
        headerStruct,
        record.valueSchema(),
        record.value())
      val decoded = MySQLSourceRecordDecoder.decode(syntheticRecord, config.connectorId).toOption.flatten.get
      require(keyStruct.schema() == headerStruct.schema(), "primary-key CDC key schema mismatch")
      decoded.key
    }
  }

  private def ensureOpen(): Unit =
    require(!closed.get(), "CDC group assembler is closed")

  private def clearRetained(): Unit = ackLock.synchronized {
    pendingCallbacks.clear()
    coveredGroups.clear()
    pendingDelete = None
  }
}
