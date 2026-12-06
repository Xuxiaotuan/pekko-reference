package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.journal.BootstrapProgress
import cn.xuyinyin.magic.cdc.worker.bootstrap.{BootstrapStepResult, TableGraphLifecycle}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

/** Explicit execution mode replacing the dual-Option (lifecycle, graph) representation. */
sealed private trait TableGraphMode
private object TableGraphMode {
  final case class SnapshotOnly(lifecycle: TableGraphLifecycle) extends TableGraphMode

  final case class SnapshotWithTail(lifecycle: TableGraphLifecycle, graph: TableCdcGraph) extends TableGraphMode

  final case class GraphOnly(graph: TableCdcGraph) extends TableGraphMode
}

/** Owns the lifecycle decision and the optional materialized stream. */
final private class TableGraphController(mode: TableGraphMode) {

  private val materialized = new AtomicReference[Option[TableGraphMaterialized]](None)

  private def requireLifecycle: TableGraphLifecycle = mode match {
    case TableGraphMode.SnapshotOnly(lifecycle)        => lifecycle
    case TableGraphMode.SnapshotWithTail(lifecycle, _) => lifecycle
    case TableGraphMode.GraphOnly(_) => throw new IllegalStateException("table graph lifecycle is unavailable")
  }

  private def requireGraph: TableCdcGraph = mode match {
    case TableGraphMode.SnapshotWithTail(_, graph) => graph
    case TableGraphMode.GraphOnly(graph)           => graph
    case TableGraphMode.SnapshotOnly(_) =>
      throw new IllegalStateException("materialized table graph is unavailable for bootstrap runtime")
  }

  def tailGraph: Option[TableCdcGraph] = mode match {
    case TableGraphMode.SnapshotWithTail(_, graph) => Some(graph)
    case TableGraphMode.GraphOnly(graph)           => Some(graph)
    case TableGraphMode.SnapshotOnly(_)            => None
  }

  def state: BootstrapProgress = mode match {
    case TableGraphMode.SnapshotOnly(lifecycle)        => lifecycle.state
    case TableGraphMode.SnapshotWithTail(lifecycle, _) => lifecycle.state
    case TableGraphMode.GraphOnly(_) => throw new IllegalStateException("table graph state is unavailable")
  }

  def step(stop: () => Boolean, continuation: Option[BootstrapProgress]): BootstrapStepResult = {
    implicit val graphEc: ExecutionContext = ExecutionContext.parasitic
    mode match {
      case TableGraphMode.SnapshotWithTail(lifecycle, graph) if lifecycle.state.phase == "STREAMING" =>
        runStreamingStep(lifecycle, graph, stop)
      case TableGraphMode.SnapshotWithTail(lifecycle, _) =>
        if (stop()) stopMaterialized()
        lifecycle.step(stop, continuation)
      case TableGraphMode.SnapshotOnly(lifecycle) =>
        if (stop()) stopMaterialized()
        lifecycle.step(stop, continuation)
      case TableGraphMode.GraphOnly(_) =>
        throw new IllegalStateException("table graph lifecycle is unavailable")
    }
  }

  def stepAsync(
      stop: () => Boolean,
      continuation: Option[BootstrapProgress]
    )(implicit ec: ExecutionContext): Future[BootstrapStepResult] = mode match {
    case TableGraphMode.SnapshotWithTail(lifecycle, graph) =>
      Future(scala.concurrent.blocking(lifecycle.state.phase == "STREAMING"))(ec).flatMap {
        case true =>
          runStreamingStepAsync(lifecycle, graph, stop)(ec)
        case false =>
          val init = if (stop()) stopMaterializedAsync()(ec) else Future.unit
          init.flatMap(_ => lifecycle.stepAsync(stop, continuation)(ec))(ec)
      }(ec)
    case TableGraphMode.SnapshotOnly(lifecycle) =>
      val init = if (stop()) stopMaterializedAsync()(ec) else Future.unit
      init.flatMap(_ => lifecycle.stepAsync(stop, continuation)(ec))(ec)
    case TableGraphMode.GraphOnly(_) =>
      Future.failed(new IllegalStateException("table graph lifecycle is unavailable"))
  }

  def run(stop: () => Boolean): Unit = requireLifecycle.run(stop)

  def materializedActive: Boolean = materialized.get().nonEmpty

  def stopMaterializedAsync()(implicit ec: ExecutionContext): Future[Unit] =
    materialized.getAndSet(None) match {
      case Some(running) => running.stop().map(_ => ())(ec)
      case None          => Future.unit
    }

  def stopMaterialized(): Unit = materialized.getAndSet(None).foreach { running =>
    Await.result(running.stop(), 40.seconds)
  }

  def materialize(): TableGraphMaterialized = requireGraph.materialize()

  def materializeRecovered()(implicit ec: ExecutionContext): Future[TableGraphMaterialized] =
    requireGraph.materializeRecovered()

  private def runStreamingStepAsync(
      activeLifecycle: TableGraphLifecycle,
      graph: TableCdcGraph,
      stop: () => Boolean
    )(implicit ec: ExecutionContext): Future[BootstrapStepResult] = {
    val actionFut: Future[Unit] =
      if (stop()) stopMaterializedAsync()(ec)
      else if (materialized.get().exists(_.failure().nonEmpty)) {
        val failure = materialized.getAndSet(None).flatMap(_.failure()).get
        Future.failed(failure)
      } else if (materialized.get().isEmpty) {
        graph
          .materializeRecovered()(ec)
          .map { running =>
            require(materialized.compareAndSet(None, Some(running)), "table graph materialization raced")
          }(ec)
      } else Future.unit

    actionFut.map { _ =>
      BootstrapStepResult(
        scala.concurrent.blocking(activeLifecycle.state),
        didWork = false,
        releaseConfirmed = true,
        250,
        validationComplete = true)
    }(ec)
  }

  private def runStreamingStep(
      activeLifecycle: TableGraphLifecycle,
      graph: TableCdcGraph,
      stop: () => Boolean
    )(implicit ec: ExecutionContext): BootstrapStepResult = {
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
}

/** Stable public facade used by the platform and tests. */
final class TableCdcGraphRuntime private (controller: TableGraphController) {
  private[cdc] def tailGraph: Option[TableCdcGraph] = controller.tailGraph

  def state: BootstrapProgress = controller.state

  def step(stop: () => Boolean = () => false, continuation: Option[BootstrapProgress] = None): BootstrapStepResult =
    controller.step(stop, continuation)

  def stepAsync(
      stop: () => Boolean = () => false,
      continuation: Option[BootstrapProgress] = None
    )(implicit ec: ExecutionContext): Future[BootstrapStepResult] =
    controller.stepAsync(stop, continuation)

  def run(stop: () => Boolean = () => false): Unit = controller.run(stop)

  /** True while the streaming graph owns the live tail and Journal handoff. */
  def materializedActive: Boolean = controller.materializedActive

  /** Stop the tail graph before cancellation, GC sealing, or owner release. */
  def stopMaterialized(): Unit = controller.stopMaterialized()

  def materialize(): TableGraphMaterialized = controller.materialize()

  def materializeRecovered()(implicit ec: ExecutionContext): Future[TableGraphMaterialized] =
    controller.materializeRecovered()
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
