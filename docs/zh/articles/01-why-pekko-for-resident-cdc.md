# Pekko CDC 内核剖析（一）：从连接绑定到分片解耦——多表常驻 CDC 的执行模型与资源边界

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

本文拆解多表常驻 CDC 的顶层执行模型：当一个 MySQL 实例下登记了数十万张目录表，运行期随时需要增删同步表时，捕获线程、内存队列、Actor 实体与数据库连接池这四类资源应该怎样组织。

## 0 结论

一套多表常驻 CDC 运行起来，首先要回答两个问题：**源库只有一份物理 Binlog 流，怎么喂给消费速度悬殊的多张下游表；控制面登记了几十万张表，怎么让运行时开销只跟着“此刻真有活干的表”走。**

静态管道绑定（每张表独占一条 Source→Sink 管道，或把所有表绑进同一个内存反压流）与本文的分片解耦模型，在三个核心维度上的差异如下：

| 判据 | 静态管道 / 内存直连反压 | 本文分片解耦模型（Pekko CDC） |
|---|---|---|
| **源端连接与表数关系** | 每表独立 Reader 时为 $O(S)$；单流反压时为 $O(1)$ 但全表共命运 | 按源实例 `captureId` 分片，每个捕获域固定 1 条 Binlog Dump 连接 |
| **慢表或故障表的影响范围** | 内存队列满后反向阻塞 Reader 回调，拖停同实例全部健康表 | 捕获端写完持久日志 `L` 即推进前缀确认；慢表积压超 `128 MiB` 独立熔断退订 |
| **冷表与线程的绑定方式** | 纳入拓扑的表常驻占用算子状态、Schema 与线程槽位 | 目录表仅存 SQL 索引；`TableActor` 按需激活、空闲 30 分钟钝化回收，阻塞 IO 隔离在定长池 |

整套执行模型由四层不同粒度的结构嵌套而成：
- **持久目录层（`CdcTaskStore`）**——规模为 $N$（可达 $10^5$ 级），只存在于数据库索引页，JVM 堆内零对象；
- **捕获域分片层（`SharedMySQLCapture`）**——规模为源实例数 $R$，以类 InnoDB `Link_buf` 的回调前缀屏障把物理 Binlog 转存为单调序号日志 `L`；
- **表级状态机层（`TableActor`）**——规模为近期活跃订阅表 $S_{\text{warm}}$，负责串行化单表生命周期转移、异常退避与空闲卸载，自身不执行任何阻塞 SQL；
- **有界阻塞执行层（`cdc-graph-blocking` + `CdcConnectionPool`）**——规模为固定线程与连接预算 $W$，所有表的快照扫描与目标事务提交共享这组有界槽位。

下文按这个顺序展开：第 1 节分析传统静态管道模型的成立条件与三个失配点；第 2 节给出 Pekko CDC 的整体物理拓扑、三条运行通路与四个持久状态域全景；第 3 节进入 `SharedMySQLCapture` 源码，拆解单写者双锁与回调前缀屏障；第 4 节进入 Worker 侧，拆解四层粒度对齐、线程隔离与同 `persistenceId` 交接；第 5 节辨析三个最容易混淆的概念。

---

## 1 静态管道模型：成立前提与多表常驻下的三个失配点

在数据同步工具的演进早期，主流实现大体分两条路：要么像早期脚本/单表 Connector 那样“一张表起一个拉取任务”，要么像流计算作业那样“一个 Reader 拉出所有表事件，通过内存 Channel 分发给下游 Sink，靠反压（Backpressure）控制流速”。

在**表数量少（几十张以内）、表集合静态固定、且所有表写入同构目标存储**的前提下，内存直连加反压是最简洁的最优解：中间没有任何落盘中转，链路延迟最低，吞吐上限只受网卡和目标库限制。

但把场景换成**多租户 SaaS 库或分表库上的常驻同步平台**，上面三个前提同时发生变化：目录表数量级上升到十万级，只有极少数表处于热写入状态；业务每天动态提交新表做全量转流或下线旧表；不同目标表的健康度参差不齐。此时静态模型会在三个位置出现结构性失配。

### 1.1 源端读取放大 vs 队头阻塞（Head-of-Line Blocking）的二难

MySQL 主库的 Binlog 是按事务提交顺序写入同一组物理文件的。如果为 $S=500$ 张订阅表各开一个嵌入式 Debezium Reader，主库就要拉起 500 个 `Binlog Dump` 线程把同一份磁盘文件重复读 500 遍、经网卡发 500 遍，最先被打满的是源库线程调度与出向带宽。

反过来，如果让 500 张表共用同一个 Reader，通过内存有界队列分发给各表 Sink：

```text
MySQL Binlog ──► Shared Reader ──┬──► Queue(table_1) ──► Sink 1 (正常, 2ms/batch)
                                 ├──► Queue(table_2) ──► Sink 2 (目标表锁等待 / 字段溢出报错卡死)
                                 └──► Queue(table_500) ─► Sink 500 (正常)
```

