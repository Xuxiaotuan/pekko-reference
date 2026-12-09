# 从共享捕获到表级分片：Pekko CDC 内核设计与源码剖析

作者：xuyinyin

一个 MySQL 实例里有几十万张表，业务按需挑出其中一部分，先追平存量再持续同步增量，运行期间还要随时加表、退订表，且任意一张表出问题不能拖停其他表——这是本系列五篇文章共同拆解的工程问题。

全文基于仓库 `main` 分支物理拆分的 `common`（领域代数、DBSP $\mathbb{Z}$-Set 批内折叠、在线 128 位 XOR-Hash 对账、共享日志 `L`、控制目录与 `cdc.spi` 扩展契约）、`capture`（独享 Debezium 与 Pekko HTTP 的捕获、正则自动建表入流及全局控制面）、`worker`（零 HTTP / 零 Debezium 依赖的纯分片执行引擎，含 $K=4$ `SubSpanBatchPipeline` 与多唯一键因果槽调度）以及可选湖仓模块 `iceberg`（`pekko-cdc-sink-iceberg`）四个编译隔离模块展开，沿着**运行时与资源模型 → 单条行变更的数据结构、子通道流水线与 DBSP 归约 → 跨存储域崩溃恢复、在线密码学对账与 $O(1)$ 分区回收 → 无锁全量转流（含 `ctid` 物理块与二级唯一键解锁）与多版本 Schema → 与 Flink CDC 全局 Barrier 模型的路线对照及单变量消融实测**五条线索，直接进入表结构、内存状态与关键源码实现。完整的模块与配置速查见[架构与源码导读](../../guide/architecture.md)与[中文总览](../README.md)。

---

## 运行时结构速览

生产环境拆为两个职责严密隔离的集群角色：`pekko-cdc-capture` 负责持有单条源库 Binlog 连接写入分区共享日志 `pekko_capture_log`（下称 `L`），并对外提供全局 HTTP 控制面与双层 Actor 运行时控制台（`:8080/ui`）；`pekko-cdc-worker` 为纯计算分片节点，按表承载无锁并行全量扫描与增量落库，运行期不含任何 `io.debezium` 或 `pekko-http` 依赖。

![Pekko CDC 分布式 Actor 分片架构与 D/L/J/T 四状态域](../../assets/arch-overview.svg)

```text
Source MySQL (ROW + FULL)
  │
  │ ① 单条 Binlog Dump 连接 (每个 captureId 全局唯一)
  ▼
pekko-cdc-capture (Cluster Sharding, role=capture)
  ├── CaptureControlPlane (:8080/ui · REST · /metrics · Artery InspectActor)
  └── CaptureDomainActor ──► SharedMySQLCapture
                               ├── pending[0..7] 回调前缀屏障 (类似 InnoDB Link_buf)
                               ├── CdcFastJson 零 AST 编码写入 RANGE 分区表 pekko_capture_log (Z1: 压缩帧)
                               └── Artery 旁路推送 PushCompressedBatch ────────┐
                                                                               │
pekko-cdc-worker (Cluster Sharding, role=worker, 0 HTTP / 0 Debezium)          ▼
  ├── ClusterSingleton: ShardedTaskActivator (巡检目录唤醒活跃分片)             │
  └── TableActor (按 taskId 100 分片, 空闲 30m 自动 Passivate -> 0 Heap) ◄─────┘
        ├── 全量阶段: SnapshotChunkWorker (跨节点无锁主键区间直扫直写)
        └── 流式阶段: TableCdcGraph (pushQueue 连续快路 / readBatch 查库慢路)
                        ├── CdcTokenBucket QoS (task -> capture -> global 三级 CRDT 限流)
                        ├── OnlineDdlTableGraphEvolver (schemaId 变界前置演进)
                        ├── SubSpanBatchPipeline (K=4 子通道 / CausalitySlotDetector + DBSP Z-Set 折叠)
                        ├── SinkApplyEngine (MySQL / PostgreSQL UNNEST / Iceberg v2 Parquet)
                        └── BootstrapJournal           (尾感知合并推进 J 与消费者水位)
```

