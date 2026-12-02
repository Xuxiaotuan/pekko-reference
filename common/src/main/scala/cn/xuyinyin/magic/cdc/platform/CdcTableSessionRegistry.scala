package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap.BootstrapJournal
import cn.xuyinyin.magic.cdc.recovery.{CdcExecutionException, ExecutionFailure}
import org.apache.pekko.Done
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter._

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration._
import scala.util.control.NonFatal

/**
 * Manages bounded per-table session slots, creation reservations, and
 * confirmed Journal actor shutdowns.
 */
private[platform] final class CdcTableSessionRegistry(
    system: ActorSystem[_],
    limits: CdcPlatformLimits,
    stopping: AtomicBoolean) {

  private val logger       = org.slf4j.LoggerFactory.getLogger(getClass)
  private val sessions     = mutable.Map.empty[String, CdcTableSession]
  private val reservations = mutable.Map.empty[String, String]
  private var peakSessions = 0
  private val journalStops = mutable.Map.empty[ActorRef[BootstrapJournal.Command], Future[Done]]

  sealed private trait Watch
  private case object Gone extends Watch

  def contains(id: String): Boolean = synchronized(sessions.contains(id))

  def cachedCount: Int   = synchronized(sessions.size)
  def creatingCount: Int = synchronized(reservations.size)
  def peakCount: Int     = synchronized(peakSessions)

  def admissibleTasks(pool: String): Option[Set[String]] = synchronized {
    val occupied = sessions.iterator.collect { case (id, s) if s.pool == pool => id }.toSet ++ reservations.collect {
      case (id, p) if p == pool => id
    }
    val maximum = if (pool == "TAIL") limits.tailSteps else limits.snapshotSteps
    if (occupied.size >= maximum) Some(occupied) else None
  }

  def acquireOrCreate(
      id: String,
      workPool: String,
      stop: () => Boolean,
      createSession: () => CdcTableSession,
      onCreateFailure: Throwable => Unit): CdcTableSession = {
    val existing = synchronized {
      if (stopping.get() || stop()) {
        logger.warn("CDC kernel deferred task={} reason=stopping", id)
        throw new CdcKernelDeferred
      }
      sessions.get(id) match {
        case some @ Some(_) => some
        case None if reservations.contains(id) =>
          logger.warn("CDC kernel deferred task={} reason=reservation", id)
          throw new CdcKernelDeferred
        case None =>
          val occupied = sessions.values.count(_.pool == workPool) + reservations.values.count(_ == workPool)
          val maximum  = if (workPool == "TAIL") limits.tailSteps else limits.snapshotSteps
          if (occupied >= maximum) {
            logger.warn("CDC kernel deferred task={} reason=capacity occupied={} maximum={} pool={}", id, occupied, maximum, workPool)
            throw new CdcKernelDeferred
          }
          reservations.update(id, workPool)
          None
      }
    }
    existing.getOrElse {
      try {
        val value = createSession()
        synchronized {
          reservations.remove(id)
          sessions.update(id, value)
          peakSessions = math.max(peakSessions, sessions.size)
        }
        value
      } catch {
        case e: Throwable =>
          synchronized(reservations.remove(id))
          onCreateFailure(e)
          throw e
      }
    }
  }

  def releaseSession(id: String, session: CdcTableSession): Unit = {
    stopJournal(session.journal)
    synchronized(sessions.remove(id))
  }

  def stopJournal(ref: ActorRef[BootstrapJournal.Command]): Unit = {
    val stopped = synchronized {
      journalStops.getOrElseUpdate(
        ref, {
          val done = Promise[Done]()
          system.systemActorOf(
            Behaviors.setup[Watch] { ctx =>
              ctx.watchWith(ref, Gone)
              Behaviors.receiveMessage { case Gone => done.trySuccess(Done); Behaviors.stopped }
            },
            "cdc-journal-stop-" + UUID.randomUUID().toString)
          system.classicSystem.stop(ref.toClassic)
          done.future
        })
    }
    try { Await.result(stopped, 5.seconds); synchronized(journalStops.remove(ref)) }
    catch {
      case NonFatal(e) =>
        throw new CdcExecutionException(ExecutionFailure(ExecutionFailure.ReleaseUnknown, "cdc-journal-stop", releaseConfirmed = false), e)
    }
  }

  def stopAllMaterialized(): Unit = {
    synchronized(sessions.values.toVector).foreach(_.graph.stopMaterialized())
  }

  def closeAllAndVerify(): Boolean = {
    // Retry observation of the same Journal stop promise; never allocate replacement writers.
    var localReleased = true
    val idle          = synchronized(sessions.toVector)
    idle.foreach { case (id, s) =>
      try { stopJournal(s.journal); synchronized(sessions.remove(id)) }
      catch { case NonFatal(_) => localReleased = false }
    }
    val journalsReleased = synchronized {
      journalStops.filterInPlace((_, f) => !f.value.exists(_.isSuccess))
      journalStops.isEmpty
    }
    localReleased && journalsReleased
  }
}
