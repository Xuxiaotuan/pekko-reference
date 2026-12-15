package cn.xuyinyin.magic.cdc.worker.cluster

import cn.xuyinyin.magic.cdc.cluster.CdcRuntimeLeaseStore
import cn.xuyinyin.magic.cdc.journal.{BootstrapProgress, DurableStateBootstrapJournal, MonotonicRevisionFence}
import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  CdcOperation,
  Committed,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.schema.{
  CdcSchemaEvolution,
  CdcSchemaEvolutionExecutor,
  CdcTableSchema,
  SchemaEvolutionPolicy,
  SchemaEvolutionResult
}
import cn.xuyinyin.magic.cdc.spi.SinkApplyEngine
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.OnlineDdlTableGraphEvolver
import cn.xuyinyin.magic.cdc.worker.cluster.HotShardLoadBalancer._
import cn.xuyinyin.magic.cdc.worker.stream.{SubSpanBatchPipeline, TableCdcGraph, TableGraphJournal, TableGraphSettings}

import com.typesafe.config.ConfigFactory
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.persistence.testkit.PersistenceTestKitDurableStateStorePlugin
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.sql.{Connection, DriverManager, Types}
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration._

/**
 * v1.2 D1.1 / D1.2 & v1.3 E1.2/E1.3 verification suite covering:
 *   1. Shard-level rebalancing granularity (`shard -> multiple TableActor entities`, proving
 *      `HotShardLoadBalancer` + `ExternalShardAllocation` moves whole shards with collateral
 *      sibling passivation rather than isolated single-table moves).
 *   2. Handoff & stale-owner writer fencing (`CdcRuntimeLeaseStore` epoch/leaseId fencing plus
 *      `DurableStateBootstrapJournal` revision CAS and `MonotonicRevisionFence`), proving a
 *      returning stale owner cannot renew, release, or advance state once a new epoch is active.
 *   3. Online DDL in-flight barrier & unknown-outcome recovery (`SubSpanBatchPipeline.wrapSchemaEvolver`
 *      draining all old-schema lanes before DDL, aborting DDL when an old-schema batch poisons the
 *      epoch, and idempotent metadata inspection on crash retry).
 */
final class ShardMigrationHandoffSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {

  Class.forName("org.h2.Driver")

  private val testKit = ActorTestKit(
    "shard-migration-handoff-spec",
    PersistenceTestKitDurableStateStorePlugin.config.withFallback(
      ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
    )
  )

  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  private def openH2MySql(tag: String): () => Connection = {
    val db  = s"${tag}_${UUID.randomUUID().toString.replace("-", "")}"
    val url = s"jdbc:h2:mem:$db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    () => DriverManager.getConnection(url, "sa", "")
  }

  "v1.2 D1.1 shard rebalancing granularity" should {

    "map multiple TableActor entities onto each shard and plan whole-shard migrations rather than single-table moves" in {
      val numShards = 100
      val tableIds  = (1 to 400).map(i => f"task-${i}%04d").toVector

      // Mirror WorkerGuardian / Pekko HashCodeMessageExtractor shard bucketing
      val byShard: Map[String, Vector[String]] =
        tableIds.groupBy(id => math.abs(id.hashCode % numShards).toString)

      // Prove shard -> multiple entities (at 400 tables / 100 shards, many shards host > 1 table)
      val multiEntityShards = byShard.filter(_._2.size >= 3)
      multiEntityShards should not be empty

      val (hotShardId, coLocatedEntities) = multiEntityShards.head
      coLocatedEntities.size should be >= 3

      val now = 200000L
      val worker1 = NodeShardLoadSnapshot(
        nodeAddress = "pekko://pekko-cdc@worker-1:2551",
        totalRowsPerSec = 4200.0,
        blockingQueueDepth = 4,
        hotShards = Vector(
          ShardLoadMetric(hotShardId, rowsPerSec = 1400.0, avgApplyMs = 6.0, bootstrapping = false),
          ShardLoadMetric("boot-shard", rowsPerSec = 1800.0, avgApplyMs = 12.0, bootstrapping = true)
        ),
        reportedAtMs = now
      )
      val worker2 = NodeShardLoadSnapshot(
        nodeAddress = "pekko://pekko-cdc@worker-2:2551",
        totalRowsPerSec = 200.0,
        blockingQueueDepth = 0,
        hotShards = Vector.empty,
        reportedAtMs = now
      )

      val planned = HotShardLoadBalancer.planMigrations(
        snapshots = Vector(worker1, worker2),
        cooldownUntilMs = Map.empty,
        nowMs = now,
        policy = RebalancePolicy(maxMigrationsPerCycle = 2)
      )

      // Exactly one whole-shard move planned; bootstrapping shard skipped
      planned.size shouldBe 1
      planned.head.shardId shouldBe hotShardId
      planned.head.fromNode shouldBe worker1.nodeAddress
      planned.head.toNode shouldBe worker2.nodeAddress

      // Collateral blast radius: all entities hashed into `hotShardId` move together upon shard rebalance
      val affectedTables = byShard(planned.head.shardId)
      affectedTables shouldBe coLocatedEntities
      affectedTables.size should be >= 3
    }
  }

