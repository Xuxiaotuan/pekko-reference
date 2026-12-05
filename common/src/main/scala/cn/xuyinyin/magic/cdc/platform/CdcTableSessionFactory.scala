package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap._
import cn.xuyinyin.magic.cdc.model.{BatchCheckpoint, Committed}
import cn.xuyinyin.magic.cdc.stream.{
  BootstrapJournalTableGraph,
  TableCdcGraph,
  TableCdcGraphRuntime,
  TableGraphSettings,
  TableGraphSink
}
import cn.xuyinyin.magic.cdc.capture._
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}
import org.apache.pekko.stream.SystemMaterializer
import spray.json._

import java.util.UUID
import scala.concurrent.ExecutionContext

final private[cdc] case class CdcCaptureHandle(
    settings: CdcCaptureSettings,
    store: MySQLCaptureStore,
    reader: SharedMySQLCapture)

final private[cdc] case class CdcTableSession(
    graph: TableCdcGraphRuntime,
    journal: ActorRef[BootstrapJournal.Command],
    target: BootstrapTarget)

/** Builds one table's Journal, snapshot runner and materialized tail graph. */
final private[cdc] class CdcTableSessionFactory(
    system: ActorSystem[_],
    jdbc: CdcJdbcConnections,
    admission: BootstrapAdmission,
    graphBlockingEc: ExecutionContext,
    observe: (String, JsObject) => Unit) {

  implicit private val actorEc: ExecutionContext                         = system.executionContext
  implicit private val scheduler: org.apache.pekko.actor.typed.Scheduler = system.scheduler
  private val verifierCache = new java.util.concurrent.ConcurrentHashMap[String, BootstrapJournalProgressVerifier]()

  def create(
      task: CdcTaskRequest,
      id: String,
      capture: CdcCaptureHandle,
      stopJournal: ActorRef[BootstrapJournal.Command] => Unit,
      extraObserve: (String, JsObject) => Unit = (_, _) => (),
      onGraphClosed: () => Unit = () => ()): CdcTableSession = {
    val codec = new BootstrapRowCodec(
      capture.store.schema(task.table).getOrElse(throw new CdcPlatformException("SCHEMA_NOT_READY")).definition)
    val journal =
      system.systemActorOf(BootstrapJournal(task.captureId + "-" + id), "cdc-journal-" + UUID.randomUUID().toString)

    try {
      val access = new BootstrapJournalAccess(journal)
      val spool  = new BootstrapStore(() => jdbc.material(capture.settings), id, capture.settings.maxSpoolBytes)
      val target = new BootstrapTarget(() => jdbc.state(capture.settings), task.targetTable, codec, id)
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
      val sink = new BootstrapReplaySink(_ => jdbc.state(capture.settings))
        .bind(CdcTargetConfig.forTarget(capture.settings, task.targetTable))
      val progressVerifier = createProgressVerifier(capture)
      val isCluster =
        system.settings.config.hasPath("pekko.actor.provider") &&
          system.settings.config.getString("pekko.actor.provider") == "cluster"
      val distExecutor
          : Option[(Long, Vector[ChunkRange], () => Boolean) => Option[(Vector[ChunkSealResult], Set[String])]] =
        if (!isCluster || !capture.settings.bootstrapLimits.fastSnapshot) None
        else
          Some { (rev, ranges, canceled) =>
            cn.xuyinyin.magic.cdc.stream.SnapshotChunkWorker.executeAcrossCluster(
              system = system,
              taskId = id,
              revision = rev,
              ranges = ranges,
              pageRows = capture.settings.bootstrapLimits.pageRows,
              clusterParallelism = capture.settings.bootstrapLimits.snapshotParallelism,
              canceled = canceled)(graphBlockingEc)
          }
      val runner = new BootstrapRunner(
        id,
        task.table,
        task.generation,
        task.canonical,
        capture.reader,
        capture.store,
        spool,
        target,
        access,
        source,
        sink,
        capture.settings.source.database,
        () => jdbc.state(capture.settings),
        admission,
        capture.settings.bootstrapLimits,
        onEvent,
        progressVerifier,
        distExecutor)(ExecutionContext.parasitic)
      val consumerId = CaptureConsumerIdentity.bootstrap(capture.store.captureId, id, task.generation)
      val graphSink = new TableGraphSink {
        override def commit(
            subscriptionId: String,
            executionId: String,
            batch: CdcCapturedBatch
          )(implicit ec: ExecutionContext) =
          sink
            .commitBatch(subscriptionId, executionId, batch, _ => ())(ec)
            .map { _ =>
              val cursor =
                cn.xuyinyin.magic.cdc.model.SourceCursor(batch.cursor.kind, batch.cursor.value, batch.cursor.upperBound)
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
      val graphJournal = new BootstrapJournalTableGraph(
        access,
        receipt =>
          progressVerifier.foreach { verifier =>
            capture.store
              .projectBootstrapVerified(consumerId, id, task.generation, runner.state.definition, receipt, verifier)
          })
      implicit val materializer: org.apache.pekko.stream.Materializer = SystemMaterializer(system).materializer
      val currentState                                                = runner.state
      val activeExecId = if (currentState.executionId.nonEmpty) currentState.executionId else id
      // V4-5: Wire OnlineDdlTableGraphEvolver into production streaming graph so lossless ADD COLUMN / type widening
      // evolves target DDL online and updates `pekko_bootstrap_targets.schema_id` with zero downtime!
      val initialSubSchemaJson = capture.store
        .subscription(id)
        .flatMap(sub => scala.util.Try(capture.store.schemaVersion(task.table, sub.schemaId).definition).toOption)
        .orElse(capture.store.schema(task.table).map(_.definition))
        .getOrElse(codec.schema)
      val ddlExecutor = new CdcSchemaEvolutionExecutor(() => jdbc.state(capture.settings))
      ddlExecutor.initialize()
      val onlineEvolver = new OnlineDdlTableGraphEvolver(
        captureId = task.captureId,
        targetTable = task.targetTable,
        initialSchema = CdcTableSchema.parse(initialSubSchemaJson),
        resolveLatestSchema = () => capture.store.schema(task.table).map(s => CdcTableSchema.parse(s.definition)),
        executor = ddlExecutor,
        onEvolved = (from, to, audit) => {
          CdcMetricsRegistry.recordOnlineDdlEvolution()
          val c = jdbc.state(capture.settings)
          try {
            val q = c.prepareStatement("UPDATE pekko_bootstrap_targets SET schema_id=? WHERE bootstrap_id=?")
            try {
              q.setString(1, to.schemaId)
              q.setString(2, id)
              q.executeUpdate()
            } finally q.close()
          } finally c.close()
          onEvent(
            "ONLINE_DDL_EVOLVED",
            JsObject(
              "fromSchema" -> JsString(from.schemaId),
              "toSchema"   -> JsString(to.schemaId),
              "ddls"       -> JsArray(audit.ddlStatements.map(JsString(_)))))
        },
        resolveSchemaById = sid =>
          scala.util.Try(CdcTableSchema.parse(capture.store.schemaVersion(task.table, sid).definition)).toOption)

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
        onlineEvolver,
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
