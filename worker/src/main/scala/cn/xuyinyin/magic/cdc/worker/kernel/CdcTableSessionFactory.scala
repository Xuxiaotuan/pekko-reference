package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.cluster.ddata.CdcSnapshotSlotCounter
import cn.xuyinyin.magic.cdc.config.{
  BootstrapAdmission,
  CdcCaptureSettings,
  CdcPlatformException,
  CdcTargetEndpointSettings,
  CdcTaskRequest
}
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalAccess, BootstrapJournalProgressVerifier}
import cn.xuyinyin.magic.cdc.model.{BatchCheckpoint, CdcCapturedBatch, CdcReplaySink, Committed, SourceCursor}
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
import cn.xuyinyin.magic.cdc.worker.sink.mysql.{BootstrapReplaySink, CdcTargetConfig}
import cn.xuyinyin.magic.cdc.worker.sink.postgres.{PostgresSinkApplyEngine, PostgresSinkConfig}
import cn.xuyinyin.magic.cdc.worker.stream.{
  BootstrapJournalTableGraph,
  SnapshotChunkWorker,
  TableCdcGraph,
  TableCdcGraphRuntime,
  TableGraphSettings,
  TableGraphSink
}

import java.util.concurrent.ConcurrentHashMap

import org.apache.pekko.actor.typed.scaladsl.AskPattern._
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Scheduler}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.util.Timeout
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
    target: BootstrapTarget)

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
    graphBlockingEc: ExecutionContext,
    observe: (String, JsObject) => Unit,
    resolveTargetEndpoint: String => CdcTargetEndpointSettings = id =>
      throw new CdcPlatformException(s"TARGET_NOT_CONFIGURED:$id")) {

  implicit private val actorEc: ExecutionContext = system.executionContext
  implicit private val scheduler: Scheduler      = system.scheduler
  implicit private val spawnTimeout: Timeout     = Timeout(10.seconds)
  private val verifierCache                      = new ConcurrentHashMap[String, BootstrapJournalProgressVerifier]()
  @volatile private var clusterRefsOpt: Option[WorkerClusterRefs] = None

  def bindGuardianRefs(
      journalGuardian: ActorRef[JournalGuardian.Command],
      chunkGroupRouter: ActorRef[SnapshotChunkWorker.Command],
      slotCounter: ActorRef[CdcSnapshotSlotCounter.Command]): Unit = {
    clusterRefsOpt = Some(WorkerClusterRefs(journalGuardian, chunkGroupRouter, slotCounter))
  }

  private def spawnSupervisedJournalAsync(
      persistenceId: String): scala.concurrent.Future[ActorRef[BootstrapJournal.Command]] =
    clusterRefsOpt match {
      case Some(refs) =>
        refs.journalGuardian.ask[ActorRef[BootstrapJournal.Command]](replyTo =>
          JournalGuardian.SpawnJournal(persistenceId, replyTo))
      case None =>
        // Standalone non-guardian unit test fallback
        scala.concurrent.Future.successful(
          system.systemActorOf(BootstrapJournal(persistenceId), "cdc-journal-" + UUID.randomUUID().toString)
        )
    }

  private def spawnSupervisedJournal(persistenceId: String): ActorRef[BootstrapJournal.Command] =
    Await.result(spawnSupervisedJournalAsync(persistenceId), 10.seconds)

  def createAsync(
      task: CdcTaskRequest,
      id: String,
      capture: CdcCaptureHandle,
      stopJournal: ActorRef[BootstrapJournal.Command] => Unit,
      extraObserve: (String, JsObject) => Unit = (_, _) => (),
      onGraphClosed: () => Unit = () => ()): scala.concurrent.Future[CdcTableSession] =
    spawnSupervisedJournalAsync(task.captureId + "-" + id).flatMap { journal =>
      scala.concurrent.Future(scala.concurrent.blocking {
        buildWithJournal(task, id, capture, journal, stopJournal, extraObserve, onGraphClosed)
      })(graphBlockingEc)
    }(graphBlockingEc)

  def create(
      task: CdcTaskRequest,
      id: String,
      capture: CdcCaptureHandle,
      stopJournal: ActorRef[BootstrapJournal.Command] => Unit,
      extraObserve: (String, JsObject) => Unit = (_, _) => (),
      onGraphClosed: () => Unit = () => ()): CdcTableSession = {
    val journal = spawnSupervisedJournal(task.captureId + "-" + id)
    buildWithJournal(task, id, capture, journal, stopJournal, extraObserve, onGraphClosed)
  }

  private def buildWithJournal(
      task: CdcTaskRequest,
      id: String,
      capture: CdcCaptureHandle,
      journal: ActorRef[BootstrapJournal.Command],
      stopJournal: ActorRef[BootstrapJournal.Command] => Unit,
      extraObserve: (String, JsObject) => Unit,
      onGraphClosed: () => Unit): CdcTableSession = {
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
      val targetEndpoint = task.targetId.map(resolveTargetEndpoint)
      val targetDialect  = targetEndpoint.map(_.dialect).getOrElse("mysql")
      val openTargetConn: () => java.sql.Connection = targetEndpoint match {
        case Some(ep) => () => jdbc.target(ep)
        case None     => () => jdbc.state(capture.settings)
      }
      val target = new BootstrapTarget(openTargetConn, task.targetTable, codec, id, dialect = targetDialect)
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
        onEvent)

      val (rawReplaySink, rawGraphSink): (CdcReplaySink, SinkApplyEngine) =
        if (targetDialect == "postgres") {
          val pgEngine = new PostgresSinkApplyEngine(
            openTargetConn,
            PostgresSinkConfig(task.targetTable, codec.primaryKeyColumns)
          )
          val pgReplay = new CdcReplaySink {
            override def commitBatch(
                subscriptionId: String,
                executionId: String,
                batch: CdcCapturedBatch,
                log: String => Unit
              )(implicit ec: ExecutionContext) =
              pgEngine.commit(subscriptionId, executionId, batch)(ec).map(_ => ())(ExecutionContext.parasitic)
          }
          (pgReplay, pgEngine)
        } else {
          val mysqlTargetCfg = targetEndpoint match {
            case Some(ep) => CdcTargetConfig.forEndpoint(ep, capture.settings, task.targetTable)
            case None     => CdcTargetConfig.forTarget(capture.settings, task.targetTable)
          }
          val mysqlReplay = new BootstrapReplaySink(_ => openTargetConn()).bind(mysqlTargetCfg)
          val wrappedGraphSink = new TableGraphSink {
            override def commit(
                subscriptionId: String,
                executionId: String,
                batch: CdcCapturedBatch
              )(implicit ec: ExecutionContext) =
              mysqlReplay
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

      val activeProjectionOpt: Option[CdcColumnProjection] = task.columnProjection.filterNot(_.isIdentity).map { p =>
        p.copy(protectedPrimaryKeys = codec.primaryKeyColumns.toSet)
      }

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

      val progressVerifier = if (targetEndpoint.isDefined) None else createProgressVerifier(capture)
      val isCluster =
        system.settings.config.hasPath("pekko.actor.provider") &&
          system.settings.config.getString("pekko.actor.provider") == "cluster"
      val distExecutor: Option[(Long, Vector[ChunkRange], () => Boolean) => scala.concurrent.Future[Option[
        (Vector[ChunkSealResult], Set[String])]]] =
        if (!isCluster || !capture.settings.bootstrapLimits.fastSnapshot) None
        else
          Some { (rev, ranges, canceled) =>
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
                    clusterParallelism = capture.settings.bootstrapLimits.snapshotParallelism,
                    canceled = canceled
                  )
                  .map(Some(_))(actorEc)
              case None =>
                scala.concurrent.Future.successful(None)
            }
          }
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
          leaseOpen = openTargetConn
        ),
        options = BootstrapRunner.ExecutionOptions(
          admission = admission,
          limits = capture.settings.bootstrapLimits,
          observe = onEvent,
          journalProgressVerifier = progressVerifier,
          distributedChunkExecutor = distExecutor
        )
      )(ExecutionContext.parasitic)
      val consumerId = CaptureConsumerIdentity.bootstrap(capture.store.captureId, id, task.generation)
      val graphJournal = new BootstrapJournalTableGraph(
        access,
        receipt =>
          progressVerifier.foreach { verifier =>
            capture.store
              .projectBootstrapVerified(consumerId, id, task.generation, runner.state.definition, receipt, verifier)
          })
      implicit val materializer: Materializer = SystemMaterializer(system).materializer
      val currentState                        = runner.state
      val activeExecId                        = if (currentState.executionId.nonEmpty) currentState.executionId else id

      val initialSubSchemaJson = capture.store
        .subscription(id)
        .flatMap(sub => Try(capture.store.schemaVersion(task.table, sub.schemaId).definition).toOption)
        .orElse(capture.store.schema(task.table).map(_.definition))
        .getOrElse(codec.schema)
      val ddlPolicy = activeProjectionOpt.fold(SchemaEvolutionPolicy()) { proj =>
        SchemaEvolutionPolicy(
          allowDropColumn = proj.dropColumns.nonEmpty,
          explicitRenames = proj.renameColumns
        )
      }
      val ddlExecutor = new CdcSchemaEvolutionExecutor(openTargetConn)
      ddlExecutor.initialize()
      val schemaEvolver: TargetSchemaEvolver = new OnlineDdlTableGraphEvolver(
        captureId = task.captureId,
        targetTable = task.targetTable,
        initialSchema = CdcTableSchema.parse(initialSubSchemaJson),
        resolveLatestSchema = () => capture.store.schema(task.table).map(s => CdcTableSchema.parse(s.definition)),
        executor = ddlExecutor,
        policy = ddlPolicy,
        mysqlDialect = targetDialect == "mysql",
        onEvolved = (from, to, audit) => {
          CdcMetricsRegistry.recordOnlineDdlEvolution()
          if (targetDialect == "mysql") {
            val c = openTargetConn()
            try {
              val q = c.prepareStatement("UPDATE pekko_bootstrap_targets SET schema_id=? WHERE bootstrap_id=?")
              try {
                q.setString(1, to.schemaId)
                q.setString(2, id)
                q.executeUpdate()
              } finally q.close()
            } finally c.close()
          }
          onEvent(
            "ONLINE_DDL_EVOLVED",
            JsObject(
              "fromSchema" -> JsString(from.schemaId),
              "toSchema"   -> JsString(to.schemaId),
              "ddls"       -> JsArray(audit.ddlStatements.map(JsString(_)))))
        },
        resolveSchemaById = resolveBySchemaId)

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
          coalesceAckBatches = capture.settings.bootstrapLimits.coalesceAckBatches),
        graphSink,
        graphJournal,
        graphBlockingEc,
        schemaEvolver,
        onClosed = () => {
          stopJournal(journal)
          onGraphClosed()
        })
      CdcTableSession(TableCdcGraphRuntime.fromSnapshot(runner, Some(graph)), journal, target)
    } catch {
      case e: Throwable =>
        stopJournal(journal)
        throw e
    }
  }

  private def createProgressVerifier(capture: CdcCaptureHandle): Option[BootstrapJournalProgressVerifier] = {
    if (!capture.store.discoveryComplete) None
    else {
      Some(
        verifierCache.computeIfAbsent(
          capture.store.captureId,
          _ => {
            val journal = system.settings.config.getConfig("pekko-persistence-jdbc.shared-databases.slick.db")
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
