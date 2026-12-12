package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.cluster.ddata.{CdcClusterStateCache, CdcNodeTelemetryActor, CdcSnapshotSlotCounter}
import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  Committed,
  MySQLCdcGroup,
  PushedCaptureGroup,
  SourceCursor,
  TableGraphCapture,
  TablePhase
}
import cn.xuyinyin.magic.cdc.schema.{CdcSchemaEvolutionExecutor, CdcTableSchema}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{ChunkRange, OnlineDdlTableGraphEvolver}
import cn.xuyinyin.magic.cdc.worker.cluster.JournalGuardian

import com.typesafe.config.ConfigFactory
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.ClusterEvent
import org.apache.pekko.cluster.typed.{Cluster, Join, Subscribe}
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.{DriverManager, Types}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration._

class PekkoNativeCdcSpec extends AnyFlatSpec with Matchers {

  private def localActorSystem(name: String): ActorSystem[Nothing] =
    ActorSystem[Nothing](Behaviors.empty, name, ConfigFactory.parseString("pekko.actor.provider = local"))

  private def clusterActorSystem(name: String): ActorSystem[Nothing] = {
    val cfg = ConfigFactory
      .parseString("""
                     |pekko.actor.provider = cluster
                     |pekko.remote.artery.canonical.hostname = "127.0.0.1"
                     |pekko.remote.artery.canonical.port = 0
                     |pekko.cluster.seed-nodes = []
                     |pekko.cluster.sharding.state-store-mode = ddata
                     |pekko.cluster.sharding.remember-entities = off
                     |pekko.coordinated-shutdown.phases.cluster-sharding-shutdown-region.timeout = 2s
                     |pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
                     |""".stripMargin)
      .withFallback(ConfigFactory.load())
    ActorSystem[Nothing](Behaviors.empty, name, cfg)
  }

  private def fakeGraph(
      tableId: String,
      activations: AtomicInteger,
      failStream: Boolean = false,
      release: () => Future[Unit] = () => Future.successful(())
    )(implicit system: ActorSystem[_]): TableCdcGraph = {
    implicit val ec: ExecutionContext = system.executionContext
    implicit val mat                  = SystemMaterializer(system).materializer
    val capture = new TableGraphCapture {
      override def tableSource(
          sub: String,
          node: String,
          execId: String,
          after: Long,
          seq: Long,
          bs: Int,
          cid: String
        )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] = {
        activations.incrementAndGet()
        if (failStream) Source.failed(new IllegalStateException("injected-stream-failure"))
        else Source.maybe[CdcCapturedBatch].mapMaterializedValue(_ => NotUsed)
      }
      override def acknowledgeTableBatch(
          sub: String,
          node: String,
          cid: String,
          batch: CdcCapturedBatch,
          rev: Long
        )(implicit ec: ExecutionContext): Future[Done] =
        Future.successful(Done)
    }
    val sink = new TableGraphSink {
      override def commit(
          sub: String,
          execId: String,
          batch: CdcCapturedBatch
        )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
        Future.successful(
          Committed(
            BatchCheckpoint(
              batch.sourceNodeId,
              batch.partitionId,
              batch.batchSequence,
              batch.batchId,
              SourceCursor("L", batch.cursor.value, "{}"),
              1,
              1)))
    }
    val journal = new TableGraphJournal {
      override def persist(cp: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = Future.successful(1L)
      override def latest: Option[BatchCheckpoint]                                           = None
    }
    new TableCdcGraph(capture, TableGraphSettings(tableId, "src", "exec-1", "a" * 64), sink, journal, releaseJournal = release)
  }

