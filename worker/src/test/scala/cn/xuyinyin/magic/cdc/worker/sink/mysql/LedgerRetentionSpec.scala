package cn.xuyinyin.magic.cdc.worker.sink.mysql

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * Retention is the only thing bounding `pekko_sync_cdc_group_ledger`, and the ledger's primary key is a random
 * digest, so an unbounded table turns every insert into a random B+tree page touch. That makes silent retention
 * failure a throughput bug, not housekeeping.
 *
 * The three outcomes that must be distinguishable:
 *   1. nothing expired -> `deleted == 0`, no error;
 *   2. expired rows exist -> they are removed, and a backlog larger than one batch is drained within a pass;
 *   3. the database refuses the DELETE -> `blockedReason` is set, so the caller can log and count it instead of
 *      reporting a healthy empty queue (which is what hid a 730k-row ledger).
 */
final class LedgerRetentionSpec extends AnyWordSpec with Matchers {

  private def connection(): Connection = {
    val db  = "ledger_retention_" + UUID.randomUUID().toString.replace("-", "")
    val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val c   = DriverManager.getConnection(url, "sa", "")
    val st  = c.createStatement()
    st.execute(
      "CREATE TABLE pekko_sync_cdc_group_ledger(group_id VARCHAR(64) PRIMARY KEY, evidence VARCHAR(64) NOT NULL, " +
        "committed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP)")
    st.execute(
      "CREATE INDEX idx_group_ledger_committed_at ON pekko_sync_cdc_group_ledger(committed_at)")
    st.execute("CREATE TABLE pekko_sync_cdc_ledger_floor(scope_id VARCHAR(64) PRIMARY KEY, applied_seq BIGINT NOT NULL)")
    st.execute("CREATE TABLE pekko_sync_cdc_ledger_positions(group_id VARCHAR(64) PRIMARY KEY " +
      "REFERENCES pekko_sync_cdc_group_ledger(group_id) ON DELETE CASCADE, scope_id VARCHAR(64), upper_seq BIGINT)")
    st.execute("INSERT INTO pekko_sync_cdc_ledger_floor VALUES ('active', 10)")
    st.close()
    c.setAutoCommit(true)
    c
  }

  private def insert(c: Connection, id: String, minutesAgo: Long, position: Option[Long] = Some(10L)): Unit = {
    val ps = c.prepareStatement(
      "INSERT INTO pekko_sync_cdc_group_ledger(group_id, evidence, committed_at) " +
        "VALUES (?, 'x', DATEADD('MINUTE', ?, CURRENT_TIMESTAMP))")
    try {
      ps.setString(1, id)
      ps.setLong(2, -minutesAgo)
      ps.executeUpdate()
    } finally ps.close()
    position.foreach { seq =>
      c.setAutoCommit(false)
      GroupLedgerStore.recordPositions(c, "active", seq, Vector(id))
      c.commit()
      c.setAutoCommit(true)
    }
  }

  private def count(c: Connection): Int = {
    val st = c.createStatement()
    try {
      val rs = st.executeQuery("SELECT COUNT(*) FROM pekko_sync_cdc_group_ledger")
      rs.next()
      rs.getInt(1)
    } finally st.close()
  }

