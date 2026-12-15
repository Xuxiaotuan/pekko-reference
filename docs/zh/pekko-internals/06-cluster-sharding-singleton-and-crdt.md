# Apache Pekko 原理与架构精讲（六）：集群高级模式——Cluster Sharding、Singleton、ShardedDaemon 与 Distributed Data (CRDT)

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

有了第五篇的 Pekko Cluster 成员管理、Phi Accrual 故障检测与 SBR 防脑裂底座之后，我们不再需要自己从零手写分布式路由、主备切换和状态同步。Apache Pekko 直接在 Cluster 之上提供了四套久经工业验证的**分布式有状态架构原语**：

1. **Cluster Sharding**：把百万级按 ID 隔离的业务实体（订单、账户、IoT 设备、数据库同步表）透明分片分布到整个集群，按需激活、闲置钝化、扩缩容自动均衡；
2. **Cluster Singleton**：在全集群范围内严格保证某个全局协调者“最多只有 1 个实例（At-Most-One）”；
3. **ShardedDaemonProcess**：把固定 `N` 个常驻分区后台守护任务均匀摊平到全集群并行运行，宕机自动保活；
4. **Distributed Data（DData / CRDT）**：基于无冲突复制数据类型，实现无锁、亚毫秒级内存共享与多主并发写入。

这一篇我们将彻底剖开这四大模式的内部消息链路、状态机竞态防护、代数数学公理以及线上最容易踩爆内存与一致性的工程雷区。

---

## 1 Cluster Sharding 内核：四层寻址、钝化协议与再均衡代价

业务代码调用 Cluster Sharding 时看似只有极其优雅的一行：
```scala
val entityRef = ClusterSharding(system).entityRefFor(OrderEntity.TypeKey, "order-99")
entityRef ! OrderEntity.Pay(amount = 19900, replyTo = self)
```
调用方甚至不需要知道 `"order-99"` 此刻正运行在哪台机器的哪个 JVM 里，也不需要关心它是否已经被创建出来。但在这一行代码背后，Cluster Sharding 内部精密运转着**四层物理协作架构**。

### 1.1 四层寻址架构与首次冷消息缓存机制

Cluster Sharding 将控制面寻址与数据面转发彻底分离，由四个核心角色构成：

1. **`ShardCoordinator`（运行在最老节点上的 Cluster Singleton）**：全局分片地图的唯一权威管理者，只维护一张极轻量的映射表 `ShardId -> ShardRegion`（例如 `Shard #42 -> Node B`），底层默认通过 **DData（`WriteMajority`）** 或 **Persistence** 持久化该映射。最关键的设计原则是：**`ShardCoordinator` 绝不经手任何业务数据面消息！** 即使它因最老节点宕机正在迁移，全集群所有节点依靠本地路由缓存依然能以微秒级延迟正常收发已知分片的消息。
2. **`ShardRegion`（每个参与节点各部署 1 个的本地路由器）**：调用方 `entityRefFor` 发出的消息永远先投递给本节点的 `ShardRegion`。它维护一份本地路由缓存 `shardId -> targetShardRegion` 和本地活跃分片表。
3. **`Shard` Actor（托管一个分片下所有实体的父级监督者）**：驻留在归属节点的 `ShardRegion` 下，负责按需 `spawn` 子实体 Actor、维护实体的钝化缓冲、以及在分片再均衡时协调下属实体优雅停机。
4. **`Entity` Actor（真正的业务状态机）**：对应唯一 `entityId`（如 `"order-99"`），独占单线程顺序处理发往该实体的所有命令，天然消灭分布式锁与并发写冲突。

当 Node A 第一次向尚未建立路由缓存的 `"order-99"` 发消息时，全链路时序如下：

```mermaid
sequenceDiagram
    participant Caller as 调用方 (Node A)
    participant RegA as ShardRegion (Node A)
    participant Coord as ShardCoordinator (Singleton on Oldest)
    participant RegB as ShardRegion (Node B)
    participant Shard as Shard #42 (Node B)
    participant Ent as Entity("order-99")

    Caller->>RegA: ShardingEnvelope("order-99", Pay)
    Note over RegA: 1. Extractor 提取 entityId="order-99"<br/>计算 shardId = abs(hash) % 100 = 42<br/>2. 本地无 #42 路由, 暂存进 shardBuffers[42]
    RegA->>Coord: GetShardHome(shardId = 42)
    Note over Coord: 按 AllocationStrategy 分配 #42 -> RegB<br/>持久化映射至 DData(WriteMajority)
    Coord-->>RegA: ShardHome(42, home = RegB)
    Note over RegA: 3. 写入本地缓存 42 -> RegB<br/>按 FIFO 顺序取出 shardBuffers[42] 转发!
    RegA->>RegB: ShardingEnvelope("order-99", Pay)
    RegB->>Shard: 投递给本地 Shard #42 (不存在则先 spawn Shard)
    Note over Shard: 查本地子表无 "order-99"<br/>按需 spawn Entity("order-99")!
    Shard->>Ent: Pay
    Note over Caller,Ent: 后续所有发往 #42 的热消息均由 RegA 直连 RegB，完全绕过 Coord!
```

