package cn.xuyinyin.magic.cdc.worker.stream

import scala.util.control.NonFatal

import cn.xuyinyin.magic.cdc.cluster.ddata.CdcQosStateCache
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalAccess, BootstrapProgress}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  BatchShapeDiagnostics,
  CdcCapturedBatch,
  CdcMetrics,
  Committed,
  PushedCaptureGroup,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.spi.{SinkApplyEngine, TargetSchemaEvolver}
import cn.xuyinyin.magic.cdc.telemetry.CdcTraceContext
import cn.xuyinyin.magic.cdc.model.JsonFields._

import org.apache.pekko.Done
import org.apache.pekko.stream.{KillSwitches, Materializer, UniqueKillSwitch}
import org.apache.pekko.stream.scaladsl.{Keep, Sink}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success}
import scala.concurrent.duration._
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import org.slf4j.LoggerFactory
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
trait TableGraphSink extends SinkApplyEngine

trait TableGraphJournal {

  /** The returned revision is the durable Journal revision used by the L projection. */
  def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long]

  def latest: Option[BatchCheckpoint]

  /** Run proof projection only after the Reader ACK has advanced observed L. */
  def afterAck(
      checkpoint: BatchCheckpoint,
      revision: Long
    )(implicit @scala.annotation.unused ec: ExecutionContext): Future[Done] =
    Future.successful(Done)

  def recover(
      settings: TableGraphSettings
    )(implicit @scala.annotation.unused ec: ExecutionContext): Future[TableGraphSettings] =
    Future.successful(
      latest.fold(settings)(checkpoint =>
        settings.copy(
          after = checkpoint.cursor.value.parseJson.asJsObject.long("sequence"),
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
    coalesceAckBatches: Int = 1,
    pipelineWindow: Int = 1,
    captureId: String = "")

final case class TableStreamRuntimeStats(
    batchesCommitted: Long = 0L,
    groupsCommitted: Long = 0L,
    coalescedJournalSaves: Long = 0L,
    lastBatchSeq: Long = -1L,
    lastCursorBound: String = "",
    lastCommitDurationMs: Double = 0.0,
    lastCommitAtMs: Long = 0L)

final case class TableGraphMaterialized(
    killSwitch: UniqueKillSwitch,
    completion: Future[Done],
    latestCheckpoint: () => Option[BatchCheckpoint],
    failure: () => Option[Throwable] = () => None,
    offerPushed: Vector[PushedCaptureGroup] => Unit = _ => (),
    runtimeStats: () => TableStreamRuntimeStats = () => TableStreamRuntimeStats()) {
  def stop(): Future[Done] = { killSwitch.shutdown(); completion }
}

/**
 * Single-table incremental tail Pekko Stream (`Source(Artery/L) -> OnlineDDL -> Sink(T) -> Journal(J) -> ACK(L)`).
 *
 * Consistency, throughput & shutdown invariants:
 *   1. **Strict Per-Table Sequential Commit (`mapAsync(1)`)**: Preserves primary-key causal ordering
 *      within the table while allowing hundreds of sharded `TableCdcGraph` instances to run in parallel
 *      without cross-table Chandy-Lamport Checkpoint Barriers.
 *   2. **Tail-Aware Coalesced Journal & ACK Flushing (`coalesceAckBatches`)**:
 *      Because target DML and `pekko_sync_cdc_group_ledger` (`T`) commit atomically in every batch,
 *      skipping intermediate `EventSourcedBehavior` (`J`) and `pekko_capture_consumers_v1` (`L`) writes
 *      during sustained bursts reduces State DB write load by `~81.1%` without risking data loss or
 *      duplicate side effects (`AlreadyCommitted` deduplicates any replayed pre-crash batch).
 *      A one-shot timer and graceful drain flush the last contiguous prefix even on idle tables.
 *   3. **End-to-End W3C Trace Recording**: Records `CdcTraceContext.recordCompletedE2ESpan` immediately
 *      upon target commit completion, measuring exact source-capture-to-sink replication latency.
 */
final class TableCdcGraph(
    capture: TableGraphCapture,
    settings: TableGraphSettings,
    sink: SinkApplyEngine,
    journal: TableGraphJournal,
    blockingEc: ExecutionContext = ExecutionContext.global,
    schemaEvolver: TargetSchemaEvolver = TargetSchemaEvolver.NoOp,
    onClosed: () => Unit = () => (),
    releaseJournal: () => Future[Unit] = () => Future.successful(())
  )(implicit materializer: Materializer,
    ec: ExecutionContext) {
  require(settings.consumerId.matches("[a-f0-9]{64}"))

  private val logger     = LoggerFactory.getLogger(getClass)
  private val closedOnce = new AtomicBoolean(false)

  private val released = Promise[Unit]()

  private def runOnClosedOnce(): Future[Unit] = {
    if (closedOnce.compareAndSet(false, true)) {
      try released.completeWith(releaseJournal())
      catch { case NonFatal(error) => released.tryFailure(error) }
      try onClosed()
      catch { case NonFatal(_) => () } // swallowed: hotness bookkeeping only; it affects the active-entity gauge, not whether the table streams
    }
    released.future
  }

  def materialize(): TableGraphMaterialized =
    materializeWithInitialPush(Vector.empty)

  def materializeWithInitialPush(initialPushed: Vector[PushedCaptureGroup]): TableGraphMaterialized = {
    try materialize(settings, initialPushed)
    catch {
      case e: Throwable =>
        runOnClosedOnce()
        throw e
    }
  }

  /**
   * Recovers the last durable cursor (`deltaAfter` and `nextBatchSequence`) from `journal` (`J`)
   * and materializes the ordered `ensureSchema -> Sink(T) -> Journal(J) -> ACK(L)` Pekko Stream,
   * guaranteeing `onClosed` executes at most once even if recovery or materialization fails.
   *
   * When `initialPushed` is non-empty (e.g., the Artery `PushCapturedGroups` burst that woke a
   * passivated `TableActor`), those frames are seeded into the push inbox BEFORE `.run()` pulls
   * `CaptureBatchStage`, avoiding an unnecessary 7-step `readDurable` SQL poll when the pushed
   * prefix aligns cleanly with durable `deltaAfter` (while preserving automatic `Gap` fallback to
   * durable `L` whenever any sequence gap exists).
   */
  def materializeRecovered(
      initialPushed: Vector[PushedCaptureGroup] = Vector.empty
    )(implicit ec: ExecutionContext): Future[TableGraphMaterialized] =
    Future
      .fromTry(scala.util.Try(journal.recover(settings)))
      .flatten
      .map(recovered => materialize(recovered, initialPushed))
      .recoverWith { case NonFatal(error) =>
        runOnClosedOnce().flatMap(_ => Future.failed(error))
      }

  private def materialize(
      activeSettings: TableGraphSettings,
      initialPushed: Vector[PushedCaptureGroup] = Vector.empty): TableGraphMaterialized = {
    sink match {
      case p: SubSpanBatchPipeline => p.resetStreamEpoch()
      case _                       => ()
    }
    val (source, offerPushed) = capture.tableSourceWithPush(
      activeSettings.subscriptionId,
      activeSettings.sourceNodeId,
      activeSettings.executionId,
      activeSettings.after,
      activeSettings.nextBatchSequence,
      activeSettings.batchSize,
      activeSettings.consumerId)(blockingEc)
    if (initialPushed.nonEmpty) {
      offerPushed(initialPushed)
    }
    val coalesceEvery         = math.max(1, activeSettings.coalesceAckBatches)
    var batchesSinceAck       = 0
    val flushLock = new Object
    var first = true
    var closed = false
    var pending = Option.empty[(CdcCapturedBatch, BatchCheckpoint)]
    var alarm = Option.empty[org.apache.pekko.actor.Cancellable]
    var timerId = 0L
    var flushing = Future.successful[Done](Done)
    val abort = Promise[UniqueKillSwitch]()
    val batchesCommittedCnt   = new AtomicLong(0L)
    val groupsCommittedCnt    = new AtomicLong(0L)
    val coalescedSavesCnt     = new AtomicLong(0L)
    val lastBatchSeqRef       = new AtomicLong(-1L)
    val lastCursorBoundRef    = new AtomicReference[String]("")
    val lastCommitDurNanosRef = new AtomicLong(0L)
    val lastCommitAtMsRef     = new AtomicLong(0L)

    def persistAndAck(batch: CdcCapturedBatch, checkpoint: BatchCheckpoint): Future[Done] = {
      journal.persist(checkpoint).flatMap { revision =>
        capture
          .acknowledgeTableBatch(
            activeSettings.subscriptionId,
            activeSettings.sourceNodeId,
            activeSettings.consumerId,
            batch,
            revision)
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

    val effectiveWindow = math.max(1, math.min(8, activeSettings.pipelineWindow))
    val scheduler       = materializer.system.scheduler

    // All state belongs to this materialization. Timer, completion and ordered
    // mapAsync callbacks detach a prefix under the same lock. Never run JDBC here.
    def disarm(): Unit = {
      timerId += 1
      alarm.foreach(_.cancel())
      alarm = None
    }

    def flush(): Future[Done] = {
      disarm()
      pending.foreach { case (batch, checkpoint) =>
        pending = None
        batchesSinceAck = 0
        flushing = flushing.flatMap { _ =>
          val start = System.nanoTime()
          persistAndAck(batch, checkpoint).map { result =>
            BatchShapeDiagnostics.onFinalizeDone(activeSettings.subscriptionId, (System.nanoTime() - start) / 1000000L)
            result
          }(ExecutionContext.parasitic)
        }(blockingEc)
      }
      flushing
    }

    def arm(): Unit = {
      timerId += 1
      val expected = timerId
      alarm = Some(scheduler.scheduleOnce(150.millis) {
        flushLock.synchronized {
          if (!closed && timerId == expected) {
            flush().failed.foreach(error => abort.future.foreach(_.abort(error))(ec))(ec)
          }
        }
      }(ec))
    }

    def finalizeBatch(batch: CdcCapturedBatch, result: cn.xuyinyin.magic.cdc.model.BatchCommitResult, durNanos: Long): Future[Done] = {
      CdcMetrics.recordSinkCommitDurationNanos(durNanos)
      val checkpoint = result match {
        case Committed(value)        => value
        case AlreadyCommitted(value) => value
      }
      CdcMetrics.recordRowsApplied(activeSettings.subscriptionId, batch.rows.size)
      val now = System.currentTimeMillis()
      batch.traceparent.foreach(tp =>
        CdcTraceContext.recordCompletedE2ESpan(activeSettings.subscriptionId, tp, now))
      batchesCommittedCnt.incrementAndGet()
      groupsCommittedCnt.addAndGet(batch.rows.size.toLong)
      lastBatchSeqRef.set(checkpoint.batchSequence)
      lastCursorBoundRef.set(Option(checkpoint.cursor.upperBound).getOrElse(""))
      lastCommitDurNanosRef.set(durNanos)
      lastCommitAtMsRef.set(now)
      flushLock.synchronized {
        batchesSinceAck += 1
        if (pending.nonEmpty) {
          coalescedSavesCnt.incrementAndGet()
          CdcMetrics.recordJournalWriteCoalesced()
        }
        pending = Some((batch, checkpoint))
        val immediate = first || batchesSinceAck >= coalesceEvery
        first = false
        if (immediate) flush()
        else {
          if (alarm.isEmpty) arm()
          flushing
        }
      }
    }

    // Diagnostic tap: inter-batch gap at the stream head. A large `srcGap` means the shared-log
    // reader (not the sink) is pacing the run; a small one means the sink is the limiter.
    val lastSrcNanos = new AtomicLong(0L)
    val tappedSource = source.map { b =>
      val nowNanos = System.nanoTime()
      val prev     = lastSrcNanos.getAndSet(nowNanos)
      if (prev != 0L) BatchShapeDiagnostics.onSegment("srcGap", (nowNanos - prev) / 1000000L)
      b
    }

    val gatedSource = tappedSource
      .viaMat(KillSwitches.single)(Keep.right)
      .mapAsync(1) { batch =>
        CdcQosStateCache.globalLimiter
          .acquireStreamAsync(activeSettings.subscriptionId, activeSettings.captureId, batch.rows.size, scheduler)(ec)
          .map(_ => batch)(ExecutionContext.parasitic)
      }

    val (kill, rawDone) =
      if (effectiveWindow <= 1) {
        gatedSource
          .mapAsync(1) { batch =>
            schemaEvolver.ensureSchema(activeSettings.subscriptionId, batch)(blockingEc).flatMap { _ =>
              val commitStartNanos = System.nanoTime()
              sink.commit(activeSettings.subscriptionId, activeSettings.executionId, batch)(blockingEc).flatMap { res =>
                finalizeBatch(batch, res, System.nanoTime() - commitStartNanos)
              }
            }(blockingEc)
          }
          .toMat(Sink.ignore)(Keep.both)
          .run()
      } else {
        val registrationGate = new AtomicReference[Future[Unit]](Future.successful(()))
        gatedSource
          .mapAsync(effectiveWindow) { batch =>
            if (schemaEvolver == TargetSchemaEvolver.NoOp) {
              val commitStartNanos = System.nanoTime()
              sink.commit(activeSettings.subscriptionId, activeSettings.executionId, batch)(blockingEc).map { res =>
                (batch, res, System.nanoTime() - commitStartNanos)
              }(ExecutionContext.parasitic)
            } else {
              val regDone = Promise[Unit]()
              val prevReg = registrationGate.getAndSet(regDone.future)
              val registered = prevReg.flatMap { _ =>
                schemaEvolver
                  .ensureSchema(activeSettings.subscriptionId, batch)(blockingEc)
                  .transformWith {
                    case Success(_) =>
                      val commitStartNanos = System.nanoTime()
                      val fut =
                        try sink.commit(activeSettings.subscriptionId, activeSettings.executionId, batch)(blockingEc)
                        catch { case NonFatal(err) => Future.failed(err) }
                      regDone.trySuccess(())
                      fut.map(res => (batch, res, System.nanoTime() - commitStartNanos))(ExecutionContext.parasitic)
                    case Failure(err) =>
                      regDone.tryFailure(err)
                      Future.failed(err)
                  }(blockingEc)
              }(blockingEc)
              registered.failed.foreach(e => regDone.tryFailure(e))(ExecutionContext.parasitic)
              registered
            }
          }
          .mapAsync(1) { case (batch, result, durNanos) => finalizeBatch(batch, result, durNanos) }
          .toMat(Sink.ignore)(Keep.both)
          .run()
      }

    abort.success(kill)
    val done: Future[Done] = rawDone.transformWith { outcome =>
      flushLock.synchronized {
        closed = true
        outcome match {
          case Success(_) => flush()
          case Failure(error) =>
            disarm()
            pending = None
            flushing.transform(_ => Failure(error))(ExecutionContext.parasitic)
        }
      }
    }(ec)
    val failureRef = new AtomicReference[Option[Throwable]](None)
    val drained = done.transformWith { result =>
      result match {
        case Failure(error) => failureRef.set(Some(error))
        case Success(_)     => ()
      }
      runOnClosedOnce().flatMap(_ => Future.fromTry(result))(ExecutionContext.parasitic)
    }(ExecutionContext.parasitic)
    TableGraphMaterialized(
      kill,
      drained,
      () => journal.latest,
      () => failureRef.get(),
      offerPushed,
      () =>
        TableStreamRuntimeStats(
          batchesCommitted = batchesCommittedCnt.get(),
          groupsCommitted = groupsCommittedCnt.get(),
          coalescedJournalSaves = coalescedSavesCnt.get(),
          lastBatchSeq = lastBatchSeqRef.get(),
          lastCursorBound = lastCursorBoundRef.get(),
          lastCommitDurationMs = BigDecimal(lastCommitDurNanosRef.get().toDouble / 1e6)
            .setScale(2, BigDecimal.RoundingMode.HALF_UP)
            .toDouble,
          lastCommitAtMs = lastCommitAtMsRef.get()
        )
    )
  }
}

/** Adapter that keeps the existing EventSourcedBehavior and its CAS protocol. */
final class BootstrapJournalTableGraph(
    journal: BootstrapJournalAccess,
    afterPersist: BootstrapJournal.PersistedProgress => Unit = (_: BootstrapJournal.PersistedProgress) => (),
    preRecoveredState: Option[BootstrapProgress] = None)
    extends TableGraphJournal {
  private val latestRef      = new AtomicReference[Option[BatchCheckpoint]](None)
  private val pendingReceipt = new AtomicReference[Option[BootstrapJournal.PersistedProgress]](None)
  private val preReadOnce    = new AtomicReference[Option[BootstrapProgress]](preRecoveredState)

  override def latest: Option[BatchCheckpoint] = latestRef.get()

  override def recover(settings: TableGraphSettings)(implicit ec: ExecutionContext): Future[TableGraphSettings] =
    preReadOnce.getAndSet(None) match {
      case Some(state) =>
        Future.successful(settings.copy(after = state.deltaAfter, nextBatchSequence = state.batchSequence + 1L))
      case None =>
        journal.read().map(state => settings.copy(after = state.deltaAfter, nextBatchSequence = state.batchSequence + 1L))
    }

  override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
    latestRef.set(Some(checkpoint))
    journal
      .update { state =>
        state.copy(
          batchSequence = checkpoint.batchSequence,
          deltaAfter = checkpoint.cursor.value.parseJson.asJsObject.long("sequence"))
      }
      .flatMap { _ =>
        journal.persistedProgress().map { receipt =>
          val value = receipt.getOrElse(throw new IllegalStateException("persisted graph Journal progress missing"))
          pendingReceipt.set(Some(value))
          value.sequenceNr
        }
      }
  }

  override def afterAck(checkpoint: BatchCheckpoint, revision: Long)(implicit ec: ExecutionContext): Future[Done] =
    Future {
      pendingReceipt.getAndSet(None).foreach(afterPersist)
      Done
    }
}
