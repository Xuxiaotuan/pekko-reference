# Apache Pekko 实战（二）：Pekko Cluster、角色隔离与分布式协调——Singleton、Receptionist 与 DData CRDT

作者：xuyinyin
[教材目录](README.md) · [第一篇：Typed Actor 范式](01-pekko-typed-actor-paradigm.md) · [第二篇：Cluster 与 DData CRDT](02-pekko-cluster-ddata-coordination.md) · [第三篇：Cluster Sharding 万级治理](03-pekko-cluster-sharding-scale.md) · [第四篇：Persistence 持久化演进](04-pekko-persistence-event-to-durable.md) · [第五篇：Streams、Artery 与测试](05-pekko-streams-artery-testing.md)

单机 Actor 跑稳之后，Pekko 真正的威力在于 **Pekko Cluster**——不需要引入 ZooKeeper 或 etcd，JVM 节点之间就能靠 Gossip 协议自动组网、发现服务、选举全局单例，甚至直接同步内存里的分布式数据结构（CRDT）。

但 Pekko Cluster 也不是魔法，盲目乱用 `ClusterSingleton` 或 Gossip 反而会在故障切换时慢得让人怀疑人生。这一篇结合本仓真实的 K8s 双角色集群代码，讲透 **多角色拓扑、K8s Cluster Bootstrap、`Receptionist`、`ShardedDaemonProcess`、Distributed Data (`LWWMap` / `PNCounter`)**，并复盘一条极少有人提起的架构反例：**为什么我们在高可用主备切换里亲手弃用了 Cluster Sharding + Gossip**。

---

## 1 多角色集群与 K8s 自动组网（Cluster Bootstrap）

在一个真实分布式系统里，不同节点的硬件配额和依赖库往往完全不同。Pekko Cluster 原生支持给节点打 **角色标签（`pekko.cluster.roles`）**，让不同职责的 Pod 共处同一个逻辑集群，却只加载自己需要的 JAR 与 Actor：

```mermaid
flowchart LR
    subgraph K8S["Kubernetes Headless Service (pekko-cdc-cluster)"]
        subgraph CAP["role = capture (仅携带 Debezium + Pekko HTTP)"]
            C1["Capture Pod 1 (Active)<br/>:8080 HTTP / :2551 Artery / :8558 Mgmt"]
            C2["Capture Pod 2 (Standby)<br/>:8080 HTTP / :2551 Artery / :8558 Mgmt"]
        end
        subgraph WRK["role = worker (0 HTTP / 0 Debezium)"]
            W1["Worker Pod 1<br/>ShardedDaemon / TableActor / ChunkWorker"]
            W2["Worker Pod 2<br/>TableActor / ChunkWorker"]
        end
    end
    C1 <-->|"Artery TCP :2551<br/>Gossip + DData + Push"| W1
    C1 <-->|"Artery TCP :2551"| W2
    C2 <-->|"Artery TCP :2551"| W1
```

在 Kubernetes 中不要硬编码 `seed-nodes` IP（Pod 重建 IP 就变了），本仓统一采用 **Pekko Management + Cluster Bootstrap + Kubernetes API Discovery**（见 [`application-cdc-runtime.conf`](../../../support/deploy/kubernetes/cdc-runtime/application-cdc-runtime.conf) 与 [`WorkerGuardian.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/WorkerGuardian.scala#L120-L125)）：

```scala
// WorkerGuardian.scala —— 两行代码开启 K8s 零静态 IP 自动组网
PekkoManagement(ctx.system).start()
if (bootstrapEnabled) {
  ClusterBootstrap(ctx.system).start()
}
```

> **K8s 组网避坑铁律（详见测试 `ClusterDiscoverySymmetrySpec`）**：
> `role=capture` 和 `role=worker` 必须通过**同一个共享 Headless Service 名**（同时选中两种角色 Pod 的 Label Selector）执行发现！如果 Capture 只发现 Capture、Worker 只发现 Worker，两群节点会各自形成孤岛脑裂集群，永远连不上彼此。

---

## 2 `Receptionist`：去中心化的集群服务发现

当集群有 `N` 个 Worker Pod（而且 K8s HPA 随时在扩缩容），Capture 怎么找到此刻所有存活的快照工作节点或 WAL 副本节点？

答案不是写死地址，也不是查数据库注册表，而是 Pekko Typed 内置的 **`Receptionist`**（基于集群 Gossip 同步的强类型服务黄页）：

1. **服务提供方注册自己**（如 [`SnapshotChunkWorker.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotChunkWorker.scala)、[`CaptureRingBuffer.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ring/CaptureRingBuffer.scala) 中的 `CaptureRingResponder`、[`PekkoWalReplicationActor.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalReplicationActor.scala)）：
   ```scala
   val Key: ServiceKey[Command] = ServiceKey[Command]("pekko-cdc-capture-ring-" + captureId)
   // 注册：节点宕机时 Receptionist 会自动通过 DeathWatch 摘除该 ActorRef！
   ctx.system.receptionist ! Receptionist.Register(Key, ctx.self)
   ```
