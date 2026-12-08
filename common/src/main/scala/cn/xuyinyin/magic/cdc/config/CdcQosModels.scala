package cn.xuyinyin.magic.cdc.config

import cn.xuyinyin.magic.cdc.model.CborSerializable
import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection
import spray.json._

/**
 * Dynamic source-protection and replication rate-limiting policy (`P1` three-tier QoS).
 *
 * Valid `scope` hierarchy:
 *   - `"task:<taskId>"`       : fine-grained cap for one subscribed table (`64`-hex `taskId` or request alias)
 *   - `"capture:<captureId>"` : shared source-instance cap across all tables of one capture domain
 *   - `"global"`              : cluster-wide total throughput ceiling
 *
 * A limit value of `0L` denotes unlimited capacity for that dimension.
 */
final case class CdcQosPolicy(
    scope: String,
    maxSnapshotRowsPerSec: Long = 0L,
    maxSnapshotBytesPerSec: Long = 0L,
    maxStreamRowsPerSec: Long = 0L,
    updatedAt: Long = 0L)
    extends CborSerializable {

  def validate(): Unit = {
    if (scope == null || !CdcQosPolicy.isValidScope(scope))
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (maxSnapshotRowsPerSec < 0L || maxSnapshotBytesPerSec < 0L || maxStreamRowsPerSec < 0L)
      throw new CdcPlatformException("INVALID_DEFINITION")
  }

  def isUnlimited: Boolean =
    maxSnapshotRowsPerSec <= 0L && maxSnapshotBytesPerSec <= 0L && maxStreamRowsPerSec <= 0L

  def toJson: JsObject = JsObject(
    "scope"                  -> JsString(scope),
    "maxSnapshotRowsPerSec"  -> JsNumber(maxSnapshotRowsPerSec),
    "maxSnapshotBytesPerSec" -> JsNumber(maxSnapshotBytesPerSec),
    "maxStreamRowsPerSec"    -> JsNumber(maxStreamRowsPerSec),
    "updatedAt"              -> JsNumber(updatedAt)
  )
}

object CdcQosPolicy {
  private val GlobalScope  = "global"
  private val CaptureScope = "^capture:[A-Za-z0-9_-]{1,64}$".r
  private val TaskScope    = "^task:[A-Za-z0-9_-]{1,96}$".r

  def isValidScope(scope: String): Boolean =
    scope == GlobalScope || CaptureScope.matches(scope) || TaskScope.matches(scope)
}

/**
 * Database-level regex auto-routing & automatic target-table provisioning rule (`P2`).
 */
final case class CdcAutoRouteRule(
    routeId: String,
    captureId: String,
    tablePattern: String,
    targetPrefix: String = "",
    targetSuffix: String = "",
    targetId: Option[String] = None,
    columnProjection: Option[CdcColumnProjection] = None,
    autoCreateTarget: Boolean = true,
    enabled: Boolean = true,
    createdAt: Long = 0L) {

  def validate(): Unit = {
    def valid(v: String, pat: String): Boolean = v != null && v.matches(pat)
    if (!valid(routeId, "[A-Za-z0-9_-]{1,64}") || !valid(captureId, "[A-Za-z0-9_-]{1,64}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (!targetPrefix.matches("[A-Za-z0-9_]{0,32}") || !targetSuffix.matches("[A-Za-z0-9_]{0,32}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (targetId.exists(tid => !valid(tid, "[A-Za-z0-9_-]{1,64}")))
      throw new CdcPlatformException("INVALID_DEFINITION")
    if (tablePattern == null || tablePattern.trim.isEmpty || tablePattern.length > 256)
      throw new CdcPlatformException("INVALID_DEFINITION")
    try java.util.regex.Pattern.compile(tablePattern)
    catch { case _: java.util.regex.PatternSyntaxException => throw new CdcPlatformException("INVALID_DEFINITION") }
  }

  def targetTableFor(sourceTable: String): String = {
    val candidate = s"$targetPrefix$sourceTable$targetSuffix"
    if (!candidate.matches("[A-Za-z_][A-Za-z0-9_]{0,127}"))
      throw new CdcPlatformException("INVALID_DEFINITION")
    candidate
  }

  def toJson: JsObject = {
    val base = Map[String, JsValue](
      "routeId"          -> JsString(routeId),
      "captureId"        -> JsString(captureId),
      "tablePattern"     -> JsString(tablePattern),
      "targetPrefix"     -> JsString(targetPrefix),
      "targetSuffix"     -> JsString(targetSuffix),
      "targetId"         -> targetId.fold[JsValue](JsNull)(JsString(_)),
      "autoCreateTarget" -> JsBoolean(autoCreateTarget),
      "enabled"          -> JsBoolean(enabled),
      "createdAt"        -> JsNumber(createdAt)
    )
    val all = columnProjection.filterNot(_.isIdentity).fold(base)(p => base.updated("columnProjection", p.toJson))
    JsObject(all)
  }
}