  "v1.2 D1.2 handoff and stale-owner lease fencing" should {

    "reject all lease mutations from a returning stale capture owner after a higher epoch acquires ownership" in {
      val open   = openH2MySql("cdc_lease_fence")
      val leases = new CdcRuntimeLeaseStore(open)
      leases.initialize()

      // 1. Owner A acquires epoch 1 and becomes ACTIVE
      val leaseA = leases.acquireCapture("primary", "src-uuid-1", "capture-pod-a").get
      leaseA.ownerEpoch shouldBe 1L
      leases.markCaptureActive(leaseA) shouldBe true
      leases.renewCapture(leaseA, ttlMillis = 5000L) shouldBe true

      // Concurrent acquisition while Owner A is ACTIVE is refused (zero dual active writers)
      leases.acquireCapture("primary", "src-uuid-1", "capture-pod-b") shouldBe None

      // 2. Owner A begins graceful handoff: DRAINING (bounded grace) -> STOPPED
      leases.markDraining(leaseA, graceMillis = 15000L) shouldBe true
      leases.currentCapture("primary").get.state shouldBe "DRAINING"
      leases.currentCapture("primary").get.leaseExpiresAt shouldBe defined
      // Cannot renew once DRAINING
      leases.renewCapture(leaseA, ttlMillis = 5000L) shouldBe false

      leases.releaseCapture(leaseA, "STOPPED") shouldBe true

      // 3. Owner B acquires epoch 2 and becomes ACTIVE
      val leaseB = leases.acquireCapture("primary", "src-uuid-1", "capture-pod-b").get
      leaseB.ownerEpoch shouldBe 2L
      leaseB.ownerAttempt should not be leaseA.ownerAttempt
      leaseB.leaseId should not be leaseA.leaseId
      leases.markCaptureActive(leaseB) shouldBe true

      // 4. Returning stale Owner A attempts every fenced mutation -> ALL MUST BE REJECTED
      leases.renewCapture(leaseA, ttlMillis = 5000L) shouldBe false
      leases.markDraining(leaseA, graceMillis = 15000L) shouldBe false
      leases.releaseCapture(leaseA, "STOPPED") shouldBe false
      leases.markCaptureActive(leaseA) shouldBe false

      // 5. Owner B remains the sole ACTIVE owner at epoch 2 and can still renew
      val current = leases.currentCapture("primary").get
      current.state shouldBe "ACTIVE"
      current.lease.ownerEpoch shouldBe 2L
      current.lease.incarnation shouldBe "capture-pod-b"
      leases.renewCapture(leaseB, ttlMillis = 5000L) shouldBe true
    }

    "fence out a stale TableActor worker via DurableState revision CAS and MonotonicRevisionFence after shard handoff" in {
      val pid     = DurableStateBootstrapJournal.persistenceIdFor("primary", "handoff_tbl_01")
      val journal = testKit.spawn(DurableStateBootstrapJournal(pid))
      val writeP  = testKit.createTestProbe[DurableStateBootstrapJournal.WriteResult]()
      val readP   = testKit.createTestProbe[BootstrapProgress]()
      val fence   = new MonotonicRevisionFence

      // Old worker incarnation writes rev=1, deltaAfter=100 and advances consumer floor
      val rev1 = BootstrapProgress(
        revision = 1L,
        phase = "STREAMING",
        definition = "def-hash",
        executionId = "exec-1",
        deltaAfter = 100L,
        batchSequence = 1L)
      journal ! DurableStateBootstrapJournal.Write(expectedRevision = 0L, rev1, writeP.ref)
      writeP.receiveMessage() shouldBe a[DurableStateBootstrapJournal.Accepted]
      fence.advance("consumer-handoff-1", floorSeq = 100L, journalRevision = 1L).accepted shouldBe true

      // Shard migrates: new owner incarnation recovers rev=1 and advances to rev=2, deltaAfter=200
      val rev2 = rev1.copy(revision = 2L, deltaAfter = 200L, batchSequence = 2L)
      journal ! DurableStateBootstrapJournal.Write(expectedRevision = 1L, rev2, writeP.ref)
      writeP.receiveMessage() shouldBe a[DurableStateBootstrapJournal.Accepted]
      fence.advance("consumer-handoff-1", floorSeq = 200L, journalRevision = 2L).accepted shouldBe true

      // Returning stale owner (holding cached expectedRevision=1) attempts both a journal write and a floor ACK
      val staleWrite = rev1.copy(revision = 2L, deltaAfter = 150L, batchSequence = 2L)
      journal ! DurableStateBootstrapJournal.Write(expectedRevision = 1L, staleWrite, writeP.ref)
      writeP.receiveMessage() shouldBe a[DurableStateBootstrapJournal.Rejected]

      val staleAck = fence.advance("consumer-handoff-1", floorSeq = 999L, journalRevision = 1L)
      staleAck.accepted shouldBe false
      staleAck.effectiveFloorSeq shouldBe 200L
      staleAck.effectiveJournalRevision shouldBe 2L

      // Authoritative state remains strictly at rev=2, deltaAfter=200
      journal ! DurableStateBootstrapJournal.Read(readP.ref)
      val current = readP.receiveMessage()
      current.revision shouldBe 2L
      current.deltaAfter shouldBe 200L
    }
  }

