package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  CdcCapturedBatch,
  Committed,
  TableGraphCapture,
  TablePhase
}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{
  ChunkRange,
  ChunkSealResult,
  ParallelChunkSnapshotExecutor,
  TableGraphSchemaEvolver
}

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.{KillSwitches, Materializer, UniqueKillSwitch}
import org.apache.pekko.stream.scaladsl.{Keep, Sink, Source}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

/** Elements flowing through the declarative batch-to-stream Pekko Streams pipeline. */
sealed trait UnifiedTableElement
object UnifiedTableElement {
  final case class SnapshotChunk(chunk: ChunkSealResult) extends UnifiedTableElement

  final case class PhaseEntered(phase: TablePhase) extends UnifiedTableElement

  final case class ReplayBatch(batch: CdcCapturedBatch) extends UnifiedTableElement

  final case class StreamingBatch(batch: CdcCapturedBatch) extends UnifiedTableElement
}

final case class UnifiedStreamMaterialized(
    killSwitch: UniqueKillSwitch,
    completion: Future[Done],
    currentPhase: () => TablePhase,
    completionRoot: () => Option[String],
    latestCheckpoint: () => Option[BatchCheckpoint],
    failure: () => Option[Throwable]) {
  def stop(): Future[Done] = { killSwitch.shutdown(); completion }
}

/**
 * Declarative Pekko Streams batch-to-stream topology for a single MySQL CDC table:
 *
 *   ParallelSnapshotSource(U)  ++  FiniteReplaySource(B..F)  ++  LiveTailSource(F..)
 *     -> KillSwitches.single
 *     -> mapAsync(1): OnlineDdlTableGraphEvolver -> Sink(T) -> Journal(J) -> ACK(L) -> afterAck
 *
 * Expresses the entire table initialization and streaming lifecycle as one composable,
 * backpressured Pekko Streams graph with deterministic ordinal Merkle root folding.
 */
object UnifiedTableCdcStream {

  def materialize(
      settings: TableGraphSettings,
      snapshotRanges: Vector[ChunkRange],
      snapshotParallelism: Int,
      runSnapshotChunk: ChunkRange => Future[ChunkSealResult],
      finiteReplaySource: () => Source[CdcCapturedBatch, NotUsed],
      liveTailSource: () => Source[CdcCapturedBatch, NotUsed],
      capture: TableGraphCapture,
      sink: TableGraphSink,
      journal: TableGraphJournal,
      schemaEvolver: TableGraphSchemaEvolver = TableGraphSchemaEvolver.NoOp,
      blockingEc: ExecutionContext = ExecutionContext.global,
      onPhaseChange: TablePhase => Unit = _ => ()
    )(implicit materializer: Materializer,
      ec: ExecutionContext): UnifiedStreamMaterialized = {
    require(snapshotParallelism >= 1 && snapshotParallelism <= 16, "snapshotParallelism must be within [1, 16]")

    val phaseRef     = new AtomicReference[TablePhase](TablePhase.Idle)
    val rootRef      = new AtomicReference[Option[String]](None)
    val failureRef   = new AtomicReference[Option[Throwable]](None)
    val sealedChunks = scala.collection.mutable.ArrayBuffer.empty[ChunkSealResult]

    def setPhase(next: TablePhase): Unit = {
      phaseRef.set(next)
      onPhaseChange(next)
    }

    // Stage 1: Bounded parallel chunk snapshot (ordered output via mapAsync, preserving ordinal 0..n-1)
    val snapshotStage: Source[UnifiedTableElement, NotUsed] =
      if (snapshotRanges.isEmpty) Source.empty
      else
        Source
          .single(UnifiedTableElement.PhaseEntered(TablePhase.Initializing): UnifiedTableElement)
          .concat(
            Source(snapshotRanges)
              .mapAsync(snapshotParallelism)(runSnapshotChunk)
              .map(chunk => UnifiedTableElement.SnapshotChunk(chunk): UnifiedTableElement))

    // Stage 2: Finite B -> F catch-up replay
    val catchUpStage: Source[UnifiedTableElement, NotUsed] =
      Source
        .single(UnifiedTableElement.PhaseEntered(TablePhase.CatchingUp): UnifiedTableElement)
        .concat(Source.lazySource(finiteReplaySource).map(b => UnifiedTableElement.ReplayBatch(b): UnifiedTableElement))

    // Stage 3: Continuous live tail from L after F
    val streamingStage: Source[UnifiedTableElement, NotUsed] =
      Source
        .single(UnifiedTableElement.PhaseEntered(TablePhase.Streaming): UnifiedTableElement)
        .concat(Source.lazySource(liveTailSource).map(b => UnifiedTableElement.StreamingBatch(b): UnifiedTableElement))

    def applyBatch(batch: CdcCapturedBatch): Future[Done] =
      schemaEvolver.ensureSchema(settings.subscriptionId, batch)(blockingEc).flatMap { _ =>
        sink.commit(settings.subscriptionId, settings.executionId, batch)(blockingEc).flatMap { result =>
          val checkpoint = result match {
            case Committed(value)        => value
            case AlreadyCommitted(value) => value
          }
          journal.persist(checkpoint).flatMap { revision =>
            capture
              .acknowledgeTableBatch(
                settings.subscriptionId,
                settings.sourceNodeId,
                settings.consumerId,
                batch,
                revision)
              .flatMap(_ => journal.afterAck(checkpoint, revision))
          }
        }
      }

    val (killSwitch, completion) =
      snapshotStage
        .concat(catchUpStage)
        .concat(streamingStage)
        .viaMat(KillSwitches.single)(Keep.right)
        .mapAsync(1) {
          case UnifiedTableElement.PhaseEntered(TablePhase.CatchingUp) =>
            if (sealedChunks.nonEmpty) {
              val root = ParallelChunkSnapshotExecutor.foldCompletionRoot("", sealedChunks.toVector)
              rootRef.set(Some(root))
            }
            setPhase(TablePhase.CatchingUp)
            Future.successful(Done)
          case UnifiedTableElement.PhaseEntered(phase) =>
            setPhase(phase)
            Future.successful(Done)
          case UnifiedTableElement.SnapshotChunk(chunk) =>
            sealedChunks += chunk
            Future.successful(Done)
          case UnifiedTableElement.ReplayBatch(batch) =>
            applyBatch(batch)
          case UnifiedTableElement.StreamingBatch(batch) =>
            applyBatch(batch)
        }
        .toMat(Sink.ignore)(Keep.both)
        .run()

    completion.onComplete {
      case Failure(error) =>
        failureRef.set(Some(error))
        setPhase(TablePhase.Paused)
      case Success(_) => ()
    }(ExecutionContext.parasitic)

    UnifiedStreamMaterialized(
      killSwitch = killSwitch,
      completion = completion,
      currentPhase = () => phaseRef.get(),
      completionRoot = () => rootRef.get(),
      latestCheckpoint = () => journal.latest,
      failure = () => failureRef.get())
  }
}
