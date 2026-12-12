package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReferenceArray}
import scala.concurrent.{Await, ExecutionContext, Future, blocking}
import scala.concurrent.duration._

final case class ChunkRange(index: Long, lower: Option[String], upper: String)

final case class ChunkSealResult(
    range: ChunkRange,
    windowId: String,
    manifestDigest: String,
    rowCount: Int,
    elapsedMillis: Long)

final case class ParallelSnapshotResult(
    chunks: Vector[ChunkSealResult],
    completionRoot: String,
    totalRows: Long,
    elapsedMillis: Long)

/**
 * Bounded parallel chunk snapshot executor for large single-table initialization.
 *
 * Exposes non-blocking `executeAsync` returning `Future[ParallelSnapshotResult]`, folding
 * the baseline Merkle completion root strictly in ascending ordinal order (`0 -> 1 -> ... -> n-1`).
 */
object ParallelChunkSnapshotExecutor {

  def planRanges(
      frozenUpper: String,
      chunkRows: Int,
      nextUpper: (Option[String], String, Int) => String): Vector[ChunkRange] = {
    require(frozenUpper.nonEmpty && chunkRows > 0, "invalid parallel snapshot range parameters")
    val out                   = Vector.newBuilder[ChunkRange]
    var lower: Option[String] = None
    var index                 = 0L
    while (!lower.contains(frozenUpper)) {
      val upper = nextUpper(lower, frozenUpper, chunkRows)
      require(upper.nonEmpty && !lower.contains(upper), "snapshot chunk planning failed to advance")
      out += ChunkRange(index, lower, upper)
      lower = Some(upper)
      index += 1L
    }
    out.result()
  }

  def validateCompletion(planned: Vector[ChunkRange], completed: Vector[ChunkSealResult]): Unit = {
    require(completed.map(_.range) == planned, "snapshot completion does not match planned ranges")
    require(completed.forall(c => c.rowCount >= 0 && c.windowId.nonEmpty && c.manifestDigest.nonEmpty),
      "invalid chunk completion")
    require(completed.map(_.windowId).distinct.size == completed.size, "duplicate snapshot window")
  }

  def foldCompletionRoot(initialRoot: String, orderedChunks: Vector[ChunkSealResult]): String =
    orderedChunks.zipWithIndex.foldLeft(initialRoot) { case (parent, (chunk, expectedIdx)) =>
      require(chunk.range.index == expectedIdx.toLong, s"out-of-order chunk index ${chunk.range.index} != $expectedIdx")
      MySQLCdcGroup.hash(parent + "|" + chunk.range.index + "|" + chunk.windowId + "|" + chunk.manifestDigest)
    }

  def executeAsync(
      ranges: Vector[ChunkRange],
      parallelism: Int,
      initialRoot: String,
      runChunk: ChunkRange => ChunkSealResult,
      canceled: () => Boolean = () => false
    )(implicit ec: ExecutionContext): Future[ParallelSnapshotResult] = {
    require(parallelism >= 1 && parallelism <= 16, "parallelism must be within [1, 16]")
    val startNanos = System.nanoTime()
    if (ranges.isEmpty) {
      Future.successful(ParallelSnapshotResult(Vector.empty, initialRoot, 0L, 0L))
    } else {
      val workerSlots = math.min(parallelism, ranges.size)
      val cursor      = new AtomicInteger(0)
      val aborted     = new AtomicBoolean(false)
      val results     = new AtomicReferenceArray[ChunkSealResult](ranges.size)

      val workers: Seq[Future[Unit]] = (0 until workerSlots).map { _ =>
        Future(blocking {
          var idx = cursor.getAndIncrement()
          while (idx < ranges.size) {
            if (aborted.get() || canceled()) {
              aborted.set(true)
              throw new IllegalStateException("parallel chunk snapshot canceled")
            }
            try {
              results.set(idx, runChunk(ranges(idx)))
            } catch {
              case e: Throwable =>
                aborted.set(true)
                throw e
            }
            idx = cursor.getAndIncrement()
          }
        })
      }

      Future.sequence(workers.map(_.transform(r => scala.util.Success(r))(ExecutionContext.parasitic))).map { done =>
        done.collectFirst { case scala.util.Failure(error) => error }.foreach(e => throw e)
        val completed = Vector.tabulate(ranges.size)(results.get)
        validateCompletion(ranges, completed)
        val root      = foldCompletionRoot(initialRoot, completed)
        val totalRows = completed.map(_.rowCount.toLong).sum
        val elapsedMs = math.max(1L, (System.nanoTime() - startNanos) / 1000000L)
        ParallelSnapshotResult(completed, root, totalRows, elapsedMs)
      }
    }
  }

  def execute(
      ranges: Vector[ChunkRange],
      parallelism: Int,
      initialRoot: String,
      runChunk: ChunkRange => ChunkSealResult,
      canceled: () => Boolean = () => false,
      timeout: FiniteDuration = 120.seconds
    )(implicit ec: ExecutionContext): ParallelSnapshotResult =
    Await.result(executeAsync(ranges, parallelism, initialRoot, runChunk, canceled), timeout)
}
