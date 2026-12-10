package cn.xuyinyin.magic.cdc.worker.bootstrap.postgres

import cn.xuyinyin.magic.cdc.algebra.CoalescePhase
import cn.xuyinyin.magic.cdc.capture.postgres.{PostgresLogicalCaptureEngine, PostgresSlotWalStreamSource}
import cn.xuyinyin.magic.cdc.config.{BootstrapAdmission, BootstrapLimits, MySQLCdcSourceConfig}
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalAccess}
import cn.xuyinyin.magic.cdc.model.{CdcCapturedBatch, CdcReplaySink}
import cn.xuyinyin.magic.cdc.schema.CdcTableSchema
import cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore
import cn.xuyinyin.magic.cdc.worker.bootstrap.{BootstrapRunner, BootstrapStore, BootstrapTarget}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{BootstrapRowCodec, BootstrapSnapshot}
import cn.xuyinyin.magic.cdc.worker.sink.postgres.{PostgresSinkApplyEngine, PostgresSinkConfig}
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.Scheduler
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

final class PostgresCtidWalReplaySpec extends AnyWordSpec with Matchers {
  "PostgreSQL CTID bootstrap" should {
    "scan through the real Runner and replay WAL through a covered F with exact target contents" in {
      def fixtureEnv(name: String): String = sys.env.getOrElse(name, cancel(s"$name is not configured"))
      val pgUrl = fixtureEnv("CDC_TEST_POSTGRES_URL")
      val pgUser = fixtureEnv("CDC_TEST_POSTGRES_USER")
      val pgPassword = fixtureEnv("CDC_TEST_POSTGRES_PASSWORD")
      val myUrl = fixtureEnv("CDC_TEST_MYSQL_SERVER_URL")
      val myUser = fixtureEnv("CDC_TEST_MYSQL_USER")
      val myPassword = fixtureEnv("CDC_TEST_MYSQL_PASSWORD")
      Class.forName("org.postgresql.Driver")
      Class.forName("com.mysql.cj.jdbc.Driver")
      val id = "ctid_" + UUID.randomUUID().toString.replace("-", "")
      val sourceTable = id + "_source"
      val targetTable = id + "_target"
      def pg(): Connection = DriverManager.getConnection(pgUrl, pgUser, pgPassword)
      def openTarget(): Connection = DriverManager.getConnection(pgUrl + s"?currentSchema=$id", pgUser, pgPassword)
      def mysql(database: String): Connection =
        DriverManager.getConnection(myUrl + database + "?useSSL=false&allowPublicKeyRetrieval=true", myUser, myPassword)
      def sql(open: () => Connection, command: String): Unit = Using.resource(open()) { c =>
        Using.resource(c.createStatement()) { st => st.execute(command); () }
      }
      val sourceDatabase = Using.resource(pg())(_.getCatalog)
      val sourceCfg = MySQLCdcSourceConfig(id, "127.0.0.1", 5432, sourceDatabase, "pekko_capture_control",
        pgUser, pgPassword, 1L, 128, 25)
      val openState = () => mysql(id)
      val store = new MySQLCaptureStore(openState, id, UUID.randomUUID().toString, 64L * 1024 * 1024)
      val slot = new PostgresSlotWalStreamSource(sourceCfg, Some(id), "test_decoding", Some(() => pg()), strictFullImages = true)
      val capture = new PostgresLogicalCaptureEngine(
        sourceCfg, store, slot, Some(() => pg()), autoDiscoverSchemas = true, strictFullImages = true)
      val kit = ActorTestKit(ConfigFactory.parseString("""
        pekko.actor.provider = local
        pekko.persistence.journal.plugin = "pekko.persistence.journal.inmem"
        pekko.persistence.snapshot-store.plugin = "pekko.persistence.snapshot-store.local"
        pekko.persistence.snapshot-store.local.dir = "target/ctid-wal-test-snapshots"
      """).withFallback(ConfigFactory.load("application-test")))
      implicit val ec: ExecutionContext = kit.system.executionContext
      implicit val scheduler: Scheduler = kit.system.scheduler
      val replay = new PostgresSinkApplyEngine(() => openTarget(), PostgresSinkConfig(
        targetTable, Vector("id"), coalescePhase = CoalescePhase.Replaying))
      val sink = new CdcReplaySink {
        override def commitBatch(subscriptionId: String, executionId: String, batch: CdcCapturedBatch, log: String => Unit)(
            implicit callbackEc: ExecutionContext): Future[Unit] =
          replay.commit(subscriptionId, executionId, batch)(callbackEc).map(_ => ())(callbackEc)
      }
      val pgRows = (table: String) => Using.resource(pg()) { c =>
        Using.resource(c.createStatement()) { st =>
          Using.resource(st.executeQuery(s"SELECT id, payload, amount, paid FROM $table ORDER BY id")) { rs =>
            Iterator.continually(rs.next()).takeWhile(identity)
              .map(_ => (rs.getLong(1), rs.getString(2), rs.getBigDecimal(3), rs.getBoolean(4))).toVector
          }
        }
      }
      val init = () => mysql("")
      val observations = new ConcurrentLinkedQueue[String]()
      var scanned = false
      try {
        sql(init, s"CREATE DATABASE `$id`")
        sql(() => pg(), s"CREATE SCHEMA $id")
        val columns = "id bigint PRIMARY KEY, payload text NOT NULL, amount numeric(12,2) NOT NULL, paid boolean NOT NULL"
        sql(() => pg(), s"CREATE TABLE $id.$targetTable ($columns)")
        sql(() => pg(), s"CREATE TABLE public.$sourceTable ($columns)")
        sql(() => pg(), s"ALTER TABLE public.$sourceTable REPLICA IDENTITY FULL")
        sql(() => pg(), s"""INSERT INTO public.$sourceTable VALUES
          (1, (SELECT string_agg(md5(i::text), '') FROM generate_series(1, 300) i), 125.95, false),
          (2, 'deleted', 15.10, true)""")
        store.initialize()
        capture.start()
        val schema = store.schema(sourceTable).get.definition
        CdcTableSchema.parse(schema).byName("amount").scale shouldBe Some(2)
        val codec = new BootstrapRowCodec(schema)
        sql(openState, s"""CREATE TABLE $targetTable (
          id BIGINT PRIMARY KEY, payload TEXT NOT NULL, amount DECIMAL(12,2) NOT NULL, paid BOOLEAN NOT NULL
        ) ENGINE=InnoDB""")
        new BootstrapTarget(openState, targetTable, codec, id).claim()
        val target = new BootstrapTarget(() => openTarget(), targetTable, codec, id, dialect = "postgres")
        val journal = new BootstrapJournalAccess(kit.spawn(BootstrapJournal(id)))
        val runner = new BootstrapRunner(
          BootstrapRunner.SubscriptionSpec(id, "g1", "ctid_wal_spec", sourceDatabase),
          BootstrapRunner.StorageDeps(capture, store, new BootstrapStore(openState, id, 1048576), target, journal,
            new BootstrapSnapshot(() => pg(), sourceTable, codec, 64, 1048576, postgresCtid = true), sink, openState),
          BootstrapRunner.ExecutionOptions(
            new BootstrapAdmission(), BootstrapLimits(fastSnapshot = true, pageRows = 1),
            (event, data) => {
              observations.add(event + data.fields.get("error").fold("")(value => s" ${value.compactPrint}"))
              if (event == "POSTGRES_CTID_SNAPSHOT_COMPLETE") {
                scanned = true
                sql(() => pg(), s"UPDATE public.$sourceTable SET id=11, amount=432.10, paid=true WHERE id=1")
                sql(() => pg(), s"DELETE FROM public.$sourceTable WHERE id=2")
                sql(() => pg(), s"INSERT INTO public.$sourceTable VALUES (3, 'inserted', 19.99, false)")
              }
            }))
        val deadline = 30.seconds.fromNow
        runner.run(() => runner.state.phase == "STREAMING" || deadline.isOverdue())
        withClue(observations.asScala.mkString(", ") + " " + capture.failure.map(_.getMessage)) {
          runner.state.phase shouldBe "STREAMING"
        }
        scanned shouldBe true
        store.fence(id + "_F").get.covered shouldBe true
        target.activation should not be empty
        val expected = pgRows(s"public.$sourceTable")
        expected.map(_._1) shouldBe Vector(3L, 11L)
        expected.last._2.length shouldBe 9600
        pgRows(s"$id.$targetTable") shouldBe expected
      } finally {
        capture.close()
        kit.shutdownTestKit()
        sql(() => pg(), s"SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name='$id'")
        sql(() => pg(), s"DROP TABLE IF EXISTS public.$sourceTable")
        sql(() => pg(), s"DROP SCHEMA IF EXISTS $id CASCADE")
        sql(init, s"DROP DATABASE IF EXISTS `$id`")
      }
    }
  }
}
