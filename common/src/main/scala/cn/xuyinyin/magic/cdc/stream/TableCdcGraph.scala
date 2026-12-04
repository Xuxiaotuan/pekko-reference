package cn.xuyinyin.magic.cdc.stream

import cn.xuyinyin.magic.cdc.bootstrap.{BootstrapJournal, BootstrapJournalAccess}
import cn.xuyinyin.magic.cdc.model.{AlreadyCommitted, BatchCheckpoint, BatchCommitResult, Committed}
import cn.xuyinyin.magic.cdc.bootstrap.TableGraphSchemaEvolver
import cn.xuyinyin.magic.cdc.sink.{MySQLCdcApplyConfig, MySQLCdcApplyEngine}
import cn.xuyinyin.magic.cdc.capture.{CdcCapturedBatch, PushedCaptureGroup}
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.{KillSwitches, Materializer, UniqueKillSwitch}
import org.apache.pekko.stream.scaladsl.{Keep, Sink, Source}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}
import java.util.concurrent.atomic.AtomicReference
import spray.json._

/**
 * Per-table Pekko Streams execution pipeline (`ensureSchema -> Sink(T) -> Journal(J) -> ACK(L)`).
 *
 * Key invariant:
 *   - Uses `mapAsync(1)` per table to guarantee strict causal order (same-PK updates) and prefix-ordered
 *     ACK ancestry (`D` can only advance after every preceding batch is committed and journaled).
 *   - Horizontal throughput scales across tables via `TableCdcSharding` + `TableActor` across Worker pods.
 *   - Exposes a single `UniqueKillSwitch` for clean cancellation and automatic idle `Passivate`.
 */
trait TableGraphSink {
  def commit(subscriptionId: String, executionId: String, batch: CdcCapturedBatch)(implicit ec: ExecutionContext): Future[BatchCommitResult]
}

/** Capture capability required by a table graph. Reader lifecycle stays outside the graph. */
trait TableGraphCapture {
  def tableSource(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String)(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed]

  def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String)(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) =
    (tableSource(subscriptionId, sourceNodeId, executionId, after, sequence, batchSize, consumerId), _ => ())

  def acknowledgeTableBatch(
      subscriptionId: String,
      sourceNodeId: String,
      consumerId: String,
      batch: CdcCapturedBatch,
      journalRevision: Long)(implicit ec: ExecutionContext): Future[Done]
}

trait TableGraphJournal {

  /** The returned revision is the durable Journal revision used by the L projection. */
  def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long]

  def latest: Option[BatchCheckpoint]
  /** Run proof projection only after the Reader ACK has advanced observed L. */
  def afterAck(checkpoint: BatchCheckpoint, revision: Long)(implicit @scala.annotation.unused ec: ExecutionContext): Future[Done] =
    Future.successful(Done)

  def recover(settings: TableGraphSettings)(implicit @scala.annotation.unused ec: ExecutionContext): Future[TableGraphSettings] =
    Future.successful(
      latest.fold(settings)(checkpoint =>
        settings.copy(
          after = checkpoint.cursor.value.parseJson.asJsObject.fields("sequence").asInstanceOf[spray.json.JsNumber].value.toLongExact,
          nextBatchSequence = checkpoint.batchSequence + 1L)))
}

final case class TableGraphSettings(
    subscriptionId: String,
    sourceNodeId: String,
    executionId: String,
    consumerId: String,
    after: Long = 0L,
    nextBatchSequence: Long = 0L,
    batchSize: Int = 128,
    coalesceAckBatches: Int = 1)

final case class TableGraphMaterialized(
    killSwitch: UniqueKillSwitch,
    completion: Future[Done],
    latestCheckpoint: () => Option[BatchCheckpoint],
    failure: () => Option[Throwable] = () => None,
    offerPushed: Vector[PushedCaptureGroup] => Unit = _ => ()) {
  def stop(): Future[Done] = { killSwitch.shutdown(); completion }
}

