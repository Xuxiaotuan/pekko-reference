package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.config.BootstrapAdmission
import cn.xuyinyin.magic.cdc.model.CdcExecutionException
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json.JsNumber

import java.sql.{Connection, DriverManager, SQLException}
import java.util.concurrent.atomic.AtomicBoolean

object AsyncLeaseFunctions {
  def acquire(name: String, seconds: Int): Int = if (name == "lease" && seconds == 2) 1 else 0

  def release(conn: Connection, name: String): Int = {
    val statement = conn.prepareStatement("INSERT INTO releases VALUES (?)")
    try {
      statement.setString(1, name)
      statement.executeUpdate()
    } finally statement.close()
  }
}

class BootstrapAsyncLeaseSpec extends AnyWordSpec with Matchers {
  "an asynchronous bootstrap lease" should {
    "exclude another MySQL session and release the named lock after failed preparation" in {
      val url = sys.env.getOrElse("CDC_TEST_MYSQL_URL", cancel("real MySQL fixture is not configured"))
      Class.forName("com.mysql.cj.jdbc.Driver")
      def open() = DriverManager.getConnection(url, sys.env("CDC_TEST_MYSQL_USER"), sys.env("CDC_TEST_MYSQL_PASSWORD"))
      val name = "bootstrap-test-" + java.util.UUID.randomUUID().toString
      val observer = open()
      def lock(function: String): Int = {
        val st = observer.createStatement()
        try {
          val rs = st.executeQuery(s"SELECT $function('$name'" + (if (function == "GET_LOCK") ",0)" else ")"))
          try { rs.next() shouldBe true; rs.getInt(1) } finally rs.close()
        } finally st.close()
      }
      try {
        val admission = new BootstrapAdmission(runners = 1)
        val active = new AtomicBoolean()
        val lease = new BootstrapRunLoop.AsyncLease(admission, active, () => open(), name, () => fail())
        val failure = new IllegalArgumentException("injected after acquire")
        intercept[IllegalArgumentException] {
          lease.acquire {
            lock("GET_LOCK") shouldBe 0
            throw failure
          }
        } shouldBe failure
        lock("GET_LOCK") shouldBe 1
        lock("RELEASE_LOCK") shouldBe 1
        active.get() shouldBe false
        admission.evidence.fields("runAvailable") shouldBe JsNumber(1)
      } finally observer.close()
    }

    "return the permit when opening the connection fails" in {
      val admission = new BootstrapAdmission(runners = 1)
      val active = new AtomicBoolean()
      val error = new SQLException("open failed")
      val lease = new BootstrapRunLoop.AsyncLease(admission, active, () => throw error, "lease", () => fail())
      intercept[SQLException](lease.acquire(())) shouldBe error
      active.get() shouldBe false
      admission.evidence.fields("runAvailable") shouldBe JsNumber(1)
    }

    "quarantine a lease when the GET_LOCK result is unknown" in {
      val conn = DriverManager.getConnection("jdbc:h2:mem:unknown_lock")
      val admission = new BootstrapAdmission(runners = 1)
      val unknown = new AtomicBoolean()
      val active = new AtomicBoolean()
      val lease = new BootstrapRunLoop.AsyncLease(admission, active, () => conn, "lease", () => unknown.set(true))
      val error = intercept[CdcExecutionException](lease.acquire(fail("must not run without a lock")))
      error.failure.releaseConfirmed shouldBe false
      conn.isClosed shouldBe true
      unknown.get() shouldBe true
      active.get() shouldBe false
      admission.evidence.fields("runAvailable") shouldBe JsNumber(0)
    }

    for (releaseAvailable <- Seq(true, false)) {
      s"clean up failed preparation with RELEASE_LOCK available=$releaseAvailable" in {
        val url = s"jdbc:h2:mem:lease_${System.nanoTime()};MODE=MySQL"
        val observer = DriverManager.getConnection(url)
        val conn = DriverManager.getConnection(url)
        try {
          val st = observer.createStatement()
          try {
            val functions = "cn.xuyinyin.magic.cdc.worker.bootstrap.AsyncLeaseFunctions"
            st.execute("CREATE TABLE releases (lock_name VARCHAR(64))")
            st.execute(s"CREATE ALIAS GET_LOCK FOR '$functions.acquire'")
            if (releaseAvailable) st.execute(s"CREATE ALIAS RELEASE_LOCK FOR '$functions.release'")
            val admission = new BootstrapAdmission(runners = 1)
            val active = new AtomicBoolean()
            val unknown = new AtomicBoolean()
            val lease = new BootstrapRunLoop.AsyncLease(admission, active, () => conn, "lease", () => unknown.set(true))
            val error = new IllegalArgumentException("preparation failed")
            if (releaseAvailable) {
              intercept[IllegalArgumentException](lease.acquire(throw error)) shouldBe error
              val rs = st.executeQuery("SELECT lock_name FROM releases")
              try {
                rs.next() shouldBe true
                rs.getString(1) shouldBe "lease"
                rs.next() shouldBe false
              } finally rs.close()
            } else {
              val failure = intercept[CdcExecutionException](lease.acquire(throw error))
              failure.getSuppressed.toList shouldBe List(error)
            }
            conn.isClosed shouldBe true
            active.get() shouldBe false
            unknown.get() shouldBe !releaseAvailable
            admission.evidence.fields("runAvailable") shouldBe JsNumber(if (releaseAvailable) 1 else 0)
          } finally st.close()
        } finally {
          conn.close()
          observer.close()
        }
      }
    }
  }
}
