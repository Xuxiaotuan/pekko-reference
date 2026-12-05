# Pekko CDC 内核剖析（五）：路线裁决与取舍——表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

前四篇把 Pekko CDC 从捕获分片、事件组组装、跨存储域 `T / J / D` 恢复到无锁转流与多版本 Schema 的每一块机制都拆开看了一遍。读到这里，一个最直接的疑问是：工业界已经有非常成熟的 **Apache Flink CDC 3.x**（本文以 Flink CDC `release-3.6.0` MySQL Source 源码为对照基准），它同样支持单源多表复用与无锁增量快照（Incremental Snapshot），为什么我们还要拆掉流计算图、自己在应用层实现一整套持久捕获日志与账本恢复协议？

这两套系统并不是谁替代谁的优劣之争，而是面对同一个内核问题给出了两个截然不同的答案：**当一个运行时同时承载成百上千张表的全量与增量复制时，一致性与故障恢复的最小命运单元（Unit of Fate）究竟应该设在“作业级（Job DAG）”，还是设在“单表级（Table Entity）”？**

## 0 结论

把一致性边界设在作业级（Flink CDC）还是单表级（Pekko CDC），直接决定了状态存在哪里、单表异常影响谁、全量切片怎么合并，以及应用层要多写多少协议代码：

| 核心维度 | Flink CDC 3.x（全局 Barrier 算子图） | Pekko CDC（共享日志 `L` + 表级 Actor 状态机） |
|---|---|---|
| **最小恢复与命运单元** | **Job / 连通 Pipelined Region**（多表共进退） | **单张表 `TableActor`**（按 `taskId` 独立寻址与恢复） |
| **捕获与消费耦合方式** | TaskManager 内存队列 + Netty Credit 反压直连 | 关系型持久日志 `pekko_capture_log` 解耦 + Artery 内存旁路快推 |
| **快照高低位点合并位置** | `MySqlSnapshotSplitReader` 在 **JVM 堆内存**缓存整块切片并折叠 `[low, high]` Binlog | 默认 `SnapshotChunkWorker` 流式分页（1000 行）**直写目标表**，靠 `(B, F]` 全镜像回放右覆盖收敛 |
| **一致性协议归属** | 流计算运行时统一兜底（Chandy-Lamport Barrier + StateBackend + 2PC Sink） | 应用协议显式自证（`Pending` 前缀屏障 + `prevSubscriptionSeq` + `T / J / D` 账本与三层 Purge） |
| **主导适用场景** | 流式 ETL 清洗、多表有状态 Join/聚合、湖仓入库、超高吞吐单表传输 | 万级目录表稀疏活跃、秒级按单表动态启停、多租户单表故障零连坐的关系库复制底座 |

> **对照边界说明**：下文对 Flink CDC 的机制分析严格基于 Apache Flink CDC `release-3.6.0` 公开源码（[`MySqlSourceEnumerator`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/enumerator/MySqlSourceEnumerator.java)、[`MySqlHybridSplitAssigner`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/assigners/MySqlHybridSplitAssigner.java)、[`MySqlSnapshotSplitReader`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/reader/MySqlSnapshotSplitReader.java)、[`MySqlBinlogSplitReader`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/reader/MySqlBinlogSplitReader.java)）以及同一 K8s 测试集群下的常驻内存观察；我们未在同一源表数据集和故障切点上做对等的 Flink 极限吞吐压测，因此不做脱离前提的跑分对比。

---

## 1 全局 Barrier 算子图：为什么它是流处理与湖仓入库的最优解？

要理解拆掉全局算子图的代价与收益，必须先看清 Flink CDC 3.x 是怎么把多表全量与增量统一塞进一张有向无环图（DAG）里的：

```text
JobManager:  MySqlSourceEnumerator
               └── SnapshotPendingSplitsState (remainingTables / assignedSplits / finishedOffsets / tableSchemas)
                     │ 按 Split 派发给并行 Reader，全部完成后收拢为 1 个 BinlogSplit
                     ▼
TaskManager: MySqlSourceReader (MySqlSnapshotSplitReader ──► MySqlBinlogSplitReader)
               │ 内存管道 + Chandy-Lamport Checkpoint Barrier (ckp_id = k)
               ▼
             Stateful Operators (Filter / Projection / Window / Stream Join)
               │ 对齐同一 ckp_id 状态写入 RocksDB StateBackend
               ▼
             CommittingSink / TwoPhaseCommit (Paimon / Iceberg / StarRocks / JDBC)
```

