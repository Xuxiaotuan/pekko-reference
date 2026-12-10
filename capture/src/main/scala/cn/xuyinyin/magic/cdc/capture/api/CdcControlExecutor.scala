package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.config.CdcPlatformException

import java.util.concurrent.{ArrayBlockingQueue, RejectedExecutionException, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ExecutionContext, Future, Promise, blocking}
import scala.util.Try

private[capture] final class CdcControlExecutor(name: String, workers: Int, waiting: Int) extends AutoCloseable {
  private val nextId = new AtomicInteger(1)
  private val pool = new ThreadPoolExecutor(
    workers,
    workers,
    0L,
    TimeUnit.MILLISECONDS,
    new ArrayBlockingQueue[Runnable](waiting),
    (task: Runnable) => {
      val thread = new Thread(task, s"$name-${nextId.getAndIncrement()}")
      thread.setDaemon(true)
      thread
    })

  val executionContext: ExecutionContext = ExecutionContext.fromExecutor(pool)

  def acceptsWork: Boolean = !pool.isShutdown && pool.getQueue.remainingCapacity() > 0

  def submit[A](body: => A): Future[A] = {
    val result = Promise[A]()
    try pool.execute(() => { result.complete(Try(blocking(body))); () })
    catch { case _: RejectedExecutionException => result.failure(new CdcPlatformException("CDC_PLATFORM_BUSY")) }
    result.future
  }

  override def close(): Unit = pool.shutdown()
}