注意图中一个极其关键的保护细节：**`shardBuffers` 有界暂存队列**（容量由 `pekko.cluster.sharding.buffer-size` 控制，默认 `100000` 条）。在 Node A 向 `ShardCoordinator` 询问 `GetShardHome(42)` 尚未收到回复的那几十毫秒内，所有发往 Shard `#42` 的消息都会按序排在 `shardBuffers[42]` 中；一旦 `ShardHome` 返回，立刻按原序全量排空发送，绝不会在冷启动瞬间丢消息或乱序！

### 1.2 分片数（`number-of-shards`）黄金法则与不可变红线

在配置 Cluster Sharding 时，最容易拍脑袋乱填、却后果最严重的参数就是 `pekko.cluster.sharding.number-of-shards`（默认 `1000`）。

1. **为什么黄金经验值是“预期最大集群节点数的 10 倍”？**
   - **分片是负载均衡和迁移的最小原子单位**（不是单个 Entity，而是整个 Shard！）。如果你的集群未来可能扩到 20 个节点，却只设了 20 个 Shard，那么只要某 1 个 Shard 稍微热一点或扩容到 25 个节点，就会有 5 台机器完全分不到分片、彻底闲置；
   - 反之，如果你只有 3 台机器却盲目设了 `10000` 个 Shard，虽然负载极匀，但 `ShardCoordinator` 每次同步 10000 条映射表的 DData 体积和集群启动时的分片分配开销都会剧增；
   - 因此，**`最大规划节点数 × 10`**（如 5~10 节点集群设为 `100`，20~30 节点集群设为 `300`）是吞吐、均衡粒度与控制面开销的最佳甜蜜点。

2. **致命架构红线：分片数一旦上线，绝不可在运行期间直接修改！**
   默认的 `HashCodeMessageExtractor` 使用如下公式计算分片号：
   $$\text{shardId} = \left|\text{MurmurHash3}(\text{entityId}) \bmod \text{numberOfShards}\right|$$
   （注意：早期版本使用 `String.hashCode`，Pekko 1.x 默认使用确定性更强的 `MurmurHash.stringHash` 且对 `Int.MinValue` 做溢出安全处理）。

   **设想你在集群滚动升级时把 `number-of-shards` 从 `100` 改成了 `200` 会发生什么？**
   - 滚动升级中途，旧节点按 `% 100` 把 `"order-99"` 路由到 `Shard #42`；
   - 新节点按 `% 200` 把同一个 `"order-99"` 路由到 `Shard #142`；
   - 全集群瞬间同时存在**两个活着的 `"order-99"` 实体**！如果该实体使用了 Event Sourcing（Persistence），两边并发向同一个 `persistenceId` 写事件，会直接撞爆数据库主键约束并彻底污染内存状态！
   - 若万不得已必须扩容分片数，只能执行**全集群停机冷切换**，或在业务层引入版本化分片路由器做双跑迁移。

3. **热点实体隔离：自定义 `ShardingMessageExtractor`**
   在真实多租户或数据同步（CDC）场景中，总会出现“二八定律”——例如 500 张表里有 2 张超大流水表占了全集群 60% 的吞吐。如果靠纯哈希碰运气，这两张超大表一旦不幸撞进同一个 Shard，就会把托管该 Shard 的那台节点 CPU 打满。此时可以通过自定义 `ShardingMessageExtractor` 为热点实体分配独立专用分片号：

```scala
package cn.xuyinyin.magic.sharding

import org.apache.pekko.cluster.sharding.typed.{ShardingEnvelope, ShardingMessageExtractor}
import scala.util.hashing.MurmurHash3

/**
 * 生产级自定义分片提取器：
 * - 显式指定的热点实体（如特大租户/核心流水表）强制映射到独立专用分片，避免热点撞车；
 * - 其余常规实体通过 MurmurHash3 均匀打散到常规分片池。
 */
final class HotspotAwareExtractor[M](
    numberOfNormalShards: Int,
    dedicatedHotEntities: Map[String, String] // entityId -> 专用 shardId (如 "hot-0", "hot-1")
) extends ShardingMessageExtractor[ShardingEnvelope[M], M] {

  override def entityId(envelope: ShardingEnvelope[M]): String =
    envelope.entityId

  override def shardId(entityId: String): String =
    dedicatedHotEntities.getOrElse(
      entityId, {
        // 对 Int.MinValue 做无符号掩码，避免 math.abs(Int.MinValue) 返回负数的经典 JVM 坑！
        val nonNegativeHash = MurmurHash3.stringHash(entityId) & 0x7fffffff
        (nonNegativeHash % numberOfNormalShards).toString
      }
    )

  override def unwrapMessage(envelope: ShardingEnvelope[M]): M =
    envelope.message
}
```

### 1.3 Passivation（实体钝化）与零丢消息防竞态状态机

Cluster Sharding 之所以能够用几十 GB 内存支撑**上千万个有状态实体**，全靠 **Passivation（钝化 / 内存换出）**：冷门实体自动从内存中安全退出，下次再有请求发来时由 `Shard` 按需重新 `spawn` 并从持久化存储（或数据库）瞬间恢复状态。

