package cn.xuyinyin.magic.cdc.verify

import cn.xuyinyin.magic.cdc.model.{CdcOperation, MySQLCdcEnvelope, MySQLCdcGroup}
import cn.xuyinyin.magic.cdc.schema.CdcColumnProjection
import spray.json._

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * 128-bit Abelian homomorphic checksum algebra $(\{0, 1\}^{128}, \oplus)$ (`P7`).
 *
 * Algebraic properties:
 *   - **Identity**: `Zero ^ x == x`
 *   - **Commutativity & Associativity**: `(a ^ b) ^ c == c ^ (a ^ b)` (order-independent across parallel chunks!)
 *   - **Self-Inverse**: `x ^ x == Zero`
 *   - **Stream Homomorphism**: For any initial table snapshot $S(R)$ and ordered full-image log interval
 *     $E(R, V_{\text{END}}]$, $\mathcal{H}(S(V_{\text{END}})) = \mathcal{H}(S(R)) \oplus \bigoplus_{e \in E(R, V_{\text{END}}]} \Delta h(e)$.
 */
final case class XorDigest128(hi: Long, lo: Long) {
  def ^(other: XorDigest128): XorDigest128 = XorDigest128(hi ^ other.hi, lo ^ other.lo)

  def toHex: String = f"$hi%016x$lo%016x"
}

object XorDigest128 {
  val Zero: XorDigest128 = XorDigest128(0L, 0L)
}

object CdcXorHash128 {

  private val digestLocal = ThreadLocal.withInitial[MessageDigest](() => MessageDigest.getInstance("SHA-256"))

  private def normalizeScalar(v: JsValue): String = v match {
    case JsNull      => "null"
    case JsBoolean(b) => if (b) "1" else "0"
    case JsNumber(n) => n.bigDecimal.stripTrailingZeros().toPlainString
    case JsString(s) =>
      // Normalize numeric strings (`"100.00"` vs `100`) so MySQL DECIMAL-as-JsString matches JDBC BigDecimal
      scala.util
        .Try(new java.math.BigDecimal(s.trim).stripTrailingZeros().toPlainString)
        .filter(_ => s.nonEmpty && (s.charAt(0).isDigit || s.charAt(0) == '-'))
        .getOrElse("str:" + s)
    case other => other.compactPrint
  }

  /** Computes the canonical 128-bit digest of a row `JsObject` (applying `projectionOpt` when present). */
  def rowDigest(row: JsObject, projectionOpt: Option[CdcColumnProjection] = None): XorDigest128 = {
    val projected = projectionOpt.filterNot(_.isIdentity).fold(row)(_.rewriteRowObject(row, isKey = false))
    val sortedCols = projected.fields.toVector
      .map { case (k, v) => k.toLowerCase(Locale.ROOT) -> normalizeScalar(v) }
      .sortBy(_._1)

    val sb = new StringBuilder(sortedCols.size * 24)
    sortedCols.foreach { case (col, normVal) =>
      sb.append(col).append('=').append(normVal).append('|')
    }
    digest(sb.toString())
  }

  private[verify] def snapshotRow(row: JsObject, projection: Option[CdcColumnProjection]): JsObject = {
    val projected = projection.filterNot(_.isIdentity).fold(row)(_.rewriteRowObject(row, isKey = false))
    val fields = projected.fields.map { case (name, value) =>
      name.toLowerCase(Locale.ROOT) -> (value match {
        case JsBoolean(flag) => JsNumber(if (flag) 1 else 0)
        case JsNumber(n)    => JsNumber(BigDecimal(n.bigDecimal.stripTrailingZeros()))
        case other          => other
      })
    }
    JsObject(fields)
  }

  private[verify] def snapshotRowDigest(row: JsObject, projection: Option[CdcColumnProjection]): XorDigest128 =
    digest(MySQLCdcGroup.canonical(snapshotRow(row, projection)))

  private def digest(value: String): XorDigest128 = {
    val md    = digestLocal.get()
    md.reset()
    val bytes = md.digest(value.getBytes(StandardCharsets.UTF_8))
    val buf   = ByteBuffer.wrap(bytes)
    val h0    = buf.getLong()
    val l0    = buf.getLong()
    val h1    = buf.getLong()
    val l1    = buf.getLong()
    XorDigest128(h0 ^ h1, l0 ^ l1)
  }

  /**
   * Computes the homomorphic log delta $\Delta h(e) = h_{\text{before}} \oplus h_{\text{after}}$ for one envelope:
   *   - `Create / Read` : $0 \oplus h(\text{after}) = h(\text{after})$
   *   - `Delete`        : $h(\text{before}) \oplus 0 = h(\text{before})$
   *   - `Update`        : $h(\text{before}) \oplus h(\text{after})$
   */
  def envelopeDelta(env: MySQLCdcEnvelope, projectionOpt: Option[CdcColumnProjection] = None): XorDigest128 =
    env.op match {
      case CdcOperation.Create | CdcOperation.Read =>
        env.after.map(rowDigest(_, projectionOpt)).getOrElse(XorDigest128.Zero)
      case CdcOperation.Delete =>
        env.before.map(rowDigest(_, projectionOpt)).getOrElse(XorDigest128.Zero)
      case CdcOperation.Update =>
        val b = env.before.map(rowDigest(_, projectionOpt)).getOrElse(XorDigest128.Zero)
        val a = env.after.map(rowDigest(_, projectionOpt)).getOrElse(XorDigest128.Zero)
        b ^ a
    }
}
