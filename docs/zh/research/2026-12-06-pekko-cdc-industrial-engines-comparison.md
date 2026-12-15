---
title: "GitHub 四大主流同步与 CDC 引擎源码级横评档案"
subtitle: "Comparative Architecture Study: DataX · Spark · Flink CDC · TiCDC vs. Pekko CDC"
author: Xuxiaotuan (xuyinyin)
created: 2026-12-06 21:23
updated: 2026-12-06 22:02
label: reference-comparison
tags: [CDC, Benchmark, Architecture-Comparison, Alibaba-DataX, Apache-Spark, Apache-Flink-CDC, PingCAP-TiCDC, Apache-Pekko]
baseline: "Xuxiaotuan/pekko-reference @ f571524"
---

# GitHub 主流数据同步与 CDC 引擎深度对比档案

> **系列档案导航（Pekko CDC 研究与演进全集）**：
> - **核心学术论文**：[2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md](2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md)
> - **全景演进路线图（P1–P8）**：[2026-12-06-pekko-cdc-roadmap.md](2026-12-06-pekko-cdc-roadmap.md)
> - **工业主流四强横评（本文）**：`DataX` · `Spark` · `Flink CDC` · `TiCDC`
> - **顶会论文与全网新锐深挖**：[2026-12-06-pekko-cdc-academic-and-frontier-survey.md](2026-12-06-pekko-cdc-academic-and-frontier-survey.md)
> - **第一阶段（P1–P3）落地设计详规**：[2026-12-06-pekko-cdc-phase1-implementation-spec.md](2026-12-06-pekko-cdc-phase1-implementation-spec.md)

---

> **核心结论先行**：把 GitHub 上这五大开源引擎放在同一张分布式系统坐标系里看，会发现一个极其清晰的行业演进趋势——**PingCAP 为支撑百万表规模而重写的 `pingcap/ticdc` 新架构（`Maintainer` + `Dispatcher` Actor 化 + `EventService` 解耦），与 `pekko-reference` 在顶层并发哲学上殊途同归**。区别在于 TiCDC 依赖底层 TiKV 分布式 Raft Region 与 PD 全局 `TSO`，而 **Pekko CDC 在标准单体日志数据库（MySQL 单一 Binlog / PostgreSQL 单一逻辑复制槽）且不引入 Kafka 的前提下，独立打通了「单连接共享分区日志 + 虚拟 Actor 分片钝化 + 无 XA 四域恢复格」闭环**。

---

## 一、五大系统的底层计算范式谱系

不同项目的优缺点，本质上在它们选择**第一性计算模型**的那一刻就已经注定了：

```mermaid
flowchart TB
    subgraph Batch["1. 离线切片通道模型 (alibaba/DataX)"]
        DX1["JobContainer (splitPk 静态切分)"] --> DX2["TaskGroupContainer (线程池)"]
        DX2 --> DX3["Reader -> MemoryChannel -> Writer"]
    end

    subgraph MicroBatch["2. Driver 纪元微批/流湖模型 (apache/spark)"]
        SP1["Kafka / Debezium 外部日志总线"] --> SP2["Driver OffsetSeqLog (Epoch 调度)"]
        SP2 --> SP3["Executor Shuffle / MERGE INTO Lakehouse"]
    end

    subgraph GlobalDAG["3. 全局 Barrier 静态算子流图 (apache/flink-cdc)"]
        FL1["MySqlSourceEnumerator (切片分配)"] --> FL2["MySqlSplitReader (DBLog 高低水位)"]
        FL2 --> FL3["Chandy-Lamport 全局 Barrier -> 2PC Sink"]
    end

    subgraph KVActor["4. 分布式 KV Actor 变更流 (pingcap/ticdc 新架构)"]
        TI1["TiKV Regions -> EventCollector / EventService"] --> TI2["Maintainer 协调 + 表级 Dispatcher (Actor 邮箱)"]
        TI2 --> TI3["ResolvedTs 水位推进 -> 下游 Sink"]
    end

    subgraph PekkoCDC["5. 共享分区日志 + 虚拟 Actor 分片 (pekko-reference)"]
        PK1["单连接 Capture (Link_buf 前缀屏障)"] --> PK2["RANGE(seq) 共享日志 L + Artery TCP 直推"]
        PK2 --> PK3["Cluster Sharding TableActor (冷表 0B 钝化 + T<J<L<D 恢复)"]
    end
```

---

## 二、十大核心工程维度硬核横评

