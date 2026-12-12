package cn.xuyinyin.magic.cdc.sharedlog.ack

import cn.xuyinyin.magic.cdc.jdbc.FencedJdbc
import cn.xuyinyin.magic.cdc.model.{
  CdcOperation,
  MySQLCdcEnvelope,
  MySQLCdcGroup,
  MySQLCdcSourcePosition
}
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.testkit.STSpec
import spray.json._

import java.sql.{Connection, DriverManager}
import java.util.UUID

/**
 * Recovery has to distinguish "this chain link was reclaimed" from "this chain link is corrupt".
 *
 * Reclaiming `L` deletes whole ranges, so the immutable `ACK` parent chain acquires gaps below the
 * folded checkpoint anchor. `verifyChain` used to read the frame before consulting the anchor, so a
 * gap threw `capture proof references a missing frame` — and because subscription admission runs the
 * same verification to bind `D`, every re-subscription of that table deferred forever while the rest
 * of the capture stayed healthy.
 *
 * The rule asserted here: a gap that the anchor (or the retention floor) already attests is a
 * truncated-but-sound proof; a gap above the anchor is still fatal.
 */
class CaptureAckChainTruncationSpec extends STSpec {

  private def newH2MySqlModeDb(): () => Connection = {
    val dbName = "cdc_ack_truncation_" + UUID.randomUUID().toString.replace("-", "")
    val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  private def offsetFor(pos: Long): String =
    s"""{"offset":{"file":"mysql-bin.000001","pos":$pos,"row":1}}"""

  /** Appends `count` GROUP+ACK pairs and returns the last offset plus every ACK sequence. */
  private def buildChain(store: MySQLCaptureStore, count: Int): (String, Vector[Long]) = {
    val protocol = store.protocol
    val acks     = Vector.newBuilder[Long]
    var offset   = ""
    (1 to count).foreach { i =>
      val pos = 100L + i * 10L
      val env = MySQLCdcEnvelope(
        version = 1,
        op = CdcOperation.Create,
        key = JsObject("id" -> JsNumber(i)),
        before = None,
        after = Some(JsObject("id" -> JsNumber(i))),
        source = MySQLCdcSourcePosition(
          "cap-1",
          "shop",
          "orders",
          snapshot = false,
          Some("mysql-bin.000001"),
          Some(pos),
          Some(0),
          Some(1700000000000L + i))
      )
      val group = MySQLCdcGroup(MySQLCdcGroup.id(protocol, env), Vector("single.c" -> env))
      val gSeq  = store.append(group).get
      offset = offsetFor(pos)
      acks += store.coverSequence(offset, Vector(gSeq))
    }
    (offset, acks.result())
  }

  private def ackSeqs(open: () => Connection): Vector[Long] = {
    val conn = open()
    try {
      val rs = conn
        .createStatement()
        .executeQuery("SELECT seq FROM pekko_capture_log WHERE kind = 'ACK' ORDER BY seq ASC")
      val out = Vector.newBuilder[Long]
      try while (rs.next()) out += rs.getLong(1)
      finally rs.close()
      out.result()
    } finally conn.close()
  }

  private def deleteFrame(open: () => Connection, seq: Long): Unit = {
    val conn = open()
    try conn.createStatement().executeUpdate(s"DELETE FROM pekko_capture_log WHERE seq = $seq")
    finally conn.close()
  }

  "ACK chain verification across reclaimed ranges" should {

    "refresh the checkpoint when GC commits between the parent check and read" in {
      val open  = newH2MySqlModeDb()
      val store = new MySQLCaptureStore(open, "cap-1", "uuid-1", maxBytes = 64L * 1024 * 1024, partitionStep = 32L)
      store.initialize()
      val acks = (1 to 40).map(i => store.coverSequence(offsetFor(i.toLong)))
      val jdbc = new FencedJdbc(open)
      var reclaimed = false
      val chain = new CaptureAckChainStore(
        "cap-1",
        jdbc,
        (conn, seq) => {
          if (seq == acks(7) && !reclaimed) {
            store.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 32)._1 shouldBe 8
            reclaimed = true
          }
          jdbc.query(conn, "SELECT * FROM pekko_capture_log WHERE capture_id = ? AND seq = ?", "cap-1", seq)
            .headOption.getOrElse(throw new IllegalArgumentException(CaptureAckChainStore.MissingFrameMessage))
        },
        (_, _, _, _, _, _, _, _, _) => fail("unexpected append"),
        (_, _, _, _, _, _) => fail("unexpected reference"))
      jdbc.connection(conn => chain.verifyChain(conn, acks.last))
      reclaimed shouldBe true
    }

    "accept a chain truncated by retention instead of failing the whole capture" in {
      val open  = newH2MySqlModeDb()
      val store = new MySQLCaptureStore(open, "cap-1", "uuid-1", maxBytes = 64L * 1024 * 1024, partitionStep = 32L)
      store.initialize()
      val schema = store.rememberSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      store.register("sub-orders", "orders", "gen-1", schema.id)
      store.bind("sub-orders", CapturePointDummy.point, "{}", stop = false)

      val (lastOffset, _) = buildChain(store, 40)
      noException should be thrownBy store.verifyOffset(lastOffset)

      store.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 32, maxDeleteRows = 5000)

      // Simulate what a partition drop actually does: a contiguous range of the history disappears,
      // including the frame the checkpoint anchor points at. The surviving tail is contiguous, so the
      // walk correctly ends at the retention boundary rather than at a digest.
      val surviving = ackSeqs(open)
      surviving.size shouldBe 32
      val keepFrom = surviving.size - 5
      surviving.take(keepFrom).foreach(deleteFrame(open, _))
      ackSeqs(open).size shouldBe 5

      // Before the fix this threw `capture proof references a missing frame`, and because admission
      // runs the same verification to bind `D`, every re-subscription of the table deferred forever.
      noException should be thrownBy store.verifyOffset(lastOffset)
      store.recoveryInventory._1 shouldBe true
    }

    "still fail closed when a link above the anchor is missing" in {
      val open  = newH2MySqlModeDb()
      val store = new MySQLCaptureStore(open, "cap-1", "uuid-1", maxBytes = 64L * 1024 * 1024, partitionStep = 32L)
      store.initialize()
      val schema = store.rememberSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      store.register("sub-orders", "orders", "gen-1", schema.id)
      store.bind("sub-orders", CapturePointDummy.point, "{}", stop = false)

      val (lastOffset, _) = buildChain(store, 40)
      store.checkpointAndReclaimHistoricalAcks(retainRecentAcks = 32, maxDeleteRows = 5000)

      // Punch a hole in the middle of the *retained* window: nothing attests this region, so this is
      // genuine loss and must not be papered over.
      val surviving = ackSeqs(open)
      val victim    = surviving(surviving.size / 2)
      deleteFrame(open, victim)

      val error = intercept[IllegalArgumentException] {
        store.verifyOffset(lastOffset)
      }
      error.getMessage should include("capture proof references a missing frame")
      error.getMessage should include(s"missingSeq=$victim")
      error.getMessage should include(s"head=${surviving.last}")
      error.getMessage should include(s"checkpoint=${surviving.head}")
      error.getMessage should not include "mysql-bin"
    }
  }
}

private object CapturePointDummy {
  val point: cn.xuyinyin.magic.cdc.sharedlog.store.CapturePoint =
    cn.xuyinyin.magic.cdc.sharedlog.store.CapturePoint("mysql-bin.000001", 100L, 0)
}
