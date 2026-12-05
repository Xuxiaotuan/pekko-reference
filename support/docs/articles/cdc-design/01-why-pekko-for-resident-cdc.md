# 设计说明（一）：资源模型、捕获与执行分层及表级隔离边界

作者：xuyinyin
[系列总纲](README.md) · [01：资源与隔离域](01-why-pekko-for-resident-cdc.md) · [02：数据面契约](02-source-and-recovery-contract.md) · [03：T/J/D 恢复与回收](03-real-mysql-journal-failure.md) · [04：无锁批流汇合与 DDL](04-batch-to-stream-low-high.md) · [05：与 Flink CDC 架构对照](05-pekko-vs-flink-cdc.md)

---

## 1. 问题定义与约束条件

本节解决系统的顶层结构划分问题：当单个 MySQL 源实例包含大规模表目录 $N$，已订阅集合为 $S$，任意时刻实际处于全量扫描或增量落库状态的活跃表集合为 $A(t)$ 时，运行时应如何划分进程角色、状态生命周期、线程池与连接预算。

设计输入约束如下：
1. **源库连接约束**：单个源实例仅允许维持 1 条活跃 Binlog Dump 连接；快照并发扫描连接数必须有独立硬上限，不能随订阅表数线性增长。
2. **故障隔离约束**：单张表出现目标端超时、主键/Schema 冲突或人工取消时，影响范围必须封闭在该表内部，不能导致共享捕获器重启或其他表断流。
3. **常驻内存约束**：未订阅的目录记录不进入 JVM 堆；已订阅但长期无变更的表应能释放运行时流对象与工作线程。
4. **脑裂与重入安全**：在多副本部署、节点宕机或分片重平衡期间，同一 `captureId` 不允许两个实例并发写捕获日志，同一 `taskId` 的持久化日志 Actor 不允许双活并发写。

---

## 2. 备选方案评估与否决依据（Alternatives Considered）

在确定当前“共享捕获写持久日志 `L` + 分片表级 `TableActor`”结构前，我们评估并否决了三种更直接的方案：

### 方案 A：每张订阅表独立运行嵌入式 Debezium Reader
- **做法**：每个表任务各自启动一个 Debezium Engine，只过滤自身表名并直接写目标库。
- **否决原因**：源端资源复杂度为 $O(S)$。当 $S$ 达到数百上千时，源库需要并发维持等量的 `Binlog Dump` 线程重复扫描同一份磁盘 Binlog，源端网络出带宽与线程开销不可接受；且每次新增表都伴随完整的源端 Schema History 初始化开销。

### 方案 B：单进程内共享 Reader，通过内存队列直接反压（Backpressure）分发给各表 Sink
- **做法**：只保留 1 个 Debezium Reader，解析后按表名放入各表的内存 `BlockingQueue` 或响应式流，队列满时直接反压 Reader 回调线程。
- **否决原因**：**违反表级故障隔离约束（Head-of-Line Blocking）**。共享 Binlog 流是严格串行的，一旦某一张表的目标库锁等待或发生 Schema 错误停止消费，其内存队列迅速填满并反向阻塞 Reader 回调，导致同一源实例下其余所有健康表全部停摆；若改为丢弃慢表事件，则慢表恢复时无法在不回退全局 Binlog 位点的情况下补齐缺失数据。

### 方案 C：为目录中每张表预先创建常驻 Actor 并直接在 Actor 内执行 JDBC 读写
- **做法**：启动时按任务表全量实例化 Actor，收到消息后在 `receive` 处理函数内执行数据库查询和提交。
- **否决原因**：
  1. 大量冷表长期无写入却常驻占用邮箱、Schema 定义与持久恢复上下文；
  2. Pekko 的默认 Actor Dispatcher 面向非阻塞短消息调度设计，一旦在 Actor 内部执行阻塞式 JDBC 网络 IO 或慢 SQL，会迅速耗尽 Dispatcher 线程，导致集群心跳（Heartbeat）、Gossip 协议和分片协调消息超时，引发雪崩式节点误判摘除。

