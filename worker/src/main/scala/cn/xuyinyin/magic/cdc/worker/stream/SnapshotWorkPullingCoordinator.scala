package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.CborSerializable
import cn.xuyinyin.magic.cdc.worker.bootstrap.BootstrapStepContinuation
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{ChunkRange, ChunkSealResult}

import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior}
import org.apache.pekko.actor.typed.delivery.{ConsumerController, WorkPullingProducerController}
import org.apache.pekko.actor.typed.receptionist.ServiceKey
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import java.util.{Locale, UUID}
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success}

/**
 * Demand-driven pull-based distributed snapshot coordinator built on Pekko Typed
 * [[WorkPullingProducerController]] and [[ConsumerController]] (RFC-001 Track B-2).
 *
 * Advantages over static `Receptionist` round-robin `ask`:
 *   1. Fast Worker pods automatically pull more PK chunks while busy/slow pods never accumulate backlog.
 *   2. Newly scaled-out HPA Worker pods register their `ConsumerController` and join in-flight snapshots immediately.
 *   3. On Worker `SIGKILL`, Pekko DeathWatch automatically redelivers unconfirmed chunks to surviving pods.
 *   4. Transient `MySQL 1412 (ER_TABLE_DEF_CHANGED)` errors retry locally on fresh short snapshots without
 *      blacklisting healthy workers.
 */
object SnapshotWorkPullingCoordinator {

  final case class ChunkWork(
      taskId: String,
      windowId: String,
      rangeIndex: Long,
      lower: Option[String],
      upper: String,
      pageRows: Int,
      resultSink: ActorRef[ChunkReport])
      extends CborSerializable

  sealed trait ChunkReport extends CborSerializable
  final case class ChunkCompleted(rangeIndex: Long, digest: String, rows: Int, elapsedMs: Long, workerId: String)
      extends ChunkReport
  final case class ChunkPermFailed(rangeIndex: Long, error: String) extends ChunkReport

  final case class RunResult(completed: Vector[ChunkCompleted], failed: Vector[ChunkPermFailed])

  def serviceKey(poolName: String = "default"): ServiceKey[ConsumerController.Command[ChunkWork]] =
    ServiceKey[ConsumerController.Command[ChunkWork]](s"pekko-cdc-snapshot-pull-$poolName")

  def isTransientSchemaRetry(error: Throwable): Boolean = {
    val msg = Option(error.getMessage).getOrElse("").toLowerCase(Locale.ROOT)
    msg.contains("1412") || msg.contains("table definition has changed")
  }

  /**
   * Worker-side pull consumer registering with Pekko `Receptionist` via `ConsumerController`.
   * Executes one chunk per demand pull (or up to local pool parallelism) and confirms only after completion.
   */
  def consumerBehavior(
      workerId: String,
      key: ServiceKey[ConsumerController.Command[ChunkWork]],
      executeChunk: ChunkWork => Future[(String, Int, Long)],
      blockingEc: ExecutionContext,
      maxLocal1412Retries: Int = 3,
      flowControlWindow: Int = 4): Behavior[ConsumerController.Delivery[ChunkWork]] =
    Behaviors.setup { ctx =>
      require(flowControlWindow >= 4, "flowControlWindow must be >= 4 for Pekko ConsumerController half-window refill")
      val log      = ctx.log
      val settings = ConsumerController.Settings(ctx.system).withFlowControlWindow(flowControlWindow)
      val controller = ctx.spawn(ConsumerController(key, settings), s"snapshot-consumer-ctrl-$workerId")
      controller ! ConsumerController.Start(ctx.self)

      def runWith1412Retry(work: ChunkWork, attempt: Int): Future[(String, Int, Long)] =
        executeChunk(work).recoverWith {
          case err if attempt < maxLocal1412Retries && isTransientSchemaRetry(err) =>
            log.info(
              "SnapshotWorkPulling worker={} retrying chunk={} after MySQL 1412 (attempt {}/{})",
              workerId,
              work.rangeIndex,
              attempt + 1,
              maxLocal1412Retries)
            runWith1412Retry(work, attempt + 1)
        }(blockingEc)

      Behaviors.receiveMessage { delivery =>
        val work = delivery.message
        runWith1412Retry(work, 0).onComplete {
          case Success((digest, rows, elapsedMs)) =>
            work.resultSink ! ChunkCompleted(work.rangeIndex, digest, rows, elapsedMs, workerId)
            delivery.confirmTo ! ConsumerController.Confirmed
          case Failure(err) =>
            work.resultSink ! ChunkPermFailed(work.rangeIndex, Option(err.getMessage).getOrElse(err.toString))
            delivery.confirmTo ! ConsumerController.Confirmed
        }(blockingEc)
        Behaviors.same
      }
    }

  sealed trait ProducerCommand
  private final case class WrappedRequestNext(next: WorkPullingProducerController.RequestNext[ChunkWork])
      extends ProducerCommand
  private final case class WrappedReport(report: ChunkReport) extends ProducerCommand

