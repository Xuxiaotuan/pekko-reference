package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.algebra.CoalescePhase
import cn.xuyinyin.magic.cdc.model._
import cn.xuyinyin.magic.cdc.worker.bootstrap.mysql.BootstrapRowCodec

import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}
import spray.json._

/**
 * Correctness of the sharded (`applyParallelism > 1`) apply path.
 *
 * Both defects pinned here were reproduced on the real `MySQLCdcApplyEngine` before being fixed, and neither was
 * visible to the existing suites: the ledger suite never injects a failure between the ledger commit and the bucket
 * writes, and no suite ever sent the same primary key as both an insert and a delete.
 *
 * 1. **The de-duplication ledger committed before the business rows.** `claimNewGroups` ran on the primary
 *    connection and `connRef.commit()` published every group's ledger row before any bucket opened its own
 *    connection. A failure in that gap left the ledger ahead of the data, and because that ledger is the only
 *    de-duplication decision, the retry saw every group as already applied and skipped the write entirely: 32
 *    ledger rows, 0 target rows, `AlreadyCommitted`.
 *
 * 2. **The same primary key could be routed to two buckets.** Inserts folded a hash over the bound PK values while
 *    deletes hashed the raw `Vector[BoundValue]`, so the two operations hashed different shapes of the same row.
 *    With sharding, bucket completion order then decided the final state. Reproduced with 32 keys, each inserted
 *    and then deleted: parallelism 1 left 0 rows, parallelism 4 left 15.
 *
 * The fixes are independent: restoring per-bucket atomicity does not make the routing consistent, and consistent
 * routing does not restore atomicity. Both are covered below, plus a direct single-vs-sharded equality check, which
 * is the property a user actually cares about.
 */
class ApplyParallelismCorrectnessSpec extends AnyWordSpec with Matchers {
  private implicit val ec: ExecutionContext = ExecutionContext.global

  private val singleKeySchema =
    """{"primaryKeyColumnNames":["id"],"columns":[{"name":"id","jdbcType":-5,"typeName":"BIGINT"},{"name":"label","jdbcType":12,"typeName":"VARCHAR"}]}"""

  private val compositeKeySchema =
    """{"primaryKeyColumnNames":["ida","idb"],"columns":[{"name":"ida","jdbcType":-5,"typeName":"BIGINT"},{"name":"idb","jdbcType":-5,"typeName":"BIGINT"},{"name":"label","jdbcType":12,"typeName":"VARCHAR"}]}"""

  private val singleColumns = JsArray(
    Vector(
      JsObject("name" -> JsString("id"), "jdbcType" -> JsNumber(-5), "typeName" -> JsString("BIGINT")),
      JsObject("name" -> JsString("label"), "jdbcType" -> JsNumber(12), "typeName" -> JsString("VARCHAR"))))

  private val compositeColumns = JsArray(
    Vector(
      JsObject("name" -> JsString("ida"), "jdbcType" -> JsNumber(-5), "typeName" -> JsString("BIGINT")),
      JsObject("name" -> JsString("idb"), "jdbcType" -> JsNumber(-5), "typeName" -> JsString("BIGINT")),
      JsObject("name" -> JsString("label"), "jdbcType" -> JsNumber(12), "typeName" -> JsString("VARCHAR"))))

  /**
   * An engine whose **bucket** writes can be made to fail.
   *
   * `beforeTargetWrite` runs twice per sharded batch: once on the primary connection as part of the batch prologue
   * (before any claim), and once inside each bucket's transaction. Only the second kind is the seam these tests need -
   * with the old code the ledger was already committed by the time a bucket reached it, and injecting at the prologue
   * would fire before the claim and prove nothing. The first invocation is therefore consumed as the prologue.
   */
  private final class InjectableSink(open: () => Connection) extends MySQLCdcApplyEngine {
    @volatile var failWhen: Int => Boolean = _ => false
    private val prologueSeen               = new AtomicBoolean(false)
    private val bucketCalls                = new AtomicInteger(0)

    override protected[sink] def openConnection(config: MySQLCdcApplyConfig): Connection = open()

    override protected[magic] def beforeTargetWrite(
        connection: Connection,
        config: MySQLCdcApplyConfig,
        workflowId: String,
        batch: SourceBatch): Unit =
      if (!prologueSeen.getAndSet(true)) ()
      else {
        val call = bucketCalls.incrementAndGet()
        if (failWhen(call)) throw new IllegalStateException(s"injected bucket failure on bucket call $call")
      }

    /** Arm the fault for a fresh attempt; each batch has its own prologue call. */
    def resetForNextAttempt(): Unit = {
      prologueSeen.set(false)
      bucketCalls.set(0)
    }
  }

