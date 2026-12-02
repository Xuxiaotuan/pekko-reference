package cn.xuyinyin.magic.cdc.stream

import cn.xuyinyin.magic.cdc.bootstrap.{BootstrapProgress, BootstrapStepResult}
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

/**
 * Canonical per-table execution seam.
 *
 * BootstrapRunner remains the bounded LOW/HIGH/F state machine. After the
 * Journal enters STREAMING, the materialized TableCdcGraph owns the tail
 * source, target commit, Journal update and L projection behind this seam.
 */
trait TableGraphLifecycle {
  def state: BootstrapProgress
  def step(stop: () => Boolean, continuation: Option[BootstrapProgress]): BootstrapStepResult
  def run(stop: () => Boolean): Unit
  def requestGcCheckpoint(): Unit
  def gcCheckpointRequested: Boolean
  def gcPublisher: Option[TableGraphGcPublisher]
}

/** Narrow capability needed by GC. The runtime no longer exposes BootstrapRunner. */
trait TableGraphGcPublisher {
  def state: BootstrapProgress
  private[magic] def publishGcCheckpoint(retention: cn.xuyinyin.magic.connectors.mysql.source.capture.CaptureGcRetention): String
}

/** Explicit execution mode replacing the dual-Option (lifecycle, graph) representation. */
private sealed trait TableGraphMode
private object TableGraphMode {
  final case class SnapshotOnly(lifecycle: TableGraphLifecycle)                            extends TableGraphMode
  final case class SnapshotWithTail(lifecycle: TableGraphLifecycle, graph: TableCdcGraph)  extends TableGraphMode
  final case class GraphOnly(graph: TableCdcGraph)                                         extends TableGraphMode
}

/** Owns the lifecycle decision and the optional materialized stream. */
private final class TableGraphController(mode: TableGraphMode) {

  private val materialized = new AtomicReference[Option[TableGraphMaterialized]](None)

  private def requireLifecycle: TableGraphLifecycle = mode match {
    case TableGraphMode.SnapshotOnly(lifecycle)        => lifecycle
    case TableGraphMode.SnapshotWithTail(lifecycle, _) => lifecycle
    case TableGraphMode.GraphOnly(_)                   => throw new IllegalStateException("table graph lifecycle is unavailable")
  }

  private def requireGraph: TableCdcGraph = mode match {
    case TableGraphMode.SnapshotWithTail(_, graph) => graph
    case TableGraphMode.GraphOnly(graph)           => graph
    case TableGraphMode.SnapshotOnly(_)            => throw new IllegalStateException("materialized table graph is unavailable for bootstrap runtime")
  }

  def tailGraph: Option[TableCdcGraph] = mode match {
    case TableGraphMode.SnapshotWithTail(_, graph) => Some(graph)
    case TableGraphMode.GraphOnly(graph)           => Some(graph)
    case TableGraphMode.SnapshotOnly(_)            => None
  }

  def gcPublisher: TableGraphGcPublisher = mode match {
    case TableGraphMode.SnapshotOnly(lifecycle) =>
      lifecycle.gcPublisher.getOrElse(throw new IllegalStateException("GC publisher is unavailable for a materialized table graph"))
    case TableGraphMode.SnapshotWithTail(lifecycle, _) =>
      lifecycle.gcPublisher.getOrElse(throw new IllegalStateException("GC publisher is unavailable for a materialized table graph"))
    case TableGraphMode.GraphOnly(_) =>
      throw new IllegalStateException("GC publisher is unavailable for a materialized table graph")
  }

  def state: BootstrapProgress = mode match {
    case TableGraphMode.SnapshotOnly(lifecycle)        => lifecycle.state
    case TableGraphMode.SnapshotWithTail(lifecycle, _) => lifecycle.state
    case TableGraphMode.GraphOnly(_)                   => throw new IllegalStateException("table graph state is unavailable")
  }

  def step(stop: () => Boolean, continuation: Option[BootstrapProgress]): BootstrapStepResult = {
    implicit val graphEc: ExecutionContext = ExecutionContext.parasitic
    mode match {
      case TableGraphMode.SnapshotWithTail(lifecycle, graph) if lifecycle.state.phase == "STREAMING" && !lifecycle.gcCheckpointRequested =>
        runStreamingStep(lifecycle, graph, stop)
      case TableGraphMode.SnapshotWithTail(lifecycle, _) =>
        stopForLifecycleBoundary(lifecycle, stop)
        lifecycle.step(stop, continuation)
      case TableGraphMode.SnapshotOnly(lifecycle) =>
        stopForLifecycleBoundary(lifecycle, stop)
        lifecycle.step(stop, continuation)
      case TableGraphMode.GraphOnly(_) =>
        throw new IllegalStateException("table graph lifecycle is unavailable")
    }
  }

