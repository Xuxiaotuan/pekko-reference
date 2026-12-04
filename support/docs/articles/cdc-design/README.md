# Pekko CDC 架构设计与分布式原理解析（五篇合集）

作者：xuyinyin

> **阅读指南**：这不是一份按版本号罗列的迭代周报，也不是“调参把吞吐翻了多少倍”的流水账，而是一组围绕**常驻多表 CDC 核心分布式矛盾**展开的架构设计笔记。全系列以仓库 `main` 分支当前生产代码（6 包分层 `cn.xuyinyin.magic.cdc.{model,capture,bootstrap,stream,sink,platform}`）为唯一源码基线；早期探索阶段的原始实验、负例与历史快照已归档至[独立技术附录](appendices/README.md)。

---

## 一、我们要回答的核心工程问题

设想这样一个真实数据库拓扑：单个或少量 MySQL 实例中登记了数十万乃至 **70 万张业务表**（例如多租户 SaaS 库或分表目录），但在任意时刻，只有其中一部分表被订阅，且同一秒内真正发生写入或正在做全量初始化的表只是更小的子集。业务对这套常驻同步底座提出四项硬约束：

1. **动态生命周期零干扰**：随时新增一张表（先全量快照、再无缝切入实时增量）或取消一张表，**绝不能中断、重启或阻塞同一实例下正在同步的其他表**；
2. **资源消耗与目录规模解耦**：源库 Binlog Dump 会话数、连接池、线程与常驻内存只与**捕获域数量**和**瞬时活跃工作量**成正比，绝不随目录表总数 $N$ 线性膨胀；
3. **无跨库 2PC 下的精确重放与自证恢复**：在源库 MySQL、持久化捕获日志 `L`、目标库 MySQL `T` 与 Pekko Persistence `J` 之间不存在全局分布式事务（XA/2PC），当发生进程崩溃、`COMMIT` 回复丢失、节点漂移或网络分区时，系统必须依靠可重读的持久证据精确判定“重放、跳过还是安全暂停（Fail-Closed）”；
4. **生产态自维持**：长周期常驻运行下，中间日志与幂等账本不会无限膨胀，源库闲时重启不会死锁等待，日常无损 Online DDL（如 `ADD COLUMN`）不会导致停机。

围绕这四项约束，我们将整个系统的设计拆解为五篇层层递进的专题文章：

| 篇目 | 核心命题 | 关键架构原语与源码落点 |
|---|---|---|
| **[第一篇：资源解耦与分片执行模型](01-why-pekko-for-resident-cdc.md)** | 为什么 70 万表常驻 CDC 首先是**资源模型与故障隔离问题**，而不是并发 API 问题？ | 三集合解耦 $N / S / A(t)$、双层 Cluster Sharding（`CaptureDomainSharding` + `TableCdcSharding`）、前缀回调屏障 $AckPrefix(n)$、单表配额熔断与钝化（Passivation） |
| **[第二篇：确定性组身份与双路传输契约](02-source-and-recovery-contract.md)** | 在没有跨库 XA 事务的前提下，一条 MySQL 变更如何获得**跨重启不变的幂等身份**，并兼顾毫秒级延迟与持久化削峰？ | 确定性事件组身份 $I_g$（`MySQLCdcGroup`）、主键变更跨回调配对、Artery 压缩内存直推 + 持久日志 `L` 双路混合流、目标端同事务 `group_ledger` 与尾批感知 `Journal` 写合并 |
| **[第三篇：`T / J / D` 恢复代数与有界状态](03-real-mysql-journal-failure.md)** | 为什么**只存一个 Binlog Offset** 在崩溃恢复时必然丢数或重算？不同存储域的进度该如何建立可验证的恢复代数？ | 三坐标系覆盖不变量（`T` 目标账本 / `J` 持久化收据 / `D` 源端 ACK 祖先链）、`CommitUnknown` 读回与异常分级退避、三层在线滑动窗口 GC |
| **[第四篇：无锁批流融合与在线 Schema 演进](04-batch-to-stream-low-high.md)** | 新表如何在源表持续高并发写入甚至发生 `ALTER TABLE` 时，**无表锁地完成全量快照并严丝合缝切入实时流**？ | 跨重启游标漏行反例、双模式收敛证明（`LOW/HIGH` 窗口 Merkle 封存 vs `B → F` 跨节点分布式并行直扫 + 全镜像幂等覆盖）、`schemaId` 切批与 `OnlineDdlTableGraphEvolver` |
| **[第五篇：Actor 实体状态机与 Flink 数据流图的架构思辨](05-pekko-vs-flink-cdc.md)** | 同样解决全量转流与容错，**以表级 Actor 为命运单元**和**以全局 Chandy-Lamport Barrier DAG 为命运单元**，本质取舍分别是什么？ | Pekko CDC vs Flink CDC 3.x 源码级状态归属对照、故障爆炸半径（Blast Radius）、冷表内存斜率、跨表事务一致性边界与技术选型准则 |

