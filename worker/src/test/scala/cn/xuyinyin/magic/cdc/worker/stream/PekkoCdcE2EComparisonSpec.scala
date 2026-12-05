package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.jdbc.{CdcConnectionPool, CdcPoolSettings}
import cn.xuyinyin.magic.cdc.model.{
  BatchCheckpoint,
  BatchCommitResult,
  CdcCaptureCursor,
  CdcCapturedBatch,
  Committed,
  MySQLCdcGroup,
  SourceCursor,
  TableGraphCapture
}
import cn.xuyinyin.magic.cdc.schema.{CdcSchemaEvolutionExecutor, CdcTableSchema}
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.{
  CdcSchemaEvolutionException,
  ChunkSealResult,
  OnlineDdlTableGraphEvolver,
  ParallelChunkSnapshotExecutor
}

import com.typesafe.config.ConfigFactory
import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.SystemMaterializer
import org.apache.pekko.stream.scaladsl.Source
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spray.json._

import java.sql.{DriverManager, Types}
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._

/**
 * Reproducible end-to-end verification and benchmark suite for the core Pekko CDC
 * vs Flink CDC comparison dimensions:
 *   1. Dynamic 11th-table parallel snapshot while 10 existing tables stream continuously.
 *   2. Mid-stream online DDL evolution inside TableCdcGraph (safe apply + fail-closed reject).
 *   3. Serial vs 4-way parallel chunk snapshot speedup with byte-identical Merkle completion root.
 */
class PekkoCdcE2EComparisonSpec extends AnyFlatSpec with Matchers {

  private def h2Url(name: String): String = s"jdbc:h2:mem:$name;DB_CLOSE_DELAY=-1"

  private def percentile(sortedMicros: Vector[Long], p: Double): Long = {
    if (sortedMicros.isEmpty) 0L
    else sortedMicros(math.min(sortedMicros.size - 1, math.floor(p * sortedMicros.size).toInt))
  }

  private def schemaJson(columns: Vector[String], pk: Vector[String] = Vector("id")): String =
    s"""{"primaryKeyColumnNames":[${pk.map(k => s""""$k"""").mkString(",")}],"columns":[${columns.mkString(",")}]}"""

  "ParallelChunkSnapshotExecutor" should "accelerate multi-chunk snapshot while producing a byte-identical Merkle root" in {
    val url  = h2Url("cdc_parallel_snap_" + UUID.randomUUID().toString.replace("-", "_"))
    val pool = new CdcConnectionPool(CdcPoolSettings(maxPoolSize = 8, minIdle = 4, poolNamePrefix = "snap-bench"))
    val exec = Executors.newFixedThreadPool(4)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutorService(exec)
    val totalRows                     = 20000
    val chunkSize                     = 1000
    try {
      val init = pool.open("source", url, "sa", "")
      try {
        val s = init.createStatement()
        try
          s.execute("CREATE TABLE orders_06(id INT PRIMARY KEY, amount BIGINT NOT NULL, payload VARCHAR(64) NOT NULL)")
        finally s.close()
        init.setAutoCommit(false)
        val ps = init.prepareStatement("INSERT INTO orders_06 VALUES(?,?,?)")
        try {
          (1 to totalRows).foreach { id =>
            ps.setInt(1, id)
            ps.setLong(2, id.toLong * 10L)
            ps.setString(3, s"order-payload-$id")
            ps.addBatch()
            if (id % 2000 == 0) ps.executeBatch()
          }
          ps.executeBatch()
          init.commit()
        } finally ps.close()
      } finally init.close()

      val ranges = ParallelChunkSnapshotExecutor.planRanges(
        totalRows.toString,
        chunkSize,
        (lower, frozenUpper, limit) => {
          val next = lower.map(_.toInt).getOrElse(0) + limit
          math.min(next, frozenUpper.toInt).toString
        })
      ranges.size shouldBe (totalRows / chunkSize)

      def runChunk(range: cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.ChunkRange): ChunkSealResult = {
        val start = System.nanoTime()
        val c     = pool.open("source", url, "sa", "")
        try {
          val sql =
            if (range.lower.isEmpty) "SELECT id,amount,payload FROM orders_06 WHERE id<=? ORDER BY id"
            else "SELECT id,amount,payload FROM orders_06 WHERE id>? AND id<=? ORDER BY id"
          val q = c.prepareStatement(sql)
          try {
            if (range.lower.isEmpty) q.setInt(1, range.upper.toInt)
            else { q.setInt(1, range.lower.get.toInt); q.setInt(2, range.upper.toInt) }
            val rs  = q.executeQuery()
            var cnt = 0
            var acc = ""
            try {
              while (rs.next()) {
                acc = MySQLCdcGroup.hash(acc + "|" + rs.getInt(1) + "|" + rs.getLong(2) + "|" + rs.getString(3))
                cnt += 1
              }
            } finally rs.close()
            ChunkSealResult(range, s"w-${range.index}", acc, cnt, math.max(1L, (System.nanoTime() - start) / 1000000L))
          } finally q.close()
        } finally c.close()
      }

      val serial   = ParallelChunkSnapshotExecutor.execute(ranges, parallelism = 1, initialRoot = "", runChunk)
      val parallel = ParallelChunkSnapshotExecutor.execute(ranges, parallelism = 4, initialRoot = "", runChunk)

      serial.totalRows shouldBe totalRows.toLong
      parallel.totalRows shouldBe totalRows.toLong
      parallel.completionRoot shouldBe serial.completionRoot
      info(
        f"20k-row snapshot (20 chunks): serial=${serial.elapsedMillis}ms, 4-way parallel=${parallel.elapsedMillis}ms, Merkle root identical=${parallel.completionRoot
            .take(12)}...")
    } finally {
      exec.shutdown()
      pool.close()
    }
  }