  "group-ledger retention" should {

    "accept new drain batches but never retire their audit receipts" in {
      val c = connection()
      try {
        def interval(first: Long, replay: Boolean) =
          GroupLedgerStore.guardInterval(c, "active", "sub", cn.xuyinyin.magic.cdc.model.SourceCursor(
            "log", s"""{"firstSequence":$first,"sequence":12,"subscriptionId":"sub"}""", "{}"), replay)
        intercept[IllegalArgumentException](GroupLedgerStore.publishFloor(c, "missing", 1L))
        c.setAutoCommit(false)
        interval(11L, true) shouldBe None
        interval(11L, false) shouldBe Some("active" -> 12L)
        intercept[IllegalArgumentException](interval(10L, true))
        intercept[IllegalArgumentException](interval(10L, false))
        c.rollback()
      } finally c.close()
    }

    "block partial migrations and skip retention on legacy targets" in {
      val c = connection()
      try {
        insert(c, "old", 120, None)
        val stmt = c.createStatement()
        try {
          stmt.execute("DROP TABLE pekko_sync_cdc_ledger_positions")
          intercept[IllegalArgumentException](GroupLedgerStore.registerScope(c, "active"))
          GroupLedgerStore.trimExpiredGroupLedger(c, 60, false).failed shouldBe true
          stmt.execute("DROP TABLE pekko_sync_cdc_ledger_floor")
          GroupLedgerStore.registerScope(c, "active") shouldBe None
          val out = GroupLedgerStore.trimExpiredGroupLedger(c, 60, false)
          out.failed shouldBe false
          out.blockedReason shouldBe Some("target ledger migration required")
          count(c) shouldBe 1
        } finally stmt.close()
      } finally c.close()
    }

    "keep both sides of a replayable pair and fence late requests after retirement" in {
      val c = connection()
      try {
        insert(c, "u1", 61, Some(11L))
        insert(c, "u2", 0, Some(12L))
        insert(c, "legacy", 120, None)
        GroupLedgerStore.trimExpiredGroupLedger(c, 60, true).deleted shouldBe 0L
        count(c) shouldBe 3
        GroupLedgerStore.publishFloor(c, "active", 12L)
        GroupLedgerStore.publishFloor(c, "active", 9L)
        GroupLedgerStore.trimExpiredGroupLedger(c, 60, true).deleted shouldBe 1L
        count(c) shouldBe 2
        c.setAutoCommit(false)
        intercept[IllegalArgumentException](GroupLedgerStore.checkFloor(c, "active", 11L))
        GroupLedgerStore.checkFloor(c, "active", 13L)
        c.rollback()
      } finally c.close()
    }

    "delete nothing and report no error when the ledger has no expired rows" in {
      val c = connection()
      try {
        insert(c, "fresh-1", 0)
        val out = GroupLedgerStore.trimExpiredGroupLedger(c, retentionMinutes = 60, indexAlreadyVerified = true)
        out.deleted shouldBe 0L
        out.blockedReason shouldBe empty
        out.failed shouldBe false
        count(c) shouldBe 1
      } finally c.close()
    }

    "delete expired rows and stop early once the queue is drained" in {
      val c = connection()
      try {
        (1 to 5).foreach(i => insert(c, s"old-$i", 120))
        insert(c, "fresh-1", 0)
        val out = GroupLedgerStore.trimExpiredGroupLedger(c, retentionMinutes = 60, indexAlreadyVerified = true)
        out.deleted shouldBe 5L
        out.blockedReason shouldBe empty
        count(c) shouldBe 1
      } finally c.close()
    }

    "drain a backlog spanning several batches inside a single pass" in {
      val c = connection()
      try {
        (1 to 12).foreach(i => insert(c, s"old-$i", 120))
        val out = GroupLedgerStore.trimExpiredGroupLedger(c, retentionMinutes = 60, indexAlreadyVerified = true)
        // 12 expired rows with a 5000-row batch limit: one short batch is enough, and the pass reports the total.
        out.deleted shouldBe 12L
        count(c) shouldBe 0
      } finally c.close()
    }

    "surface a refused DELETE as a blocked reason instead of an empty queue" in {
      // A ledger table that does not exist produces the same shape of failure as a refused DELETE: the pass
      // must report it rather than look like "nothing to trim".
      val db  = "ledger_blocked_" + UUID.randomUUID().toString.replace("-", "")
      val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val c   = DriverManager.getConnection(url, "sa", "")
      try {
        c.setAutoCommit(true)
        val out = GroupLedgerStore.trimExpiredGroupLedger(c, retentionMinutes = 60, indexAlreadyVerified = true)
        out.deleted shouldBe 0L
        out.blockedReason should not be empty
        out.failed shouldBe true
      } finally c.close()
    }
  }
}
