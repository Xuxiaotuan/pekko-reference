package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.model.{
  BatchCommitResult,
  CdcCapturedBatch,
  CdcExecutionException,
  CdcReplaySink,
  ExecutionFailure,
  MySQLCdcGroup,
  MySQLCdcGroupProtocol,
  SourceBatch
}

import java.sql.{Connection, DriverManager}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Failure
import spray.json._

/**
 * Uses the existing group ledger/DML transaction unchanged, but requires close confirmation.
 * Reuses a single bound MySQLCdcApplyEngine instance and zero-reflection ConnectionCloseTracker
 * so every incremental batch hits the process-wide metadata & ledger caches directly.
 */
final class BootstrapReplaySink(open: MySQLCdcApplyConfig => Connection = BootstrapReplaySink.open) {
  private val delegate = new MySQLCdcApplyEngine {
    override protected[magic] def beforeTargetWrite(
        c: Connection,
        config: MySQLCdcApplyConfig,
        bootstrap: String,
        b: SourceBatch): Unit = {
      val identity = b.cursor.upperBound.parseJson.asJsObject.fields
      val schema = identity
        .get("schemaFingerprint")
        .collect { case JsString(value) => value }
        .filter(_.matches("[a-f0-9]{64}"))
        .getOrElse(throw new IllegalArgumentException("bootstrap replay schema missing"))
      val sourceSchemaOpt = identity
        .get("sourceSchemaFingerprint")
        .collect { case JsString(value) => value }
        .filter(_.matches("[a-f0-9]{64}"))
      val protocol =
        MySQLCdcGroupProtocol.parse(
          identity.getOrElse("groupProtocol", throw new IllegalArgumentException("bootstrap replay protocol missing")))
      require(protocol.replicationId == bootstrap, "bootstrap replay subscription changed")
      val dbProd = Option(c.getMetaData.getDatabaseProductName).getOrElse("").toLowerCase(java.util.Locale.ROOT)
      val lockClause =
        if (dbProd.contains("mysql") || dbProd.contains("postgresql")) " FOR SHARE"
        else ""
      val q = c.prepareStatement(
        s"SELECT bootstrap_id,table_name,schema_id FROM pekko_bootstrap_targets WHERE target_key=?$lockClause")
      q.setQueryTimeout(30)
      try {
        q.setString(1, MySQLCdcGroup.hash(config.table))
        val r = q.executeQuery()
        try {
          require(
            r.next() && r.getString(1) == bootstrap && r.getString(2) == config.table &&
              (r.getString(3) == schema || sourceSchemaOpt.contains(r.getString(3))) && !r.next(),
            "bootstrap replay target claim missing or changed")
        } finally r.close()
      } finally q.close()
    }
    override def openConnection(config: MySQLCdcApplyConfig): Connection = open(config)
  }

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
    val tracker   = new MySQLCdcApplyEngine.ConnectionCloseTracker
    val committed = delegate.commitBatchConfigured(config, workflow, execution, batch, rows, log, Some(tracker))
    committed.transform { result =>
      if (tracker.hasUnconfirmedClose)
        Failure(
          new CdcExecutionException(
            ExecutionFailure(
              ExecutionFailure.ReleaseUnknown,
              "bootstrap-replay-close",
              Some(batch.batchId),
              releaseConfirmed = false),
            Option(tracker.closeError.get())
              .getOrElse(new IllegalStateException("replay connection close not confirmed"))))
      else result
    }(ExecutionContext.parasitic)
  }
}
object BootstrapReplaySink {
  private def open(config: MySQLCdcApplyConfig): Connection = DriverManager.getConnection(
    s"jdbc:mysql://${config.host}:${config.port}/${config.database}?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&rewriteBatchedStatements=true&connectTimeout=5000&socketTimeout=30000",
    config.username,
    config.password)
}