  "v1.3 E1.2 / E1.3 Online DDL in-flight barrier and unknown-outcome recovery" should {

    val proto = CdcGroupProtocol("ddl-fence-sub", "gen-1", "44444444-4444-4444-4444-444444444444")

    def schemaJson(cols: Vector[String]): String =
      s"""{"primaryKeyColumnNames":["id"],"columns":[${cols.mkString(",")}]}"""

    val idCol    = s"""{"name":"id","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
    val valCol   = s"""{"name":"amount","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
    val extraCol = s"""{"name":"tag","jdbcType":${Types.VARCHAR},"typeName":"VARCHAR","optional":true,"length":64,"charsetName":"utf8mb4"}"""

    val schemaV1 = CdcTableSchema.parse(schemaJson(Vector(idCol, valCol)))
    val schemaV2 = CdcTableSchema.parse(schemaJson(Vector(idCol, valCol, extraCol)))

    def makeGroup(pos: Long, id: Long, amount: Int, tagOpt: Option[String]): String = {
      val fields = Map[String, JsValue]("id" -> JsNumber(id), "amount" -> JsNumber(amount)) ++
        tagOpt.map(t => "tag" -> JsString(t))
      val env = CdcEnvelope(
        1,
        CdcOperation.Create,
        JsObject("id" -> JsNumber(id)),
        None,
        Some(JsObject(fields)),
        CdcSourcePosition("cap-ddl", "shop", "orders_ddl", snapshot = false, Some("bin.1"), Some(pos), Some(0), None)
      )
      CdcGroup(CdcGroup.id(proto, env), Vector("single.c" -> env)).canonicalJson
    }

    def makeBatch(batchSeq: Long, logSeq: Long, schema: CdcTableSchema, rows: Vector[String]): CdcCapturedBatch = {
      val cur = JsObject(
        "sequence"          -> JsNumber(logSeq),
        "schemaFingerprint" -> JsString(schema.schemaId)
      ).compactPrint
      CdcCapturedBatch("bootstrap", "orders_ddl", batchSeq, s"b-$batchSeq", CdcCaptureCursor("L", cur, cur), rows)
    }

    "drain every in-flight old-schema lane BEFORE executing V2 online DDL in TableCdcGraph" in {
      implicit val ec: ExecutionContext = testKit.system.executionContext
      implicit val mat                  = SystemMaterializer(testKit.system).materializer

      val timeline      = new CopyOnWriteArrayList[String]()
      val v1Started     = Promise[Unit]()
      val releaseV1Gate = Promise[Unit]()

      val rawSink = new SinkApplyEngine {
        override def commit(
            subscriptionId: String,
            executionId: String,
            batch: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[BatchCommitResult] = {
          val ckpt = BatchCheckpoint(
            batch.sourceNodeId,
            batch.partitionId,
            batch.batchSequence,
            batch.batchId,
            batch.cursor.toSourceCursor,
            batch.rows.size.toLong,
            batch.rows.size.toLong)
          if (batch.batchSequence == 0L) {
            v1Started.trySuccess(())
            releaseV1Gate.future.map { _ =>
              timeline.add(s"v1-commit-done:${batch.batchId}")
              Committed(ckpt)
            }(ec)
          } else {
            timeline.add(s"v2-commit-done:${batch.batchId}")
            Future.successful(Committed(ckpt))
          }
        }
      }

      val pipeline = new SubSpanBatchPipeline(rawSink, subSpanParallelism = 4, explicitProtocol = Some(proto))

      val openTarget = openH2MySql("cdc_ddl_barrier")
      val c          = openTarget()
      try {
        val st = c.createStatement()
        try st.execute("CREATE TABLE orders_ddl(id INT PRIMARY KEY, amount INT NOT NULL)")
        finally st.close()
      } finally c.close()

      val ddlExec = new CdcSchemaEvolutionExecutor(openTarget)
      ddlExec.initialize()

      val rawEvolver = new OnlineDdlTableGraphEvolver(
        captureId = "cap-ddl",
        targetTable = "orders_ddl",
        initialSchema = schemaV1,
        resolveLatestSchema = () => Some(schemaV2),
        executor = ddlExec,
        policy = SchemaEvolutionPolicy(allowDropColumn = false),
        mysqlDialect = false,
        onEvolved = (_, to, _) => { timeline.add(s"ddl-applied:${to.schemaId}"); () },
        resolveSchemaById = id =>
          if (id == schemaV1.schemaId) Some(schemaV1)
          else if (id == schemaV2.schemaId) Some(schemaV2)
          else None
      )
      val wrappedEvolver = pipeline.wrapSchemaEvolver(rawEvolver)

      val b0 = makeBatch(0L, 10L, schemaV1, Vector(makeGroup(10L, 1L, 100, None), makeGroup(11L, 2L, 200, None)))
      val b1 = makeBatch(1L, 20L, schemaV2, Vector(makeGroup(20L, 3L, 300, Some("new-col"))))

      val latestCkpt = new AtomicReference[Option[BatchCheckpoint]](None)
      val journal = new TableGraphJournal {
        override def persist(checkpoint: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
          latestCkpt.set(Some(checkpoint))
          Future.successful(checkpoint.batchSequence + 1L)
        }
        override def latest: Option[BatchCheckpoint] = latestCkpt.get()
      }
      val capture = new TableGraphCapture {
        override def tableSource(
            subscriptionId: String,
            sourceNodeId: String,
            executionId: String,
            after: Long,
            sequence: Long,
            batchSize: Int,
            consumerId: String
          )(implicit ec: ExecutionContext): Source[CdcCapturedBatch, NotUsed] =
          Source(Vector(b0, b1))

        override def acknowledgeTableBatch(
            subscriptionId: String,
            sourceNodeId: String,
            consumerId: String,
            batch: CdcCapturedBatch,
            journalRevision: Long
          )(implicit ec: ExecutionContext): Future[Done] = Future.successful(Done)
      }

      val graph = new TableCdcGraph(
        capture,
        TableGraphSettings("ddl-fence-sub", "bootstrap", "exec-ddl", "b" * 64, pipelineWindow = 4),
        pipeline,
        journal,
        ec,
        wrappedEvolver)(mat, ec)

      val materialized = graph.materialize()

      // Wait until V1 lanes are actively in-flight; give V2 ample time to hit the barrier
      Await.result(v1Started.future, 5.seconds)
      Thread.sleep(100L)

      // Online DDL MUST NOT have executed yet while V1 lanes are still in-flight!
      timeline.toArray.toVector.exists(_.toString.startsWith("ddl-applied:")) shouldBe false

      // Release V1 lanes -> all V1 commits finish FIRST, THEN DDL executes, THEN V2 commits!
      releaseV1Gate.trySuccess(())
      Await.result(materialized.completion, 10.seconds)

      val events = timeline.toArray.map(_.toString).toVector
      val ddlIdx = events.indexWhere(_.startsWith("ddl-applied:"))
      ddlIdx should be > 0
      val v1Indices = events.zipWithIndex.collect { case (e, i) if e.startsWith("v1-commit-done:") => i }
      val v2Indices = events.zipWithIndex.collect { case (e, i) if e.startsWith("v2-commit-done:") => i }
      v1Indices should not be empty
      v2Indices should not be empty
      v1Indices.max should be < ddlIdx
      v2Indices.min should be > ddlIdx
    }

    "abort online DDL without mutating target schema if a prior in-flight old-schema batch fails" in {
      implicit val ec: ExecutionContext = testKit.system.executionContext
      val ddlInvocations                = new AtomicInteger(0)
      val v1Gate                        = Promise[Unit]()

      val failingSink = new SinkApplyEngine {
        override def commit(
            subscriptionId: String,
            executionId: String,
            batch: CdcCapturedBatch
          )(implicit sinkEc: ExecutionContext): Future[BatchCommitResult] =
          v1Gate.future.flatMap(_ => Future.failed(new IllegalStateException("simulated V1 target write failure")))(sinkEc)
      }

      val pipeline = new SubSpanBatchPipeline(failingSink, subSpanParallelism = 4, explicitProtocol = Some(proto))
      val spyEvolver = new cn.xuyinyin.magic.cdc.spi.TargetSchemaEvolver {
        override def ensureSchema(
            subscriptionId: String,
            batch: CdcCapturedBatch
          )(implicit evolverEc: ExecutionContext): Future[Done] = {
          ddlInvocations.incrementAndGet()
          Future.successful(Done)
        }
      }
      val wrapped = pipeline.wrapSchemaEvolver(spyEvolver)

      val b0 = makeBatch(0L, 10L, schemaV1, Vector(makeGroup(10L, 1L, 100, None)))
      val b1 = makeBatch(1L, 20L, schemaV2, Vector(makeGroup(20L, 2L, 200, Some("v2"))))

      // Prime V1 schema and enqueue failing V1 batch onto lanes
      Await.result(wrapped.ensureSchema("ddl-fence-sub", b0)(ec), 5.seconds)
      ddlInvocations.get() shouldBe 1
      val v1CommitFut = pipeline.commit("ddl-fence-sub", "exec-1", b0)(ec)

      // V2 enters barrier while V1 is still in-flight
      val v2EnsureFut = wrapped.ensureSchema("ddl-fence-sub", b1)(ec)

      // V1 fails -> poisons epoch -> V2 ensureSchema MUST fail WITHOUT calling underlying DDL evolver!
      v1Gate.trySuccess(())
      intercept[IllegalStateException](Await.result(v1CommitFut, 5.seconds))
      intercept[IllegalStateException](Await.result(v2EnsureFut, 5.seconds))
      ddlInvocations.get() shouldBe 1
    }

    "recover safely from DDL-unknown-outcome crash where target ALTER TABLE succeeded before audit row write" in {
      val openTarget = openH2MySql("cdc_ddl_unknown_outcome")
      val c          = openTarget()
      try {
        val st = c.createStatement()
        try {
          // Simulate post-crash target: `tag` column ALREADY exists from implicit-commit DDL,
          // while `pekko_cdc_schema_evolutions_v1` has NO `APPLIED` audit row yet!
          st.execute("CREATE TABLE orders_ddl(id INT PRIMARY KEY, amount INT NOT NULL, tag VARCHAR(64) NULL)")
          st.execute("INSERT INTO orders_ddl VALUES(1, 50, NULL)")
        } finally st.close()
      } finally c.close()

      val plan = CdcSchemaEvolution.plan(
        "orders_ddl",
        schemaV1,
        schemaV2,
        SchemaEvolutionPolicy(allowDropColumn = false),
        mysqlDialect = false
      ) match {
        case SchemaEvolutionResult.EvolutionPlanned(p) => p
        case other                                     => fail(s"expected EvolutionPlanned, got $other")
      }

      val executor = new CdcSchemaEvolutionExecutor(openTarget)
      executor.initialize()

      // First recovery pass inspects live target columns, skips duplicate ADD COLUMN, and records APPLIED
      val audit1 = executor.applyPlan("cap-ddl", plan, now = 1000L)
      audit1.status shouldBe "APPLIED"

      // Subsequent retry short-circuits via persisted APPLIED audit record
      val audit2 = executor.applyPlan("cap-ddl", plan, now = 2000L)
      audit2.evolutionId shouldBe audit1.evolutionId
      audit2.status shouldBe "APPLIED"
    }
  }
}
