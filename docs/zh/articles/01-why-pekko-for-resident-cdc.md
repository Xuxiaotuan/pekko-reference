# Pekko CDC 内核剖析（一）：从连接绑定到分片解耦——多表常驻 CDC 的执行模型与资源边界

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

本文拆解多表常驻 MySQL CDC 的顶层执行模型：当一个源 MySQL 实例下登记了数万至数十万张目录表，运行期随时需要在线新增、暂停、重建或退订同步表时，源端 Binlog 连接、内存缓冲队列、分片 Actor 实体与阻塞式 JDBC 连接池这四类物理资源应该怎样解耦与编排。

## 0 结论

一套面向多租户或分库分表环境的常驻 CDC 引擎，首先要回答两个架构问题：**源库只有一份按事务提交顺序落盘的物理 Binlog 流，怎么喂给几千张消费速度与健康度悬殊的下游表；控制面登记了数万张表，怎么让 JVM 堆内存与数据库连接开销只跟着“此刻真有变更的表”走。**

传统静态管道绑定（每表独占一条 Source→Sink 连接，或把所有表绑进同一个内存反压算子图）与本文的分片解耦模型，在四个核心维度上的工程边界如下：

| 架构判据 | 静态管道 / 内存直连反压模型 | 本文分片解耦模型（Pekko-Native CDC v2 `b33fd88`） |
|---|---|---|
| **源端连接与订阅表数 $S$ 的关系** | 每表独立 Reader 时为 $O(S)$ 连接风暴；单流共享内存队列时为 $O(1)$ 但全表共命运 | 按源实例 `captureId` 独立竞选，每个捕获域恒定 **1 条** Binlog Dump 连接（备节点热连接池待命） |
| **慢表或毒丸 DDL 的爆炸半径** | 下游单表锁等待或抛异常填满内存队列后反向阻塞 Reader，或触发连通 Region 重启波及同作业表 | 捕获端写完持久日志 `L` 即推进前缀位点；慢表超 `128 MiB` 独立配额熔断，毒丸表原地 `PAUSED`，其余表 `0` 重启 |
| **冷表驻留开销与唤醒路径** | 纳入作业拓扑的表在 Enumerator、Schema 表与算子状态中持续占驻堆内存 | 目录表仅存 MySQL B+Tree 索引；`TableActor` 空闲自动 `Passivate`（`0 B` 堆内存），冷唤醒经 `initialPushed` 预置直推帧实现 **`0` 状态库空轮询** |
| **阻塞式 JDBC 与事件驱动线程关系** | 若在状态机回调内同步执行 SQL，少量慢表超时即可耗尽核心调度线程导致集群心跳脱网 | `TableActor` 9 态纯函数 FSM 零 JDBC 引用；全量扫描、异步会话创建与目标落库全部隔离在定长阻塞池与角色连接池 |

整套执行模型由四层不同数量级的结构嵌套而成：
- **持久目录层（`CdcTaskStore`）**——规模为总登记表数 $N$（可达 $10^4 \sim 10^5$ 级），静默存放在状态库 `pekko_cdc_tasks_v1` 索引页中，JVM 堆内零实例；
- **捕获域竞选层（`LocalCaptureDomains` + `SharedMySQLCapture`）**——规模为源 MySQL 实例数 $R$，以租约纪元围栏 + 类 InnoDB `Link_buf` 的 `Pending` 回调前缀屏障将物理 Binlog 转存为单调序号共享日志 `L`；
- **表级分片状态机层（`TableActor`）**——规模为近期有流量的温热订阅表 $S_{\text{warm}}$，串行化单表初始化、异步建流、指数退避与空闲钝化，自身绝不执行一行阻塞 SQL；
- **有界阻塞执行层（`cdc-graph-blocking` + 七角色 HikariCP 池）**——规模为固定物理线程与连接预算 $W$，所有活跃表的快照分页读取、会话元数据装配与目标库事务提交共享这组受控槽位。

下文按五节展开：第 1 节剖析静态管道在万表稀疏常驻下的三个结构性失配点；第 2 节摊开两类集群角色、三条运行通路与 `D / L / J / T` 四个状态域全景；第 3 节进入 `SharedMySQLCapture` 源码拆解租约互斥与 `Pending` 前缀确认屏障；第 4 节进入 Worker 侧拆解 `TableActor` 异步物化、连接池角色隔离、同 `persistenceId` 交接与零唤醒内省；第 5 节复盘我们在 K8s 实机冲刺万表冷启动与千表并发冷唤醒时踩穿并根治的三场真实生产战役。

---

## 1 静态管道模型：成立前提与万表稀疏常驻下的三个失配点

在数据同步工具的演进中，主流执行模型大体分两条路线：要么像早期单表同步器那样“一张表拉起一条独立拉取管道”，要么像流计算作业那样“一个共享 Reader 拉出所有表变更，经内存队列分发给下游 Sink，依靠反压（Backpressure）调节源端流速”。

当**同步表数量较少（几十张以内）、表集合相对静态、且下游写入延迟均匀**时，内存直连加反压无疑是最简洁高效的设计：中间零持久化落盘中转，单表峰值吞吐只受网卡与目标库限制。

然而一旦进入**多租户 SaaS 实例或大型分表库上的常驻同步服务**——例如单实例存在上万张表、遵从明显的二八偏斜（同一分钟内仅少数热表高频写入，绝大多数表处于静默冷态，偶发批量任务同时唤醒上千张表），业务方每天高频调用 API 动态加表、暂停排障或对单表发起 `Resync` 重建——上述三个前提同时失效，静态模型会在三个位置正面撞墙。

### 1.1 源端 Binlog 读取放大 vs 队头阻塞（Head-of-Line Blocking）的二难

MySQL 主库的 Binlog 按事务提交顺序顺序追加在同一组物理文件中。如果为 $S = 1,000$ 张订阅表各开一个嵌入式 Debezium Reader，源库就要同时维护 1,000 个 `Binlog Dump` 线程，把同一份物理 Binlog 从磁盘/页缓存重复扫 1,000 遍、序列化发往网卡 1,000 遍——业务还没写满，源库 CPU 和出向带宽就先被同步器自己打穿了。

反过来，如果让 1,000 张表共用同一个 Reader，通过内存有界队列分发给各表 Sink：

```text
MySQL Binlog ──► Shared Reader ──┬──► Queue(orders_01) ──► Sink 1 (正常, 2ms/batch)
                                 ├──► Queue(orders_02) ──► Sink 2 (目标表锁等待 / 删列 DDL 报错卡死)
                                 └──► Queue(orders_1000) ► Sink 1000 (正常)
```

