package cn.xuyinyin.magic.cdc.worker.cluster

import cn.xuyinyin.magic.cdc.journal.BootstrapJournal

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, Behavior, SupervisorStrategy}

import java.util.UUID

/**
 * Supervised parent actor under [[WorkerGuardian]] owning per-table `BootstrapJournal`
 * (`EventSourcedBehavior`) child actors.
 *
 * Replaces ad-hoc `system.systemActorOf(BootstrapJournal(...))` calls so every journal actor
 * lives inside the explicit `/user/JournalGuardian/cdc-journal-*` supervision hierarchy.
 */
object JournalGuardian {

  sealed trait Command
  final case class SpawnJournal(
      persistenceId: String,
      replyTo: ActorRef[ActorRef[BootstrapJournal.Command]])
      extends Command

  def apply(): Behavior[Command] =
    Behaviors
      .supervise[Command] {
        Behaviors.setup { ctx =>
          Behaviors.receiveMessage { case SpawnJournal(persistenceId, replyTo) =>
            val childName = s"cdc-journal-${UUID.randomUUID().toString}"
            val supervisedJournal =
              Behaviors
                .supervise(BootstrapJournal(persistenceId))
                .onFailure(SupervisorStrategy.restart)
            val ref = ctx.spawn(supervisedJournal, childName)
            replyTo ! ref
            Behaviors.same
          }
        }
      }
      .onFailure(SupervisorStrategy.restart)
}
