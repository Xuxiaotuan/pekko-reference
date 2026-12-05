package cn.xuyinyin.magic.cdc.worker.api

import cn.xuyinyin.magic.cdc.config.{
  CdcBatchTaskRequest,
  CdcBatchTaskResult,
  CdcCaptureView,
  CdcPlatformException,
  CdcPlatformStatus,
  CdcSourceTableInfo,
  CdcTaskAcceptance,
  CdcTaskRequest,
  CdcTaskService,
  CdcTaskView
}

import scala.util.control.NonFatal

import org.apache.pekko.http.scaladsl.marshallers.sprayjson.SprayJsonSupport._
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCode, StatusCodes, Uri}
import org.apache.pekko.http.scaladsl.server.{Directives, ExceptionHandler, Route}
import scala.concurrent.{ExecutionContext, Future}
import scala.io.Source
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

/** Metadata commands/queries only. The service owns persistence, bounded work and cancellation. */
final class CdcTaskRoutes(service: Option[CdcTaskService])(implicit ec: ExecutionContext) extends Directives {
  private def optional(value: Option[String]): JsValue = value.map(JsString(_)).getOrElse(JsNull)

  private def view(task: CdcTaskView): JsObject = JsObject(
    "taskId"                 -> JsString(task.taskId),
    "requestId"              -> JsString(task.requestId),
    "captureId"              -> JsString(task.captureId),
    "table"                  -> JsString(task.table),
    "generation"             -> JsString(task.generation),
    "targetTable"            -> JsString(task.targetTable),
    "targetId"               -> optional(task.targetId),
    "definitionFingerprint"  -> JsString(task.definitionFingerprint),
    "desiredState"           -> JsString(task.desiredState),
    "controlRevision"        -> JsNumber(task.controlRevision),
    "phase"                  -> JsString(task.phase),
    "journalRevision"        -> JsNumber(task.journalRevision),
    "executionId"            -> optional(task.executionId),
    "captureReadiness"       -> JsString(task.captureReadiness),
    "initializationEvidence" -> optional(task.initializationEvidence),
    "runtimeHealth"          -> JsString(task.runtimeHealth),
    "releaseStatus"          -> JsString(task.releaseStatus),
    "failureCode"            -> optional(task.failureCode),
    "failureDetail"          -> optional(task.failureDetail),
    "retryCount"             -> JsNumber(task.retryCount),
    "observedAt"             -> JsNumber(task.observedAt),
    "lastVerifiedAt"         -> task.lastVerifiedAt.map(JsNumber(_)).getOrElse(JsNull),
    "cancelAllowed"          -> JsBoolean(task.cancelAllowed),
    "cancellationEvidence"   -> optional(task.cancellationEvidence))

  private def status(value: CdcPlatformStatus): JsObject = JsObject(
    "enabled"        -> JsBoolean(value.enabled),
    "ownerState"     -> JsString(value.ownerState),
    "reason"         -> optional(value.reason),
    "activeSteps"    -> JsNumber(value.activeSteps),
    "maxActiveSteps" -> JsNumber(value.maxActiveSteps))

  private def capture(value: CdcCaptureView): JsObject = JsObject(
    "captureId"     -> JsString(value.captureId),
    "database"      -> JsString(value.database),
    "readiness"     -> JsString(value.readiness),
    "runtimeHealth" -> JsString(value.runtimeHealth),
    "reason"        -> optional(value.reason))

  private def sourceTable(info: CdcSourceTableInfo): JsObject = JsObject(
    "table"             -> JsString(info.table),
    "primaryKeyColumns" -> JsArray(info.primaryKeyColumns.map(JsString(_))),
    "hasPrimaryKey"     -> JsBoolean(info.hasPrimaryKey),
    "estimatedRows"     -> JsNumber(info.estimatedRows)
  )

  private def acceptanceJson(accepted: CdcTaskAcceptance): JsObject = JsObject(
    "task"    -> view(accepted.task),
    "created" -> JsBoolean(accepted.created)
  )

  private def batchResultJson(result: CdcBatchTaskResult): JsObject = JsObject(
    "submitted"           -> JsNumber(result.submitted),
    "created"             -> JsNumber(result.created),
    "skippedNoPrimaryKey" -> JsArray(result.skippedNoPrimaryKey.map(JsString(_))),
    "tasks"               -> JsArray(result.tasks.map(acceptanceJson))
  )

  private val invalid =
    Set("INVALID_DEFINITION", "INVALID_PAGE", "INVALID_TASK_ID", "CAPTURE_NOT_CONFIGURED", "TARGET_NOT_CONFIGURED")
  private val conflicts = Set("CONFLICT", "CANCEL_NOT_PERMITTED")
  private val unavailable = Set(
    "OWNER_RELEASE_UNPROVEN",
    "CDC_PLATFORM_STOPPING",
    "CDC_PLATFORM_BUSY",
    "RELEASE_UNKNOWN",
    "STORAGE_UNAVAILABLE",
    "CDC_PLATFORM_DISABLED")