| 架构维度 | Alibaba DataX (`alibaba/DataX`) | Apache Spark (`apache/spark` + Kafka/Debezium) | Apache Flink CDC (`apache/flink-cdc` 3.x) | PingCAP TiCDC (`pingcap/ticdc` 新架构) | **Pekko CDC (`pekko-reference`)** |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **核心计算原语** | 单 JVM 线程对 + 有界阻塞队列 `MemoryChannel` | Driver 协调 RDD/DataFrame 微批纪元（及新 `Real-Time Mode`） | 静态常驻算子有向无环图（DAG）+ 全局 `CheckpointBarrier` | Go 自研 Actor 邮箱（`pkg/actor`）+ `Maintainer` / `Dispatcher` | **Pekko Typed 纯函数虚拟 Actor 分片（`ClusterSharding`）** |
| **源端数据库直连能力** | 纯 JDBC `SELECT` 批量拉取（**无 Binlog/WAL 能力**） | **无原生直连 Binlog 状态机**（强依赖前置 Debezium + Kafka） | 原生 FLIP-27 直连 MySQL/PG（快照期与动态加表需额外连接） | 原生直连分布式 TiKV gRPC `ChangeData` 流（仅限 TiDB 源） | **原生直连 MySQL Binlog 与 PG 逻辑槽（全程严格单源 `1` 条日志连接）** |
| **无锁全量快照一致性** | ❌ **不一致（撕裂读）**：`splitPk` 多线程并发扫表期间源端若有写入，目标端会出现幻读/漏行/主键冲突 | 依赖外部快照导入 + Kafka LSN 高水位去重合并（架构链路长） | ✅ **DBLog 高低水位交织**：每个 Chunk 独立插 `LOW/HIGH` 水位并在算子内存做差值折叠 | ✅ **分布式 MVCC 快照**：直接按 PD 全局单调 `StartTs` 读取历史一致性视图 | ✅ **预闭合起点 `B` + 短事务并行切片 + `(B, F]` 全行镜像右覆盖**（`O(pageRows)` 恒定内存） |
| **崩溃恢复与 Exactly-Once** | ❌ 无流式位点；任务失败需清空目标表或按业务字段重跑 | `OffsetSeqLog` + 幂等/事务提交到 Iceberg/Hudi/Delta 表格式 | **Chandy-Lamport 异步屏障快照（ABS）** + RocksDB 状态 + `2PC` | 表级单调 `ResolvedTs` 水位 + 下游按主键/事务拆分幂等重放 | **无全局 Barrier、无 XA 四域偏序格（`T < J < L < D`）** + 同事务组账本消解 `08S01` |
| **单表毒丸故障爆炸半径** | 单个 `Task` 重试耗尽后整个 `JobContainer` 退出失败 | 单个微批内任意分区解析/写入异常导致整个 Streaming Query 终止 | **连通 Pipelined Region 全量回滚重启**（1 表窄化 DDL 拖垮同作业数百张健康表） | 新架构按表级 `Dispatcher` 隔离，大幅降低跨表干扰（仍受全局 `Changefeed` 配置约束） | **严格 `0%` 爆炸半径**：毒丸表独立进入 `PAUSED`，其余成百上千张 `TableActor` 零重启、零抖动 |
| **万张静默冷表的内存驻留** | 不适用（批作业跑完即退出 JVM） | Kafka 分区元数据与 StateStore 随订阅规模常驻 | `O(S)`：Enumerator 切片元数据、Schema 历史与算子状态常驻内存 | 旧架构约 `O(S)`（千表即 OOM）；新架构靠共享 `EventService` 压至百万表级常驻小对象 | **严格 `0 B`（`O(\|A(t)\|)`）**：冷表经 `Passivate` 彻底销毁 Actor 与流图，推送到达毫秒级自动唤醒 |
| **慢表反压与队头阻塞（HoL）** | 单表作业无跨表干扰；多表合跑时共享 `TaskGroup` 槽位 | 单个慢 Task 拖慢整个 Micro-Batch 纪元推进（Straggler 效应） | **端到端 Credit 反压直传导至源端读取器**，1 张慢表憋停全实例所有表 | `EventService` 本地 Pebble 磁盘落盘缓冲，解耦下游慢表与 TiKV 拉取 | **共享分区日志 `L` 落盘解耦 + Artery 直推快路径**：慢表自动退回读 `L`，绝不阻塞源端唯一连接 |
| **动态加表与列映射演进** | 需修改 JSON 脚本重新拉起离线进程 | 需修改 Debezium 配置 + Spark DDL / Schema Evolution 重启或合并 | 动态加表通常需触发 `Savepoint` 重启；YAML Pipeline 支持声明式路由与宽化 DDL | 支持在线修改 Changefeed 规则动态增删表与同步 DDL | **零停机 API 动态订阅**（源库插 `SUBSCRIBE` 帧定界 `B`）+ 任务级 `CdcColumnProjection` + 在线安全 DDL |
| **单表极限吞吐上限** | 高（纯批量 JDBC `rewriteBatchedStatements` 无日志解析） | **极高**（擅长十万~百万行/秒级列式湖仓批量 Compaction） | **极高（`20,000 ~ 100,000+ rows/s`）**：全内存流水线无中间库落盘 | **极高**：多 TiKV 节点并行拉取 + 多 Sink Worker 分发 | **中高（`1,500 ~ 5,000+ rows/s` 实时流 / `35,000+ rows/s` 快照）**：主动支付一次写共享日志 `L` 的 ACID 事务代价 |
| **基础设施运维复杂度** | 极简（单机 CLI 进程，需配外部调度器如 DolphinScheduler） | 重（需维护 Debezium + Kafka 集群 + Spark 集群 + 对象存储） | 中重（需维护 Flink 集群 + ZooKeeper/K8s HA + DFS Checkpoint 存储） | 专用于 TiDB 生态（依赖 PD + TiKV + TiCDC 节点本地高速 SSD） | **轻量云原生**：仅需 `Capture` + 无头 `Worker` 两类无状态 Pod + 高可用状态 MySQL |