在“采集即计算、直接入湖仓”的数据工程主干链路上，这套设计在四个地方几乎无可替代：

1. **纯内存流水线传输，无中转落盘写放大**  
   `MySqlSourceReader` 从源库读出的变更记录在 TaskManager 内存与 Netty 通道里直接流向下游算子，中间不需要经过任何外部关系型数据库的 B+Tree 落盘中转。面对单表每秒数万行乃至十万行的高频写入，纯内存流管道拥有更高的物理吞吐天花板。
2. **快照与增量在 Source 出口就已合并成“干净流”**  
   在 `MySqlSnapshotSplitReader` 内部，一个切片扫出来的存量行会先缓存在内存里，紧接着在同一个 Reader 内部把该切片高低水位线 `[lowWatermark, highWatermark]` 之间的 Binlog 回放折叠掉，最后才往下游发射。这意味着**下游算子收到的直接就是精确一致的快照数据**——哪怕下游接的是非幂等算子（比如流式 `SUM(amount)`、`COUNT(*)` 或追加型消息队列），也不会读到任何半成品中间态。
3. **一致性协议由运行时统一兜底**  
   连接器本身不需要发明捕获日志表、目标账本表或祖先链校验。Source 只需在 `snapshotState(checkpointId)` 时把尚未跑完的切片列表和当前 Binlog 偏移量序列化进 StateBackend，配合下游两阶段提交 Sink；一旦发生机器故障，JobManager 只需把整张图的所有算子统一回滚到最近一次成功的 `checkpointId` 即可闭环。
4. **原生异构生态与有状态 SQL 计算**  
   源表流抽出来之后，可以直接在同一个作业里写 Flink SQL 做维表关联、双流 Join、窗口聚合，再通过成熟的两阶段提交写入 Paimon、Iceberg、Doris 或 StarRocks。

---

## 2 当工作负载前提迁移：全局算子图的四个结构摩擦点

既然全局 Barrier 模型这么完整，问题出在哪里？

出在**前提变了**。当我们把这套模型搬到“**常驻型多租户关系库同步平台**”——源端是一个挂载了几万张表（$N \sim 10^4\text{--}10^5$）的业务 MySQL 实例，同一时刻只有几十到几百张表活跃（$A(t) \ll N$），平台每天要按单表粒度频繁新增或取消订阅，且要求任意一张表的脏数据或非兼容 DDL 绝对不能连累同一实例下的其他正常表——全局单作业 DAG 的四个结构性摩擦点就会逐一暴露出来。

### 2.1 连通 Pipelined Region 与毒丸连坐（Fate Sharing）

看一个在同一作业内同步 500 张表时的真实故障传播时序：

```text
Flink CDC 单作业 (共享 1 个 MySqlBinlogSplitReader 同步 table_001 .. table_500)
─────────────────────────────────────────────────────────────────────────────────────
t0: table_001 .. table_499 正常实时同步; Checkpoint #102 成功完成
t1: 业务研发在源库对 table_500 执行了非兼容变更 (如缩窄字段精度引发目标表 Data Truncation，
    或上游写入一条超出目标约束的脏记录)
t2: Sink 写入 table_500 抛出 SQLException!
t3: 由于 500 张表在增量阶段共享同一个单并发 MySqlBinlogSplitReader，整个拓扑属于同一个连通
    Pipelined Region ──► JobManager 触发 Region Failover，所有算子统一回滚至 Checkpoint #102!
t4: 重启后从 Checkpoint #102 重放 Binlog，再次撞上 table_500 的同一条毒丸记录 ──► 再次全量报错重启!
    结果：499 张完全健康的业务表陪着 table_500 一起彻底停摆。
```

这并不是代码写得不好，而是**以作业为最小恢复单元的必然推论**：只要所有表绑在同一个 Checkpoint Barrier 上共进退，就无法在不停掉全局位点的前提下单独把 `table_500` 摘出来挂起（除非退回每张表单独起一个 Flink Job，但那样又会让 500 个 Job 各自去源库拉一条 Binlog Dump 流，重新打爆源库网卡）。