#### 1. Pekko 1.1 自适应钝化策略家族
除了传统的闲置超时（`remember-entities = off` 时默认 `idle-entity.timeout = 2 minutes`），Apache Pekko 1.1 强烈推荐开启**基于活跃实体数上限的自适应缓存钝化策略**：
- **`default-strategy`（Composite Adaptive Strategy）**：底层借鉴了 TinyLFU + Hill-Climbing（爬山算法）自适应准入/淘汰框架，在“最近最少使用（LRU）”与“最不经常使用（LFU）”之间根据实际访问特征自动调权！
- 你只需设定 `active-entity-limit = 100000`（单节点或每分片内存承载红线），当热实体数量超过红线时，Pekko 自动挑出最冷的实体下发钝化指令，**像操作系统的虚拟内存分页一样，将 JVM 堆内存稳稳钉死在安全水位线以下**。

#### 2. 钝化防竞态协议（为什么 Entity 绝不能自己直接 `Behaviors.stopped`？）
这是 Cluster Sharding 中最精妙、也是面试与实战最常考的并发难题：

假设实体 `"order-99"` 闲置了 2 分钟，决定自己返回 `Behaviors.stopped` 退出。就在它决定停机的同一微秒，网络上恰好飞来一条用户的新支付命令 `Pay`！如果实体直接自杀，`Shard` 在收到 `Terminated` 信号之前依然把这条 `Pay` 转发给了正在关闭的旧 `ActorRef`，这条宝贵的支付指令就会悄无声息地掉进 `DeadLetters` 彻底丢失！

为了 100% 消灭这个时间窗竞态，Pekko 设计了一套**两阶段协同钝化协议**：

```mermaid
sequenceDiagram
    participant Shard as Shard #42
    participant Ent as Entity("order-99")
    participant Caller as 新到达的请求

    Note over Ent: 闲置超时 / 触发钝化条件
    Ent->>Shard: ClusterSharding.Passivate(ctx.self)
    Note over Shard: 1. 立即标记 "order-99" 进入 Passivating 态<br/>不再向 Ent 转发任何新消息!
    Shard->>Ent: GracefulStop (业务约定的停机指令)
    Caller->>Shard: Pay(amount = 500)  [恰好在停机瞬间到达!]
    Note over Shard: 2. 发现处于 Passivating 态<br/>将 Pay 安全暂存进 entityBuffers["order-99"]!
    Note over Ent: 3. 刷盘 / 释放资源 -> 返回 Behaviors.stopped
    Ent-->>Shard: Terminated 信号
    Note over Shard: 4. 检查 entityBuffers["order-99"] 非空!<br/>立刻重新 spawn 全新的 Entity("order-99")!
    Shard->>Ent: 重放暂存的 Pay(amount = 500)
```

只有严格遵循 **`Entity 发 Passivate → Shard 截流暂存并回发 Stop → Entity 安全退出 → Shard 见缓冲非空则瞬间拉起新实例重放`** 这一闭环，才能做到百万级实体频繁换入换出而**零丢消息**！

下面是标准的 Pekko Typed Sharding Entity 钝化代码实现：

```scala
package cn.xuyinyin.magic.sharding

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.ShardingEnvelope
import org.apache.pekko.cluster.sharding.typed.scaladsl.{ClusterSharding, Entity, EntityTypeKey}

import scala.concurrent.duration._

object OrderEntity {
  val TypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("OrderEntity")

  sealed trait Command
  final case class Pay(amount: Long, replyTo: ActorRef[String]) extends Command
  private case object IdleTimeout                               extends Command
  // 必须单独定义给 Shard 下发的优雅停机指令
  case object GracefulStop                                      extends Command

  def init(sharding: ClusterSharding): ActorRef[ShardingEnvelope[Command]] =
    sharding.init(
      Entity(TypeKey)(entityCtx => apply(entityCtx.entityId, entityCtx.shard))
        // 注册自定义停机指令，Shard 钝化或再均衡时会向 Entity 发送此消息
        .withStopMessage(GracefulStop)
    )

  def apply(entityId: String, shard: ActorRef[ClusterSharding.ShardCommand]): Behavior[Command] =
    Behaviors.setup { ctx =>
      // 设定 5 分钟无业务消息则触发本地闲置信号
      ctx.setReceiveTimeout(5.minutes, IdleTimeout)

      Behaviors.receiveMessage {
        case Pay(amount, replyTo) =>
          replyTo ! s"Order $entityId paid $amount"
          Behaviors.same

        case IdleTimeout =>
          // 铁律：绝不直接 Behaviors.stopped！必须先向父级 Shard 申请 Passivate！
          shard ! ClusterSharding.Passivate(ctx.self)
          Behaviors.same

        case GracefulStop =>
          ctx.log.debug("Entity {} flushing state and stopping gracefully", entityId)
          Behaviors.stopped
      }
    }
}
```

### 1.4 Shard Rebalancing（分片再均衡）与 `remember-entities` 性能陷阱