只要 `orders_02` 因为目标端长事务锁等待、唯一键脏数据冲突或上游执行了一次非兼容 `DROP COLUMN` 而停摆，它的内存队列在几秒内就会塞满。此时共享 Reader 陷入无解二难：
- **若阻塞等待 `orders_02`**：Reader 停止从 Debezium 队列取数，其余 999 张完全健康的表立刻陪绑断流；
- **若丢弃 `orders_02` 的内存事件继续往前跑**：等半小时后 DBA 修好 `orders_02` 目标表点击恢复时，共享 Reader 的全局 Binlog 位点早已往前推进了数 GB；要想不丢 `orders_02` 那半小时的变更，要么把整个共享 Reader 回滚重扫，要么单独为 `orders_02` 临时拉起一条追赶 Dump 连接——在多表相继抖动时瞬间退化回连接风暴。

### 1.2 目录表规模 $N$ 与运行时内存驻留 $A(t)$ 的耦合失配

在真实万表目录中，常态分布往往是“已注册订阅 `10,000` 张表，当前活跃写入的只有几十张”。如果每张已订阅表都在 JVM 堆内常驻完整的列元数据映射、反序列化缓冲、JDBC 预编译句柄和固定间隔轮询定时器，集群常驻内存与后台状态库查询开销就会与总订阅数 $S$ 呈线性增长 $O(S)$，而不是与实际干活的活跃表数 $A(t)$ 成正比 $O(A(t))$。更棘手的是，在作业级静态拓扑中动态接进一张带存量数据的 `orders_06`，往往意味着取消并重提作业（或打 Savepoint 重启），直接造成正在同步的旧表出现十余秒的写入停顿窗口。

### 1.3 阻塞式 JDBC 与事件驱动 Actor 线程模型的冲突

高并发 Actor 运行时（Pekko Cluster / Artery TCP）依赖少量与 CPU 核数匹配的 ForkJoin 核心线程非阻塞地调度成千上万个轻量级实体。而 MySQL 数据同步恰恰重度依赖同步阻塞式 JDBC 调用（`ResultSet.next()`、`PreparedStatement.executeUpdate()`、`Connection.commit()`）。一旦在 Actor 消息处理循环内部直接借连接跑 SQL，哪怕只有 8 张慢表撞上网络抖动或行锁等待（`socketTimeout = 30s`），整个节点的默认 Dispatcher 线程就会被悉数挂起，连 Pekko 集群故障检测心跳（Phi Accrual Failure Detector）和 Sharding 协调消息都发不出去，引发节点假死脱网与分片雪崩漂移。

这三个失配点共同推导出本系统的两条第一性架构公理：
1. **捕获端与消费端之间必须垫入一层可按订阅独立寻址、配额熔断与分区淘汰的持久化共享日志 `L`，彻底斩断慢表向源端 Binlog 的反压链**；
2. **消费端必须将“表的生命周期状态机（`TableActor`）”与“执行阻塞 SQL 的物理线程/连接池”彻底拆入两套正交解耦的资源池，并让闲置表自动从 JVM 堆卸载（`Passivate`）**。

---

## 2 Pekko CDC 整体架构：两类角色节点、三条运行通路与四个状态域

### 2.1 物理部署拓扑与编译级隔离的两类角色

生产运行时由共享同一个 Pekko Cluster（Artery TCP `:2551`）但按节点角色（`role=capture` / `role=worker`）与运行期 Classpath 物理隔离的两类无状态容器组成，外接源 MySQL、状态 MySQL 与目标 MySQL：

![Pekko CDC 分布式 Actor 分片架构与 D/L/J/T 四状态域](../../assets/arch-overview.svg)

在 `bigdata-lab` Kubernetes 集群（`2 Capture + 2 Worker`）上，内置运行时控制台（`:8080/ui`）直接将这两类角色 Pod、分片分布与钝化冷表池呈现为实时拓扑图：

![Pekko CDC 集群物理 Pod 与 Actor 分片驻留实时控制台](../../assets/ui-cluster-topology.png)

