package cn.xuyinyin.magic.cdc.worker.sink.mysql

import cn.xuyinyin.magic.cdc.algebra.CoalescePhase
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
import java.util.Locale
import org.slf4j.LoggerFactory
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Failure
import spray.json._

/**
 * Uses the existing group ledger/DML transaction unchanged, but requires close confirmation.
 * Reuses a single bound MySQLCdcApplyEngine instance and zero-reflection ConnectionCloseTracker
 * so every incremental batch hits the process-wide metadata & ledger caches directly.
 *
 * This sink is bound twice (`CoalescePhase.Replaying` for bootstrap, `CoalescePhase.Streaming`
 * for the tail), so [[beforeTargetWrite]] runs on **every** batch, long after bootstrap finished.
 * That is why a missing claim row must not be read as "another task owns this target":
 * absence means nobody holds it. See `BootstrapReplaySink.adoptClaim`.
 */
final class BootstrapReplaySink(open: MySQLCdcApplyConfig => Connection = BootstrapReplaySink.open) {
  private val logger = LoggerFactory.getLogger(getClass)

  private val delegate = new MySQLCdcApplyEngine {
    override protected[magic] def beforeTargetWrite(
        c: Connection,
        config: MySQLCdcApplyConfig,
        bootstrap: String,
        b: SourceBatch): Unit = {
      val (schema, sourceSchemaOpt, protocol) =
        try {
          val cached = TargetTableMetadata.cachedIdentity(b.cursor.upperBound)
          val proto = cached.identity.groupProtocol.getOrElse(
            throw new IllegalArgumentException("bootstrap replay protocol missing"))
          (cached.identity.schemaFingerprint, cached.sourceSchemaFingerprint, proto)
        } catch {
          case _: IllegalStateException =>
            val identity = b.cursor.upperBound.parseJson.asJsObject.fields
            val s = identity
              .get("schemaFingerprint")
              .collect { case JsString(value) => value }
              .filter(_.matches("[a-f0-9]{64}"))
              .getOrElse(throw new IllegalArgumentException("bootstrap replay schema missing"))
            val srcOpt = identity
              .get("sourceSchemaFingerprint")
              .collect { case JsString(value) => value }
              .filter(_.matches("[a-f0-9]{64}"))
            val p = MySQLCdcGroupProtocol.parse(
              identity.getOrElse("groupProtocol", throw new IllegalArgumentException("bootstrap replay protocol missing")))
            (s, srcOpt, p)
        }
      require(protocol.replicationId == bootstrap, "bootstrap replay subscription changed")
      val dbProd = Option(c.getMetaData.getDatabaseProductName).getOrElse("").toLowerCase(Locale.ROOT)
      val lockClause =
        if (dbProd.contains("mysql") || dbProd.contains("postgresql")) " FOR SHARE"
        else ""
      val targetKey = MySQLCdcGroup.hash(config.table)
      def matches(claim: Option[(String, String, String)]): Boolean = claim.exists { case (bid, tname, sid) =>
        bid == bootstrap && tname == config.table && (sid == schema || sourceSchemaOpt.contains(sid))
      }
      val existing = BootstrapReplaySink.readClaim(c, targetKey, lockClause)
      if (!matches(existing)) {
        // A *present* row with a different bootstrap_id is genuine evidence of a competing
        // initialization and must stay fatal. An *absent* row is not: it only says that nobody
        // holds the target, which is what an operator-side cleanup or a released subscription
        // leaves behind. Replaying bootstrap must still refuse, because there the claim is the
        // whole point of the exercise; a stream that is already past initialization and holds a
        // durable journal may adopt the orphaned target instead of wedging forever.
        if (existing.isEmpty && config.coalescePhase != CoalescePhase.Replaying) {
          BootstrapReplaySink.adoptClaim(c, dbProd, targetKey, bootstrap, config.table, schema)
          if (matches(BootstrapReplaySink.readClaim(c, targetKey, lockClause))) {
            logger.warn(
              "CDC bootstrap target claim was absent while streaming; re-adopted target={} bootstrap={} schema={} " +
                "(an absent claim means no owner, not another owner)",
              config.table,
              bootstrap,
              schema)
            return
          }
        }
        throw new IllegalArgumentException("bootstrap replay target claim missing or changed")
      }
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
  /** Reads the single claim row for `targetKey`; `None` means the target is unclaimed. */
  private def readClaim(c: Connection, targetKey: String, lockClause: String): Option[(String, String, String)] = {
    val q = c.prepareStatement(
      s"SELECT bootstrap_id,table_name,schema_id FROM pekko_bootstrap_targets WHERE target_key=?$lockClause")
    q.setQueryTimeout(30)
    try {
      q.setString(1, targetKey)
      val r = q.executeQuery()
      try if (r.next()) Some((r.getString(1), r.getString(2), r.getString(3))) else None
      finally r.close()
    } finally q.close()
  }

  /**
   * Re-establishes a claim that has gone missing, inside the batch transaction that needs it.
   * Uses the batch's own schema fingerprint so the row validates for every later batch too.
   * A concurrent initializer that wins the primary key makes this a no-op; the caller re-reads
   * the row and then rejects the batch as a genuine conflict.
   */
  private def adoptClaim(
      c: Connection,
      dbProd: String,
      targetKey: String,
      bootstrap: String,
      table: String,
      schemaId: String): Unit = {
    val sql =
      if (dbProd.contains("h2")) "MERGE INTO pekko_bootstrap_targets KEY(target_key) VALUES(?,?,?,?)"
      else "INSERT IGNORE INTO pekko_bootstrap_targets VALUES(?,?,?,?)"
    val ps = c.prepareStatement(sql)
    try {
      ps.setString(1, targetKey)
      ps.setString(2, bootstrap)
      ps.setString(3, table)
      ps.setString(4, schemaId)
      ps.executeUpdate()
    } finally ps.close()
  }

  private def open(config: MySQLCdcApplyConfig): Connection = DriverManager.getConnection(
    s"jdbc:mysql://${config.host}:${config.port}/${config.database}?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&rewriteBatchedStatements=true&connectTimeout=5000&socketTimeout=30000",
    config.username,
    config.password)
}
