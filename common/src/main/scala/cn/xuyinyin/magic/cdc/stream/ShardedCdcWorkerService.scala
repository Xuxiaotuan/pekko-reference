package cn.xuyinyin.magic.cdc.stream

import cn.xuyinyin.magic.cdc.platform._
import cn.xuyinyin.magic.cdc.stream.{TableActor, TableCdcSharding}
import com.typesafe.scalalogging.Logger
import org.apache.pekko.Done
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorSystem, Behavior}
import org.apache.pekko.cluster.typed.{ClusterSingleton, SingletonActor}
import org.apache.pekko.util.Timeout

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.control.NonFatal

/**
 * Pure Pekko Cluster Sharding Worker service.
 *
 * Replaces the single-owner polling CdcPlatformRuntime in cluster deployments:
 *   - Every Worker pod is an equal, active Cluster Sharding host (zero idle standby pods).
 *   - Each active table runs as a sharded TableActor entity distributed across all Workers.
 *   - A lightweight ClusterSingleton reconciles RUNNING tasks from CdcTaskStore and routes
 *     TableActor.Start directly through TableCdcSharding.entityRef(system, taskId).
 *   - Idle tables automatically Passivate via ClusterSharding.Passivate after 30 minutes.
 */
final class ShardedCdcWorkerService(
    system: ActorSystem[_],
    val store: CdcTaskStore,
    kernel: CdcBootstrapKernel,
    settings: CdcPlatformSettings)
    extends CdcTaskService {

  private val logger                              = Logger(getClass)
  private implicit val ec: ExecutionContext       = system.executionContext
  private implicit val askTimeout: Timeout        = Timeout(15.seconds)
  private val activeLocalEntities                 = new AtomicInteger(0)
  @volatile private var stopping                  = false

  // Initialize shared-log capture readers (captureEnabled = false on worker role)
  store.initialize()
  kernel.start()

  // Phase 4: Register a distributed SnapshotChunkWorker on every Worker Pod via Pekko Receptionist
  // so large single-table snapshots split work across ALL active Worker Pods in the cluster.
  system.systemActorOf(
    SnapshotChunkWorker { (taskId, windowId, _, lower, upper, pageRows) =>
      val record = store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      kernel.executeSnapshotChunk(record.definition, taskId, windowId, lower, upper, pageRows)
    },
    "pekko-cdc-snapshot-chunk-worker")

  // Initialize Pekko Cluster Sharding region for TableActor entities on role "worker"
  TableCdcSharding.init(
    system = system,
    graphForTable = { taskId =>
      val record = store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      activeLocalEntities.incrementAndGet()
      logger.info(
        "Sharded TableActor activating on this Worker node taskId={} table={} target={}",
        taskId,
        record.definition.table,
        record.definition.targetTable)
      kernel.tableGraphFor(record.definition, taskId)
    },
    idlePassivateAfter = Some(30.minutes),
    snapshotForTable = { taskId =>
      Some(() => {
        val record = store.getRecord(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
        kernel.runBootstrapUntilStreaming(
          record.definition,
          taskId,
          onPhase = (phase, failure) => {
            val health = if (phase == "STREAMING") "HEALTHY" else if (phase == "PAUSED") "PAUSED" else "VERIFYING"
            store.updatePhase(taskId, phase, health, failure, System.currentTimeMillis())
          })
      })
    },
    role = Some("worker"))

  // ClusterSingleton reconciler: routes RUNNING non-PAUSED tasks into Cluster Sharding
  private val activatorBehavior: Behavior[String] = Behaviors.setup { ctx =>
    Behaviors.withTimers { timers =>
      def reconcile(): Unit = {
        try {
          var after: Option[String] = None
          var routed                = 0
          var done                  = false
          while (!done && !stopping) {
            val page = store.listAfter(after, 100)
            page.items
              .filter(t =>
                t.desiredState == "RUNNING" &&
                  t.phase != "PAUSED" &&
                  t.phase != "CANCELED" &&
                  (t.phase != "QUEUED" || t.captureReadiness == "CAPTURE_READY"))
              .foreach { task =>
                val ref = TableCdcSharding.entityRef(system, task.taskId)
                val cmd: org.apache.pekko.actor.typed.ActorRef[TableActor.Reply] => TableActor.Command =
                  if (task.phase == "STREAMING") replyTo => TableActor.StartRecovered(replyTo)
                  else replyTo => TableActor.Start(replyTo)
                ref.ask[TableActor.Reply](cmd).onComplete { res =>
                  logger.info("Sharded TableActor reconcile taskId={} table={} phase={} result={}", task.taskId.take(12), task.table, task.phase, res)
                }
                routed += 1
              }
            after = page.nextAfter
            if (after.isEmpty) done = true
          }
          ctx.log.info("ShardedTaskActivator reconciled active RUNNING tasks routed={} across Pekko Cluster Sharding", routed)
        } catch {
          case NonFatal(e) =>
            ctx.log.warn("ShardedTaskActivator reconcile failed (will retry in 30s): {}", e.getMessage)
        }
      }

      timers.startSingleTimer("initial-reconcile", "reconcile", 12.seconds)
      timers.startTimerAtFixedRate("periodic-reconcile", "reconcile", 30.seconds)

      Behaviors.receiveMessage {
        case "reconcile" =>
          reconcile()
          Behaviors.same
        case _ =>
          Behaviors.same
      }
    }
  }

  ClusterSingleton(system).init(
    SingletonActor(activatorBehavior, "pekko-cdc-sharded-activator")
      .withSettings(org.apache.pekko.cluster.typed.ClusterSingletonSettings(system).withRole("worker")))

  logger.info("ShardedCdcWorkerService started (mode=cluster-sharding, role=worker, passivate=30m)")

  override def status: CdcPlatformStatus =
    CdcPlatformStatus(
      enabled = true,
      ownerState = if (stopping) "STOPPING" else "ACTIVE",
      reason = None,
      activeSteps = activeLocalEntities.get(),
      maxActiveSteps = settings.limits.snapshotSteps + settings.limits.tailSteps)

  override def captures(): Future[Vector[CdcCaptureView]] =
    Future.successful(kernel.captures)

  override def submit(request: CdcTaskRequest): Future[CdcTaskAcceptance] = Future {
    val acceptance = store.submit(request, System.currentTimeMillis())
    val taskId     = acceptance.task.taskId
    def dispatchWhenCaptureReady(attempt: Int): Unit =
      if (!stopping) {
        store.get(taskId) match {
          case Some(view) if view.desiredState == "RUNNING" && view.phase != "CANCELED" && view.phase != "PAUSED" =>
            if (view.phase != "QUEUED" || view.captureReadiness == "CAPTURE_READY") {
              val ref = TableCdcSharding.entityRef(system, taskId)
              ref.ask[TableActor.Reply](replyTo => TableActor.Start(replyTo)).foreach { reply =>
                logger.info("Submitted task routed to sharded TableActor taskId={} reply={}", taskId, reply)
              }
            } else if (attempt < 60) {
              system.scheduler.scheduleOnce(1.second, () => dispatchWhenCaptureReady(attempt + 1))(ec)
            }
          case _ => ()
        }
      }
    dispatchWhenCaptureReady(0)
    acceptance
  }

  override def get(taskId: String): Future[Option[CdcTaskView]] =
    Future(store.get(taskId))

  override def listAfter(after: Option[String], limit: Int): Future[CdcTaskPage] =
    Future(store.listAfter(after, limit))

  override def cancel(taskId: String): Future[CdcTaskView] = Future {
    val view = store.cancel(taskId, System.currentTimeMillis())
    val ref  = TableCdcSharding.entityRef(system, taskId)
    ref.ask[TableActor.Reply](replyTo => TableActor.Stop(replyTo)).foreach { reply =>
      logger.info("Cancel routed to sharded TableActor taskId={} reply={}", taskId, reply)
    }
    view
  }

  def stop(): Future[Done] = Future {
    stopping = true
    kernel.requestStop()
    kernel.closeAndVerify()
    Done
  }
}