2. **服务消费方订阅或按需拉取**：
   ```scala
   // 订阅模式：集群每次增删节点，自动推一份最新的 Set[ActorRef[Command]] 过来
   ctx.system.receptionist ! Receptionist.Subscribe(Key, listingAdapter)
   ```

> **本仓踩过的真实生产坑（P0-3 Active-Leader-Only 注册）**：
> 我们的 Capture 有 2 个 Pod（1 Active + 1 Standby），早期两个 Pod 一启动就把自己的 `CaptureRingResponder` 注册进了同一个 `ServiceKey`。结果 Worker 发补洞请求时，50% 概率路由到了空环的 Standby Pod 返回 `GapMiss`！
> **修复范式**：`CaptureRingResponder` 启动时设 `startRegistered = false`，仅当本节点赢得租约成为 Active Leader 收到 `SetLeaderActive(true)` 时才发 `Receptionist.Register`，卸任时立刻发 `Receptionist.Deregister`！**记住：主备型服务绝不要在 Standby 节点上无条件注册共享 `ServiceKey`。**

---

## 3 `ClusterSingleton` vs `ShardedDaemonProcess`：全局后台任务的演进

很多业务需要“全集群只跑一份（或 `P` 份）”的后台巡检任务。Pekko 提供两代原语：

1. **`ClusterSingleton`**：保证全集群在最老节点上**最多运行 1 个实例**（本仓用于 [`HotShardLoadBalancer.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/HotShardLoadBalancer.scala) 热点分片决策器，因为全局迁移规划天然需要单一视角）。
   - **局限**：如果后台任务要扫描 `10,000` 张表，单点 Singleton 的扫描带宽会被卡死在一台机器上。
2. **`ShardedDaemonProcess`**：把一个后台常驻守护任务水平切分为 `N` 个独立分区（`0 .. N-1`），自动均匀分散到集群所有 `role=worker` 节点上，节点宕机自动拉起缺失分区！看本仓 [`ShardedDaemonTaskActivator.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/ShardedDaemonTaskActivator.scala)：

```scala
// ShardedDaemonTaskActivator.scala —— 把单点巡检平滑水平拆成 N 个独立守护分区
ShardedDaemonProcess(system).init(
  name = "cdc-task-activator-daemon",
  numberOfInstances = numberOfPartitions, // 由 CdcV2FeatureFlags.activatorDaemonPartitions 控制
  behaviorFactory = partitionIdx =>
    partitionBehavior(partitionIdx, numberOfPartitions, pollInterval, runPartition),
  settings = ShardedDaemonProcessSettings(system).withRole("worker"),
  stopMessage = Some(Stop)
)
```

> **实战选型口诀**：需要全局唯一决策权（如全局热点调度器）用 `ClusterSingleton`；需要高吞吐、可按哈希取模水平分片的后台巡检/消费进程，优先用 `ShardedDaemonProcess`！

---

## 4 Pekko Distributed Data（CRDT）：零 SQL 轮询的内存级状态同步

在早期版本里，集群里 4 个 Pod 每隔 2 秒就把自己的堆内存、线程数、活跃实体数 `INSERT ... ON DUPLICATE KEY UPDATE` 写进状态 MySQL，控制台再不停 `SELECT` 聚合——白白消耗数据库连接。

Pekko 内置了 **Distributed Data（基于无冲突复制数据类型 CRDT 的最终一致内存同步）**，本仓落地了两个极具代表性的真实场景：

