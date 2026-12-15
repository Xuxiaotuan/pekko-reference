# Apache Pekko 实战（三）：Pekko Cluster Sharding 万级实体治理——钝化、零唤醒内省与热点再均衡

作者：xuyinyin
[教材目录](README.md) · [第一篇：Typed Actor 范式](01-pekko-typed-actor-paradigm.md) · [第二篇：Cluster 与 DData CRDT](02-pekko-cluster-ddata-coordination.md) · [第三篇：Cluster Sharding 万级治理](03-pekko-cluster-sharding-scale.md) · [第四篇：Persistence 持久化演进](04-pekko-persistence-event-to-durable.md) · [第五篇：Streams、Artery 与测试](05-pekko-streams-artery-testing.md)

如果问“是什么让 Apache Pekko 在分布式状态服务领域几乎没有平替”，答案一定是 **Cluster Sharding（集群分片）**——它让你像查 `Map` 一样按 `entityId` 给集群里任意一台机器上的实体发消息，完全不用操心它此刻落在哪台 Pod、有没有被创建、扩容时怎么迁移。

但把实体的数量级从 Demo 里的 `10` 个拉到生产里的 **`10,000` 个** 时，新手一定会连续撞上三堵硬墙：
1. **内存墙**：10,000 个冷实体常驻内存怎么办？怎么安全 `Passivate`（钝化）？
2. **监控墙**：运维 UI 要展示 10,000 个实体的状态，直接 `entityRef.ask(Inspect)` 为什么瞬间把集群打爆？
3. **偏斜墙**：100 个分片里 2 个热分片吃满 90% 流量，默认按“分片数量均分”根本不管用怎么办？

这一篇全部用 [`TableCdcSharding.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcSharding.scala)、[`CdcActorDetailInspector.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcActorDetailInspector.scala) 与 [`HotShardLoadBalancer.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/HotShardLoadBalancer.scala) 的生产源码，逐个拆破。

---

## 1 Cluster Sharding 路由骨架：Entity、Shard 与 Proxy 模式

先看一张本仓真实的多角色分片通信图：

```mermaid
flowchart LR
    subgraph CAP["pekko-cdc-capture (role = capture)"]
        P["ClusterSharding Proxy<br/>(仅路由转发, 不承载任何 Entity)"]
    end
    subgraph WRK1["pekko-cdc-worker-1 (role = worker)"]
        SR1["ShardRegion (pekko-cdc-table)"]
        S0["Shard #0..49"]
        E1["TableActor(task-001) [HOT_IN_HEAP]"]
        SR1 --> S0 --> E1
    end
    subgraph WRK2["pekko-cdc-worker-2 (role = worker)"]
        SR2["ShardRegion (pekko-cdc-table)"]
        S1["Shard #50..99"]
        E2["TableActor(task-042) [HOT_IN_HEAP]"]
        SR2 --> S1 --> E2
    end
    P ==>|"Artery TCP :2551<br/>hash(entityId) % 100"| SR1
    P ==>|"Artery TCP :2551"| SR2
```

对应 [`TableCdcSharding.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcSharding.scala) 里的生产级初始化写法（短短 30 行藏着 4 个关键工程细节）：

```scala
// TableCdcSharding.scala —— 生产级 Cluster Sharding 初始化模板
val baseEntity = Entity(TypeKey) { entityContext =>
  val tableId    = entityContext.entityId
  val handingOff = new java.util.concurrent.atomic.AtomicBoolean(false)
  TableActor.shardedWithPolicy(
    tableId = tableId,
    shard = entityContext.shard, // ① 把 Shard 的 ActorRef 传进实体，供主动 Passivate 用！
    policy = TableActor.Policy(
      idlePassivateAfter = idlePassivateAfter,
      requestHandoff = () => handingOff.set(true), // ② 收到优雅停机消息时协作中止长任务
      ...
    ))
}.withStopMessage(TableActor.Passivate)            // ③ 定制优雅退出消息，替代粗暴 PoisonPill！

val roleConfigured = role.fold(baseEntity)(baseEntity.withRole) // ④ 严格限定只落在 role=worker 节点
val configured =
  if (useExternalAllocation)
    roleConfigured.withAllocationStrategy(ExternalShardAllocationStrategy(system, TypeKey.name))
  else roleConfigured
sharding.init(configured)
```