final class TableCdcGraph(
    capture: TableGraphCapture,
    settings: TableGraphSettings,
    sink: TableGraphSink,
    journal: TableGraphJournal,
    blockingEc: ExecutionContext = ExecutionContext.global,
    schemaEvolver: TableGraphSchemaEvolver = TableGraphSchemaEvolver.NoOp,
    onClosed: () => Unit = () => ()
  )(implicit materializer: Materializer,
    ec: ExecutionContext) {
  require(settings.consumerId.matches("[a-f0-9]{64}"))
  private val logger     = org.slf4j.LoggerFactory.getLogger(getClass)
  private val closedOnce = new java.util.concurrent.atomic.AtomicBoolean(false)

  private def runOnClosedOnce(): Unit =
    if (closedOnce.compareAndSet(false, true)) {
      try onClosed()
      catch { case _: Throwable => () }
    }

  def materialize(): TableGraphMaterialized = {
    try materialize(settings)
    catch {
      case e: Throwable =>
        runOnClosedOnce()
        throw e
    }
  }

  def materializeRecovered()(implicit ec: ExecutionContext): Future[TableGraphMaterialized] =
    journal.recover(settings).map(materialize).transform { res =>
      if (res.isFailure) runOnClosedOnce()
      res
    }

  private def materialize(activeSettings: TableGraphSettings): TableGraphMaterialized = {
    val (source, offerPushed) = capture.tableSourceWithPush(
      activeSettings.subscriptionId,
      activeSettings.sourceNodeId,
      activeSettings.executionId,
      activeSettings.after,
      activeSettings.nextBatchSequence,
      activeSettings.batchSize,
      activeSettings.consumerId)(blockingEc)
    val coalesceEvery = math.max(1, activeSettings.coalesceAckBatches)
    var batchesSinceAck = 0
    var lastAckFlushMs  = 0L
    val pendingUnflushed = new AtomicReference[Option[(CdcCapturedBatch, BatchCheckpoint)]](None)

    def persistAndAck(batch: CdcCapturedBatch, checkpoint: BatchCheckpoint): Future[Done] = {
      pendingUnflushed.set(None)
      journal.persist(checkpoint).flatMap { revision =>
        capture
          .acknowledgeTableBatch(activeSettings.subscriptionId, activeSettings.sourceNodeId, activeSettings.consumerId, batch, revision)
          .flatMap { _ =>
            logger.info(
              "CDC tail batch applied subscription={} batchSeq={} groups={} cursor={} journalRev={}",
              activeSettings.subscriptionId.take(12),
              Long.box(checkpoint.batchSequence),
              Int.box(batch.rows.size),
              checkpoint.cursor.upperBound,
              Long.box(revision))
            journal.afterAck(checkpoint, revision)
          }
      }
    }

    val (kill, rawDone) = source
      .viaMat(KillSwitches.single)(Keep.right)
      .mapAsync(1) { batch =>
        schemaEvolver.ensureSchema(activeSettings.subscriptionId, batch)(blockingEc).flatMap { _ =>
          sink.commit(activeSettings.subscriptionId, activeSettings.executionId, batch)(blockingEc).flatMap { result =>
            val checkpoint = result match {
              case Committed(value)        => value
              case AlreadyCommitted(value) => value
            }
            cn.xuyinyin.magic.cdc.platform.CdcMetricsRegistry.recordRowsApplied(activeSettings.subscriptionId, batch.rows.size)
            batchesSinceAck += 1
            val now         = System.currentTimeMillis()
            val isTailBatch = coalesceEvery > 1 && batch.rows.size < math.max(2, activeSettings.batchSize / 4)
            val shouldFlush = coalesceEvery <= 1 || isTailBatch || batchesSinceAck >= coalesceEvery || (now - lastAckFlushMs) >= 500L
            if (!shouldFlush) {
              // V4-6: Target DML + `pekko_sync_cdc_group_ledger` are already atomically committed (`T`);
              // coalesce `event_journal` (`J`) + `consumers_v1` writes under heavy burst load, cutting State DB write TPS by ~85%+!
              pendingUnflushed.set(Some((batch, checkpoint)))
              cn.xuyinyin.magic.cdc.platform.CdcMetricsRegistry.recordJournalWriteCoalesced()
              Future.successful(Done)
            } else {
              batchesSinceAck = 0
              lastAckFlushMs = now
              persistAndAck(batch, checkpoint)
            }
          }
        }
      }
      .toMat(Sink.ignore)(Keep.both)
      .run()

    // Guarantee any coalesced tail batch is flushed to Journal + Consumer ACK upon graceful stop or stream completion.
    val done: Future[Done] = rawDone.flatMap { d =>
      pendingUnflushed.getAndSet(None) match {
        case Some((lastBatch, lastCkpt)) => persistAndAck(lastBatch, lastCkpt).map(_ => d)
        case None                        => Future.successful(d)
      }
    }
    val failureRef = new AtomicReference[Option[Throwable]](None)
    done.onComplete { result =>
      result match {
        case Failure(error) => failureRef.set(Some(error))
        case Success(_)     => ()
      }
      runOnClosedOnce()
    }(ExecutionContext.parasitic)
    TableGraphMaterialized(kill, done, () => journal.latest, () => failureRef.get(), offerPushed)
  }
}

/** Adapter for the existing transactional MySQL ledger and DML engine. */
final class MySQLTableGraphSink(config: MySQLCdcApplyConfig) extends TableGraphSink {
  private val engine = new MySQLCdcApplyEngine

  override def commit(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
    engine.commitBatchConfigured(config, subscriptionId, executionId, batch.toSourceBatch, batch.rows, _ => ())
}

/** Adapter that keeps the existing EventSourcedBehavior and its CAS protocol. */
final class BootstrapJournalTableGraph(
    journal: BootstrapJournalAccess,
    afterPersist: BootstrapJournal.PersistedProgress => Unit = (_: BootstrapJournal.PersistedProgress) => ())
    extends TableGraphJournal {
  private val latestRef                        = new AtomicReference[Option[BatchCheckpoint]](None)
  private val pendingReceipt                  = new AtomicReference[Option[BootstrapJournal.PersistedProgress]](None)

  override def latest: Option[BatchCheckpoint] = latestRef.get()

  override def recover(settings: TableGraphSettings)(implicit ec: ExecutionContext): Future[TableGraphSettings] =
    journal.read().map(state => settings.copy(after = state.deltaAfter, nextBatchSequence = state.batchSequence + 1L))

  override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
    latestRef.set(Some(checkpoint))
    journal
      .update { state =>
        state.copy(
          batchSequence = checkpoint.batchSequence,
          deltaAfter = checkpoint.cursor.value.parseJson.asJsObject.fields("sequence").asInstanceOf[spray.json.JsNumber].value.toLongExact)
      }
      .flatMap { _ =>
        journal.persistedProgress().map { receipt =>
          val value = receipt.getOrElse(throw new IllegalStateException("persisted graph Journal progress missing"))
          pendingReceipt.set(Some(value))
          value.sequenceNr
        }
      }
  }

  override def afterAck(checkpoint: BatchCheckpoint, revision: Long)(implicit ec: ExecutionContext): Future[Done] = Future {
    pendingReceipt.getAndSet(None).foreach(afterPersist)
    Done
  }
}
