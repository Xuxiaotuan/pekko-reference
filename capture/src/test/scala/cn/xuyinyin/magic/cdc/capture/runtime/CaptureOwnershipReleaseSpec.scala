package cn.xuyinyin.magic.cdc.capture.runtime

import java.sql.DriverManager
import java.util.UUID
import scala.concurrent.ExecutionContext
import scala.util.Using

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class CaptureOwnershipReleaseSpec extends AnyWordSpec with Matchers {
  "Pre-init ownership release" should {
    "delete only the canceled task on its resolved target" in {
      val db = UUID.randomUUID().toString
      def open(name: String) = DriverManager.getConnection(s"jdbc:h2:mem:${db}_$name;MODE=MySQL")
      Using.Manager { use =>
        val control = use(open("control"))
        val st = use(control.createStatement())
        st.execute("CREATE TABLE pekko_cdc_tasks_v1(task_id VARCHAR, target_id VARCHAR, desired_state VARCHAR, initialization_evidence VARCHAR)")
        st.execute("""INSERT INTO pekko_cdc_tasks_v1 VALUES
          ('implicit',NULL,'CANCELED',NULL), ('explicit','other','CANCELED',NULL),
          ('active',NULL,'RUNNING',NULL), ('initialized',NULL,'CANCELED','done'),
          ('unknown','missing','CANCELED',NULL)""")
        val targets = Seq("business", "other").map { name =>
          val t = use(use(open(name)).createStatement())
          t.execute("CREATE TABLE pekko_bootstrap_targets(bootstrap_id VARCHAR)")
          name -> t
        }.toMap
        targets.values.foreach { t =>
          t.execute("INSERT INTO pekko_bootstrap_targets VALUES ('implicit'),('explicit'),('active'),('initialized'),('unknown')")
        }
        val reconciler = new CaptureSubscriptionReconciler("test", _ => open("control"),
          id => targets.get(id).map(_ => open(id)), defaultTargetId = Some("business"))(ExecutionContext.global)
        val ids = Set("implicit", "explicit", "active", "initialized", "unknown")
        ids.foreach(reconciler.releasePreInitOwnership(control, _))
        targets.foreach { case (name, t) =>
          val rs = use(t.executeQuery("SELECT bootstrap_id FROM pekko_bootstrap_targets"))
          val kept = Iterator.continually(rs.next()).takeWhile(identity).map(_ => rs.getString(1)).toSet
          kept shouldBe (ids - (if (name == "business") "implicit" else "explicit"))
        }
      }.get
    }
  }
}
