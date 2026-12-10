package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.capture.api.CdcApiJsonCodecs._
import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcTaskService}
import cn.xuyinyin.magic.cdc.control.CdcMetricsRegistry

import scala.concurrent.{ExecutionContext, Future}
import scala.io.Source
import scala.util.control.NonFatal

import org.apache.pekko.http.scaladsl.marshallers.sprayjson.SprayJsonSupport._
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCode, StatusCodes, Uri}
import org.apache.pekko.http.scaladsl.server.{Directives, ExceptionHandler, Route}
import spray.json._

private object CdcTaskRoutes {
  lazy val uiHtml: String = {
    val stream = Option(getClass.getClassLoader.getResourceAsStream("web/cdc-ui.html"))
      .getOrElse(throw new IllegalStateException("Missing classpath resource web/cdc-ui.html"))
    val src = Source.fromInputStream(stream, "UTF-8")
    try src.mkString
    finally src.close()
  }
}

/**
 * REST Control Plane, Prometheus `/metrics`, and Two-Layer Actor Runtime Console (`/ui`)
 * hosted on `pekko-cdc-capture`.
 */
final class CdcTaskRoutes(service: Option[CdcTaskService])(implicit ec: ExecutionContext) extends Directives {

  private def withService(f: CdcTaskService => Route): Route = service match {
    case Some(value) if value.status.enabled => f(value)
    case _                                   => complete(failure(new CdcPlatformException("CDC_PLATFORM_DISABLED")))
  }

  private def completeResult(call: => Future[(StatusCode, JsValue)]): Route = {
    val result =
      try call
      catch { case NonFatal(e) => Future.failed(e) }
    complete(result.recover { case NonFatal(e) => failure(e) })
  }