---

## 二、全局双平面拓扑与核心概念词典

生产运行时严格拆分为两个无共享本地状态的 Pekko Cluster 角色模块：**捕获平面（`pekko-cdc-capture`）**与**表级执行平面（`pekko-cdc-worker`）**。

```mermaid
flowchart LR
    subgraph Source["源端数据库域"]
        MySQL[("Source MySQL<br/>ROW + FULL Binlog")]
    end

    subgraph CaptureRole["捕获平面 pekko-cdc-capture (Cluster Sharding, role=capture)"]
        CD["CaptureDomainActor<br/>按 captureId 分片高可用"]
        SC["SharedMySQLCapture<br/>单源唯一活跃 Binlog Reader<br/>+ GET_LOCK + 前缀 ACK 屏障"]
        CD --> SC
    end

    subgraph StateRole["状态与缓冲存储"]
        LogL[("持久捕获日志 L<br/>pekko_capture_log (Z1: 压缩帧)<br/>+ 订阅/围栏/ACK 锚点")]
        JournalJ[("Pekko Persistence J<br/>event_journal + 消费者水位")]
    end

    subgraph WorkerRole["执行平面 pekko-cdc-worker (Cluster Sharding, role=worker)"]
        TA["Sharded TableActor<br/>单表状态机 / 指数退避 / 空闲钝化"]
        SW["SnapshotChunkWorker<br/>跨节点分布式无锁主键切片扫描"]
        TG["TableCdcGraph<br/>Schema 演进 → T 批量幂等写 → J/ACK 合并推进"]
        TA --> TG
        TA -.->|"全量阶段扇出"| SW
    end

    subgraph Target["目标数据库域"]
        TargetT[("Target MySQL T<br/>业务表 + 同事务 group_ledger<br/>+ bootstrap_targets 独占契约")]
    end

    MySQL -->|"单条 Binlog Dump"| SC
    MySQL -.->|"一致性快照读 (RR)"| SW
    SC -->|"1. 持久微批追加"| LogL
    SC ==>|"2. Artery 二进制压缩直推 (<1ms)"| TA
    LogL -.->|"断流/追赶/重平衡无缝回退"| TG
    SW -->|"幂等批量 Upsert"| TargetT
    TG -->|"同事务 DML + Ledger"| TargetT
    TG -->|"尾批感知合并 CAS"| JournalJ
```

为避免分布式讨论中常见的概念混淆，全系列严格固定以下核心原语的含义：

