# Pekko CDC 深入解析（一）：资源解耦、共享捕获与表级分片执行模型

作者：xuyinyin
[系列导读](README.md) · [第一篇：资源与分片模型](01-why-pekko-for-resident-cdc.md) · [第二篇：事件身份与双路传输](02-source-and-recovery-contract.md) · [第三篇：T/J/D 恢复代数](03-real-mysql-journal-failure.md) · [第四篇：无锁批流融合与 DDL](04-batch-to-stream-low-high.md) · [第五篇：Pekko vs Flink 架构思辨](05-pekko-vs-flink-cdc.md)

> **核心命题**：当一个 MySQL 实例里存在数十万乃至 70 万张表，但任意时刻只有少量表被订阅、更少量的表真正发生写入时，常驻 CDC 引擎最先被击穿的从来不是 CPU，而是**连接数、元数据驻留内存与故障爆炸半径**。本文从第一性原理出发，剖析如何用“共享捕获日志 + 表级分片状态机 + 阻塞 IO 预算隔离”将系统资源复杂度从 $O(N)$ 降维至 $O(\text{Capture Shards}) + O(A(t))$。

---

## 一、问题的本质：为什么“一张表一个任务”在常驻场景下必然失效？

在流式数据集成领域，最直观的抽象是“为每一张需要同步的表启动一条独立的 Source → Sink 管道”，或者将所有订阅表塞进同一个单点算子拓扑里。但这两种朴素做法在面对**超大规模表目录 + 长周期常驻 + 动态增删表**时，都会撞上结构性死结：

1. **连接与 Dump 线程风暴（若每表独立 Reader）**：MySQL 的每一个 Binlog Dump 连接都需要源库分配独立的 `Binlog Dump` 线程持续扫描磁盘上的同一份物理 Binlog 文件。1,000 张表独立订阅意味着源库同一份 Binlog 被重复读取和网络发送 1,000 遍，源库网卡与线程上下文切换先于业务负载崩溃。
2. **冷表驻留税（Cold-Table Tax）**：在真实的 SaaS 多租户或分表库中，流量高度符合幂律分布——可能目录中有 $N = 700,000$ 张表，已订阅集合 $S = 5,000$，而在任意 1 秒窗口内真正产生 DML 变更的活跃表集合 $A(t)$ 只有几十张。如果每张冷表都在 JVM 堆内常驻一套 Schema 缓存、反序列化器、连接句柄和心跳定时器，系统 99% 的内存都在为“此刻根本没有数据的表”交税。
3. **命运耦合与级联雪崩（Fate Sharing）**：如果反过来把所有表硬塞进同一个单进程流作业里，虽然省下了 Binlog 连接，但**所有表绑在了同一根命运绳索上**——某一张业务表执行了不兼容的破坏性 DDL、某一张大表正在做全量快照导致反压、甚至某一张目标表锁等待超时，都会触发整个作业级重启或全局反压，拖垮其余几百张原本完全健康的表。

因此，常驻多表 CDC 首先是一个**资源解耦与故障隔离域（Fault Domain）划分问题**，其次才是并发编程模型问题。

---

## 二、三维解耦模型：拆开 $N$、$S$ 与 $A(t)$

要打破“省连接就耦合命运，隔离命运就撑爆内存”的二难困境，核心设计思想是将系统的状态与资源拆分为三个严格正交的集合：

- **$N$（Catalog Scale，目录规模）**：数据库控制面登记的任务元数据规模，只存在于持久化索引表（`pekko_cdc_tasks_v1`），在 JVM 内占用的内存严格为 **$0$**；
- **$S$（Subscribed Set，已订阅集合）**：已在源端注册捕获边界 `B` 的表集合，仅在共享捕获器中维护极轻量的路由元数据与 Schema 指纹；
- **$A(t)$（Active Execution Set，瞬时活跃集）**：时刻 $t$ 正在执行全量切片扫描或正在排空实时增量的表集合。

