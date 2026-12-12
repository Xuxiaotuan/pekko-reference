package cn.xuyinyin.magic.cdc.capture.runtime

import cn.xuyinyin.magic.cdc.capture.runtime.CdcCaptureRuntime.Entry
import cn.xuyinyin.magic.cdc.sharedlog.store.{BatchMarker, CaptureSubscription}
import org.slf4j.LoggerFactory

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** One bounded, best-effort projection worker per reader. The ordinary sweep remains authoritative. */
private[runtime] final class BoundSubscriptionProjections(
    current: () => Option[Entry],
    publish: (Entry, CaptureSubscription) => Unit,
    capacity: Int = 32 * BatchMarker.MaxItems)(implicit ec: ExecutionContext) {
  private val logger = LoggerFactory.getLogger(getClass)
  private val pending = new ArrayBlockingQueue[(String, Long)](capacity)
  private val running = new AtomicBoolean(false)

  def offer(id: String, sequence: Long): Unit = {
    pending.offer(id -> sequence) // A full queue drops only the hint, never the durable B.
    schedule()
  }

  private def schedule(): Unit =
    if (running.compareAndSet(false, true)) {
      try ec.execute(() => drainPage())
      catch { case NonFatal(_) => running.set(false) } // Executor shutdown or rejection; sweep will retry.
    }

  private def drainPage(): Unit = {
    try {
      val page = new java.util.ArrayList[(String, Long)](BatchMarker.MaxItems)
      pending.drainTo(page, BatchMarker.MaxItems)
      val hints = page.asScala.toMap
      current().foreach { entry =>
        val subscriptions = entry.store.subscriptionsById(hints.keysIterator.toVector)
        subscriptions.valuesIterator.foreach { sub =>
          if (sub.status == "CAPTURE_READY" && sub.b.nonEmpty && sub.k.isEmpty &&
              sub.bSequence.exists(seq => hints.get(sub.requestId).contains(seq)) &&
              current().exists(_ eq entry) && entry.reader.failure.isEmpty) {
            publish(entry, sub)
          }
        }
      }
    } catch {
      case NonFatal(error) => logger.warn("Bound subscription projection deferred to the periodic sweep", error)
    } finally {
      running.set(false)
      if (!pending.isEmpty) schedule()
    }
  }
}
