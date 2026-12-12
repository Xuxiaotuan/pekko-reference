package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import cn.xuyinyin.magic.cdc.journal.{BootstrapFold, BootstrapProgress}
import cn.xuyinyin.magic.cdc.model.JsonFields._
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.worker.bootstrap.{BootstrapRunner, BootstrapStepContinuation}

import spray.json._

import java.util.concurrent.{Executors, ThreadFactory}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

/**
 * Encapsulates the baseline snapshot execution strategies driven by [[BootstrapRunner]]:
 *
 *   1. **Lockless Fast Parallel Snapshot (`executeFastParallelAsync`)**:
 *      Splits `(-inf, frozenUpper]` into disjoint primary-key chunks `(k_{i-1}, k_i]` and executes
 *      short-lived `REPEATABLE READ` range scans across cluster `SnapshotChunkWorker` pools (or a
 *      bounded local pool) in $O(\text{pageRows})$ heap. Even though chunks read at skewed MVCC
 *      timestamps $t_1, \dots, t_m \in (t_B, t_F)$, the subsequent bounded `(B, F]` full-image
 *      right-overwrite replay guarantees convergence to the exact cutover state at fence `F`
 *      without `FTWRL`, long-lived InnoDB `ReadView`s, or auxiliary binlog connections.
 *   2. **Windowed Spool Fold (`executeWindowFold`)**:
 *      Per-window `LOW / HIGH` fenced `RAW` spool scan + deterministic in-memory delta fold +
 *      `FINAL` page seal for strict page-by-page audited backfill.
 *   3. **PostgreSQL CTID**:
 *      One repeatable-read transaction owns all physical ranges. Bounded full-image replay covers
 *      the `(B, F]` WAL interval using the same cutover journal as the fast primary-key baseline.
 */
