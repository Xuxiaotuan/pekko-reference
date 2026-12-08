package cn.xuyinyin.magic.cdc.algebra

import cn.xuyinyin.magic.cdc.model.{CdcOperation, MySQLCdcEnvelope, MySQLCdcGroup, MySQLCdcSourcePosition}
import spray.json.JsObject

import scala.collection.mutable

/**
 * Execution phase governing whether a closed `Create(k) -> ... -> Delete(k)` cycle within a single
 * batch may algebraically annihilate to the $\mathbb{Z}$-module zero element $0_{\mathbb{Z}}$.
 */
sealed trait CoalescePhase extends Product with Serializable
object CoalescePhase {
  /**
   * Bounded `(B, F]` snapshot catch-up replay phase:
   * Because an asynchronous snapshot chunk read view $R_j \in (t_{\text{Create}}, t_{\text{Delete}})$
   * may have already written the transient row $(k, v_1)$ to $T_{\text{snap}}$, a cycle ending in
   * `Delete(k)` MUST emit one idempotent `Delete(k)` to preserve Theorem 1 convergence ($T_{\text{final}} = S(F)$).
   */
  case object Replaying extends CoalescePhase

  /**
   * Post-`F` steady-state incremental streaming phase:
   * Any `Create(k, v_1)` guarantees $T(k) = \perp$ at the start of the cycle, so `Create(k) -> ... -> Delete(k)`
   * has net $\mathbb{Z}$-weight $+1 - 1 = 0_{\mathbb{Z}}$ and cancels to zero target DML statements
   * (while all `group_ledger` receipts are still recorded atomically).
   */
  case object Streaming extends CoalescePhase
}

/**
 * Phase-aware intra-batch algebraic coalescer grounded in DBSP $\mathbb{Z}$-Set ring algebra
 * (Budiu, McSherry et al., PVLDB 2023 Best Paper, $\mathbb{Z}[A] : A \to \mathbb{Z}$).
 *
 * Telescoping laws per canonical primary key $k$:
 *   - $\text{Create}(k, v_1) \circ \text{Update}(k, v_1 \to v_2) \Longrightarrow \text{Create}(k, v_2)$
 *   - $\text{Update}(k, v_1 \to v_2) \circ \text{Update}(k, v_2 \to v_3) \Longrightarrow \text{Update}(k, v_1 \to v_3)$
 *   - $\text{Update}(k, v_1 \to v_2) \circ \text{Delete}(k, v_2) \Longrightarrow \text{Delete}(k, v_1)$
 *   - $\text{Delete}(k, v_1) \circ \text{Create}(k, v_2) \Longrightarrow \text{Update}(k, v_1 \to v_2)$
 *   - $\text{Create}(k, v_1) \circ \dots \circ \text{Delete}(k, v_n) \Longrightarrow \emptyset$ iff `Streaming`, else $\text{Delete}(k, v_n)$ (`Replaying`)
 */
object CdcZSetBatchFolder {

  final case class FoldStats(
      inputEnvelopes: Int,
      outputEnvelopes: Int,
      zeroAnnihilatedKeys: Int) {
    def coalescedSaved: Int = math.max(0, inputEnvelopes - outputEnvelopes)
  }

  sealed private trait KeyState {
    def toEnvelope: MySQLCdcEnvelope
    def isDelete: Boolean
  }

  final private case class Inserted(
      version: Int,
      key: JsObject,
      latestAfter: JsObject,
      latestSource: MySQLCdcSourcePosition)
      extends KeyState {
    override def isDelete: Boolean = false
    override def toEnvelope: MySQLCdcEnvelope =
      MySQLCdcEnvelope(version, CdcOperation.Create, key, None, Some(latestAfter), latestSource)
  }

  final private case class Modified(
      version: Int,
      key: JsObject,
      initialBefore: Option[JsObject],
      latestAfter: JsObject,
      latestSource: MySQLCdcSourcePosition)
      extends KeyState {
    override def isDelete: Boolean = false
    override def toEnvelope: MySQLCdcEnvelope =
      initialBefore match {
        case Some(bef) => MySQLCdcEnvelope(version, CdcOperation.Update, key, Some(bef), Some(latestAfter), latestSource)
        case None      => MySQLCdcEnvelope(version, CdcOperation.Create, key, None, Some(latestAfter), latestSource)
      }
  }

  final private case class Deleted(
      version: Int,
      key: JsObject,
      initialBefore: Option[JsObject],
      latestSource: MySQLCdcSourcePosition)
      extends KeyState {
    override def isDelete: Boolean = true
    override def toEnvelope: MySQLCdcEnvelope =
      MySQLCdcEnvelope(version, CdcOperation.Delete, key, initialBefore, None, latestSource)
  }