在这一拆分下，系统的核心资源上界由以下三个不变量约束：

$$
\text{Binlog Dump Sessions} = |\text{Capture Domains}| \quad (\text{与 } N, S \text{ 无关})
$$

$$
\text{JVM Resident Entities}(t) = A(t) + S_{\text{warm}}(t) \ll N \quad (\text{空闲表自动 Passivate 释放堆内存})
$$

$$
\text{Concurrent Blocking JDBC Threads}(t) \le W_{\text{snapshot}} + W_{\text{tail}} \quad (\text{严格有界线程池预算})
$$

为承载这三条不变量，我们将运行时彻底拆分为两个职责纯净的分布式平面：**捕获平面（`pekko-cdc-capture`）**与**表级执行平面（`pekko-cdc-worker`）**。

```mermaid
flowchart TB
    subgraph Control["持久化控制面 (O(N) 磁盘索引, 0 常驻堆)"]
        TS[("CdcTaskStore<br/>pekko_cdc_tasks_v1")]
    end

    subgraph CapturePlane["捕获平面 pekko-cdc-capture (O(Capture Domains))"]
        CS["CaptureDomainSharding<br/>按 captureId 分片路由 + KeepMajority SBR"]
        SR["SharedMySQLCapture<br/>单源唯一 Binlog 会话 + 前缀屏障 AckPrefix(n)<br/>+ 单表配额熔断 (per-table-max-log-bytes)"]
        CS --> SR
    end

    subgraph LogPlane["解耦缓冲层"]
        L[("持久捕获日志 L<br/>pekko_capture_log")]
    end

    subgraph WorkerPlane["执行平面 pekko-cdc-worker (O(A(t)) 弹性分片)"]
        WS["TableCdcSharding<br/>按 taskId 一致性哈希分片"]
        TA1["TableActor (热表 1)<br/>独立状态机 / 30m 空闲钝化"]
        TA2["TableActor (热表 2)<br/>异常退避 / 独立 PAUSED 隔离"]
        BP["有界阻塞池 cdc-graph-blocking<br/>+ 角色隔离 HikariCP (CdcConnectionPool)"]
        WS --> TA1
        WS --> TA2
        TA1 --> BP
        TA2 --> BP
    end

    TS -.->|"ClusterSingleton 巡检激活"| WS
    SR -->|"Z1: 微批持久落盘"| L
    SR ==>|"Artery 二进制压缩直推"| WS
    L -.->|"追赶 / 断流回退"| BP
```

---

## 三、捕获平面设计：如何在共享单条 Binlog 流的同时实现高可用与防憋死？

共享捕获器 [`SharedMySQLCapture`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/SharedMySQLCapture.scala) 的任务看似简单：用一个 Debezium Embedded Engine 读取源库 Binlog 并分发给多张表。但在分布式生产环境下，它必须同时解决四个极其尖锐的工程难题：

### 3.1 分片单写者高可用与“双重脑裂防护”

同一个 `captureId` 绝不允许两个节点同时向持久日志 `L` 追加帧，否则日志序列号与 ACK 父子链会立即分叉。但若只部署单副本 Pod，宿主机重启就会造成数分钟的捕获中断。

为此，[`CaptureDomainSharding`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureDomainSharding.scala) 采用 **Pekko Cluster Sharding + MySQL 会话锁 + 源/状态实例物理隔离** 的三保险机制：

1. **分片路由唯一性**：`pekko-cdc-capture` 以多副本无状态 Deployment 运行，Cluster Sharding 将每个 `captureId` 路由为集群内唯一的 `CaptureDomainActor` 实体；当主节点宕机或滚动升级时，分片自动在热备节点拉起（实测故障接管耗时约 **542ms**）。
2. **数据库层会话互斥锁（Fencing）**：即便在极端网络分区过渡期，新拉起的 `SharedMySQLCapture` 也必须在独立的状态库连接上成功获取 `GET_LOCK('pekko_capture_' + captureId)`，并校验源库 `@@server_uuid` 与状态库 `@@server_uuid` **绝不相同**：
   ```scala
   // 严禁将状态库与源库混用同一 MySQL 实例，否则状态表写入会反向污染源库自身的 Binlog 事务流！
   val stateUuid = query(owner, "SELECT @@server_uuid").head
   require(stateUuid != sourceUuid,
     "capture state must use a different MySQL instance: transaction metadata feedback")
   ```