只要 `table_2` 因为目标端死锁、磁盘写满或源端做了一次删列 DDL 而无法消费，它的内存队列在几秒内就会填满。此时 Reader 面临死局：
- **若阻塞等待 `table_2`**：Reader 停止消费 Debezium 队列，其余 499 张完全正常的表立刻跟着断流；
- **若直接丢弃 `table_2` 的内存事件**：等 `table_2` 半小时后人工修好目标表恢复运行时，Reader 的全局 Binlog 位点早已往前走了几个 GB，要想不丢 `table_2` 刚才那半小时的数据，就得把整个共享 Reader 回退重扫，或者单独为 `table_2` 再开一条追赶 Dump 连接——又绕回了连接风暴。

### 1.2 冷表驻留开销与动态变更重启成本

在 70 万张表的目录里，常见分布是“已订阅几千张，同一分钟内真正有行变更的只有几十张”。如果每张已订阅表都在内存里常驻完整的字段映射结构、连接句柄、反序列化缓冲和定时探活任务，内存消耗就会与订阅总数 $S$ 甚至目录数 $N$ 成正比，而不是与实际干活的表数 $A(t)$ 成正比。更麻烦的是，在静态编译拓扑里新增第 501 张表或剔除第 2 张表，往往意味着打断正在运行的流作业做状态快照重启。

**这一点已在 `10,000` 张表的实机规模上验证（2026-12-10）**：源端 `10,000` 张表、目标端 `10,000` 张镜像真的建出来了，
一次批量注册把 `10,000/10,000` 全部受理，用时 **`250.9 s`**（稳定期 `28 ~ 35 表/s`）。
关键在于**控制面读路径不随目录增长**：任务列表 API 在空目录时 `4 ms`、目录 `4,000` 行时中位 `8 ms`、
`10,000` 行时 **`4.2 ms`**——这就是 $O(A(t))$ 而非 $O(N)$ 的直接证据。
worker 常驻从 `762 MiB` 涨到 `1,306 MiB`（两个 Pod 合计），**没有**与 `10,000` 成正比。

**但同一批测量也暴露了两件事，必须一起说。** 其一，批量注册在 Pekko HTTP 的 `20 s` 请求超时处断开：
客户端拿不到任何响应，而服务端继续在后台逐表提交，于是这次操作**既没有成功语义也没有失败语义**，
重试会重复提交；正确形态应是异步作业句柄（立即返回 `batchId`、进度可查），**本轮未实现**。
其二，`10,000` 张里有 `8` 张（`0.08%`）停车，原因是失败分类的字符串匹配**大小写敏感**——
该匹配的片段写作 `CAPTURE_SUBSCRIPTION_NOT_READY`（大写）而消息是 `capture_not_ready`（小写），
于是一个会自愈的条件被判成不可重试。已修（归一化到小写再匹配 + `SCHEMA_NOT_READY` 归入瞬态 + 10 条测试）。

还有一件**没测到**的事：`10,000` 张表的**排空时间没有数字**。观察窗口只有 `5` 分钟，
而每 Pod 只允许 `snapshotSteps + tailSteps = 4` 个并发 bootstrap，按单表快照 `8 ~ 25 s`
估算为小时级。同样，`10,000` 冷表是否仍是 `0 B` 堆占用**在本部署上不可测**——
`passivate-idle-entity-after = 30m` 且并发 bootstrap 上限为 `4`，实机无法进入「万表已激活」状态；
该性质只能由拥有 `ActorSystem` 的受控套件计数。

### 1.3 阻塞式 JDBC 与事件驱动线程模型的冲突

JVM 上的高并发框架（无论是 Pekko Actor 还是 Netty EventLoop）都依赖少量核心线程非阻塞地轮转成千上万个状态机。而关系型数据库同步偏偏是一个重度依赖阻塞式 JDBC（`ResultSet.next()`、`PreparedStatement.executeBatch()`、`Connection.commit()`）的场景。一旦把 JDBC 调用直接写进 Actor 消息处理函数里，几张慢表的 `socketTimeout = 30s` 就能把整个分片节点的 Dispatcher 线程池占满，连集群心跳（Heartbeat）和分片协调消息都发不出去，直接造成节点假死脱网。

这三个失配点指向同一个结论：**捕获与消费之间必须垫一层可按表独立寻址与淘汰的持久化日志来斩断反压链；而消费侧必须把“表的身份状态”和“执行阻塞 SQL 的物理线程”拆成两套完全解耦的池子。**

---

## 2 Pekko CDC 整体架构：两类节点、三条通路与四个状态域

在钻进捕获端和执行端源码细节之前，先把本文实现的 Pekko CDC 整体架构摊开摆在桌面上。

### 2.1 物理部署拓扑与两类角色节点

生产运行时由一套共享同一 Pekko Cluster（Artery TCP `:2551`）但按节点角色与运行期 Classpath 严格隔离的两类无状态容器组成，外接源库、状态库与目标库（支持 MySQL / PostgreSQL）：

![Pekko CDC 分布式 Actor 分片架构与 D/L/J/T 四状态域](../../assets/arch-overview.svg)

在真实 Kubernetes 集群（`2 Capture + 2 Worker`）上，内置运行时控制台（`:8080/ui`）直接将这套两类角色 Pod、分片路由与冷表钝化池渲染为如下实时物理拓扑：