而在 Pekko CDC 中，捕获层与执行层被持久日志 `L` 物理切开：
- `SharedMySQLCapture` 只管把源库 Binlog 原样封装进 `L`，哪怕 `table_500` 做了删列或改类型，也只是在 `L` 里生成一个新的 `schemaId` 版本，捕获流毫发无损；
- `table_500` 对应的 `TableActor`（[`TableActor.scala:141-167`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala)）在落库前被 `OnlineDdlTableGraphEvolver` 或目标端约束拦住后，仅将自己这一个实体置为 `PAUSED`；如果它停机太久导致未消费日志超过单表配额（默认 `128 MiB`），`CdcCaptureRuntime` 自动对其写入 `STOP` 围栏剥离积压，其余 499 个 `TableActor` 连一次流重连都不会发生。

### 2.2 快照切片的堆内存缓冲 vs 流式直写与单连接收敛

把第四篇讲过的全量转流机制与 Flink CDC `MySqlSnapshotSplitReader` 放在一起对比源码细节，可以看到三处关键机制差异：

1. **切片合并的内存驻留量**：如 §1 所述，Flink `MySqlSnapshotSplitReader` 为了在 Source 内部产出干净流，必须把当前 Split（默认 `8096` 行，遇到含大 `JSON / MEDIUMTEXT` 列的宽表时单切片可达数十至上百 MiB）的扫描结果整块缓存在 TaskManager JVM 堆内存里，等读完 `[low, high]` Binlog 完成内存回放后才能释放。而 Pekko CDC 默认并行路径（[`SnapshotChunkWorker.scala:80-161`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/SnapshotChunkWorker.scala)）每次只从 JDBC `ResultSet` 流式取 `1,000` 行就直接批量 `Upsert` 进目标表，JVM 堆内只保留当前 1 页的固定缓冲，把一致性合并留给后续 `(B, F]` 的 `FULL` 行镜像顺序右覆盖。
2. **源端 Binlog 连接收敛度**：Flink 在并行扫描快照切片阶段，Reader 需要开启额外的临时 Binlog 客户端去追齐切片的高低水位线，直到所有切片完成后才收敛回单条 `MySqlBinlogSplitReader`。Pekko CDC 从始至终只由 `SharedMySQLCapture` 维持**唯一一条**源端 Binlog 连接；快照期间 `SnapshotChunkWorker` 只借用受集群总预算 `effectiveParallelism` 管制的普通短事务只读 JDBC 连接。
3. **单切片失败的恢复半径**：大表扫到第 95% 时若某个节点网络抖动导致单个切片查询超时，Flink 算子报错会触发作业回滚至最近一次 Checkpoint；而 `SnapshotChunkWorker.executeRangeWithFailover`（[`SnapshotChunkWorker.scala:137-148`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/SnapshotChunkWorker.scala)）在 1 秒后重新通过 Receptionist 发现存活节点，仅将这一个失败切片改派给其他健康 Worker Pod 重试（最多 3 次），其余已落库的 95% 切片无需重扫。

### 2.3 单表动态启停与冷目录常驻内存底座

在平台化运维场景里，用户随时会点一下界面“加一张新表同步”或者“把某张废弃表停掉重刷”。
- 在 Flink CDC 单作业模型下，虽然可以通过 `scan.newly-added-table.enabled` 配合表名正则发现新增表，但要对任意指定单表做独立的暂停、状态清空重刷或下线移除，通常仍需修改配置并打 Savepoint 重启整个作业；同时，所有纳入监控的表结构历史（`tableSchemas`）与已完成分片元数据常驻在 Enumerator 与 Checkpoint 状态中。在我们相同的 K8s 集群环境下，运行一套包含 JobManager、TaskManager 与 RocksDB 托管内存的基础 Flink CDC 集群，实测最小常驻内存在 **`2.2 GiB ~ 5.4 GiB`** 区间。
- 在 Pekko CDC 中，新增一张表只是向控制表插入一行任务并由源端打入 `B` 围栏，取消一张表只是向 `SharedMySQLCapture` 发一条 `Unsubscribe` 写入 `STOP` 围栏并停止对应的 `TableActor`，全程 **0 进程重启**。十万张未订阅或已停用的冷目录表只占状态库里的索引行，JVM 堆内对应 **0 个对象**；即便已启动的表，只要空闲超过 30 分钟就会通过 `ClusterSharding.Passivate`（[`TableActor.scala:230-237`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala)）自动卸载出堆。同一 K8s 集群下，双 Capture HA + 双 Worker 共 4 个 Pod 的常驻总内存实测稳定在 **`~1.2 GiB`**。

