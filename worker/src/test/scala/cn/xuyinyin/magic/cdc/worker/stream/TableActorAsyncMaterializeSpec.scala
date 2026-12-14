package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.TablePhase

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

final class TableActorAsyncMaterializeSpec extends AnyFlatSpec with Matchers {

  private def localActorSystem(name: String): ActorSystem[Nothing] =
    ActorSystem[Nothing](Behaviors.empty, name, ConfigFactory.parseString("pekko.actor.provider = local"))

  "TableActor" should "reply Failed and return to idle when asynchronous materialization throws" in {
    val system = localActorSystem("async-materialize-failure")
    try {
      val actor      = system.systemActorOf(TableActor(() => throw new IllegalStateException("boom")), "failing-actor")
      val replyProbe = TestProbe[TableActor.Reply]()(system)

      actor ! TableActor.Start(replyProbe.ref)
      replyProbe.expectMessage(5.seconds, TableActor.Failed("java.lang.IllegalStateException: boom"))

      val statusProbe = TestProbe[TableActor.Reply]()(system)
      actor ! TableActor.Status(statusProbe.ref)
      statusProbe.expectMessage(5.seconds, TableActor.Running(false))
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  it should "acknowledge Stop issued while the graph is still being built" in {
    val system    = localActorSystem("async-materialize-stop")
    val graphPool = Executors.newSingleThreadExecutor()
    val graphEc: ExecutionContext = ExecutionContext.fromExecutor(graphPool)
    try {
      val shard = system.systemActorOf(Behaviors.empty[ClusterSharding.ShardCommand], "noop-shard")

      val started = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val behavior = TableActor.shardedWithPolicy(
        tableId = "orders_stop_during_materialize",
        shard = shard,
        graph = () => {
          started.countDown()
          release.await(5, TimeUnit.SECONDS)
          throw new IllegalStateException("must not materialize")
        },
        policy = TableActor.Policy(maxTransientRetries = 0, graphEc = Some(graphEc)))

      val actor      = system.systemActorOf(behavior, "stopping-while-materializing")
      val startProbe = TestProbe[TableActor.Reply]()(system)
      val stopProbe  = TestProbe[TableActor.Reply]()(system)

      actor ! TableActor.Start(startProbe.ref)
      started.await(5, TimeUnit.SECONDS) shouldBe true

      actor ! TableActor.Stop(stopProbe.ref)

      // Same-sender ordering guarantees Stop was processed before this phase probe; the reply can
      // only be `Initializing` while the actor is in `materializing`, so the latch below cannot
      // race the piped failure.
      val phaseProbe = TestProbe[TableActor.Reply]()(system)
      actor ! TableActor.GetPhase(phaseProbe.ref)
      phaseProbe.expectMessage(5.seconds, TableActor.PhaseReply(TablePhase.Initializing, None))

      release.countDown()

      startProbe.expectMessage(5.seconds, TableActor.Failed("must not materialize"))
      stopProbe.expectMessage(5.seconds, TableActor.Stopped)

      // Stop must win over the failed materialization: the entity is idle, not paused.
      val statusProbe = TestProbe[TableActor.Reply]()(system)
      actor ! TableActor.Status(statusProbe.ref)
      statusProbe.expectMessage(5.seconds, TableActor.Running(false))
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
      graphPool.shutdownNow()
    }
  }

  it should "pre-seed cold-wake Artery pushes via graphAsync with zero SQL fallback polls even across AdmissionBusy waits" in {
    val system = localActorSystem("async-cold-wake-direct-push")
    try {
      implicit val mat = org.apache.pekko.stream.SystemMaterializer(system).materializer
      val shard        = system.systemActorOf(Behaviors.empty[ClusterSharding.ShardCommand], "noop-shard-push")

      val dbName = "cold_wake_" + java.util.UUID.randomUUID().toString.replace("-", "")
      val h2Url  = s"jdbc:h2:mem:$dbName;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
      val store = new cn.xuyinyin.magic.cdc.sharedlog.store.MySQLCaptureStore(
        () => java.sql.DriverManager.getConnection(h2Url, "sa", ""),
        "cap-cold",
        "lineage-cold",
        1024L * 1024)
      store.initialize()
      val schema = store.rememberSchema(
        "orders",
        """{"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"}],"primaryKeyColumnNames":["id"]}""")
      val subId = "sub-cold"
      store.register(subId, "orders", "g1", schema.id)
      val bSeq = store
        .bind(subId, cn.xuyinyin.magic.cdc.sharedlog.store.CapturePoint("mysql-bin.000001", 100L, 0), "{}", stop = false)
        .bSequence
        .get

      import spray.json._
      val row = JsObject("id" -> JsNumber(11))
      val env = cn.xuyinyin.magic.cdc.model.MySQLCdcEnvelope(
        1,
        cn.xuyinyin.magic.cdc.model.CdcOperation.Create,
        row,
        None,
        Some(row),
        cn.xuyinyin.magic.cdc.model.MySQLCdcSourcePosition(
          "cap-cold",
          "shop",
          "orders",
          false,
          Some("mysql-bin.000001"),
          Some(110L),
          Some(0),
          None))
      val grp    = cn.xuyinyin.magic.cdc.model.MySQLCdcGroup(cn.xuyinyin.magic.cdc.model.MySQLCdcGroup.id(store.protocol, env), Vector("single.c" -> env))
      val pushed = store.appendBatchWithMeta(Vector(grp)).head._2.get
      pushed.prevSubscriptionSeq shouldBe bSeq

      val srcCfg = cn.xuyinyin.magic.cdc.config.MySQLCdcSourceConfig(
        "cap-cold",
        "localhost",
        3306,
        "shop",
        "orders",
        "u",
        "p",
        1L,
        16,
        200)
      val captureClient =
        new cn.xuyinyin.magic.cdc.sharedlog.client.SharedLogCaptureClient(srcCfg, store, pollIntervalMillis = 5000L)

      val asyncBuildCalls   = new java.util.concurrent.atomic.AtomicInteger(0)
      val transientRetries  = new java.util.concurrent.atomic.AtomicInteger(0)
      val permanentPauses   = new java.util.concurrent.atomic.AtomicInteger(0)
      val committedPayloads = new java.util.concurrent.LinkedBlockingQueue[String]()

      val journal = new TableGraphJournal {
        override def latest = None
        override def recover(settings: TableGraphSettings)(implicit ec: ExecutionContext) =
          scala.concurrent.Future.successful(settings.copy(after = bSeq, nextBatchSequence = 1L))
        override def persist(checkpoint: cn.xuyinyin.magic.cdc.model.BatchCheckpoint)(implicit ec: ExecutionContext) =
          scala.concurrent.Future.successful(1L)
      }

      val sink = new TableGraphSink {
        override def commit(
            subscriptionId: String,
            executionId: String,
            b: cn.xuyinyin.magic.cdc.model.CdcCapturedBatch
          )(implicit ec: ExecutionContext) = {
          b.rows.foreach(committedPayloads.offer)
          scala.concurrent.Future.successful(
            cn.xuyinyin.magic.cdc.model.Committed(
              cn.xuyinyin.magic.cdc.model.BatchCheckpoint(
                b.sourceNodeId,
                b.partitionId,
                b.batchSequence,
                b.batchId,
                b.toSourceBatch.cursor,
                b.rows.size,
                b.rows.size)))
        }
      }

      val consumerId = cn.xuyinyin.magic.cdc.sharedlog.ack.CaptureConsumerIdentity.bootstrap("cap-cold", subId, "g1")
      def buildGraph(): TableCdcGraph =
        new TableCdcGraph(
          captureClient,
          TableGraphSettings(subId, "bootstrap", "exec-cold", consumerId, after = bSeq, nextBatchSequence = 1L),
          sink,
          journal)(mat, system.executionContext)

      def promMetric(key: String): Double =
        cn.xuyinyin.magic.cdc.model.CdcMetrics
          .renderPrometheus()
          .linesIterator
          .find(_.startsWith(key + " "))
          .map(_.split(" ").last.toDouble)
          .getOrElse(0.0)

      val directPushBefore = promMetric("""cdc_batches_received_total{source="direct_push"}""")
      val initialHitBefore = promMetric("""cdc_capture_durable_reads_total{reason="initial",result="hit"}""")

      val behavior = TableActor.shardedWithPolicy(
        tableId = subId,
        shard = shard,
        graph = () => fail("must use non-blocking graphAsync instead of synchronous graph()"),
        policy = TableActor.Policy(
          autoRecoverOnPush = Some(() => scala.concurrent.Future.successful(true)),
          maxTransientRetries = 1,
          onTransientRetry = (_, _, _) => { transientRetries.incrementAndGet(); () },
          onPermanentPause = (_, _) => { permanentPauses.incrementAndGet(); () },
          graphAsync = Some(() => {
            val n = asyncBuildCalls.incrementAndGet()
            if (n <= 2) {
              val err = new cn.xuyinyin.magic.cdc.model.CdcExecutionException(
                cn.xuyinyin.magic.cdc.model.ExecutionFailure(
                  cn.xuyinyin.magic.cdc.model.ExecutionFailure.AdmissionBusy,
                  "cdc-async-graph-activation",
                  releaseConfirmed = true,
                  detail = Some("simulated capacity wait")),
                new IllegalStateException("simulated capacity wait"))
              scala.concurrent.Future.failed(err)
            } else {
              scala.concurrent.Future.successful(buildGraph())
            }
          })
        )
      )

      val actor = system.systemActorOf(behavior, "cold-wake-direct-push-actor")
      actor ! TableActor.PushCapturedGroups(subId, Vector(pushed))

      val applied = committedPayloads.poll(5, TimeUnit.SECONDS)
      applied should not be null
      applied should include("\"id\":11")
      asyncBuildCalls.get() shouldBe 3
      transientRetries.get() shouldBe 0
      permanentPauses.get() shouldBe 0
      (promMetric("""cdc_batches_received_total{source="direct_push"}""") - directPushBefore) shouldBe 1.0
      (promMetric("""cdc_capture_durable_reads_total{reason="initial",result="hit"}""") - initialHitBefore) shouldBe 0.0

      val stopProbe = TestProbe[TableActor.Reply]()(system)
      actor ! TableActor.Stop(stopProbe.ref)
      stopProbe.expectMessage(5.seconds, TableActor.Stopped)
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }
}