这套结构刻意放弃了两件事：一是**不做跨表事务的瞬时原子可见**（同一源端事务改了两张表，目标端两张表由各自的 `TableActor` 独立落库，只保证单表内按主键因果有序与最终一致）；二是**不内置流式 SQL 算子图**（多流 Join、窗口聚合属于计算引擎的职责）。换来的是单源只有一条 Binlog 连接、冷表不占 JVM 内存、以及单表故障的爆炸半径严格收敛在单表内部。

---

## 五篇目录与核心问题

| 篇目 | 拆解的核心问题 | 涉及的核心结构与源码 |
|---|---|---|
| **[一：从连接绑定到分片解耦：多表常驻 CDC 的执行模型与资源边界](01-why-pekko-for-resident-cdc.md)** | 静态管道在多表常驻下哪里失配；`Capture`（采集+全局控制面）与无头部 `Worker` 如何通过 Artery 协同；单源 Binlog 怎么摆脱慢表反压，跨节点 `InspectActor` 如何做到对钝化冷表零唤醒内省 | `CaptureMain` · `WorkerMain` · `CaptureDomainSharding` · `SharedMySQLCapture` · `TableActor` · `TablePushProtocol` |
| **[二：一条行变更的内核生命周期：事件组组装、双路队列与目标账本](02-source-and-recovery-contract.md)** | 主键更新跨回调拆包怎么配对成不可变组 $I_g$；`CdcFastJson` 如何消除热路径 AST 分配；Artery 直推与持久日志 `L` 怎么靠单链表指针无锁切换；MySQL 与 PostgreSQL `UNNEST` 如何共享同一套幂等账本 | `MySQLCdcGroupAssembler` · `CdcFastJson` · `CaptureTableGraphAccess` · `MySQLCdcApplyEngine` · `PostgresSinkApplyEngine` |
| **[三：跨存储域崩溃恢复与日志 Purge：T / J / D 如何对齐与 O(1) 分区回收](03-real-mysql-journal-failure.md)** | `T / J / D` 在宕机或 `08S01` 提交未知时怎么裁决；`Resync` 竞态与 `EventSourcedBehavior` 包重构迁移如何无损闭环；`RANGE (seq)` 滚动分区 `DROP PARTITION` 如何配合控制帧归档表实现 $O(1)$ 零碎片回收 | `CaptureLogPartitionManager` · `CaptureAckChainStore` · `BootstrapJournalProgressVerifier` · `LegacyBootstrapJournalMigration` |
| **[四：无锁全量转流与多版本 Schema：从一致性快照切分到在线加列](04-batch-to-stream-low-high.md)** | 跨连接 `REPEATABLE READ` 续扫游标为什么会漏行；跨节点并行直扫 + `(B, F]` 全镜像回放为何精确收敛；快照撞上并发 DDL 报 `MySQL 1412` 如何切片自愈；流内 `schemaId` 切批如何零停机加列 | `BootstrapSnapshot` · `SnapshotChunkWorker` · `OnlineDdlTableGraphEvolver` · `ExecutionFailure` (`1412`) |
| **[五：路线裁决与实测对照：表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图](05-pekko-vs-flink-cdc.md)** | Flink CDC 3.6 与本系统各自如何组织快照切分、水位合并、故障恢复与运行时拓扑监控；同 K8s 集群实测数据（内存、快照/增量吞吐、毒丸隔离、接管耗时）背后的物理原因与选型边界；两节点同口径复测并主动下调了三个旧数字（`542ms` 接管 → `33.9s`、`~320ms` 加表 → `3.6s`、`35,585 rows/s` 快照 → `11,839 rows/s`） | `MySqlSourceEnumerator / MySqlSnapshotSplitReader` 对照 `CaptureDomainActor / TableActor / SnapshotChunkWorker` |
