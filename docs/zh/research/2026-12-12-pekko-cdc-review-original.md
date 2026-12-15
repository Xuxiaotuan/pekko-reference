# Pekko CDC 论文与开源项目对照研究原始记录

> 2026-12-12 归档。以下为针对 `998d920` 的完整研究答复，正文仅将本机文件链接换成对应提交的 GitHub 链接。评分是当时的主观判断，集群状态和测试数属于当次观测。后续勘误、代码变动和新增实验见[架构深度分析](2026-12-12-pekko-cdc-architecture-deep-dive.md)。

---

我重新看了你项目最新的 `998d920`，也检索了相关论文、数据库厂商的技术文档，并直接读取了 TiCDC、Flink CDC、Debezium、Vitess 的部分核心源码。

**我的判断是，这个项目已经具备独立的技术研究价值。尤其是多表常驻 CDC、表级故障隔离、共享日志和 Actor 调度这几个方向，值得继续深入。**

但距离一个能长期稳定运行、能够证明数据一致性、可以放心交给其他团队使用的 CDC 产品，还有几道关要过。

其中有些问题，我这次已经通过本地实验复现了。

---

# 一、我怎么评价你这个项目

先给一个相对主观的工程评价。评分依据是当前代码、实验记录和本轮验证，满分 10 分。

| 评价维度 | 评分 | 我的评价 |
|---|---:|---|
| 架构设计 | 8.5 | Capture 与 Worker 分离，状态职责清晰 |
| 技术研究价值 | 8.5 | 多表常驻、冷热调度、局部恢复有明确研究空间 |
| CDC 核心原理 | 8.0 | 已经深入快照、Binlog、位点、重放和幂等 |
| 故障恢复设计 | 7.5 | 有完整思路，部分极端窗口还缺验证 |
| 数据一致性 | 7.0 | 已有较强保障，仍存在并行顺序和证据保留问题 |
| 性能优化 | 7.0 | 有真实测量和消融实验，规模扩大后仍有明显瓶颈 |
| 万表扩展能力 | 6.0 | 已经进入实机万表实验阶段，完整收敛尚未证明 |
| 测试与实验 | 7.5 | 有故障注入、负面结果和回归测试，真库覆盖仍需增强 |
| 代码可维护性 | 7.0 | 模块划分合理，部分并发状态和 JDBC 逻辑复杂 |
| 生产成熟度 | 5.5 | 长期稳定性、实例故障、容量和运维验证不足 |

**综合来看，我会给它 7.5 分左右。**

作为个人主导的分布式数据系统项目，这个完成度已经相当高。作为生产级基础设施，评价标准还要更严格。

我尤其认可你愿意把实验失败、错误归因和撤回结论记录下来。这对做系统研究非常重要。

---

# 二、真正值得你研究的论文

以下论文均有可访问的原文或正式出版页面。我把预印本、技术报告和正式发表的论文分别标明。

## 1. DBLog —— 你的快照算法最直接的参考

**DBLog: A Watermark Based Change-Data-Capture Framework**

- 作者 Andreas Andreakis、Ioannis Papapanagiotou
- Netflix，2020 年
- 类型为 arXiv 预印本

