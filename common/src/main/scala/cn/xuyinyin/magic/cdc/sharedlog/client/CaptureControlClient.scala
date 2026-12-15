package cn.xuyinyin.magic.cdc.sharedlog.client

import scala.util.control.NonFatal

import cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig
import cn.xuyinyin.magic.cdc.model.{
  CdcCapturedBatch,
  CdcExecutionException,
  ExecutionFailure,
  MySQLCdcGroup,
  PushedCaptureGroup,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.sharedlog.store.{
  CaptureAdmissionException,
  CaptureFence,
  CaptureReleaseEvidence,
  CaptureStartupEvidence,
  CaptureSubscription,
  MySQLCaptureStore
}

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.{ExecutionContext, Future}

/**
 * Shared contract through which Worker table bootstraps and stream graphs interact with the
 * capture domain (`L` + source control markers) without depending on the Debezium engine.
 *
 * Implemented by:
 *   - `SharedLogCaptureClient` in `common` (used on `pekko-cdc-worker` pods);
 *   - `SharedMySQLCapture` in `capture` (used on `pekko-cdc-capture` pods and in single-JVM tests).
 */
trait CaptureControlClient extends TableGraphCapture with AutoCloseable {
  def store: MySQLCaptureStore

  def bootstrapReady: Boolean
  def startupEvidence: CaptureStartupEvidence
  def cachedStartupEvidence: CaptureStartupEvidence
  def streamingConnected: Option[Boolean]
  def failure: Option[Throwable]

  def subscribe(id: String, table: String, generation: String): CaptureSubscription

  /**
   * Admits several subscriptions at once. The default keeps engines honest one by one; engines that can share the
   * fixed costs (owner check, checkpoint read, source connection) override it. The reconciler calls this with a whole
   * page, because at 10,000 tables the per-candidate fixed cost was the whole bottleneck.
   */
  def subscribeBatch(requests: Vector[(String, String, String)]): Vector[CaptureSubscription] =
    requests.map { case (id, table, generation) => subscribe(id, table, generation) }
  def cancelPending(id: String): Unit
  def unsubscribe(id: String): Unit
  def requestFence(id: String, subscriptionId: String, action: String, context: String): CaptureFence

  /**
   * Registers and emits a batch of `F` endpoint fences in a single control row (`F_BATCH`) when supported by the
   * source `pekko_capture_control.generation` column (`MEDIUMTEXT`), falling back to individual `requestFence` calls.
   */
  def requestFenceBatch(requests: Vector[(String, String, String, String)]): Vector[CaptureFence] =
    requests.map { case (id, subId, action, ctx) => requestFence(id, subId, action, ctx) }

  def requestClose(): Future[CaptureReleaseEvidence]
  def refreshRelease(): Future[CaptureReleaseEvidence]
  def releaseEvidence: CaptureReleaseEvidence
}

/**
 * Worker-side shared-log client that reads/acknowledges `L` (`pekko_capture_log`) and writes
 * `LOW / HIGH / F` control markers to the source database without opening a Debezium Binlog reader.
 */
final class SharedLogCaptureClient(
    source: MySQLCdcSourceConfig,
    val store: MySQLCaptureStore,
    openSourceOverride: Option[() => Connection] = None,
    pollIntervalMillis: Long = 100L,
    ringGapFetch: Option[(String, Long, Int) => Option[Vector[PushedCaptureGroup]]] = None,
    ringGapFetchAsync: Option[(String, Long, Int) => Future[Option[Vector[PushedCaptureGroup]]]] = None)
    extends CaptureControlClient {

  private val attemptId        = UUID.randomUUID().toString
  private val closed           = new AtomicBoolean(false)
  private val error            = new AtomicReference[Throwable](null)
  @volatile private var fenceBatchSupportedOpt: Option[Boolean] = None
  private[client] val tableGraphAccess =
    new CaptureTableGraphAccess(store, source.database, pollIntervalMillis, ringGapFetch, ringGapFetchAsync)

  override def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) =
    tableGraphAccess.tableSourceWithPush(
      subscriptionId,
      sourceNodeId,
      executionId,
      after,
      sequence,
      batchSize,
      consumerId)

  override def tableSource(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] =
    tableGraphAccess.tableSource(subscriptionId, sourceNodeId, executionId, after, sequence, batchSize, consumerId)

  override def acknowledgeTableBatch(
      subscriptionId: String,
      sourceNodeId: String,
      consumerId: String,
      batch: CdcCapturedBatch,
      journalRevision: Long
    )(implicit ec: ExecutionContext): Future[Done] =
    tableGraphAccess.acknowledgeTableBatch(subscriptionId, sourceNodeId, consumerId, batch, journalRevision)

  override def bootstrapReady: Boolean = !closed.get() && failure.isEmpty

  override def cachedStartupEvidence: CaptureStartupEvidence = startupEvidence

  override def startupEvidence: CaptureStartupEvidence = {
    val phase =
      if (closed.get()) "STOPPED"
      else if (failure.nonEmpty) "FAILED"
      else "ADMISSION_READY"
    CaptureStartupEvidence(attemptId, phase, None, "COMPLETE", "COMPLETED", "COMPLETE", 0L, 1L, 1L)
  }

  override def streamingConnected: Option[Boolean] = Some(!closed.get() && failure.isEmpty)

  override def failure: Option[Throwable] = Option(error.get())

  override def subscribe(id: String, table: String, generation: String): CaptureSubscription = synchronized {
    ensureActive()
    store
      .subscription(id)
      .map { existing =>
        require(existing.table == table && existing.generation == generation, "subscription request conflict")
        existing
      }
      .getOrElse(throw new CaptureAdmissionException("CAPTURE_SUBSCRIPTION_NOT_READY"))
  }

  override def cancelPending(id: String): Unit = synchronized {
    ensureActive()
    store.cancelPending(id)
  }

  override def unsubscribe(id: String): Unit = synchronized {
    ensureActive()
    val sub = store.subscription(id).get
    require(sub.status == "CAPTURE_READY" || sub.status == "CAPTURE_STOPPED", "subscription not ready to stop")
    if (sub.status == "CAPTURE_READY") {
      writeControl(store.markerId(sub.requestId, stop = true), "STOP", sub.table, sub.generation)
    }
  }

  private def supportsFenceBatch(): Boolean =
    fenceBatchSupportedOpt match {
      case Some(v) => v
      case None =>
        val conn = openSourceConnection()
        val ok =
          try {
            val st = conn.createStatement()
            try {
              st.setQueryTimeout(5)
              val rs = st.executeQuery("SELECT generation FROM pekko_capture_control WHERE 1 = 0")
              try rs.getMetaData.getPrecision(1) >= cn.xuyinyin.magic.cdc.sharedlog.store.FenceBatchMarker.MaxPayloadBytes
              finally rs.close()
            } finally st.close()
          } catch {
            case NonFatal(_) => false
          } finally {
            try conn.close()
            catch { case NonFatal(_) => () } // swallowed: closing a read-only metadata probe connection; falls back to individual markers on failure
          }
        fenceBatchSupportedOpt = Some(ok)
        ok
    }

  override def requestFenceBatch(requests: Vector[(String, String, String, String)]): Vector[CaptureFence] =
    synchronized {
      ensureActive()
      if (requests.isEmpty) Vector.empty
      else if (requests.size == 1 || !requests.forall(_._3 == "F") || !supportsFenceBatch()) {
        requests.map { case (id, subId, action, ctx) => requestFence(id, subId, action, ctx) }
      } else {
        requests
          .grouped(cn.xuyinyin.magic.cdc.sharedlog.store.FenceBatchMarker.MaxItems)
          .flatMap { chunk =>
            val registered = store.registerFenceBatch(chunk)
            val unbound    = registered.filter(_.sequence.isEmpty)
            if (unbound.size == 1) {
              val f   = unbound.head
              val sub = store.subscription(f.subscriptionId).get
              writeControl(store.fenceOperation(f.id), f.action, sub.table, sub.generation)
            } else if (unbound.size > 1) {
              val subsById = store.subscriptionsById(unbound.map(_.subscriptionId))
              val items = unbound.map { f =>
                val sub = subsById(f.subscriptionId)
                cn.xuyinyin.magic.cdc.sharedlog.store.FenceBatchMarker.Item(
                  f.id,
                  f.subscriptionId,
                  sub.table,
                  sub.generation)
              }
              val op      = cn.xuyinyin.magic.cdc.sharedlog.store.FenceBatchMarker.id(store.captureId, items)
              val payload = cn.xuyinyin.magic.cdc.sharedlog.store.FenceBatchMarker.encode(items)
              writeControl(op, "F_BATCH", "_f_batch", payload)
            }
            registered
          }
          .toVector
      }
    }

  override def requestFence(id: String, subscriptionId: String, action: String, context: String): CaptureFence =
    synchronized {
      ensureActive()
      store.fence(id).filter(_.sequence.nonEmpty) match {
        case Some(existing) =>
          val canonicalCtx = MySQLCdcGroup.canonical(context.parseJson)
          require(
            existing.subscriptionId == subscriptionId && existing.action == action && existing.context == canonicalCtx,
            "fence request conflict")
          existing
        case None =>
          val registered = store.registerFence(id, subscriptionId, action, context)
          if (registered.sequence.isEmpty) {
            val sub = store.subscription(subscriptionId).get
            writeControl(store.fenceOperation(id), action, sub.table, sub.generation)
          }
          registered
      }
    }

  override def requestClose(): Future[CaptureReleaseEvidence] = {
    closed.set(true)
    Future.successful(releaseEvidence)
  }

  override def refreshRelease(): Future[CaptureReleaseEvidence] = requestClose()

  override def releaseEvidence: CaptureReleaseEvidence =
    CaptureReleaseEvidence(
      runtimeAttemptId = attemptId,
      operationId = "",
      acceptingCommands = !closed.get(),
      localTermination = if (closed.get()) "CONFIRMED" else "IN_USE",
      serverRelease = if (closed.get()) "CONFIRMED" else "IN_USE",
      ownerReleased = closed.get(),
      reusable = closed.get(),
      reasonCode = if (closed.get()) None else Some("CLOSE_NOT_REQUESTED"),
      observedAt = System.currentTimeMillis()
    )

  override def close(): Unit = {
    closed.set(true)
  }

  private def ensureActive(): Unit = {
    require(!closed.get(), "shared capture client closed")
    failure.foreach(throw _)
  }

  private def openSourceConnection(): Connection = openSourceOverride match {
    case Some(open) => open()
    case None =>
      val url =
        s"jdbc:mysql://${source.host}:${source.port}/${source.database}" +
          "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&connectTimeout=5000&socketTimeout=5000"
      DriverManager.getConnection(url, source.username, source.password)
  }

  private def writeControl(operation: String, action: String, table: String, generation: String): Unit = {
    var stage = "NOT_STARTED"
    val conn  = openSourceConnection()
    try {
      stage = "WRITING"
      conn.setAutoCommit(false)
      val dbProd = conn.getMetaData.getDatabaseProductName.toLowerCase(java.util.Locale.ROOT)
      val sql =
        if (dbProd.contains("postgresql"))
          "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON CONFLICT (operation_id) DO NOTHING"
        else if (dbProd.contains("h2"))
          "MERGE INTO pekko_capture_control KEY(operation_id) VALUES(?, ?, ?, ?)"
        else
          "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON DUPLICATE KEY UPDATE operation_id = operation_id"
      val ps = conn.prepareStatement(sql)
      ps.setQueryTimeout(5)
      try {
        ps.setString(1, operation)
        ps.setString(2, action)
        ps.setString(3, table)
        ps.setString(4, generation)
        ps.executeUpdate()
      } finally ps.close()
      stage = "COMMITTING"
      conn.commit()
      stage = "COMMITTED"
    } catch {
      case e: Throwable =>
        val code =
          if (stage == "COMMITTING") "MARKER_COMMIT_UNKNOWN"
          else if (stage == "COMMITTED") "MARKER_COMMITTED_RELEASE_UNKNOWN"
          else "MARKER_WRITE_UNPROVEN"
        val unknown = new CdcExecutionException(
          ExecutionFailure(ExecutionFailure.CommitUnknown, "source-marker:" + code, releaseConfirmed = false),
          e)
        error.compareAndSet(null, unknown)
        throw unknown
    } finally {
      try conn.close()
      catch { case NonFatal(_) => () } // swallowed: closing a control connection in a finally; any real error is already propagating
    }
  }
}
