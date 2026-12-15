package cn.xuyinyin.magic.cdc.sharedlog.client

import cn.xuyinyin.magic.cdc.model.{
  BatchShapeDiagnostics,
  CdcCapturedBatch,
  CdcMetrics,
  PushedCaptureGroup,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.telemetry.CdcTraceContext
import cn.xuyinyin.magic.cdc.model.JsonFields._

import java.util.concurrent.ConcurrentHashMap

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.stream.scaladsl.Source
import spray.json._

import java.util.concurrent.LinkedBlockingQueue
import org.apache.pekko.stream.{Attributes, Outlet, SourceShape}
import org.apache.pekko.stream.stage.{AsyncCallback, GraphStage, GraphStageLogic, OutHandler, TimerGraphStageLogic}
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

/** Hybrid push and durable shared-log reader for one TableCdcGraph. */
final private[cdc] class CaptureTableGraphAccess(
    store: MySQLCaptureStore,
    database: String,
    pollIntervalMillis: Long = 100L,
    ringGapFetch: Option[(String, Long, Int) => Option[Vector[PushedCaptureGroup]]] = None,
    ringGapFetchAsync: Option[(String, Long, Int) => Future[Option[Vector[PushedCaptureGroup]]]] = None)
    extends TableGraphCapture {
  require(pollIntervalMillis > 0L, "pollIntervalMillis must be positive")
  private val logger              = org.slf4j.LoggerFactory.getLogger(getClass)
  private val MaxCachedReaders    = 16384
  private val readersBySub        = new ConcurrentHashMap[String, CapturedLogReader]()
  private val activeStreamsBySub  = new ConcurrentHashMap[String, java.util.concurrent.atomic.AtomicInteger]()

  private[client] def cachedReaderCount: Int = readersBySub.size()

  private def bindReader(subscriptionId: String, reader: CapturedLogReader): Unit = {
    if (readersBySub.size() >= MaxCachedReaders && !readersBySub.containsKey(subscriptionId)) {
      val it = readersBySub.keySet().iterator()
      while (readersBySub.size() >= MaxCachedReaders && it.hasNext) {
        val candidate = it.next()
        val active    = activeStreamsBySub.get(candidate)
        if (active == null || active.get() <= 0) readersBySub.remove(candidate)
      }
    }
    activeStreamsBySub
      .computeIfAbsent(subscriptionId, _ => new java.util.concurrent.atomic.AtomicInteger(0))
      .incrementAndGet()
    readersBySub.put(subscriptionId, reader)
    ()
  }

  private def releaseReader(subscriptionId: String, reader: CapturedLogReader): Unit = {
    val counter = activeStreamsBySub.get(subscriptionId)
    val left    = if (counter == null) 0 else counter.decrementAndGet()
    if (left <= 0) {
      if (counter != null) activeStreamsBySub.remove(subscriptionId, counter)
      readersBySub.remove(subscriptionId, reader)
    }
    ()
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
    tableSourceWithPush(subscriptionId, sourceNodeId, executionId, after, sequence, batchSize, consumerId)._1

  override def tableSourceWithPush(
      subscriptionId: String,
      sourceNodeId: String,
      executionId: String,
      after: Long,
      sequence: Long,
      batchSize: Int,
      consumerId: String
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) = {
    require(
      subscriptionId.nonEmpty && sourceNodeId.nonEmpty && executionId.nonEmpty && consumerId.matches("[a-f0-9]{64}"))
    require(batchSize > 0 && batchSize <= 1000 && after >= 0 && sequence >= 0)
    val consumerKind = if (sourceNodeId == "bootstrap") "BOOTSTRAP" else "WORKFLOW"
    store.registerConsumer(consumerId, consumerKind, subscriptionId, sourceNodeId, after)
    val reader = new CapturedLogReader(store, database)
    // Optional bounded accumulation window. The push queue is drained the instant one group arrives, so a
    // low-rate single-table stream (one transaction every few dozen milliseconds) degenerates to exactly one
    // group per batch, and the `K`-lane sink pipeline never gets a second group to overlap with. A small
    // linger lets a batch fill before emission; `0` keeps the original lowest-latency behaviour.
    val pushLingerMs: Long =
      scala.util
        .Try(com.typesafe.config.ConfigFactory.load().getLong("cdc.stream.push-linger-ms"))
        .getOrElse(0L)
    if (pushLingerMs > 0L)
      logger.info(
        "CDC push linger enabled subscription={} lingerMs={} batchSize={}",
        subscriptionId.take(12),
        Long.box(pushLingerMs),
        Int.box(batchSize))

    batchSource(
      new CapturePushInbox(subscriptionId),
      after,
      sequence,
      batchSize,
      pushLingerMs.millis,
      (current, limit, seq) =>
        reader.readBatch(subscriptionId, current, limit, sourceNodeId, executionId, seq, Some(consumerId)),
      (groups, seq) => reader.batchFromPushed(subscriptionId, groups, sourceNodeId, executionId, seq),
      onStart = () => bindReader(subscriptionId, reader),
      onStop = () => releaseReader(subscriptionId, reader),
      fetchRingGap = ringGapFetch.map(fn => (afterSeq: Long, limit: Int) => fn(subscriptionId, afterSeq, limit)),
      fetchRingGapAsync =
        ringGapFetchAsync.map(fn => (afterSeq: Long, limit: Int) => fn(subscriptionId, afterSeq, limit)),
      preferRingOnAllEmpty = store.walBacked || store.primaryWal.isDefined)
  }

  private[client] def batchSource(
      inbox: CapturePushInbox, after: Long, sequence: Long, batchSize: Int, linger: FiniteDuration,
      readDurable: (Long, Int, Long) => Option[CdcCapturedBatch],
      fromPush: (Vector[PushedCaptureGroup], Long) => CdcCapturedBatch,
      onStart: () => Unit = () => (),
      onStop: () => Unit = () => (),
      fetchRingGap: Option[(Long, Int) => Option[Vector[PushedCaptureGroup]]] = None,
      fetchRingGapAsync: Option[(Long, Int) => Future[Option[Vector[PushedCaptureGroup]]]] = None,
      preferRingOnAllEmpty: Boolean = false
    )(implicit ec: ExecutionContext): (Source[CdcCapturedBatch, NotUsed], Vector[PushedCaptureGroup] => Unit) = {
    val stage = new CaptureBatchStage(
      inbox,
      after,
      sequence,
      batchSize,
      pollIntervalMillis.millis,
      linger,
      readDurable,
      fromPush,
      onStart,
      onStop,
      fetchRingGap,
      fetchRingGapAsync,
      preferRingOnAllEmpty)
    (Source.fromGraph(stage), inbox.offer)
  }

  override def acknowledgeTableBatch(
      subscriptionId: String,
      sourceNodeId: String,
      consumerId: String,
      batch: CdcCapturedBatch,
      journalRevision: Long
    )(implicit ec: ExecutionContext): Future[Done] = Future {
    require(consumerId.matches("[a-f0-9]{64}") && journalRevision >= 0)
    val cachedReader = readersBySub.get(subscriptionId)
    val reader       = if (cachedReader != null) cachedReader else new CapturedLogReader(store, database)
    val floor        = reader.resumePosition(subscriptionId, batch.cursor)
    val consumerKind = if (sourceNodeId == "bootstrap") "BOOTSTRAP" else "WORKFLOW"
    store.projectConsumerJournal(
      consumerId,
      consumerKind,
      subscriptionId,
      sourceNodeId,
      floor,
      journalRevision,
      batch.batchId)
    Done
  }
}

/** The external offer handle must not retain a stopped stage or its queued payloads. */
private[sharedlog] final class CapturePushInbox(subscriptionId: String) {
  val queue = new LinkedBlockingQueue[PushedCaptureGroup](32768)
  private var listener = Option.empty[AsyncCallback[Unit]]
  private var stopped = false

  def attach(callback: AsyncCallback[Unit]): Unit = synchronized {
    require(listener.isEmpty, "one capture consumer per push inbox")
    // Sequential rematerialization starts from the original cursor. L covers pushes dropped between runs.
    stopped = false
    listener = Some(callback)
  }

  def offer(groups: Vector[PushedCaptureGroup]): Unit = synchronized {
    if (!stopped) {
      var accepted = false
      groups.foreach { g =>
        if (g.subscriptionId == subscriptionId && queue.offer(g)) accepted = true
      }
      if (accepted) listener.foreach(_.invoke(()))
    }
  }

  def close(callback: AsyncCallback[Unit]): Unit = synchronized {
    if (listener.contains(callback)) {
      listener = None
      stopped = true
      queue.clear()
    }
  }
}

private[sharedlog] final class CaptureBatchStage(
    inbox: CapturePushInbox,
    after: Long,
    sequence: Long,
    batchSize: Int,
    interval: FiniteDuration,
    linger: FiniteDuration,
    readDurable: (Long, Int, Long) => Option[CdcCapturedBatch],
    fromPush: (Vector[PushedCaptureGroup], Long) => CdcCapturedBatch,
    onStart: () => Unit = () => (),
    onStop: () => Unit = () => (),
    fetchRingGap: Option[(Long, Int) => Option[Vector[PushedCaptureGroup]]] = None,
    fetchRingGapAsync: Option[(Long, Int) => Future[Option[Vector[PushedCaptureGroup]]]] = None,
    preferRingOnAllEmpty: Boolean = false
  )(implicit ec: ExecutionContext) extends GraphStage[SourceShape[CdcCapturedBatch]] {
  require(interval > Duration.Zero)
  private val out = Outlet[CdcCapturedBatch]("capture.out")
  override val shape = SourceShape(out)

  override def createLogic(attributes: Attributes): GraphStageLogic = new TimerGraphStageLogic(shape) with OutHandler {
    private val idleTimer = "idle"
    private val lingerTimer = "linger"
    private val configuredMaxIdleMs: Long =
      scala.util
        .Try(com.typesafe.config.ConfigFactory.load().getLong("cdc.stream.max-idle-poll-ms"))
        .getOrElse(30000L)
    private val maxIdleInterval =
      math.max(interval.toMillis, math.min(configuredMaxIdleMs, interval.toMillis * 128L)).millis
    private var current = after
    private var nextSequence = sequence
    private var pending = Vector.empty[PushedCaptureGroup]
    import CdcMetrics.CaptureReads
    private var attached = false
    private var initial = true
    private var reading = false
    private var boosted = false
    private var durableLimit = 0
    private var emptyStreak = 0
    private def nextIdleDelay(): FiniteDuration = {
      val shift = math.min(math.max(0, emptyStreak - 1), 7)
      val factor = 1L << shift
      val scaledMs = math.min(maxIdleInterval.toMillis, interval.toMillis * factor)
      math.max(interval.toMillis, scaledMs).millis
    }
    private val wake = getAsyncCallback[Unit](_ => pump())
    private val completed = getAsyncCallback[Try[Option[(Long, CdcCapturedBatch)]]] {
      case Failure(error) => failStage(error)
      case Success(result) =>
        reading = false
        result match {
          case None =>
            boosted = false
            emptyStreak = math.min(emptyStreak + 1, 8)
            scheduleOnce(idleTimer, nextIdleDelay())
            pump() // a push may have arrived while the read was in flight
          case Some((cursor, batch)) =>
            emptyStreak = 0
            if (durableLimit > 0) boosted = batch.rows.size >= durableLimit
            if (durableLimit == 0 || !boosted) scheduleOnce(idleTimer, interval)
            current = cursor
            nextSequence += 1L
            push(out, batch)
        }
    }
    setHandler(out, this)
    override def preStart(): Unit = {
      inbox.attach(wake)
      onStart()
      attached = true
      CaptureReads.active.incrementAndGet()
    }
    override def postStop(): Unit = {
      cancelTimer(idleTimer)
      cancelTimer(lingerTimer)
      inbox.close(wake)
      if (attached) {
        onStop()
        CaptureReads.active.decrementAndGet()
      }
    }
    override def onPull(): Unit = pump()
    override protected def onTimer(key: Any): Unit = pump(key == lingerTimer)

    private def pump(flush: Boolean = false): Unit = {
      if (reading || !isAvailable(out)) return
      val queue = inbox.queue
      var head = queue.peek()
      var expected = pending.lastOption.fold(current)(_.sequence)
      while (head != null && pending.size < batchSize && (head.sequence <= expected ||
          (expected > 0 && head.prevSubscriptionSeq == expected && pending.headOption.forall(_.schemaId == head.schemaId)))) {
        queue.poll()
        if (head.sequence > expected) {
          pending :+= head
          expected = head.sequence
        }
        head = queue.peek()
      }
      // Duplicate-only notifications must neither trigger SQL nor postpone the idle deadline.
      if (pending.isEmpty && head == null && isTimerActive(idleTimer)) return
      cancelTimer(idleTimer)
      // Leave a different schema or a gap behind a valid prefix for the next pull.
      if (!flush && pending.nonEmpty && pending.size < batchSize && head == null && linger > Duration.Zero) {
        if (!isTimerActive(lingerTimer)) scheduleOnce(lingerTimer, linger)
        return
      }
      cancelTimer(lingerTimer)
      val groups = pending
      pending = Vector.empty
      val gap = groups.isEmpty && head != null
      if (gap) queue.clear()
      val limit = if (boosted) math.min(512, batchSize * 4) else batchSize
      val cursor = current
      val seq = nextSequence
      val reason = if (gap) CaptureReads.Gap else if (initial) CaptureReads.Initial
        else if (durableLimit > 0 && boosted) CaptureReads.Backlog else CaptureReads.Idle
      durableLimit = if (groups.isEmpty) limit else 0
      initial = false
      reading = true
      val submitted = System.nanoTime()
      val shouldQueryRing = groups.isEmpty && (gap || preferRingOnAllEmpty)
      def runDurableOrPush(ringHitGroups: Option[Vector[PushedCaptureGroup]]): Option[(Long, CdcCapturedBatch)] = {
        val direct = groups.nonEmpty || ringHitGroups.isDefined
        val result =
          if (groups.nonEmpty) {
            val trace =
              groups.reverseIterator.flatMap(_.traceparent).nextOption().orElse(Some(CdcTraceContext.newTraceparent()))
            Some(groups.last.sequence -> fromPush(groups, seq).copy(traceparent = trace))
          } else if (ringHitGroups.isDefined) {
            val recovered = ringHitGroups.get
            if (recovered.isEmpty) None
            else {
              val trace = recovered.reverseIterator
                .flatMap(_.traceparent)
                .nextOption()
                .orElse(Some(CdcTraceContext.newTraceparent()))
              Some(recovered.last.sequence -> fromPush(recovered, seq).copy(traceparent = trace))
            }
          } else {
            CaptureReads.observe(reason, submitted)(readDurable(cursor, limit, seq)).map { batch =>
              val traced = if (gap) batch.copy(traceparent = Some(CdcTraceContext.newTraceparent())) else batch
              batch.cursor.value.parseJson.asJsObject.long("sequence") -> traced
            }
          }
        result.foreach { case (_, batch) =>
          CdcMetrics.recordBatchSource(fromDirectPush = direct)
          BatchShapeDiagnostics.onBatchRead(batch.rows.size, fromDirectPush = direct)
        }
        result
      }

      val fut: Future[Option[(Long, CdcCapturedBatch)]] =
        if (shouldQueryRing && fetchRingGapAsync.isDefined) {
          fetchRingGapAsync.get(cursor, limit).flatMap {
            case hit @ Some(_) => Future.successful(runDurableOrPush(hit))
            case None          => Future(runDurableOrPush(None))
          }(ExecutionContext.parasitic)
        } else {
          Future {
            val ringHit = if (shouldQueryRing) fetchRingGap.flatMap(fn => fn(cursor, limit)) else None
            runDurableOrPush(ringHit)
          }
        }
      fut.onComplete(completed.invoke)(ExecutionContext.parasitic)
    }
  }
}