  val routes: Route = handleExceptions(ExceptionHandler { case NonFatal(error) => complete(failure(error)) }) {
    concat(
      pathSingleSlash {
        get {
          redirect(Uri("/ui"), StatusCodes.Found)
        }
      },
      pathPrefix("ui") {
        pathEndOrSingleSlash {
          get {
            complete(HttpEntity(ContentTypes.`text/html(UTF-8)`, CdcTaskRoutes.uiHtml))
          }
        }
      },
      path("metrics") {
        get {
          service match {
            case Some(s) if s.status.enabled =>
              val renderedF = s
                .clusterSummary()
                .flatMap {
                  case Some(sum) if sum.nodes.nonEmpty =>
                    Future.successful(CdcMetricsRegistry.renderClusterPrometheus(sum))
                  case _ =>
                    s.phaseCounts()
                      .recover { case _ => Map.empty[String, Long] }
                      .map(CdcMetricsRegistry.renderPrometheus)
                }
                .recover { case _ => CdcMetricsRegistry.renderPrometheus() }
              onSuccess(renderedF) { body =>
                complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, body))
              }
            case _ =>
              complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, CdcMetricsRegistry.renderPrometheus()))
          }
        }
      },
      pathPrefix("api" / "v1") {
        concat(
          CdcAutoRouteAndQosRoutes.routes(withService, call => completeResult(call)),
          path("cdc-status") { get { withService(s => complete(StatusCodes.OK -> status(s.status))) } },
          path("cdc-topology") {
            get {
              withService { s =>
                completeResult {
                  s.topologyJson().map(obj => StatusCodes.OK -> obj)
                }
              }
            }
          },
          path("cdc-config") {
            get {
              withService { s =>
                completeResult {
                  s.configJson().map(obj => StatusCodes.OK -> obj)
                }
              }
            }
          },
          path("cdc-cluster") {
            get {
              withService { s =>
                completeResult {
                  for {
                    optSummary <- s.clusterSummary()
                    summary <- optSummary match {
                      case Some(sum) => Future.successful(sum)
                      case None      => s.phaseCounts().map(fallbackClusterSummary)
                    }
                  } yield StatusCodes.OK -> clusterSummaryJson(summary)
                }
              }
            }
          },
          path("cdc-metrics") {
            get {
              withService { s =>
                completeResult {
                  s.clusterSummary().flatMap {
                    case Some(sum) if sum.nodes.nonEmpty =>
                      Future.successful(StatusCodes.OK -> clusterAggregatedMetricsJson(sum))
                    case _ =>
                      s.phaseCounts().map(counts => StatusCodes.OK -> CdcMetricsRegistry.renderJson(counts))
                  }
                }
              }
            }
          },
          pathPrefix("cdc-captures") {
            withService { s =>
              concat(
                pathEndOrSingleSlash {
                  get {
                    completeResult(
                      s.captures().map(rows => StatusCodes.OK -> JsObject("items" -> JsArray(rows.map(capture)))))
                  }
                },
                path(Segment / "tables") { captureId =>
                  get {
                    parameters("pattern".?) { pattern =>
                      completeResult {
                        identifier(captureId)
                        s.discoverTables(captureId, pattern).map { tables =>
                          StatusCodes.OK -> JsObject(
                            "captureId" -> JsString(captureId),
                            "count"     -> JsNumber(tables.size),
                            "items"     -> JsArray(tables.map(sourceTable))
                          )
                        }
                      }
                    }
                  }
                }
              )
            }
          },
          pathPrefix("cdc-task-batches") {
            withService { runtime =>
              concat(
                pathEndOrSingleSlash {
                  post {
                    optionalHeaderValueByName("Idempotency-Key") { key =>
                      entity(as[JsValue]) { body =>
                        completeResult {
                          val idempotencyKey = key.filter(_.matches("[A-Za-z0-9_-]{1,128}"))
                            .getOrElse(throw new CdcPlatformException("INVALID_DEFINITION"))
                          runtime.enqueueBatch(batchDefinition(body), idempotencyKey)
                            .map(job => StatusCodes.Accepted -> job.toJson)
                        }
                      }
                    }
                  }
                },
                path(Segment) { jobId =>
                  get {
                    parameters("after".as[Int].withDefault(0), "pageSize".as[Int].withDefault(50)) { (after, limit) =>
                      completeResult {
                        if (after < 0 || limit < 1 || limit > 100) throw new CdcPlatformException("INVALID_PAGE")
                        runtime.getBatch(jobId, after, limit).map {
                          case Some(page) => StatusCodes.OK -> batchPageJson(page)
                          case None       => failure(new CdcPlatformException("NOT_FOUND"))
                        }
                      }
                    }
                  }
                }
              )
            }
          },
          pathPrefix("cdc-tasks") {
            withService { runtime =>
              concat(
                path("batch") {
                  post {
                    entity(as[JsValue]) { body =>
                      completeResult {
                        runtime
                          .submitBatch(batchDefinition(body))
                          .map(res => StatusCodes.Accepted -> batchResultJson(res))
                      }
                    }
                  }
                },
                path("batch-action") {
                  post {
                    entity(as[JsValue]) { body =>
                      completeResult {
                        val (action, taskIds, reason) = batchActionDefinition(body)
                        runtime
                          .batchLifecycle(action, taskIds, reason)
                          .map(res => StatusCodes.Accepted -> res)
                      }
                    }
                  }
                },
                pathEndOrSingleSlash {
                  concat(
                    post {
                      entity(as[JsValue]) { body =>
                        completeResult {
                          runtime
                            .submit(definition(body))
                            .map(accepted => StatusCodes.Accepted -> acceptanceJson(accepted))
                        }
                      }
                    },
                    get {
                      parameters("after".?, "pageSize".as[Int].withDefault(50), "phase".?) {
                        (after, limit, phaseFilter) =>
                          completeResult {
                            if (limit < 1 || limit > 100) throw new CdcPlatformException("INVALID_PAGE")
                            after.foreach(identifier)
                            runtime
                              .listAfter(after, limit)
                              .map { page =>
                                val filtered = phaseFilter
                                  .map(_.trim)
                                  .filter(_.nonEmpty)
                                  .fold(page.items)(p => page.items.filter(_.phase.equalsIgnoreCase(p)))
                                StatusCodes.OK -> JsObject(
                                  "items"     -> JsArray(filtered.map(view)),
                                  "nextAfter" -> optional(page.nextAfter))
                              }
                          }
                      }
                    }
                  )
                },
                path(Segment / "cancel") { id =>
                  post {
                    completeResult {
                      identifier(id)
                      runtime.cancel(id).map(task => StatusCodes.Accepted -> view(task))
                    }
                  }
                },
                path(Segment / "pause") { id =>
                  post {
                    entity(as[String]) { rawBody =>
                      completeResult {
                        identifier(id)
                        val reason = optionalFieldFromRawJson(rawBody, "reason")
                        runtime.pause(id, reason).map(task => StatusCodes.Accepted -> view(task))
                      }
                    }
                  }
                },
                path(Segment / "resume") { id =>
                  post {
                    completeResult {
                      identifier(id)
                      runtime.resume(id).map(task => StatusCodes.Accepted -> view(task))
                    }
                  }
                },
                path(Segment / "resync") { id =>
                  post {
                    entity(as[String]) { rawBody =>
                      completeResult {
                        identifier(id)
                        val nextGen = optionalFieldFromRawJson(rawBody, "generation")
                        runtime
                          .resync(id, nextGen)
                          .map(accepted => StatusCodes.Accepted -> acceptanceJson(accepted))
                      }
                    }
                  }
                },
                path(Segment / "actor-detail") { id =>
                  get {
                    completeResult {
                      identifier(id)
                      runtime
                        .taskActorDetailJson(id)
                        .map(obj => StatusCodes.OK -> obj)
                    }
                  }
                },
                path(Segment / "verify") { id =>
                  post {
                    completeResult {
                      identifier(id)
                      runtime
                        .verifyTaskChecksum(id)
                        .map(obj => StatusCodes.OK -> obj)
                    }
                  }
                },
                path(Segment) { id =>
                  get {
                    completeResult {
                      identifier(id)
                      runtime.get(id).map {
                        case Some(task) => StatusCodes.OK -> view(task)
                        case None       => failure(new CdcPlatformException("NOT_FOUND"))
                      }
                    }
                  }
                }
              )
            }
          }
        )
      }
    )
  }
}