  def run(stop: () => Boolean): Unit = requireLifecycle.run(stop)

  def requestGcCheckpoint(): Unit = requireLifecycle.requestGcCheckpoint()

  def gcCheckpointRequested: Boolean = mode match {
    case TableGraphMode.SnapshotOnly(lifecycle)        => lifecycle.gcCheckpointRequested
    case TableGraphMode.SnapshotWithTail(lifecycle, _) => lifecycle.gcCheckpointRequested
    case TableGraphMode.GraphOnly(_)                   => false
  }

  def materializedActive: Boolean = materialized.get().nonEmpty

  def stopMaterialized(): Unit = materialized.getAndSet(None).foreach { running =>
    Await.result(running.stop(), 40.seconds)
  }

  def materialize(): TableGraphMaterialized = requireGraph.materialize()

  def materializeRecovered()(implicit ec: ExecutionContext): Future[TableGraphMaterialized] =
    requireGraph.materializeRecovered()

  private def runStreamingStep(
      activeLifecycle: TableGraphLifecycle,
      graph: TableCdcGraph,
      stop: () => Boolean)(implicit ec: ExecutionContext): BootstrapStepResult = {
    if (stop()) stopMaterialized()
    else if (materialized.get().exists(_.failure().nonEmpty)) {
      val failure = materialized.getAndSet(None).flatMap(_.failure()).get
      throw failure
    } else if (materialized.get().isEmpty) {
      val running = Await.result(graph.materializeRecovered(), 40.seconds)
      require(materialized.compareAndSet(None, Some(running)), "table graph materialization raced")
    }
    BootstrapStepResult(activeLifecycle.state, didWork = false, releaseConfirmed = true, 250, validationComplete = true)
  }

  private def stopForLifecycleBoundary(activeLifecycle: TableGraphLifecycle, stop: () => Boolean): Unit = {
    if (activeLifecycle.gcCheckpointRequested || stop()) stopMaterialized()
  }
}

/** Stable public facade used by the platform and tests. */
final class TableCdcGraphRuntime private (controller: TableGraphController) {
  private[cdc] def tailGraph: Option[TableCdcGraph] = controller.tailGraph
  def gcPublisher: TableGraphGcPublisher = controller.gcPublisher
  def state: BootstrapProgress = controller.state
  def step(stop: () => Boolean = () => false, continuation: Option[BootstrapProgress] = None): BootstrapStepResult =
    controller.step(stop, continuation)
  def run(stop: () => Boolean = () => false): Unit = controller.run(stop)
  def requestGcCheckpoint(): Unit = controller.requestGcCheckpoint()
  def gcCheckpointRequested: Boolean = controller.gcCheckpointRequested
  /** True while the streaming graph owns the live tail and Journal handoff. */
  def materializedActive: Boolean = controller.materializedActive
  /** Stop the tail graph before cancellation, GC sealing, or owner release. */
  def stopMaterialized(): Unit = controller.stopMaterialized()
  def materialize(): TableGraphMaterialized = controller.materialize()
  def materializeRecovered()(implicit ec: ExecutionContext): Future[TableGraphMaterialized] = controller.materializeRecovered()
}

object TableCdcGraphRuntime {
  def fromSnapshot(lifecycle: TableGraphLifecycle, graph: Option[TableCdcGraph]): TableCdcGraphRuntime = {
    require(lifecycle != null, "table CDC graph runtime requires a table lifecycle")
    val mode = graph match {
      case Some(g) => TableGraphMode.SnapshotWithTail(lifecycle, g)
      case None    => TableGraphMode.SnapshotOnly(lifecycle)
    }
    new TableCdcGraphRuntime(new TableGraphController(mode))
  }

  def fromGraph(graph: TableCdcGraph): TableCdcGraphRuntime = {
    require(graph != null, "table CDC graph runtime requires a graph")
    new TableCdcGraphRuntime(new TableGraphController(TableGraphMode.GraphOnly(graph)))
  }
}