  private def failure(error: Throwable): (StatusCode, JsValue) = {
    val code = error match {
      case e: CdcPlatformException
          if invalid(e.code) || conflicts(e.code) || unavailable(e.code) || e.code == "NOT_FOUND" =>
        e.code
      case _ => "STORAGE_UNAVAILABLE"
    }
    val http =
      if (invalid(code)) StatusCodes.BadRequest
      else if (conflicts(code)) StatusCodes.Conflict
      else if (code == "NOT_FOUND") StatusCodes.NotFound
      else StatusCodes.ServiceUnavailable
    val message =
      if (invalid(code)) "Invalid CDC request parameters or capture domain"
      else if (conflicts(code)) "Request conflicts with an existing task or active operation permit"
      else if (code == "NOT_FOUND") "CDC task not found"
      else "CDC platform temporarily unavailable; retain and retry the original requestId if acceptance is uncertain"
    http -> JsObject("error" -> JsObject("code" -> JsString(code), "message" -> JsString(message)))
  }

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

  private def identifier(value: String): Unit =
    if (!value.matches("[A-Za-z0-9_-]{1,128}")) throw new CdcPlatformException("INVALID_TASK_ID")

  private def definition(value: JsValue): CdcTaskRequest = {
    val fields = value match {
      case o: JsObject => o.fields; case _ => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val required = Set("requestId", "captureId", "table", "generation", "targetTable")
    val allowed  = required + "targetId"
    if (!required.subsetOf(fields.keySet) || !fields.keySet.subsetOf(allowed))
      throw new CdcPlatformException("INVALID_DEFINITION")
    def string(name: String): String = fields(name) match {
      case JsString(v) => v
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val targetIdOpt: Option[String] = fields.get("targetId") match {
      case None | Some(JsNull) => None
      case Some(JsString(v))   => Some(v)
      case _                   => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val request = CdcTaskRequest(
      string("requestId"),
      string("captureId"),
      string("table"),
      string("generation"),
      string("targetTable"),
      targetIdOpt)
    request.validate()
    request
  }

  private def batchDefinition(value: JsValue): CdcBatchTaskRequest = {
    val fields = value match {
      case o: JsObject => o.fields
      case _           => throw new CdcPlatformException("INVALID_DEFINITION")
    }
    val allowed = Set(
      "captureId",
      "generation",
      "tablePattern",
      "tables",
      "targetPrefix",
      "targetSuffix",
      "requestPrefix",
      "targetId")
    if (!fields.keySet.subsetOf(allowed))
      throw new CdcPlatformException("INVALID_DEFINITION")

    def requiredString(name: String): String =
      fields.get(name) match {
        case Some(JsString(v)) => v
        case _                 => throw new CdcPlatformException("INVALID_DEFINITION")
      }

    def optionalString(name: String): Option[String] =
      fields.get(name) match {
        case None | Some(JsNull) => None
        case Some(JsString(v))   => Some(v)
        case _                   => throw new CdcPlatformException("INVALID_DEFINITION")
      }

    val tables: Vector[String] = fields.get("tables") match {
      case None | Some(JsNull) => Vector.empty
      case Some(JsArray(elems)) =>
        elems.map {
          case JsString(v) => v
          case _           => throw new CdcPlatformException("INVALID_DEFINITION")
        }
      case _ => throw new CdcPlatformException("INVALID_DEFINITION")
    }

    val req = CdcBatchTaskRequest(
      captureId = requiredString("captureId"),
      generation = requiredString("generation"),
      tablePattern = optionalString("tablePattern"),
      tables = tables,
      targetPrefix = optionalString("targetPrefix").getOrElse(""),
      targetSuffix = optionalString("targetSuffix").getOrElse(""),
      requestPrefix = optionalString("requestPrefix"),
      targetId = optionalString("targetId")
    )
    req.validate()
    req
  }

  private def optionalFieldFromRawJson(rawBody: String, fieldName: String): Option[String] = {
    val trimmed = Option(rawBody).map(_.trim).getOrElse("")
    if (trimmed.isEmpty) None
    else {
      val fields =
        try trimmed.parseJson.asJsObject.fields
        catch { case _: Throwable => throw new CdcPlatformException("INVALID_DEFINITION") }
      if (!fields.keySet.subsetOf(Set(fieldName)))
        throw new CdcPlatformException("INVALID_DEFINITION")
      fields.get(fieldName) match {
        case None | Some(JsNull) => None
        case Some(JsString(v))   => Some(v)
        case _                   => throw new CdcPlatformException("INVALID_DEFINITION")
      }
    }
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
              onSuccess(s.phaseCounts().recover { case _ => Map.empty[String, Long] }) { counts =>
                complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, CdcMetricsRegistry.renderPrometheus(counts)))
              }
            case _ =>
              complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, CdcMetricsRegistry.renderPrometheus()))
          }
        }
      },
      pathPrefix("api" / "v1") {
        concat(
          path("cdc-status") { get { withService(s => complete(StatusCodes.OK -> status(s.status))) } },
          path("cdc-metrics") {
            get {
              withService { s =>
                completeResult {
                  s.phaseCounts().map(counts => StatusCodes.OK -> CdcMetricsRegistry.renderJson(counts))
                }
              }
            }
          },
          path("cdc-admin" / "reclaim-legacy-tables") {
            post {
              withService { s =>
                completeResult {
                  s.reclaimLegacyTables().map { dropped =>
                    StatusCodes.OK -> JsObject(
                      "droppedCount"  -> JsNumber(dropped.size),
                      "droppedTables" -> JsArray(dropped.map(JsString(_))))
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