当集群扩容加入新节点、或缩容/宕机导致各节点分片数失衡时，`ShardCoordinator` 会定期运行 **`LeastShardAllocationStrategy`**（默认策略）执行平滑再均衡：
- 找出分片最多的节点与分片最少的节点，若差值超过动态阈值，便向源节点下发 `BeginHandOff(shardId)`；
- 源节点 `ShardRegion` 立刻将该分片的新消息暂存进本地 `shardBuffers`，通知源 `Shard` 向其下属所有活体 `Entity` 发送 `GracefulStop`；
- 待源分片完全停机后，`ShardCoordinator` 解除旧绑定并在新节点拉起分片，源节点把暂存消息原序转发至新节点（全过程通常仅造成几十至数百毫秒的短暂停顿，零数据丢失）。

生产调优时建议显式限制每次再均衡的并发步长，防止扩容瞬间引发“全集群分片迁移风暴”：
```hocon
pekko.cluster.sharding {
  number-of-shards = 200
  state-store-mode = ddata

  # 自适应容量钝化（稳稳锁死单节点内存上限）
  passivation {
    strategy = default-strategy
    default-strategy {
      active-entity-limit = 100000
      idle-entity.timeout = 10 minutes
    }
  }

  # 温和渐进式再均衡：每轮最多迁移 10 个或 10% 分片，严防迁移雪崩
  least-shard-allocation-strategy {
    rebalance-absolute-limit = 10
    rebalance-relative-limit = 0.1
  }
  rebalance-interval = 10s
  handoff-timeout = 60s

  # 除非有强硬业务需求，务必保持 off！
  remember-entities = off
}
```

> **深度警示：为什么万级以上实体严禁盲目开启 `remember-entities = on`？**
> 很多初学者以为“开启 `remember-entities = on` 才安全”。实际上，关闭它**完全不影响数据持久化**（数据安全靠的是 Event Sourcing / 数据库落盘，下次有消息发给该实体时自动重放恢复）。
> `remember-entities = on` 做的唯一一件事是：**在底层 DData 或 Persistence 里持久化记录“当前每个分片里有哪些实体处于存活状态”**，这样节点宕机后，新接管分片的节点即使还没收到新请求，也会立刻把原节点上存活的所有实体全部主动重新 `spawn` 出来。
> 代价极其惨烈：
> 1. 每激活/钝化一个实体都要多一次跨节点 DData 写入或数据库持久化，高并发实体生灭直接打垮控制面带宽；
> 2. 若一个节点承载了 5 万个活跃实体后崩溃重启，接管节点会瞬间触发 **5 万个实体的同步恢复风暴（Thundering Herd）**，瞬间打爆数据库和 JVM GC！
> 3. **正确替代方案**：如果实体只是响应外部请求，保持 `remember-entities = off` 按需唤醒；如果你需要“无人发消息也必须自动复活运行的后台定时/流式任务”，请使用下一节的 **`ShardedDaemonProcess`**！

---

## 2 Cluster Singleton vs `ShardedDaemonProcess`

并不是所有分布式有状态组件都需要按百万个 ID 切分。当我们需要**全集群唯一协调者**或**固定 `P` 个常驻分区后台进程**时，Pekko 提供了两把精准的手术刀。

### 2.1 Cluster Singleton：严格“最多一个”的代价与迁移空窗

**Cluster Singleton** 保证在任何正常（未脑裂）的集群时刻，某个 Actor 在整个集群中**最多只有 1 个活体实例**（例如 `ShardCoordinator` 自身、全局元数据协调器、或单一 Binlog 流采集主控）。

它默认始终被调度到指定 `role` 中**最老的 `Up` 节点**（`upNumber` 最小）上运行——这是一个极聪明的工程选择：因为最老节点在滚动扩缩容期间往往最后被替换，能最大限度减少无谓的 Singleton 迁移。

然而，生产架构师必须清醒认识 Cluster Singleton 的两大硬伤：

1. **不可用空窗（Handoff / Failover Unavailable Window）**：
   - 在优雅滚动升级（最老节点离开）时，Singleton 迁移通常耗时 **1~3 秒**；
   - 在最老节点突然断电或被 kill 时，必须等待 `Phi Accrual 检测（~8s）+ SBR stable-after（20s）+ 移出与新老节点重建`，**全集群会出现长达 20~30 秒的 Singleton 不可用空窗！**
   - 因此，任何依赖 Singleton 的上游逻辑必须把调用设计为**异步可重试、容忍秒级空窗**。
2. **`ClusterSingletonProxy` 缓冲队列溢出与单点吞吐瓶颈**：
   - 集群内所有节点都通过 `ClusterSingletonProxy` 与 Singleton 通信；迁移空窗期间，Proxy 会把请求暂存在本地有界队列中（`pekko.cluster.singleton-proxy.buffer-size`，默认 `1000`），一旦溢出直接丢弃最老消息！
   - 更致命的是，所有流量全汇向一台机器的单个 Actor，彻底丧失水平扩展能力。**铁律：Singleton 只用于低频控制面决策，绝对禁止放在高频数据面热路径上！**

### 2.2 `ShardedDaemonProcess`：水平摊平的永驻守护进程集群

设想一个高频实战场景：你需要消费 Kafka 的 32 个分区，或者并行运行 16 个 **Pekko Projection** 工作协程把事件流投影写入 ClickHouse / Iceberg。如果全放进 1 个 Cluster Singleton，单机带宽和 CPU 立刻见顶；如果直接用 Cluster Sharding，又没有人定时给这 16 个后台进程发消息来激活它们（而开启 `remember-entities = on` 又沉重臃肿）。