### 4.1 `LWWMap`（最后写入胜出映射）：集群心跳与动态 QoS 广播
看 [`CdcClusterStateCache.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcClusterStateCache.scala) 的精炼写法——用 `Replicator.Subscribe` 把远端节点 Gossip 来的心跳实时更新到本地无锁 `@volatile` 读视图，HTTP 查询 `/api/v1/cdc-cluster` 变成纯内存 `O(nodes)` 纳秒读取：

```scala
// CdcClusterStateCache.scala —— LWWMap 写入 + 订阅 + 节点下线自动摘除
DistributedData.withReplicatorMessageAdapter[Command, LWWMap[String, CdcNodeHeartbeat]] { replicator =>
  implicit val selfNode: SelfUniqueAddress = DistributedData(ctx.system).selfUniqueAddress
  replicator.subscribe(CacheKey, InternalSubscribeChanged.apply)

  // 订阅 ClusterEvent.MemberRemoved：Pod 宕机移出集群时自动清理僵尸条目
  Cluster(ctx.system).subscriptions ! Subscribe(memberAdapter, classOf[MemberRemoved])

  Behaviors.receiveMessage {
    case UpsertNode(hb) =>
      replicator.askUpdate(
        askReplyTo => Replicator.Update(CacheKey, LWWMap.empty, Replicator.WriteLocal, askReplyTo)(
          _.put(selfNode, hb.nodeId, hb)),
        InternalUpdateAck.apply)
      Behaviors.same
  }
}
```

同样地，[`CdcQosStateCache.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcQosStateCache.scala) 也用 `LWWMap` 实现毫秒级全集群限速策略热广播（Capture 改一条 QoS，全集群 Worker 瞬间生效）。

### 4.2 `PNCounter`（可增可减分布式计数器）：全局快照并发槽位
[`CdcSnapshotSlotCounter.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcSnapshotSlotCounter.scala) 使用 `PNCounter` 跨多台 Worker 节点追踪全局正在并发扫描全量快照的槽位数，避免扩容后多个 Worker 同时把源库打垮。

> **CRDT 使用边界警示（千万别用错！）**：
> Distributed Data 是 **AP（最终一致）**，**绝不能**用来做严格互斥锁（比如“绝不允许两个节点同时连 MySQL 写共享日志”）！它最适合的是**心跳遥测、动态配置广播、软配额计数**这类允许亚秒级短暂偏差的场景。

---

## 5 黄金反例课：什么时候**不该**用 Cluster Sharding / Gossip？

学框架最值钱的不是“什么都往里套”，而是知道边界在哪。

最初我们的 Capture 主备切换是靠 `ClusterSharding` 托管一个单实体 `CaptureDomainActor`：理论上主 Pod 挂了，Sharding 会自动在备 Pod 拉起它。但实机 `SIGKILL` 混沌测试一跑，**光等 Gossip 判定旧节点失联并摘除成员就白白耗掉了 `~2.1 s`，且备 Pod 在此之前根本没有实体、连连接池都没预热**！

于是我们在 [`LocalCaptureDomains.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) 果断放弃了用 Sharding 管 Capture 主备，改为：**每个 Capture Pod 本地都常驻一个普通 Actor，自带预热好的连接池，直接按 `200 ms` 探针竞争数据库 `2 s` TTL 租约 + `FencedJdbc` 纪元围栏**。结果租约接管耗时直接从数秒压到了 **`245 ~ 466 ms`**！

**给所有 Pekko 学习者的核心判断公式**：
- **容忍秒级故障检测、实体数量成千上万**（如 10,000 张同步表）→ 无脑上 **`ClusterSharding`**；
- **强互斥单写者（CP）+ 要求亚秒级切换**（如全局唯一 Binlog 捕获主节点）→ 用 **本地常驻 Actor + 外部租约/纪元围栏**，不要把强一致互斥交给 AP 的 Gossip！

---

## 6 动手实验

```bash
# 1. 运行 Pekko 原生集群 CRDT (LWWMap / PNCounter) 与遥测 Actor 测试
sbt "pekko-cdc-worker/testOnly cn.xuyinyin.magic.cdc.worker.stream.PekkoNativeCdcSpec"

# 2. 运行 ShardedDaemonProcess 多分区守护巡检测试
sbt "pekko-cdc-worker/testOnly cn.xuyinyin.magic.cdc.worker.cluster.ShardedDaemonTaskActivatorSpec"
```

**思考练习**：打开 [`CdcClusterStateCache.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcClusterStateCache.scala)，看看为什么 `UpsertNode` 选用的是 `Replicator.WriteLocal` 而不是 `Replicator.WriteMajority`？如果在 `WriteMajority` 下恰好一个节点发生短时网络抖动，会对心跳上报产生什么影响？

集群与协调机制打通后，下一篇进入 Pekko 最具杀伤力的武器——如何用 Cluster Sharding 优雅治理上万个实体，做到空闲 `0 B` 堆内存、零唤醒监控与热点自动搬家——见[第三篇：Pekko Cluster Sharding 万级实体治理](03-pekko-cluster-sharding-scale.md)。
