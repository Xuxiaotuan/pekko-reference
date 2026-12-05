package cn.xuyinyin.magic.cdc

/**
 * Distributed table execution plane built on Pekko Cluster Sharding, Receptionist, and Pekko Streams.
 *
 * Hosts per-table sharded entities (`TableActor`), stateless parallel snapshot workers (`SnapshotChunkWorker`),
 * and ordered incremental apply pipelines (`TableCdcGraph`).
 */
package object stream {
  type TableGraphCapture   = cn.xuyinyin.magic.cdc.model.TableGraphCapture
  type TableGraphLifecycle = cn.xuyinyin.magic.cdc.bootstrap.TableGraphLifecycle
}
