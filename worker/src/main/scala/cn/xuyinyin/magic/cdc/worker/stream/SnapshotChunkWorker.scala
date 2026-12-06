package cn.xuyinyin.magic.cdc.worker.stream

import scala.util.control.NonFatal

import cn.xuyinyin.magic.cdc.cluster.ddata.CdcSnapshotSlotCounter
import cn.xuyinyin.magic.cdc.model.CborSerializable
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapStepContinuation
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{ChunkRange, ChunkSealResult}

import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.AskPattern._
import org.apache.pekko.actor.typed.scaladsl.{Behaviors, Routers}
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, Scheduler, SupervisorStrategy}
import org.apache.pekko.cluster.Cluster
import org.apache.pekko.pattern.after
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.util.Timeout

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.{Failure, Success}

/**
 * Pekko-native cross-node distributed snapshot split worker pool and declarative cluster group router.
 *
 * Modeled directly after `Prism-Pekko`'s `PumpGuardian` + `Routers.group`:
 *   - Every `pekko-cdc-worker` pod spawns a supervised `Routers.pool` of [[SnapshotChunkWorker]] routees
 *     registered under [[SnapshotChunkWorker.Key]] with Pekko `Receptionist`.
 *   - [[WorkerGuardian]] spawns a declarative `Routers.group(Key).withRoundRobinRouting(true)` router
 *     that automatically tracks cluster membership and routes `ExecuteChunk` messages across live pods
 *     without manual `Receptionist.Find` polling or Java round-robin counters.
 *   - Cluster-wide in-flight chunk concurrency is tracked in [[CdcSnapshotSlotCounter]] (`PNCounter` CRDT).
 */
object SnapshotChunkWorker {

  val Key: ServiceKey[Command] = ServiceKey[Command]("pekko-cdc-snapshot-chunk-worker")

  sealed trait Command extends CborSerializable

  final case class ExecuteChunk(
      taskId: String,
      windowId: String,
      rangeIndex: Long,
      lower: Option[String],
      upper: String,
      pageRows: Int,
      replyTo: ActorRef[Reply])
      extends Command

  sealed trait Reply extends CborSerializable

  final case class ChunkSucceeded(
      rangeIndex: Long,
      windowId: String,
      manifestDigest: String,
      rowCount: Int,
      workerAddress: String,
      elapsedMillis: Long)
      extends Reply

  final case class ChunkFailed(rangeIndex: Long, windowId: String, error: String) extends Reply

  private def singleWorkerBehavior(
      executeLocal: (String, String, Long, Option[String], String, Int) => Future[(String, Int, Long)])
      : Behavior[Command] =
    Behaviors
      .supervise[Command] {
        Behaviors.setup { context =>
          val nodeAddress =
            try Cluster(context.system).selfMember.address.toString
            catch { case NonFatal(_) => context.system.address.toString }

          Behaviors.receiveMessage { case ExecuteChunk(taskId, windowId, rangeIndex, lower, upper, pageRows, replyTo) =>
            implicit val ec: ExecutionContext = context.executionContext
            executeLocal(taskId, windowId, rangeIndex, lower, upper, pageRows).onComplete {
              case Success((digest, rows, elapsedMs)) =>
                replyTo ! ChunkSucceeded(rangeIndex, windowId, digest, rows, nodeAddress, elapsedMs)
              case Failure(err) =>
                replyTo ! ChunkFailed(rangeIndex, windowId, Option(err.getMessage).getOrElse(err.toString))
            }
            Behaviors.same
          }
        }
      }
      .onFailure(SupervisorStrategy.restart)

  /** Supervised `Routers.pool` registered with `Receptionist` on each Worker node. */
  def poolBehavior(
      poolSize: Int,
      executeLocal: (String, String, Long, Option[String], String, Int) => Future[(String, Int, Long)])
      : Behavior[Command] =
    Behaviors
      .supervise[Command] {
        Behaviors.setup { context =>
          val safePool = math.max(1, math.min(poolSize, 16))
          val pool = context.spawn(
            Routers.pool(safePool)(singleWorkerBehavior(executeLocal)).withRoundRobinRouting(),
            "chunk-worker-pool"
          )
          // Register `context.self` (standard ActorRef) rather than the synthetic PoolRouter ref,
          // matching Prism-Pekko's `PumpGuardian` pattern for reliable ClusterReceptionist gossip.
          context.system.receptionist ! Receptionist.Register(Key, context.self)
          val nodeAddress =
            try Cluster(context.system).selfMember.address.toString
            catch { case NonFatal(_) => context.system.address.toString }
          context.log.info(
            "Registered SnapshotChunkWorker pool (size={}) with Receptionist on node={}",
            Int.box(safePool),
            nodeAddress)
          Behaviors.receiveMessage { cmd =>
            pool ! cmd
            Behaviors.same
          }
        }
      }
      .onFailure(SupervisorStrategy.restart)

  def apply(
      executeLocal: (String, String, Long, Option[String], String, Int) => Future[(String, Int, Long)])
      : Behavior[Command] =
    poolBehavior(poolSize = 4, executeLocal = executeLocal)

