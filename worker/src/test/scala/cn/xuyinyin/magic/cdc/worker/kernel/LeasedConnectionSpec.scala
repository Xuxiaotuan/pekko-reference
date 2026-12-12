package cn.xuyinyin.magic.cdc.worker.kernel

import cn.xuyinyin.magic.cdc.config.MySQLCdcStateConfig
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.sql.{Connection, DriverManager, SQLException}
import java.util.concurrent.atomic.AtomicInteger

final class LeasedConnectionSpec extends AnyWordSpec with Matchers {

  private def openH2(name: String): Connection = {
    Class.forName("org.h2.Driver")
    DriverManager.getConnection(s"jdbc:h2:mem:$name;DB_CLOSE_DELAY=-1")
  }

  "LeasedConnection" should {
    "track concurrent leases through the real Hikari pool" in {
      val state = MySQLCdcStateConfig("jdbc:h2:mem:leased_pool;MODE=MySQL", "sa", "", "offsets", "history", 0)
      val pool = new CdcJdbcConnections()
      try {
        val first = pool.openState(state)
        val second = pool.openState(state)
        try {
          pool.stateInFlight shouldBe 2
          first.isValid(1) shouldBe true
          first.close()
          first.close()
          pool.stateInFlight shouldBe 1
          second.isValid(1) shouldBe true
        } finally {
          first.close()
          second.close()
        }
        pool.stateInFlight shouldBe 0
      } finally pool.close()
    }

    "release the state permit exactly once when the borrower closes the connection" in {
      val admission = new InFlightAdmission("leased-state", 1)
      admission.acquire()
      val leased = LeasedConnection.wrap(openH2("leased_once"), () => admission.release())
      admission.inFlight shouldBe 1

      val statement = leased.createStatement()
      try {
        val rows = statement.executeQuery("SELECT 1")
        rows.next() shouldBe true
        rows.getInt(1) shouldBe 1
      } finally statement.close()

      leased.close()
      admission.inFlight shouldBe 0
      leased.isClosed shouldBe true

      // Double close must not hand a second permit back to the pool.
      leased.close()
      admission.inFlight shouldBe 0

      intercept[SQLException](leased.createStatement())
    }

    "propagate a failing close but still release the permit" in {
      val released = new AtomicInteger(0)
      val stub = Proxy
        .newProxyInstance(
          classOf[Connection].getClassLoader,
          Array[Class[_]](classOf[Connection]),
          new InvocationHandler {
            override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
              method.getName match {
                case "close"    => throw new SQLException("close failed")
                case "isClosed" => java.lang.Boolean.FALSE
                case "toString" => "stub"
                case _          => null
              }
          })
        .asInstanceOf[Connection]

      val leased = LeasedConnection.wrap(stub, () => released.incrementAndGet())

      val error = intercept[SQLException](leased.close())
      error.getMessage shouldBe "close failed"
      released.get() shouldBe 1
      leased.isClosed shouldBe true

      // The failed close must not allow a second release on the next close.
      leased.close()
      released.get() shouldBe 1
    }

    "keep identity equality and expose the delegate through unwrap" in {
      val raw    = openH2("leased_identity")
      val leased = LeasedConnection.wrap(raw, () => ())
      try {
        (leased eq leased) shouldBe true
        (leased == leased) shouldBe true
        leased.hashCode() shouldBe System.identityHashCode(leased)
        leased.unwrap(classOf[Connection]) should be theSameInstanceAs leased
        leased.isWrapperFor(classOf[Connection]) shouldBe true
      } finally {
        leased.close()
        raw.close()
      }
    }
  }
}
