package cn.xuyinyin.magic.connectors.mysql.source.capture

import cn.xuyinyin.magic.cdc.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.recovery.{CdcExecutionException, ExecutionFailure}
import spray.json._

import java.sql.Connection

/**
 * Manages optional capture archive tables, logical-log SQL selection,
 * and offline Merkle range sealing/verification for MySQLCaptureStore.
 */
private[capture] final class CaptureArchiveStore(
    captureId: String,
    lineage: String,
    maxBytes: Long,
    connection: (Connection => Any) => Any,
    tx: (Connection => Any) => Any,
    rows: (Connection, String, Seq[Any]) => Vector[Map[String, String]],
    update: (Connection, String, Seq[Any]) => Int,
    checkedFrame: Map[String, String] => Map[String, String],
    frame: (Connection, Long) => Map[String, String]) {

  private val archiveAvailability = new java.util.IdentityHashMap[Connection, java.lang.Boolean]()
  private val gcAvailability      = new java.util.IdentityHashMap[Connection, java.lang.Boolean]()

  private val archiveCopies = CaptureArchiveV1.fields.map(k => s",a.$k AS copy_$k").mkString

  val frameSelect: String =
    """SELECT l.*,m.from_seq AS archive_from_seq,a.from_seq AS archive_frame_from_seq,m.to_seq AS archive_to_seq,m.lineage AS archive_lineage,
    m.frame_count AS archive_count,m.root AS archive_root,m.leaves_json AS archive_leaves
    """ + archiveCopies + """ FROM pekko_capture_log l LEFT JOIN pekko_capture_archive_ranges_v1 m ON m.capture_id=l.capture_id
    AND m.from_seq=(SELECT MAX(mx.from_seq) FROM pekko_capture_archive_ranges_v1 mx WHERE mx.capture_id=l.capture_id AND mx.from_seq<=l.seq)
    AND m.to_seq>=l.seq LEFT JOIN pekko_capture_archive_frames_v1 a ON a.capture_id=l.capture_id AND a.seq=l.seq"""

  def clearConnection(c: Connection): Unit = {
    archiveAvailability.synchronized(archiveAvailability.remove(c))
    gcAvailability.synchronized(gcAvailability.remove(c))
  }

  def clearArchiveCache(c: Connection): Unit = {
    archiveAvailability.synchronized(archiveAvailability.remove(c))
  }

  /** No archive tables or per-read joins are required for captures that never opted in. */
  def archiveEnabled(c: Connection): Boolean = {
    val cached = archiveAvailability.synchronized(Option(archiveAvailability.get(c)))
    cached match {
      case Some(value) => value.booleanValue()
      case None =>
        val found = rows(
          c,
          """SELECT COUNT(*) AS n FROM information_schema.tables WHERE table_schema=DATABASE() AND engine='InnoDB'
          AND table_name IN ('pekko_capture_archive_ranges_v1','pekko_capture_archive_frames_v1','pekko_capture_archive_budget_v1')""",
          Nil)
          .head("n")
          .toInt
        require(found == 0 || found == 3, "capture archive schema incomplete")
        val enabled =
          if (found == 0) false
          else {
            val budget = rows(c, "SELECT used_bytes FROM pekko_capture_archive_budget_v1 WHERE capture_id=?", Seq(captureId)).headOption
            if (budget.isEmpty) {
              require(
                rows(c, "SELECT from_seq FROM pekko_capture_archive_ranges_v1 WHERE capture_id=? LIMIT 1", Seq(captureId)).isEmpty &&
                  rows(c, "SELECT seq FROM pekko_capture_archive_frames_v1 WHERE capture_id=? LIMIT 1", Seq(captureId)).isEmpty,
                "archive budget missing behind retained evidence")
              false
            } else {
              val sum = rows(c, "SELECT COALESCE(SUM(stored_bytes),0) AS total FROM pekko_capture_archive_ranges_v1 WHERE capture_id=?", Seq(captureId))
                .head("total")
                .toLong
              require(budget.get("used_bytes").toLong >= 0 && budget.get("used_bytes").toLong == sum, "capture archive budget conflict")
              true
            }
          }
        // This cache lasts only for the current connection/operation, not for the Store instance.
        archiveAvailability.synchronized(archiveAvailability.put(c, java.lang.Boolean.valueOf(enabled)))
        enabled
    }
  }

  def logicalLog(c: Connection): String = {
    val enabled = gcAvailability.synchronized {
      Option(gcAvailability.get(c)).map(_.booleanValue()).getOrElse {
        val found =
          rows(c, "SELECT COUNT(*) AS n FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pekko_capture_gc_frames_v1'", Nil)
            .head("n") == "1"
        gcAvailability.put(c, java.lang.Boolean.valueOf(found)); found
      }
    }
    if (!enabled) "pekko_capture_log"
    else {
      val fields = CaptureArchiveV1.fields.mkString(",")
      s"(SELECT $fields,NULL AS gc_proof FROM pekko_capture_log UNION ALL SELECT $fields,proof_id AS gc_proof FROM pekko_capture_gc_frames_v1)"
    }
  }

  def archiveSelect(c: Connection): String = frameSelect.replace("FROM pekko_capture_log l", s"FROM ${logicalLog(c)} l")

  /** Explicit offline archive; the owner lock prevents a running Reader racing opt-in. */
  def sealArchiveRange(from: Long, to: Long): String = connection { c =>
    val lockName = "pekko_capture_" + captureId
    require(rows(c, "SELECT GET_LOCK(?,0) AS acquired", Seq(lockName)).headOption.exists(_("acquired") == "1"), "capture archive requires inactive Reader")
    var primary: Throwable = null
    try {
      createArchiveTables(c)
      c.setAutoCommit(false)
      require(
        rows(c, "SELECT lineage FROM pekko_capture_readers WHERE capture_id=? FOR UPDATE", Seq(captureId)).head("lineage") == lineage,
        "capture source lineage conflict")
      val result = sealArchiveOn(c, from, to)
      try c.commit()
      catch { case e: Throwable => throw new CdcExecutionException(ExecutionFailure(ExecutionFailure.CommitUnknown, "capture-archive-commit"), e) }
      result
    } catch {
      case e: Throwable =>
        primary = e
        try c.rollback()
        catch { case r: Throwable => e.addSuppressed(r) }; throw e
    } finally
      try {
        require(
          rows(c, "SELECT RELEASE_LOCK(?) AS released", Seq(lockName)).headOption.exists(_("released") == "1"),
          "capture archive owner release unknown")
      } catch { case release: Throwable => if (primary != null) primary.addSuppressed(release) else throw release }
  }.asInstanceOf[String]

  def verifyArchiveRange(from: Long, to: Long): String = tx(c => verifyArchiveOn(c, from, to)).asInstanceOf[String]

  private def createArchiveTables(c: Connection): Unit = {
    Vector(
      "CREATE TABLE IF NOT EXISTS pekko_capture_archive_ranges_v1(capture_id VARCHAR(64) NOT NULL,from_seq BIGINT NOT NULL,to_seq BIGINT NOT NULL,lineage VARCHAR(255) NOT NULL,frame_count INT NOT NULL,stored_bytes BIGINT NOT NULL,root CHAR(64) NOT NULL,leaves_json LONGTEXT NOT NULL,PRIMARY KEY(capture_id,from_seq))",
      "CREATE TABLE IF NOT EXISTS pekko_capture_archive_frames_v1(capture_id VARCHAR(64) NOT NULL,seq BIGINT NOT NULL,source_key CHAR(64) NOT NULL,kind VARCHAR(16) NOT NULL,table_name VARCHAR(128) NOT NULL,subscription_id VARCHAR(128) NOT NULL,schema_id CHAR(64) NOT NULL,payload LONGTEXT NOT NULL,digest CHAR(64) NOT NULL,point_json TEXT NULL,resume_json LONGTEXT NULL,from_seq BIGINT NOT NULL,PRIMARY KEY(capture_id,seq),UNIQUE KEY archived_occurrence(capture_id,source_key))",
      "CREATE TABLE IF NOT EXISTS pekko_capture_archive_budget_v1(capture_id VARCHAR(64) PRIMARY KEY,used_bytes BIGINT NOT NULL)"
    ).foreach(sql => update(c, sql + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin", Nil))
    require(
      rows(
        c,
        """SELECT COUNT(*) AS n FROM information_schema.tables WHERE table_schema=DATABASE() AND engine='InnoDB'
      AND table_name IN ('pekko_capture_archive_ranges_v1','pekko_capture_archive_frames_v1','pekko_capture_archive_budget_v1')""",
        Nil).head("n") == "3",
      "capture archive requires InnoDB")
    if (rows(c, "SELECT used_bytes FROM pekko_capture_archive_budget_v1 WHERE capture_id=?", Seq(captureId)).isEmpty) {
      require(
        rows(c, "SELECT from_seq FROM pekko_capture_archive_ranges_v1 WHERE capture_id=? LIMIT 1", Seq(captureId)).isEmpty &&
          rows(c, "SELECT seq FROM pekko_capture_archive_frames_v1 WHERE capture_id=? LIMIT 1", Seq(captureId)).isEmpty,
        "archive budget missing behind retained evidence")
      update(c, "INSERT IGNORE INTO pekko_capture_archive_budget_v1 VALUES(?,0)", Seq(captureId))
    }
    archiveAvailability.synchronized(archiveAvailability.remove(c))
    require(archiveEnabled(c), "capture archive not initialized")
  }

  private def sealArchiveOn(c: Connection, from: Long, to: Long): String = {
    require(from > 0 && to >= from && to - from < 128, "invalid capture archive range")
    val overlaps = rows(
      c,
      "SELECT from_seq,to_seq FROM pekko_capture_archive_ranges_v1 WHERE capture_id=? AND from_seq<=? AND to_seq>=? LIMIT 2",
      Seq(captureId, to, from))
    if (overlaps.nonEmpty) {
      require(
        overlaps.size == 1 && overlaps.head("from_seq").toLong == from && overlaps.head("to_seq").toLong == to,
        "capture archive range overlaps existing range")
      verifyArchiveOn(c, from, to)
    } else {
      val size = rows(
        c,
        """SELECT COUNT(*) AS n,COALESCE(SUM(OCTET_LENGTH(payload)+COALESCE(OCTET_LENGTH(resume_json),0)+
        COALESCE(OCTET_LENGTH(point_json),0)+1024),0) AS bytes FROM pekko_capture_log WHERE capture_id=? AND seq>=? AND seq<=?""",
        Seq(captureId, from, to)).head
      require(size("n").toLong == to - from + 1 && size("bytes").toLong <= 1048576, "capture archive range missing or exceeds byte budget")
      val head = rows(c, "SELECT used_bytes FROM pekko_capture_readers WHERE capture_id=?", Seq(captureId)).head("used_bytes").toLong
      val archivedBytes =
        rows(c, "SELECT used_bytes FROM pekko_capture_archive_budget_v1 WHERE capture_id=? FOR UPDATE", Seq(captureId)).head("used_bytes").toLong
      require(BigInt(head) + BigInt(archivedBytes) + BigInt(size("bytes")) <= BigInt(maxBytes), "capture archive capacity exhausted")
      val selected = rows(c, frameSelect + " WHERE l.capture_id=? AND l.seq>=? AND l.seq<=? ORDER BY l.seq", Seq(captureId, from, to)).map(checkedFrame)
      require(
        selected.size == to - from + 1 && selected.zipWithIndex.forall { case (r, i) => r("seq").toLong == from + i },
        "capture archive range is not contiguous")
      val leaves   = selected.map(r => CaptureArchiveV1.leaf(lineage, from, to, r))
      val root     = CaptureArchiveV1.root(captureId, lineage, from, to, leaves)
      val leafJson = MySQLCdcGroup.canonical(JsArray(leaves.map(JsString(_))))
      update(
        c,
        "INSERT INTO pekko_capture_archive_ranges_v1 VALUES(?,?,?,?,?,?,?,?)",
        Seq(captureId, from, to, lineage, selected.size, size("bytes").toLong, root, leafJson))
      selected.foreach { r =>
        update(
          c,
          "INSERT INTO pekko_capture_archive_frames_v1 VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
          Seq(
            captureId,
            r("seq").toLong,
            r("source_key"),
            r("kind"),
            r("table_name"),
            r("subscription_id"),
            r("schema_id"),
            r("payload"),
            r("digest"),
            r("point_json"),
            r("resume_json"),
            from))
      }
      update(c, "UPDATE pekko_capture_archive_budget_v1 SET used_bytes=used_bytes+? WHERE capture_id=?", Seq(size("bytes").toLong, captureId))
      verifyArchiveOn(c, from, to)
    }
  }

  private def verifyArchiveOn(c: Connection, from: Long, to: Long): String = {
    require(from > 0 && to >= from && to - from < 128, "invalid capture archive range")
    val m = rows(c, "SELECT * FROM pekko_capture_archive_ranges_v1 WHERE capture_id=? AND from_seq=? AND to_seq=?", Seq(captureId, from, to)).headOption
      .getOrElse(throw new IllegalArgumentException("capture archive range missing"))
    require(m("lineage") == lineage && m("frame_count").toLong == to - from + 1, "capture archive lineage or count conflict")
    val leaves = m("leaves_json").parseJson.asInstanceOf[JsArray].elements.map(_.asInstanceOf[JsString].value).toVector
    require(leaves.size == to - from + 1 && CaptureArchiveV1.root(captureId, lineage, from, to, leaves) == m("root"), "capture archive root conflict")
    val archived = rows(c, "SELECT * FROM pekko_capture_archive_frames_v1 WHERE capture_id=? AND from_seq=? ORDER BY seq", Seq(captureId, from))
    require(
      archived.size == leaves.size && archived.zipWithIndex.forall { case (r, i) =>
        r("seq").toLong == from + i && CaptureArchiveV1.leaf(lineage, from, to, r) == leaves(i)
      },
      "capture archive frame conflict")
    archived.foreach(r => frame(c, r("seq").toLong))
    m("root")
  }
}
