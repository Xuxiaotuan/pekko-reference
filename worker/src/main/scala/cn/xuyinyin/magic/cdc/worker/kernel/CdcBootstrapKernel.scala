package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.config.{
  BootstrapAdmission,
  CdcCaptureSettings,
  CdcCaptureView,
  CdcPlatformException,
  CdcPlatformSettings,
  CdcSourceTableInfo,
  CdcTaskRequest
}
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapProgress}
import cn.xuyinyin.magic.cdc.model.{ExecutionFailure, MySQLCdcGroup}
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureControlClient
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.worker.api.CdcMetricsRegistry
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapTarget
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{BootstrapRowCodec, BootstrapSnapshot}
import cn.xuyinyin.magic.cdc.worker.stream.{TableCdcGraph, TableCdcGraphRuntime}

import org.apache.pekko.Done
import org.apache.pekko.actor.typed.ActorSystem
import spray.json._

import java.util.concurrent.{Executors, ThreadFactory}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.{ExecutionContext, Future}

/**
 * Kernel factory assembling per-table `TableCdcGraph` sessions and capture log access.
 *
 * Isolates blocking JDBC snapshot/sink IO onto a dedicated daemon thread pool (`cdc-graph-blocking`)
 * so a slow table cannot starve Pekko's actor or stream dispatchers.
 */
