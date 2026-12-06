package cn.xuyinyin.magic.cdc.sharedlog.client

import cn.xuyinyin.magic.cdc.model.{CdcCapturedBatch, CdcMetrics, PushedCaptureGroup, TableGraphCapture}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.telemetry.CdcTraceContext
import cn.xuyinyin.magic.cdc.model.JsonFields._

import java.util.concurrent.ConcurrentHashMap

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import scala.concurrent.{ExecutionContext, Future}

/**
 * Table-level view of the durable capture log used by one materialized Graph.
 *
 * Supports hybrid Cluster-Push + Log-Fallback delivery:
 *   - Fast path: `PushCapturedGroups` delivered over Pekko Artery TCP wakes `poll(50ms)` immediately,
 *     verifies per-subscription causal continuity (`prevSubscriptionSeq == current`), coalesces up to
 *     `batchSize` contiguous groups, and emits without reading `pekko_capture_log`.
 *   - Fallback path: on startup, rebalance, gap, or non-cluster mode, transparently reads from durable
 *     `pekko_capture_log` (`CapturedLogReader.readBatch`) so zero events are ever lost or skipped.
 */
final private[cdc] class CaptureTableGraphAccess(store: MySQLCaptureStore, database: String) extends TableGraphCapture {
  private val readersBySub = new ConcurrentHashMap[String, CapturedLogReader]()

  override def tableSource(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] =
    tableSourceWithPush(subscriptionId, sourceNodeId, executionId, after, sequence, batchSize, consumerId)._1

  override def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) = {
    require(
      subscriptionId.nonEmpty && sourceNodeId.nonEmpty && executionId.nonEmpty && consumerId.matches("[a-f0-9]{64}"))
    require(batchSize > 0 && batchSize <= 1000 && after >= 0 && sequence >= 0)
    val consumerKind = if (sourceNodeId == "bootstrap") "BOOTSTRAP" else "WORKFLOW"
    store.registerConsumer(consumerId, consumerKind, subscriptionId, sourceNodeId, after)
    val reader = new CapturedLogReader(store, database)
    readersBySub.put(subscriptionId, reader)
    val pushQueue = new LinkedBlockingQueue[PushedCaptureGroup](8192)
    val offerPushed: Vector[PushedCaptureGroup] => Unit = { groups =>
      groups.foreach { g =>
        if (g.subscriptionId == subscriptionId) pushQueue.offer(g)
      }
    }

    val source = Source
      .unfoldAsync((after, sequence)) { case (current, nextSequence) =>
        Future {
          // Wait up to 50ms for an in-memory cluster push (wakes in <0.1ms when Capture pushes).
          val first = pushQueue.poll(50L, TimeUnit.MILLISECONDS)
          if (first != null) {
            val contiguous  = Vector.newBuilder[PushedCaptureGroup]
            var expected    = current
            var gapFound    = false
            var batchSchema = Option.empty[String]

            def consider(g: PushedCaptureGroup): Boolean = {
              if (g.sequence <= expected) {
                true // already applied; ignore duplicate push and keep draining
              } else if (batchSchema.exists(_ != g.schemaId)) {
                false // schema boundary (Online DDL); leave in queue for next batch!
              } else if (g.prevSubscriptionSeq == expected) {
                if (batchSchema.isEmpty) batchSchema = Some(g.schemaId)
                contiguous += g
                expected = g.sequence
                true
              } else {
                gapFound = true
                false
              }
            }

            consider(first)
            var count = if (expected > current) 1 else 0
            while (!gapFound && count < batchSize) {
              val peeked = pushQueue.peek()
              if (peeked == null) {
                count = batchSize // break
              } else if (peeked.sequence > expected && batchSchema.exists(_ != peeked.schemaId)) {
                count = batchSize // stop cleanly before Online DDL schema transition
              } else {
                val next   = pushQueue.poll()
                val before = expected
                if (next != null) {
                  consider(next)
                  if (expected > before) count += 1
                }
              }
            }

            val fastGroups = contiguous.result()
            if (fastGroups.nonEmpty) {
              CdcMetrics.recordBatchSource(fromDirectPush = true)
              val inheritedTrace = fastGroups.reverseIterator
                .flatMap(_.traceparent)
                .nextOption()
                .orElse(Some(CdcTraceContext.newTraceparent()))
              val batch = reader
                .batchFromPushed(subscriptionId, fastGroups, sourceNodeId, executionId, nextSequence)
                .copy(traceparent = inheritedTrace)
              Some(((fastGroups.last.sequence, nextSequence + 1L), Some(batch)))
            } else {
              // Gap or stale push: fall back immediately to durable pekko_capture_log
              pushQueue.clear()
              reader.readBatch(
                subscriptionId,
                current,
                batchSize,
                sourceNodeId,
                executionId,
                nextSequence,
                Some(consumerId)) match {
                case Some(batch) =>
                  CdcMetrics.recordBatchSource(fromDirectPush = false)
                  val traced    = batch.copy(traceparent = Some(CdcTraceContext.newTraceparent()))
                  val nextAfter = traced.cursor.value.parseJson.asJsObject.long("sequence")
                  Some(((nextAfter, nextSequence + 1L), Some(traced)))
                case None =>
                  Some(((current, nextSequence), None))
              }
            }
          } else {
            // No push within 50ms: poll durable pekko_capture_log (handles catch-up & non-cluster mode)
            reader.readBatch(
              subscriptionId,
              current,
              batchSize,
              sourceNodeId,
              executionId,
              nextSequence,
              Some(consumerId)) match {
              case Some(batch) =>
                CdcMetrics.recordBatchSource(fromDirectPush = false)
                val nextAfter = batch.cursor.value.parseJson.asJsObject.long("sequence")
                Some(((nextAfter, nextSequence + 1L), Some(batch)))
              case None =>
                Some(((current, nextSequence), None))
            }
          }
        }
      }
      .collect { case Some(batch) => batch }
      .mapMaterializedValue(_ => NotUsed)

    (source, offerPushed)
  }

  override def acknowledgeTableBatch(
      subscriptionId: String,
      sourceNodeId: String,
      consumerId: String,
      batch: CdcCapturedBatch,
      journalRevision: Long
    )(implicit ec: ExecutionContext): Future[Done] = Future {
    require(consumerId.matches("[a-f0-9]{64}") && journalRevision >= 0)
    val reader       = readersBySub.computeIfAbsent(subscriptionId, _ => new CapturedLogReader(store, database))
    val floor        = reader.resumePosition(subscriptionId, batch.cursor)
    val consumerKind = if (sourceNodeId == "bootstrap") "BOOTSTRAP" else "WORKFLOW"
    store.projectConsumerJournal(
      consumerId,
      consumerKind,
      subscriptionId,
      sourceNodeId,
      floor,
      journalRevision,
      batch.batchId)
    Done
  }
}
