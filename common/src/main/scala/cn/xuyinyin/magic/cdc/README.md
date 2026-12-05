# Pekko CDC 源码导读 (`cn.xuyinyin.magic.cdc`)

`cn.xuyinyin.magic.cdc` 是面向**多表常驻运行（Multi-Table Resident CDC）**场景设计的分布式 MySQL CDC 引擎。它不把表级实时同步建模为重型批流计算引擎上的“永不结束的算子拓扑”，而是基于 **Apache Pekko Cluster Sharding + EventSourcedBehavior + Pekko Streams**，在同一源库上共享单条 Binlog 连接，并以微秒级空闲休眠开销承载成百上千张表的独立生命周期、动态加减表、跨节点并行全量切片与精确一次（Effectively-Once）增量回放。

完整的内核设计与公理推演请参阅配套五篇系列文章：[`support/docs/articles/cdc-design/`](../../../../../../../../support/docs/articles/cdc-design/README.md)。

---

## 1. 四个状态域（`D / L / J / T`）

阅读本模块源码时，所有持久化状态与恢复协议均严格围绕以下四个独立状态域展开：

| 符号 | 名称 | 物理载体 | 核心职责 |
| :--- | :--- | :--- | :--- |
| **`D`** | Debezium Offset | State DB (`pekko_cdc_offsets_v1`) | 记录源库 Binlog 已达到安全前缀屏障的重启位点；**绝不等于目标库已提交位点** |
| **`L`** | Shared Capture Log | State DB (`pekko_cdc_capture_groups_v1` / `ack_log_v1`) | 单源共享捕获日志、订阅代数（`B_PENDING -> CAPTURE_READY`）与可验证 ACK 哈希链 |
| **`J`** | Table Event Journal | State DB (`event_journal` via Pekko Persistence) | 每张表独立的事件溯源状态机（`BootstrapJournal`），持久化全量窗口 `[LOW, HIGH]` 与增量游标 |
| **`T`** | Target Table & Ledger | Target MySQL (业务目标表 + `pekko_sync_cdc_group_ledger`) | 在同一个本地 JDBC 事务中原子提交目标表幂等 DML 与批次去重账本 |

核心安全不变式：**目标提交与账本落盘先行（`T`），再推进单表事件日志（`J`），随后向捕获域确认消费游标（`L`），最后仅当所有活跃订阅均越过前缀屏障时才释放源库恢复位点（`D`）。**

---

## 2. 包分层与单向依赖拓扑

模块划分为 7 个职责正交的子包，严格保持自底向上的单向无环依赖：

```mermaid
flowchart BT
  model["model<br/>纯领域代数、事务组协议、JSON 契约与指标"]
  jdbc["jdbc<br/>Epoch 栅栏事务模板与 JDBC URL 归一化"]
  capture["capture<br/>单源共享 Binlog 捕获、前缀屏障、ACK 链与三层 GC"]
  sink["sink<br/>目标库元数据探查、行值绑定、幂等 DML 与去重账本"]
  bootstrap["bootstrap<br/>无锁快照窗口 [LOW, HIGH]、并行 Chunk 规划与回放证明"]
  stream["stream<br/>Cluster Sharding 表级 Actor、分布式 Chunk Worker 与流图"]
  platform["platform<br/>HTTP 管控面、任务状态存储、连接池与运行时内核"]

  jdbc --> model
  capture --> model
  capture --> jdbc
  sink --> model
  sink --> jdbc
  bootstrap --> model
  bootstrap --> jdbc
  bootstrap --> capture
  bootstrap --> sink
  stream --> model
  stream --> capture
  stream --> sink
  stream --> bootstrap
  stream --> platform
  platform --> model
  platform --> capture
  platform --> sink
  platform --> bootstrap
```

---

## 3. 核心入口与关键源码索引

### 3.1 进程入口（Kubernetes Deployment Entrypoints）