- **Capture 侧怎么发消息给 Worker 的实体？** Capture 节点调用 `ClusterSharding(system).init(Entity(TypeKey)(...).withRole("worker"))`——因为 Capture 自身角色是 `capture`，Pekko 自动把它初始化为 **零实体占用的 Sharding Proxy**，调 `sharding.entityRefFor(TypeKey, taskId) ! PushCompressedBatch(...)` 就能精准跨 Pod 投递！
- **分片数怎么选？** 官方经验法则是 **`预期最大节点数 × 10`**（本仓取 `100` 个分片，足够支撑到 10 个 Worker Pod 弹性扩容，同时元数据极轻）。

---

## 2 万级实体 0 堆内存的秘密：两阶段优雅钝化（`Passivate`）

如果一个冷表 30 分钟没人写，怎么让它从 JVM 堆彻底消失，同时**绝不能丢失正在飞往它路上的消息**？

**千万不要直接在实体里返回 `Behaviors.stopped`！**
如果实体一声不吭自己停掉了，而同一毫秒恰巧有新消息发进 `Shard` 队列里，这批消息就可能掉进 `DeadLetters` 丢失。

Pekko 规定的标准两阶段安全钝化协议是：
1. **实体申请钝化**：空闲定时器到期，实体向自己的父 `entityContext.shard` 发送 `ClusterSharding.Passivate(ctx.self)`；
2. **Shard 暂存缓冲并下发停机令**：Shard 收到后立刻停止向该实体派发新消息（把新来的消息安全缓存在 Shard 侧），并向实体回发我们在 `.withStopMessage(TableActor.Passivate)` 中注册的 `TableActor.Passivate`；
3. **实体清理资源并停止**：实体收到 `TableActor.Passivate` 后关闭 JDBC/Stream 句柄（顺手刷掉未提交的尾批进度），返回 `Behaviors.stopped`；
4. **若期间刚好来了新数据**：Shard 看到旧实体彻底停稳后，自动按新消息重新拉起一个全新的实体实例并无缝重放刚才缓冲的消息！

在我们的线上 `bigdata-lab`（`9,997` 张 `STREAMING` 表）上，这套机制让两台空闲 Worker Pod 的常驻实体数为 **`0`**, 堆内存仅 **`32 MiB` / `139 MiB`**；一旦写入到来，10 张冷表在 `1.547 s` 内自动唤醒收敛，无任何消息丢失。

---

## 3 踩坑实录一：冷唤醒时 `Stash` 与流启动的微秒级竞态

这是我们在 `10,000` 表域做千表冷唤醒压测时踩到的**最经典 Pekko Cluster Sharding 实战坑**：

- **现象**：1,000 张冷表是被 `PushCapturedGroups` 消息经 Sharding 自动唤醒的，但监控显示 `direct_push = 0 / log_poll = 1,000`，1,000 张表居然全都去查了数据库！
- **根因**：
  1. 实体处于 `idle` 态，收到唤醒消息 `PushCapturedGroups(seq=105)`，顺手 `stash.stash(msg)` 暂存起来，开始恢复流；
  2. 流恢复完毕调用 `runnableGraph.run()` → 下游立刻触发首次 `onPull()` → 看到内存队列为空 → **当场发出 1,000 个并发 SQL 查库请求**；
  3. 几微秒后实体才执行 `stash.unstashAll()` 把 `seq=105` 投递进内存队列——**晚了一步**！
- **通用解法（[`TableActor.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala)）**：
  在实体从冷态恢复（`recovering`）期间，**不要盲目丢进黑盒 `StashBuffer` 等 `.run()` 之后再释放**，而是显式收集进有界 `pendingWakePushes: Vector[PushedCaptureGroup]`，在构建下游状态/流时**作为初始种子参数 `initialPushed` 先预置好，再调用 `.run()`**！
- **收益**：同一环境下直推命中率直接从 **`0 / 1,000` 飙升至 `1,000 / 1,000`**，千表冷唤醒中位延迟骤降 **`39.8%`**！

---

## 4 踩坑实录二：绝对不能用 `entityRef.ask()` 去监控冷实体！（零唤醒内省）

在写控制台接口 `GET /api/v1/cdc-tasks/{id}/actor-detail` 时，几乎所有新手都会写出这行“集群杀手代码”：

```scala
// ❌ 反例：对冷实体直接 ask，会强制 Cluster Sharding 把它从 0 Heap 唤醒实例化！
val detailFuture = sharding.entityRefFor(TableCdcSharding.TypeKey, taskId).ask(InspectActor)
```

只要前端页面翻 10 页列表或监控脚本扫一遍 `10,000` 张表，你辛辛苦苦做的 `Passivate` 0 堆钝化会被监控接口瞬间全部惊醒，把 Worker JVM 堆直接打到 OOM！

**正确范式（[`CdcActorDetailInspector.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcActorDetailInspector.scala) 两阶段零唤醒内省）**：
1. **第一阶段：只问 `ShardRegion`，不碰实体**。发送 Pekko 内置的 `ShardRegion.GetShardRegionState` / `ClusterSharding.GetClusterShardingStats` 查询当前所有活跃分片中已物化的实体集合；
2. 如果目标 `taskId` **不在活跃实体集合里**：直接原地返回 `residency = "COLD_PASSIVATED", liveActor = null`，**0 次网络唤醒、0 字节堆分配**；
3. 仅当目标 `taskId` **确实已经活跃在堆内**时，才经 Artery TCP 发送 `InspectActor` 获取它的实时 `#UID`（从 `ctx.self.path.toSerializationFormat` 提取的纯公共 API）、当前 FSM 行为态与钝化倒计时！

