# Pekko CDC 内核剖析（五）：路线裁决与实测对照——表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

前四篇把 Pekko CDC 从双层分片架构、事件组组装、跨存储域 `T / J / D` 恢复到无锁转流与多版本 Schema 的每一块机制都拆开看了一遍。来到收官篇，我们把这套系统放回工业界最熟悉的坐标系——与广泛使用的 **Apache Flink CDC 3.x**（本文源码对照固定为 `release-3.6.0` MySQL Source，运行时参照 Flink 1.20）做一次面对面的架构设计说明、实测数据对比与底层成因拆解。

这两套系统并不是“谁取代谁”的关系，而是对同一个分布式核心问题作出了截然相反的顶层抉择：**当一个运行时同时承载成百上千张表的全量快照与实时增量复制时，一致性与故障恢复的最小命运单元（Unit of Fate）究竟设在“作业级（Job DAG）”，还是设在“单表级（Table Entity）”？**

## 0 结论

先把两套架构的设计取向与核心实测表现浓缩成一张总表：

| 对比维度 | Flink CDC 3.x（全局 Barrier 算子图） | Pekko CDC（共享日志 `L` + 表级 Actor 状态机） |
|---|---|---|
| **最小恢复与命运单元** | **Job / 连通 Pipelined Region**（同作业多表共进退） | **单张表 `TableActor`**（按 `taskId` 独立寻址、退避与暂停） |
| **捕获与消费耦合方式** | TaskManager 内存队列 + Netty Credit 反压直连 | 关系型持久日志 `pekko_capture_log` 解耦 + Artery 二进制旁路直推 |
| **快照高低位点合并设计** | `MySqlSnapshotSplitReader` 在 **JVM 堆内存**缓存整块切片并回放 `[low, high]` Binlog 后发射干净流 | `SnapshotChunkWorker` 流式分页（1000 行/页）**直写目标表**，最后顺序回放 `L(B, F]` 全镜像覆盖收敛 |
| **同 K8s 集群常驻内存水位** | **`2,187 MiB`**（纯 Flink CDC）/ **`5,419 MiB`**（含 Paimon 湖仓）；同 cgroup 最小三 Pod 为 `1,024 MiB` | **`~1,228 MiB`（`1.20 GiB`）**（2 Capture HA + 2 Worker 高可用全开）⚠️ 该优势只对**含 Paimon 的大规格** Flink 成立；**同 footprint（每 Pod `1 GiB`）下 Pekko 4 Pod 为 `1,670 MiB`，反而高 `1.63x`**，见 [§3.1b](#31b-2026-12-09-同口径对撞实测) |
| **12.8 万行全量快照吞吐** | `5,164 ~ 9,972 rows/s`（`parallelism=1 ~ 4`，2026-12-10 各 `3` 次） | **`14,703 rows/s`**（`128,000` 行，`6` 次中位 `8.706 s` 建流；`parallelism=1` 对 Flink `2.85x`、`p4` `1.47x`）〔基线期四节点口径曾报 `35,585 rows/s` / `3.60s`，本 footprint 不可复现，见 §3.1b〕 |
| **单表实时增量吞吐** | **`2,440 ~ 2,452 rows/s`**（突发 / 持续压力，`n=3`） | `2,386 ~ 2,560 rows/s`（同 `n=3`）——**两臂同量级**；生成端速率自身漂移 `2.0x ~ 2.1x`，不可归因 |
| **单表毒丸 / 非兼容 DDL 爆炸半径** | **数据面也零连坐**（开启 `region` 失效转移后实浏）；但控制面持续抖动：坏 pipeline 无限重启，作业在 `RUNNING ↔ RESTARTING` 间翻转 | **`0%` 爆炸半径**（仅故障表确定性 `PAUSED`，健康表 `0` 重启；差别在运维可见性） |
| **捕获故障切换** | 强杀承载任务的 TM：用户可见中位 **`3,997 ms`**，零丢失（`region` 失效转移开启后；文献的 savepoint `8 ~ 35 s` 不代表自动失效转移） | **本地选举：删除 → 新 owner 拿租约 `514ms` 中位（优雅）/ `245-466ms`（SIGKILL）**；删除 → 继任者 domain 启动 **`2,523ms`**；**删除 → 其后写入的行落地 `5,308ms` 中位**（3/3 样本）；**强杀 → 目标追平 `33.9s`**（两节点口径）。四个口径不同，见 §3.1b |
| **动态加表到首行** | 取消 + 重提 6 条 pipeline：首行中位 **`16.85s`**，且**已运行 5 张表停写 `14.2s`** `[12.1 .. 14.2]`（`n=3`） | **`4.98s`** 首行（`n=6`），且**已运行表停写 `0.0s`**——加表不打断已有表 |

> 这张总表里两个数字被**主动下调**：`542ms` 的原文口径是「滚动切换 → binlog 接管」，按该口径重测为 `3.57s` 中位（重试策略修复后 `1.86s`）；端到端（强杀→追平）为 `33.9s`，用户可见口径（删 Pod 后新写入行落地）为 `5,308ms` 中位。`~320ms` 加表重测为 `4.98s`（`n=6`）。它们仍快于 Flink 的 Savepoint 重启路径，但**不再作为“亚秒级架构优势”引用**。另外两行也与更早版本**反向**：毒丸隔离在 Flink 上同样成立（差别在运维可见性），接管时间 Flink `3,997ms` 略快于 Pekko `5,308ms`——论文正文已撤回相应暗示。

下文按四个部分展开：第 1 节对称拆解 **Flink CDC 3.6 与 Pekko CDC 各自的完整设计说明**；第 2 节分析场景迁移到“万表稀疏常驻平台”时的结构摩擦点；第 3 节给出 **K8s 线上实测与专项基准实验数据对比表，并逐项解释每组数字背后的物理原因**；第 4 节清算自建协议代价，并给出三个正交设计维度的选型判据。

---

## 1 两套架构的完整设计说明对照

要看懂后面的性能与隔离数据，必须先把两套系统内部“控制怎么走、全量怎么切、增量怎么推、状态放哪里”画在同一张比例尺下：

![命运共同体对比：Flink CDC 全局算子 DAG vs Pekko CDC 表级分片 Actor](../../assets/pekko-vs-flink-architecture.svg)

```mermaid
flowchart TB
    subgraph FlinkDesign["Flink CDC 3.6 设计：全局 Enumerator 协调 + Chandy-Lamport Barrier 对齐"]
        direction LR
        FE["JobManager: MySqlSourceEnumerator<br/>维护 SnapshotPendingSplitsState<br/>(remainingSplits / finishedOffsets / tableSchemas)"]
        FSR["TaskManager: MySqlSnapshotSplitReader<br/>堆内缓存整块 Split + 临时 Binlog 折叠 [low, high]"]
        FBR["TaskManager: MySqlBinlogSplitReader<br/>单并发拉取增量 + shouldEmit 水位过滤"]
        FCB["Chandy-Lamport Checkpoint Barrier<br/>统一冻结 Source + 算子状态写入 RocksDB / DFS"]
        FSK["Stateful Operators & 2PC Sink<br/>流式 Join / Window / 湖仓预提交事务"]
        FE -->|"派发 SnapshotSplit"| FSR
        FSR -.->|"Checkpoint 确认完成后收拢"| FBR
        FSR & FBR --> FCB --> FSK
    end

    subgraph PekkoDesign["Pekko CDC 设计：共享持久日志 L 解耦 + 双层 Cluster Sharding 实体自治"]
        direction LR
        PC["Capture 集群: LocalCaptureDomains<br/>单源 1 条 Binlog + Pending 前缀屏障"]
        PL["状态库 L (pekko_capture_log)<br/>Z1: 压缩落盘 + ACK 锚点链 D"]
        PA["Worker 集群: 分片 TableActor<br/>每表独立状态机 + BootstrapJournal (J)"]
        PCW["Worker 集群: SnapshotChunkWorker<br/>Receptionist 跨 Pod 1000行流式直写"]
        PT["目标库 T (MySQLCdcApplyEngine)<br/>PK-Hash 批写 + group_ledger + Online DDL"]
        PC -->|"1. 必经持久写"| PL
        PC ==>|"2. Artery 二进制旁路直推 (94.6%)"| PA
        PL -.->|"3. 落伍按序回退拉取"| PA
        PA -->|"扇出主键切片"| PCW --> PT
        PA -->|"回放 L(B,F] 及实时流"| PT
    end
```

### 1.1 Flink CDC 3.6 的运行机制设计（基于源码链路）

翻开 Flink CDC `release-3.6.0` 的 `flink-connector-mysql-cdc` 模块，它的核心是一套构建在 Flink Source API（FLIP-27）与异步全局快照之上的状态机：

1. **全局分片协调器（[`MySqlSourceEnumerator`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/enumerator/MySqlSourceEnumerator.java) + [`MySqlHybridSplitAssigner`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/assigners/MySqlHybridSplitAssigner.java)）**  
   JobManager 侧的 Enumerator 通过 `MySqlChunkSplitter` 将所有待同步表按主键切分为一组 `MySqlSnapshotSplit`，并在 `SnapshotPendingSplitsState` 中集中维护已处理表、剩余切片、已分配切片、各切片完成水位 `splitFinishedOffsets` 以及全部监控表的 `tableSchemas`。
2. **切片堆内缓冲与高低水位折叠（[`MySqlSnapshotSplitReader`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/reader/MySqlSnapshotSplitReader.java)）**  
   并行 TaskManager Reader 领到一个 `MySqlSnapshotSplit` 后：先查询当前全局 Binlog 位点记为 `lowWatermark`；接着执行无锁区间 `SELECT` 把该切片（默认 `8096` 行）的数据**完整缓存在 TaskManager JVM 堆内存 Map 中**；扫完立刻再记一次 `highWatermark`。如果 `high > low`，Reader 开启一条**临时 Binlog 连接**拉取 `[low, high]` 区间的变更，在堆内存 Map 里按主键覆盖/删除刚才扫出的行，最后把合并干净的数据发射给下游算子。
3. **全量向单流 Binlog 交接（`createBinlogSplit` + [`BinlogSplitReader.shouldEmit`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/debezium/reader/BinlogSplitReader.java)）**  
   当所有表的 `SnapshotSplit` 都汇报完成后（在并行度 `> 1` 时，需等待一次包含完成状态的 Checkpoint 成功回调 `notifyCheckpointComplete`），`MySqlHybridSplitAssigner` 取所有切片最低完成水位构造出唯一的 `MySqlBinlogSplit` 下发给单个 Reader 子任务。在追赶高低水位交错区时，`shouldEmit` 对每条增量事件检查其主键所属切片：若当前 Binlog 位点 `<=` 该切片的 `highWatermark`，说明该变更已在第 2 步被合并进快照，当场过滤丢弃；越过最高水位后进入纯增量转发。
4. **全局一致性兜底（Chandy-Lamport Barrier）**  
   JobManager 周期性向 Source 注入 Checkpoint Barrier。Barrier 流经整张算子图，将 [`MySqlSourceReader.snapshotState`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/reader/MySqlSourceReader.java)（含在途切片、已完成未确认切片与当前 Binlog 偏移）、中间有状态算子（RocksDB）以及下游两阶段提交 Sink（`CommittingSink`）统一对齐在同一个 `checkpointId` 上。

### 1.2 Pekko CDC 的运行机制设计（无全局 Barrier 的解耦重构）

面对同样的“无锁全量 + 实时增量 + 崩溃精确恢复”目标，Pekko CDC 拆掉了横跨多表的全局算子图，把职责拆给捕获分片、持久日志 `L` 与单表 Actor 三个独立层次：

1. **按源分片的单连接捕获层（`LocalCaptureDomains` + `SharedMySQLCapture`）**  
   每个源 MySQL 实例在 `pekko-cdc-capture` 双副本集群中对应一个分片实体，由主副本通过会话级 `GET_LOCK` 持有**唯一一条**物理 Binlog 连接（备副本只常驻 JVM，不持有实体）。捕获端通过 `Pending` 回调前缀屏障跨批配对主键变更与事务边界，先将完整事件组 `MySQLCdcGroup` 以 `Z1:`（Deflate）压缩帧写入状态库 `pekko_capture_log`（`L`），随即推进源端位点确认——**绝不等待任何慢表消费**。
2. **按表分片的自治实体与冷热解耦（`TableCdcSharding` + `TableActor`）**  
   十万级表目录静默存放在 `pekko_cdc_tasks_v1` 索引中（JVM 堆内 0 对象）。只有活跃同步表才会在 `pekko-cdc-worker` 集群中被唤醒为独立的 `TableActor` 状态机，各自持有私有的 `BootstrapJournal`（`J`）、指数退避计时器与空闲钝化钩子（默认 30 分钟无流量自动 `Passivate` 释放内存）。
3. **跨节点流式直写与 `(B, F]` 右覆盖转流（`BootstrapRunner` + `SnapshotChunkWorker`）**  
   新表启动时不在内存里攒整块切片，也不开任何临时 Binlog 连接：先在源端闭合捕获起点 `B`，接着通过 Pekko `Receptionist` 发现集群所有存活 Worker 节点上的 `SnapshotChunkWorker`，按集群总预算 `effectiveParallelism` 流式分页（每页 `1,000` 行）直接批量 `Upsert` 目标表；全部切片写完后打下终点 `F`，按严格因果顺序回放 `L(B, F]` 内的 `FULL` 行镜像抹平所有切片读视图时间差，无缝切入 `STREAMING`。
4. **双路队列增量消费、流内 DDL 与 `T / J / D` 显式账本恢复**  
   进入实时流后，正常态下捕获端直接经 Artery TCP 将 `CompressedPushBatch` 推送至 `TableActor` 内存队列（省去读库 SQL），异常或落伍时凭 `prevSubscriptionSeq` 单向链表校验零丢包切回读 `L`；读取端在 `schemaId` 切换边界自动切批交由 `OnlineDdlTableGraphEvolver` 执行幂等在线加列/拓宽；目标端通过业务表与 `pekko_sync_cdc_group_ledger` 在同一事务提交（`T`；MySQL 分桶批写是**每桶一个事务**，PostgreSQL 走 `UNNEST`）配合 `event_journal` 尾感知合并刷盘（`J`）与 `RANGE (seq)` $O(1)$ 分区淘汰闭环恢复。

### 1.3 运行时可观测性与拓扑范式对照：从算子 Vertex DAG 到双层 Actor 拓扑

两套内核模型的差异，同样直接体现在运行时控制台的拓扑表达上：
- 在 Flink Web UI 中，拓扑图的一等公民是**算子顶点（Operator Vertex：`Source -> Calc -> Sink`）**——所有被同一个作业接管的几百张表折叠在同一个 `MySqlSource` 顶点内部，很难从算子图上单独拎出第 37 张表的消费滞后、独立暂停它或查看它的内存驻留状态；
- 在 Pekko CDC 内置的运行时控制台（`pekko-cdc-capture` `:8080/ui`）中，拓扑天然拆为上下贯通的两层：**Layer 1（Cluster Topology）** 展示 `Capture` 主备租约节点、无 HTTP 头部的 `Worker` 计算节点、100 个分片路由矩阵与 `0 B JVM Heap` 钝化冷表池；下钻任意单表即进入 **Layer 2（Table Pipeline & Actor）**，独立展示该表的 `D -> L -> T -> J -> ACK -> D` 闭环水位、异常诊断与通过 Artery `InspectActor` 实时抓取的 Actor `#UID`、邮箱计数及 30 分钟钝化倒计时：

![Pekko CDC 单表闭环 DAG 与实时水位控制台](../../assets/ui-table-pipeline-dag.png)

---

## 2 两套设计在关键机制上的直接碰撞

把两边的设计摆在一起，就能清楚看到：**Flink CDC 的每一处设计都在为“高吞吐干净流 + 有状态算子图”服务；而 Pekko CDC 的每一处设计都在为“海量表常驻隔离 + 单表秒级动态控制”服务。**

1. **故障爆炸半径（连通 Region vs 实体沙箱）**  
   在 Flink CDC 单作业复用连接模式下，进入增量阶段的数百张表共享同一个单并发 `MySqlBinlogSplitReader`，整个作业属于同一个连通 `Pipelined Region`。只要其中 1 张表遇到非兼容删列 DDL、上游脏数据转换异常或目标表唯一键冲突抛出未捕获异常，JobManager 就会触发 Region Failover 把全部数百张正常表一起回滚到最近一次 Checkpoint 重启；若毒丸未人工干预，整个作业反复重启停摆。而在 Pekko CDC 中，异常被严格封锁在故障表自己的 `TableActor` 内（瞬态错误局部退避，非兼容 DDL 原地置为 `PAUSED`），配合 `per-table-max-log-bytes`（`128 MiB`）单表配额自动退订，同实例其余健康表 **0 重启、0 回滚**。
2. **动态加表、停表与重刷的运维粒度**  
   Flink CDC 支持正则匹配与 `scan.newly-added-table.enabled` 发现新表，但在多租户平台里若要“随时单独暂停某一张表、单独清空某张表重跑全量、或下线某张表释放状态”，单作业模式下往往仍需配合 Savepoint 重启整个 Job（若改为每张表起一个独立 Flink Job，则会退化回源库上百条 Binlog Dump 连接）。Pekko CDC 新增订阅只需向源端打入 `B` 围栏，取消订阅只需写入 `STOP` 围栏并停止该 `TableActor`，全程 **0 进程重启**。
3. **快照期间的内存峰值与源端连接行为**  
   Flink `MySqlSnapshotSplitReader` 在堆内缓存整个 Split（`8096` 行，遇到含大 `JSON / TEXT` 的宽表时单并发切片易产生数十至上百 MiB 堆对象）并开启临时 Binlog 连接做内存合并，换取下游算子直接拿到干净流；Pekko `SnapshotChunkWorker` 堆内恒定只驻留当前 `1,000` 行分页缓冲且始终保持源端唯一 1 条 Binlog 连接，代价是在 `REPLAYING` 追齐 `F` 之前目标表处于过渡态，且要求目标存储支持按主键幂等覆盖写。

---

## 3 实测数据对比与底层物理成因解释

> **实验环境与口径说明**：
> 1. **K8s 集群实测环境**：同一套 Kubernetes `bigdata-lab` 命名空间，工作负载与状态库运行于容器化 MySQL 8.0（目标库限制 `1Gi` 内存，状态库为单实例小规格云盘），Pekko CDC 生产镜像版本为 `build-48` 至 `build-53-0cf551b1588d`（2 个 `pekko-cdc-capture` Pod，一主一备：备副本只常驻 JVM，不持有实体 + 2 个 `pekko-cdc-worker` Pod）；Flink 内存基线取自同一 `bigdata-lab` 集群内运行的 Flink CDC 作业与 Flink + Paimon 湖仓同步作业实测容器监控。
> 2. **吞吐对比口径**：Pekko CDC 吞吐与延迟均为上述 K8s 环境真实端到端落库实测值；Flink CDC 吞吐与恢复耗时为相同规格下 Flink CDC 3.x 标准架构参考区间（未在同一张业务表和故障切点上跑极限跑分竞赛，重点解释两套数据通路的量级差异成因）。
> 3. **专项隔离与冷目录基准**：来自仓库内可一键复现的自动化基准套件 [`PekkoVsFlinkNicheBenchmarkSpec.scala`](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoVsFlinkNicheBenchmarkSpec.scala) 与 [`PekkoCdcE2EComparisonSpec.scala`](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoCdcE2EComparisonSpec.scala)。

### 3.1 K8s 集群运行指标对照表

| 实测指标项 | Pekko CDC（全表数字均为**最新一轮**：快照 2026-12-10，突发/持续/内存 2026-12-09 `n=3`；内存总量行仍为基线期口径） | Flink CDC 3.x（同口径实测 / 同集群观测） | 主导优势方 |
|---|---|---|---|
| **集群常驻内存总水位（WorkingSet）** | **`~1.20 GiB`**（Capture 主 `351 MiB` + 备 `252 MiB` + 双 Worker `~600 MiB`） | **`2,187 MiB`**（纯 Flink CDC 作业）<br/>**`5,419 MiB`**（Flink + Paimon 湖仓作业） | **Pekko CDC**（相对**该规模**省 `45% ~ 78%`；最小三 Pod Flink 下反转为 Pekko 更高，见 §3.1b） |
| **12.8 万行端到端建流吞吐（含受理段，非纯扫写）** | **`14,703 rows/s`**（`128,000` 行，`6` 次中位 `8.706 s`，2026-12-10 最新轮；早期多 Worker 观测的 `35,585 rows/s` / `3.60s` 在本 footprint 上不可复现） | `5,164 ~ 9,972 rows/s`（`parallelism=1 ~ 4`，2026-12-10 同口径各 3 次） | 匹配到并行度后 Pekko 领先 `1.47x ~ 2.85x`（区间下界 `1.06x`，见 §3.1b 注 1） |
| **12.8 万行端到端建流耗时（`B→F→STREAMING`）** | **`8.706s`**（`6` 次中位，2026-12-10 最新轮） | `12.835 ~ 24.788s`（`parallelism=4 ~ 1`，各 `3` 次） | Pekko 领先 `1.47x ~ 2.85x`；首行两侧同量级，优势在**尾段收敛**
| **单表实时增量吞吐（5,000 行突发实测）** | **`2,386 rows/s`**（P50 `838.6 ms`）；持续压力 `2,560 rows/s`（P50 `2,161.9 ms`）| **`2,440 rows/s`**（P50 `709.5 ms`）；持续压力 `2,452 rows/s`（P50 `2,672.2 ms`） | **同量级**（生成端速率自身漂移 `2.0x ~ 2.1x`，不可归因；早期一轮的 `1.39x` / `1.21x` 已作废） |
| **实时增量端到端首包延迟** | 突发 `P50/P95 971 / 1,435 ms`；持续压力 `1,787 / 4,204 ms`（Artery 直推命中率 **`94.59%`**，`event_journal` 写合并率 **`81.1%`**） | 内存流式 Sink `50 ~ 300ms`；2PC 湖仓 Sink 受限于 Checkpoint 间隔（`10s ~ 60s`） | 与流式 JDBC 相当；早先 `~178ms` 出自另一种负载形态 |
| **捕获故障切换 / 启动恢复耗时** | 优雅滚动 → **binlog 接管** `1.86s` 中位（n=5，修复前 `3.57s`）；强杀 → **目标追平** `33.9s`（零丢失）；冷启动锚点校验 `1.75 ~ 2.41s` | JobManager / TaskManager 从 Checkpoint 重建算子图恢复 `10s ~ 60s` | 接管为秒级而非亚秒；两口径不可相除。主导项是 2s 的 `RetryAcquire` 退避 |
| **中转日志驻留空间与物理回收** | `Z1:` 压缩帧均长 **`598.6B`**（降 `>55%`），配合 `RANGE (seq)` **$O(1)$ `DROP PARTITION`** + `pekko_capture_log_pinned` 控制帧救援，零碎片秒级归还磁盘（常驻 `< 1 MiB`） | RocksDB 本地 SST 压缩 + 远端 DFS Checkpoint 目录异步文件 GC | 各按存储介质收敛（Pekko 消除行级 DELETE 碎片） |


### 3.1b 2026-12-09 同口径对撞实测（2026-12-10 补测并行度扫描）

上面 §3.1 的数据跨越了不同批次、不同规格的对照对象，只能说明"部署形态差异"。为了得到可直接归因的数字，
2026-12-09 在同一工作节点、同一 cgroup 上限（每 Pod `1 GiB` / `1 CPU`）、同一 MySQL 实例上连续测量两套系统：

| 场景 | Pekko CDC | Flink CDC 3.6 | 比值 |
| :--- | ---: | ---: | :--- |
| **128,000 行全量快照**，Flink `parallelism=1` | **`8.706 s`** [`7.493 .. 11.746`]（`6` 次） | `24.788 s` [`24.672 .. 25.001`]（`6,164 rows/s`） | **`2.85x`**（交叉极差 `2.11x ~ 3.31x`） |
| 同上，Flink `parallelism=2` | `8.706 s`（`6` 次） | `16.667 s` `[16.623 .. 21.778]` / `7,680 rows/s` | `1.91x` |
| **同上，Flink `parallelism=4`** | `8.706 s`（`6` 次） | `12.835 s` `[12.403 .. 14.572]` / `9,972 rows/s` | **`1.47x`**（中位；两侧极差重叠，区间 `1.06x .. 1.94x`） |
| **4,995 行增量突发**（37 事务，间隔 `5 ms`） | `2,386 rows/s`，P50/P95 `838.6 / 1,435 ms` | `2,440 rows/s`，P50/P95 `709.5 / 1,414 ms` | **同量级**（生成端速率自身漂移 `2.00x`） |
| **19,980 行持续压力**（148 事务，无间隔） | `2,560 rows/s`，P50/**P95** `2,161.9` / **`3,906.7 ms`** | `2,452 rows/s`，P50/P95 `2,672.2 / 7,312.7 ms` | **同量级**（P50 Pekko 略优，生成端漂移 `2.09x`） |
| **常驻内存**（Pekko 4 Pod vs Flink 3 Pod） | `1,670 MiB` `[1,655 .. 1,687]` | **`1,024 MiB`** `[955 .. 1,137]` | `1.63x`（Pekko 更高，不利） |

> **本表为最新一轮（「取最新一轮」规则）。** 快照取 2026-12-10 的 Pekko `bench-96/97` 合并 `6` 次与 Flink `p10g` 各 `3` 次；
> 突发、持续压力、内存三项没有更新的一轮，因此仍是 2026-12-09 `bench-92/86` 的 **3 次重复**。
> 更早的 `bench-76/77` 轮（快照 `3.17x`、突发 `1.39x`、持续 `1.21x`、内存 `1.71x`）已被本表取代，只保留为轮次记录；
> **两轮不可相减**（Flink 快照 `25.23 → 24.788 s`，Pekko `7.97 → 8.706 s`）。

> 本表**取代**此前记录的 `bench-59` 那一轮（`8.33 s` / `15,361 rows/s` / `3.06x`；突发 `589 rows/s`）。那一轮 Flink 只跑了
> `parallelism=1`，Pekko 又是在账本修复之前，两边都不可对齐。本次两臂**从头重跑**，只有本表可引用；每 Pod 统一 `cpu 1 / memory 1Gi`。

> 0. **快照这一行是「冷启动建流」口径，不是纯扫表吞吐（2026-12-10 补充）。** 阶段打点（`SNAPSHOT_MARK` / `SNAPSHOT_TIMELINE`）显示：`bench-101` 上 `128,000` 行、6 次初始化，端到端 `8.0 ~ 16.0 s` 里 bootstrap 只占 `1.5 ~ 4.5 s`，`6 ~ 11 s` 在「任务受理 → 首个 bootstrap step」之间。Flink 侧对应的是作业提交与调度，所以这个比值可以用作**用户可见的首流时间**之比，**不能**用作扫表吞吐之比。

> **五点口径必须同时读**：
> 1. **匹配并行度的领先是 `1.47x`，不是 `1.16x`；而且两侧极差重叠。** Flink 侧 `parallelism = 1 / 2 / 4` 各 3 次（`p10g`，2026-12-10）：`24.788 s` `[24.672 .. 25.001]`、`16.667 s` `[16.623 .. 21.778]`、`12.835 s` `[12.403 .. 14.572]`；Pekko 自身 `6` 次快照中位 `8.706 s` `[7.493 .. 11.746]`。按中位算 `p4` 下领先 `1.47x`，但 Pekko 最慢样本（`11.746 s`）对 Flink `p4` 最快样本（`12.403 s`）只有 `1.06x`。`n = 3 ~ 6` 只支持"中位仍领先、下界接近持平"，既不支持"优势消失"，也不支持"优势不变"。旧 `1.16x` 来自 Pekko 约 `10.8 s` 的一轮，不可与今天相减；`4` 是此 footprint 下 Flink 的并行度上限（2 TM × 4 slot）。
> 2. **持续压力场景两臂同量级**——最新轮 P50 `2,161.9` vs `2,672.2 ms`（Pekko 略优），**P95 反而是 Pekko 更好**（`3,906.7` vs `7,312.7 ms`），吞吐 `2,560` vs `2,452 rows/s`。生成端速率在重复之间漂移 `2.09x`，因此**不能归因于引擎**。
> 3. **突发场景两臂也同量级**——吞吐 `2,386` vs `2,440 rows/s`、P50 `838.6` vs `709.5 ms`（Flink 中位略优），**P95 打平**（`1,435` vs `1,414 ms`）：Pekko 是每批稳定多花一点
>    （一次账本写入 + 一次 `L` 落盘），而不是偶发卡顿。
> 4. 内存组是**最小 Flink 部署**（1 JM + 2 TM，各 `1 GiB`）。此规模下 Pekko 的 4 Pod 反而更占内存；§3.1 的 `45% ~ 78%`
>    只对含 Paimon 的大规格 Flink 成立。
> 5. 账本保留期是否生效仍是绝对吐吞的前提（详见配套记录 §4f）：账本表 `pekko_sync_cdc_group_ledger` 的保留期曾被一个 `BEFORE DELETE` 触发器拦住，而应用把异常吞了，于是涨到 73 万行 / 1.35 GB。因为账本主键是随机摘要，表一旦超出实例可读缓存，每次插入就是一次随机页读（同表同 277 行：顺序键 `12 ms` vs 随机键 `205 ms`，`17x`）。同镜像同配置下，账本 48.8 万行时只有 `1,363 rows/s`，清空后 `2,789 ~ 3,429 rows/s`。因此本文**不**把任何单一数字当作上限，只声明「保留期必须生效」。

**与 §3.2b 受控消融的交叉验证**：受控套件里 `Full System` = `19,745 rows/s`、`- SubSpan` = `6,326 rows/s`、`- Statement Batching` = `2,139 rows/s`，都明显高于任何实机容器数字；而在账本修复前的 `bench-59` 实机口径下只有 `1,085 rows/s`——**低于受控套件中最差的逐行路径**。按 `B = 128` 反推等效提交往返：

$$\text{RTT}_{\text{eff}} = \frac{128}{1085} \approx 118\ \text{ms}$$

是旧标定值（`52 ms`）的 `2.27` 倍。后续的段级埋点把几乎全部耗时归因到每段一次的组账本写入（`ledgerClaim`），而真正写业务行只要 `1 ~ 2 ms`。随后落地了两项修复（账本乐观认领、证据改定长摘要），并做了两组反向对照：删掉账本 `committed_at` 索引并关闭裁剪后，该阶段 P50/P95 **逐位不变**（`117 / 321 ms`）；把容器 CPU 限额从 1 核提到 4 核消除了 CFS 限流但吞吐不变（`1,348` vs `1,316 rows/s`）。

同表同镜像的 A/B 最终把机理定下来：账本主键是**随机摘要**，表一旦超出实例可读缓存，每次插入就是一次随机页读（同表同 277 行：顺序键 `12 ms` vs 随机键 `205 ms`，`17x`）。而表之所以不只增不减，是因为 `ledger-retention-minutes = 60` 已配但被账本表上的 `BEFORE DELETE` 触发器拒绝，应用侧又用 `NonFatal => ()` 把失败吞了。保留期现在有界排空并带指标（`cdc_ledger_rows` / `cdc_ledger_trim_failed_total`），拒绝时会打一次 WARN。

实测同镜像同配置：账本 48.8 万行时 `1,363 rows/s`；清空后 `2,789 / 1,643 / 3,429`（中位 `2,789`，最好 `3,429`）。13 个提交阶段与账本状态均以常开 Prometheus 指标输出，不再依赖诊断开关。本文不宣称单表吞吐已达成受控基准量级。

完整的测量契约、原始数据出处与作废样本说明见 [`2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)。

### 3.2 可复现专项基准实验数据（冷目录、毒丸隔离与在线加表）

| 专项实验场景（对应测试源码） | 实验输入规模 | Pekko CDC 实测结果 | 全局单作业 DAG（Flink CDC 模式）对应表现 |
|---|---|---|---|
| **海量冷目录按需唤醒**<br/>（`PekkoVsFlinkNicheBenchmarkSpec:141-213`） | 注册 **`10,000`** 张目录表，仅激活 **`20`** 张热表（另有 `700,000` 行目录分页压测） | 1 万表建目录耗时百毫秒级；内存仅实例化 **`20`** 个 `TableActor`，**`9,980` 张冷表 = `0` Actor / `0` 堆内存**，冷表首次唤醒 P99 为毫秒级 | 已纳入作业监控的表在 Enumerator 与 Checkpoint 元数据（`tableSchemas` 等）中持续占驻内存 |
| **单表非兼容 DDL 毒丸隔离**<br/>（`PekkoVsFlinkNicheBenchmarkSpec:215-268`） | **`20`** 张健康表各持续提交 50 批 + **`1`** 张坏表在第 5 批遭遇 `BIGINT -> INT` 窄化 DDL | 坏表精准停在第 4 批（`badCounter = 4`）进入 `PAUSED`；**`20/20` 张健康表 `1,000/1,000` 批全部完成，重启 `0` 次，爆炸半径 `0%`** | 坏表异常触发连通 Region Failover，同作业全部 20 张健康表一起中断回滚并陷入重启循环 |
| **流同步下动态插入新表并行快照**<br/>（`PekkoCdcE2EComparisonSpec:52-125, 291-405`） | **`10`** 张活跃流表持续高频提交期间，动态加入第 **`11`** 张表跑 4 路并行快照（`16,000 ~ 20,000` 行） | 原有 10 张表 **0 中断**，提交延迟保持微秒级无明显抖动；4 路并行快照与串行快照的 **Merkle 完成根哈希 100% 字节级一致** | 若未预配通配符发现，需打 Savepoint 重启作业；若在同一 TM 内大并发拉取宽表 Split，易与增量流争抢堆内存 |
| **运行期在线加列（Online DDL）**<br/>（K8s 线上 `source_v4_ddl` 实测） | `STREAMING` 中执行 `ALTER TABLE ADD COLUMN remark VARCHAR(255)` 并紧跟写入 `2,001` 行新数据 | 自动按 `schemaId` 切批，目标表在线补齐 `remark` 列，新旧共 **`4,001` 行零丢失完整落库，全程 `0` 停机** | Flink CDC Pipeline 模式（配合支持 Schema Evolution 的特定 Sink 如 Doris/StarRocks/Paimon）同样支持；普通 DataStream JDBC Sink 需自行开发演进逻辑 |

> **本表与 §3.1b 实机口径的关系**：前三行是**受控 JVM 套件**（进程内、无真实 cgroup 限制、无 Kubernetes 调度），它们证明的是机制正确性而非部署容量。在实机两节点、每 Pod `cpu 1 / 1Gi` 的 footprint 上，并发上限只有 **`6` 张表**，因此：毒丸隔离以 `5` 张健康表复现（`5/5` 零重启，坏表在首个轮询窗口转 `PAUSED`）；`9,980 / 10,000` 冷表 `0 B` **仍未在实机复核**；动态加表到首行中位 **`4.98 s`**，且更关键的是**已运行的 5 张表停写 `0.0 s`**（而 Flink 的等价动作停写 `14.2 s`）；捕获 `SIGKILL` 端到端追平 **`33.9s`**（而非 `542ms`）。完整复现方法与三项未修缺陷见配套记录 [`2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md) §5c 与 `support/benchmark/live/chaos/`。

### 3.2b 受控单变量五组消融矩阵与共享日志 $L$ 多域扩展实测（[`CdcPaperAblationAndCeilingSpec.scala`](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/CdcPaperAblationAndCeilingSpec.scala)）

在落地 `SubSpanBatchPipeline`（$K=4, W=4$）、批量重写 / PostgreSQL `UNNEST` 与状态库事务外预压缩后，受控基准套件（`4,096` 行、`32` 批、`B = 128`、C2 JIT 预热）精确剥离了每一项机制的独立贡献：

> **本表已于 2026-12-09 用 3 次独立重复复核（Apple M3 / 8 核 / `load ≈ 6`）。** 表中数值全部落在 3 次区间内：`Full System` `20,671 [18,799 .. 22,273] rows/s`、`SubSpan` `2.84 [2.67 .. 3.27]x`、批写相对逐行 `9.42 [8.88 .. 10.21]x`、状态库写次数 `10 / 64` 每次全同、快照堆增量 `119 [118 .. 119] MiB`。**唯一不符的是 `planChunks`**：3 次为 `63.77 [39.20 .. 77.64] ms`，表下的 `34.95 ms` 低于区间下界，故正文只保留「与总行数无关」这一结构结论，不再引用具体毫秒数。原始日志见 `support/benchmark/paper/2026-12-09/`。
>
> 早前一次与并发构建抢 CPU 的运行得到 `7,751 rows/s` 与 `1.31x`，那是**离群值，不是可复现事实**；把它当作结论与忽略极差同样不诚实。

| 消融配置变体（每次仅翻转单一机制） | 单表吞吐（`rows/s`） | 批次提交延迟 `P50 / P95 / P99` | 状态库 $J+L$ 写次数 | 定量归因结论 |
| :--- | :---: | :---: | :---: | :--- |
| **Full System（`Artery + K_c=8 + SubSpan K=4, W=4 + Batch/UNNEST`）** | **`19,745 rows/s`** | **`5.76 / 12.08 / 16.36 ms`** | **`10`** | $K \times W$ 跨批子通道重叠彻底填平单飞网络空泡 |
| **`- SubSpan`（退化为 $K=1, W=1$ 单飞串行）** | `6,326 rows/s`（`-68.0%`） | `16.58 / 26.35 / 96.08 ms` | `10` | `SubSpan K=4` 带来 **`3.12x` 单表吞吐跃升** |
| **`- Artery Direct Push`（退化为共享日志 $L$ 轮询）** | `21,153 rows/s` | `5.51 / 7.37 / 7.95 ms` | `10`（另增 `32` 次读 $L$） | Artery 消除空闲轮询唤醒延迟与状态库读负载 |
| **`- Coalesced Journal J`（退化为 `K_c=1` 逐批刷盘）** | `22,474 rows/s` | `5.26 / 6.36 / 11.18 ms` | **`64`（`6.40x` 写放大）** | 合并水位削减 **`84.4%`** 状态库进度写 IOPS |
| **`- Statement Batching`（退化为逐行未批化写）** | **`2,139 rows/s`（`-89.2%`）** | `59.61 / 65.75 / 66.65 ms` | `10` | 批量重写/`UNNEST` + 子通道较朴素逐行路径提速 **`9.23x`** |

同时，在并发捕获域扩展测试中（`64` 组/批、`~420 B` `Z1` 压缩帧 + 事务外预压缩 + `recentFrameDigests` 缓存），共享日志 $L$ 从单域 `6,279 groups/s`（`2.52 MiB/s`）线性/超线性扩展至 `16` 并发域 **`66,114 groups/s`（`26.48 MiB/s`，`10.53x` 加速比，`P99 = 29.53 ms`）**；`100,000` 行并行快照 `planChunks` 规划仅需 **`34.95 ms`**，4 路并行扫描吞吐达 **`1,013,666 rows/s`**，JVM 峰值堆增量严格收敛于 `+118.0 MiB`。

#### 3.2c 这套对比到底覆盖了什么

本文全篇一共主张十条，其中只有四条有同口径的 Flink 对照。把另外六条单独列出来，不是谦虚，而是避免那四条被读成十条。

| 主张 | Pekko 侧证据 | Flink 同口径对照 | 强度 |
| :--- | :--- | :--- | :--- |
| 全量快照吞吐 | §3.1b，`12.8` 万行，`parallelism = 1 / 2 / 4` | **有**（同节点 / 同 cgroup / 同 MySQL） | 中（单次采样） |
| 增量突发吞吐与延迟 | §3.1b，`4,995` 行 | **有** | 中 |
| 持续压力 | §3.1b，`19,980` 行 | **有** | 中（同量级：P50 `2,162` vs `2,672 ms`，吞吐 `2,560` vs `2,452 rows/s`） |
| 常驻内存 | §3.1b，4 Pod vs `1 JM + 2 TM` | **有** | 中（且对 Pekko 不利：`1,670` vs `1,024 MiB`，`1.63x`） |
| 多表规模（**`4` 表已测**；`200 ~ 1,000` 未测） | 4 表 × 2 万行中位 `10,546 ms` | **已测**：同作业 4 条 pipeline，中位 `16,256 ms` | 中（仅 `N=4`） |
| 毒丸 DDL 隔离 | `5/5` 健康表零影响 | **已测**：健康表 `90 s` 内 `211 → 276` 行无平台期，作业持续翻转 | 中，且推翻了旧结论 |
| 捕获 `SIGKILL` 接管 | 用户可见 `5,308 ms`、零丢失 | **已测**：中位 `3,997 ms`、零丢失 | 中（Flink 略快） |
| 动态加表到首行 | 首行中位 `4.98 s`，且**已运行 5 张表停写 `0.0 s`**（`n=3`） | **已测**：取消 + 重提 6 条 pipeline，首行中位 `16.85 s`，同一动作下已运行表**停写 `14.2 s`** `[12.1 .. 14.2]`（`n=3`） | 中（定性成立） |
| `10,000` 冷表 `0 B` | 堆占用：受控套件（`9,980/10,000` 钝化、冷→热 `P99 = 264.61 ms`）；**实机控制面**：`10,000` 源表 + `10,000` 镜像真建出来了，一次批量注册 `10,000/10,000`、`250.9 s`，目录 `10,000` 行时列表 API `4.2 ms` | **无**（Flink 侧未做万表注册） | 堆占用仍只有受控证据；控制面已实机 |
| 单源 1 条 Binlog 连接 | 架构事实，可静态核验 | 每作业 `1` 条，随作业数倍增 | 架构差异，非基准 |
| 单表多流水线并发（`sub-span-parallelism` / `apply-parallelism`） | 修正后三臂（`live:` 回读确认生效）`n=2/3/3`：`723/1151`、`567/1154/1197`、`1194/1251/1542`；**臂内极差 `2.11x` > 臂间中位差 `1.08x`**；`1` 次因目标实例重启被硬拒绝 | **无**（未做同口径对照） | **阴性（量化）**：噪声比信号大一个量级 | 要测出收益需先降噪（目标为共用 `1 GiB` 实例，扫描期间重启过）；结论只能说「本部署测不出」，不能说「机制无效」 |

**本轮新增两条必须写进对照表的限定。**

其一，**两个旋钮其实是互斥的**：`CdcTableSessionFactory` 里
`if (subSpanK > 1 \|\| hasSecUk) baseCfg.copy(applyParallelism = 1)`。
**但「把它打开会不会变快」本轮依然没能回答**，而且这次给出的是**量化的否定**：

修正后的三臂（臂配置已 `live:` 回读确认生效），有效样本 `n=2/3/3`：

| 臂 | 样本（rows/s） | 臂内极差 |
| :--- | :--- | ---: |
| `k1a1` | `723 / 1151` | `1.59x` |
| `k4a1` | `567 / 1154 / 1197` | **`2.11x`** |
| `k1a4` | `1194 / 1251 / 1542` | `1.29x` |

**臂内噪声 `2.11x`，臂间中位差 `1.08x`。**噪声比信号大一个量级，因此：

> 「`applyParallelism = 4` 无效」**不能**由本实验证明。
> 能证明的只有「本部署的测量噪声（`2.1x`）大于该机制的可能收益」。

这两句话是**完全不同**的陈述，而第一句是我上一版错写的那句。

另有一次 `k1a1` rep 被**硬拒绝**而非纳入中位数：它报 `state writes -3500064`。累计计数器不可能在一次
rep 内回退——目标实例在那一分钟重启了（扫描后 `Uptime = 567 s`）。探针已改为拒绝这类样本。

这也是一个环境事实：目标是共用 `1 GiB` 实例（同时载组账本与状态库），6,000 行突发足以让它重启。
**在这个 footprint 上，任何单次数字都继承这个风险。**

其二，**“账本恰 `1.000` 行/行”这个结构量表述已撑回。**`p2_ktput.py` 与 `p2_write_breakdown.py`
取的都是 `COUNT(*)` 的**净增量**，而账本保留策略在持续成批删除旧行
（决定性证据：`MIN(committed_at)` 距 `NOW()` 恰好 `60` 分钟，与 `ledger-retention-minutes = 60` 吻合；
表未分区，无 `DROP PARTITION` 旁路）。净增量 = 插入 − 删除，`8` 次运行中有 `2` 次读到
`0.9167` / `0.5667`，本轮的归因探针甚至读到 `0`——而 `business_mirror=1.000` 与
`shared_log_capture=1.003` 同时成立，说明账本确实写了。
“业务行生效但无存证”这一严重懷疑**不成立**；“账本行数可作结构量”**也不成立**。
“`K` 通道不是靠重复写换吞吐”改由实例级 `Innodb_rows_inserted`（单调计数器）支撑。
详见 [`2026-12-10-defect-ledger-count-method.md`](../research/2026-12-10-defect-ledger-count-method.md)
与 [`2026-12-10-p2-write-attribution.md`](../research/2026-12-10-p2-write-attribution.md)。

最后三行已于 2026-12-09 补齐，其中两行**推翻了本文原先的说法**。**Flink 的数据流并不连坐**：在 `failover-strategy: region` 下，六条 pipeline 的同一个作业里给一张表下毒，其余五张仍持续写入 90 秒。Flink 输掉的是**作业级健康度**——它在 `RUNNING` 与 `RESTARTING` 之间反复翻转，坏 pipeline 无限重试。**Flink 接管也不慢**：强杀承载 pipeline 的 TaskManager，中位 `3,997 ms`，Pekko 是 `5,308 ms`；别处引用的 `8 ~ 35 s` 是 savepoint 重启，不是同一件事。多表的领先幅度是 `1.54x`，不是"数倍"。真正仍缺的是规模：`N = 4` 是这台 footprint 的上限，`200` 表需要 13 个 TaskManager。
2026-12-10 又补上了「动态加表」这一行，结论是**定性**的：在两臂各自的等价动作下（Pekko 原地注册一个只匹配新表的正则；Flink 取消作业并重提 6 条 pipeline），Pekko 加表期间已运行的 5 张表**停写 `0.0 s`**（采样分辨率 `2 s` 下无任何静默窗口，`n=3`，另有 `n=3` 一致），Flink 则必然打断它们 `12 ~ 14 s`（`n=3`）。这不是实现缺陷，而是「pipeline 集合在提交时固定」的直接后果。**首行 `3.4x` 这个倍数不要引用**：它包含 Flink 取消 + 重提整个作业的成本，不是调度性能之比。

## 3.3 为什么实测数字呈现出这样的差异？（逐项底层成因解释）

光看表格数字容易产生误判，我们把上面四组最关键的数据拆到内核指令与 I/O 路径上解释清楚：

#### 解释一：为何在同 footprint 下 Pekko 的单表增量不占优（最新轮两臂同量级，早期一轮 Flink 领先 `1.21x ~ 1.39x`）？
> 该比值只在 `bench-76/77` 单次轮成立；`bench-92/86` 的 3 次重复显示两臂**同量级**（`2,386` vs `2,440 rows/s`，且生成端速率自身漂移 `2.0x`）。本节解释的是「同 footprint 下 Pekko 为何不占优」这一**方向**，而非该具体倍数。
直接原因在于**捕获端那一次不可省略的关系型数据库持久落盘**；但实机实测（持续压力 Flink `2,452` vs Pekko `2,560`；突发 `2,440` vs `2,386 rows/s`）仍明显低于受控套件（`19,745` vs `6,326`），说明实机路径上还有受控矩阵未覆盖的串行点。
- 在 Flink CDC 中，`MySqlBinlogSplitReader` 解析出的变更记录直接在 JVM 堆内封装后写入 Netty NetworkBuffer 发往下游 TaskManager，中间**零外部数据库写 I/O**，瓶颈只取决于源库 Binlog 网络带宽与目标库写入速度。
- 在 Pekko CDC 中，为了换取“任意慢表暂停三天或崩溃重连都绝不反压源端 Binlog、绝不拖累同实例其他 499 张表”，`SharedMySQLCapture` 每收到一批增量都**必须先执行一次状态库 `INSERT INTO pekko_capture_log` 事务提交**。即便我们在消费侧用 Artery 内存直推消除了 `94.59%` 的读库开销，又在状态侧用尾感知合并消除了 `81.1%` 的 `event_journal` 写开销，**捕获侧写 `L` 表的磁盘 fsync 延迟仍然决定了单源增量吞吐的物理上限**。本轮同口径下两边的吐吞差只有 `1.21x`（持续压力）与 `1.39x`（突发），P50 已基本打平（`1,787` vs `1,769 ms`），所以这笔持久化代价在实机上已经被账本修复后的批量路径吸收得差不多了；它不再表现为 `3.4x` 落后。账本修复前（`bench-59` 那一轮）按 `B = 128` 反推的等效提交往返是 `118 ms`，约为旧标定 `52 ms` 的 `2.27` 倍，那一轮因此落到 `1,085 rows/s`（配套记录 §4f）——这也是为什么**保留期必须生效**是一个吞吐前提而不是运维偏好。可以确定的是：把状态库换成 NVMe 高配实例或分区日志存储，该上限会随 IOPS 抬升，但永远多一次持久化中转。

#### 解释二：为什么一到 12.8 万行全量快照，Pekko CDC 能在 `7.97s` 内建流，且首行之后只用 `0.92s` 收尾？
因为在默认并行快照路径（`fast-snapshot = true`）下，**全量数据根本不经过捕获日志 `L` 中转**！
- `SnapshotChunkWorker` 直接在多个 Worker Pod 上开启只读流式 `ResultSet`（每 `1,000` 行一页），配合 MySQL JDBC `rewriteBatchedStatements=true` 直接并发批量 `Upsert` 进目标表：既没有 Flink `MySqlSnapshotSplitReader` 在堆内攒满 `8096` 行 HashMap 再开临时 Binlog 连接做内存比对的开销，也不用在全部切片跑完后苦等下一个全局 Checkpoint 周期（比如 10s 或 30s）才触发 `notifyCheckpointComplete` 切入增量——切片一落盘立刻打下 `F` 围栏回放 `(B, F]`，所以 12.8 万行从零到进入 `STREAMING` 端到端在本 footprint 上是 `7.97s`（首行 `7.05s`，首行后 `0.92s` 收尾）；早期多 Worker 观测到的 `4.16s` 在本口径下不可复现。

#### 解释三：为什么在含 Paimon 的大规格部署下内存相差 `1.20 GiB` vs `2.19 ~ 5.42 GiB`，而最小 Flink 反而更低？
这是运行时底座结构的直接映射，**结论强烈依赖对照规模**：
- Flink 集群由独立的 JobManager 与 TaskManager 组成，除了 JVM Metaspace 和算子堆空间外，还需预留 Network Buffer Pool 以及 RocksDB StateBackend 的堆外 BlockCache / WriteBuffer（接入 Paimon 写算子后还要加上列存 Writer 缓冲，因此实测涨到 `5.4 GiB`）；且作业内监控的所有表 Schema 都常驻内存。
- Pekko CDC 没有双层分布式计算框架底座，也不引入嵌入式 RocksDB：双副本 Capture 只维护有界 `16 MiB` 的 `Pending` 回调窗口（实测单 Pod 稳定在 `252 ~ 351 MiB`）；Worker 侧每个活跃 `TableActor` 只是几百字节的状态机引用，冷表 0 驻留、空闲 30 分钟自动 `Passivate` 清退，因此高可用全开四节点总和仅占 `~1.20 GiB`。
- 但若把 Flink 压到最小可用形态（1 JM + 2 TM，各 `1 GiB` 上限、无 Paimon），实测三 Pod 合计仅 `905 ~ 962 MiB`，反而低于 Pekko 的四个 Pod（`1,220 ~ 1,407 MiB`）——因为 Pekko 是 4 个 JVM，而最小 Flink 只有 3 个。**内存优势的本质是"更少的 JVM 进程数 × 无 RocksDB"，不是"Actor 比算子更省内存"**；只有在表数极大、Flink 必须加 TM 或引入 RocksDB 时，这个优势才转为 Pekko 的。

#### 解释四：为什么捕获故障接管实测要 `33.9s`，而冷启动能从早期的 `60.5s` 降到 `1.75 ~ 2.41s`？
- **接管四个口径：`514ms`（选举）、`2,523ms`（domain 就绪）、`5,308ms`（用户可见）、`33.9s`（强杀端到端）**：现在**每个** capture Pod 都跑本地 domain actor，用租约行 + 前任会话的 `GET_LOCK` 每 200ms 轮询，因此选举不再等 gossip：删除持有租约的 Pod 后，新 owner 拿租约中位 `514ms`（优雅）/ `245-466ms`（`SIGKILL`）。但“接管”并不等于“可用”：继任者自身的 `startDomain` 还要 `~2.0s`（`acquire 29-72ms` + `store init 50-80ms` + `startup GC 200-311ms` + **Debezium 启动 `1,528-2,087ms`**），再加首批追平，才是用户可见的 `5,308ms`。因此本文明确：**选举是亚秒，数据路径不是**；再往下要开第二条 binlog 连接，本设计不做。另需注意：MySQL 对静默死去的客户端会保留其 `GET_LOCK`（实测 Pod 已消失 51 秒后锁仍被连接 `48531` 持有），所以租约 TTL（2s / 心跳 500ms）才是权威，锁只作为快速旁路。
- **冷启动 `60.5s → 1.75s`**：得益于第三篇讲的 `pekko_capture_ack_checkpoints_v1` 锚点折叠——消除了早先回溯 18.9 万条历史 `ACK` 祖先链的 $O(\text{历史长度})$ 读放大，启动校验变成了 $O(1)$ 常数跳数。

---

## 4 自建内核的代价清算与三个正交选型维度

### 4.1 拆掉全局 Barrier 后我们实打实背上的包袱

把优势讲透的同时，也必须把代价摆在明处——拆掉 Flink 的全局 Checkpoint Barrier，意味着以下三件事必须由团队自己买单：

1. **极高的应用层协议研发与回归门槛**：在 Flink 里一行 `enableCheckpointing` 就能交给引擎操心的恢复一致性，在 Pekko CDC 里变成了横跨 `Pending` 前缀屏障、跨回调主键 `[d][c]` 配对、`prevSubscriptionSeq` 因果校验、目标端 `group_ledger`、`FOR SHARE` 能力核验、检查点锚点折叠、三层在线 Purge 乃至第一篇 §4.3 复盘的同 `persistenceId` Actor 交接生命周期管理。少闭合任何一个窗口（我们历史实验档案里记录过十几个真实踩坑反例），都会在崩溃切点下酿成丢行或死锁。
2. **不提供跨表事务原子可见性**：源库同一事务同时修改 `orders` 和 `order_items` 时，两张表由两个独立的 `TableActor` 异步落库，目标端只保证**单表强因果一致 + 跨表最终一致**，不提供跨表瞬时原子读视图。
3. **无内置多流关系代数 SQL 计算**：不支持在落库前直接写 SQL 做五表双流 Join 或滑动窗口聚合（单表入湖需求现已由独立可选模块 [`pekko-cdc-sink-iceberg`](../../../iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg/IcebergParquetApplyEngine.scala) 覆盖，支持直写 `PAR1` Parquet Data / Equality-Delete 文件与 Iceberg v2 原子快照提交）。

### 4.2 三个正交设计维度与工程选型判据

最后，把整场对照还原成三个彼此正交的内核设计维度，架构选型就不再是一道非黑即白的站队题：

```text
维度一：源端捕获与下游消费如何解耦？
  ├── [A1] 内存队列反压直连 (Flink CDC)           ──► 零中转写库放大、单表上限万行/秒级；慢算子/毒丸直接反压或打崩全局
  └── [A2] 持久日志 L 落盘 + 旁路快推 (Pekko CDC) ──► 多一次顺序写库；换来源端位点推进与任意慢表/停机表彻底解耦

维度二：全量切片与增量日志在哪里合并？
  ├── [B1] Source 堆内缓冲折叠 (Flink CDC)        ──► 下游直接拿到干净流（可接非幂等算子）；大宽表切片吃 TM 堆内存
  └── [B2] 流式直写目标 + (B,F] 全镜像覆盖 (Pekko) ──► 堆内存恒定极小（1000行/页）、`7.97s` 建流（首行 `7.05s`，首行后 `0.92s` 收尾）；依赖目标主键幂等写

维度三：一致性恢复与调度的最小粒度是什么？
  ├── [C1] 作业级全局 Barrier (Flink CDC)         ──► 框架统一兜底 2PC 与算子状态；同作业内多表共享重启爆炸半径
  └── [C2] 表级实体 TableActor + T/J/D 账本 (Pekko) ──► 单表秒级启停、0% 故障连坐、冷表 0 内存；需自建恢复与 Purge 协议
```

- **什么时候毫不犹豫选 Flink CDC 3.x（`A1 + B1 + C1`）**：同步链路中间需要做多流 Join、窗口聚合等有状态流计算，目标端是 Paimon / Iceberg / Doris / StarRocks 等湖仓底座，或者单表增量长期处于每秒数万行的高频写入状态。
- **什么时候选本文的 Pekko CDC（`A2 + B2 + C2`）**：构建常驻型多租户关系库表级复制平台——源实例下挂着上万至十万张目录表但活跃热表稀疏，业务每天高频按单表动态启停或重刷，绝对不能容忍某一张表的脏数据或非兼容 DDL 连累同实例其他健康表，且希望整个高可用集群稳稳跑在 `1~2 GiB` 的精简内存预算之内。

---

## 全系列结语

回看这五篇内核剖析，整套系统的每一张表、每一个字段和每一段状态机，其实都是围绕最初那条架构边界一步步推导出来的：

1. 为了在海量目录表常驻场景下同时守住“**单源单条 Binlog 连接**”与“**单表级故障和生命周期完全隔离**”，我们拆掉了全局同步算子图，垫入持久捕获日志 `L`，用双副本 `LocalCaptureDomains` + `Pending` 前缀屏障守住捕获端，用分片 `TableActor` + 七角色隔离连接池守住执行端（[第一篇](01-why-pekko-for-resident-cdc.md)）；
2. 拆开同步调用栈后，为了让一条行变更在无跨库 XA 的前提下既跑出突发 `P50 971 ms` 的旁路直推延迟又不丢不重，我们定义了含跨回调主键配对的事件组身份 $I_g$、带 `prevSubscriptionSeq` 因果校验的双路队列，以及目标端同事务 `FOR UPDATE + group_ledger` 落库与尾感知写合并（[第二篇](02-source-and-recovery-contract.md)）；
3. 当状态散落在 `T / J / D` 三个独立存储域时，为了在崩溃与 `CommitUnknown` 窗口下不靠猜测恢复、同时让磁盘占用收敛回 `0.6 MiB` 常数水位，我们补齐了 `FOR SHARE` 唯一最新行反查、检查点锚点链折叠与三层有界在线 Purge（[第三篇](03-real-mysql-journal-failure.md)）；
4. 为了在源表持续写入与 `ALTER TABLE` 并发下无锁切入这套流协议，我们用预闭合起点 `B`、短事务行构造器分页与 `(B, F]` 全镜像右覆盖跑出 `14,703 rows/s` 的跨节点快照（最新一轮 `n=6`，`8.706 s` / 12.8 万行；早期多 Worker 观测的 `35,585 rows/s` 不可复现），并用流内多版本 `schemaId` 切批实现零停机在线演进（[第四篇](04-batch-to-stream-low-high.md)）；
5. 最后与 Flink CDC 3.6 的全局 Barrier 模型把设计说明与实测数据摊开对账（[第五篇](05-pekko-vs-flink-cdc.md)），看清每一份收益背后支付了怎样的物理与协议成本。

把假设写清，把反例留住，把每一笔取舍的账算明白——这就是本系列想交付的全部内核设计思考。

---

## 六、在真实集群一键复现 500 表偏斜压测与 K8s 混沌验收

仓库内置了零第三方依赖的 **500 表二八偏斜 OLTP 压测对账器**（[`support/benchmark/pareto-500-tables.py`](../../../support/benchmark/pareto-500-tables.py)）与 **Kubernetes 五大混沌故障注入套件**（[`support/chaos/k8s-chaos-verify.sh`](../../../support/chaos/k8s-chaos-verify.sh)），可直接在 `2 × 1Gi Capture + 2 × 1Gi Worker` 集群上复现本文结论并导出实测 Markdown 报告：

```bash
# 1. 自动创建 500 对源/目标表 -> 单次 batch 请求全量接入 -> 运行二八偏斜写入 -> 全表 CRC32 行级对账
python3 support/benchmark/pareto-500-tables.py --tables 500 provision --seed-rows 200
python3 support/benchmark/pareto-500-tables.py --tables 500 onboard --wait-streaming
python3 support/benchmark/pareto-500-tables.py --tables 500 workload --duration-sec 180 \
  --report-out target/benchmark-500-report.md
python3 support/benchmark/pareto-500-tables.py --tables 500 verify

# 2. 执行 K8s 5 大混沌演练（Capture 强杀切换、Worker 扩缩容漂移、DROP COLUMN 毒丸隔离、在线加列、暂停积压追平）
./support/chaos/k8s-chaos-verify.sh
```