[论文原文](https://arxiv.org/abs/2010.12597) · [PDF](https://arxiv.org/pdf/2010.12597)

这篇论文解决的问题与你非常接近。

数据库一直在写入，如何一边读取历史数据，一边消费增量日志，同时避免快照覆盖更新的数据？

DBLog 使用低水位和高水位包围快照读取窗口，根据该窗口内发生的变更消除冲突。

```mermaid
flowchart LR
    A[写入低水位 LOW] --> B[读取一批快照数据]
    B --> C[写入高水位 HIGH]
    C --> D[消费窗口内的变更日志]
    D --> E[消除相同主键的快照冲突]
    E --> F[输出有效数据]
```

你的项目使用了另一种具体实现方式。

```mermaid
flowchart LR
    A[订阅屏障 B] --> B[并行读取快照]
    B --> C[写入完成屏障 F]
    C --> D[重放 B 到 F 的变更]
    D --> E[进入 STREAMING]
```

两者都需要解决快照与日志之间的一致性问题，但冲突处理和恢复条件存在区别。

### 值得优化的地方

你的实现可以进一步支持以下能力。

- 单个 Chunk 的独立恢复。
- 已完成 Chunk 的提前释放。
- 热点 Chunk 的动态拆分。
- 根据增量积压动态调整快照速度。
- 限制长时间快照产生的日志保留压力。

你已经有并行快照的基础，下一步可以重点研究快照期间的资源消耗和恢复代价。

---

## 2. DBLog 的正确性研究 —— 我最建议你读的一篇新论文

**A Theoretical Study of DBLog: Certified Virtual Cuts for a Snapshot-Equivalent Replay of Live Databases**

- 作者 Andreas Andreakis
- 2026 年 5 月
- 类型为 arXiv 预印本

[论文原文](https://arxiv.org/abs/2605.31475) · [PDF](https://arxiv.org/pdf/2605.31475)

这篇论文特别适合你现在的阶段。

作者进一步研究了 DBLog 为什么能够恢复出某一日志位置对应的数据库状态，并提出了 Virtual Cut 的形式化描述。

你现在的项目已经实现了：

- `B` 订阅屏障。
- `F` 快照完成屏障。
- `(B,F]` 增量重放。
- 捕获日志覆盖证明。
- Journal 持久化进度。
- `/verify` 同一切面对账。

接下来可以尝试证明你自己的算法。

例如，对表 \(i\)，定义：

\[
S_i(F)=Replay(Snapshot_i,L_i(B,F])
\]

要证明最终满足：

\[
S_i(F)=Source_i(F)
\]

这个等式在你的系统中成立，需要明确若干前提。

- 快照读取覆盖所有应读取的主键范围。
- 日志完整覆盖快照期间的变化。
- 更新和删除包含足够的行镜像。
- 主键迁移得到正确处理。
- 重放满足必要的顺序约束。
- Schema 演进没有破坏重放前提。

**这非常值得发展成你自己论文的核心理论部分。**

DBLog 论文的证明不能直接移植到你的算法上，因为你的快照写入、日志重放和并行提交协议都有自己的状态转换。

---

## 3. 阿里云 DTS —— 对你的万表问题最有参考价值

**Towards Millions of Database Transmission Services in the Cloud**

- Fan 等人
- Alibaba Cloud
- PVLDB，2024 年，Volume 17

[VLDB 论文原文 PDF](https://www.vldb.org/pvldb/vol17/p4001-fan.pdf)

这篇论文建议你重点阅读。

阿里云 DTS 关注大规模数据库传输服务，讨论了资源调度、服务等级目标、数据合并和批量处理等问题。

它与你当前遇到的万表瓶颈高度相关。

你目前的问题已经涉及多个资源维度。

```mermaid
flowchart TD
    A[10000 张订阅表] --> B[Capture 准入与注册]
    A --> C[Worker 激活与恢复]
    A --> D[快照任务调度]

    B --> E[状态库连接池]
    C --> E
    D --> E

    B --> F[源库资源]
    D --> F

    C --> G[目标库连接池]
    D --> G

    E --> H[等待和积压]
    F --> H
    G --> H
```

### 你应该借鉴什么

引入基于资源反馈的调度机制。

当前项目已经有：

- Bootstrap Admission。
- QoS。
- Token Bucket。
- `candidatePage`。
- `maxPendingOperations`。
- Snapshot 并发限制。
- Worker 唤醒窗口。

这些是很好的基础。

下一步可以把它们连接成一个能够根据运行状态调整准入速度的调度器。

例如：

| 运行信号 | 调度行为 |
|---|---|
| State JDBC 获取连接时间持续升高 | 减少新表准入 |
| 已运行表的增量延迟升高 | 优先保障增量消费 |
| Capture 日志增长超过回收速度 | 降低快照并发 |
| 目标库提交延迟升高 | 降低目标写入并发 |
| 持续存在空闲资源 | 小幅增加准入额度 |
| 某张表长期等待 | 提升该表调度优先级 |

这里最重要的优化目标，是让系统在压力下仍然保持已有订阅正常复制，同时逐步消化新任务。

---

## 4. Flink 的分布式快照论文

**Lightweight Asynchronous Snapshots for Distributed Dataflows**

- Paris Carbone 等人
- 2015 年
- 类型为 arXiv 论文

[论文原文](https://arxiv.org/abs/1506.08603) · [PDF](https://arxiv.org/pdf/1506.08603)

这是理解 Flink Checkpoint 的重要论文。

Flink 需要协调分布式计算图的状态恢复。你的项目则围绕每张表分别建立恢复进度。

两种设计的差异很值得研究。

| 维度 | Flink Checkpoint | 你的 Pekko CDC |
|---|---|---|
| 恢复协调范围 | 作业计算图 | 表级状态机及共享捕获域 |
| 恢复依据 | Checkpoint 状态 | Journal、共享日志、目标账本 |
| 状态组织 | 算子与分区 | TableActor 与持久化状态 |
| 多表故障隔离 | 受作业拓扑和恢复策略影响 | 可对部分表级故障独立处理 |
| 跨表一致性 | 可以在计算图层面协调 | 当前以表级进度为主 |
| 动态订阅 | 依赖连接器及作业设计 | 已提供任务生命周期接口 |

你的架构最值得强调的研究问题是：

> 当一个 CDC 系统管理成千上万张生命周期不同的表时，恢复协调范围应该如何划分？

这个问题比单纯比较两套系统谁的吞吐高，更能体现你的技术价值。

---

## 5. MillWheel —— 流式处理、去重与恢复

**MillWheel: Fault-Tolerant Stream Processing at Internet Scale**

- Tyler Akidau 等人
- Google
- PVLDB，2013 年

[Google Research 原文](https://research.google/pubs/millwheel-fault-tolerant-stream-processing-at-internet-scale/)

MillWheel 对持久化状态、消息去重、故障恢复和处理进度进行了系统性的讨论。

你的设计与它有一些共同关注点。

| MillWheel 研究的问题 | 你项目中的对应机制 |
|---|---|
| 消息身份 | `groupId` |
| 持久化状态 | BootstrapJournal |
| 重复处理 | GroupLedger |
| 恢复重放 | Shared Capture Log |
| 处理进度 | Consumer ACK、Journal Floor |
| 独立处理单元 | TableActor |

我建议从这篇论文借鉴一个原则：

**每一个可以对外宣称的处理进度，都需要有对应的持久化事实。**

比如系统可以分别展示：

- 已捕获位置。
- 已写入目标库位置。
- 已持久化 Journal 位置。
- 已确认消费位置。
- 可以安全回收的位置。

你已经有这些机制的大部分基础，可以进一步把它们做成清晰的进度模型。

---

## 6. RIFL —— 解决你账本保留期问题的重要论文

**Implementing Linearizability at Large Scale and Low Latency**

- Collin Lee 等人
- Stanford University
- SOSP 2015

[斯坦福大学论文 PDF](https://web.stanford.edu/~ouster/cgi-bin/papers/rifl.pdf)

这是我认为你当前非常需要研究的一篇分布式系统论文。

RIFL 讨论了四个核心问题：

1. 请求身份如何唯一确定。
2. 完成记录如何持久化。
3. 重试如何找到原来的完成记录。
4. 什么时候可以安全删除完成记录。

前三个问题，你已经做了大量工作。

第四个问题仍值得深入。

你的目标账本目前按照 `committed_at` 和保留分钟数执行删除，K8s 配置里是 60 分钟。

[GroupLedgerStore.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala#L216) · [Worker 配置](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/support/deploy/kubernetes/cdc-runtime/application-cdc-worker.conf#L102)

假设出现下面的故障窗口。

```mermaid
sequenceDiagram
    participant W as Worker
    participant T as Target MySQL
    participant J as Journal
    participant G as Ledger GC

    W->>T: 提交业务数据和去重账本
    T-->>W: COMMIT 成功
    W--xJ: Journal 持久化前崩溃
    Note over W,J: 该任务长时间未恢复
    G->>T: 删除超过60分钟的账本
    W->>J: 恢复旧进度
    W->>T: 重放历史变更
    Note over W,T: 原来的去重证据已经不存在
```

这不必然造成最终数据错误，部分完整行 Upsert 重放仍然可以收敛。但系统已经失去了判断该变更是否执行过的持久化证据。

### 我的建议

把账本删除条件发展为：

\[
GCEligible(g)=Expired(g)\land RecoverySafe(g)
\]

同时满足：

- 已超过最低保留时间。
- 对应订阅的持久化恢复位置已经越过该条变更。
- 当前没有仍可能从该位置之前重放的有效执行代际。

这会涉及账本与订阅、代际、日志序号之间的关联，需要评估新增索引及写放大。

你目前的共享日志已经有 `journal_floor` 的安全回收设计，目标账本也可以沿用相同的设计原则。

这是我最建议你继续研究的正确性方向之一。

---

## 7. Orleans —— 你的 Actor 架构理论基础

**Orleans: Distributed Virtual Actors for Programmability and Scalability**

- Philip A. Bernstein 等人
- Microsoft Research
- 2014 年技术报告

[微软研究院原文 PDF](https://www.microsoft.com/en-us/research/wp-content/uploads/2016/02/Orleans-MSR-TR-2014-41.pdf)

这篇论文研究虚拟 Actor、按需激活、自动回收以及分布式资源管理。

与你的设计有非常自然的对应关系。

| Orleans | Pekko CDC |
|---|---|
| Virtual Actor | TableActor |
| Actor Identity | taskId / subscriptionId |
| Activation | Start / StartRecovered |
| Deactivation | Passivation |
| Distributed placement | Cluster Sharding |
| Durable State | BootstrapJournal |
| Reactivation | Push / Wake / Recovery |

这里我认为你应该继续坚持 Actor 设计。

因为你的业务对象有明确的生命周期：

```text
创建订阅
    ↓
等待 Capture
    ↓
执行快照
    ↓
增量追平
    ↓
持续同步
    ↓
空闲钝化
    ↓
数据到来后重新激活
```

这个模型和 Actor 非常匹配。

真正需要进一步研究的是，Actor 钝化之后，数据库扫描、任务目录、缓存、指标和共享日志仍然需要付出多少成本。

Actor 实例消失只是其中一个维度。

---

## 8. DBSP —— 研究你的 ZSet 合并机制

**DBSP: Automatic Incremental View Maintenance for Rich Query Languages**

- Mihai Budiu 等人
- PVLDB，2023 年

[论文原文](https://arxiv.org/abs/2203.16684)

你项目已经有：

[CdcZSetBatchFolder.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/common/src/main/scala/cn/xuyinyin/magic/cdc/algebra/CdcZSetBatchFolder.scala)

例如，同一个主键在一个批次中经历：

```text
INSERT id=1 value=100
UPDATE id=1 value=200
UPDATE id=1 value=300
DELETE id=1
```

在满足特定初始状态和最终状态语义时，可以消除部分无效写入。

DBSP 值得借鉴的是它使用代数方式明确增量计算的正确性条件。

你可以对自己的合并算法建立一个核心性质：

\[
Apply(S,E)=Apply(S,Fold(E))
\]

其中：

- \(S\) 是合法的目标初始状态。
- \(E\) 是原始变更序列。
- \(Fold(E)\) 是合并后的变更序列。

然后使用随机生成的变更序列验证：

- 主键变更。
- 删除后重新插入。
- 唯一索引值交换。
- 复合主键。
- 重复重放。
- 快照重放与正常增量的差异。

你当前的实现属于特定 CDC 语义下的事件合并。DBSP 能帮助你建立更严谨的验证方法。

---

# 三、最值得对标的真实开源项目

我建议优先研究以下五个项目。

| 项目 | 最值得学习的部分 | 与你的相关程度 |
|---|---|---|
| [TiCDC](https://github.com/pingcap/ticdc) | 冲突检测、进度管理、调度、故障恢复 | 极高 |
| [Vitess](https://github.com/vitessio/vitess) | VReplication、VDiff、在线迁移 | 极高 |
| [Apache Flink CDC](https://github.com/apache/flink-cdc) | 增量快照、分片恢复、Schema 演进 | 极高 |
| [Debezium](https://github.com/debezium/debezium) | 日志解析、快照窗口、数据库兼容性 | 极高 |
| [Alibaba Canal](https://github.com/alibaba/canal) | Binlog 订阅、存储、ACK 与消费协议 | 高 |

其中，我认为 **TiCDC 和 Vitess 对你下一阶段的帮助最大**。

## 3.1 TiCDC —— 最值得深入读源码

我直接查看了它当前的 MySQL Sink 冲突检测实现。

[TiCDC 冲突键生成源码，固定提交](https://github.com/pingcap/ticdc/blob/e8effbeaa49a31bf228a80e1b0bbf94931fa2451/downstreamadapter/sink/mysql/causality/helper.go)

它的处理非常值得借鉴。

它在生成冲突键时会考虑：

- 主键。
- 唯一索引。
- 多列索引。
- 索引前缀长度。
- 字符串排序规则。
- 无法识别的排序规则所需的保守处理。

我看到这里以后，重新检查了你项目的并行写入逻辑，发现了一个之前审查没有覆盖到的风险。

后面会详细讲。

此外，TiCDC 的 `ResolvedTS` 和 `CheckpointTS` 也值得你研究。它明确区分已经能够确定的源端进度和下游已经完成的进度，同时定义了单表与跨表的事务一致性范围。

[TiCDC 官方架构文档](https://docs.pingcap.com/tidb/v8.1/ticdc-architecture/)

---

## 3.2 Vitess —— 最值得学习它的数据校验

Vitess 里面有两个特别适合你的模块。

- VReplication。
- VDiff。

[VDiff 官方文档](https://vitess.io/docs/24.0/reference/vreplication/vdiff/) · [VDiff 核心源码](https://github.com/vitessio/vitess/blob/main/go/vt/vttablet/tabletmanager/vdiff/table_differ.go)

我查看了它的源码，它会协调复制流的位置、等待目标端到达指定位置，然后建立用于对比的快照。

你当前的 `/verify` 已经实现了比较有价值的同一切面对账。

但还缺一个重要能力。

**当用户发现数据不一致时，系统能否直接告诉他具体哪几行错了？**

比如当前结果：

```json
{
  "status": "verified",
  "consistent": false,
  "sourceRowsScanned": 1000000,
  "targetRowsScanned": 1000000
}
```

未来可以进一步返回这样的结果。下面是建议的接口示例。

```json
{
  "consistent": false,
  "missingRows": 2,
  "extraRows": 2,
  "differentRows": 1,
  "differences": [
    {
      "primaryKey": 10086,
      "column": "amount",
      "source": "120.00",
      "target": "100.00"
    }
  ]
}
```

这是从 CDC 引擎走向完整数据同步产品非常关键的一步。

---

## 3.3 Flink CDC —— 重点学习快照恢复

我查看了 Flink CDC 3.6 的快照分配器。

[MySqlSnapshotSplitAssigner.java](https://github.com/apache/flink-cdc/blob/release-3.6/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/assigners/MySqlSnapshotSplitAssigner.java)

它会维护：

- 已处理的表。
- 尚未分配的 Split。
- 已经分配的 Split。
- 已完成 Split 的 Offset。
- 当前分片状态。
- Checkpoint 完成情况。

[MySQL CDC 3.6 官方文档](https://nightlies.apache.org/flink/flink-cdc-docs-release-3.6/docs/connectors/flink-sources/mysql-cdc/)

你已经实现了自己的并行快照和 Journal 恢复机制。

我建议后续重点对比以下实验：

| 实验 | 需要测量的指标 |
|---|---|
| 快照完成 25% 时杀 Worker | 重扫行数 |
| 快照完成 90% 时杀 Worker | 重复读取和重复写入 |
| 单个 Chunk 失败 | 影响多少其他 Chunk |
| 快照期间持续更新热点行 | 最终内容及积压量 |
| 快照期间频繁迁移主键 | 丢失、重复及恢复结果 |
| 快照过程中扩缩容 | 重新调度开销 |

这些实验比一次完整快照的峰值吞吐更能反映系统成熟度。

---

## 3.4 Debezium —— 继续复用已有能力

你当前已经使用 Debezium 作为 MySQL 捕获的重要基础。

我查看了它的增量快照实现，里面有明确的窗口开启、关闭和去重逻辑。

[AbstractIncrementalSnapshotChangeEventSource.java](https://github.com/debezium/debezium/blob/main/debezium-connector-common/src/main/java/io/debezium/pipeline/source/snapshot/incremental/AbstractIncrementalSnapshotChangeEventSource.java) · [官方 MySQL 文档](https://debezium.io/documentation/reference/stable/connectors/mysql.html)

建议继续复用 Debezium 在以下方面的积累：

- Binlog 解析。
- 数据库版本兼容性。
- GTID。
- Schema History。
- 特殊数据类型。
- 数据库连接生命周期。

你自己的主要研究精力可以集中在：

- 多表调度。
- 自定义快照协议。
- 持久化恢复。
- 故障隔离。
- 数据校验。

这也是你最有机会做出差异化的地方。

---

## 3.5 Canal —— 研究共享日志和 ACK

Canal 将 Binlog 解析、事件存储、客户端消费和 ACK 分成不同职责。

它提供的 `getWithoutAck`、`ack`、`rollback` 等机制，可以作为你共享日志消费协议的对照。

[Canal 官方开发者指南](https://github.com/alibaba/canal/wiki/Developer-Guide-en)

你的共享日志中增加了更细粒度的 Journal 恢复证明、订阅代际、覆盖屏障以及消费者回收条件。

这些能力应该保留，并继续控制其运行成本。

---

# 四、重新检查你的最新代码，有哪些问题已经解决了

这里需要更新我上次的审查结果。

你最近又进行了不少修改。当前检查的代码版本为：

`998d920eea7339fb532da8e83ec81d877c39803f`

[最新提交](https://github.com/xuxiaotuan/pekko-reference/commit/998d920eea7339fb532da8e83ec81d877c39803f)

| 上次发现的问题 | 本次核查结果 |
|---|---|
| 并行写入先提交账本导致重试漏写 | 已修改，分桶内原子提交，回归测试通过 |
| 插入和删除分到不同 Bucket | 已修改，回归测试通过 |
| 多位 BIT 被转成 Boolean | 已修改，项目有真库验证记录 |
| PostgreSQL 混淆同名表 | 解码层已修改，相关测试通过 |
| PostgreSQL 漏掉 TRUNCATE | 解码层已修改，完整真库恢复仍需验证 |
| Worker 大量同时唤醒 | 已增加窗口和未完成请求限制 |
| 批量注册一条异常影响整页 | 已增加单行拒绝处理 |
| ACK 回收与证明读取竞争 | 已增加针对性恢复检查和回归测试 |

这说明项目确实在向前推进。

本次我还重新运行了 10 个相关测试套件。

| 模块 | 通过 | 失败 | 取消 |
|---|---:|---:|---:|
| Common | 10 | 0 | 0 |
| Capture | 12 | 0 | 0 |
| Worker 独立 JVM 复测 | 20 | 0 | 3 |
| **合计** | **42** | **0** | **3** |

需要说明，首次通过 sbt 连续执行时，Worker 有一项因为找不到 H2 JDBC Driver 而失败。使用独立 JVM 重新执行 Worker 套件后，20 项全部通过。另外三项需要真实 MySQL 连接配置，本轮取消。

这也暴露出测试执行环境存在稳定性问题。

---

# 五、这次新发现的几个重要问题

## P0：SubSpan 并行路径仍然可能破坏数据库的主键顺序

这是我对照 TiCDC 源码后发现的。

你现在有三种增量写入策略：

```scala
Serial
SubSpan
Bucketed
```

其中 Bucketed 已经有了一个正确的防护措施。

对于无法确认字符串排序规则的主键，只允许整数类型进入分桶并行路径。

[MySQLCdcApplyEngine.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala#L247)

但 SubSpan 仍然使用：

```scala
MurmurHash3.stringHash(canonicalKeyJson)
```

[SubSpanBatchPipeline.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala#L218)

问题在于，数据库判断两个键是否相等，可能使用不同于 JVM 字符串的规则。

### 本次实际测试结果

我使用你项目自己的 JSON 规范化方法和四路哈希进行了测试。

| 主键内容 | 分配的 Lane |
|---|---:|
| `"A"` | 2 |
| `"a"` | 0 |
| `"abc"` | 1 |
| `"ABC"` | 0 |
| `"abc "` | 0 |

对于不区分大小写的 MySQL Collation，`A` 和 `a` 可以表示同一个键。

即使使用你自动建表时采用的 `utf8mb4_bin`，也要考虑尾部空格。MySQL 官方文档明确说明了该排序规则的 `PAD SPACE` 属性。

[MySQL 官方排序规则说明](https://dev.mysql.com/doc/refman/8.0/en/charset-binary-collations.html)

假设源端按顺序发生：

```sql
DELETE FROM orders WHERE id = 'abc';

INSERT INTO orders(id, amount)
VALUES ('abc ', 100);
```

当数据库认为这两个键相等，而两条变更进入不同 Lane，就存在后面的插入先完成、前面的删除随后执行的风险。

目前已经证明哈希分配存在差异，真实数据库最终错写仍需要故障调度实验确认。

### 为什么 TiCDC 值得学习

TiCDC 的实现会读取索引元数据和排序规则，并尽量按照数据库的比较语义生成冲突键。如果不支持某种排序规则，它会选择更保守的冲突范围。

[TiCDC 对应源码](https://github.com/pingcap/ticdc/blob/e8effbeaa49a31bf228a80e1b0bbf94931fa2451/downstreamadapter/sink/mysql/causality/helper.go#L146)

### 推荐修法

第一阶段先保证正确性。

| 主键类型 | 建议策略 |
|---|---|
| 整数主键 | 允许并行 |
| 多列整数主键 | 允许并行 |
| 排序语义已明确支持的字符串主键 | 允许并行 |
| 无法确定排序语义的字符串主键 | 串行 |
| 无法确定依赖关系的唯一索引 | 串行或共享冲突槽 |

第二阶段再实现基于数据库 Collation 的统一冲突键生成。

需要同时覆盖 `SubSpanBatchPipeline` 和 `CausalitySlotDetector`。

这项应该优先于继续提升并发度。

---

## P0：唯一索引发现失败会被当成没有唯一索引

我在这里发现了一个需要重点处理的错误路径。

[BootstrapTarget.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala#L43)

当前逻辑类似：

```scala
try {
  // 查询唯一索引
} catch {
  case NonFatal(_) => Vector.empty
}
```

查询唯一索引可能因为以下原因失败：

- JDBC 连接异常。
- 元数据查询超时。
- 数据库权限不足。
- 驱动异常。

这些情况都会返回空集合。

而后续运行策略根据集合是否为空决定是否启用唯一键冲突保护。

[CdcTableSessionFactory.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala#L202)

这样就可能错误选择并行策略。

### 推荐修法

明确区分三种状态：

```scala
sealed trait UniqueKeyDiscovery

case object NoUniqueKeys extends UniqueKeyDiscovery

case class KnownUniqueKeys(
  keys: Vector[Vector[String]]
) extends UniqueKeyDiscovery

case class DiscoveryFailed(
  cause: Throwable
) extends UniqueKeyDiscovery
```

当发现失败时：

- 对临时异常进行有限重试。
- 在能确认串行安全时降级到串行。
- 无法确认目标约束时阻止任务启动。
- 输出明确的错误原因和指标。

这一项有直接的源码依据，尚未通过真实数据库元数据故障注入验证后果。

---

## P1：Journal 合并写入的 500ms 刷新条件，实际可能一直等待

**这项我已经在最新代码上复现。**

相关代码：

[TableCdcGraph.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala#L220)

当前判断条件为：

```scala
val shouldFlush =
  coalesceEvery <= 1 ||
  isTailBatch ||
  batchesSinceAck >= coalesceEvery ||
  (now - lastAckFlushMs) >= 500L
```

看起来像是最长等待 500ms。

但是这个条件只有在下一批数据执行 `finalizeBatch` 时才会判断。

如果最后一批写入以后，数据库突然安静下来，就缺少持续触发刷新的事件。

### 我的复现实验

使用项目实际的 `TableCdcGraph`，配合测试 Source、Sink 和 Journal。

配置：

```text
batchSize = 500
coalesceAckBatches = 8

连续发送两个完整批次
随后保持流打开
不再发送任何数据
```

结果：

| 时点 | 目标提交次数 | Journal 持久化次数 | ACK 次数 | 最新 Journal |
|---|---:|---:|---:|---|
| 第一批完成 | 1 | 1 | 1 | batch-1 |
| 第二批完成并空闲 1.8 秒 | 2 | 1 | 1 | batch-1 |
| 正常关闭流 | 2 | 2 | 2 | batch-2 |

实际捕获的执行顺序：

```text
空闲期间
T → J → L → T

关闭之后
T → J → L → T → J → L
```

这意味着第二批数据已经提交，但恢复位置暂时停在第一批。

### 可能产生的影响

- 冷表存在额外重放。
- 已处理日志无法及时回收。
- 消费进度看起来落后。
- 同切面对账可能等待已经写完的数据。
- 长时间空闲后发生故障，需要依赖旧账本完成恢复。

### 推荐修法

让 Journal 刷新真正具备时间触发能力。

```mermaid
flowchart TD
    A[目标事务提交成功] --> B[记录待持久化进度]
    B --> C{达到批次数量?}
    C -->|是| F[串行持久化 Journal]
    C -->|否| D[启动或保留刷新定时器]
    D --> E{达到最长等待时间?}
    E -->|是| F
    E -->|否| B
    F --> G[确认 Consumer ACK]
```

实现时要注意，定时器和正常批次处理必须通过同一条串行进度更新路径，防止旧位点覆盖新位点。

这个问题建议尽快修。

---

## P1：万表模式下，限制了唤醒数量，但候选查询仍然可能过大

你刚提交的 `998d920` 已经解决了一部分唤醒风暴问题。

当前流程：

```text
查询需要唤醒的任务
        ↓
查询所有存在积压的订阅
        ↓
查询对应任务信息
        ↓
构建候选集合
        ↓
WakeWindow 限制本轮数量
        ↓
发送 Actor 消息
```

对应源码：

[ShardedCdcWorkerService.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/ShardedCdcWorkerService.scala#L198)

其中还存在一个值得优化的查询。

[CaptureLogQuerySupport.scala](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogQuerySupport.scala#L150)

它涉及：

```sql
SELECT DISTINCT l.subscription_id
FROM pekko_capture_log l
LEFT JOIN (
    SELECT subscription_id,
           MAX(GREATEST(observed_floor, journal_floor))
    FROM pekko_capture_consumers_v1
    ...
    GROUP BY subscription_id
) cf
...
```

在积压较多时，系统仍有可能先查询并构建大量候选，再从中选择少量任务执行。

本次确认了查询结构，实际 SQL 扫描量仍需 MySQL 执行计划和运行指标验证。

### 你之前的实验数据很说明问题

根据项目自己的历史实验记录：

| 观测窗口 | STREAMING 任务变化 | 平均速度 |
|---|---|---:|
| 初期 | 2848 → 3109 | 约 87 张/分钟 |
| 中间窗口 | 3953 → 4730 | 约 7.35 张/分钟 |
| 后续窗口 | 4730 → 4975 | 约 0.38 张/分钟 |

[万表冷启动实验记录](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/docs/zh/research/2026-12-11-wake-burst-state-pool.md#L22)

这些历史窗口跨越不同部署，不能直接归因给某一项代码，也不能代表最新版本性能。

但它们提示了一个非常重要的研究问题。

**随着成功激活的表越来越多，新增一张表的成本是否也在持续增长？**

### 我的建议

增加轻量级的订阅待处理状态投影。

例如：

```text
subscription_id
latest_group_seq
durable_consumer_seq
has_pending_work
next_wakeup_at
```

让 Worker 的兜底调度优先读取有积压且满足唤醒条件的订阅，并通过索引和分页限制每轮查询规模。

完整共享日志仍然是最终恢复依据。

这里需要特别评估投影维护带来的额外写入，先通过 `EXPLAIN ANALYZE` 和不同积压比例的实验判断收益。

---

# 六、你的万表架构还能怎么优化

我建议未来把系统演进成下面这种结构。

```mermaid
flowchart TB
    A[MySQL / PostgreSQL] --> B[Capture Domain]

    B --> C[(Shared Capture Log)]
    B --> D[增量变更直推]
    B --> E[待处理订阅投影]

    E --> F[自适应调度器]

    G[状态库连接等待] --> F
    H[目标库提交延迟] --> F
    I[增量积压与日志容量] --> F
    J[任务等待时间] --> F

    F --> K[Worker Cluster Sharding]

    K --> L[热点 TableActor]
    K --> M[普通 TableActor]
    K --> N[冷表按需激活]

    C --> L
    C --> M
    C --> N

    D --> L
    D --> M
    D --> N

    L --> O[统一冲突检测与写入策略]
    M --> O
    N --> O

    O --> P[(业务数据与账本事务)]
    P --> Q[持久化 Journal]
    Q --> R[安全恢复位置]
    R --> S[日志与账本回收]

    R --> T[同切面校验与差异定位]
```

其中大部分模块你已经拥有。

我建议重点补充三个能力：

1. 自适应资源调度。
2. 基于数据库实际语义的冲突检测。
3. 基于恢复进度的安全回收。

它们都能在现有 Scala、Pekko、JDBC 技术栈上继续发展。

---

# 七、你和 Flink CDC 相比，真实水平怎么样

根据你项目已经公开记录的同规格实验：

| 指标 | Pekko CDC | Flink CDC 3.6 |
|---|---:|---:|
| 12.8 万行快照 | 10.81 秒 | 12.52 秒，P=4 |
| 快照吞吐 | 11,839 rows/s | 10,226 rows/s |
| 4,995 行突发写入 | 1,873 rows/s | 2,600 rows/s |
| 19,980 行压力写入 | 3,187 rows/s | 3,865 rows/s |
| 压力写入 P95 | 4,204 ms | 4,340 ms |
| 常驻内存 | 1,572 MiB | 920 MiB |

[项目 README 实验数据](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/README.md#L56)

这是仓库里的历史实验，本轮没有重新运行这组性能测试。

从这些数据可以看出：

- 你的快照性能已经有竞争力。
- 增量吞吐仍然存在差距。
- 单次压力实验中的 P95 非常接近。
- 小规模部署下，你的常驻内存成本更高。
- 你的多表独立恢复优势还需要更大规模的对照实验来证明。

如果是我来设计下一轮对比，我会重点测这些场景：

| 场景 | 真正想回答的问题 |
|---|---|
| 100 张表，10 张活跃 | 冷热分离能否降低成本 |
| 1000 张表，20 张活跃 | 调度成本是否随目录持续增加 |
| 10000 张表，100 张活跃 | 常驻资源是否可控 |
| 运行中新增 100 张表 | 是否影响原有表延迟 |
| 一张表出现不兼容 DDL | 其他表是否持续复制 |
| 单个 Worker 崩溃 | 需要恢复多少张表 |
| Capture 崩溃 | 从故障到新数据可见需要多久 |
| 状态库重启 | 能否自动恢复，不需人工清理 |
| 目标库不可用 30 分钟 | 恢复后能否完整追平 |
| 目标库不可用超过账本保留期 | 幂等证据是否仍然充分 |

这些场景更能体现你的架构选择是否成立。

---

# 八、你现在的两台小主机，应该怎样利用

我这次也通过 SSH 只读检查了 `bigdata-lab`。

| 项目 | 本次实际状态 |
|---|---|
| xjw | Ready |
| xxt | Ready |
| Capture 镜像 | `998d920` |
| Worker 镜像 | `998d920` |
| Capture 期望副本数 | 0 |
| Worker 期望副本数 | 0 |
| Capture 节点选择器 | xjw |
| Worker 节点选择器 | xjw |

当前两个 CDC Deployment 都处于缩容到零的状态。本轮没有启动或修改它们。

未来做双机实验，我建议这样分布。

```mermaid
flowchart LR
    subgraph XJW["主机 xjw"]
        A[Capture 1]
        B[Worker 1]
        C[(Source MySQL)]
    end

    subgraph XXT["主机 xxt"]
        D[Capture 2]
        E[Worker 2]
        F[(Target MySQL)]
    end

    A <-->|Pekko Cluster| D
    B <-->|Pekko Cluster| E
    A --> B
    A --> E
    D --> B
    D --> E
    C --> A
    C --> D
    B --> F
    E --> F

    G[(独立 State MySQL)] --- A
    G --- D
    G --- B
    G --- E
```

这是建议的实验拓扑，State MySQL 的实际落点需要根据故障实验目标安排。

建议分别验证：

- 跨节点网络通信。
- Capture 进程故障。
- Worker 进程故障。
- 单个节点不可用。
- 网络分区。
- 状态库故障。
- 目标库故障。

两台小主机足够开展大量有价值的分布式故障实验。但两节点下的仲裁、控制平面和数据库单实例问题仍需要单独说明，不能直接据此宣称完整的生产高可用。

---

# 九、如果你准备继续写论文，我建议这样定位

你现在仓库里已经有一份很长的论文草稿。

[现有论文草稿](https://github.com/xuxiaotuan/pekko-reference/blob/998d920eea7339fb532da8e83ec81d877c39803f/docs/zh/research/2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md)

我觉得最值得收敛到以下三个研究问题。

## RQ1：表级恢复能否降低故障影响范围？

衡量指标：

- 受影响的健康表数量。
- 故障期间健康表吞吐变化。
- 恢复时间。
- 重放事件数量。
- 故障前后最终数据差异。

## RQ2：Actor 按需激活能否降低大量低活跃订阅的管理成本？

建立成本模型：

\[
M=M_{base}+N_{active}M_{active}
+N_{cold}M_{cold}+M_{shared}
\]

其中：

- \(M_{base}\) 为基础运行内存。
- \(N_{active}\) 为活跃表数量。
- \(N_{cold}\) 为冷表数量。
- \(M_{shared}\) 为共享状态、缓存和其他资源。

你需要证明的是随着冷表数量增长，整个系统的边际成本能够保持在较低水平。

这比单独强调钝化后的 Actor 占用为 `0 B` 更严谨。

## RQ3：独立恢复进度与目标端事务账本，能够在什么条件下保证最终一致？

需要建立清晰的故障模型，并验证：

- 提交前崩溃。
- 提交后响应丢失。
- 业务提交后 Journal 写入失败。
- Journal 成功后 ACK 失败。
- 部分分桶成功。
- GC 与恢复并发。
- 长时间故障超过保留窗口。
- 主键和唯一键迁移。

论文题目可以考虑：

**Pekko CDC: Table-Granular Recovery and Resource-Aware Scheduling for Large-Scale Resident Change Data Capture**

中文：

**Pekko CDC：面向大规模常驻变更数据捕获的表级恢复与资源感知调度**

这个定位能够准确体现你项目当前最有潜力的贡献。

---

# 十、我建议你的下一阶段开发优先级

| 优先级 | 改进项 | 原因 | 当前证据 |
|---|---|---|---|
| P0 | SubSpan 数据库排序规则一致性 | 防止同一数据库键并行乱序 | 哈希差异已复现 |
| P0 | 唯一索引发现失败处理 | 防止错误开启并行策略 | 源码确认 |
| P1 | Journal 定时刷新 | 防止冷表恢复位置长期落后 | 已复现 |
| P1 | Ledger 安全回收水位 | 保证长期恢复仍有去重证据 | 源码确认风险 |
| P1 | 万表待处理任务查询优化 | 控制调度成本 | 查询结构已确认 |
| P1 | 自动化真实数据库集成测试 | 避免测试环境掩盖数据类型及事务问题 | 本轮有 3 项取消 |
| P1 | 双节点故障恢复 | 验证实际高可用能力 | 当前未验证 |
| P2 | 自适应准入与资源调度 | 改善高压下的吞吐和稳定性 | 需要实验 |
| P2 | VDiff 式差异定位 | 提升问题诊断能力 | 设计建议 |
| P2 | 热点 Chunk 动态拆分 | 改善大表快照尾延迟 | 设计建议 |
| P2 | 明确跨表事务一致性契约 | 避免使用者误解语义 | 需要补充 |
| P3 | 完整的算法形式化证明 | 增强论文的研究贡献 | 研究方向 |

---

# 最后，说一下我对你这个项目的真实看法

如果让我接手这个项目，我会继续保留现在的 Scala、Pekko、Debezium 和共享日志架构。

你已经实现了几个具有较高工程难度的能力：

- 一个捕获域共享读取上游日志。
- 每张表独立维护复制生命周期。
- 在线并行快照与增量收敛。
- 主键变更跨回调配对。
- 目标端事务账本。
- Actor 冷热激活。
- 表级故障隔离。
- 同一切面数据校验。
- 在真实 Kubernetes 环境开展实验。

这些能力组合起来，已经形成了一个有自己设计思路的 CDC 系统。

**我认为你最有机会做出优势的领域，是大规模、低活跃、多生命周期、动态订阅的 OLTP 数据同步。**

下一阶段最值得投入的是三个方向。

1. **学 TiCDC，把并行写入和数据库约束的正确性做扎实。**
2. **学阿里云 DTS，把万表资源调度和系统稳定性做扎实。**
3. **学 Vitess 和 RIFL，把一致性验证、恢复证据、安全回收做扎实。**

如果这三方面都能通过两台小主机上的长期实验，并且有可重复的结果支撑，我认为这个项目就具备进一步发展成独立开源 CDC 引擎的基础。

本轮为只读研究与审查，未修改项目代码、提交 Git 或调整 Kubernetes 环境。