  /**
   * Folds an ordered homogeneous-schema envelope sequence into a minimal equivalent vector.
   *
   * @param envelopes             ordered row envelopes extracted from unapplied `CdcGroup`s
   * @param phase                 [[CoalescePhase.Streaming]] or [[CoalescePhase.Replaying]]
   * @param preserveCrossKeyOrder when `true` (used on tables with secondary `UNIQUE` constraints),
   *                              only contiguous same-PK runs are telescoped so cross-key secondary-unique
   *                              release/claim order is never transposed
   */
  def foldWithStats(
      envelopes: Vector[MySQLCdcEnvelope],
      phase: CoalescePhase,
      preserveCrossKeyOrder: Boolean = false): (Vector[MySQLCdcEnvelope], FoldStats) = {
    if (envelopes.size <= 1) {
      return (envelopes, FoldStats(envelopes.size, envelopes.size, 0))
    }
    if (preserveCrossKeyOrder) {
      return foldContiguousSameKeyOnly(envelopes, phase)
    }

    val states          = mutable.LinkedHashMap.empty[String, KeyState]
    var zeroAnnihilated = 0

    envelopes.foreach { env =>
      val kCanon = MySQLCdcGroup.canonical(env.key)
      states.get(kCanon) match {
        case None =>
          env.op match {
            case CdcOperation.Create | CdcOperation.Read =>
              val aft = env.after.getOrElse(env.key)
              states.put(kCanon, Inserted(env.version, env.key, aft, env.source))
            case CdcOperation.Update =>
              val aft = env.after.getOrElse(env.key)
              states.put(kCanon, Modified(env.version, env.key, env.before, aft, env.source))
            case CdcOperation.Delete =>
              states.put(kCanon, Deleted(env.version, env.key, env.before, env.source))
          }

        case Some(Inserted(_, key, prevAfter, _)) =>
          env.op match {
            case CdcOperation.Create | CdcOperation.Read | CdcOperation.Update =>
              val aft = env.after.getOrElse(prevAfter)
              states.put(kCanon, Inserted(env.version, key, aft, env.source))
            case CdcOperation.Delete =>
              if (phase == CoalescePhase.Streaming) {
                states.remove(kCanon)
                zeroAnnihilated += 1
              } else {
                val bef = env.before.orElse(Some(prevAfter))
                states.put(kCanon, Deleted(env.version, key, bef, env.source))
              }
          }

        case Some(Modified(_, key, initBefore, prevAfter, _)) =>
          env.op match {
            case CdcOperation.Create | CdcOperation.Read | CdcOperation.Update =>
              val aft = env.after.getOrElse(prevAfter)
              states.put(kCanon, Modified(env.version, key, initBefore, aft, env.source))
            case CdcOperation.Delete =>
              val bef = initBefore.orElse(env.before).orElse(Some(prevAfter))
              states.put(kCanon, Deleted(env.version, key, bef, env.source))
          }

        case Some(Deleted(_, key, initBefore, _)) =>
          env.op match {
            case CdcOperation.Create | CdcOperation.Read | CdcOperation.Update =>
              val aft = env.after.getOrElse(key)
              states.put(kCanon, Modified(env.version, key, initBefore, aft, env.source))
            case CdcOperation.Delete =>
              states.put(kCanon, Deleted(env.version, key, initBefore.orElse(env.before), env.source))
          }
      }
    }

    // Emit Deletions ahead of Upserts so a batch shrinks to at most 2 JDBC batch statements (`1 DELETE + 1 UPSERT`)!
    val deletes = Vector.newBuilder[MySQLCdcEnvelope]
    val upserts = Vector.newBuilder[MySQLCdcEnvelope]
    states.valuesIterator.foreach { st =>
      if (st.isDelete) deletes += st.toEnvelope
      else upserts += st.toEnvelope
    }
    val out = deletes.result() ++ upserts.result()
    (out, FoldStats(envelopes.size, out.size, zeroAnnihilated))
  }

  def foldEnvelopes(
      envelopes: Vector[MySQLCdcEnvelope],
      phase: CoalescePhase,
      preserveCrossKeyOrder: Boolean = false): Vector[MySQLCdcEnvelope] =
    foldWithStats(envelopes, phase, preserveCrossKeyOrder)._1

  private def foldContiguousSameKeyOnly(
      envelopes: Vector[MySQLCdcEnvelope],
      phase: CoalescePhase): (Vector[MySQLCdcEnvelope], FoldStats) = {
    val out             = Vector.newBuilder[MySQLCdcEnvelope]
    var zeroAnnihilated = 0
    var i               = 0
    val n               = envelopes.size
    while (i < n) {
      val firstKey = MySQLCdcGroup.canonical(envelopes(i).key)
      var j        = i + 1
      while (j < n && MySQLCdcGroup.canonical(envelopes(j).key) == firstKey) {
        j += 1
      }
      if (j - i == 1) {
        out += envelopes(i)
      } else {
        val (runOut, runStats) = foldWithStats(envelopes.slice(i, j), phase, preserveCrossKeyOrder = false)
        out ++= runOut
        zeroAnnihilated += runStats.zeroAnnihilatedKeys
      }
      i = j
    }
    val result = out.result()
    (result, FoldStats(n, result.size, zeroAnnihilated))
  }
}