  "TableActor" should "transition cleanly through Idle -> Initializing -> CatchingUp -> Streaming -> Paused -> Idle without locks or Await" in {
    val system      = localActorSystem("table-actor-fsm")
    val activations = new AtomicInteger(0)
    val snapGate    = Promise[Done]()
    val catchUpGate = Promise[Done]()
    val shardProbe  = TestProbe[org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding.ShardCommand]()(system)
    try {
      val actor = system.systemActorOf(
        TableActor.sharded(
          tableId = "orders_06",
          shard = shardProbe.ref,
          graph = () => fakeGraph("orders_06", activations)(system),
          runSnapshot = Some(() => snapGate.future),
          runCatchUp = Some(() => catchUpGate.future)),
        "table-orders-06")
      val replyProbe = TestProbe[TableActor.Reply]()(system)
      val phaseProbe = TestProbe[TableActor.PhaseReply]()(system)

      actor ! TableActor.GetPhase(phaseProbe.ref)
      phaseProbe.expectMessage(TableActor.PhaseReply(TablePhase.Idle, None))

      // Idle -> Initializing
      actor ! TableActor.Start(replyProbe.ref)
      actor ! TableActor.GetPhase(phaseProbe.ref)
      phaseProbe.expectMessage(TableActor.PhaseReply(TablePhase.Initializing, None))

      // Initializing -> CatchingUp
      snapGate.success(Done)
      eventuallyPhase(actor, phaseProbe, TablePhase.CatchingUp)

      // CatchingUp -> Streaming
      catchUpGate.success(Done)
      replyProbe.expectMessage(5.seconds, TableActor.Started)
      actor ! TableActor.GetPhase(phaseProbe.ref)
      phaseProbe.expectMessage(TableActor.PhaseReply(TablePhase.Streaming, None))
      activations.get() shouldBe 1

      // Explicit Pause (fail-closed)
      actor ! TableActor.Pause("unsafe-ddl", replyProbe.ref)
      replyProbe.expectMessage(5.seconds, TableActor.PausedReply("unsafe-ddl"))
      actor ! TableActor.GetPhase(phaseProbe.ref)
      phaseProbe.expectMessage(TableActor.PhaseReply(TablePhase.Paused, Some("unsafe-ddl")))

      // Start while paused is rejected (fail-closed)
      actor ! TableActor.Start(replyProbe.ref)
      replyProbe.expectMessageType[TableActor.Failed](5.seconds)

      // Stop returns to Idle
      actor ! TableActor.Stop(replyProbe.ref)
      replyProbe.expectMessage(5.seconds, TableActor.Stopped)
      actor ! TableActor.GetPhase(phaseProbe.ref)
      phaseProbe.expectMessage(TableActor.PhaseReply(TablePhase.Idle, None))
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  "TableCdcGraph" should "execute multi-batch replay & live tail with online DDL and strict T->J->ACK order" in {
    val system                        = localActorSystem("table-graph-ddl-order")
    implicit val ec: ExecutionContext = system.executionContext
    implicit val mat                  = SystemMaterializer(system).materializer
    val url  = s"jdbc:h2:mem:unified_stream_${UUID.randomUUID().toString.replace("-", "_")};DB_CLOSE_DELAY=-1"
    val open = () => DriverManager.getConnection(url, "sa", "")

    try {
      val c = open()
      try {
        val s = c.createStatement()
        try s.execute("CREATE TABLE orders_06(id INT PRIMARY KEY, amount INT NOT NULL)")
        finally s.close()
      } finally c.close()

      val idCol     = s"""{"name":"id","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
      val amtV1     = s"""{"name":"amount","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
      val amtV2     = s"""{"name":"amount","jdbcType":${Types.BIGINT},"typeName":"BIGINT","optional":false}"""
      val schemaV1  = CdcTableSchema.parse(s"""{"primaryKeyColumnNames":["id"],"columns":[$idCol,$amtV1]}""")
      val schemaV2  = CdcTableSchema.parse(s"""{"primaryKeyColumnNames":["id"],"columns":[$idCol,$amtV2]}""")
      val latestSch = new AtomicReference[CdcTableSchema](schemaV1)

      val executor = new CdcSchemaEvolutionExecutor(open)
      executor.initialize()
      val order = new ArrayBuffer[String]()

      val evolver = new OnlineDdlTableGraphEvolver(
        "cap-1",
        "orders_06",
        schemaV1,
        () => Some(latestSch.get()),
        executor,
        mysqlDialect = false,
        onEvolved = (_, _, _) => order.synchronized { order += "DDL"; () })

      val replayBatch = CdcCapturedBatch(
        "src",
        "p0",
        1L,
        "replay-1",
        CdcCaptureCursor("L", """{"sequence":10}""", "{}"),
        Vector("""{"id":1}"""))
      val tailBatch = CdcCapturedBatch(
        "src",
        "p0",
        2L,
        "tail-1",
        CdcCaptureCursor("L", """{"sequence":20}""", "{}"),
        Vector("""{"id":2}"""))

      val capture = new TableGraphCapture {
        override def tableSource(
            sub: String,
            node: String,
            execId: String,
            after: Long,
            seq: Long,
            bs: Int,
            cid: String
          )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] =
          Source(Vector(replayBatch, tailBatch))
        override def acknowledgeTableBatch(
            sub: String,
            node: String,
            cid: String,
            batch: CdcCapturedBatch,
            rev: Long
          )(implicit ec: ExecutionContext): Future[Done] = {
          order.synchronized(order += s"ACK:${batch.batchId}")
          if (batch.batchId == "replay-1") latestSch.set(schemaV2)
          Future.successful(Done)
        }
      }
      val sink = new TableGraphSink {
        override def commit(
            sub: String,
            execId: String,
            batch: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[BatchCommitResult] = {
          order.synchronized(order += s"T:${batch.batchId}")
          Future.successful(
            Committed(
              BatchCheckpoint(
                batch.sourceNodeId,
                batch.partitionId,
                batch.batchSequence,
                batch.batchId,
                SourceCursor("L", batch.cursor.value, "{}"),
                1,
                1)))
        }
      }
      val latestCp = new AtomicReference[Option[BatchCheckpoint]](None)
      val journal = new TableGraphJournal {
        private val rev = new AtomicLong(0L)
        override def persist(cp: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
          latestCp.set(Some(cp))
          order.synchronized(order += s"J:${cp.batchId}")
          Future.successful(rev.incrementAndGet())
        }
        override def latest: Option[BatchCheckpoint] = latestCp.get()
      }

      val graph = new TableCdcGraph(
        capture = capture,
        settings = TableGraphSettings("sub-1", "src", "exec-1", "a" * 64),
        sink = sink,
        journal = journal,
        schemaEvolver = evolver,
        blockingEc = ec
      )
      val matStream = graph.materialize()
      Await.result(matStream.completion, 15.seconds)
      order.toVector shouldBe Vector(
        "T:replay-1",
        "J:replay-1",
        "ACK:replay-1",
        "DDL",
        "T:tail-1",
        "J:tail-1",
        "ACK:tail-1")
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  "TableCdcSharding" should "activate table entities on demand, auto-passivate idle tables, and transparently re-activate" in {
    val system      = clusterActorSystem("cdc-sharding-test")
    val activations = new AtomicInteger(0)
    try {
      // Join single-node cluster and wait for MemberUp
      val cluster = Cluster(system)
      val upProbe = TestProbe[ClusterEvent.MemberEvent]()(system)
      cluster.subscriptions ! Subscribe(upProbe.ref, classOf[ClusterEvent.MemberUp])
      cluster.manager ! Join(cluster.selfMember.address)
      upProbe.expectMessageType[ClusterEvent.MemberUp](10.seconds)

      TableCdcSharding.init(
        system = system,
        graphForTable = tableId => fakeGraph(tableId, activations)(system),
        idlePassivateAfter = Some(250.millis))

      val replyProbe = TestProbe[TableActor.Reply]()(system)
      val entityRef  = TableCdcSharding.entityRef(system, "orders_06")

      // 1. Activate entity on demand
      entityRef ! TableActor.Start(replyProbe.ref)
      replyProbe.expectMessage(10.seconds, TableActor.Started)
      activations.get() shouldBe 1

      // 2. Wait for automatic idle Passivation (250ms timer -> shard sends Passivate -> entity stops)
      Thread.sleep(600L)

      // 3. Send Start again -> Cluster Sharding transparently re-activates a fresh entity!
      entityRef ! TableActor.Start(replyProbe.ref)
      replyProbe.expectMessage(10.seconds, TableActor.Started)
      activations.get() shouldBe 2

      // 4. Clean stop before cluster shutdown
      entityRef ! TableActor.Stop(replyProbe.ref)
      replyProbe.expectMessage(10.seconds, TableActor.Stopped)
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 20.seconds)
    }
  }

  "Pekko Distributed Data CRDTs & Routers.group" should "replicate node telemetry via LWWMap and route snapshot chunks via Receptionist group router + PNCounter" in {
    val system = clusterActorSystem("cdc-ddata-router-spec")
    try {
      val cluster = Cluster(system)
      val upProbe = TestProbe[ClusterEvent.MemberEvent]()(system)
      cluster.subscriptions ! Subscribe(upProbe.ref, classOf[ClusterEvent.MemberUp])
      cluster.manager ! Join(cluster.selfMember.address)
      upProbe.expectMessageType[ClusterEvent.MemberUp](10.seconds)

      val readView    = new CdcClusterStateCache.LocalReadView
      val stateCache  = system.systemActorOf(CdcClusterStateCache(readView), "spec-state-cache")
      val slotCounter = system.systemActorOf(CdcSnapshotSlotCounter(), "spec-slot-counter")
      val _ = system.systemActorOf(
        CdcNodeTelemetryActor(
          nodeId = "worker-spec-1",
          role = "worker",
          address = "127.0.0.1:2551",
          stateCache = stateCache,
          activeEntitiesFn = () => 3,
          hostedShardsFn = () => 2,
          activeEntityIdsFn = () => Vector("t1", "t2", "t3"),
          pulseInterval = 200.millis
        ),
        "spec-telemetry-actor"
      )

      val snapProbe = TestProbe[CdcClusterStateCache.NodesSnapshot]()(system)
      val deadline  = System.nanoTime() + 5.seconds.toNanos
      var observed  = Vector.empty[cn.xuyinyin.magic.cdc.config.CdcNodeHeartbeat]
      while (observed.isEmpty && System.nanoTime() < deadline) {
        stateCache ! CdcClusterStateCache.GetActiveNodes(System.currentTimeMillis(), snapProbe.ref)
        observed = snapProbe.receiveMessage(1.second).nodes
        if (observed.isEmpty) Thread.sleep(50L)
      }
      observed.map(_.nodeId) should contain("worker-spec-1")
      observed.head.activeEntities shouldBe 3

      // Spawn supervised SnapshotChunkWorker pool + declarative Routers.group
      system.systemActorOf(
        SnapshotChunkWorker.poolBehavior(
          poolSize = 2,
          executeLocal =
            (_, windowId, idx, _, _, _) => Future.successful((MySQLCdcGroup.hash(s"$windowId-$idx"), 50, 2L))
        ),
        "spec-chunk-pool"
      )
      // Spawn groupRouter after Receptionist confirms pool registration so GroupRouter receives initial Listing
      val groupRouter = system.systemActorOf(SnapshotChunkWorker.groupRouterBehavior(), "spec-chunk-group")
      Thread.sleep(500L)

      val ranges = Vector(ChunkRange(0L, None, "100"), ChunkRange(1L, Some("100"), "200"))
      val (sealedChunks, workerNodes) = Await.result(
        SnapshotChunkWorker.executeViaGroupRouterAsync(
          system = system,
          groupRouter = groupRouter,
          slotCounterOpt = Some(slotCounter),
          taskId = "task-ddata",
          revision = 1L,
          ranges = ranges,
          pageRows = 50,
          clusterParallelism = 2,
          canceled = () => false
        ),
        10.seconds
      )
      sealedChunks.map(_.rowCount) shouldBe Vector(50, 50)
      workerNodes.nonEmpty shouldBe true

      // Verify PNCounter returns to 0 after chunks complete
      val slotProbe = TestProbe[CdcSnapshotSlotCounter.InFlightReply]()(system)
      slotCounter ! CdcSnapshotSlotCounter.GetInFlight(slotProbe.ref)
      slotProbe.receiveMessage(2.seconds).inFlightChunks shouldBe 0L

      // Verify JournalGuardian supervised spawn
      val jg = system.systemActorOf(JournalGuardian(), "spec-journal-guardian")
      val spawnedJournal = Await.result(JournalGuardian.acquire(jg, "spec-pid-1")(system), 3.seconds)
      spawnedJournal ! cn.xuyinyin.magic.cdc.journal.BootstrapJournal.Stop
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 20.seconds)
    }
  }

  "Graph completion" should "wait for journal termination after drain and stream failure" in {
    implicit val system: ActorSystem[Nothing] = localActorSystem("graph-release")
    try {
      for (failed <- Seq(false, true)) {
        val started = Promise[Unit]()
        val exited = Promise[Unit]()
        val graph = fakeGraph("release", new AtomicInteger(), failed, () => {
          started.success(())
          exited.future
        }).materialize()
        if (!failed) graph.stop()
        Await.result(started.future, 3.seconds)
        graph.completion.isCompleted shouldBe false
        exited.success(())
        if (failed) intercept[IllegalStateException](Await.result(graph.completion, 3.seconds))
        else Await.result(graph.completion, 3.seconds) shouldBe Done
      }
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  "TableActor handoff" should "drain snapshot or catch-up before releasing the shard without building a graph" in {
    val system = localActorSystem("snapshot-handoff")
    try {
      val shard = TestProbe[org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding.ShardCommand]()(system)
      for (phase <- Seq(TablePhase.Initializing, TablePhase.CatchingUp)) {
        val gate = Promise[Done]()
        val handoff = Promise[Unit]()
        val builds = new AtomicInteger(0)
        val actor = system.systemActorOf(TableActor.shardedWithPolicy("test", shard.ref,
          () => fakeGraph("test", builds)(system), TableActor.Policy(
            runSnapshot = Some(() => if (phase == TablePhase.Initializing) gate.future else Future.successful(Done)),
            runCatchUp = Some(() => gate.future), requestHandoff = () => { handoff.trySuccess(()); () })),
          "test-" + phase.toString)
        val reply = TestProbe[TableActor.Reply]()(system)
        val status = TestProbe[TableActor.PhaseReply]()(system)
        actor ! TableActor.Start(reply.ref)
        eventuallyPhase(actor, status, phase)
        actor ! TableActor.Passivate
        actor ! TableActor.Passivate
        Await.result(handoff.future, 2.seconds)
        actor ! TableActor.GetPhase(status.ref)
        status.expectMessage(TableActor.PhaseReply(phase, None))
        gate.success(Done)
        reply.expectMessage(TableActor.Failed("table handoff"))
        reply.expectTerminated(actor, 2.seconds)
        builds.get() shouldBe 0
      }
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  "Persistent journal handoff" should "recover every accepted revision across successive incarnations" in {
    import cn.xuyinyin.magic.cdc.journal.{BootstrapJournal, BootstrapProgress}
    val config = ConfigFactory.parseString("""
      pekko.actor.provider = local
      pekko.persistence.journal.plugin = "pekko.persistence.journal.inmem"
      pekko.persistence.snapshot-store.plugin = "pekko.persistence.snapshot-store.local"
      pekko.persistence.snapshot-store.local.dir = "target/journal-handoff-snapshots"
    """)
    implicit val system: ActorSystem[Nothing] = ActorSystem[Nothing](Behaviors.empty, "journal-reopen", config)
    try {
      val guardian = system.systemActorOf(JournalGuardian(), "guardian")
      val id = UUID.randomUUID().toString
      val state = TestProbe[BootstrapProgress]()(system)
      val writes = TestProbe[BootstrapJournal.Result]()(system)
      var owner = Await.result(JournalGuardian.acquire(guardian, id), 3.seconds)
      for (i <- 1L to 20L) {
        val progress = BootstrapProgress(revision = i, definition = "schema", executionId = "same-execution")
        owner ! BootstrapJournal.Write(i - 1, progress, writes.ref)
        writes.expectMessage(BootstrapJournal.Result(true, progress))
        val next = JournalGuardian.acquire(guardian, id)
        Await.result(JournalGuardian.release(owner), 3.seconds)
        owner = Await.result(next, 3.seconds)
        owner ! BootstrapJournal.Read(state.ref)
        state.expectMessage(progress)
        owner ! BootstrapJournal.Write(i - 1, progress, writes.ref)
        writes.expectMessage(BootstrapJournal.Result(false, progress))
      }
      Await.result(JournalGuardian.release(owner), 3.seconds)
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  "JournalGuardian" should "wait for termination, reject excess requests and discard expired handoffs" in {
    import cn.xuyinyin.magic.cdc.journal.BootstrapJournal
    import cn.xuyinyin.magic.cdc.model.CdcExecutionException
    implicit val system: ActorSystem[Nothing] = localActorSystem("journal-handoff")
    try {
      val guardian = system.systemActorOf(JournalGuardian.withJournal { _ =>
        Behaviors.receiveMessage[BootstrapJournal.Command] {
          case BootstrapJournal.Stop => Behaviors.stopped
          case _ => Behaviors.same
        }
      }, "guardian")
      def take(id: String) = Await.result(JournalGuardian.acquire(guardian, id), 2.seconds)
      val first = take("a")
      val next = JournalGuardian.acquire(guardian, "a")
      val independent = take("b")
      next.isCompleted shouldBe false
      intercept[CdcExecutionException](take("a"))
      first ! BootstrapJournal.Stop
      val second = Await.result(next, 2.seconds)
      second should not equal first
      intercept[CdcExecutionException](Await.result(JournalGuardian.acquire(guardian, "a", 50.millis), 2.seconds))
      second ! BootstrapJournal.Stop
      take("a") ! BootstrapJournal.Stop
      independent ! BootstrapJournal.Stop
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  "TableActor StashBuffer" should "stash Artery push batches arriving during async recovery and unstash into streaming" in {
    val system                        = localActorSystem("table-actor-stash-spec")
    implicit val ec: ExecutionContext = system.executionContext
    implicit val mat                  = SystemMaterializer(system).materializer
    val recoveryGate                  = Promise[TableGraphSettings]()
    try {
      val settings = TableGraphSettings("orders_stash", "src", "exec-1", "c" * 64)
      val capture = new TableGraphCapture {
        override def tableSource(
            s: String,
            n: String,
            e: String,
            a: Long,
            q: Long,
            b: Int,
            c: String
          )(implicit ec: ExecutionContext) =
          Source.maybe[CdcCapturedBatch].mapMaterializedValue(_ => NotUsed)
        override def acknowledgeTableBatch(
            s: String,
            n: String,
            c: String,
            b: CdcCapturedBatch,
            r: Long
          )(implicit ec: ExecutionContext) =
          Future.successful(Done)
      }
      val sink = new TableGraphSink {
        override def commit(
            sub: String,
            execId: String,
            b: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[BatchCommitResult] =
          Future.successful(
            Committed(
              BatchCheckpoint(
                b.sourceNodeId,
                b.partitionId,
                b.batchSequence,
                b.batchId,
                SourceCursor("L", "1", "{}"),
                1,
                1)))
      }
      val gatedJournal = new TableGraphJournal {
        override def persist(cp: BatchCheckpoint)(implicit ec: ExecutionContext) = Future.successful(1L)
        override def latest                                                      = None
        override def recover(s: TableGraphSettings)(implicit ec: ExecutionContext): Future[TableGraphSettings] =
          recoveryGate.future
      }
      val slowRecoveringGraph = new TableCdcGraph(capture, settings, sink, gatedJournal)

      val actor      = system.systemActorOf(TableActor(() => slowRecoveringGraph), "stash-table-actor")
      val replyProbe = TestProbe[TableActor.Reply]()(system)
      val inspProbe  = TestProbe[TableActor.ActorInspectionReply]()(system)

      actor ! TableActor.StartRecovered(replyProbe.ref)
      // Push Artery groups while actor is still in `recovering`
      actor ! TableActor.PushCapturedGroups(
        "orders_stash",
        Vector(PushedCaptureGroup("orders_stash", "orders_stash", "s1", 10L, 0L, "{\"id\":10}")))

      recoveryGate.success(settings)
      replyProbe.expectMessage(5.seconds, TableActor.Started)

      // Unstashed batch should be recorded in ActorTelemetry immediately upon entering `streaming`
      val deadline = System.nanoTime() + 3.seconds.toNanos
      var offered  = 0L
      while (offered < 1L && System.nanoTime() < deadline) {
        actor ! TableActor.InspectActor(inspProbe.ref)
        offered = inspProbe.receiveMessage(1.second).pushedGroupsOffered
        if (offered < 1L) Thread.sleep(20L)
      }
      offered shouldBe 1L
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  it should "auto-recover passivated cold TableActor on Artery push without resetting idle timer on status probes" in {
    val system                        = localActorSystem("cold-wake-spec")
    implicit val ec: ExecutionContext = system.executionContext
    implicit val mat                  = SystemMaterializer(system).materializer
    try {
      val pushedCount = new AtomicInteger(0)
      val settings    = TableGraphSettings("orders_cold", "src-1", "exec-cold", "d" * 64)
      val capture = new TableGraphCapture {
        override def tableSourceWithPush(
            sub: String,
            node: String,
            exec: String,
            after: Long,
            seq: Long,
            batchSize: Int,
            consumer: String
          )(implicit ec: ExecutionContext) =
          (
            Source.maybe[CdcCapturedBatch].mapMaterializedValue(_ => NotUsed),
            groups => { pushedCount.addAndGet(groups.size); () })

        override def tableSource(
            sub: String,
            node: String,
            exec: String,
            after: Long,
            seq: Long,
            batchSize: Int,
            consumer: String
          )(implicit ec: ExecutionContext) =
          Source.maybe[CdcCapturedBatch].mapMaterializedValue(_ => NotUsed)

        override def acknowledgeTableBatch(
            sub: String,
            node: String,
            consumer: String,
            b: CdcCapturedBatch,
            rev: Long
          )(implicit ec: ExecutionContext) =
          Future.successful(Done)
      }
      val sink = new TableGraphSink {
        override def commit(sub: String, exec: String, b: CdcCapturedBatch)(implicit ec: ExecutionContext) =
          Future.successful(
            Committed(
              BatchCheckpoint(
                b.sourceNodeId,
                b.partitionId,
                b.batchSequence,
                b.batchId,
                SourceCursor("L", "1", "{}"),
                1,
                1)))
      }
      val journal = new TableGraphJournal {
        override def persist(cp: BatchCheckpoint)(implicit ec: ExecutionContext) = Future.successful(1L)
        override def latest                                                      = None
      }

      val shardProbe =
        TestProbe[org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding.ShardCommand]()(system)
      val statusProbe = TestProbe[TableActor.Reply]()(system)
      val phaseProbe  = TestProbe[TableActor.PhaseReply]()(system)

      val actor = system.systemActorOf(
        TableActor.sharded(
          tableId = "orders_cold",
          shard = shardProbe.ref,
          graph = () => new TableCdcGraph(capture, settings, sink, journal),
          idlePassivateAfter = Some(300.millis),
          autoRecoverOnPush = Some(() => Future.successful(true))
        ),
        "cold-wake-actor"
      )

      // Actor starts in `idle` (simulating newly spawned cold entity on Artery push arrival)
      actor ! TableActor.PushCapturedGroups(
        "orders_cold",
        Vector(PushedCaptureGroup("orders_cold", "orders_cold", "s1", 42L, 0L, "{\"id\":42}"))
      )

      eventuallyPhase(actor, phaseProbe, TablePhase.Streaming)
      val waitPushDeadline = System.nanoTime() + 3.seconds.toNanos
      while (pushedCount.get() < 1 && System.nanoTime() < waitPushDeadline) Thread.sleep(20L)
      pushedCount.get() shouldBe 1

      // Repeated StartRecovered / Status probes must NOT prevent idle passivation
      actor ! TableActor.StartRecovered(statusProbe.ref)
      statusProbe.expectMessage(TableActor.Started)
      actor ! TableActor.Status(statusProbe.ref)
      statusProbe.expectMessage(TableActor.Running(true))

      shardProbe
        .expectMessageType[org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding.Passivate[_]](2.seconds)
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  it should "reply ChunkFailed immediately when SnapshotChunkWorker executeLocal throws synchronously" in {
    val system = localActorSystem("chunk-sync-err-spec")
    try {
      val worker = system.systemActorOf(
        SnapshotChunkWorker.poolBehavior(
          poolSize = 2,
          executeLocal = (_, _, _, _, _, _) => throw new IllegalStateException("TASK_NOT_FOUND_SYNC")
        ),
        "sync-fail-pool"
      )
      val replyProbe = TestProbe[SnapshotChunkWorker.Reply]()(system)
      worker ! SnapshotChunkWorker.ExecuteChunk("t1", "w1", 0L, None, "100", 50, replyProbe.ref)
      val failed = replyProbe.expectMessageType[SnapshotChunkWorker.ChunkFailed](2.seconds)
      failed.error should include("TASK_NOT_FOUND_SYNC")
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  private def eventuallyPhase(
      actor: org.apache.pekko.actor.typed.ActorRef[TableActor.Command],
      probe: TestProbe[TableActor.PhaseReply],
      expected: TablePhase): Unit = {
    val deadline = System.nanoTime() + 5.seconds.toNanos
    var matched  = false
    while (!matched && System.nanoTime() < deadline) {
      actor ! TableActor.GetPhase(probe.ref)
      val reply = probe.receiveMessage(1.second)
      if (reply.phase == expected) matched = true
      else Thread.sleep(20L)
    }
    matched shouldBe true
  }
}