---

## 3 拆掉全局 Barrier 之后：我们多写了哪些协议，又主动放弃了什么？

世上没有白捡的架构红利。当我们决定拆掉 Chandy-Lamport 全局 Barrier、把捕获与消费用关系型日志 `L` 切开的那一刻起，系统就结结实实地背上了三项代价：

### 3.1 应用层显式承担的一致性协议复杂度

在 Flink 里被流计算引擎透明屏蔽掉的分布式快照对齐，在 Pekko CDC 里全部变成了必须在业务内核里自己写代码、自己写故障注入去严密自证的协议——回看前四篇就会发现，几乎每一块复杂代码都是为“没有全局 Barrier”还的债：
- 捕获端不能阻塞慢表，但又不能丢跨批半组，于是必须写 `Pending` 前缀屏障与跨回调主键配对（第一、二篇）；
- 内存直推与数据库轮询双路切换不能出现竞态丢包，于是必须给每一帧加上 `prevSubscriptionSeq` 构成单向因果链表（第二篇）；
- 目标表、事件溯源日志与捕获日志分属 `T / J / D` 三个没有 XA 的存储域，于是必须在目标库同事务维护 `pekko_sync_cdc_group_ledger`，在恢复入口做 `FOR SHARE` 唯一最新行反查与检查点锚点折叠，并配套三层有界在线 Purge（第三篇）；
- 连 Actor 生命周期都必须自己盯死——正如第一篇 §3.3 复盘的 `BootstrapJournal` 同 `persistenceId` 双活交接隐患，少写一行 `Stop` 钩子就会引发隐蔽的内存泄漏。

### 3.2 单表增量吞吐上限的物理交换

为了让每张表可以随时独立暂停、退避或回放而不拖住源端 Binlog 连接，`SharedMySQLCapture` 抓到的每一批增量数据，都**必须先经过微批压缩（`Z1:`）落盘写入状态库 `pekko_capture_log`**。

尽管我们在读取侧加了 Artery 旁路推送（K8s 实测省去了 `94.59%` 的 `L` 表读查询）并在状态侧做了 `event_journal` 尾感知合并（省去了 `81.1%` 的进度刷盘），但**捕获端写 `pekko_capture_log` 这一次关系型落盘是绕不开的必经之路**。在 1 核小规格状态库上，单表持续增量同步实测约 `1,500 ~ 2,500 rows/s`（跨节点并行全量快照为 `35,585 rows/s`）。对于绝大多数常规 OLTP 业务表而言绰绰有余，但如果你的目标是同步一张每秒产生五万条记录的高频埋点流水表，没有关系型中转库写瓶颈的 Flink 纯内存流管道依然是更合适的工具。

### 3.3 主动裁剪的两项能力

1. **不提供跨表事务原子可见性**：如果源库同一个事务同时更新了 `orders` 和 `order_items`，这两张表在 Pekko CDC 里分属两个独立的 `TableActor` 各自异步消费落库，目标库在几毫秒的窗口内可能先看到 `orders` 更新而后看到 `order_items` 更新；
2. **不内置流式有状态计算算子**：`fast-snapshot` 依赖目标存储支持按主键幂等覆盖写（如关系库主键 `Upsert`），在数据落入目标表之前不提供内置的流式窗口聚合或双流 Join 能力。

---

## 4 拆解三个正交维度与选型判据

很多关于 CDC 架构的争论之所以鸡同鸭讲，是因为把三个本可以独立正交的内核设计维度混成了一个词。把它们拆开之后，两套路线的坐标就一目了然了：

