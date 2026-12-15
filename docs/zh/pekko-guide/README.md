# 用生产级 CDC 项目学透 Apache Pekko：五篇实战源码教材

作者：xuyinyin · [中文文档总览](../README.md) · [Pekko CDC 内核剖析系列](../articles/README.md) · [五模块架构指南](../../guide/architecture.md)

学 **Apache Pekko**（原 Akka 开源继任者）最大的痛点，从来不是“写不出一个 `HelloWorld` Actor”，而是看完官方购物车示例之后，依然不知道：**真实生产系统里的阻塞 JDBC 怎么不把 Dispatcher 拖死？上万个分片实体怎么做到空闲 0 堆内存还不被监控接口误唤醒？什么时候该用 `ClusterSharding`，什么时候反而必须放弃它？`EventSourcedBehavior` 改包名为什么会让历史数据崩盘？自定义 Artery `ByteBufferSerializer` 为什么在 Linux x86/ARM64 上会莫名 OOM？**

本系列五篇教材完全脱胎于开源项目 **`pekko-reference`**（Scala 2.13 · Java 17 · **Apache Pekko 1.1.3** · 5 模块无环分层 · **546 条自动化测试全绿**）。与偏重数据库协议的[《Pekko CDC 内核剖析（五篇）》](../articles/README.md)不同，本系列刻意**剥离 MySQL Binlog 与 InnoDB 细节，把镜头 100% 聚焦在 Apache Pekko 框架本身**——每一章都遵循 **「核心概念图解 → 真实生产源码逐段拆解 → 我们踩穿过的生产反例与铁律 → 一条 `sbt testOnly` 就能跑的动手实验」** 四段式结构，带你把 Pekko 全家桶一次学透。

---

## Pekko 能力全景地图（与本仓源码一一对应）

```mermaid
flowchart TB
    subgraph L1["第一篇：Pekko Typed 响应式内核"]
        A1["Behaviors.setup / receiveMessage<br/>纯函数 9 态 FSM (TableActor)"]
        A2["Behaviors.withTimers / withStash<br/>零 ScheduledExecutorService"]
        A3["context.pipeToSelf + 独立阻塞池<br/>SupervisorStrategy.restartWithBackoff"]
    end

    subgraph L2["第二篇：Pekko Cluster 与分布式协调"]
        B1["多角色拓扑 (role=capture / worker)<br/>ClusterBootstrap (K8s API)"]
        B2["ClusterSingleton / ShardedDaemonProcess<br/>Receptionist 动态服务发现"]
        B3["Distributed Data CRDT<br/>LWWMap 心跳缓存 + PNCounter 并发槽"]
    end

    subgraph L3["第三篇：Cluster Sharding 万级实体治理"]
        C1["100 分片路由 + Passivate 0 堆卸载"]
        C2["GetClusterShardingStats 零唤醒内省"]
        C3["ExternalShardAllocationStrategy<br/>HotShardLoadBalancer 热点再均衡"]
    end

    subgraph L4["第四篇：Pekko Persistence 状态持久化"]
        D1["EventSourcedBehavior + RetentionCriteria"]
        D2["Pekko 1.1 DurableStateBehavior<br/>单行 revision CAS + legacyLoader 迁移"]
    end

    subgraph L5["第五篇：Streams、Artery 线协议与测试"]
        E1["自定义 GraphStage 背压 + KillSwitch"]
        E2["WorkPullingProducerController / StreamRefs"]
        E3["ByteBufferSerializer (大端序防坑)<br/>ActorTestKit / PersistenceTestKit"]
    end

    L1 --> L2 --> L3 --> L4 --> L5
```

---

## 五篇目录与学习路径