**`ShardedDaemonProcess`** 正是为此而生的优雅原语（也是整个 **Pekko Projections** 生态的底层执行引擎）！

它的底层揭秘极其精妙：
- 本质上是建立在 `Cluster Sharding` 之上的轻量封装：声明 `numberOfInstances = 16` 后，它创建 16 个以 `"0" .. "15"` 为 ID 的分片实体，**自动均匀分散到集群所有节点上并行常驻运行**；
- 如何不靠 `remember-entities` 实现“永不停止、宕机自动拉起”？它在每个节点的守护进程里内置了一个极轻量的 **`KeepAlive` 周期 Ping 定时器**（默认每 `keep-alive-interval = 10s` 向全部 16 个逻辑 ID 发送一次轻量心跳包）；一旦某台节点挂掉且分片迁走，几秒内的下一次 Ping 就会在健康节点上瞬间自动拉起失踪的那个工作进程！

```scala
package cn.xuyinyin.magic.daemon

import org.apache.pekko.actor.typed.{ActorSystem, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.ShardedDaemonProcessSettings
import org.apache.pekko.cluster.sharding.typed.scaladsl.ShardedDaemonProcess

object ProjectionWorkerDaemon {

  sealed trait Command
  // 配合再均衡/优雅停机时接收 ShardedDaemonProcess 下发的停机信号
  case object StopWorker extends Command

  def startAll(system: ActorSystem[_], workerCount: Int = 16): Unit = {
    val settings = ShardedDaemonProcessSettings(system)
      .withRole("worker") // 仅在 worker 角色节点上调度运行

    ShardedDaemonProcess(system).initWithContext(
      name = "iceberg-projection-workers",
      numberOfInstances = workerCount,
      behaviorFactory = daemonCtx => workerBehavior(daemonCtx.processNumber, daemonCtx.totalProcesses),
      settings = settings,
      stopMessage = Some(StopWorker)
    )
  }

  private def workerBehavior(partitionId: Int, totalPartitions: Int): Behavior[Command] =
    Behaviors.setup { ctx =>
      ctx.log.info("Starting resident projection worker {}/{}", partitionId, totalPartitions)
      // 在此启动消费 partitionId 的 Pekko Streams / Projection 流水线...
      Behaviors.receiveMessage {
        case StopWorker =>
          ctx.log.info("Gracefully draining projection worker {} before rebalance/shutdown", partitionId)
          // 关闭流开关、提交最后一批 Offset 后安全退出
          Behaviors.stopped
      }
    }
}
```

### 2.3 三大分布式有状态调度模式对比

| 维度 | Cluster Sharding | Cluster Singleton | `ShardedDaemonProcess` |
| --- | --- | --- | --- |
| **实例规模** | 数千 ~ 数千万个按 ID 隔离的实体 | 全集群严格最多 **1 个** | 固定 **$N$ 个**（通常 4 ~ 256 个分区进程） |
| **激活方式** | 收到首条消息时按需懒加载 | 集群启动后常驻最老节点 | 靠内置 `KeepAlive` Ping 全集群常驻保活 |
| **水平扩展性** | 极强（随节点线性扩展） | 无（单机单核瓶颈） | 强（$N$ 个实例随节点数自动均匀摊平） |
| **故障转移特征** | 仅故障节点上的分片受影响，毫秒~秒级切换 | 宕机触发 SBR 期间全集群出现 ~20s 空窗 | 仅丢失的分区在健康节点几秒内被 Ping 自动拉起 |
| **典型业务场景** | 订单、账户、IoT 设备数字孪生、单表同步状态机 | `ShardCoordinator`、全局锁/元数据主控 | Kafka 分区消费者、CQRS Projection、定时分片任务 |

---

## 3 Distributed Data（DData / CRDT）：半格数学、内置家族与一致性权衡

前面三种模式解决的是“有状态计算实体放在哪台机器上运行”的问题。但现实系统里还有大量**需要全集群每台节点在亚毫秒内本地直读、且允许任意节点无锁并发修改的共享元数据**——例如：
- 全集群实时动态限流配额、全局并发槽位计数（如控制全集群同时只允许 8 张表做全量快照）；
- 节点实时负载遥测指标缓存、服务动态开关热广播；
- `Cluster Sharding` 底层自身存储分片路由表！

如果为了这些高频小状态去外挂 Redis，不仅引入新运维组件和网络往返开销，还会在 Redis 故障时拖垮整个集群。**Apache Pekko Distributed Data（DData）** 直接在集群所有节点内存中内建了一套**无主、无锁、基于 CRDT（Conflict-free Replicated Data Types，无冲突复制数据类型）的去中心化内存键值库**，通过每节点的 `Replicator` Actor 与后台 Gossip 扩散协议自动同步！

### 3.1 Join-Semilattice（并半格）的三大代数公理

为什么 DData 允许节点 A 和节点 B 在**完全断网分区、不加任何锁、不经过任何中心协调者**的情况下同时修改同一个 Key，待网络恢复、乱序重复的 Gossip 包互相交换之后，所有节点依然能**100% 确定性地收敛到完全一模一样的最终状态（Strong Eventual Consistency，强最终一致性）**？

