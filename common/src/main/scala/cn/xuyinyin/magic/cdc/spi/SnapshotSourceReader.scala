package cn.xuyinyin.magic.cdc.spi

import spray.json.JsObject

/**
 * Service Provider Interface (SPI) for lockless, primary-key-chunked upstream snapshot reading.
 *
 * Implementations execute short-lived repeatable-read queries over non-overlapping primary-key
 * intervals `(lower, upper]` without acquiring global or table-level read locks (`FLUSH TABLES WITH READ LOCK`),
 * ensuring upstream OLTP traffic and InnoDB/MVCC history length remain unaffected during large-table backfills.
 */
trait SnapshotSourceReader {

  /** Upstream physical table name scanned by this reader. */
  def table: String

  /**
   * Validates upstream server lineage, replication/logging mode, storage engine, and column compatibility
   * prior to opening any snapshot read window.
   *
   * @param expectedLineage optional upstream instance UUID (`@@server_uuid` or equivalent) to verify
   */
  def validate(expectedLineage: Option[String] = None): Unit

  /**
   * Samples the current maximum primary-key cursor of the upstream table, or `None` if the table is empty.
   */
  def maximum(): Option[String]

  /**
   * Computes the upper primary-key cursor of the next chunk of at most `rows` records within `(lower, upper]`.
   *
   * @param lower exclusive lower primary-key bound (`None` for the first chunk)
   * @param upper inclusive global upper primary-key bound
   * @param rows  target number of rows in the chunk
   * @return encoded primary-key cursor marking the chunk's inclusive upper bound
   */
  def nextUpper(lower: Option[String], upper: String, rows: Int): String

  /**
   * Streams pages of `pageRows` records within `(lower, upper]` inside a single isolated read view,
   * invoking `onPage` for each non-empty page and rolling back/closing the read transaction immediately
   * in a `finally` block.
   *
   * @param window   deterministic window identifier for observability and auditing
   * @param lower    exclusive lower primary-key bound (`None` for the first chunk)
   * @param upper    inclusive chunk upper primary-key bound
   * @param pageRows maximum rows fetched per SQL page query
   * @param canceled cancellation predicate checked before each page query
   * @param onPage   callback receiving `(pageIndex, normalizedRowObjects)`
   * @return total number of rows emitted across all pages in this chunk
   */
  def scanDirect(
      window: String,
      lower: Option[String],
      upper: String,
      pageRows: Int,
      canceled: () => Boolean
    )(onPage: (Int, Vector[JsObject]) => Unit): Int
}
