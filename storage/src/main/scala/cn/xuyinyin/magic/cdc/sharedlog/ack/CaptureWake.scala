package cn.xuyinyin.magic.cdc.sharedlog.ack

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup

/** Stable, bounded wake identities; each slot is one independently observable INSERT. */
object CaptureWake {
  val MaxAttempts = 32

  def nextAvailable(exists: Int => Boolean): Option[Int] =
    (0 until MaxAttempts).find(n => !exists(n))

  def table(capture: String): String =
    "wake:" + capture

  def generation(boot: String, slot: Int): String = {
    require(boot.matches("[A-Za-z0-9-]{1,120}") && slot >= 0 && slot < MaxAttempts)
    s"$boot.$slot"
  }

  def operation(capture: String, boot: String, slot: Int): String =
    MySQLCdcGroup.hash(s"$capture|wake|${generation(boot, slot)}")

  def decode(operation: String, table: String, generation: String): Option[(String, String)] = {
    val parts   = generation.split("\\.", -1)
    val capture = table.stripPrefix("wake:")
    val valid =
      table.startsWith("wake:") &&
        capture.matches("[A-Za-z0-9_-]{1,64}") &&
        parts.length == 2 &&
        parts(0).matches("[A-Za-z0-9-]{1,120}") &&
        parts(1).matches("0|[1-9][0-9]?") &&
        parts(1).toInt < MaxAttempts &&
        operation == operationId(capture, generation)
    if (valid) Some(capture -> parts(0)) else None
  }

  private def operationId(capture: String, generation: String): String =
    MySQLCdcGroup.hash(s"$capture|wake|$generation")
}

final case class BoundBProof(mode: String, referencedSequences: Set[Long])

/** Locally validated inputs for a subsequent ACK-chain proof; not itself a recovery proof. */
final case class CaptureBDescriptor(
    status: String,
    head: Long,
    anchor: Long,
    barrier: Option[Long],
    originalOffset: String,
    intentSeq: Long,
    intentDigest: String)