private[bootstrap] object BootstrapSnapshotStrategy {

  type AsyncDistributedChunkExecutor =
    (Long, Vector[ChunkRange], () => Boolean) => Future[Option[(Vector[ChunkSealResult], Set[String])]]

  def executeFastParallelAsync(
      runner: BootstrapRunner,
      current: BootstrapProgress,
      synchronizeUpdate: Boolean = false
    )(implicit ec: ExecutionContext): Future[Unit] = {
    import runner.{distributedChunkExecutor, emit, id, limits, source, target}
    if (source.postgresCtid) return executePostgresCtid(runner, current, synchronizeUpdate)
    val isCanceled = () => runner.canceled
    // Chunks in flight across the cluster is what the plan is aligned to. When the distributed executor is
    // unavailable only this JVM's parallelism can run, so the local width is the honest hint.
    val waveWidth =
      if (distributedChunkExecutor.isDefined) limits.snapshotParallelism * snapshotPods
      else limits.snapshotParallelism
    val tPlan0     = System.nanoTime()
    runner.mark("PLAN_START")
    val ranges     = source.planChunks(current.upper.get, limits.chunkRows, waveWidth)
    val plan = JsArray(ranges.map(r => JsArray(JsNumber(r.index), r.lower.fold[JsValue](JsNull)(JsString(_)), JsString(r.upper))))
    target.registerDirectPlan(current.revision, MySQLCdcGroup.canonical(
      JsObject("upper" -> JsString(current.upper.get), "ranges" -> plan, "schema" -> JsString(source.codec.schemaId))))
    val planMillis = (System.nanoTime() - tPlan0) / 1000000L
    runner.mark("PLAN_DONE")
    emit(
      "PARALLEL_SNAPSHOT_START",
      "chunks"      -> JsNumber(ranges.size),
      "parallelism" -> JsNumber(limits.snapshotParallelism),
      "chunkRows"   -> JsNumber(limits.chunkRows),
      "waveWidth"   -> JsNumber(waveWidth),
      "pageRows"    -> JsNumber(limits.pageRows),
      "planMillis"  -> JsNumber(planMillis))

    val tDist0 = System.nanoTime()

    val distFut: Future[Option[(Vector[ChunkSealResult], Set[String])]] =
      distributedChunkExecutor match {
        case Some(exec) =>
          // An ask timeout does not cancel the remote transaction. Only an explicit
          // "not dispatched" result may fall back to local writers.
          exec(current.revision, ranges, isCanceled)
        case None =>
          Future.successful(None)
      }

    val resultFut: Future[ParallelSnapshotResult] = distFut.flatMap {
      case Some((completedChunks, workerNodes)) =>
        ParallelChunkSnapshotExecutor.validateCompletion(ranges, completedChunks)
        val root      = ParallelChunkSnapshotExecutor.foldCompletionRoot(current.completionRoot, completedChunks)
        val totalRows = completedChunks.map(_.rowCount.toLong).sum
        val elapsedMs = math.max(1L, (System.nanoTime() - tDist0) / 1000000L)
        runner.mark("CHUNKS_DONE")
        emit(
          "DISTRIBUTED_SNAPSHOT_COMPLETE",
          "chunks"        -> JsNumber(completedChunks.size),
          "totalRows"     -> JsNumber(totalRows),
          "workerNodes"   -> JsArray(workerNodes.toVector.sorted.map(JsString(_))),
          "elapsedMillis" -> JsNumber(elapsedMs),
          "chunkMinMs"    -> JsNumber(completedChunks.map(_.elapsedMillis).min),
          "chunkMaxMs"    -> JsNumber(completedChunks.map(_.elapsedMillis).max),
          "chunkSkew"     -> JsNumber(chunkSkew(completedChunks)))
        Future.successful(ParallelSnapshotResult(completedChunks, root, totalRows, elapsedMs))

      case None =>
        val pool = Executors.newFixedThreadPool(
          limits.snapshotParallelism,
          new ThreadFactory {
            private val seq = new AtomicInteger(0)
            override def newThread(r: Runnable): Thread = {
              val t = new Thread(r, s"cdc-snapshot-chunk-${id.take(8)}-${seq.incrementAndGet()}")
              t.setDaemon(true)
              t
            }
          })
        val chunkEc = ExecutionContext.fromExecutorService(pool)
        ParallelChunkSnapshotExecutor
          .executeAsync(
            ranges = ranges,
            parallelism = limits.snapshotParallelism,
            initialRoot = current.completionRoot,
            runChunk = { range =>
              val t0 = System.nanoTime()
              val w  = BootstrapStepContinuation.windowId(id, current.revision, range.index, 0)
              val scanned = target.withDirectWriter(current.revision) { writePage =>
                source.scanDirect(w, range.lower, range.upper, limits.pageRows, isCanceled) { (_, rows) =>
                  writePage(rows)
                }
              }
              val elapsedMs = math.max(1L, (System.nanoTime() - t0) / 1000000L)
              val digest    = MySQLCdcGroup.hash(s"$w|${range.lower.getOrElse("")}|${range.upper}|$scanned")
              ChunkSealResult(range, w, digest, scanned, elapsedMs)
            },
            canceled = isCanceled
          )(chunkEc)
          .andThen { case _ => pool.shutdown() }(ec)
          .andThen { case _ => runner.mark("CHUNKS_DONE") }(ec)
    }(ec)

    resultFut.map { parallelResult =>
      scala.concurrent.blocking {
        val rowsPerSec =
          if (parallelResult.elapsedMillis > 0) (parallelResult.totalRows * 1000L) / parallelResult.elapsedMillis
          else parallelResult.totalRows

        emit(
          "PARALLEL_SNAPSHOT_COMPLETE",
          "chunks"        -> JsNumber(parallelResult.chunks.size),
          "totalRows"     -> JsNumber(parallelResult.totalRows),
          "parallelism"   -> JsNumber(limits.snapshotParallelism),
          "elapsedMillis" -> JsNumber(parallelResult.elapsedMillis),
          "rowsPerSec"    -> JsNumber(rowsPerSec))

        recordCompletion(runner, current, parallelResult.chunks.size, parallelResult.completionRoot, synchronizeUpdate)
      }
    }(ec)
  }

  private def executePostgresCtid(
      runner: BootstrapRunner,
      current: BootstrapProgress,
      synchronizeUpdate: Boolean)(implicit ec: ExecutionContext): Future[Unit] = Future(scala.concurrent.blocking {
    import runner.{emit, id, limits, source, target}
    val t0 = System.nanoTime()
    runner.mark("PLAN_START")
    emit("POSTGRES_CTID_SNAPSHOT_START", "pageRows" -> JsNumber(limits.pageRows))
    val chunks = source.scanPostgresCtid(current.upper.get, limits.pageRows, () => runner.canceled) { (physical, scan) =>
      if (physical.index == 0) runner.mark("PLAN_DONE")
      val chunkStart = System.nanoTime()
      val range = ChunkRange(physical.index.toLong, Some(physical.startPage.toString),
        physical.endPageExclusive.fold("tail")(_.toString))
      val window = BootstrapStepContinuation.windowId(id, current.revision, range.index, 0)
      val rows   = target.withDirectWriter(current.revision)(scan)
      val digest = MySQLCdcGroup.hash(s"$window|${physical.sqlWherePredicate}|$rows")
      ChunkSealResult(range, window, digest, rows, (System.nanoTime() - chunkStart) / 1000000L)
    }
    require(!runner.canceled, "PostgreSQL CTID snapshot canceled")
    val root = ParallelChunkSnapshotExecutor.foldCompletionRoot(current.completionRoot, chunks)
    runner.mark("CHUNKS_DONE")
    emit(
      "POSTGRES_CTID_SNAPSHOT_COMPLETE",
      "chunks"        -> JsNumber(chunks.size),
      "totalRows"     -> JsNumber(chunks.map(_.rowCount.toLong).sum),
      "elapsedMillis" -> JsNumber((System.nanoTime() - t0) / 1000000L))
    recordCompletion(runner, current, chunks.size, root, synchronizeUpdate)
  })

  private def recordCompletion(
      runner: BootstrapRunner,
      current: BootstrapProgress,
      chunkCount: Int,
      root: String,
      synchronizeUpdate: Boolean): Unit = {
    runner.target.sealDirectPlan(current.revision, root)
    val applyState: BootstrapProgress => BootstrapProgress = _.copy(
      index = chunkCount.toLong,
      nextLower = current.upper,
      window = None,
      manifest = None,
      appliedPage = 0,
      attempt = 0,
      completionRoot = root)
    if (synchronizeUpdate) runner.synchronized(runner.update(applyState))
    else runner.update(applyState)
    ()
  }

  /**
   * Worker pods that can execute chunks for one table: a planning hint only.
   *
   * Over-estimating makes chunks slightly wider (fewer, fuller waves); under-estimating falls back toward
   * the old behaviour, so neither direction can break coverage.
   */
  private def snapshotPods: Int = 2

  def executeFastParallel(runner: BootstrapRunner, current: BootstrapProgress): Unit = {
    val coordPool = Executors.newSingleThreadExecutor { (r: Runnable) =>
      val t = new Thread(r, s"cdc-snapshot-coord-${runner.id.take(8)}")
      t.setDaemon(true)
      t
    }
    val coordEc = ExecutionContext.fromExecutorService(coordPool)
    try Await.result(executeFastParallelAsync(runner, current)(coordEc), 15.minutes)
    finally coordPool.shutdown()
  }

  def executeWindowFold(runner: BootstrapRunner): Unit = {
    import runner.{
      admission,
      auditor,
      emit,
      id,
      limits,
      logStore,
      requestCoveredFence,
      retentionConsumer,
      source,
      spool,
      target,
      update,
      windowContext
    }
    val isCanceled = () => runner.canceled
    var s          = runner.state
    if (s.window.isEmpty) {
      val u = source.nextUpper(s.nextLower, s.upper.get, limits.chunkRows)
      val w = BootstrapStepContinuation.windowId(id, s.revision, s.index, s.attempt)
      val spec = MySQLCdcGroup.canonical(
        JsObject(
          "index"  -> JsNumber(s.index),
          "lower"  -> s.nextLower.map(JsString(_)).getOrElse(JsNull),
          "upper"  -> JsString(u),
          "schema" -> JsString(source.codec.schemaId)))
      spool.register(w, spec)
      s = update(_.copy(window = Some(w), manifest = None, appliedPage = 0))
      emit("WINDOW_REGISTERED", "window" -> JsString(w), "spec" -> spec.parseJson)
    }

    val w       = s.window.get
    val specObj = spool.spec(w).parseJson.asJsObject
    val lower   = specObj.optStr("lower")
    val upper   = specObj.str("upper")

    var manifest = spool.manifest(w)
    var aborted  = false
    if (manifest.isEmpty) {
      val low = requestCoveredFence(w + "_L", "LOW", windowContext(w))
      admission.reading {
        source.scan(w, lower, upper, limits.pageRows, spool, isCanceled)
      }
      emit("READ_CLOSED", "window" -> JsString(w))
      if (isCanceled()) {
        aborted = true
      } else {
        val high      = requestCoveredFence(w + "_H", "HIGH", windowContext(w))
        val fold      = new BootstrapFold(lower, upper, limits.windowBytes, source.codec.primaryKey)
        val rawHashes = Vector.newBuilder[JsValue]
        (0 until spool.pageCount(w, "RAW")).foreach { p =>
          val rows = spool.page(w, "RAW", p)
          fold.snapshot(rows)
          rawHashes += JsString(MySQLCdcGroup.hash(MySQLCdcGroup.canonical(JsArray(rows))))
        }
        var after = low.sequence.get
        var more  = true
        var count = 0L
        var root  = ""
        while (more) {
          val entries = logStore.readThroughForConsumer(id, after, high.id, limits.groupBatch, retentionConsumer)
          more = entries.nonEmpty
          entries.foreach { r =>
            r.group.members.foreach { case (_, e) => fold.event(e.op.code, e.key, e.after) }
            root = MySQLCdcGroup.hash(root + r.group.canonicalJson)
            count += 1
            after = r.sequence
            emit("FOLD_GROUP", "window" -> JsString(w), "sequence" -> JsNumber(r.sequence))
          }
        }
        val proof = MySQLCdcGroup.canonical(
          JsObject(
            "LOW"          -> low.point.get.json.parseJson,
            "HIGH"         -> high.point.get.json.parseJson,
            "lowSequence"  -> JsNumber(low.sequence.get),
            "highSequence" -> JsNumber(high.sequence.get),
            "rawPages"     -> JsArray(rawHashes.result()),
            "groups"       -> JsNumber(count),
            "groupRoot"    -> JsString(root)))
        manifest = Some(spool.seal(w, proof, fold.result, limits.pageRows))
        emit("SEALED", "window" -> JsString(w), "manifest" -> manifest.get.parseJson)
      }
    }

    if (!aborted) {
      val m = manifest.get
      auditor.verifyWindow(w, m)
      if (runner.state.manifest.isEmpty) {
        update(_.copy(manifest = Some(MySQLCdcGroup.hash(m))))
      }
      require(runner.state.manifest.contains(MySQLCdcGroup.hash(m)), "Journal sealed output identity changed")
      val pages = m.parseJson.asJsObject.arr("pages").size
      (0 until runner.state.appliedPage).foreach { p =>
        target.verifyPage(w, p, m, if (pages == 0) Vector.empty else spool.verifyFinal(w, p, m))
      }
      while (runner.state.appliedPage < math.max(1, pages) && !isCanceled()) {
        val p    = runner.state.appliedPage
        val rows = if (pages == 0) Vector.empty else spool.verifyFinal(w, p, m)
        admission.writing {
          val fresh = target.applyPage(w, p, m, rows)
          emit("BASELINE_T", "window" -> JsString(w), "page" -> JsNumber(p), "new" -> JsBoolean(fresh))
        }
        update(_.copy(appliedPage = p + 1))
      }
      if (!isCanceled()) {
        val cur  = runner.state
        val root = spool.complete(cur.index, w, cur.completionRoot)
        update { x =>
          x.copy(
            index = x.index + 1,
            nextLower = Some(upper),
            window = None,
            manifest = None,
            appliedPage = 0,
            attempt = 0,
            completionRoot = root)
        }
        emit("WINDOW_COMPLETE", "window" -> JsString(w))
        if (runner.state.nextLower == runner.state.upper) {
          runner.mark("CHUNKS_DONE")
          emit("LAST_WINDOW_COMPLETE", "window" -> JsString(w))
        }
      }
    }
  }

  /**
   * Max-over-median of per-chunk elapsed time.
   *
   * One slow chunk extends the whole snapshot regardless of how fast its siblings ran, so a wide
   * `DISTRIBUTED_SNAPSHOT_COMPLETE` (`chunkMaxMs` far above the median) is the signature of a straggler
   * rather than of a slow aggregate — which is exactly the distinction the 7.5 s .. 11.7 s spread needs.
   */
  private def chunkSkew(chunks: Vector[ChunkSealResult]): Double = {
    if (chunks.isEmpty) 0.0
    else {
      val sorted = chunks.map(_.elapsedMillis).sorted
      val median = sorted(sorted.size / 2).toDouble
      if (median <= 0.0) 0.0 else sorted.last.toDouble / median
    }
  }
}
