# 架构与源码导读

本文档说明 Pekko CDC 的三模块物理拆分、子包源码映射、四个持久化状态域（`D / L / J / T`）的库表职责，以及运行时管控 API 与观测指标。

---

## 1. 三模块编译期隔离边界

工程在 [`build.sbt`](../../build.sbt) 中将捕获角色与执行角色物理拆开，借助编译器阻断跨层耦合：

```mermaid
flowchart BT
  common["common (pekko-cdc-common)<br/>领域模型 · 栅栏 JDBC · 共享日志 L 存储 · 分片推送协议"]
  capture["capture (pekko-cdc-capture)<br/>Debezium MySQL 引擎 · 前缀屏障 · 分片热备 HA · 三层 GC"]
  worker["worker (pekko-cdc-worker)<br/>无锁快照 · 跨节点 Chunk 执行 · 分片流图 · 幂等 Sink · HTTP API"]

  capture -->|"Compile"| common
  worker -->|"Compile"| common
  worker -.->|"仅 Test 作用域 (E2E 联调)"| capture
```

- **`common/`（42 个源码文件）**：不依赖 `io.debezium` 也不依赖 `pekko-http`。只定义双方通信与共享状态所需的最小完备契约。
- **`capture/`（15 个源码文件）**：唯一引入 `debezium-embedded` 与 `debezium-connector-mysql` 的模块，负责把源库物理 Binlog 转化为状态库 `L` 中的确定性事务组并广播 Artery 直推通知。
- **`worker/`（40 个源码文件）**：唯一引入 `pekko-http` 并承载表级状态机的模块，通过 `CaptureControlClient`（生产默认实现为 [`SharedLogCaptureClient.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureControlClient.scala)）读取与确认 `L`，绝不在工作节点开启第二条 Binlog 连接。

---

## 2. 核心源码目录与类索引

### 2.1 `common/` — 公共模型、栅栏 JDBC 与共享日志层

- **`cdc.model`**
  - [`MySQLCdcEnvelope.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala)：与 Kafka Connect 解耦的纯 JSON 行变更信封模型及规范化序列化。
  - [`MySQLCdcGroup.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala)：事务内保序的最小重放与幂等单元（`I_g`）。
  - [`CdcCapturedBatch.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcCapturedBatch.scala) / [`TablePushProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/TablePushProtocol.scala)：跨节点直推批次载荷与分片路由键 `pekko-cdc-table`。
  - [`ExecutionFailure.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala) / [`CdcMetrics.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcMetrics.scala)：统一故障分类代数（`Transient / CommitUnknown / SchemaIncompatible / ProtocolConflict`）与原子监控计数器。
- **`cdc.jdbc`**
  - [`FencedJdbc.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/FencedJdbc.scala)：在事务提交前后校验代际租约的栅栏化 JDBC 模板。
- **`cdc.capture`（共享状态 `L` 访问端）**
  - [`MySQLCaptureStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCaptureStore.scala) / [`CaptureStoreSchema.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureStoreSchema.scala)：`pekko_capture_log` 追加读写、Schema 版本注册与围栏绑定。
  - [`CaptureAckChainStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureAckChainStore.scala) / [`CaptureSubscriptionStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureSubscriptionStore.scala)：可验证 SHA-256 ACK 链、按订阅水位裁剪与订阅状态机。
  - [`CaptureTableGraphAccess.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureTableGraphAccess.scala) / [`CapturePayloadCodec.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CapturePayloadCodec.scala)：`prevSubscriptionSeq` 推拉双路无缝切换与 `Z1:` Deflate 透明帧压缩。
- **`cdc.bootstrap` & `cdc.platform`（共享协议与配置）**
  - [`BootstrapJournal.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournal.scala) / [`BootstrapJournalProgressVerifier.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournalProgressVerifier.scala)：表级事件溯源恢复状态机及跨库进度收据核验。
  - [`CdcPlatformSettings.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcPlatformSettings.scala) / [`CdcConnectionPool.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcConnectionPool.scala)：HOCON 配置解析、源/状态谱系隔离校验与分角色 HikariCP 连接池。

### 2.2 `capture/` — 单源共享捕获引擎与分片热备

- [`CaptureMain.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureMain.scala) / [`CdcCaptureRuntimeMain.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CdcCaptureRuntimeMain.scala)：捕获进程主入口，装配 Pekko Cluster 推送代理与分片域。
- [`CaptureDomainSharding.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureDomainSharding.scala)：将每个 `captureId` 映射为 `role = "capture"` 分片实体，实现多副本热备毫秒级接管。
- [`SharedMySQLCapture.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/SharedMySQLCapture.scala)：单源共享捕获核心，维护源端 `GET_LOCK` 互斥、`pending` 回调前缀屏障与控制围栏闭合。
- [`MySQLCdcGroupAssembler.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCdcGroupAssembler.scala) / [`MySQLSourceRecordDecoder.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLSourceRecordDecoder.scala)：Debezium `SourceRecord` 解码与跨回调主键变更（`DELETE + CREATE`）配对。
- [`CdcCaptureRuntime.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CdcCaptureRuntime.scala) / [`CaptureLogPhysicalReclaimer.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureLogPhysicalReclaimer.scala)：租约心跳、闲时 `WAKE` 脉冲、单表积压熔断与三层日志/表空间回收。

### 2.3 `worker/` — 无锁快照、分片流执行、目标幂等 Sink 与管控 API

