# 从共享捕获到表级分片：Pekko CDC 内核设计与源码剖析

作者：xuyinyin

一个 MySQL 实例里挂着数万乃至数十万张业务表，运维与业务方需要按需挑出其中一部分先无锁追平存量、再持续同步增量，运行期间还要随时在线加表、暂停、重建或退订任意单表，且任何一张表遭遇脏数据、目标锁等待或非兼容 DDL 时绝不能反压源端 Binlog、更不能拖停同实例的其他健康表——这是本系列五篇内核剖析长文共同拆解的工程问题。

全文对齐仓库 `main` 分支最新生产基线（`ed8a9ae`），基于物理拆分的编译隔离模块——**`common`**（确定性事件组代数、DBSP $\mathbb{Z}$-Set 相位感知折叠、同切点 128 位 XOR-Hash 对账、按 `RANGE (seq)` 分区的共享日志 `L` 存储、控制目录与 `cdc.spi` 契约）、**`capture`**（独享 Debezium 与 Pekko HTTP 的单连接捕获、单回调 `appendBatchAndCover` 原子合并及全局控制面）、**`worker`**（零 HTTP / 零 Debezium 依赖的纯分片执行引擎，含 `createStreamingAsync` 异步物化、冷唤醒直推预置、$K=4$ `SubSpanBatchPipeline` 与二级唯一键因果槽调度）——沿着**运行时与资源边界 → 单条行变更的事件组生命周期、双路队列与目标幂等账本 → 跨存储域 `D / L / J / T` 崩溃恢复、同切点对账与 $O(1)$ 分区回收 → 无锁全量转流 `[B, F]` 与流内多版本 Schema 演进 → 与 Flink CDC 3.6 全局 Barrier 算子图的源码级路线对照及等资源实测**五条主线，直接深入 MySQL 表结构、Actor 状态机与核心源码实现。完整的模块与配置速查见[架构与源码导读](../../guide/architecture.md)与[中文总览](../README.md)。

---

## 运行时结构与内置双层 Actor 控制台速览

生产环境拆为两个职责严密隔离的无状态集群角色：`pekko-cdc-capture` 负责通过租约纪元与会话级锁持有源 MySQL 唯一一条物理 Binlog 连接，将变更组装压缩后写入分区共享日志 `pekko_capture_log`（下称 `L`），并对外承载全局 HTTP 控制面与双层 Actor 运行时控制台（`:8080/ui`）；`pekko-cdc-worker` 为纯计算分片节点，按 `taskId` 承载无锁并行全量扫描与增量落库，运行期 Classpath 不含任何 `io.debezium` 或 `pekko-http` JAR。

![Pekko CDC 分布式 Actor 分片架构与 D/L/J/T 四状态域](../../assets/arch-overview.svg)

在真实 Kubernetes 集群（`bigdata-lab`，`2 Capture + 2 Worker`）上，内置运行时控制台（`:8080/ui`）直接将两类角色 Pod、100 个哈希分片路由矩阵与 `0 B JVM Heap` 钝化冷表池渲染为实时物理拓扑，并支持经 Artery TCP 对热态 `TableActor` 执行零唤醒内省：

![Pekko CDC 集群物理 Pod 与 Actor 分片驻留实时控制台](../../assets/ui-cluster-topology.png)

