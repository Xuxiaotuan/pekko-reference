package cn.xuyinyin.magic.cdc.bootstrap

import cn.xuyinyin.magic.cdc.sink.{MySQLCdcApplyConfig, MySQLCdcApplyEngine}
import cn.xuyinyin.magic.cdc.model.{CdcReplaySink, MySQLCdcGroup, MySQLCdcGroupProtocol}
import cn.xuyinyin.magic.cdc.capture.CdcCapturedBatch
import cn.xuyinyin.magic.cdc.model.{BatchCommitResult, SourceBatch}
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}
import java.sql.{Connection, DriverManager}
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Failure
import spray.json._

/**
 * Uses the existing group ledger/DML transaction unchanged, but requires close confirmation.
 * A completed Future alone is insufficient because the legacy node suppresses close failures.
 */
final class BootstrapReplaySink(open: MySQLCdcApplyConfig => Connection = BootstrapReplaySink.open) {
  private[magic] def bind(config: MySQLCdcApplyConfig): CdcReplaySink = new CdcReplaySink {
    override def commitBatch(
        subscriptionId: String,
        executionId: String,
        batch: CdcCapturedBatch,
        log: String => Unit
      )(implicit ec: ExecutionContext): Future[Unit] =
      commitBatchConfigured(config, subscriptionId, executionId, batch.toSourceBatch, batch.rows, log).map(_ => ())
  }

  private[magic] def commitBatchConfigured(
      config: MySQLCdcApplyConfig,
      workflow: String,
      execution: String,
      batch: SourceBatch,
      rows: Vector[String],
      log: String => Unit
    )(implicit ec: ExecutionContext): Future[BatchCommitResult] = {
    val openCount  = new AtomicInteger(0)
    val closeCount = new AtomicInteger(0)
    val closeError = new AtomicReference[Throwable]()
    val delegate = new MySQLCdcApplyEngine {
      override protected[magic] def beforeTargetWrite(c: Connection, config: MySQLCdcApplyConfig, bootstrap: String, b: SourceBatch): Unit = {
        val identity = b.cursor.upperBound.parseJson.asJsObject.fields
        val schema = identity
          .get("schemaFingerprint")
          .collect { case JsString(value) => value }
          .filter(_.matches("[a-f0-9]{64}"))
          .getOrElse(throw new IllegalArgumentException("bootstrap replay schema missing"))
        val protocol =
          MySQLCdcGroupProtocol.parse(identity.getOrElse("groupProtocol", throw new IllegalArgumentException("bootstrap replay protocol missing")))
        require(protocol.replicationId == bootstrap, "bootstrap replay subscription changed")
        val q = c.prepareStatement("SELECT bootstrap_id,table_name,schema_id FROM pekko_bootstrap_targets WHERE target_key=? FOR UPDATE")
        q.setQueryTimeout(30)
        try {
          q.setString(1, MySQLCdcGroup.hash(config.table))
          val r = q.executeQuery()
          try {
            require(
              r.next() && r.getString(1) == bootstrap && r.getString(2) == config.table && r.getString(3) == schema && !r.next(),
              "bootstrap replay target claim missing or changed")
          } finally r.close()
        } finally q.close()
      }
      override def openConnection(config: MySQLCdcApplyConfig): Connection = {
        val c = open(config)
        openCount.incrementAndGet()
        val thisClosed = new java.util.concurrent.atomic.AtomicBoolean(false)
        Proxy
          .newProxyInstance(
            classOf[Connection].getClassLoader,
            Array(classOf[Connection]),
            new InvocationHandler {
              def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef = {
                try {
                  val result = m.invoke(c, Option(args).getOrElse(Array.empty[AnyRef]): _*)
                  if (m.getName == "close" && thisClosed.compareAndSet(false, true)) closeCount.incrementAndGet()
                  result
                } catch {
                  case e: InvocationTargetException =>
                    if (m.getName == "close") closeError.compareAndSet(null, e.getCause)
                    throw e.getCause
                }
              }
            })
          .asInstanceOf[Connection]
      }
    }
    val committed = delegate.commitBatchConfigured(config, workflow, execution, batch, rows, log)
    committed.transform { result =>
      if (openCount.get() > 0 && (closeCount.get() < openCount.get() || closeError.get() != null))
        Failure(
          new CdcExecutionException(
            ExecutionFailure(ExecutionFailure.ReleaseUnknown, "bootstrap-replay-close", Some(batch.batchId), releaseConfirmed = false),
            Option(closeError.get()).getOrElse(new IllegalStateException("replay connection close not confirmed"))))
      else result
    }(ExecutionContext.parasitic)
  }
}
object BootstrapReplaySink {
  private def open(config: MySQLCdcApplyConfig): Connection = DriverManager.getConnection(
    s"jdbc:mysql://${config.host}:${config.port}/${config.database}?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000&socketTimeout=30000",
    config.username,
    config.password)
}
