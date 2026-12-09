package cn.xuyinyin.magic.cdc.worker.stream

import java.util.concurrent.ConcurrentHashMap

/**
 * Reference-counted hot-entity accounting for `cdc_worker_active_entities`.
 *
 * Why reference counting rather than a set: two independent owners in this codebase report the same
 * table's materialization, and they overlap.
 *
 *   - `runTableBootstrap` marks the table hot for the duration of the snapshot, then marked it closed
 *     when the bootstrap future completed.
 *   - `buildTableGraph` marks it hot when the streaming graph is built and releases it from the graph's
 *     own `onClosed` callback.
 *
 * Bootstrap completing does not mean the entity went away — it means the table moved on to streaming,
 * which is exactly when the graph is built. With a plain set, whichever of those two callbacks ran last
 * won, so an actively streaming table could be erased from the set and the gauge would report `0`/`1`
 * while several tables were streaming. Counting a reference per owner makes the overlapping windows
 * additive: bootstrap closes one reference, the graph still holds its own.
 *
 * `closed` never drives a count below zero, so a stray release (a double stop, a restart) cannot make
 * the gauge negative or resurrect an entry.
 */
private[cdc] final class EntityHotness(onChange: Int => Unit) {

  private val refs = new ConcurrentHashMap[String, Integer]()

  /** One owner started holding `taskId`. */
  def hot(taskId: String): Unit = adjust(taskId, 1)

  /** One owner released `taskId`; the entity is still considered hot while any other owner holds it. */
  def closed(taskId: String): Unit = adjust(taskId, -1)

  /** Number of distinct tables currently materialized somewhere on this node. */
  def count: Int = refs.size()

  def ids: Vector[String] = {
    import scala.jdk.CollectionConverters._
    refs.keySet().asScala.toVector.sorted
  }

  def clear(): Unit = {
    refs.clear()
    onChange(0)
  }

  private def adjust(taskId: String, delta: Int): Unit = {
    refs.compute(
      taskId,
      (_, current) => {
        val next = Option(current).map(_.intValue()).getOrElse(0) + delta
        if (next <= 0) null else Integer.valueOf(next)
      })
    onChange(count)
  }
}