![Pekko CDC 集群物理 Pod 与 Actor 分片驻留实时控制台](../../assets/ui-cluster-topology.png)

两类服务进程的职责与依赖切分极其纯粹：
- **`pekko-cdc-capture`（捕获与全局控制面集群，入口 [`CaptureMain.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureMain.scala)，`role=capture`）**：全仓**唯一**携带 `io.debezium` 与 `pekko-http` 依赖的角色。对源库通过 `LocalCaptureDomains` 在**每个** capture Pod 上本地竞选（租约行 + 前任会话的 `GET_LOCK`，`200 ms` 探针一次）取得单条物理 Binlog 连接、经 `Pending` 前缀屏障拼装事件组写入状态库 `pekko_capture_log`（`L`）并经 Artery TCP 向活跃 Worker 旁路直推；对运维与外部系统承载全局汇总的 REST API（`CdcTaskRoutes`）、双层 Actor 控制台（`/ui`）与集群聚合 Prometheus `/metrics`（`CdcCaptureControlService`）。它**绝不触碰任何目标表 DML，也不参与全量快照扫描**。
- **`pekko-cdc-worker`（纯计算分片执行集群，入口 [`WorkerMain.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/WorkerMain.scala)，`role=worker`）**：彻底剥离 HTTP 与 Debezium（**运行期零 `io.debezium`、零 `pekko-http` JAR**）。集群最老 Worker 节点自动运行 `ClusterSingleton` 单例 `ShardedTaskActivator` 周期巡检活跃任务目录，配合来自 Capture 控制面的 Artery `EntityRef` 指令按需唤醒 100 个哈希分片上的 `TableActor`，并通过 Pekko `Receptionist` 在每个 Worker Pod 注册 `SnapshotChunkWorker` 组成跨节点并行快照算力池，支持按 CPU / 吞吐负载无状态 HPA 弹性扩缩容。

### 2.2 三条核心运行通路

围绕一张表的完整生命周期，数据与控制信号沿着三条互不干扰的通路流转：

1. **控制与生命周期通路（冷热解耦）**：调用 `POST /api/v1/cdc-tasks` 后，`CdcTaskStore` 在状态库登记任务定义；Worker 控制面仅将处于可调度状态的活跃任务送入 `TableCdcSharding` 唤醒对应 `TableActor`。运行期支持按单表粒度执行暂停、指数退避重连、手动 `/resume` 恢复及取消释放；长期无流量的表在 30 分钟空闲后自动触发 `Passivate` 从 JVM 堆卸载。
2. **跨节点无锁全量转流通路**：新表初始化时，`TableActor` 驱动 `BootstrapRunner` 先向源端 `pekko_capture_control` 写入订阅标记并等待捕获端闭合起点 `B`；随后由 `SnapshotChunkWorker` 跨集群多个 Worker Pod 按有界并发预算流式分页读取源表并直写目标表；切片全部落库后打下终点 `F`，顺序回放 `L(B, F]` 内的 `FULL` 行镜像抹平快照时间差，无缝切入 `STREAMING`（第四篇详述）。
3. **双路增量数据通路（热推 + 冷拉）**：进入实时流后，`SharedMySQLCapture` 每刷入一批 `pekko_capture_log`（冷路径持久兜底），立即将该批事件打包为 `CompressedPushBatch` 经 Artery TCP 直推给目标 `TableActor` 内存缓冲队列（热路径，线上命中率约 `94.6%`；端到端延迟在同口径实测下为偶发流 P50 `971 ms`、持续压力 P50 `1,787 ms`，早先的 `~178ms` 出自另一种负载形态，见[第五篇](05-pekko-vs-flink-cdc.md) §3.1b）。一旦某个 `TableActor` 因目标锁等待、分片重平衡或刚从暂停恢复而错过内存推送，`CaptureTableGraphAccess` 自动切回 `CapturedLogReader` 查表补齐缺口，追平后再次切回内存直推（第二篇详述）。

### 2.3 四个持久状态域与四模块代码分层

由于取消了全局同步 Checkpoint，系统把一致性证据拆入四个物理隔离的持久状态域，并按严格无交叉包（zero split packages）的编译期依赖边界拆分为 `common`（公共代数、DBSP $\mathbb{Z}$-Set 折叠、在线 XOR-Hash 对账、异构建表器、共享日志 `L` 存储与 `cdc.spi` 扩展契约）、`capture`（独享 Debezium 与 Pekko HTTP 控制面、正则自动路由与心跳信标的捕获运行时）、`worker`（零 HTTP / 零 Debezium 的纯分片执行引擎，内置三级 CRDT QoS 与 $K=4$ `SubSpanBatchPipeline`）以及可选扩展模块 `iceberg`（`pekko-cdc-sink-iceberg`，零 Hadoop 依赖直写 `PAR1` Parquet 与 Iceberg v2 清单）四个模块承载：

