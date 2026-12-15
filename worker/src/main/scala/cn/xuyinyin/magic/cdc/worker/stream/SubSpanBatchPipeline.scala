package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcGroup, CdcGroupProtocol}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  BatchCheckpoint,
  BatchCommitResult,
  BatchShapeDiagnostics,
  CdcCapturedBatch,
  CdcFastJson,
  Committed,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol
}
import cn.xuyinyin.magic.cdc.spi.{SinkApplyEngine, TargetSchemaEvolver}
import cn.xuyinyin.magic.cdc.worker.causality.CausalitySlotDetector

import org.apache.pekko.Done
import spray.json._

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.Failure
import scala.util.hashing.MurmurHash3

/**
 * $O(1)$ doubly-linked list + hash-index tracker for out-of-order batch completions
 * (modeled directly after PingCAP TiCDC `maintainer/replica/table_progress.go`).
 *
 * Tracks in-flight batch sequences `[seq_0, seq_1, ...]` so callers can query both
 * `inFlightCount` and the contiguous hole-free `resolvedBatchSeq` watermark in $O(1)$ time.
 */
final class ContiguousFrontierTracker(initialResolvedSeq: Long = -1L) {

  final private class Node(val seq: Long) {
    var prev: Node = _
    var next: Node = _
  }

  private val lock        = new AnyRef
  private val bySeq       = new ConcurrentHashMap[java.lang.Long, Node]()
  private var head: Node  = _
  private var tail: Node  = _
  private val highestSeen = new AtomicLong(initialResolvedSeq)
  private val resolvedRef = new AtomicLong(initialResolvedSeq)

  def register(batchSeq: Long): Unit = lock.synchronized {
    val key = java.lang.Long.valueOf(batchSeq)
    if (!bySeq.containsKey(key)) {
      val node = new Node(batchSeq)
      if (tail == null) {
        head = node
        tail = node
      } else {
        tail.next = node
        node.prev = tail
        tail = node
      }
      bySeq.put(key, node)
      if (batchSeq > highestSeen.get()) highestSeen.set(batchSeq)
    }
  }

  def markCompleted(batchSeq: Long): Long = lock.synchronized {
    val removed = bySeq.remove(java.lang.Long.valueOf(batchSeq))
    if (removed != null) {
      if (removed.prev != null) removed.prev.next = removed.next
      else head = removed.next
      if (removed.next != null) removed.next.prev = removed.prev
      else tail = removed.prev
      removed.prev = null
      removed.next = null
    }
    val nextResolved =
      if (head != null) head.seq - 1L
      else highestSeen.get()
    if (nextResolved > resolvedRef.get()) {
      resolvedRef.set(nextResolved)
    }
    resolvedRef.get()
  }

  def resolvedBatchSequence: Long = resolvedRef.get()

  def inFlightCount: Int = bySeq.size()
}

/**
 * Intra-table $K$-way primary-key hash-sharded sink pipeline (`P3`: `SubSpanBatchPipeline`).
 *
 * Combines two battle-tested distributed CDC techniques without violating $T \prec J \prec L \prec D$:
 *   1. **Cross-Batch Per-Lane FIFO Chaining**: Each lane $i \in [0, K)$ maintains its own asynchronous
 *      FIFO `Future` tail (`laneTails(i)`). Same-PK mutations across `W` overlapping batches always map
 *      to the same lane and execute strictly in commit order, whereas disjoint-PK mutations on fast lanes
 *      overtake slow I/O on sibling lanes without head-of-line blocking.
 *   2. **Dual-Slot Partial Alignment for Cross-Key PK Updates (`pk.d + pk.c`, inspired by TiCDC `slots.go`)**:
 *      When a group updates a primary key from $k_{\text{old}}$ (lane $a$) to $k_{\text{new}}$ (lane $b$),
 *      ONLY lanes $\min(a, b)$ and $\max(a, b)$ synchronize across that group while all other $K - 2$
 *      unaffected lanes continue executing concurrently with zero global stall.
 */
object SubSpanBatchPipeline {
  sealed private trait Segment
  final private case class SingleLaneRun(
      lane: Int,
      rawGroups: Vector[String],
      parsedGroups: Option[Vector[MySQLCdcGroup]])
      extends Segment
  final private case class DualLaneBarrier(
      laneA: Int,
      laneB: Int,
      rawGroup: String,
      parsedGroup: Option[MySQLCdcGroup])
      extends Segment

