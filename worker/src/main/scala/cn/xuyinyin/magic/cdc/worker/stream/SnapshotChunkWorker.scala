package cn.xuyinyin.magic.cdc.worker.stream

import scala.util.control.NonFatal

import cn.xuyinyin.magic.cdc.model.CborSerializable
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapStepContinuation
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{ChunkRange, ChunkSealResult}

import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.AskPattern._
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, Scheduler}
import org.apache.pekko.cluster.Cluster
import org.apache.pekko.pattern.after
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.util.Timeout

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.{Failure, Success}

/**
 * Pekko-native cross-node distributed snapshot split worker and coordinator.
 *
 * Every `pekko-cdc-worker` pod registers a [[SnapshotChunkWorker]] instance with Pekko `Receptionist`.
 * When a table begins initialization on its sharded `TableActor`, disjoint primary-key `ChunkRange`
 * splits are fanned out across all live Worker pods under a bounded cluster-wide concurrency budget.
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

  def apply(
      executeLocal: (String, String, Long, Option[String], String, Int) => Future[(String, Int, Long)])
      : Behavior[Command] =
    Behaviors.setup { context =>
      context.system.receptionist ! Receptionist.Register(Key, context.self)
      val nodeAddress =
        try Cluster(context.system).selfMember.address.toString
        catch { case NonFatal(_) => context.system.address.toString }
      context.log.info("Registered distributed SnapshotChunkWorker on node={}", nodeAddress)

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

  /**
   * Discovers live `SnapshotChunkWorker` actors across the cluster and executes `ranges` with
   * bounded cluster-wide parallelism and per-chunk failover retry.
   */
  def executeAcrossCluster(
      system: ActorSystem[_],
      taskId: String,
      revision: Long,
      ranges: Vector[ChunkRange],
      pageRows: Int,
      clusterParallelism: Int,
      canceled: () => Boolean
    )(implicit @scala.annotation.unused ec: ExecutionContext): Option[(Vector[ChunkSealResult], Set[String])] = {
    implicit val scheduler: Scheduler = system.scheduler

    def discoverWorkers(): Vector[ActorRef[Command]] =
      try {
        val listing = Await.result(
          system.receptionist
            .ask[Receptionist.Listing](replyTo => Receptionist.Find(Key, replyTo))(Timeout(3.seconds), scheduler),
          3.seconds)
        listing.serviceInstances(Key).toVector
      } catch {
        case NonFatal(_) => Vector.empty
      }

    val initialWorkers = discoverWorkers()
    if (initialWorkers.isEmpty) None
    else {
      // Bound total cluster-wide snapshot concurrency so HPA scale-out never overwhelms small source/target DBs.
      val effectiveParallelism       = math.max(1, math.min(clusterParallelism, 32))
      val roundRobin                 = new AtomicInteger(0)
      val chunkTimeout               = Timeout(180.seconds)
      implicit val mat: Materializer = SystemMaterializer(system).materializer
      val actorEc: ExecutionContext  = system.executionContext

      def retryAfterDelay(range: ChunkRange, nextAttempt: Int): Future[(ChunkSealResult, String)] =
        after(1.second, system.classicSystem.scheduler) {
          val refreshed = discoverWorkers()
          executeRangeWithFailover(range, nextAttempt, if (refreshed.nonEmpty) refreshed else initialWorkers)
        }(actorEc)

      def executeRangeWithFailover(
          range: ChunkRange,
          attempt: Int,
          pool: Vector[ActorRef[Command]]): Future[(ChunkSealResult, String)] =
        if (canceled()) {
          Future.failed(new IllegalStateException("distributed chunk snapshot canceled"))
        } else {
          val activePool = if (pool.nonEmpty) pool else initialWorkers
          val worker     = activePool(Math.floorMod(roundRobin.getAndIncrement(), activePool.size))
          val windowId   = BootstrapStepContinuation.windowId(taskId, revision, range.index, 0)

          worker
            .ask[Reply](replyTo =>
              ExecuteChunk(taskId, windowId, range.index, range.lower, range.upper, pageRows, replyTo))(
              chunkTimeout,
              scheduler)
            .flatMap {
              case ChunkSucceeded(_, wId, digest, rows, addr, elapsedMs) =>
                Future.successful(ChunkSealResult(range, wId, digest, rows, elapsedMs) -> addr)
              case ChunkFailed(_, wId, err) =>
                if (attempt < 3 && !canceled()) retryAfterDelay(range, attempt + 1)
                else {
                  Future.failed(new IllegalStateException(
                    s"distributed snapshot chunk failed window=$wId after ${attempt + 1} attempts: $err"))
                }
            }(actorEc)
            .recoverWith {
              case NonFatal(_) if attempt < 3 && !canceled() =>
                retryAfterDelay(range, attempt + 1)
            }(actorEc)
        }

      val completedFuture = Source(ranges)
        .mapAsync(effectiveParallelism)(range => executeRangeWithFailover(range, 0, initialWorkers))
        .runWith(Sink.seq)

      val completed = Await.result(completedFuture, Duration.Inf).toVector
      val sorted    = completed.map(_._1).sortBy(_.range.index)
      val nodes     = completed.map(_._2).toSet
      Some((sorted, nodes))
    }
  }
}
