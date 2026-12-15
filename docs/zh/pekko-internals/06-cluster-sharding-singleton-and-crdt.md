# Apache Pekko 原理与架构精讲（六）：集群高级模式——Cluster Sharding、Singleton、ShardedDaemon 与 Distributed Data (CRDT)

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

有了第五篇的 Pekko Cluster 成员管理与防脑裂底座之后，Pekko 在其上提供了四套几乎开箱即用的**分布式有状态架构模式**：
1. **Cluster Sharding**：把百万级业务实体（订单、设备、同步表）透明分片分布到整个集群；
2. **Cluster Singleton**：在全集群保证某个协调者“最多只有 1 个实例”；
3. **ShardedDaemonProcess**：在全集群常驻运行 `N` 个永不停止的分区后台守护进程；
4. **Distributed Data（CRDT）**：无锁、亚毫秒级内存状态广播与多主写入。

这一篇彻底拆透这四大模式的内部工作原理、数学基础与工程雷区。

---

## 1 Cluster Sharding 内部四层架构与消息寻址全过程

很多开发者会用 `ClusterSharding(system).entityRefFor(TypeKey, id) ! msg`，却不清楚第一条消息发出去时背后到底发生了什么。Cluster Sharding 内部由四个角色精密协作：

```mermaid
sequenceDiagram
    participant Caller as 调用方 (Node A)
    participant RegA as ShardRegion (Node A)
    participant Coord as ShardCoordinator (Singleton on Oldest)
    participant RegB as ShardRegion (Node B)
    participant Shard as Shard #42 (Node B)
    participant Ent as Entity("order-99")

    Caller->>RegA: ShardingEnvelope("order-99", Pay)
    Note over RegA: 1. 计算 shardId = hash("order-99") % 100 = 42<br/>2. 本地路由表无 #42, 暂存进 buffer
    RegA->>Coord: GetShardHome(shardId = 42)
    Coord-->>RegA: ShardHome(42, home = RegB)
    Note over RegA: 缓存 42 -> RegB, 取出 buffer 转发!
    RegA->>RegB: ShardingEnvelope("order-99", Pay)
    RegB->>Shard: 投递给 Shard #42
    Note over Shard: 若 "order-99" 未激活, 按需 spawn!
    Shard->>Ent: Pay
```

1. **`ShardCoordinator`（运行在最老节点上的 ClusterSingleton）**：只管“**哪个 Shard 归哪台 `ShardRegion` 管**”的映射表（例如 `Shard #42 -> Node B`），**绝不经手业务消息体**！即使 `ShardCoordinator` 临时迁移，各节点本地缓存的路由表依然能照常高速收发消息；
2. **`ShardRegion`（每个节点一个，非宿主角色为 Proxy）**：收到 `ShardingEnvelope(entityId, msg)` 后，用 `MessageExtractor` 算出 `shardId`；若本地缓存已有目标 `ShardRegion` 地址就直接经 Artery 发出，否则向 `ShardCoordinator` 问一次 `GetShardHome` 并缓存；
3. **`Shard`（负责管理分片内所有已激活的 `Entity`）**：按需懒加载实体、负责两阶段 `Passivate` 缓冲防丢消息、以及分片迁移时的优雅交接（Handoff）；
4. **`Entity`（真正的业务 Actor）**：按 `entityId` 全局唯一，空闲超时可安全卸载回 `0 B` 堆内存。

### 1.1 Sharding 设计的四个关键工程决策
- **分片数（`number-of-shards`）**：**一经上线绝不可轻易修改**（修改会改变所有实体的哈希归属），官方经验值为 **`最大预期节点数 × 10`**（例如计划最多扩到 10 台，就设 `100`）；
- **钝化（`Passivation`）**：通过 `passivate-idle-entity-after = 30m`（或实体内部主动发 `ClusterSharding.Passivate(ctx.self)`）自动卸载闲置实体，配合 `.withStopMessage(MyStop)` 优雅释放资源；
- **记住实体（`remember-entities = on/off`）**：
  - 默认 `off`（推荐）：节点宕机后，实体保持休眠，等下一条发往它的消息到达时自动在新节点按需拉起；
  - 开启 `on`：分片迁移后，框架会立刻把该分片内曾经活着的所有实体全部主动拉起（仅适合需要主动发定时心跳的少量实体，万级实体慎开！）；
- **分片再均衡策略**：默认 `LeastShardAllocationStrategy` 只按分片个数均分；遇到业务流量二八偏斜时，可切换 **`ExternalShardAllocationStrategy`**（详见本仓 `HotShardLoadBalancer` 实战）实现按吞吐量 `rows/s` 动态搬迁热分片！

---

## 2 `ClusterSingleton` vs `ShardedDaemonProcess`

### 2.1 `ClusterSingleton` 的真实代价：交接空窗期
`ClusterSingleton` 永远把唯一实例运行在集群**最老的存活节点（Oldest Member）**上，并对外提供一个始终不变的 `ClusterSingletonProxy` 引用。