### 最终选定方案：基于持久日志 `L` 解耦的双角色分片架构
将系统拆分为 **`pekko-cdc-capture`（捕获写日志）** 与 **`pekko-cdc-worker`（按表分片消费）** 两个独立角色：
- 捕获端只对状态库持久日志 `L` 的顺序追加负责，不等待任何下游目标库 `T` 的提交；
- 执行端按需激活分片 `TableActor`，仅用 Actor 管理状态转移与串行邮箱，将所有阻塞式 JDBC 操作隔离到独立的有界线程池与按角色划分的连接池上。

---

## 3. 核心架构契约与状态机设计

### 3.1 捕获域单写者互斥契约（`CaptureDomainSharding` + `SharedMySQLCapture`）

源码落点：[`CaptureDomainSharding.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureDomainSharding.scala)、[`SharedMySQLCapture.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/SharedMySQLCapture.scala)。

`pekko-cdc-capture` 部署多个无状态副本以提供进程级高可用，通过 Cluster Sharding 将每个 `captureId` 映射为唯一活跃的 `CaptureDomainActor`。但由于分布式集群成员视图在网络分区期间存在收敛窗口，**仅靠 Cluster Sharding 不能构成数据库层的绝对单写者保证**。因此 `SharedMySQLCapture.start()` 在创建 Debezium Engine 前强制执行三项前置检查：

1. **源库与状态库物理实例分离校验**：
   分别查询源库连接与状态库连接的 `SELECT @@server_uuid`，要求 `stateUuid != sourceUuid` 且源库满足 `binlog_format = ROW`、`binlog_row_image = FULL`。若状态库与源库同实例，状态表与日志 `L` 的写入会产生新的源库事务元数据事件，造成捕获反馈环路。
2. **状态库会话级互斥锁**：
   在专用的长连接 `owner` 上获取 `GET_LOCK('pekko_capture_' + captureId)`，并在每次追加日志或推进 `ACK` 时核验该连接仍然持有锁。即使旧节点尚未退出集群视图，只要会话锁未释放，新分片实例就无法向 `L` 写入数据。
3. **排空释放守卫（[`CaptureReleaseGuard`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureReleaseGuard.scala)）**：
   关闭 Reader 时，先置 `stopping = true` 拒绝新命令，停止本地引擎，随后通过独立观察者连接查询服务端会话与未决事务列表，只有确认本地关闭且服务端无残留未决事务后才标记释放完成；若观察超时或连接异常，保留 `UNKNOWN` 状态阻止盲目重入。

### 3.2 回调前缀屏障 $AckPrefix(n)$ 与有界挂起区

Debezium 向 `SharedMySQLCapture.accept` 投递 `(records, commitHandle)` 时，系统不允许并发回调（`inside.compareAndSet(false, true)`），并维护有界挂起队列 `pending`：

- **挂起区硬限制**：最多允许 `pending.size < 8` 个未完成回调，且挂起记录估算总字节数不超过 `16 MiB`；跨回调未闭合的主键变更半组最多跨越 2 个回调。超出限制时直接在回调入口阻塞或报错停止，避免在 JVM 堆内无界积压 `SourceRecord`。
- **前缀确认不变量**：单条记录落盘或被过滤仅递减所属回调项的 `remaining` 计数；只有当队列头部回调满足 `pending.head.remaining == 0` 时，`acknowledgeCoveredCallbacks` 才在状态库写入一条引用本批序列号的 `ACK` 帧，随后调用 `commitHandle.markProcessedAndFinished()` 出队：

$$
AckPrefix(n) = \max\bigl\{\,k \;\big|\; \forall\, i \le k,\; \text{Pending}_i.\text{remaining} = 0 \;\land\; \text{AckFrameDurable}(i)\,\bigr\}
$$

该不变量保证了：即使第 $k+1$ 批仅含无需落盘的过滤表记录而提前处理完毕，只要第 $k$ 批仍有半组或日志事务未完成，SDK 偏移量也绝不会越过第 $k$ 批提前确认。

