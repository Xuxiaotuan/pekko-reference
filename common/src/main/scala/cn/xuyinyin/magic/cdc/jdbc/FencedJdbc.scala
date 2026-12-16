package cn.xuyinyin.magic.cdc.jdbc

import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}

import java.sql.{Connection, PreparedStatement, ResultSet}
import java.util.Locale
import java.util.concurrent.{Semaphore, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified managed JDBC execution template enforcing three core CDC resource invariants:
 *   1. Bounded concurrency admission via `Semaphore(slots)` with explicit timeout.
 *   2. Fail-closed fencing (`ReleaseUnknown`) if `Connection.close()` throws, preventing permit leaks
 *      while an unconfirmed server-side session may still be active.
 *   3. Explicit distinction between body failure (rolled back) and `COMMIT` uncertainty (`CommitUnknown`).
 */
final class FencedJdbc(
    open: () => Connection,
    slots: Int = 2,
    acquireTimeoutSeconds: Long = 5L,
    statementTimeoutSeconds: Int = 30,
    closeComponent: String = "jdbc-close",
    commitComponent: String = "jdbc-commit",
    wrapCommitUnknown: Boolean = true,
    lowercaseColumnKeys: Boolean = false,
    acquireErrorMessage: String = "JDBC connection budget exhausted") {
  require(slots > 0 && acquireTimeoutSeconds > 0 && statementTimeoutSeconds > 0, "invalid FencedJdbc configuration")

  private val permits = new Semaphore(slots)
  private val fenced  = new AtomicBoolean(false)

  def isReleaseConfirmed: Boolean = !fenced.get()

  def connection[A](f: Connection => A): A = {
    if (fenced.get()) {
      throw new CdcExecutionException(
        ExecutionFailure(ExecutionFailure.ReleaseUnknown, closeComponent, releaseConfirmed = false),
        new IllegalStateException(s"$closeComponent resource release unknown"))
    }
    // A permit timeout is capacity, not a fault: the pool clears the moment a holder finishes, so the caller
    // must be told to wait. `require` raised a bare IllegalArgumentException, which carries no code, so it
    // classified as `unclassified_failure` (not retryable) and parked the table — four different pools all did
    // this, because the string is per-pool and only one of the four was ever listed in the classifier.
    if (!permits.tryAcquire(acquireTimeoutSeconds, TimeUnit.SECONDS)) {
      throw new CdcExecutionException(
        ExecutionFailure(ExecutionFailure.AdmissionBusy, closeComponent, detail = Some(acquireErrorMessage)),
        new IllegalStateException(acquireErrorMessage))
    }
    var conn: Connection   = null
    var primary: Throwable = null
    var released           = false
    try {
      conn = open()
      f(conn)
    } catch {
      case error: Throwable =>
        primary = error
        throw error
    } finally {
      try {
        if (conn != null) conn.close()
        released = true
      } catch {
        case releaseError: Throwable =>
          fenced.set(true)
          val unknown = new CdcExecutionException(
            ExecutionFailure(ExecutionFailure.ReleaseUnknown, closeComponent, releaseConfirmed = false),
            releaseError)
          if (primary != null) unknown.addSuppressed(primary)
          throw unknown
      } finally {
        if (released) permits.release()
        else fenced.set(true)
      }
    }
  }

  def transaction[A](f: Connection => A): A =
    transactionWithGuard(_ => ())(f)

  def transactionWithGuard[A](beforeBody: Connection => Unit)(f: Connection => A): A =
    connection(transactionOnWithGuard(_, beforeBody)(f))

  def transactionOnWithGuard[A](conn: Connection, beforeBody: Connection => Unit)(f: Connection => A): A = {
    conn.setAutoCommit(false)
    val result =
      try {
        beforeBody(conn)
        f(conn)
      } catch {
        case error: Throwable =>
          try conn.rollback()
          catch { case rollbackErr: Throwable => error.addSuppressed(rollbackErr) }
          throw error
      }
    try conn.commit()
    catch {
      case commitErr: Throwable =>
        if (wrapCommitUnknown) {
          throw new CdcExecutionException(ExecutionFailure(ExecutionFailure.CommitUnknown, commitComponent), commitErr)
        } else {
          try conn.rollback()
          catch { case rollbackErr: Throwable => commitErr.addSuppressed(rollbackErr) }
          throw commitErr
        }
    }
    result
  }

  def statement[A](conn: Connection, sql: String, args: Seq[Any])(f: PreparedStatement => A): A = {
    val ps = conn.prepareStatement(sql)
    ps.setQueryTimeout(statementTimeoutSeconds)
    try {
      var idx = 0
      val it  = args.iterator
      while (it.hasNext) {
        idx += 1
        ps.setObject(idx, it.next())
      }
      f(ps)
    } finally ps.close()
  }

  def update(conn: Connection, sql: String, args: Any*): Int =
    statement(conn, sql, args)(_.executeUpdate())

  def query(conn: Connection, sql: String, args: Any*): Vector[Map[String, String]] =
    statement(conn, sql, args) { ps =>
      val rs = ps.executeQuery()
      try readRows(rs)
      finally rs.close()
    }

  def queryOne(conn: Connection, sql: String, args: Any*): Option[Map[String, String]] =
    statement(conn, sql, args) { ps =>
      val rs = ps.executeQuery()
      try {
        if (!rs.next()) None
        else Some(readCurrentRow(rs))
      } finally rs.close()
    }

  def executeDdlBatch(conn: Connection, statements: Seq[String]): Unit =
    statements.foreach { sql =>
      val st = conn.createStatement()
      st.setQueryTimeout(statementTimeoutSeconds)
      try st.executeUpdate(sql)
      finally st.close()
    }

  private def readRows(rs: ResultSet): Vector[Map[String, String]] = {
    val builder = Vector.newBuilder[Map[String, String]]
    while (rs.next()) {
      builder += readCurrentRow(rs)
    }
    builder.result()
  }

  private def readCurrentRow(rs: ResultSet): Map[String, String] = {
    val meta = rs.getMetaData
    (1 to meta.getColumnCount).map { idx =>
      val rawLabel = meta.getColumnLabel(idx)
      val key      = if (lowercaseColumnKeys) rawLabel.toLowerCase(Locale.ROOT) else rawLabel
      key -> rs.getString(idx)
    }.toMap
  }
}
