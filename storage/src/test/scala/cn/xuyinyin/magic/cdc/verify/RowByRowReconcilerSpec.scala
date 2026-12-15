package cn.xuyinyin.magic.cdc.verify

import cn.xuyinyin.magic.cdc.verify.RowByRowReconciler._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.sql.{Connection, DriverManager, Timestamp}
import java.util.UUID
import scala.util.Using

final class RowByRowReconcilerSpec extends AnyWordSpec with Matchers {

  Class.forName("org.h2.Driver")

  private def newMysqlH2Pair(prefix: String): (() => Connection, () => Connection) = {
    val suffix = UUID.randomUUID().toString.replace("-", "")
    val srcUrl = s"jdbc:h2:mem:${prefix}_src_$suffix;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val tgtUrl = s"jdbc:h2:mem:${prefix}_tgt_$suffix;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    (() => DriverManager.getConnection(srcUrl, "sa", ""), () => DriverManager.getConnection(tgtUrl, "sa", ""))
  }

  private def createDiverseSchema(conn: Connection, table: String, decimalScale: Int): Unit =
    Using.resource(conn.createStatement()) { st =>
      st.execute(
        s"""CREATE TABLE $table (
           |  id BIGINT NOT NULL PRIMARY KEY,
           |  label VARCHAR(64),
           |  amount DECIMAL(14, $decimalScale),
           |  created_at DATETIME(3),
           |  payload VARBINARY(32),
           |  active BOOLEAN
           |)""".stripMargin
      )
      ()
    }

  private def insertDiverseRow(
      conn: Connection,
      table: String,
      id: Long,
      label: Option[String],
      amount: Option[String],
      createdAt: Option[String],
      payload: Option[Array[Byte]],
      active: Option[Boolean]): Unit =
    Using.resource(
      conn.prepareStatement(
        s"INSERT INTO $table (id, label, amount, created_at, payload, active) VALUES (?, ?, ?, ?, ?, ?)"
      )
    ) { ps =>
      ps.setLong(1, id)
      label match {
        case Some(v) => ps.setString(2, v)
        case None    => ps.setNull(2, java.sql.Types.VARCHAR)
      }
      amount match {
        case Some(v) => ps.setBigDecimal(3, new java.math.BigDecimal(v))
        case None    => ps.setNull(3, java.sql.Types.DECIMAL)
      }
      createdAt match {
        case Some(v) => ps.setTimestamp(4, Timestamp.valueOf(v))
        case None    => ps.setNull(4, java.sql.Types.TIMESTAMP)
      }
      payload match {
        case Some(v) => ps.setBytes(5, v)
        case None    => ps.setNull(5, java.sql.Types.VARBINARY)
      }
      active match {
        case Some(v) => ps.setBoolean(6, v)
        case None    => ps.setNull(6, java.sql.Types.BOOLEAN)
      }
      ps.executeUpdate()
      ()
    }

  private def seedIdenticalFixtures(openSrc: () => Connection, openTgt: () => Connection): Unit = {
    val rows = Vector(
      (1L, Some("alpha"), Some("129.50"), Some("2026-06-01 10:15:30.125"), Some(Array[Byte](0x00, 0x0f, 0x7a, -1)), Some(true)),
      (2L, Some(""), Some("0.00"), Some("2026-06-01 10:15:31.000"), Some(Array.emptyByteArray), Some(false)),
      (10L, None, Some("1000.25"), Some("2026-06-02 00:00:00.500"), None, None),
      (100L, Some("omega"), Some("42.10"), Some("2026-06-03 23:59:59.000"), Some(Array[Byte](0xde.toByte, 0xad.toByte)), Some(true))
    )
    Using.resource(openSrc()) { c =>
      createDiverseSchema(c, "orders_src", decimalScale = 2)
      rows.foreach { case (id, l, a, ts, p, act) => insertDiverseRow(c, "orders_src", id, l, a, ts, p, act) }
    }
    Using.resource(openTgt()) { c =>
      // Use scale 4 on target DECIMAL to verify canonical BigDecimal scale normalization (e.g. 129.50 == 129.5000).
      createDiverseSchema(c, "orders_tgt", decimalScale = 4)
      rows.foreach { case (id, l, a, ts, p, act) => insertDiverseRow(c, "orders_tgt", id, l, a, ts, p, act) }
    }
  }

