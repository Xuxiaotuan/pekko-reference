package cn.xuyinyin.magic.cdc.sharedlog.store

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity

import java.sql.Connection

/**
 * Durable cancellation drain proof persisted in `pekko_capture_drain_v1`.
 *
 * State machine:
 *   `SEALED` (written atomically when K is bound)
 *     -> `DRAINED` (Worker verified T + J + deltaAfter >= requiredGroupSeq)
 *     -> `RELEASED` (target ownership released & confirmed; GC and next generation now permitted)
 */
final case class CaptureDrainRecord(
    captureId: String,
    requestId: String,
    generation: String,
    lineage: String,
    bSeq: Option[Long],
    kSeq: Long,
    kDigest: String,
    requiredGroupSeq: Long,
    mode: String,
    state: String,
    version: Long,
    executionId: Option[String],
    verifiedFloor: Long,
    releaseProofRef: Option[String],
    reason: Option[String],
    updatedAt: Long) {
  def isReleased: Boolean = state == CaptureDrainStore.StateReleased
  def isDrained: Boolean  = state == CaptureDrainStore.StateDrained || state == CaptureDrainStore.StateReleased
}

private[cdc] object CaptureDrainStore {

  val StateSealed   = "SEALED"
  val StateDrained  = "DRAINED"
  val StateReleased = "RELEASED"

  val ProofPrefixReleased          = "released:"
  val ProofPrefixRetainedPopulated = "retained-populated:"

  def isValidReleaseProof(proofRef: String): Boolean =
    proofRef != null &&
      !proofRef.endsWith(":false") &&
      ((proofRef.startsWith(ProofPrefixReleased) && proofRef.length > ProofPrefixReleased.length) ||
        (proofRef.startsWith(ProofPrefixRetainedPopulated) && proofRef.length > ProofPrefixRetainedPopulated.length))

  val ModeActiveDrain  = "ACTIVE_DRAIN"
  val ModePreInitAbort = "PREINIT_ABORT"

  private def decode(r: Map[String, String]): CaptureDrainRecord =
    CaptureDrainRecord(
      captureId = r("capture_id"),
      requestId = r("request_id"),
      generation = r("generation"),
      lineage = r("lineage"),
      bSeq = Option(r("b_seq")).map(_.toLong),
      kSeq = r("k_seq").toLong,
      kDigest = r("k_digest"),
      requiredGroupSeq = r("required_group_seq").toLong,
      mode = r("mode"),
      state = r("state"),
      version = r("version").toLong,
      executionId = Option(r("execution_id")).filter(_.nonEmpty),
      verifiedFloor = r("verified_floor").toLong,
      releaseProofRef = Option(r("release_proof_ref")).filter(_.nonEmpty),
      reason = Option(r("reason")).filter(_.nonEmpty),
      updatedAt = r("updated_at").toLong
    )

  /**
   * Idempotently seals a `SEALED` drain proof inside the same transaction that binds barrier `K`.
   * Never overwrites an already-sealed proof (preserving immutable `k_seq`, `k_digest`, and `required_group_seq`).
   */
  def sealOnK(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      requestId: String,
      generation: String,
      lineage: String,
      bSeq: Option[Long],
      kSeq: Long,
      kDigest: String,
      requiredGroupSeq: Long,
      mode: String = ModeActiveDrain,
      now: Long = System.currentTimeMillis()): CaptureDrainRecord = {
    val existing = find(jdbc, conn, captureId, requestId, generation)
    existing match {
      case Some(rec) => rec
      case None =>
        val sql =
          """INSERT INTO pekko_capture_drain_v1(
            |  capture_id, request_id, generation, lineage, b_seq, k_seq, k_digest,
            |  required_group_seq, mode, state, version, execution_id, verified_floor,
            |  release_proof_ref, reason, updated_at
            |) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, NULL, 0, NULL, NULL, ?)""".stripMargin
        jdbc.update(
          conn,
          sql,
          captureId,
          requestId,
          generation,
          lineage,
          bSeq.map(Long.box).orNull,
          kSeq,
          kDigest,
          requiredGroupSeq,
          mode,
          StateSealed,
          now)
        find(jdbc, conn, captureId, requestId, generation).get
    }
  }

  /**
   * Advances `SEALED -> DRAINED` via optimistic CAS once the Worker has proved `verifiedFloor >= requiredGroupSeq`.
   * Idempotent if already `DRAINED` or `RELEASED`.
   */
  def markDrained(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      requestId: String,
      generation: String,
      executionId: String,
      verifiedFloor: Long,
      now: Long = System.currentTimeMillis()): Option[CaptureDrainRecord] = {
    find(jdbc, conn, captureId, requestId, generation).map { current =>
      require(
        verifiedFloor >= current.requiredGroupSeq,
        s"cannot mark drain DRAINED before requiredGroupSeq=${current.requiredGroupSeq} (verifiedFloor=$verifiedFloor)")
      if (current.requiredGroupSeq > 0L) {
        require(
          Option(executionId).exists(_.trim.nonEmpty),
          s"cannot mark drain DRAINED without non-empty executionId for request=$requestId generation=$generation")
        val discoveryStatus = jdbc
          .query(conn, "SELECT discovery_status FROM pekko_capture_gc_state_v1 WHERE capture_id = ?", captureId)
          .headOption
          .flatMap(r => Option(r("discovery_status")))
          .getOrElse("UNKNOWN")
        require(
          discoveryStatus == "COMPLETE",
          s"cannot mark drain DRAINED while consumer discovery_status=$discoveryStatus != COMPLETE")
        val expectedConsumerId = CaptureConsumerIdentity.bootstrap(captureId, requestId, generation)
        val bootstrapConsumers = jdbc.query(
          conn,
          """SELECT consumer_id, observed_floor, journal_floor, journal_revision, checkpoint_id
            |FROM pekko_capture_consumers_v1
            |WHERE capture_id = ? AND subscription_id = ? AND consumer_kind = 'BOOTSTRAP'""".stripMargin,
          captureId,
          requestId)
        require(
          bootstrapConsumers.nonEmpty,
          s"cannot mark drain DRAINED without registered BOOTSTRAP consumer for request=$requestId generation=$generation")
        require(
          bootstrapConsumers.exists(_("consumer_id") == expectedConsumerId),
          s"cannot mark drain DRAINED without expected BOOTSTRAP consumer=$expectedConsumerId for request=$requestId generation=$generation")
        bootstrapConsumers.foreach { c =>
          val cid        = c("consumer_id")
          val obs        = c("observed_floor").toLong
          val jf         = c("journal_floor").toLong
          val rev        = c("journal_revision").toLong
          val checkpoint = Option(c("checkpoint_id")).map(_.trim).getOrElse("")
          require(
            obs >= current.requiredGroupSeq,
            s"cannot mark drain DRAINED while consumer=$cid observed_floor=$obs < requiredGroupSeq=${current.requiredGroupSeq}")
          require(
            jf >= current.requiredGroupSeq,
            s"cannot mark drain DRAINED while consumer=$cid verified journal_floor=$jf < requiredGroupSeq=${current.requiredGroupSeq}")
          require(
            rev > 0L && checkpoint.nonEmpty,
            s"cannot mark drain DRAINED without durable journal evidence for consumer=$cid (revision=$rev checkpoint='$checkpoint')")
        }
      }
      if (current.isDrained) {
        current
      } else {
        val sql =
          """UPDATE pekko_capture_drain_v1
            |SET state = ?,
            |    version = version + 1,
            |    execution_id = COALESCE(?, execution_id),
            |    verified_floor = CASE WHEN verified_floor < ? THEN ? ELSE verified_floor END,
            |    updated_at = ?
            |WHERE capture_id = ? AND request_id = ? AND generation = ?
            |  AND state = ? AND version = ?""".stripMargin
        jdbc.update(
          conn,
          sql,
          StateDrained,
          Option(executionId).filter(_.nonEmpty).orNull,
          verifiedFloor,
          verifiedFloor,
          now,
          captureId,
          requestId,
          generation,
          StateSealed,
          current.version)
        find(jdbc, conn, captureId, requestId, generation).get
      }
    }
  }

  /**
   * Advances `DRAINED -> RELEASED` (or `SEALED -> RELEASED` strictly for pre-init aborts with `requiredGroupSeq == 0`
   * when `allowPreInitDirect = true`) via optimistic CAS once target ownership release is durably confirmed.
   * Idempotent if already `RELEASED`.
   */
  def markReleased(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      requestId: String,
      generation: String,
      releaseProofRef: String,
      allowPreInitDirect: Boolean = false,
      now: Long = System.currentTimeMillis()): Option[CaptureDrainRecord] = {
    require(
      isValidReleaseProof(releaseProofRef),
      s"invalid or unconfirmed target ownership release proof: $releaseProofRef")
    find(jdbc, conn, captureId, requestId, generation).map { current =>
      if (current.isReleased) {
        current
      } else {
        val allowed =
          current.state == StateDrained ||
            (allowPreInitDirect && current.state == StateSealed && current.requiredGroupSeq == 0L)
        require(
          allowed,
          s"cannot mark drain RELEASED from state=${current.state} requiredGroupSeq=${current.requiredGroupSeq}")
        val sql =
          """UPDATE pekko_capture_drain_v1
            |SET state = ?,
            |    version = version + 1,
            |    release_proof_ref = ?,
            |    updated_at = ?
            |WHERE capture_id = ? AND request_id = ? AND generation = ?
            |  AND state = ? AND version = ?""".stripMargin
        jdbc.update(
          conn,
          sql,
          StateReleased,
          releaseProofRef.take(255),
          now,
          captureId,
          requestId,
          generation,
          current.state,
          current.version)
        find(jdbc, conn, captureId, requestId, generation).get
      }
    }
  }

  def find(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      requestId: String,
      generation: String): Option[CaptureDrainRecord] =
    jdbc
      .query(
        conn,
        "SELECT * FROM pekko_capture_drain_v1 WHERE capture_id = ? AND request_id = ? AND generation = ?",
        captureId,
        requestId,
        generation)
      .headOption
      .map(decode)

  def findLatestForSubscription(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String,
      requestId: String): Option[CaptureDrainRecord] =
    jdbc
      .query(
        conn,
        "SELECT * FROM pekko_capture_drain_v1 WHERE capture_id = ? AND request_id = ? ORDER BY k_seq DESC LIMIT 1",
        captureId,
        requestId)
      .headOption
      .map(decode)

  def drainStatesBySubscription(
      jdbc: FencedJdbc,
      conn: Connection,
      captureId: String): Map[(String, String), String] =
    try {
      jdbc
        .query(
          conn,
          "SELECT request_id, generation, state FROM pekko_capture_drain_v1 WHERE capture_id = ?",
          captureId)
        .map(r => (r("request_id"), r("generation")) -> r("state"))
        .toMap
    } catch {
      case _: java.sql.SQLException => Map.empty
    }
}
