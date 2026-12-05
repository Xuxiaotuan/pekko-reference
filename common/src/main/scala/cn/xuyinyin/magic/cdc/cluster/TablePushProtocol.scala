package cn.xuyinyin.magic.cdc.cluster

import cn.xuyinyin.magic.cdc.model.{CborSerializable, CompressedPushBatch}

import org.apache.pekko.cluster.sharding.typed.scaladsl.EntityTypeKey

/**
 * Shared Cluster Sharding wire contract for direct Artery push from `pekko-cdc-capture`
 * to sharded `TableActor` entities on `pekko-cdc-worker`.
 *
 * Lives in `common` so `capture` never depends on `worker` (`cdc.stream`).
 */
object TablePushProtocol {

  trait Command extends CborSerializable

  final case class PushCompressedBatch(batch: CompressedPushBatch)           extends Command
  final case class WakeStart(tsMillis: Long = System.currentTimeMillis())    extends Command
  final case class RemotePause(reason: String)                               extends Command
  final case class RemoteResume(tsMillis: Long = System.currentTimeMillis()) extends Command
  final case class RemoteStop(tsMillis: Long = System.currentTimeMillis())   extends Command

  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("pekko-cdc-table")
}
