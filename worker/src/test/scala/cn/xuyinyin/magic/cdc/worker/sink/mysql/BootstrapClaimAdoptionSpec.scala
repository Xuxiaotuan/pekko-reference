package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.algebra.CoalescePhase
import cn.xuyinyin.magic.cdc.model.{
  BatchCommitResult,
  BatchId,
  CdcOperation,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol,
  MySQLCdcSourcePosition,
  SourceBatch,
  SourceCursor
}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec

import java.sql.{Connection, DriverManager}
import java.util.UUID
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}
import spray.json._

/**
 * A capture failover used to leave tables permanently `PAUSED` on
 * `bootstrap replay target claim missing or changed`.
 *
 * The cause was not the failover: this sink is bound as **the tail sink** as well as the bootstrap
 * replay sink, so `beforeTargetWrite` re-asserts the `pekko_bootstrap_targets` row on every single
 * incremental batch. Once that row was gone - an operator cleanup, a released subscription, a target
 * restored from backup - every batch failed the assertion and the actor paused forever, even though
 * the journal, the target data and the task's `initializationEvidence` were all intact.
 *
 * An absent row cannot mean "another task owns this target"; it means nobody does. These tests pin
 * that distinction: absent + streaming adopts, absent + replaying still refuses, and a present row
 * owned by another initialization stays fatal.
 */
class BootstrapClaimAdoptionSpec extends AnyWordSpec with Matchers {
  private implicit val ec: ExecutionContext = ExecutionContext.global

  private val schema =
    """{"primaryKeyColumnNames":["id"],"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"},{"name":"label","jdbcType":12,"typeName":"VARCHAR"}]}"""

  private def withTarget(test: (String, BootstrapReplaySink, MySQLCdcApplyConfig, String, String) => Unit): Unit = {
    val suffix = UUID.randomUUID().toString.replace("-", "").take(12)
    val table  = "claim_adopt_" + suffix
    val boot   = "boot_" + suffix
    val url    = s"jdbc:h2:mem:claim_$suffix;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    def open(): Connection = DriverManager.getConnection(url, "sa", "")
    val setup = open()
    try {
      val st = setup.createStatement()
      st.execute(
        "CREATE TABLE pekko_bootstrap_targets(target_key CHAR(64) PRIMARY KEY, bootstrap_id VARCHAR(128) NOT NULL, table_name VARCHAR(128) NOT NULL, schema_id CHAR(64) NOT NULL)")
      st.execute(
        "CREATE TABLE pekko_sync_cdc_group_ledger(group_id CHAR(64) PRIMARY KEY, evidence LONGTEXT NOT NULL, committed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL)")
      st.execute(s"CREATE TABLE `$table`(id BIGINT PRIMARY KEY, label VARCHAR(64))")
      st.close()
    } finally setup.close()
    val config =
      MySQLCdcApplyConfig("127.0.0.1", 3306, "public", table, "sa", "", coalescePhase = CoalescePhase.Streaming)
    val sink = new BootstrapReplaySink(_ => open())
    test(url, sink, config, table, boot)
  }

  private def batch(table: String, boot: String, n: Int): SourceBatch = {
    val codec     = new BootstrapRowCodec(schema)
    val connector = "capture_" + table
    val env = MySQLCdcEnvelope(
      1,
      CdcOperation.Create,
      JsObject("id" -> JsNumber(n)),
      None,
      Some(JsObject("id" -> JsNumber(n), "label" -> JsString("row-" + n))),
      MySQLCdcSourcePosition(
        connector,
        "source_db",
        "orders",
        false,
        Some("binlog.000001"),
        Some(100L + n),
        Some(0),
        None))
    val protocol = MySQLCdcGroupProtocol(boot, "g1", "source-lineage")
    val identity = MySQLCdcGroup.canonical(
      JsObject(
        "version"           -> JsNumber(2),
        "connectorId"       -> JsString(connector),
        "database"          -> JsString("source_db"),
        "table"             -> JsString("orders"),
        "primaryKey"        -> JsString("id"),
        "schemaFingerprint" -> JsString(codec.schemaId),
        "groupProtocol"     -> protocol.json,
        "columns" -> JsArray(
          Vector(
            JsObject("name" -> JsString("id"), "jdbcType" -> JsNumber(-5), "typeName" -> JsString("BIGINT")),
            JsObject("name" -> JsString("label"), "jdbcType" -> JsNumber(12), "typeName" -> JsString("VARCHAR"))))))
    val group     = MySQLCdcGroup(MySQLCdcGroup.id(protocol, env), Vector("single.c" -> env))
    val partition = "mysql-cdc:" + connector
    SourceBatch(
      "source",
      partition,
      n.toLong,
      BatchId.sha256("execution", "source", partition, n.toLong),
      SourceCursor(MySQLCdcGroupProtocol.CursorKind, "{}", identity),
      Vector(group.canonicalJson))
  }

