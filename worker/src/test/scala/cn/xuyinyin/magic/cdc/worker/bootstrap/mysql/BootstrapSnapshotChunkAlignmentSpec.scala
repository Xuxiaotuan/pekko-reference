package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Covers wave-aligned chunk planning.
 *
 * The observed problem: 128,000 rows in 10,000-row chunks is 13 chunks; with four chunks in flight the
 * last wave carried one 8,000-row chunk. Repeating the identical measurement gave `CHUNKS_DONE` between
 * `954 ms` and `3,393 ms`, and the difference was the number of waves executed, not throughput. Rounding
 * the chunk count down to a whole number of waves (and widening the chunks to keep full coverage) bounds
 * the wave count deterministically, so the same table takes the same number of waves every run.
 *
 * What must hold:
 *   1. rows are always fully covered — the last chunk ends exactly at `frozenUpper`,
 *   2. the chunk count is a whole multiple of the wave width whenever that is achievable,
 *   3. the plan is never empty and never degrades to a single chunk because of alignment,
 *   4. an unaligned or degenerate request behaves exactly as before.
 */
class BootstrapSnapshotChunkAlignmentSpec extends AnyWordSpec with Matchers {

  "snapshot completion" should {
    "reject missing and substituted ranges even when their indexes look valid" in {
      val ranges = Vector(ChunkRange(0, None, "10"), ChunkRange(1, Some("10"), "20"))
      val done = ranges.map(r => ChunkSealResult(r, "w" + r.index, "digest", 3, 1L))
      ParallelChunkSnapshotExecutor.validateCompletion(ranges, done)
      intercept[IllegalArgumentException](ParallelChunkSnapshotExecutor.validateCompletion(ranges, done.take(1)))
      intercept[IllegalArgumentException](ParallelChunkSnapshotExecutor.validateCompletion(ranges,
        done.updated(1, done.last.copy(range = ranges.last.copy(lower = Some("12"))))))
    }
  }

  /** Replays the loop in `planChunks` for an integer key span, so the assertions are about the real plan. */
  private def plan(span: BigInt, chunkRows: BigInt, waveWidth: Int): Vector[BigInt] = {
    val step  = BootstrapSnapshot.alignedChunkStep(span, chunkRows, waveWidth)
    val max   = span
    var cur   = BigInt(1)
    val out   = Vector.newBuilder[BigInt]
    while (cur <= max) {
      val bound = (cur + step - 1).min(max)
      out += (bound - cur + 1)
      cur = bound + 1
    }
    out.result()
  }

  "wave aligned chunk planning" should {

    "cover every row exactly once, ending at the frozen upper bound" in {
      for {
        span  <- Seq(BigInt(1), BigInt(9_999), BigInt(10_000), BigInt(128_000), BigInt(128_001), BigInt(999_999))
        width <- Seq(1, 2, 3, 4, 8)
      } {
        val chunks = plan(span, BigInt(10_000), width)
        withClue(s"span=$span width=$width: ") {
          chunks.sum shouldBe span
          chunks.count(_ <= 0) shouldBe 0
        }
      }
    }

    "fold a partial trailing wave into the preceding chunks" in {
      // 128,000 / 10,000 = 13 chunks; 13 is not a multiple of 4, so a naive plan runs four waves.
      // Aligned to 4 it must run exactly three full waves of four chunks.
      val chunks = plan(BigInt(128_000), BigInt(10_000), 4)
      chunks.size shouldBe 12
      chunks.size % 4 shouldBe 0
      // Chunks are equal up to integer rounding: the span does not divide evenly by 12, so the leftover of
      // at most `waveWidth` keys lands in the last chunk instead of forming a thirteenth chunk. That is
      // 0.01% of a chunk, so no wave is materially shorter than another.
      (chunks.max - chunks.min) should be <= BigInt(4)
      chunks.max.toDouble / chunks.min.toDouble should be < 1.001
    }

    "keep the unaligned plan when the width is one" in {
      plan(BigInt(128_000), BigInt(10_000), 1).size shouldBe 13
    }

    "never collapse to a single chunk because of alignment" in {
      // 9 rows with a width of 8: the natural count (1) is already below one full wave, so the configured
      // chunk size must win rather than being widened to the whole span.
      plan(BigInt(9), BigInt(10_000), 8).size shouldBe 1
      plan(BigInt(45_000), BigInt(10_000), 8).size shouldBe 5 // 4 waves of 1 is not achievable; keep natural
    }

    "leave a span smaller than one chunk as a single chunk" in {
      plan(BigInt(500), BigInt(10_000), 4) shouldBe Vector(BigInt(500))
    }

    "be a no-op for degenerate inputs" in {
      BootstrapSnapshot.alignedChunkStep(BigInt(0), BigInt(10_000), 4) shouldBe BigInt(10_000)
      BootstrapSnapshot.alignedChunkStep(BigInt(128_000), BigInt(0), 4) shouldBe BigInt(0)
      BootstrapSnapshot.alignedChunkStep(BigInt(128_000), BigInt(10_000), 0) shouldBe BigInt(10_000)
    }

    "shrink the wave count rather than grow it" in {
      // The alignment must never add work: three waves is strictly fewer than the four an unaligned plan
      // needs, and the total rows are identical.
      val unaligned = plan(BigInt(128_000), BigInt(10_000), 1)
      val aligned   = plan(BigInt(128_000), BigInt(10_000), 4)
      (unaligned.size + 3) / 4 shouldBe 4
      aligned.size / 4 shouldBe 3
      aligned.sum shouldBe unaligned.sum
    }
  }
}