  "RowByRowReconciler (B1.2)" should {
    "match identical tables across diverse SQL types including NULL, empty string, DECIMAL scale, VARBINARY, DATETIME, and BOOLEAN" in {
      val (openSrc, openTgt) = newMysqlH2Pair("exact")
      seedIdenticalFixtures(openSrc, openTgt)

      val result = RowByRowReconciler.reconcile(
        openSource = openSrc,
        sourceTable = "orders_src",
        openTarget = openTgt,
        targetTable = "orders_tgt",
        options = ReconcileOptions(fetchSize = 2, runId = Some("run-exact-1"), cutMarker = Some("F:42"))
      )

      result.matched shouldBe true
      result.sourceRowCount shouldBe 4L
      result.targetRowCount shouldBe 4L
      result.missingInTargetCount shouldBe 0L
      result.extraInTargetCount shouldBe 0L
      result.fieldMismatchCount shouldBe 0L
      result.firstDiff shouldBe None
      result.sampleDiffs shouldBe empty
      result.primaryKeyColumns shouldBe Vector("id")
    }

    "detect a negative control with a missing row in target" in {
      val (openSrc, openTgt) = newMysqlH2Pair("missing")
      seedIdenticalFixtures(openSrc, openTgt)

      Using.resource(openTgt()) { c =>
        Using.resource(c.createStatement())(_.executeUpdate("DELETE FROM orders_tgt WHERE id = 10"))
      }

      val result = RowByRowReconciler.reconcile(openSrc, "orders_src", openTgt, "orders_tgt")

      result.matched shouldBe false
      result.sourceRowCount shouldBe 4L
      result.targetRowCount shouldBe 3L
      result.missingInTargetCount shouldBe 1L
      result.extraInTargetCount shouldBe 0L
      result.fieldMismatchCount shouldBe 0L
      result.firstDiff shouldBe Some(MissingInTarget("id=10"))
      result.sampleDiffs shouldBe Vector(MissingInTarget("id=10"))
    }

    "detect a negative control with an extra row in target" in {
      val (openSrc, openTgt) = newMysqlH2Pair("extra")
      seedIdenticalFixtures(openSrc, openTgt)

      Using.resource(openTgt()) { c =>
        insertDiverseRow(
          c,
          "orders_tgt",
          id = 50L,
          label = Some("rogue"),
          amount = Some("99.99"),
          createdAt = Some("2026-06-04 12:00:00.000"),
          payload = None,
          active = Some(true)
        )
      }

      val result = RowByRowReconciler.reconcile(openSrc, "orders_src", openTgt, "orders_tgt")

      result.matched shouldBe false
      result.sourceRowCount shouldBe 4L
      result.targetRowCount shouldBe 5L
      result.missingInTargetCount shouldBe 0L
      result.extraInTargetCount shouldBe 1L
      result.fieldMismatchCount shouldBe 0L
      result.firstDiff shouldBe Some(ExtraInTarget("id=50"))
      result.sampleDiffs shouldBe Vector(ExtraInTarget("id=50"))
    }

    "detect a negative control with a field value mismatch and report exact column and values" in {
      val (openSrc, openTgt) = newMysqlH2Pair("field_mismatch")
      seedIdenticalFixtures(openSrc, openTgt)

      Using.resource(openTgt()) { c =>
        Using.resource(c.createStatement())(_.executeUpdate("UPDATE orders_tgt SET amount = 129.51 WHERE id = 1"))
      }

      val result = RowByRowReconciler.reconcile(openSrc, "orders_src", openTgt, "orders_tgt")

      result.matched shouldBe false
      result.sourceRowCount shouldBe 4L
      result.targetRowCount shouldBe 4L
      result.missingInTargetCount shouldBe 0L
      result.extraInTargetCount shouldBe 0L
      result.fieldMismatchCount shouldBe 1L
      result.firstDiff shouldBe Some(
        FieldMismatch(
          pk = "id=1",
          column = "amount",
          sourceVal = SqlValue("129.5", "number"),
          targetVal = SqlValue("129.51", "number")
        )
      )
    }

    "strictly distinguish SQL NULL from empty string in both directions" in {
      val (openSrc, openTgt) = newMysqlH2Pair("null_vs_empty")
      seedIdenticalFixtures(openSrc, openTgt)

      // Direction 1: source has empty string "" (id=2), target mutated to NULL.
      Using.resource(openTgt()) { c =>
        Using.resource(c.createStatement())(_.executeUpdate("UPDATE orders_tgt SET label = NULL WHERE id = 2"))
      }
      val r1 = RowByRowReconciler.reconcile(openSrc, "orders_src", openTgt, "orders_tgt")
      r1.matched shouldBe false
      r1.fieldMismatchCount shouldBe 1L
      r1.firstDiff shouldBe Some(
        FieldMismatch(
          pk = "id=2",
          column = "label",
          sourceVal = SqlValue("", "string"),
          targetVal = SqlNull
        )
      )

      // Restore id=2 and test Direction 2: source has NULL (id=10), target mutated to empty string "".
      Using.resource(openTgt()) { c =>
        Using.resource(c.createStatement()) { st =>
          st.executeUpdate("UPDATE orders_tgt SET label = '' WHERE id = 2")
          st.executeUpdate("UPDATE orders_tgt SET label = '' WHERE id = 10")
        }
      }
      val r2 = RowByRowReconciler.reconcile(openSrc, "orders_src", openTgt, "orders_tgt")
      r2.matched shouldBe false
      r2.fieldMismatchCount shouldBe 1L
      r2.firstDiff shouldBe Some(
        FieldMismatch(
          pk = "id=10",
          column = "label",
          sourceVal = SqlNull,
          targetVal = SqlValue("", "string")
        )
      )
    }

    "serialize structured reconciliation results to parseable diff.json" in {
      val (openSrc, openTgt) = newMysqlH2Pair("json_export")
      seedIdenticalFixtures(openSrc, openTgt)

      Using.resource(openTgt()) { c =>
        Using.resource(c.createStatement())(_.executeUpdate("UPDATE orders_tgt SET label = 'drifted' WHERE id = 100"))
      }

      val result = RowByRowReconciler.reconcile(
        openSrc,
        "orders_src",
        openTgt,
        "orders_tgt",
        ReconcileOptions(runId = Some("run-json-1"), cutMarker = Some("V_END:99"))
      )

      val parsed = result.toJson.parseJson.asJsObject
      parsed.fields("matched") shouldBe JsBoolean(false)
      parsed.fields("sourceRowCount") shouldBe JsNumber(4)
      parsed.fields("targetRowCount") shouldBe JsNumber(4)
      parsed.fields("missingInTargetCount") shouldBe JsNumber(0)
      parsed.fields("extraInTargetCount") shouldBe JsNumber(0)
      parsed.fields("fieldMismatchCount") shouldBe JsNumber(1)
      parsed.fields("runId") shouldBe JsString("run-json-1")
      parsed.fields("cutMarker") shouldBe JsString("V_END:99")

      val firstDiffObj = parsed.fields("firstDiff").asJsObject
      firstDiffObj.fields("kind") shouldBe JsString("FIELD_MISMATCH")
      firstDiffObj.fields("pk") shouldBe JsString("id=100")
      firstDiffObj.fields("column") shouldBe JsString("label")
      firstDiffObj.fields("sourceVal").asJsObject.fields("value") shouldBe JsString("omega")
      firstDiffObj.fields("targetVal").asJsObject.fields("value") shouldBe JsString("drifted")
      parsed.fields("sampleDiffs").asInstanceOf[JsArray].elements.size shouldBe 1
    }

    "support composite primary keys in streaming merge-join order" in {
      val (openSrc, openTgt) = newMysqlH2Pair("composite_pk")
      for (open <- Vector(openSrc, openTgt)) {
        Using.resource(open()) { c =>
          Using.resource(c.createStatement()) { st =>
            st.execute("CREATE TABLE items(tenant_id BIGINT, item_id BIGINT, sku VARCHAR(32), PRIMARY KEY(tenant_id, item_id))")
            st.execute("INSERT INTO items VALUES (1, 2, 'a'), (1, 10, 'b'), (2, 1, 'c')")
          }
        }
      }
      Using.resource(openTgt()) { c =>
        Using.resource(c.createStatement())(_.executeUpdate("DELETE FROM items WHERE tenant_id = 1 AND item_id = 10"))
      }

      val res = RowByRowReconciler.reconcile(openSrc, "items", openTgt, "items")
      res.matched shouldBe false
      res.primaryKeyColumns shouldBe Vector("tenant_id", "item_id")
      res.missingInTargetCount shouldBe 1L
      res.firstDiff shouldBe Some(MissingInTarget("tenant_id=1,item_id=10"))
    }
  }

