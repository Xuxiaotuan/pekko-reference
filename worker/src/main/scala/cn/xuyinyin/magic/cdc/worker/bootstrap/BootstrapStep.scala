package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.config.BootstrapPhase
import cn.xuyinyin.magic.cdc.journal.BootstrapProgress
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureFence, CaptureSubscription}

/** Validate the exact F boundary before using it for replay, audit or activation. */
private[cdc] object BootstrapActivationFence {
  def isDirectEmptyCutover(progress: BootstrapProgress, subscriptionId: String): Boolean =
    progress.planned &&
      progress.window.isEmpty &&
      progress.upper.isEmpty &&
      progress.nextLower.isEmpty &&
      progress.index == 0L &&
      progress.completionRoot.isEmpty &&
      progress.fence.contains(subscriptionId + "_B")

  def syntheticEmptyFence(subscriptionId: String, context: String, subscription: CaptureSubscription): CaptureFence = {
    require(subscription.b.nonEmpty && subscription.bSequence.nonEmpty, "subscription B missing for empty cutover")
    require(subscription.k.isEmpty, "subscription already stopped before empty cutover")
    CaptureFence(
      id = subscriptionId + "_B",
      subscriptionId = subscriptionId,
      action = "F",
      context = context,
      point = subscription.b,
      sequence = subscription.bSequence,
      covered = true,
      obsolete = false)
  }

  def verify(
      id: String,
      table: String,
      generation: String,
      schema: String,
      context: String,
      subscription: CaptureSubscription,
      fence: CaptureFence,
      allowEmptyCutoverAtB: Boolean = false): Unit = {
    require(
      subscription.requestId == id && subscription.table == table && subscription.generation == generation &&
        subscription.schemaId == schema,
      "bootstrap subscription identity changed")
    if (allowEmptyCutoverAtB && fence.id == id + "_B") {
      require(
        fence.subscriptionId == id && fence.action == "F" &&
          fence.context == context && fence.covered && !fence.obsolete &&
          subscription.b.nonEmpty && subscription.bSequence.nonEmpty &&
          fence.point == subscription.b && fence.sequence == subscription.bSequence,
        "bootstrap empty-table direct cutover fence conflict")
    } else {
      require(
        fence.id == id + "_F" && fence.subscriptionId == id && fence.action == "F" &&
          fence.context == context && fence.covered && !fence.obsolete,
        "bootstrap activation fence identity changed")
      require(
        subscription.b.nonEmpty && subscription.bSequence.nonEmpty && fence.point.nonEmpty && fence.sequence.nonEmpty &&
          fence.sequence.get > subscription.bSequence.get && fence.point.get.after(subscription.b.get),
        "bootstrap activation fence must follow subscription B")
    }
  }
}

/** Runtime/control-index evidence; deliberately not a new Bootstrap Journal payload. */
final case class BootstrapStepResult(
    progress: BootstrapProgress,
    didWork: Boolean,
    releaseConfirmed: Boolean,
    nextDelayMillis: Long,
    validationComplete: Boolean = true) {
  require(nextDelayMillis >= 0)

  def phase: String = progress.phase

  def terminal: Boolean = phase == "PAUSED" || phase == "CANCELED"

  def paused: Boolean = phase == "PAUSED"
}

/**
 * Canonical per-table initialization/recovery lifecycle seam implemented by `BootstrapRunner`.
 */
trait TableGraphLifecycle {
  def state: BootstrapProgress

  def step(stop: () => Boolean, continuation: Option[BootstrapProgress]): BootstrapStepResult

  def stepAsync(
      stop: () => Boolean,
      continuation: Option[BootstrapProgress]
    )(implicit ec: scala.concurrent.ExecutionContext): scala.concurrent.Future[BootstrapStepResult] =
    scala.concurrent.Future(scala.concurrent.blocking(step(stop, continuation)))(ec)

  def run(stop: () => Boolean): Unit
}

object BootstrapStepContinuation {

  /**
   * A new Runner without a same-owner clean continuation has no proof that
   * any former pre-F Chunk still belongs to a valid read view. Completed
   * windows are intentionally included. Once F is accepted, recovery uses the
   * sealed baseline and replay cursor to resume the replay or activation audit.
   */
  def requiresBaselineReset(progress: BootstrapProgress, hasContinuation: Boolean): Boolean =
    !hasContinuation && progress.phase == BootstrapPhase.Scanning && progress.fence.isEmpty &&
      progress.deltaAfter == 0L && (progress.planned || progress.window.nonEmpty || progress.index > 0)

  def windowId(bootstrapId: String, journalRevision: Long, index: Long, attempt: Int): String =
    bootstrapId + "_" + journalRevision + "_" + index + "_" + attempt

  /**
   * A clean scheduling boundary proves resource release, not that a former RR
   * view survived. A replacement Runner may reuse only sealed window contents.
   */
  def needsReadViewRecovery(progress: BootstrapProgress, windowSealed: Boolean): Boolean = {
    val lostView = progress.window.nonEmpty && !windowSealed
    if (lostView)
      require(
        progress.manifest.isEmpty && progress.appliedPage == 0,
        "accepted bootstrap seal missing; source reread forbidden")
    lostView
  }

  /**
   * A control-index clean outcome must also be bound to the same runtime owner by its caller.
   * A late Journal write is not a clean scheduling boundary. Cancel is the only accepted
   * concurrent control transition; it preserves the entire data-plane progress.
   */
  def matches(clean: BootstrapProgress, current: BootstrapProgress): Boolean = {
    val streamingProgress =
      clean.phase == "STREAMING" && current.phase == "STREAMING" &&
        current.revision > clean.revision &&
        (current.deltaAfter > clean.deltaAfter || current.batchSequence > clean.batchSequence) &&
        current.deltaAfter >= clean.deltaAfter && current.batchSequence >= clean.batchSequence &&
        current.copy(
          revision = clean.revision,
          deltaAfter = clean.deltaAfter,
          batchSequence = clean.batchSequence) == clean
    clean == current || streamingProgress ||
    (!clean.cancelRequested && current.cancelRequested && current.phase == "CANCELING" &&
      current.revision > clean.revision && current == clean.copy(
        revision = current.revision,
        phase = "CANCELING",
        cancelRequested = true))
  }
}