秘密在于所有 **State-based CRDT（CvRDT）** 的底层状态空间 $S$ 与合并函数 $\sqcup$（`merge`）在离散数学上严格构成一个 **有界并半格（Bounded Join-Semilattice）**，满足三条铁打的代数公理：

对于任意状态 $x, y, z \in S$：
1. **结合律（Associativity）**：
   $$(x \sqcup y) \sqcup z = x \sqcup (y \sqcup z)$$
   *工程意义*：不管多个节点的更新按什么分组顺序合并，结果完全一致。
2. **交换律（Commutativity）**：
   $$x \sqcup y = y \sqcup x$$
   *工程意义*：网络包严重乱序到达（先收到 B 后收到 A，还是先收到 A 后收到 B），合并结果完全一致。
3. **幂等律（Idempotency）**：
   $$x \sqcup x = x$$
   *工程意义*：UDP/Gossip 协议把同一份状态包重复发了 10 遍，重复合并绝不会把计数器多加 10 倍！

这三条公理自然诱导出一个偏序关系：$x \sqsubseteq y \iff x \sqcup y = y$。每次本地修改只能令状态沿偏序单调上升，每次跨节点合并即取最小上界（Least Upper Bound）。只要底层网络最终连通，所有副本必然收敛到同一顶点，**从数学上彻底消灭了“冲突回滚”的可能！**

### 3.2 内置六大核心 CRDT 类型深度剖解与选型

Apache Pekko `org.apache.pekko.cluster.ddata` 原生内置了工业界最完备的 CRDT 家族，每种类型都有其精巧的内部构造与明确的使用陷阱：

| CRDT 类型 | 内部数据结构与并半格合并规则 | 典型应用场景与工程警示 |
| --- | --- | --- |
| **`GCounter`** | 只增计数器。内部存向量 `Map[UniqueAddress, BigInt]`，每节点只累加自己的槽位；合并时对每个节点分量取 `max`，总值 = 各节点分量之和。 | 全集群累计吞吐行数、累计事件数（严格单调非减）。 |
| **`PNCounter`** | 可增可减计数器。内部拆成两个 `GCounter`：增量池 $P$ 与减量池 $N$，净值 = $\sum P - \sum N$。 | **全集群活跃并发槽位计数**（如全局快照并发度控制）、当前在线连接数。 |
| **`ORSet`** | **Observed-Remove Set（观测移除集合）**。每次 `add(e)` 附带唯一版本点 `(Node, Dot)`；`remove(e)` 仅标记当前**本地已观测到**的那些 Dot 失效。并发 `add(x)` 与 `remove(x)` 时，新 `add` 的未观测 Dot 保留——实现确定性的 **Add-Wins（增胜出）**！ | 全集群活跃订阅集合、动态路由节点表、在线会话 ID 列表。 |
| **`LWWRegister`** / **`LWWMap`** | **Last-Write-Wins** 寄存器 / 映射（`LWWMap` 底层是 `ORMap[K, LWWRegister[V]]`）。以墙钟时间戳（毫秒）判胜负，时间戳相同时按 `UniqueAddress` 字典序破平。 | 节点遥测心跳缓存、热配置开关广播、动态 QoS 限速阈值下发。**⚠️ 警惕时钟漂移风险（见下文）！** |
| **`ORMap`** / **`ORMultiMap`** | 键集合遵循 `ORSet` 语义，每个 Key 对应的 Value 本身又是任意合法 CRDT（如 `PNCounter`、`ORSet`）。 | 按表/租户分组的多维实时指标聚合、主题到订阅者集合的倒排索引。 |
| **`Flag`** | 单向不可逆布尔开关，初始 `false`，一旦设为 `true` 永不可逆，合并即逻辑或 `a \|\| b`。 | 分布式一次性熔断开关、全局停机/迁移完成标志位。 |

> **深度警示：`LWWRegister` / `LWWMap` 的 NTP 时钟漂移雷区！**
> `LWW`（Last-Write-Wins）依赖节点本地的 `System.currentTimeMillis()`。设想节点 A 的系统时钟因为 NTP 同步异常比集群快了 **10 秒**：
> 1. 节点 A 在 `T + 10s` 写入了配置 `rateLimit = 500`；
> 2. 随后运维人员在节点 B（正常时钟 `T + 2s`）紧急下发降级指令 `rateLimit = 50`；
> 3. Gossip 合并时，由于 `T + 10s > T + 2s`，节点 B 的紧急降级指令会被静默吞掉整整 8 秒！
> **应对策略**：① 同一 Key 尽量固定由单一权威写入者更新（如每台节点只写以自己 `nodeId` 为 Key 的条目，彻底避免跨机时钟比较）；② 或传入自定义单调逻辑时钟 `LWWRegister.Clock`；③ 对精确计数或集合增删，优先使用无时钟依赖的 `PNCounter` 和 `ORSet`。

### 3.3 读写一致性等级与 Dynamo Quorum 模型（$R + W > N$）