两类进程的职责边界切分得极其干净：
- **`pekko-cdc-capture`（单源捕获与全局控制面集群，入口 [`CaptureMain.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureMain.scala)，`role=capture`）**：全仓**唯一**携带 `io.debezium` 与 `pekko-http` 依赖的角色。每个 Capture Pod 本地启动 [`LocalCaptureDomains.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) 竞争状态库租约行，胜出的唯一活跃 owner 开启单条源端 Binlog 连接，经 `Pending` 前缀屏障组装事件组写入可插拔共享日志 `L`（兼容 `state-mysql` 或原生 3 副本顺序段 WAL `pekko-wal`），同步录帧进 `128 MiB` [`CaptureRingBuffer.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ring/CaptureRingBuffer.scala) 并经定制零拷贝二进制序列化器 [`CdcBinaryWireSerializer.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala)（ID `20261214`）向活跃 Worker 直推 `PushCapturedGroups`；对外部运维统一提供 REST API、双层 Actor 控制台（`/ui`）、同切点在线对账接口（`/verify`）、v2 状态端点（`/api/v1/cdc-v2/status`）与聚合 Prometheus `/metrics`。**Capture 进程绝不执行任何目标业务表 DML，也不参与任何全量快照分页读取。**
- **`pekko-cdc-worker`（无头部纯计算分片集群，入口 [`WorkerMain.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/WorkerMain.scala)，`role=worker`）**：运行期 **零 `io.debezium` JAR、零 `pekko-http` JAR**。集群通过 `ShardedTaskActivator` / 分片守护 [`ShardedDaemonTaskActivator.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/ShardedDaemonTaskActivator.scala) 巡检待处理任务，可选挂载 [`HotShardLoadBalancer.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/HotShardLoadBalancer.scala) 依据心跳 `rows/s` 动态再均衡热点分片；配合来自 Capture 的 Artery 二进制直推消息，在 100 个哈希分片（[`TableCdcSharding.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcSharding.scala)）上按需实例化 [`TableActor.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala)，并在每个 Worker Pod 上通过 Pekko `Receptionist` 注册 [`SnapshotChunkWorker.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotChunkWorker.scala) 与 [`SnapshotWorkPullingCoordinator.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotWorkPullingCoordinator.scala) 组成跨节点无锁快照算力池。
- **5 模块无环编译边界与集中开关**：代码仓按 **`common`**（纯模型、`CdcV2FeatureFlags` 统一开关、纯 `cdc.spi`、Journal、Cluster Wire/DData）→ **`storage`**（`sharedlog` MySQL/WAL 实现、`control` 目录存储、`verify` 在线对账）→ **`capture` / `worker` / `iceberg`** 五模块单向无环隔离，通过 `CdcNodeTelemetrySink` 与解耦后的 `SourceCaptureEngine` 彻底消灭隐性包循环依赖。

### 2.2 三条核心运行通路

围绕一张 MySQL 业务表（如在线接入的 `orders_06`）的完整生命周期，控制指令与行变更沿着三条互不阻塞的通路运转：

1. **控制与按需驻留通路（冷热解耦）**：调用批量或单表注册 API 后，[`CdcTaskStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStore.scala) 在状态库写入任务目录行；控制面绝不会一次性在堆内拉起一万个 Actor，而是按准入并发预算与窄列水位差异（`last_group_seq > observed_floor`）按需唤醒有活干的 `TableActor`。进入稳态后若该表长期无写入，空闲定时器到期即触发 `ClusterSharding.Passivate` 将 Actor 从 JVM 堆彻底清退回 `0 B`；下次该表再来一条 Binlog 变更，Capture 的 Artery 直推消息本身就会自动重新唤醒该 `TableActor` 并预置首帧直推消费。
2. **跨节点无锁全量转流通路（`B -> Chunks -> F`）**：新表启动时，`TableActor` 驱动 [`BootstrapRunner.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunner.scala) 先在源端控制表打入订阅起点 `B`（批量接入时合并为 `SUBSCRIBE_BATCH` 单标记）；若探测源表为空表则直接走 **`F = B` 零行快路** 秒级切入 `STREAMING`；非空大表则由 `SnapshotChunkWorker` 跨集群多个 Worker Pod 按短事务 `CONSISTENT SNAPSHOT` 流式分页直写目标表，切片落完后打下终点 `F`（批量合并为 `F_BATCH`），顺序回放 `L(B, F]` 内的 `FULL` 行镜像抹平所有切片读视图时间差（第四篇详述）。
3. **双路增量数据通路（Artery 热推 + 持久日志 `L` 冷拉）**：进入 `STREAMING` 后，`SharedMySQLCapture` 每在状态库提交一批 `GROUP` 帧，立即通过 Artery TCP 将携带 `prevSubscriptionSeq` 单向链表指针的压缩帧直推至目标 `TableActor`。在修复了冷唤醒 `.run()` 与 `unstashAll` 时序倒置后（见下文 §5.3），**无论是常驻热表还是刚从钝化态冷唤醒的千表突发，Artery 快路均实现 `1,000 / 1,000` 零查库直推命中**；一旦遭遇网络丢包、分片漂移或长暂停积压导致前驱指针断链，消费端 `CaptureBatchStage` 无需任何分布式锁，一行 `queue.clear()` 即可无缝回退至 `CapturedLogReader` 查 `L` 表补齐缺口（第二篇详述）。

### 2.3 四个持久状态域（`D / L / J / T`）

拆掉横跨多表的全局 Checkpoint Barrier 后，系统将端到端精确恢复拆解为四个职责正交的持久状态域，在恢复时遵循单向不可逆演进契约 $T \prec J \prec L \prec D$：

| 状态域 | 物理存储表（全部位于 MySQL InnoDB） | 唯一写入主体 | 守护的核心协议事实 | 核心源码归属 |
|---|---|---|---|---|
| **`D`** | 状态库 Debezium Offset 表 + `pekko_capture_ack_checkpoints_v1` | `SharedMySQLCapture` | 源端物理 Binlog 已安全落入 `L` 且通过父子哈希链校验的连续前缀位点与折叠锚点 | `capture/` (`cdc.capture.mysql`) + `storage/` (`cdc.sharedlog.ack`) |
| **`L`** | 默认状态库 `pekko_capture_log`（`RANGE (seq)` 分区）+ `pekko_capture_log_pinned` + `pekko_capture_subscriptions`（含 `last_group_seq`）+ `pekko_capture_consumers_v1`；或 v2 **`pekko-wal`** 顺序段文件 + `128 MiB` `CaptureRingBuffer` | Capture 追加帧 / Worker 推进消费水位 | 全局单调 `seq` 组织的不可变事件流（`GROUP / BARRIER / SCHEMA / ACK`）、订阅最新组序号与 $O(1)$ 分区/WAL 段淘汰安全下界 | `storage/` (`cdc.sharedlog.{store,wal,ring,client}`) |
| **`J`** | 状态库 Pekko Persistence `event_journal` + `snapshot`（或 v2 `DurableState` 单行覆盖表 `durable_state`）及任务投影 `pekko_cdc_tasks_v1` | 单表 `BootstrapJournal` / `DurableStateBootstrapJournal` | 每张表独立的生命周期相位（`SCANNING / REPLAYING / STREAMING`）与重启回扫起点 `deltaAfter` | `common/` (`cdc.journal`) + `storage/` (`cdc.control`) + `worker/` (`cdc.worker.stream`) |
| **`T`** | 目标库业务表 + `pekko_sync_cdc_group_ledger` + `pekko_sync_cdc_ledger_floor` + `pekko_sync_cdc_ledger_positions` + `pekko_bootstrap_targets` | `MySQLCdcApplyEngine` | 目标业务行数据、同事务原子提交的 64 字节 SHA-256 幂等收据、双条件裁剪水位围栏与生效 `schema_id` | `worker/` (`cdc.worker.sink.mysql`、`cdc.worker.bootstrap`) |

---

## 3 捕获侧内核：`SharedMySQLCapture` 的租约纪元互斥与 `Pending` 前缀屏障

### 3.1 本地租约竞选、纪元围栏（`FencedJdbc`）与 `GET_LOCK` 快速旁路

为什么捕获侧不用 Pekko Cluster Sharding 托管 `CaptureDomainActor`，而是改为在**每个** Capture Pod 上运行本地 [`LocalCaptureDomains.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) 竞争状态库租约？

这是实机故障注入教给我们的关键一课：若用 Cluster Sharding 托管单活跃捕获实体，备副本 Pod 上平时既没有 Actor 实例也没有预热好的数据库连接池；当主 Capture Pod 被 `SIGKILL` 强杀时，必须先等集群 Gossip 协议判定旧成员不可达并移除（仅这一步就不受业务代码控制，固定耗时数秒），新节点才能开始创建 Actor。