| 状态域符号 | 物理存储位置 | 写入主体 | 守护的核心事实 | 所属模块与源码包 |
|---|---|---|---|---|
| **`D`** | 状态库 Debezium Offset 表 + `pekko_capture_ack_checkpoints_v1` | `SharedMySQLCapture` | 源端物理 Binlog 已安全转存进 `L` 的连续前缀位点与检查点锚点 | `capture/` (`cdc.capture.*`) + `common/` (`cdc.sharedlog.ack`) |
| **`L`** | 状态库 `pekko_capture_log`（`RANGE (seq)` 分区）+ `pekko_capture_log_pinned` + `pekko_capture_consumers_v1` | Capture 写帧 / Worker 推进水位 | 单调递增序号 `seq` 组织的共享不可变事件流（`GROUP / BARRIER / ACK`）与 $O(1)$ 分区淘汰下界 | `common/` (`cdc.sharedlog.*`、`cdc.model`、`cdc.jdbc`) |
| **`J`** | 状态库 Pekko Persistence `event_journal`（及控制投影 `pekko_cdc_tasks_v1`） | 单表 `BootstrapJournal` | 每张表当前所处阶段（`SCANNING / REPLAYING / STREAMING`）与已确认消费游标 `deltaAfter` | `common/` (`cdc.journal`、`cdc.control`) + `worker/` (`cdc.worker.*`) |
| **`T`** | 目标库业务表 + `pekko_sync_cdc_group_ledger` + `pekko_bootstrap_targets` | `SinkApplyEngine`（MySQL / PostgreSQL） | 目标端业务行数据、同事务写入的事件组 SHA-256 幂等收据与当前生效 `schema_id` | `common/` (`cdc.spi`) + `worker/` (`cdc.worker.sink.*`) |

看清这张全景图之后，接下来第 3 节和第 4 节就分别拆开 `pekko-cdc-capture` 与 `pekko-cdc-worker` 两个进程内部最核心的并发控制机制。

---

## 3 捕获侧内核：`SharedMySQLCapture` 的双层互斥与前缀确认屏障

捕获平面由 `pekko-cdc-capture` 进程承载。为了在保证“每个 `captureId` 全局唯一写者”的同时消除单点故障，代码在集群层和数据库层叠了两道锁。

### 3.1 Cluster Sharding 路由与 MySQL `GET_LOCK` 互斥

