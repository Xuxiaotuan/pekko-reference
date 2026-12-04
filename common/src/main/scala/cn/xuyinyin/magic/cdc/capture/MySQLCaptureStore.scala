package cn.xuyinyin.magic.cdc.capture

import cn.xuyinyin.magic.cdc.model.{MySQLCdcGroup, MySQLCdcGroupProtocol}
import cn.xuyinyin.magic.cdc.model.{CdcExecutionException, ExecutionFailure}
import cn.xuyinyin.magic.cdc.bootstrap.{BootstrapJournal, BootstrapJournalProgressVerifier}
import java.sql.{Connection, PreparedStatement}
import java.util.concurrent.{Semaphore, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import spray.json._

/** Traverses the actual D ACK's immutable parent chain, with a bounded recovery budget. */
private[magic] object CaptureAckProof {
  final case class Result(anchorInChain: Boolean, barrierReferenced: Boolean, anchorOffsetMatches: Boolean, referenced: Set[Long])

  def inspect(head: Long, anchor: Long, barrier: Long, expectedOffset: String, read: Long => Map[String, String]): Result = {
    val deadline   = System.nanoTime() + 15000000000L
    var next       = Option(head)
    var count = 0
    var referenceCount = 0
    var foundAnchor = false
    var foundBarrier = false
    var sameOffset = false
    val referenced = scala.collection.mutable.Set.empty[Long]
    while (next.nonEmpty) {
      require(count < 4096 && System.nanoTime() < deadline, "ACK proof budget exceeded")
      val seq = next.get
      val current = read(seq)
      count += 1
      require(current("kind") == "ACK", "ACK parent is not an ACK")
      val payload = current("payload").parseJson.asJsObject.fields
      val offset  = MySQLCdcGroup.canonical(payload("offset"))
      require(current("table_name") == MySQLCdcGroup.hash(offset), "ACK offset binding conflict")
      if (seq == head) require(offset == expectedOffset, "actual D ACK offset conflict")
      if (seq == anchor) { foundAnchor = true; sameOffset = offset == expectedOffset }
      def reference(v: JsValue): Long = {
        require(System.nanoTime() < deadline, "ACK proof budget exceeded")
        val f = v.asJsObject.fields
        val n = f("sequence").asInstanceOf[JsNumber].value.toLongExact
        require(n < seq, "capture proof cycle")
        val target = read(n)
        require(target("digest") == f("digest").asInstanceOf[JsString].value, "capture proof digest conflict")
        n
      }
      payload("references").asInstanceOf[JsArray].elements.foreach { value =>
        referenceCount += 1
        require(referenceCount <= 65536, "ACK reference proof budget exceeded")
        val n = reference(value)
        referenced += n
        if (n == barrier) { require(read(n)("kind") == "BARRIER", "B reference is not a barrier"); foundBarrier = true }
      }
      next = if (payload("parent") == JsNull) None else Some(reference(payload("parent")))
    }
    Result(foundAnchor, foundBarrier, sameOffset, referenced.toSet)
  }
}

/** Stable, bounded wake identities; each slot is one independently observable INSERT. */
object CaptureWake {
  val MaxAttempts                                        = 32

  def nextAvailable(exists: Int => Boolean): Option[Int] = (0 until MaxAttempts).find(n => !exists(n))

  def table(capture: String): String                     = "wake:" + capture

  def generation(boot: String, slot: Int): String = {
    require(boot.matches("[A-Za-z0-9-]{1,120}") && slot >= 0 && slot < MaxAttempts)
    boot + "." + slot
  }

  def operation(capture: String, boot: String, slot: Int): String = MySQLCdcGroup.hash(capture + "|wake|" + generation(boot, slot))

  def decode(operation: String, table: String, generation: String): Option[(String, String)] = {
    val parts   = generation.split("\\.", -1)
    val capture = table.stripPrefix("wake:")
    if (!table.startsWith("wake:") || !capture.matches("[A-Za-z0-9_-]{1,64}") || parts.length != 2 ||
      !parts(0).matches("[A-Za-z0-9-]{1,120}") || !parts(1).matches("0|[1-9][0-9]?") ||
      parts(1).toInt >= MaxAttempts || operation != operationId(capture, generation)) None
    else Some(capture -> parts(0))
  }

  private def operationId(capture: String, generation: String): String = MySQLCdcGroup.hash(capture + "|wake|" + generation)
}

final case class BoundBProof(mode: String, referencedSequences: Set[Long])

/** Locally validated inputs for a subsequent ACK-chain proof; not itself a recovery proof. */
final case class CaptureBDescriptor(
    status: String,
    head: Long,
    anchor: Long,
    barrier: Option[Long],
    originalOffset: String,
    intentSeq: Long,
    intentDigest: String)

/**
 * Durable append-only MySQL capture log (`L`: `pekko_capture_log`).
 *
 * Core protocol guarantees:
 *   - Assigns strictly monotonic `sequence` IDs to every captured `MySQLCdcGroup`, schema version, and control marker.
 *   - Tracks per-table consumer ACK progress so GC never deletes log frames still needed by a slow table
 *     or unconfirmed Debezium offset `D`.
 *   - Coordinates with `CaptureLogPhysicalReclaimer` to run online `ALTER TABLE ... ALGORITHM=INPLACE, LOCK=NONE`
 *     after logical GC batches complete, reclaiming InnoDB `DATA_FREE` disk space without blocking binlog ingestion.
 */
final class MySQLCaptureStore(open: () => Connection, val captureId: String, val lineage: String, val maxBytes: Long) {
  require(captureId.matches("[A-Za-z0-9_-]{1,64}") && lineage.nonEmpty && maxBytes > 0)
  val protocol                    = MySQLCdcGroupProtocol(captureId, "capture-v1", lineage)
  private val permits             = new Semaphore(4)
  private val fenced              = new AtomicBoolean(false)
  private val consumerStore = new CaptureConsumerStore(
    captureId,
    lineage,
    f => connection(f),
    f => tx(f),
    (c, sql, args) => rows(c, sql, args: _*),
    (c, sql, args) => update(c, sql, args: _*),
    find,
    frame)
  // Capture callbacks and proof pagination share the state schema. A short
  // five-second query timeout turns ordinary row-lock overlap into a Reader
  // failure, so keep the JDBC operation bounded but longer than one proof page.
  private val statementTimeoutSeconds = 30

  def releaseConfirmed: Boolean   = !fenced.get()

  private def connection[A](f: Connection => A): A = {
    if (fenced.get())
      throw new CdcExecutionException(
        ExecutionFailure(ExecutionFailure.ReleaseUnknown, "capture-store-close", releaseConfirmed = false),
        new IllegalStateException("capture store resource release unknown"))
    require(permits.tryAcquire(5, TimeUnit.SECONDS), "capture store connection admission timed out")
    var c: Connection = null
    var released = false
    var primary: Throwable = null
    try { c = open(); f(c) }
    catch { case e: Throwable => primary = e; throw e }
    finally {
      try {
        if (c != null) c.close()
        released = true
      } catch {
        case close: Throwable =>
          val unknown =
            new CdcExecutionException(ExecutionFailure(ExecutionFailure.ReleaseUnknown, "capture-store-close", releaseConfirmed = false), close)
          if (primary != null) unknown.addSuppressed(primary)
          throw unknown
      } finally { if (released) permits.release() else fenced.set(true) }
    }
  }

  private def stmt[A](c: Connection, sql: String, args: Seq[Any])(f: PreparedStatement => A): A = {
    val q = c.prepareStatement(sql)
    q.setQueryTimeout(statementTimeoutSeconds)
    try { args.zipWithIndex.foreach { case (v, i) => q.setObject(i + 1, v) }; f(q) }
    finally q.close()
  }

  private def update(c: Connection, sql: String, args: Any*): Int = stmt(c, sql, args)(_.executeUpdate())

  private def rows(c: Connection, sql: String, args: Any*): Vector[Map[String, String]] = stmt(c, sql, args) { q =>
    val r = q.executeQuery()
    try {
      val m = r.getMetaData
      val out = Vector.newBuilder[Map[String, String]]
      while (r.next()) out += (1 to m.getColumnCount).map(i => m.getColumnLabel(i) -> r.getString(i)).toMap
      out.result()
    } finally r.close()
  }

  private def tx[A](f: Connection => A): A = connection { c =>
    c.setAutoCommit(false)
    try {
      val head = rows(c, "SELECT lineage FROM pekko_capture_readers WHERE capture_id=? FOR UPDATE", captureId).head
      require(head("lineage") == lineage, "capture source lineage conflict")
      val a = f(c)
      c.commit()
      a
    } catch {
      case e: Throwable =>
        try c.rollback()
        catch { case r: Throwable => e.addSuppressed(r) }
        throw e
    }
  }

  def location: (String, String) = connection { c =>
    val r = rows(c, "SELECT @@server_uuid AS uuid,DATABASE() AS db").head
    r("uuid") -> r("db")
  }

  def initialize(): Unit = connection { c =>
    Vector(
      "CREATE TABLE IF NOT EXISTS pekko_capture_readers(capture_id VARCHAR(64) PRIMARY KEY,lineage VARCHAR(255) NOT NULL,next_seq BIGINT NOT NULL,used_bytes BIGINT NOT NULL,frontier LONGTEXT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_capture_fences(capture_id VARCHAR(64),fence_id VARCHAR(128),operation_id CHAR(64) NOT NULL,subscription_id VARCHAR(128) NOT NULL,action VARCHAR(16) NOT NULL,context_json LONGTEXT NOT NULL,point_json TEXT NULL,seq BIGINT NULL,covered_seq BIGINT NULL,PRIMARY KEY(capture_id,fence_id),UNIQUE KEY operation(capture_id,operation_id))",
      "CREATE TABLE IF NOT EXISTS pekko_capture_schemas(capture_id VARCHAR(64),table_name VARCHAR(128),schema_id CHAR(64) NOT NULL,definition LONGTEXT NOT NULL,PRIMARY KEY(capture_id,table_name))",
      "CREATE TABLE IF NOT EXISTS pekko_capture_subscriptions(capture_id VARCHAR(64),request_id VARCHAR(128),table_name VARCHAR(128) NOT NULL,generation VARCHAR(128) NOT NULL,status VARCHAR(32) NOT NULL,schema_id CHAR(64) NOT NULL,b_point TEXT NULL,k_point TEXT NULL,b_seq BIGINT NULL,PRIMARY KEY(capture_id,request_id),INDEX table_route(capture_id,table_name))",
      "CREATE TABLE IF NOT EXISTS pekko_capture_gc_state_v1(capture_id VARCHAR(64) PRIMARY KEY,discovery_status VARCHAR(16) NOT NULL,barrier_status VARCHAR(16) NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_capture_consumers_v1(capture_id VARCHAR(64) NOT NULL,consumer_id CHAR(64) NOT NULL,consumer_kind VARCHAR(16) NOT NULL,subscription_id VARCHAR(128) NOT NULL,source_node VARCHAR(128) NOT NULL,journal_floor BIGINT NOT NULL,audit_floor BIGINT NOT NULL,observed_floor BIGINT NOT NULL,journal_revision BIGINT NOT NULL,checkpoint_id VARCHAR(128) NOT NULL,PRIMARY KEY(capture_id,consumer_id))",
      "CREATE TABLE IF NOT EXISTS pekko_capture_epochs_v1(capture_id VARCHAR(64) PRIMARY KEY,next_epoch BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_capture_ack_checkpoints_v1(capture_id VARCHAR(64) PRIMARY KEY,checkpoint_seq BIGINT NOT NULL,checkpoint_digest CHAR(64) NOT NULL,updated_at BIGINT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS pekko_capture_log(capture_id VARCHAR(64),seq BIGINT,source_key CHAR(64) NOT NULL,kind VARCHAR(16) NOT NULL,table_name VARCHAR(128) NOT NULL,subscription_id VARCHAR(128) NOT NULL,schema_id CHAR(64) NOT NULL,payload LONGTEXT NOT NULL,digest CHAR(64) NOT NULL,point_json TEXT NULL,resume_json LONGTEXT NULL,PRIMARY KEY(capture_id,seq),UNIQUE KEY occurrence(capture_id,source_key),INDEX deliveries(capture_id,subscription_id,seq),INDEX idx_capture_table_kind(capture_id,table_name,kind,subscription_id),INDEX idx_capture_kind_seq(capture_id,kind,seq))"
    ).foreach(sql => update(c, sql + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin"))
    require(
      rows(
        c,
        "SELECT COUNT(*) AS total FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('pekko_capture_readers','pekko_capture_schemas','pekko_capture_subscriptions','pekko_capture_log','pekko_capture_fences','pekko_capture_gc_state_v1','pekko_capture_consumers_v1','pekko_capture_epochs_v1') AND engine='InnoDB'")
        .head("total") == "8",
      "capture state requires InnoDB")
    update(c, "INSERT IGNORE INTO pekko_capture_readers VALUES(?,?,1,0,NULL)", captureId, lineage)
    update(c, "INSERT IGNORE INTO pekko_capture_epochs_v1 VALUES(?,0)", captureId)
    update(c, "INSERT IGNORE INTO pekko_capture_gc_state_v1 VALUES(?,'UNKNOWN','OPEN')", captureId)
    val head = rows(
      c,
      "SELECT lineage,next_seq,(SELECT COALESCE(MAX(seq),0) FROM pekko_capture_log WHERE capture_id=?) AS maximum FROM pekko_capture_readers WHERE capture_id=?",
      captureId,
      captureId).head
    require(head("lineage") == lineage, "capture lineage changed")
    require(head("next_seq").toLong > head("maximum").toLong, "capture head inconsistent with L")
  }

  private def appendRaw(
      c: Connection,
      key: String,
      kind: String,
      table: String,
      sub: String,
      schema: String,
      payload: String,
      point: Option[CapturePoint] = None,
      resume: String = ""): Long = {
    val digest = frameDigest(kind, table, sub, schema, payload, point.map(_.json))
    rows(c, "SELECT seq,digest FROM pekko_capture_log WHERE capture_id=? AND source_key=?", captureId, MySQLCdcGroup.hash(key)).headOption match {
      case Some(r) =>
        require(r("digest") == digest, "capture occurrence content conflict")
        if (kind == "GROUP") require(frame(c, r("seq").toLong)("payload") == payload, "capture occurrence payload conflict")
        r("seq").toLong
      case None =>
        val storedPayload = CapturePayloadCodec.encodeStoredPayload(kind, payload)
        val h             = rows(c, "SELECT next_seq,used_bytes FROM pekko_capture_readers WHERE capture_id=?", captureId).head
        val n             = h("next_seq").toLong
        val bytes         = storedPayload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + resume.length + 256
        require(BigInt(h("used_bytes").toLong) + BigInt(bytes) <= BigInt(maxBytes), "capture log capacity exhausted")
        update(
          c,
          "INSERT INTO pekko_capture_log VALUES(?,?,?,?,?,?,?,?,?,?,?)",
          captureId,
          n,
          MySQLCdcGroup.hash(key),
          kind,
          table,
          sub,
          schema,
          storedPayload,
          digest,
          point.map(_.json).orNull,
          resume)
        update(c, "UPDATE pekko_capture_readers SET next_seq=?,used_bytes=used_bytes+? WHERE capture_id=?", n + 1, bytes, captureId)
        n
    }
  }

  private def frameDigest(kind: String, table: String, sub: String, schema: String, payload: String, point: Option[String]): String =
    MySQLCdcGroup.hash(MySQLCdcGroup.canonical(JsArray(Vector(kind, table, sub, schema, payload, point.getOrElse("")).map(JsString(_)))))

  def rememberProfile(profile: String): Long = tx { c =>
    appendRaw(c, "capture-profile", "PROFILE", "", "", "", MySQLCdcGroup.canonical(profile.parseJson))
  }

  private def frame(c: Connection, sequence: Long): Map[String, String] = {
    val raw = rows(c, "SELECT * FROM pekko_capture_log WHERE capture_id=? AND seq=?", captureId, sequence).headOption
      .getOrElse(throw new IllegalArgumentException("capture proof references a missing frame"))
    val r = raw.updated("payload", CapturePayloadCodec.decodeStoredPayload(raw("payload")))
    require(
      frameDigest(r("kind"), r("table_name"), r("subscription_id"), r("schema_id"), r("payload"), Option(r("point_json"))) == r("digest"),
      "capture frame corrupted")
    r
  }

  private[cdc] def proofFrame(c: Connection, sequence: Long): Map[String, String] = frame(c, sequence)

  private[cdc] def proofOffsetKey(offset: String): String = offsetKey(offset)

  /** Same head lock as append/admission/GC: newly admitted work cannot race a deletion plan. */
  private def protectGcAdmission(c: Connection, id: String, kind: String): Unit =
    consumerStore.protectGcAdmission(c, id, kind)

  /** Registration is durable before materialization. UNKNOWN history never enables GC. */
  private[magic] def registerConsumer(consumer: String, kind: String, subscription: String, node: String, resume: Long): Unit =
    consumerStore.registerConsumer(consumer, kind, subscription, node, resume)

  /** Invoke only after the corresponding Actor Journal write has acknowledged persistence. */
  private[magic] def projectConsumerJournal(
      consumer: String,
      kind: String,
      subscription: String,
      node: String,
      floor: Long,
      revision: Long,
      checkpointId: String): Unit =
    consumerStore.projectConsumerJournal(consumer, kind, subscription, node, floor, revision, checkpointId)

  private[magic] def discoveryComplete: Boolean = consumerStore.discoveryComplete

  /** The event is read and range-locked in this same transaction before moving a retention floor. */
  private[magic] def projectBootstrapVerified(
      consumer: String,
      subscription: String,
      generation: String,
      definition: String,
      receipt: BootstrapJournal.PersistedProgress,
      verifier: BootstrapJournalProgressVerifier): Unit =
    consumerStore.projectBootstrapVerified(consumer, subscription, generation, definition, receipt, verifier)

  def schemaSequence(table: String, id: String): Long = connection { c =>
    rows(c, "SELECT seq FROM pekko_capture_log WHERE capture_id=? AND source_key=?", captureId, MySQLCdcGroup.hash("schema:" + table + ":" + id))
      .head("seq")
      .toLong
  }

  def validatePosition(id: String, sequence: Long): Unit = connection { c =>
    val r = frame(c, sequence)
    require(r("kind") == "GROUP" && r("subscription_id") == id, "checkpoint does not reference a retained subscription group")
  }

  def dropSchema(table: String): Long = tx { c =>
    require(
      rows(
        c,
        "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=? AND status IN ('B_PENDING','CAPTURE_READY')",
        captureId,
        table).isEmpty,
      "active captured table dropped; pause required")
    val n = appendRaw(
      c,
      "drop:" + table + ":" + rows(c, "SELECT next_seq FROM pekko_capture_readers WHERE capture_id=?", captureId).head("next_seq"),
      "SCHEMA_DROP",
      table,
      "",
      "",
      table)
    update(c, "DELETE FROM pekko_capture_schemas WHERE capture_id=? AND table_name=?", captureId, table)
    n
  }

  def barrierSequence(id: String, stop: Boolean): Option[Long] = connection { c =>
    rows(
      c,
      "SELECT seq FROM pekko_capture_log WHERE capture_id=? AND source_key=?",
      captureId,
      MySQLCdcGroup.hash((if (stop) "K:" else "B:") + id)).headOption.map(_("seq").toLong)
  }

  def rememberSchema(table: String, definition: String): CaptureSchema = tx { c =>
    val canonical = MySQLCdcGroup.canonical(definition.parseJson)
    val id        = MySQLCdcGroup.hash(canonical)
    val old       = rows(c, "SELECT schema_id, definition FROM pekko_capture_schemas WHERE capture_id=? AND table_name=?", captureId, table).headOption
    old.filter(_("schema_id") != id).foreach { prev =>
      val pendingB = rows(
        c,
        "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=? AND status='B_PENDING'",
        captureId,
        table)
      require(pendingB.isEmpty, "active B_PENDING capture schema changed; pause required")
      val activeReady = rows(
        c,
        "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=? AND status='CAPTURE_READY'",
        captureId,
        table)
      if (activeReady.nonEmpty) {
        // V4-5: Allow lossless online DDL (ADD COLUMN nullable/default, safe type widening, relax nullability)
        // while still failing closed on destructive schema mutations!
        val fromSchema = cn.xuyinyin.magic.cdc.bootstrap.CdcTableSchema.parse(prev("definition"))
        val toSchema   = cn.xuyinyin.magic.cdc.bootstrap.CdcTableSchema.parse(canonical)
        cn.xuyinyin.magic.cdc.bootstrap.CdcSchemaEvolution.plan(table, fromSchema, toSchema) match {
          case cn.xuyinyin.magic.cdc.bootstrap.SchemaEvolutionResult.NoChange(_)           => ()
          case cn.xuyinyin.magic.cdc.bootstrap.SchemaEvolutionResult.EvolutionPlanned(_)   => ()
          case cn.xuyinyin.magic.cdc.bootstrap.SchemaEvolutionResult.EvolutionRejected(rs) =>
            throw new IllegalArgumentException("SCHEMA_EVOLUTION_REJECTED: " + rs.mkString("; "))
        }
      }
    }
    appendRaw(c, "schema:" + table + ":" + id, "SCHEMA", table, "", id, canonical)
    update(
      c,
      "INSERT INTO pekko_capture_schemas VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE schema_id=VALUES(schema_id),definition=VALUES(definition)",
      captureId,
      table,
      id,
      canonical)
    CaptureSchema(table, id, canonical)
  }

  private def schemaVersion(c: Connection, table: String, id: String): CaptureSchema = {
    val record = rows(
      c,
      "SELECT seq FROM pekko_capture_log WHERE capture_id=? AND source_key=?",
      captureId,
      MySQLCdcGroup.hash("schema:" + table + ":" + id)).headOption
      .getOrElse(throw new IllegalArgumentException("sealed capture schema missing"))
    val f = frame(c, record("seq").toLong)
    require(
      f("kind") == "SCHEMA" && f("table_name") == table && f("schema_id") == id && MySQLCdcGroup.hash(f("payload")) == id,
      "sealed schema binding conflict")
    CaptureSchema(table, id, f("payload"))
  }

  def schemaVersion(table: String, id: String): CaptureSchema = connection(schemaVersion(_, table, id))

  def schema(table: String): Option[CaptureSchema] = connection { c =>
    rows(c, "SELECT * FROM pekko_capture_schemas WHERE capture_id=? AND table_name=?", captureId, table).headOption.map { r =>
      val sealedSchema = schemaVersion(c, table, r("schema_id"))
      require(sealedSchema.definition == r("definition"), "capture schema registry conflict")
      sealedSchema
    }
  }

  private def decode(r: Map[String, String]): CaptureSubscription = CaptureSubscription(
    r("request_id"),
    r("table_name"),
    r("generation"),
    r("status"),
    r("schema_id"),
    Option(r("b_point")).map(CapturePoint.parse),
    Option(r("k_point")).map(CapturePoint.parse),
    Option(r("b_seq")).map(_.toLong))

  private def checked(c: Connection, r: Map[String, String]): CaptureSubscription = {
    val s = decode(r)
    require(Set("B_PENDING", "CAPTURE_READY", "CAPTURE_STOPPED", "CANCELED").contains(s.status), "invalid capture subscription status")
    def barrier(stop: Boolean, point: CapturePoint): Unit = {
      val key = MySQLCdcGroup.hash((if (stop) "K:" else "B:") + s.requestId)
      val record = rows(c, "SELECT seq FROM pekko_capture_log WHERE capture_id=? AND source_key=?", captureId, key).headOption
        .getOrElse(throw new IllegalArgumentException("subscription barrier missing"))
      val f = frame(c, record("seq").toLong)
      val expected = MySQLCdcGroup.canonical(
        JsObject(
          "requestId"  -> JsString(s.requestId),
          "generation" -> JsString(s.generation),
          "point"      -> point.json.parseJson,
          "stop"       -> JsBoolean(stop)))
      require(
        f("kind") == "BARRIER" && f("table_name") == s.table && f("subscription_id") == s.requestId && (stop || f("schema_id") == s.schemaId) && f(
          "payload") == expected && f("point_json") == point.json,
        "subscription barrier binding conflict")
      if (!stop) require(s.bSequence.contains(record("seq").toLong), "subscription B sequence conflict")
    }
    s.b.foreach(barrier(false, _))
    s.k.foreach(barrier(true, _))
    require(s.b.isDefined == s.bSequence.isDefined, "incomplete subscription B")
    require(
      if (s.status == "CAPTURE_READY") s.b.nonEmpty && s.k.isEmpty
      else if (s.status == "CAPTURE_STOPPED") s.b.nonEmpty && s.k.nonEmpty
      else s.b.isEmpty && s.k.isEmpty,
      "subscription state conflicts with barriers")
    if (s.status == "CAPTURE_STOPPED") require(s.k.get.after(s.b.get), "subscription K precedes B")
    s
  }

  private def find(c: Connection, id: String): Option[CaptureSubscription] =
    rows(c, "SELECT * FROM pekko_capture_subscriptions WHERE capture_id=? AND request_id=?", captureId, id).headOption.map(checked(c, _))

  private[cdc] def subscriptionOn(c: Connection, id: String): Option[CaptureSubscription] = find(c, id)

  def subscription(id: String): Option[CaptureSubscription]                                   = connection(find(_, id))

  /**
   * Returns the currently effective generation for a table without treating a
   * different request id as an idempotent retry.
   */
  def activeSubscription(table: String): Option[CaptureSubscription] = connection { c =>
    rows(
      c,
      "SELECT * FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=? AND status IN ('B_PENDING','CAPTURE_READY') ORDER BY request_id LIMIT 1",
      captureId,
      table).headOption.map(checked(c, _))
  }

  /** Bounded startup inventory; unfinished fences cannot be interpreted as absent work. */
  def pendingBIdsAtMostTwo: Vector[String] = connection { c =>
    c.setAutoCommit(false)
    try {
      val h = rows(c, "SELECT lineage FROM pekko_capture_readers WHERE capture_id=? FOR UPDATE", captureId).head
      require(h("lineage") == lineage, "capture source lineage conflict")
      require(
        rows(c, "SELECT 1 FROM pekko_capture_fences WHERE capture_id=? AND seq IS NULL LIMIT 1", captureId).isEmpty,
        "unfinished capture fence prevents startup")
      rows(c, "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id=? AND status='B_PENDING' ORDER BY request_id LIMIT 2", captureId)
        .map(_("request_id"))
    } finally c.rollback()
  }

  def hasActive(table: String): Boolean = connection { c =>
    rows(
      c,
      "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=? AND status IN ('B_PENDING','CAPTURE_READY') LIMIT 1",
      captureId,
      table).nonEmpty
  }

  private[cdc] def cancelPending(id: String): Unit = tx { c =>
    val s = find(c, id).getOrElse(throw new IllegalArgumentException("unknown subscription"))
    require(s.status == "B_PENDING" || s.status == "CANCELED", "capture already effective; K required")
    appendRaw(c, "cancel:" + id, "CANCEL", s.table, id, s.schemaId, id)
    update(c, "UPDATE pekko_capture_subscriptions SET status='CANCELED' WHERE capture_id=? AND request_id=?", captureId, id)
  }

  def markerId(id: String, stop: Boolean): String = MySQLCdcGroup.hash(captureId + "|" + (if (stop) "K" else "B") + "|" + id)

  def wakeId(ownerBoot: String): String           = MySQLCdcGroup.hash(captureId + "|wake|" + ownerBoot)

  private def wakeOwner(c: Connection, operation: String, table: String, generation: String): Option[String] = {
    val named = CaptureWake.decode(operation, table, generation)
    val legacy = if (table == "pekko_capture_control" && generation.matches("[A-Za-z0-9-]{1,128}")) {
      val captures = rows(c, "SELECT capture_id FROM pekko_capture_readers WHERE lineage=? LIMIT 33", lineage)
      require(captures.size <= 32, "wake capture inventory exceeds bound")
      captures.find(r => operation == MySQLCdcGroup.hash(r("capture_id") + "|wake|" + generation)).map(r => r("capture_id") -> generation)
    } else None
    named
      .orElse(legacy)
      .filter { case (capture, _) =>
        rows(c, "SELECT 1 FROM pekko_capture_readers WHERE capture_id=? AND lineage=? LIMIT 1", capture, lineage).nonEmpty
      }
      .map(_._2)
  }

  def validWake(operation: String, table: String, generation: String): Boolean =
    CaptureWake.decode(operation, table, generation).nonEmpty || connection(c => wakeOwner(c, operation, table, generation).nonEmpty)

  def markerIntent(operationId: String, table: String, generation: String, stop: Boolean): Option[CaptureSubscription] = connection { c =>
    rows(c, "SELECT * FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=? AND generation=?", captureId, table, generation)
      .map(checked(c, _))
      .find(s => markerId(s.requestId, stop) == operationId)
  }

  def register(id: String, table: String, generation: String, schemaId: String): CaptureSubscription =
    registerInternal(id, table, generation, schemaId, None)

  /** Record the verified SDK offset before any source marker write can be attempted. */
  def registerAnchored(id: String, table: String, generation: String, schemaId: String, offset: String): CaptureSubscription = {
    val ack = verifiedOffsetSequence(offset)
    registerInternal(id, table, generation, schemaId, Some(offsetKey(offset) -> ack))
  }

  private def registerInternal(id: String, table: String, generation: String, schemaId: String, anchor: Option[(String, Long)]): CaptureSubscription =
    tx { c =>
      require(id.matches("[A-Za-z0-9_-]{1,128}") && table.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") && generation.matches("[A-Za-z0-9_-]{1,128}"))
      find(c, id) match {
        case Some(s) => require(s.table == table && s.generation == generation && s.schemaId == schemaId, "subscription request conflict")
        s
        case None =>
          require(
            rows(
              c,
              "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=? AND generation=?",
              captureId,
              table,
              generation).isEmpty,
            "subscription generation already used")
          require(
            rows(
              c,
              "SELECT request_id FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=? AND status IN ('B_PENDING','CAPTURE_READY')",
              captureId,
              table).isEmpty,
            "table already subscribed")
          require(
            rows(c, "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id=? AND table_name=?", captureId, table).headOption.exists(
              _("schema_id") == schemaId),
            "schema not ready")
          update(
            c,
            "INSERT INTO pekko_capture_subscriptions(capture_id,request_id,table_name,generation,status,schema_id) VALUES(?,?,?,?,'B_PENDING',?)",
            captureId,
            id,
            table,
            generation,
            schemaId)
          protectGcAdmission(c, "subscription:" + id, "RECOVERY")
          anchor.foreach { case (offset, sequence) =>
            val ack = frame(c, sequence)
            require(ack("kind") == "ACK" && ack("table_name") == MySQLCdcGroup.hash(offset), "anchor ACK changed")
            verifyChain(c, sequence)
            val payload = MySQLCdcGroup.canonical(
              JsObject(
                "version"    -> JsNumber(1),
                "requestId"  -> JsString(id),
                "generation" -> JsString(generation),
                "offset"     -> offset.parseJson,
                "ack"        -> JsNumber(sequence),
                "digest"     -> JsString(ack("digest"))))
            appendRaw(c, "B_INTENT:" + id, "B_INTENT", table, id, schemaId, payload)
          }
          find(c, id).get
      }
    }

  def bind(id: String, point: CapturePoint, resume: String, stop: Boolean): CaptureSubscription = tx { c =>
    val s        = find(c, id).getOrElse(throw new IllegalArgumentException("unknown marker intent"))
    val previous = if (stop) s.k else s.b
    if (s.status == "CANCELED") s
    else if (previous.nonEmpty) { require(previous.contains(point), "barrier changed"); s }
    else {
      require(if (stop) s.status == "CAPTURE_READY" else s.status == "B_PENDING", "invalid barrier state")
      val currentSchemaId = rows(c, "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id=? AND table_name=?", captureId, s.table).headOption
        .map(_("schema_id"))
        .getOrElse(s.schemaId)
      if (!stop) {
        require(currentSchemaId == s.schemaId, "barrier schema changed")
      }
      val payload = MySQLCdcGroup.canonical(
        JsObject("requestId" -> JsString(id), "generation" -> JsString(s.generation), "point" -> point.json.parseJson, "stop" -> JsBoolean(stop)))
      val seq = appendRaw(c, (if (stop) "K:" else "B:") + id, "BARRIER", s.table, id, if (stop) currentSchemaId else s.schemaId, payload, Some(point), resume)
      if (stop)
        update(
          c,
          "UPDATE pekko_capture_subscriptions SET status='CAPTURE_STOPPED',k_point=? WHERE capture_id=? AND request_id=?",
          point.json,
          captureId,
          id)
      else
        update(
          c,
          "UPDATE pekko_capture_subscriptions SET status='CAPTURE_READY',b_point=?,b_seq=? WHERE capture_id=? AND request_id=?",
          point.json,
          seq,
          captureId,
          id)
      find(c, id).get
    }
  }

  private def routes(c: Connection, table: String): Vector[CaptureSubscription] = {
    val subscriptions = rows(c, "SELECT * FROM pekko_capture_subscriptions WHERE capture_id=? AND table_name=?", captureId, table).map(checked(c, _))
    val bound = rows(
      c,
      "SELECT DISTINCT subscription_id FROM pekko_capture_log WHERE capture_id=? AND table_name=? AND kind='BARRIER'",
      captureId,
      table).map(_("subscription_id")).toSet
    require(bound.subsetOf(subscriptions.map(_.requestId).toSet), "durable barrier lost its subscription registry")
    subscriptions
  }

  def route(table: String, p: CapturePoint): Option[CaptureSubscription] = connection { c =>
    val found = routes(c, table).filter(_.accepts(p))
    require(found.size <= 1, "overlapping routing intervals")
    found.headOption
  }

  def routesFor(table: String): Vector[CaptureSubscription] = connection(routes(_, table))

  def append(group: MySQLCdcGroup): Option[Long] = tx { c =>
    MySQLCdcGroup.parse(group.canonicalJson, protocol)
    val e        = group.members.head._2
    val p = CapturePoint.from(e)
    val selected = routes(c, e.source.table).filter(_.accepts(p))
    require(selected.size <= 1, "overlapping capture intervals")
    selected.headOption.map { s =>
      val currentSchemaId = rows(c, "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id=? AND table_name=?", captureId, s.table).headOption
        .map(_("schema_id"))
        .getOrElse(s.schemaId)
      appendRaw(c, "group:" + group.groupId, "GROUP", s.table, s.requestId, currentSchemaId, group.canonicalJson, Some(p))
    }
  }

  /**
   * Appends a micro-batch of captured groups in a SINGLE state transaction (one head lock + one commit),
   * avoiding per-row fsync amplification during high-throughput binlog ingestion.
   */
  def appendBatch(groups: Vector[MySQLCdcGroup]): Vector[(String, Option[Long])] =
    appendBatchWithMeta(groups).map { case (gid, opt) => gid -> opt.map(_.sequence) }

  def appendBatchWithMeta(groups: Vector[MySQLCdcGroup]): Vector[(String, Option[PushedCaptureGroup])] =
    if (groups.isEmpty) Vector.empty
    else
      tx { c =>
        val routeCache  = scala.collection.mutable.Map.empty[String, Vector[CaptureSubscription]]
        val schemaCache = scala.collection.mutable.Map.empty[String, String]
        case class RoutedGroup(
            groupId: String,
            sub: CaptureSubscription,
            effectiveSchemaId: String,
            point: CapturePoint,
            sourceKeyHash: String,
            payload: String,
            storedPayload: String,
            preboundPayload: String,
            digest: String,
            bytes: Long)

        val subProtocolCache = scala.collection.mutable.Map.empty[String, cn.xuyinyin.magic.cdc.model.MySQLCdcGroupProtocol]
        val resolved: Vector[(String, Option[RoutedGroup])] = groups.map { group =>
          MySQLCdcGroup.parse(group.canonicalJson, protocol)
          val e           = group.members.head._2
          val p           = CapturePoint.from(e)
          val tableRoutes = routeCache.getOrElseUpdate(e.source.table, routes(c, e.source.table))
          val selected    = tableRoutes.filter(_.accepts(p))
          require(selected.size <= 1, "overlapping capture intervals")
          val routed = selected.headOption.map { s =>
            val effectiveSchemaId = schemaCache.getOrElseUpdate(
              s.table,
              rows(c, "SELECT schema_id FROM pekko_capture_schemas WHERE capture_id=? AND table_name=?", captureId, s.table).headOption
                .map(_("schema_id"))
                .getOrElse(s.schemaId))
            val payload       = group.canonicalJson
            val storedPayload = CapturePayloadCodec.encodeStoredPayload("GROUP", payload)
            val subProto = subProtocolCache.getOrElseUpdate(
              s.requestId,
              cn.xuyinyin.magic.cdc.model.MySQLCdcGroupProtocol(s.requestId, s.generation, lineage))
            val preboundPayload = MySQLCdcGroup(MySQLCdcGroup.id(subProto, e), group.members).canonicalJson
            val sourceKeyHash   = MySQLCdcGroup.hash("group:" + group.groupId)
            val digest          = frameDigest("GROUP", s.table, s.requestId, effectiveSchemaId, payload, Some(p.json))
            val bytes           = storedPayload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 256L
            RoutedGroup(group.groupId, s, effectiveSchemaId, p, sourceKeyHash, payload, storedPayload, preboundPayload, digest, bytes)
          }
          group.groupId -> routed
        }

        val routedItems = resolved.flatMap(_._2)
        if (routedItems.isEmpty) {
          resolved.map { case (gid, _) => gid -> None }
        } else {
          // 1. Batch-check existing source_keys in ONE query per 256 keys (instead of N queries).
          val existing = scala.collection.mutable.Map.empty[String, (Long, String, String)]
          routedItems.map(_.sourceKeyHash).distinct.grouped(256).foreach { keys =>
            val placeholders = keys.map(_ => "?").mkString(",")
            val q = c.prepareStatement(
              s"SELECT source_key, seq, digest, payload FROM pekko_capture_log WHERE capture_id=? AND source_key IN ($placeholders)")
            q.setQueryTimeout(10)
            try {
              q.setString(1, captureId)
              keys.zipWithIndex.foreach { case (k, i) => q.setString(i + 2, k) }
              val rs = q.executeQuery()
              try {
                while (rs.next()) {
                  existing += (rs.getString(1) -> (rs.getLong(2), rs.getString(3), CapturePayloadCodec.decodeStoredPayload(rs.getString(4))))
                }
              } finally rs.close()
            } finally q.close()
          }

          // 2. Assign sequences to all new distinct source_keys in ONE reader lock + multi-row INSERT.
          val h          = rows(c, "SELECT next_seq,used_bytes FROM pekko_capture_readers WHERE capture_id=?", captureId).head
          var nextSeq    = h("next_seq").toLong
          val usedBytes  = h("used_bytes").toLong
          var addedBytes = 0L
          val toInsert   = Vector.newBuilder[(Long, RoutedGroup)]
          val assigned   = scala.collection.mutable.Map.empty[String, Long]

          routedItems.foreach { item =>
            existing.get(item.sourceKeyHash) match {
              case Some((seq, oldDigest, oldPayload)) =>
                require(oldDigest == item.digest, "capture occurrence content conflict")
                require(oldPayload == item.payload, "capture occurrence payload conflict")
                assigned += (item.sourceKeyHash -> seq)
              case None =>
                if (!assigned.contains(item.sourceKeyHash)) {
                  addedBytes += item.bytes
                  require(BigInt(usedBytes) + BigInt(addedBytes) <= BigInt(maxBytes), "capture log capacity exhausted")
                  val seq = nextSeq
                  nextSeq += 1L
                  assigned += (item.sourceKeyHash -> seq)
                  toInsert += ((seq, item))
                }
            }
          }

          val newRows = toInsert.result()
          if (newRows.nonEmpty) {
            // Multi-row INSERT works without rewriteBatchedStatements=true, preserving capture-profile digest!
            newRows.grouped(128).foreach { chunk =>
              val valuesSql = chunk.map(_ => "(?,?,?,?,?,?,?,?,?,?,?)").mkString(",")
              val q         = c.prepareStatement(s"INSERT INTO pekko_capture_log VALUES $valuesSql")
              q.setQueryTimeout(30)
              try {
                var idx = 1
                chunk.foreach { case (seq, item) =>
                  q.setString(idx, captureId); idx += 1
                  q.setLong(idx, seq); idx += 1
                  q.setString(idx, item.sourceKeyHash); idx += 1
                  q.setString(idx, "GROUP"); idx += 1
                  q.setString(idx, item.sub.table); idx += 1
                  q.setString(idx, item.sub.requestId); idx += 1
                  q.setString(idx, item.effectiveSchemaId); idx += 1
                  q.setString(idx, item.storedPayload); idx += 1
                  q.setString(idx, item.digest); idx += 1
                  q.setString(idx, item.point.json); idx += 1
                  q.setString(idx, ""); idx += 1
                }
                q.executeUpdate()
              } finally q.close()
            }
            update(c, "UPDATE pekko_capture_readers SET next_seq=?,used_bytes=used_bytes+? WHERE capture_id=?", nextSeq, addedBytes, captureId)
          }

          resolved.map { case (gid, opt) =>
            gid -> opt.map { item =>
              val seq = assigned(item.sourceKeyHash)
              PushedCaptureGroup(item.sub.requestId, item.sub.table, item.effectiveSchemaId, seq, 0L, item.preboundPayload, prebound = true)
            }
          }
        }
      }

  def cover(offset: String, references: Vector[Long] = Vector.empty): Unit = { coverSequence(offset, references); () }

  def coverSequence(offset: String, references: Vector[Long] = Vector.empty): Long = tx { c =>
    def reference(seq: Long, digest: String): JsValue = JsObject("sequence" -> JsNumber(seq), "digest" -> JsString(digest))
    val parent = rows(c, "SELECT * FROM pekko_capture_log WHERE capture_id=? AND kind='ACK' ORDER BY seq DESC LIMIT 1", captureId).headOption
    val distinctRefs = references.distinct.sorted
    val refFrames =
      if (distinctRefs.isEmpty) Map.empty[Long, String]
      else {
        val m = Map.newBuilder[Long, String]
        distinctRefs.grouped(256).foreach { chunk =>
          val placeholders = chunk.map(_ => "?").mkString(",")
          val q = c.prepareStatement(
            s"SELECT seq,kind,table_name,subscription_id,schema_id,payload,digest,point_json FROM pekko_capture_log WHERE capture_id=? AND seq IN ($placeholders)")
          q.setQueryTimeout(10)
          try {
            q.setString(1, captureId)
            chunk.zipWithIndex.foreach { case (s, i) => q.setLong(i + 2, s) }
            val rs = q.executeQuery()
            try {
              while (rs.next()) {
                val seq     = rs.getLong(1)
                val kind    = rs.getString(2)
                val tbl     = rs.getString(3)
                val sub     = rs.getString(4)
                val schema  = rs.getString(5)
                val payload = CapturePayloadCodec.decodeStoredPayload(rs.getString(6))
                val digest  = rs.getString(7)
                val point   = Option(rs.getString(8))
                require(frameDigest(kind, tbl, sub, schema, payload, point) == digest, "capture frame corrupted")
                m += (seq -> digest)
              }
            } finally rs.close()
          } finally q.close()
        }
        m.result()
      }
    val refJson = distinctRefs.map { n =>
      val digest = refFrames.getOrElse(n, throw new IllegalArgumentException("capture proof references a missing frame"))
      reference(n, digest)
    }
    val payload = MySQLCdcGroup.canonical(
      JsObject(
        "offset"     -> offsetKey(offset).parseJson,
        "parent"     -> parent.map(r => reference(r("seq").toLong, r("digest"))).getOrElse(JsNull),
        "references" -> JsArray(refJson)))
    val ack = appendRaw(c, "ack:" + payload, "ACK", MySQLCdcGroup.hash(offsetKey(offset)), "", "", payload, resume = offset)
    if (distinctRefs.nonEmpty) {
      distinctRefs.grouped(256).foreach { chunk =>
        val placeholders = chunk.map(_ => "?").mkString(",")
        val q = c.prepareStatement(
          s"UPDATE pekko_capture_fences SET covered_seq=COALESCE(covered_seq,?) WHERE capture_id=? AND seq IN ($placeholders)")
        q.setQueryTimeout(10)
        try {
          q.setLong(1, ack)
          q.setString(2, captureId)
          chunk.zipWithIndex.foreach { case (s, i) => q.setLong(i + 3, s) }
          q.executeUpdate()
        } finally q.close()
      }
    }
    update(c, "UPDATE pekko_capture_readers SET frontier=? WHERE capture_id=?", offset, captureId)
    ack
  }

  private def offsetKey(offset: String): String = {
    val f = offset.parseJson.asJsObject.fields.get("offset").getOrElse(offset.parseJson).asJsObject.fields
    MySQLCdcGroup.canonical(JsObject(f.filter { case (k, _) => Set("file", "pos", "event", "row", "gtids", "snapshot").contains(k) }))
  }

  def hasEvidence: Boolean =
    connection(c => rows(c, "SELECT seq FROM pekko_capture_log WHERE capture_id=? AND kind IN ('ACK','BARRIER','GROUP') LIMIT 1", captureId).nonEmpty)

  def verifyOffset(offset: String): Unit = { verifiedOffsetSequence(offset); () }

  def verifiedOffsetSequence(offset: String): Long = connection { c =>
    val tables = rows(
      c,
      "SELECT table_name FROM pekko_capture_subscriptions WHERE capture_id=? UNION SELECT table_name FROM pekko_capture_log WHERE capture_id=? AND kind='BARRIER'",
      captureId,
      captureId).map(_("table_name"))
    tables.foreach(routes(c, _))
    val proof = rows(
      c,
      "SELECT seq FROM pekko_capture_log WHERE capture_id=? AND kind='ACK' AND table_name=? ORDER BY seq DESC LIMIT 1",
      captureId,
      MySQLCdcGroup.hash(offsetKey(offset))).headOption
      .getOrElse(throw new IllegalArgumentException("D has no durable capture coverage"))
    verifyChain(c, proof("seq").toLong)
    proof("seq").toLong
  }

  def lastAckSequence: Long =
    connection(c => rows(c, "SELECT COALESCE(MAX(seq),0) AS n FROM pekko_capture_log WHERE capture_id=? AND kind='ACK'", captureId).head("n").toLong)

  def frontier: Option[String] = connection(c =>
    rows(c, "SELECT frontier FROM pekko_capture_readers WHERE capture_id=?", captureId).headOption.flatMap(r => Option(r("frontier"))))

  def routeDigest: String = connection { c =>
    val values = rows(
      c,
      "SELECT request_id,table_name,generation,status,schema_id,b_point,k_point,b_seq FROM pekko_capture_subscriptions WHERE capture_id=? ORDER BY request_id",
      captureId)
    MySQLCdcGroup.hash(values.map(r => r.toVector.sortBy(_._1).mkString("|", "=", "|")).mkString("[", ",", "]"))
  }

  def tableSetDigest: String = connection { c =>
    val values = rows(
      c,
      "SELECT request_id,table_name,generation FROM pekko_capture_subscriptions WHERE capture_id=? AND status<>'CANCELED' ORDER BY request_id",
      captureId)
    MySQLCdcGroup.hash(values.map(r => s"${r("request_id")}|${r("table_name")}|${r("generation")}").mkString("[", ",", "]"))
  }

  /**
   * Fail-closed per-subscription logical GC for proven-consumed GROUP frames in `pekko_capture_log`.
   *
   * Never deletes ACK, BARRIER, SCHEMA, PROFILE, or FENCE frames.
   * For each active subscription with a registered consumer (`observed_floor > 0`), deletes GROUP
   * frames belonging to that subscription strictly below `observed_floor`; for CANCELED or
   * CAPTURE_STOPPED subscriptions, reclaims all remaining historical GROUP frames.
   * Decrements `used_bytes` atomically under the reader row lock so `appendBatch` and GC never race.
   */
  def reclaimConsumedGroups(maxDeleteRows: Int = 5000): (Int, Long, Long) = {
    require(maxDeleteRows > 0 && maxDeleteRows <= 20000, "invalid GC batch size")
    tx { c =>
      val activeFloors = rows(
        c,
        "SELECT s.request_id AS sub_id, MIN(c.observed_floor) AS floor_seq " +
          "FROM pekko_capture_subscriptions s " +
          "JOIN pekko_capture_consumers_v1 c ON c.capture_id=s.capture_id AND c.subscription_id=s.request_id " +
          "WHERE s.capture_id=? AND s.status='CAPTURE_READY' GROUP BY s.request_id",
        captureId).flatMap { r =>
        val floor = r("floor_seq").toLong - 1L
        if (floor > 0L) Some(r("sub_id") -> floor) else None
      }
      val stoppedSubs = rows(
        c,
        "SELECT request_id AS sub_id FROM pekko_capture_subscriptions WHERE capture_id=? AND status IN ('CANCELED','CAPTURE_STOPPED')",
        captureId).map(_("sub_id"))

      var remainingBudget = maxDeleteRows
      val allSeqs         = Vector.newBuilder[Long]
      var totalFreedBytes = 0L

      activeFloors.foreach { case (subId, safeFloor) =>
        if (remainingBudget > 0) {
          val candidates = rows(
            c,
            "SELECT seq, OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json,'')) + 256 AS sz " +
              "FROM pekko_capture_log WHERE capture_id=? AND subscription_id=? AND kind='GROUP' AND seq<=? ORDER BY seq ASC LIMIT ?",
            captureId,
            subId,
            safeFloor,
            remainingBudget)
          candidates.foreach { r =>
            allSeqs += r("seq").toLong
            totalFreedBytes += r("sz").toLong
          }
          remainingBudget -= candidates.size
        }
      }

      stoppedSubs.foreach { subId =>
        if (remainingBudget > 0) {
          val candidates = rows(
            c,
            "SELECT seq, OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json,'')) + 256 AS sz " +
              "FROM pekko_capture_log WHERE capture_id=? AND subscription_id=? AND kind='GROUP' ORDER BY seq ASC LIMIT ?",
            captureId,
            subId,
            remainingBudget)
          candidates.foreach { r =>
            allSeqs += r("seq").toLong
            totalFreedBytes += r("sz").toLong
          }
          remainingBudget -= candidates.size
        }
      }

      val seqs = allSeqs.result()
      if (seqs.isEmpty) {
        val used = rows(c, "SELECT used_bytes FROM pekko_capture_readers WHERE capture_id=?", captureId).headOption
          .map(_("used_bytes").toLong)
          .getOrElse(0L)
        (0, 0L, used)
      } else {
        seqs.grouped(500).foreach { chunk =>
          val placeholders = chunk.map(_ => "?").mkString(",")
          val q = c.prepareStatement(
            s"DELETE FROM pekko_capture_log WHERE capture_id=? AND kind='GROUP' AND seq IN ($placeholders)")
          q.setQueryTimeout(30)
          try {
            q.setString(1, captureId)
            chunk.zipWithIndex.foreach { case (s, i) => q.setLong(i + 2, s) }
            q.executeUpdate()
          } finally q.close()
        }
        update(
          c,
          "UPDATE pekko_capture_readers SET used_bytes=GREATEST(0, used_bytes-?) WHERE capture_id=?",
          totalFreedBytes,
          captureId)
        val remainingUsed = rows(c, "SELECT used_bytes FROM pekko_capture_readers WHERE capture_id=?", captureId).head("used_bytes").toLong
        (seqs.size, totalFreedBytes, remainingUsed)
      }
    }
  }

  /**
   * V4-1: Identifies active `CAPTURE_READY` subscriptions whose unconsumed `GROUP` backlog in
   * `pekko_capture_log` exceeds `perTableMaxBytes`, preventing a single paused/slow table from
   * exhausting the shared `max-log-bytes` pool and halting healthy tables.
   */
  def overQuotaSubscriptions(perTableMaxBytes: Long): Vector[(String, String, Long)] = {
    if (perTableMaxBytes <= 0L) Vector.empty
    else
      connection { c =>
        val active = rows(
          c,
          "SELECT s.request_id, s.table_name, COALESCE(MIN(con.observed_floor), 0) AS floor_seq " +
            "FROM pekko_capture_subscriptions s " +
            "LEFT JOIN pekko_capture_consumers_v1 con ON con.capture_id=s.capture_id AND con.subscription_id=s.request_id " +
            "WHERE s.capture_id=? AND s.status='CAPTURE_READY' GROUP BY s.request_id, s.table_name",
          captureId)
        active.flatMap { r =>
          val subId    = r("request_id")
          val tbl      = r("table_name")
          val floorSeq = r("floor_seq").toLong
          val backlogBytes = rows(
            c,
            "SELECT COALESCE(SUM(OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json,'')) + 256), 0) AS bytes " +
              "FROM pekko_capture_log WHERE capture_id=? AND subscription_id=? AND kind='GROUP' AND seq>=?",
            captureId,
            subId,
            floorSeq).headOption.map(_("bytes").toLong).getOrElse(0L)
          if (backlogBytes > perTableMaxBytes) Some((subId, tbl, backlogBytes)) else None
        }
      }
  }

  /**
   * Phase 1 Architecture Optimization: ACK Chain Checkpointing + Historical ACK GC.
   *
   * Folds verified historical ACK chains into a signed `pekko_capture_ack_checkpoints_v1` anchor
   * (retaining the latest `retainRecentAcks` ACK frames plus any ACK frames pinned by `pekko_capture_fences`
   * or `B_INTENT`), and reclaims unpinned historical ACK rows below the anchor in bounded batches.
   * Cuts startup `verifyChain` from O(total historical ACKs) to O(retainRecentAcks) (<100ms).
   */
  def checkpointAndReclaimHistoricalAcks(retainRecentAcks: Int = 256, maxDeleteRows: Int = 10000): (Int, Long, Long) = {
    require(retainRecentAcks >= 32 && maxDeleteRows > 0 && maxDeleteRows <= 50000, "invalid ACK GC bounds")
    tx { c =>
      val recentAcks = rows(
        c,
        "SELECT seq, digest FROM pekko_capture_log WHERE capture_id=? AND kind='ACK' ORDER BY seq DESC LIMIT ?",
        captureId,
        retainRecentAcks)
      if (recentAcks.size < retainRecentAcks) {
        val used = rows(c, "SELECT used_bytes FROM pekko_capture_readers WHERE capture_id=?", captureId).headOption
          .map(_("used_bytes").toLong)
          .getOrElse(0L)
        (0, 0L, used)
      } else {
        val anchorRow    = recentAcks.last
        val anchorSeq    = anchorRow("seq").toLong
        val anchorDigest = anchorRow("digest")
        // Verify anchor frame integrity before promoting it to checkpoint
        val verifiedAnchor = frame(c, anchorSeq)
        require(verifiedAnchor("kind") == "ACK" && verifiedAnchor("digest") == anchorDigest, "ACK checkpoint anchor corrupted")

        update(
          c,
          "INSERT INTO pekko_capture_ack_checkpoints_v1(capture_id,checkpoint_seq,checkpoint_digest,updated_at) VALUES(?,?,?,?) " +
            "ON DUPLICATE KEY UPDATE checkpoint_seq=GREATEST(checkpoint_seq,VALUES(checkpoint_seq)), " +
            "checkpoint_digest=IF(VALUES(checkpoint_seq)>=checkpoint_seq,VALUES(checkpoint_digest),checkpoint_digest), " +
            "updated_at=VALUES(updated_at)",
          captureId,
          anchorSeq,
          anchorDigest,
          System.currentTimeMillis())

        val ckpt = rows(
          c,
          "SELECT checkpoint_seq FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id=?",
          captureId).head("checkpoint_seq").toLong

        // Collect pinned ACK sequences that must never be deleted (fence covered_seq + B_INTENT anchors)
        val pinned = scala.collection.mutable.Set[Long](ckpt)
        rows(c, "SELECT DISTINCT covered_seq FROM pekko_capture_fences WHERE capture_id=? AND covered_seq IS NOT NULL", captureId)
          .foreach(r => pinned += r("covered_seq").toLong)
        rows(c, "SELECT payload FROM pekko_capture_log WHERE capture_id=? AND kind='B_INTENT'", captureId)
          .foreach { r =>
            r("payload").parseJson.asJsObject.fields.get("ack").foreach {
              case JsNumber(v) => pinned += v.toLongExact
              case _           => ()
            }
          }

        val candidates = rows(
          c,
          "SELECT seq, OCTET_LENGTH(payload) + OCTET_LENGTH(COALESCE(resume_json,'')) + 256 AS sz " +
            "FROM pekko_capture_log WHERE capture_id=? AND kind='ACK' AND seq<? ORDER BY seq ASC LIMIT ?",
          captureId,
          ckpt,
          maxDeleteRows)
          .filterNot(r => pinned.contains(r("seq").toLong))

        if (candidates.isEmpty) {
          val used = rows(c, "SELECT used_bytes FROM pekko_capture_readers WHERE capture_id=?", captureId).headOption
            .map(_("used_bytes").toLong)
            .getOrElse(0L)
          (0, 0L, used)
        } else {
          val seqs       = candidates.map(_("seq").toLong)
          val freedBytes = candidates.map(_("sz").toLong).sum
          seqs.grouped(1000).foreach { chunk =>
            val placeholders = chunk.map(_ => "?").mkString(",")
            val q = c.prepareStatement(
              s"DELETE FROM pekko_capture_log WHERE capture_id=? AND kind='ACK' AND seq IN ($placeholders)")
            q.setQueryTimeout(30)
            try {
              q.setString(1, captureId)
              chunk.zipWithIndex.foreach { case (s, i) => q.setLong(i + 2, s) }
              q.executeUpdate()
            } finally q.close()
          }
          update(
            c,
            "UPDATE pekko_capture_readers SET used_bytes=GREATEST(0, used_bytes-?) WHERE capture_id=?",
            freedBytes,
            captureId)
          val remainingUsed = rows(c, "SELECT used_bytes FROM pekko_capture_readers WHERE capture_id=?", captureId).head("used_bytes").toLong
          (seqs.size, freedBytes, remainingUsed)
        }
      }
    }
  }

  def nextCaptureEpoch(): Long = tx { c =>
    val current = rows(c, "SELECT next_epoch FROM pekko_capture_epochs_v1 WHERE capture_id=? FOR UPDATE", captureId).head("next_epoch").toLong
    val next    = Math.addExact(current, 1L)
    update(c, "UPDATE pekko_capture_epochs_v1 SET next_epoch=? WHERE capture_id=?", next, captureId)
    next
  }

  /** Conservative proof: only the same completed, covered D may replay a newly anchored intent. */
  def recoverablePendingAt(offset: String): Vector[String] = {
    val ack = verifiedOffsetSequence(offset)
    val canonical = offsetKey(offset)
    connection { c =>
      if (rows(c, "SELECT 1 FROM pekko_capture_fences WHERE capture_id=? AND seq IS NULL LIMIT 1", captureId).nonEmpty) Vector.empty
      else {
        val pending =
          rows(c, "SELECT * FROM pekko_capture_subscriptions WHERE capture_id=? AND status='B_PENDING' ORDER BY request_id", captureId).map(
            checked(c, _))
        val valid = pending.forall { s =>
          val record = rows(
            c,
            "SELECT seq FROM pekko_capture_log WHERE capture_id=? AND source_key=?",
            captureId,
            MySQLCdcGroup.hash("B_INTENT:" + s.requestId)).headOption
          record.exists { r =>
            val f        = frame(c, r("seq").toLong)
            val p                         = f("payload").parseJson.asJsObject.fields
            val anchored = p("ack").asInstanceOf[JsNumber].value.toLongExact
            val a = frame(c, anchored)
            r("seq").toLong > anchored && a("kind") == "ACK" && a("table_name") == MySQLCdcGroup.hash(canonical) && ackAncestor(c, ack, anchored) &&
            rows(
              c,
              "SELECT 1 FROM pekko_capture_log WHERE capture_id=? AND source_key=?",
              captureId,
              MySQLCdcGroup.hash("B:" + s.requestId)).isEmpty &&
            f("kind") == "B_INTENT" && f("table_name") == s.table && f("subscription_id") == s.requestId && f("schema_id") == s.schemaId &&
            p.get("version").contains(JsNumber(1)) && p.get("requestId").contains(JsString(s.requestId)) &&
            p.get("generation").contains(JsString(s.generation)) && p.get("offset").contains(canonical.parseJson) &&
            p.get("digest").contains(JsString(a("digest")))
          }
        }
        if (valid) pending.map(_.requestId) else Vector.empty
      }
    }
  }

  /** verifiedOffsetSequence already checked the full chain and referenced digests. */
  private def ackAncestor(c: Connection, latest: Long, ancestor: Long): Boolean = {
    val ckptOpt = scala.util
      .Try(
        rows(
          c,
          "SELECT checkpoint_seq, checkpoint_digest FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id=?",
          captureId).headOption.map(r => r("checkpoint_seq").toLong -> r("checkpoint_digest")))
      .getOrElse(None)
    var next = Option(latest)
    while (next.nonEmpty && next.get >= ancestor) {
      val cur = next.get
      if (cur == ancestor) return true
      if (ckptOpt.exists { case (ckptSeq, ckptDigest) =>
          cur == ckptSeq && frame(c, cur)("digest") == ckptDigest && ancestor < ckptSeq
        }) {
        val anc = frame(c, ancestor)
        return anc("kind") == "ACK"
      }
      val fields = frame(c, cur)("payload").parseJson.asJsObject.fields
      next = fields("parent") match {
        case JsNull => None
        case value  => Some(value.asJsObject.fields("sequence").asInstanceOf[JsNumber].value.toLongExact)
      }
    }
    false
  }

  def recoveryInventory: (Boolean, Boolean, Boolean, Boolean) = connection { c =>
    def any(sql: String) = rows(c, sql, captureId).nonEmpty
    val head             = rows(c, "SELECT next_seq,used_bytes,frontier FROM pekko_capture_readers WHERE capture_id=?", captureId).head
    val frames = rows(
      c,
      "SELECT COUNT(*) AS n,COUNT(DISTINCT seq) AS distinct_n,COALESCE(MAX(seq),0) AS maximum FROM pekko_capture_log WHERE capture_id=?",
      captureId).head
    val frameCount = frames("n").toLong
    val maxSeq     = frames("maximum").toLong
    val nextSeq    = head("next_seq").toLong
    if (frames("distinct_n") != frames("n") || (frameCount > 0L && nextSeq != maxSeq + 1L) || (frameCount == 0L && nextSeq < 1L))
      throw new CaptureAdmissionException("CAPTURE_LOG_HEAD_INCONSISTENT")
    val priorHead = head("next_seq").toLong > 1 || head("used_bytes").toLong > 0 || head("frontier") != null
    val domain = priorHead || any("SELECT 1 FROM pekko_capture_log WHERE capture_id=? LIMIT 1") ||
      any("SELECT 1 FROM pekko_capture_subscriptions WHERE capture_id=? LIMIT 1") || any(
        "SELECT 1 FROM pekko_capture_fences WHERE capture_id=? LIMIT 1") ||
      any("SELECT 1 FROM pekko_capture_schemas WHERE capture_id=? LIMIT 1")
    val evidence = head("frontier") != null || any("SELECT 1 FROM pekko_capture_log WHERE capture_id=? AND kind IN ('ACK','BARRIER','GROUP') LIMIT 1")
    val bound = any("SELECT 1 FROM pekko_capture_subscriptions WHERE capture_id=? AND b_point IS NOT NULL LIMIT 1") ||
      any("SELECT 1 FROM pekko_capture_log WHERE capture_id=? AND kind IN ('BARRIER','GROUP') LIMIT 1")
    val pending = any("SELECT 1 FROM pekko_capture_subscriptions WHERE capture_id=? AND status='B_PENDING' LIMIT 1") ||
      any("SELECT 1 FROM pekko_capture_fences WHERE capture_id=? AND seq IS NULL LIMIT 1")
    (domain, evidence, bound, pending)
  }

  /** Keyset page of immutable control rows required by retained boundaries. No new source writes. */
  def requiredControls(after: String, limit: Int): Vector[(String, String, String, String, String)] = connection { c =>
    require(limit > 0 && limit <= 128)
    val sql = """SELECT * FROM (
      SELECT CONCAT('B:',request_id) AS cursor_key,request_id AS identity_key,'SUBSCRIBE' AS action,table_name,generation
        FROM pekko_capture_subscriptions WHERE capture_id=? AND b_point IS NOT NULL
      UNION ALL SELECT CONCAT('K:',request_id),request_id,'STOP',table_name,generation
        FROM pekko_capture_subscriptions WHERE capture_id=? AND k_point IS NOT NULL
      UNION ALL SELECT CONCAT('F:',f.fence_id),f.fence_id,f.action,s.table_name,s.generation
        FROM pekko_capture_fences f JOIN pekko_capture_subscriptions s ON f.capture_id=s.capture_id AND f.subscription_id=s.request_id
        WHERE f.capture_id=? AND f.seq IS NOT NULL
      ) controls WHERE cursor_key>? ORDER BY cursor_key LIMIT ?"""
    rows(c, sql, captureId, captureId, captureId, after, limit).map { r =>
      val action = r("action")
      val operation =
        if (action == "SUBSCRIBE" || action == "STOP") markerId(r("identity_key"), action == "STOP") else fenceOperation(r("identity_key"))
      (r("cursor_key"), operation, action, r("table_name"), r("generation"))
    }
  }

  private def verifyChain(c: Connection, head: Long): Unit = {
    val ckptOpt = scala.util
      .Try(
        rows(
          c,
          "SELECT checkpoint_seq, checkpoint_digest FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id=?",
          captureId).headOption.map(r => r("checkpoint_seq").toLong -> r("checkpoint_digest")))
      .getOrElse(None)
    var next = Option(head)
    while (next.nonEmpty) {
      val seq     = next.get
      val current = frame(c, seq)
      require(current("kind") == "ACK", "invalid capture proof chain")
      // Stop immediately once we reach a verified ACK checkpoint anchor (O(1) bounded startup!).
      if (ckptOpt.exists { case (ckptSeq, ckptDigest) => seq == ckptSeq && current("digest") == ckptDigest }) {
        return
      }
      val p = current("payload").parseJson.asJsObject.fields
      def checkRef(v: JsValue): Unit = {
        val f = v.asJsObject.fields
        val n = f("sequence").asInstanceOf[JsNumber].value.toLongExact
        require(n < seq, "capture proof cycle")
        // Referenced GROUP frames below consumer observed_floor may have been legally reclaimed by GC;
        // if still present in L, strictly verify their cryptographic digest.
        rows(c, "SELECT kind,table_name,subscription_id,schema_id,payload,digest,point_json FROM pekko_capture_log WHERE capture_id=? AND seq=?", captureId, n).headOption
          .foreach { r =>
            val decoded = CapturePayloadCodec.decodeStoredPayload(r("payload"))
            require(
              frameDigest(r("kind"), r("table_name"), r("subscription_id"), r("schema_id"), decoded, Option(r("point_json"))) == r("digest"),
              "capture frame corrupted")
            require(r("digest") == f("digest").asInstanceOf[JsString].value, "capture proof digest conflict")
          }
      }
      def checkParent(v: JsValue): Long = {
        val f = v.asJsObject.fields
        val n = f("sequence").asInstanceOf[JsNumber].value.toLongExact
        require(n < seq, "capture proof cycle")
        require(frame(c, n)("digest") == f("digest").asInstanceOf[JsString].value, "capture proof digest conflict")
        n
      }
      p("references").asInstanceOf[JsArray].elements.foreach(checkRef)
      next = if (p("parent") == JsNull) None else Some(checkParent(p("parent")))
    }
  }

  def read(id: String, after: Long, limit: Int): Vector[CaptureLogEntry] = readInternal(id, after, limit, None)

  private[magic] def readForConsumer(id: String, after: Long, limit: Int, consumer: String): Vector[CaptureLogEntry] =
    readInternal(id, after, limit, Some(consumer))

  private def readInternal(id: String, after: Long, limit: Int, consumer: Option[String]): Vector[CaptureLogEntry] = {
    require(limit > 0 && limit <= 1000)
    connection { c =>
      c.setAutoCommit(false)
      try {
        val head = rows(c, "SELECT lineage FROM pekko_capture_readers WHERE capture_id=? FOR SHARE", captureId).head
        require(head("lineage") == lineage, "capture source lineage conflict")
        val state = rows(c, "SELECT discovery_status,barrier_status FROM pekko_capture_gc_state_v1 WHERE capture_id=?", captureId).head
        require(Set("UNKNOWN", "COMPLETE")(state("discovery_status")) && state("barrier_status") == "OPEN", "capture read fenced")
        require(state("discovery_status") != "COMPLETE" || consumer.nonEmpty, "capture consumer registration required")
        consumer.foreach { key =>
          val registered =
            rows(c, "SELECT subscription_id,audit_floor FROM pekko_capture_consumers_v1 WHERE capture_id=? AND consumer_id=?", captureId, key)
          require(
            registered.size == 1 && registered.head("subscription_id") == id && after >= registered.head("audit_floor").toLong,
            "capture consumer missing or below retained floor")
        }
        require(find(c, id).exists(_.b.nonEmpty), "subscription not capture-ready")
        val sql =
          "SELECT * FROM pekko_capture_log WHERE capture_id=? AND subscription_id=? AND kind='GROUP' AND seq>? ORDER BY seq LIMIT ?"
        rows(c, sql, captureId, id, after, limit).map { r =>
          val decoded = CapturePayloadCodec.decodeStoredPayload(r("payload"))
          require(
            frameDigest(
              r("kind"),
              r("table_name"),
              r("subscription_id"),
              r("schema_id"),
              decoded,
              Option(r("point_json"))) == r("digest"),
            "capture frame corrupted")
          CaptureLogEntry(r("seq").toLong, id, r("schema_id"), MySQLCdcGroup.parse(decoded, protocol))
        }
      } finally c.rollback()
    }
  }

  def fenceOperation(id: String): String = MySQLCdcGroup.hash(captureId + "|bootstrap|" + id)

  def registerFence(id: String, subscriptionId: String, action: String, context: String): CaptureFence = tx { c =>
    require(id.matches("[A-Za-z0-9_-]{1,128}") && Set("LOW", "HIGH", "F").contains(action), "invalid bootstrap fence")
    val sub = find(c, subscriptionId).getOrElse(throw new IllegalArgumentException("unknown fence subscription"))
    require(sub.status == "CAPTURE_READY", "fence requires active capture")
    val payload = MySQLCdcGroup.canonical(context.parseJson)
    val old     = fenceOn(c, id)
    old match {
      case Some(f) => require(f.subscriptionId == subscriptionId && f.action == action && f.context == payload, "bootstrap fence intent conflict")
      f
      case None =>
        update(
          c,
          "INSERT INTO pekko_capture_fences(capture_id,fence_id,operation_id,subscription_id,action,context_json) VALUES(?,?,?,?,?,?)",
          captureId,
          id,
          fenceOperation(id),
          subscriptionId,
          action,
          payload)
        fenceOn(c, id).get
    }
  }

  private def fenceOn(c: Connection, id: String): Option[CaptureFence] =
    rows(c, "SELECT * FROM pekko_capture_fences WHERE capture_id=? AND fence_id=?", captureId, id).headOption.map { r =>
      val seq = Option(r("seq")).map(_.toLong)
      val point = Option(r("point_json")).map(CapturePoint.parse)
      require(seq.isDefined == point.isDefined, "incomplete bootstrap fence")
      seq.foreach { n =>
        val f = frame(c, n)
        val expected =
          MySQLCdcGroup.canonical(JsObject("id" -> JsString(id), "action" -> JsString(r("action")), "context" -> r("context_json").parseJson))
        require(
          f("kind") == "FENCE" && f("subscription_id") == r("subscription_id") && f("payload") == expected && f("point_json") == r("point_json"),
          "bootstrap fence binding conflict")
      }
      val covered = Option(r("covered_seq"))
        .map { a =>
          // Verify the covering ACK frame digest and its cryptographic reference to this fence in O(1),
          // instead of walking the entire historical ACK chain back to seq=1 on every fence poll.
          val ack  = frame(c, a.toLong)
          require(ack("kind") == "ACK", "bootstrap coverage is not an ACK proof")
          val refs = ack("payload").parseJson.asJsObject.fields("references").asInstanceOf[JsArray].elements
          require(
            seq.exists(n =>
              refs.exists(v => v.asJsObject.fields("sequence") == JsNumber(n) && v.asJsObject.fields("digest") == JsString(frame(c, n)("digest")))),
            "bootstrap coverage reference missing")
          true
        }
        .getOrElse(false)
      val obsolete = point.exists(p => find(c, r("subscription_id")).flatMap(_.k).exists(p.after))
      CaptureFence(id, r("subscription_id"), r("action"), r("context_json"), point, seq, covered && !obsolete, obsolete)
    }

  def fence(id: String): Option[CaptureFence] = connection(fenceOn(_, id))

  def fenceIntent(operation: String, table: String, generation: String): Option[(CaptureFence, CaptureSubscription)] = connection { c =>
    rows(c, "SELECT fence_id FROM pekko_capture_fences WHERE capture_id=? AND operation_id=?", captureId, operation).headOption
      .flatMap(r => fenceOn(c, r("fence_id")))
      .map { f =>
        val sub = find(c, f.subscriptionId).get
        require(sub.table == table && sub.generation == generation, "bootstrap marker identity conflict")
        f -> sub
      }
  }

  def bindFence(id: String, point: CapturePoint, resume: String): Long = tx { c =>
    val f   = fenceOn(c, id).getOrElse(throw new IllegalArgumentException("unknown bootstrap fence"))
    val sub = find(c, f.subscriptionId).get
    f.sequence match {
      case Some(n) => require(f.point.contains(point), "bootstrap fence moved")
      n
      case None =>
        require(sub.b.exists(point.after), "bootstrap fence precedes capture interval")
        val payload = MySQLCdcGroup.canonical(JsObject("id" -> JsString(id), "action" -> JsString(f.action), "context" -> f.context.parseJson))
        val n       = appendRaw(c, "fence:" + id, "FENCE", sub.table, sub.requestId, sub.schemaId, payload, Some(point), resume)
        update(c, "UPDATE pekko_capture_fences SET point_json=?,seq=? WHERE capture_id=? AND fence_id=?", point.json, n, captureId, id)
        n
    }
  }

  def readThrough(id: String, after: Long, fenceId: String, limit: Int): Vector[CaptureLogEntry] = {
    readThroughInternal(id, after, fenceId, limit, None)
  }

  private[magic] def readThroughForConsumer(id: String, after: Long, fenceId: String, limit: Int, consumer: String): Vector[CaptureLogEntry] = {
    readThroughInternal(id, after, fenceId, limit, Some(consumer))
  }

  private def readThroughInternal(id: String, after: Long, fenceId: String, limit: Int, consumer: Option[String]): Vector[CaptureLogEntry] = {
    val f = fence(fenceId).getOrElse(throw new IllegalArgumentException("unknown read fence"))
    require(f.subscriptionId == id && f.covered, "bootstrap fence not covered")
    readInternal(id, after, limit, consumer).takeWhile(_.sequence < f.sequence.get).map { entry =>
      require(!CapturePoint.from(entry.group.members.head._2).after(f.point.get), "L order exceeds bootstrap fence")
      entry
    }
  }

  def evidence: JsObject = connection { c =>
    def json(sql: String): JsArray =
      JsArray(rows(c, sql, captureId).map(r => JsObject(r.map { case (k, v) => k -> Option(v).fold[JsValue](JsNull)(JsString(_)) })))
    val log = JsArray(
      rows(c, "SELECT * FROM pekko_capture_log WHERE capture_id=? ORDER BY seq", captureId)
        .map { raw =>
          val r = raw.updated("payload", CapturePayloadCodec.decodeStoredPayload(raw("payload")))
          JsObject(r.map { case (k, v) => k -> Option(v).fold[JsValue](JsNull)(JsString(_)) })
        })
    JsObject(
      "reader"        -> json("SELECT * FROM pekko_capture_readers WHERE capture_id=?"),
      "subscriptions" -> json("SELECT * FROM pekko_capture_subscriptions WHERE capture_id=?"),
      "schemas"       -> json("SELECT * FROM pekko_capture_schemas WHERE capture_id=?"),
      "fences"        -> json("SELECT * FROM pekko_capture_fences WHERE capture_id=?"),
      "log"           -> log)
  }
}