---

## 三、逐个项目的源码级机制剖析与对标

### 1. 对标 `alibaba/DataX`（`https://github.com/alibaba/DataX`）：为什么离线 `splitPk` 不能直接当准实时 CDC 用？
DataX 的核心代码集中在 `JobContainer.java`、`TaskGroupContainer.java` 与 `RdbmsRangeSplitWrap.java`：
- **DataX 的做法**：启动时查一次 `SELECT MIN(id), MAX(id)`，按 `splitPk` 切成 $N$ 条区间 SQL（`WHERE id >= a AND id <= b`），由多个 `Reader` 线程各自在不同时间点开启独立 JDBC 查询灌入 `MemoryChannel`。
- **致命的一致性缺口**：如果表在 10 分钟扫描期间有在线业务写入——例如某行状态在切片 1 扫描后发生了更新，或者业务发生了跨区间主键更新/删除——DataX **没有任何 Binlog 补偿阶段**，最终落库状态是**既不等于扫描开始时刻、也不等于扫描结束时刻的「时空撕裂视图（Torn Snapshot）」**。
- **Pekko CDC 的超越**：[BootstrapSnapshotStrategy.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala) 同样采用短事务并行主键区间扫描（2026-12-09 同口径实测 `11,839 rows/s`，早期多 Worker 观测 `35,585 rows/s`，且不胀 InnoDB History List），但它在扫表前先在共享日志 $L$ 中闭合了下界 $B$，扫表结束后闭合切点围栏 $F$，利用区间 $(B, F]$ 的全行镜像执行**右覆盖重放（Right-Overwrite）**，从数学上严格消除了多线程切片的时间偏斜。

### 2. 对标 `apache/spark`（`https://github.com/apache/spark`）：计算引擎 vs. 复制状态机
GitHub 上所有基于 Spark 的生产级 CDC 方案（如 `Debezium -> Kafka -> Spark Structured Streaming -> Iceberg/Hudi`），本质上都是**「外部日志采集 + Spark 状态化归并」**的两段式架构：
- **Spark 的绝对统治区**：当目标是把海量变更写入 Apache Iceberg / Paimon / Hudi 数据湖，并在写入途中做大宽表 Shuffle Join、去重排序和小文件 Compaction 时，Spark 的分布式 Shuffle 与列式向量化引擎无可替代。
- **为什么 Spark 不适合做「万表 OLTP 实时镜像底座」**：（1）不负责源库单连接 Binlog/WAL 的精细前缀提交、跨回调主键变更配对（`pk.d + pk.c`）与在线增量快照交织；（2）每个微批受最慢 Task 制约，单作业跑千表易因单表冲突全挂，拆成千个 Driver 则内存爆炸。

### 3. 对标 `apache/flink-cdc`（`https://github.com/apache/flink-cdc`）：全局 Barrier 流图 vs. 分片虚拟 Actor
- **Flink CDC 的优势区间**：表数量少而精（1~50 张大热表）、单表持续写入数万行/秒、要求流中直接做多表 `JOIN` / 窗口聚合、或写入仅支持 `2PC` 的湖仓格式。
- **Pekko CDC 的优势区间**：多租户 SaaS / 分库分表 / 整实例常驻同步（单实例 **500 ~ 50,000 张目录表**，90/10 冷热幂律分布）、源库严禁多条 Dump 连接、要求单表毒丸 DDL `0%` 连坐半径、且硬件资源预算敏感（`1.2 GiB` vs. `2.2 ~ 5.4 GiB`）。

### 4. 对标 `pingcap/ticdc`（`https://github.com/pingcap/ticdc`）：最值得深思的「架构殊途同归」