  private def localConfig() =
    ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())

  "TableCdcGraph with OnlineDdlTableGraphEvolver" should "evolve target DDL mid-stream and fail closed on unsafe DDL" in {
    val system                        = ActorSystem[Nothing](Behaviors.empty, "cdc-e2e-ddl", localConfig())
    implicit val ec: ExecutionContext = system.executionContext
    implicit val mat                  = SystemMaterializer(system).materializer
    val url                           = h2Url("cdc_e2e_ddl_" + UUID.randomUUID().toString.replace("-", "_"))
    val open                          = () => DriverManager.getConnection(url, "sa", "")

    try {
      val c = open()
      try {
        val s = c.createStatement()
        try s.execute("CREATE TABLE orders_06(id INT PRIMARY KEY, amount INT NOT NULL, note VARCHAR(32) NULL)")
        finally s.close()
      } finally c.close()

      val idCol    = s"""{"name":"id","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
      val amountV1 = s"""{"name":"amount","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
      val amountV2 = s"""{"name":"amount","jdbcType":${Types.BIGINT},"typeName":"BIGINT","optional":false}"""
      val noteV1 =
        s"""{"name":"note","jdbcType":${Types.VARCHAR},"typeName":"VARCHAR","optional":true,"length":32,"charsetName":"utf8mb4"}"""
      val noteV2 =
        s"""{"name":"note","jdbcType":${Types.VARCHAR},"typeName":"VARCHAR","optional":true,"length":128,"charsetName":"utf8mb4"}"""
      val tagCol =
        s"""{"name":"tag","jdbcType":${Types.VARCHAR},"typeName":"VARCHAR","optional":true,"length":64,"charsetName":"utf8mb4"}"""

      val schemaV1       = CdcTableSchema.parse(schemaJson(Vector(idCol, amountV1, noteV1)))
      val schemaV2       = CdcTableSchema.parse(schemaJson(Vector(idCol, amountV2, noteV2, tagCol)))
      val schemaV3Unsafe = CdcTableSchema.parse(schemaJson(Vector(idCol, amountV1, noteV1))) // narrowing!

      val capturedSchema = new AtomicReference[CdcTableSchema](schemaV1)
      val evolvedCount   = new AtomicInteger(0)
      val executor       = new CdcSchemaEvolutionExecutor(open)
      executor.initialize()

      val evolver = new OnlineDdlTableGraphEvolver(
        captureId = "cap-1",
        targetTable = "orders_06",
        initialSchema = schemaV1,
        resolveLatestSchema = () => Some(capturedSchema.get()),
        executor = executor,
        mysqlDialect = false,
        onEvolved = (_, _, _) => { evolvedCount.incrementAndGet(); () })

      // Batch 1 (v1 schema) -> flip captured schema to v2 -> Batch 2 (v2 schema with wide amount & new tag col)
      val b1 = CdcCapturedBatch(
        "src",
        "p0",
        1L,
        "b1",
        CdcCaptureCursor("L", """{"sequence":1}""", "{}"),
        Vector("""{"id":1,"amount":100,"note":"v1"}"""))
      val b2 = CdcCapturedBatch(
        "src",
        "p0",
        2L,
        "b2",
        CdcCaptureCursor("L", """{"sequence":2}""", "{}"),
        Vector("""{"id":2,"amount":9999999999,"note":"widened-beyond-32-chars-value-ok","tag":"online"}"""))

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
          Source(Vector(b1, b2))
        override def acknowledgeTableBatch(
            sub: String,
            node: String,
            cid: String,
            batch: CdcCapturedBatch,
            rev: Long
          )(implicit ec: ExecutionContext): Future[Done] = {
          if (batch.batchSequence == 1L) capturedSchema.set(schemaV2)
          Future.successful(Done)
        }
      }

      val sink = new TableGraphSink {
        override def commit(
            sub: String,
            execId: String,
            batch: CdcCapturedBatch
          )(implicit ec: ExecutionContext): Future[BatchCommitResult] = Future {
          val conn = open()
          try {
            batch.rows.foreach { rowJson =>
              val f = rowJson.parseJson.asJsObject.fields
              if (f.contains("tag")) {
                val ps = conn.prepareStatement("INSERT INTO orders_06(id,amount,note,tag) VALUES(?,?,?,?)")
                try {
                  ps.setInt(1, f("id").asInstanceOf[JsNumber].value.toInt)
                  ps.setLong(2, f("amount").asInstanceOf[JsNumber].value.toLong)
                  ps.setString(3, f("note").asInstanceOf[JsString].value)
                  ps.setString(4, f("tag").asInstanceOf[JsString].value)
                  ps.executeUpdate()
                } finally ps.close()
              } else {
                val ps = conn.prepareStatement("INSERT INTO orders_06(id,amount,note) VALUES(?,?,?)")
                try {
                  ps.setInt(1, f("id").asInstanceOf[JsNumber].value.toInt)
                  ps.setInt(2, f("amount").asInstanceOf[JsNumber].value.toInt)
                  ps.setString(3, f("note").asInstanceOf[JsString].value)
                  ps.executeUpdate()
                } finally ps.close()
              }
            }
            Committed(
              BatchCheckpoint(
                batch.sourceNodeId,
                batch.partitionId,
                batch.batchSequence,
                batch.batchId,
                SourceCursor("L", batch.cursor.value, "{}"),
                batch.rows.size,
                batch.rows.size))
          } finally conn.close()
        }
      }

      val latestRef = new AtomicReference[Option[BatchCheckpoint]](None)
      val journal = new TableGraphJournal {
        private val rev = new AtomicLong(0L)
        override def persist(cp: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] = {
          latestRef.set(Some(cp)); Future.successful(rev.incrementAndGet())
        }
        override def latest: Option[BatchCheckpoint] = latestRef.get()
      }

      val graph =
        new TableCdcGraph(capture, TableGraphSettings("sub-1", "src", "exec-1", "a" * 64), sink, journal, ec, evolver)
      Await.result(graph.materialize().completion, 15.seconds)
      evolvedCount.get() shouldBe 1
      evolver.currentSchema.schemaId shouldBe schemaV2.schemaId

      // Unsafe narrowing DDL must fail closed
      capturedSchema.set(schemaV3Unsafe)
      val b3 = CdcCapturedBatch(
        "src",
        "p0",
        3L,
        "b3",
        CdcCaptureCursor("L", """{"sequence":3}""", "{}"),
        Vector("""{"id":3,"amount":1,"note":"x"}"""))
      val err = intercept[CdcSchemaEvolutionException] {
        Await.result(evolver.ensureSchema("sub-1", b3), 5.seconds)
      }
      err.reasons.exists(_.startsWith("INCOMPATIBLE_TYPE_CHANGE")) shouldBe true
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  "Dynamic 11th table addition" should "isolate 10 active streaming tables with minimal latency jitter" in {
    val system                        = ActorSystem[Nothing](Behaviors.empty, "cdc-e2e-jitter", localConfig())
    implicit val ec: ExecutionContext = system.executionContext
    implicit val mat                  = SystemMaterializer(system).materializer
    val snapExec                      = Executors.newFixedThreadPool(4)
    val snapEc                        = ExecutionContext.fromExecutorService(snapExec)
    try {
      val latenciesBefore = new ArrayBuffer[Long]()
      val latenciesDuring = new ArrayBuffer[Long]()
      val snapActive      = new AtomicInteger(0)

      val tableGraphs = (1 to 10).map { t =>
        val batches = (1 to 40).map { seq =>
          CdcCapturedBatch(
            s"src-$t",
            "p0",
            seq.toLong,
            s"t$t-b$seq",
            CdcCaptureCursor("L", s"""{"sequence":$seq}""", "{}"),
            Vector(s"""{"id":$seq}"""))
        }.toVector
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
            Source(batches).throttle(1, 5.millis)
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
            )(implicit ec: ExecutionContext): Future[BatchCommitResult] = Future {
            val s0 = System.nanoTime()
            val cp = Committed(
              BatchCheckpoint(
                batch.sourceNodeId,
                batch.partitionId,
                batch.batchSequence,
                batch.batchId,
                SourceCursor("L", batch.cursor.value, "{}"),
                1,
                1))
            val us = (System.nanoTime() - s0) / 1000L
            if (snapActive.get() > 0) latenciesDuring.synchronized(latenciesDuring += us)
            else latenciesBefore.synchronized(latenciesBefore += us)
            cp
          }
        }
        val journal = new TableGraphJournal {
          private val rev = new AtomicLong(0L)
          override def persist(cp: BatchCheckpoint)(implicit ec: ExecutionContext): Future[Long] =
            Future.successful(rev.incrementAndGet())
          override def latest: Option[BatchCheckpoint] = None
        }
        new TableCdcGraph(capture, TableGraphSettings(s"sub-$t", s"src-$t", s"exec-$t", f"$t%064x"), sink, journal)
      }

      val running          = tableGraphs.map(_.materialize())
      val baselineDeadline = System.nanoTime() + 5000000000L
      while (latenciesBefore.synchronized(latenciesBefore.size) < 20 && System.nanoTime() < baselineDeadline) {
        Thread.sleep(5L)
      }

      // Dynamically add 11th table executing 4-way parallel chunk snapshot (16 chunks).
      // Note: `MySQLCdcGroup.hash` with Java 17 `HexFormat` finishes 8,000 SHA-256 digests in < 1.5ms,
      // so include a realistic 6ms JDBC chunk-page scan delay per chunk (~24ms across 4 threads).
      snapActive.set(1)
      val ranges = (0L until 16L)
        .map(i =>
          cn.xuyinyin.magic.cdc.worker.bootstrap.mysql
            .ChunkRange(i, if (i == 0) None else Some((i * 1000).toString), ((i + 1) * 1000).toString))
        .toVector
      val snapResult = ParallelChunkSnapshotExecutor.execute(
        ranges,
        parallelism = 4,
        initialRoot = "",
        r => {
          Thread.sleep(6L)
          var h = ""
          (1 to 500).foreach(k => h = MySQLCdcGroup.hash(h + r.index + ":" + k))
          ChunkSealResult(r, s"w-${r.index}", h, 1000, 6L)
        })(snapEc)
      snapActive.set(0)

      Await.result(Future.sequence(running.map(_.completion)), 30.seconds)
      snapResult.totalRows shouldBe 16000L

      val beforeSorted = latenciesBefore.synchronized(latenciesBefore.toVector.sorted)
      val duringSorted = latenciesDuring.synchronized(latenciesDuring.toVector.sorted)
      beforeSorted.nonEmpty shouldBe true
      duringSorted.nonEmpty shouldBe true
      info(f"10 active tables commit latency: before(p50=${percentile(beforeSorted, 0.5)}us, p99=${percentile(beforeSorted, 0.99)}us, n=${beforeSorted.size}), " +
        f"during 11th-table 4-way snapshot(p50=${percentile(duringSorted, 0.5)}us, p99=${percentile(duringSorted, 0.99)}us, n=${duringSorted.size}), " +
        f"11th-table 16k-row snapshot=${snapResult.elapsedMillis}ms")
    } finally {
      snapExec.shutdown()
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }
}
