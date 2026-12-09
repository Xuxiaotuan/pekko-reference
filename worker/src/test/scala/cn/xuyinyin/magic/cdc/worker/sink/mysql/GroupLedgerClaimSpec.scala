package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.model.{
  CdcCaptureCursor,
  CdcExecutionException,
  ExecutionFailure,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol,
  MySQLCdcSourcePosition
}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * Regression suite for the optimistic ledger claim used by the incremental apply path.
 *
 * The apply engine used to read `pekko_sync_cdc_group_ledger` on every batch in order to de-duplicate
 * replayed groups. That ledger table is append-only and unbounded, so the read became the dominant
 * per-batch cost. `GroupLedgerStore.claimNewGroups` now inserts first and only reads when the database
 * reports a duplicate key. These tests pin the three outcomes that matter:
 *   1. Fresh groups are claimed exactly once and their ledger rows exist.
 *   2. A replay with identical evidence claims nothing and raises nothing.
 *   3. A replay carrying different evidence fails closed with `ProtocolConflict`.
 */
final class GroupLedgerClaimSpec extends AnyWordSpec with Matchers {

  private val protocol = MySQLCdcGroupProtocol("sub-1", "g1", "uuid-1")

  private def connection(): Connection = {
    val dbName = "ledger_claim_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val cn     = DriverManager.getConnection(url, "sa", "")
    val st     = cn.createStatement()
    st.execute(
      "CREATE TABLE pekko_sync_cdc_group_ledger(group_id CHAR(64) PRIMARY KEY, evidence LONGTEXT NOT NULL, " +
        "committed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL)")
    st.close()
    cn.setAutoCommit(false)
    cn
  }

  private def group(id: String): MySQLCdcGroup = {
    val envelope = MySQLCdcEnvelope(
      version = 1,
      op = cn.xuyinyin.magic.cdc.model.CdcOperation.Create,
      key = spray.json.JsObject.empty,
      before = None,
      after = None,
      source = MySQLCdcSourcePosition(
        "primary",
        "db",
        "t",
        snapshot = false,
        file = Some("binlog.000001"),
        position = Some(100L + id.hashCode.toLong.abs % 1000L),
        row = Some(0),
        eventTimestampMillis = None))
    MySQLCdcGroup(MySQLCdcGroup.id(protocol, envelope), Vector("single.c" -> envelope))
  }

  private def entry(id: String, evidence: String) = (group(id), evidence, Vector.empty[PlannedEvent])

  private def ledgerRows(cn: Connection): Int = {
    val st = cn.createStatement()
    try {
      val rs = st.executeQuery("SELECT COUNT(*) FROM pekko_sync_cdc_group_ledger")
      rs.next()
      rs.getInt(1)
    } finally st.close()
  }

  "optimistic group claim" should {
    "claim every fresh group in one insert without a de-duplication read" in {
      val cn = connection()
      try {
        val claimed = GroupLedgerStore.claimNewGroups(cn, Vector(entry("g-a", "e-a"), entry("g-b", "e-b")))
        cn.commit()

        claimed.map(_._1.groupId).toSet shouldBe Set(group("g-a").groupId, group("g-b").groupId)
        ledgerRows(cn) shouldBe 2
      } finally cn.close()
    }

    "claim nothing on a replay whose evidence is identical" in {
      val cn = connection()
      try {
        GroupLedgerStore.claimNewGroups(cn, Vector(entry("g-a", "e-a")))
        cn.commit()

        val replayed = GroupLedgerStore.claimNewGroups(cn, Vector(entry("g-a", "e-a")))
        cn.commit()

        replayed shouldBe empty
        ledgerRows(cn) shouldBe 1
      } finally cn.close()
    }

    "claim only the groups that are actually new inside a partially replayed batch" in {
      val cn = connection()
      try {
        GroupLedgerStore.claimNewGroups(cn, Vector(entry("g-a", "e-a")))
        cn.commit()

        val claimed = GroupLedgerStore.claimNewGroups(
          cn,
          Vector(entry("g-a", "e-a"), entry("g-c", "e-c")))
        cn.commit()

        claimed.map(_._1.groupId) shouldBe Vector(group("g-c").groupId)
        ledgerRows(cn) shouldBe 2
      } finally cn.close()
    }

    "fail closed when a replay carries different evidence for the same group" in {
      val cn = connection()
      try {
        GroupLedgerStore.claimNewGroups(cn, Vector(entry("g-a", "e-a")))
        cn.commit()

        val error = intercept[CdcExecutionException] {
          GroupLedgerStore.claimNewGroups(cn, Vector(entry("g-a", "e-a-tampered")))
        }
        error.failure.code shouldBe ExecutionFailure.ProtocolConflict
      } finally cn.close()
    }

    "accept a pre-digest ledger row whose verbatim payload hashes to the expected digest" in {
      val legacyPayload = s"""{"group":{},"identity":{},"targetTable":"t"}"""
      val digest        = MySQLCdcGroup.hash(legacyPayload)
      GroupLedgerStore.evidenceMatches(legacyPayload, digest) shouldBe true
      GroupLedgerStore.evidenceMatches(digest, digest) shouldBe true
      GroupLedgerStore.evidenceMatches(legacyPayload, MySQLCdcGroup.hash("other")) shouldBe false
    }
  }
}
