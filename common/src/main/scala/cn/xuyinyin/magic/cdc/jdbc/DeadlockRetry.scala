package cn.xuyinyin.magic.cdc.jdbc

import scala.util.control.NonFatal

/**
 * Retries a whole database transaction when InnoDB reports a transient lock conflict (`1213` deadlock /
 * SQLState `40001` serialization failure).
 *
 * Capture callbacks, garbage collection and partition maintenance all write the same state database, so a
 * lock inversion is an ordinary scheduling outcome rather than evidence of corruption. Treating it as fatal
 * would take every table on the shared binlog connection offline, so the caller replays the atomic
 * transaction instead. Retries are bounded and use a short linear backoff.
 */
private[cdc] object DeadlockRetry {
  private val MaxAttempts = 4
  private val BaseBackoffMillis = 20L

  private def isTransient(e: Throwable): Boolean = e match {
    case sql: java.sql.SQLException =>
      sql.getErrorCode == 1213 || Option(sql.getSQLState).exists(_.startsWith("40"))
    case _ => false
  }

  def apply[A](body: => A): A = {
    def attempt(n: Int): A =
      try body
      catch {
        case NonFatal(e) if n < MaxAttempts && isTransient(e) =>
          java.util.concurrent.locks.LockSupport.parkNanos(BaseBackoffMillis * n * 1000000L)
          attempt(n + 1)
      }
    attempt(1)
  }
}
