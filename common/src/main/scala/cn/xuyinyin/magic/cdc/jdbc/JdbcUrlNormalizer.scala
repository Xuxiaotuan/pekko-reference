package cn.xuyinyin.magic.cdc.jdbc

import scala.util.control.NonFatal

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Ensures bounded connect and socket timeouts on MySQL JDBC URLs without altering user parameters. */
private[cdc] object JdbcUrlNormalizer {

  private val RequiredTimeouts = Vector(
    "connectTimeout" -> "5000",
    "socketTimeout"  -> "30000"
  )

  def withMySqlTimeouts(url: String): Option[String] =
    try {
      if (url == null || !url.startsWith("jdbc:mysql://") || url.contains("#")) None
      else {
        val separator = url.indexOf('?')
        val base      = if (separator < 0) url else url.take(separator)
        val initialParams =
          if (separator < 0 || separator == url.length - 1) Vector.empty[String]
          else url.drop(separator + 1).split("&", -1).toVector

        val updatedOpt = RequiredTimeouts.foldLeft(Option(initialParams)) {
          case (None, _) => None
          case (Some(params), (paramName, defaultVal)) =>
            val matches = params.zipWithIndex.filter { case (raw, _) =>
              URLDecoder.decode(raw.takeWhile(_ != '='), StandardCharsets.UTF_8).equalsIgnoreCase(paramName)
            }
            if (matches.size > 1) None
            else {
              matches.headOption match {
                case None =>
                  Some(params :+ s"$paramName=$defaultVal")
                case Some((existing, index)) =>
                  val parts = existing.split("=", -1)
                  if (parts.length != 2 || parts(0) != paramName || !parts(1).matches("[0-9]+")) None
                  else {
                    val parsed = parts(1).toLong
                    if (parsed > Int.MaxValue) None
                    else if (parsed == 0L) Some(params.updated(index, s"$paramName=$defaultVal"))
                    else Some(params)
                  }
              }
            }
        }
        updatedOpt.map(params => s"$base?${params.mkString("&")}")
      }
    } catch {
      case NonFatal(_) => None
    }
}