  private def withTarget(
      ddl: String)(test: (MySQLCdcApplyConfig, InjectableSink, String) => Unit): Unit = {
    val suffix = UUID.randomUUID().toString.replace("-", "").take(12)
    val table  = "apply_par_" + suffix
    val url    = s"jdbc:h2:mem:$table;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    def open(): Connection = DriverManager.getConnection(url, "sa", "")
    val setup = open()
    try {
      val st = setup.createStatement()
      st.execute(
        "CREATE TABLE pekko_sync_cdc_group_ledger(group_id CHAR(64) PRIMARY KEY, evidence LONGTEXT NOT NULL, committed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL)")
      st.execute(s"CREATE TABLE `$table` $ddl")
      st.close()
    } finally setup.close()
    val config = MySQLCdcApplyConfig(
      "127.0.0.1",
      3306,
      "public",
      table,
      "sa",
      "",
      applyParallelism = 4,
      coalescePhase = CoalescePhase.Streaming)
    test(config, new InjectableSink(() => open()), url)
  }

  private def countRows(url: String, table: String): Int = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val rs = c.createStatement().executeQuery(s"SELECT COUNT(*) FROM `$table`")
      rs.next()
      rs.getInt(1)
    } finally c.close()
  }

  private def ledgerRows(url: String): Int = {
    val c = DriverManager.getConnection(url, "sa", "")
    try {
      val rs = c.createStatement().executeQuery("SELECT COUNT(*) FROM pekko_sync_cdc_group_ledger")
      rs.next()
      rs.getInt(1)
    } finally c.close()
  }

  private def identityJson(
      codec: BootstrapRowCodec,
      connector: String,
      boot: String,
      columns: JsArray,
      primaryKeys: Vector[String]): String =
    MySQLCdcGroup.canonical(
      JsObject(
        "version"           -> JsNumber(2),
        "connectorId"       -> JsString(connector),
        "database"          -> JsString("source_db"),
        "table"             -> JsString("orders"),
        "primaryKey"        -> JsString(primaryKeys.head),
        "primaryKeys"       -> JsArray(primaryKeys.map(JsString(_)).toVector),
        "schemaFingerprint" -> JsString(codec.schemaId),
        "groupProtocol"     -> MySQLCdcGroupProtocol(boot, "g1", "source-lineage").json,
        "columns"           -> columns))

  private def envelope(
      connector: String,
      op: CdcOperation,
      key: JsObject,
      before: Option[JsObject],
      after: Option[JsObject],
      seq: Long): MySQLCdcEnvelope =
    MySQLCdcEnvelope(
      1,
      op,
      key,
      before,
      after,
      MySQLCdcSourcePosition(connector, "source_db", "orders", false, Some("binlog.000001"), Some(seq), Some(0), None))

  private def batchOf(table: String, identity: String, groups: Vector[MySQLCdcGroup]): SourceBatch = {
    val connector = "capture_" + table
    val partition = "mysql-cdc:" + connector
    SourceBatch(
      "source",
      partition,
      groups.size.toLong,
      BatchId.sha256("execution", "source", partition, groups.size.toLong),
      SourceCursor(MySQLCdcGroupProtocol.CursorKind, "{}", identity),
      groups.map(_.canonicalJson))
  }

  private def commit(
      sink: MySQLCdcApplyEngine,
      config: MySQLCdcApplyConfig,
      boot: String,
      b: SourceBatch): BatchCommitResult =
    Await.result(sink.commitBatchConfigured(config, boot, "exec", b, b.rows, _ => ()), 30.seconds)

  /** Flattens the cause chain: the engine wraps injected failures in its own exception type. */
  private def causeChain(t: Throwable): String = {
    val sb             = new StringBuilder
    var cur: Throwable = t
    while (cur != null) {
      sb.append(cur.getClass.getSimpleName).append(": ").append(cur.getMessage).append(" | ")
      cur = cur.getCause
    }
    sb.toString
  }

  /**
   * Waits until the ledger stops moving, then reports the row count.
   *
   * `Future.sequence` fails as soon as one bucket throws, but the other buckets are still committing at that instant.
   * Reading the target immediately after the failure would therefore report a state that never existed as a final
   * state - it is neither the failed attempt's result nor the retry's. Waiting for the ledger to settle measures the
   * durable state, which is the thing under test.
   */
  private def awaitSettled(url: String, table: String, timeoutMs: Long = 10000L): (Int, Int) = {
    val deadline = System.currentTimeMillis() + timeoutMs
    var last     = (-1, -1)
    var stable   = 0
    while (System.currentTimeMillis() < deadline) {
      val now = (countRows(url, table), ledgerRows(url))
      if (now == last) stable += 1 else stable = 0
      last = now
      if (stable >= 3) return now
      Thread.sleep(50)
    }
    last
  }

  "sharded apply" should {

    "rewrite every row when the whole batch fails before any bucket writes" in {
      // Window 1: the failure lands while the buckets are opening, i.e. after the old code had committed the ledger
      // and before any business row existed.
      withTarget("(id BIGINT PRIMARY KEY, label VARCHAR(64))") { (config, sink, url) =>
        val codec     = new BootstrapRowCodec(singleKeySchema)
        val connector = "capture_" + config.table
        val boot      = "boot_" + config.table
        val identity  = identityJson(codec, connector, boot, singleColumns, Vector("id"))
        val protocol  = MySQLCdcGroupProtocol(boot, "g1", "source-lineage")
        val groups = (1 to 32).toVector.map { n =>
          val env = envelope(
            connector,
            CdcOperation.Create,
            JsObject("id" -> JsNumber(n)),
            None,
            Some(JsObject("id" -> JsNumber(n), "label" -> JsString("row-" + n))),
            100L + n)
          MySQLCdcGroup(MySQLCdcGroup.id(protocol, env), Vector("single.c" -> env))
        }
        val b = batchOf(config.table, identity, groups)

        sink.failWhen = _ => true
        val failure = intercept[IllegalStateException](commit(sink, config, boot, b))
        withClue("the engine must label the failure, not surface the injected one bare: ") {
          causeChain(failure) should include("MySQL CDC batch apply failed")
          causeChain(failure) should include("injected bucket failure")
        }
        // The caller distinguishes "retry this" from "stop" by the typed failure, not by the message: a target-side
        // commit that may or may not have landed must be classified `CommitUnknown` and staged
        // `target-parallel-commit`, or the retry never happens.
        val typed = Iterator
          .iterate(Option(failure: Throwable))(_.flatMap(t => Option(t.getCause)))
          .take(8)
          .flatten
          .collectFirst { case e: CdcExecutionException => e.failure }
        withClue("a failed sharded batch must carry a typed execution failure: ") {
          typed.isDefined shouldBe true
        }
        typed.map(_.code) shouldBe Some(ExecutionFailure.CommitUnknown)
        typed.map(_.stage) shouldBe Some("target-parallel-commit")

        // Nothing may be visible: no ledger rows and no business rows. The old code left 32 ledger rows here, and the
        // retry then reported AlreadyCommitted and wrote nothing - that was the data-loss reproduction.
        ledgerRows(url) shouldBe 0
        countRows(url, config.table) shouldBe 0

        sink.resetForNextAttempt()
        sink.failWhen = _ => false
        commit(sink, config, boot, b) shouldBe a[Committed]
        countRows(url, config.table) shouldBe 32
        ledgerRows(url) shouldBe 32

        // Same input again: the result must not move, and the replay must be reported as such.
        sink.resetForNextAttempt()
        commit(sink, config, boot, b) shouldBe a[AlreadyCommitted]
        countRows(url, config.table) shouldBe 32
      }
    }

    "rewrite only the buckets that did not commit when part of the batch succeeded" in {
      // Window 2: some buckets commit, the rest fail. Per-bucket atomicity is what makes the retry rewrite exactly
      // the remainder, and it keeps the ledger in step with the data because both commit together.
      withTarget("(id BIGINT PRIMARY KEY, label VARCHAR(64))") { (config, sink, url) =>
        val codec     = new BootstrapRowCodec(singleKeySchema)
        val connector = "capture_" + config.table
        val boot      = "boot_" + config.table
        val identity  = identityJson(codec, connector, boot, singleColumns, Vector("id"))
        val protocol  = MySQLCdcGroupProtocol(boot, "g1", "source-lineage")
        val groups = (1 to 32).toVector.map { n =>
          val env = envelope(
            connector,
            CdcOperation.Create,
            JsObject("id" -> JsNumber(n)),
            None,
            Some(JsObject("id" -> JsNumber(n), "label" -> JsString("row-" + n))),
            200L + n)
          MySQLCdcGroup(MySQLCdcGroup.id(protocol, env), Vector("single.c" -> env))
        }
        val b = batchOf(config.table, identity, groups)

        sink.failWhen = call => call > 2
        intercept[IllegalStateException](commit(sink, config, boot, b))

        val (partialRows, partialLedger) = awaitSettled(url, config.table)
        withClue("whatever committed must be exactly what the ledger recorded: ") {
          partialLedger shouldBe partialRows
        }
        withClue("some buckets should have committed, or this window is not exercised: ") {
          partialRows should be > 0
        }
        withClue("and some should not, or this window is not exercised: ") {
          partialRows should be < 32
        }

        sink.resetForNextAttempt()
        sink.failWhen = _ => false
        commit(sink, config, boot, b) shouldBe a[Committed]
        countRows(url, config.table) shouldBe 32
        ledgerRows(url) shouldBe 32
      }
    }

    "route an insert and a delete of the same key to one bucket" in {
      // Defect 2. 32 keys, each inserted then deleted, in one batch: the target must end empty. Before the fix the two
      // operations hashed differently, so at parallelism 4 the buckets raced and rows survived.
      withTarget("(id BIGINT PRIMARY KEY, label VARCHAR(64))") { (config, sink, url) =>
        val codec     = new BootstrapRowCodec(singleKeySchema)
        val connector = "capture_" + config.table
        val boot      = "boot_" + config.table
        val identity  = identityJson(codec, connector, boot, singleColumns, Vector("id"))
        val protocol  = MySQLCdcGroupProtocol(boot, "g1", "source-lineage")

        val groups = (1 to 32).toVector.flatMap { n =>
          val row  = JsObject("id" -> JsNumber(n), "label" -> JsString("row-" + n))
          val key  = JsObject("id" -> JsNumber(n))
          val ins  = envelope(connector, CdcOperation.Create, key, None, Some(row), 300L + n)
          val del  = envelope(connector, CdcOperation.Delete, key, Some(row), None, 400L + n)
          Vector(
            MySQLCdcGroup(MySQLCdcGroup.id(protocol, ins), Vector("single.c" -> ins)),
            MySQLCdcGroup(MySQLCdcGroup.id(protocol, del), Vector("single.d" -> del)))
        }
        commit(sink, config, boot, batchOf(config.table, identity, groups)) shouldBe a[Committed]

        countRows(url, config.table) shouldBe 0
      }
    }

    "keep the same guarantee for a composite primary key" in {
      withTarget("(ida BIGINT, idb BIGINT, label VARCHAR(64), PRIMARY KEY(ida, idb))") { (config, sink, url) =>
        val codec     = new BootstrapRowCodec(compositeKeySchema)
        val connector = "capture_" + config.table
        val boot      = "boot_" + config.table
        val identity  = identityJson(codec, connector, boot, compositeColumns, Vector("ida", "idb"))
        val protocol  = MySQLCdcGroupProtocol(boot, "g1", "source-lineage")

        val groups = (1 to 32).toVector.flatMap { n =>
          val row = JsObject("ida" -> JsNumber(n), "idb" -> JsNumber(n * 2), "label" -> JsString("row-" + n))
          val key = JsObject("ida" -> JsNumber(n), "idb" -> JsNumber(n * 2))
          val ins = envelope(connector, CdcOperation.Create, key, None, Some(row), 500L + n)
          val del = envelope(connector, CdcOperation.Delete, key, Some(row), None, 600L + n)
          Vector(
            MySQLCdcGroup(MySQLCdcGroup.id(protocol, ins), Vector("single.c" -> ins)),
            MySQLCdcGroup(MySQLCdcGroup.id(protocol, del), Vector("single.d" -> del)))
        }
        commit(sink, config, boot, batchOf(config.table, identity, groups)) shouldBe a[Committed]

        countRows(url, config.table) shouldBe 0
      }
    }

    "produce the same target state at parallelism 1 and 4 for the same mixed input" in {
      // The property a user actually cares about: sharding must not be observable in the result.
      def run(parallelism: Int): Int = {
        var rows = -1
        withTarget("(id BIGINT PRIMARY KEY, label VARCHAR(64))") { (config, sink, url) =>
          val tuned     = config.copy(applyParallelism = parallelism)
          val codec     = new BootstrapRowCodec(singleKeySchema)
          val connector = "capture_" + tuned.table
          val boot      = "boot_" + tuned.table
          val identity  = identityJson(codec, connector, boot, singleColumns, Vector("id"))
          val protocol  = MySQLCdcGroupProtocol(boot, "g1", "source-lineage")

          // 24 keys survive, 8 are inserted then deleted.
          val groups = (1 to 32).toVector.flatMap { n =>
            val row = JsObject("id" -> JsNumber(n), "label" -> JsString("row-" + n))
            val key = JsObject("id" -> JsNumber(n))
            val ins = envelope(connector, CdcOperation.Create, key, None, Some(row), 700L + n)
            val mine = Vector(MySQLCdcGroup(MySQLCdcGroup.id(protocol, ins), Vector("single.c" -> ins)))
            if (n % 4 == 0) {
              val del = envelope(connector, CdcOperation.Delete, key, Some(row), None, 800L + n)
              mine :+ MySQLCdcGroup(MySQLCdcGroup.id(protocol, del), Vector("single.d" -> del))
            } else mine
          }
          commit(sink, tuned, boot, batchOf(tuned.table, identity, groups)) shouldBe a[Committed]
          rows = countRows(url, tuned.table)
        }
        rows
      }

      val single  = run(1)
      val sharded = run(4)
      withClue(s"parallelism 1 left $single rows, parallelism 4 left $sharded: ") {
        single shouldBe 24
        sharded shouldBe single
      }
    }
  }
}