---

## 5 热点分片治理：`ExternalShardAllocationStrategy` 与防抖规划器

Pekko 默认的 `LeastShardAllocationStrategy` 只看**每个节点上有几个分片（数量均分）**——但在真实业务里遵循二八定律：节点 A 上挂着 2 张每秒 5,000 行的超级大表，节点 B 上挂着 50 张几乎没流量的冷表，默认策略会认为“A 只有 2 个分片、B 有 50 个分片，应该把 B 的分片挪给 A”——**越帮越忙！**

Pekko 为此留了终极扩展口 **`ExternalShardAllocationStrategy`**。本仓在 [`HotShardLoadBalancer.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/HotShardLoadBalancer.scala) 中用约 160 行纯函数 + `ClusterSingleton` 实现了吞吐感知动态再均衡，并且内置了**四条工业级防抖（Anti-Thrashing）护栏**：

```scala
// HotShardLoadBalancer.scala —— 四重防抖纯函数规划器
// 1. 不均衡比例 >= 1.8x 且绝对吞吐差 >= 500 rows/s 才允许迁移
if (heaviestNode == lightestNode || ratio < policy.minImbalanceRatio || delta < policy.minAbsoluteDeltaRowsPerSec)
  keepGoing = false
else {
  // 2. 跳过正在全量快照的 bootstrapping 分片，且 120s 冷却期内禁止重复搬家
  // 3. 防过冲（Anti-Overshoot）：搬过去之后目标节点负载必须仍低于源节点剩余负载，杜绝乒乓震荡！
  val pickedIdx = candidates.indexWhere { s =>
    (minLoad + s.rowsPerSec) < (maxLoad - s.rowsPerSec * 0.2)
  }
  // 4. 每轮最多迁移 maxMigrationsPerCycle = 2 个分片，控制集群抖动半径
}
```

迁移决策确定后，只需调用 Pekko 原生 `ExternalShardAllocationClient.updateShardLocation(shardId, targetAddress)`，Cluster Sharding 就会通过我们在 §1 配置的 `withStopMessage(Passivate)` 优雅停止源节点实体、在目标节点无缝拉起！

> **为什么把 `planMigrations` 写成独立纯函数？**
> 这是 Pekko 工程极重要的一条测试心法：**把所有复杂决策逻辑抽离成无 Actor 依赖的纯函数**，几毫秒内就能把边界条件（乒乓防过冲、冷却锁、快照豁免、单轮上限）全部测死，Actor 只负责收心跳和调 `updateShardLocation`。

---

## 6 动手实验

```bash
# 1. 运行热点分片再均衡四重防抖单元测试（毫秒级）
sbt "pekko-cdc-worker/testOnly cn.xuyinyin.magic.cdc.worker.cluster.HotShardLoadBalancerSpec"

# 2. 运行冷唤醒异步物化与预置帧竞态回归测试
sbt "pekko-cdc-worker/testOnly cn.xuyinyin.magic.cdc.worker.stream.TableActorAsyncMaterializeSpec"
```

**思考练习**：翻开 [`TableCdcSharding.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcSharding.scala#L45-L55)，看看 `val handingOff = new AtomicBoolean(false)` 在分片迁移瞬间是如何与正在执行全量快照的长任务协作退出、避免新旧两个节点同时扫描同一张表的？

实体可以在集群里优雅休眠、零唤醒监控与自由迁移了，但迁移到新节点后它怎么记住自己干到哪一步了？下一篇我们彻底学透 **Pekko Persistence**——从 `EventSourcedBehavior` 到 Pekko 1.1 `DurableStateBehavior` 的演进与踩坑——见[第四篇：Pekko Persistence 状态持久化演进](04-pekko-persistence-event-to-durable.md)。