DData 的一大工程绝招是**“按单次操作粒度灵活指定一致性等级”**——在同一个集群里，你可以用纯本地内存零延迟读指标，同时用多数派强一致写关键路由表！这完美落地了经典的 Dynamo Quorum 公式：$R + W > N$（只要写确认节点数 $W$ 与读采样节点数 $R$ 之和大于总节点数 $N$，读取集合与最新写入集合必有交集，经 CRDT 合并即可读到最新值）：

| 一致性组合（Write × Read） | 延迟特征 | 容错与一致性保证 | 最佳使用场景 |
| --- | :---: | --- | --- |
| **`WriteLocal` × `ReadLocal`** | **微秒级（纯内存）** | 零网络往返，后台 Gossip 异步扩散；可能短暂读到旧值（最终一致） | 实时监控指标、节点心跳遥测、容忍秒级延迟的动态限流阈值 |
| **`WriteMajority` × `ReadMajority`** | 毫秒级（1 RTT） | 等待 $> N/2$ 节点确认；可容忍少数派宕机，保证跨节点强单调读 | **`Cluster Sharding` 分片路由表**、关键业务配置开关 |
| **`WriteTo(n)` × `ReadFrom(n)`** | 毫秒级（1 RTT） | 精确指定读写副本数（配合 $R+W>N$ 灵活调节读多写少或写多读少） | 读多写少配置（如 `WriteAll` / `WriteMajority` + `ReadLocal`） |
| **`WriteAll` × `ReadAll`** | 高且极脆弱 | 任意 1 台节点失联即触发超时失败；**生产环境极少使用** | 仅限极少数强同步初始化检查 |

下面展示 Pekko Typed 中使用 `DistributedData` 与 `ReplicatorMessageAdapter` 操作 `PNCounter` 与 `LWWMap` 并实时订阅集群变更的标准写法：

```scala
package cn.xuyinyin.magic.ddata

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.ddata._
import org.apache.pekko.cluster.ddata.typed.scaladsl.{DistributedData, Replicator}

import scala.concurrent.duration._

object SnapshotQuotaManager {

  sealed trait Command
  final case class AcquireSlot(replyTo: ActorRef[Boolean])               extends Command
  case object ReleaseSlot                                                extends Command
  final case class UpdateRateLimit(table: String, maxRowsPerSec: Long)   extends Command
  // 内部回调适配器消息
  private final case class CounterUpdated(rsp: Replicator.UpdateResponse[PNCounter]) extends Command
  private final case class CounterChanged(chg: Replicator.Changed[PNCounter])        extends Command
  private final case class RateMapUpdated(rsp: Replicator.UpdateResponse[LWWMap[String, Long]]) extends Command

  private val ActiveSlotsKey: PNCounterKey            = PNCounterKey("cdc-active-snapshot-slots")
  private val RateLimitKey: LWWMapKey[String, Long]   = LWWMapKey("cdc-table-rate-limits")

  def apply(maxGlobalSlots: Int): Behavior[Command] = Behaviors.setup { ctx =>
    val ddata = DistributedData(ctx.system)
    implicit val node: SelfUniqueAddress = ddata.selfUniqueAddress

    // 使用 ReplicatorMessageAdapter 自动把 Replicator 响应适配为当前 Actor 的私有 Command
    DistributedData.withReplicatorMessageAdapter[Command, PNCounter] { counterReplicator =>
      DistributedData.withReplicatorMessageAdapter[Command, LWWMap[String, Long]] { mapReplicator =>

        // 实时订阅全局活跃槽位变化，零轮询同步本地缓存！
        counterReplicator.subscribe(ActiveSlotsKey, CounterChanged.apply)

        def running(cachedSlots: BigInt): Behavior[Command] =
          Behaviors.receiveMessage {
            case AcquireSlot(replyTo) =>
              if (cachedSlots >= maxGlobalSlots) {
                replyTo ! false
                Behaviors.same
              } else {
                // 使用 WriteMajority 确保跨节点严格感知最新槽位占用
                counterReplicator.askUpdate(
                  askReplyTo =>
                    Replicator.Update(
                      ActiveSlotsKey,
                      PNCounter.empty,
                      Replicator.WriteMajority(timeout = 3.seconds),
                      askReplyTo
                    )(_.increment(1)),
                  CounterUpdated.apply
                )
                replyTo ! true
                running(cachedSlots + 1)
              }

            case ReleaseSlot =>
              counterReplicator.askUpdate(
                askReplyTo =>
                  Replicator.Update(
                    ActiveSlotsKey,
                    PNCounter.empty,
                    Replicator.WriteLocal, // 释放槽位允许本地极速提交 + 异步 Gossip
                    askReplyTo
                  )(_.decrement(1)),
                CounterUpdated.apply
              )
              Behaviors.same

            case UpdateRateLimit(table, maxRows) =>
              mapReplicator.askUpdate(
                askReplyTo =>
                  Replicator.Update(
                    RateLimitKey,
                    LWWMap.empty[String, Long],
                    Replicator.WriteMajority(timeout = 3.seconds),
                    askReplyTo
                  )(_ :+ (table -> maxRows)),
                RateMapUpdated.apply
              )
              Behaviors.same

            case CounterChanged(c @ Replicator.Changed(ActiveSlotsKey)) =>
              val latest = c.get(ActiveSlotsKey).value
              ctx.log.debug("Global active snapshot slots synced via Gossip: {}", latest)
              running(latest)

            case CounterUpdated(_: Replicator.UpdateSuccess[_]) =>
              Behaviors.same

            case CounterUpdated(other) =>
              ctx.log.warn("PNCounter update did not reach quorum: {}", other)
              Behaviors.same

            case RateMapUpdated(_) =>
              Behaviors.same
          }

        running(cachedSlots = BigInt(0))
      }
    }
  }
}
```

