package cn.xuyinyin.magic.cdc.control

import java.sql.{Connection, SQLException}

import scala.io.Source
import scala.util.control.NonFatal

/**
 * Creates the Pekko Persistence JDBC schema (`event_journal`, `event_tag`, `snapshot`) if it is absent.
 *
 * The DDL has shipped in `db/mysql/pekko-persistence-schema.sql` for a long time, but nothing ever loaded it: a
 * deployment only worked because somebody had applied it by hand once. Two consequences, both observed:
 *
 *   - A freshly provisioned state database accepted the control catalog and the capture log, then failed the first
 *     table with `Table 'cdc_state.snapshot' doesn't exist` during journal recovery. The retry ladder then opened the
 *     persistence circuit breaker, so every subsequent attempt failed fast and the table parked.
 *   - `CdcTaskStoreSchema` contained two manifest-rewrite statements wrapped in `catch { }` whose comment read "the
 *     table or column does not exist on a fresh install". The code knew the tables could be missing and tolerated it
 *     instead of creating them, which is why the failure surfaced much later and in a different component.
 *
 * `CREATE TABLE IF NOT EXISTS` makes this safe on an existing database. The unique indexes are the one exception: MySQL
 * has no `CREATE INDEX IF NOT EXISTS`, so a duplicate-index error is expected on the second run and is treated as
 * success - narrowly, by error code, not by catching everything.
 */
private[cdc] object PersistenceSchema {

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  private val MysqlSchemaResource = "/db/mysql/pekko-persistence-schema.sql"
  private val H2SchemaResource    = "/db/h2/pekko-persistence-schema.sql"

  /** MySQL "duplicate key name" and H2 "index already exists". */
  private val AlreadyExistsCodes = Set(1061, 42)

  def ensure(connection: Connection, mysql: Boolean): Unit = {
    val resource = if (mysql) MysqlSchemaResource else H2SchemaResource
    val ddl = Option(getClass.getResourceAsStream(resource)) match {
      case None =>
        logger.warn("CDC persistence schema resource {} is missing from the artifact; assuming the tables exist", resource)
        return
      case Some(stream) =>
        try Source.fromInputStream(stream, "UTF-8").mkString
        finally stream.close()
    }

    val statements = ddl.split(";").iterator.map(_.trim).filter(_.nonEmpty)
    var created    = 0
    statements.foreach { statement =>
      try {
        val st = connection.createStatement()
        try st.execute(statement)
        finally st.close()
        created += 1
      } catch {
        case e: SQLException if AlreadyExistsCodes.contains(e.getErrorCode) =>
          // Second and later runs: the table or index is already there, which is the desired end state.
          logger.debug("CDC persistence schema already present: {}", e.getMessage)
        case NonFatal(e) =>
          // Not swallowed: a schema that cannot be created means every journal write will fail later, in a component
          // far away from this one, with a message that does not name the cause.
          throw new IllegalStateException(
            s"CDC persistence schema could not be created from $resource: ${e.getClass.getSimpleName}: ${e.getMessage}",
            e)
      }
    }
    logger.info("CDC persistence schema ensured resource={} statements={}", resource, Int.box(created))
  }
}