集群层由**每个** `pekko-cdc-capture` Pod 上的本地 domain actor 负责（[`LocalCaptureDomains.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala)）：它们通过租约行 + 前任会话级 `GET_LOCK` 每 200ms 轮询选举，不再经过集群 gossip。这一点很关键：旧实现用 Cluster Sharding 实体，只有**单活跃实例**，备副本上根本没有 actor，必需等 gossip 移除失效成员后才会被创建（每次接管约 `2.1s`，且不在本系统代码控制内）。本地选举实测：删除 → 新 owner 拿到租约 **`514ms` 中位**（优雅）、**`245-466ms`**（`SIGKILL`）；删除 → 继任者 domain 启动 **`2,523ms`**；用户可见口径（删 Pod 后 400ms 写入的行何时出现在目标表）**`5,308ms` 中位**（3/3 样本）。**选举已是亚秒级，剩下的是 Debezium 引擎启动（`1.5-2.1s`）与首批追平**，不是所有权问题。强杀 → 目标追平在两节点、每 Pod `cpu 1` 的 footprint 上为 `33.9s`。早期引用的 `542ms` 属 binlog 接管口径，且只取到 1 秒心跳窗口内的乐观样本，见[第五篇](05-pekko-vs-flink-cdc.md) §3.1b。

但集群分片在网络抖动窗口内不能绝对排除短暂的双实例重叠，因此真正的写互斥落在 `SharedMySQLCapture.start()` 的状态库连接上：

```scala
// capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala:281-292（核心检查逻辑）
owner = stateConnection()
val stateUuid = query(owner, "SELECT @@server_uuid").head
require(stateUuid != sourceUuid,
  "capture state must use a different MySQL instance: transaction metadata feedback")
require(query(owner, s"SELECT GET_LOCK('$lockName', 0)").head == "1",
  "capture owner lock busy")
```

这里有两处细节值得注意：
1. **为什么强制检查 `stateUuid != sourceUuid`？** 因为 Debezium 开启了 `provide.transaction.metadata = true` 来追踪事务结束边界（`END`）。如果把状态库建在源库同一个 MySQL 实例里，`SharedMySQLCapture` 每次往 `pekko_capture_log` 写日志本身就会产生新的 MySQL 事务，这些事务又会通过 Binlog 流回 `SharedMySQLCapture`，形成死循环式的事务元数据自激反馈。
2. **`GET_LOCK` 绑定在长连接 `owner` 的会话生命周期上，但它只是旁路**。旧节点尚未退出时锁仍被持有，`startDomain` 返回 "lease busy"，`CaptureDomainActor` 不报错也不阻塞，回到 `standby()` 由 `HandoffRetryPolicy` 继续探：前 `15` 次按 `200 ms` 重试（覆盖正常 Pod 退出的时间窗，`handoffWindowMs = 3 s`），之后回落到 `2 s` 稳态；探针本身异常则走 `3 s` 保守退避且**不消耗**交接预算（[`HandoffRetryPolicy.scala:46-60`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/HandoffRetryPolicy.scala#L46-L60)）。要注意 `IS_USED_LOCK` **测不出**被强杀的 owner——MySQL 会为静默死去的客户端保留用户锁（实测 Pod 消失 51 秒后锁仍被连接 `48531` 持有），所以权威判据是租约 TTL（`2 s`，心跳 `500 ms`），锁只能"允许"接管，永远不能"阻止"接管。同时，在同 JVM 内发生分片迁出再迁入时，`CaptureSnapshotMonitor.beforeStart()` 会在拿到 `GET_LOCK` 后主动注销残留的 `debezium.mysql` JMX MBean，避免嵌入式引擎报命名空间冲突。

### 3.2 回调前缀屏障：为什么很像 InnoDB 8.0 的 `Link_buf`？

熟悉 MySQL 8.0 内核的读者一定记得 InnoDB Redo 的 `Link_buf`：多个 `mtr` 并发往 log buffer 拷贝日志，结束顺序可能乱序（比如 `mtr1` 和 `mtr3` 拷完了，`mtr2` 还没拷完），`log_writer` 线程只能顺着 `Link_buf` 找到**连续无空洞的最大前缀 `m_tail`** 刷盘，绝不能跳过未完成的 `mtr2` 去确认 `mtr3`。

`SharedMySQLCapture` 处理 Debezium 回调 `accept(records, handle)` 面对的是完全同构的问题。Debezium 每次回调交出一批 `SourceRecord` 和一个提交句柄 `CdcBatchCommitHandle`（调用 `markProcessedAndFinished()` 即告知 SDK 这批位点可以刷入 Offset 表 `D`）。在同一个回调或相邻回调之间：
- 有的记录属于未订阅表，当场忽略即可完成；
- 普通行变更凑成微批写入 `pekko_capture_log` 后完成；
- **控制表标记（`SUBSCRIBE / STOP / LOW / HIGH / F`）**必须等到后续收到所属 MySQL 事务的 `END` 元数据事件才能完成绑定；
- **修改主键的 `DELETE` 半组**可能落在本轮回调末尾，而配对的 `CREATE` 落在下一轮回调开头，必须等下一轮回调拼成完整组落盘后，本轮回调才算全部覆盖。

因此，`SharedMySQLCapture` 用一个定长 `pending` 队列维护未确认回调（[`SharedMySQLCapture.scala:389-453`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala)）：

```scala
// SharedMySQLCapture.scala:395-410
require(records.nonEmpty && pending.size < 8, "retained callback budget exceeded")
val bytes = records.iterator.map(r => Option(r.value()).fold(0L)(...)).sum
require(pending.map(_.bytes).sum + bytes <= 16L * 1024 * 1024, "retained callback bytes exceeded")
val p = Pending(nextCallback, MySQLDebeziumConnector.cursorValue(records.last),
                handle, records.size, bytes, mutable.Set(profileSequence))
nextCallback += 1
pending.enqueue(p)
```

每条 `SourceRecord` 进入处理路径时绑定一个闭包 `val markDone = () => { callback.remaining -= 1 }`。普通组在 `flushStagedGroups()` 批量写入 `pekko_capture_log` 返回序号后调用 `onCovered()` 递减 `remaining`；跨回调标记或半组则在后续回调闭合它的那一刻才回调旧 `Pending` 的 `done()`。最后，确认函数只看队头（[`SharedMySQLCapture.scala:652-662`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala)）：

```scala
private def acknowledgeCoveredCallbacks(): Unit = {
  while (pending.headOption.exists(_.remaining == 0)) {
    val ready = pending.head
    assertOwner()
    val ack = store.coverSequence(ready.offset, ready.references.toVector)
    ready.handle.markProcessedAndFinished()
    confirmedAckSequence = ack
    pending.dequeue()
  }
}
```

用一段双回调交错时序看它的作用：

```text
Callback #0: 含普通行 r1 + 控制标记 SUBSCRIBE(tx=T99, 尚未收到 END)
  └─ r1 写入 L(seq=10), p0.remaining 从 2 减为 1 → 队头 remaining != 0, 停止推进!

Callback #1: 含事务 END(tx=T99) + 普通行 r2
  ├─ END 闭合 T99 控制标记, 写入 BARRIER(seq=11), 触发 p0 的 done() → p0.remaining 变为 0!
  ├─ r2 写入 L(seq=12), p1.remaining 变为 0
  └─ acknowledgeCoveredCallbacks():
       1) p0 出队: 写 ACK(seq=13, refs=[10,11]) → 调 h0.markProcessedAndFinished()
       2) p1 出队: 写 ACK(seq=14, parent=13, refs=[12]) → 调 h1.markProcessedAndFinished()
