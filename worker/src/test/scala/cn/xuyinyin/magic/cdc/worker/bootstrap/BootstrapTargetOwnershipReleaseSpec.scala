package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec

import java.sql.{Connection, DriverManager}
import java.util.UUID
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * Regression cover for "target ownership is never released".
 *
 * Observed on the cluster: after cancelling a benchmark task, subscribing the same table again failed with
 * `target_owner_conflict` / "target already belongs to another initialization". The cause was structural —
 * `BootstrapTarget.claim()` existed but nothing ever released the row, so every cancelled task left a
 * permanent claim in `pekko_bootstrap_targets`. Re-using a table name required manual DDL against the
 * state database, which is not something an operator should have to do.
 *
 * What must hold:
 *   1. cancelling releases the attempt's own row,
 *   2. releasing never removes a row owned by a *different* initialization (the safety boundary that makes
 *      the fix safe to ship),
 *   3. releasing twice is harmless,
 *   4. a table that was never claimed can be released without error,
 *   5. a claim left over an *empty* target can be taken over by the next initialization, because the
 *      cluster cancel path never reaches `cancelStep` and therefore never releases anything.
 */
class BootstrapTargetOwnershipReleaseSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")
  private val table = "orders"

  private def open(url: String): () => Connection = () => DriverManager.getConnection(url, "sa", "")

  private def fixture(body: (String, BootstrapRowCodec) => Unit): Unit = {
    val db  = "ownership_" + UUID.randomUUID().toString.replace("-", "")
    val url =
      s"jdbc:h2:mem:$db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val ddl =
      s"""CREATE TABLE "$table" ("id" BIGINT PRIMARY KEY, "payload" VARCHAR(32) NOT NULL)"""
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val st = c.createStatement()
      try st.execute(ddl)
      finally st.close()
    } finally c.close()
    val codec = new BootstrapRowCodec(
      """{"primaryKeyColumnNames":["id"],"columns":[{"name":"id","jdbcType":-5},{"name":"payload","jdbcType":12}]}""")
    body(url, codec)
  }

  private def rowCount(url: String): Long = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val st = c.createStatement()
      try {
        val rs = st.executeQuery("SELECT COUNT(*) FROM pekko_bootstrap_targets")
        rs.next()
        rs.getLong(1)
      } finally st.close()
    } finally c.close()
  }

  private def ownerOf(url: String): String = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val st = c.createStatement()
      try {
        val rs = st.executeQuery("SELECT bootstrap_id FROM pekko_bootstrap_targets")
        rs.next()
        rs.getString(1)
      } finally st.close()
    } finally c.close()
  }

  private def insertRow(url: String): Unit = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val st = c.createStatement()
      try st.execute(s"""INSERT INTO "$table" VALUES(1, 'x')""")
      finally st.close()
    } finally c.close()
  }

  "target ownership" should {

    "be released by the attempt that owns it, so the table can be subscribed again" in
      fixture { (url, codec) =>
        val first = new BootstrapTarget(open(url), table, codec, "boot-A", "postgres")
        first.claim()
        rowCount(url) shouldBe 1L

        first.releaseOwnership() shouldBe true
        rowCount(url) shouldBe 0L

        // The whole point: a new initialization can now claim the same table without manual DDL.
        val second = new BootstrapTarget(open(url), table, codec, "boot-B", "postgres")
        noException should be thrownBy second.claim()
        rowCount(url) shouldBe 1L
      }

    "never delete a row that a different initialization now owns" in fixture { (url, codec) =>
      val first = new BootstrapTarget(open(url), table, codec, "boot-A", "postgres")
      first.claim()

      scala.util.Using.resource(open(url)()) { c =>
        scala.util.Using.resource(c.createStatement()) { s =>
          s.executeUpdate("INSERT INTO pekko_sync_cdc_group_ledger VALUES('boot-A','id','hash','proof',1)")
          s.executeUpdate("INSERT INTO pekko_sync_cdc_group_ledger VALUES('other','id','hash','proof',1)")
        }
      }
      // A second attempt takes the target over (the takeover path `claim` already supports).
      val second = new BootstrapTarget(
        open(url),
        table,
        codec,
        "boot-B",
        "postgres",
        replacesBootstrapIdOpt = Some("boot-A"))
      second.claim()
      rowCount(url) shouldBe 1L

      scala.util.Using.resource(open(url)()) { c =>
        scala.util.Using.resource(c.createStatement()) { s =>
          val rs = s.executeQuery("SELECT subscription_id FROM pekko_sync_cdc_group_ledger")
          rs.next() shouldBe true
          rs.getString(1) shouldBe "other"
          rs.next() shouldBe false
        }
      }
      // The stale attempt must not be able to release the new owner's row.
      withClue("a cancelled attempt must not disown its successor: ") {
        first.releaseOwnership() shouldBe false
      }
      rowCount(url) shouldBe 1L
    }

    "tolerate a second release" in fixture { (url, codec) =>
      val t = new BootstrapTarget(open(url), table, codec, "boot-A", "postgres")
      t.claim()
      t.releaseOwnership() shouldBe true
      t.releaseOwnership() shouldBe false
      rowCount(url) shouldBe 0L
    }

    "reject stale direct writers after a reset, completion or ownership transfer" in fixture { (url, codec) =>
      val target = new BootstrapTarget(open(url), table, codec, "boot-A", "postgres")
      target.claim()
      target.registerDirectPlan(1L, "bounds-A")
      intercept[IllegalArgumentException](target.registerDirectPlan(1L, "bounds-B"))
      target.withDirectWriter(1L)(_ => 42) shouldBe 42
      target.resetForRescan(2)
      intercept[IllegalArgumentException](target.withDirectWriter(1L)(_ => 0))
      target.registerDirectPlan(3L, "bounds-C")
      target.sealDirectPlan(3L, "root")
      intercept[IllegalArgumentException](target.withDirectWriter(3L)(_ => 0))
      target.releaseOwnership() shouldBe true
      intercept[IllegalArgumentException](target.withDirectWriter(4L)(_ => 0))
    }

    "propagate metadata failures instead of assuming an unconstrained target" in fixture { (_, codec) =>
      val target = new BootstrapTarget(() => throw new java.sql.SQLTimeoutException("lookup timed out"),
        table, codec, "task", "postgres")
      intercept[java.sql.SQLTimeoutException](target.discoverSecondaryUniqueKeys())
    }

    "do nothing when the attempt never claimed the table" in fixture { (url, codec) =>
      val never = new BootstrapTarget(open(url), table, codec, "boot-never", "postgres")
      // Claim from someone else first, then release as the non-owner.
      new BootstrapTarget(open(url), table, codec, "boot-other", "postgres").claim()
      never.releaseOwnership() shouldBe false
      rowCount(url) shouldBe 1L
    }

    "take over a claim left by a cancelled attempt while the target is still empty" in
      fixture { (url, codec) =>
        // The cluster cancel path (kernel `stepAsync`) never calls `cancelStep`, so a cancelled task really
        // does leave its row behind. Re-using the table must not need manual DDL.
        new BootstrapTarget(open(url), table, codec, "boot-cancelled", "postgres").claim()
        rowCount(url) shouldBe 1L

        val retry = new BootstrapTarget(open(url), table, codec, "boot-retry", "postgres")
        noException should be thrownBy retry.claim()
        ownerOf(url) shouldBe "boot-retry"
      }

    "refuse to take over a claim when the target already holds rows" in fixture { (url, codec) =>
      new BootstrapTarget(open(url), table, codec, "boot-cancelled", "postgres").claim()
      insertRow(url)

      val err = intercept[IllegalArgumentException] {
        new BootstrapTarget(open(url), table, codec, "boot-retry", "postgres").claim()
      }
      err.getMessage should include("target already belongs to another initialization")
      ownerOf(url) shouldBe "boot-cancelled"
    }

    "keep the claim of a populated target on release" in fixture { (url, codec) =>
      val t = new BootstrapTarget(open(url), table, codec, "boot-A", "postgres")
      t.claim()
      insertRow(url)
      t.releaseOwnership() shouldBe false
      ownerOf(url) shouldBe "boot-A"
    }
  }
}
