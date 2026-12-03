package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.bootstrap.BootstrapJdbc
import cn.xuyinyin.magic.cdc.platform.{CdcSavepointTaskPage, TableCheckpointRef}

import java.security.MessageDigest

/** Read-only keyset paging and streaming digest queries used by Runtime Savepoint creation. */
private[cdc] final class CdcTaskSavepointQueries(jdbc: BootstrapJdbc) {
  import jdbc._

  private def savepointRef(r: Map[String, String]): TableCheckpointRef = {
    val journal = Option(r("journal_revision")).filter(_.nonEmpty).map(MySQLCdcGroup.hash)
    val target  = Option(r("initialization_evidence")).filter(_.nonEmpty).map(MySQLCdcGroup.hash)
    // The task index carries a definition fingerprint, not the captured schema
    // fingerprint. Keep the latter absent until the capture registry is joined.
    val schema = None
    val raw = Vector(
      r("task_id"),
      r("generation"),
      r("phase"),
      r("control_revision"),
      r("journal_revision"),
      Option(r("continuation_json")).getOrElse(""),
      target.getOrElse(""),
      schema.getOrElse(""),
      r("desired_state")).mkString("|")
    val digest = MySQLCdcGroup.hash(raw)
    TableCheckpointRef(
      r("task_id"),
      r("generation"),
      r("phase"),
      digest,
      journal,
      target,
      schema,
      digest,
      if (r("phase") == "CANCELED") "TOMBSTONE" else "ACTIVE")
  }

  /** Keyset page for Savepoint creation. This never creates Actors or JDBC work resources. */
  def taskPage(captureId: String, after: Option[(String, String)], limit: Int): CdcSavepointTaskPage = {
    require(limit > 0 && limit <= 1024)
    connection { c =>
      val sql =
        "SELECT task_id,generation,phase,control_revision,journal_revision,continuation_json,initialization_evidence,definition_hash,desired_state FROM pekko_cdc_tasks_v1 WHERE capture_id=? " +
          after.map(_ => "AND (task_id>? OR (task_id=? AND generation>?)) ").getOrElse("") + "ORDER BY task_id,generation LIMIT ?"
      val args = Vector[Any](captureId) ++ after.map(x => Vector[Any](x._1, x._1, x._2)).getOrElse(Vector.empty[Any]) :+ limit
      val rows = statement(c, sql, args) { q =>
        val rs = q.executeQuery()
        try {
          val meta = rs.getMetaData
          val out = Vector.newBuilder[Map[String, String]]
          while (rs.next())
            out += (1 to meta.getColumnCount).map(i => meta.getColumnLabel(i).toLowerCase(java.util.Locale.ROOT) -> rs.getString(i)).toMap
          out.result()
        } finally rs.close()
      }
      val refs = rows.map(savepointRef)
      CdcSavepointTaskPage(refs, refs.lastOption.map(x => x.taskId -> x.generation).filter(_ => refs.size == limit))
    }
  }

  def taskCount(captureId: String): Int =
    connection(c => query(c, "SELECT COUNT(*) AS n FROM pekko_cdc_tasks_v1 WHERE capture_id=?", captureId).head("n").toInt)

  /** Streaming digest over the stable task key order; it does not materialize the task set. */
  def tableSetDigest(captureId: String): String = connection { c =>
    val q = c.prepareStatement(
      "SELECT task_id,generation,phase,control_revision,journal_revision,continuation_json,initialization_evidence,definition_hash,desired_state FROM pekko_cdc_tasks_v1 WHERE capture_id=? ORDER BY task_id,generation")
    q.setString(1, captureId)
    val rs = q.executeQuery()
    val md = MessageDigest.getInstance("SHA-256")
    md.update('['.toByte)
    var first = true
    try
      while (rs.next()) {
        val row = (1 to rs.getMetaData.getColumnCount).map(i => rs.getString(i)).toVector
        val ref = savepointRef(
          (Vector(
            "task_id",
            "generation",
            "phase",
            "control_revision",
            "journal_revision",
            "continuation_json",
            "initialization_evidence",
            "definition_hash",
            "desired_state") zip row).toMap)
        if (!first) md.update(','.toByte) else first = false
        md.update(ref.canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      }
    finally { rs.close(); q.close() }
    md.update(']'.toByte)
    md.digest().map(b => f"${b & 0xFF}%02x").mkString
  }
}
