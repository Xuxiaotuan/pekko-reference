package cn.xuyinyin.magic.cdc.sharedlog.ack

import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalProgressVerifier}
import cn.xuyinyin.magic.cdc.sharedlog.store.CaptureSubscription

import java.sql.Connection

/**
 * Manages capture consumer registration, Journal/Bootstrap retention floor
 * projection, and GC admission pin protection for MySQLCaptureStore.
 */
final private[cdc] class CaptureConsumerStore(
    captureId: String,
    lineage: String,
    connection: (Connection => Any) => Any,
    tx: (Connection => Any) => Any,
    rows: (Connection, String, Seq[Any]) => Vector[Map[String, String]],
    update: (Connection, String, Seq[Any]) => Int,
    findSubscription: (Connection, String) => Option[CaptureSubscription],
    frame: (Connection, Long) => Map[String, String]) {

  /** Same head lock as append/admission/GC: newly admitted work cannot race a deletion plan. */
  def protectGcAdmission(c: Connection, id: String, kind: String): Unit = {
    if (rows(
        c,
        "SELECT 1 AS n FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pekko_capture_gc_pins_v1'",
        Nil).nonEmpty) {
      val head =
        rows(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id=?", Seq(captureId)).head("next_seq").toLong
      if (update(
          c,
          "INSERT IGNORE INTO pekko_capture_gc_pins_v1 VALUES(?,?,?,?,0)",
          Seq(captureId, id, kind, head)) == 1)
        update(c, "UPDATE pekko_capture_gc_retention_v1 SET epoch=epoch+1 WHERE capture_id=?", Seq(captureId))
    }
  }

  /** Registration is durable before materialization. UNKNOWN history never enables GC. */
  def registerConsumer(consumer: String, kind: String, subscription: String, node: String, resume: Long): Unit = {
    tx { c =>
      require(
        consumer.matches("[a-f0-9]{64}") && Set("WORKFLOW", "BOOTSTRAP")(kind) && subscription.nonEmpty &&
          subscription.length <= 128 && node.nonEmpty && node.length <= 128 && resume >= 0,
        "invalid capture consumer")
      val barrier = rows(
        c,
        "SELECT discovery_status,barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id=? FOR UPDATE",
        Seq(captureId)).head
      require(
        Set("UNKNOWN", "COMPLETE")(barrier("discovery_status")) && barrier("barrier_status") == "OPEN",
        "capture consumer admission fenced")
      val existing = rows(
        c,
        "SELECT * FROM pekko_capture_consumers_v1 WHERE capture_id=? AND consumer_id=? FOR UPDATE",
        Seq(captureId, consumer)).headOption
      existing match {
        case None =>
          if (rows(
              c,
              "SELECT 1 AS n FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pekko_capture_gc_retention_v1'",
              Nil).nonEmpty) {
            val reclaimed =
              rows(c, "SELECT reclaimed_before FROM pekko_capture_gc_retention_v1 WHERE capture_id=?", Seq(captureId))
                .head("reclaimed_before")
                .toLong
            require(
              findSubscription(c, subscription).flatMap(_.bSequence).forall(_ >= reclaimed) || resume >= reclaimed,
              "new consumer precedes protected recovery floor")
          }
          update(
            c,
            "INSERT INTO pekko_capture_consumers_v1 VALUES(?,?,?,?,?,0,0,0,0,'')",
            Seq(captureId, consumer, kind, subscription, node))
          protectGcAdmission(c, "consumer:" + consumer, "CONSUMER")
        case Some(r) =>
          require(
            r("consumer_kind") == kind && r("subscription_id") == subscription && r("source_node") == node &&
              resume >= r("journal_floor").toLong,
            "consumer identity or persisted Journal cursor changed")
      }
    }
    ()
  }

  /** Invoke only after the corresponding Actor Journal write has acknowledged persistence. */
  def projectConsumerJournal(
      consumer: String,
      kind: String,
      subscription: String,
      node: String,
      floor: Long,
      revision: Long,
      checkpointId: String): Unit = {
    tx { c =>
      require(
        floor >= 0 && revision >= 0 && checkpointId != null && checkpointId.length <= 128,
        "invalid consumer Journal projection")
      val barrier = rows(
        c,
        "SELECT barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id=? FOR UPDATE",
        Seq(captureId)).head
      require(barrier("barrier_status") == "OPEN", "capture consumer projection fenced")
      val r = rows(
        c,
        "SELECT * FROM pekko_capture_consumers_v1 WHERE capture_id=? AND consumer_id=? FOR UPDATE",
        Seq(captureId, consumer)).headOption
        .getOrElse(throw new IllegalArgumentException("capture consumer not registered"))
      require(
        r("consumer_kind") == kind && r("subscription_id") == subscription && r("source_node") == node &&
          floor >= r("observed_floor").toLong && revision >= r("journal_revision").toLong,
        "consumer Journal observation regressed")
      if (revision == r("journal_revision").toLong && r("checkpoint_id").nonEmpty)
        require(
          floor == r("observed_floor").toLong && checkpointId == r("checkpoint_id"),
          "consumer Journal revision conflict")
      if (floor > 0 && kind == "WORKFLOW") {
        val f = frame(c, floor)
        require(f("kind") == "GROUP" && f("subscription_id") == subscription, "consumer checkpoint frame conflict")
      }
      require(
        floor < rows(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id=?", Seq(captureId))
          .head("next_seq")
          .toLong || floor == 0,
        "consumer checkpoint beyond L")
      update(
        c,
        "UPDATE pekko_capture_consumers_v1 SET observed_floor=?,journal_revision=?,checkpoint_id=? WHERE capture_id=? AND consumer_id=?",
        Seq(floor, revision, checkpointId, captureId, consumer))
    // Observation is not a Journal proof: retention floors remain zero until verified from persisted events.
    }
    ()
  }

  def discoveryComplete: Boolean = connection { c =>
    rows(c, "SELECT discovery_status FROM pekko_capture_gc_state_v1 WHERE capture_id=?", Seq(captureId)).headOption
      .exists(_("discovery_status") == "COMPLETE")
  }.asInstanceOf[Boolean]

  /** The event is read and range-locked in this same transaction before moving a retention floor. */
  def projectBootstrapVerified(
      consumer: String,
      subscription: String,
      generation: String,
      definition: String,
      receipt: BootstrapJournal.PersistedProgress,
      verifier: BootstrapJournalProgressVerifier): Unit = {
    connection { c =>
      c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
      c.setAutoCommit(false)
      try {
        val head = rows(
          c,
          "SELECT lineage,next_seq FROM pekko_capture_readers WHERE capture_id=? FOR UPDATE",
          Seq(captureId)).head
        require(
          head("lineage") == lineage && consumer == CaptureConsumerIdentity.bootstrap(
            captureId,
            subscription,
            generation),
          "bootstrap consumer identity conflict")
        val state = rows(
          c,
          "SELECT discovery_status,barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id=? FOR UPDATE",
          Seq(captureId)).head
        require(
          state("discovery_status") == "COMPLETE" && state("barrier_status") == "OPEN",
          "verified bootstrap projection is not admitted")
        val r = rows(
          c,
          "SELECT * FROM pekko_capture_consumers_v1 WHERE capture_id=? AND consumer_id=? FOR UPDATE",
          Seq(captureId, consumer)).headOption
          .getOrElse(throw new IllegalArgumentException("bootstrap consumer missing"))
        require(
          r("consumer_kind") == "BOOTSTRAP" && r("subscription_id") == subscription && r("source_node") == "bootstrap",
          "bootstrap consumer registration conflict")
        verifier.verifyOn(c, receipt, captureId, subscription, definition)
        val floor = receipt.state.deltaAfter
        require(
          floor >= r("journal_floor").toLong && floor <= r("observed_floor").toLong && floor < head("next_seq").toLong,
          "verified bootstrap Journal floor conflict")
        update(
          c,
          "UPDATE pekko_capture_consumers_v1 SET journal_floor=? WHERE capture_id=? AND consumer_id=?",
          Seq(floor, captureId, consumer))
        c.commit()
      } catch {
        case e: Throwable =>
          try c.rollback()
          catch { case x: Throwable => e.addSuppressed(x) }
          throw e
      }
    }
    ()
  }
}