| 篇目 | 学习目标（学完能做什么） | 对应真实生产源码 | 配套动手实验命令 |
| --- | --- | --- | --- |
| **[第一篇：Pekko Typed 响应式编程范式——告别锁、线程泄露与阻塞 Dispatcher](01-pekko-typed-actor-paradigm.md)** | 掌握不可变 `Behavior` 状态机、`withTimers`、`withStash`、`pipeToSelf` 与阻塞池隔离，彻底写出线程安全的 Typed Actor | [`TableActor.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala) · [`CaptureGuardian.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/cluster/CaptureGuardian.scala) · [`WorkerGuardian.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/WorkerGuardian.scala) | `sbt "pekko-cdc-worker/testOnly *TableActorAsyncMaterializeSpec"` |
| **[第二篇：Pekko Cluster、角色隔离与分布式协调——Singleton、Receptionist 与 DData CRDT](02-pekko-cluster-ddata-coordination.md)** | 掌握多角色集群组网、K8s Bootstrap、`ClusterSingleton`、`ShardedDaemonProcess`、`Receptionist` 与 `LWWMap / PNCounter` CRDT；**学会判断何时不该用 Gossip** | [`LocalCaptureDomains.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) · [`CdcClusterStateCache.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcClusterStateCache.scala) · [`CdcSnapshotSlotCounter.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcSnapshotSlotCounter.scala) · [`ShardedDaemonTaskActivator.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/ShardedDaemonTaskActivator.scala) | `sbt "pekko-cdc-worker/testOnly *PekkoNativeCdcSpec *ShardedDaemonTaskActivatorSpec"` |
| **[第三篇：Pekko Cluster Sharding 万级实体治理——钝化、零唤醒内省与热点再均衡](03-pekko-cluster-sharding-scale.md)** | 掌握万级实体 0 堆钝化、冷唤醒 `Stash` 竞态治理、不惊醒冷实体的分片内省，以及 `ExternalShardAllocationStrategy` 吞吐感知调度 | [`TableCdcSharding.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcSharding.scala) · [`CdcActorDetailInspector.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcActorDetailInspector.scala) · [`HotShardLoadBalancer.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/HotShardLoadBalancer.scala) | `sbt "pekko-cdc-worker/testOnly *HotShardLoadBalancerSpec *TableActorAsyncMaterializeSpec"` |
| **[第四篇：Pekko Persistence 状态持久化演进——从 `EventSourcedBehavior` 到 `DurableStateBehavior`](04-pekko-persistence-event-to-durable.md)** | 掌握事件溯源与快照裁剪、Pekko 1.1 单行 `DurableStateBehavior`、序列化 Manifest 演进红线，以及从旧模式平滑双读迁移 | [`BootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala) · [`DurableStateBootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala) · [`MonotonicRevisionFence.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/MonotonicRevisionFence.scala) | `sbt "pekko-cdc-common/testOnly *DurableStateBootstrapJournalSpec"` |
| **[第五篇：Pekko Streams、Artery 定制零拷贝协议与工程测试体系](05-pekko-streams-artery-testing.md)** | 掌握手写背压 `GraphStage`、`WorkPullingProducerController`、`StreamRefs` 跨节点流传输、定制 `ByteBufferSerializer`（大端序防坑）与全套 TestKit 实战 | [`CaptureTableGraphAccess.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala) · [`SnapshotWorkPullingCoordinator.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotWorkPullingCoordinator.scala) · [`CdcBinaryWireSerializer.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala) · [`PekkoWalReplicationActor.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalReplicationActor.scala) | `sbt "pekko-cdc-storage/testOnly *CdcBinaryWireSerializerSpec *PekkoWalQuorumAndCatchUpSpec" "pekko-cdc-worker/testOnly *SnapshotWorkPullingSpec"` |

---

## 环境准备与前置说明

1. **前置基础**：具备基本 Scala 语法（`case class`、`sealed trait`、模式匹配、`Future`）即可流畅阅读；不需要提前掌握 MySQL Binlog 协议。
2. **本地一键跑通验证**：
   ```bash
   # 全仓 5 模块编译 + 运行全部 546 条零外部依赖测试（无需提前安装 MySQL 或 K8s！）
   sbt -batch 'Test / compile' testAll
   ```
3. **如何配合阅读**：建议先按顺序精读本系列 5 篇吃透 Pekko 编程范式，再回头读[《Pekko CDC 内核剖析（五篇）》](../articles/README.md)看这些原语如何组合成完整的分布式数据复制内核。