```text
Source MySQL 8.0 (ROW + FULL + binlog_order_commits=1)
  │
  │ ① 单条 Binlog Dump 连接 (每个 captureId 全局唯一活跃 owner, 备节点热池待命)
  ▼
pekko-cdc-capture (role=capture, 唯一携带 Debezium + Pekko HTTP)
  ├── CaptureControlPlane (:8080/ui · REST API · /metrics · Zero-Wake InspectActor)
  └── LocalCaptureDomains ──► SharedMySQLCapture + SharedCaptureCallbackRouter
                                ├── Pending[0..7] 回调前缀屏障 (类 InnoDB Link_buf, <= 16 MiB)
                                ├── CdcFastJson 零 AST 编码 + ThreadLocal[Deflater] Z1: 压缩帧
                                ├── 单回调 appendBatchAndCover 单事务写 L + last_group_seq + ACK
                                └── Artery 旁路直推 PushCapturedGroups (含 prevSubscriptionSeq) ──┐
                                                                                                  │
pekko-cdc-worker (Cluster Sharding, role=worker, 0 HTTP / 0 Debezium)                             ▼
  ├── ClusterSingleton: ShardedTaskActivator (窄列水位巡检唤醒活跃分片)                           │
  └── TableActor (按 taskId 100 分片, 9 态纯函数 FSM, 空闲自动 Passivate -> 0 Heap) ◄─────────────┘
        ├── 全量阶段: SnapshotChunkWorker (跨 Pod 无锁行构造器主键区间直扫直写; 空表 F=B 直切)
        └── 流式阶段: createStreamingAsync + initialPushed 预置唤醒帧 (冷/热唤醒均 100% 直推命中)
                        └── TableCdcGraph (CaptureBatchStage 连续快路 / 无锁 MVCC 预检 + L 查库慢路)
                              ├── OnlineDdlTableGraphEvolver (schemaId 变界切批 + 幂等在线加列/拓宽)
                              ├── SubSpanBatchPipeline (K=4 主键哈希子通道 + 双槽局部栅栏 + Z-Set 折叠)
                              ├── MySQLCdcApplyEngine (显式多行 INSERT VALUES / DELETE IN + 同事务账本 T)
                              └── BootstrapJournal (尾感知 K_c=8 合并推进 J 与消费者水位 observed_floor)
```

这套架构刻意做了两项顶层取舍：一是**不做跨表事务的瞬时原子读视图**（同一源端事务修改多张表时，目标端各表由各自的 `TableActor` 独立异步落库，保证单表内按主键强因果一致与跨表最终一致）；二是**不内置跨流 SQL 算子图**（多流 Join、窗口聚合交由下游计算引擎负责）。换来的是：**单源恒定 1 条 Binlog 连接、冷表零 JVM 堆驻留、单表故障爆炸半径严格收敛在单表内部，以及万表常驻集群稳态运行在 `1.2 ~ 1.7 GiB` 内存预算之内**。

---

## 核心实证基线速览（`ed8a9ae`，截至 2026-12-14）

| 验证维度 | 实测规模与环境口径 | 核心实测结果 | 对应篇目 |
|---|---|---|---|
| **万表冷启动与双域全量对账** | K8s 独立空域 `10,000` 表冷启动 + 原域 `1,336` 暂停表恢复，共 **`19,996` 对源/目标表** | 独立域 `10,000/10,000` 达 `STREAMING`，原域 `9,997 STREAMING`；`LiveXorHashVerifier` 同切点 128 位 XOR-Hash 对账 **`19,996/19,996` 表 `0` 差异** | [第一篇](01-why-pekko-for-resident-cdc.md) · [第三篇](03-real-mysql-journal-failure.md) |
| **千表并发冷唤醒与常驻扇出** | `10,000` 表域内单 Worker Pod + `2C/2G state-mysql`，`0 -> 1,000 -> 2,000` 表十轮消融 | 解决流启动竞态后，冷唤醒与热态写入均达 **`1,000 / 1,000` Artery 直推命中（`log_poll = 0`）**；冷唤醒中位 **`21.72 ~ 23.27 s`**，常驻千表 P50 **`8.82 s`** / P95 **`16.37 s`** | [第一篇](01-why-pekko-for-resident-cdc.md) · [第二篇](02-source-and-recovery-contract.md) |
| **单表突发等总资源对照 Flink CDC** | 本地隔离容器严格等配额：**`3 × 1 CPU / 1,536 MiB`** 与 **`3 × 2 CPU / 1,536 MiB`**（30 次运行双端 `25,001` 行 SHA-256 全一致） | 单核 Pekko 中位从 `1,113.44` 跃升至 **`2,725.55 rows/s`**（`+144.8%`）；双核扩展至 **`4,068.55 rows/s`**（峰值 **`4,362.08 rows/s`**，P95 **`3,371 ms`**），对双核 Flink（`p=2`，`11,670.82 rows/s`）差距从 `8.67×` 收敛至 **中位 `2.87×` / 配对最低 `2.60×`**，内存低 `152 MiB` | [第二篇](02-source-and-recovery-contract.md) · [第五篇](05-pekko-vs-flink-cdc.md) |
| **12.8 万行快照、在线加表与故障接管** | K8s 同节点每 Pod `1 CPU / 1 GiB` 对照 Flink CDC 3.6（`p=1/2/4`、`region` failover） | `128,000` 行建流中位 **`3.582 ~ 8.706 s`**（领先 Flink `p=4` `12.79 ~ 12.84 s`）；在线加表旧表停写 **`0.0 s`**（Flink 重提停写 `14.2 s`）；捕获 `SIGKILL` 行可见 RTO 中位 **`5.308 s`**（租约选举 `245 ~ 466 ms`） | [第四篇](04-batch-to-stream-low-high.md) · [第五篇](05-pekko-vs-flink-cdc.md) |
| **目标账本双条件裁剪与长稳浸泡** | MySQL 8.0.36 双条件（`TTL + scope_floor`）裁剪浸泡 + 线上 `target-mysql` 迁移 | 65 分钟（770 轮）持续写入与并发淘汰 **`0` 异常、行集 100% 一致**，线上 `13,732` 条历史收据平滑纳管收敛 | [第三篇](03-real-mysql-journal-failure.md) |

