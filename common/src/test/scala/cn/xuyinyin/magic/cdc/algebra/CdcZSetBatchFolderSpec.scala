package cn.xuyinyin.magic.cdc.algebra

import cn.xuyinyin.magic.cdc.model.{CdcOperation, MySQLCdcEnvelope, MySQLCdcSourcePosition}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

final class CdcZSetBatchFolderSpec extends AnyWordSpec with Matchers {

  private def src(pos: Long) =
    MySQLCdcSourcePosition("cap-1", "shop", "orders", snapshot = false, Some("bin.1"), Some(pos), Some(0), None)

  private def row(id: Long, cents: Long): JsObject =
    JsObject("id" -> JsNumber(id), "cents" -> JsNumber(cents))

  private def key(id: Long): JsObject = JsObject("id" -> JsNumber(id))

  "CdcZSetBatchFolder (P4 DBSP Z-Set Ring Algebra)" should {

    "telescope 50 consecutive updates on a hot primary key into a single Update(initialBefore -> finalAfter)" in {
      val envs = (1 to 50).toVector.map { i =>
        MySQLCdcEnvelope(1, CdcOperation.Update, key(42L), Some(row(42L, i - 1L)), Some(row(42L, i.toLong)), src(i.toLong))
      }
      val (folded, stats) = CdcZSetBatchFolder.foldWithStats(envs, CoalescePhase.Streaming)
      folded.size shouldBe 1
      stats.coalescedSaved shouldBe 49
      folded.head.op shouldBe CdcOperation.Update
      folded.head.before shouldBe Some(row(42L, 0L))
      folded.head.after shouldBe Some(row(42L, 50L))
    }

    "annihilate Create -> Update -> Delete to 0_Z in STREAMING phase while preserving 1 Delete in REPLAYING phase (Theorem 1)" in {
      val transientCycle = Vector(
        MySQLCdcEnvelope(1, CdcOperation.Create, key(99L), None, Some(row(99L, 100L)), src(1L)),
        MySQLCdcEnvelope(1, CdcOperation.Update, key(99L), Some(row(99L, 100L)), Some(row(99L, 250L)), src(2L)),
        MySQLCdcEnvelope(1, CdcOperation.Delete, key(99L), Some(row(99L, 250L)), None, src(3L))
      )

      // 1. STREAMING phase: T(99) = bottom is guaranteed -> cancels to empty vector (0 target DML!)
      val (streamFolded, streamStats) = CdcZSetBatchFolder.foldWithStats(transientCycle, CoalescePhase.Streaming)
      streamFolded shouldBe empty
      streamStats.zeroAnnihilatedKeys shouldBe 1
      streamStats.coalescedSaved shouldBe 3

      // 2. REPLAYING (B, F] phase: an asynchronous snapshot chunk R_j in (t_1, t_3) may have scanned (99, 100)!
      //    Emitting 1 Delete(99) guarantees T_final(99) = bottom = S(F)(99)!
      val (replayFolded, replayStats) = CdcZSetBatchFolder.foldWithStats(transientCycle, CoalescePhase.Replaying)
      replayFolded.size shouldBe 1
      replayStats.zeroAnnihilatedKeys shouldBe 0
      replayFolded.head.op shouldBe CdcOperation.Delete
      replayFolded.head.key shouldBe key(99L)
      replayFolded.head.before shouldBe defined
    }

    "order all folded Deletions ahead of Upserts and preserve cross-key order when preserveCrossKeyOrder = true" in {
      val mixed = Vector(
        MySQLCdcEnvelope(1, CdcOperation.Create, key(1L), None, Some(row(1L, 10L)), src(1L)),
        MySQLCdcEnvelope(1, CdcOperation.Delete, key(2L), Some(row(2L, 20L)), None, src(2L)),
        MySQLCdcEnvelope(1, CdcOperation.Update, key(1L), Some(row(1L, 10L)), Some(row(1L, 99L)), src(3L)),
        MySQLCdcEnvelope(1, CdcOperation.Update, key(3L), Some(row(3L, 30L)), Some(row(3L, 40L)), src(4L)),
        MySQLCdcEnvelope(1, CdcOperation.Delete, key(3L), Some(row(3L, 40L)), None, src(5L))
      )

      val (folded, _) = CdcZSetBatchFolder.foldWithStats(mixed, CoalescePhase.Streaming, preserveCrossKeyOrder = false)
      folded.map(e => (e.op, e.key)) shouldBe Vector(
        (CdcOperation.Delete, key(2L)),
        (CdcOperation.Delete, key(3L)),
        (CdcOperation.Create, key(1L))
      )
      folded.last.after shouldBe Some(row(1L, 99L))

      // Contiguous-only mode keeps cross-key interleaving untouched while still folding adjacent key=3 ops!
      val (contig, _) = CdcZSetBatchFolder.foldWithStats(mixed, CoalescePhase.Streaming, preserveCrossKeyOrder = true)
      contig.map(e => (e.op, e.key)) shouldBe Vector(
        (CdcOperation.Create, key(1L)),
        (CdcOperation.Delete, key(2L)),
        (CdcOperation.Update, key(1L)),
        (CdcOperation.Delete, key(3L))
      )
    }
  }
}
