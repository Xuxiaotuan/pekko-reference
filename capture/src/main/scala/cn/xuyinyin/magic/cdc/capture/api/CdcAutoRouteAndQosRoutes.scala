package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.capture.api.CdcApiJsonCodecs._
import cn.xuyinyin.magic.cdc.config.{CdcAutoRouteRule, CdcPlatformException, CdcQosPolicy, CdcTaskService}
import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection

import org.apache.pekko.http.scaladsl.marshallers.sprayjson.SprayJsonSupport._
import org.apache.pekko.http.scaladsl.model.{StatusCode, StatusCodes}
import org.apache.pekko.http.scaladsl.server.{Directives, Route}
import spray.json._

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * Modular REST route sub-tree for Phase 1 operational APIs:
 *   - `GET / PUT / DELETE /api/v1/cdc-qos` (`P1` dynamic three-tier token-bucket rate limiting)
 *   - `GET / POST / DELETE /api/v1/cdc-auto-routes` (`P2` regex auto-routing & `CREATE TABLE` onboarding)
 */
private[api] object CdcAutoRouteAndQosRoutes extends Directives {

  def routes(
      withService: (CdcTaskService => Route) => Route,
      completeResult: (=> Future[(StatusCode, JsValue)]) => Route
    )(implicit ec: ExecutionContext): Route =
    concat(
      pathPrefix("cdc-qos") {
        withService { svc =>
          concat(
            pathEndOrSingleSlash {
              get {
                completeResult {
                  svc.listQosPolicies().map { items =>
                    StatusCodes.OK -> JsObject(
                      "count" -> JsNumber(items.size),
                      "items" -> JsArray(items.map(_.toJson))
                    )
                  }
                }
              }
            },
            path(Remaining) { rawScope =>
              val scope = java.net.URLDecoder.decode(rawScope, "UTF-8").trim
              concat(
                put {
                  entity(as[JsValue]) { body =>
                    completeResult {
                      val policy = parseQosPolicy(scope, body)
                      svc.upsertQosPolicy(policy).map(saved => StatusCodes.OK -> saved.toJson)
                    }
                  }
                },
                delete {
                  completeResult {
                    if (!CdcQosPolicy.isValidScope(scope))
                      throw new CdcPlatformException("INVALID_DEFINITION")
                    svc.deleteQosPolicy(scope).map { deleted =>
                      StatusCodes.OK -> JsObject("scope" -> JsString(scope), "deleted" -> JsBoolean(deleted))
                    }
                  }
                }
              )
            }
          )
        }
      },
      pathPrefix("cdc-auto-routes") {
        withService { svc =>
          concat(
            pathEndOrSingleSlash {
              concat(
                get {
                  parameters("captureId".?) { captureIdOpt =>
                    completeResult {
                      svc.listAutoRoutes(captureIdOpt).map { items =>
                        StatusCodes.OK -> JsObject(
                          "count" -> JsNumber(items.size),
                          "items" -> JsArray(items.map(_.toJson))
                        )
                      }
                    }
                  }
                },
                post {
                  entity(as[JsValue]) { body =>
                    completeResult {
                      val (rule, onboardExisting) = parseAutoRouteRule(body)
                      svc.upsertAutoRoute(rule, onboardExisting).map { case (saved, onboarded) =>
                        StatusCodes.Accepted -> JsObject(
                          "route"           -> saved.toJson,
                          "onboardedCount"  -> JsNumber(onboarded.size),
                          "onboardedTasks"  -> JsArray(onboarded.map(acceptanceJson))
                        )
                      }
                    }
                  }
                }
              )
            },
            path(Segment) { routeId =>
              delete {
                completeResult {
                  identifier(routeId)
                  svc.deleteAutoRoute(routeId).map { deleted =>
                    StatusCodes.OK -> JsObject("routeId" -> JsString(routeId), "deleted" -> JsBoolean(deleted))
                  }
                }
              }
            }
          )
        }
      }
    )

  private def parseQosPolicy(scope: String, body: JsValue): CdcQosPolicy = {
    val fields = body match {
      case JsObject(f) => f
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    def optLong(k: String): Long = fields.get(k) match {
      case None | Some(JsNull)          => 0L
      case Some(JsNumber(n)) if n.isValidLong => n.toLong
      case _                            => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val p = CdcQosPolicy(
      scope = scope,
      maxSnapshotRowsPerSec = optLong("maxSnapshotRowsPerSec"),
      maxSnapshotBytesPerSec = optLong("maxSnapshotBytesPerSec"),
      maxStreamRowsPerSec = optLong("maxStreamRowsPerSec"),
      updatedAt = System.currentTimeMillis()
    )
    p.validate()
    p
  }

  private def parseAutoRouteRule(body: JsValue): (CdcAutoRouteRule, Boolean) = {
    val fields = body match {
      case JsObject(f) => f
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    def reqStr(k: String): String = fields.get(k) match {
      case Some(JsString(v)) if v.trim.nonEmpty => v.trim
      case _                                    => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    def optStr(k: String): Option[String] = fields.get(k).flatMap {
      case JsNull               => None
      case JsString(v) if v.trim.nonEmpty => Some(v.trim)
      case JsString(_)          => None
      case _                    => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    def optBool(k: String, default: Boolean): Boolean = fields.get(k) match {
      case None | Some(JsNull) => default
      case Some(JsBoolean(b))  => b
      case _                   => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val projOpt = fields.get("columnProjection").filter(_ != JsNull).map { j =>
      try CdcColumnProjection.fromJson(j)
      catch { case NonFatal(_) => throw new CdcPlatformException("INVALID_DEFINITION") }
    }
    val rule = CdcAutoRouteRule(
      routeId = reqStr("routeId"),
      captureId = reqStr("captureId"),
      tablePattern = reqStr("tablePattern"),
      targetPrefix = optStr("targetPrefix").getOrElse(""),
      targetSuffix = optStr("targetSuffix").getOrElse(""),
      targetId = optStr("targetId"),
      columnProjection = projOpt,
      autoCreateTarget = optBool("autoCreateTarget", default = true),
      enabled = optBool("enabled", default = true),
      createdAt = System.currentTimeMillis()
    )
    rule.validate()
    (rule, optBool("onboardExisting", default = false))
  }
}
