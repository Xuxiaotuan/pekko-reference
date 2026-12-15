package cn.xuyinyin.magic.cdc.control

import cn.xuyinyin.magic.cdc.config._
import cn.xuyinyin.magic.cdc.jdbc.BootstrapJdbc
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup

import java.sql.{Connection, SQLException}
import java.util.UUID

/**
 * Durable batch-onboarding job queue (`pekko_cdc_task_batches_v1` and `pekko_cdc_task_batch_items_v1`).
 *
 * Design invariants:
 *   - **Deterministic idempotency**: `job_id` is a SHA-256 fingerprint of `(captureId, generation, normalized definition)`,
 *     so repeated HTTP batch registration calls return the existing job status instead of duplicating work.
 *   - **Leased chunked execution**: background executors claim jobs with a `60 s` lease token (`lease_token`, `available_at`)
 *     and submit items in bounded slices so 10,000-table batch imports survive Capture pod restarts cleanly.
 */
private[cdc] object CdcTaskBatchStore {
  final case class Claim(jobId: String, state: String, definition: String, token: String, failures: Int)

  val schema: Vector[String] = Vector(
    """CREATE TABLE IF NOT EXISTS pekko_cdc_task_batches_v1(
      |  job_id CHAR(64) PRIMARY KEY,
      |  capture_id VARCHAR(64) NOT NULL,
      |  generation VARCHAR(96) NOT NULL,
      |  definition_json LONGTEXT NOT NULL,
      |  state VARCHAR(32) NOT NULL,
      |  selected_count INT NOT NULL DEFAULT 0,
      |  submitted_count INT NOT NULL DEFAULT 0,
      |  created_count INT NOT NULL DEFAULT 0,
      |  skipped_count INT NOT NULL DEFAULT 0,
      |  failed_count INT NOT NULL DEFAULT 0,
      |  failure_code VARCHAR(64),
      |  attempts INT NOT NULL DEFAULT 0,
      |  lease_token VARCHAR(36),
      |  available_at BIGINT,
      |  created_at BIGINT NOT NULL,
      |  updated_at BIGINT NOT NULL,
      |  INDEX task_batch_poll(available_at, job_id)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS pekko_cdc_task_batch_items_v1(
      |  job_id CHAR(64) NOT NULL,
      |  ordinal INT NOT NULL,
      |  table_name VARCHAR(128) NOT NULL,
      |  state VARCHAR(32) NOT NULL,
      |  task_id CHAR(64),
      |  failure_code VARCHAR(64),
      |  PRIMARY KEY(job_id, ordinal),
      |  INDEX task_batch_pending(job_id, state, ordinal)
      |)""".stripMargin
  )
}

