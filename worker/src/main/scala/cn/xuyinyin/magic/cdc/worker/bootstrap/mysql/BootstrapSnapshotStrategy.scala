package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import cn.xuyinyin.magic.cdc.config.{BootstrapAdmission, BootstrapLimits}
import cn.xuyinyin.magic.cdc.journal.{BootstrapFold, BootstrapProgress}
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureFence, MySQLCaptureStore}
import cn.xuyinyin.magic.cdc.worker.bootstrap.{BootstrapStepContinuation, BootstrapStore, BootstrapTarget}
import cn.xuyinyin.magic.cdc.model.JsonFields._

import spray.json._

import java.util.concurrent.{Executors, ThreadFactory}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.control.NonFatal

/**
 * Encapsulates the two baseline snapshot execution strategies driven by `BootstrapRunner`:
 *   1. `executeFastParallelAsync`: Non-blocking cluster-wide (`Routers.group`) or local parallel disjoint range scan.
 *   2. `executeWindowFold`       : Per-window `LOW/HIGH` fenced `RAW` spool + in-memory delta fold + `FINAL` seal.
 */
private[cdc] object BootstrapSnapshotStrategy {

  type AsyncDistributedChunkExecutor =
    (Long, Vector[ChunkRange], () => Boolean) => Future[Option[(Vector[ChunkSealResult], Set[String])]]

  def executeFastParallelAsync(
      bootstrapId: String,
      current: BootstrapProgress,
      source: BootstrapSnapshot,
      target: BootstrapTarget,
      limits: BootstrapLimits,
      canceled: () => Boolean,
      distributedChunkExecutor: Option[AsyncDistributedChunkExecutor],
      emit: (String, Seq[(String, JsValue)]) => Unit,
      updateProgress: (BootstrapProgress => BootstrapProgress) => BootstrapProgress
    )(implicit ec: ExecutionContext): Future[Unit] = {
    val ranges = ParallelChunkSnapshotExecutor.planRanges(current.upper.get, limits.chunkRows, source.nextUpper)
    emit(
      "PARALLEL_SNAPSHOT_START",
      Seq(
        "chunks"      -> JsNumber(ranges.size),
        "parallelism" -> JsNumber(limits.snapshotParallelism),
        "chunkRows"   -> JsNumber(limits.chunkRows),
        "pageRows"    -> JsNumber(limits.pageRows)))

    val tDist0 = System.nanoTime()

    val distFut: Future[Option[(Vector[ChunkSealResult], Set[String])]] =
      distributedChunkExecutor match {
        case Some(exec) =>
          exec(current.revision, ranges, canceled).recover {
            case NonFatal(_) if !canceled() => None
          }
        case None =>
          Future.successful(None)
      }

    val resultFut: Future[ParallelSnapshotResult] = distFut.flatMap {
      case Some((completedChunks, workerNodes)) =>
        val root      = ParallelChunkSnapshotExecutor.foldCompletionRoot(current.completionRoot, completedChunks)
        val totalRows = completedChunks.map(_.rowCount.toLong).sum
        val elapsedMs = math.max(1L, (System.nanoTime() - tDist0) / 1000000L)
        emit(
          "DISTRIBUTED_SNAPSHOT_COMPLETE",
          Seq(
            "chunks"        -> JsNumber(completedChunks.size),
            "totalRows"     -> JsNumber(totalRows),
            "workerNodes"   -> JsArray(workerNodes.toVector.sorted.map(JsString(_))),
            "elapsedMillis" -> JsNumber(elapsedMs)))
        Future.successful(ParallelSnapshotResult(completedChunks, root, totalRows, elapsedMs))

      case None =>
        val pool = Executors.newFixedThreadPool(
          limits.snapshotParallelism,
          new ThreadFactory {
            private val seq = new AtomicInteger(0)
            override def newThread(r: Runnable): Thread = {
              val t = new Thread(r, s"cdc-snapshot-chunk-${bootstrapId.take(8)}-${seq.incrementAndGet()}")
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
              val w  = BootstrapStepContinuation.windowId(bootstrapId, current.revision, range.index, 0)
              val scanned = target.withDirectWriter { writePage =>
                source.scanDirect(w, range.lower, range.upper, limits.pageRows, canceled) { (_, rows) =>
                  writePage(rows)
                }
              }
              val elapsedMs = math.max(1L, (System.nanoTime() - t0) / 1000000L)
              val digest    = MySQLCdcGroup.hash(s"$w|${range.lower.getOrElse("")}|${range.upper}|$scanned")
              ChunkSealResult(range, w, digest, scanned, elapsedMs)
            },
            canceled = canceled
          )(chunkEc)
          .andThen { case _ => pool.shutdown() }(ec)
    }(ec)

    resultFut.map { parallelResult =>
      scala.concurrent.blocking {
        val rowsPerSec =
          if (parallelResult.elapsedMillis > 0) (parallelResult.totalRows * 1000L) / parallelResult.elapsedMillis
          else parallelResult.totalRows

        emit(
          "PARALLEL_SNAPSHOT_COMPLETE",
          Seq(
            "chunks"        -> JsNumber(parallelResult.chunks.size),
            "totalRows"     -> JsNumber(parallelResult.totalRows),
            "parallelism"   -> JsNumber(limits.snapshotParallelism),
            "elapsedMillis" -> JsNumber(parallelResult.elapsedMillis),
            "rowsPerSec"    -> JsNumber(rowsPerSec)))

        updateProgress { x =>
          x.copy(
            index = parallelResult.chunks.size.toLong,
            nextLower = current.upper,
            window = None,
            manifest = None,
            appliedPage = 0,
            attempt = 0,
            completionRoot = parallelResult.completionRoot)
        }
        ()
      }
    }(ec)
  }

  def executeFastParallel(
      bootstrapId: String,
      current: BootstrapProgress,
      source: BootstrapSnapshot,
      target: BootstrapTarget,
      limits: BootstrapLimits,
      canceled: () => Boolean,
      distributedChunkExecutor: Option[AsyncDistributedChunkExecutor],
      emit: (String, Seq[(String, JsValue)]) => Unit,
      updateProgress: (BootstrapProgress => BootstrapProgress) => BootstrapProgress): Unit = {
    val coordPool = Executors.newSingleThreadExecutor { (r: Runnable) =>
      val t = new Thread(r, s"cdc-snapshot-coord-${bootstrapId.take(8)}")
      t.setDaemon(true)
      t
    }
    val coordEc = ExecutionContext.fromExecutorService(coordPool)
    try
      Await.result(
        executeFastParallelAsync(
          bootstrapId,
          current,
          source,
          target,
          limits,
          canceled,
          distributedChunkExecutor,
          emit,
          updateProgress)(coordEc),
        15.minutes
      )
    finally coordPool.shutdown()
  }

  def executeWindowFold(
      bootstrapId: String,
      retentionConsumer: String,
      readState: () => BootstrapProgress,
      source: BootstrapSnapshot,
      spool: BootstrapStore,
      target: BootstrapTarget,
      logStore: MySQLCaptureStore,
      admission: BootstrapAdmission,
      limits: BootstrapLimits,
      canceled: () => Boolean,
      requestFence: (String, String, String) => CaptureFence,
      windowContext: String => String,
      verifyWindow: (String, String) => Unit,
      emit: (String, Seq[(String, JsValue)]) => Unit,
      updateProgress: (BootstrapProgress => BootstrapProgress) => BootstrapProgress): Unit = {
    var s = readState()
    if (s.window.isEmpty) {
      val u = source.nextUpper(s.nextLower, s.upper.get, limits.chunkRows)
      val w = BootstrapStepContinuation.windowId(bootstrapId, s.revision, s.index, s.attempt)
      val spec = MySQLCdcGroup.canonical(
        JsObject(
          "index"  -> JsNumber(s.index),
          "lower"  -> s.nextLower.map(JsString(_)).getOrElse(JsNull),
          "upper"  -> JsString(u),
          "schema" -> JsString(source.codec.schemaId)))
      spool.register(w, spec)
      s = updateProgress(_.copy(window = Some(w), manifest = None, appliedPage = 0))
      emit("WINDOW_REGISTERED", Seq("window" -> JsString(w), "spec" -> spec.parseJson))
    }

    val w       = s.window.get
    val specObj = spool.spec(w).parseJson.asJsObject
    val lower   = specObj.optStr("lower")
    val upper   = specObj.str("upper")

    var manifest = spool.manifest(w)
    var aborted  = false
    if (manifest.isEmpty) {
      val low = requestFence(w + "_L", "LOW", windowContext(w))
      admission.reading {
        source.scan(w, lower, upper, limits.pageRows, spool, canceled)
      }
      emit("READ_CLOSED", Seq("window" -> JsString(w)))
      if (canceled()) {
        aborted = true
      } else {
        val high      = requestFence(w + "_H", "HIGH", windowContext(w))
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
          val entries =
            logStore.readThroughForConsumer(bootstrapId, after, high.id, limits.groupBatch, retentionConsumer)
          more = entries.nonEmpty
          entries.foreach { r =>
            r.group.members.foreach { case (_, e) => fold.event(e.op.code, e.key, e.after) }
            root = MySQLCdcGroup.hash(root + r.group.canonicalJson)
            count += 1
            after = r.sequence
            emit("FOLD_GROUP", Seq("window" -> JsString(w), "sequence" -> JsNumber(r.sequence)))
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
        emit("SEALED", Seq("window" -> JsString(w), "manifest" -> manifest.get.parseJson))
      }
    }

    if (!aborted) {
      val m = manifest.get
      verifyWindow(w, m)
      if (readState().manifest.isEmpty) {
        updateProgress(_.copy(manifest = Some(MySQLCdcGroup.hash(m))))
      }
      require(readState().manifest.contains(MySQLCdcGroup.hash(m)), "Journal sealed output identity changed")
      val pages = m.parseJson.asJsObject.arr("pages").size
      (0 until readState().appliedPage).foreach { p =>
        target.verifyPage(w, p, m, if (pages == 0) Vector.empty else spool.verifyFinal(w, p, m))
      }
      while (readState().appliedPage < math.max(1, pages) && !canceled()) {
        val p    = readState().appliedPage
        val rows = if (pages == 0) Vector.empty else spool.verifyFinal(w, p, m)
        admission.writing {
          val fresh = target.applyPage(w, p, m, rows)
          emit("BASELINE_T", Seq("window" -> JsString(w), "page" -> JsNumber(p), "new" -> JsBoolean(fresh)))
        }
        updateProgress(_.copy(appliedPage = p + 1))
      }
      if (!canceled()) {
        val cur  = readState()
        val root = spool.complete(cur.index, w, cur.completionRoot)
        updateProgress { x =>
          x.copy(
            index = x.index + 1,
            nextLower = Some(upper),
            window = None,
            manifest = None,
            appliedPage = 0,
            attempt = 0,
            completionRoot = root)
        }
        emit("WINDOW_COMPLETE", Seq("window" -> JsString(w)))
        if (readState().nextLower == readState().upper) {
          emit("LAST_WINDOW_COMPLETE", Seq("window" -> JsString(w)))
        }
      }
    }
  }
}