| `pingcap/ticdc` 新架构模块 | `Xuxiaotuan/pekko-reference` 对应模块 | 共同解决的本质矛盾 |
| :--- | :--- | :--- |
| `EventCollector` + 本地 Pebble `EventStore` / `EventService` | [SharedMySQLCapture.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala) + `RANGE(seq)` 分区共享日志 `L` + [CaptureTableGraphAccess.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala) | **把「源端日志抽取排序」与「下游千表消费速度」物理拆开**，防止慢表把上游连接反压憋死 |
| `Maintainer`（管理 Changefeed 表分片调度与故障迁移） | `CaptureGuardian` + `WorkerGuardian` 的 `ClusterSingleton` 协调器与 `ClusterSharding` | 将调度控制面与数据转发面分离，节点宕机时只迁移受影响的表实体 |
| 表级 `Dispatcher` + Go Actor Mailbox（`pkg/actor`） | [TableActor.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala)（Pekko Typed 纯函数状态机 + `StashBuffer`） | 用**消息驱动的无锁单表状态机**替代多线程共享锁，彻底隔离单表状态转换与重试 |
| `ResolvedTs` 单调水位推进磁盘 GC | [CaptureConsumerStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala)（`journal_floor` + 僵尸围栏）+ `DROP PARTITION` | 安全计算全集群最低未消费水位，常数级物理回收历史日志空间 |

---

## 四、吸收自本组对标的三大高价值特性（已纳入路线图 `P1–P3`）

1. **P1（超越 `alibaba/DataX` `Channel.java` 锯齿休眠限流）**：精读 DataX `Channel.java:195-227` 可见，其原版限流每满 `1000ms` 才统计一次超额带宽并直接调 `Thread.sleep` 硬阻塞工作线程（呈锯齿脉冲流量且不支持运行期热改阈值）；Pekko CDC 升级为无锁纳米级 `AtomicLong` 平滑令牌桶 + `pekko.pattern.after` 纯异步背压 + CRDT 热广播；
2. **P2（源自 `apache/flink-cdc` YAML Pipeline）**：库级正则路由与源端 `CREATE TABLE` 零停机自动建表入流；
3. **P3（精读 `pingcap/ticdc` `table_progress.go` & `slots.go` 提炼）**：单 `TableActor` 内部 $K$ 路一致性哈希子通道并发流水线（`SubSpanBatchPipeline`），直接吸收 TiCDC `TableProgress` 的 $O(1)$ 双向链表乱序完成前缀水位追踪器，以及 `slots.go:135` 按槽序号排序防死锁的双槽局部栅栏机制。

---

## 五、上游主干源码逐行对质附录（`master` 真实代码级差异存证）

- **`apache/flink-cdc`**：
  - `SnapshotSplitReader.java:321`：每个切片在 `pollWithBuffer()` 内构造 `Map<Struct, List<SourceRecord>> snapshotRecords` 全量驻留堆内存；`MySqlSnapshotSplitReadTask.java:178-186` 虽提供 `isBackfillSkipped`（令 `HW = LW`），但明确标注降级为 At-Least-Once；
  - `RecordUtils.java:145-151`：跨切片边界的主键更新（Chunk Key Update）因各切片字典孤立无法原子配对，源码注释确认退化为 At-Least-Once；而 Pekko CDC 因在全切片落盘后按全局共享日志 $(B, F]$ 顺序重放 `pk.d + pk.c`，严格保持精确收敛；
  - `StatementUtils.java:130-138` & `MySqlChunkSplitter.java:341-350`：使用 `SELECT MAX(pk) FROM (SELECT pk ... LIMIT chunkSize) T` 仅传回单行边界，并专门处理了 MySQL 大小写不敏感排序规则（如 `'e'` vs `'E'`）导致的切片死循环边界——值得我方 `BootstrapSnapshot.nextUpper` 直接借鉴！
- **`pingcap/ticdc` & `pingcap/tiflow`**：
  - `downstreamadapter/dispatcher/table_progress.go:97-183`（仅 208 行）：用 `container/list` 双向链表 + 节点完成回调 `list.Remove(elem)`，在 $O(1)$ 时间内从乱序完成的异步 Sink 批次中算出最早未完成事件减一的连续安全水位 `GetCheckpointTs()`；
  - `downstreamadapter/sink/mysql/sink.go:145-148`：显式将目标池拆分为 `dmlDB` 与 `controlDB`（防止 DDL/清理任务排在长 DML 后面互相饥饿）；对照我方 `MySQLCdcApplyEngine.scala:239`，应将每 60 秒触发的 `maybeTrimGroupLedger` 改为后台异步执行，消除同步阻塞尾延迟尖峰；
  - `pkg/causality/internal/slots.go:134-136`：多键冲突事务按 `hash % numSlots` 升序加锁，既根除循环死锁，又允许 `pk.d + pk.c` 仅锁关联的 2 条子通道而无需排空全表全部 $K$ 条通道！