| 角色 | 主类入口 | 说明 |
| :--- | :--- | :--- |
| **Capture Runtime** | [`capture/CdcCaptureRuntimeMain.scala`](capture/CdcCaptureRuntimeMain.scala) | 独立捕获节点入口，承载 `CaptureDomainSharding` 与单源共享 Debezium 引擎 |
| **Worker Runtime** | [`stream/CdcRuntimeMain.scala`](stream/CdcRuntimeMain.scala) / [`stream/CdcRuntime.scala`](stream/CdcRuntime.scala) | 工作节点入口，启动 Pekko Cluster、`TableCdcSharding`、分布式 `SnapshotChunkWorker` 与 HTTP 管控 API |

### 3.2 按子包划分的核心类导览

- **`model/`（领域代数与协议）**
  - [`MySQLCdcGroup.scala`](model/MySQLCdcGroup.scala)：将跨记录的 MySQL 事务事件封装为不可拆分的原子事务组（Transaction Group）。
  - [`CdcCapturedBatch.scala`](model/CdcCapturedBatch.scala)：捕获域向流执行域推送（Direct Push）或拉取（Catch-up Pull）的批次模型及 Zstd 压缩载荷。
  - [`CdcMetrics.scala`](model/CdcMetrics.scala)：零外部重依赖的运行时吞吐、延迟、内存预算与 GC 观测计数器。
- **`jdbc/`（栅栏化存储底座）**
  - [`FencedJdbc.scala`](jdbc/FencedJdbc.scala)：带租约代际（Owner Epoch）前置/提交前双重校验的 JDBC 事务执行器，阻断旧节点脑裂写入。
- **`capture/`（共享捕获域与日志裁剪）**
  - [`SharedMySQLCapture.scala`](capture/SharedMySQLCapture.scala)：单源共享捕获核心，串联源库准入校验、排他锁、有序回调屏障与动态加减表命令。
  - [`MySQLCdcGroupAssembler.scala`](capture/MySQLCdcGroupAssembler.scala)：在回调线程按字节预算拼装完整事务组，严格配对 `CommittableOffset` 释放前缀屏障。
  - [`MySQLCaptureStore.scala`](capture/MySQLCaptureStore.scala) / [`CaptureSubscriptionStore.scala`](capture/CaptureSubscriptionStore.scala) / [`CaptureAckChainStore.scala`](capture/CaptureAckChainStore.scala)：共享日志存储、订阅状态跃迁与 SHA-256 ACK 链校验。
  - [`CdcCaptureRuntime.scala`](capture/CdcCaptureRuntime.scala)：捕获域生命周期管家，负责租约续期、空闲源唤醒脉冲、单表积压配额熔断与三层后台 GC。
- **`bootstrap/`（无锁全量快照与增量对齐）**
  - [`BootstrapRunner.scala`](bootstrap/BootstrapRunner.scala) / [`BootstrapSnapshotStrategy.scala`](bootstrap/BootstrapSnapshotStrategy.scala)：编排 `L` 边界注册、`LOW` 水位采样、主键区间分片读取、`HIGH` 水位封口与 `[B, F]` 有限区间回放。
  - [`BootstrapJournal.scala`](bootstrap/BootstrapJournal.scala)：基于 Pekko Typed `EventSourcedBehavior` 的单表恢复状态机。
  - [`BootstrapAuditor.scala`](bootstrap/BootstrapAuditor.scala)：在进入常驻增量态前校验快照链闭环与回放覆盖率证明。
- **`sink/`（目标库幂等落盘）**
  - [`MySQLCdcApplyEngine.scala`](sink/MySQLCdcApplyEngine.scala)：按连续同构 SQL 合并 JDBC Batch，在同一本地事务内写入目标表与 [`GroupLedgerStore.scala`](sink/GroupLedgerStore.scala) 账本。
  - [`TargetTableMetadata.scala`](sink/TargetTableMetadata.scala) / [`MySQLRowValueBinder.scala`](sink/MySQLRowValueBinder.scala)：目标表主键/列类型探查与精确 JDBC 类型绑定。