3. **同 JVM 分片漂移清理**：当分片在同一 JVM 内经历停启重平衡时，`CaptureSnapshotMonitor.beforeStart()` 在确认持有独占 `GET_LOCK` 后主动清理残留的 `debezium.mysql` JMX MBean 命名空间，消除嵌入式引擎重入冲突。

### 3.2 前缀回调屏障 $AckPrefix(n)$：局部乱序完成，全局严格前缀确认

Debezium 每次回调 `handleBatch(records, commitHandle)` 传入一批混合了多张表 DML、DDL 与事务 `END` 事件的记录。如果等待下游目标库 `T` 写完才调用 `commitHandle.markProcessedAndFinished()`，最慢的一张目标表就会把整个源库 Binlog 读取卡死；反之，如果收到回调立刻确认 `commitHandle`，进程崩溃就会永久丢失尚未落盘的事件。

`SharedMySQLCapture` 在内存中构造了一条有界 `pending` 回调队列（硬限制 `pending.size < 8` 且驻留估算字节 `< 16 MiB`），将“单条记录已覆盖”与“SDK 位点可推进”定义为严格的前缀屏障：

$$
AckPrefix(n) = \max\bigl\{\,k \;\big|\; \forall\, i \le k,\; \text{Pending}_i.\text{remaining} = 0 \;\land\; \text{DurableInL}(i)\,\bigr\}
$$

只有当 `L`（`pekko_capture_log`）已经通过单事务微批 `appendBatchWithMeta` 持久覆盖了队头回调的所有有效事件组，并写下承接上一条 `ACK` 的新 `ACK` 帧后，队头的 `markProcessedAndFinished()` 才被触发。这样一来：
- **源端 Binlog 推进速度只取决于顺序追加写 `L` 的速度**，与下游任何一张目标表 `T` 的写入快慢彻底解耦；
- **背压有界且可预测**：一旦 `L` 本身写入受阻触发 `pending` 满额，捕获器在回调边界立即阻塞反压 Debezium 读取队列，绝不无限制吞噬 JVM 堆内存。

### 3.3 源库闲时启动死锁（Idle-Source Trap）与有界 `WAKE` 脉冲

在真实运维中有一个极易踩坑的边界：凌晨业务低峰期源库**零写入**时重启 Capture，Reader 需要看到至少一次越过历史 `ackFloor` 的真实 Binlog 事务与 `ACK` 闭合，才能证明 Binlog 通道畅通并开放 `ADMISSION_READY` 准入。若傻等业务流量，系统在闲时会无限期卡在 `CAPTURE_STARTING`。

为此，`SharedMySQLCapture.pulseStartupWake` 配合 3 秒级 Debezium 心跳实现了**自激励唤醒**：当检测到源库静默导致 `durableAck == ackFloor` 时，自动向源端控制表写入一条有界幂等的 `WAKE` 控制标记，主动激发出一条真实 Binlog 事务完成 `ACK` 闭环，确保零流量窗口下也能在数秒内自证就绪。

### 3.4 单表配额熔断（Per-Table Spool Quota）：拒绝“一颗老鼠屎坏一锅汤”

既然所有订阅表共享持久日志 `L`，就必须回答另一个致命问题：**如果某一张表因为目标库故障长期处于 `PAUSED`，它的未消费 `GROUP` 帧在 `L` 中越积越多，会不会把全局 `max-log-bytes` 撑爆，进而憋死同实例下其余 99 张健康表？**