### 3.3 单表日志配额熔断与闲时启动唤醒

共享日志 `L` 有两个必须在捕获层解决的运行边界：

1. **慢表/暂停表防憋死契约（`per-table-max-log-bytes`）**：
   全局日志容量受 `max-log-bytes` 保护。为避免单张表长期 `PAUSED` 导致其未消费 `GROUP` 帧耗尽全局空间，[`MySQLCaptureStore.overQuotaSubscriptions`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCaptureStore.scala) 按 `subscription_id` 统计未回收字节数。一旦单表超出 `per-table-max-log-bytes`（默认 `128 MiB`），捕获运行时自动对该表执行 `unsubscribe` 写入停止围栏 `K`，并将任务状态更新为 `PAUSED (subscription_log_quota_exceeded)`。围栏闭合后该表的历史积压帧即可被安全清理，不影响同实例其他订阅表。
2. **源库零流量启动解冻（`pulseStartupWake`）**：
   Reader 重启后必须观测到实际 `ACK` 越过启动前的 `ackFloor`，才能将捕获状态从 `STARTING` 切换为 `ADMISSION_READY`。若重启恰逢源库业务完全静默，没有任何新 Binlog 事件产生，系统将长期停留在 `STARTING`。为此，`SharedMySQLCapture.pulseStartupWake` 在检测到静默等待时，向源库控制表写入有界次数的幂等 `WAKE` 标记，主动产生一条单事件控制事务推动 `ACK` 前移完成准入自检。

### 3.4 表级执行实体生命周期、线程池与连接池隔离

源码落点：[`ShardedCdcWorkerService.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/ShardedCdcWorkerService.scala)、[`TableActor.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala)、[`CdcBootstrapKernel.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcBootstrapKernel.scala)、[`CdcConnectionPool.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcConnectionPool.scala)。

在 Worker 侧，表的控制状态、流式执行与阻塞资源严格分离：

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Initializing: Start (存在未完成初始化)
    Idle --> Streaming: StartRecovered (已完成初始化)
    Initializing --> Streaming: BootstrapRunner 推进至 STREAMING
    Initializing --> Retrying: 可重试基础设施异常 (attempt <= 8)
    Streaming --> Retrying: 可重试基础设施异常 (attempt <= 8)
    Retrying --> Initializing: 退避定时器触发 (1s..30s)
    Retrying --> Streaming: 退避定时器触发 (wasStreaming)
    Initializing --> Paused: 契约/Schema 冲突或重试耗尽
    Streaming --> Paused: 契约/Schema 冲突或重试耗尽
    Paused --> Initializing: 人工调用 Resume
    Streaming --> Stopping: Cancel / Passivate
    Idle --> [*]: 30m 空闲触发 ClusterSharding.Passivate
