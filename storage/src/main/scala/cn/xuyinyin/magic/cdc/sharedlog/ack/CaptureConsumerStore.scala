package cn.xuyinyin.magic.cdc.sharedlog.ack

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalProgressVerifier}
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureLogPartitionManager, CaptureSubscription}

import java.sql.Connection

/**
 * Per-subscription consumer watermark and garbage-collection safety store for `pekko_capture_log` (`L`).
 *
 * Enforces the `J -> L` leg of the XA-free four-domain recovery partial order (`T < J < L < D`):
 *   - **Pin-before-materialize (`protectGcAdmission`)**: Acquires the `pekko_capture_readers FOR UPDATE`
 *     head lock, records a consumer pin in `pekko_capture_gc_pins_v1`, and increments `epoch` in
 *     `pekko_capture_gc_retention_v1` so concurrent `DROP PARTITION` plans abort rather than race a
 *     newly admitted stream.
 *   - **Observation vs. Verified Retention (`projectConsumerJournal` vs. `projectBootstrapVerified`)**:
 *     Ordinary streaming ACK callbacks advance `observed_floor`, whereas physical partition reclamation
 *     relies on `journal_floor`, which is advanced ONLY inside a `REPEATABLE READ` transaction after
 *     [[BootstrapJournalProgressVerifier]] range-locks `event_journal` (`LIMIT 2 FOR SHARE` Zombie-Worker Fence)
 *     to prove no newer shard incarnation has superseded this worker.
 */
