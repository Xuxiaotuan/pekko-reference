# Pekko CDC 深入解析（五）：Actor 实体状态机与 Flink 全局数据流图的分布式架构思辨

作者：xuyinyin
[系列导读](README.md) · [第一篇：资源与分片模型](01-why-pekko-for-resident-cdc.md) · [第二篇：事件身份与双路传输](02-source-and-recovery-contract.md) · [第三篇：T/J/D 恢复代数](03-real-mysql-journal-failure.md) · [第四篇：无锁批流融合与 DDL](04-batch-to-stream-low-high.md) · [第五篇：Pekko vs Flink 架构思辨](05-pekko-vs-flink-cdc.md)

> **核心命题**：如果只问“Pekko CDC 和 Flink CDC 谁更强”，得到的永远是片面的口水仗；真正有价值的问题是——**当我们将“海量目录表常驻同步”放进分布式计算理论的坐标系时，“以全局 Chandy-Lamport Barrier 为核心的有向无环数据流图（Flink）”与“以单表 Actor 实体状态机 + 共享持久日志为核心的解耦模型（Pekko）”，究竟在底层做了怎样截然相反的架构权衡？** 本文从源码级状态归属、故障爆炸半径、一致性协议成本与物理吞吐边界四个维度，给出客观而锋利的对比分析。

---

## 一、两种分布式哲学的根本分歧：什么是系统的“命运单元（Unit of Fate）”？

分布式系统设计中最底层的决定，从来不是选什么序列化库或连接池，而是决定**把哪些状态绑进同一个一致性与故障恢复边界（命运单元）**。

Flink CDC（以 3.x 增量快照架构为代表）与本系列构建的 Pekko CDC，恰好站在了分布式计算两大经典流派的两端：

```mermaid
flowchart TB
    subgraph FlinkModel["范式 A：Flink CDC 3.x —— 全局 Barrier 对齐的数据流图 (Job-as-Unit-of-Fate)"]
        FE["MySqlSourceEnumerator<br/>统一发现表 & 分配 Snapshot/Binlog Split"]
        FR["MySqlSourceReader (Parallel Subtasks)<br/>内存缓冲折叠 [low, high] + 切换 BinlogSplit"]
        CB["Chandy-Lamport Checkpoint Barrier<br/>全局对齐算子状态写入 RocksDB / DFS"]
        FS["Stateful Operators & 2PC Sink<br/>流式 Join / Window / Lakehouse Commit"]
        FE --> FR --> CB --> FS
    end

    subgraph PekkoModel["范式 B：Pekko CDC —— 共享捕获日志 + 表级 Actor 实体隔离 (Table-as-Unit-of-Fate)"]
        PC["Sharded SharedMySQLCapture<br/>单源唯一 Binlog 会话 + 前缀屏障"]
        PL["Durable Log L + Artery Direct Push<br/>空间/时间解耦 + 单表配额熔断"]
        PT1["TableActor #1 (独立状态机)<br/>自有 T/J/D + 在线 DDL + 独立退避/暂停"]
        PT2["TableActor #2 (独立状态机)<br/>空闲自动 Passivate (0 常驻堆)"]
        PC --> PL
        PL --> PT1
        PL --> PT2
    end
```

1. **Flink 的哲学是“运行时包办全局一致性”**：整个作业被建模为一张静态或半动态的有向无环算子图（DAG）。周期性的 Checkpoint Barrier 像一把全局同步梳子，从 `MySqlSourceReader` 一路流向最末端的 Sink，将成百上千张表的 Split 进度、算子中间状态和二阶段提交事务统一冻结在同一个全局一致性快照 $C_n$ 里。**算子图（Job）就是最小的命运共同体。**
2. **Pekko 的哲学是“彻底拆碎全局同步，以表为自治实体”**：系统中根本不存在横跨所有表的全局 Barrier。源端捕获器只负责把物理 Binlog 变成不可变的共享日志 `L`；每一张表都是 Cluster Sharding 中一个完全独立的 `TableActor` 实体，拥有自己私有的生命周期、重试预算、Schema 版本、目标端同事务账本 `T` 与进度收据 `J`。**单张表（Entity）就是最小的命运共同体。**