改为双副本对等本地竞选后：
1. **备节点热连接池待命 + `200 ms` 租约探针**：主备 Pod 均预先初始化状态库连接池，备节点按 [`HandoffRetryPolicy.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/HandoffRetryPolicy.scala) 轮询 `pekko_capture_leases`（租约 TTL `2 s`，主节点每 `500 ms` 续租一次；交接窗口前 15 次按 `200 ms` 密集探测，稳态回落 `2 s`）。需要注意一个真实的 MySQL 内核细节：**`IS_USED_LOCK` 测不出被 `SIGKILL` 强杀的旧客户端**——在我们的 K8s 混沌实验中，主 Pod 容器进程消失 51 秒后，MySQL 服务端线程仍未收到 TCP RST、会话级 `GET_LOCK` 依然挂在旧连接上！因此**租约 TTL 过期才是接管的唯一权威判据**，`GET_LOCK` 只作为优雅滚动时的快速释放信号。
2. **纪元围栏连接（`FencedJdbc`）与防自激 UUID 校验**：新 owner 赢得租约后递增 `lease_epoch`，所有写入状态库 `L` 的事务均通过 [`FencedJdbc.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/FencedJdbc.scala) 在事务内校验当前 `owner` 与 `epoch` 未被抢占——即便旧主节点遭遇长达数秒的 JVM Full GC 停顿后醒来，其残留在途 SQL 也会因纪元失配被状态库当场拒绝回滚，从根上杜绝双写脑裂。同时启动时强制执行源库与状态库实例隔离核验（[`SharedMySQLCapture.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala)）：

```scala
// SharedMySQLCapture.scala —— 防止事务元数据自激死循环
val stateUuid = query(owner, "SELECT @@server_uuid").head
require(
  stateUuid != sourceUuid,
  "capture state must use a different MySQL instance: transaction metadata feedback"
)
```

为什么必须禁止状态库与源库共用同一个 MySQL 实例？因为捕获器开启了 Debezium `provide.transaction.metadata = true` 以捕获事务提交边界 `END`；一旦状态库与源库同实例，每次往 `pekko_capture_log` 追加一帧日志本身都会生成一条新 MySQL 事务写进 Binlog，又流回 `SharedMySQLCapture` 触发下一轮日志写入，形成永不停止的元数据自激放大死循环。

实机 K8s 测量把接管链路的四个时间尺度拆得一清二楚：**租约选举本身已是亚秒级**（优雅滚动中位 `514 ms`，`SIGKILL` 强杀 `245 ~ 466 ms`）；加上新 owner 初始化 Store、执行启动锚点校验与拉起嵌入式 Debezium Binlog 连接（`1.5 ~ 2.1 s`），删除主 Capture Pod 后新写入业务行到达目标表的**用户可见 RTO 中位为 `5,308 ms`**（零数据丢失）。

### 3.2 回调前缀确认屏障：为什么它与 InnoDB 8.0 `Link_buf` 完全同构？

熟悉 MySQL 8.0 存储引擎的读者一定对 InnoDB Redo Log 的无锁 `Link_buf` 印象深刻：多个用户线程并发把 `mtr` 拷入 Redo Buffer，拷完的顺序可能乱序（`mtr_1` 和 `mtr_3` 写完了，`mtr_2` 还在拷贝），后台 `log_writer` 只能沿着 `Link_buf` 推进**连续无空洞的最大已就绪前缀**刷盘，绝不能跨过未完成的 `mtr_2` 提前确认 `mtr_3`。

[`SharedCaptureCallbackRouter.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala) 与 `SharedMySQLCapture` 处理 Debezium `handleBatch(records, committer)` 回调面对的正是同一个问题。每次回调交出一批 `SourceRecord` 和一个提交句柄 `CdcBatchCommitHandle`（调用 `markProcessedAndFinished()` 即允许 Debezium 将这批物理位点刷入 `D`）。但在相邻两次回调之间，存在两类天然跨批悬挂事件：
- **控制表围栏标记（`SUBSCRIBE / SUBSCRIBE_BATCH / STOP / LOW / HIGH / F / F_BATCH`）**：必须等到收到所属源端事务的 `END` 元数据记录时才能闭合落盘；
- **主键修改拆包半组（`UPDATE t SET id = 2 WHERE id = 1`）**：Debezium 拆出的 `Delete(id=1)` 可能恰好落在 `Callback #0` 的最后一条，而配对的 `Create(id=2)` 落在 `Callback #1` 的第一条！在 `Create(id=2)` 到达并拼成完整二元组落入 `L` 之前，`Callback #0` 的位点绝不能提前向 `D` 确认。

为此，捕获器维护了一个受双预算硬封顶（`pending.size < 8` 且驻留总字节 `<= 16 MiB`）的 `Pending` 队列：

```scala
// SharedMySQLCapture.scala + SharedCaptureCallbackRouter.scala（核心机制提炼）
require(records.nonEmpty && pending.size < 8, "retained callback budget exceeded")
require(pending.map(_.bytes).sum + bytes <= 16L * 1024 * 1024, "retained callback bytes exceeded")

val p = Pending(
  id         = nextCallback,
  offset     = MySQLDebeziumConnector.cursorValue(records.last),
  handle     = handle,
  remaining  = records.size,
  bytes      = bytes,
  references = mutable.Set(profileSequence)
)
pending.enqueue(p)
```