```

1. **按需实例化与空闲钝化**：
   控制表 `pekko_cdc_tasks_v1` 保存全量任务记录（规模 $N$）。`ClusterSingleton` 协调器分页扫描 `desired_state = RUNNING` 且未处于 `PAUSED / CANCELED` 的任务，向 `TableCdcSharding` 发送启动消息。冷目录行不创建 Actor；处于 `Idle` 状态满 30 分钟的实体自动触发 `Passivate` 回收内存。
2. **临时与常驻 EventSourced Actor 的单写者交接**：
   每张活跃表的进度由 [`BootstrapJournal`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournal.scala)（`persistenceId = "bootstrap-v1-" + captureId + "-" + taskId`）持久化。`CdcBootstrapKernel.runBootstrapUntilStreaming` 在 `finally` 块中显式发送 `BootstrapJournal.Stop` 终止初始化阶段使用的临时 Actor，随后 `tableGraphFor` 才创建流阶段的 Journal Actor，并在 `TableCdcGraph` 流结束回调 `onClosed` 中同步销毁该 Actor 及扣减本机活跃计数 `activeLocalEntities`，杜绝同一 `persistenceId` 双活与 `/system` 孤儿 Actor 累积。
3. **阻塞线程池与角色级 HikariCP 隔离**：
   - 所有快照读取、目标端事务提交和日志轮询均运行在固定大小的守护线程池 `cdc-graph-blocking` 上，不占用 Pekko Actor Dispatcher；
   - [`CdcJdbcConnections`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcJdbcConnections.scala) 与 `CdcRuntime` 将数据库连接按职责划分为 `source`、`source-observer`、`state`、`capture-log`、`material`、`journal`、`control` 独立的 `HikariDataSource`（以 `(role, jdbcUrl, username)` 为池键），防止快照大查询或日志轮询耗尽控制面与状态写入连接。

由此可给出单捕获域对源库和目标库的峰值连接上界：

$$
C_{\text{source}} \le 1_{\text{binlog}} + C_{\text{ctrl/obs}} + \min\bigl(P_{\text{source}},\; W_{\text{snapshot}}\bigr), \qquad
C_{\text{state/target}} \le \sum_{w \in \text{Workers}} \bigl(P_{\text{state}}(w) + P_{\text{log}}(w) + P_{\text{ctrl}}(w)\bigr)
$$

---

## 4. 关键故障窗口分析（Failure Windows）

| 故障切点 | 系统观测到的持久状态 | 处置行为与安全性依据 |
|---|---|---|
| **Capture 节点宕机或滚动升级** | 旧 Pod 连接断开，`GET_LOCK` 随 MySQL 会话关闭自动释放；Cluster Sharding 在存活 Pod 重建 `CaptureDomainActor` | 新实例校验 `server_uuid`、获取 `GET_LOCK`、核验最新 `D` 的 `ACK` 锚点后从断点续读 Binlog；切换窗口约数百毫秒，期间 Worker 自动降级轮询 `L` |
| **旧 Capture 本地关闭超时，服务端事务未立刻消失** | `CaptureReleaseGuard` 探测到残留会话或观察连接断开 | 本地状态置为释放未确认（`releaseConfirmed = false`），拒绝立即声明干净移交，防止新旧实例并发修改控制表 |
| **订阅请求已写控制面，但源端 `B` 标记提交结果未知** | 订阅记录停留在 `B_PENDING` | 未观测到真实 Binlog 控制事务结束前，不允许进入 `SCANNING`；若此时取消任务，走 `cancelPending` 仅作废待处理意图，不伪造 `K` 围栏 |
| **单张目标表连接超时 vs 目标表列类型不兼容** | `TableActor` 捕获流终止异常，经 `ExecutionFailure.classifyMessage` 分类 | 前者归为 `transient_infrastructure`，按 $1\text{s}\dots 30\text{s}$ 退避自动重建流；后者归为 `schema_incompatible`，立即转入 `PAUSED` 并持久化脱敏错误详情，其他表不受影响 |

---

## 5. 设计代价与未覆盖边界（Trade-offs & Open Limits）

1. **状态库写入开销代价**：为了换取捕获端与表级消费端的彻底解耦（慢表不反压源库 Binlog），所有命中订阅的数据事件都必须先写入一次状态库 `pekko_capture_log`。相比纯内存直连管道，这增加了一次关系型数据库的顺序批写成本。
2. **元数据与连接池固定开销**：按角色隔离 HikariCP 连接池虽然消除了角色间相互饥饿，但每个 Worker 进程需要维护多组最小空闲连接（`minIdle`），部署时需要结合 Worker 副本数核算状态库 `max_connections`。
3. **尚未验证的规模边界**：当前设计已在单测试集上验证过 700,000 条冷任务目录的索引分页扫描，并在真实 K8s 双副本集群验证过多表并发流与十万行级跨节点快照；但尚未在“同一源实例真实存在数十万张物理表且数千张表同时高频写入 + 并发 DDL”的条件下压测 Debezium 表过滤、Schema History 内存占用与状态库锁竞争曲线。
