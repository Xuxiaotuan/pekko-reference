package cn.xuyinyin.magic.cdc.jdbc

import java.util.concurrent.{ExecutorService, Executors, ThreadFactory}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

/**
 * Runtime-adaptive blocking JDBC IO executor factory.
 *
 * On JDK 21+, automatically provisions named lightweight Virtual Threads (`Thread.ofVirtual()`)
 * via reflection so blocking JDBC socket reads unmount carrier threads without OS-thread pool
 * starvation; on JDK 17, gracefully falls back to a bounded daemon `FixedThreadPool`.
 */
object CdcBlockingExecutors {

  final case class ManagedBlockingPool(
      executor: ExecutorService,
      ec: ExecutionContext,
      virtualThreads: Boolean)
      extends AutoCloseable {
    override def close(): Unit = executor.shutdown()
  }

  private lazy val virtualExecutorBuilder: Option[String => ExecutorService] =
    try {
      val ofVirtualMethod = classOf[Thread].getMethod("ofVirtual")
      val builderSample   = ofVirtualMethod.invoke(null)
      val builderIface    = Class.forName("java.lang.Thread$Builder")
      val nameMethod      = builderIface.getMethod("name", classOf[String], java.lang.Long.TYPE)
      val factoryMethod   = builderIface.getMethod("factory")
      val perTaskMethod =
        classOf[Executors].getMethod("newThreadPerTaskExecutor", classOf[ThreadFactory])
      val _ = builderSample
      Some { (prefix: String) =>
        val b       = ofVirtualMethod.invoke(null)
        val named   = nameMethod.invoke(b, prefix + "-", java.lang.Long.valueOf(1L))
        val factory = factoryMethod.invoke(named).asInstanceOf[ThreadFactory]
        perTaskMethod.invoke(null, factory).asInstanceOf[ExecutorService]
      }
    } catch {
      case NonFatal(_) => None
    }

  def isVirtualThreadsSupported: Boolean = virtualExecutorBuilder.isDefined

  def create(
      namePrefix: String,
      fallbackThreads: Int,
      preferVirtualThreads: Boolean = true): ManagedBlockingPool = {
    val safeFallback = math.max(2, fallbackThreads)
    if (preferVirtualThreads) {
      virtualExecutorBuilder match {
        case Some(buildVirtual) =>
          val exec = buildVirtual(namePrefix)
          return ManagedBlockingPool(exec, ExecutionContext.fromExecutorService(exec), virtualThreads = true)
        case None => ()
      }
    }
    val seq = new AtomicInteger(0)
    val exec = Executors.newFixedThreadPool(
      safeFallback,
      new ThreadFactory {
        override def newThread(r: Runnable): Thread = {
          val t = new Thread(r, s"$namePrefix-${seq.incrementAndGet()}")
          t.setDaemon(true)
          t
        }
      }
    )
    ManagedBlockingPool(exec, ExecutionContext.fromExecutorService(exec), virtualThreads = false)
  }
}
