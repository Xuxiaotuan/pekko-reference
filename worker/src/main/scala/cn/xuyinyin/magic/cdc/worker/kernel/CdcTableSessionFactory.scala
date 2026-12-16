package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.algebra.CoalescePhase
import cn.xuyinyin.magic.cdc.cluster.ddata.CdcSnapshotSlotCounter
import cn.xuyinyin.magic.cdc.config.{
  BootstrapAdmission,
  CdcCaptureSettings,
  CdcPlatformException,
  IncrementalWriteStrategy,
  CdcTargetEndpointSettings,
  CdcTaskRequest
}
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalAccess, BootstrapJournalProgressVerifier}
import cn.xuyinyin.magic.cdc.model.{BatchCheckpoint, CdcCapturedBatch, CdcReplaySink, Committed, SourceCursor, SwallowedFailures}
import cn.xuyinyin.magic.cdc.schema.{
  CdcColumnProjection,
  CdcSchemaEvolutionExecutor,
  CdcTableSchema,
  ProjectedSinkApplyEngine,
  SchemaEvolutionPolicy
}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity
import cn.xuyinyin.magic.cdc.sharedlog.client.CaptureControlClient
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.spi.{SinkApplyEngine, TargetSchemaEvolver}
import cn.xuyinyin.magic.cdc.control.CdcMetricsRegistry
import cn.xuyinyin.magic.cdc.worker.bootstrap.{BootstrapRunner, BootstrapStore, BootstrapTarget}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{
  BootstrapRowCodec,
  BootstrapSnapshot,
  ChunkRange,
  ChunkSealResult,
  OnlineDdlTableGraphEvolver
}
import cn.xuyinyin.magic.cdc.worker.cluster.JournalGuardian
import cn.xuyinyin.magic.cdc.worker.sink.mysql.{BootstrapReplaySink, CdcTargetConfig, GroupLedgerStore}
import cn.xuyinyin.magic.cdc.worker.sink.postgres.{PostgresSinkApplyEngine, PostgresSinkConfig}
import cn.xuyinyin.magic.cdc.worker.stream.{
  AdmittedSinkApplyEngine,
  BootstrapJournalTableGraph,
  SnapshotChunkWorker,
  SnapshotWorkPullingCoordinator,
  TableCdcGraph,
  TableCdcGraphRuntime,
  TableGraphSettings,
  TableGraphSink
}

import java.util.concurrent.ConcurrentHashMap

import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import spray.json._

import java.util.UUID
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration._
import scala.util.Try

final private[cdc] case class CdcCaptureHandle(
    settings: CdcCaptureSettings,
    store: MySQLCaptureStore,
    reader: CaptureControlClient)

final private[cdc] case class CdcTableSession(
    graph: TableCdcGraphRuntime,
    journal: ActorRef[BootstrapJournal.Command],
    target: BootstrapTarget,
    runner: BootstrapRunner)

/** Immutable bundle of supervised Worker-cluster actor references published atomically after startup. */
final private[cdc] case class WorkerClusterRefs(
    journalGuardian: ActorRef[JournalGuardian.Command],
    chunkGroupRouter: ActorRef[SnapshotChunkWorker.Command],
    slotCounter: ActorRef[CdcSnapshotSlotCounter.Command])

/**
 * Per-table runtime session assembler on `pekko-cdc-worker`.
 *
 * Wires together a table's supervised `BootstrapJournal` (`J`), lockless `BootstrapRunner`
 * (with optional cluster-wide `Routers.group` parallel chunk execution), dialect-specific
 * `SinkApplyEngine` (`MySQLCdcApplyEngine` or `PostgresSinkApplyEngine`), declarative
 * `ProjectedSinkApplyEngine` column rewrite decorator, and fail-closed `OnlineDdlTableGraphEvolver`.
 */