  private val MaxCachedIdentityProtocols = 4096
  private val protocolByIdentityCache    = new ConcurrentHashMap[String, Option[CdcGroupProtocol]]()

  private def resolveProtocolFromUpperBound(upperBound: String): Option[CdcGroupProtocol] =
    if (upperBound == null || upperBound.isEmpty || upperBound == "{}") None
    else {
      val cached = protocolByIdentityCache.get(upperBound)
      if (cached != null) cached
      else {
        val parsed = scala.util
          .Try {
            val fields = CdcFastJson.parseJsValue(upperBound).asJsObject.fields
            fields.get("groupProtocol").map(MySQLCdcGroupProtocol.parse)
          }
          .toOption
          .flatten
        if (protocolByIdentityCache.size() >= MaxCachedIdentityProtocols) protocolByIdentityCache.clear()
        protocolByIdentityCache.put(upperBound, parsed)
        parsed
      }
    }
}

final class SubSpanBatchPipeline(
    underlying: SinkApplyEngine,
    val subSpanParallelism: Int = 4,
    explicitProtocol: Option[CdcGroupProtocol] = None,
    val secondaryUniqueKeys: Vector[Vector[String]] = Vector.empty)
    extends SinkApplyEngine {
  import SubSpanBatchPipeline.{DualLaneBarrier, Segment, SingleLaneRun}
  require(subSpanParallelism >= 1 && subSpanParallelism <= 32, "subSpanParallelism must be in [1, 32]")

  val frontier     = new ContiguousFrontierTracker()
  val causalityOpt = if (secondaryUniqueKeys.nonEmpty) Some(new CausalitySlotDetector(secondaryUniqueKeys)) else None

  @volatile private var currentAborted = new AtomicBoolean(false)
  @volatile private var currentAbortEx = Option.empty[Throwable]

  private val laneLocks: Vector[AtomicReference[Future[Unit]]] =
    Vector.fill(subSpanParallelism)(new AtomicReference[Future[Unit]](Future.successful(())))

  /** Clears the failed-epoch poison flag before a fresh stream incarnation materializes from durable `J`. */
  def resetStreamEpoch(): Unit = synchronized {
    currentAborted.set(true)
    currentAborted = new AtomicBoolean(false)
    currentAbortEx = None
  }

  private def guardNotPoisoned[A](epochFlag: AtomicBoolean)(op: => Future[A]): Future[A] =
    if (epochFlag.get()) {
      Future.failed(currentAbortEx.getOrElse(new IllegalStateException("sub-span stream epoch aborted by prior batch failure")))
    } else {
      val f = scala.util.Try(op).fold(Future.failed, identity)
      f.andThen {
        case Failure(err) =>
          currentAbortEx = Some(err)
          epochFlag.set(true)
        case _ => ()
      }(ExecutionContext.parasitic)
    }

  /** Enqueues `op` strictly behind all prior work on `lane`; if an earlier batch in this stream epoch failed, aborts without mutating `T`. */
  private def enqueueOnLane[A](lane: Int, epochFlag: AtomicBoolean)(op: => Future[A])(implicit ec: ExecutionContext): Future[A] = {
    val donePromise = Promise[Unit]()
    val prev        = laneLocks(lane).getAndSet(donePromise.future)
    val ran = prev.recover { case _ => () }(ExecutionContext.parasitic).flatMap { _ =>
      guardNotPoisoned(epochFlag)(op)
    }(ec)
    ran.onComplete(_ => donePromise.trySuccess(()))(ExecutionContext.parasitic)
    ran
  }

  /** Enqueues a dual-lane (`pk.d + pk.c`) operation across `(laneA, laneB)` in canonical ascending lane order (`min, max`). */
  private def enqueueOnDualLanes[A](
      laneA: Int,
      laneB: Int,
      epochFlag: AtomicBoolean
    )(op: => Future[A]
    )(implicit ec: ExecutionContext): Future[A] =
    if (laneA == laneB) enqueueOnLane(laneA, epochFlag)(op)
    else {
      val lo          = math.min(laneA, laneB)
      val hi          = math.max(laneA, laneB)
      val donePromise = Promise[Unit]()
      val prevLo      = laneLocks(lo).getAndSet(donePromise.future)
      val prevHi      = laneLocks(hi).getAndSet(donePromise.future)
      val bothReady = prevLo
        .recover { case _ => () }(ExecutionContext.parasitic)
        .zip(prevHi.recover { case _ => () }(ExecutionContext.parasitic))
      val ran = bothReady.flatMap { _ =>
        guardNotPoisoned(epochFlag)(op)
      }(ec)
      ran.onComplete(_ => donePromise.trySuccess(()))(ExecutionContext.parasitic)
      ran
    }

  /** Awaits completion of all in-flight lane operations (invoked automatically before Online DDL schema transitions). */
  def drainAllLanes()(implicit ec: ExecutionContext): Future[Done] = {
    val snapshots = laneLocks.map(_.get().recover { case _ => () }(ExecutionContext.parasitic))
    val causalF   = causalityOpt.fold(Future.successful(()))(_.drainAllSlots()(ec))
    Future.sequence(snapshots).zip(causalF).map(_ => Done)(ec)
  }

  /** Wraps a [[TargetSchemaEvolver]] so Online DDL `ALTER TABLE` drains in-flight lanes whenever `schemaFingerprint` changes. */
  def wrapSchemaEvolver(evolver: TargetSchemaEvolver): TargetSchemaEvolver =
    if (subSpanParallelism <= 1 || evolver == TargetSchemaEvolver.NoOp) evolver
    else
      new TargetSchemaEvolver {
        private val lastSeenSchemaFp = new AtomicReference[String]("")
        override def ensureSchema(
            subscriptionId: String,
            batch: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[Done] = {
          val epochFlag = currentAborted
          val fp = scala.util
            .Try(batch.cursor.upperBound.parseJson.asJsObject.fields.get("schemaFingerprint"))
            .toOption
            .flatten
            .collect { case JsString(s) => s }
            .getOrElse("")
          val prevFp          = lastSeenSchemaFp.get()
          val sameKnownSchema = fp.nonEmpty && prevFp.nonEmpty && fp == prevFp
          if (sameKnownSchema) {
            guardNotPoisoned(epochFlag)(evolver.ensureSchema(subscriptionId, batch)(ec))
          } else {
            // Drain every in-flight lane and causal slot BEFORE any potential schema transition
            // (including missing-fingerprint fallback to latest schema), then verify the stream
            // epoch was not poisoned by a failed old-schema batch before mutating target DDL.
            drainAllLanes()(ec).flatMap { _ =>
              guardNotPoisoned(epochFlag) {
                evolver.ensureSchema(subscriptionId, batch)(ec).map { d =>
                  if (fp.nonEmpty) lastSeenSchemaFp.set(fp)
                  d
                }(ec)
              }
            }(ec)
          }
        }
      }

  private def laneForKey(key: JsValue): Int = {
    // Callers outside the session factory may not provide column metadata.
    // Without a proved database comparator text and decimal keys share one lane.
    val fields = key.asJsObject.fields
    if (fields.values.forall {
      case JsNumber(n) => n.isWhole
      case _ => false
    }) math.floorMod(MurmurHash3.stringHash(MySQLCdcGroup.canonical(key)), subSpanParallelism)
    else 0
  }

  private def classifyParsedGroupLanes(group: MySQLCdcGroup): (Int, Int) = {
    val members = group.members
    if (members.size == 1) {
      val ln = laneForKey(members.head._2.key)
      (ln, ln)
    } else {
      val lnA = laneForKey(members.head._2.key)
      val lnB = laneForKey(members.last._2.key)
      (lnA, lnB)
    }
  }

  private def classifyGroupLanes(rawGroup: String): (Int, Int) = {
    val obj     = CdcFastJson.parseJsValue(rawGroup).asJsObject.fields
    val members = obj("members").asInstanceOf[JsArray].elements
    if (members.size == 1) {
      val env = members.head.asJsObject.fields("envelope").asJsObject.fields
      val key = env("key")
      val ln  = laneForKey(key)
      (ln, ln)
    } else {
      val firstEnv = members.head.asJsObject.fields("envelope").asJsObject.fields
      val lastEnv  = members.last.asJsObject.fields("envelope").asJsObject.fields
      val lnA      = laneForKey(firstEnv("key"))
      val lnB      = laneForKey(lastEnv("key"))
      (lnA, lnB)
    }
  }

  private def resolveBatchProtocol(batch: CdcCapturedBatch): Option[CdcGroupProtocol] =
    explicitProtocol
      .orElse(batch.peekParsedGroups.map(_._1))
      .orElse(SubSpanBatchPipeline.resolveProtocolFromUpperBound(batch.cursor.upperBound))

  /**
   * Decomposes `rows` into maximal parallel per-lane segments while preserving exact causal order
   * across any cross-lane `pk.d + pk.c` primary-key migration.
   */
  private def planSegments(
      rows: Vector[String],
      parsedOpt: Option[Vector[MySQLCdcGroup]]): Vector[Segment] = {
    val openRawByLane = Array.fill(subSpanParallelism)(mutable.ArrayBuffer.empty[String])
    val openParsedByLane =
      if (parsedOpt.isDefined) Array.fill(subSpanParallelism)(mutable.ArrayBuffer.empty[MySQLCdcGroup])
      else Array.empty[mutable.ArrayBuffer[MySQLCdcGroup]]
    val segments = Vector.newBuilder[Segment]

    def flushLane(ln: Int): Unit =
      if (openRawByLane(ln).nonEmpty) {
        val segParsed =
          if (parsedOpt.isDefined) {
            val v = openParsedByLane(ln).toVector
            openParsedByLane(ln).clear()
            Some(v)
          } else None
        segments += SingleLaneRun(ln, openRawByLane(ln).toVector, segParsed)
        openRawByLane(ln).clear()
      }

    parsedOpt match {
      case Some(parsedGroups) =>
        var idx = 0
        val n   = rows.size
        while (idx < n) {
          val raw        = rows(idx)
          val grp        = parsedGroups(idx)
          val (lnA, lnB) = classifyParsedGroupLanes(grp)
          if (lnA == lnB) {
            openRawByLane(lnA) += raw
            openParsedByLane(lnA) += grp
          } else {
            flushLane(math.min(lnA, lnB))
            flushLane(math.max(lnA, lnB))
            segments += DualLaneBarrier(lnA, lnB, raw, Some(grp))
          }
          idx += 1
        }
      case None =>
        rows.foreach { raw =>
          val (lnA, lnB) = classifyGroupLanes(raw)
          if (lnA == lnB) {
            openRawByLane(lnA) += raw
          } else {
            // Flush ONLY the 2 involved lanes `(lnA, lnB)`; all other `K - 2` lanes keep accumulating uninterrupted!
            flushLane(math.min(lnA, lnB))
            flushLane(math.max(lnA, lnB))
            segments += DualLaneBarrier(lnA, lnB, raw, None)
          }
        }
    }
    var ln = 0
    while (ln < subSpanParallelism) {
      flushLane(ln)
      ln += 1
    }
    segments.result()
  }

  private def countTotalEvents(batch: CdcCapturedBatch, parsedOpt: Option[Vector[MySQLCdcGroup]]): Long =
    parsedOpt match {
      case Some(groups) => groups.iterator.map(_.members.size.toLong).sum
      case None =>
        batch.rows.iterator.map { r =>
          scala.util
            .Try(CdcFastJson.parseJsValue(r).asJsObject.fields("members").asInstanceOf[JsArray].elements.size.toLong)
            .getOrElse(1L)
        }.sum
    }

  override def commit(
      subscriptionId: String,
      executionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] = {
    frontier.register(batch.batchSequence)
    val epochFlag    = currentAborted
    def write(part: CdcCapturedBatch): Future[BatchCommitResult] = underlying match {
      case admitted: AdmittedSinkApplyEngine =>
        admitted.commitWhile(subscriptionId, executionId, part, () => !epochFlag.get())
      case other => other.commit(subscriptionId, executionId, part)
    }
    val startedNanos = System.nanoTime()
    val fut: Future[BatchCommitResult] =
      if (subSpanParallelism <= 1 || batch.rows.isEmpty) {
        guardNotPoisoned(epochFlag)(write(batch))
      } else if (causalityOpt.isDefined) {
        // Multi-unique-key causal slot mode (`P5`): schedules each group along sorted `(PK ∪ UK)` conflict slots!
        val detector    = causalityOpt.get
        val protoOpt    = resolveBatchProtocol(batch)
        val parsedOpt   = protoOpt.flatMap(p => scala.util.Try(batch.parsedGroups(p)).toOption)
        val totalEvents = countTotalEvents(batch, parsedOpt)
        val groupFuts = batch.rows.zipWithIndex.map { case (rawGroup, gIdx) =>
          val baseSub = batch.copy(batchId = s"${batch.batchId}-uk$gIdx", rows = Vector(rawGroup))
          val subBatch = (protoOpt, parsedOpt) match {
            case (Some(p), Some(gs)) => baseSub.withParsedGroups(p, Vector(gs(gIdx)))
            case _                   => baseSub
          }
          detector.enqueueCausal(rawGroup) {
            guardNotPoisoned(epochFlag)(write(subBatch))
          }(ec)
        }
        Future.sequence(groupFuts).map { results =>
          val mergedCkpt = BatchCheckpoint(
            batch.sourceNodeId,
            batch.partitionId,
            batch.batchSequence,
            batch.batchId,
            batch.cursor.toSourceCursor,
            totalEvents,
            totalEvents
          )
          if (results.exists(_.isInstanceOf[Committed])) Committed(mergedCkpt)
          else AlreadyCommitted(mergedCkpt)
        }(ec)
      } else if (batch.rows.size == 1) {
        val protoOpt  = resolveBatchProtocol(batch)
        val parsedOpt = protoOpt.flatMap(p => scala.util.Try(batch.parsedGroups(p)).toOption)
        val (lnA, lnB) = parsedOpt match {
          case Some(gs) => classifyParsedGroupLanes(gs.head)
          case None     => classifyGroupLanes(batch.rows.head)
        }
        enqueueOnDualLanes(lnA, lnB, epochFlag) {
          write(batch)
        }
      } else {
        val protoOpt    = resolveBatchProtocol(batch)
        val parsedOpt   = protoOpt.flatMap(p => scala.util.Try(batch.parsedGroups(p)).toOption)
        val segments    = planSegments(batch.rows, parsedOpt)
        val totalEvents = countTotalEvents(batch, parsedOpt)
        BatchShapeDiagnostics.onCommitPlan(
          batch.rows.size,
          segments.size,
          segments
            .map {
              case SingleLaneRun(ln, _, _)         => ln
              case DualLaneBarrier(lnA, lnB, _, _) => math.min(lnA, lnB)
            }
            .distinct
            .size)
        val segFutures = segments.zipWithIndex.map {
          case (SingleLaneRun(ln, segRows, segParsedOpt), segIdx) =>
            val baseSub = batch.copy(batchId = s"${batch.batchId}-s$segIdx-l$ln", rows = segRows)
            val subBatch = (protoOpt, segParsedOpt) match {
              case (Some(p), Some(gs)) => baseSub.withParsedGroups(p, gs)
              case _                   => baseSub
            }
            enqueueOnLane(ln, epochFlag) {
              write(subBatch)
            }
          case (DualLaneBarrier(lnA, lnB, rawGroup, parsedGrpOpt), segIdx) =>
            val baseSub = batch.copy(batchId = s"${batch.batchId}-s$segIdx-pk-$lnA-$lnB", rows = Vector(rawGroup))
            val subBatch = (protoOpt, parsedGrpOpt) match {
              case (Some(p), Some(g)) => baseSub.withParsedGroups(p, Vector(g))
              case _                  => baseSub
            }
            enqueueOnDualLanes(lnA, lnB, epochFlag) {
              write(subBatch)
            }
        }
        Future.sequence(segFutures).map { results =>
          val mergedCkpt = BatchCheckpoint(
            batch.sourceNodeId,
            batch.partitionId,
            batch.batchSequence,
            batch.batchId,
            batch.cursor.toSourceCursor,
            totalEvents,
            totalEvents
          )
          if (results.exists(_.isInstanceOf[Committed])) Committed(mergedCkpt)
          else AlreadyCommitted(mergedCkpt)
        }(ec)
      }

    fut.andThen { case scala.util.Success(_) =>
      frontier.markCompleted(batch.batchSequence)
      BatchShapeDiagnostics.onCommitDone(subscriptionId, batch.rows.size, (System.nanoTime() - startedNanos) / 1000000L)
    }(ExecutionContext.parasitic)
  }
}
