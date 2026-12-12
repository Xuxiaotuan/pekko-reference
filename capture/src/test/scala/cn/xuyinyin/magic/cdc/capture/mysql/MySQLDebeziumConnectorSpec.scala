package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.config.{MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.testkit.STSpec
import java.sql.DriverManager
import scala.util.Using

class MySQLDebeziumConnectorSpec extends STSpec {
  "The MySQL offset store" should {
    "preserve a fragmented GTID set larger than the old offset column" in {
      val url = sys.env.getOrElse("CDC_TEST_MYSQL_URL", cancel("requires MySQL"))
      val state = MySQLCdcStateConfig(url, sys.env("CDC_TEST_MYSQL_USER"), sys.env("CDC_TEST_MYSQL_PASSWORD"),
        "capture_offsets", "capture_history", 1000)
      val source = MySQLCdcSourceConfig("orders", "localhost", 3306, "db", "rows", "u", "p", 1L, 128, 100)
      val props = MySQLDebeziumConnector.connectorProperties(source, state)
      val ddl = props.getProperty("offset.storage.jdbc.table.ddl").format("test_long_offset")
      val intervals = (1 to 50001 by 2).mkString(":")
      val offset = s"""{"gtids":"36877114-f5ef-11f1-99f5-4eae3e61db87:$intervals","pos":123}"""
      Using.resource(DriverManager.getConnection(url, state.username, state.password)) { connection =>
        Using.resource(connection.createStatement()) { stmt =>
          stmt.execute(ddl.replace("CREATE TABLE", "CREATE TEMPORARY TABLE"))
          Using.resource(connection.prepareStatement("INSERT INTO test_long_offset VALUES ('id','key',?,NOW(6),1)")) { ps =>
            ps.setString(1, offset)
            ps.executeUpdate() shouldBe 1
          }
          Using.resource(stmt.executeQuery("SELECT offset_val FROM test_long_offset")) { rs =>
            rs.next() shouldBe true
            rs.getString(1) shouldBe offset
          }
        }
      }
    }
  }
}
