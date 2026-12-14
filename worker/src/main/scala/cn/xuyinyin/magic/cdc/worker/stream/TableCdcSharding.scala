package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol

import org.apache.pekko.Done
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem}
import org.apache.pekko.cluster.sharding.external.ExternalShardAllocationStrategy
import org.apache.pekko.cluster.sharding.typed.ShardingEnvelope
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity, EntityRef, EntityTypeKey}

import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.FiniteDuration

/**
 * Pekko Cluster Sharding region for table-level CDC entities.
 *
 * Each subscribed table is addressed by its entityId (tableId / taskId):
 *   - Cold tables consume zero Actor/JDBC resources until addressed.
 *   - Idle tables automatically Passivate via ClusterSharding.Passivate, stopping their
 *     materialized TableCdcGraph cleanly and freeing JVM memory.
 *   - Horizontal Worker scaling rebalances table entities natively via Pekko Cluster.
 */
object TableCdcSharding {

  val TypeKey: EntityTypeKey[TableActor.Command] = TablePushProtocol.TypeKey

  def init(
      system: ActorSystem[_],
      graphForTable: String => TableCdcGraph,
      idlePassivateAfter: Option[FiniteDuration] = None,
      snapshotForTable: String => Option[() => Future[Done]] = _ => None,
      catchUpForTable: String => Option[() => Future[Done]] = _ => None,
      autoRecoverOnPush: String => Option[() => Future[Boolean]] = _ => None,
      graphEc: Option[ExecutionContext] = None,
      role: Option[String] = None,
      onTransientRetry: (String, Int, String, String) => Unit = (_, _, _, _) => (),
      onPermanentPause: (String, String, String) => Unit = (_, _, _) => (),
      cooperativeSnapshot: Option[(String, () => Boolean) => Future[Done]] = None,
      asyncGraphForTable: Option[String => Future[TableCdcGraph]] = None,
      useExternalAllocation: Boolean = false)
      : ActorRef[ShardingEnvelope[TableActor.Command]] = {
    val sharding = ClusterSharding(system)
    val baseEntity = Entity(TypeKey) { entityContext =>
      val tableId = entityContext.entityId
      val handingOff = new java.util.concurrent.atomic.AtomicBoolean(false)
      TableActor.shardedWithPolicy(
        tableId = tableId,
        shard = entityContext.shard,
        graph = () => graphForTable(tableId),
        policy = TableActor.Policy(
          idlePassivateAfter = idlePassivateAfter,
          runSnapshot = cooperativeSnapshot.map(run => () => run(tableId, () => handingOff.get()))
            .orElse(snapshotForTable(tableId)),
          requestHandoff = () => handingOff.set(true),
          runCatchUp = catchUpForTable(tableId),
          autoRecoverOnPush = autoRecoverOnPush(tableId),
          onTransientRetry = (attempt, code, detail) => onTransientRetry(tableId, attempt, code, detail),
          onPermanentPause = (code, detail) => onPermanentPause(tableId, code, detail),
          graphEc = graphEc,
          graphAsync = asyncGraphForTable.map(fn => () => fn(tableId))
        ))
    }.withStopMessage(TableActor.Passivate)

    val roleConfigured = role.fold(baseEntity)(baseEntity.withRole)
    val configured =
      if (useExternalAllocation)
        roleConfigured.withAllocationStrategy(ExternalShardAllocationStrategy(system, TypeKey.name))
      else roleConfigured
    sharding.init(configured)
  }

  def entityRef(system: ActorSystem[_], tableId: String): EntityRef[TableActor.Command] =
    ClusterSharding(system).entityRefFor(TypeKey, tableId)
}
