package cn.xuyinyin.magic.cdc.capture.runtime

import java.sql.Connection
import java.util.Properties

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ReconcileBatchBoundSpec extends AnyWordSpec with Matchers {
  import CaptureSubscriptionReconciler.readPage

  "page admission" should {
    import CaptureSubscriptionReconciler._
    import cn.xuyinyin.magic.cdc.sharedlog.store.AdmissionRejected
    val page = Vector.tabulate(256)(i => Candidate(i.toString, s"t$i", "g", "RUNNING", "QUEUED", ""))
    "stop immediately on a shared failure without replaying each candidate" in {
      var calls = 0
      intercept[java.sql.SQLException] {
        admitPage(page, _ => ()) { _ =>
          calls += 1
          throw new java.sql.SQLException("pool unavailable")
        }
      }
      calls shouldBe 1
    }
    "exclude only the rejected request on retry" in {
      var calls = 0
      var admitted = Vector.empty[Candidate]
      admitPage(page, _ => ()) { rows =>
        calls += 1
        if (rows.contains(page(50))) throw new AdmissionRejected("50", new IllegalArgumentException("schema"))
        admitted = rows
      }
      calls shouldBe 2
      admitted shouldBe page.filterNot(_ == page(50))
    }
    "retry pending intents only while running and after the grace period" in {
      val retries = new PendingRetries
      val c = page.head
      retries.due("cap", c, Some("B_PENDING"), 0L) shouldBe false
      retries.due("cap", c, Some("B_PENDING"), 31000L) shouldBe true
      retries.due("cap", c, Some("B_PENDING"), 31001L) shouldBe false
      retries.due("cap", c.copy(desired = "CANCELED"), Some("B_PENDING"), 70000L) shouldBe false
      retries.due("cap", c, Some("CAPTURE_READY"), 80000L) shouldBe false
    }
  }

  private def withCatalog(f: Connection => Unit): Unit = {
    val connection =
      new org.h2.Driver().connect("jdbc:h2:mem:reconcile_" + java.util.UUID.randomUUID(), new Properties())
    try {
      val statement = connection.createStatement()
      try statement.execute("""CREATE TABLE pekko_cdc_capture_subscription_v1(
                              |  task_id VARCHAR(64) PRIMARY KEY, capture_id VARCHAR(64), table_name VARCHAR(64),
                              |  generation VARCHAR(16), desired_state VARCHAR(16), state VARCHAR(32),
                              |  capture_readiness VARCHAR(32), updated_at BIGINT
                              |)""".stripMargin)
      finally statement.close()
      f(connection)
    } finally connection.close()
  }

  private def insert(connection: Connection, ids: Seq[Int], capture: String = "cap"): Unit = {
    val statement = connection.prepareStatement(
      "INSERT INTO pekko_cdc_capture_subscription_v1 VALUES (?, ?, 'orders', 'g1', 'RUNNING', 'QUEUED', 'UNKNOWN', 1)")
    try {
      ids.foreach { id =>
        statement.setString(1, f"$id%05d")
        statement.setString(2, capture)
        statement.addBatch()
      }
      statement.executeBatch()
    } finally statement.close()
  }

  "subscription reconciliation" should {
    "reach pending rows beyond the old rotation ceiling while bounding every page" in {
      withCatalog { connection =>
        insert(connection, 1 to 16386)
        insert(connection, Seq(0), "other")
        val pages = Iterator
          .iterate(readPage(connection, "cap", 9999L, "")) { page =>
            readPage(connection, "cap", 9999L, page.last.requestId)
          }
          .takeWhile(_.nonEmpty)
          .toVector
        all(pages.map(_.size)) should be <= 256
        pages.flatten.map(_.requestId) shouldBe (1 to 16386).map(id => f"$id%05d")
      }
    }

    "advance by the last key even when earlier candidates disappear" in {
      withCatalog { connection =>
        insert(connection, 1 to 300)
        val first     = readPage(connection, "cap", 9999L, "")
        val statement = connection.createStatement()
        try
          statement.executeUpdate(
            "UPDATE pekko_cdc_capture_subscription_v1 SET state='CAPTURE_READY' WHERE task_id <= '00256'")
        finally statement.close()
        readPage(connection, "cap", 9999L, first.last.requestId).map(_.requestId) shouldBe
        (257 to 300).map(id => f"$id%05d")
      }
    }
  }
}