```

可以看到两件事：第一，只要 `pending.size < 8` 且驻留字节 `<= 16 MiB` 的硬上限没超，挂起的未闭合事件不会阻塞下一批回调进来完成配对；第二，Debezium 的位点确认永远严格对齐已经落入 `L` 的连续前缀，绝不会出现“位点推过去了，跨批半组却丢在内存里”的空洞。

### 3.3 四个生产治理边界：配额熔断联动、单表解码隔离罩、`HEARTBEAT` 新鲜度信标与动态 QoS / 自动入流

把日志 `L` 垫在中间后，生产多租户治理还补齐了四道关键防线：

1. **慢表积压熔断与远端联动（`per-table-max-log-bytes`）**：`CdcCaptureRuntime` 周期性调用 `store.overQuotaSubscriptions(perTableMaxBytes)`，一旦发现某个 `subscription_id` 积压超过单表配额（默认 `128 MiB`），不仅对该订阅写入 `STOP` 围栏并将控制表置为 `PAUSED`，还会立即通过 `TableCdcSharding` 向远端 Worker 投递 `RemotePause("PER_TABLE_LOG_QUOTA_EXCEEDED")`，确保故障 `TableActor` 即刻停机释放资源。
2. **捕获端单表解码故障隔离罩（Per-Table Decode Quarantine）**：`MySQLSourceRecordDecoder` 原生覆盖 `ENUM / SET / YEAR / BIT(n)` 等全量类型；即便某张订阅表遭遇非预期脏记录解码异常，`SharedCaptureCallbackRouter` 也仅将该单表隔离置为 `PAUSED(DECODE_FAILURE)`，绝不击穿同实例其余百张健康表共享的 Binlog 连接。
3. **源库闲时 `WAKE` 脉冲与内联 `HEARTBEAT` 新鲜度 SLA 水位（`P6`）**：启动期通过 `wake:<captureId>` 激发最小事务越过 `ackFloor`；进入稳态后，[`WormholeHeartbeatDatamarker.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/telemetry/WormholeHeartbeatDatamarker.scala) 每 `5s` 向 `pekko_capture_control` 写入不可变 `HEARTBEAT(sourceEpochMs)` 信标，随物理 Binlog / PostgreSQL WAL 流回捕获回调并导出 `cdc_replication_freshness_lag_ms{capture_id}`——**哪怕业务表凌晨零写入且冷表处于钝化态（零唤醒），也能实时给出毫秒级物理复制新鲜度证明**。
4. **三级无锁 CRDT QoS 热限流（`P1`）与库级正则自动建表入流（`P2`）**：运维可通过 `PUT /api/v1/cdc-qos/{scope}` 动态下发 `task:<id> -> capture:<id> -> global` 三级无锁纳米令牌桶策略（经 Pekko Distributed Data `LWWMap` 秒级广播至全体 Worker，快照侧用虚拟线程友好的 `parkNanos`，流侧用 `pattern.after` 零阻塞反压），并通过 `POST /api/v1/cdc-auto-routes` 配置库级正则路由，异步旁路结合 `CdcColumnProjection` 在 MySQL / PostgreSQL 目标端幂等执行 `CREATE TABLE IF NOT EXISTS` 后零停机自动入流。

---

## 4 执行侧内核：四层粒度嵌套与阻塞资源隔离

转到 `pekko-cdc-worker` 一侧，设计的核心是把“表的数量”从“线程和连接的数量”上彻底剥离。整套结构从粗到细由四层嵌套组成：

```text
控制表 CdcTaskStore (N = 数十万行)               ← 仅占 MySQL B+Tree 索引页，JVM 堆内 0 字节
  └── 分片实体 TableActor (S_warm = 近期活跃表)   ← 纯异步状态机 + 串行邮箱，空闲 30m 自动 Passivate
        └── 流管线 TableCdcGraph (每表 mapAsync(1)) ← 驱动单个 CdcCapturedBatch (默认 128 组/批)
              └── 阻塞池 cdc-graph-blocking + HikariCP ← 固定线程数与按角色隔离连接池，全节点共享
```

### 4.1 `TableActor` 只管状态转移，绝不碰 JDBC

在 `ShardedCdcWorkerService.scala:64-98` 中，`TableCdcSharding` 按 `taskId` 将活跃表均匀哈希到集群所有 Worker 节点上。翻开 `TableActor.scala`，你会发现整个 440 多行的状态机里没有任何一个 `java.sql.Connection` 引用，也没有一处 `Await.result`——所有耗时动作全部通过 `context.pipeToSelf` 投递给异步 Future，Actor 本身只在微秒级内完成状态切换：

- **瞬态故障退避重连**：当收到流异常 `StreamCompleted(Left(reason))` 时，`handleFailureOrRetry`（[`TableActor.scala:124-151`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala)）调用 `ExecutionFailure.classifyMessage(reason)` 做错误分类。若是连接闪断、死锁回滚、`CommitUnknown` 等可重试错误（`ExecutionFailure.Retryable`），Actor 在内部启动退避定时器 `min(30L, 1L << min(attempt - 1, 5))`（1s、2s、4s……最高 30s，最多 8 次），到点自动拉起恢复；
- **非兼容错误原地冻结**：若是字段窄化/删列（`schema_incompatible`）、账本冲突（`protocol_conflict`）或重试预算耗尽，立即调用 `onPermanentPause` 将控制表置为 `PAUSED`（自动抹除异常栈里的数据库密码），当前表停机待命，同节点的其他 `TableActor` 毫发无损；
- **空闲钝化（Passivation）**：处于 `Idle` 状态的实体自动挂载 `IdleTimeout`（默认 30 分钟，`TableActor.scala:220-226`），到期向 Shard 发送 `ClusterSharding.Passivate(context.self)` 优雅停止，把长期不动的表从堆内存里彻底清退。