答案是：如果在共享存储上不做租户级配额隔离，“表级解耦”就是一句空话。因此我们在 `MySQLCaptureStore.overQuotaSubscriptions` 中引入了表级日志配额熔断（`per-table-max-log-bytes`，默认 `128 MiB`）：
- 后台巡检实时按 `subscription_id` 统计未回收 `GROUP` 字节数；
- 一旦单表积压越过配额红线，Capture 自动对该订阅发起 `unsubscribe`（写入 `K` 停止围栏）并将该任务置为 `PAUSED (subscription_log_quota_exceeded)`；
- 停止围栏闭合后，该慢表占用的缓冲区立即释放，其余健康表全程 **0 抖动、0 停机**。

---

## 四、执行平面设计：表级 Actor 到底是什么，又不是什么？

在 [`pekko-cdc-worker`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/ShardedCdcWorkerService.scala) 中，每一张被调度的表对应 Pekko Cluster Sharding 中的一个 [`TableActor`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala) 实体。但对 Actor 模型最危险的误用，莫过于把 Actor 当成“轻量级线程”并在 `Behaviors.receiveMessage` 里直接跑 JDBC 事务。

### 4.1 Actor 是“状态机身份 + 因果邮箱 + 钝化单元”，绝不是阻塞执行线程

在我们的架构中，单表的职责被严格切分为三层：

1. **生命周期与自愈状态机（`TableActor`）**：纯异步、无锁、零 `Await.result`。负责管理 `Idle → Initializing → CatchingUp → Streaming → Retrying / Paused → Stopping` 的确定性状态跃迁：
   - 遇到网络闪断、连接池超时等瞬态基础设施故障（`ExecutionFailure.Retryable`），Actor 利用内置定时器按 $1\text{s}, 2\text{s}, 4\text{s} \dots 30\text{s}$ 指数退避自动拉起恢复；
   - 遇到破坏性 Schema 冲突、目标表归属权冲突或未知提交状态，立即进入 Fail-Closed 的 `Paused` 状态等待人工介入（`POST /api/v1/cdc-tasks/{id}/resume`），绝不盲目死循环重试，也绝不波及隔壁 `TableActor`；
   - 当表处于空闲态超过阈值（默认 30 分钟），自动触发 `ClusterSharding.Passivate`，彻底销毁流材质与内存对象，将冷表驻留成本归零。
2. **单表因果流管线（[`TableCdcGraph`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcGraph.scala)）**：通过 Pekko Streams 的 `.mapAsync(1)` 串联 `ensureSchema → Sink(T) → Journal(J) → ACK(L)`。单表内部保持严格批次顺序（保证同一主键 `INSERT → UPDATE → DELETE` 的因果序），跨表之间则由百千个 `TableActor` 在多 Worker Pod 间天然并行；流关闭时通过幂等 `onClosed` 钩子自动停止配套的 `BootstrapJournal` Actor 并归还活跃计数，杜绝 `/system` 孤儿 Actor 泄漏。
3. **物理阻塞隔离池（`cdc-graph-blocking` + [`CdcConnectionPool`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcConnectionPool.scala)）**：所有耗时的 JDBC 快照扫描、目标端批量 DML 提交与状态库控制查询，全部显式调度到独立的有界阻塞线程池 `graphBlockingEc` 上执行，并通过按角色物理隔离的 HikariCP 连接池（`source`、`state`、`capture-log`、`material`、`control` 各自独立 `HikariDataSource`）访问数据库——慢 SQL 永远不可能饥饿 Pekko 的集群心跳、Gossip 与分片路由调度器（Actor Dispatcher）。

### 4.2 单个捕获域的连接上界审查公式

有了角色隔离连接池与有界执行池，任意时刻系统对外部数据库施加的最坏连接压力不再是一个玄学数字，而是可以用精确公式做容量规划的确定性上界：

$$
C_{\text{source\_peak}} = 1_{\text{binlog}} + C_{\text{ctrl/obs}} + \min\bigl(P_{\text{source\_pool}},\; W_{\text{snapshot}}\bigr)
$$