private[cdc] final class CdcTaskBatchStore(
    jdbc: BootstrapJdbc,
    submit: (Connection, CdcTaskRequest, Long) => CdcTaskAcceptance) {
  import CdcTaskBatchStore._
  import jdbc._

  private val leaseMillis = 60000L
  private val jobs  = "pekko_cdc_task_batches_v1"
  private val items = "pekko_cdc_task_batch_items_v1"
  private val summaryColumns =
    "job_id,capture_id,generation,state,selected_count,submitted_count,created_count,skipped_count," +
      "failed_count,failure_code,created_at,updated_at"

  private def status(r: Map[String, String]): CdcTaskBatchStatus =
    CdcTaskBatchStatus(
      r("job_id"), r("capture_id"), r("generation"), r("state"), r("selected_count").toInt,
      r("submitted_count").toInt, r("created_count").toInt, r("skipped_count").toInt, r("failed_count").toInt,
      Option(r("failure_code")), r("created_at").toLong, r("updated_at").toLong)

  def enqueue(
      request: CdcBatchTaskRequest,
      key: String,
      definition: String,
      now: Long,
      validateNew: () => Unit
    ): CdcTaskBatchStatus = {
    val id = MySQLCdcGroup.hash(s"${request.captureId}|$key")
    def existing(): Option[CdcTaskBatchStatus] = connection { c =>
      query(c, s"SELECT $summaryColumns,definition_json FROM $jobs WHERE job_id=?", id).headOption.map { r =>
        if (r("definition_json") != definition) throw new CdcPlatformException("CONFLICT")
        status(r)
      }
    }
    existing().getOrElse {
      validateNew()
      try {
        transaction { c =>
          update(c, s"INSERT INTO $jobs(job_id,capture_id,generation,definition_json,state,available_at,created_at,updated_at) " +
            "VALUES(?,?,?,?,'QUEUED',?,?,?)", id, request.captureId, request.generation, definition, now, now, now)
        }
        CdcTaskBatchStatus(id, request.captureId, request.generation, "QUEUED", 0, 0, 0, 0, 0, None, now, now)
      } catch {
        case e: SQLException if e.getSQLState == "23000" || e.getSQLState == "23505" =>
          existing().getOrElse(throw e)
      }
    }
  }

  def get(id: String, after: Int, limit: Int): Option[CdcTaskBatchPage] = connection { c =>
    val header = summaryColumns.split(",").map(name => s"j.$name").mkString(",")
    val rows = query(c, s"SELECT $header,i.ordinal,i.table_name,i.state AS item_state,i.task_id," +
      s"i.failure_code AS item_error FROM $jobs j LEFT JOIN $items i ON j.job_id=i.job_id AND i.ordinal>? " +
      "WHERE j.job_id=? ORDER BY i.ordinal LIMIT ?", after, id, limit + 1)
    rows.headOption.map { r =>
      val page = rows.take(limit).filter(_("ordinal") != null).map { row =>
        CdcTaskBatchItem(row("ordinal").toInt, row("table_name"), row("item_state"), Option(row("task_id")),
          Option(row("item_error")))
      }
      CdcTaskBatchPage(status(r), page, Option.when(rows.size > limit)(page.last.ordinal))
    }
  }

  def claim(now: Long): Option[Claim] = connection { c =>
    query(c, s"SELECT job_id,state,definition_json,attempts,available_at FROM $jobs WHERE available_at<=? " +
      "ORDER BY available_at,job_id LIMIT 1", now).headOption.flatMap { r =>
      val token = UUID.randomUUID().toString
      val state = if (r("state") == "QUEUED") "DISCOVERING" else r("state")
      val changed = update(c, s"UPDATE $jobs SET lease_token=?,available_at=?,state=?,updated_at=? " +
        "WHERE job_id=? AND available_at=? AND state=?",
        token, now + leaseMillis, state, now, r("job_id"), r("available_at").toLong, r("state"))
      Option.when(changed == 1)(Claim(r("job_id"), state, r("definition_json"), token, r("attempts").toInt))
    }
  }

  def renew(claim: Claim, now: Long): Unit = {
    connection { c =>
      update(c, s"UPDATE $jobs SET available_at=? WHERE job_id=? AND lease_token=?",
        now + leaseMillis, claim.jobId, claim.token)
    }
    ()
  }

  private def withClaim[A](claim: Claim)(f: (Connection, CdcTaskBatchStatus) => A): Option[A] = transaction { c =>
    query(c, s"SELECT $summaryColumns FROM $jobs WHERE job_id=? AND lease_token=? FOR UPDATE", claim.jobId, claim.token)
      .headOption.map(row => f(c, status(row)))
  }

  def freeze(claim: Claim, selected: Vector[(String, Boolean)], now: Long): Unit = {
    withClaim(claim) { (c, _) =>
      val insertSql = s"INSERT INTO $items(job_id,ordinal,table_name,state) VALUES(?,?,?,?)"
      statement(c, insertSql, Seq.empty) { ps =>
        selected.iterator.zipWithIndex.grouped(256).foreach { group =>
          group.foreach { case ((table, hasPk), index) =>
            ps.setString(1, claim.jobId)
            ps.setInt(2, index + 1)
            ps.setString(3, table)
            ps.setString(4, if (hasPk) "PENDING" else "SKIPPED_NO_PRIMARY_KEY")
            ps.addBatch()
          }
          ps.executeBatch()
          ps.clearBatch()
        }
      }
      val skipped = selected.count(!_._2)
      update(c, s"UPDATE $jobs SET state=?,selected_count=?,skipped_count=?,attempts=0,failure_code=NULL," +
        "lease_token=NULL,available_at=?,updated_at=? WHERE job_id=?",
        if (selected.size == skipped) "COMPLETED" else "RUNNING", selected.size, skipped,
        if (selected.size == skipped) null else Long.box(now), now, claim.jobId)
    }
    ()
  }

  def applySlice(claim: Claim, now: Long, requestFor: String => CdcTaskRequest): Vector[String] =
    withClaim(claim) { (c, job) =>
      val pending = query(c, s"SELECT ordinal,table_name FROM $items WHERE job_id=? AND state='PENDING' " +
        "ORDER BY ordinal LIMIT 16", claim.jobId)
      val accepted = Vector.newBuilder[String]
      var submitted = job.submitted
      var created   = job.created
      var failed    = job.failed
      pending.foreach { row =>
        val savepoint = c.setSavepoint()
        val outcome =
          try {
            val request = requestFor(row("table_name"))
            request.validate()
            Right(submit(c, request, now))
          } catch {
            case e: CdcPlatformException if e.code == "INVALID_DEFINITION" || e.code == "CONFLICT" =>
              c.rollback(savepoint)
              Left(e.code)
            case e: SQLException if Option(e.getSQLState).exists(_.startsWith("23")) =>
              c.rollback(savepoint)
              Left("CONFLICT")
          } finally c.releaseSavepoint(savepoint)
        val (state, taskId, error) = outcome match {
          case Right(acc) =>
            submitted += 1
            if (acc.created) created += 1
            accepted += acc.task.taskId
            (if (acc.created) "CREATED" else "EXISTING", acc.task.taskId, null)
          case Left(code) =>
            failed += 1
            ("FAILED", null, code)
        }
        update(c, s"UPDATE $items SET state=?,task_id=?,failure_code=? WHERE job_id=? AND ordinal=?",
          state, taskId, error, claim.jobId, row("ordinal").toInt)
      }
      val done = submitted + failed + job.skippedNoPrimaryKey == job.selected
      val state = if (!done) "RUNNING" else if (failed > 0) "COMPLETED_WITH_ERRORS" else "COMPLETED"
      update(c, s"UPDATE $jobs SET state=?,submitted_count=?,created_count=?,failed_count=?,attempts=0,failure_code=NULL," +
        "lease_token=NULL,available_at=?,updated_at=? WHERE job_id=?",
        state, submitted, created, failed, if (done) null else Long.box(now), now, claim.jobId)
      accepted.result()
    }.getOrElse(Vector.empty)

  def fail(claim: Claim, code: String, retry: Boolean, now: Long): Unit = {
    val attempts = claim.failures + 1
    val keep = retry && attempts < 3
    connection { c =>
      update(c, s"UPDATE $jobs SET state=?,attempts=?,failure_code=?,lease_token=NULL,available_at=?,updated_at=? " +
        "WHERE job_id=? AND lease_token=?",
        if (keep) claim.state else "FAILED", attempts, code, if (keep) Long.box(now + 2000L * attempts) else null,
        now, claim.jobId, claim.token)
    }
    ()
  }
}
