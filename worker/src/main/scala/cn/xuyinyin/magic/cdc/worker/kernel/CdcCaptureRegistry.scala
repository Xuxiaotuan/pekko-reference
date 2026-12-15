package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.config.{CdcCaptureSettings, CdcCaptureView, CdcPlatformException, CdcPlatformSettings}
import cn.xuyinyin.magic.cdc.model.PushedCaptureGroup
import cn.xuyinyin.magic.cdc.sharedlog.client.{CaptureControlClient, SharedLogCaptureClient}
import cn.xuyinyin.magic.cdc.sharedlog.ring.CaptureRingClient
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureReleaseEvidence, MySQLCaptureStore}

import org.apache.pekko.actor.typed.ActorSystem

import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable
import scala.concurrent.Future

/**
 * Worker-side registry of shared-log (`L`) capture handles (`MySQLCaptureStore` + `CaptureControlClient`),
 * zero background polling threads.
 */
final private[cdc] class CdcCaptureRegistry(
    settings: CdcPlatformSettings,
    jdbcConnections: CdcJdbcConnections,
    stopping: AtomicBoolean,
    clientFactory: Option[(CdcCaptureSettings, MySQLCaptureStore) => CaptureControlClient] = None,
    systemOpt: Option[ActorSystem[_]] = None) {

  private val capturesById = mutable.Map.empty[String, CdcCaptureHandle]
  private val closing      = mutable.Map.empty[String, Future[CaptureReleaseEvidence]]
  @volatile private var captureViews =
    settings.captures.map(c => CdcCaptureView(c.id, c.source.database, "NEW", "WAITING", None))

  def handle(captureId: String): CdcCaptureHandle = synchronized {
    capturesById.getOrElse(captureId, throw new CdcPlatformException("CAPTURE_NOT_CONFIGURED"))
  }

  def captures: Vector[CdcCaptureView] =
    if (stopping.get()) captureViews.map(_.copy(readiness = "STOPPING", runtimeHealth = "UNKNOWN"))
    else captureViews

  def start(): Unit = {
    require(!stopping.get(), "CDC kernel stopping")
    settings.captures.foreach { cfg =>
      if (!stopping.get()) {
        prepareCapture(cfg)
        markCaptureReady(cfg.id)
      }
    }
  }

  def requestStop(): Unit = {
    val all = synchronized(capturesById.values.toVector)
    all.foreach { c =>
      val request = c.reader.requestClose()
      synchronized { closing.getOrElseUpdate(c.settings.id, request) }
    }
  }

  def verifyReleased(): Boolean = {
    val all = synchronized(capturesById.values.toVector)
    all.forall { c =>
      val request = synchronized(closing.get(c.settings.id))
      if (request.exists(_.isCompleted) && c.reader.releaseEvidence.reusable) true
      else {
        c.reader.refreshRelease()
        false
      }
    }
  }

  private def markCaptureReady(captureId: String): Unit = synchronized {
    captureViews = captureViews.map(view =>
      if (view.captureId == captureId) view.copy(readiness = "ADMISSION_READY", runtimeHealth = "HEALTHY") else view)
  }

  private def prepareCapture(cfg: CdcCaptureSettings): CdcCaptureHandle = {
    jdbcConnections.requireStateIdentity(cfg)
    val walBacked = systemOpt.exists { sys =>
      val c = sys.settings.config
      c.hasPath("pekko.cdc.shared-log.backend") && c.getString("pekko.cdc.shared-log.backend").equalsIgnoreCase("pekko-wal")
    }
    val store = new MySQLCaptureStore(
      () => jdbcConnections.captureLog(cfg),
      cfg.id,
      cfg.sourceLineage,
      cfg.maxLogBytes,
      walBacked = walBacked)
    store.initialize()
    val ringGapFetchAsyncOpt: Option[(String, Long, Int) => Future[Option[Vector[PushedCaptureGroup]]]] =
      systemOpt.map { sys =>
        val client = new CaptureRingClient(cfg.id, sys)
        (subId: String, afterSeq: Long, limit: Int) => client.fetchGapAsync(subId, afterSeq, limit)(sys.executionContext)
      }
    val reader = clientFactory match {
      case Some(factory) => factory(cfg, store)
      case None =>
        new SharedLogCaptureClient(
          cfg.source,
          store,
          Some(() => jdbcConnections.source(cfg)),
          settings.pollIntervalMillis,
          ringGapFetch = None,
          ringGapFetchAsync = ringGapFetchAsyncOpt)
    }
    val handle = CdcCaptureHandle(cfg, store, reader)
    val registered = synchronized {
      if (stopping.get()) false
      else {
        capturesById.update(cfg.id, handle)
        true
      }
    }
    if (!registered) {
      reader.requestClose()
      throw new IllegalStateException("CDC kernel stopping")
    }
    handle
  }
}
