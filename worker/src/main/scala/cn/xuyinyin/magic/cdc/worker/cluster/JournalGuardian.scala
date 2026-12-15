package cn.xuyinyin.magic.cdc.worker.cluster

import cn.xuyinyin.magic.cdc.journal.BootstrapJournal
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, CdcFailure, ExecutionFailure}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, SupervisorStrategy}

import scala.collection.mutable
import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future, Promise}

/** Worker-local ownership only. The cluster still needs its table grant and execution fencing. */
object JournalGuardian {
  type Journal = ActorRef[BootstrapJournal.Command]
  sealed trait Command
  // Local messages. A timed-out caller must be able to reject a late delivery atomically.
  private final case class Acquire(id: String, result: Promise[Journal]) extends Command
  private final case class Exited(id: String, ref: Journal) extends Command

  private def busy(id: String): CdcExecutionException =
    new CdcExecutionException(
      ExecutionFailure.of(CdcFailure.AdmissionBusy, "journal-admission"),
      new IllegalStateException(s"journal ownership unavailable for $id"))

  def acquire(guardian: ActorRef[Command], id: String, timeout: FiniteDuration = 9.seconds)(
      implicit system: ActorSystem[_]): Future[Journal] = {
    val result = Promise[Journal]()
    val timer = system.scheduler.scheduleOnce(timeout, new Runnable {
      override def run(): Unit = { result.tryFailure(busy(id)); () }
    })(system.executionContext)
    result.future.onComplete(_ => timer.cancel())(ExecutionContext.parasitic)
    guardian ! Acquire(id, result)
    result.future
  }

  def release(ref: Journal): Future[Unit] = {
    import org.apache.pekko.actor.typed.scaladsl.adapter._
    org.apache.pekko.pattern.gracefulStop(ref.toClassic, 30.seconds, BootstrapJournal.Stop)
      .map(_ => ())(ExecutionContext.parasitic)
  }

  def apply(useDurableState: Boolean = false): Behavior[Command] =
    withJournal(id => if (useDurableState) BootstrapJournal.durableState(id) else BootstrapJournal(id))

  private[worker] def withJournal(create: String => Behavior[BootstrapJournal.Command]): Behavior[Command] =
    Behaviors.setup { ctx =>
      val active = mutable.Map.empty[String, Journal]
      val waiting = mutable.Map.empty[String, Promise[Journal]]

      def start(id: String, result: Promise[Journal]): Unit = if (!result.isCompleted) {
        val ref = ctx.spawnAnonymous(Behaviors.supervise(create(id)).onFailure(SupervisorStrategy.restart))
        ctx.watchWith(ref, Exited(id, ref))
        active.update(id, ref)
        if (!result.trySuccess(ref)) ctx.stop(ref)
      }

      Behaviors.receiveMessage {
        case Acquire(id, result) =>
          if (!active.contains(id)) start(id, result)
          else if (waiting.get(id).exists(!_.isCompleted)) result.tryFailure(busy(id))
          else waiting.update(id, result)
          Behaviors.same
        case Exited(id, ref) =>
          if (active.get(id).contains(ref)) {
            active.remove(id)
            waiting.remove(id).foreach(start(id, _))
          }
          Behaviors.same
      }
    }
}