$$
C_{\text{target\_peak}} = \sum_{w \in \text{Workers}} P_{\text{state\_pool}}(w)
$$

无论目录表 $N$ 从 1,000 增长到 700,000，源库的 Binlog Dump 会话恒定为 $1$，并发快照读取连接被集群级 `snapshot-parallelism` 硬封顶，彻底消除了业务表扩张拖垮源库的风险。

---

## 五、三个反直觉的工程反例：为什么看似更简单的捷径不能走？

### 反例一：把 `connection.close()` 返回当成“源端事务已排空，新节点可以立刻接管”
在早期的真实故障注入实验中，我们曾观察到一个极具欺骗性的现象：旧 Reader 节点的本地 JDBC 连接已经调用 `close()` 返回，甚至从客户端视角看连接池已清空，但在随后数秒窗口内，MySQL 服务端 `information_schema.innodb_trx` 中仍残留一条尚未完成回滚清理的未归属事务。如果新节点仅凭本地 `Future[Done]` 完成就直接接管，新旧两个世代的观察窗口就会发生重叠。这也是 [`CaptureReleaseGuard`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureReleaseGuard.scala) 坚持把“本地句柄关闭”与“服务端会话/事务排空确认”拆分为两步的原因。

### 反例二：控制标记（Control Marker）与业务目录变更混在同一个数据库事务里
新增订阅时，系统需要向源端控制表写入一条 `SUBSCRIBE` marker 来锚定 `B`。如果有人图省事把控制表写入与源库其他多行操作混进同一个事务，Debezium 解析出的事务元数据 `event_count` 就不再等于 `1`，导致控制边界与业务行边界纠缠不清。因此 `SharedMySQLCapture` 强制校验控制事务的单事件纯粹性，任何违反协议的混合事务都会被立即拦截。

### 反例三：在每次增量批次里隐式重建无状态辅助对象
在 JVM 工程实现中，“每次调用 `new` 一个轻量级 Wrapper”看似符合函数式习惯，但一旦该对象内部藏有元数据缓存（例如 JDBC `DatabaseMetaData.getColumns` 目标列类型解析缓存或滑动窗口清理节流时间戳），每批重建就会让 TTL 缓存退化为 **0% 命中率**，导致每一批增量都向目标库额外打出数条 `INFORMATION_SCHEMA` 查询。因此，在 [`MySQLCdcApplyEngine`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sink/MySQLCdcApplyEngine.scala) 与 [`CaptureTableGraphAccess`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureTableGraphAccess.scala) 中，表结构元数据缓存必须绑定到进程级或会话级生命周期（以 `schemaFingerprint` 作为天然版本失效键），绝不能随单次 Batch 生命周期生灭。

---

## 六、本篇小结与架构代价

将常驻多表 CDC 构建在 Pekko Cluster Sharding、Streams 与共享捕获日志之上，其本质收益可以用一句话概括：**它把源库 Binlog 的读取复杂度固定在实例级 $O(1)$，把运行时内存与线程复杂度固定在活跃集级 $O(A(t))$，并把故障爆炸半径死死锁在单张表 $O(1)$ 内部。** 在 K8s 生产环境中，双副本高可用 Capture + 双副本分片 Worker 常驻总内存仅约 `1.2 GiB`，即可同时承载十万行级跨节点秒级快照与多表毫秒级实时同步。

但我们也必须诚实地指出这套资源解耦模型的代价：**因为捕获器与表级执行器在时间与空间上彻底解耦了，一条数据库变更不再是在同一个内存调用栈里从头跑到尾。** 那么，一条 `UPDATE` 语句离开源库后，究竟如何在没有分布式锁和 XA 事务的情况下穿越网络与磁盘，做到不丢、不乱序、不重放生效？

这正是[第二篇：确定性组身份与双路传输契约](02-source-and-recovery-contract.md)要深入拆解的核心设计。
