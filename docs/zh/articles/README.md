# 从共享捕获到表级分片：Pekko CDC 内核设计与源码剖析

作者：xuyinyin

一个 MySQL 实例里有几十万张表，业务按需挑出其中一部分，先追平存量再持续同步增量，运行期间还要随时加表、退订表，且任意一张表出问题不能拖停其他表——这是本系列五篇文章共同拆解的工程问题。

全文基于仓库 `main` 分支物理拆分的 `common`、`capture`、`worker` 三个模块（涵盖 `cn.xuyinyin.magic.cdc.{model,jdbc,capture,bootstrap,stream,sink,platform}` 七个包）展开，沿着**运行时与资源模型 → 单条行变更的数据结构与读写路径 → 跨存储域的崩溃恢复与 Purge → 无锁全量转流与多版本 Schema → 与 Flink CDC 全局 Barrier 模型的路线对照**五条线索，直接进入表结构、内存状态与关键源码实现。完整的模块与配置速查见[架构与源码导读](../../guide/architecture.md)。

---

## 运行时结构速览

生产环境拆为两个独立的集群角色：`pekko-cdc-capture` 负责读取源库 Binlog 并写入状态库的持久化日志 `pekko_capture_log`（下称 `L`）；`pekko-cdc-worker` 按表分片承载全量扫描与增量落库，不直接持有源库 Binlog Dump 会话。

```text
Source MySQL (ROW + FULL)
  │
  │ ① 单条 Binlog Dump 连接 (每个 captureId 全局唯一)
  ▼
pekko-cdc-capture (Cluster Sharding, role=capture)
  └── CaptureDomainActor ──► SharedMySQLCapture
                               ├── pending[0..7] 回调前缀屏障 (类似 InnoDB Link_buf)
                               ├── 微批写入状态库 pekko_capture_log (Z1: Deflate 压缩帧)
                               └── Artery 旁路推送 PushCompressedBatch ────────┐
                                                                               │
pekko-cdc-worker (Cluster Sharding, role=worker)                               ▼
  └── TableActor (按 taskId 分片, 空闲 30m 自动 Passivate)  ◄──────────────────┘
        ├── 全量阶段: SnapshotChunkWorker (跨节点有界主键区间直扫直写)
        └── 流式阶段: TableCdcGraph (pushQueue 连续快路 / readBatch 查库慢路)
                        ├── OnlineDdlTableGraphEvolver (schemaId 变界前置演进)
                        ├── MySQLCdcApplyEngine        (同事务写业务表 T + group_ledger)
                        └── BootstrapJournal           (合并推进 J 与消费者水位)
```

这套结构刻意放弃了两件事：一是**不做跨表事务的瞬时原子可见**（同一源端事务改了两张表，目标端两张表由各自的 `TableActor` 独立落库，只保证单表内按主键因果有序与最终一致）；二是**不内置流式 SQL 算子图**（多流 Join、窗口聚合属于计算引擎的职责）。换来的是单源只有一条 Binlog 连接、冷表不占 JVM 内存、以及单表故障的爆炸半径严格收敛在单表内部。

---

## 五篇目录与核心问题

| 篇目 | 拆解的核心问题 | 涉及的核心结构与源码 |
|---|---|---|
| **[一：从连接绑定到分片解耦：多表常驻 CDC 的执行模型与资源边界](01-why-pekko-for-resident-cdc.md)** | 静态管道在多表常驻下哪里失配；本系统两类节点、三条运行通路与四个状态域（`D/L/J/T`）如何协同；单源 Binlog 怎么摆脱慢表反压，几十万冷目录表与物理线程怎么解耦 | `CdcCaptureRuntimeMain` · `CdcRuntimeMain` · `CaptureDomainSharding` · `SharedMySQLCapture`（`Pending` 前缀屏障）· `TableActor` 四层粒度与七角色连接池 |
| **[二：一条行变更的内核生命周期：事件组组装、双路队列与目标账本](02-source-and-recovery-contract.md)** | 主键更新跨回调拆包怎么配对成不可变组 $I_g$；Artery 内存直推与持久日志 `L` 怎么靠单链表前驱指针无锁切换；无 XA 下目标端怎么判重并省掉 80%+ 状态库写操作 | `MySQLCdcGroup` · `MySQLCdcGroupAssembler` · `pekko_capture_log` · `CaptureTableGraphAccess` · `MySQLCdcApplyEngine` |
| **[三：跨存储域崩溃恢复与日志 Purge：T / J / D 如何对齐与回收](03-real-mysql-journal-failure.md)** | 源端位点 `D`、事件日志 `J`、目标账本 `T` 在宕机或 `COMMIT` 回复丢失（`08S01`）时怎么对齐；长 `ACK` 链怎么折叠校验；常驻运行下三类历史数据按什么水位 Purge | `MySQLCaptureStore`（`pekko_capture_ack_checkpoints_v1` 锚点折叠）· `BootstrapJournalProgressVerifier`（`FOR SHARE` 交叉核验）· 三层在线 Purge |
| **[四：无锁全量转流与多版本 Schema：从一致性快照切分到在线加列](04-batch-to-stream-low-high.md)** | 跨连接 `REPEATABLE READ` 续扫游标为什么会漏行；跨节点无锁并行直扫 + `(B, F]` 全镜像回放为什么能精确收敛；流式途中源表执行 `ALTER TABLE` 怎么卡准批次边界演进 | `BootstrapRowCodec` · `BootstrapSnapshot`（复合键字典序谓词）· `BootstrapRunner` · `SnapshotChunkWorker` · `OnlineDdlTableGraphEvolver` |
| **[五：路线裁决与实测对照：表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图](05-pekko-vs-flink-cdc.md)** | Flink CDC 3.6 与本系统各自如何组织全量切分、高低水位合并与一致性恢复；同 K8s 集群及专项基准实测数据（内存、全量/增量吞吐、毒丸隔离、冷表唤醒）为何呈现显著差异；自建内核付出了哪些协议代价 | `MySqlSourceEnumerator / MySqlSnapshotSplitReader`（Flink CDC 3.6）对照 `SharedMySQLCapture / TableActor / SnapshotChunkWorker` · `PekkoVsFlinkNicheBenchmarkSpec` |