final private[cdc] class CaptureConsumerStore(
    captureId: String,
    lineage: String,
    jdbc: FencedJdbc,
    lockReaderLineage: Connection => Unit,
    findSubscription: (Connection, String) => Option[CaptureSubscription],
    frame: (Connection, Long) => Map[String, String],
    walBacked: Boolean = false) {

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  private def tx[A](f: Connection => A): A = jdbc.transactionWithGuard(lockReaderLineage)(f)

  /**
   * Acquires a GC admission pin under the same reader head lock used by log appends and GC planning
   * so newly admitted consumers or subscriptions can never have their starting log frames reclaimed.
   */
  def protectGcAdmission(c: Connection, id: String, kind: String): Unit = {
    if (jdbc
        .query(c, "SELECT 1 AS n FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pekko_capture_gc_pins_v1'")
        .nonEmpty) {
      val head = jdbc
        .query(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id=?", captureId)
        .head("next_seq")
        .toLong
      if (jdbc.update(
          c,
          "INSERT IGNORE INTO pekko_capture_gc_pins_v1 VALUES(?,?,?,?,0)",
          captureId,
          id,
          kind,
          head) == 1) {
        jdbc.update(c, "UPDATE pekko_capture_gc_retention_v1 SET epoch=epoch+1 WHERE capture_id=?", captureId)
        ()
      }
    }
  }

  /**
   * Durably registers a consumer (`WORKFLOW` or `BOOTSTRAP`) before stream materialization, verifying
   * that its requested `resume` cursor has not already fallen behind `reclaimed_before`.
   */
  def registerConsumer(consumer: String, kind: String, subscription: String, node: String, resume: Long): Unit = {
    require(
      consumer.matches("[a-f0-9]{64}") && Set("WORKFLOW", "BOOTSTRAP")(kind) && subscription.nonEmpty &&
        subscription.length <= 128 && node.nonEmpty && node.length <= 128 && resume >= 0,
      "invalid capture consumer")
    // Lock-free fast path when an active `CAPTURE_READY` subscription rematerializes an already-admitted
    // consumer: avoids taking `pekko_capture_readers FOR UPDATE` across 1,000+ waking TableActors when no
    // consumer row mutation is needed. New consumers, non-ready/orphaned rows, or fenced states fall through.
    val alreadyAdmitted = jdbc.connection { c =>
      val fastSql =
        """SELECT r.lineage AS r_lineage,
          |       g.discovery_status AS g_disc,
          |       g.barrier_status AS g_bar,
          |       s.status AS s_status,
          |       w.consumer_kind AS c_kind,
          |       w.subscription_id AS c_sub,
          |       w.source_node AS c_node,
          |       w.journal_floor AS c_floor
          |FROM pekko_capture_readers r
          |JOIN pekko_capture_gc_state_v1 g ON g.capture_id = r.capture_id
          |JOIN pekko_capture_subscriptions s ON s.capture_id = r.capture_id AND s.request_id = ?
          |JOIN pekko_capture_consumers_v1 w ON w.capture_id = r.capture_id AND w.consumer_id = ?
          |WHERE r.capture_id = ?""".stripMargin
      jdbc.query(c, fastSql, subscription, consumer, captureId).headOption.exists { row =>
        row("r_lineage") == lineage &&
        Set("UNKNOWN", "COMPLETE")(row("g_disc")) &&
        row("g_bar") == "OPEN" &&
        row("s_status") == "CAPTURE_READY" &&
        row("c_kind") == kind &&
        row("c_sub") == subscription &&
        row("c_node") == node &&
        resume >= row("c_floor").toLong
      }
    }
    if (!alreadyAdmitted) tx { c =>
      val barrier = jdbc
        .query(
          c,
          "SELECT discovery_status,barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id=? FOR UPDATE",
          captureId)
        .head
      require(
        Set("UNKNOWN", "COMPLETE")(barrier("discovery_status")) && barrier("barrier_status") == "OPEN",
        "capture consumer admission fenced")
      val existing = jdbc
        .query(
          c,
          "SELECT * FROM pekko_capture_consumers_v1 WHERE capture_id=? AND consumer_id=? FOR UPDATE",
          captureId,
          consumer)
        .headOption
      def admit(): Unit = {
        if (jdbc
            .query(c, "SELECT 1 AS n FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pekko_capture_gc_retention_v1'")
            .nonEmpty) {
          val reclaimed = jdbc
            .query(c, "SELECT reclaimed_before FROM pekko_capture_gc_retention_v1 WHERE capture_id=?", captureId)
            .head("reclaimed_before")
            .toLong
          require(
            findSubscription(c, subscription).flatMap(_.bSequence).forall(_ >= reclaimed) || resume >= reclaimed,
            "new consumer precedes protected recovery floor")
        }
        jdbc.update(
          c,
          "INSERT INTO pekko_capture_consumers_v1 VALUES(?,?,?,?,?,0,0,0,0,'')",
          captureId,
          consumer,
          kind,
          subscription,
          node)
        protectGcAdmission(c, "consumer:" + consumer, "CONSUMER")
      }

      existing match {
        case None => admit()
        case Some(row) if isOrphanedLeftover(c, row) =>
          // A row left behind by a cancelled subscription whose floor frame has since been reclaimed
          // can never be resumed or verified. Refusing admission here is what made re-subscribing a
          // previously-used table defer forever with silence, and the only recovery was a hand-written
          // DELETE. The row carries no information we could still act on, so drop and re-admit.
          logger.warn(
            "CDC capture consumer leftover released capture={} consumer={} sub={} floor={}",
            captureId,
            consumer.take(12),
            subscription.take(12),
            row("journal_floor"))
          jdbc.update(
            c,
            "DELETE FROM pekko_capture_consumers_v1 WHERE capture_id=? AND consumer_id=?",
            captureId,
            consumer)
          admit()
        case Some(r) =>
          require(
            r("consumer_kind") == kind && r("subscription_id") == subscription && r("source_node") == node &&
              resume >= r("journal_floor").toLong,
            "consumer identity or persisted Journal cursor changed")
      }
    }
  }

  /**
   * True when a persisted consumer row can no longer be honoured: its `journal_floor` points at a
   * frame that retention has removed, and the subscription it belongs to is no longer streaming.
   *
   * Both halves are required. A reclaimed floor alone is not enough — a live subscription in that
   * state is a real anomaly and must keep failing closed.
   */
  private def isOrphanedLeftover(c: Connection, row: Map[String, String]): Boolean = {
    val floor = row("journal_floor").toLong
    floor > 0L &&
    CaptureLogPartitionManager.lookupFrameRow(jdbc, c, captureId, floor).isEmpty &&
    findSubscription(c, row("subscription_id")).forall(_.status != "CAPTURE_READY")
  }

  /**
   * Projects monotonic `observed_floor` and `journal_revision` after an Actor `EventSourcedBehavior`
   * checkpoint has persisted. Rejects any regressed sequence or conflicting revision/checkpointId.
   */
  def projectConsumerJournal(
      consumer: String,
      kind: String,
      subscription: String,
      node: String,
      floor: Long,
      revision: Long,
      checkpointId: String): Unit =
    jdbc.transactionWithGuard { c =>
      val head =
        jdbc.query(c, "SELECT lineage FROM pekko_capture_readers WHERE capture_id = ?", captureId).head
      require(head("lineage") == lineage, "capture source lineage conflict")
    } { c =>
      require(
        floor >= 0 && revision >= 0 && checkpointId != null && checkpointId.length <= 128,
        "invalid consumer Journal projection")
      val shareClause = if (CaptureLogPartitionManager.isMySql(c)) " FOR SHARE" else ""
      val barrier = jdbc
        .query(c, s"SELECT barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id=?$shareClause", captureId)
        .head
      require(barrier("barrier_status") == "OPEN", "capture consumer projection fenced")
      val r = jdbc
        .query(
          c,
          "SELECT * FROM pekko_capture_consumers_v1 WHERE capture_id=? AND consumer_id=? FOR UPDATE",
          captureId,
          consumer)
        .headOption
        .getOrElse(throw new IllegalArgumentException("capture consumer not registered"))
      require(
        r("consumer_kind") == kind && r("subscription_id") == subscription && r("source_node") == node &&
          floor >= r("observed_floor").toLong && revision >= r("journal_revision").toLong,
        "consumer Journal observation regressed")
      if (revision == r("journal_revision").toLong && r("checkpoint_id").nonEmpty)
        require(
          floor == r("observed_floor").toLong && checkpointId == r("checkpoint_id"),
          "consumer Journal revision conflict")
      if (!walBacked && floor > 0 && kind == "WORKFLOW") {
        val metaRow = jdbc
          .query(
            c,
            "SELECT kind, subscription_id FROM pekko_capture_log WHERE capture_id = ? AND seq = ?",
            captureId,
            floor)
          .headOption
          .orElse(
            jdbc
              .query(
                c,
                "SELECT kind, subscription_id FROM pekko_capture_log_pinned WHERE capture_id = ? AND seq = ?",
                captureId,
                floor)
              .headOption)
          .getOrElse(throw new IllegalArgumentException(CaptureAckChainStore.MissingFrameMessage))
        require(
          metaRow("kind") == "GROUP" && metaRow("subscription_id") == subscription,
          "consumer checkpoint frame conflict")
      }
      if (!walBacked) {
        require(
          floor < jdbc
            .query(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id=?", captureId)
            .head("next_seq")
            .toLong || floor == 0,
          "consumer checkpoint beyond L")
      }
      jdbc.update(
        c,
        "UPDATE pekko_capture_consumers_v1 SET observed_floor=?,journal_revision=?,checkpoint_id=? WHERE capture_id=? AND consumer_id=?",
        floor,
        revision,
        checkpointId,
        captureId,
        consumer)
      ()
    }

  def discoveryComplete: Boolean = jdbc.connection { c =>
    jdbc
      .query(c, "SELECT discovery_status FROM pekko_capture_gc_state_v1 WHERE capture_id=?", captureId)
      .headOption
      .exists(_("discovery_status") == "COMPLETE")
  }

  /**
   * Audited transition of `pekko_capture_gc_state_v1.discovery_status` from `UNKNOWN` to `COMPLETE`.
   *
   * Acquires the reader head lock and verifies that every `CAPTURE_READY` or non-released `CAPTURE_STOPPED`
   * subscription already has a registered consumer in `pekko_capture_consumers_v1` (which is trivially satisfied
   * on a brand-new empty domain with zero subscriptions). If any active or un-released subscription lacks a
   * registered consumer, remains `UNKNOWN` (fail-closed) and returns `false`.
   */
  def tryCompleteConsumerDiscovery(): Boolean = tx { c =>
    val state = jdbc
      .query(
        c,
        "SELECT discovery_status, barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id=? FOR UPDATE",
        captureId)
      .headOption
    state match {
      case Some(s) if s("discovery_status") == "COMPLETE" => true
      case Some(s) if s("barrier_status") != "OPEN"       => false
      case Some(_) =>
        val pendingCount = jdbc
          .query(
            c,
            "SELECT COUNT(*) AS n FROM pekko_capture_subscriptions WHERE capture_id=? AND status='B_PENDING'",
            captureId)
          .head("n")
          .toInt
        val missingConsumers = jdbc
          .query(
            c,
            """SELECT COUNT(*) AS n
              |FROM pekko_capture_subscriptions s
              |LEFT JOIN pekko_capture_consumers_v1 c
              |  ON c.capture_id = s.capture_id AND c.subscription_id = s.request_id
              |LEFT JOIN pekko_capture_drain_v1 d
              |  ON d.capture_id = s.capture_id AND d.request_id = s.request_id AND d.generation = s.generation
              |WHERE s.capture_id = ?
              |  AND (s.status = 'CAPTURE_READY'
              |       OR (s.status = 'CAPTURE_STOPPED' AND COALESCE(d.state, '') <> 'RELEASED'))
              |  AND c.consumer_id IS NULL""".stripMargin,
            captureId)
          .head("n")
          .toInt
        if (pendingCount == 0 && missingConsumers == 0) {
          jdbc.update(
            c,
            "UPDATE pekko_capture_gc_state_v1 SET discovery_status = 'COMPLETE' WHERE capture_id = ?",
            captureId)
          logger.info("CDC consumer discovery audited and marked COMPLETE capture={}", captureId)
          true
        } else {
          logger.info(
            "CDC consumer discovery remains UNKNOWN capture={} pendingB={} missingConsumers={}",
            captureId,
            Int.box(pendingCount),
            Int.box(missingConsumers))
          false
        }
      case None => false
    }
  }

  /**
   * Advances `journal_floor` for physical log GC only after verifying the persisted `EventSourcedBehavior`
   * receipt inside the SAME `REPEATABLE READ` transaction (`LIMIT 2 FOR SHARE` Zombie-Worker Fence),
   * guaranteeing a stale/rebalanced worker can never advance GC past an active shard incarnation's cursor.
   */
  def projectBootstrapVerified(
      consumer: String,
      subscription: String,
      generation: String,
      definition: String,
      receipt: BootstrapJournal.PersistedProgress,
      verifier: BootstrapJournalProgressVerifier): Unit =
    jdbc.connection { c =>
      c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
      c.setAutoCommit(false)
      try {
        val head = jdbc
          .query(c, "SELECT lineage,next_seq FROM pekko_capture_readers WHERE capture_id=? FOR UPDATE", captureId)
          .head
        require(
          head("lineage") == lineage && consumer == CaptureConsumerIdentity.bootstrap(
            captureId,
            subscription,
            generation),
          "bootstrap consumer identity conflict")
        val state = jdbc
          .query(
            c,
            "SELECT discovery_status,barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id=? FOR UPDATE",
            captureId)
          .head
        require(
          state("discovery_status") == "COMPLETE" && state("barrier_status") == "OPEN",
          "verified bootstrap projection is not admitted")
        val r = jdbc
          .query(
            c,
            "SELECT * FROM pekko_capture_consumers_v1 WHERE capture_id=? AND consumer_id=? FOR UPDATE",
            captureId,
            consumer)
          .headOption
          .getOrElse(throw new IllegalArgumentException("bootstrap consumer missing"))
        require(
          r("consumer_kind") == "BOOTSTRAP" && r("subscription_id") == subscription && r("source_node") == "bootstrap",
          "bootstrap consumer registration conflict")
        verifier.verifyOn(c, receipt, captureId, subscription, definition)
        val floor = receipt.state.deltaAfter
        require(
          floor >= r("journal_floor").toLong && floor <= r("observed_floor").toLong &&
            (walBacked || floor < head("next_seq").toLong),
          "verified bootstrap Journal floor conflict")
        jdbc.update(
          c,
          "UPDATE pekko_capture_consumers_v1 SET journal_floor=? WHERE capture_id=? AND consumer_id=?",
          floor,
          captureId,
          consumer)
        c.commit()
      } catch {
        case e: Throwable =>
          try c.rollback()
          catch { case x: Throwable => e.addSuppressed(x) }
          throw e
      }
    }
}
