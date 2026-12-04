package cn.xuyinyin.magic.cdc.capture

import cn.xuyinyin.magic.cdc.stream.TableGraphCapture
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import scala.concurrent.{ExecutionContext, Future}

/** Table-level view of the durable capture log used by one materialized Graph. */
private[cdc] final class CaptureTableGraphAccess(store: MySQLCaptureStore, database: String) extends TableGraphCapture {

  override def tableSource(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String)(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] = {
    require(subscriptionId.nonEmpty && sourceNodeId.nonEmpty && executionId.nonEmpty && consumerId.matches("[a-f0-9]{64}"))
    require(batchSize > 0 && batchSize <= 1000 && after >= 0 && sequence >= 0)
    val consumerKind = if (sourceNodeId == "bootstrap") "BOOTSTRAP" else "WORKFLOW"
    store.registerConsumer(consumerId, consumerKind, subscriptionId, sourceNodeId, after)
    val reader = new CapturedLogReader(store, database)
    // Opt 3: Zero-sleep continuous drain when batches are available; only back off 50ms when idle.
    Source
      .unfoldAsync((after, sequence)) { case (current, nextSequence) =>
        Future {
          reader.readBatch(subscriptionId, current, batchSize, sourceNodeId, executionId, nextSequence, Some(consumerId)) match {
            case Some(batch) =>
              val nextAfter = batch.cursor.value.parseJson.asJsObject.fields("sequence").asInstanceOf[JsNumber].value.toLongExact
              Some(((nextAfter, nextSequence + 1L), Some(batch)))
            case None =>
              Thread.sleep(50L)
              Some(((current, nextSequence), None))
          }
        }
      }
      .collect { case Some(batch) => batch }
      .mapMaterializedValue(_ => NotUsed)
  }

  override def acknowledgeTableBatch(
      subscriptionId: String,
      sourceNodeId: String,
      consumerId: String,
      batch: CdcCapturedBatch,
      journalRevision: Long)(implicit ec: ExecutionContext): Future[Done] = Future {
    require(consumerId.matches("[a-f0-9]{64}") && journalRevision >= 0)
    val reader       = new CapturedLogReader(store, database)
    val floor        = reader.resumePosition(subscriptionId, batch.cursor)
    val consumerKind = if (sourceNodeId == "bootstrap") "BOOTSTRAP" else "WORKFLOW"
    store.projectConsumerJournal(consumerId, consumerKind, subscriptionId, sourceNodeId, floor, journalRevision, batch.batchId)
    Done
  }
}