**必须警惕它的两个天然特性**：
1. **存在几秒钟的迁移空窗期**：当最老节点发生 `SIGKILL` 宕机时，必须先等 Phi Accrual 发现失联 + SBR 裁决 `Down` + 集群收敛，次老节点才会拉起新单例——**在这几秒内发往 Proxy 的消息会被缓存在固定大小缓冲队列里，超时则丢弃**；
2. **滚动升级抖动**：如果先重启最老节点，每次发布都会触发一次单例搬家；在 K8s StatefulSet 中按逆序更新或把 Singleton 逻辑做成幂等轻量协调者可大幅减轻影响。

### 2.2 `ShardedDaemonProcess`：永不停歇的 `P` 分区常驻守护进程
如果你需要全集群始终运行 `P` 个（比如 8 个）常驻后台消费者（消费 8 个 Kafka 分区、或扫描 8 个哈希桶任务表），`ShardedDaemonProcess` 结合了 Sharding 的均匀分布与自动拉起能力：
- 内部基于 `ClusterSharding` 的 `keep-alive` 探针，定期确认 `0 .. P-1` 号实例全部存活；
- 某台 Pod 挂掉后，缺失的分区号自动在健康节点上复活；新增 Pod 时自动再均衡分摊分区！

---

## 3 Distributed Data（CRDT）：无锁最终一致的数学之美

传统分布式缓存多主同时写同一个 Key 时一定会冲突。**CRDT（Conflict-free Replicated Data Type，无冲突复制数据类型）** 依靠数学上的 **有界并半格（Join-Semilattice）** 性质，保证任意两个副本的状态合并函数 $\sqcup$ 满足三条代数定律：
- **结合律**：$(A \sqcup B) \sqcup C = A \sqcup (B \sqcup C)$
- **交换律**：$A \sqcup B = B \sqcup A$
- **幂等律**：$A \sqcup A = A$

只要满足这三条定律，**不管网络乱序、丢包还是重复投递 Gossip，所有副本最终必然收敛到数学上完全一致的状态，全程无需分布式锁或 Raft 选主！**

### 3.1 Pekko 内置五大常用 CRDT 类型
| CRDT 类型 | 语义与合并规则 | 典型场景 |
| --- | --- | --- |
| **`GCounter`** | 只增计数器（按节点存分量，合并取每节点 `max`） | 全集群累计请求数、累计处理行数 |
| **`PNCounter`** | 可增可减计数器（内部拆成两个 `GCounter`：增池减减池） | 全集群当前活跃并发槽位数（如本仓 `CdcSnapshotSlotCounter`） |
| **`GSet` / `ORSet`** | 只增集合 / 可增删观测移除集合（Observed-Remove Set，同刻增删并发时“增胜出”） | 全集群在线会话集合、动态黑名单 |
| **`LWWRegister` / `LWWMap`** | 最后写入胜出寄存器/键值映射（基于墙钟时间戳 + 节点地址破平） | 节点实时心跳遥测缓存、动态限速/开关热广播（如本仓 `CdcClusterStateCache`、`CdcQosStateCache`） |
| **`ORMultiMap`** | 一个 Key 对应一个 `ORSet` 的多值映射 | 集群订阅关系映射、标签倒排索引 |

### 3.2 读写一致性等级（按需权衡延迟与一致性）
每次调用 `Replicator.Update` 或 `Replicator.Get` 都可以独立指定一致性等级（完美落地 Dynamo 的 $R + W > N$ 模型）：
- **`WriteLocal` / `ReadLocal`**：亚毫秒级纯本地内存读写，后台 Gossip 异步扩散（心跳、监控指标首选）；
- **`WriteMajority` / `ReadMajority`**：等待超过半数节点确认，可容忍少数派宕机并保证强单调读；
- **`WriteAll` / `ReadAll`**：要求全员确认（任意 1 节点失联即超时，生产极少使用）。

> **CRDT 避坑铁律**：① DData 全部数据常驻集群**每个参与节点的 JVM 堆内存**里，总条目数应控制在几万条以内（绝不要当 Redis 存几千万用户数据！）；② 频繁增删 Key 的 `ORSet`/`LWWMap` 会留下墓碑（Tombstone）防止旧消息复活，不要把无限增长的随机 UUID 当 Map Key 永不清理！

---

## 小结

把这四大模式放进同一张坐标纸就无比清晰：
- **海量按 ID 隔离的有状态实体** → **`Cluster Sharding`**；
- **全集群唯一全局决策者** → **`Cluster Singleton`**；
- **固定 `P` 个永驻分区后台任务** → **`ShardedDaemonProcess`**；
- **亚毫秒内存共享、允许短暂最终一致的小规模元数据** → **`Distributed Data (CRDT)`**。

当 Sharding 实体在节点间迁来迁去、甚至整座机房断电重启时，它的状态怎么安全落盘又极速恢复？下一篇深入 **Pekko Persistence 与 CQRS 架构**——见[第七篇：Pekko Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md)。
