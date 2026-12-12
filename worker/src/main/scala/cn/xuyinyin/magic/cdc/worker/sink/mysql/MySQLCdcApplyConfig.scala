package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.algebra.CoalescePhase
import spray.json._

final case class MySQLCdcApplyConfig(
    host: String,
    port: Int,
    database: String,
    table: String,
    username: String,
    password: String,
    applyParallelism: Int = 1,
    ledgerRetentionMinutes: Int = 0,
    coalescePhase: CoalescePhase = CoalescePhase.Streaming,
    preserveCrossKeyOrder: Boolean = false,
    ledgerScope: Option[String] = None) {
  require(applyParallelism >= 1 && applyParallelism <= 16, "applyParallelism must be within [1, 16]")
  require(ledgerRetentionMinutes >= 0, "ledgerRetentionMinutes must be non-negative")
  override def toString: String =
    s"MySQLCdcApplyConfig($host,$port,$database,$table,$username,<redacted>,parallelism=$applyParallelism,ledgerRetentionMin=$ledgerRetentionMinutes)"
}

object MySQLCdcApplyConfig {
  private val Identifier = "[A-Za-z_][A-Za-z0-9_]*".r

  /** CDC runtime entry uses the same validation as the legacy trusted Node adapter. */
  private[magic] def trusted(
      host: String,
      port: Int,
      database: String,
      table: String,
      username: String,
      password: String): MySQLCdcApplyConfig = {
    val fields = Map[String, JsValue](
      "host"     -> JsString(host),
      "port"     -> JsNumber(port),
      "database" -> JsString(database),
      "table"    -> JsString(table),
      "username" -> JsString(username),
      "password" -> JsString(password))
    fromFields(fields, requiredString(fields, "password"))
  }

  private[cdc] def fromFields(fields: Map[String, JsValue], password: String): MySQLCdcApplyConfig =
    MySQLCdcApplyConfig(
      host = requiredString(fields, "host"),
      port = port(fields),
      database = identifier(fields, "database"),
      table = identifier(fields, "table"),
      username = requiredString(fields, "username"),
      password = password
    )

  private[cdc] def requiredString(fields: Map[String, JsValue], key: String): String = fields.get(key) match {
    case Some(JsString(value)) if value.nonEmpty => value
    case Some(JsString(_))                       => throw new IllegalArgumentException(s"$key must not be empty")
    case Some(_)                                 => throw new IllegalArgumentException(s"$key must be a string")
    case None                                    => throw new IllegalArgumentException(s"missing $key configuration")
  }

  private def identifier(fields: Map[String, JsValue], key: String): String = {
    val value = requiredString(fields, key)
    if (Identifier.pattern.matcher(value).matches()) value
    else throw new IllegalArgumentException(s"$key must be a valid identifier")
  }

  private def port(fields: Map[String, JsValue]): Int = fields.get("port") match {
    case Some(JsNumber(value)) if value.isValidInt && value.toInt >= 1 && value.toInt <= 65535 => value.toInt
    case Some(JsNumber(_)) => throw new IllegalArgumentException("port must be between 1 and 65535")
    case Some(_)           => throw new IllegalArgumentException("port must be a number")
    case None              => 3306
  }
}
