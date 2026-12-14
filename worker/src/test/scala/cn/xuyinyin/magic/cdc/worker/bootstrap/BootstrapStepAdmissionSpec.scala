package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.capture.mysql.SharedMySQLCapture
import cn.xuyinyin.magic.cdc.config.{BootstrapAdmission, MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapJournalAccess}
import cn.xuyinyin.magic.cdc.model.{CdcCapturedBatch, CdcReplaySink}
import cn.xuyinyin.magic.cdc.sharedlog.store.{
  CaptureFence,
  CapturePoint,
  CaptureStartupEvidence,
  CaptureSubscription,
  MySQLCaptureStore
}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{BootstrapRowCodec, BootstrapSnapshot}

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.matchers.should.Matchers
import java.sql.Connection
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, Future}
import scala.concurrent.duration._
import spray.json._

/** Real Runner + real in-memory Actor Journal; JDBC must remain unopened at these gates. */
object EmptyCutoverH2Locks {
  def getLock(name: String, timeout: Int): Int = { val _ = (name, timeout); 1 }
  def releaseLock(name: String): Int           = { val _ = name; 1 }
}

class BootstrapStepAdmissionSpec extends AnyWordSpec with Matchers {
  "the BootstrapRunner constructor contract" should {
    "group cohesive domain records without redundant positional parameter sprawl while retaining CdcReplaySink" in {
      classOf[BootstrapRunner].getConstructors.forall(_.getParameterCount == 4) shouldBe true
      classOf[BootstrapRunner.StorageDeps].getConstructors
        .exists(_.getParameterTypes.contains(classOf[CdcReplaySink])) shouldBe true
    }
  }
  "an activation fence" should {
    "bind the covered F marker to the subscription, generation, schema and B boundary" in {
      val b       = CapturePoint("mysql-bin.000001", 10, 0)
      val end     = CapturePoint("mysql-bin.000001", 20, 0)
      val sub     = CaptureSubscription("task", "orders", "g1", "CAPTURE_READY", "schema", Some(b), None, Some(2))
      val context = "{\"bootstrap\":\"task\",\"schema\":\"schema\",\"window\":\"F\"}"
      val fence   = CaptureFence("task_F", "task", "F", context, Some(end), Some(5), covered = true)
      def check(s: CaptureSubscription = sub, f: CaptureFence = fence): Unit =
        BootstrapActivationFence.verify("task", "orders", "g1", "schema", context, s, f)
      noException should be thrownBy check()
      intercept[IllegalArgumentException](check(f = fence.copy(action = "HIGH")))
      intercept[IllegalArgumentException](check(f = fence.copy(subscriptionId = "other")))
      intercept[IllegalArgumentException](check(f = fence.copy(context = "{}")))
      intercept[IllegalArgumentException](check(s = sub.copy(generation = "g2")))
      intercept[IllegalArgumentException](check(s = sub.copy(schemaId = "other")))
      intercept[IllegalArgumentException](check(f = fence.copy(point = Some(b))))
      intercept[IllegalArgumentException](check(f = fence.copy(sequence = Some(2))))
      intercept[IllegalArgumentException](check(f = fence.copy(covered = false)))
    }

    "allow F = B zero-round-trip direct cutover strictly for 0-row empty tables and reach STREAMING without writing id_F" in {
      val b       = CapturePoint("mysql-bin.000001", 10, 0)
      val sub     = CaptureSubscription("task", "orders", "g1", "CAPTURE_READY", "schema", Some(b), None, Some(2))
      val context = "{\"bootstrap\":\"task\",\"schema\":\"schema\",\"window\":\"F\"}"
      val syn     = BootstrapActivationFence.syntheticEmptyFence("task", context, sub)
      syn.id shouldBe "task_B"
      syn.point shouldBe Some(b)
      syn.sequence shouldBe Some(2L)
      noException should be thrownBy BootstrapActivationFence.verify(
        "task",
        "orders",
        "g1",
        "schema",
        context,
        sub,
        syn,
        allowEmptyCutoverAtB = true)
      // Must fail closed if allowEmptyCutoverAtB is false (non-empty table must never use F = B).
      intercept[IllegalArgumentException] {
        BootstrapActivationFence.verify("task", "orders", "g1", "schema", context, sub, syn, allowEmptyCutoverAtB = false)
      }

      // End-to-end BootstrapRunner on an empty H2 table: must reach STREAMING with 0 `requestFence` calls!
      val dbName = "empty_cutover_" + java.util.UUID.randomUUID().toString.replace("-", "")
      val url    = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      def openH2(): Connection = java.sql.DriverManager.getConnection(url, "sa", "")
      val keep = openH2()
      val kit = ActorTestKit(
        "empty-cutover-" + System.nanoTime(),
        ConfigFactory
          .parseString("""pekko.persistence.journal.plugin="pekko.persistence.journal.inmem"
pekko.persistence.snapshot-store.plugin="pekko.persistence.snapshot-store.local"
pekko.persistence.snapshot-store.local.dir="target/bootstrap-step-snapshots"""")
          .withFallback(ConfigFactory.load("application-test")))
      try {
        implicit val ec: scala.concurrent.ExecutionContext             = kit.system.executionContext
        implicit val scheduler: org.apache.pekko.actor.typed.Scheduler = kit.system.scheduler
        val targetUrl = s"jdbc:h2:mem:${dbName}_tgt;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        def openTargetH2(): Connection = java.sql.DriverManager.getConnection(targetUrl, "sa", "")
        val keepTarget = openTargetH2()
        val st = keep.createStatement()
        try {
          st.execute("CREATE ALIAS GET_LOCK FOR 'cn.xuyinyin.magic.cdc.worker.bootstrap.EmptyCutoverH2Locks.getLock'")
          st.execute("CREATE ALIAS RELEASE_LOCK FOR 'cn.xuyinyin.magic.cdc.worker.bootstrap.EmptyCutoverH2Locks.releaseLock'")
          st.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, v VARCHAR(32) NOT NULL)")
          st.execute("CREATE TABLE pekko_bootstrap_done (bootstrap_id VARCHAR(128), ordinal BIGINT, window_id VARCHAR(128), parent_root CHAR(64) NOT NULL, root CHAR(64) NOT NULL, PRIMARY KEY(bootstrap_id, ordinal))")
        } finally st.close()
        val stTgt = keepTarget.createStatement()
        try {
          stTgt.execute("""CREATE TABLE "orders_target" ("id" BIGINT PRIMARY KEY, "v" VARCHAR(32) NOT NULL)""")
          stTgt.execute(
            "CREATE TABLE pekko_sync_cdc_group_ledger(group_id CHAR(64) PRIMARY KEY, evidence TEXT NOT NULL, committed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL)")
        } finally stTgt.close()

        val schemaJson =
          """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"},{"name":"v","jdbcType":12,"typeName":"VARCHAR"}],"primaryKeyColumnNames":["id"]}"""
        val store = new MySQLCaptureStore(() => openH2(), "cap-empty", "uuid-empty", 1048576L)
        store.initialize()
        val remembered = store.rememberSchema("orders", schemaJson)
        store.register("task-empty", "orders", "g1", remembered.id)
        store.bind("task-empty", CapturePoint("mysql-bin.000001", 100L, 0), """{"pos":100}""", stop = false)

        val fenceRequests = new AtomicInteger(0)
        val client = new cn.xuyinyin.magic.cdc.sharedlog.client.SharedLogCaptureClient(
          MySQLCdcSourceConfig("cap-empty", "localhost", 3306, "public", "orders", "sa", "", 1L, 32, 100),
          store,
          Some(() => openH2()))
        val countingCapture = new cn.xuyinyin.magic.cdc.sharedlog.client.CaptureControlClient {
          override def store: MySQLCaptureStore = client.store
          override def bootstrapReady: Boolean = true
          override def startupEvidence: CaptureStartupEvidence = client.startupEvidence
          override def cachedStartupEvidence: CaptureStartupEvidence = client.cachedStartupEvidence
          override def streamingConnected: Option[Boolean] = Some(true)
          override def failure: Option[Throwable] = None
          override def subscribe(id: String, table: String, generation: String): CaptureSubscription =
            client.subscribe(id, table, generation)
          override def cancelPending(id: String): Unit = client.cancelPending(id)
          override def unsubscribe(id: String): Unit = client.unsubscribe(id)
          override def requestFence(id: String, subscriptionId: String, action: String, context: String): CaptureFence = {
            fenceRequests.incrementAndGet()
            client.requestFence(id, subscriptionId, action, context)
          }
          override def requestClose() = client.requestClose()
          override def refreshRelease() = client.refreshRelease()
          override def releaseEvidence = client.releaseEvidence
          override def close(): Unit = client.close()
          override def tableSource(sub: String, node: String, exec: String, after: Long, seq: Long, bs: Int, cid: String)(
              implicit ec: scala.concurrent.ExecutionContext) =
            client.tableSource(sub, node, exec, after, seq, bs, cid)
          override def acknowledgeTableBatch(
              sub: String,
              node: String,
              cid: String,
              b: CdcCapturedBatch,
              rev: Long)(implicit ec: scala.concurrent.ExecutionContext) =
            client.acknowledgeTableBatch(sub, node, cid, b, rev)
        }

        val codec   = new BootstrapRowCodec(remembered.definition)
        val target  = new BootstrapTarget(() => openTargetH2(), "orders_target", codec, "task-empty", dialect = "postgres")
        val spool   = new BootstrapStore(() => openH2(), "task-empty", 1048576L)
        val snap    = new BootstrapSnapshot(() => openH2(), "orders", codec, 64, 1048576L)
        val journal = new BootstrapJournalAccess(
          kit.spawn(BootstrapJournal("empty-j-" + System.nanoTime(), validateReceipt = (_, _, _) => Future.successful(true))))
        val sink = new CdcReplaySink {
          override def commitBatch(sub: String, exec: String, b: CdcCapturedBatch, log: String => Unit)(
              implicit ec: scala.concurrent.ExecutionContext): Future[Unit] =
            Future.successful(())
        }
        val observedEvents = scala.collection.mutable.ArrayBuffer.empty[(String, JsObject)]
        val runner = new BootstrapRunner(
          BootstrapRunner.SubscriptionSpec("task-empty", "g1", "orders-empty-def", "public"),
          BootstrapRunner.StorageDeps(countingCapture, store, spool, target, journal, snap, sink, () => openH2()),
          BootstrapRunner.ExecutionOptions(
            new BootstrapAdmission(),
            observe = (k, v) => observedEvents.synchronized(observedEvents += (k -> v)))
        )(scala.concurrent.ExecutionContext.parasitic)

        target.claim()
        val defHash = cn.xuyinyin.magic.cdc.model.MySQLCdcGroup.hash(runner.boundDefinition)
        Await.result(journal.update(_.copy(definition = defHash, executionId = "exec-empty")), 5.seconds)
        runner.stepPrepared = true

        var cont = Some(runner.state)
        var guard = 0
        while (runner.state.phase != "STREAMING" && runner.state.phase != "PAUSED" && guard < 12) {
          val res = runner.step(() => false, cont)
          cont = Some(res.progress)
          guard += 1
        }
        withClue(s"state=${runner.state} events=${observedEvents.map { case (k, v) => k + ":" + v.compactPrint }.mkString("; ")}") {
          runner.state.phase shouldBe "STREAMING"
        }
        runner.state.fence shouldBe Some("task-empty_B")
        runner.state.deltaAfter shouldBe store.subscription("task-empty").get.bSequence.get
        fenceRequests.get() shouldBe 0
        store.fence("task-empty_F") shouldBe None
        target.activation should not be empty
        keepTarget.close()
      } finally {
        kit.shutdownTestKit()
        keep.close()
      }
    }
  }
  private def fixture(
      body: (BootstrapRunner, BootstrapJournalAccess, BootstrapAdmission, AtomicInteger, AtomicInteger) => Unit)
      : Unit = {
    val kit = ActorTestKit(
      "bootstrap-step-" + System.nanoTime(),
      ConfigFactory
        .parseString("""pekko.persistence.journal.plugin="pekko.persistence.journal.inmem"
pekko.persistence.snapshot-store.plugin="pekko.persistence.snapshot-store.local"
pekko.persistence.snapshot-store.local.dir="target/bootstrap-step-snapshots"""")
        .withFallback(ConfigFactory.load("application-test")))
    implicit val ec: scala.concurrent.ExecutionContext             = kit.system.executionContext
    implicit val scheduler: org.apache.pekko.actor.typed.Scheduler = kit.system.scheduler
    val opened                  = new AtomicInteger(); val readiness = new AtomicInteger()
    def forbidden(): Connection = { opened.incrementAndGet(); throw new AssertionError("step gate opened JDBC") }
    val store                   = new MySQLCaptureStore(() => forbidden(), "capture", "lineage", 1048576)
    val capture = new SharedMySQLCapture(
      MySQLCdcSourceConfig("capture", "localhost", 1, "source", "rows", "user", "unused", 1, 128, 100),
      MySQLCdcStateConfig("jdbc:mysql://localhost/state", "user", "unused", "offsets", "history", 100),
      store) {
      override def cachedStartupEvidence: CaptureStartupEvidence = {
        readiness.incrementAndGet()
        CaptureStartupEvidence(
          "runtime",
          "STARTING",
          Some("CAPTURE_STARTING"),
          "MISSING",
          "UNKNOWN",
          "MISSING",
          0,
          0,
          0)
      }
    }
    val access = new BootstrapJournalAccess(
      kit.spawn(
        BootstrapJournal("step-unit-" + System.nanoTime(), validateReceipt = (_, _, _) => Future.successful(true))))
    val codec = new BootstrapRowCodec("""{"primaryKeyColumnNames":["id"],"columns":[{"name":"id","jdbcType":-5}]}""")
    val admission = new BootstrapAdmission(runners = 2)
    val runner = new BootstrapRunner(
      spec = BootstrapRunner.SubscriptionSpec(
        id = "step-unit",
        generation = "generation",
        definition = "definition",
        database = "source"
      ),
      deps = BootstrapRunner.StorageDeps(
        capture = capture,
        logStore = store,
        spool = new BootstrapStore(() => forbidden(), "step-unit", 1048576),
        target = new BootstrapTarget(() => forbidden(), "target_rows", codec, "step-unit"),
        journal = access,
        source = new BootstrapSnapshot(() => forbidden(), "rows", codec, 32, 1048576),
        sink = new cn.xuyinyin.magic.cdc.model.CdcReplaySink {
          def commitBatch(
              subscriptionId: String,
              executionId: String,
              batch: CdcCapturedBatch,
              log: String => Unit
            )(implicit ec: scala.concurrent.ExecutionContext): Future[Unit] =
            Future.failed(new AssertionError("step gate invoked sink"))
        },
        leaseOpen = () => forbidden()
      ),
      options = BootstrapRunner.ExecutionOptions(admission = admission)
    )
    try body(runner, access, admission, opened, readiness)
    finally kit.shutdownTestKit()
  }

  "the actual bounded Runner admission" should {
    "yield repeated not-ready attempts without opening JDBC or spending a recovery budget" in fixture {
      (runner, journal, admission, opened, _) =>
        (1 to 20).foreach { _ =>
          val result = runner.step()
          result.didWork shouldBe false
          result.validationComplete shouldBe false
          result.releaseConfirmed shouldBe true
          result.nextDelayMillis should be > 0L
        }
        val state = Await.result(journal.read(), 10.seconds)
        state.revision shouldBe 0
        state.recoveryAttempts shouldBe 0
        opened.get() shouldBe 0
        admission.evidence.fields("runAvailable") shouldBe JsNumber(2)
    }
    "treat maintenance stop as yield without requesting capture readiness or cancellation" in fixture {
      (runner, journal, _, opened, readiness) =>
        val result = runner.step(stop = () => true)
        result.phase shouldBe "QUEUED"
        result.didWork shouldBe false
        opened.get() shouldBe 0
        readiness.get() shouldBe 0
        Await.result(journal.read(), 10.seconds).cancelRequested shouldBe false
    }
    "return a durable paused state without claiming it can resume" in fixture {
      (runner, journal, _, opened, readiness) =>
        Await.result(journal.update(_.copy(phase = "PAUSED", failure = Some("test"))), 10.seconds)
        val result = runner.step()
        result.terminal shouldBe true
        result.paused shouldBe true
        opened.get() shouldBe 0
        readiness.get() shouldBe 0
    }
    "leave RECOVERY_PENDING untouched without source or sink work" in fixture {
      (runner, journal, admission, opened, readiness) =>
        val initial =
          Await.result(journal.update(_.copy(definition = "definition", executionId = "execution")), 10.seconds)
        Await.result(
          journal.resumePendingBWithReceipt(initial.revision, "execution", "definition", "permit", "a" * 64),
          10.seconds) shouldBe "ACCEPTED"
        val before = Await.result(journal.read(), 10.seconds)
        before.phase shouldBe "RECOVERY_PENDING"
        val result = runner.step(); result.didWork shouldBe false; result.validationComplete shouldBe false
        runner.run()
        Await.result(journal.read(), 10.seconds) shouldBe before
        opened.get() shouldBe 0
        readiness.get() shouldBe 0
        admission.evidence.fields("runAvailable") shouldBe JsNumber(2)
    }
  }
}
