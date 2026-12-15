# Apache Pekko 原理与架构精讲（八篇全集）

作者：xuyinyin · [中文文档总览](../README.md) · [Pekko 五篇实战源码教材](../pekko-guide/README.md) · [Pekko CDC 五篇内核剖析](../articles/README.md)

这是一套**系统讲解 Apache Pekko（1.1.x）核心原理、底层协议与工程架构**的八篇长文专栏。与侧重具体业务代码的[《Pekko 五篇实战源码教材》](../pekko-guide/README.md)不同，本系列不绑定任何特定数据库或业务领域，而是从**并发计算的本质**出发，把 Pekko 从单机 Actor 调度、网络传输引擎 Artery、去中心化集群 Gossip 与防脑裂、集群分片与 CRDT、事件溯源与持久状态，到背压流计算与生产调优的每一层机理彻底拆开讲透。

---

## 全系列知识架构图

```mermaid
flowchart TB
    subgraph S1["基础与单机并发内核"]
        P1["01. Actor 模型与响应式哲学<br/>对比线程锁 / 协程 / Go CSP"]
        P2["02. Actor Typed 内核解剖<br/>Mailbox / Dispatcher / 监督树"]
        P3["03. 七大交互模式与并发原语<br/>Tell / Ask / PipeToSelf / Timer / Stash / Router"]
    end

    subgraph S2["网络层与分布式集群基石"]
        P4["04. Remoting 与 Artery 传输引擎<br/>多通道 / 零拷贝序列化 / 隔离"]
        P5["05. Pekko Cluster 核心原理<br/>Gossip / Phi Accrual / SBR 防脑裂"]
        P6["06. 集群高级分布式模式<br/>Sharding / Singleton / Daemon / CRDT"]
    end

    subgraph S3["持久化、流计算与生产落地"]
        P7["07. Persistence 与 CQRS<br/>EventSourced / DurableState / Projection"]
        P8["08. Streams、HTTP 与生产调优<br/>动态背压 / 算子融合 / StreamRefs / 压测调优"]
    end

    S1 --> S2 --> S3
```

---

## 八篇总目录与阅读建议

| 篇目 | 核心主题 | 关键技术点 |
| --- | --- | --- |
| **[第一篇：Actor 模型与响应式哲学——为什么高并发系统需要 Apache Pekko？](01-actor-model-and-reactive-foundation.md)** | 并发范式对比与框架定位 | Hewitt Actor 公理、共享内存锁 vs CSP vs Actor、位置透明性、“Let It Crash” 容错哲学、Pekko 与 Akka 的演进关系 |
| **[第二篇：Pekko Actor Typed 内核解剖——ActorSystem、Mailbox、Dispatcher 与监管树](02-typed-actor-internals-mailbox-dispatcher.md)** | 单机运行时的物理执行模型 | `ActorRef` vs `ActorPath`、不可变 `Behavior` 状态机、4 种 Mailbox 底层队列、ForkJoin/阻塞池隔离、`SupervisorStrategy` 与 `DeathWatch` |
| **[第三篇：Pekko Typed 交互模式与并发原语——Tell、Ask、PipeToSelf、Timer、Stash 与 Router](03-interaction-patterns-timers-stash-router.md)** | 异步消息编排的标准套路 | 7 种官方 Typed 交互模式、HashedWheelTimer 定时器、有界 `StashBuffer`、`Receptionist`、Pool/Group Router 负载均衡 |
| **[第四篇：Pekko Remoting 与 Artery 引擎——多通道传输、序列化体系与零拷贝优化](04-remoting-artery-and-serialization.md)** | 跨 JVM 通信与线协议性能 | Classic Netty vs Artery TCP/Aeron、三通道防队头阻塞、Jackson CBOR / Protobuf / `ByteBufferSerializer` 大端序规范、Quarantine 隔离机制 |
| **[第五篇：Pekko Cluster 内核原理——Gossip 协议、成员状态机、Phi Accrual 与 SBR 防脑裂](05-cluster-gossip-failure-detector-sbr.md)** | 无中心分布式集群的数学基础 | Gossip 向量时钟收敛、成员 6 态生命周期、Phi Accrual 故障检测器数学公式、Split Brain Resolver 五大裁决策略与 K8s Bootstrap |
| **[第六篇：集群高级模式——Cluster Sharding、Singleton、ShardedDaemon 与 Distributed Data (CRDT)](06-cluster-sharding-singleton-and-crdt.md)** | 有状态分布式系统的四大王牌 | Sharding 四层寻址与 Passivation、分片数与再均衡策略、Singleton 迁移空窗 vs ShardedDaemon、CRDT 半格数学与读写一致性等级 |
| **[第七篇：Pekko Persistence 与 CQRS——Event Sourcing、Durable State 与 Projection](07-persistence-event-sourcing-durable-state.md)** | 分布式实体状态持久化体系 | `EventSourcedBehavior` vs `DurableStateBehavior`、`RetentionCriteria` 快照策略、Schema 演进与反序列化兼容、`eventsByTag` 与 CQRS 投影 |
| **[第八篇：Pekko Streams、Pekko HTTP 与生产可观测调优全景](08-streams-http-and-production-tuning.md)** | 端到端背压流与上线运维指南 | Reactive Streams 动态推拉协议、Operator Fusion 与 `async` 边界、`GraphStage` / `WorkPulling` / `StreamRefs`、Pekko HTTP 流式路由与调优清单 |

---

## 与本仓另外两套专栏的配合方式

1. **零基础 / 系统补课**：先按顺序通读本系列 **8 篇原理精讲**，建立完整的 Pekko 分布式心智模型；
2. **项目落地 / 抄作业避坑**：接着阅读[《用生产级 CDC 项目学透 Apache Pekko（5 篇实战教材）》](../pekko-guide/README.md)，跟着 `sbt testOnly` 逐个跑通真实代码；
3. **存储引擎深度研发**：最后精读[《Pekko CDC 内核剖析（5 篇）》](../articles/README.md)，看这套框架如何在万表 MySQL 复制与 Flink CDC 对撞压测中发挥威力。
