package cn.xuyinyin.magic.cdc.capture.mysql

import cn.xuyinyin.magic.cdc.capture.guard.{
  CaptureCheckpoint,
  CaptureCloseBudget,
  CaptureRecoveryFacts,
  CaptureReleaseGuard,
  CaptureResourceObserver,
  CaptureServerRelease,
  CaptureSnapshotMonitor,
  CaptureStartupGuard,
  CaptureStartupState
}
import cn.xuyinyin.magic.cdc.config.{MySQLCdcSourceConfig, MySQLCdcStateConfig}
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}
import cn.xuyinyin.magic.cdc.sharedlog.ack.DurableOffsetLookupResult
import cn.xuyinyin.magic.cdc.sharedlog.store.{
  BatchMarker,
  CaptureAdmissionException,
  CaptureReleaseEvidence,
  CaptureStartupEvidence,
  MySQLCaptureStore
}

import spray.json._

import java.sql.Connection
import java.util.Properties
import java.util.regex.Pattern
import scala.util.control.NonFatal

/**
 * Source precondition validation, startup recovery admission, Debezium configuration builder,
 * and low-level JDBC helpers extracted from [[SharedMySQLCapture]].
 */
private[capture] object SharedCaptureStartupSupport {

  def releaseUnknown(stage: String, cause: Throwable): CdcExecutionException =
    new CdcExecutionException(ExecutionFailure(ExecutionFailure.ReleaseUnknown, stage, releaseConfirmed = false), cause)

  def query(conn: Connection, sql: String): Vector[String] = {
    val st = conn.createStatement()
    st.setQueryTimeout(5)
    try {
      val rs  = st.executeQuery(sql)
      val out = Vector.newBuilder[String]
      try {
        while (rs.next()) out += rs.getString(1)
        out.result()
      } finally rs.close()
    } finally st.close()
  }

  def update(conn: Connection, sql: String): Unit = {
    val st = conn.createStatement()
    st.setQueryTimeout(5)
    try {
      st.executeUpdate(sql)
      ()
    } finally st.close()
  }

  def connectionId(conn: Connection): Option[Long] =
    try {
      val st = conn.createStatement()
      try {
        val rs = st.executeQuery("SELECT CONNECTION_ID()")
        try if (rs.next()) Some(rs.getLong(1)) else None
        finally rs.close()
      } finally st.close()
    } catch { case NonFatal(_) => None }

  def stateTableExists(conn: Connection, name: String): Boolean = {
    require(name.matches("[A-Za-z0-9_]+"), "invalid checkpoint table")
    val isH2 =
      try Option(conn.getMetaData.getDatabaseProductName).exists(_.equalsIgnoreCase("H2"))
      catch { case NonFatal(_) => false }
    if (isH2) {
      val rs = conn.getMetaData.getTables(conn.getCatalog, null, name, Array("TABLE"))
      try rs.next()
      finally rs.close()
    } else {
      val sql =
        s"SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = '$name' LIMIT 1"
      query(conn, sql).nonEmpty
    }
  }

  def inspectSourcePreconditions(conn: Connection, expectedLineage: String): (String, Boolean) = {
    val uuid = query(conn, "SELECT @@server_uuid").head
    require(uuid == expectedLineage, "source lineage changed")
    require(
      query(conn, "SELECT @@binlog_format").head == "ROW" &&
        query(conn, "SELECT @@binlog_row_image").head == "FULL",
      "ROW/FULL required")
    val controlSql =
      "SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'pekko_capture_control' LIMIT 1"
    val controlPresent = query(conn, controlSql).nonEmpty
    (uuid, controlPresent)
  }

  def acquireOwnerSession(
      openStateConnection: () => Connection,
      sourceUuid: String,
      storeLocation: (String, String),
      captureOwnerLock: String): (Connection, Long) = {
    val conn      = openStateConnection()
    val stateUuid = query(conn, "SELECT @@server_uuid").head
    require(stateUuid != sourceUuid, "capture state must use a different MySQL instance: transaction metadata feedback")
    require(
      storeLocation == (stateUuid -> query(conn, "SELECT DATABASE()").head),
      "capture L must use the owner state server and database")
    require(
      query(conn, s"SELECT GET_LOCK('$captureOwnerLock', 0)").head == "1",
      "another shared Reader owns this capture")
    (conn, query(conn, "SELECT CONNECTION_ID()").head.toLong)
  }

  def verifyOwnerLock(
      ownerConn: Connection,
      ownerId: Long,
      captureOwnerLock: String,
      onLost: CdcExecutionException => Unit): Unit =
    try {
      val lockOwner =
        if (ownerConn == null) None
        else query(ownerConn, s"SELECT IS_USED_LOCK('$captureOwnerLock')").headOption
      require(lockOwner.contains(ownerId.toString), "capture owner control lost")
    } catch {
      case NonFatal(e) =>
        val unknown = releaseUnknown("capture-owner-control", e)
        onLost(unknown)
        throw unknown
    }

  def ensureSourceControlTable(conn: Connection): Unit = {
    val ddl =
      """CREATE TABLE IF NOT EXISTS pekko_capture_control(
        |  operation_id VARCHAR(128) PRIMARY KEY,
        |  action       VARCHAR(32) NOT NULL,
        |  table_name   VARCHAR(128) NOT NULL,
        |  generation   MEDIUMTEXT NOT NULL
        |)""".stripMargin
    update(conn, ddl)
  }

  def supportsBatchMarkers(conn: Connection): Boolean =
    supportsPayloadPrecision(conn, BatchMarker.MaxPayloadBytes)

  def supportsFenceBatchMarkers(conn: Connection): Boolean =
    supportsPayloadPrecision(conn, cn.xuyinyin.magic.cdc.sharedlog.store.FenceBatchMarker.MaxPayloadBytes)

  private def supportsPayloadPrecision(conn: Connection, minBytes: Int): Boolean = {
    val st = conn.createStatement()
    try {
      st.setQueryTimeout(5)
      val rs = st.executeQuery("SELECT generation FROM pekko_capture_control WHERE 1 = 0")
      try rs.getMetaData.getPrecision(1) >= minBytes
      finally rs.close()
    } catch {
      // A missing table or column is the same decision as a too-small column: stay on single markers.
      case e: java.sql.SQLException
          if Set("42S02", "42S22").contains(e.getSQLState) || Set(42102, 42104, 42122).contains(e.getErrorCode) => false
    } finally st.close()
  }

  def readCheckpointOn(
      conn: Connection,
      state: MySQLCdcStateConfig,
      captureId: String): CaptureCheckpoint = {
    val offsetTable = MySQLDebeziumConnector.connectorStateTables(state, captureId)._1
    if (!stateTableExists(conn, offsetTable)) CaptureCheckpoint.missing
    else {
      val st = conn.createStatement()
      st.setQueryTimeout(5)
      try {
        val rs =
          st.executeQuery(s"SELECT offset_key, offset_val FROM `$offsetTable` WHERE offset_val IS NOT NULL LIMIT 2")
        val rows = Vector.newBuilder[(String, String)]
        try while (rs.next()) rows += rs.getString(1) -> rs.getString(2)
        finally rs.close()
        CaptureCheckpoint.decode(captureId, rows.result())
      } finally st.close()
    }
  }

  def readCheckpoint(
      openStateConnection: () => Connection,
      state: MySQLCdcStateConfig,
      captureId: String): CaptureCheckpoint = {
    val conn = openStateConnection()
    try readCheckpointOn(conn, state, captureId)
    finally {
      try conn.close()
      catch { case e: Throwable => throw releaseUnknown("capture-checkpoint-close", e) }
    }
  }

  /**
   * Builds a side-effect-free Debezium durable offset (`D`) resolver bound to the caller's state transaction.
   * Storage invokes this function during historical ACK folding without depending on the `capture` module.
   */
  def durableOffsetResolver(
      state: MySQLCdcStateConfig,
      captureId: String): Connection => DurableOffsetLookupResult = { conn =>
    try {
      val cp = readCheckpointOn(conn, state, captureId)
      cp.status match {
        case "COMPLETE" =>
          cp.value match {
            case Some(v) if v.nonEmpty => DurableOffsetLookupResult.Verified(v)
            case _                     => DurableOffsetLookupResult.Invalid("CHECKPOINT_EMPTY_VALUE")
          }
        case "MISSING" => DurableOffsetLookupResult.Missing
        case other     => DurableOffsetLookupResult.Invalid(cp.reason.getOrElse(other))
      }
    } catch {
      case NonFatal(err) =>
        DurableOffsetLookupResult.Unreadable(Option(err.getMessage).getOrElse(err.getClass.getSimpleName))
    }
  }

  private def retainedBatches(conn: Connection, captureId: String): Set[(String, String, String)] = {
    val st = conn.createStatement()
    try {
      st.setQueryTimeout(5)
      val rs = st.executeQuery(
        "SELECT operation_id, table_name, generation, action FROM pekko_capture_control WHERE action = 'SUBSCRIBE_BATCH'")
      val members = Set.newBuilder[(String, String, String)]
      try {
        while (rs.next()) {
          // Another capture may share this control table. Only authenticated pages for this capture are evidence.
          if (rs.getString(4) == "SUBSCRIBE_BATCH") {
            val id = rs.getString(1)
            val table = rs.getString(2)
            val payload = rs.getString(3)
            scala.util.Try(BatchMarker.validated(captureId, id, table, payload)).foreach(items => members ++= items)
          }
        }
        members.result()
      } finally rs.close()
    } finally st.close()
  }

  def validateRetainedControls(conn: Connection, store: MySQLCaptureStore): Unit =
    validateRetainedControls(conn, store.captureId, after => store.requiredControls(after, 128))

  def validateRetainedControls(
      conn: Connection,
      captureId: String,
      required: String => Vector[(String, String, String, String, String)]): Unit = {
    lazy val batches = retainedBatches(conn, captureId)
    var after = ""
    var more  = true
    while (more) {
      val page = required(after)
      more = page.nonEmpty
      page.foreach { case (cursor, operation, action, table, generation) =>
        val ps = conn.prepareStatement(
          "SELECT action, table_name, generation FROM pekko_capture_control WHERE operation_id = ?")
        ps.setQueryTimeout(5)
        try {
          ps.setString(1, operation)
          val rs = ps.executeQuery()
          try {
            val matches =
              if (rs.next()) rs.getString(1) == action && rs.getString(2) == table && rs.getString(3) == generation
              else action == "SUBSCRIBE" && cursor.startsWith("B:") && batches.contains((cursor.drop(2), table, generation))
            if (!matches) throw new CaptureAdmissionException("CONTROL_ROW_MISSING_OR_CHANGED")
          } finally rs.close()
        } finally ps.close()
        after = cursor
      }
    }
  }

  /**
   * The floor this attempt is measured from, on the same axis as `durable`.
   *
   * `durable` is derived from the checkpoint (`verifiedOffsetSequence`), so it is 0 whenever there is no completed
   * checkpoint. `lastAckSequence` is the ACK head of the whole log. Comparing one against the other is meaningless
   * when they describe different things - and it made admission impossible: measured on 2026-12-11 after the state
   * database was recreated, `ackFloor=6428 durable=0` with `checkpoint=MISSING`, so `durable > ackFloor` was false,
   * `freshDomain` was false because the floor was not 0, and the domain sat in `STARTING` forever. `durable > floor`
   * is meant to prove "an ACK arrived after this attempt started"; with no checkpoint there is no position to be
   * inconsistent with, so the floor is 0 and the empty-domain rule applies.
   */
  private def entryFloor(checkpoint: CaptureCheckpoint, store: MySQLCaptureStore): Long =
    if (checkpoint.status == "COMPLETE") store.lastAckSequence else 0L

  def evaluateStartupAdmission(
      ownerConn: Connection,
      ownerId: Long,
      controlPresent: Boolean,
      state: MySQLCdcStateConfig,
      store: MySQLCaptureStore,
      startup: CaptureStartupState,
      openStateConnection: () => Connection,
      withSourceConn: (Connection => Unit) => Unit,
      authorizePendingB: Option[(String, Vector[String]) => Boolean],
      resourceObserver: Option[CaptureResourceObserver]): Vector[String] = {
    val (existing, hasEvidence, hasBoundaries, unbound) = store.recoveryInventory
    val checkpoint                                      = readCheckpoint(openStateConnection, state, store.captureId)
    val (_, historyTable) = MySQLDebeziumConnector.connectorStateTables(state, store.captureId)
    val historyPresent =
      stateTableExists(ownerConn, historyTable) && query(ownerConn, s"SELECT 1 FROM `$historyTable` LIMIT 1").nonEmpty
    val locallyCovered = checkpoint.value.exists { v =>
      try {
        store.verifyOffset(v)
        true
      } catch {
        case NonFatal(e) if !store.releaseConfirmed => throw releaseUnknown("capture-store", e)
        case NonFatal(_)                            => false
      }
    }

    startup.starting(checkpoint.status, entryFloor(checkpoint, store))

    val preconditions = CaptureRecoveryFacts(
      existing,
      hasEvidence,
      hasBoundaries,
      hasUnboundMarkers = false,
      controlPresent,
      historyPresent,
      checkpoint,
      locallyCovered)
    CaptureStartupGuard.classify(preconditions).foreach { reason =>
      startup.pause(reason)
      throw new CaptureAdmissionException(reason)
    }

    val pendingRecovery =
      if (authorizePendingB.nonEmpty && unbound && checkpoint.status == "COMPLETE" && checkpoint.value.nonEmpty) {
        val ids = store.recoverablePendingAt(checkpoint.value.get)
        if (ids.nonEmpty && authorizePendingB.get(checkpoint.value.get, ids)) ids else Vector.empty[String]
      } else Vector.empty[String]

    val reconciledUnbound =
      if (authorizePendingB.isEmpty && unbound && checkpoint.status == "COMPLETE" && checkpoint.value.nonEmpty && controlPresent) {
        val intents = store.reconcileUnboundControls()
        if (intents.nonEmpty) {
          withSourceConn { conn =>
            ensureSourceControlTable(conn)
            val dbProd = conn.getMetaData.getDatabaseProductName.toLowerCase(java.util.Locale.ROOT)
            val sql =
              if (dbProd.contains("h2"))
                "MERGE INTO pekko_capture_control KEY(operation_id) VALUES(?, ?, ?, ?)"
              else
                "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON DUPLICATE KEY UPDATE operation_id = operation_id"
            val ps = conn.prepareStatement(sql)
            ps.setQueryTimeout(5)
            try {
              conn.setAutoCommit(false)
              intents.foreach { case (opId, action, tbl, gen) =>
                ps.setString(1, opId)
                ps.setString(2, action)
                ps.setString(3, tbl)
                ps.setString(4, gen)
                ps.executeUpdate()
              }
              conn.commit()
            } finally ps.close()
          }
        }
        true
      } else false

    val finalFacts = preconditions.copy(hasUnboundMarkers = unbound && pendingRecovery.isEmpty && !reconciledUnbound)
    CaptureStartupGuard.classify(finalFacts).foreach { reason =>
      startup.pause(reason)
      throw new CaptureAdmissionException(reason)
    }

    if (existing && controlPresent) withSourceConn(c => validateRetainedControls(c, store))
    resourceObserver.foreach(_.beforeStart(startup.evidence.runtimeAttemptId, ownerId))
    pendingRecovery
  }

  def recordCaptureProfile(
      ownerConn: Connection,
      source: MySQLCdcSourceConfig,
      state: MySQLCdcStateConfig,
      store: MySQLCaptureStore,
      sourceUuid: String): Long = {
    val profile = JsObject(
      "version"       -> JsNumber(1),
      "database"      -> JsString(source.database),
      "sourceLineage" -> JsString(sourceUuid),
      "stateLineage"  -> JsString(query(ownerConn, "SELECT @@server_uuid").head),
      "offsetTable"   -> JsString(state.offsetTable),
      "historyTable"  -> JsString(state.historyTable),
      "maxLogBytes"   -> JsNumber(store.maxBytes),
      "decoder"       -> JsString("debezium-3.6.1/capture-v1")
    )
    store.rememberProfile(profile.compactPrint)
  }

  def buildDebeziumProperties(source: MySQLCdcSourceConfig, state: MySQLCdcStateConfig): Properties = {
    val props = MySQLDebeziumConnector.connectorProperties(
      source.copy(table = "pekko_capture_control", groupProtocol = None),
      state)
    props.setProperty("snapshot.mode", "no_data")
    props.setProperty("table.include.list", Pattern.quote(source.database) + "\\..*")
    props.setProperty("include.schema.changes", "true")
    props.setProperty("provide.transaction.metadata", "true")
    props.setProperty("skipped.operations", "none")
    props.setProperty("offset.flush.timeout.ms", "2000")
    props.setProperty("max.queue.size.in.bytes", (16L * 1024 * 1024).toString)
    props.setProperty("schema.history.internal.store.only.captured.databases.ddl", "true")
    props.setProperty("inconsistent.schema.handling.mode", "warn")
    props.setProperty("heartbeat.interval.ms", "3000")
    props.setProperty("connect.keep.alive.interval.ms", "5000")
    props
  }

  def writeControlMarker(
      withSourceConn: (Connection => Unit) => Unit,
      operation: String,
      action: String,
      table: String,
      generation: String,
      onReleaseUncertain: (String, CdcExecutionException) => Unit): Unit = {
    var stage = "NOT_STARTED"
    try {
      withSourceConn { conn =>
        stage = "WRITING"
        conn.setAutoCommit(false)
        val sql =
          "INSERT INTO pekko_capture_control VALUES(?, ?, ?, ?) ON DUPLICATE KEY UPDATE operation_id = operation_id"
        val ps = conn.prepareStatement(sql)
        ps.setQueryTimeout(5)
        try {
          ps.setString(1, operation)
          ps.setString(2, action)
          ps.setString(3, table)
          ps.setString(4, generation)
          ps.executeUpdate()
        } finally ps.close()
        stage = "COMMITTING"
        conn.commit()
        stage = "COMMITTED"
      }
    } catch {
      case e: Throwable =>
        val code =
          if (stage == "COMMITTING") "MARKER_COMMIT_UNKNOWN"
          else if (stage == "COMMITTED") "MARKER_COMMITTED_RELEASE_UNKNOWN"
          else "MARKER_WRITE_UNPROVEN"
        val unknown = releaseUnknown("source-marker:" + code, e)
        onReleaseUncertain(code, unknown)
        throw unknown
    }
  }

  def verifyGcOwnerLease(
      conn: Connection,
      captureId: String,
      ownerId: Long,
      location: (String, String),
      healthyActiveAttempt: Boolean): Unit = {
    require(healthyActiveAttempt, "GC requires the active, healthy capture attempt")
    val ps = conn.prepareStatement("SELECT @@server_uuid, DATABASE(), IS_USED_LOCK(?)")
    ps.setQueryTimeout(5)
    try {
      ps.setString(1, "pekko_capture_" + captureId)
      val rs = ps.executeQuery()
      try {
        val valid =
          rs.next() && (rs.getString(1), rs.getString(2)) == location && rs.getLong(3) == ownerId && !rs.wasNull()
        require(valid, "GC capture owner lease changed")
      } finally rs.close()
    } finally ps.close()
  }

  def withSourceSession[A](
      openSource: () => Connection,
      diagnostic: (String, JsObject) => Unit,
      onReleaseUncertain: CdcExecutionException => Unit
    )(f: Connection => A): A = {
    val conn               = openSource()
    val connId             = connectionId(conn)
    var primary: Throwable = null
    diagnostic("CAPTURE_SOURCE_CONNECTION_OPEN", JsObject("connectionId" -> connId.map(JsNumber(_)).getOrElse(JsNull)))
    try f(conn)
    catch {
      case e: Throwable =>
        primary = e
        throw e
    } finally {
      try {
        diagnostic(
          "CAPTURE_SOURCE_CONNECTION_CLOSE_ATTEMPT",
          JsObject("connectionId" -> connId.map(JsNumber(_)).getOrElse(JsNull)))
        conn.close()
        diagnostic(
          "CAPTURE_SOURCE_CONNECTION_CLOSE_CONFIRMED",
          JsObject("connectionId" -> connId.map(JsNumber(_)).getOrElse(JsNull)))
      } catch {
        case releaseErr: Throwable =>
          diagnostic(
            "CAPTURE_SOURCE_CONNECTION_CLOSE_UNKNOWN",
            JsObject(
              "connectionId" -> connId.map(JsNumber(_)).getOrElse(JsNull),
              "error"        -> JsString(releaseErr.getClass.getName)))
          val unknown = releaseUnknown("capture-source-close", releaseErr)
          if (primary != null) unknown.addSuppressed(primary)
          onReleaseUncertain(unknown)
          throw unknown
      }
    }
  }

  def buildReleaseGuard(
      runtimeAttemptId: String,
      isStarted: () => Boolean,
      ownerId: () => Long,
      closeLocal: () => Unit,
      isLocalCloseConfirmed: () => Boolean,
      closeOwner: () => Unit,
      isOwnerCloseConfirmed: () => Boolean,
      resourceObserver: Option[CaptureResourceObserver],
      closeBudget: CaptureCloseBudget,
      diagnostic: (String, JsObject) => Unit): CaptureReleaseGuard =
    new CaptureReleaseGuard(
      runtimeAttemptId,
      closeLocal,
      isLocalCloseConfirmed,
      includeOwner =>
        if (!isStarted()) CaptureServerRelease(runtimeAttemptId, "CONFIRMED", None)
        else {
          resourceObserver
            .map { observer =>
              val release = observer.sample(runtimeAttemptId, ownerId(), includeOwner)
              diagnostic(
                "CAPTURE_SERVER_RELEASE_SAMPLE",
                JsObject(
                  "status"         -> JsString(release.status),
                  "includeOwner"   -> JsBoolean(includeOwner),
                  "sourceSessions" -> JsArray(release.sourceSessions.map(JsNumber(_))),
                  "stateSessions"  -> JsArray(release.stateSessions.map(JsNumber(_))),
                  "transactions"   -> JsArray(release.transactions.map(JsNumber(_))),
                  "reason"         -> release.reason.map(JsString(_)).getOrElse(JsNull)))
              release
            }
            .getOrElse(CaptureServerRelease(runtimeAttemptId, "UNKNOWN", Some("OBSERVER_UNAVAILABLE")))
        },
      closeOwner,
      isOwnerCloseConfirmed,
      () => resourceObserver.foreach(_.close()),
      if (resourceObserver.isEmpty) closeBudget.copy(localMillis = 1) else closeBudget
    )

  def inUseReleaseEvidence(runtimeAttemptId: String, admissionReady: Boolean): CaptureReleaseEvidence =
    CaptureReleaseEvidence(
      runtimeAttemptId,
      "",
      admissionReady,
      "IN_USE",
      "IN_USE",
      ownerReleased = false,
      reusable = false,
      Some("CLOSE_NOT_REQUESTED"),
      System.currentTimeMillis())

  def refreshStartupEvidence(
      stoppingOrClosed: Boolean,
      hasFailure: Boolean,
      startup: CaptureStartupState,
      snapshots: CaptureSnapshotMonitor,
      store: MySQLCaptureStore,
      confirmedAckSequence: Long,
      assertOwner: () => Unit,
      readCheckpoint: () => CaptureCheckpoint,
      onError: Throwable => Unit): CaptureStartupEvidence = {
    if (stoppingOrClosed) startup.stop()
    else if (hasFailure) startup.fail()
    else if (Set("STARTING", "ADMISSION_READY").contains(startup.evidence.phase)) {
      try {
        assertOwner()
        val checkpoint = readCheckpoint()
        if (checkpoint.status == "INVALID") throw new CaptureAdmissionException("CHECKPOINT_INVALID")
        val sequence = checkpoint.value
          .filter(_ => checkpoint.status == "COMPLETE")
          .map { value =>
            try store.verifiedOffsetSequence(value)
            catch {
              case NonFatal(e) if !store.releaseConfirmed              => throw releaseUnknown("capture-store", e)
              case NonFatal(_) if startup.evidence.phase == "STARTING" => 0L
            }
          }
          .getOrElse(0L)
        startup.observed(snapshots.status, checkpoint, sequence, confirmedAckSequence)
      } catch {
        case e: Throwable =>
          onError(e)
          startup.fail()
      }
    }
    startup.evidence
  }
}
