package cn.xuyinyin.magic.cdc.stream

import cn.xuyinyin.magic.cdc.bootstrap.{ChunkRange, ChunkSealResult}
import cn.xuyinyin.magic.cdc.model.CborSerializable
import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.cluster.Cluster
import org.apache.pekko.util.Timeout

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.{Failure, Success}

/**
 * Phase 4 Architecture Optimization: Pekko-native cross-Worker distributed snapshot split execution.
 *
 * Every Worker Pod registers a `SnapshotChunkWorker` with Pekko `Receptionist`. When a large table
 * starts initialization on one `TableActor`, its `ChunkRange` splits are pulled/dispatched across
 * ALL active Worker Pods in the Pekko Cluster simultaneously instead of running on a single pod.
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
      val address =
        try Cluster(context.system).selfMember.address.toString
        catch { case _: Throwable => context.system.address.toString }
      context.log.info("Registered distributed SnapshotChunkWorker on node={}", address)

      Behaviors.receiveMessage { case ExecuteChunk(taskId, windowId, rangeIndex, lower, upper, pageRows, replyTo) =>
        implicit val ec: ExecutionContext = context.executionContext
        executeLocal(taskId, windowId, rangeIndex, lower, upper, pageRows).onComplete {
          case Success((digest, rows, elapsedMs)) =>
            replyTo ! ChunkSucceeded(rangeIndex, windowId, digest, rows, address, elapsedMs)
          case Failure(err) =>
            replyTo ! ChunkFailed(rangeIndex, windowId, Option(err.getMessage).getOrElse(err.toString))
        }
        Behaviors.same
      }
    }

  /**
   * Discovers all currently registered `SnapshotChunkWorker` actors across the Pekko Cluster
   * and executes `ranges` across them with bounded cluster-wide parallelism.
   * Returns `(ChunkSealResult, workerAddress)` for each range, or `None` if fewer than 1 worker is registered.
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
    import org.apache.pekko.actor.typed.scaladsl.AskPattern._
    val scheduler: org.apache.pekko.actor.typed.Scheduler = system.scheduler

    val listingOpt =
      try {
        val listing = Await.result(
          system.receptionist
            .ask[Receptionist.Listing](replyTo => Receptionist.Find(Key, replyTo))(Timeout(3.seconds), scheduler),
          3.seconds)
        val instances = listing.serviceInstances(Key).toVector
        if (instances.nonEmpty) Some(instances) else None
      } catch {
        case _: Throwable => None
      }

    listingOpt.map { workers =>
      // Treat `clusterParallelism` (`snapshot-parallelism`) as the bounded cluster-wide concurrency budget
      // distributed evenly across all discovered Worker Pods so HPA scale-out never OOMs a small target DB.
      val effectiveParallelism = math.max(1, math.min(clusterParallelism, 32))
      val rr                   = new AtomicInteger(0)
      val chunkTimeout         = Timeout(180.seconds)
      implicit val mat: org.apache.pekko.stream.Materializer =
        org.apache.pekko.stream.SystemMaterializer(system).materializer

      def discoverLiveWorkers(): Vector[ActorRef[Command]] =
        try {
          val l = Await.result(
            system.receptionist
              .ask[Receptionist.Listing](replyTo => Receptionist.Find(Key, replyTo))(Timeout(3.seconds), scheduler),
            3.seconds)
          val inst = l.serviceInstances(Key).toVector
          if (inst.nonEmpty) inst else workers
        } catch {
          case _: Throwable => workers
        }

      def executeRangeWithFailover(
          range: ChunkRange,
          attempt: Int,
          pool: Vector[ActorRef[Command]]): Future[(ChunkSealResult, String)] = {
        if (canceled()) Future.failed(new IllegalStateException("distributed chunk snapshot canceled"))
        else {
          val activePool = if (pool.nonEmpty) pool else workers
          val worker     = activePool(Math.floorMod(rr.getAndIncrement(), activePool.size))
          val windowId =
            cn.xuyinyin.magic.cdc.bootstrap.BootstrapStepContinuation.windowId(taskId, revision, range.index, 0)
          worker
            .ask[Reply](replyTo =>
              ExecuteChunk(taskId, windowId, range.index, range.lower, range.upper, pageRows, replyTo))(
              chunkTimeout,
              scheduler)
            .flatMap {
              case ChunkSucceeded(_, wId, digest, rows, addr, elapsedMs) =>
                Future.successful(ChunkSealResult(range, wId, digest, rows, elapsedMs) -> addr)
              case ChunkFailed(_, wId, err) =>
                if (attempt < 3 && !canceled()) {
                  org.apache.pekko.pattern.after(1.second, system.classicSystem.scheduler) {
                    executeRangeWithFailover(range, attempt + 1, discoverLiveWorkers())
                  }(system.executionContext)
                } else {
                  Future.failed(new IllegalStateException(
                    s"distributed snapshot chunk failed window=$wId after ${attempt + 1} attempts: $err"))
                }
            }(system.executionContext)
            .recoverWith {
              case err: Throwable if attempt < 3 && !canceled() =>
                org.apache.pekko.pattern.after(1.second, system.classicSystem.scheduler) {
                  executeRangeWithFailover(range, attempt + 1, discoverLiveWorkers())
                }(system.executionContext)
            }(system.executionContext)
        }
      }

      // Pure non-blocking Pekko Streams fan-out (`mapAsync`) across all discovered Worker Pods with per-chunk failover retry
      // and no artificial 10-minute whole-table wall-clock cap (supports 100M+ row multi-hour tables).
      val completedFuture = org.apache.pekko.stream.scaladsl
        .Source(ranges)
        .mapAsync(effectiveParallelism)(range => executeRangeWithFailover(range, 0, workers))
        .runWith(org.apache.pekko.stream.scaladsl.Sink.seq)

      val completed = Await.result(completedFuture, Duration.Inf).toVector
      val sorted    = completed.map(_._1).sortBy(_.range.index)
      val nodes     = completed.map(_._2).toSet
      (sorted, nodes)
    }
  }
}