  "ReconcileDatasetGenerator (B1.1)" should {
    "generate 30,001 deterministic non-contiguous keys and repeatable mutation fixtures keyed by runId" in {
      val keysA = ReconcileDatasetGenerator.generateNonContiguousKeys(seed = 20261215L, count = 30001)
      val keysB = ReconcileDatasetGenerator.generateNonContiguousKeys(seed = 20261215L, count = 30001)
      keysA shouldBe keysB
      keysA.size shouldBe 30001
      keysA.zip(keysA.tail).forall { case (a, b) => b - a >= 2L } shouldBe true

      val seedSubset = keysA.take(16)
      val rowsRun1   = ReconcileDatasetGenerator.generateSeedRows("run-1", 20261215L, seedSubset)
      val rowsRun2   = ReconcileDatasetGenerator.generateSeedRows("run-2", 20261215L, seedSubset)
      rowsRun1.map(_.id) shouldBe rowsRun2.map(_.id)
      rowsRun1.map(_.amount) shouldBe rowsRun2.map(_.amount)
      rowsRun1.head.runId shouldBe "run-1"
      rowsRun2.head.runId shouldBe "run-2"

      val ops1 = ReconcileDatasetGenerator.generateMutationFixture("run-1", "orders_06", 20261215L, rowsRun1)
      val ops2 = ReconcileDatasetGenerator.generateMutationFixture("run-2", "orders_06", 20261215L, rowsRun2)
      ops1.map(o => (o.txSeq, o.kind, o.key, o.newKey)) shouldBe ops2.map(o => (o.txSeq, o.kind, o.key, o.newKey))

      val expectedKinds = Vector[ReconcileDatasetGenerator.MutationKind](
        ReconcileDatasetGenerator.Insert,
        ReconcileDatasetGenerator.Update,
        ReconcileDatasetGenerator.SameKeyMultiUpdate,
        ReconcileDatasetGenerator.KeyMigration,
        ReconcileDatasetGenerator.Delete,
        ReconcileDatasetGenerator.TerminalNoFollowUp
      )
      expectedKinds.foreach(k => ops1.map(_.kind) should contain(k))

      val expectedState = ReconcileDatasetGenerator.replayExpectedState(rowsRun1, ops1)
      val migrationOp = ops1.find(_.kind == ReconcileDatasetGenerator.KeyMigration).get
      expectedState.contains(migrationOp.key) shouldBe false
      expectedState.contains(migrationOp.newKey.get) shouldBe true

      val receipt = ReconcileDatasetGenerator.toReceiptJson("run-1", 20261215L, ops1).parseJson.asJsObject
      receipt.fields("runId") shouldBe JsString("run-1")
      receipt.fields("operationCount") shouldBe JsNumber(ops1.size)
    }
  }
}
