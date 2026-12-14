package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.capture.guard.{
  CaptureCloseBudget,
  CaptureResourceObserver,
  CaptureSnapshotMonitor,
  CaptureStartupGuard,
  CaptureStartupState
}
import cn.xuyinyin.magic.cdc.config.{MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.model.{CdcCapturedBatch, ExecutionFailure, MySQLCdcGroup, PushedCaptureGroup}
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureWake
import cn.xuyinyin.magic.cdc.sharedlog.client.{CaptureControlClient, CaptureTableGraphAccess}
import cn.xuyinyin.magic.cdc.sharedlog.store.{
  AdmissionRejected,
  BatchMarker,
  CaptureAdmissionException,
  CaptureFence,
  CaptureReleaseEvidence,
  CaptureStartupEvidence,
  CaptureSubscription,
  MySQLCaptureStore
}
import cn.xuyinyin.magic.cdc.spi.SourceCaptureEngine

import org.apache.kafka.connect.source.SourceRecord
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.nio.charset.StandardCharsets.UTF_8
import java.sql.{Connection, DriverManager}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.collection.mutable
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.util.Failure
import scala.util.control.NonFatal

/**
 * Single shared Debezium MySQL binlog reader per source MySQL instance (runs on `pekko-cdc-capture`).
 *
 * Core architectural invariants:
 *   1. Exclusively owns one capture domain via session-scoped MySQL `GET_LOCK` (`stateUuid != sourceUuid`).
 *   2. Buffers ordered Debezium `SourceRecord` callbacks inside a bounded `Pending` prefix barrier
 *      (`max 8 callbacks / 16 MiB`, analogous to InnoDB's redo `Link_buf`).
 *   3. Appends complete `MySQLCdcGroup` frames, schema versions, and control fences (`B / K / LOW / HIGH / F`)
 *      into durable `pekko_capture_log` (`L`), emitting Artery push hints without waiting on slow consumers.
 *   4. Advances Debezium callback offsets (`D`) strictly along the contiguous covered prefix of `L`.
 */
class SharedMySQLCapture(
    source: MySQLCdcSourceConfig,
    state: MySQLCdcStateConfig,
    val store: MySQLCaptureStore,
    factory: DebeziumEngineFactory = DebeziumEngineFactory.real,
    observe: (String, JsObject) => Unit = (_, _) => (),
    snapshotMonitor: Option[CaptureSnapshotMonitor] = None,
    resourceObserver: Option[CaptureResourceObserver] = None,
    closeBudget: CaptureCloseBudget = CaptureCloseBudget(),
    authorizePendingB: Option[(String, Vector[String]) => Boolean] = None,
    ownerLockName: Option[String] = None,
    onGroupsAppended: Vector[PushedCaptureGroup] => Unit = _ => (),
    onSubscriptionDecodeError: Option[(String, String, String) => Unit] = None,
    onSchemaDiscovered: (String, String) => Unit = (_, _) => (),
    onBound: (String, Long) => Unit = (_, _) => ())
    extends CaptureControlClient with SourceCaptureEngine {

  require(source.connectorId == store.captureId, "capture namespace mismatch")

  // ===========================================================================
  // 1. Internal State & Callback Data Structures
  // ===========================================================================

  import SharedCaptureCallbackRouter.Pending
  import SharedCaptureStartupSupport.releaseUnknown

  private val captureOwnerLock      = ownerLockName.getOrElse("pekko_capture_" + store.captureId)

  // Cumulative page costs amortized over the number of successful requests.
  private val subscriptionStages = Array.fill(5)(new java.util.concurrent.atomic.AtomicLong(0L))
  private val subscriptionAdmissions = new java.util.concurrent.atomic.AtomicInteger(0)
  private val SubscriptionStageNames = Vector("schema", "source-verify", "checkpoint", "register", "marker")
  private val SubscriptionStageReportEvery = 200
  private val subscriptionStageLogger = org.slf4j.LoggerFactory.getLogger(classOf[SharedMySQLCapture])
  private val admissionStallReported = new AtomicBoolean(false)
  private val activeStallReported = new AtomicBoolean(false)

  /**
   * Page-wide `SUBSCRIBE_BATCH` markers. Default off on purpose: an old reader hits a hard `require` on an unknown
   * control action, so the read-only half of the change has to be deployed and confirmed before this writes them.
   */
  @volatile private var batchMarkersEnabled = false
  private val batchMarkersRequested: Boolean =
    sys.props
      .get("cdc.capture.subscribe-batch")
      .orElse(sys.env.get("CDC_SUBSCRIBE_BATCH"))
      .exists(_.equalsIgnoreCase("true"))

  // All lifecycle writes stay on this instance, including late callbacks after ownership changes.
  private val startup = new CaptureStartupState(java.util.UUID.randomUUID().toString)
  private val snapshots             = snapshotMonitor.getOrElse(CaptureSnapshotMonitor.platform(store.captureId))
  private lazy val tableGraphAccess = new CaptureTableGraphAccess(store, source.database)
  private lazy val callbackRouter = new SharedCaptureCallbackRouter(
    source = source,
    store = store,
    ignoreInternalSchema = ignoreInternalSchema,
    observe = observe,
    onGroupsAppended = onGroupsAppended,
    onSubscriptionDecodeError = onSubscriptionDecodeError,
    onBound = onBound,
    onSchemaDiscovered = onSchemaDiscovered
  )

  private val started                = new AtomicBoolean(false)
  private val stopping               = new AtomicBoolean(false)
  private val closed                 = new AtomicBoolean(false)
  private val sharedLogOnly          = new AtomicBoolean(false)
  private val inside                 = new AtomicBoolean(false)
  private val callbackFailed         = new AtomicBoolean(false)
  private val localCloseFinished     = new AtomicBoolean(false)
  private val ownerCloseConfirmed    = new AtomicBoolean(false)
  private val sourceReleaseUncertain = new AtomicBoolean(false)
  private val gcFlights              = new AtomicInteger(0)
  private val error                  = new AtomicReference[Throwable]()

  private val commandLock      = new AnyRef
  private val closeLock        = new AnyRef
  private val localCloseSignal = Promise[Unit]()

  @volatile private var confirmedAckSequence = 0L
  @volatile private var owner: Connection    = null
  @volatile private var ownerId              = 0L

  private var engine: DebeziumEngineAccess = null
  private var completion: Future[Done]     = null
  private var closeFailure: Throwable      = null
  private var profileSequence              = 0L
  private var nextCallback                 = 0L

  private val pending = mutable.Queue.empty[Pending]

  // ===========================================================================
  // 2. Table Stream & Startup Readiness Facade
  // ===========================================================================

  override def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) =
    if (getClass == classOf[SharedMySQLCapture]) {
      tableGraphAccess.tableSourceWithPush(
        subscriptionId,
        sourceNodeId,
        executionId,
        after,
        sequence,
        batchSize,
        consumerId)
    } else {
      super.tableSourceWithPush(subscriptionId, sourceNodeId, executionId, after, sequence, batchSize, consumerId)
    }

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

  /** Worker-side readers consume immutable `L` without opening a second Debezium binlog connection. */
  private[magic] def enableSharedLogOnly(): Unit = commandLock.synchronized {
    require(!started.get() && !closed.get() && !stopping.get(), "shared-log mode must be enabled before Reader start")
    sharedLogOnly.set(true)
  }

  def cachedStartupEvidence: CaptureStartupEvidence = {
    if (stopping.get() || closed.get()) startup.stop()
    else if (failure.nonEmpty) startup.fail()
    if (!started.get() && !stopping.get() && !closed.get() && failure.isEmpty)
      CaptureStartupState.forCapture(store.captureId, CaptureStartupGuard.AdmissionGraceMillis).evidence
    else startup.evidence
  }

  def startupEvidence: CaptureStartupEvidence = commandLock.synchronized {
    if (!started.get()) cachedStartupEvidence
    else SharedCaptureStartupSupport.refreshStartupEvidence(
      stoppingOrClosed = stopping.get() || closed.get(),
      hasFailure = failure.nonEmpty,
      startup = startup,
      snapshots = snapshots,
      store = store,
      confirmedAckSequence = confirmedAckSequence,
      assertOwner = () => assertOwner(),
      readCheckpoint = () => readCheckpoint(),
      onError = e => { error.compareAndSet(null, e); () }
    )
  }

  def bootstrapReady: Boolean =
    sharedLogOnly.get() || cachedStartupEvidence.phase == "ADMISSION_READY"

  def streamingConnected: Option[Boolean] =
    if (stopping.get() || closed.get() || failure.nonEmpty) Some(false) else snapshots.streamingConnected

  def failure: Option[Throwable] = Option(error.get())

  // ===========================================================================
  // 3. Engine Startup, Owner Lock & Recovery Admission
  // ===========================================================================

  def start(): Future[Done] = commandLock.synchronized {
    require(started.compareAndSet(false, true), "capture already started")
    if (stopping.get() || closed.get()) throw new CaptureAdmissionException("CAPTURE_STOPPING")
    try {
      val (sourceUuid, controlPresent) = inspectSourcePreconditions()
      acquireStateOwnerSession(sourceUuid)

      val pendingRecovery = evaluateStartupAdmission(controlPresent)
      if (!controlPresent) ensureSourceControlTable()
      batchMarkersEnabled = batchMarkersRequested && withSourceConnection(SharedCaptureStartupSupport.supportsBatchMarkers)
      if (batchMarkersRequested && !batchMarkersEnabled)
        org.slf4j.LoggerFactory.getLogger(getClass).warn("Control generation column too small for batch markers, using SUBSCRIBE")

      snapshots.beforeStart()
      profileSequence = recordCaptureProfile(sourceUuid)

      val props = buildDebeziumProperties()
      if (stopping.get()) throw new CaptureAdmissionException("CAPTURE_STOPPING")
      engine = factory.create(props)
      if (stopping.get()) throw new CaptureAdmissionException("CAPTURE_STOPPING")
      assertOwner()

      val running = engine.start((rs: Vector[SourceRecord], h: CdcBatchCommitHandle) => accept(rs, h))
      completion = running

      pendingRecovery.foreach { id =>
        val pendingSub =
          store.subscription(id).getOrElse(throw new IllegalStateException("pending recovery subscription missing"))
        if (pendingSub.status == "B_PENDING") writeMarker(pendingSub, stop = false)
      }

      running.onComplete {
        case Failure(e) =>
          error.compareAndSet(null, e)
          startup.fail()
        case _ if !stopping.get() =>
          error.compareAndSet(null, new IllegalStateException("capture engine terminated unexpectedly"))
          startup.fail()
        case _ => ()
      }(ExecutionContext.parasitic)
      running
    } catch {
      case e: Throwable =>
        e match {
          case a: CaptureAdmissionException => startup.pause(a.code)
          case _                            => startup.fail()
        }
        var problem = if (!store.releaseConfirmed) releaseUnknown("capture-store", e) else e
        if (owner != null && !stopping.get() && !sourceReleaseUncertain.get()) {
          try {
            owner.close()
            owner = null
          } catch {
            case closeErr: Throwable =>
              problem = releaseUnknown("capture-start-owner-close", closeErr)
              problem.addSuppressed(e)
          }
        }
        error.compareAndSet(null, problem)
        throw problem
    }
  }

  private def inspectSourcePreconditions(): (String, Boolean) = withSourceConnection { conn =>
    SharedCaptureStartupSupport.inspectSourcePreconditions(conn, store.lineage)
  }

  private def acquireStateOwnerSession(sourceUuid: String): Unit = {
    val (conn, id) =
      SharedCaptureStartupSupport.acquireOwnerSession(
        () => stateConnection(),
        sourceUuid,
        store.location,
        captureOwnerLock)
    owner = conn
    ownerId = id
    CaptureStartupState.begin(store.captureId, startup)
  }

  private def evaluateStartupAdmission(controlPresent: Boolean): Vector[String] =
    SharedCaptureStartupSupport.evaluateStartupAdmission(
      ownerConn = owner,
      ownerId = ownerId,
      controlPresent = controlPresent,
      state = state,
      store = store,
      startup = startup,
      openStateConnection = () => stateConnection(),
      withSourceConn = f => withSourceConnection(f),
      authorizePendingB = authorizePendingB,
      resourceObserver = resourceObserver
    )

  private def ensureSourceControlTable(): Unit = withSourceConnection { conn =>
    SharedCaptureStartupSupport.ensureSourceControlTable(conn)
  }

  private def recordCaptureProfile(sourceUuid: String): Long =
    SharedCaptureStartupSupport.recordCaptureProfile(owner, source, state, store, sourceUuid)

  private def buildDebeziumProperties(): java.util.Properties =
    SharedCaptureStartupSupport.buildDebeziumProperties(source, state)

  private def readCheckpoint() =
    SharedCaptureStartupSupport.readCheckpoint(() => stateConnection(), state, store.captureId)

  // ===========================================================================
  // 4. Ordered Callback Pipeline & Prefix Barrier
  // ===========================================================================

  /**
   * Processes one ordered Debezium `SourceRecord` callback batch under the `commandLock` prefix barrier.
   *
   * Retains `handle` inside `pending` (`max 8 callbacks / 16 MiB`), stages assembled transaction groups
   * for single-transaction batch append into `L`, binds control-table markers on transaction `END`, and
   * advances Debezium's `D` offset strictly across the contiguous covered prefix at the head of `pending`.
   */
  private[cdc] def accept(records: Vector[SourceRecord], handle: CdcBatchCommitHandle): Unit =
    commandLock.synchronized {
      require(inside.compareAndSet(false, true), "concurrent shared callbacks unsupported")
      try {
        active()
        assertOwner()
        require(records.nonEmpty && pending.size < 8, "retained callback budget exceeded")

        val bytes = records.iterator
          .map(r => estimateRecordValueBytes(r.value()))
          .sum
        require(pending.map(_.bytes).sum + bytes <= 32L * 1024 * 1024, "retained callback bytes exceeded")

        val callbackEntry = Pending(
          nextCallback,
          MySQLDebeziumConnector.cursorValue(records.last),
          handle,
          records.size,
          bytes,
          mutable.Set(profileSequence))
        nextCallback += 1
        pending.enqueue(callbackEntry)
        observe(
          "RAW_CALLBACK",
          JsObject(
            "id"      -> JsNumber(callbackEntry.id),
            "records" -> JsNumber(records.size),
            "offset"  -> callbackEntry.offset.parseJson))

        val singleCoverOpt: Option[(() => Unit, Long => Unit)] =
          if (pending.size == 1 && (pending.head eq callbackEntry)) {
            Some(
              (
                () => assertOwner(),
                (ackSeq: Long) => {
                  observe(
                    "RAW_ACK_BEGIN",
                    JsObject("id" -> JsNumber(callbackEntry.id), "offset" -> callbackEntry.offset.parseJson))
                  callbackEntry.handle.markProcessedAndFinished()
                  confirmedAckSequence = ackSeq
                  val dequeued = pending.dequeue()
                  require(dequeued eq callbackEntry, "fused callback queue head mismatch")
                  observe("RAW_ACK_RETURNED", JsObject("id" -> JsNumber(callbackEntry.id)))
                }
              ))
          } else None

        callbackRouter.routeCallbackBatch(records, callbackEntry, singleCoverOpt)
        acknowledgeCoveredCallbacks()
      } catch {
        case e: Throwable =>
          val problem = if (!store.releaseConfirmed) releaseUnknown("capture-store", e) else e
          callbackFailed.set(true)
          error.compareAndSet(null, problem)
          throw problem
      } finally inside.set(false)
    }

  private def estimateRecordValueBytes(v: AnyRef): Long = v match {
    case null                                   => 0L
    case cs: CharSequence                       => cs.length.toLong * 2L
    case bytes: Array[Byte]                     => bytes.length.toLong
    case buf: java.nio.ByteBuffer               => buf.remaining().toLong
    case st: org.apache.kafka.connect.data.Struct =>
      var sum = 32L
      val it  = st.schema().fields().iterator()
      while (it.hasNext) {
        val f = it.next()
        sum += estimateRecordValueBytes(st.getWithoutDefault(f.name()))
      }
      sum
    case _: Number | _: java.lang.Boolean       => 8L
    case other                                  => other.toString.length.toLong * 2L
  }

  /** Advances `D` strictly along the contiguous prefix of callbacks whose records are all durably covered in `L`. */
  private def acknowledgeCoveredCallbacks(): Unit =
    while (pending.headOption.exists(_.remaining == 0)) {
      val ready = pending.head
      assertOwner()
      val ack = store.coverSequence(ready.offset, ready.references.toVector)
      observe("RAW_ACK_BEGIN", JsObject("id" -> JsNumber(ready.id), "offset" -> ready.offset.parseJson))
      ready.handle.markProcessedAndFinished()
      confirmedAckSequence = ack
      pending.dequeue()
      observe("RAW_ACK_RETURNED", JsObject("id" -> JsNumber(ready.id)))
    }

  protected def ignoreInternalSchema(table: String): Boolean = false

  // ===========================================================================
  // 5. Subscription, Fence & Idle-Wake Commands
  // ===========================================================================

  /**
   * Dynamically registers a new table subscription (`B_PENDING`) without restarting or interrupting
   * existing table streams, emitting a `SUBSCRIBE` control marker into `pekko_capture_control` so
   * the exact binlog lower boundary `B` is sealed when the marker transaction's `END` event arrives.
   */
  def subscribe(id: String, table: String, generation: String): CaptureSubscription =
    subscribeBatch(Vector((id, table, generation))).head

  /** The store commits all intents under one lineage lock before any source marker can be observed. */
  override def subscribeBatch(requests: Vector[(String, String, String)]): Vector[CaptureSubscription] =
    if (requests.isEmpty) Vector.empty
    else if (sharedLogOnly.get())
      requests.map { case (id, table, generation) => existingOrFail(id, table, generation) }
    else {
      commandLock.synchronized {
        active()
        assertOwner()
      }
      require(requests.forall { case (_, table, _) => !ignoreInternalSchema(table) },
        "internal source control table cannot be subscribed")
      require(requests.size <= BatchMarker.MaxItems, "admission page exceeds limit")
      val ids = requests.map(_._1)
      require(ids.distinct.size == ids.size, "duplicate batch request")
      val subscriptions = store.subscriptionsById(ids)
      val lookedUp = requests.map { case request @ (id, table, generation) =>
        val saved = subscriptions.get(id)
        if (saved.exists(s => s.table != table || s.generation != generation))
          throw new AdmissionRejected(id, new IllegalArgumentException("subscription request conflict"))
        request -> saved
      }
      val fresh = lookedUp.collect { case (request, None) => request }
      val existing = lookedUp.flatMap(_._2)
      val admitted =
        if (fresh.isEmpty) Vector.empty
        else {
          requireAdmission()
          val checkpoint = timed(2)(readCheckpoint())
          require(
            checkpoint.status == "COMPLETE" && checkpoint.value.nonEmpty,
            "completed checkpoint required for marker intent")
          // One source session for the whole page: verification is a read of the upstream catalog, not a mutation.
          val registrations = withSourceConnection { conn =>
            fresh.map { case (id, table, generation) =>
              val schema = timed(0)(store.schema(table).getOrElse(throw new AdmissionRejected(
                id, new IllegalArgumentException("BLOCKED_SCHEMA: Reader schema not ready"))))
              try timed(1) {
                SourceMetadataValidator.verifyJdbcMatchesCapturedSchema(conn, source.database, table, schema.definition)
              } catch { case e: IllegalArgumentException => throw new AdmissionRejected(id, e) }
              (id, table, generation, schema.id)
            }
          }
          val registered = timed(3)(store.registerAnchoredBatch(registrations, checkpoint.value.get))
          registered.foreach(s => observe("SUBSCRIBE_ADMITTED", JsObject("requestId" -> JsString(s.requestId))))
          registered
        }
      // A previous source commit may have failed after the state transaction. Replay only pending intents.
      val pending = (existing ++ admitted).filter(_.status == "B_PENDING")
      if (pending.nonEmpty) timed(4) {
        active()
        assertOwner()
        if (batchMarkersEnabled && pending.sizeIs > 1) {
          val items = pending.map(s => (s.requestId, s.table, s.generation))
          val operation = BatchMarker.id(store.captureId, items)
          val payload = BatchMarker.encode(items)
          BatchMarker.validated(store.captureId, operation, "_batch", payload)
          writeControl(operation, "SUBSCRIBE_BATCH", "_batch", payload)
        } else pending.foreach(s => writeMarker(s, stop = false))
      }
      reportSubscriptionStages(requests.size)
      existing ++ admitted
    }

  private def existingOrFail(id: String, table: String, generation: String): CaptureSubscription =
    store
      .subscription(id)
      .map { existing =>
        require(existing.table == table && existing.generation == generation, "subscription request conflict")
        existing
      }
      .getOrElse(throw new CaptureAdmissionException("CAPTURE_SUBSCRIPTION_NOT_READY"))

  private def timed[A](stage: Int)(body: => A): A = {
    val startedAt = System.nanoTime()
    try body
    finally subscriptionStages(stage).addAndGet(System.nanoTime() - startedAt)
  }

  private def reportSubscriptionStages(count: Int): Unit = {
    val done = subscriptionAdmissions.addAndGet(count)
    if (done / SubscriptionStageReportEvery > (done - count) / SubscriptionStageReportEvery) {
      val perForm = SubscriptionStageNames.indices
        .map(i => f"${SubscriptionStageNames(i)}=${subscriptionStages(i).get() / 1e6 / done}%.1fms")
        .mkString(" ")
      subscriptionStageLogger.info(
        "CDC capture subscription admission cost n={} total/candidate={}ms {}",
        Integer.valueOf(done),
        java.lang.Double.valueOf(subscriptionStages.map(_.get()).sum / 1e6 / done),
        perForm)
    }
  }

  /**
   * Emits a `STOP` control marker to seal the subscription's upper boundary `K` in `pekko_capture_log`,
   * detaching the table cleanly while keeping all sibling subscriptions running uninterrupted.
   */
  def unsubscribe(id: String): Unit = commandLock.synchronized {
    active()
    assertOwner()
    val sub = store.subscription(id).get
    require(sub.status == "CAPTURE_READY" || sub.status == "CAPTURE_STOPPED", "subscription not ready to stop")
    if (sub.status == "CAPTURE_READY") {
      requireAdmission()
      writeMarker(sub, stop = true)
    }
  }

  def cancelPending(id: String): Unit = commandLock.synchronized {
    active()
    assertOwner()
    requireAdmission()
    store.cancelPending(id)
  }

  /**
   * Registers and emits an idempotent snapshot/cutover fence (`LOW`, `HIGH`, or `F`) on the source
   * database control table so `BootstrapRunner` can align lockless snapshot reads with binlog positions.
   */
  override def requestFenceBatch(requests: Vector[(String, String, String, String)]): Vector[CaptureFence] =
    commandLock.synchronized {
      active()
      assertOwner()
      if (requests.isEmpty) Vector.empty
      else if (requests.size == 1 || !requests.forall(_._3 == "F") || !batchMarkersEnabled || !withSourceConnection(
          SharedCaptureStartupSupport.supportsFenceBatchMarkers)) {
        requests.map { case (id, subId, action, ctx) => requestFence(id, subId, action, ctx) }
      } else {
        requireAdmission()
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

  def requestFence(id: String, subscriptionId: String, action: String, context: String): CaptureFence =
    commandLock.synchronized {
      active()
      assertOwner()
      store.fence(id).filter(_.sequence.nonEmpty) match {
        case Some(existing) =>
          val canonicalCtx = MySQLCdcGroup.canonical(context.parseJson)
          require(
            existing.subscriptionId == subscriptionId && existing.action == action && existing.context == canonicalCtx,
            "fence request conflict")
          existing
        case None =>
          requireAdmission()
          val registered = store.registerFence(id, subscriptionId, action, context)
          if (registered.sequence.isEmpty) {
            val sub = store.subscription(subscriptionId).get
            writeControl(store.fenceOperation(id), action, sub.table, sub.generation)
          }
          registered
      }
    }

  /**
   * Emits a bounded, idempotent `WAKE` control marker when the source database has zero user traffic at startup,
   * advancing a real binlog transaction + `ACK` proof so `ADMISSION_READY` unlocks within seconds.
   */
  def pulseStartupWake(bootId: String, slot: Int): Boolean = commandLock.synchronized {
    if (!started.get() || stopping.get() || closed.get() || sharedLogOnly.get() || failure.nonEmpty) false
    else if (startupEvidence.phase != "STARTING" || slot < 0 || slot >= CaptureWake.MaxAttempts) false
    else {
      val cleanBoot = bootId.replaceAll("[^A-Za-z0-9-]", "").take(64)
      if (cleanBoot.isEmpty) false
      else {
        writeControl(
          CaptureWake.operation(store.captureId, cleanBoot, slot),
          "WAKE",
          CaptureWake.table(store.captureId),
          CaptureWake.generation(cleanBoot, slot))
        true
      }
    }
  }

  private def writeMarker(sub: CaptureSubscription, stop: Boolean): Unit =
    writeControl(store.markerId(sub.requestId, stop), if (stop) "STOP" else "SUBSCRIBE", sub.table, sub.generation)

  private def writeControl(operation: String, action: String, table: String, generation: String): Unit =
    SharedCaptureStartupSupport.writeControlMarker(
      f => withSourceConnection(f),
      operation,
      action,
      table,
      generation,
      onReleaseUncertain = (code, unknown) => {
        sourceReleaseUncertain.set(true)
        error.compareAndSet(null, unknown)
        startup.pause(code)
      }
    )

  // ===========================================================================
  // 6. GC Lease Guard, Connection Helpers & Managed Resource Release
  // ===========================================================================

  override def withGcTransaction[A](body: => A): A = {
    gcFlights.synchronized {
      require(!stopping.get() && failure.isEmpty && owner != null, "GC capture attempt is stopping or unhealthy")
      gcFlights.incrementAndGet()
    }
    var release = true
    try body
    catch {
      case NonFatal(e) =>
        if (!ExecutionFailure.from(e, "capture-gc").releaseConfirmed) {
          release = false
          error.compareAndSet(null, e)
          startup.fail()
        }
        throw e
    } finally if (release) gcFlights.decrementAndGet()
  }

  private[cdc] def verifyGcLease(conn: Connection, location: (String, String)): Unit =
    SharedCaptureStartupSupport.verifyGcOwnerLease(
      conn,
      store.captureId,
      ownerId,
      location,
      !stopping.get() && error.get() == null && owner != null && startup.evidence.phase == "ADMISSION_READY")

  private lazy val releaseGuard = SharedCaptureStartupSupport.buildReleaseGuard(
    runtimeAttemptId = startup.evidence.runtimeAttemptId,
    isStarted = () => started.get(),
    ownerId = () => ownerId,
    closeLocal = () => closeLocal(),
    isLocalCloseConfirmed = () =>
      localCloseFinished.get() && !inside.get() && gcFlights
        .get() == 0 && (engine == null || engine.localTerminationConfirmed),
    closeOwner = () => closeOwner(),
    isOwnerCloseConfirmed = () => ownerCloseConfirmed.get(),
    resourceObserver = resourceObserver,
    closeBudget = closeBudget,
    diagnostic = diagnostic
  )

  def requestClose(): Future[CaptureReleaseEvidence] = {
    gcFlights.synchronized {
      if (stopping.compareAndSet(false, true)) observe("CAPTURE_STOP_REQUESTED", JsObject())
    }
    startup.stop()
    releaseGuard.request()
  }

  def refreshRelease(): Future[CaptureReleaseEvidence] = {
    requestClose()
    releaseGuard.refresh()
  }

  def releaseEvidence: CaptureReleaseEvidence =
    if (!stopping.get()) {
      SharedCaptureStartupSupport.inUseReleaseEvidence(
        startup.evidence.runtimeAttemptId,
        started.get() && cachedStartupEvidence.phase == "ADMISSION_READY")
    } else releaseGuard.evidence

  override def close(): Unit = {
    requestClose()
    try Await.result(localCloseSignal.future, Duration(closeBudget.localMillis, "milliseconds"))
    catch { case NonFatal(e) => throw releaseUnknown("capture-local-close", e) }
  }

  private def closeLocal(): Unit = closeLock.synchronized {
    try {
      if (closed.get()) {
        if (closeFailure != null) throw closeFailure
      } else {
        try {
          commandLock.synchronized {
            closed.set(true)
            if (callbackFailed.get() && completion != null) {
              Await.ready(completion, Duration(5, "seconds"))
            }
            if (engine != null) engine.closeManaged()
            callbackRouter.closeAndClear()
            pending.clear()
            if (resourceObserver.isEmpty && !sourceReleaseUncertain.get()) closeOwner()
            localCloseFinished.set(true)
          }
        } catch {
          case e: Throwable =>
            closeFailure = e
            throw e
        }
      }
      localCloseSignal.trySuccess(())
    } catch {
      case e: Throwable =>
        localCloseSignal.tryFailure(e)
        throw e
    }
  }

  private def closeOwner(): Unit =
    if (!ownerCloseConfirmed.get()) {
      if (owner != null) {
        owner.close()
        owner = null
      }
      ownerCloseConfirmed.set(true)
    }

  private def active(): Unit = {
    require(!closed.get(), "shared capture closed")
    if (!started.get() && !sharedLogOnly.get()) {
      // Which reader is being refused, and was it ever started? The reconciler holds one object while a later
      // activation starts another, and the exception alone cannot tell them apart.
      if (activeStallReported.compareAndSet(false, true))
        subscriptionStageLogger.warn(
          "CDC capture subscribe refused before admission: reader={} started={} closed={} sharedLogOnly={} " +
            "startupPhase={}",
          Integer.valueOf(System.identityHashCode(this)),
          Boolean.box(started.get()),
          Boolean.box(closed.get()),
          Boolean.box(sharedLogOnly.get()),
          startupEvidence.phase)
      throw new CaptureAdmissionException("CAPTURE_STARTING")
    }
    failure.foreach(throw _)
  }

  private def requireAdmission(): Unit = {
    active()
    failure.foreach(throw _)
    if (!sharedLogOnly.get()) {
      assertOwner()
      val evidence = startupEvidence
      if (evidence.phase != "ADMISSION_READY") {
        // Once per process, and only when something actually tries to subscribe: this is the state that took the
        // domain down after the state database was recreated, and the reconciler only ever reports the exception's
        // code (`CAPTURE_STARTING`), which says nothing about whether the phase was NEW, STARTING or FAILED.
        if (admissionStallReported.compareAndSet(false, true))
          subscriptionStageLogger.warn(
            "CDC capture admission not ready phase={} reason={} snapshot={} durableAck={} confirmedAck={} ackFloor={}",
            evidence.phase,
            evidence.reasonCode.getOrElse("-"),
            evidence.snapshot,
            Long.box(evidence.durableAck),
            Long.box(evidence.confirmedAck),
            Long.box(evidence.ackFloor))
        throw new CaptureAdmissionException(evidence.reasonCode.getOrElse("CAPTURE_STARTING"))
      }
    }
  }

  private def assertOwner(): Unit = synchronized {
    if (!sharedLogOnly.get()) {
      SharedCaptureStartupSupport.verifyOwnerLock(
        owner,
        ownerId,
        captureOwnerLock,
        unknown => { error.compareAndSet(null, unknown); startup.fail() })
    }
  }

  protected def sourceConnection(): Connection = {
    val url =
      s"jdbc:mysql://${source.host}:${source.port}/${source.database}" +
        "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&connectTimeout=5000&socketTimeout=5000"
    DriverManager.getConnection(url, source.username, source.password)
  }

  private def stateConnection(): Connection =
    DriverManager.getConnection(state.jdbcUrl, state.username, state.password)

  private def withSourceConnection[A](f: Connection => A): A =
    SharedCaptureStartupSupport.withSourceSession(
      () => sourceConnection(),
      diagnostic,
      unknown => {
        sourceReleaseUncertain.set(true)
        error.compareAndSet(null, unknown)
      }
    )(f)

  private def diagnostic(kind: String, data: JsObject): Unit =
    try observe(kind, data)
    catch { case NonFatal(_) => () } // swallowed: diagnostic observer failure must not fail the capture callback it describes
}
