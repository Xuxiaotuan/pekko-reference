package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup

import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{Await, ExecutionContext, Future}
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
 * Each chunk runs with its own isolated RR read view and independent LOW/HIGH fence
 * window under a bounded concurrency permit. Regardless of chunk completion order,
 * the baseline Merkle completion root is folded strictly in ascending ordinal order
 * (0 -> 1 -> ... -> n-1), producing a byte-identical root to serial execution.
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

  def foldCompletionRoot(initialRoot: String, orderedChunks: Vector[ChunkSealResult]): String = {
    orderedChunks.zipWithIndex.foldLeft(initialRoot) { case (parent, (chunk, expectedIdx)) =>
      require(chunk.range.index == expectedIdx.toLong, s"out-of-order chunk index ${chunk.range.index} != $expectedIdx")
      MySQLCdcGroup.hash(parent + "|" + chunk.range.index + "|" + chunk.windowId + "|" + chunk.manifestDigest)
    }
  }

  def execute(
      ranges: Vector[ChunkRange],
      parallelism: Int,
      initialRoot: String,
      runChunk: ChunkRange => ChunkSealResult,
      canceled: () => Boolean = () => false,
      timeout: FiniteDuration = 120.seconds
    )(implicit ec: ExecutionContext): ParallelSnapshotResult = {
    require(parallelism >= 1 && parallelism <= 16, "parallelism must be within [1, 16]")
    val startNanos = System.nanoTime()
    if (ranges.isEmpty) {
      return ParallelSnapshotResult(Vector.empty, initialRoot, 0L, 0L)
    }
    val permits = new Semaphore(parallelism)
    val aborted = new AtomicBoolean(false)

    val futures: Vector[Future[ChunkSealResult]] = ranges.map { range =>
      Future {
        permits.acquire()
        try {
          if (aborted.get() || canceled()) throw new IllegalStateException("parallel chunk snapshot canceled")
          runChunk(range)
        } catch {
          case e: Throwable =>
            aborted.set(true)
            throw e
        } finally permits.release()
      }
    }

    val completed = Await.result(Future.sequence(futures), timeout).sortBy(_.range.index)
    val root      = foldCompletionRoot(initialRoot, completed)
    val totalRows = completed.map(_.rowCount.toLong).sum
    val elapsedMs = math.max(1L, (System.nanoTime() - startNanos) / 1000000L)
    ParallelSnapshotResult(completed, root, totalRows, elapsedMs)
  }
}