理解了这一根本分歧，接下来所有的优势与短板，都只是这两种哲学在物理定律下的必然推论。

---

## 二、六大核心维度的深度架构对决

### 2.1 维度一：故障爆炸半径（Blast Radius）与毒丸隔离

假设同一个 MySQL 实例下同步着 500 张业务表，凌晨 3 点，第 47 号表的研发人员执行了一条破坏性 DDL（例如删列并将 `VARCHAR(100)` 强转为 `INT`），或者目标库该表磁盘分区写满报错：

- **在 Flink 全局 DAG 模型下**：`MySqlSourceReader` 或下游 Sink 算子抛出未捕获异常，触发 JobManager 级的 Failover Strategy——**整个作业全部 500 张表集体中断回滚至上一个 Checkpoint 重启**；重启后再次读到第 47 号表的同一条毒丸记录，再次崩溃重启，直到耗尽重启策略导致整条同步链路彻底停摆，其余 499 张完全无辜的核心交易表全部陪葬。
- **在 Pekko 表级 Actor 模型下**：异常被严格囚禁在 `TableActor #47` 的私有状态机内——`OnlineDdlTableGraphEvolver` 识别出 `SchemaIncompatible`，当场将第 47 号表置为 Fail-Closed 的 `PAUSED` 状态并释放其流资源；即便某张表暂停太久导致未消费日志增长，`SharedMySQLCapture` 的 `per-table-max-log-bytes` 配额熔断器也会单独切除该表订阅，**其余 499 张表的实时流延迟抖动与错误率严格为 0%**。

### 2.2 维度二：动态表生命周期与 70 万冷表目录的内存斜率

在多租户常驻场景下，“每天动态新增 10 张表、下线 5 张表”以及“登记了海量目录但大多数表长期静默”是常态：

- **Flink CDC 的承载方式**：虽然 Flink CDC 3.x 支持 `scan.newly-added-table.enabled`（通过正则匹配在 Enumerator 侧发现新表）以及 Pipeline YAML 的路由分发，但要精确按业务请求动态增删任意指定表名往往仍需借助 Savepoint 重启作业或维护复杂的外部动态路由规则；更重要的是，已纳入拓扑的每张表在 Enumerator / Reader Checkpoint State（如 `tableSchemas`、`finishedOffsets`）中都是常驻状态，再加上 JobManager + TaskManager + RocksDB/Managed Memory 的固定底座，一套最小高可用集群通常就需要 **`2 GiB ~ 5+ GiB`** 起步的常驻内存。
- **Pekko CDC 的承载方式**：动态加表只是向 `CdcTaskStore` 插入一行意图并向源端打入一条 `SUBSCRIBE` 控制标记 `B`，全程无需重启任何进程或中断已有连接；未激活的冷目录表只存在于外部 SQL 索引中（JVM 堆占用严格为 **0**），已激活但长期无写入的表通过 `ClusterSharding.Passivate` 自动卸载出内存。在相同 K8s 集群实测下，双副本 Capture HA + 双副本 Worker 四节点完整集群常驻总内存仅约 **`1.2 GiB`**。

### 2.3 维度三：全量转流（Incremental Snapshot）的源码级机制差异