```text
维度一：源端捕获与下游消费如何解耦？
  ├── [A1] 内存队列反压直连 (Flink CDC)        ──► 零中转写放大、单表上限极高；但慢算子/毒丸直接反压或打崩全局
  └── [A2] 持久日志 L 落盘 + 旁路快推 (Pekko)  ──► 多一次顺序写库；换来源端位点推进与任意慢表/停机表彻底解耦

维度二：全量切片与增量日志在哪里合并？
  ├── [B1] Source 堆内缓冲折叠 (Flink CDC)     ──► 下游直接拿到干净流（可接非幂等算子）；大切片/宽表吃 TM 堆内存
  └── [B2] 流式直写目标 + (B,F] 全镜像覆盖 (Pekko) ──► 堆内存恒定极小（1000行/页）；强依赖目标端支持按主键幂等覆盖

维度三：一致性恢复与调度的最小粒度是什么？
  ├── [C1] 作业级全局 Barrier (Flink CDC)      ──► 框架统一兜底 2PC 与算子状态；同作业内多表共享重启爆炸半径
  └── [C2] 表级实体 TableActor + T/J/D 账本 (Pekko) ──► 单表秒级启停、故障零连坐、空闲自动卸载；应用层需自建恢复与 GC 协议
```

回到实际工程选型，判据其实非常朴素：
- 如果你的核心诉求是**流批一体的数据工程与湖仓入库**——需要在同步途中做多表双流 Join、聚合清洗，写入 Paimon / Iceberg / StarRocks 等分析型底座，或者单表长期处于万行/秒以上的极高频写入，直接选 **Flink CDC 3.x（`A1 + B1 + C1`）**；
- 如果你的核心诉求是**常驻型多表/多租户关系数据库复制平台**——源实例挂着上万张业务表但活跃表稀疏，需要随时在毫秒/秒级单独启停任意一张表，严禁单表坏数据或非兼容 DDL 引发同实例其他表连坐回滚，且希望在有限内存预算（1~2 GiB 级）内稳态常驻，那么 **Pekko CDC（`A2 + B2 + C2`）** 才是贴合这一约束集合的针对性解法。

---

## 全系列结语

合上这五篇文章，整套 Pekko CDC 内核其实只做了一道连贯的推导题：

1. 为了在海量目录表常驻场景下同时守住“**单源单条 Binlog 连接**”与“**单表级故障和生命周期完全隔离**”，我们拆掉了全局同步算子图，垫入持久捕获日志 `L`，用 `CaptureDomainSharding` + `Pending` 前缀屏障守住捕获端，用 `TableActor` + 角色隔离连接池守住执行端（[第一篇](01-why-pekko-for-resident-cdc.md)）；
2. 拆开同步调用栈后，为了让一条行变更在没有跨库 XA 的前提下既跑出内存级延迟又不丢不重，我们定义了含跨回调主键配对的事件组身份 $I_g$、带 `prevSubscriptionSeq` 因果校验的双路队列，以及目标库同事务 `FOR UPDATE + group_ledger` 落库契约（[第二篇](02-source-and-recovery-contract.md)）；
3. 当状态散落在 `T / J / D` 三个独立存储域时，为了在崩溃与 `CommitUnknown` 窗口下不靠猜测恢复、同时不让历史元数据把磁盘撑爆，我们补齐了 `FOR SHARE` 唯一最新行反查、检查点锚点链折叠与三层有界在线 Purge（[第三篇](03-real-mysql-journal-failure.md)）；
4. 为了在源表不停写、甚至中途做 `ALTER TABLE` 的条件下无锁并入这套流协议，我们用预闭合起点 `B`、短事务行构造器分页与 `(B, F]` 全镜像右覆盖跑通跨节点并行快照，并用流内多版本 `schemaId` 切批实现卡缝在线演进（[第四篇](04-batch-to-stream-low-high.md)）；
5. 最后回到与 Flink CDC 全局 Barrier 模型的正交对照（[第五篇](05-pekko-vs-flink-cdc.md)），把这套设计换到了什么、付出了什么协议代价、物理上限在哪里，一五一十地摆在台面上。

看清每一项约束背后的代价交换，不神化自己的取舍，也不回避每一处边界细节——这大概就是系统内核设计最有意思的地方。