  /** Declarative cluster-wide `Routers.group` automatically balanced across all registered Worker pools. */
  def groupRouterBehavior(): Behavior[Command] =
    Routers.group(Key).withRoundRobinRouting(preferLocalRoutees = false)

  /**
   * Pure non-blocking scatter-gather over the declarative `Routers.group` actor reference,
   * tracking cluster-wide in-flight chunks via `CdcSnapshotSlotCounter` (`PNCounter` CRDT).
   */
  def executeViaGroupRouterAsync(
      system: ActorSystem[_],
      groupRouter: ActorRef[Command],
      slotCounterOpt: Option[ActorRef[CdcSnapshotSlotCounter.Command]],
      taskId: String,
      revision: Long,
      ranges: Vector[ChunkRange],
      pageRows: Int,
      clusterParallelism: Int,
      canceled: () => Boolean): Future[(Vector[ChunkSealResult], Set[String])] = {
    implicit val scheduler: Scheduler = system.scheduler
    implicit val mat: Materializer    = SystemMaterializer(system).materializer
    val actorEc: ExecutionContext     = system.executionContext
    val effectiveParallelism          = math.max(1, math.min(clusterParallelism, 32))
    val chunkTimeout                  = Timeout(180.seconds)

    def awaitRouteesReady(attemptsLeft: Int): Future[Unit] =
      system.receptionist
        .ask[Receptionist.Listing](replyTo => Receptionist.Find(Key, replyTo))(Timeout(2.seconds), scheduler)
        .flatMap { listing =>
          if (listing.serviceInstances(Key).nonEmpty) Future.successful(())
          else if (attemptsLeft > 0 && !canceled())
            after(100.millis, system.classicSystem.scheduler)(awaitRouteesReady(attemptsLeft - 1))(actorEc)
          else Future.failed(new IllegalStateException("no SnapshotChunkWorker routees registered in cluster"))
        }(actorEc)

    def executeRangeWithRetry(range: ChunkRange, attempt: Int): Future[(ChunkSealResult, String)] =
      if (canceled()) {
        Future.failed(new IllegalStateException("distributed chunk snapshot canceled"))
      } else {
        val windowId = BootstrapStepContinuation.windowId(taskId, revision, range.index, 0)
        slotCounterOpt.foreach(_ ! CdcSnapshotSlotCounter.Increment(1))
        val askFut = groupRouter
          .ask[Reply](replyTo =>
            ExecuteChunk(taskId, windowId, range.index, range.lower, range.upper, pageRows, replyTo))(
            chunkTimeout,
            scheduler)
        askFut.onComplete(_ => slotCounterOpt.foreach(_ ! CdcSnapshotSlotCounter.Decrement(1)))(actorEc)

        askFut
          .flatMap {
            case ChunkSucceeded(_, wId, digest, rows, addr, elapsedMs) =>
              Future.successful(ChunkSealResult(range, wId, digest, rows, elapsedMs) -> addr)
            case ChunkFailed(_, wId, err) =>
              if (attempt < 3 && !canceled()) {
                after(1.second, system.classicSystem.scheduler)(executeRangeWithRetry(range, attempt + 1))(actorEc)
              } else {
                Future.failed(new IllegalStateException(
                  s"distributed snapshot chunk failed window=$wId after ${attempt + 1} attempts: $err"))
              }
          }(actorEc)
          .recoverWith {
            case NonFatal(_) if attempt < 3 && !canceled() =>
              after(1.second, system.classicSystem.scheduler)(executeRangeWithRetry(range, attempt + 1))(actorEc)
          }(actorEc)
      }

    awaitRouteesReady(20).flatMap { _ =>
      Source(ranges)
        .mapAsync(effectiveParallelism)(range => executeRangeWithRetry(range, 0))
        .runWith(Sink.seq)
        .map { completed =>
          val vec = completed.toVector
          (vec.map(_._1).sortBy(_.range.index), vec.map(_._2).toSet)
        }(actorEc)
    }(actorEc)
  }

  /**
   * Executes `ranges` across the cluster's declarative `Routers.group` router (when provided by
   * [[cn.xuyinyin.magic.cdc.worker.cluster.WorkerGuardian]]) with bounded parallelism and failover retry.
   */
  def executeAcrossCluster(
      system: ActorSystem[_],
      taskId: String,
      revision: Long,
      ranges: Vector[ChunkRange],
      pageRows: Int,
      clusterParallelism: Int,
      canceled: () => Boolean,
      groupRouterOpt: Option[ActorRef[Command]] = None,
      slotCounterOpt: Option[ActorRef[CdcSnapshotSlotCounter.Command]] = None
    )(implicit @scala.annotation.unused ec: ExecutionContext): Option[(Vector[ChunkSealResult], Set[String])] =
    groupRouterOpt match {
      case Some(router) =>
        try {
          Some(
            Await.result(
              executeViaGroupRouterAsync(
                system = system,
                groupRouter = router,
                slotCounterOpt = slotCounterOpt,
                taskId = taskId,
                revision = revision,
                ranges = ranges,
                pageRows = pageRows,
                clusterParallelism = clusterParallelism,
                canceled = canceled
              ),
              Duration.Inf
            )
          )
        } catch {
          case NonFatal(_) if !canceled() => None
        }
      case None => None
    }
}