final private[cdc] class CdcTableSessionFactory(
    system: ActorSystem[_],
    jdbc: CdcJdbcConnections,
    admission: BootstrapAdmission,
    streamApplyAdmission: AsyncInFlightAdmission,
    graphBlockingEc: ExecutionContext,
    observe: (String, JsObject) => Unit,
    resolveTargetEndpoint: Option[String] => Option[CdcTargetEndpointSettings]) {

  implicit private val actorEc: ExecutionContext = system.executionContext
  implicit private val scheduler: org.apache.pekko.actor.typed.Scheduler = system.scheduler
  private lazy val v2Flags = cn.xuyinyin.magic.cdc.config.CdcV2FeatureFlags.fromConfig(system.settings.config)
  private lazy val standaloneGuardian =
    system.systemActorOf(JournalGuardian(v2Flags.useDurableStateJournal), "journal-guardian-" + UUID.randomUUID())
  private val verifierCache                      = new ConcurrentHashMap[String, BootstrapJournalProgressVerifier]()
  private val initializedDdlTargets              = ConcurrentHashMap.newKeySet[String]()
  private val migratedLedgerTargets              = ConcurrentHashMap.newKeySet[String]()
  private val registeredLedgerScopes =
    new java.util.LinkedHashMap[(String, String), String](512, 0.75f, true) {
      override protected def removeEldestEntry(
          eldest: java.util.Map.Entry[(String, String), String]): Boolean = size() > 16384
    }
  private val initialSubSchemaCache =
    new java.util.LinkedHashMap[(String, String, String), String](512, 0.75f, true) {
      override protected def removeEldestEntry(
          eldest: java.util.Map.Entry[(String, String, String), String]): Boolean = size() > 16384
    }
  private type TargetUkCacheKey = (String, String, String, String, String, Option[CdcColumnProjection])
  private val targetUniqueKeysCache =
    new java.util.LinkedHashMap[TargetUkCacheKey, Vector[Vector[String]]](512, 0.75f, true) {
      override protected def removeEldestEntry(
          eldest: java.util.Map.Entry[TargetUkCacheKey, Vector[Vector[String]]]): Boolean = size() > 16384
    }
  @volatile private var clusterRefsOpt: Option[WorkerClusterRefs] = None

  def bindGuardianRefs(
      journalGuardian: ActorRef[JournalGuardian.Command],
      chunkGroupRouter: ActorRef[SnapshotChunkWorker.Command],
      slotCounter: ActorRef[CdcSnapshotSlotCounter.Command]): Unit = {
    clusterRefsOpt = Some(WorkerClusterRefs(journalGuardian, chunkGroupRouter, slotCounter))
  }

  private def spawnSupervisedJournalAsync(
      persistenceId: String): scala.concurrent.Future[ActorRef[BootstrapJournal.Command]] =
    JournalGuardian.acquire(clusterRefsOpt.map(_.journalGuardian).getOrElse(standaloneGuardian), persistenceId)(system)

  private def spawnSupervisedJournal(persistenceId: String): ActorRef[BootstrapJournal.Command] =
    {
      val acquired = spawnSupervisedJournalAsync(persistenceId)
      try Await.result(acquired, 10.seconds)
      catch {
        case err: Throwable =>
          acquired.foreach(_ ! BootstrapJournal.Stop)(ExecutionContext.parasitic)
          throw err
      }
    }

  def createAsync(
      task: CdcTaskRequest,
      id: String,
      capture: CdcCaptureHandle,
      stopJournal: ActorRef[BootstrapJournal.Command] => Unit,
      extraObserve: (String, JsObject) => Unit = (_, _) => (),
      onGraphClosed: () => Unit = () => ()): scala.concurrent.Future[CdcTableSession] =
    spawnSupervisedJournalAsync(task.captureId + "-" + id).flatMap { journal =>
      val access = new BootstrapJournalAccess(journal)
      access
        .read()
        .flatMap { preState =>
          scala.concurrent.Future(scala.concurrent.blocking {
            buildWithJournal(
              task,
              id,
              capture,
              journal,
              stopJournal,
              extraObserve,
              onGraphClosed,
              preReadStateOpt = Some(preState),
              forStreamingOnly = false)
          })(graphBlockingEc)
        }(graphBlockingEc)
        .recoverWith { case err =>
          stopJournal(journal)
          scala.concurrent.Future.failed(err)
        }(actorEc)
    }(actorEc)

  /**
   * Non-blocking streaming session builder for cold / passivated `TableActor` wake-ups.
   *
   * Spawns the supervised `BootstrapJournal` and replays its durable `BootstrapProgress` state
   * asynchronously BEFORE acquiring one of the per-pod `asyncGraphActivation` JDBC permits, so
   * actor creation and journal replay never park blocking threads or hold activation permits.
   */
  def createStreamingAsync(
      task: CdcTaskRequest,
      id: String,
      capture: CdcCaptureHandle,
      admit: AsyncInFlightAdmission,
      stopJournal: ActorRef[BootstrapJournal.Command] => Unit,
      onGraphClosed: () => Unit = () => ()): scala.concurrent.Future[CdcTableSession] =
    spawnSupervisedJournalAsync(task.captureId + "-" + id).flatMap { journal =>
      val stoppedOnce = new java.util.concurrent.atomic.AtomicBoolean(false)
      def safeStop(): Unit = if (stoppedOnce.compareAndSet(false, true)) stopJournal(journal)
      val access = new BootstrapJournalAccess(journal)
      access
        .read()
        .flatMap { preState =>
          admit.acquire(1).flatMap { _ =>
            val buildFut = scala.concurrent.Future(scala.concurrent.blocking {
              buildWithJournal(
                task,
                id,
                capture,
                journal,
                _ => safeStop(),
                (_, _) => (),
                onGraphClosed,
                preReadStateOpt = Some(preState),
                forStreamingOnly = true)
            })(graphBlockingEc)
            buildFut.onComplete(_ => admit.release(1))(ExecutionContext.parasitic)
            buildFut
          }(actorEc)
        }(actorEc)
        .recoverWith { case err =>
          safeStop()
          scala.concurrent.Future.failed(err)
        }(actorEc)
    }(actorEc)

  def create(
      task: CdcTaskRequest,
      id: String,
      capture: CdcCaptureHandle,
      stopJournal: ActorRef[BootstrapJournal.Command] => Unit,
      extraObserve: (String, JsObject) => Unit = (_, _) => (),
      onGraphClosed: () => Unit = () => (),
      forStreamingOnly: Boolean = false): CdcTableSession = {
    val journal = spawnSupervisedJournal(task.captureId + "-" + id)
    buildWithJournal(
      task,
      id,
      capture,
      journal,
      stopJournal,
      extraObserve,
      onGraphClosed,
      preReadStateOpt = None,
      forStreamingOnly = forStreamingOnly)
  }

  private def registerPgLedgerScopeCached(
      endpointKey: String,
      openTargetConn: () => java.sql.Connection,
      scope: String): Option[String] = {
    val cached = registeredLedgerScopes.synchronized(Option(registeredLedgerScopes.get((endpointKey, scope))))
    if (cached.isDefined) cached
    else {
      try {
        scala.util.Using.resource(openTargetConn()) { c =>
          val out = PostgresSinkApplyEngine.registerLedgerScope(c, scope)
          out.foreach(s => registeredLedgerScopes.synchronized(registeredLedgerScopes.put((endpointKey, scope), s)))
          out
        }
      } catch {
        case scala.util.control.NonFatal(error) =>
          SwallowedFailures.run(
            "worker.session-factory.register-pg-ledger-scope",
            "PostgreSQL target ledger retention scope was not registered; ledger rows stay retained until next attempt"
          )(throw error)(org.slf4j.LoggerFactory.getLogger(getClass))
          None
      }
    }
  }

  private def registerLedgerScopeCached(
      endpointKey: String,
      openTargetConn: () => java.sql.Connection,
      scope: String): Option[String] = {
    val cached = registeredLedgerScopes.synchronized(Option(registeredLedgerScopes.get((endpointKey, scope))))
    if (cached.isDefined) cached
    else if (migratedLedgerTargets.contains(endpointKey)) {
      try {
        scala.util.Using.resource(openTargetConn()) { c =>
          val ps = c.prepareStatement(
            "INSERT INTO pekko_sync_cdc_ledger_floor(scope_id, applied_seq) VALUES (?,0) " +
              "ON DUPLICATE KEY UPDATE applied_seq=applied_seq")
          try {
            ps.setString(1, scope)
            ps.executeUpdate()
          } finally ps.close()
        }
        registeredLedgerScopes.synchronized { registeredLedgerScopes.put((endpointKey, scope), scope) }
        Some(scope)
      } catch {
        case _: java.sql.SQLException =>
          migratedLedgerTargets.remove(endpointKey)
          val fallback = scala.util.Using.resource(openTargetConn())(c => GroupLedgerStore.registerScope(c, scope))
          fallback.foreach { s =>
            migratedLedgerTargets.add(endpointKey)
            registeredLedgerScopes.synchronized { registeredLedgerScopes.put((endpointKey, scope), s) }
          }
          fallback
      }
    } else {
      val resolved = scala.util.Using.resource(openTargetConn())(c => GroupLedgerStore.registerScope(c, scope))
      resolved.foreach { s =>
        migratedLedgerTargets.add(endpointKey)
        registeredLedgerScopes.synchronized { registeredLedgerScopes.put((endpointKey, scope), s) }
      }
      resolved
    }
  }

  private def buildWithJournal(
      task: CdcTaskRequest,
      id: String,
      capture: CdcCaptureHandle,
      journal: ActorRef[BootstrapJournal.Command],
      stopJournal: ActorRef[BootstrapJournal.Command] => Unit,
      extraObserve: (String, JsObject) => Unit,
      onGraphClosed: () => Unit,
      preReadStateOpt: Option[cn.xuyinyin.magic.cdc.journal.BootstrapProgress],
      forStreamingOnly: Boolean): CdcTableSession = {
    val codec =
      try {
        new BootstrapRowCodec(
          capture.store.schema(task.table).getOrElse(throw new CdcPlatformException("SCHEMA_NOT_READY")).definition)
      } catch {
        case err: Throwable =>
          stopJournal(journal)
          throw err
      }

    try {
      val access         = new BootstrapJournalAccess(journal)
      val spool          = new BootstrapStore(() => jdbc.material(capture.settings), id, capture.settings.maxSpoolBytes)
      val targetEndpoint = resolveTargetEndpoint(task.targetId)
      val targetDialect  = targetEndpoint.map(_.dialect).getOrElse("mysql")
      val openTargetConn: () => java.sql.Connection = targetEndpoint match {
        case Some(ep) => () => jdbc.target(ep)
        case None     => () => jdbc.state(capture.settings)
      }
      val activeProjectionOpt: Option[CdcColumnProjection] = task.columnProjection.filterNot(_.isIdentity).map { p =>
        p.copy(protectedPrimaryKeys = codec.primaryKeyColumns.toSet)
      }
      val projectedPkColumns: Vector[String] = activeProjectionOpt.fold(codec.primaryKeyColumns) { proj =>
        codec.primaryKeyColumns.map(pk => proj.renameColumns.getOrElse(pk, pk))
      }
      val target = new BootstrapTarget(
        openTargetConn,
        task.targetTable,
        codec,
        id,
        dialect = targetDialect,
        projectionOpt = activeProjectionOpt,
        replacesBootstrapIdOpt = task.replacesTaskId)
      val onEvent: (String, JsObject) => Unit = (kind, data) => {
        val enriched = JsObject(data.fields + ("taskId" -> JsString(id)))
        observe(kind, enriched)
        extraObserve(kind, enriched)
      }
      val source = new BootstrapSnapshot(
        () => jdbc.source(capture.settings),
        task.table,
        codec,
        capture.settings.bootstrapLimits.windowRows,
        capture.settings.bootstrapLimits.windowBytes,
        onEvent,
        qosTaskId = id,
        qosCaptureId = task.captureId,
        postgresCtid = capture.settings.postgresCtidSnapshot)

      val targetEndpointKey = targetEndpoint.fold("state:" + capture.settings.id)(ep => "target:" + ep.id)
      val ukCacheKey: TargetUkCacheKey =
        (targetEndpointKey, id, task.generation, task.targetTable, codec.schemaId, activeProjectionOpt)
      val secondaryUks =
        if (forStreamingOnly) {
          targetUniqueKeysCache.synchronized(Option(targetUniqueKeysCache.get(ukCacheKey))) match {
            case Some(cachedUks) =>
              target.seedKnownSecondaryUniqueKeys(cachedUks)
            case None =>
              val discovered = target.discoverSecondaryUniqueKeys()
              targetUniqueKeysCache.synchronized { targetUniqueKeysCache.put(ukCacheKey, discovered) }
              discovered
          }
        } else {
          val discovered = target.discoverSecondaryUniqueKeys()
          targetUniqueKeysCache.synchronized { targetUniqueKeysCache.put(ukCacheKey, discovered) }
          discovered
        }
      val hasSecUk     = secondaryUks.nonEmpty
      require(!capture.settings.postgresCtidSnapshot || !hasSecUk,
        "PostgreSQL CTID cutover replay requires a target without secondary unique constraints")
      val requestedWrite = capture.settings.bootstrapLimits.writeStrategy
      // Even a binary text collation can ignore trailing spaces. JSON equality cannot
      // establish independence for those keys or for a secondary UNIQUE constraint.
      val strictOrder = hasSecUk || !codec.integralPrimaryKey
      val effectiveWrite =
        if (strictOrder) IncrementalWriteStrategy.Serial
        else IncrementalWriteStrategy.effective(requestedWrite, targetDialect, hasSecUk) match {
          case IncrementalWriteStrategy.Bucketed(n) if n > streamApplyAdmission.limit =>
            if (streamApplyAdmission.limit == 1) IncrementalWriteStrategy.Serial
            else IncrementalWriteStrategy.Bucketed(streamApplyAdmission.limit)
          case other => other
        }
      val strategyLog = org.slf4j.LoggerFactory.getLogger(getClass)
      if (requestedWrite != effectiveWrite)
        strategyLog.warn(s"CDC write strategy constrained task=$id requested=${requestedWrite.mode} effective=${effectiveWrite.mode} dialect=$targetDialect secondaryUniqueKeys=$hasSecUk")
      strategyLog.info(s"CDC write strategy task=$id mode=${effectiveWrite.mode} parallelism=${effectiveWrite.parallelism} window=${effectiveWrite.pipelineWindow}")
      val subSpanK = effectiveWrite.lanes
      val ledgerScope =
        if (targetDialect == "mysql" || targetDialect == "postgres") {
          val scope = cn.xuyinyin.magic.cdc.model.MySQLCdcGroup.hash(
            JsArray(Vector(task.targetTable, task.captureId, capture.store.lineage, id, task.generation).map(JsString(_))).compactPrint)
          if (targetDialect == "postgres") registerPgLedgerScopeCached(targetEndpointKey, openTargetConn, scope)
          else registerLedgerScopeCached(targetEndpointKey, openTargetConn, scope)
        } else None
      val (rawReplaySink, rawGraphSink): (CdcReplaySink, SinkApplyEngine) =
        if (targetDialect == "postgres") {
          val pgReplayEngine = new PostgresSinkApplyEngine(
            openTargetConn,
            PostgresSinkConfig(
              task.targetTable,
              projectedPkColumns,
              coalescePhase = CoalescePhase.Replaying,
              preserveCrossKeyOrder = strictOrder,
              requireOwnership = true,
              ledgerScope = ledgerScope)
          )
          val pgStreamEngine = new PostgresSinkApplyEngine(
            openTargetConn,
            PostgresSinkConfig(
              task.targetTable,
              projectedPkColumns,
              coalescePhase = CoalescePhase.Streaming,
              preserveCrossKeyOrder = strictOrder,
              requireOwnership = true,
              ledgerScope = ledgerScope)
          )
          val pgReplay = new CdcReplaySink {
            override def commitBatch(
                subscriptionId: String,
                executionId: String,
                batch: CdcCapturedBatch,
                log: String => Unit
              )(implicit ec: ExecutionContext) =
              pgReplayEngine.commit(subscriptionId, executionId, batch)(ec).map(_ => ())(ExecutionContext.parasitic)
          }
          (pgReplay, pgStreamEngine)
        } else {
          val baseCfg = targetEndpoint match {
            case Some(ep) => CdcTargetConfig.forEndpoint(ep, capture.settings, task.targetTable)
            case None     => CdcTargetConfig.forTarget(capture.settings, task.targetTable)
          }
          val mysqlTargetCfg =
            baseCfg.copy(applyParallelism = effectiveWrite.buckets, preserveCrossKeyOrder = strictOrder, ledgerScope = ledgerScope)
          val replayDelegate = new BootstrapReplaySink(_ => openTargetConn())
          val mysqlReplay    = replayDelegate.bind(mysqlTargetCfg.copy(coalescePhase = CoalescePhase.Replaying))
          val mysqlStream    = replayDelegate.bind(mysqlTargetCfg.copy(coalescePhase = CoalescePhase.Streaming))
          val wrappedGraphSink = new TableGraphSink {
            override def commit(
                subscriptionId: String,
                executionId: String,
                batch: CdcCapturedBatch
              )(implicit ec: ExecutionContext) =
              mysqlStream
                .commitBatch(subscriptionId, executionId, batch, _ => ())(ec)
                .map { _ =>
                  val cursor = SourceCursor(batch.cursor.kind, batch.cursor.value, batch.cursor.upperBound)
                  Committed(
                    BatchCheckpoint(
                      batch.sourceNodeId,
                      batch.partitionId,
                      batch.batchSequence,
                      batch.batchId,
                      cursor,
                      batch.rows.size,
                      batch.rows.size))
                }(ExecutionContext.parasitic)
          }
          (mysqlReplay, wrappedGraphSink)
        }

      val resolveBySchemaId: String => Option[CdcTableSchema] = sid =>
        Try(CdcTableSchema.parse(capture.store.schemaVersion(task.table, sid).definition)).toOption

      val (replaySink, graphSink): (CdcReplaySink, SinkApplyEngine) = activeProjectionOpt match {
        case None => (rawReplaySink, rawGraphSink)
        case Some(proj) =>
          val projectedGraphSink = new ProjectedSinkApplyEngine(rawGraphSink, proj, Some(resolveBySchemaId))
          val projectedReplay = new CdcReplaySink {
            override def commitBatch(
                subscriptionId: String,
                executionId: String,
                batch: CdcCapturedBatch,
                log: String => Unit
              )(implicit ec: ExecutionContext) = {
              val schemaOverride =
                Try(batch.cursor.upperBound.parseJson.asJsObject.fields("schemaFingerprint")).toOption
                  .collect { case JsString(fp) => fp }
                  .flatMap(resolveBySchemaId)
                  .map(proj.projectSchema)
              rawReplaySink.commitBatch(subscriptionId, executionId, proj.rewriteBatch(batch, schemaOverride), log)(ec)
            }
          }
          (projectedReplay, projectedGraphSink)
      }

      // Three-DB deployment (separate external Target DB) still shares State DB == Journal DB;
      // verifier creation depends solely on State/Journal co-location & persistence plugin, NOT on Target locality.
      val progressVerifier = createProgressVerifier(capture)
      val isCluster =
        system.settings.config.hasPath("pekko.actor.provider") &&
          system.settings.config.getString("pekko.actor.provider") == "cluster"
      val useWorkPullingProducer = v2Flags.snapshotWorkPulling
      val distExecutor: Option[(Long, Vector[ChunkRange], () => Boolean) => scala.concurrent.Future[Option[
        (Vector[ChunkSealResult], Set[String])]]] =
        if (!isCluster || !capture.settings.bootstrapLimits.fastSnapshot || capture.settings.postgresCtidSnapshot) None
        else
          Some { (rev, ranges, canceled) =>
            val effPar = if (hasSecUk) 1 else capture.settings.bootstrapLimits.snapshotParallelism
            if (useWorkPullingProducer) {
              SnapshotWorkPullingCoordinator
                .executeRangesAsync(
                  system = system,
                  key = SnapshotWorkPullingCoordinator.serviceKey("default"),
                  taskId = id,
                  revision = rev,
                  ranges = ranges,
                  pageRows = capture.settings.bootstrapLimits.pageRows,
                  maxGlobalInFlight = effPar
                )
                .map(Some(_))(actorEc)
            } else {
              clusterRefsOpt match {
                case Some(refs) =>
                  SnapshotChunkWorker
                    .executeViaGroupRouterAsync(
                      system = system,
                      groupRouter = refs.chunkGroupRouter,
                      slotCounterOpt = Some(refs.slotCounter),
                      taskId = id,
                      revision = rev,
                      ranges = ranges,
                      pageRows = capture.settings.bootstrapLimits.pageRows,
                      clusterParallelism = effPar,
                      canceled = canceled
                    )
                    .map(Some(_))(actorEc)
                case None =>
                  scala.concurrent.Future.successful(None)
              }
            }
          }
      val projectSchemaIfNeeded: CdcTableSchema => CdcTableSchema =
        activeProjectionOpt.fold(identity[CdcTableSchema] _)(proj => s => proj.projectSchema(s))
      val subSchemaKey = (task.captureId, id, task.generation)
      val initialSubSchemaJson = initialSubSchemaCache
        .synchronized(Option(initialSubSchemaCache.get(subSchemaKey)))
        .getOrElse {
          val subSchemaOpt = capture.store
            .subscription(id)
            .flatMap(sub => Try(capture.store.schemaVersion(task.table, sub.schemaId).definition).toOption)
          subSchemaOpt.foreach { defs =>
            initialSubSchemaCache.synchronized { initialSubSchemaCache.put(subSchemaKey, defs) }
          }
          subSchemaOpt.getOrElse(codec.schema)
        }
      val ddlPolicy   = SchemaEvolutionPolicy(allowDropColumn = false)
      val ddlExecutor = new CdcSchemaEvolutionExecutor(openTargetConn)
      if (!initializedDdlTargets.contains(targetEndpointKey)) {
        ddlExecutor.initialize()
        if (initializedDdlTargets.size() < 1024) initializedDdlTargets.add(targetEndpointKey)
      }
      val schemaEvolver: TargetSchemaEvolver = new OnlineDdlTableGraphEvolver(
        captureId = task.captureId,
        targetTable = task.targetTable,
        initialSchema = projectSchemaIfNeeded(CdcTableSchema.parse(initialSubSchemaJson)),
        resolveLatestSchema = () =>
          capture.store.schema(task.table).map(s => projectSchemaIfNeeded(CdcTableSchema.parse(s.definition))),
        executor = ddlExecutor,
        policy = ddlPolicy,
        mysqlDialect = targetDialect == "mysql",
        onEvolved = (from, to, audit) => {
          CdcMetricsRegistry.recordOnlineDdlEvolution()
          targetUniqueKeysCache.synchronized {
            val it = targetUniqueKeysCache.keySet().iterator()
            while (it.hasNext) {
              val k = it.next()
              if (k._1 == targetEndpointKey && k._4 == task.targetTable) it.remove()
            }
          }
          target.clearPlannedKeysForEvolution()
          val refreshedUks = target.discoverSecondaryUniqueKeys()
          targetUniqueKeysCache.synchronized {
            targetUniqueKeysCache.put(
              (targetEndpointKey, id, task.generation, task.targetTable, to.schemaId, activeProjectionOpt),
              refreshedUks)
          }
          target.recordSchemaEvolution(to.schemaId)
          val c = openTargetConn()
          try {
            val q = c.prepareStatement("UPDATE pekko_bootstrap_targets SET schema_id=? WHERE bootstrap_id=?")
            try {
              q.setString(1, to.schemaId)
              q.setString(2, id)
              q.executeUpdate()
            } finally q.close()
          } catch {
            case scala.util.control.NonFatal(error) =>
              // A stale schema_id here means the target table evolved but the ownership row still names the old
              // schema, so a restart either replays the migration or rejects the table as incompatible.
              SwallowedFailures.run(
                "worker.session-factory.persist-online-ddl-schema",
                "the ownership row keeps the pre-evolution schema_id, so a restart may reject or re-evolve the table"
              )(throw error)(org.slf4j.LoggerFactory.getLogger(getClass))
          }
          finally c.close()
          onEvent(
            "ONLINE_DDL_EVOLVED",
            JsObject(
              "fromSchema" -> JsString(from.schemaId),
              "toSchema"   -> JsString(to.schemaId),
              "ddls"       -> JsArray(audit.ddlStatements.map(JsString(_)))))
        },
        resolveSchemaById = sid => resolveBySchemaId(sid).map(projectSchemaIfNeeded))

      val effectiveLimits =
        if (hasSecUk) capture.settings.bootstrapLimits.copy(snapshotParallelism = 1)
        else capture.settings.bootstrapLimits
      val runner = new BootstrapRunner(
        spec = BootstrapRunner.SubscriptionSpec(
          id = id,
          generation = task.generation,
          definition = task.canonical,
          database = capture.settings.source.database
        ),
        deps = BootstrapRunner.StorageDeps(
          capture = capture.reader,
          logStore = capture.store,
          spool = spool,
          target = target,
          journal = access,
          source = source,
          sink = replaySink,
          leaseOpen = () => jdbc.state(capture.settings)
        ),
        options = BootstrapRunner.ExecutionOptions(
          admission = admission,
          limits = effectiveLimits,
          observe = onEvent,
          journalProgressVerifier = progressVerifier,
          distributedChunkExecutor = distExecutor,
          schemaEvolver = schemaEvolver
        )
      )(ExecutionContext.parasitic)
      val consumerId = CaptureConsumerIdentity.bootstrap(capture.store.captureId, id, task.generation)
      val gcVerifyLock    = new AnyRef
      var lastGcVerifyNs  = 0L
      var acksSinceVerify = 0
      var deferredReceipt = Option.empty[BootstrapJournal.PersistedProgress]
      def publishVerifiedFloors(receipt: BootstrapJournal.PersistedProgress): Unit =
        progressVerifier.foreach { verifier =>
          capture.store
            .projectBootstrapVerified(consumerId, id, task.generation, runner.state.definition, receipt, verifier)
          ledgerScope.foreach { scope =>
            scala.util.Using.resource(openTargetConn()) { c =>
              if (targetDialect == "postgres")
                PostgresSinkApplyEngine.publishLedgerFloor(c, scope, receipt.state.deltaAfter)
              else
                GroupLedgerStore.publishFloor(c, scope, receipt.state.deltaAfter)
            }
          }
        }
      val graphJournal = new BootstrapJournalTableGraph(
        access,
        receipt => {
          val nowNs = System.nanoTime()
          val toPublish = gcVerifyLock.synchronized {
            acksSinceVerify += 1
            val due =
              lastGcVerifyNs == 0L ||
                acksSinceVerify >= 8 ||
                (nowNs - lastGcVerifyNs) >= 1000000000L
            if (due) {
              lastGcVerifyNs = nowNs
              acksSinceVerify = 0
              deferredReceipt = None
              Some(receipt)
            } else {
              deferredReceipt = Some(receipt)
              None
            }
          }
          toPublish.foreach(publishVerifiedFloors)
        },
        preRecoveredState = preReadStateOpt)
      implicit val materializer: Materializer = SystemMaterializer(system).materializer
      val currentState                        = preReadStateOpt.getOrElse(runner.state)
      val activeExecId                        = if (currentState.executionId.nonEmpty) currentState.executionId else id

      val admittedGraphSink = new AdmittedSinkApplyEngine(
        graphSink,
        streamApplyAdmission,
        connectionWeight = effectiveWrite.buckets)
      val pipelinedGraphSink: SinkApplyEngine =
        if (subSpanK > 1)
          new cn.xuyinyin.magic.cdc.worker.stream.SubSpanBatchPipeline(
            admittedGraphSink,
            subSpanK,
            secondaryUniqueKeys = secondaryUks)
        else admittedGraphSink
      val pipelinedSchemaEvolver: TargetSchemaEvolver = pipelinedGraphSink match {
        case p: cn.xuyinyin.magic.cdc.worker.stream.SubSpanBatchPipeline => p.wrapSchemaEvolver(schemaEvolver)
        case _                                                           => schemaEvolver
      }

      val graph = new TableCdcGraph(
        capture.reader,
        TableGraphSettings(
          id,
          "bootstrap",
          activeExecId,
          consumerId,
          after = currentState.deltaAfter,
          nextBatchSequence = currentState.batchSequence,
          batchSize = capture.settings.bootstrapLimits.groupBatch,
          coalesceAckBatches = capture.settings.bootstrapLimits.coalesceAckBatches,
          pipelineWindow = effectiveWrite.pipelineWindow,
          captureId = task.captureId),
        pipelinedGraphSink,
        graphJournal,
        graphBlockingEc,
        pipelinedSchemaEvolver,
        onClosed = () => {
          val remaining = gcVerifyLock.synchronized {
            val r = deferredReceipt
            deferredReceipt = None
            r
          }
          try remaining.foreach(publishVerifiedFloors)
          catch {
            case scala.util.control.NonFatal(error) =>
              SwallowedFailures.run(
                "worker.session-factory.flush-deferred-gc-floor",
                "deferred verified GC/ledger floor was not published on stream close; next resume will project it"
              )(throw error)(org.slf4j.LoggerFactory.getLogger(getClass))
          }
          onGraphClosed()
        },
        releaseJournal = () => JournalGuardian.release(journal))
      CdcTableSession(TableCdcGraphRuntime.fromSnapshot(runner, Some(graph)), journal, target, runner)
    } catch {
      case e: Throwable =>
        stopJournal(journal)
        throw e
    }
  }

  private def createProgressVerifier(capture: CdcCaptureHandle): Option[BootstrapJournalProgressVerifier] = {
    val cfg = system.settings.config
    val jdbcJournalConfigured =
      cfg.hasPath("pekko.persistence.journal.plugin") &&
        cfg.getString("pekko.persistence.journal.plugin") == "jdbc-journal" &&
        cfg.hasPath("jdbc-journal.use-shared-db") &&
        cfg.getString("jdbc-journal.use-shared-db") == "slick" &&
        cfg.hasPath("pekko-persistence-jdbc.shared-databases.slick.db")
    if (!jdbcJournalConfigured) None
    else if (!capture.store.discoveryComplete && !capture.store.tryCompleteConsumerDiscovery()) None
    else {
      Some(
        verifierCache.computeIfAbsent(
          capture.store.captureId,
          _ => {
            val journal = cfg.getConfig("pekko-persistence-jdbc.shared-databases.slick.db")
            val jUrl    = journal.getString("url")
            val jUser   = journal.getString("user")
            val jPass   = journal.getString("password")
            BootstrapJournalProgressVerifier.create(
              system,
              () => jdbc.state(capture.settings),
              () => jdbc.journal(jUrl, jUser, jPass))
          }))
    }
  }
}