---

## 五篇目录与核心问题

| 篇目 | 拆解的核心问题 | 涉及的核心结构与源码 |
|---|---|---|
| **[一：从连接绑定到分片解耦：多表常驻 CDC 的执行模型与资源边界](01-why-pekko-for-resident-cdc.md)** | 静态管道在万表稀疏常驻下哪里失配；`Capture`（单连接采集+全局控制面）与无头部 `Worker` 如何通过 Artery 协同；`Pending` 前缀屏障如何斩断慢表反压；千表并发冷唤醒时 `state-mysql` 空轮询风暴与 `.run()` 竞态如何破局至 `1,000/1,000` 直推命中 | `CaptureMain` · `WorkerMain` · `LocalCaptureDomains` · `SharedMySQLCapture` · `TableActor` · `TableCdcGraph` · `TablePushProtocol` |
| **[二：一条行变更的内核生命周期：事件组组装、双路队列与目标账本](02-source-and-recovery-contract.md)** | 主键更新跨回调拆包怎么配对成确定性事件组 $I_g$；单回调 `appendBatchAndCover` 如何把 `GROUP` 落盘与 `ACK` 锚点压进单事务；`prevSubscriptionSeq` 怎么无锁桥接 Artery 快路与持久日志 `L`；单表流水线如何从 `1,113` 打磨到双核 `4,362 rows/s` | `MySQLCdcGroupAssembler` · `CdcFastJson` · `MySQLCaptureStore` · `CaptureTableGraphAccess` · `SubSpanBatchPipeline` · `CdcZSetBatchFolder` · `MySQLCdcApplyEngine` |
| **[三：跨存储域崩溃恢复与日志 Purge：D / L / J / T 对齐、同切点对账与 O(1) 分区回收](03-real-mysql-journal-failure.md)** | `08S01` 提交未知（`CommitUnknown`）与分片漂移僵尸写者如何靠 `LIMIT 2 FOR SHARE` 与目标账本精确裁决；`RANGE (seq)` 滚动分区 `DROP PARTITION` 如何配合 `pinned` 控制帧救援表实现 $O(1)$ 零碎片回收；`scope_floor` 双条件账本裁剪与 `LiveXorHashVerifier` 同切点对账如何闭环 | `CaptureLogPartitionManager` · `CaptureAckChainStore` · `BootstrapJournalProgressVerifier` · `GroupLedgerStore` · `LiveXorHashVerifier` |
| **[四：无锁全量转流与多版本 Schema：从一致性快照切分到在线加列](04-batch-to-stream-low-high.md)** | 跨连接 `REPEATABLE READ` 续扫游标为什么必然漏行；跨节点并行直扫 + `(B, F]` 全镜像右覆盖为何精确收敛、遇到二级唯一键为何有反例以及如何通过因果槽与空表 `F=B` 快路闭环；快照撞上 `MySQL 1412` 与流内 `schemaId` 切批如何零停机演进 | `BootstrapSnapshot` · `BootstrapRunner` · `SnapshotChunkWorker` · `CausalitySlotDetector` · `OnlineDdlTableGraphEvolver` |
| **[五：路线裁决与实测对照：表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图](05-pekko-vs-flink-cdc.md)** | Flink CDC 3.6（`MySqlSourceEnumerator` / `MySqlSnapshotSplitReader` / Chandy-Lamport Barrier）与本系统各自如何组织快照合并、故障恢复与拓扑监控；K8s 实机与本地 30 轮严格等总资源对照数据的逐项物理成因与工程选型矩阵 | `MySqlSourceEnumerator` / `MySqlSnapshotSplitReader` 对照 `LocalCaptureDomains` / `TableActor` / `SubSpanBatchPipeline` |
