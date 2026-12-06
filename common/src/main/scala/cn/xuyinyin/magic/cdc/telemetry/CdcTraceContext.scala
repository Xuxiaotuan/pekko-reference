package cn.xuyinyin.magic.cdc.telemetry

import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.{AtomicLong, AtomicReferenceArray}

/**
 * Zero-dependency W3C Trace Context v1 (`00-<32-hex-traceId>-<16-hex-spanId>-01`) propagator
 * across `Capture -> Artery PushCompressedBatch -> TableActor -> TableCdcGraph -> SinkApplyEngine`.
 *
 * Encodes the 48-bit millisecond origin timestamp in the upper 12 hex digits of `traceId`
 * (UUIDv7-style), enabling any Worker/Sink node to measure exact end-to-end replication latency
 * directly from the `traceparent` header without extra wire fields.
 */
object CdcTraceContext {

  final case class CompletedTraceSpan(
      subscriptionId: String,
      traceparent: String,
      sinkSpanId: String,
      originEpochMs: Long,
      completedAtMs: Long,
      e2eLatencyMs: Long)

  private val RingCapacity = 64
  private val ring         = new AtomicReferenceArray[CompletedTraceSpan](RingCapacity)
  private val writeCursor  = new AtomicLong(0L)
  private val spansTotal   = new AtomicLong(0L)
  private val maxLatencyMs = new AtomicLong(0L)
  private val sumLatencyMs = new AtomicLong(0L)

  private val TraceparentRegex = "^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$".r

  /** Creates a W3C `traceparent` header embedding `originEpochMs` in the upper 48 bits of `traceId`. */
  def newTraceparent(originEpochMs: Long = System.currentTimeMillis()): String = {
    val rng       = ThreadLocalRandom.current()
    val ts48      = originEpochMs & 0xFFFFFFFFFFFFL
    val randHi16  = rng.nextInt(0x10000)
    val traceHi64 = (ts48 << 16) | (randHi16 & 0xFFFFL)
    var traceLo64 = rng.nextLong()
    if (traceHi64 == 0L && traceLo64 == 0L) traceLo64 = 1L
    var span64 = rng.nextLong()
    if (span64 == 0L) span64 = 1L
    f"00-$traceHi64%016x$traceLo64%016x-$span64%016x-01"
  }

  /** Derives a child W3C `traceparent` preserving the 128-bit `traceId` with a fresh 64-bit `spanId`. */
  def childTraceparent(parent: String): String = parent match {
    case TraceparentRegex(traceId, _, flags) =>
      var span64 = ThreadLocalRandom.current().nextLong()
      if (span64 == 0L) span64 = 1L
      f"00-$traceId-$span64%016x-$flags"
    case _ =>
      newTraceparent()
  }

  def isValid(traceparent: String): Boolean =
    traceparent != null && TraceparentRegex.matches(traceparent)

  def extractOriginEpochMs(traceparent: String): Option[Long] = traceparent match {
    case TraceparentRegex(traceId, _, _) =>
      scala.util.Try(java.lang.Long.parseUnsignedLong(traceId.substring(0, 12), 16)).toOption
    case _ => None
  }

  def recordCompletedE2ESpan(
      subscriptionId: String,
      traceparent: String,
      completedAtMs: Long = System.currentTimeMillis()): Option[CompletedTraceSpan] =
    traceparent match {
      case TraceparentRegex(_, _, _) =>
        val originMs = extractOriginEpochMs(traceparent).getOrElse(completedAtMs)
        val e2eMs    = math.max(0L, completedAtMs - originMs)
        var sinkSpan = ThreadLocalRandom.current().nextLong()
        if (sinkSpan == 0L) sinkSpan = 1L
        val record = CompletedTraceSpan(
          subscriptionId = subscriptionId,
          traceparent = traceparent,
          sinkSpanId = f"$sinkSpan%016x",
          originEpochMs = originMs,
          completedAtMs = completedAtMs,
          e2eLatencyMs = e2eMs
        )
        val slot = (writeCursor.getAndIncrement() % RingCapacity).toInt
        ring.set(math.abs(slot), record)
        spansTotal.incrementAndGet()
        sumLatencyMs.addAndGet(e2eMs)
        maxLatencyMs.accumulateAndGet(e2eMs, math.max)
        Some(record)
      case _ =>
        None
    }

  def completedSpanCount: Long = spansTotal.get()

  def maxE2ELatencyMs: Long = maxLatencyMs.get()

  def avgE2ELatencyMs: Double = {
    val n = spansTotal.get()
    if (n <= 0L) 0.0 else sumLatencyMs.get().toDouble / n.toDouble
  }

  def recentCompletedSpans(limit: Int = 16): Vector[CompletedTraceSpan] = {
    val safeLimit = math.max(1, math.min(limit, RingCapacity))
    val cur       = writeCursor.get()
    val count     = math.min(cur, RingCapacity.toLong).toInt
    val out       = Vector.newBuilder[CompletedTraceSpan]
    var i         = 0
    while (i < count && i < safeLimit) {
      val idx  = ((cur - 1L - i) % RingCapacity).toInt
      val elem = ring.get(math.abs(idx))
      if (elem != null) out += elem
      i += 1
    }
    out.result()
  }

  private[cdc] def resetForTest(): Unit = {
    var i = 0
    while (i < RingCapacity) { ring.set(i, null); i += 1 }
    writeCursor.set(0L)
    spansTotal.set(0L)
    maxLatencyMs.set(0L)
    sumLatencyMs.set(0L)
  }
}
