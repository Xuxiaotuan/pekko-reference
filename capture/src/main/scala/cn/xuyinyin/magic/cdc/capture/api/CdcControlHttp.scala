package cn.xuyinyin.magic.cdc.capture.api

import java.sql.Connection
import org.apache.pekko.http.scaladsl.model.{HttpMethods, HttpResponse, StatusCodes}
import org.apache.pekko.http.scaladsl.server.{Directives, Route}
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.control.NonFatal

private[capture] final class CdcControlReadiness(open: () => Connection, ableToServe: () => Boolean)
    extends AutoCloseable {
  private val probe = new CdcControlExecutor("cdc-api-readiness", workers = 1, waiting = 1)

  def ready()(implicit ec: ExecutionContext): scala.concurrent.Future[Boolean] =
    probe.submit {
      if (!ableToServe()) false
      else {
        val connection = open()
        try {
          val statement = connection.prepareStatement("SELECT 1")
          try {
            statement.setQueryTimeout(1)
            val rows = statement.executeQuery()
            try rows.next()
            finally rows.close()
          } finally statement.close()
        } finally connection.close()
      }
    }.recover { case NonFatal(_) => false }

  override def close(): Unit = probe.close()
}

private[capture] object CdcControlHttp extends Directives {
  private val unavailable = HttpResponse(StatusCodes.ServiceUnavailable, entity = "CDC control plane unavailable")

  def apply(api: Route, readiness: CdcControlReadiness)(implicit ec: ExecutionContext): Route = concat(
    path("ready") {
      get {
        withRequestTimeout(2.seconds, _ => unavailable) {
          onSuccess(readiness.ready()) {
            case true  => complete(StatusCodes.OK, "ready")
            case false => complete(unavailable)
          }
        }
      }
    },
    extractMethod {
      case HttpMethods.GET => withRequestTimeout(6.seconds, _ => unavailable)(api)
      case _               => api
    })
}