  private def commit(
      sink: BootstrapReplaySink,
      config: MySQLCdcApplyConfig,
      boot: String,
      b: SourceBatch): BatchCommitResult =
    Await.result(sink.commitBatchConfigured(config, boot, "exec", b, b.rows, _ => ()), 20.seconds)

  /** Flattens the cause chain: the JDBC engine wraps the assertion in its own exception type. */
  private def messages(t: Throwable): String = {
    val sb             = new StringBuilder
    var cur: Throwable = t
    var guard          = 0
    while (cur != null && guard < 8) {
      sb.append(cur.getMessage).append(" | ")
      cur = cur.getCause
      guard += 1
    }
    sb.toString
  }

  private def putClaim(url: String, table: String, bootstrapId: String, schemaId: String): Unit = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val ps = c.prepareStatement("INSERT INTO pekko_bootstrap_targets VALUES(?,?,?,?)")
      try {
        ps.setString(1, MySQLCdcGroup.hash(table))
        ps.setString(2, bootstrapId)
        ps.setString(3, table)
        ps.setString(4, schemaId)
        ps.executeUpdate()
      } finally ps.close()
    } finally c.close()
  }

  private def deleteClaims(url: String): Unit = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val st = c.createStatement()
      try st.executeUpdate("DELETE FROM pekko_bootstrap_targets")
      finally st.close()
    } finally c.close()
  }

  private def claim(url: String, table: String): Vector[(String, String)] = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val ps = c.prepareStatement("SELECT bootstrap_id, schema_id FROM pekko_bootstrap_targets WHERE target_key=?")
      try {
        ps.setString(1, MySQLCdcGroup.hash(table))
        val r  = ps.executeQuery()
        val vb = Vector.newBuilder[(String, String)]
        try while (r.next()) vb += (r.getString(1) -> r.getString(2))
        finally r.close()
        vb.result()
      } finally ps.close()
    } finally c.close()
  }

  "a streaming batch" should {
    "commit when the claim is present" in withTarget { (url, sink, config, table, boot) =>
      val codec = new BootstrapRowCodec(schema)
      putClaim(url, table, boot, codec.schemaId)
      commit(sink, config, boot, batch(table, boot, 1))
      claim(url, table) shouldBe Vector(boot -> codec.schemaId)
    }

    "re-adopt an absent claim instead of pausing the table forever" in withTarget { (url, sink, config, table, boot) =>
      val codec = new BootstrapRowCodec(schema)
      putClaim(url, table, boot, codec.schemaId)
      deleteClaims(url)
      claim(url, table) shouldBe empty

      // Before the fix this threw `bootstrap replay target claim missing or changed` and the actor
      // went to PAUSED with no way out: every retry hit the same assertion.
      commit(sink, config, boot, batch(table, boot, 2))

      claim(url, table) shouldBe Vector(boot -> codec.schemaId)
    }

    "keep refusing an absent claim while bootstrap replay is still in progress" in withTarget {
      (url, sink, config, table, boot) =>
        // No claim at all: the genuine "nobody ever initialized this, or somebody else is about to"
        // case. Adopting here would let two concurrent bootstraps interleave writes.
        val replaying = config.copy(coalescePhase = CoalescePhase.Replaying)
        val error     = intercept[Exception](commit(sink, replaying, boot, batch(table, boot, 3)))
        messages(error) should include("claim missing or changed")
        claim(url, table) shouldBe empty
    }

    "still reject a claim that belongs to another initialization" in withTarget { (url, sink, config, table, boot) =>
      val codec = new BootstrapRowCodec(schema)
      putClaim(url, table, "boot_someone_else", codec.schemaId)
      val error = intercept[Exception](commit(sink, config, boot, batch(table, boot, 4)))
      messages(error) should include("claim missing or changed")
      // The foreign claim must survive untouched - adopting over it would steal a live target.
      claim(url, table) shouldBe Vector("boot_someone_else" -> codec.schemaId)
    }
  }
}