- **`stream/`（分布式实体调度与流图执行）**
  - [`TableActor.scala`](stream/TableActor.scala) / [`TablePhase.scala`](stream/TablePhase.scala)：单表常驻分片实体，管理 `Bootstrapping -> Streaming -> Idle Passivate` 全生命周期。
  - [`TableCdcGraph.scala`](stream/TableCdcGraph.scala)：单表 `mapAsync(1)` 顺序流图，在保证同主键因果序的同时支持突发流量下的 `J/L` 刷盘合并（ACK Coalescing）。
  - [`SnapshotChunkWorker.scala`](stream/SnapshotChunkWorker.scala)：基于 Pekko `Receptionist` 自动发现的跨 Pod 无状态全量快照切片执行器。
  - [`ShardedCdcWorkerService.scala`](stream/ShardedCdcWorkerService.scala)：连接 HTTP 管控面、分片表实体、自适应退避重试与 Singleton 巡检调谐器的总装服务。

---

## 4. 推荐阅读路径（与内核系列文章一一对应）

如果你想在最短时间内吃透整套架构与代码细节，推荐按以下 5 步顺序边读文章边看源码：

1. **常驻多表模型与分片实体调度**（对应 [第 01 篇](../../../../../../../../support/docs/articles/cdc-design/01-why-pekko-for-resident-cdc.md)）
   `TablePhase.scala` $\rightarrow$ `TableActor.scala` $\rightarrow$ `TableCdcGraph.scala` $\rightarrow$ `ShardedCdcWorkerService.scala`
2. **单源共享捕获、前缀屏障与动态加表**（对应 [第 02 篇](../../../../../../../../support/docs/articles/cdc-design/02-source-and-recovery-contract.md)）
   `MySQLCdcGroupAssembler.scala` $\rightarrow$ `SharedMySQLCapture.scala` $\rightarrow$ `CaptureSubscriptionStore.scala` $\rightarrow$ `CdcCaptureRuntime.scala`
3. **四状态域解耦、真实 MySQL 故障矩阵与幂等账本**（对应 [第 03 篇](../../../../../../../../support/docs/articles/cdc-design/03-real-mysql-journal-failure.md)）
   `MySQLCdcApplyEngine.scala` $\rightarrow$ `GroupLedgerStore.scala` $\rightarrow$ `BootstrapJournal.scala` $\rightarrow$ `CaptureAckChainStore.scala`
4. **无表锁快照窗口、跨节点并行 Chunk 读取与流批衔接**（对应 [第 04 篇](../../../../../../../../support/docs/articles/cdc-design/04-batch-to-stream-low-high.md)）
   `BootstrapSnapshotStrategy.scala` $\rightarrow$ `BootstrapRunner.scala` $\rightarrow$ `ParallelChunkSnapshotExecutor.scala` $\rightarrow$ `SnapshotChunkWorker.scala`
5. **与 Flink CDC 的架构边界与实测对比**（对应 [第 05 篇](../../../../../../../../support/docs/articles/cdc-design/05-pekko-vs-flink-cdc.md)）
   [`PekkoVsFlinkNicheBenchmarkSpec.scala`](../../../../../../test/scala/cn/xuyinyin/magic/cdc/platform/PekkoVsFlinkNicheBenchmarkSpec.scala) $\rightarrow$ [`PekkoCdcE2EComparisonSpec.scala`](../../../../../../test/scala/cn/xuyinyin/magic/cdc/platform/PekkoCdcE2EComparisonSpec.scala)

---

## 5. 代码排版规范与本地验证

本模块遵循 `.scalafmt.conf`（`maxColumn = 120`）统一排版，且要求主/测代码 `0 warnings, 0 errors` 编译通过：

```bash
# 1. 代码格式化检查
cs launch org.scalameta:scalafmt-cli_2.13:3.5.9 -- --check --config .scalafmt.conf \
  common/src/main/scala/cn/xuyinyin/magic/cdc \
  common/src/test/scala/cn/xuyinyin/magic/cdc

# 2. 编译主代码与测试代码
sbt -batch "Test / compile"

# 3. 运行全部 CDC 单元与集成测试套件
sbt -batch "pekko-server / testOnly cn.xuyinyin.magic.cdc.*"
```
