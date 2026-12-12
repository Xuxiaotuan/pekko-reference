package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.sharedlog.store.{BatchMarker, CaptureAdmissionException}
import cn.xuyinyin.magic.testkit.STSpec

import java.sql.DriverManager
import scala.util.Using

class BatchMarkerStartupSpec extends STSpec {
  import SharedCaptureStartupSupport._

  "source control storage" should {
    "fit the maximum page on new tables and leave legacy columns unchanged" in {
      Using.resource(DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL")) { conn =>
        ensureSourceControlTable(conn)
        assert(supportsBatchMarkers(conn))
        val field = "\u0001" * 128
        val page = Vector.tabulate(BatchMarker.MaxItems)(i => (i.toString, field, field))
        val payload = BatchMarker.encode(page)
        assert(payload.length <= BatchMarker.MaxPayloadBytes)
        Using.resource(conn.prepareStatement("INSERT INTO pekko_capture_control VALUES('op','SUBSCRIBE_BATCH','_batch',?)")) { ps =>
          ps.setString(1, payload)
          ps.executeUpdate()
        }
        update(conn, "DROP TABLE pekko_capture_control")
        update(conn, "CREATE TABLE pekko_capture_control(generation VARCHAR(128))")
        ensureSourceControlTable(conn)
        assert(!supportsBatchMarkers(conn))
        update(conn, "DROP TABLE pekko_capture_control")
        update(conn, "CREATE TABLE pekko_capture_control(operation_id VARCHAR(128))")
        assert(!supportsBatchMarkers(conn))
      }
    }

    "treat a missing table as unsupported instead of failing startup" in {
      Using.resource(DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL")) { conn =>
        assert(!supportsBatchMarkers(conn))
      }
    }

    "accept matching retained page members only when the single operation is absent" in {
      Using.resource(DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL")) { conn =>
        ensureSourceControlTable(conn)
        val items = Vector(("a", "orders", "g"), ("b", "users", "g"))
        val id = BatchMarker.id("capture", items)
        val payload = BatchMarker.encode(items)
        update(conn, s"INSERT INTO pekko_capture_control VALUES('$id','SUBSCRIBE_BATCH','_batch','$payload')")
        def validate(capture: String = "capture", generation: String = "g", action: String = "SUBSCRIBE"): Unit =
          validateRetainedControls(conn, capture, after =>
            if (after.isEmpty) Vector(("B:a", "single", action, "orders", generation)) else Vector.empty)
        validate()
        intercept[CaptureAdmissionException](validate("other"))
        intercept[CaptureAdmissionException](validate(generation = "wrong"))
        intercept[CaptureAdmissionException](validate(action = "STOP"))
        update(conn, "INSERT INTO pekko_capture_control VALUES('single','SUBSCRIBE','orders','wrong')")
        intercept[CaptureAdmissionException](validate())
        update(conn, "DELETE FROM pekko_capture_control WHERE operation_id = 'single'")
        update(conn, "UPDATE pekko_capture_control SET table_name = 'wrong'")
        intercept[CaptureAdmissionException](validate())
      }
    }
  }
}
