package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.bootstrap._
import cn.xuyinyin.magic.cdc.capture._
import cn.xuyinyin.magic.cdc.stream.TableCdcGraph
import org.apache.pekko.actor.typed.ActorSystem
import spray.json._

import java.util.concurrent.{Executors, ThreadFactory}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext

/**
 * Kernel factory assembling per-table `TableCdcGraph` sessions and capture log access.
 *
 * Isolates blocking JDBC snapshot/sink IO onto a dedicated daemon thread pool (`cdc-graph-blocking`)
 * so a slow table cannot starve Pekko's actor or stream dispatchers.
 */
final class CdcBootstrapKernel(
    settings: CdcPlatformSettings,
    system: ActorSystem[_],
    observe: (String, JsObject) => Unit = (_, _) => (),
    engineFactory: DebeziumEngineFactory = DebeziumEngineFactory.real,
    private[cdc] val captureEnabled: Boolean = true) {

  private val stopping = new AtomicBoolean()

  private val graphBlockingExecutor = Executors.newFixedThreadPool(
    math.max(1, settings.limits.snapshotSteps + settings.limits.tailSteps),
    new ThreadFactory {
      def newThread(r: Runnable): Thread = {
        val t = new Thread(r, "cdc-graph-blocking")
        t.setDaemon(true)
        t
      }
    })
  private val graphBlockingEc: ExecutionContext = ExecutionContext.fromExecutorService(graphBlockingExecutor)

  private val jdbcConnections = new CdcJdbcConnections
  private val admission = new BootstrapAdmission(
    settings.limits.snapshotSteps,
    settings.limits.snapshotSteps + settings.limits.tailSteps,
    settings.limits.snapshotSteps + settings.limits.tailSteps)
  private val tableSessionFactory = new CdcTableSessionFactory(system, jdbcConnections, admission, graphBlockingEc, observe)
  private val captureRegistry     = new CdcCaptureRegistry(settings, system, jdbcConnections, observe, engineFactory, captureEnabled, stopping)

  def captures: Vector[CdcCaptureView] = captureRegistry.captures

  def start(): Unit = captureRegistry.start()

  /** Builds a standalone TableCdcGraph for a sharded TableActor entity. */
  def tableGraphFor(task: CdcTaskRequest, taskId: String): TableCdcGraph = {
    val session = tableSessionFactory.create(task, taskId, "TAIL", captureRegistry.handle(task.captureId), _ => ())
    session.graph.tailGraph.getOrElse(throw new IllegalStateException(s"TableCdcGraph unavailable for task=$taskId"))
  }

  def requestStop(): Unit = {
    stopping.set(true)
    captureRegistry.requestStop()
  }

  def closeAndVerify(): Boolean = {
    requestStop()
    val released = captureRegistry.verifyReleased()
    if (released) graphBlockingExecutor.shutdown()
    released
  }
}