### 3.4 DData 生产避坑铁律与 Pruning（垃圾回收）机制

DData 极其好用，但也是新手最容易误用成“分布式 Redis 替代品”从而拖垮整个集群的重灾区。上线前必须牢记以下三条硬红线：

1. **绝不能存大对象或海量业务记录（内存 + 带宽双重爆炸）**：
   - DData 是**全量全员复制**的——你往 DData 里塞的每一个 Key，都会常驻集群**每一台参与节点的 JVM 堆内存中**！总量务必控制在**几千至数万条小元数据以内**；
   - 虽然 Pekko 1.x 默认支持 **Delta-CRDT**（平时 Gossip 只发极小的增量差值 `Delta`），但每当有新节点加入集群、或某节点闪断重连时，DData 仍必须把完整的 CRDT 快照序列化后塞进 Artery 帧发送！如果单个 `ORMap` 塞进几万条大 Value 导致快照超过 Artery 的 `maximum-frame-size`（默认 `256 KiB`），整个 DData Gossip 会持续报 `OversizedPayloadException` 直接瘫痪！
   - **最佳实践**：遇到稍微偏大的集合，务必按哈希分拆成多个顶层 Key（例如把 1 个万级大 `ORMap` 拆成 64 个小 `ORMap` 分桶：`bucket-0 .. bucket-63`），让 Gossip 按单 Key 粒度分批扩散。

2. **警惕无界随机 Key 造成的墓碑（Tombstone）与元数据膨胀**：
   - 为了防止网络分区恢复后被删除的旧数据复活，`ORSet` 和 `ORMap` 内部会为每个曾写入过的集群节点维护版本向量（Version Vector）以及删除上下文（Dot Context）；
   - **严禁把无限增长的随机 UUID、订单号或时间戳作为 `ORMap` / `LWWMap` 的 Key 不断插入再删除**！否则即便 Map 里的活跃元素只有 10 个，其底层残留的元数据与墓碑也会持续膨胀直至吃干内存。

3. **理解并正确配置 Removed Node Pruning（离线节点垃圾回收）**：
   - 随着 K8s Pod 天天滚动发布重启，每个新 Pod 都有全新的 `UniqueAddress(IP, UID)`，如果不加清理，`GCounter` / `PNCounter` / `ORSet` 内部为历史死掉的 Pod 留下的向量槽位会越积越多；
   - Pekko DData 内置了自动 **Pruning 机制**：集群最老节点每隔 `pruning-interval`（默认 `120s`）扫描已 `Removed` 的旧节点，将其在所有 CRDT 中的向量分量无损折叠合并进一个存活节点里，并在等待 `max-pruning-dissemination`（默认 `300s`，确保全网都已同步折叠结果）后彻底回收旧节点槽位！
   - **唯一前提**：Pruning 只有在集群**处于收敛态（无 `Unreachable` 节点）**时才会执行——这再次印证了第五篇强调的：**务必开启 SBR，绝不让死节点长期滞留阻塞集群收敛！**

---

## 小结：四大分布式模式选型全景速查

把本篇的四大集群高级原语放到同一张架构决策表里，日常系统设计即可一秒落定：

| 业务需求特征 | 首选原语 | 核心避坑点 |
| --- | --- | --- |
| 百万级按实体 ID 隔离的状态机、并发写同一实体需绝对串行 | **`Cluster Sharding`** | 规划好 `number-of-shards`（约最大节点数×10）上线永不乱改；必用 `Passivate` 防竞态；慎开 `remember-entities` |
| 全集群全局唯一协调决策者（低频控制面） | **`Cluster Singleton`** | 绝不放高频热路径；业务必须容忍宕机 SBR 期间 ~20s 不可用空窗 |
| 固定 $N$ 个永不停止的分区后台流式/定时守护任务 | **`ShardedDaemonProcess`** | 指定 `role` 与 `stopMessage` 优雅排空；完美替代 `remember-entities` |
| 亚毫秒本地直读、无锁多主写入的小规模控制面元数据 | **`Distributed Data (CRDT)`** | 严控总规模（万条以内）并按桶拆 Key；警惕 `LWWMap` 时钟漂移与无限随机 Key 墓碑膨胀 |

现在我们已经把分布式实体安全地分布到了整个集群，还能用钝化机制随时把冷实体从内存换出、用再均衡随时把热实体迁到新机器。但核心问题来了：**当一个 Sharding 实体被钝化停机、跨节点迁移，甚至整座机房断电重启时，它的业务状态究竟该如何高性能持久化落盘，又如何支持审计溯源与读写分离（CQRS）？** 下一篇我们将深入 **Pekko Persistence 与 CQRS 体系**——见[第七篇：Pekko Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md)。