对比 Flink CDC 3.6+ 的 [`MySqlSnapshotSplitAssigner`](https://github.com/apache/flink-cdc/blob/release-3.6.0/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/assigners/MySqlSnapshotSplitAssigner.java) / `MySqlHybridSplitAssigner` 与我们的 [`BootstrapRunner`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapRunner.scala) / [`SnapshotChunkWorker`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/SnapshotChunkWorker.scala)，可以看到两种极具启发性的不同解法：

| 关键环节 | Flink CDC 3.x 增量快照源码实现 | Pekko CDC 无锁批流融合实现 | 架构得失剖析 |
|---|---|---|---|
| **源端连接开销** | 快照阶段并发开多个 JDBC 连接切片扫描 + 临时 Binlog 读取核对高低位点；转流后合并为单 `BinlogSplitReader` | 捕获平面始终维持**全局唯一** `SharedMySQLCapture` 连接；快照阶段由各 Worker Pod 的 `SnapshotChunkWorker` 共享集群级有界 JDBC 预算扫描 | Pekko 在多表并发初始化时绝不会额外拉起多条重复的临时 Binlog Dump 流 |
| **高低位点折叠位置** | 在 TaskManager **JVM 堆内存缓冲区**中暂存切片扫描结果并与 `[low, high]` Binlog 折叠后再往下游发送 | **双模式**：审计模式落盘逐页 SHA-256 封存；极速模式**零内存堆积直写目标表**，利用 `FULL` 镜像在 `REPLAYING (B, F]` 按右零半群幂等覆盖 | Flink 若单 Chunk 切分过大或存在热点大字段，TM 堆内存折叠易触发 Full GC / OOM；Pekko 直写模式内存恒定为单页大小（`page-rows=1000`），但要求目标端必须是支持幂等 Upsert 的存储 |
| **分片故障重试粒度** | 某个 `SnapshotSplit` 读取失败触发 TaskManager 算子回滚至最近一次全局 Checkpoint | `SnapshotChunkWorker` 单切片失败直接在内存调度层自动改派其他健康 Worker Pod 重试（最多 3 次），不回滚已完成切片 | Pekko 单切片局部重试开销极小，恢复粒度精确到数千行级 Chunk |

### 2.4 维度四：一致性协议成本 —— 免费午餐不存在

前面说了这么多表级解耦的好处，**那么 Pekko CDC 付出了什么代价？为什么不能盲目神化 Actor 模型？**

答案非常深刻：**当你放弃了 Flink 的全局 Chandy-Lamport Checkpoint Barrier，你就必须自己在应用协议层把一致性一砖一瓦重新证出来！**

- 在 Flink 中，连接器开发者只需实现 `SourceReader.snapshotState(checkpointId)` 返回当前内存中的偏移列表，剩下的全局对齐、状态持久化、回滚协调全由 Flink Runtime 统一兜底；
- 而在 Pekko CDC 中，因为没有全局 Barrier，我们不得不显式构建整套 **`L`（持久捕获日志）+ `I_g`（跨回调确定性组身份）+ `T`（目标库同事务 `group_ledger`）+ `J`（能力收据校验）+ `D`（折叠锚点 ACK 链）+ 三层协同在线 GC**。任何一个环节写错（比如忘了做单表日志配额熔断、忘了停止临时恢复 Actor、或者在每批里误清空了元数据缓存），都会立刻变成线上隐患。**架构的灵活性，是用更高密度的协议不变量换来的。**

### 2.5 维度五：纯内存流水线 vs 持久双路中转的物理吞吐天花板

在物理数据通路上，我们同样要实事求是地承认两者的客观差距：
- **Flink CDC** 的增量事件在单 JVM 或跨 TaskManager Netty 零拷贝 Credit-based 反压通道中纯内存流转，中间**不经过任何外部关系型数据库中转落盘**，因此单表极限增量吞吐可以轻松推到每秒数万行级别；
- **Pekko CDC** 为了实现“Capture 与百千张表状态机彻底解耦 + 单表重启绝不回退源库 Binlog”，规定每一批增量必须先以 `Z1:` 压缩帧持久落盘到状态库 `pekko_capture_log`（哪怕 Worker 侧 94.6% 的批次走 Artery 二进制内存直推省去了读 IOPS，Capture 侧的顺序写 IOPS 依然存在）。在单核/小规格 MySQL 状态库上，单表持续增量吞吐在 **`1,500 ~ 2,500 rows/s`** 量级，全量跨节点快照在 **`35,000+ rows/s`** 量级——足以绰绰有余地喂饱绝大多数 OLTP 业务库同步，但在“单张表每秒几万行超高频写入”的极端吞吐赛道上，受限于关系型状态库的持久落盘物理上限。

### 2.6 维度六：跨表事务可见性与流计算生态（刻意的架构边界）

这是两套系统定位最本质的边界（也是本架构刻意不做越界承诺的地方）：
1. **跨表事务原子可见性**：假设源库同一个事务同时修改了 `orders` 表和 `order_items` 表。由于 Pekko CDC 将两张表拆分为两个独立的分片 `TableActor` 异步并行落库，目标端 `orders` 可能比 `order_items` 早几毫秒可见（保证**单表强因果一致 + 跨表最终一致**，不提供跨表瞬时原子读视图）；而单并发或按事务对齐的流管道更容易施加全局栅栏。
2. **有状态流计算与异构湖仓生态**：当你的核心诉求是在同步过程中实时完成五表双流 Join、滑动窗口聚合、CEP 复杂事件检测，或者开箱即用地写入 Apache Paimon / Iceberg / Doris / Kafka 等数十种异构端时，Flink SQL + Flink CDC 拥有不可替代的统治级生态；Pekko CDC 则是一把专注于**关系型数据库常驻表级复制控制面与极致隔离**的手术刀。

---

## 三、架构选型罗盘：按系统的“第一性矛盾”做决定

把全部六个维度收敛到一张工程决策表上，选型不再有任何模糊地带：

| 你的核心矛盾是什么？ | 推荐架构范式 | 根本原因 |
|---|---|---|
| **单/少源实例下有数千至数十万目录表，需 7×24 常驻，每天高频动态增删单表，绝对不允许单表 DDL/脏数据拖垮全盘，且硬件内存预算敏感** | **Pekko CDC（Actor 实体隔离 + 共享捕获日志）** | 命运粒度精确到单表 $O(1)$，冷表零驻留内存，动态上下线表零作业重启，天然契合平台化多租户表级同步控制面 |
| **需要边采集边做复杂多流 Join / 窗口聚合计算，或单表每秒数万行级极限增量写入数据湖（Paimon / Iceberg / StarRocks）** | **Flink CDC 3.x（全局 Checkpoint DAG + 流计算引擎）** | 纯内存 Netty 流通道无中转落盘瓶颈，Chandy-Lamport 全局状态后端原生支撑复杂有状态算子与湖仓两阶段提交 |

---

## 四、全系列结语：好架构不是堆砌概念，而是对边界的诚实敬畏

回顾这五篇文章的思考脉络：
- 在**[第一篇](01-why-pekko-for-resident-cdc.md)**中，我们拒绝把 70 万张目录表粗暴映射成 70 万个连接或命运耦合的大作业，拆开了 $N / S / A(t)$ 与双层分片边界；
- 在**[第二篇](02-source-and-recovery-contract.md)**中，我们直面无跨库 2PC 的现实，用确定性事件组身份 $I_g$、Artery 直推 + 持久日志 `L` 双路协议，以及同事务 `group_ledger` 换取了精确重放与 80%+ 的状态库写削峰；
- 在**[第三篇](03-real-mysql-journal-failure.md)**中，我们拆穿了“单 Offset 恢复”的幻觉，建立起 `T / J / D` 三坐标恢复代数、异常二分退避法则与三层在线常数空间 GC；
- 在**[第四篇](04-batch-to-stream-low-high.md)**中，我们从跨重启游标漏行反例出发，证明了 `FULL` 镜像下跨节点并行直扫与 `(B, F]` 回放的右零半群收敛性，并将无损 Online DDL 纳入流内版本演进；
- 在**[第五篇](05-pekko-vs-flink-cdc.md)**中，我们将这套设计与 Flink CDC 置于同一把分布式标尺下审视，既看清了表级实体隔离的锋利优势，也坦诚剖析了它在协议复杂度与跨表事务栅栏上的天然代价。

分布式系统里从来没有银弹。真正有生命力的工程架构，不在于宣称自己“无所不能”，而在于**想清楚每一条不变量由哪一行代码守护、每一个故障窗口在何时安全熔断、以及每一份性能收益背后支付了怎样的设计成本**。