final class CdcBootstrapKernel(
    settings: CdcPlatformSettings,
    system: ActorSystem[_],
    observe: (String, JsObject) => Unit = (_, _) => (),
    private[cdc] val captureEnabled: Boolean = false,
    captureClientFactory: Option[(CdcCaptureSettings, MySQLCaptureStore) => CaptureControlClient] = None) {

  private val logger   = org.slf4j.LoggerFactory.getLogger(getClass)
  private val stopping = new AtomicBoolean()

  private val graphBlockingExecutor = Executors.newFixedThreadPool(
    math.max(8, settings.limits.snapshotSteps + settings.limits.tailSteps),
    new ThreadFactory {
      private val seq = new AtomicInteger(0)
      def newThread(r: Runnable): Thread = {
        val t = new Thread(r, s"cdc-graph-blocking-${seq.incrementAndGet()}")
        t.setDaemon(true)
        t
      }
    })
  private val graphBlockingEc: ExecutionContext = ExecutionContext.fromExecutorService(graphBlockingExecutor)

  private val jdbcConnections = new CdcJdbcConnections
  private val admission = new BootstrapAdmission(
    settings.limits.snapshotSteps,
    settings.limits.snapshotSteps + settings.limits.tailSteps,
    settings.limits.snapshotSteps + settings.limits.tailSteps)
  private val tableSessionFactory =
    new CdcTableSessionFactory(
      system,
      jdbcConnections,
      admission,
      graphBlockingEc,
      observe,
      targetId => settings.target(targetId))
  private val captureRegistry =
    new CdcCaptureRegistry(settings, jdbcConnections, observe, captureEnabled, stopping, captureClientFactory)

  def captures: Vector[CdcCaptureView] = captureRegistry.captures

  def start(): Unit = captureRegistry.start()

  private val internalTablePrefixes = Vector("pekko_")
  private val internalTableNames =
    Set("capture_offsets", "capture_history", "event_journal", "event_tag", "snapshot")

  /**
   * Discovers user base tables and their ordered primary-key columns from the upstream source catalog,
   * filtering out internal CDC/journal state tables and applying an optional regular-expression filter.
   */
  def discoverTables(
      captureId: String,
      pattern: Option[String] = None): Future[Vector[CdcSourceTableInfo]] = Future {
    val handle = captureRegistry.handle(captureId)
    val compiledPattern = pattern.map(_.trim).filter(_.nonEmpty).map { raw =>
      try java.util.regex.Pattern.compile(raw)
      catch { case _: java.util.regex.PatternSyntaxException => throw new CdcPlatformException("INVALID_DEFINITION") }
    }
    val conn = jdbcConnections.source(handle.settings)
    try {
      val meta    = conn.getMetaData
      val catalog = Option(conn.getCatalog).filter(_.nonEmpty).orNull
      val schema  = Option(conn.getSchema).filter(_.nonEmpty).orNull

      val estimatedByTable: Map[String, Long] =
        try {
          val ps = conn.prepareStatement(
            "SELECT TABLE_NAME, COALESCE(TABLE_ROWS, 0) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE()")
          try {
            val rs  = ps.executeQuery()
            val buf = Map.newBuilder[String, Long]
            try {
              while (rs.next()) {
                buf += (rs.getString(1) -> math.max(0L, rs.getLong(2)))
              }
            } finally rs.close()
            buf.result()
          } finally ps.close()
        } catch {
          case _: Throwable => Map.empty
        }

      val candidates = Vector.newBuilder[String]
      val tablesRs   = meta.getTables(catalog, schema, "%", Array("TABLE"))
      try {
        while (tablesRs.next()) {
          val name  = tablesRs.getString("TABLE_NAME")
          val lower = name.toLowerCase
          val isInternal =
            internalTablePrefixes.exists(lower.startsWith) || internalTableNames.contains(lower)
          if (!isInternal && compiledPattern.forall(_.matcher(name).matches())) {
            candidates += name
          }
        }
      } finally tablesRs.close()

      candidates.result().distinct.sorted.map { tableName =>
        val pkRs   = meta.getPrimaryKeys(catalog, schema, tableName)
        val pkCols = Vector.newBuilder[(Int, String)]
        try {
          while (pkRs.next()) {
            pkCols += (pkRs.getInt("KEY_SEQ") -> pkRs.getString("COLUMN_NAME"))
          }
        } finally pkRs.close()
        val orderedPks = pkCols.result().sortBy(_._1).map(_._2)
        CdcSourceTableInfo(
          table = tableName,
          primaryKeyColumns = orderedPks,
          estimatedRows = estimatedByTable.getOrElse(tableName, 0L))
      }
    } finally {
      try conn.close()
      catch { case _: Throwable => () }
    }
  }(graphBlockingEc)

  /** Builds a standalone TableCdcGraph for a sharded TableActor entity, stopping its BootstrapJournal when the stream closes. */
  def tableGraphFor(task: CdcTaskRequest, taskId: String, onClosed: () => Unit = () => ()): TableCdcGraph = {
    val session = tableSessionFactory.create(
      task,
      taskId,
      captureRegistry.handle(task.captureId),
      stopJournal = _ ! BootstrapJournal.Stop,
      onGraphClosed = onClosed)
    session.graph.tailGraph.getOrElse {
      session.journal ! BootstrapJournal.Stop
      onClosed()
      throw new IllegalStateException(s"TableCdcGraph unavailable for task=$taskId")
    }
  }

  /**
   * Executes a single disjoint snapshot chunk range `(lower, upper]` directly on this Worker pod's
   * pooled source and target connections, enabling cluster-wide scan & upsert parallelism.
   */
  def executeSnapshotChunk(
      task: CdcTaskRequest,
      taskId: String,
      windowId: String,
      lower: Option[String],
      upper: String,
      pageRows: Int): Future[(String, Int, Long)] = Future {
    val t0     = System.nanoTime()
    val handle = captureRegistry.handle(task.captureId)
    val codec = new BootstrapRowCodec(
      handle.store.schema(task.table).getOrElse(throw new CdcPlatformException("SCHEMA_NOT_READY")).definition)
    val source = new BootstrapSnapshot(
      () => jdbcConnections.source(handle.settings),
      task.table,
      codec,
      handle.settings.bootstrapLimits.windowRows,
      handle.settings.bootstrapLimits.windowBytes)
    val targetEndpoint = task.targetId.map(settings.target)
    val openTargetConn: () => java.sql.Connection = targetEndpoint match {
      case Some(ep) => () => jdbcConnections.target(ep)
      case None     => () => jdbcConnections.state(handle.settings)
    }
    val targetDialect = targetEndpoint.map(_.dialect).getOrElse("mysql")
    val target        = new BootstrapTarget(openTargetConn, task.targetTable, codec, taskId, dialect = targetDialect)
    val scanned = target.withDirectWriter { writePage =>
      source.scanDirect(windowId, lower, upper, pageRows, () => stopping.get()) { (_, rows) =>
        writePage(rows)
      }
    }
    val elapsedMs = math.max(1L, (System.nanoTime() - t0) / 1000000L)
    CdcMetricsRegistry.recordSnapshotRows(scanned)
    val digest = MySQLCdcGroup.hash(s"$windowId|${lower.getOrElse("")}|$upper|$scanned")
    logger.info(
      "Distributed snapshot chunk completed on this Worker taskId={} table={} window={} rows={} elapsedMs={}",
      taskId.take(12),
      task.table,
      windowId.takeRight(10),
      Int.box(scanned),
      Long.box(elapsedMs))
    (digest, scanned, elapsedMs)
  }(graphBlockingEc)

  /**
   * Drives a table's BootstrapRunner (`B -> LOW/HIGH snapshot windows -> F finite replay -> ACTIVATING -> STREAMING`)
   * on the dedicated blocking executor pool before handing off to the materialized `TableCdcGraph` tail stream.
   */
  def runBootstrapUntilStreaming(
      task: CdcTaskRequest,
      taskId: String,
      onPhase: (String, Option[String]) => Unit = (_, _) => (),
      onPhaseDetail: (String, Option[String], Option[String]) => Unit = (_, _, _) => ()): Future[Done] = Future {
    val handle = captureRegistry.handle(task.captureId)
    // Wait up to 30s for pekko-cdc-capture to discover schema and register subscription B
    val schemaDeadline = System.nanoTime() + 30000000000L
    while (!stopping.get() && handle.store.schema(task.table).isEmpty && System.nanoTime() < schemaDeadline) {
      Thread.sleep(250L)
    }
    var lastErrorSummary: Option[String] = None
    val session = tableSessionFactory.create(
      task,
      taskId,
      handle,
      stopJournal = _ ! BootstrapJournal.Stop,
      extraObserve = (ev: String, payload: JsObject) => {
        if (ev == "FAILURE") {
          payload.fields.get("error").collect { case JsString(err) => err }.foreach(err => lastErrorSummary = Some(err))
        }
      })
    try {
      val runtime: TableCdcGraphRuntime = session.graph
      var current                       = runtime.state
      if (current.phase == "STREAMING") {
        logger.info(
          "Bootstrap already STREAMING taskId={} table={} target={} deltaAfter={}",
          taskId.take(12),
          task.table,
          task.targetTable,
          Long.box(current.deltaAfter))
        onPhase("STREAMING", None)
        onPhaseDetail("STREAMING", None, None)
        Done
      } else {
        logger.info(
          "Bootstrap starting taskId={} table={} target={} initialPhase={}",
          taskId.take(12),
          task.table,
          task.targetTable,
          current.phase)
        var continuation: Option[BootstrapProgress] = None
        var lastPhase                               = current.phase
        while (!stopping
            .get() && current.phase != "STREAMING" && current.phase != "PAUSED" && current.phase != "CANCELED") {
          val result = runtime.step(() => stopping.get(), continuation)
          current = result.progress
          if (result.releaseConfirmed) continuation = Some(current)
          if (current.phase != lastPhase) {
            logger.info(
              "Bootstrap phase transition taskId={} table={} {} -> {} windowIndex={} deltaAfter={}",
              taskId.take(12),
              task.table,
              lastPhase,
              current.phase,
              Long.box(current.index),
              Long.box(current.deltaAfter))
            lastPhase = current.phase
            onPhase(current.phase, current.failure)
          }
          if (!result.didWork && current.phase != "STREAMING" && current.phase != "PAUSED" && current.phase != "CANCELED") {
            Thread.sleep(math.max(50L, math.min(result.nextDelayMillis, 250L)))
          }
        }
        if (current.phase == "STREAMING") {
          logger.info(
            "Bootstrap completed -> STREAMING taskId={} table={} target={} windows={} deltaAfter={}",
            taskId.take(12),
            task.table,
            task.targetTable,
            Long.box(current.index),
            Long.box(current.deltaAfter))
          onPhase("STREAMING", None)
          onPhaseDetail("STREAMING", None, None)
          Done
        } else {
          val reason = current.failure.getOrElse(s"bootstrap ended in phase=${current.phase}")
          val detail = lastErrorSummary.getOrElse(reason)
          val richCode =
            if (reason == ExecutionFailure.Unclassified)
              ExecutionFailure.classifyMessage(detail)
            else reason
          logger.warn(
            "Bootstrap halted taskId={} table={} phase={} code={} detail={}",
            taskId.take(12),
            task.table,
            current.phase,
            richCode,
            detail)
          onPhase(current.phase, Some(richCode))
          onPhaseDetail(current.phase, Some(richCode), Some(detail))
          throw new IllegalStateException(s"bootstrap halted in phase=${current.phase} code=$richCode: $detail")
        }
      }
    } finally {
      // Stop the temporary bootstrap EventSourced actor immediately so `tableGraphFor` never coexists on the same persistenceId.
      session.journal ! BootstrapJournal.Stop
    }
  }(graphBlockingEc)

  def requestStop(): Unit = {
    stopping.set(true)
    captureRegistry.requestStop()
  }

  def closeAndVerify(): Boolean = {
    requestStop()
    val released = captureRegistry.verifyReleased()
    if (released) {
      graphBlockingExecutor.shutdown()
      jdbcConnections.close()
    }
    released
  }
}