| 原语符号 | 精确定义 | 常见误区（它**不是**什么） |
|---|---|---|
| **$N, S, A(t)$** | 目录登记表总数 $N$、已订阅表集合 $S$、时刻 $t$ 正在消耗扫描或写入槽位的活跃表集合 $A(t)$ | 不能把 $N=700,000$ 的目录元数据能力等同于 $A(t)=700,000$ 张表同时高频写入的吞吐证明 |
| **$I_g$** | 由协议代次、源实例 `server_uuid`、库表、物理 `(file, pos, row)` 派生的确定性事件组身份（含跨回调主键变更配对） | 不是业务表主键，也不是可变的内存批次号 |
| **`L`** | 源端事件经 `SharedMySQLCapture` 落盘的不可变追加日志（含 `GROUP`、`SCHEMA`、控制围栏与 `ACK` 锚点） | 不是无界 Kafka 队列——受单表配额熔断与消费者最低水位自动 GC 共同约束 |
| **`B / K`** | 一代订阅在源端控制表写入并经真实 Binlog 事务确认的**捕获起点围栏（Begin）**与**停止围栏（Kill）** | 控制面刚写下 `REQUESTED` 意图不代表 `B` 已生效；必须由 Reader 在 Binlog 流中观测闭合 |
| **`LOW / HIGH / F`** | 快照窗口打开前后的真实 Binlog 围栏（`LOW / HIGH`），以及全量结束切入实时流前必须追平的有限回放终点（`F`） | 不是系统墙钟时间戳，也不是全局暂停源库写入的锁点 |
| **`T / J / D`** | **目标端事务与幂等账本（Target）**、**表级 EventSourced 进度收据（Journal）**、**经 ACK 祖先链验证的源端消费位点（Debezium Offset）** | 三个位于异构存储域的独立坐标系，**不能做数值比大小或用单一 Offset 互相替代** |

---

## 三、架构代码结构与导航

当前核心引擎位于 `common/src/main/scala/cn/xuyinyin/magic/cdc/`，按职责划分为六个正交子包：

- **`model`**（领域原语与不变量）：[`MySQLCdcEnvelope.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala) · [`MySQLCdcGroup.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala) · [`ExecutionFailure.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala)
- **`capture`**（共享 Binlog 捕获、持久日志 `L` 与分片高可用）：[`SharedMySQLCapture.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/SharedMySQLCapture.scala) · [`MySQLCaptureStore.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCaptureStore.scala) · [`CaptureDomainSharding.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureDomainSharding.scala) · [`CapturedLogReader.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CapturedLogReader.scala)
- **`bootstrap`**（无锁快照、窗口折叠与在线 Schema 演进）：[`BootstrapRunner.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapRunner.scala) · [`BootstrapSnapshot.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapSnapshot.scala) · [`BootstrapJournal.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournal.scala) · [`OnlineDdlTableGraphEvolver.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/OnlineDdlTableGraphEvolver.scala)
- **`stream`**（表级分片状态机、跨节点快照 Worker 与流式管线）：[`TableCdcSharding.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcSharding.scala) · [`TableActor.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala) · [`TableCdcGraph.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcGraph.scala) · [`SnapshotChunkWorker.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/SnapshotChunkWorker.scala)
- **`sink`**（目标端同事务幂等账本与并行批量写入引擎）：[`MySQLCdcApplyEngine.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sink/MySQLCdcApplyEngine.scala)
- **`platform`**（连接池隔离、任务控制面、监控与会话装配）：[`CdcBootstrapKernel.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcBootstrapKernel.scala) · [`CdcTableSessionFactory.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcTableSessionFactory.scala) · [`CdcConnectionPool.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcConnectionPool.scala) · [`CdcTaskStore.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcTaskStore.scala)

---

## 四、写作准则：如何区分设计证明与工程边界

为了让技术讨论经得起推敲，全系列严格遵守三条边界准则：

1. **区分“架构不变量”与“工程实测范围”**：公式与状态机证明的是在给定前提（如 `ROW + FULL` Binlog、独占目标表契约、源与状态库实例分离）下的安全边界；已完成的集群压测证明的是对应规模下的吞吐、恢复延迟与内存表现，绝不将冷目录实验夸大为 70 万张热表同时高频写入的容量背书。
2. **保留真实反例，解释“为什么不能那样写”**：优秀架构的价值往往体现在它拒绝了哪些看似省事的捷径（例如为什么不能跨重启续扫分页游标、为什么连接关闭不等于源端事务结束、为什么单慢表不能直接反向憋死共享 Reader）。
3. **诚实面对架构代价**：任何分布式取舍都有代价。把命运拆细到单表 `TableActor` 换来了极致的故障隔离、动态增删表与极低冷表开销，但也意味着我们必须在应用协议层显式接管 `L`、`T/J/D` 与单表配额保护——这正是本系列希望深入剖析的设计本质。
