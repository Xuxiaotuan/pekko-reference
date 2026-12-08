package cn.xuyinyin.magic.cdc.worker.causality

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import spray.json._

import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.hashing.MurmurHash3

/**
 * Multi-unique-key causal conflict detector & dynamic DAG barrier scheduler
 * (modeled directly after PingCAP TiCDC `pkg/causality/slot.go`).
 *
 * Why primary-key hashing alone fails on tables with secondary `UNIQUE` constraints:
 *   Consider `DELETE(id = 1, email = 'alice@x.com')` followed by `INSERT(id = 2, email = 'alice@x.com')`.
 *   Because `id = 1` and `id = 2` hash to different primary-key lanes, an out-of-order concurrent worker
 *   can execute `INSERT(id = 2)` BEFORE `DELETE(id = 1)`, triggering `1062 Duplicate entry` / `23505 unique_violation`!
 *
 * Invariant:
 *   1. Every group extracts canonical tokens for BOTH its primary key(s) AND every non-null secondary
 *      unique index tuple (`before` and `after` images).
 *   2. Tokens map into a fixed power-of-two slot array (`numSlots = 1024`), acquired in **strictly
 *      ascending slot order** (`sorted.distinct`) to guarantee 100% deadlock freedom.
 *   3. Disjoint `(PK ∪ UK)` groups execute concurrently across worker lanes with zero waiting, while
 *      any two groups sharing either a PK or a secondary UK serialize strictly in binlog commit order.
 */
final class CausalitySlotDetector(
    val secondaryUniqueKeys: Vector[Vector[String]],
    val numSlots: Int = 1024) {
  require(numSlots >= 16 && Integer.bitCount(numSlots) == 1, "numSlots must be a power of two >= 16")

  private val slotMask = numSlots - 1
  private val normalizedUks: Vector[Vector[String]] =
    secondaryUniqueKeys.map(_.map(_.toLowerCase(Locale.ROOT))).filter(_.nonEmpty).distinct

  private val slots: Array[AtomicReference[Future[Unit]]] =
    Array.fill(numSlots)(new AtomicReference[Future[Unit]](Future.successful(())))

  def hasSecondaryUniqueKeys: Boolean = normalizedUks.nonEmpty

  private def slotForToken(token: String): Int =
    MurmurHash3.stringHash(token) & slotMask

  /** Extracts sorted, deduplicated slot indices touched by `rawGroup` across PK and all secondary UKs. */
  def extractConflictSlots(rawGroup: String): Vector[Int] = {
    val touched = mutable.TreeSet.empty[Int]
    val obj     = rawGroup.parseJson.asJsObject.fields
    val members = obj("members").asInstanceOf[JsArray].elements
    members.foreach { m =>
      val env    = m.asJsObject.fields("envelope").asJsObject.fields
      val pkJson = MySQLCdcGroup.canonical(env("key"))
      touched += slotForToken("pk:" + pkJson)

      if (normalizedUks.nonEmpty) {
        def extractImageUks(fieldOpt: Option[JsValue]): Unit =
          fieldOpt.foreach {
            case JsObject(rowFields) =>
              val byLower = rowFields.map { case (k, v) => k.toLowerCase(Locale.ROOT) -> v }
              normalizedUks.foreach { ukCols =>
                val vals = ukCols.flatMap(byLower.get)
                // SQL standard: NULL values in secondary UNIQUE indexes do not conflict with each other
                if (vals.size == ukCols.size && !vals.contains(JsNull)) {
                  val token = "uk:" + ukCols.mkString(",") + ":" + JsArray(vals).compactPrint
                  touched += slotForToken(token)
                }
              }
            case _ => ()
          }

        extractImageUks(env.get("before"))
        extractImageUks(env.get("after"))
      }
    }
    touched.toVector
  }

  /**
   * Registers `op` in canonical ascending slot order across all touched `(PK ∪ UK)` slots,
   * executing `op` only after all causal predecessors on those slots have completed.
   */
  def enqueueCausal[A](rawGroup: String)(op: => Future[A])(implicit ec: ExecutionContext): Future[A] = {
    val slotIndices = extractConflictSlots(rawGroup)
    val donePromise = Promise[Unit]()
    val deps        = slotIndices.map(idx => slots(idx).getAndSet(donePromise.future).recover { case _ => () }(ExecutionContext.parasitic))
    val ready       = if (deps.size == 1) deps.head else Future.sequence(deps).map(_ => ())(ExecutionContext.parasitic)
    val ran         = ready.flatMap(_ => op)(ec)
    ran.onComplete(_ => donePromise.trySuccess(()))(ExecutionContext.parasitic)
    ran
  }

  def drainAllSlots()(implicit ec: ExecutionContext): Future[Unit] =
    Future.sequence(slots.toVector.map(_.get().recover { case _ => () }(ExecutionContext.parasitic))).map(_ => ())(ec)
}