### 4.2 阻塞线程池与七角色连接池隔离

真正干重活的 SQL 操作落在哪里？打开 `CdcBootstrapKernel.scala:33-43`：

```scala
private val graphBlockingExecutor = Executors.newFixedThreadPool(
  math.max(8, settings.limits.snapshotSteps + settings.limits.tailSteps),
  new ThreadFactory { ... }) // 线程名: cdc-graph-blocking-1..N
private val graphBlockingEc: ExecutionContext =
  ExecutionContext.fromExecutorService(graphBlockingExecutor)
```

不管是全量阶段的 `runBootstrapUntilStreaming`、跨节点分片扫描 `executeSnapshotChunk`，还是实时流 `TableCdcGraph` 里的 `schemaEvolver.ensureSchema` 与 `sink.commit`，全部显式绑定在 `graphBlockingEc` 上运行，绝不挤占 Pekko 默认 Actor Dispatcher 的一毫秒时间片。

同样地，数据库连接如果全塞进同一个连接池，几张大表并发拉取全量快照就会把状态库写进度或控制面 HTTP 查询的连接全部借光，引发连接池饥饿死锁。因此 `CdcJdbcConnections`（[`CdcJdbcConnections.scala:10-53`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcJdbcConnections.scala)）与 `CdcRuntime` 以 `(role, jdbcUrl, username)` 为键，在 `CdcConnectionPool` 中拆出了职责严格隔离的独立 HikariCP 连接池：`source`（源表快照读）、`source-observer`（源端会话排空观察）、`state`（状态与目标写入）、`capture-log`（`L` 表读取）、`material`（窗口封存页）、`journal`（持久化校验）以及 `control`（Worker 控制面巡检与 API）。

### 4.3 一个极易踩中的生命周期坑：同 `persistenceId` 的双活交接

在实现“先跑完 `BootstrapRunner` 全量转流，再交给 `TableCdcGraph` 持续消费”这两阶段衔接时，我们在逐行审计代码时曾抓到一个非常隐蔽的 Actor 泄漏与双活隐患。

每张表的持久化进度存放在 `BootstrapJournal`（基于 Pekko Persistence `EventSourcedBehavior`，`persistenceId = "bootstrap-v1-" + captureId + "-" + taskId`）中。`CdcTableSessionFactory.create` 每次组装会话都会通过 `system.systemActorOf` 拉起一个 `BootstrapJournal` 实例。
- 全量初始化阶段，`CdcBootstrapKernel.runBootstrapUntilStreaming` 调用一次 `create` 拉起 `journal_1`，把状态一直推到 `STREAMING`；
- 紧接着，`TableActor` 进入流阶段，调用 `kernel.tableGraphFor` **第二次**调用 `create`，用**完全相同的 `persistenceId`** 拉起 `journal_2`！

如果 `runBootstrapUntilStreaming` 结束时没有销毁 `journal_1`，或者 `TableCdcGraph` 流停止/钝化时没有销毁 `journal_2`，`/system` 守护树下就会同时存活多个指向同一 `persistenceId` 的事件溯源 Actor——不仅随重连/钝化持续泄漏内存，还会破坏事件溯源的单写者假设。

修复后的交接边界在 [`CdcBootstrapKernel.scala:60-72, 118-206`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala) 与 [`TableCdcGraph.scala:84-126`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) 中写得很死：
1. `runBootstrapUntilStreaming` 在 `try ... finally` 块末尾立即向临时日志 Actor 发送 `session.journal ! BootstrapJournal.Stop`，确保函数返回前旧实例已退出；
2. `TableCdcGraph` 接收幂等关闭钩子 `onClosed`（通过 `AtomicBoolean` 保证无论流正常结束、`materializeRecovered` 恢复失败还是异常中止都恰好触发一次），在流终止瞬间销毁常驻 `BootstrapJournal` 并扣减 Worker 活跃实体计数 `activeLocalEntities`。

### 4.4 跨角色 Artery 控制协议与非唤醒式 Typed Actor 内省（`InspectActor`）

既然 `pekko-cdc-worker` 彻底剔除了 `pekko-http`，把全局 REST API 与 `/ui` 控制台统一收口在 `pekko-cdc-capture` 上，那么当用户在控制台点击某张表的 `Pause` / `Resume` / `Resync`，或者点开 `Pekko Actor & Mailbox` 页签查看远端 Worker 堆内的实时 Actor 细节时，跨节点通信是怎么闭环的？

答案就在 [`TablePushProtocol.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/TablePushProtocol.scala) 与 [`CdcCaptureControlService.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcCaptureControlService.scala) 中：