每条记录进入路由时绑定一个完成计数闭包 `() => p.remaining -= 1`。更有意思的是我们在 `d3bd216` 落地的**单回调单事务原子合并快路（`appendBatchAndCover`）**：
- 在 99% 以上的稳态流量里，单次 Debezium 回调内部没有悬挂的跨批主键半组或未闭合控制标记，队头 `pending.size == 1` 且本批所有 `stagedGroups` 刷入 `L` 后 `p.remaining` 立即归零；
- 早期实现需要向 `state-mysql` 发起**两次**独立事务：先调 `appendBatchWithMeta` 提交 `GROUP` 帧，紧接着在 `acknowledgeCoveredCallbacks()` 里再调 `coverSequence` 锁表提交一条 `ACK` 帧——每次回调双倍 `COMMIT` 往返！
- 现在 `SharedCaptureCallbackRouter` 自动检测 `canFuseSingleCallbackAck`（单回调无悬挂半组且全部记录在本批覆盖），直接走 [`MySQLCaptureStore.appendBatchAndCover`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala#L613-L626)：**在同一个 `state-mysql` 围栏事务里一次性完成 `GROUP` 批量插入、订阅表 `last_group_seq` 推进、密码学 `ACK` 帧追加以及 `pekko_capture_readers` 容量与前沿更新，将捕获侧状态库事务提交次数直接砍半**；而一旦真的遇到跨回调主键半组或跨批事务标记，则无缝退回多回调前缀队列模式：

```text
Callback #0: 含普通行 r1 + 主键更新前半段 pk.d(id=1, newkey=2)
  └─ r1 暂存刷入 L(seq=10), p0.remaining 从 2 减为 1 (pk.d 停在 assembler.half 槽位)
     → 队头 p0.remaining != 0, 前缀屏障扣住 h0 不确认!

Callback #1: 含主键更新后半段 pk.c(id=2, oldkey=1) + 普通行 r2
  ├─ pk.c 与 half 槽位配对成完整二元组 Vector("pk.d", "pk.c") 刷入 L(seq=11)
  │    → 同时递减 p0.remaining (=0) 与 p1.remaining!
  ├─ r2 刷入 L(seq=12), p1.remaining 归零
  └─ acknowledgeCoveredCallbacks() 顺着队头连续出队:
       1) p0: 写 ACK(seq=13, refs=[10,11]) → h0.markProcessedAndFinished()
       2) p1: 写 ACK(seq=14, parent=13, refs=[11,12]) → h1.markProcessedAndFinished()
```

### 3.3 三道多租户生产防线：单表配额熔断、单表解码隔离罩与内联 `HEARTBEAT` 信标

1. **单表日志配额熔断与远端联动（`per-table-max-log-bytes = 128 MiB`）**：[`CdcCaptureRuntime.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CdcCaptureRuntime.scala) 周期检查各订阅在 `L` 中的未回收字节数；一旦某张慢表因目标端长期故障积压超过 `128 MiB`，立即为其打入 `STOP` 围栏、将任务置为 `PAUSED(PER_TABLE_LOG_QUOTA_EXCEEDED)` 并经 Artery 向远端 Worker 发送 `RemotePause` 停机，绝不允许单张慢表把共享状态库磁盘撑爆。
2. **捕获端单表解码隔离罩（Per-Table Decode Quarantine）**：解码器原生覆盖 MySQL 全量列类型（含 `DECIMAL`、`DATETIME(6)`、`BIT(n)`、`ENUM/SET`、无符号 `BIGINT UNSIGNED` 与二进制 `VARBINARY/BLOB`）；即便某张表出现非预期损坏记录，异常也被捕获器按表隔离将该单表转入 `PAUSED(DECODE_FAILURE)`，同实例其余九千多张健康表的 Binlog 流毫秒不顿。
3. **零唤醒物理复制新鲜度信标（[`WormholeHeartbeatDatamarker.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/telemetry/WormholeHeartbeatDatamarker.scala)）**：稳态下每 `5 s` 向源端 `pekko_capture_control` 写入轻量 `HEARTBEAT(sourceEpochMs)` 标记随 Binlog 流回捕获端计算 `cdc_replication_freshness_lag_ms`——哪怕凌晨业务表 0 写入、全体 `TableActor` 已钝化卸载，监控大盘仍能实时证明源端物理复制链路畅通。

---

## 4 执行侧内核：`TableActor` 9 态纯函数状态机与阻塞资源隔离

转到 `pekko-cdc-worker` 一侧，内核的核心纪律只有一句话：**把“十万张表的身份与状态机”留在非阻塞 Actor 层，把“所有会阻塞毫秒以上的 JDBC 操作”全部赶进定长线程池与分角色连接池。**

```text
任务目录 CdcTaskStore (N = 10,000 ~ 700,000 行)    ← 仅占 MySQL B+Tree 索引页，JVM 堆内 0 对象
  └── 分片实体 TableActor (S_warm = 近期有流量表)   ← 9 态纯函数 Behavior + 串行邮箱，空闲自动 Passivate
        ├── 异步物化 createStreamingAsync          ← 查任务定义 / Schema / 建 BootstrapJournal 全在阻塞池完成
        └── 流管线 TableCdcGraph + SubSpan (K=4)   ← 驱动 CdcCapturedBatch，零 Actor 线程阻塞
              └── cdc-graph-blocking + 7 角色连接池 ← 固定物理线程数与角色隔离 HikariCP，全节点共享
```

### 4.1 `TableActor` 9 态纯函数 FSM：零 JDBC 引用与容量退避感知

打开 [`TableActor.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala) 与辅助模块 [`TableActorSupport.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActorSupport.scala)，整个状态机由 `idle`、`awaitingPushAutoRecover`、`initializing`、`catchingUp`、`recovering`、`streaming`、`backoffWaiting`、`paused`、`stopping` 九个不可变函数行为（`Behavior[Command]`）组成，全文件没有任何一个 `java.sql.Connection` 引用，也没有任何一处 `Await.result`：

- **瞬态故障指数退避 vs 容量准入无损等待**：当流管线或恢复异步任务返回失败时，`TableActor` 通过 [`ExecutionFailure.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala) 对错误精确分流。若是死锁 `40001`、网络闪断 `08S01`、`CommitUnknown` 等基础设施抖动，按指数退避（`1s, 2s, 4s ... 30s`，最多 8 次）自愈；若是节点并发初始化槽位已满（`AdmissionBusy` / `isCapacityWait`），则在 `initializing` 与 `recovering` 两态均走**不扣减重试预算**的 `RecoveryRetryTick` 排队等待——这一点在千表同时冷唤醒时至关重要，避免了排队等槽位的正常表被误扣光 8 次重试预算而冤死在 `PAUSED`！
- **破坏性错误零重试原地冻结**：一旦识别出 `schema_incompatible`（如源端删列或字段类型窄化）、`protocol_conflict`（账本摘要篡改）或 `target_owner_conflict`，**0 次重试**直接转入 `PAUSED` 并把脱敏根因落入 `pekko_cdc_tasks_v1.failure_detail`，单表精准停在故障前最后一个干净批次边界上。
- **空闲自动钝化（`Passivate`）**：闲置表到期自动向所属 `Shard` 发送 `ClusterSharding.Passivate(context.self)` 优雅销毁，将 JVM 堆占用归零。

### 4.2 定长阻塞线程池与七角色 HikariCP 连接池物理隔离

如果把快照扫表、读取共享日志 `L`、状态库写 `event_journal` 以及控制面巡检全部塞进同一个数据库连接池，几张大表并发跑全量快照就会瞬间借光所有连接，导致正在提交进度的流任务拿不到状态库连接而触发连接池饥饿死锁（Pool Starvation Deadlock）。

因此 [`CdcBootstrapKernel.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala) 与 [`CdcJdbcConnections.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcJdbcConnections.scala) 做了双重硬隔离：
1. **线程级隔离**：所有阻塞 JDBC 与异步会话构建显式绑定在独立定长池 `cdc-graph-blocking-1..N` 上运行，绝不抢占 Pekko Actor Dispatcher 与 Artery 网络心跳线程的一毫秒时间片；
2. **连接池角色隔离**：以 `(role, jdbcUrl, username)` 为复合键，拆分为七个互不挤占的独立 HikariCP 连接池——`source`（源表快照分页读）、`source-observer`（源端事务排空观察）、`state`（目标业务表与账本写入）、`capture-log`（共享日志 `L` 读取）、`material`（`LOW/HIGH` 窗口封存页）、`journal`（持久化校验）与 `control`（目录巡检与状态投影）。

### 4.3 同 `persistenceId` 的双阶段 Actor 生命周期交接

每张表的持久化进度由基于 Pekko Persistence `EventSourcedBehavior` 的 [`BootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala) 守护（`persistenceId = "bootstrap-v1-" + captureId + "-" + taskId`）。一张新表从全量切入实时流时，会先后经历 `runBootstrapUntilStreaming`（全量阶段拉起 `journal_1`）与 `TableCdcGraph`（流式阶段拉起同一 `persistenceId` 的 `journal_2`）。

如果 `journal_1` 退出未彻底确认就拉起 `journal_2`，或者流取消/钝化时漏关 `journal_2`，守护树下就会同时存在两个写同一 `persistenceId` 的事件溯源实例，既泄漏内存又触发乐观并发写冲突。内核在 [`CdcBootstrapKernel.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala) 与 [`TableCdcGraph.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) 中用两道铁闸锁死交接：
1. `runBootstrapUntilStreaming` 在 `finally` 块末尾显式停止临时 `BootstrapJournal`，确保返回前旧实例已终结；
2. `TableCdcGraph` 绑定由 `AtomicBoolean` 保护的一次性幂等 `onClosed` 钩子——无论是流正常停止、恢复校验失败还是节点重平衡，均精确执行一次 `journal ! BootstrapJournal.Stop` 并归还活跃实体配额。

### 4.4 非唤醒式跨节点 Typed Actor 实时内省（Zero-Wake `InspectActor`）

既然 `pekko-cdc-worker` 剥离了 HTTP 服务，全局 `/ui` 控制台统一挂在 `pekko-cdc-capture` 上，那么运维在页面查看某张表的 Actor 实例 `#UID`、邮箱与钝化倒计时时，怎么避免踩中 Cluster Sharding 最经典的监控反模式？

**反模式警告**：如果你直接调用 `sharding.entityRefFor(TableEntityKey, coldTaskId).ask(InspectActor)` 去查询一张已经 `Passivate` 卸载的冷表，Cluster Sharding 会把这封监控探测消息当成业务请求，**当场把这张冷表重新实例化拉回 JVM 堆内存**！前端一旦轮询刷新，“万表冷目录零堆驻留”的设计就会被监控面板自己亲手毁掉。

为此，[`CdcCaptureControlService.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcCaptureControlService.scala) 严格执行**两步零唤醒内省协议**：
1. **先查 `ShardRegion` 路由快照**：发送 `GetClusterShardingStats` 核对该 `taskId` 是否在某个活跃 `Shard` 的在驻实体集合中；若不在，直接组装 `materialized = false, behaviorState = "Passivated (0 JVM Heap)"` 返回前端，**绝不触碰 `EntityRef`**；
2. **仅对在驻热实体发 `InspectActor`**：确认在堆内后，才经 Artery TCP 询问远端 `TableActor`，实时采集其真实序列化路径 `#UID`、当前 FSM 状态、剩余钝化倒计时、Artery 直推命中计数及底层 `BootstrapJournal + KillSwitch` 监管树：

![Pekko CDC 跨节点实时 Typed Actor 内省与监管树视图](../../assets/ui-actor-introspection.png)

---

## 5 万表冷启动与千表并发唤醒：三场 K8s 实机攻坚战复盘（2026-12-10 ~ 12-14）

架构图画得再漂亮，不上万表实机压一轮都只是纸面推演。2026 年 12 月 10 日至 14 日，我们在 K8s 集群上推进**真 `10,000` 张表冷启动、原域 `1,336` 张历史异常表恢复以及 `1,000` 张钝化冷表瞬间并发写入唤醒**时，连续挖出并根治了三个极具代表性的分布式与数据库内核瓶颈。

### 5.1 战役一：滚动重启 Worker 怎么把集群劈成了两座孤岛？（`3,980` 次 `No coordinator found`）

在早期的多轮参数扫描中，每当脚本执行 `kubectl rollout restart deploy/pekko-cdc-worker` 更换全部两个 Worker Pod 后，新提交的任务全部卡在 `QUEUED`，控制面却同时报告 `CAPTURE_READY`、`RUNNING`、`failureCode = null`。

翻开 Capture 日志才抓到真相：**`3,980` 条 `No coordinator found for [pekko-cdc-table]`**！
- `pekko-cdc-table` 分片实体的 `role` 限定为 `"worker"`，因此 Sharding `ShardCoordinator` 只能运行在 Worker 节点上，Capture 节点只持有一个 `ShardRegion` Proxy；
- 当时 `capture` 和 `worker` 分别配置了各自的 K8s Headless Service，而 Pekko Cluster Bootstrap 只在节点**首次启动尚未加入任何集群**时做一次服务发现。当两个 Worker Pod 同时滚动重建时，两个新 Worker 互相发现自成一派组建了新集群，而从未重启的两个旧 Capture Pod 留在了一座**没有任何 `worker` 角色成员**的旧集群孤岛上，发出的所有 `WakeStart` 与直推包被 Proxy 永久缓冲！

**根治方案**：将两类角色统一收敛至同一个对称发现 Headless Service，并新增自动化对称发现契约测试 `ClusterDiscoverySymmetrySpec` 锁死配置，从此任意单角色整组滚动重启均零孤岛重连（详见 [`2026-12-10-defect-cluster-split-island.md`](../research/2026-12-10-defect-cluster-split-island.md)）。

### 5.2 战役二：万表 100% 冷启动与原域 1,336 表恢复——共 `19,996` 对表零差异闭环

打通集群稳定性后，我们在 K8s 上完成了两组硬核万表实证：
1. **控制面 $O(A(t))$ 复杂度实证**：在 `10,000` 对真实 MySQL 源表与目标镜像表上，任务目录从空表增长到 `4,000` 行再到 `10,000` 行时，任务列表分页 API 响应中位数始终稳定在 **`4.0 ~ 8.0 ms`**（`10,000` 行时为 **`4.2 ms`**），直接证明控制面读路径复杂度与总目录规模 $N$ 解耦。
2. **双域万表 `STREAMING` 与同切点逐行对账**：
   - 在独立空域（`9940d8c` / `cafa1dd72`）执行完整 `10,000` 表冷启动（含 `9,992` 张空表走 `F = B` 零行直切 + `SUBSCRIBE_BATCH / F_BATCH` 批量围栏，以及 `8` 张各含 `1,250` 行的非空业务表走跨节点快照 + 增量混合写入），**`10,000 / 10,000`（100%）全部平滑进入 `STREAMING`**，对全部 `10,000` 对表运行 `LiveXorHashVerifier` 同切点对账，**`10,000 / 10,000` 返回 `consistent = true`**（共 `10,000` 业务行 `0` 差异）；
   - 在经历过多日混沌故障注入的原生产域（`bigdata-lab` `primary`），对历史遗留的 `1,340` 张 `PAUSED` 表逐一按根因分类：排除 `4` 张特意保留的毒丸混沌测试表（`3` 张源端 `DROP COLUMN` 删列隔离表 + `1` 张无主键表），其余 **`1,336` 张合格表通过新世代任务接管全部恢复至 `STREAMING`**，全域达到 **`9,997 STREAMING`（共 `9,996` 张独立源表，全部 `9,996 / 9,996` 对账 `0` 差异）**！

### 5.3 战役三：为什么千表并发冷唤醒时 Artery 直推命中率是 `0 / 1,000`？（`ed8a9ae` 破局实录）

万表进入稳态后，我们在 `10,000` 表隔离域（单 Worker Pod + `2C / 2G state-mysql`）上发起了一场更苛刻的**千表冷唤醒测试**：`10,000` 张表的 `TableActor` 全部处于未激活冷态，向源库 `coldx_00000 .. coldx_00999` 连续写入 `1,000` 张表变更，观察全部 `1,000` 张表从冷态唤醒到目标库全部落盘的耗时与状态库负载。

优化前跑出来的数据让人警醒：**千表冷唤醒耗时 `55 ~ 94 s`，且 Prometheus 指标显示 `direct_push = 0, log_poll = 1,000`——整整 1,000 张表居然没有一张命中 Artery 直推，全部退化成了去 `state-mysql` 查 `pekko_capture_log`，单次读取排队耗时高达 `34.39 ~ 385 ms`！**

顺着源码和线程火焰图一路追查，我们揪出了两个叠加在一起的深层机制缺陷：

1. **状态库侧：空闲表 7 步加锁空轮询风暴与相关子查询扫描**
   此前每张已唤醒但暂时无后续写入的表，每 `100 ms` 都会跑一轮包含 `FOR SHARE` 锁的 7 步 `readBatch` 事务（1,000 张活跃表每秒向 2 核 `state-mysql` 倾泻 **2,450+ 次空轮询 SQL**！），同时后台 `pendingPage` 巡检对每页 200 个订阅各跑一次 `SELECT MAX(l.seq) FROM pekko_capture_log` 相关子查询。
   **第一轮优化（`4b7a481` ~ `be5078f`）**连砍三刀：
   - `CaptureBatchStage` 引入指数退避空闲轮询（`100 ms -> 1,600 ms`）；
   - [`CapturedLogReader.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CapturedLogReader.scala) 在借事务加锁前先做一次**单语句无锁 MVCC 预检**（`hasDeliverableEntriesFast`，空结果 0 行锁立即返回）；
   - 在 `pekko_capture_subscriptions` 表直接维护窄列 `last_group_seq`（随 `appendBatch` 同事务更新），让 [`CaptureLogQuerySupport.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogQuerySupport.scala) 的 `pendingPage` 彻底消灭每页 200 次 `pekko_capture_log` 子查询。
   这一轮把**常驻热态**千表写入的直推命中率拉到了 `998 / 1,000`（P50 `11.49 s`），但**冷态唤醒**依然是 **`0 / 1,000` 直推**！

2. **Actor 与 Stream 物化侧：同步阻塞建流 + `.run()` 与 `unstashAll` 的微妙时序倒置（真凶！）**
   为什么冷态表明明是因为收到了 Capture 发来的 `PushCapturedGroups(seq=105)` 才被 Cluster Sharding 唤醒的，最后却还是去查了状态库？看修复前的唤醒执行顺序：

```text
修复前冷唤醒时序（为什么必漏第一帧直推）：
1. Capture 发出 PushCapturedGroups(g_105) ──► Sharding 实例化冷表 TableActor (初始在 idle 态)
2. TableActor 收到首包 PushCapturedGroups: 将该消息 stash() 暂存进 Actor StashBuffer，开始恢复建流
3. TableCdcGraph.materialize 内部直接调用 runnableGraph.run() 启动流:
   └── CaptureBatchStage.preStart() + 下游立即发出首次 onPull()!
   └── 此时 inbox.queue 是空的（因为 g_105 还在外层 TableActor 的 StashBuffer 里没 unstash）!
   └── CaptureBatchStage 看到空队列，当场提交异步 CaptureReads.Initial 查库任务!
4. 几微秒后 TableActor 转入 streaming 态并调用 stash.unstashAll() 把 g_105 塞进 inbox.queue
   └── 晚了！1,000 张表已经在同一秒向 2 核 state-mysql 砸出了 1,000 个并发 7 步 Initial SQL 查询（累计 DB 耗时 385.5s）!
```

找到这个微秒级的时序倒置后，我们在 `ed8a9ae`（[`TableActor.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala)、[`TableCdcGraph.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala)、[`CdcTableSessionFactory.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala)）做了一次干净彻底的手术：
- **非阻塞异步会话装配（`createStreamingAsync`）+ 元数据进程级 TTL 缓存**：将冷唤醒期的任务读取、目标列主键/唯一键 JDBC 元数据探测（加 60s 缓存，消除每表 4 次 `information_schema` 查询）、`BootstrapJournal` Actor 创建与进度回读全部移出 Actor 线程，放到阻塞池异步完成；
- **流启动前预置唤醒直推帧（`initialPushed` Pre-Seeding）**：`TableActor` 在 `awaitingPushAutoRecover / recovering` 期间直接将收到的 `PushCapturedGroups` 收集进有界缓冲 `pendingWakePushes`（上限 `1,024` 组），并在 `TableCdcGraph.materialize` 内部**先向 `CapturePushInbox` 注入 `initialPushed`，再调用 `.run()` 触发首次 `onPull()`**！当 `CaptureBatchStage.pump()` 第一次被拉取时，`g_105` 已经稳稳躺在 `inbox.queue` 队头，且 `g_105.prevSubscriptionSeq` 与持久化的上次水位严丝合缝，当场走内存快路发射批次，**对 `pekko_capture_log` 零 SQL 查询**！

同一 `10,000` 表隔离域、同一单 Worker Pod 与 `2C/2G state-mysql` 上的十轮严格对照把效果钉死在数字上：

| 演进阶段与测试轮次（每轮 `1,000` 张表写入并全量落盘核验） | 唤醒形态 | `direct_push / log_poll` | `CaptureReads` 平均读耗时 | 千表完成中位 P50 | 千表完成 P95 | 全量排空总耗时 |
|---|---:|---:|---:|---:|---:|---:|
| **基线（无空闲退避、无窄列、无预置）** | `0 -> 1,000` 冷唤醒 | `0 / 1,000` | `385.5 ms` | `~44.0 s` | `~78.2 s` | `94.00 s` |
| **第一阶段（空闲退避 + MVCC 预检 + `last_group_seq`）** | `0 -> 1,000` 冷唤醒 | `0 / 1,000` (`Initial=1,000`) | `34.39 ms` | `38.01 s` | `51.72 s` | `55.66 s` |
| **第一阶段（同上）** | `1,000 -> 2,000` 冷唤醒 | `0 / 1,000` (`Initial=1,000`) | `30.86 ms` | `36.09 s` | `50.25 s` | `55.57 s` |
| **第一阶段（同上）** | `2,000` 已驻留热态写入 | `998 / 2` | `10.15 ms` | `11.49 s` | `19.11 s` | `26.25 s` |
| **`ed8a9ae`（`createStreamingAsync` + `initialPushed` 预置）** | **`0 -> 1,000` 冷唤醒** | **`1,000 / 0` (`Initial=0`)** | **`0.70 ms`（快 `49×`）** | **`23.27 s`（`-38.8%`）** | **`41.23 s`** | **`50.37 s`** |
| **`ed8a9ae`（同上）** | **`1,000 -> 2,000` 冷唤醒** | **`1,000 / 0` (`Initial=0`)** | **`0.69 ms`** | **`21.72 s`（`-39.8%`）** | **`39.38 s`** | **`50.34 s`** |
| **`ed8a9ae`（同上）** | **`2,000` 已驻留热态写入** | **`1,000 / 0` (`Initial=0`)** | **`0.85 ms`** | **`8.82 s`（`-23.2%`）** | **`16.37 s`（含源端写 `6.91 s`）** | **`23.96 s`** |

看最核心的那一列：**从 `0 / 1,000` 到 `1,000 / 1,000`！** 1,000 张钝化冷表在收到变更瞬间被唤醒并直接消费唤醒它们的那一帧 Artery 消息，`pekko_capture_log` 的 `Initial` 读风暴降为零，冷唤醒中位延迟直接砍掉近 40%，常驻热态下扣除源端串行注入 `1,000` 个事务自身的 `6.91 s` 后，千表扇出同步净延迟仅数秒级。

### 5.4 线上 K8s `build-57` 滚动发布与 `CdcBinaryWireSerializer` 冷唤醒端到端实证（2026-12-15）

在合并 Pekko-Native CDC v2 后，我们通过 KubeSphere DevOps 流水线 `#57`（镜像 `build-57-3b96361ecd72`，双节点 `podAntiAffinity` 配合 `rollingUpdate: maxUnavailable=1, maxSurge=0`）对运行着 **`9,997` 张 `STREAMING` 表** 的 `bigdata-lab` 集群执行零中断滚动升级（`2/2 Capture + 2/2 Worker` 全部 `0` 重启、`0` 错误日志），并随机抽取 10 张处于 `COLD_PASSIVATED` 的存量表执行三阶段线上闭环验证：
- **冷唤醒 INSERT（10 表 × 5 行 = 50 行）**：端到端收敛 **`1.547 s`**（含源端写入 `406.4 ms`），10 张表均匀自动唤醒至双 Worker（`4 + 6` 实体），`actor-detail` 状态从 `COLD_PASSIVATED` 切换为 `HOT_IN_HEAP / StreamingActive`；
- **热路径 UPDATE（20 行）与 DELETE 清理（50 行）**：分别在 **`1.974 s`** 与 **`0.376 s`** 内 100% 收敛，全部 120 组事件实现 **`directPushBatchesTotal = 30 / logPollBatchesTotal = 0 / directPushHitRatio = 1.0`**；
- **v2 遥测与在线对账**：Active Capture Pod `/api/v1/cdc-v2/status` 实测 `CdcBinaryWireSerializer (ID 20261214)` 与 `CaptureRingBuffer` 实时计数增长（Standby Pod 保持 `0`，确认 Active-Leader 独占响应）；抽检 `5/5` 写后与 `3/3` 清理后 `POST /verify` 全部返回 `consistent = true`（`116 ~ 283 ms`）。

---

## 6 三个需要辨析的工程概念

1. **`TableActor` 驻留数 $\neq$ OS 工作线程数**
   `TableActor` 只是一个几百字节的纯异步状态机引用；两千个处于 `streaming` 等待直推或 `backoffWaiting` 的 `TableActor` 占用的活跃线程数为 `0`。真正消耗线程与 JDBC 连接的只有此刻正在执行某一个 `CdcCapturedBatch` 提交的 `cdc-graph-blocking` 任务，其并发上限由配置预算严格封顶。
2. **冷表 `0 B` 堆占用与冷唤醒成本的边界**
   未激活或已 `Passivate` 的表在 Worker JVM 堆内确实是 `0` 个 Actor 实例；但当上千张冷表在同一秒被突发写入唤醒时，每张表仍需经历一次异步读 `BootstrapJournal` 恢复进度与注册消费者的初始化开销（单 Worker + 2C 状态库下千表冷唤醒中位 `21.7 ~ 23.3 s`，已驻留后二次突发即降至 `8.82 s`）。生产上可通过调整 `passivate-idle-entity-after`（默认 30 分钟）在内存占用与唤醒频率之间取得平衡。
3. **本地 `Connection.close()` 返回 $\neq$ 远端 MySQL 事务已终结**
   网络异常切点下，JDBC 连接归还或关闭返回仅代表客户端本地句柄释放；故障注入实验中曾观测到客户端连接关闭后的数秒窗口内，MySQL 服务端 `information_schema.innodb_trx` 仍残留正在异步回滚的事务。这也是系统在捕获租约切换与目标表抢占时始终依赖服务端纪元围栏（`FencedJdbc`）与行级锁（`FOR SHARE / FOR UPDATE`）而非本地连接状态的根本原因。

---

## 小结

第一篇把多表常驻 MySQL CDC 的顶层骨架立了起来：捕获侧用 `LocalCaptureDomains` 租约纪元 + `Pending` 前缀屏障 + `appendBatchAndCover` 单事务合并守住单源单连接与反压隔离；执行侧用 9 态纯函数 `TableActor`、`createStreamingAsync` 异步物化、预置唤醒直推帧与七角色隔离连接池实现万表常驻与千表秒级扇出。

骨架立稳之后，下一篇我们跟着一条具体的 MySQL `UPDATE` 语句钻进数据面最深处，看它如何跨回调配对成不可变事件组 $I_g$、如何经定制 `CdcBinaryWireSerializer`、内存 `CaptureRingBuffer` 与原生 3 副本顺序段 WAL（`pekko-wal`）脱钩状态库写入，又是如何在双核等资源下跑出 **`6,067 rows/s`（峰值 `6,122`）** 的单表突发吞吐——见[第二篇：一条行变更的内核生命周期](02-source-and-recovery-contract.md)。