- **入口与平台装配（`cdc.worker` / `cdc.platform` / `cdc.stream`）**
  - [`WorkerMain.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/WorkerMain.scala) / [`CdcRuntime.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/stream/CdcRuntime.scala)：启动 Pekko Cluster、Cluster Bootstrap、分片执行服务与 HTTP API。
  - [`ShardedCdcWorkerService.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/stream/ShardedCdcWorkerService.scala) / [`CdcBootstrapKernel.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcBootstrapKernel.scala)：编排分片表实体、独立阻塞池 `cdc-graph-blocking` 与 Singleton 任务巡检器。
  - [`CdcTaskRoutes.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcTaskRoutes.scala) / [`CdcTaskStore.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcTaskStore.scala)：暴露 `/api/v1/cdc-*` 任务提交、取消、列表与运行态健康诊断路由。
- **表级状态机与流图（`cdc.stream`）**
  - [`TableActor.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala) / [`TableCdcSharding.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcSharding.scala)：纯异步表级分片状态机（指数退避自愈 + 30 分钟空闲 `Passivate`）。
  - [`TableCdcGraph.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcGraph.scala)：每表 `mapAsync(1)` 顺序流图与突发批次下的 `J / L` 进度合并刷盘。
  - [`SnapshotChunkWorker.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/stream/SnapshotChunkWorker.scala)：基于 `Receptionist` 发现的跨 Pod 并行快照切片执行器。
- **无锁全量与在线 DDL（`cdc.bootstrap`）**
  - [`BootstrapRunner.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapRunner.scala) / [`BootstrapSnapshotStrategy.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapSnapshotStrategy.scala) / [`BootstrapSnapshot.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapSnapshot.scala)：联合主键行构造器切片、逐窗 `LOW / HIGH` 封存与跨节点直扫直写 `(B, F]` 对齐。
  - [`OnlineDdlTableGraphEvolver.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/OnlineDdlTableGraphEvolver.scala)：流阶段按帧 `schemaId` 拦截加列/扩宽变更并幂等演进目标表。
- **目标端幂等落库（`cdc.sink`）**
  - [`MySQLCdcApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/sink/MySQLCdcApplyEngine.scala) / [`GroupLedgerStore.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/sink/GroupLedgerStore.scala)：连续同构 SQL 批合并、单主键哈希分桶并发写、同事务完整组去重账本与分批限流回收。

---

## 3. 四个状态域与物理表清单

| 状态域 | 核心表名 | 所在实例 | 维护方式 | 用途 |
| :--- | :--- | :--- | :--- | :--- |
| **源端围栏** | `pekko_capture_control` | Source MySQL | Capture 首次自动建表 | 写入 `SUBSCRIBE / STOP / LOW / HIGH / F / WAKE` 幂等控制事务 |
| **`D`** | `<offset>_<sha256>` / `<history>_<sha256>` | State MySQL | Debezium JDBC Storage 自动派生 | 源端 Binlog 恢复位点与 DDL 历史，按 `captureId` 哈希隔离 |
| **`L`** | `pekko_capture_log` / `pekko_capture_subscriptions` / `pekko_capture_fences` / `pekko_capture_consumers_v1` / `pekko_capture_ack_checkpoints_v1` | State MySQL | `MySQLCaptureStore` 自动初始化 | 共享持久日志帧、订阅路由区间 `[B, K]`、快照围栏与消费者水位 |
| **控制面** | `pekko_cdc_tasks_v1` / `pekko_cdc_capture_subscription_v1` / `pekko_cdc_runtime_leases_v1` | State MySQL | `CdcTaskStore` / `CdcRuntimeLeaseStore` 自动初始化 | 任务生命周期、可读性状态投影与捕获域租约 |
| **`J`** | `event_journal` / `event_tag` / `snapshot` | State MySQL | 部署前由 `pekko-persistence-schema.sql` 预建 | Pekko Persistence 表级恢复状态机事件日志 |
| **`T`** | 业务目标表 + `pekko_sync_cdc_group_ledger` + `pekko_bootstrap_targets` | Target MySQL | 账本由 `pekko-sync-cdc-group-ledger-schema.sql` 预建 | 与业务表 DML 在同一本地事务中原子写入的完整组幂等账本 |

---

## 4. 管控 HTTP API 与可观测性

`pekko-cdc-worker` 默认在 `8080` 端口暴露以下管控与观测端点（定义于 [`CdcTaskRoutes.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcTaskRoutes.scala)）：

| 方法与路径 | 功能说明 |
| :--- | :--- |
| `GET /api/v1/cdc-status` | 返回平台整体运行状态、活跃任务数、各捕获域健康度与 `CdcMetrics` 实时指标快照 |
| `GET /api/v1/cdc-captures` | 列出所有已配置 `captureId` 的准入阶段（`ADMISSION_READY` 等）与运行健康态 |
| `POST /api/v1/cdc-tasks` | 提交单表常驻同步任务（校验 `captureId`、`table`、`targetTable`、`generation` 幂等键） |
| `GET /api/v1/cdc-tasks?after=&limit=` | 游标分页查询同步任务列表、当前阶段（`SCANNING / REPLAYING / STREAMING / PAUSED`）与重试计数 |
| `GET /api/v1/cdc-tasks/{taskId}` | 查询单个任务的详细状态、恢复证据与脱敏后的错误原因 |
| `POST /api/v1/cdc-tasks/{taskId}/cancel` | 幂等取消指定表同步任务，联动释放 `TableActor` 流图与捕获域订阅围栏 `STOP` |