  /**
   * Short-lived coordinator actor that feeds `ranges` into `WorkPullingProducerController` while enforcing
   * a cluster-wide `maxGlobalInFlight` cap so HPA scale-out never overwhelms the target MySQL instance.
   */
  def producerBehavior(
      producerId: String,
      key: ServiceKey[ConsumerController.Command[ChunkWork]],
      ranges: Vector[(String, String, Long, Option[String], String, Int)],
      maxGlobalInFlight: Int,
      replyTo: ActorRef[RunResult]): Behavior[ProducerCommand] =
    Behaviors.setup { ctx =>
      require(maxGlobalInFlight >= 1, "maxGlobalInFlight must be >= 1")
      if (ranges.isEmpty) {
        replyTo ! RunResult(Vector.empty, Vector.empty)
        Behaviors.stopped
      } else {
        val controller = ctx.spawn(
          WorkPullingProducerController[ChunkWork](producerId, key, durableQueueBehavior = None),
          s"snapshot-pull-ctrl-$producerId"
        )
        val requestAdapter = ctx.messageAdapter[WorkPullingProducerController.RequestNext[ChunkWork]](WrappedRequestNext)
        val reportAdapter  = ctx.messageAdapter[ChunkReport](WrappedReport)
        controller ! WorkPullingProducerController.Start(requestAdapter)

        val pending   = mutable.Queue.from(ranges)
        val inFlight  = mutable.Set.empty[Long]
        val completed = mutable.Map.empty[Long, ChunkCompleted]
        val failed    = mutable.Map.empty[Long, ChunkPermFailed]
        var waitingDemand = Option.empty[WorkPullingProducerController.RequestNext[ChunkWork]]

        def tryDispatch(): Unit = {
          waitingDemand.foreach { demand =>
            if (pending.nonEmpty && inFlight.size < maxGlobalInFlight) {
              val (taskId, windowId, idx, lower, upper, pageRows) = pending.dequeue()
              inFlight += idx
              waitingDemand = None
              demand.sendNextTo ! ChunkWork(taskId, windowId, idx, lower, upper, pageRows, reportAdapter)
            }
          }
        }

        Behaviors.receiveMessage {
          case WrappedRequestNext(next) =>
            waitingDemand = Some(next)
            tryDispatch()
            Behaviors.same

          case WrappedReport(rep) =>
            rep match {
              case c: ChunkCompleted =>
                inFlight -= c.rangeIndex
                completed.put(c.rangeIndex, c)
              case f: ChunkPermFailed =>
                inFlight -= f.rangeIndex
                if (!completed.contains(f.rangeIndex)) failed.put(f.rangeIndex, f)
            }
            if (completed.size + failed.size >= ranges.size) {
              replyTo ! RunResult(
                completed = completed.values.toVector.sortBy(_.rangeIndex),
                failed = failed.values.toVector.sortBy(_.rangeIndex)
              )
              Behaviors.stopped
            } else {
              tryDispatch()
              Behaviors.same
            }
        }
      }
    }

  /**
   * Executes a table's snapshot `ranges` across cluster Worker pods via Pekko Typed
   * `WorkPullingProducerController` + `ConsumerController` (RFC-001 Track B-2, P1-3).
   */
  def executeRangesAsync(
      system: ActorSystem[_],
      key: ServiceKey[ConsumerController.Command[ChunkWork]],
      taskId: String,
      revision: Long,
      ranges: Vector[ChunkRange],
      pageRows: Int,
      maxGlobalInFlight: Int): Future[(Vector[ChunkSealResult], Set[String])] = {
    if (ranges.isEmpty) {
      Future.successful((Vector.empty, Set.empty))
    } else {
      val promise  = Promise[RunResult]()
      val rangeMap = ranges.iterator.map(r => r.index -> r).toMap
      val windowMap =
        ranges.iterator.map(r => r.index -> BootstrapStepContinuation.windowId(taskId, revision, r.index, 0)).toMap
      val wpRanges = ranges.map { r =>
        (taskId, windowMap(r.index), r.index, r.lower, r.upper, pageRows)
      }
      val runId = s"wp-${taskId.take(12)}-$revision-${UUID.randomUUID().toString.take(8)}"
      val collector = system.systemActorOf(
        Behaviors.receiveMessage[RunResult] { res =>
          promise.trySuccess(res)
          Behaviors.stopped
        },
        s"snapshot-wp-collector-$runId"
      )
      system.systemActorOf(
        producerBehavior(
          producerId = runId,
          key = key,
          ranges = wpRanges,
          maxGlobalInFlight = math.max(1, maxGlobalInFlight),
          replyTo = collector
        ),
        s"snapshot-wp-producer-$runId"
      )
      promise.future.flatMap { res =>
        if (res.failed.nonEmpty) {
          val f = res.failed.head
          Future.failed(
            new IllegalStateException(
              s"work-pulling snapshot chunk failed range=${f.rangeIndex} (${res.failed.size}/${ranges.size} failed): ${f.error}")
          )
        } else {
          val sealedResults = res.completed.map { c =>
            ChunkSealResult(rangeMap(c.rangeIndex), windowMap(c.rangeIndex), c.digest, c.rows, c.elapsedMs)
          }
          val workers = res.completed.map(_.workerId).toSet
          Future.successful((sealedResults, workers))
        }
      }(system.executionContext)
    }
  }
}
