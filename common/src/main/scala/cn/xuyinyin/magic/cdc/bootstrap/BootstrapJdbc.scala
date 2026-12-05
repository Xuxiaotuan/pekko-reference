package cn.xuyinyin.magic.cdc.bootstrap

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc

import java.sql.{Connection, PreparedStatement}

/**
 * Bootstrap-layer thin wrapper delegating to `cdc.jdbc.FencedJdbc` with lowercase result column keys.
 */
final class BootstrapJdbc(open: () => Connection, slots: Int = 2) {

  private val delegate = new FencedJdbc(
    open = open,
    slots = slots,
    closeComponent = "bootstrap-close",
    commitComponent = "bootstrap-commit",
    lowercaseColumnKeys = true,
    acquireErrorMessage = "bootstrap connection budget exhausted")

  def connection[A](f: Connection => A): A = delegate.connection(f)

  def transaction[A](f: Connection => A): A = delegate.transaction(f)

  def statement[A](c: Connection, sql: String, args: Seq[Any])(f: PreparedStatement => A): A =
    delegate.statement(c, sql, args)(f)

  def update(c: Connection, sql: String, args: Any*): Int =
    delegate.update(c, sql, args: _*)

  def query(c: Connection, sql: String, args: Any*): Vector[Map[String, String]] =
    delegate.query(c, sql, args: _*)
}