1. **只启动 Sharding Proxy、不承载实体**：`pekko-cdc-capture` 节点在加入集群时以 Proxy 模式绑定 `EntityTypeKey[TablePushProtocol.Command]("pekko-cdc-table")`（因为 `role=worker` 限制了实体只会实例化在 Worker Pod 上）。控制面拿到 `sharding.entityRefFor(TableEntityKey, taskId)` 后，即可通过 Artery TCP 直接向目标表所在的 Worker 分片投递 `WakeStart`、`RemotePause`、`RemoteResume` 或 `RemoteStop`；同时最老 Worker 节点上的 `ClusterSingleton`（`ShardedTaskActivator`）每 30 秒做一次目录对账兜底，防止网络闪断漏掉瞬时唤醒消息。
2. **非唤醒式实时内省（Zero-Wake Introspection）**：这是分片 Actor 系统做监控面板时最容易踩中的一个反模式——**如果你直接调用 `sharding.entityRefFor(key, coldTaskId).ask(InspectActor)` 去查询一张已经 `Passivate` 钝化的冷表，Cluster Sharding 会以为有业务消息到达，当场把这张冷表重新实例化拉回 JVM 堆内存！**  
   一旦前端页面轮询查看几十张冷表，“零堆驻留”的设计就会被监控探针自己亲手破坏。为此，`CdcCaptureControlService.inspectTableActor` 执行严格的两步法：
   - **先查分片路由表**：向 `ShardRegion` 查询 `GetClusterShardingStats`，在内存快照里核对该 `taskId` 当前是否真正驻留在某个 `Shard` 的活跃实体集合中。若不在其中，立即直接组装 `materialized = false, behaviorState = "Passivated (0 JVM Heap)"` 返回前端，**绝不向 `EntityRef` 发送任何消息**；
   - **仅对热实体发 `InspectActor`**：确认该表当前处于堆内热态后，才经 Artery TCP 发送 `InspectActor(replyTo)`，由远端 `TableActor` 实时采集其序列化全路径（从 `ActorPath.toSerializationFormat` 提取真实实例 `#UID`，零反射、零 `private[pekko]` 内部 API 依赖）、当前行为状态（`Idle / Bootstrapping / StreamingActive / BackoffWaiting`）、Dispatcher、剩余钝化倒计时（`30m - idleMs`）、Artery 直推字节与批次计数，以及底层子 Actor 监管树（`BootstrapJournal` + `TableCdcGraph KillSwitch`）：

![Pekko CDC 跨节点实时 Typed Actor 内省与监管树视图](../../assets/ui-actor-introspection.png)

---

## 5 三个需要辨析的概念

最后把工程讨论中最容易混用的三组概念单独拎出来对齐：

1. **`TableActor` 数量 $\neq$ 工作线程数**  
   `TableActor` 只是一个几百字节的内存状态对象，成百上千个处于等待推送或退避定时的 `TableActor` 并不占用任何 OS 线程；真正消耗线程和数据库连接的是正在执行某一个 `CdcCapturedBatch` 落库的 `cdc-graph-blocking` 任务，其并发上限由 `snapshotSteps + tailSteps` 硬封顶。
2. **目录表规模 $N$ $\neq$ 活跃分片规模**  
   在本地基准测试中，向 `CdcTaskStore` 灌入 700,000 条任务目录并做 7,000 页索引遍历，不启动任何一个 `TableActor`；在 10,000 张注册表只激活 20 张热表的分片测试中，9,980 张冷表在 JVM 内对应 0 个 Actor 实例。但必须实事求是地说明：这证明的是“冷目录与执行资源解耦”，不代表单实例 70 万张物理表同时高频写入时的吞吐容量。而且这个 `9,980 / 10,000` 仅在受控 JVM 套件里验证过；实机 footprint 的并发上限只有 `6` 张表，无法进入一万张表的可比状态（见[第五篇](05-pekko-vs-flink-cdc.md) §3.1b）。
3. **本地 `Connection.close()` 返回 $\neq$ 源端事务已结束**  
   在连接池或网络异常切点下，客户端调用 `close()` 返回只能说明本地 Socket 或池句柄已归还；在我们的真实故障注入记录中，曾观察到客户端连接列表已清空后的 5 秒窗口内，MySQL 服务端 `innodb_trx` 里仍残留一条正在异步回滚的未归属事务。这也是 `SharedMySQLCapture` 在受管关闭时坚持通过 `CaptureReleaseGuard` 独立观察服务端会话排空、无法确认时宁可标为 `ReleaseUnknown` 也不盲目放行新实例接管的原因。

---

## 小结

第一篇把常驻 CDC 的骨架立了起来：捕获端靠 `LocalCaptureDomains` 的租约 + `GET_LOCK` 守住单源单写者，靠 `pending` 前缀屏障把源端位点推进与下游慢表彻底解耦；执行端靠 `TableActor` 管住单表状态与故障隔离，把阻塞 SQL 关进有界线程池与角色连接池。

骨架拆开之后，数据不再是在同一个线程调用栈里从头跑到尾了。下一篇我们跟着一条具体的 `UPDATE` 语句钻进数据面内核，看它怎么跨回调组装成事件组、怎么穿过双路队列，并在没有跨库 XA 的条件下完成精确落库——见[第二篇：一条行变更的内核生命周期](02-source-and-recovery-contract.md)。
