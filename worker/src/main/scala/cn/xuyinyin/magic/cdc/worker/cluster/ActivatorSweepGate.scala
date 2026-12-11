package cn.xuyinyin.magic.cdc.worker.cluster

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

/** Holds the permit from submission through completion, including executor queue time. */
private[worker] final class ActivatorSweepGate {
  private val inFlight = new AtomicBoolean(false)

  def trySchedule(executor: ExecutionContext)(run: => Unit): Boolean =
    if (!inFlight.compareAndSet(false, true)) false
    else {
      try {
        executor.execute(() => try run finally inFlight.set(false))
        true
      } catch {
        case NonFatal(error) =>
          inFlight.set(false)
          throw error
      }
    }
}
