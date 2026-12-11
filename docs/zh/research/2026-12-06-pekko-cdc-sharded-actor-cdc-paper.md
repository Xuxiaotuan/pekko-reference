---
title: "Pekko CDC：基于共享分区日志与虚拟 Actor 分片的常驻多表变更数据捕获架构及形式化一致性证明"
subtitle: "Sharded Virtual-Actor State Machines over a Range-Partitioned Shared Log: Decoupled Multi-Table Resident Change Data Capture without Global Barriers"
author: Xuxiaotuan (xuyinyin)
created: 2026-12-06 00:50
updated: 2026-12-10 01:20
label: paper
tags: [CDC, DBLog, Wormhole, Databus, CALM-Theorem, DBSP, Apache-Flink, Apache-Pekko, Virtual-Actors, Supervision-Tree, CRDT, Distributed-Systems, Formal-Proof, MySQL, PostgreSQL]
baseline: "Xuxiaotuan/pekko-reference @ f571524 (measured) / 0a73d65 (code state) · prism-pekko · Apache Flink CDC 3.6/3.7 · DBLog (arXiv:2010.12597) · Wormhole (NSDI '15) · CALM (CACM '20)"
---

# Pekko CDC：基于共享分区日志与虚拟 Actor 分片的常驻多表变更数据捕获架构

**Sharded Virtual-Actor State Machines over a Range-Partitioned Shared Log: Decoupled Multi-Table Resident Change Data Capture without Global Barriers**

**作者**：许小团（Xuxiaotuan / xuyinyin）  
**代码与验证基线**：`Xuxiaotuan/pekko-reference` — 测量基线 Commit `f571524`，代码状态同步至 `0a73d65`（Scala 2.13 · Apache Pekko Typed 1.1.3 · Debezium 3.6.1）  
**对标基线**：LinkedIn Databus（`SoCC 2012`）[16]、Meta Wormhole（`NSDI 2015`）[15]、Netflix DBLog（`arXiv:2010.12597`）[1]、Apache Flink ABS & Clonos（`PVLDB 2017` [2, 3], `SIGMOD 2021` [18]）、Apache Flink CDC（`release-3.6 / 3.7`）[4]、Microsoft Orleans & Chi（`MSR-TR-2014-41` [5], `PVLDB 2018` [17]）、UC Berkeley CALM 定理（`CACM 2020`）[19]  
**配套研究与对比档案**：[路线图 P1–P8](2026-12-06-pekko-cdc-roadmap.md) · [主流四强横评](2026-12-06-pekko-cdc-industrial-engines-comparison.md) · [顶会与新锐深挖](2026-12-06-pekko-cdc-academic-and-frontier-survey.md) · [P1–P3 实施详规](2026-12-06-pekko-cdc-phase1-implementation-spec.md)

---

## 摘要（Abstract）

变更数据捕获（Change Data Capture, CDC）是现代在线事务处理（OLTP）数据库向异构存储复制状态的核心基础设施。以 **Netflix DBLog** [1] 为代表的水位线切片算法消除了全量快照期间的全局读锁（`FTWRL`），而 **Apache Flink CDC** [4] 进一步将其与 **FLIP-27** 并行读取器及 **Chandy-Lamport 异步屏障快照（ABS）** [2, 3] 结合，实现了高吞吐的无锁批流一体同步。然而，在**单实例承载数万至数十万张目录表、写流量呈显著幂律倾斜（二八/九五冷热分布）、且运行期需高频按单表动态接入与故障隔离**的多租户常驻 OLTP 复制场景下，既有架构面临根本性的结构张力：（1）DBLog 的串行水位交织将单表快照耦合在单一日志消费循环内；（2）基于全局 Barrier 的单作业流图将数百张表绑定进同一个故障命运共同体（Pipelined Region），任一单表遭遇非兼容 DDL 或目标锁超时即触发整作业回滚重启，且静默冷表持续占用协调器与算子堆内存。

本文提出并实现 **Pekko CDC**——一种将**单连接源端日志捕获**与**表级分片虚拟 Actor 状态机（Sharded Virtual-Actor State Machines）**彻底解耦的常驻多表 CDC 架构。在捕获平面，`SharedMySQLCapture` 引入类 InnoDB `Link_buf` [8] 的有界连续回调前缀屏障与跨回调主键迁移配对器，将物理 Binlog 转化为单调定序的 `RANGE(seq)` 分区共享日志 $L$，同时经由带单链表前驱指针 `prevSubscriptionSeq` 的 **Pekko Artery TCP** 旁路通道实现零锁推拉自愈切换。在快照平面，本文给出并证明了**预闭合起点围栏 $B$ + 跨节点无锁流式直写 + 有界区间 $(B, F]$ 全行镜像右覆盖（Right-Overwrite）**的收敛定理，以 $O(\text{pageSize})$ 恒定堆内存与单源唯一 1 条 Binlog 连接消除临时回填连接开销。在恢复与存储回收平面，本文拆除了跨表全局 Checkpoint Barrier，构建四状态域局部偏序证据格（$T \prec J \prec L \prec D$）：利用目标端同事务组账本消解 `SQLState 08S01`（`CommitUnknown`）网络断连悬疑并省去 `81.1%` 的状态库写入，配合控制帧救援表实现 $O(1)$ 元数据级 `DROP PARTITION` 物理回收，并借助虚拟 Actor 空闲钝化（`Passivate`）将冷表堆内存降至严格的 `0 B`。Kubernetes 实机压测与混沌注入实验验证了上述性质：在四节点高可用配置下，集群常驻内存仅 `1.20 GiB`（较同集群**含 Paimon 的更大规格** Flink CDC 作业降低 `44%~77%`），双核并行快照吞吐达 `35,585 rows/s`（同 cgroup 口径、端到端建流最新实测为 `8.706 s` / `14,703 rows/s`，2026-12-10 `n = 6`），捕获主备故障接管耗时 `542 ms`（同口径复测为 `33.9 s`），单表毒丸 DDL 对同实例其余健康表的爆炸半径严格为 `0%`（同口径以 5 张健康表复现，§8.2.7）。为避免跨规模混比，我们在 2026-12-09 补充了同一节点、同一 cgroup 上限、同一 MySQL 实例下的同口径对撞（§8.2.2），并将**两臂同时重测**：全量快照（`128,000` 行）在 Flink `parallelism=1` 下为 **`2.85x`**（最新一轮：Pekko `8.706 s` vs Flink `24.788 s`，交叉极差 `2.11x ~ 3.31x`），匹配 Flink `parallelism=4` 后收窄至中位 **`1.47x`**（区间下端 `1.06x`，两侧极差已重叠，故只能表述为「中位仍有优势、下界接近持平」）；**增量突发与持续压力两个场景的吞吐与延迟均与 Flink 同量级**（突发 P50 `838.6` vs `709.5 ms`、吞吐 `2,386` vs `2,440 rows/s`；持续压力 P50 `2,162` vs `2,672 ms`、吞吐 `2,560` vs `2,452 rows/s`），而这两项的生成端速率在重复之间本身漂移 `2.0x ~ 2.1x`，因此其差异**不可归因于引擎**；常驻内存则**高于**最小三 Pod Flink（`1,670` vs `1,024 MiB`，`1.63x`）——本文据此把内存与单表吞吐两类结论收窄到其成立范围，并在 §8.5 / §8.6 逐条标注哪些早期比值已作废。

> **Abstract (English)** — Watermark-based incremental snapshot algorithms pioneered by Netflix DBLog [1] and distributed via Chandy-Lamport Asynchronous Barrier Snapshotting (ABS) in Apache Flink CDC [2, 4] enable lock-free table replication. However, when replicating hundreds or thousands of power-law-skewed OLTP tables as a long-lived multi-tenant service, monolithic stream-operator DAGs suffer from job-wide fate sharing under single-table schema/constraint failures and $O(S)$ idle memory overhead. We present **Pekko CDC**, an actor-sharded resident CDC engine that decouples single-connection upstream binlog capture from per-table virtual-actor execution (`TableActor`). A same-footprint Kubernetes head-to-head (one node, one cgroup limit, one MySQL instance) qualifies the trade explicitly: snapshot ingestion leads Flink CDC `2.85x` at `parallelism=1` (latest round: Pekko `8.706 s` vs Flink `24.788 s`, cross-range `2.11x ~ 3.31x`) but only `1.47x` at matched `parallelism=4`, where the two ranges already overlap (`1.06x` at the lower bound), so the honest statement is "median advantage retained, lower bound near parity". Single-table incremental bursts and sustained stress are **both within the same order of magnitude** on throughput and latency (burst P50 `838.6` vs `709.5 ms`, `2,386` vs `2,440 rows/s`; sustained P50 `2,162` vs `2,672 ms`, `2,560` vs `2,452 rows/s`), and because the generator's own rate drifts by `2.0x ~ 2.1x` between repetitions, neither difference is attributable to the engine. Resident memory is **higher** than a minimal three-pod Flink (`1,670` vs `1,024 MiB`, `1.63x`), which is unfavourable to this work, and four capture-wide fatal-exit defects surfaced only under live traffic. Pekko CDC introduces: (i) a `Link_buf`-inspired contiguous callback prefix barrier and cross-callback primary-key update assembler writing into a `RANGE(seq)`-partitioned shared log $L$, paired with a lock-free Artery TCP fast path verified via per-subscription singly-linked sequence pointers (`94.6%` zero-SQL hit rate); (ii) a lockless parallel chunk snapshot protocol that converges in $O(\text{pageSize})$ heap via bounded $(B, F]$ full-image right-overwrite without auxiliary binlog connections; and (iii) a XA-free four-domain local recovery lattice ($T \prec J \prec L \prec D$) with $O(1)$ `DROP PARTITION` garbage collection and `0 B` cold-table heap residency via actor passivation.

---

## 1. 引言与问题定义（Introduction & Problem Statement）

关系型数据库的在线复制需要在不中断源端事务处理的前提下，同时满足两项看似冲突的目标：**历史存量基线的一致性建立（Snapshot Backfill）**与**持续增量日志的低延迟有序重放（Incremental Log Tail）**。

早期基于 `mysqldump --single-transaction --master-data` 或传统 Debezium 初始快照的方案依赖 `FLUSH TABLES WITH READ LOCK`（`FTWRL`）对齐全表一致性读视图（MVCC `ReadView`）与物理 Binlog 位点，或者在长达数十分钟的全表扫描期间无法中断恢复。当单台 OLTP MySQL 实例承载数千至数十万张多租户分表（设目录表全集规模为 $N$，已订阅表规模为 $S$，时刻 $t$ 真正产生行变更的活跃表集合为 $A(t)$，且满足幂律分布 $|A(t)| \ll S \ll N$）时，任何面向常驻多表平台的 CDC 引擎必须同时回答以下**四个正交的系统问题**：

1. **Q1（源端连接复杂度 vs. 队头阻塞解耦）**：源库物理 Binlog 是全实例共享的单一提交序列。如何在严格维持每个源实例 $O(1)$ 条 `COM_BINLOG_DUMP` 连接的前提下，使任意慢表（目标端锁等待、停机维护数小时）绝不通过内存反压拖停同实例其余 $S-1$ 张健康表？
2. **Q2（无锁切片与 MVCC 读视图时间偏斜消解）**：当大表被切分为 $m$ 个主键区间并在不同时刻 $t_1, \dots, t_m$ 由不同工作节点各自开启短生命周期 `REPEATABLE READ` 事务扫描时，如何在不持有长事务（防 InnoDB History List 膨胀）且不爆堆内存的前提下，严格证明最终落库状态收敛于统一切点？
3. **Q3（无全局 Barrier 与无分布式 XA 下的崩溃确定性）**：拆掉跨表 Chandy-Lamport 全局屏障后，源端位点 $D$、共享日志 $L$、表级进度 $J$ 与目标业务表 $T$ 分散在独立存储实例上。当进程死在目标事务发出 `COMMIT` 但网络断开（`SQLState 08S01`）的悬疑窗口时，如何不靠猜测实现零丢数、零重复副作用恢复？
4. **Q4（常驻系统的时间与空间复杂度上界）**：系统连续运行数月、累计处理数亿行变更后，如何保证节点冷启动恢复耗时与共享日志物理回收耗时均为 $O(1)$（而非运行历史长度 $O(|H|)$ 的函数），且静默冷表占用的 JVM 堆内存严格收敛至 $O(|A(t)|)$？

### 本文核心贡献（Contributions）

围绕上述四个问题，本文在理论建模与系统工程两个层面作出如下贡献：

- **三代无锁 CDC 路线的形式化分类学（§2）**：在统一的状态转移代数下，严格对比 **DBLog**（流内冲突剔除 $\text{keys}(Q) \setminus C(p)$）、**Flink CDC**（堆内窗口折叠 $M_i = \text{Apply}(Q_i, E_i(L_i, H_i])$ + 全局 ABS Barrier）与 **Pekko CDC**（持久共享日志解耦 + 表级虚拟 Actor + $(B, F]$ 右覆盖收敛）的假设前提、输出历史语义与故障爆炸半径。
- **双平面分离的分层 Actor 监督树与虚拟状态机模型（§4）**：提出**控制态归 Gossip/CRDT、持久水位归 ACID 账本**的双平面分离公理；构建自根守护者 `/user/CdcGuardian` 向下展开的角色感知监督树（Supervision Tree）、`StashBuffer` 异步初始化挂起、编译期密封纯函数状态机 $\delta : \Sigma \times \mathcal{M} \to \Sigma \times \mathcal{E}^*$ 以及基于 `Passivate` 的 $O(|A(t)|)$ 按需驻留模型。
- **双通道因果指针与跨回调原子组协议（§5）**：提出跨 SDK 回调边界的主键迁移二元有序组 $I_g$ 与 `Link_buf` 前缀确认屏障，证明单链表前驱指针 `prevSubscriptionSeq` 可在零分布式锁条件下实现 Artery 内存快路与磁盘日志慢路的无缝因果切换。
- **无锁并行直扫与 $(B, F]$ 右覆盖收敛定理及反例证明（§6）**：给出跨连接 `REPEATABLE READ` 游标续扫必现漏行的构造性反例（命题 1），证明预闭合围栏 $B$ 下的并行流式直写 + $(B, F]$ 全镜像回放收敛于 $S(F)$（定理 1），并给出并发在线 DDL（含快照期触发 `MySQL 1412 ER_TABLE_DEF_CHANGED`）的切片级自愈与多版本 `schemaId` 切批机制。
- **四状态域局部恢复格与 $O(1)$ 滚动分区回收（§7）**：证明 $T \prec J \prec L \prec D$ 偏序不变量在全部 6 个崩溃窗口下的安全性（定理 2），提出基于 `LIMIT 2 FOR SHARE` 的僵尸节点围栏与“先救援控制帧至 `pinned` 表、再执行 $O(1)$ `DROP PARTITION`”的零碎片日志回收协议。
- **生产级纯函数 Scala / Pekko Typed 实现与实机混沌基准（§8–§9）**：基于三模块编译隔离架构完成工业级实现，并在 Kubernetes 集群完成与 Flink CDC 3.6 的多维实测对标。

---

## 2. 背景与相关工作对标（Related Work & Architectural Taxonomy）

### 2.1 第一代日志中继与内联流信标（LinkedIn Databus, SoCC 2012 & Meta Wormhole, NSDI 2015）

大规模互联网基础设施早在十余年前即已触及单连接源端日志抽取与多异构下游解耦的核心矛盾。LinkedIn 在 **Databus** [16] 中首次提出以内存环形缓冲中继（`Relay`）隔离源库抽取与下游慢消费者：当落后消费者跌出 `Relay` 环形内存窗口时，系统将其旁路切换至独立的 `Bootstrap Server` 重跑历史快照追赶。然而，一旦慢消费者长期停滞导致环形缓冲区溢出，其回退重做全表/大范围 `Bootstrap` 的 I/O 惩罚极重。

随后，Meta（Facebook）在支撑全球跨数据中心 TAO 与缓存一致性的 **Wormhole**（`NSDI 2015`）[15] 中提出了影响深远的 **Datamarkers（内联流信标）** 原语：不在外部协调服务中尝试跨系统对齐物理时钟，而是直接向源端 MySQL 写入轻量级特殊标记事务，使其物理嵌入 Binlog 字节流中，作为快照边界、Schema 切换与端到端新鲜度探针的因果锚点。Pekko CDC 继承并推进了这两条经典脉络：一方面以 **Artery TCP 内存直推（对应 `Relay`）+ `RANGE(seq)` 关系型分区共享日志 $L$** 彻底根除了 Databus 跌出内存窗口被迫重做全量快照的缺陷；另一方面将 Wormhole 的内联信标形式化为源端控制表 `pekko_capture_control` 中的可证明切流围栏序列（$B, LOW, HIGH, F, STOP$）。

### 2.2 DBLog：基于源端水位表的无锁切片交织（Andreakis & Papapanagiotou, 2020）

Netflix 在 **DBLog** [1]（§3.1–§3.3, Algorithm 1）中首次系统化地提出 *Watermark-based Chunk Selection* 算法以替代全局锁快照。DBLog 在源端数据库维护一张单行单列的辅助水位表；每扫描一个主键 Chunk 前，框架短暂挂起内存日志处理循环，向水位表写入低水位 `lw`，随后执行无锁主键区间 `SELECT` 将结果集缓存在内存集合 $Q$ 中，再写入高水位 `hw` 并恢复日志处理。

令 $C(p)$ 表示在窗口 $(lw, p]$ 内已经在事务日志中出现过的本表主键集合。DBLog 在顺序消费 $(lw, hw]$ 期间维持如下核心不变量：

$$
Q_{\text{rem}}(p) = Q \setminus \{ r \in Q \mid \text{key}(r) \in C(p) \}
$$

即：**日志事件照常原样向下游发射，同时从快照缓冲 $Q$ 中剔除所有发生过变更的冲突键**；当日志流读到高水位标记 `hw` 时，$Q_{\text{rem}}(hw)$ 中剩余的所有行在整段 $(lw, hw]$ 内必未被修改过，此时将其补发给下游，绝不会用陈旧扫描值覆盖已发出的新日志事件。

**局限性**：精读其原稿（`dblog.tex` §3.2, Algorithm 1）可见，DBLog 完美解决了单连接无锁抓取，但存在两项结构约束：（1）其水位表仅含**全局唯一单行记录**并通过原地 `UPDATE` 覆写 UUID 生成 `lw / hw`，因此同一源库实例在同一时刻至多只能开启一个切片水位窗口（One Chunk at a Time），无法支持多表或多切片并发打标；（2）未提供分布式多节点并行切分与无 XA 跨进程状态机隔离机制。相比之下，Pekko CDC 的源端控制表 `pekko_capture_control` 采用按 `operation_id` 主键区分的只追加幂等 `INSERT`，天然允许同一源实例上百张表并发封存各自的 $B / F$ 围栏而互不覆盖。

### 2.3 Flink CDC、异步屏障快照与局部因果恢复演进（Carbone et al., PVLDB 2017; Clonos, SIGMOD 2021）

**Apache Flink** 的容错基石是 Carbone 等人提出的 **Asynchronous Barrier Snapshotting（ABS）** [2, 3]（对经典 Chandy-Lamport 分布式快照算法 [6] 在有向无环数据流图上的轻量化改造）。JobManager 周期性向所有 Source 注入 `CheckpointBarrier(n)`；算子对齐（Aligned）或跨越（Unaligned）屏障后将本地状态异步持久化至 RocksDB / DFS，并在所有 Sink 汇报确认后完成全局一致切面 $\mathcal{G}_n$。正如 Carbone 等人在 `PVLDB 2017` §3.2 与 §4.4 中严格指出的：**引擎内部受管状态的恰好一次恢复（Exactly-Once State Consistency）并不自动撤销外部系统的物理写入副作用**，端到端语义必须额外依赖幂等 Sink 或两阶段提交（2PC `CommittingSink`）。更进一步地，Silvestre 与 Katsifodimos 等人在 **Clonos**（`SIGMOD 2021`）[18] 中亦从流处理内核视角指出：基于全局快照的级联回滚（Cascading Rollback）迫使连通图内所有健康算子为单点局部故障陪绑回退，在大规模多租户长驻流图中代价高昂，亟需向算子级局部因果日志恢复（Local Causal Recovery）演进。

**Apache Flink CDC 2.x/3.x** [4] 将 DBLog 的高低水位思想移植到了 **FLIP-27**（`SourceEnumerator` + 并行 `SourceReader`）之上，但对窗口合并规则做了关键改写：
1. **无侵入位点探测替代源库写表**：`MySqlSnapshotSplitReadTask` 在区间 `SELECT` 前后通过 `SHOW BINARY LOG STATUS` 读取全局位点记为 $LOW_i$ 与 $HIGH_i$，向本地内存队列注入虚拟 `SignalEvent`；
2. **堆内折叠吸收（State Absorption）替代冲突剔除**：并行 `SnapshotSplitReader` 将整个 Split（默认 `8,096` 行）缓存在 TaskManager JVM `HashMap` $M_i$ 中，随后开启**临时回填 Binlog 连接**拉取 $(LOW_i, HIGH_i]$，按主键覆写或移除 $M_i$ 中的记录，使 $M_i$ 精确归一为 $HIGH_i$ 处的一致状态 $S_i(HIGH_i)$ 后向下游批量发射 `READ` 事件；
3. **全局最低高水位交接**：待所有 Split 完成并经一次全局 Checkpoint 确认后，切换至单并发 `BinlogSplitReader`，从 $\min_i HIGH_i$ 起读，并通过 `shouldEmit` 过滤掉位点 $\le HIGH_{\text{split}(k)}$ 的已吸收变更。

**多表常驻与跨切片迁移场景下的源码级边界**：精读 `apache/flink-cdc` 主干源码（`SnapshotSplitReader.java`、`MySqlSnapshotSplitReadTask.java`、`RecordUtils.java` 及 `StatementUtils.java`）可进一步定位四处具体的机制取舍：（1）同一作业内数百张表共享单条 `BinlogSplitReader` 所在的连通 `Pipelined Region`，单表毒丸异常触发整作业全局回滚；（2）`SnapshotSplitReader#pollWithBuffer` 将整块切片行全量缓存在 `Map<Struct, List<SourceRecord>>` 堆内存内并开启额外回填连接（虽提供了 `skipSnapshotBackfill` 将 $HIGH_i$ 置为 $LOW_i$ 以省去回填连接，但源码注释明确指出这会使下游流语义退化为 At-Least-Once）；（3）由于各 `SnapshotSplit` 在孤立内存字典内各自折叠，当扫描窗口内发生跨切片边界的主键更新时，`RecordUtils#upsertBinlog` 无法跨切片原子配对新旧键而退化为至少一次投递；且 `StatementUtils` 采用单拆分列切片而非多列字典序行构造器元组谓词。反观 Pekko CDC，通过全局统一共享日志区间 $(B, F]$ 的提交全序回放与跨回调 `pk.d + pk.c` 原子组装，即使主键从切片 1 跨区间修改至切片 $m$，切点 $F$ 处依然严格保持定理 1 的精确状态收敛 $T_{\text{final}} = S(F)$。

### 2.4 虚拟 Actor、内联反应式控制面与本文定位（Orleans 2014; Chi, PVLDB 2018; Actor-CDC）

Bernstein 等人在 **Orleans** [5] 中提出的 **Virtual Actor（虚拟 Actor）** 范式将实体的**逻辑永恒存在性**与**物理内存实例化（Activation / Passivation）**彻底分离：实体按唯一键哈希路由，有消息到达时按需在存活节点透明激活，空闲超时后自动钝化（Passivate）释放全部内存。与此同时，Mai 等人在 **Chi**（`PVLDB 2018`）[17] 中证明了将流算子建模为异步反应式 Actor 并将控制指令内联进数据流通道（Inline Reactive Control Plane），可在零全局暂停条件下实现精确序列边界的原地拓扑重配置。近年来工业界亦呈现出向 Actor 范式收敛的鲜明趋势——例如 PingCAP **TiCDC 新一代架构** [25] 转向基于 `Maintainer + Dispatcher` 的 Actor 消息调度以支撑百万表规模，而 Elixir/BEAM 社区的 **Sequin** [22] 则利用 OTP `GenServer` 与 `Broadway` 一致性哈希管道将 PostgreSQL 逻辑复制转化为有序事件流。

**Pekko CDC 的核心架构洞察**在于：将多租户数据库中的**每一张订阅表建模为一个独立的分片虚拟 Actor（`TableActor`）**，通过 Chi 风格的内联围栏与多版本 `schemaId` 实施零全局停顿演进，并在源端捕获 Actor 与下游表级 Actor 之间垫入一层**按序号分区淘汰的关系型持久日志 $L$**。表 1 给出了代表性无锁体系在六个正交理论维度上的严格对照。

| 理论与系统维度 | Netflix DBLog [1] | Apache Flink CDC 3.6 [2, 4] | **Pekko CDC（本文）** |
| :--- | :--- | :--- | :--- |
| **源端水位生成机制** | 源库辅助表写入事务产生 `lw / hw` 日志事件 | `SHOW BINARY LOG STATUS` + 进程内虚拟信号队列 | 源库控制表 `pekko_capture_control` 写入 `B / LOW / HIGH / F / STOP` 幂等围栏 |
| **快照窗口合并代数** | **冲突剔除**：保留窗口日志流，输出末尾补发 $Q \setminus C(hw)$ | **堆内折叠**：临时 Binlog 连接改写堆内 Map 至 $S_i(HIGH_i)$ | **双模可选**：① 逐窗折叠封存；② **流式直写目标 $T$ + $(B, F]$ 全镜像右覆盖收敛 $S(F)$** |
| **快照期堆内存复杂度** | $O(\|Q_{\text{chunk}}\|)$（单串行切片） | $O(P \cdot \|Q_{\text{split}}\|)$（$P$ 并发 $\times$ `8096` 宽行 Map） | **$O(\text{pageSize})$ 恒定极小缓冲**（每页 `1,000` 行流式落盘即释放） |
| **快照期源端 Binlog 连接数** | 固定 $1$ 条 | $1 + P_{\text{backfill}}$（回填期临时开启额外 Dump 连接） | **严格恒定 $1$ 条**（快照绝不开第二条 Binlog 连接） |
| **一致性恢复原语** | 单消费游标恢复 | **全局 Chandy-Lamport / ABS Barrier**（作业级共命运） | **四状态域局部偏序格 $T \prec J \prec L \prec D$**（表级完全自治） |
| **冷表驻留内存与故障半径** | 随连接器进程常驻 | $O(S)$ 元数据常驻；单表未捕获异常致 **100% 同作业表重启** | 空闲钝化后 **`0 B` JVM Heap**；单表毒丸爆炸半径 **`0%`** |

---

## 3. 形式化系统模型与假设边界（System Model & Assumptions）

为避免工程讨论中常见的“隐式强假设”，本节严格定义数据库日志历史、状态映射与成立前提（延续并扩展我们在 Flink CDC 形式化验证中的符号体系）：

### 定义 1（主键域、表状态与幂等全行覆盖算子）
设某张关系表 $R$ 具有非空有序主键列向量，其可全序比较的主键全集记为 $\mathcal{K}$。在提交历史切点 $p$ 处，表的逻辑状态定义为映射：

$$
S(p) : \mathcal{K} \to \mathcal{V} \cup \{\perp\}
$$

其中 $\mathcal{V}$ 为全列行值元组空间（保留显式 `NULL` 列语义），$\perp$ 表示该主键在切点 $p$ 不存在。

在 `binlog_format = ROW` 且 `binlog_row_image = FULL` 下，任意单行物理变更事件 $e$ 可表示为状态重置算子 $\tau_e$：
- 若 $e = \text{Create}(k, v)$ 或 $e = \text{UpdateSameKey}(k, v_{\text{old}}, v)$，则 $\tau_e(S)(k) = v$，且 $\forall k' \neq k, \tau_e(S)(k') = S(k')$；
- 若 $e = \text{Delete}(k, v_{\text{old}})$，则 $\tau_e(S)(k) = \perp$；
- 若源端单条 `UPDATE` 将主键值从 $k_1$ 修改为 $k_2$（$k_1 \neq k_2$），物理日志分解为相邻双事件 $g = \langle \text{Delete}(k_1, v_1), \text{Create}(k_2, v_2) \rangle$，其复合算子定义为原子组变换 $\tau_g = \tau_{\text{Create}(k_2, v_2)} \circ \tau_{\text{Delete}(k_1, v_1)}$。

对任意有序事件组序列 $E = \langle g_1, g_2, \dots, g_n \rangle$，定义折叠函数 $\text{Apply}(S_0, E) = (\tau_{g_n} \circ \dots \circ \tau_{g_1})(S_0)$。

### 模型充分前提（Assumptions A1–A6）

本文后续所有定理严格建立在以下显式前提之上（并在代码启动门禁 `BootstrapSnapshot.validate` 与 `SourceMetadataValidator` 中逐条强制校验）：

- **A1（线性提交历史）**：源端开启 `@@binlog_format = 'ROW'`、`@@binlog_row_image = 'FULL'` 及 `@@binlog_order_commits = 1`，同一 `sourceLineage`（`@@server_uuid`）下的物理 Binlog 构成全序提交历史 $\mathcal{H}$，不存在未检测的分叉谱系。
- **A2（物理隔离无自激反馈）**：状态库实例满足 $\text{uuid}_{\text{state}} \neq \text{uuid}_{\text{source}}$，写共享日志 $L$ 产生的事务绝不回流至源端捕获流。
- **A3（单调围栏可观测性）**：向源端表 `pekko_capture_control` 提交的控制标记事务 $m \in \{B, LOW, HIGH, F, STOP\}$ 均在 $\mathcal{H}$ 中占有一个唯一确定的提交切点，并在共享日志 $L$ 中映射为严格单调递增序号 $\text{seq}(m) \in \mathbb{N}^+$。
- **A4（主键空间正交完备划分）**：对快照冻结上界 $U_{\max}$，切片区间划分 $\{\mathcal{K}_1, \dots, \mathcal{K}_m\}$ 满足两两不相交（$\mathcal{K}_i \cap \mathcal{K}_j = \varnothing$）且覆盖 $(-\infty, U_{\max}]$ 内全部键；SQL 聚簇索引字典序谓词与主机端游标编解码顺序严格同构。
- **A5（单切片单读视图）**：每个切片 $\mathcal{K}_i$ 的扫描结果 $Q_i$ 在**同一个** `START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY` 事务读视图 $R_i$ 内完整读出（若中途断连或触发 `1412`，整块切片在新读视图下幂等重扫，绝不跨事务拼接分页游标）。
- **A6（目标端本地 ACID 事务）**：目标存储支持在单个本地 ACID 事务内同时修改目标表 $T_{\text{data}}$ 与幂等账本表 $T_{\text{ledger}}$。

---

## 4. 分层 Actor 监督树与分布式集群原语设计（Hierarchical Actor Runtime & Cluster Primitives）

分布式 CDC 引擎极易滑向两个极端：其一是早期原型（如 `Prism-Pekko` 第一代架构）纯用内存 `DistributedPubSub`（`Topic[BinlogEvent]`）与 `OverflowStrategy.dropHead` 缓冲广播日志，Actor 拓扑极其清晰，但一旦全量快照耗时较长或下游表反压，内存队列溢出即破坏流批交接一致性；其二是为求持久性而将节点存活探测、并发配额与路由发现统统塞进关系数据库轮询表，导致 Actor 退化为包裹在过程式 JDBC 服务外的薄壳。

Pekko CDC 通过严格的**双平面职责分离公理（Two-Plane Separation Axiom）**统一了二者的优势：
- **控制与瞬态协调平面（Pure Pekko Cluster Plane，零 SQL 轮询）**：凡属“进程重启即可由集群拓扑自愈重建”的状态——包括角色守护树、分片路由（`ClusterSharding`）、跨节点切片服务发现（`Receptionist` + `Routers.group`）、节点实时运行态缓存（`DistributedData` CRDT `LWWMap` [12]）、全局快照并发令牌预算（CRDT `PNCounter`）以及增量热流推送（`Artery TCP`）——全部由原生 Actor 原语在内存与 Gossip 协议内闭环；
- **数据与崩溃恢复平面（Durable ACID Plane，$D / L / J / T$）**：凡属“跨进程全灭后决定数据不丢不重”的因果证据——源端位点锚点链 $D$、按序号分区共享日志 $L$、稀疏合并持久化的 Actor 事件日志 $J$ 以及目标端幂等组账本 $T$——严格落入 ACID 存储。

### 4.1 角色感知守护者树与故障隔离边界（Role-Aware Guardian & Supervision Tree）

遵循 Armstrong 经典的分层错误内核与监督树原则（Error Kernel & Supervision Hierarchy）[10]，整个集群以强类型根守护者 `/user/CdcGuardian` 为唯一入口，根据节点声明的集群角色（`role=capture` 或 `role=worker`）声明式派生子树，杜绝游离于监督树之外的裸线程与无主系统 Actor：

```mermaid
flowchart TB
    ROOT["/user/CdcGuardian<br/>(Root User Guardian · Role-Based Topology)"]

    subgraph CapRole["role = capture (控制面与单连接日志捕获)"]
        CG["CaptureGuardian<br/>SupervisorStrategy.restartWithBackoff"]
        CDS["LocalCaptureDomains<br/>(每 Pod 1 个本地 CaptureDomainActor)<br/>租约行 + 源端 GET_LOCK · 200ms 探针"]
        HTTP["HttpControlRouter<br/>(:8080 REST + Zero-Wakeup Topology Inspector)"]
        DREP_C["ClusterStateCache (DData Replicator)<br/>LWWMap[SubId, LiveTelemetry] · ReadLocal"]
    end

    subgraph WrkRole["role = worker (无头表级执行器 · 0 Debezium / 0 HTTP)"]
        WG["WorkerGuardian<br/>SupervisorStrategy.restartWithBackoff"]
        SINGLE["ClusterSingleton: ShardedTaskActivator<br/>(Oldest Worker · Periodic Active-Catalog Sweep)"]
        SHARD["TableCdcSharding (ShardRegion)<br/>100 Shards · Entity[TablePushProtocol.Command]"]
        SCW_POOL["SnapshotChunkWorker Pool + Group Router<br/>Receptionist ServiceKey + Routers.group(RoundRobin)"]
        PNC["GlobalSlotCounter (DData PNCounter)<br/>Cluster-Wide Snapshot Concurrency Budget"]
    end

    subgraph EntityBox["单个虚拟分片实体: TableActor[subscriptionId]"]
        INTER["BehaviorInterceptor[Command, InternalMsg]<br/>(外部密封协议 -> 内部私有代数协议)"]
        STASH["StashBuffer (Behaviors.withStash)<br/>(异步加载元数据与恢复期无损暂存外部命令)"]
        FSM["Pure Functional State Machine (0 var)<br/>recovering -> active(SCANNING|REPLAYING|STREAMING) -> paused"]
        BJ["Child: BootstrapJournal<br/>(EventSourcedBehavior · Domain J)"]
        KS["Stream SharedKillSwitch<br/>(毫秒级中断底层阻塞切片与回放流)"]
    end

    ROOT -->|"roles.contains('capture')"| CG
    ROOT -->|"roles.contains('worker')"| WG
    CG --> CDS & HTTP & DREP_C
    WG --> SINGLE & SHARD & SCW_POOL & PNC
    SHARD ==>|"On-Demand Activation / 30m Passivate"| INTER
    INTER --> STASH --> FSM
    FSM --> BJ & KS
    FSM -.->|"Ask Routers.group"| SCW_POOL
    CDS ==>|"Artery TCP: PushCompressedBatch"| INTER
```

该监督树在结构上确立了**三级故障隔离（Three-Tier Fault Containment）**：
1. **单表级隔离（Entity Supervision）**：每个 `TableActor[subId]` 挂载独立的指数退避监督器 `Behaviors.supervise(...).onFailure[NonFatal](SupervisorStrategy.restartWithBackoff(1s, 30s, 0.2))`。单表遇到瞬态网络抖动仅重启该分片实体；遇到非兼容 DDL 则受控转入 `paused` 终态并释放流句柄 `SharedKillSwitch`，同 `ShardRegion` 内其余 $S-1$ 个 `TableActor` 邮箱与调度器互不干扰。
2. **切片级无状态故障转移（Receptionist Group Routing）**：每个 Worker 节点在启动时将本地 `SnapshotChunkWorker` 池注册至集群 `Receptionist.Register(SnapshotChunkWorker.Key, ref)`；`TableActor` 通过声明式集群路由组 `Routers.group(SnapshotChunkWorker.Key).withRoundRobinRouting(true)` 异步扇出 `ExecuteChunk` 请求（`context.ask`），若某 Worker Pod 在扫描途中缩容下线，仅该未决切片超时重投至存活节点，彻底消除手工阻塞查询服务列表。
3. **跨角色物理类路径隔离（Role-Scoped Classpath & Sharding Proxy）**：`Capture` 节点仅以 Proxy 模式持有 `TablePushProtocol.TypeKey` 的分片路由表以发送 Artery 直推帧，不实例化任何 `TableActor`；`Worker` 节点在编译期彻底剥离 `io.debezium` 与 `pekko-http` 依赖，纯粹承载计算与落库。

### 4.2 `TableActor` 纯函数密封状态机与邮箱串行化（Mailbox Serializability）

在经典 Actor 理论（Hewitt [9], Agha [11]）中，Actor 是并发计算的基本原语：它不共享任何可变内存，仅通过异步消息传递演进局部行为（Behavior Replacement）。Pekko CDC 将每张表的生命周期形式化为一个**纯函数式 Mealy 状态机**：

$$
\delta : \Sigma \times \mathcal{M} \longrightarrow \Sigma \times \mathcal{P}(\mathcal{E})
$$

其中不可变状态空间 $\Sigma$ 由编译期密封代数类型（`sealed trait`）严格穷举：

$$
\Sigma = \underbrace{\text{Initializing}(\text{StashBuffer})}_{\text{异步加载与 } J \text{ 恢复}} \;\sqcup\; \underbrace{\text{Active}(\text{phase} \in \{\text{SCAN}, \text{REPLAY}, \text{STREAM}\}, \text{cursor}, \text{telemetry})}_{\text{单表串行推进与快慢双路切换}} \;\sqcup\; \underbrace{\text{Draining}(\text{target} \in \{\text{Pause}, \text{Stop}\})}_{\text{优雅排空在途批次}} \;\sqcup\; \underbrace{\text{Paused}(\text{reason})}_{\text{熔断隔离态}}
$$

这一纯函数 Actor 设计消除了传统多线程 CDC 引擎中最棘手的三类并发缺陷：
1. **以邮箱串行化替代锁竞争（Zero Locks & Zero Mutable `var`）**：对同一张表而言，Artery 实时推送帧（`PushCompressedBatch`）、空闲拉取心跳（`Tick`）、运维控制指令（`Pause / Wake / Resync`）、实时拓扑内省（`InspectActor`）以及异步 I/O 完成回调（经 `context.pipeToSelf` 封装为内部私有消息 `StepCompleted` / `StepFailed`）全部进入同一个单线程 FIFO 邮箱。任一时刻至多只有一条消息触发 $\delta$，从根源上杜绝了“一边暂停任务、一边后台线程仍在写目标表”的竞态条件。
2. **以 `Behaviors.withStash` 消除过渡态碎片**：在 `Initializing`（恢复 `BootstrapJournal` 位点）与 `Draining` 阶段，早到的外部唤醒或推送命令直接暂存入有界 `StashBuffer`，待异步恢复完成调用 `stash.unstashAll(active(...))` 一次性按序回放，保持核心状态转移图的高度扁平与可读。
3. **以虚拟 Actor 钝化（`Passivate`）实现 $O(|A(t)|)$ 内存界**：`TableCdcSharding` 为实体配置空闲超时钝化策略（如 `idle-passivate-after = 30m`）。当某张长尾冷表连续无增量写入时，`ShardRegion` 向其注入优雅钝化信号，销毁内存中的 `TableActor` 实例及缓冲队列（驻留堆内存严格归零为 `0 B`），而其恢复游标早已定格于持久域 $J$；一旦未来某刻源库修改了该表，`CaptureDomainActor` 通过 `entityRef ! PushCompressedBatch` 投递消息，`ClusterSharding` 在 `< 2 ms` 内自动在负载最低的 Worker 节点透明重激活该实体并从 $J$ 续跑。同时，管理面巡检拓扑前先向 `ShardRegion` 查询活跃实体集（`GetClusterShardingStats`），仅对热实体发送 `InspectActor`，确保监控巡检绝不误唤醒已钝化的冷表。

---

## 5. 捕获内核与双通道传输协议（Capture Kernel & Dual-Path Transport）

```mermaid
flowchart LR
    subgraph Src["源端 OLTP MySQL"]
        BL["ROW/FULL Binlog"]
        CT["pekko_capture_control<br/>(B / F / STOP / WAKE)"]
    end

    subgraph Cap["Capture 角色 (role=capture)"]
        CDA["CaptureDomainActor<br/>(GET_LOCK 会话互斥)"]
        LB["Pending[0..7] 前缀屏障<br/>+ 跨回调 PK 配对器"]
    end

    subgraph LogL["状态库共享日志域 (D & L)"]
        PART["pekko_capture_log<br/>RANGE(seq) 分区 · Z1 帧"]
        PIN["pekko_capture_log_pinned<br/>(控制帧与 Schema 救援归档)"]
        ANCH["ack_checkpoints_v1<br/>(<=256 锚点折叠链 D)"]
    end

    subgraph Wrk["Worker 角色 (role=worker, 0 HTTP/DBZ)"]
        TA["Sharded TableActor #1..S<br/>(纯函数密封状态机 · 30m Passivate)"]
        SCW["SnapshotChunkWorker Pool<br/>(跨节点无锁短事务直扫)"]
    end

    subgraph Tgt["目标事务域 (T & J)"]
        SINK["Target Table + group_ledger<br/>(同事务去重 · 81.1% J 写合并)"]
    end

    BL -->|"单实例唯一 1 连接"| CDA --> LB
    LB -->|"1. 顺序微批落盘"| PART
    LB -.->|"O(1) 分区淘汰前救援"| PIN
    LB -->|"连续覆盖前缀释放"| ANCH
    LB ==>|"2. Artery TCP 直推 (prevSubSeq)"| TA
    PART -.->|"断层无锁回退拉取"| TA
    TA -->|"写入围栏"| CT
    TA -->|"扇出切片"| SCW --> SINK
    TA -->|"幂等提交"| SINK
```

### 5.1 跨回调主键迁移组 $I_g$ 与类 InnoDB `Link_buf` 前缀确认屏障

在 Debezium 嵌入式引擎中，单条修改主键的 SQL（`UPDATE R SET pk = k2 WHERE pk = k1`）被拆分为两条独立的 `SourceRecord`：$r_1 = \text{Delete}(k_1)$（携带 Header `__debezium.newkey = k2`）与 $r_2 = \text{Create}(k_2)$（携带 Header `__debezium.oldkey = k1`）。当 $r_1$ 恰好位于第 $b$ 次 SDK 回调末尾、而 $r_2$ 位于第 $b+1$ 次回调开头时，若在回调 $b$ 结束时即确认位点 $D_b$，一旦此刻进程崩溃，重启后 $r_1$ 丢失而 $r_2$ 孤立执行，目标端将残留幽灵旧键 $k_1$！

为此，`SharedMySQLCapture` 引入了与 MySQL 8.0 InnoDB Redo Log `Link_buf` [8] 同构的**有界连续前缀确认屏障**（算法 1）：

```text
Algorithm 1: Contiguous Callback Prefix Barrier & Cross-Callback Group Assembly
───────────────────────────────────────────────────────────────────────────────
State:
  pendingQueue : BoundedFIFOQueue[PendingCallback] (capacity <= 8, bytes <= 16 MiB)
  halfDelete   : Map[TableId, HalfMember]          (holds unpaired PK-update DELETE)
  lastSubSeq   : Map[SubscriptionId, Long]         (per-subscription linked-list tail)

Upon Debezium callback accept(records[1..n], commitHandle):
  1: cb ← PendingCallback(offset = cursor(records[n]), handle = commitHandle, remaining = n)
  2: pendingQueue.enqueue(cb)
  3: staged ← []
  4: for each r in records do
  5:   if isUnsubscribed(r) then cb.remaining -= 1
  6:   else if isPkUpdateDelete(r) then
  7:     halfDelete[r.table] ← (r, ownerCallback = cb)   // Hold cb.remaining > 0!
  8:   else if isPkUpdateCreate(r) then
  9:     (d, prevCb) ← halfDelete.remove(r.table)        // Verify d.newKey == r.key
 10:     g ← AtomicGroup(id = SHA256(CdcFastJson(d, r)), members = [pk.d(d), pk.c(r)])
 11:     staged.append((g, onCovered = () => { prevCb.remaining -= 1; cb.remaining -= 1 }))
 12:   else
 13:     g ← AtomicGroup(id = SHA256(CdcFastJson(r)), members = [single(r)])
 14:     staged.append((g, onCovered = () => { cb.remaining -= 1 }))
 15: seqs ← SharedLogL.appendBatchZ1(staged)             // Durable write to L first
 16: for each ((g, onCovered), seq) in zip(staged, seqs) do
 17:   prev ← lastSubSeq.getOrElse(g.subId, 0)
 18:   lastSubSeq[g.subId] ← seq
 19:   ArteryFastPath.pushAsync(g.subId, PushedGroup(g, seq, prevSubscriptionSeq = prev))
 20:   cb.references.add(seq); onCovered()
 21: while pendingQueue.nonEmpty and pendingQueue.head.remaining == 0 do
 22:   ready ← pendingQueue.dequeue()
 23:   SharedLogL.appendAckFrame(ready.offset, ready.references)
 24:   ready.handle.markProcessedAndFinished()           // Advance D strictly on hole-free prefix
```

### 5.2 双通道因果衔接：基于 `prevSubscriptionSeq` 单链表的无锁自愈

由于共享日志 $L$ 的序号 `seq` 是全捕获域所有订阅表共享的全局递增整数，单张订阅表 $s$ 自身的合法帧序列（如 $\text{seq} \in \{100, 105, 108\}$）天然存在非连续跳号。当 Artery TCP 因分片重平衡或网络闪断丢掉 `105` 而先送达 `108` 时，仅凭 `108 > 100` 无法区分“中间 `101..107` 全是其他表的帧（无丢包）”与“本表的 `105` 丢失了（有断层）”。

算法 1 第 17–19 行在落盘瞬间为每个订阅维护私有前驱指针 $\text{prevSubscriptionSeq}$：帧 `105` 携带 `prev = 100`，帧 `108` 携带 `prev = 105`。消费侧 `CaptureTableGraphAccess` 仅需执行 $O(1)$ 纯局部比较：
- **快路命中**：当且仅当 `g.prevSubscriptionSeq == expectedSeq` 且 `g.schemaId == batchSchemaId` 时，直接从内存 `pushQueue` 组装批次，**对状态库 $L$ 执行零次 SQL 查询**（实测命中率 `94.59%`）；
- **无锁断层回退**：一旦检测到 `g.prevSubscriptionSeq != expectedSeq`，立即调用 `pushQueue.clear()` 并切回 `CapturedLogReader.readBatch` 从持久表 $L$ 顺序拉取 `(expectedSeq, ...]` 弥合断层，追平最新位点后自动无缝恢复快路直推。

---

## 6. 无锁并行快照与 $(B, F]$ 右覆盖收敛证明（Lockless Cutover & Convergence Proof）

### 命题 1（跨连接 `REPEATABLE READ` 分页游标续扫的不安全性反例）
*若未预先在日志流中闭合订阅下界围栏 $B$，仅持久化主键分页最大游标 $c_{\text{last}}$ 并在故障重启后开启新的 `REPEATABLE READ` 连接执行 `WHERE pk > c_last` 续扫，则存在合法并发调度导致已提交记录永久丢失。*

**构造性证明**：设表初态含主键 `'k100'` 与 `'k300'`。
1. 时刻 $t_0$：连接 $C_1$ 执行 `START TRANSACTION WITH CONSISTENT SNAPSHOT`，建立读视图 $\mathcal{RV}_1$；
2. 时刻 $t_1 > t_0$：并发事务 $T_{\text{new}}$ 插入字典序更小的主键 `'k050'` 并提交；
3. 时刻 $t_2 > t_1$：$C_1$ 执行 `SELECT ... ORDER BY pk LIMIT 1`；因 $T_{\text{new}}$ 在 $t_0$ 后提交对 $\mathcal{RV}_1$ 不可见，$C_1$ 首行读到 `'k100'`，持久化游标 $c_{\text{last}} = \text{'k100'}$ 后进程崩溃；
4. 时刻 $t_3 > t_2$：恢复连接 $C_2$ 开启新读视图 $\mathcal{RV}_2$ 并执行 `SELECT ... WHERE pk > 'k100'`，直接返回 `'k300'`。记录 `'k050'` 既未出现在 $\mathcal{RV}_1$ 中，又被谓词 `pk > 'k100'` 排除在 $\mathcal{RV}_2$ 之外，发生静默永久丢行。$\blacksquare$

### 定理 1（无锁异时并行切片 + $(B, F]$ 全镜像右覆盖收敛定理）
*设满足假设 **A1–A6**。对目标表初始化为空态 $T_0(\cdot) = \perp$，若按如下协议执行（`fast-snapshot = true`）：*
1. *向源端控制表写入订阅起点并在 $L$ 中确认闭合序号 $B$，此后所有源表提交变更均被记录进 $L$；*
2. *探测此刻源表最大主键上界 $U_{\max}$，采用行构造器字典序谓词（如 `(k1, k2) > (?, ?) AND (k1, k2) <= (?, ?)`）将 $(-\infty, U_{\max}]$ 划分为互不相交的切片 $\mathcal{K}_1, \dots, \mathcal{K}_m$，交由集群多个 `SnapshotChunkWorker` 在各自独立的短只读事务读视图 $R_1, \dots, R_m$（满足 $\forall i, B < R_i$）下流式分页扫描并直接 `Upsert` 写入目标表，得到快照基线态 $T_{\text{snap}}$；*
3. *待全部 $m$ 个切片持久化完成后，向源端控制表写入终点围栏并在 $L$ 中确认闭合序号 $F$（满足 $\forall i, R_i < F$）；*
4. *按 $L$ 的严格单调序号顺序回放区间 $(B, F]$ 内本表的所有原子事件组 $E(B, F]$，得到 $T_{\text{final}} = \text{Apply}(T_{\text{snap}}, E(B, F])$。*

*则对于任意主键 $k \in \mathcal{K}$，必有 $T_{\text{final}}(k) = S(F)(k)$。*

**证明（逐键归纳法）**：任取主键 $k \in \mathcal{K}$，考察键 $k$ 在半开日志区间 $(B, F]$ 内的真实状态变更子序列 $E_k(B, F]$：

- **情形 1：$E_k(B, F] = \langle \rangle$（键 $k$ 在 $(B, F]$ 期间未发生任何已提交变更）**。  
  由线性历史假设 **A1**，对任意切点 $p \in [B, F]$，均有 $S(p)(k) = S(B)(k) = S(F)(k)$。  
  - 若 $S(B)(k) = \perp$：则在任意读视图 $R_i \in (B, F)$ 下 $S(R_i)(k) = \perp$，无任何切片写入 $k$，且回放阶段无 $k$ 的事件，故 $T_{\text{final}}(k) = \perp = S(F)(k)$。  
  - 若 $S(B)(k) = v \neq \perp$：由于 $k$ 在 $B$ 处已存在且未变，必有 $k \le U_{\max}$；由假设 **A4–A5**，存在唯一切片 $\mathcal{K}_j \ni k$ 在读视图 $R_j \in (B, F)$ 下读出 $S(R_j)(k) = v$ 并写入 $T_{\text{snap}}(k) = v$；回放阶段 $E_k(B, F]$ 为空，故 $T_{\text{final}}(k) = v = S(F)(k)$。

- **情形 2：$E_k(B, F] = \langle op_1, op_2, \dots, op_r \rangle$ 非空（$r \ge 1$，含普通增删改或跨键迁移组的移出端 `pk.d` / 移入端 `pk.c`）**。  
  无论键 $k$ 是否落在某个切片 $\mathcal{K}_j$ 内，亦无论切片读视图 $R_j$ 观察到的是初值、中间态 $op_q$（$1 \le q < r$）还是根本未扫到 $k$（例如 $k > U_{\max}$ 系快照启动后新插入键），在 `FULL` 行镜像语义（定义 1）下，$E_k(B, F]$ 中针对键 $k$ 的**最后一次原子操作 $op_r$** 是不依赖前置旧值的常数重置映射（Constant Reset Function）：
  - 若 $op_r$ 为写入全镜像 $v^*$（`Create`、`Update` 或 `pk.c`），则幂等 `Upsert` 必将 $T(k)$ 置为 $v^* = S(F)(k)$；
  - 若 $op_r$ 为删除（`Delete` 或 `pk.d`），则幂等 `Delete` 必将 $T(k)$ 置为 $\perp = S(F)(k)$。  
  又因回放严格遵循 $L$ 中的全局提交全序，中间操作 $op_1, \dots, op_{r-1}$ 依次执行后最终必被 $op_r$ 定格。故对一切 $k \in \mathcal{K}$，$T_{\text{final}}(k) = S(F)(k)$ 恒成立。$\blacksquare$

> **与 DBLog / Flink CDC 的输出契约差异说明**：定理 1 严格证明了切点 $F$ 处的**表状态收敛等价性**。与 Flink CDC 在 Source 堆内存内完成折叠后再发射不同，Pekko CDC 的 `fast-snapshot` 将折叠下推到了目标表 $T$ 的聚簇索引上：换取了 **$O(\text{pageSize})$ 极小常量堆内存**与**零额外 Binlog 连接**，代价是在任务相位从 `REPLAYING` 正式跃迁至 `STREAMING` 之前，目标表处于中间收敛过渡态（外部业务应在看到 `phase = STREAMING` 后开放读取；若下游不具备按主键幂等覆盖能力，则应切回 `fast-snapshot = false` 的逐窗内存折叠审计路径）。

### 6.2 快照期并发 DDL（`MySQL 1412`）与流内多版本 Schema 切批

真实线上环境无法禁止 DBA 在同步期间执行 `ALTER TABLE`：
1. **快照期撞上在线 DDL（`ER_TABLE_DEF_CHANGED`）**：当某个 `SnapshotChunkWorker` 在时刻 $t_0$ 建立 `CONSISTENT SNAPSHOT`，源库在 $t_1 > t_0$ 提交 `ALTER TABLE` 更新了 MySQL 8.0 数据字典（Data Dictionary）的表定义版本时间戳，随后切片在 $t_2$ 发起查询时，InnoDB 拒绝用新字典解释旧 `ReadView` 并抛出 `ErrorCode = 1412`。由定理 1 可知，只需将该单个切片作为瞬态可重试异常关闭旧连接、在最新表结构下开启新短事务重扫该区间 $\mathcal{K}_j$（其余已完成切片无需重扫），其结构差异与行值偏斜均由后续 $L(B, F]$ 多版本回放无损吸收。
2. **流内内联反应式多版本 Schema 切批（Inline Reactive Evolution [17]）**：捕获端在 $L$ 中为每条 `GROUP` 帧打上发生时刻的表结构指纹 `schemaId`；消费端在内存快路与查表慢路两侧同步执行 `entries.takeWhile(_.schemaId == batchSchemaId)`，保证任意批次严格同构单版本 Schema；`OnlineDdlTableGraphEvolver` 卡在旧批次提交完毕、新批次执行前的精确缝隙内幂等执行兼容拓宽/加列，而遇到破坏性删列/窄化则 Fail-Closed 原地冻结该单表 `TableActor`（`PAUSED`），兄弟表零感知。

---

## 7. 四状态域局部恢复格与 $O(1)$ 分区回收（Recovery Lattice & $O(1)$ Partition Purge）

### 7.1 无全局 Barrier 下的偏序提交协议：$T \prec J \prec L \prec D$

为在无两阶段提交（No XA）条件下保证跨实例恢复安全，Pekko CDC 将单批次 $B_k$ 的持久化分解为严格单向的四个阶段（算法 2）：

```text
Algorithm 2: Four-Domain Monotonic Commit & Coalesced Watermark Progression
───────────────────────────────────────────────────────────────────────────
Input: Homogeneous-schema batch B_k = [g_1, ..., g_m], active TableActor journal J
  1: OnlineDdlEvolver.ensureSchema(B_k.schemaId)
  2: // Domain T: Single local ACID transaction on Target DB (MySQL Batch Rewrite or PostgreSQL UNNEST + ON CONFLICT)
  3: BEGIN TRANSACTION ON TargetDB
  4:   verifyTargetOwnerForUpdate(pekko_bootstrap_targets, taskId, B_k.schemaId)
  5:   existing ← SELECT group_id, evidence FROM pekko_sync_cdc_group_ledger WHERE group_id IN (B_k.ids)
  6:   for each g in B_k do
  7:     if g.id in existing and existing[g.id] != g.evidence then ABORT(ProtocolConflict)
  8:   unapplied ← [g in B_k | g.id not in existing]
  9:   if unapplied.nonEmpty then
 10:     INSERT INTO pekko_sync_cdc_group_ledger VALUES (unapplied.receipts)
 11:     APPLY_DML_BATCH(target_table, unapplied.mutations)  // PK-Hash buckets iff all |g.members| == 1
 12: COMMIT ON TargetDB   // ⚡ Crash / TCP Reset (SQLState 08S01 -> CommitUnknown) may strike here!
 13:
 14: // Domain J & L: Tail-aware coalesced progress flush (skips ~81.1% State DB writes under bursts)
 15: if isTailBatch(B_k) or batchesSinceFlush >= coalesceK or elapsed >= 500ms then
 16:   receipt ← BootstrapJournal.persist(B_k.cursor)        // Domain J: EventSourcedBehavior
 17:   BEGIN REPEATABLE READ TRANSACTION ON StateDB
 18:     rows ← SELECT seq_nr, deleted, payload FROM event_journal
 19:            WHERE persistence_id = receipt.pid AND seq_nr >= receipt.seqNr
 20:            ORDER BY seq_nr LIMIT 2 FOR SHARE            // Zombie-Worker Fence (!r.next())
 21:     assert |rows| == 1 and !rows[0].deleted and rows[0].state == receipt.state
 22:     UPDATE pekko_capture_consumers_v1 SET observed_floor = GREATEST(observed_floor, B_k.lastSeq + 1)
 23:   COMMIT ON StateDB                                     // Domain L: Safe GC watermark advanced
```

### 定理 2（无 XA 崩溃与 `08S01` 悬疑窗口的状态收敛性与僵尸围栏安全性）
*在算法 2 下，无论 Worker 在步骤 12 之前、步骤 12 网络断连（`SQLState 08S01` 提交结果未知）、步骤 16 合并刷盘前宕机，或发生分片重平衡双实例延迟并发写，系统均保证：（i）目标表 $T$ 无重复非幂等副作用且无数据丢失；（ii）共享日志 $L$ 的垃圾回收水位绝不会越过真实有效的恢复起点 $J$。*

**证明要点**：
1. **悬疑提交消解（`CommitUnknown` Resolution）**：当步骤 12 抛出 `08S01` 或进程在步骤 15 合并缓冲期间崩溃时，$J$ 仍停留在旧游标 $c_{\text{old}} < \text{seq}(B_k)$。`TableActor` 退避恢复后从 $c_{\text{old}}$ 重新拉取批次（确定性组哈希保证 $I_g$ 与 `evidence` 字节恒等）：
   - 若崩溃前服务端实际已提交步骤 12：因 `group_ledger` 与业务行在同一本地 ACID 事务（**A6**）内原子生效，步骤 5 必查得全部 `g.id` 均已在 `existing` 中且摘要相等，`unapplied = ∅`，引擎零副作用返回 `AlreadyCommitted` 并推进 $J$；
   - 若崩溃前服务端实际已回滚步骤 12：`existing` 为空，本轮完整补写业务行与账本并推进 $J$。  
   注意步骤 11 的并发加速边界：**仅当本批所有待写组均为单主键操作（$|g.\text{members}| = 1$）时才启用主键哈希分桶并发写**（桶间主键集两两不交 $B_u \cap B_v = \varnothing$，部分桶成功时重放自动由 `existing` 滤除）；一旦含双成员主键迁移组（`pk.d + pk.c`），强制走单连接单事务以保住跨键原子性。
2. **僵尸节点水位围栏（Zombie-Worker Fencing）**：设旧节点 $W_1$ 持有过期收据 `seq_nr = r` 阻塞在网络上，期间分片迁移至 $W_2$ 并已写入新恢复事件 `seq_nr = r + 1`。当 $W_1$ 苏醒执行步骤 18–21 时，同库 `REPEATABLE READ` 事务下的 `SELECT ... WHERE seq_nr >= r ORDER BY seq_nr LIMIT 2 FOR SHARE` 锁定并返回两行记录 `(r, r+1)`，断言 `|rows| == 1` 立即失败回滚，彻底阻断过期节点篡改 `consumers_v1` 误触发日志 GC。$\blacksquare$

### 推论 1（CALM 定理视角下的无协调半格单调性与局部有序点）
Hellerstein 与 Alvaro 提出的 **CALM 定理**（*Consistency As Logical Monotonicity*, `CACM 2020`）[19] 证明：分布式状态机存在免全局协调（无 2PC/XA、无全局屏障）的一致性实现，**当且仅当**其状态演进映射在并半格（Join-Semilattice）上是逻辑单调递增的，而协调仅需施加于非单调的“有序点（Points of Order）”。定理 2 之所以无需跨存储实例 XA 即可自愈收敛，其深层代数根源正在于四个状态域构成积半格：

$$
\mathcal{L}_{\text{CDC}} = (\mathcal{P}(\mathcal{G}), \subseteq)_{T_{\text{ledger}}} \times (\mathbb{N}_0, \le)_J \times (\mathbb{N}_0, \le)_L \times (\mathbb{N}_0, \le)_D
$$

其中幂等组收据并集扩张 $T_{\text{ledger}} \cup \{g.\text{id}\}$、水位推进 `GREATEST(floor, seq + 1)` 以及连续无空洞前缀确认（一维特化的 Naiad 反链进度前沿 `Antichain Frontier` [20]）均为严格递增的半格自同态（Inflationary Morphisms），网络超时导致的重试等价于半格幂等并运算 $x \sqcup x = x$。同时，单表内部的跨键主键迁移（`pk.d + pk.c`）与在线 Schema 变更精确对应于 CALM 框架下的**局部非单调有序点**——系统仅需在单 `TableActor` 内部排空在途子通道做局部串行化，绝不外溢为跨表全局协调。

### 7.2 常数级启动锚点折叠与 $O(1)$ `RANGE(seq)` 分区物理回收

为回答 **Q4**，系统从根本上消除了两处随运行时间退化的路径：
1. **启动验证锚点折叠（$O(|H|) \to O(1)$）**：`pekko_capture_ack_checkpoints_v1` 封存已核验的祖先 `ACK` 锚点 `(ckptSeq, ckptDigest)`。重启核验 `verifyChain` 从最新 `head` 逆向遍历 `parent` 指针时，一旦命中该锚点且 SHA-256 摘要吻合即短路返回，将启动回溯步数严格锁定在 $\le 256$ 步以内（实测冷启动耗时从 `60.5s` 降至 `1.75s`）。
2. **控制帧归档救援 + $O(1)$ `DROP PARTITION`（算法 3）**：在 InnoDB 中对数千万行大表执行 `DELETE` 会产生双倍 Undo/Redo 写放大与严重的 B+Tree 页空洞（`DATA_FREE`）。利用 `pekko_capture_log.seq` 严格单调递增的性质，`CaptureLogPartitionManager` 将日志表按 `RANGE (seq)` 划分为定长分段（如 `100,000` 序号/分区）加一个**恒定保持为空的哨兵尾分区 `p_max`**（提前通过零行拷贝的 `REORGANIZE PARTITION p_max` 毫秒级预分裂）。当旧分区 $p_{\text{bound}}$ 的上界严格低于全局安全水位 $\min(\text{globalObservedFloor}, \text{ckptSeq})$ 时，先将该分区内极少量的长生命周期控制帧（`PROFILE / SCHEMA / BARRIER`）通过 `INSERT IGNORE INTO pekko_capture_log_pinned` 救援归档，随后直接执行 **`ALTER TABLE pekko_capture_log DROP PARTITION p_bound`**，以文件系统级 `unlink` 在毫秒级零碎片归还磁盘空间。

### 7.3 共享日志 $L$ 的吞吐容量上界模型与无共享水平分片（Scalability Ceiling of $L$）

一个自然的系统质疑在于：*将源库压力解耦至关系型共享日志 $L$ 后，状态库本身是否会演变为新的全局吞吐瓶颈？* 我们可以从单实例物理上界与跨实例水平扩展两个层面给出严格刻画：

1. **单状态库实例的顺序写带宽容量上界**：  
   由于 `pekko_capture_log` 以 `(capture_id, seq)` 为聚簇主键且 `seq` 严格单调递增，所有增量微批写入均定向追加于活跃尾分区的聚簇 B+Tree 最右叶页（Right-Leaning Sequential Append），热工作集恒定驻留于 InnoDB Buffer Pool，不产生跨历史分区的随机页分裂。同时，在稳态流式运行期，**`94.59%` 的增量读取直接命中 Artery 内存快路（零状态库读 I/O）**，且 **`81.1%` 的进度刷盘由合并水位机制消除**，状态库负载收敛为纯粹的微批顺序落盘。设单原子变更组经 `Z1`（Zlib）压缩后的平均落盘帧字节数为 $\bar{b}_{\text{Z1}}$、元数据定长开销为 $b_{\text{meta}}$，底层持久化卷的顺序写入带宽为 $BW_{\text{disk}}$，InnoDB Redo Log 与 Doublewrite Buffer 的综合顺序写放大系数为 $\alpha_{\text{InnoDB}} \approx 2.4$，则单台状态库实例所能承载的总捕获聚合吞吐上界为：

   $$
   \Lambda_{\max}(L) = \frac{BW_{\text{disk}}}{\alpha_{\text{InnoDB}} \cdot (\bar{b}_{\text{Z1}} + b_{\text{meta}})}
   $$

   代入典型 OLTP 压缩行帧均值（$\bar{b}_{\text{Z1}} + b_{\text{meta}} \approx 300\text{ B}$）与普通云端 SSD 顺序带宽（$BW_{\text{disk}} = 250\text{ MiB/s}$），单台状态库理论聚合上限即达 $\Lambda_{\max}(L) \approx 3.49 \times 10^5\text{ rows/s}$（NVMe 卷可达百万行/秒量级），足以独立汇聚十余至数十个高负载源实例的并发日志流。
2. **基于捕获域的无共享水平分片（Shared-Nothing Domain Partitioning）**：  
   更为关键的是，不同源实例对应的捕获域 `captureId` 在数据模型与恢复协议上**严格正交无共享（Zero Cross-Capture Transactions or Global Watermarks）**。当平台纳管的源数据库规模增长至数百台、超出单台状态库磁盘带宽 $\Lambda_{\max}(L)$ 时，控制面仅需按确定性映射 $\text{Shard}(captureId) \mapsto \{L^{(1)}, L^{(2)}, \dots, L^{(M)}\}$ 将不同捕获域挂载至 $M$ 组独立的状态库实例，集群整体持久日志吞吐即呈严格的**无协调线性水平扩展 $O(M \cdot \Lambda_{\max}(L))$**。

---

## 8. 纯函数式 Pekko Typed 实现与实证评估（Implementation & Evaluation）

### 8.1 编译期密封代数与双层运行时架构（测量 `@ f571524`，代码现状 `@ 0a73d65`）

系统在 Scala 2.13 与 Apache Pekko 1.1.3 上按零交叉包（Zero Split Packages）拆分为四个编译期物理隔离模块（全仓 `241` 个 Scala 源文件、`46,384` 行，单文件均严格控制在 700 行以内，最高 `MySQLCaptureStore.scala` 的 699 行；`sbt --batch test` 全量 `78` 套测试集、`257/257` 用例零失败通过（`common` 66 · `capture` 93 · `worker` 97 · `iceberg` 1），编译零警告）：
- **`pekko-cdc-common`**：承载密封线协议 `TablePushProtocol`、强类型生命周期代数 `CdcLifecycleTypes`、DBSP $\mathbb{Z}$-Set 相位感知批内折叠器 `CdcZSetBatchFolder`、128 位阿贝尔异或同态在线对账器 `LiveXorHashVerifier`、Wormhole 内联新鲜度心跳信标 `WormholeHeartbeatDatamarker`、JDK 21+ 虚拟线程自适应阻塞池 `CdcBlockingExecutors`、Pekko Distributed Data 集群状态缓存 `CdcClusterStateCache`（`LWWMap` CRDT + `MemberRemoved` 自动摘除）、三级无锁纳米令牌桶流控器 `CdcTokenBucket` 与热广播缓存 `CdcQosStateCache`（`task -> capture -> global`）、全局快照并发计数器 `CdcSnapshotSlotCounter`（`PNCounter` CRDT）、控制面端到端透传的声明式列重命名/投影映射重写器 `CdcColumnProjection` 与异构目标端幂等建表器 `CdcTargetTableProvisioner`、UUIDv7 时间戳内嵌式跨节点 W3C `traceparent` 链路追踪器 `CdcTraceContext`、流式零 AST 编码器 `CdcFastJson`、`RANGE` 分区共享日志 $L$ 及方言扩展契约 `cdc.spi`；
- **`pekko-cdc-capture`（`role=capture`）**：以根守护者 `CaptureGuardian` 启动完整监督树，通过 `SourceCaptureEngineFactory` SPI 同时装配 MySQL Binlog（`SharedMySQLCapture`，内置单表解码故障隔离罩）与基于物理逻辑复制槽长连接复用（`pg_logical_slot_peek_changes` / `pg_replication_slot_advance`）及 `wal2json` v1/v2 解码的 PostgreSQL 引擎（`PostgresLogicalCaptureEngine` + `PostgresSlotWalStreamSource`），异步旁路驱动库级正则路由自动入流评估器 `CdcAutoRouteEvaluator`，承载 `LocalCaptureDomains`（**每个** capture Pod 各持一个本地 `CaptureDomainActor`，按 `200 ms` 周期探测「租约行 + 前任会话的 `GET_LOCK`」，由纯函数决策表 `CaptureOwnershipClassifier` 判定 `ActiveLocally` / `Takeable` / `HeldByLiveOwner` / `Initializing(ageMs)` / `ProbeFailed`；1s 续约心跳、5s 静默新鲜度信标与 15s 服务端零拷贝控制帧归档 + `DROP/OPTIMIZE PARTITION` 三级日志 GC 仍由该 actor 原生驱动，全仓**零 Java `ScheduledExecutorService`**）、`CdcNodeTelemetryActor` 及双层 Actor 运行时控制台（`:8080/ui`，含 `/api/v1/cdc-qos`、`/api/v1/cdc-auto-routes` 与 `/api/v1/cdc-tasks/{id}/verify` 控制面端点）；
- **`pekko-cdc-worker`（`role=worker`）**：以根守护者 `WorkerGuardian` 启动无头执行树（运行期**零 `io.debezium`、零 `pekko-http` JAR**），统一监督 `JournalGuardian`（启用每 100 事件快照折叠保留并兼容僵尸围栏）、`SnapshotChunkWorker`（`Routers.pool` + `Routers.group` 纯 `Future` 跨节点扇出 + `LIMIT 1 OFFSET` / $O(1)$ 均匀整数切片与 PostgreSQL `PostgresCtidSplitStrategy` 物理块切分）、`TableCdcSharding` 与 `ClusterSingleton` 协调器。引导期 `CdcBootstrapKernel` 通过非阻塞 `stepAsync` 推进快照与多版本 Schema `(B, F]` 追赶；每个 `TableActor` 内部**零 `var` 可变字段、零 `Await.result`、零 `Thread.sleep` 轮询**，并在 `TableCdcGraph` 内集成 $K=4$ 路主键一致性哈希跨批流水线 `SubSpanBatchPipeline`、多唯一键因果槽冲突检测器 `CausalitySlotDetector` 及 MySQL `rewriteBatchedStatements` / PostgreSQL `UNNEST` 幂等批写；
- **`pekko-cdc-sink-iceberg`（可选湖仓扩展模块）**：依托 `SinkApplyEngine` SPI 实现零 Hadoop 依赖的 `IcebergParquetApplyEngine` 与标准 `PAR1` Parquet 编解码器 `MiniParquetCodec`，自动结合 `CdcZSetBatchFolder` 生成 Parquet Data Files 与 Equality-Delete Files，并通过 Iceberg v2 Snapshot Summary 乐观锁原子提交 `group_ledger` 收据。

### 8.2 Kubernetes 实机评估与专项隔离实验

本节严格区分两类证据。**(a) 生产基线期观测**：2026-11 至 2026-12 在 `bigdata-lab` 长期运行的生产镜像（`build-48` ~ `build-56`）与同集群**更大规格** Flink 部署（含 Paimon 湖仓作业）的对照，用于说明部署形态差异；**(b) 同口径对撞**：2026-12-09 在同一节点、同一 cgroup 上限、同一 MySQL 实例上完成的最小规模对照，是唯一可直接归因的数据。两者不可混淆，故分列如下。

#### 8.2.0 对照总表（本节的唯一引用入口）

**§8 的所有对比数字以本表为准**，后续各小节只补充口径、方法与过程记录，不再重复给出比值。
同节点、同 cgroup（每 Pod `1 CPU` / `1 GiB`）、同 MySQL 实例；Pekko = `2 Capture + 2 Worker`，Flink = `1 JM + 2 TM`（`flink:1.20.0` + `mysql-cdc:3.6.0`）。取数规则为**「该主张最新一轮实测」**。

| 场景 | 负载 | Pekko CDC | Flink CDC 3.6 | 结果 |
| :--- | :--- | ---: | ---: | :--- |
| **全量快照**（Flink `p=1`） | 12.8 万行 | `8.706 s` `[7.49 .. 11.75]`，`n=6` | `24.788 s` `[24.67 .. 25.00]`，`n=3` | Pekko **`2.85x`**（交叉 `2.11 ~ 3.31x`） |
| **全量快照**（`p=2`） | 12.8 万行 | `8.706 s` | `16.667 s` `[16.62 .. 21.78]`，`n=3` | Pekko **`1.91x`** |
| **全量快照**（`p=4`，匹配并行度） | 12.8 万行 | `8.706 s` | `12.835 s` `[12.40 .. 14.57]`，`n=3` | Pekko **`1.47x`**，但区间 `1.06 ~ 1.94x`，两侧极差已重叠 |
| **多表并行快照** | 4 表 × 2 万 = 8 万行 | `10,546 ms`（`7,586 rows/s`） | `16,256 ms`（`4,921 rows/s`） | Pekko **`1.54x`**（仅 `N = 4`，不可外推） |
| **增量突发** | `4,995` 行 / `37` 事务 / 间隔 `5 ms` | `2,386 rows/s`，P50 `838.6 ms` | `2,440 rows/s`，P50 `709.5 ms` | **同量级**（生成端自身漂移 `2.00x`） |
| **持续压力** | `19,980` 行 / `148` 事务 / 无间隔 | `2,560 rows/s`，P50 `2,162` / P95 `3,907 ms` | `2,452 rows/s`，P50 `2,672` / P95 `7,313 ms` | **同量级**，P50/P95 Pekko 略优（漂移 `2.09x`） |
| **常驻内存** | 4 Pod vs 3 Pod | `1,670 MiB` `[1,655 .. 1,687]` | `1,024 MiB` `[955 .. 1,137]` | **Flink 省 `1.63x`**（对本文不利） |
| **毒丸 DDL 隔离** | 6 表单作业注入 `DROP COLUMN` | 坏表 `t+25 s` 确定性 `PAUSED`；`5/5` 健康表零重启 | 数据面也零连坐（`3/3` 无平台期）；坏 pipeline 无限重启，作业在 `RUNNING ↔ RESTARTING` 抖动 | **数据面打平**，差别在运维可见性 |
| **捕获 `SIGKILL` 接管** | 强杀持有租约 / 任务的实例 | 新写入行落地 `5,308 ms` | `3,997 ms` `[3,951 .. 10,255]` | **Flink 略快** |
| **动态加表** | 加 1 表，同时 5 张热表持续写 | 首行 `4.98 s`，已有表停写 **`0.0 s`** | 首行 `16.85 s`，已有表停写 **`14.2 s`** | Pekko 不打断已有表；Flink 的 `16.85 s` 是取消 + 重提的代价，不是调度性能 |

**三条读法要点。**

1. **只有快照能下定量结论。** `2.85x / 1.91x / 1.47x` 都是**建流端到端**口径（含任务受理段），**不是纯扫表吞吐**：`128,000` 行、`6` 次初始化中端到端 `8.0 ~ 16.0 s` 里 bootstrap 内部只占 `1.5 ~ 4.5 s`（§8.2.14）。Pekko 侧极差 `57%`，Flink 侧 `1.3%`——波动来自 Pekko，因此快照只写「数倍差距，波动主要在 Pekko 侧」，不引到小数点后两位。
2. **突发与持续压力不可归因于引擎。** 两次重复之间生成端速率本身漂移 `2.0x ~ 2.1x`，吞吐与 P50 同步移动，故只能写「在生成端该区间内两臂同量级」。
3. **两行对本文不利**：常驻内存高 `1.63x`，接管 Flink 略快。这两条不在任何地方表述为 Pekko 优势。

**已被本表取代的早期说法**（仅作轮次记录，不得再引用）：快照 `2.62x`（更早轮）与 `3.17x`（`2026-12-09` 轮）、匹配并行度 `1.16x`、突发 `1.39x`、持续压力 `1.21x`、内存 `1.71x`、「Flink 单表故障必连坐」、「Flink 接管 `12 ~ 28 s`」、「Pekko `542 ms` 接管 / `~320 ms` 加表」。逐条的作废原因见 §8.5 与 §8.6。

#### 8.2.1 生产基线期观测（跨部署规模，`build-48` ~ `build-56`）

实验运行于 Kubernetes `bigdata-lab` 集群（容器化 MySQL 8.0，目标库限制 `1 GiB` RAM；Pekko CDC 部署 `2 Capture + 2 Worker` 共 4 个高可用 Pod；对照同集群运行的 Apache Flink 1.20 + Flink CDC 3.6 作业及自动化基准套件 `PekkoVsFlinkNicheBenchmarkSpec`）：

> **本节不是对照结论，只说明部署形态差异。** 两侧的部署规模、目标库负载与环境窗口都不同，因此下表每一行**都已有同口径替代值**（见 §8.2.0），引用时必须用后者。保留本节是为了让「为什么早期结论看起来更漂亮」这件事可被复核——六个数字里五个在同口径下收窄，一个（内存）反向。

| 评估维度 | 实验负载与配置 | Flink CDC 3.6 基线表现 | **Pekko CDC 实测结果** |
| :--- | :--- | :--- | :--- |
| **常驻集群内存（WorkingSet）** | 高可用全开常驻运行 | `2,187 MiB`（纯 CDC）/ `5,419 MiB`（含 Paimon） | **`~1,228 MiB`（`1.20 GiB`）**（相对**该规模**降低 `44% ~ 77%`；**不适用于最小 Flink 部署，反例见 §8.2.2**） |
| **冷表目录解耦与按需激活** | 注册 `10,000` 张表，仅激活 `20` 张热表 | 监控表元数据常驻 Enumerator 与 Checkpoint 状态 | **`9,980` 张冷表 = `0` Actor / `0 B` 堆内存**，唤醒 `< 2 ms`〔该数字仅由受控套件支撑：本 footprint 并发上限仅 `6` 表，无法进入 1 万表可比状态，见 §8.2.7〕 |
| **无锁并行全量快照吞吐** | `128,000` 行跨双 Worker Pod（13 切片） | `15,000 ~ 50,000 rows/s`（切流需等 Checkpoint） | 纯扫写 `3.60 s`（**`35,585 rows/s`**），端到端 `4.16 s` 入流〔基线期口径；2026-12-09 同 cgroup 口径为 `10.81 s` / `11,839 rows/s`，见 §8.2.2〕 |
| **单表实时增量吞吐与延迟** | `5,000` 行突发事务流（37 批） | **`5,000 ~ 20,000+ rows/s`**（内存直连优势） | 持续 `1,519` / 峰值 `2,448 rows/s`，P50 **`178 ms`**（Artery 命中率 **`94.59%`**，`J` 写削减 **`81.1%`**）〔基线期口径；2026-12-09 **首轮**同口径（`bench-76/77`，单次）为突发 `1,873 rows/s` / P50 `971 ms`、持续压力 `3,187 rows/s` / P50 `1,787 ms`；**同日稍后 `bench-92/86` 的 3 次重复另给一组值**（突发 `2,386`、持续 `2,560 rows/s`），两轮镜像与环境均不同、**不可相减**，3 次重复那一轮见 §8.2.2〕 |
| **毒丸 DDL 故障爆炸半径** | `20` 健康表并发写 + `1` 表注入窄化/删列 DDL | 触发连通 Region Failover，**20 张健康表全部连坐重启**〔该观测未开启 `region` 失效转移；2026-12-09 等价注入下**数据流不连坐**，见 §8.2.12〕 | 坏表精准停在变更前边界 `PAUSED`；**`20/20` 健康表 `0` 重启（爆炸半径 `0%`）**〔2026-12-09 同 footprint 复现：`5/5` 健康表零重启，坏表在 `t+25 s` 的首个轮询窗口转 `PAUSED`，见 §8.2.7〕 |
| **捕获节点 `SIGKILL` 故障切换** | 强杀主 Capture Pod 测恢复续传时间 | `12 s ~ 28 s`（算子图重调度与状态恢复）〔2026-12-09 开启 `region` 失效转移后同口径为 **`3,997 ms` 中位**，见 §8.2.12〕 | **本地选举**：删除 → 新 owner 拿租约 **`514 ms` 中位**（优雅）/ **`245-466 ms`**（`SIGKILL`）；删除 → 继任者 domain 启动 **`2,523 ms`**；**删除 → 其后写入的行落地 `5,308 ms` 中位**（3/3 样本，原 `6,021 ms`）；强杀 → 目标追平 **`33.9 s`**（两节点口径，零丢失）。四个口径不同，见 §8.2.7 / §8.2.8 / §8.2.9 |

**实证归因与利特尔法则（Little's Law）微观瓶颈拆解**：实验数据清晰验证了架构取舍的守恒律——Flink CDC 省去了中间关系库持久化落盘，因此在单表万行/秒级超高吞吐流计算与湖仓 2PC 写入上占据优势；而 Pekko CDC 主动支付了一次顺序写共享日志 $L$ 的磁盘事务代价，换取了**单源 1 连接下的跨表反压彻底解耦、`0%` 故障连坐半径、`0 B` 冷表堆内存驻留**（连坐半径与接管的同口径复核见 §8.2.7：连坐半径复现，亚秒级接管未复现）。进一步对当前基线单表增量峰值（`2,448 rows/s`）施以利特尔法则（Little's Law）[27] 微观归因可知：在 `TableCdcGraph` 当前保守默认配置（固定批次上限 $B = 128$ 且严格单飞串行提交 `mapAsync(1)`，即在途批次窗口 $W_{\text{inflight}} = 1$）下，单表理论吞吐受限于容器网络往返与目标库事务 `COMMIT` 刷盘耗时之和（实测单次带账本事务 $\text{RTT}_{\text{commit}} \approx 52\text{ ms}$）：

$$
\Lambda_{\text{table}}(W_{\text{inflight}}=1) = \frac{B}{\text{RTT}_{\text{commit}}} \approx \frac{128}{0.052\text{ s}} \approx 2,461\text{ rows/s}
$$

解析预测值（`2,461 rows/s`）与实测峰值（`2,448 rows/s`）吻合度达 `99.5%`，严格证明当前单表吞吐上限并非受制于 Actor 邮箱调度或共享日志 $L$，而纯粹源于 $W_{\text{inflight}} = 1$ 下等待目标端事务确认的网络与磁盘空泡——这也直接导出了 §10.1 中在单 `TableActor` 内引入 $K$ 路跨批重叠流水线（`SubSpanBatchPipeline`，将有效并发窗口提升至 $K \times W$）的闭式优化路径。需要说明的是，该 `2,448 rows/s` 是 `build-48`/`build-53` 在另一种目标库负载下的观测值；2026-12-09 同口径实测为 `3,187 rows/s`（见 §8.2.2），仍低于同一受控套件的完整链路，说明实机路径上存在消融矩阵未覆盖的串行点，本节模型只界定其下界而非上限。

#### 8.2.2 同口径对撞实测（2026-12-09，两臂各 3 次重复：Pekko `bench-92/86` vs Flink `1.20.0`）

> **数字入口在 §8.2.0。** 本节只解释口径、波动来源与作废理由。快照的主值已换成 2026-12-10 那一轮（§8.2.0 前两行），本节表格里的 `3.17x` 是 2026-12-09 轮的记录。

为消除"对照对象规模不同"与"口径未冻结"两个偏差，2026-12-09 在同一工作节点（16 核 / 92 GiB）、同一 cgroup 上限（每 Pod `1 GiB` / `1 CPU`）、同一 MySQL 实例上连续测量两套系统。Pekko 拓扑为 `2 Capture + 2 Worker`；Flink 为 `1 JobManager + 2 TaskManager`（`flink:1.20.0-scala_2.12` + `flink-sql-connector-mysql-cdc:3.6.0-1.20`，JDBC sink `buffer-flush.max-rows=1000` / `interval=200ms`）。端到端延迟统一定义为"事务 `COMMIT` 返回 → 目标表该事务累计行数可见"，读取端以**主键区间**谓词每 `20 ms` 采样，避免预热行污染（不带谓词的 `COUNT(*)` 会把收敛时间低估约 `40%`，本轮已整批作废）。

| 场景 | Pekko CDC | Flink CDC 3.6 | 比值 |
| :--- | ---: | ---: | :--- |
| **128,000 行全量快照**，Flink `parallelism=1`（`2026-12-09` 轮，**快照行已被下表取代**） | `7.97 s` [`7.16 .. 8.25`]（首行 `7.05 s` [`6.23 .. 7.46`]） | `25.23 s` [`24.96 .. 25.65`]（首行 `9.18 s` [`8.98 .. 9.68`]） | 3.17x |
| **4,995 行增量突发**（37 事务，间隔 `5 ms`） | `2,386.00 rows/s` [`895.00 .. 2,528.00`]，P50 `838.60 ms` [`635.50 .. 3,492.20`] | `2,440.00 rows/s` [`1,425.00 .. 2,597.00`]，P50 `709.50 ms` [`642.70 .. 1,363.80`] | — |
| **19,980 行持续压力**（148 事务，无间隔） | `2,560.00 rows/s` [`1,282.00 .. 2,997.00`]，P50/P95 `2,161.90` [`2,144.70 .. 7,335.60`] / `3,906.70 ms` [`3,734.00 .. 14,475.30`] | `2,452.00 rows/s` [`2,445.00 .. 4,471.00`]，P50/P95 `2,672.20` [`1,544.70 .. 5,368.10`] / `7,312.70 ms` [`3,373.60 .. 7,565.20`] | — |
| **常驻内存峰值**（Pekko 4 Pod vs Flink 3 Pod） | `1,670.00 MiB` [`1,655.00 .. 1,687.00`] | `1,024.00 MiB` [`955.00 .. 1,137.00`] | — |


**快照的当前主值是 2026-12-10 那一轮，不是上表。** 快照是唯一在 2026-12-10 又重测过一轮的场景（Pekko `bench-96` / `bench-97` 各 `3` 次合并 `n = 6`；Flink 侧 `p10g` 的 `parallelism = 1 / 2 / 4` 各 `3` 次）：

| 对照 | Flink 中位 | Pekko 中位 | 比值 | 交叉极差 |
| :--- | ---: | ---: | :---: | :--- |
| `p1` | `24.788 s` `[24.672 .. 25.001]` | `8.706 s` `[7.493 .. 11.746]` | **`2.85x`** | `2.11x ~ 3.31x` |
| `p2` | `16.667 s` `[16.623 .. 21.778]` | `8.706 s` | `1.91x` | `1.42x ~ 2.22x` |
| `p4` | `12.835 s` `[12.403 .. 14.572]` | `8.706 s` | **`1.47x`** | **`1.06x ~ 1.94x`** |

**快照一律引用这一轮**：`2.85x`（`p1`）与 `1.47x`（`p4`）。上表的 `3.17x` 是 2026-12-09 轮，按「取最新一轮」的规则不再作为主值，只保留为轮次记录——两轮不可相减（Flink 侧 `25.23 → 24.788 s`、Pekko 侧 `7.97 → 8.706 s`，移动的主要是 Pekko 的极差）。上表的**突发、持续压力与内存三行没有更新的一轮**，因此仍是这三个场景的当前主值。

**表中所有数字均来自 2026-12-09 的 3 次独立重复**，报中位与 `[min .. max]`；Pekko 侧镜像为 `capture:bench-92` / `worker:bench-86`（含本地选举重构），Flink 侧为 `flink:1.20.0` + `flink-sql-connector-mysql-cdc:3.6.0-1.20`。原始 JSON 与条件记录见 `support/benchmark/live/results/p10*/`。

**必须同时声明的五点口径。**

0. **这一行是「冷启动建流」口径，不是纯扫表口径（2026-12-10 补充）。** 阶段分解（§8.2.14）显示：`128,000` 行、`bench-101` 上 6 次初始化中，端到端 `8.0 ~ 16.0 s` 里 bootstrap 内部只占 `1.5 ~ 4.5 s`，其余 `6 ~ 11 s` 在「受理 → 首个 bootstrap step」之间。Flink 侧对应的是作业提交与调度，两者成本结构不同，所以该比值可以引用为**用户可见的建流延迟之比**，不能引用为**扫表吞吐之比**。
1. **快照的定量结论取最新一轮：`2.85x`（`p1`）与 `1.47x`（`p4`）。** 2026-12-10 的 Pekko `bench-96` / `bench-97` 合并 `6` 次为 `8.706 s` `[7.493 .. 11.746]`，对 Flink `p1` `24.788 s` `[24.672 .. 25.001]` 是 `2.85x`。2026-12-09 那轮的 `3.17x`（`7.97` vs `25.23 s`）依「取最新一轮」的规则不再作为主值，只作轮次记录。**两轮的极差都说明同一件事：Flink 侧几乎不动（`25.23 → 24.788 s`，极差 `1.3%`），波动在 Pekko 侧（`7.49 ~ 11.75 s`，极差 `57%`）**，所以快照结论只能写「数倍差距，波动主要来自 Pekko 侧」，不要引到小数点后两位。首行也已经是 Pekko 更快（`7.05 s` vs `9.18 s`），不再需要靠"尾段收敛"解释优势——这与更早一轮"Flink 首行反而更快（`8.59` vs `9.88 s`）"相反，原因是 Pekko 侧镜像从 `bench-77` 换成了含本地选举重构的 `bench-92`。
2. **匹配并行度这一项已补测（2026-12-10，`p10g`）：中位 `1.47x`，而不是旧引用的 `1.16x`。** Flink 侧 `parallelism = 1 / 2 / 4` 各 3 次（`128,000` 行，同节点同 cgroup，每次独立建表 + 独立 `server-id` 段，避免重复读同一张表）：

| Flink `parallelism` | 完成时间中位 | 极差 | 吞吐 | 相对 `p1` |
| :---: | ---: | ---: | ---: | :---: |
| `1` | `24.788 s` | `[24.672 .. 25.001]` | `5,164 rows/s` | `1.00x` |
| `2` | `16.667 s` | `[16.623 .. 21.778]` | `7,680 rows/s` | `1.49x` |
| `4` | `12.835 s` | `[12.403 .. 14.572]` | `9,972 rows/s` | `1.93x` |

同日 Pekko 侧回归 `6` 次（`bench-96` / `bench-97`，两次各 `3` 次，`p10b_measure.py`）：`rows_complete` 中位 `8.706 s` `[7.493 .. 11.746]`，`6/6` 成功。因此 `p4` 下 Pekko 领先 `12.835 / 8.706 = 1.47x`。**但两侧极差已经重叠**：Pekko 最慢样本 `11.746 s` 对 Flink `p4` 最快样本 `12.403 s` 只有 `1.06x`，而 Pekko 最快对 Flink 最慢是 `1.94x`。所以 `n = 3` 只能说“中位仍有优势、区间下界接近持平”，**不能**据此断言“匹配并行度后优势消失”，也不能断言它不变。旧值 `1.16x` 对应的是 Pekko 约 `10.8 s` 的一轮（`bench-76/77`），Flink 侧未变（`12.52` → `12.835 s`），差异来自 Pekko 侧变快，两轮不可相减。
3. **突发与持续压力两行不可归因于引擎。** 两次重复之间，生成端速率本身在 `1,674 ~ 3,349 rows/s`（突发，`2.00x`）与 `2,514 ~ 5,244 rows/s`（压力，`2.09x`）之间漂移，吞吐与 P50 随之同步移动。例如 Flink 压力 P50 从 `1,545` 跳到 `5,368 ms`，对应的是那次源端只喂进了一半的行，**不是 Flink 变慢**。这两行的正确读法是「在生成端该区间内两臂同量级」，不能写成某臂领先。
4. **内存结论未变、且对本文不利**：Pekko 4 Pod `1,670 MiB [1,655 .. 1,687]` vs Flink 3 Pod `1,024 MiB [955 .. 1,137]`，Pekko 仍高 `1.63x`。§8.2.1 的 `44% ~ 77%` 优势只对含 Paimon 的大规格 Flink 成立。
5. **三组数字不可跨轮次相减。** 主值 `2.85x` 测于 `bench-96/97` + `p10g`（2026-12-10）；`3.17x` 测于 `bench-92/86`（2026-12-09）；`2.62x` 测于 `bench-76/77`（更早）。镜像不同，比值的差异里既有实现改进也有环境漂移（Flink 侧镜像未变却快了 `11% ~ 24%`，说明那几轮环境整体偏暖），不能把差值整块归给代码。

**与受控消融的交叉验证**：§8.4 受控套件（**3 次重复**）给出 `Full System` = `20,671 [18,799 .. 22,273] rows/s`、`- SubSpan` = `7,041 [6,802 .. 7,284] rows/s`、`- Statement Batching` = `2,181 [2,116 .. 2,194] rows/s`。本次实机压力为 `2,560 [1,282 .. 2,997] rows/s`，与最慢的受控逐行路径（`2,181`）**同量级**，但只有受控完整链路的 `0.12x`——不过这个比值本身不可靠，因为实机压力的生成端速率只有 `2,514 ~ 5,244 rows/s`，端到端数字被上游喂入速率封顶。为说明受控套件内部的量级关系，按 `B = 128` 反推等效提交往返：

$$
\text{RTT}_{\text{eff}} = \frac{B}{\Lambda_{\text{table}}} = \frac{128}{1085} \approx 118\ \text{ms}
$$

随后的段级埋点实验（2026-12-09，配套记录 §4c）给出了确定答案，并推翻了三个早期猜测。（i）`SubSpan` 确在工作：埋点计数为 `512` 次 segment 调用 / `128` 个批次 = **恰好 4 段/批**，且 `191/192` 批被规划成多 lane。（ii）目标库不是瓶颈：同一目标库上裸执行「128 行 upsert + 组账本收据」仅需中位 `7.6 ms`。（iii）`pipelineWindow` 不是瓶颈：由 `4` 提到 `8` 反而变慢。**当时的归因是组账本（`pekko_sync_cdc_group_ledger`）的读-写-提交被 4 个 segment 重复支付四次。**段级实测（`106` 组/批）为：`ledgerFetch`（`SELECT … WHERE group_id IN (…)` 查重）`30 ms`（`45%`）、`commit` `23 ms`（`34%`）、`ledgerInsert` `13 ms`（`20%`），而真正写业务行的 `applyEvents` 仅 **`1 ms`（`1.5%`）**；灌积压期 `512` 组/批时三者分别放大到 `230 / 41 / 115 ms`，`applyEvents` 仍只有 `10 ms`。三条放大机制叠加：① 账本行存完整组证据 JSON，大字段逐行读取；② `ledger-retention-minutes` 默认 `0`（不裁剪），实测该表已 `388,410` 行且只增不减，查重成本随运行时长线性恶化；③ `SubSpanBatchPipeline` 让每个 segment 各自独立执行 `ledgerValidate + ledgerFetch + ledgerInsert + commit`，账本代价被付 4 次，而 4 段的实测并行收益仅 `1.9x`（`4 × 81 ms` 的工作量在 `171 ms` 内完成）。据此修正的吞吐关系为 `Λ ≈ G / (4 × (t_fetch + t_insert + t_commit + t_apply) / 1.9)`，代入 `106` 组得 `≈750 rows/s`，与实测 `681` 吻合。若把账本查重与写入提升为每批一次、并把 `evidence` 换成定长摘要，同批次可望降至 `≈35 ms`，理论上限抬到 `≈2,800 rows/s`。该预测中「查重 `SELECT` 是主因」这一半已被随后的实施与复测推翻（§8.2.4），「每段重复支付账本代价」也被 §8.2.6 修正为「保留期从未生效导致的表级膨胀」。本节保留原始推理链，是为了让归因过程本身可被复核，而不是因为这些推断仍然成立。本文据此把单表吞吐列为已知瓶颈（§9），而不是已达成的性质。

#### 8.2.3 实机暴露并修复的四类内核缺陷

本轮压测的最大产出不是数字，而是四个只在"真实流量 + 真实重启"下才会现形的缺陷。它们的共性是**单条 binlog 连接承载全部表，任何一处未分类异常都会升级为全局不可用**：

| 缺陷 | 触发场景 | 实机后果 | 修复 |
| :--- | :--- | :--- | :--- |
| **`barrier changed` 全进程退出** | Capture 重启或 reconciler 与回调并发，同一 marker 被二次观察，END 位点与已持久化围栏不同 | `require` 抛错 → `CaptureGuardian` 判定 `FatalCaptureExitReason`，**整个 Capture Pod 退出，该实例所有表同时中断** | `bind` 改为幂等（以持久化围栏为准）；回调路由增加兜底，单 marker 异常不再升级为 fatal |
| **冷启动准入死锁** | 全量滚动重启后，表全空闲 | 准入要求 `durableAck <= confirmedAck`，而无流量则无 ACK，消费者又要先准入才能启动 → 新订阅永远 `CAPTURE_STARTING` | 保留严格判据，`30 s` 宽限后允许仅凭已加密校验的 durable ACK 链准入（`durable > floor`）；新增 2 条单测 |
| **状态库死锁被判致命** | Capture 回调、GC、分区维护并发写状态库 | InnoDB `1213` / SQLState `40001` 瞬态锁反转 → 同样触发 fatal 退出 | `MySQLCaptureStore.tx` 对 `1213/40001` 做最多 4 次退避重试，事务整体原子重放 |
| **目标表归属残留** | 取消任务并 `DROP` 目标表后重新订阅 | `pekko_bootstrap_targets` 残留归属行 → `target already belongs to another initialization` | 本轮以脚本清理归属行绕过；待产品化为"取消 / 重建"联动释放 |

对应源码：[`CaptureSubscriptionStore.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSubscriptionStore.scala)、[`SharedCaptureCallbackRouter.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala)、[`CaptureStartupGuard.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureStartupGuard.scala)、[`MySQLCaptureStore.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala)。完整的实验方法、原始数据出处与作废样本说明见配套记录 [`2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../../../docs/zh/research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)。

#### 8.2.4 已实施的吞吐修复与复测（含一处自我推翻）

根据 §8.2.2 的段级归因，本轮实施了两项修复，并以「每次只改一个变量」的方式复测：

| 编号 | 修复 | 段级证据 |
| :--- | :--- | :--- |
| **F1** | 组账本查重由「先 `SELECT` 再 `INSERT`」改为「先 `INSERT`；撞重复键才回滚到 savepoint 并回读一次」 | `ledgerFetch` 段在稳态彻底消失 |
| **F2** | 账本 `evidence` 由完整 canonical JSON（实测均值 `1,254 B`）改为定长 SHA-256（64 字符），旧行双向兼容匹配 | `ledgerClaim` P50 `117 → 76 ms`（`−35%`），P95 `321 → 218 ms`（`−32%`） |
| **F3** | 13 个提交阶段（含 `srcGap`、`ledgerClaim`、`finalize`）全部改为**常开** Prometheus 指标 | 可直接从 worker `:9090/metrics` 读 P50/P95/P99，无需诊断开关 |
| **F4** | 同表重注册：回收「未绑定 `B` 且控制任务已终态」的残留行；被 `TABLE_ALREADY_SUBSCRIBED` 暂停的后继任务自动回表 | 两类各 4 条单测，同表可重复注册 |
| **F5** | 保留期有界排空（每次最多 8 × 5000 行），数据库拒绝时返回 `blockedReason` 而非静默 | 积压能在一次 pass 内真正下降 |
| **F6** | 新增账本指标：`cdc_ledger_trim_deleted_total` / `cdc_ledger_trim_failed_total` / `cdc_ledger_rows` / `cdc_ledger_rows_overdue` / `cdc_ledger_oldest_age_seconds`；被拒时打一次 WARN | 限制不再可能静默失效（之前 `730,405` 行 100% 超期而无人知） |
| **F7** | 迁移脚本 [`pekko-sync-cdc-group-ledger-retention.sql`](../../../common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql)：保留 `BEFORE UPDATE` 防篡改，删掉 `BEFORE DELETE`，写清 `retention >= 最长不可回放窗口` | 解决「配了保留期但物理上不可能生效」 |

**被推翻的假设（两次）：**若查重 `SELECT` 真是主因，F1 应带来接近 `2x` 的提升。实测没有。同一时刻的段级数据表明，F1 之后仅剩的账本写入仍独占一段的 `86%`。第二轮进一步把「每段一次 `fsync`」也排除了：`K=1`（一批一事务）反而慢 `2.4x`，而 `ledgerClaim` 对行数线性（`~1.1 ms/行`）。

为排除其它解释，又做了两个反向对照：（i）删掉 `idx_group_ledger_committed_at` 二级索引并关闭保留期裁剪，`ledgerClaim` 的 P50/P95 **逐位不变**（`117 / 321 ms`）；（ii）把镜像 CPU 限额从 `1` 核提到 `4` 核，`cfs` 限流次数从 `54/529` 降到 `1/885` 但吞吐不变（`1,348` vs `1,316 rows/s`）。二者共同排除了「索引页争用」与「CPU 不足」。

**端到端仍未跑到理论值的原因是可观测的：**同配置下 e2e 呈**双峰**：`bench-69/70`（仅 F1）的六次为 `1,400 / 1,409 / 1,485 / 1,400 / 2,560 / 2,727`，`bench-71`（F1+F2）的四次为 `1,416 / 2,244 / 2,432 / 2,828`；同一张表的紧邻两次（`1,416` 与 `2,432`）就能相差 `1.72×`。慢模式里 `srcGap`（读端相邻批到达间隔）与 `commit` 的 P99 同时冲出秒级，而唯一共享资源是一个 `1 GiB`、与宿主其他常驻负载共用的目标 MySQL 实例。

#### 8.2.5 阶段指标常开化与 `K` 的重新定量（2026-12-09 第二轮）

第一轮的段级数据只存在于临时日志里，这是三个错設假设的直接成因。因此把 13 个提交阶段全部改为**常开** Prometheus 指标（`cdc_sink_phase_ms{phase,quantile}` + `cdc_sink_phase_events_total`，每阶段固定 `1024` 样本环，节点级与集群级渲染器均输出），不再依赖诊断开关。

有了同表同镜像的可比数据后，对 `SubSpan` 并行度做了直接 A/B：

| 配置 | 每段/批组数 | `ledgerClaim` P50 | `finalize` P50 | e2e rows/s | converge |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `K = 4`（默认） | ~69/段 | 84 ms | 65 ms | **3,002** | 6.66 s |
| `K = 1`（一批一事务） | ~277/批 | 304 ms | 23 ms | 1,250 | 15.98 s |

两条推算：`84/69 ≈ 1.22 ms/行`、`304/277 ≈ 1.10 ms/行`，**几乎相等**。因此：

1. **账本成本是线性的 `~1.1 ms/行`，不是「每段一次 `fsync`」。** 若是后者，`K=1` 应快 `≈4×`，而不是慢 `2.4×`。
2. **`K=4` 的四条 lane 是必需的，不是零收益。** 它把 `277` 行的大 INSERT 拆成 4 个 `69` 行并发执行，把 `304 ms` 压到 `84 ms`（`3.6×`）。

于是单表吞吐可写成：

$$\Lambda \approx \frac{K}{t_{\text{ledger}} + K\,(t_{\text{commit}} + t_{\text{finalize}}/8)} \approx \frac{K}{1.1\ \text{ms} + K \cdot 0.02\ \text{ms}}$$

代入 `K=4` 得 `≈3,100 rows/s`，与实测 `3,002` 吻合。

#### 8.2.6 最终归因：`1.1 ms/行` 是保留期失效的后果，不是固有成本

上述线性关系只在**大账本**下成立。四个隔离 JDBC 探针（同驱动、同 URL、同 277 行）把它拆开了：

| 变量 | 实验 | 结果 |
| :--- | :--- | :--- |
| `addBatch` 是否被重写 | `addBatch` vs 手写多值 `INSERT` | **已重写**（`executeBatchWithMultiValuesClause`）；手写只快 `3.7x` |
| 行数 | 探针表 0 → 500,000 行 | **平的**（`0.036 → 0.047 ms/行`） |
| 行宽 | 1,254 B 载荷到 200,000 行 | **平的**（`0.123 ms/行`） |
| **主键分布** | 同一张真实账本表，只换主键 | 顺序键 `12 ms` vs 随机 SHA-256 `205 ms`（**`17x`**） |

机理：账本主键是随机摘要，每行落到不同 B+tree 叶子页；当表总字节数超过实例可读缓存时（该实例 `innodb_buffer_pool_size` 仅 `128 MB`，且与共享日志 `L`、各表 `J` 共用），每次就是一次随机页读。探针复现不出来，是因为 270 MB 的探针表能留在宿主 page cache，而 1.35 GB 的真实账本不能。

表为何 1.35 GB：`ledger-retention-minutes = 60` 已配，但账本表上的 `BEFORE DELETE` 触发器（`SQLSTATE 45000 'ledger immutable'`）拒绝一切删除，而应用侧用 `catch { case NonFatal(_) => () }` 把这个失败吞了。实测 `730,405` 行 **100% 超过保留期**。

修复三项（有界排空、拒绝可见、迁移脚本）后，同镜像同配置：大账本（48.8 万行）`1,363 rows/s`；压小账本后 `2,789 / 1,643 / 3,429`（中位 `2,789`，最好 `3,429`、converge `5.83 s`）。故本文把单表吞吐的表述改为：**受账本表总字节数与缓存容量支配**，而非一个固定常量；且小账本下仍存在本轮未解释的 `2x` 量级波动。

配套记录见 [`2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../../../docs/zh/research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md) §4d。

#### 8.2.7 隔离性与运维成本的实机复核（2026-12-09，`bench-76` / `bench-77`）

§8.2.1 的隔离性三行（毒丸爆炸半径、`SIGKILL` 接管、冷表堆内存）此前只有受控 JVM 套件或四节点基线的旁证。本轮把它们逐条搬到同一个两节点、每 Pod `cpu 1 / memory 1Gi` 的 footprint 上重做，结论是**一行复现、两行不成立**：

| 实验 | 方法 | 实测 | 与原声称对比 |
| :--- | :--- | :--- | :--- |
| 并发表容量 | 提交 6 张表并等待全部 `STREAMING` | `21 s` 内 `6/6` 进入 `STREAMING`；继续加表停在 `6` 张 | 夹逼出该 footprint 的**硬上限 = 6 张并发表** |
| 毒丸 DDL 爆炸半径 | 5 张健康表持续写 + 1 张注入 `DROP COLUMN`（目标端该列 `NOT NULL`） | 坏表在 `t+25 s` 的首个轮询窗口转为 `PAUSED`；健康表写入从 `50` 涨到 `175` 行，`5/5` 有数据；**Worker 重启 `0` 次** | **`0%` 爆炸半径复现**，但 N 从 `20` 降到 `5`（受容量上限约束） |
| 捕获 `SIGKILL` 接管 | `--grace-period=0 --force` 删除持有租约的 Capture Pod，期间持续写入 | 端到端追平 `33.9 s`（`5 -> 40` 行），任务回到 `STREAMING`，**零数据丢失** | 非同一口径；按原口径（滚动切换→binlog 接管）重测为 `3,570 ms` 中位 |
| 动态加表到首行 | `POST /api/v1/cdc-tasks` 到目标表出现该表首行，采样 5 次 | `3,299 / 3,335 / 3,604 / 4,482 / 4,489 ms`，中位 **`3,604 ms`** | **`~320 ms` 不成立**，慢 `~11x` |

**`542 ms` 的原始口径已被定位，且它测的不是端到端。** 该数字于 `aabd46e`（2026-12-04）引入，原文措辞是「实测**滚动切换** **Binlog 接管**仅 `542 ms`」——即 **优雅 `SIGTERM` 滚动升级 → 备用副本拿到 binlog 流所有权**，既不包含 `SIGKILL`，也不包含目标表追平。按它自己的口径重测（`t2b_rolling_takeover.sh`，判定点为 `CDC capture owner recovered after source lock release`）：**中位 `3,570 ms`**（n=5，`2,971 / 3,315 / 3,570 / 3,669 / 4,950 ms`），即 `542 ms` 在它自己的口径下也偏乐观 `6.6x`。

机制上这是可解释的，不是噪声：**在 `3a6d599` 的 sharded 设计里**，接管由**轮询**驱动而非事件驱动——`HeartbeatTick` 每 `1 s`，租约仍被占用时走 `ActivationCompleted(false)` 分支，起一个**单次 `2 s`** 的 `RetryAcquire` 定时器，`ActivationFailure` 则为 `3 s`。所以备用副本通常先撞上「租约还忙」，白等满 2 秒才拿到。`542 ms` 只有在 1 秒心跳恰好落在锁释放之后才可达，即**单次幸运采样**，不是中位。（该定时器结构随 `0a73d65` 一并下线，新设计见 §8.2.8。）

**该缺陷已修复并复测。** 交接延迟由三个 2 秒量级的定时项叠加：心跳 1 秒、租约忙时**单次 2 秒** `RetryAcquire`，以及**主导项**——单例选举后 activator 先等 **2 秒**才发出第一个 `EnsureActive`（实测占 3.49 秒中的 2.03 秒）。修复为：新增 `HandoffRetryPolicy`，租约忙时以 **200 ms** 重试、上限 15 次（约 3 秒，足够覆盖 Pod 退出）后才回落到 2 秒稳态轮询；activator 首次 reconcile 从 2 秒降到 **200 ms**。同一脚本复测：**中位 `1,857 ms`**（n=5：`1,612 / 1,784 / 1,857 / 2,777 / 27,770`），除一个离群样本外全部低于 `2.8 s`（修复前最低样本为 `2.97 s`）。

离群样本 `27,770 ms` 如实保留，且**归因结论被后续实验推翻**。最初怀疑是 SBR（`keep-majority`、`stable-after = 20s`）在等 downing，但脚本补上成员快照后，五次复测为 `984 / 1,420 / 2,281 / 2,347 / 3,168 ms`，其中 `984 ms` 那一次被删 Pod **仍处于 `unreachable`**。这直接证明：**接管不等待 downing，租约迁移与成员视图解耦**。因此该离群样本目前**未被解释**，而不是已被诊断——不应再按 SBR 引用。现在每次运行都会记录 `membership at takeover: members=N unreachable=M`，一旦复现可一行定位。

**接管被拆成三段后，当时的结论比原来更根本：`3a6d599` 的实现并不存在「热备实体」。** 那时 `CaptureDomainSharding` 是 Cluster Sharding 实体，全集群只有**一个活动实例**——实测接管后一个 capture Pod 打出 `activated captureId=primary`、另一个该行计数为 `0`。所谓「热备副本」只是「**可以**承载该分片副本」的 Pod，其上并没有等待中的 Actor。因此在**该设计下**成立以下三点（它们不适用于 `0a73d65` 之后的本地选举实现，见 §8.2.8）：

- 备用侧**没有对象**能感知源库 `GET_LOCK` 释放，任何「感知锁释放即刻接管」的表述都不成立；
- 继任实体的创建要等集群把死成员摘除，所以交接的第一段是**集群 gossip 收敛**，不属本代码库；
- 提前释放租约行也无济于事，因为租约行不是继任者的闸门。

在稳定的四成员集群（2 capture + 2 worker，每 Pod `cpu 1 / 1Gi`）上分段实测：

| 区间 | 实测 | 含义 |
| :--- | ---: | :--- |
| 删除 → 成员移除 | **~2.1 s** | 集群 leave 收敛（gossip） |
| 成员移除 → 租约回收 | **~0.25 s** | 分片重分配 + `acquireLease` 回退路径 |
| 租约回收 → 域可用 | **~2.5 s** | 状态库初始化、启动 GC、Debezium 引擎启动 |

两次针对这段的改动均**经实测否决并已回滚**：把租约释放的 shutdown 任务从最后阶段前移（`2,089 ms` vs 基线中位 `2,002 ms`，无收益）；更早的「备源自驱探测」其表面收益来自被污染的基线（见下）。仍然有效的只有：分片重分配后那 `~250 ms` 窗口内的 200 ms 快重试，以及 activator 选举后 200 ms 内首次 reconcile（原为 2 s）。

**两类测量协议缺陷（已加防护）**：其一，早期 `27.7 s` / `34.3 s` 离群样本的日志显示删除时正有滚动发布在途、`Member removed` 距上一次恰好 20 秒（SBR `stable-after`）、`ready-captures=1`——这是测量污染而非产品缺陷；脚本现要求「两个 capture 就绪 + 无不可达成员 + 距上次接管 ≥25 s」才允许测量。其二，早先以「最老 Pod」推定租约持有者，但所有权会漂移，曾出现删掉非持有者后报出 `382 ms` 的空测量；现改为按日志最近一次 `activated` 判定 owner，并拒绝在无法判定时运行。

SBR 策略与 `stable-after` 已参数化（`PEKKO_SBR_ACTIVE_STRATEGY` / `PEKKO_SBR_STABLE_AFTER`），默认值不变（`keep-majority` / `20s`）。仅在「成员数恰为 2、`keep-majority` 数学上无法判定」的部署形态下才需要换成 `keep-oldest`；本系统的捕获写互斥由 MySQL `GET_LOCK` 保证、不依赖成员视图，因此换策略不会产生双写——这也是把它留给运维决定而非改默认值的原因。

**两个口径之间约 `10x` 的差额**来自：消费者重新准入（替代副本必须先重新注册全部 consumer，worker 才读得到）+ 停机期间写入经 `L` 重放到目标表。这部分与「架构切换成本」无关，不应混入接管时间。

**四倍资源对照排除了「资源饥饿」这一解释**：把每个 Pod 的限额从 `cpu 1 / 1 GiB` 提到 `cpu 4 / 4 GiB`（同一 4 Pod 拓扑、同一目标库），`SIGKILL` 端到端追平为 **`33.0 s`**（`1 CPU` 时 `33.9 s`）、动态加表中位 **`3,405 ms`**（`1 CPU` 时 `3,604 ms`）——两者都在噪声内。因此 `542 ms` / `~320 ms` 与实测的差距**不是** CPU 或内存不足造成的，而是测量口径不同（很可能只会计到租约交接那一瞬）或拓扑确实不同。这条对照使本文能够明确说：在本仓库可复现的拓扑上，端到端接管就是 30 秒量级，不再宣称亚秒。

三点口径必须同时声明：（i）`542 ms` 的原文口径是「滚动切换 → binlog 接管」（非端到端），按该口径重测为 `3,570 ms` 中位；`~320 ms` 加表同样未复现（`3.6 s` 中位）。两者都**不再作为架构优势引用**，端到端接管统一表述为 `30 s` 量级（`SIGKILL`）；（ii）窄化 DDL（`MODIFY ... VARCHAR(4)`）**不是**毒丸——超长写入在源端即被拒绝、不会产生违反目标约束的行，必须用 `DROP COLUMN` 才能构造真实不兼容；（iii）冷表 `9,980 / 10,000 = 0 B` 仍未在实机复核：该 footprint 并发上限只有 `6` 表，注册 1 万张表无法进入可比状态，故该数字继续只由受控套件支撑。

#### 8.2.8 用户真正体验到的那一个接管口径（2026-12-09，`bench-86`）

前面所有口径都回避了一个问题：**故障后新写入的行，多久能在目标表里看到？** `542 ms` 只到 binlog 接管，`~2.4 s` 只到租约恢复，`~2.5 s` 只到域可用——三者都不等一行在故障窗口内写入的数据落地。本小节补上这第四个、也是唯一用户可直接感知的口径。

脚本 `chaos/t2e_takeover_dataflow.sh`：先在**故障前**写入一行并确认已在目标可见（否则慢标签可能是在测一条本就断掉的流），再删除**实际持有租约**的那个 Pod（按日志活动判定，不按 Pod 年龄），400 ms 后写入标记行，轮询目标直到可见。实测（单位 ms，3/3 样本、0 次未命中，原始日志见 `support/benchmark/live/chaos/results/2026-12-09-takeover-dataflow.log`）：

| 样本 | 删 Pod → 行可见 | 写入 → 行可见 |
| --- | ---: | ---: |
| 1 | 6,017 | 5,473 |
| 2 | 6,496 | 5,946 |
| 3 | 6,021 | 5,494 |
| **中位** | **6,021** | **5,494** |

其中 `5.5 s` 是继任者取租约、起域（store 初始化、启动 GC、Debezium 拉起）并读取 binlog 跨过标签位点的时间；删 Pod → 写入只有 ~`0.4 s` 是因为标记行本就故意在 kill 后 400 ms 才写入。该数字**不可**与前述三个口径混用：它们回答的是不同问题（见 §8.2.7 的三点声明）。

**同一口径在本地选举实现上的复测见 §8.2.9。** 上表测于 sharded 设计（`bench-86`）；捕获层改为 `LocalCaptureDomains` 后，同一脚本在同样 footprint 上重测为 **`5,308 ms`** 中位（原 `6,021 ms`），选举本身降至 `514 ms` 中位。关键区分不变且更清楚：**选举是亚秒级，数据路径不是**——继任者的 `startDomain` 仍要 `~2.0 s`，其中 Debezium 引擎启动占 `1,528 ~ 2,087 ms`。

#### 8.2.9 本地 domain 选举：把接管从集群 gossip 里拿出来（2026-12-09，`bench-92`）

§8.2.7 的结论是：接管的前 `~2.1s` 是集群 gossip 移除成员，属于「代码碰不到」的部分。本节把它拿掉：删除 `CaptureDomainSharding`（单活跃实例的 Cluster Sharding 实体，备副本上根本没 actor），改为**每个** capture Pod 都跑本地 domain actor + 每 200ms 探测租约行与前任会话锁的选举（`LocalCaptureDomains` / `CaptureOwnershipClassifier`）。同时把交接提前到 `PhaseBeforeClusterShutdown`（原本在 `PhaseBeforeActorSystemTerminate`，其后还要走完 cluster-leave 等阶段）。

| 口径 | 改前（`bench-85`，分片） | 改后（`bench-92`，本地选举） |
| --- | ---: | ---: |
| 删除 → 新 owner 持有租约 | 不可单独观测（被 gossip 闸住） | **`514 ms` 中位**（优雅）/ `245-466 ms`（`SIGKILL`） |
| 删除 → 继任者 domain 启动 | `4,621 ms` 中位 | **`2,523 ms` 中位** |
| 删除 → 其后写入的行在目标可见 | `6,021 ms` 中位 | **`5,308 ms` 中位** |

**为什么不是亚秒。** 继任者自己的 `startDomain` 耗时被拆为一行日志：`acquire 29-72 ms` + `store init 50-80 ms` + `startup GC 200-311 ms` + **Debezium 引擎启动 `1,528-2,087 ms`** ≈ `2.0 s`。所以**选举是亚秒级，数据路径不是**：要再压下去必须预先拉起第二个 binlog reader，这与「源端严格 1 条连接」的约束直接冲突，本设计选择不破。

> **决策记录（2026-12-09，产品方向确认）：不为端到端亚秒而预热第二个 Binlog 连接。** `~2.0 s` 的继任者启动开销**不**通过"常驻备 reader 空转"消除。理由是架构级的：备用 reader 必须在源端持有第二条 Binlog 连接才能预热，而「单源唯一 1 条物理 Binlog 连接」正是本系统对源端负载与权限模型的核心承诺（§2、§8.2.3）；为几秒的故障窗口把它变成常驻 2 条，等于用稳态成本换瞬时指标。因此本节以后不再把"亚秒端到端"列为待办：`2.5 s`（域就绪）/ `5.3 s`（用户可见）就是本架构在该方向的终点，再往下属于更换取舍而非优化实现。

**三个被测量揭出来的缺陷（均已在代码里修正）：**
1. 探针第一次查错了服务器：MySQL 的 owner 锁是在**状态库**连接上取的（`acquireStateOwnerSession`），而探针去**源库**查 `IS_USED_LOCK`，结果永远返回「空闲」—— 每个空闲 Pod 每心跳抢一次租约，`owner_epoch` 不到一分钟涨到 1393。现在锁名与目标服务器由 `SourceCaptureEngineFactory` 统一生成，与引擎共享。
2. 优雅停机用 `releaseCapture(..., "DRAINING")`，该调用会把 `lease_expires_at` 置 NULL，而接管路径当时根本不接受 `DRAINING`，于是「已宣告离场」的表没有任何接手者。`DRAINING` 现在是带有限期宽限的一等状态，无限期的旧形态也被视为已排空。
3. **`GET_LOCK` 无法判定「对方已死」**：MySQL 对静默断开的客户端（容器被杀、SNAT socket）会保留其会话与 user lock，直到 TCP keepalive 生效。实测：Pod 早就不存在，`IS_USED_LOCK` 在 **51 秒**后仍返回连接 `48531`。因此**租约 TTL 才是权威**（`2 s`，心跳 `500 ms`），锁只能作为「允许接管」的快速旁路，绝不能用它来阻塞。这一条同时废掉了旧 `owner recovered after source lock release` 作为延迟指标的地位。

#### 8.2.10 一个被故障「暴露」、但并非由故障造成的永久停摆缺陷

在四节点拓扑上复现出一个更严重的问题：故障接管后，部分表会永久停在 `PAUSED`，且**重试永不恢复**：

```
IllegalArgumentException: requirement failed: bootstrap replay target claim missing or changed
```

根因不是接管本身，而是两个只在「表不再是 `STREAMING`」时才可达的缺陷：

1. **把「申领行不存在」误读为「目标属于另一份初始化」。** `BootstrapReplaySink` 被绑定两次：`CoalescePhase.Replaying`（bootstrap 重放）**和** `CoalescePhase.Streaming`（增量尾流）。于是 `beforeTargetWrite` 在 bootstrap 早已结束之后，仍在**每一条增量批次**上重新断言 `pekko_bootstrap_targets` 行存在。该行一旦消失（运维清理、订阅释放、目标库从备份恢复），每条批次都抛断言失败，表停摆，而日志、目标数据、`initializationEvidence` 全都完好。语义上，「行不存在」只能推出「**无人**持有」，推不出「他人持有」。修复：尾流相位下在批次事务内**重新领养**该孤立目标并记一条 WARN；`bootstrap_id` 不同的行仍判为致命冲突；重放相位仍拒绝缺失申领（否则两份初始化会交错写入）。实测（`bench-86`）：在流式表下删除该行，下一批即输出 `re-adopted target=target_rows_p0`，标记行如期落库，表始终未离开 `STREAMING / HEALTHY`（22:26:50）。
2. **`resume` 与 activator 可能把「续跑」误判为「重做全量」。** activator 看 `task.phase == STREAMING`，`resume` 看 actor 内存里的 `wasStreaming`——故障后两者都是易失或有损的。该分支对已有数据的目标表是**破坏性**的：要么因 `target already belongs to another initialization` 失败，要么在带 `replacesTaskId` 时重写目标表。修复：两个决策点改看持久证据，`wakeWithRecovery(phase, initializationEvidence)` 与 `Resume(replyTo, recoverOnly)`。

两个修复分别由 `BootstrapClaimAdoptionSpec`（四种情形：存在 / 缺失+尾流 / 缺失+重放 / 外来 owner）与 `WakeDecisionSpec`（各相位 × 有无证据）钉住。这也修正了一个不准确的早期归因：并非「接管导致表停摆」，而是接管让这条隐藏路径变得可达。

复核同时暴露三个此前未记录的缺陷，均未修复，故如实列出：**（a）日志 GC 之后的重新订阅永久失败**——`pekko_capture_consumers_v1` 指向已被 GC 回收的帧时，捕获端回答 `capture proof references a missing frame` 并静默推迟订阅（`capture_readiness` 停在 `UNKNOWN`），实测 `68/82` 条消费者行处于该状态；**（b）只滚动 Worker 会让集群单例死锁**——继任者持续向已死节点地址发 `HandOverToMe`，直到 Capture 一并重启才有表被调度；**（c）`cdc_worker_active_entities` 少报**——多张表处于 `STREAMING` 时该指标只报 `0`/`1`。

#### 8.2.12 与 Flink 的三项同台对照（2026-12-09，`p9-1` / `p9-2` / `p9-3`）

> **数字入口在 §8.2.0**（多表快照、毒丸隔离、接管三行）。本节补充方法、限定与原始产物。

§8.6 原先把五项标为「无 Flink 对照」。本轮补上三项，方法与原始日志见 [`2026-12-09-p9-coverage-measurements.md`](../../../docs/zh/research/2026-12-09-p9-coverage-measurements.md)。两臂同节点、同 cgroup（每 Pod `cpu 1 / 1 GiB`）、同 MySQL 实例；Pekko 为 2 capture + 2 worker 的**部署原样**（`snapshot-steps = 2`），Flink 为 1 JM + 2 TM / 8 slots。

| 实验 | Pekko | Flink | 结论 |
| :--- | :--- | :--- | :--- |
| **4 表并行快照**（每表 `20,000` 行，共 `80,000` 行） | 中位 **`10,546 ms`**（`8,577 / 10,546 / 11,001`）＝ `7,586 rows/s` | 中位 **`16,256 ms`**（`14,721 / 16,256 / 17,019`）＝ `4,921 rows/s` | **Pekko 快 `1.54x`**。方向与单表一致（按并行度取 `1.47x` 至约 `3x`），但幅度不足以称「数倍优势」 |
| **单表毒丸 DDL**（6 表单作业，注入 `DROP COLUMN`；**Flink 侧 `n=3`**） | `5/5` 健康表零重启，坏表 `t+25 s` 转 `PAUSED` | 健康表每 `10 s` 稳定 `+7 ~ +8` 行，**`3/3` 无平台期**（5 表合计 `+311 ~ +315` 行 / `80 s`）；坏 pipeline 每次都停在 `204`；异常每次都是 `10` 条。作业形态两种：`1` 次停在 `RESTARTING`，`2` 次在 `RUNNING ↔ RESTARTING` 间来回翻转 | **Flink 数据流也未连坐**，但控制面持续抖动。原文「20 表全部连坐重启」在 `region` 失效转移下**不成立**；正确表述是「数据面零连坐、控制面抖动」 |
| **捕获 `SIGKILL` 接管** | 用户可见 `5,308 ms`，零丢失 | 中位 **`3,997 ms`**（`3,951 / 3,997 / 10,255`），零丢失 | **同一量级，Flink 略快**。文献引用的 savepoint 重启 `8 ~ 35 s` 不能用来代表自动失效转移 |

**三点必须写清的限定。**

1. **多表只测到 `N = 4`。** 这不是选择，而是这台两节点、每 Pod `cpu 1` 的 footprint 的硬上限：Pekko 的 `2 + 2` steps 只允许 4 张并行，Flink 侧要 `200` 表需 `13` 个 TM，已超出单节点 `16` 核的可比范围。`200 ~ 1,000` 表**仍然没有**同台数据。
2. **毒丸结论与原文相反，且已由三次重复确认（2026-12-10）。** 对 Flink 不利的是：单表故障**不再**连坐；对 Pekko 不利的是：它在坏表上是**确定性停在 `PAUSED`**（可观察、可运维），而 Flink 是**无限重启循环**。三次重复还揭示了作业形态的两种分支——`1/3` 停在 `RESTARTING`，`2/3` 在 `RUNNING ↔ RESTARTING` 之间来回翻转，但**健康表在三次里都没有出现任何平台期**（每 `10 s` 稳定 `+7 ~ +8` 行）。因此正确表述是「数据面零连坐、控制面持续抖动」；两者都不丢健康表数据，差别在"运维可见性"而非"隔离性"。
3. **接管这一项 Flink 更快。** 这与 §8.2.1 引用 `12 ~ 28 s` 的观感相反，原因已定位：那组数字来自算子图重调度，且未开启 `region` 失效转移；本轮开启后中位 `4.0 s`。本文据此**撤回**「Flink 接管慢」的暗示。

#### 8.2.13 两个「跑到第 N 次才现形」的活性缺陷（2026-12-10，`bench-93` / `bench-95` / `bench-96`）

重复采样（§8.2.2）暴露的不只是数字波动，还有两个只在“同一张表被反复初始化”时才可达的缺陷。它们的共同点是：**系统没有崩溃、没有报错、数据也写全了，但相位不再前进**。对使用者而言，这和“卡住”完全等价。

| 缺陷 | 触发条件 | 实机后果 | 修复 | 改前 / 改后 |
| :--- | :--- | :--- | :--- | :--- |
| **`F` 围栏帧丢失后静默停摆** | `requestFence` 只写一次控制帧；写与 capture 重启竞争，或被 GC 提前收集 | 13 个快照窗口全部完成、目标表 `128,000` 行齐全、相位停在 `SCANNING`，**零日志** | 限频重发（`2 s`）+ `FENCE_RESEND` 事件；两者幂等（`registerFence` 返回既有行，`writeControl` 以稳定 key 插入） | 停摆率 `2/3` → **`0/11`**（`bench-93` `5` 次 + `bench-96/97` 各 `3` 次，`7.5 ~ 11.7 s`） |
| **空转不可观测** | kernel 以 `50 ~ 250 ms` 退避重试 `didWork=false`，且不打日志 | 与“死锁”不可区分，排障只能靠翻 journal 表 | 每约 `10 s` 一条 WARN（`phase` / `window` / `lower==upper`） | 从“零输出”变为可定位 |
| **归属行泄漏导致表名被永久占用** | 归属行在**第一页快照落库之前**写入；集群取消路径不经过 `cancelStep` | 表 drop 并重建为空后，同名重新提交仍报 `target_owner_conflict` | 空目标上的归属行可被下一次初始化接管（更新 `bootstrap_id` 并 WARN） | 见下表 |

**必须写清的两点。**

1. **第三个缺陷的第一版修复是错的，而且已在集群上被证伪。** 初判是“取消时没释放”，于是把释放挂在 `BootstrapRunner.cancelStep`。实测 `bench-94` / `bench-95`：跑完 5 次任务后归属行仍留 `2` 条、`ownershipReleased` 事件 `0` 条。原因是**集群根本不走那条路径**：单机 `run` 由 `runUntilStopped` 驱动、内有 `if (canceled) cancelStep()`；集群由 `stepAsync` 驱动，而 `stepAsync` 没有任何分支调用 `cancelStep`。这不是“漏挂一条路径”，是“这条路径在集群里不存在”。据此把规则改成不依赖取消管道：**归属行只在其目标表非空时才有约束力**。
2. **改前/改后用的是同一个脚本、同一个表名**（`support/benchmark/live/p10f_claim_adopt.py`：首建 → 到 `STREAMING` → 取消 → 只重建空目标表 → 同名再提交）。`bench-95` 停在 `PAUSED` 并给出 `failureCode=target_owner_conflict`；`bench-96` 到达 `STREAMING`，归属行被新任务接管。两次的差异只有镜像。

| 镜像 | 取消后归属行 | 同名重新提交 | 结论 |
| :--- | :--- | :--- | :--- |
| `bench-95`（改前） | `1` 条（`3316a9c6…`） | `PAUSED` / `target_owner_conflict` | **FAIL** |
| `bench-96`（改后） | `1` 条（`612d59e1…`） | `STREAMING`，归属行为新任务 `fe0687ec…` | **PASS** |

这条规则的副作用必须一起声明：**目标表非空时仍拒绝接管**（那里归属是真的，接管必须显式走 `replacesTaskId`，该路径会先清空目标表）。因此本文没有把“表名可重用”写成无条件性质，而是写成“空目标可重用、有数据的目标需要显式替换”。完整脚本、四组改前/改后记录与未闭合项见 [`2026-12-10-p10g-parallelism-and-claim-adoption.md`](2026-12-10-p10g-parallelism-and-claim-adoption.md)。

#### 8.2.14 快照延迟的阶段分解：一半以上的「快照时间」不是快照（2026-12-10）

§8.2.2 的端到端口径（POST → `STREAMING`）把三类成本混在一起：任务受理、快照执行、相位收敛。为了把
"同一张 `128,000` 行表为什么一次 `8.0 s`、一次 `16.0 s`"拆开，本文加入 `SnapshotTimeline`：每个阶段写一条
`SNAPSHOT_MARK {bootstrapId, phase, atMillis}`，到达 `STREAMING` 时再写一条 `SNAPSHOT_TIMELINE`。**用绝对毫秒
而不是单调时钟**是必要条件：任务 API 由 capture Pod 提供、表实体在 worker Pod 上，前段与后段落在不同 JVM。

`bench-101`、6 次独立初始化、每次 `128,000` 行、每次唯一表名：

| 口径 | 中位 | 极差 |
| :--- | ---: | :--- |
| 端到端（POST → `STREAMING`） | `11.48 s` | `8.00 .. 16.00 s` |
| **bootstrap 内部**（首个 step → `STREAMING`） | **`1.75 s`** | **`1.48 .. 4.45 s`** |

| bootstrap 内部相位 | 中位 | 极差 |
| :--- | ---: | :--- |
| 订阅就绪（`B_READY`） | `90 ms` | `75 .. 219 ms` |
| 规划（`planChunks` + `MAX(id)`） | `34 ms` | `26 .. 57 ms` |
| **分片执行（`CHUNKS_DONE`）** | **`1,042 ms`** | **`954 .. 3,393 ms`** |
| 围栏 → 重放 → 激活（`STREAMING`） | `498 ms` | `410 .. 940 ms` |

三点结论，都改变了此前的表述：

1. **`6 ~ 11 s` 不在快照里。** 端到端之所以是 `8 ~ 16 s`，主要是"受理 → 首个 bootstrap step"这一段；
   快照自身只占 `1.5 ~ 4.5 s`。因此 §8.2.2 的 `2.85x`（`p1`）是**冷启动建流**比值，不是纯扫表比值，
   两套系统在这段上的成本结构不同（Flink 侧对应的是作业提交与调度），引用时必须写明。
2. **规划不是瓶颈，旧值 `34.95 ms` / `63.77 ms` 都不代表当前口径。** 实测规划 `34 ms`（含 `MAX(id)` 往返）、
   纯切片 `8 ms`。此前测量差异应归因于冷 JDBC 首次往返，而不是规划算法变慢。
3. **`CHUNKS_DONE` 的极差是波次量化，不是吞吐抖动。** `10,000` 行/片 → `13` 片，集群同时跑 `4` 片 → `4` 波，
   最后一波只有 `1` 片；日志中前 `6` 片各 `650 ~ 710 ms`，末 `3` 片 `2,668 ~ 2,675 ms`（等槽位）。
   修复：`alignedChunkStep` 把片数向下取整到整波（`13 → 12`，`4 波 → 3 波`），覆盖不变。
   单元测试 7 条钉住完整覆盖与"不退化成单片"。

调查同时暴露并修复了两个**静默**活性缺陷，它们的共同点是"没有任何日志，也没有任何错误"：

| 缺陷 | 机制 | 修复 |
| :--- | :--- | :--- |
| **派发 60 次后静默放弃** | `dispatchWhenCaptureReady` / `dispatchWakeWhenReady` 的守卫 `attempt < 60`，第 61 次落到 `case _ => ()` | 重试永不终止（`1 s` → `5 s` 退避），每 `30` 次 `WARN` 带 `phase / readiness`。**capture 与 worker 两处都有，只改一处无效** |
| **就绪判定自锁** | `QUEUED` 要求 `captureReadiness == READY`，而该值只由任务**自己的**订阅行刷新，订阅行又要任务启动后才存在 | worker 同时参考本进程实时观测的 capture 状态；capture 不再用该快照给排队设闸，代价是 worker 的 `90 s` 准入等待失败关闭为带原因的 `PAUSED` |

**修复后的第一轮 A/B（`bench-104`，6/6 完成）只证实了波次对齐，没有改善中位端到端：**

| 口径 | 修复前（`bench-101`，6 次） | 修复后（`bench-104`，6 次） |
| :--- | ---: | ---: |
| `rows_complete` 中位 | `10.87 s` | **`7.78 s`** |
| `CHUNKS_DONE` 中位 | `1,042 ms` | `1,043 ms` |
| **`CHUNKS_DONE` 最大值** | **`3,393 ms`** | **`1,850 ms`**（降 `45%`） |

这与预期一致：波次对齐只削掉多余的那一波，不动中位。**但同一轮里 `B_READY` 从 `90 ms` 升到 `6,170 ms`
中位**——原因是我把 `CAPTURE_SUBSCRIPTION_NOT_READY` 的退避写成了固定 `5 s`，一次瞬态就付满 5 秒。
已改为递增退避（`250 ms → 8 s`，总窗口约 `24 s`，4 条单元测试钉住），但**其效果未测到**：部署后环境进入
下面的阻塞缺陷。完整记录：[`2026-12-10-snapshot-latency-decomposition.md`](2026-12-10-snapshot-latency-decomposition.md)。

**第三轮（`bench-105`，递增退避，6/6）把端到端从 `10.87 s` 压到 `7.14 s`（`-34%`），但归因必须写清：**

| 口径 | `bench-101`（改前） | `bench-104`（固定 5 s 退避） | `bench-105`（递增退避） |
| :--- | ---: | ---: | ---: |
| `rows_complete` 中位 | `10.87 s` | `7.78 s` | **`7.14 s`** |
| `to_streaming` 中位 | `11.48 s` | `8.63 s` | **`7.66 s`** |
| bootstrap 内部中位 | `1.75 s` | `8.03 s` | `7.06 s` |
| `B_READY` 中位 | `90 ms` | `6,170 ms` | `5,388 ms` |
| `CHUNKS_DONE` 中位 | `1,042 ms` | `1,043 ms` | `974 ms` |

即：**变快的是"受理 → 首个 step"那一段（原来 `6 ~ 11 s`，现在几乎消失），快照本身没有变快，bootstrap 内部反而变慢。**
`B_READY` 的几秒几乎全部花在 `CAPTURE_SUBSCRIPTION_NOT_READY` 的递增重试上。本交易的本质是：
**把 `6 ~ 11 s` 的静默停摆换成 `~5 s` 的可见等待**，净收益 `-3.7 s`，且不再产生永久悬置的任务。
`CHUNKS_DONE` 的最小值 `87 ms` 是异常样本（分片极小或复用已完成分片），三轮都出现过，不应当作正常分片耗时。

**补测「动态加表」时暴露的冷启动缺陷，已定位并修复，但它是我自己引入的回归**：新表会落到
`PAUSED / checkpoint_rejected`（6 表同时提交时 `1/6` 健康，逐张注册也失败，故与并发无关）。
诊断方式是先加观测而不是猜：`checkpoint_rejected` 只在 `BootstrapJournal.update` 的九次重试全被拒时抛出，
而写入合法性是八个谓词的合取，于是新增 `BootstrapJournalWriteRejections` 给失败的谓词命名，
一次复现即得：

```text
reason=recovery_attempts_out_of_range expectedRevision=4 actualRevision=4 currentPhase=QUEUED
```

`expected == actual`，排除版本竞争。根因是**两处独立编辑的上限**：本轮把 `capture_not_ready` 的重试预算
从 `3` 提到 `8`，而 journal 的写入校验仍把 `recoveryAttempts` 硬编码上限 `3`——
于是第 `4` 次尝试之后该表的**每一次**写入都非法，相位无法推进，九次重试耗尽转 `PAUSED`。
修法是把上限收敛为唯一常量 `BootstrapPhases.MaxRecoveryAttempts`，三处（校验、诊断、预算）统一引用，
并用测试钉住「预算不得超过上限」「合法的第 8 次不得被判为拒绝」。
集群验证（同一复现条件，6 张 2,000 行表）：`1/6` → **`5/6`**，`checkpoint_rejected` 从 5 张降到 0 张，
journal 拒绝从有到 0。完整记录：[`2026-12-10-defect-cold-start-paused.md`](2026-12-10-defect-cold-start-paused.md)。

**残余的那一张也已定位并修复，而且与本轮第一个缺陷同源**：`cq_3` 的 `failureDetail` 是
`bootstrap active session budget exhausted; leave request in durable scheduler` —— 每 Pod 的 runner 额度是
`snapshotSteps + tailSteps = 4`，6 张表同时启动时第 5、6 张抢不到，而这条"应当排队等待"的消息不在任何已知片段里，
被归为 `unclassified_failure`（不可重试），于是直接 `PAUSED`。修法是把准入额度耗尽识别为
`admission_busy` 并纳入可重试，且按**时间**而非次数有界（预算 `8`、递增退避 `250 ms → 8 s`）。
顺带把 `bootstrap target columns differ from source` 归回 `schema_incompatible`（此前也落到 `unclassified`；
两个码都不可重试，故只影响运维看到的原因）。

三次同条件验证（6 张表一次性提交）：`1/6`（`checkpoint_rejected`）→ `5/6`（`unclassified_failure`）→
**`6/6` 且逐表 `mirror == 源行数`**。

**同时必须记下探针自身的一个测量错误**：首版种子用单别名交叉连接，该实例 `information_schema.columns`
只有 `1,490` 行，所以每表只灌了 `1,470` 行，脚本却仍打印 "target 12000"——一个永远达不到的目标。
这与更早"期望 128,000 却只灌 58,000"是同一类错误。现已改为双别名交叉连接并断言灌入行数，
逐表打印 `source` 与 `mirror`，让"快照是否完整"成为可读事实。

**本轮更早还暴露了另一个阻塞缺陷，本文如实记录而不掩盖**：capture 滚动重启后，所有新提交的表都被拒——
`SharedMySQLCapture.subscribe` 在 shared-log-only 分支下**只查订阅行、不建行**，而该行由 capture 侧
reconciler 异步创建。重启后 reconciler 未为新任务建行，于是每次订阅抛 `CAPTURE_SUBSCRIPTION_NOT_READY`，
重试预算耗尽后表转为 `PAUSED / checkpoint_rejected`。这与本节修掉的两个缺陷同源——**瞬态条件被放大成永久失败**，
但修复点在 capture 的 admission 路径，本轮未完成。

#### 8.2.15 动态加表同台对照：Pekko 原地注册 vs Flink 取消重提（2026-12-10）

> **数字入口在 §8.2.0**（动态加表行）。本节定义「停写时长」这个共享代价指标并解释为何只报定性。

§8.6 第 `8` 行「动态加表到首行」长期标为**缺失**，原因是两臂的等价动作不同：Flink 的 SQL 模型里
pipeline 集合在提交时固定，加一张表必须**取消整个作业再重提**；Pekko 则是 `POST /api/v1/cdc-tasks/batch`
注册一个只匹配新表的正则。既然动作不同，就不能只比「新表多快有数据」，必须先定义共同的代价指标。

本文选的指标是**已有 5 张热表停写了多久**：它们在加表期间每秒各写 1 行，采样线程每 `2 s` 读一次
5 张表镜像的**合计**行数；`healthy_stall_s` 定义为「合计行数连续不增长的最长区间」。
`0.0` 的严格含义是「任意相邻两个采样点之间合计行数都在增长」，即**没有出现一个完整的静默窗口**；
它是**采样分辨率 `2 s` 下的下界**，不能读成精确的零延迟。

| 臂 | n | `healthy_stall_s` 中位 | `add_first_row_s` 中位 | `add_synced_s` 中位 |
| :--- | :---: | ---: | ---: | ---: |
| **Pekko**（原地注册） | `3` | **`0.0 s`** | **`4.98 s`** | **`5.02 s`** |
| **Flink**（取消 + 重提） | `3` | **`14.2 s`** `[12.1 .. 14.2]` | **`16.85 s`** `[16.79 .. 16.91]` | **`18.96 s`** `[18.90 .. 19.87]` |

逐次（Pekko `bench-109`；Flink `1.20.0` + `mysql-cdc 3.6.0`，6 条 pipeline）：

| 臂 | rep | 停写 | 首行 | 全同步 |
| :--- | :---: | ---: | ---: | ---: |
| Pekko | 1 | `0.0` | `4.98` | `5.02` |
| Flink | 1 | `14.2` | `16.91` | `18.96` |
| Flink | 2 | `14.2` | `16.85` | `18.90` |
| Flink | 3 | `12.1` | `16.79` | `19.87` |

Pekko 另有三次独立观测（`bench-108`：`4.74/4.77`、`4.53/4.57`、`4.61/4.65`，停写全 `0.0`），
合计 `6` 次、`healthy_stall_s` 全为 `0.0`。比值：首行 `3.4x`、全同步 `3.8x`。

**三条限定必须同时给出。**

1. **`healthy_rows_during_add` 不具区分力，本文不引用它。** 两臂都在 `265 ~ 270` 行，
   因为该指标统计「请求到窗口结束」的总增量，**包含停写后的追赶写入**——Flink 停了 `14 s` 之后
   仍补上了差不多的行数。**唯一有区分力的是 `healthy_stall_s`。**
2. **Flink 的 `16.85 s` 不是调度性能，是加表语义的代价。** 它包含「取消 + 重新提交 6 条 pipeline」
   全过程；论文不得把它表述为 Flink 的作业调度快慢。
3. **两臂的「同步」不是同一物理量。** Pekko 的 `add_synced_s` 是相位到达 `STREAMING`（此后进入持续追平），
   Flink 的是 `20,000` 行全部落库。方向一致（Pekko 更快），但不可当作精确比值引用。

**这一项的正确结论是定性的、而非倍数的**：Pekko 的加表**不影响**已运行的表（`6/6` 次停写为 `0`），
Flink 的加表**必然打断**它们 `12 ~ 14 s`。后者是架构属性，不是实现缺陷——只要 pipeline 集合
在提交时固定，就不存在原地加表。完整方法与原始产物见
[`2026-12-10-p9-dynamic-add.md`](2026-12-10-p9-dynamic-add.md)。

#### 8.2.15b P2 的两项「已实现但未量化」：子通道加速曲线与账本写放大

`SubSpanBatchPipeline`（`K=4` 默认）与账本证据摘要化（`evidence` 为 SHA-256 定长摘要、
`ledger-retention-minutes = 60`）都已在代码里，但论文从未给出**加速曲线**——
只给过「`SubSpan` 让吞吐领先 `1.31x ~ 3.12x`」这类受控套件的单点比值。本轮补测的方式是
**同一张表、同一批 `128,000` 行、只改 `sub-span-parallelism`**，并在同一批运行里打开
`cdc.diagnostics.batch-shape` 取分段耗时。


**必须写清的口径。**

1. **`K` 只影响单表的并发通道数**，不影响快照分片、不影响跨表并行。因此这条曲线的横轴是
   「同一张表的在途写事务数」，不是系统总吞吐。
2. **端点由目标库决定，不由 Actor 决定**。§8.2.1 的利特尔法则给出 `Λ = B / RTT_commit ≈ 2,461 rows/s`
   （`B = 128`、`RTT ≈ 52 ms`、`W_inflight = 1`）；`K` 路并发的理论形式是 `Λ ≈ K·B / RTT_commit`
   直到目标库的写入能力饱和。**曲线在哪里饱和，就是目标库的能力边界，而不是代码的边界。**
3. **写放大是结构量，可以精确计数**。`pekko_sync_cdc_group_ledger` 的每行插入、
   实例级 `Innodb_rows_inserted` 的增量都能直接读出字节数与行数，不依赖采样。
   本轮同时记录 `ledger_rows_per_row` 与 `state_write_rows_per_row`，用来回答
   「一次业务行写入究竟要付几次状态库写」。
4. **账本证据摘要化省下的是字节，不是行数**。`evidence` 从约 `1.25 KiB` 的规范 JSON 变成 `64 B` 摘要，
   每行省约 `1.2 KiB`；而主键是随机摘要，行本身的页访问成本不变。所以
   「`81.1%` 状态库写削减」指的是**行数**（合并刷盘），不是字节数；两者不可混谈。

### 增量路径：`K` 真正作用的地方，以及为什么本部署测不出它的收益

`K` 的作用点在 `STREAMING` 之后的写入路径。测量方式（`p2_ktput.py`）：`60` 个事务 × `100` 行，
键区间谓词每 `20 ms` 采样到目标表全部可见，同时读实例级 `Innodb_rows_inserted + updated`
与组账本行数——后两者是**结构量**，不依赖采样。

| `K` | n | e2e 中位 | 极差 | 逐次 |
| :---: | :---: | ---: | --- | :--- |
| `1` | `3` | **`1,264 rows/s`** | `[633 .. 1,354]` | `633 / 1,354 / 1,264` |
| `4` | `3` | **`1,423 rows/s`** | `[1,262 .. 1,424]` | `1,423 / 1,424 / 1,262` |
| `8` | — | **没有产出数字** | — | `3/3` 次 `never reached STREAMING` |

**结论必须是否定式的：`K = 1 → 4` 的比值是 `1.13x`，而两侧极差重叠**
（`K=1` 的最大 `1,354` 高于 `K=4` 的最小 `1,262`），按本文的判据不能声明加速比。
`K=8` 的三次全部失败于「从未到达 `STREAMING`」，而同一轮的 `K=1` 三次全部成功，
所以它既不能用「负载」解释，也没有可引用的数字；**原因未诊断完**——诊断窗口被扫描脚本
在结束时恢复 ConfigMap 所触发的 pod 滚动销毁了，这是探针自身的缺陷（见下）。

**为什么测不出收益，最可能的解释（未验证，但与本文明已有测量一致）**：§8.2.1 的利特尔法则给出
`Λ ≈ B / RTT_commit`，`K` 提高的只是 `W_inflight`；当目标端 `RTT_commit`
（实测 `~52 ms`，其中组账本与 `COMMIT` 占主要部分）本身成为饱和点，`K` 就不再是限制项。
要真正测出 `K` 的收益，需要先把目标端从瓶颈里移出去（换 NVMe、按主键分库），
或人为注入目标端延迟放大 `RTT` 项——**这两条本轮都未做**。

**一个与吞吐无关但成立的正面结果：写放大几乎不随 `K` 变化。**

| `K` | 实例写入 / 业务行（三次） | 组账本行 / 业务行 |
| :---: | --- | :---: |
| `1` | `3.039 / 3.048 / 3.057` | `1.000` |
| `4` | `3.053 / 3.049 / 3.055` | `1.000` |

两组都落在 `3.04 ~ 3.06`。

**关于组账本行数必须撑回一句。**此处曾写「恰好每业务行 `1` 条（`6,000 / 6,000`，六次全部相同）」并当作**结构量**引用。
后来 `8` 次运行中有 `2` 次读到 `0.9167` / `0.5667`，归因探针甚至读到 `0`。原因**已定位，是探针缺陷**：

- 探针取的是 `SELECT COUNT(*)` 的**全局净增量**，而账本表只有 `group_id / evidence / committed_at` 三列，
  **无 `table_name`**；净增量 = 插入 − 删除。
- 表未分区（`information_schema.PARTITIONS` → `NULL`），没有 `DROP PARTITION` 旁路。
- **决定性证据：**`MIN(committed_at)` 距 `NOW()` **恰好 `60` 分钟**，而 `ledger-retention-minutes = 60`——
  保留机制在持续成批删除旧行（保留 tick 每 `30 s`）。一次 trim 落在 burst 窗口内，就会把净增量拉低。
- `cdc_ledger_trim_deleted_total = 0` 不能作反证：该计数器随 Pod 重启归零，而扫描脚本每臂都重启 worker。

有一次**天然对照**把这件事钉死：同一探针在同一配置下，`rep 1` 读到 `group_ledger=0`、`rep 2` 读到 `6,000`，
而两次的 `business_mirror` 都是精确 `6,000`；账本与业务 DML 在**同一连接、同一目标库事务**内提交，
不可能一次写一次不写。

> **适用范围（2026-12-10 补注）。** 上述「同事务」成立于**单连接路径**：认领、业务 DML 与 `COMMIT` 共用一条连接。
> 目标端按主键分桶的并行路径（`apply-parallelism > 1`）此前是「主连接先提交账本、各桶再各自写入」，
> 事务边界是断的，且一旦在两者之间失败，重试会因账本已提交而跳过业务行；该缺陷已于 2026-12-10 修复为
> **每桶一个事务**（认领 + 折叠 + DML + 提交），并有在旧代码上失败的回归用例。
> 需要说明的是，本轮所有实验都在出厂 `K = 4` 下运行，而 `CdcTableSessionFactory` 在 `K > 1` 时把
> `apply-parallelism` 强制为 `1`（见下节），因此**既有测量全部落在单连接路径上，不受该缺陷影响**；
> 分桶路径的并发收益至今没有有效测量。


结论：**「业务行生效但无存证」这一严重懷疑不成立；但「账本行数可作结构量」也不成立。**
因此本中不再引用账本行数作为结构量；「`K` 通道不是靠重复写换吞吐」改由实例级
`Innodb_rows_inserted + updated`（单调递增计数器）支撑。
完整记录：[`2026-12-10-defect-ledger-count-method.md`](2026-12-10-defect-ledger-count-method.md)。

### `sub-span-parallelism` 与 `apply-parallelism` 的三臂对照（2026-12-10，`n=3`）

上面那张表只扫了 `K`。它有一个被忽略的前提：`CdcTableSessionFactory` 把两个机制做成了**互斥**：

```scala
if (subSpanK > 1 || hasSecUk) baseCfg.copy(applyParallelism = 1)
```

也就是说在出厂 `K = 4` 下，**目标端按主键分桶的并发从未被真正执行过**。两者作用在利特尔法则的不同项上：
`K` 提高的是同一表 actor 内部的并行**批次**数（`W_inflight`），而 `applyParallelism` 提高的是
在途 **COMMIT** 数——后者才是 `Λ ≈ B / RTT_commit` 里被 `RTT` 卡住的那一项。

同一张表、同 `60` 事务 × `100` 行突发。**⚠ 本节的三臂对照已作废（2026-12-10 当日修正）。**

原因：扫描脚本的 ConfigMap 快照带有过期的 `metadata.resourceVersion`，导致**三个 arm 的配置写入全部
`Conflict` 失败**，而脚本把错误吞掉后继续测量——三个 arm 测的是**同一份原始配置**。因此下表不是
三臂对照，而是**同一配置的九次重复测量**：

| 臂（无效分组） | `K` | `apply` | 样本（rows/s） | 状态 |
| :--- | :---: | :---: | :--- | :--- |
| `k1a1` | `1` | `1` | `1362 / 598 / 1442` | **作废**（实际配置未变） |
| `k4a1` | `4` | `1` | `1523 / 1494 / 1300` | **作废** |
| `k1a4` | `1` | `4` | `1302 / 1322 / 1495` | **作废** |

**这九次测量仍然有一个可用的用途，但身份变了：它是发布配置（`apply-parallelism = 4`）的重复测量，
可作为基线方差的证据。**

| 口径 | 值 |
| :--- | :--- |
| 九次 e2e 极差 | `598 ~ 1523 rows/s`（**`2.55x`**） |
| 低端离群（`598`）的同时劣化 | `to_streaming = 42.99 s`、`p50 = 6,536 ms`、写放大 `3.088`（九次最高） |
| 其余八次 | `1,300 ~ 1,523`（`1.17x`） |
| 写放大 | `3.041 ~ 3.088` |

这个方差本身就是一条重要事实：**同一配置的九次重复，极差可达 `2.55x`。**
它意味着任何小于 `2.5x` 的「加速比」在 `n=3` 的规模下都不可信——包括本文其它章节的单点比值。

**关于两个旋钮是否有效，本版不下结论。**要下结论必须先满足两个前提：①臂配置真的写进去了（现在有
`live:` 回读与 `assert_arm` 断言）；②每臂 `n ≥ 3`。重跑的修正版另行列。
完整记录：[`2026-12-10-defect-arm-config-never-applied.md`](2026-12-10-defect-arm-config-never-applied.md)。

### 修正后的三臂对照（臂配置已回读确认）

上一次的失败已修：快照只存 `data`、写入走新鲜 GET、测量前 `live:` 回读断言。
本轮日志里每一臂都留下了生效证据（`live: apply-parallelism=… sub-span-parallelism=…`），
结束时恢复也被验证（只剩 `apply-parallelism = 4`，`sub-span` 行已消失）。

本轮还暴露了一个**环境事实**：`k1a1` 第 `1` 次报 `state writes -3500064`（累计计数器回退）、
`e2e 123 rows/s`、`p99 45,757 ms`。累计计数器不可能在一次 rep 内回退——**目标实例在那一分钟重启了**
（扫描结束后 `SHOW GLOBAL STATUS LIKE 'Uptime'` = `567 s`，与扫描起点对得上）。该 rep 已硬拒绝，不入中位。

| 臂 | `K` | `apply` | n | 样本（rows/s） | 臂内极差 |
| :--- | :---: | :---: | :---: | :--- | ---: |
| `k1a1` | `1` | `1` | `2` | `723 / 1151` | `1.59x` |
| `k4a1` | `4` | `1` | `3` | `567 / 1154 / 1197` | **`2.11x`** |
| `k1a4` | `1` | `4` | `3` | `1194 / 1251 / 1542` | `1.29x` |

**结论：噪声比信号大一个量级，不能声明任何加速比。**

| 量 | 值 |
| :--- | ---: |
| 臂内最大极差 | **`2.11x`**（`k4a1`：`567` vs `1197`） |
| 臂间中位差（`k1a4` / `k4a1`） | **`1.08x`** |
| 全部有效样本 | `n = 8`，`567 ~ 1,542`（`2.72x`） |

这是本文能给出的最硬的一个否定结论：**同一配置、同一脚本、同一小时内，同一臂内的两次重复
就能相差 `2.11x`；而 `k1a4` 相对 `k4a1` 的中位差只有 `1.08x`。** 在这种噪声水平下，
任何小于约 `2.5x` 的臂间差异都不可分辨。

因此：「`applyParallelism = 4` 无效」**不能**由本实验证明。能证明的只有「本部署的测量噪声
（`2.1x`）远大于该机制的可能收益」。两者是完全不同的陈述，而前者是我上一版错写的那句。

完整记录：[`2026-12-10-defect-arm-config-never-applied.md`](2026-12-10-defect-arm-config-never-applied.md)。
这排除了「并发靠重复写实现」这一实现错误：**实测的写路径每业务行只付一次账本存证。**
`3.05` 的构成是业务表 upsert `1` + 组账本 insert `1` + 共享日志投影 `1.003`。
**注：**这九次是同一配置的重复测量，因此它只能说明「写路径本身没有重复写」，
不能说明「`K` 通道不会用多写换吞吐」——后者需要真实的臂间对照。

### 探针自身的缺陷（本轮第五次同类）

`p2_ktput_sweep.sh` 在结束时恢复原始 ConfigMap，这会触发 worker 的 pod 滚动，
**把刚刚出错的那些 pod 的日志一起销毁**。`K=8` 三次失败的全部证据因此在被读取之前就消失了。
正确做法是：诊断证据必须在恢复配置**之前**归档（`kubectl logs > file`），
而不是指望 pod 在恢复后仍然存在。这一条与本文记录的其他装置缺陷同型——
**装置出错时产生的信号与「产品出错」的信号长得一样**，而这次它是把信号直接删掉了。

#### 8.2.16 `10,000` 张表的实机控制面：第一个倒下的是受理，不是数据面（2026-12-10）

§8.6 第 `9` 行长期只有受控套件证据。本轮在物理集群上真的建出 **`10,000` 张源表 + `10,000` 张目标镜像**，
并用**一次**批量注册（正则 `^cold_[0-9]{5}$`）要求把它们全部纳入复制。结果把「万级表」的成本
从「快照多快」搬到了「受理要多久」：

| 口径 | 实测 |
| :--- | :--- |
| 源端建表 `10,000` 张 | `931 s`（`~10.7 表/s`） |
| 目标端建镜像 `10,000` 张 | `287 s`（`~34.8 表/s`） |
| 批量注册受理 | **`10,000 / 10,000`，`250.9 s`**，稳定期 `28 ~ 35 表/s` |
| 列表 API 延迟 | `4 ms`（空目录）→ 中位 `8 ms`（`~4,000` 行目录，`min 3 / max 56`） |
| worker 常驻 | `762 MiB` → `1,306 MiB`（两 Pod 合计） |
| 最终相位 | `QUEUED` `9,992` + `PAUSED` `8` |

三点结论。

1. **控制面本身能承受万级目录。** 目录里 `4,000` 行任务时，公开列表 API 的中位延迟仍是 `8 ms`；
   受理完成后目录 `10,000` 行、API 仍为 `4.2 ms`。这说明「`O(active)` 而非 `O(catalog)`」这条设计主张
   **在控制面读路径上成立**。
2. **批量注册在 `20 s` HTTP 请求超时处断开，且服务端继续后台执行。** 日志为
   `Request timeout encountered for request [POST /api/v1/cdc-tasks/batch Strict(115 bytes)]`。
   `submitBatch` 在一个 Future 里同步做「发现目录 → 正则匹配 → 逐表 `store.submit`」，
   `10,000` 张表需要 `250.9 s`，客户端在第 `20` 秒（约 `5%`）就拿不到任何响应。
   **同一次操作既没有成功语义也没有失败语义，只有一个不可观测的副作用，而重试会重复提交。**
   正确的形态是异步作业句柄（立即返回 `batchId`，受理进度可查询），本轮**未实现**。
3. **`8 / 10,000`（`0.08%`）停车，原因又是「会自己好的条件被判成永久失败」。** 六张的
   `failureDetail` 是 `code=automatic_recovery_exhausted: capture_not_ready`，两张是
   `SCHEMA_NOT_READY`；八张全部落到 `unclassified_failure`（不可重试）。根因是 `classifyMessage`
   的片段匹配**大小写敏感**：应匹配的片段写作 `CAPTURE_SUBSCRIPTION_NOT_READY`（大写）与
   `schema`（小写），而实际消息是 `capture_not_ready`（小写）与 `SCHEMA_NOT_READY`（大写）。
   修法是消息归一化到小写再匹配，并把 `SCHEMA_NOT_READY` 明确归入瞬态；终态的
   `SCHEMA_EVOLUTION_REJECTED` 仍在其后判定以免被 `schema` 宽词吞掉。10 条单元测试。

**必须同时声明两件不确定的事。** （i）`10,000` 张表的**排空时间没有产出数字**：观察窗口只有 `5` 分钟，
而每 Pod 只允许 `snapshotSteps + tailSteps = 4` 个并发 bootstrap，按单表快照 `8 ~ 25 s` 估算为小时级。
（ii）`10,000` 冷表是否仍是 `0 B` 堆占用**在本部署上不可测**：`passivate-idle-entity-after = 30m`，
且并发 bootstrap 上限为 `4`，实机无法进入「万表已激活」状态；该性质只能由拥有 `ActorSystem` 的
受控套件计数（`NICHE-BENCH-1`：`9,980 / 10,000` 钝化、冷→热 `P99 = 264.61 ms`）。
完整记录与四个探针缺陷：[`2026-12-10-cold10k-control-plane.md`](2026-12-10-cold10k-control-plane.md)。

**取证过程本身需要单独立档。** 这项对照前后跑了 `7` 轮，前 `6` 轮全部失败，且**没有一轮是产品问题**：
Flink 源表 DDL 缺 `'server-time-zone'`（被报成 `Global failure triggered by OperatorCoordinator`）、
两个驱动进程并发写同一份 JSON、`pkill` 未真正终止旧驱动。三者共享同一个形状——
**装置出错时的信号与「产品出错」的信号长得一样**。三条的机理与判据见
[`2026-12-10-defect-measurement-harness.md`](2026-12-10-defect-measurement-harness.md)。
其中时区一条还纠正了旧记录：`p9_1b` 的「`OperatorCoordinator` 全局失败、原因未定位、已放弃」
真因就是缺这一个选项，当时放弃的是一条**本来能跑**的路径。

#### 8.2.17 两个「看起来已经修好」的缺陷：集群发现不对称，与诊断被自己的重试擦掉

本节记录的两个缺陷都**穿过了我自己的验证**，而那正是「实打实的产品」最容易被高估的地方。

**(a) 发现是单向的，于是 capture 会被永久孤立。**
capture 对 `TablePushProtocol` 只托管分片**代理**（`withRole("worker")`），协调者必须由 `worker` 角色托管；
而两个角色的 Cluster Bootstrap 都只指向 `pekko-cdc-worker-headless`。依赖因此是单向的：
capture 能找到 worker，worker 永远找不到 capture。**而 Cluster Bootstrap 只在未加入时跑一次。**
worker 被整体替换后，capture 就留在没有 `worker` 成员的群里——永久地。
实测：两个角色各取一次 `/cluster/members`，两个**不同的 leader**、两个**不相交**的成员集；
capture 侧 `No coordinator found` 刷了 **`3,980` 次**，`Total [9] buffered messages` 正好等于待跑表数；
而控制面同时报 `CAPTURE_READY` / `desiredState=RUNNING` / `failureCode` 为空。

这与本文已修的四条是同一种病、**相反的极性**：那四条把**瞬态升格成永久失败**，
这一条把**永久失败降级成无限瞬态**。判据仍是同一句：
*一个可以永远持续、又永远不升级的状态，等于没有状态。*

修复：一个 headless Service 同时选中两个角色，两边都指向它；并用 `ClusterDiscoverySymmetrySpec`
固定该不变量（含 `clusterIP: None`、`publishNotReadyAddresses`、`2551` 端口、以及标签必须在
**pod 模板**而不是 Deployment 对象上）。复验方式是**重做当初破坏它的动作**：只重启 worker，
现在得到 `cluster OK: 4 members, roles=capture+worker`，且新 worker 与**未被重启的** capture 在同一群里。
完整记录：[`2026-12-10-defect-cluster-split-island.md`](2026-12-10-defect-cluster-split-island.md)。
**未修：**capture 仍不会在「自己群里缺 `worker` 角色」时升级告警或自杀重启。

**(b) 一份正确的诊断存活了 `1.07` 秒，然后被自己的重试覆盖。**
`PAUSED` 的 `failureDetail` 曾被持久化为
`code=automatic_recovery_exhausted: automatic_recovery_exhausted`（`code` 与 `detail` 同一个词），
而 `failureCode` 还是 `unclassified_failure`（终态）。**系统对一个自己做出的、有明确原因的决定，
报告了「原因不明」。**

四步因果：①预算耗尽被正确记录（`detail=capture_not_ready`）；②`classifyMessage` 不认识预算码，
却认得消息里的 `capture_not_ready`，于是把「已停止的决定」当成「可自愈的条件」而允许重试；
③ 新内核实例没有记忆，把自己已变成预算码的 `failure` 写成 `lastReason`，**自指**；
④ 覆盖是最后写入胜，正确的原因从此只剩一行日志。

修复三处：分类器先看「决定」再看「条件」（预算码不可重试）；`exhaustionReason` 宁可返回
`Unclassified` 也不把预算码当原因；内核不再重启已刻意暂停的 bootstrap。
**已在集群复验：**Persistence 现为 `failureCode=automatic_recovery_exhausted` /
`failureDetail=...: capture_not_ready`，且日志中不再出现第二次 `Bootstrap starting`。
**反面样本：**我当天早些时候写的一个测试恰好把该 bug 锁成了期望行为，该断言已反转。
完整记录：[`2026-12-10-defect-recovery-cause-overwritten.md`](2026-12-10-defect-recovery-cause-overwritten.md)。

#### 8.2.18 capture 建订阅的耗时：轮转只保证「总会轮到」，不保证「多久轮到」

诊断修好之后，失败第一次变得可读，可读之后才看到真正因果：

```text
10:42:15.500  Bootstrap starting ... initialPhase=QUEUED
10:42:57.833  RECOVERY_EXHAUSTED attempts=8 budget=8 reason=capture_not_ready
10:43:24.782  （订阅行才变成 CAPTURE_READY）
```

Worker 的额度（`8` 次退避 ≈ `42.3 s`）与 capture 的实际耗时（约 `69 s`）**各自都是对的**，只是互相不知情。
根因是一个已经很小心地修过两次的查询，第三次以相反方向出错：`LIMIT 256` 解决了成本无界，
固定 `OFFSET` 轮转解决了 HEAD 阻塞，但轮转只给出**公平性**保证（每行在 `64` tick 内被访问一次），
没给出**及时性**保证；而 `ORDER BY updated_at ASC` 把刚提交的行（时间戳最新）排到了最后。

**第一个修法是错的，已撤回：**把需要动作的行用 `CASE` 排到最前，与 `OFFSET` 直接冲突——
`OFFSET` 跳过的正是排序后的前 N 行。部署后无改善，已回退并加反向断言。
真正的成本在 tick 内部：一个 tick 返回约 `199` 行，每行被 `store.subscription()` 读了**两次**，
而 `publishSubscription` **每调用一次就开一条新控制连接**——其中绠大多数是已落定的终态行，
`UPDATE` 的 `WHERE` 本就要求至少一列不同，所以那些连接与写全是空转。而控制池是 `maxPoolSize = 3`。

最终修复（当前镜像）把两件事一起做掉：**keyset 游标分页**（`task_id > after` + 回绕）替掉 `OFFSET`，
以及**整页一次批量读状态**（`subscriptionStatuses(page.map(_.requestId))`）替掉逐行 PK 读。

| 口径 | 修复前 | 修复后 |
| :--- | ---: | ---: |
| tick 耗时（空闲） | `6,976 ms` | `427 ms` |
| 丢弃的 tick | `51` | `1` |
| `to_streaming`（同镜像独立 `3` 次） | `20 ~ 36 s` | **`6.05 / 10.07 / 12.09 s`** |
| 三臂扫描成功 rep | `6 / 9` | **`9 / 9`** |

这是方法学上最值得记的一条：**一个正确的机制在一个错误的维度上被当成了充分条件。**
轮转解决的是「会不会轮到」，我误以为它也解决了「多久轮到」；在 `LIMIT` 存在时这是两个独立问题。
完整记录：[`2026-12-10-defect-reconcile-ordering-starvation.md`](2026-12-10-defect-reconcile-ordering-starvation.md)。
**未修：**突发负载下 tick 仍可到 `14 s`（`publishSubscription` 仍每次开连接）；
终态行是否应被扫描是未解设计问题。

### 8.3 核心子系统机制的独立贡献拆解（Verified Component Attribution）

为剥离复合工程效果、单独检验本文各项核心原语的定量收益，表 3 汇总了基线版本（`@ f571524`）各关键子机制相对于朴素实现路径的实测消融对照：

| 核心机制（论文对应章节） | 退化对照路径（Disable / Baseline） | 开启本文机制后的实测表现 | 定量改进幅度与系统学意义 |
| :--- | :--- | :--- | :--- |
| **Artery 单链表因果直推（§5.2）** | 纯共享日志表 $L$ 轮询拉取（`50 ms` 周期） | 突发流下 **`94.59%`** 批次零 SQL 内存直达 | 消除 **`94.59%`** 状态库读查询，唤醒延迟 `< 0.1 ms` |
| **尾部感知 $J/L$ 合并刷盘（§7.1）** | 逐批同步写 `event_journal` 与 `consumers_v1` | 突发流下跳过 **`81.1%`** 中间态进度落盘 | 状态库进度写 IOPS 降低 **`5.29x`**，且由组账本保 `0` 重算副作用 |
| **`256` 步祖先锚点折叠（§7.2）** | 重启沿 `parent` 全链逆向核验（$O(\|H\|)$） | 核验步数硬上界 $\le 256$（$O(1)$ 短路） | 长历史冷启动耗时从 **`60.5 s` 降至 `1.75 s`（提速 `34.6x`）** |
| **控制帧救援 + `DROP PARTITION`（§7.2）** | 按水位执行大批量 `DELETE FROM pekko_capture_log` | 先归档控制帧至 `pinned` 表，再物理摘除旧分区 | 消除 `2x` Undo/Redo 写放大与页空洞，实现 **$O(1)$ 毫秒级磁盘回收** |
| **虚拟 Actor 空闲钝化（§4.2）** | 全量订阅表算子元数据与缓冲常驻 JVM 堆 | `9,980 / 10,000` 静默表彻底销毁实体实例 | 冷表常驻堆内存降至严格 **`0 B`**，增量到达重激活 **`< 2 ms`**（受控套件口径；实机并发上限仅 `6` 表，见 §8.2.7） |

### 8.4 受控单变量五组消融矩阵、共享日志 $L$ 多域扩展与快照恒定堆内存实测

为进一步隔离容器网络抖动、精确量化第一阶段内核优化（`SubSpanBatchPipeline` $K=4, W=4$、PostgreSQL `UNNEST` 列数组批写、事务外预压缩与 $O(1)$ 切片规划）各自的独立贡献，我们在受控基准套件 [`CdcPaperAblationAndCeilingSpec.scala`](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/CdcPaperAblationAndCeilingSpec.scala)（Java 17 C2 JIT 三轮预热；机型 **Apple M3 / 8 核 / 24 GiB**，桌面 `load ≈ 6`；目标端采用 PostgreSQL 兼容内存库并注入真实网络/刷盘延迟模型：批量语句 `1.5 + 0.07 * rows` ms vs. 逐行语句 `0.35 * rows` ms，状态库单次 I/O `1 ms`，日志轮询 RTT `2 ms`；工作负载为 `4,096` 行、`32` 批、`B = 128`）中完成了严格的单变量每次仅翻转一项机制的控制实验（表 4）：

| 消融配置变体（每次相对于 Full System 仅剥离单一机制） | 单表吞吐（`rows/s`） | 批次提交延迟 `P50 / P95 / P99` | 状态库 $J+L$ 写次数 | 可复现性 | 核心归因结论 |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **Full System（Artery + `K_c=8` + `SubSpan K=4, W=4` + Batch/`UNNEST`）** | **`19,745 rows/s`** | **`5.76 / 12.08 / 16.36 ms`** | **`10`** | 吞吐=采样 / 写次数=**结构** | $K \times W$ 跨批主键子通道重叠消除单飞网络空泡 |
| **`- SubSpan`（退化为 $K=1, W=1$ 单飞串行通道）** | `6,326 rows/s`（`-68.0%`） | `16.58 / 26.35 / 96.08 ms` | `10` | 吞吐=采样 | `SubSpan K=4` 使吞吐领先 **`1.31x ~ 3.12x`**（随机器负载）并压低尾延迟 |
| **`- Artery Direct Push`（退化为共享日志 $L$ 轮询拉取）** | `21,153 rows/s` | `5.51 / 7.37 / 7.95 ms` | `10`（另增 `32` 次读 $L$） | 吞吐=采样 / 读次数=**结构** | 积压态虽能喂饱流水线，但增加每批轮询唤醒延迟与状态库读负载；**该变体吞吐高于 Full System**，见下文目标函数说明 |
| **`- Coalesced Journal J`（退化为 `K_c=1` 逐批刷盘）** | `22,474 rows/s` | `5.26 / 6.36 / 11.18 ms` | **`64`（`6.40x` 写放大）** | 写次数=**结构**（每次复跑均为 `64`） | 合并水位在不牺牲重放幂等性的前提下削减 **`84.4%`** 状态库写 IOPS |
| **`- Statement Batching`（退化为逐行未批化 `executeUpdate`）** | **`2,139 rows/s`（`-89.2%`）** | `59.61 / 65.75 / 66.65 ms` | `10` | 吞吐=采样（复跑 `2,132`，差 `0.3%`） | 批量重写/`UNNEST` + 子通道合计较朴素逐行路径提速 **`3.64x ~ 9.23x`**（随机器负载） |

> [!WARNING]
> **表 4 由 3 次独立重复生成（每次一个完整 JVM），报中位与极差，不报单次值。** 机型为 **Apple M3 / 8 核 / 24 GiB**，测量时桌面负载 `load average ≈ 6`（即**并非空闲机**）；逐次条件与原始日志见 [`support/benchmark/paper/2026-12-09/`](../../../support/benchmark/paper/2026-12-09)。
>
> | 量 | 3 次中位 [min .. max] | 表 4 原值 | 判定 |
> | :--- | ---: | ---: | :--- |
> | `Full System` 吞吐 | **`20,671 [18,799 .. 22,273] rows/s`** | `19,745` | 原值落在区间内 ✅ |
> | `SubSpan` 加速比 | **`2.84 [2.67 .. 3.27]x`** | `3.12x` | 原值落在区间内 ✅ |
> | 批写相对逐行 | **`9.42 [8.88 .. 10.21]x`** | `9.23x` | 原值落在区间内 ✅ |
> | 状态库写次数 `Full / -Coalesce` | **`10 / 64`**，3 次全同 | `10 / 64` | 结构量，逐次复现 ✅ |
> | 快照堆增量 | **`119 [118 .. 119] MiB`** | `+118.0` | 结构量，逐次复现 ✅ |
> | `planChunks` 耗时 | **`63.77 [39.20 .. 77.64] ms`** | `34.95 ms` | **原值低于本区间**，见下 |
>
> **本文据此撤回上一版的一条更正。** 上一版曾报告复跑得到 `7,751 rows/s` / `SubSpan 1.31x` / 批写 `3.64x`，并据此说「`3.12x` 不可复现」。3 次重复表明那一组是**与并发构建抢 CPU 的单次离群值**，不是系统行为：同一台机器、同样 `load ≈ 6` 的桌面负载下，`Full System` 稳定在 `18.8k ~ 22.3k rows/s`。表 4 的原值（`19,745` / `3.12x` / `9.23x`）三项**全部落在 3 次区间内**，无需修改。
>
> **仍须标注的是分位数的尾**：`Full System` P99 为 `7.70 [6.88 .. 18.33] ms`，极差 `2.7x` —— 尾延迟是本套件里最不稳的量，单次引用 P99 没有意义。
>
> **`planChunks` 曾长期不相符（`39.20 / 63.77 / 77.64 ms` vs 原值 `34.95 ms`），2026-12-10 已定位。** 集群阶段分解（§8.2.14）显示规划本身是 `8 ms`、含 `MAX(id)` 往返也只有 `34 ms`（`26 .. 57 ms`，`n = 6`）。差异来源是**冷 JDBC 首次往返**混进了旧测量，而不是规划算法变慢。本文据此把这个未结项关闭，并把规划口径写成「`O(1)` 切片、与总行数无关，集群实测 `34 ms`（含一次 `MAX(id)`）」。
>
> **非单调结果在 3 次重复下缩到可忽略**：`- Artery` 中位 `20,587 [13,296 .. 21,633]`、`- Coalesce` 中位 `21,652 [21,524 .. 23,218]`，`Full System` 为 `20,671`。上一版据单次数据称 `Full System` 落后 `1.78x / 2.00x`，**该说法不成立**：与 `- Artery` 实质持平（`1.004x`），仅比 `- Coalesce` 低 `4.8%`。取舍仍在（尾延迟与写削减 vs 峰值吞吐），但幅度是几个百分点，不是一个数量级。

与此同时，针对 §7.3 提出的共享日志 $L$ 多捕获域并发扩展模型（单批 `64` 个原子事务组、`~420 B` `Z1` 压缩帧 + 事务外 SHA-256/Zlib 预计算 + `recentFrameDigests` 缓存免重读 `coverSequence`），表 5 给出了并发捕获域数 $M \in \{1, 2, 4, 8, 16\}$ 下的实测聚合吞吐曲线：

| 并发捕获域规模（`M` 个独立 `captureId`） | 聚合日志追加吞吐（`groups/s`） | 折算压缩帧有效载荷带宽 | `append + cover` `P99` 延迟 | 相对单域加速比 |
| :--- | :---: | :---: | :---: | :---: |
| **`M = 1` Domain** | `6,279 groups/s` | `2.52 MiB/s` | `15.18 ms` | `1.00x` |
| **`M = 2` Domains** | `20,913 groups/s` | `8.38 MiB/s` | `16.28 ms` | `3.33x` |
| **`M = 4` Domains** | `44,750 groups/s` | `17.92 MiB/s` | `11.96 ms` | `7.13x` |
| **`M = 8` Domains** | `35,988 groups/s` | `14.41 MiB/s` | `29.00 ms` | `5.73x` |
| **`M = 16` Domains** | **`66,114 groups/s`** | **`26.48 MiB/s`** | `29.53 ms` | **`10.53x`** |

最后，在 `100,000` 行宽表无锁并行快照基准（`10` 切片，`parallelism = 4`，`pageRows = 1,000`）中，基于 `LIMIT 1 OFFSET` 与均匀整数主键 $O(1)$ 算术划分的流式分页直写路径表现出**可复现的** $O(P \cdot \text{pageRows})$ 有界内存包络：三次独立运行的堆增量分别为 `+118.0 / +118.0 / +119.0 MiB`（`218.1 -> 336.1`、`226.2 -> 344.2`、`221.9 -> 340.9`），与总行数无关，只随切片数与页大小变化。**这一项是结构量。**同一次运行中的速度指标则是采样量：`planChunks` 耗时 `34.95 ~ 90.74 ms`，四路并行扫描吞吐 `684,999 ~ 1,013,666 rows/s`，二者受 CPU 争抢支配，不构成跨环境承诺。

### 8.5 数据沿革与可复现性分级（Reproducibility Ledger）

把「哪些结论换一台机器仍然成立」写成一张表，比任何单个数字都更容易被审稿人复核。本表汇总 §8.2–§8.4 的全部量化结论，并标注其类型（**对照数字以 §8.2.0 为准**，本表回答的是「这些数字属于哪一类证据」）：

| 指标 | 论文值 | 独立复测值 | 类型 | 判据 |
| :--- | ---: | ---: | :--- | :--- |
| 状态库 $J+L$ 写次数（`Full` vs `- Coalesce`） | `10 / 64` | `10 / 64` | **结构** | 由合并水位 $K_c$ 与批数决定，与机器无关 |
| 合并削减比例 | `84.4%` | `84.4%` | **结构** | 同上 |
| 快照堆包络增量 | `+118.0 MiB` | `119 [118 .. 119] MiB`（3 次） | **结构** | 只随切片数与页大小变化，与总行数无关 |
| 冷表钝化后堆占用 | `0 B`（受控） | 未在实机复核（并发上限 6 表） | **受控套件** | 需 `>10,000` 表规模才能实机验证 |
| 共享日志 $L$ 扩展比 `max / M=1` | `10.53x` | `11.93 [11.85 .. 12.98]x` | **结构（比值）** | 单次会话内极稳（极差 `10%`），跨会话在 `9.6 ~ 13.0` 之间漂移 |
| 快照 vs Flink（`parallelism=1`） | `2.62x`（`bench-76/77`） | **`2.85x`**（最新：`8.706` vs `24.788 s`，Pekko `n=6` / Flink `n=3`） | **实机，多轮** | 2026-12-10 `p10g`+`p10b`；交叉极差 `2.11x ~ 3.31x`。前两轮 `3.17x` / `2.62x` 仅作轮次记录 |
| 快照 vs Flink（`parallelism=4`） | `1.16x` | **`1.47x`（中位，区间 `1.06x ~ 1.94x`）** | **已复测，修正** | 2026-12-10 `p10g` + `p10b`：Flink `p4` `12.835 s` vs Pekko `8.706 s`；两侧极差重叠，因此只能写「中位仍有优势、下界接近持平」 |
| 4 表并行快照 vs Flink | `1.54x` | 3 次重复中位（`10,546` vs `16,256 ms`） | **实机 3 次** | §8.2.12；仅 `N = 4`，不可外推到 `200` 表 |
| 毒丸 DDL：健康表是否连坐 | Flink 也**不**连坐 | 1 次 90 s 观测（`211 → 276` 行无平台期） | **实机单次** | §8.2.12；结论推翻了 §8.2.1 的旧观测 |
| 接管：强杀承载任务的进程 | Flink `3,997 ms` 中位 | 3 次（`3,951 / 3,997 / 10,255`） | **实机 3 次** | §8.2.12；第 3 个样本偏慢且未解释 |
| 持续压力延迟 P50 | `1,787 ms` | Pekko `2,162 [2,145 .. 7,336]` / Flink `2,672 [1,545 .. 5,368] ms` | **实机 3 次但不可归因** | 生成端速率在 `2,514 ~ 5,244 rows/s` 间漂移（`2.09x`），延迟随之同步移动；只能表述为「同量级」 |
| 常驻内存峰值 | `1,572` vs `920 MiB` | `1,670 [1,655 .. 1,687]` vs `1,024 [955 .. 1,137] MiB` | **实机 3 次** | 结论未变：Pekko 高 `1.63x`，对本文不利 |
| 单表吞吐（受控 `Full System`） | `19,745 rows/s` | `20,671 [18,799 .. 22,273] rows/s` | **采样（3 次）** | Apple M3 / 8 核，`load ≈ 6`；原值落在区间内 |
| `SubSpan` 加速比 | `3.12x` | `2.84 [2.67 .. 3.27]x` | **采样（3 次）** | 原值落在区间内；上一版报的 `1.31x` 已撤回（并发构建导致的离群） |
| 批写相对逐行 | `9.23x` | `9.42 [8.88 .. 10.21]x` | **采样（3 次）** | 原值落在区间内；逐行路径本身极稳定（`2,139` vs `2,132`） |
| `planChunks` 规划耗时 | `34.95 ms` | `34 [26 .. 57] ms`（集群 `n = 6`） | **采样** | **已解释**：旧偏差来自冷 JDBC 首次往返；纯切片 `8 ms`，与总行数无关（§8.2.14） |
| 并行扫描吞吐 | `1,013,666 rows/s` | `965,616 [946,872 .. 1,014,293] rows/s` | **采样（3 次）** | 原值落在区间内 |

> [!IMPORTANT]
> 本表的存在本身就是一条方法学主张：**区分「结构量」与「采样量」比追求更高的绝对值更重要。** 本文的全部定性结论（写放大削减、堆包络有界、$L$ 可水平扩展、单表故障零连坐）只依赖「结构」与「结构（比值）」两类；依赖「采样」的结论一律附区间或标注单次观测。

### 8.6 与 Flink CDC 的对照覆盖矩阵（Coverage Register）

本文对 Flink CDC 的定量结论覆盖**八**行（三行由 §8.2.12 在 2026-12-09 补齐，动态加表由 §8.2.15 在 2026-12-10 补齐）。本矩阵回答的是「哪一条主张有同台对照、强度如何」，**具体数值一律回 §8.2.0**。其余两行属于「本实现具备、但未与 Flink 同台验证」或「只有架构证据」，把它们分开写，是为了避免读者把架构差异读成实测优势。

| # | 主张 | Pekko 侧证据 | Flink 侧是否有同台对照 | 结论强度 | 关闭该缺口所需 |
| :---: | :--- | :--- | :--- | :--- | :--- |
| 1 | 全量快照吞吐 | §8.2.2：`128,000` 行，`parallelism = 1 / 2 / 4` | **有**（同节点、同 cgroup、同 MySQL 实例） | **中**（最新轮：`p1` `2.85x`，`p4` 中位 `1.47x`、下界 `1.06x`） | 已每档重复 3 次，剩余缺口是 Pekko 侧极差（`57%`） |
| 2 | 增量突发吞吐与延迟 | §8.2.2：`4,995` 行 / 37 事务 | **有** | **中** | 同上 |
| 3 | 持续压力吞吐与延迟 | §8.2.2：`19,980` 行 / 148 事务 | **有** | **中**（同量级：P50 `2,162` vs `2,672 ms`，吞吐 `2,560` vs `2,452 rows/s`；差异小于重复测量自身漂移） | 同上 |
| 4 | 常驻内存 | §8.2.2：4 Pod vs `1 JM + 2 TM`，各 `1 GiB` | **有** | **中**（且结论对本文不利：`1,670` vs `1,024 MiB`，`1.63x`） | 补齐大规格 Flink（含 Paimon）的同 cgroup 组 |
| 5 | 多表扩展（**`4` 表已测**；`200 ~ 1,000` 表未测） | **§8.2.12**：4 表 × 2 万行 = 8 万行，中位 **`10,546 ms`** | **有（N=4）**：同作业 4 条 pipeline，中位 `16,256 ms` | **中（仅 N=4）** | 4 表：Pekko 快 **`1.54x`**。`200` 表仍需 `13` 个 TM，已超单节点 `16` 核可比范围，两侧都要独立节点池 |
| 6 | 单表毒丸 DDL 隔离 | §8.2.7：`5/5` 健康表零重启、坏表 `t+25 s` 转 `PAUSED` | **有（§8.2.12）**：6 表单作业注入等价 `DROP COLUMN`，健康表 `90 s` 内 `211 → 276` 行无平台期 | **中，且结论与原文相反** | 数据流**不连坐**，但整个作业在 `RUNNING ↔ RESTARTING` 之间反复翻转，坏 pipeline 无限重试（`9` 次异常）。「20 表全部连坐重启」在 `failover-strategy: region` 下不成立 |
| 7 | 捕获 `SIGKILL` 接管 | §8.2.8：`5,308 ms` 用户可见、零丢失 | **有（§8.2.12）**：强杀承载该 pipeline 的 TM，中位 **`3,997 ms`**，零丢失 | **中（Flink 略快）** | Flink `region` 失效转移比文献引用的 savepoint 重启（`8 ~ 35 s`）快一个量级；「Flink 接管慢」不能再用 savepoint 区间论证 |
| 8 | 动态加表到首行 | §8.2.7：中位 `3,604 ms`；**§8.2.15**：首行中位 `4.98 s`，且**已运行 5 张表停写 `0.0 s`**（`n=3`，另有 `n=3` 一致） | **有（§8.2.15）**：取消 + 重提 6 条 pipeline，首行中位 `16.85 s`，同一动作下**已运行 5 张表停写 `14.2 s`** `[12.1 .. 14.2]`（`n=3`） | **中（定性成立）** | 结论是「Pekko 加表不打断已有的表，Flink 必然打断 `12 ~ 14 s`」，属架构属性；倍数（`3.4x`）含 Flink 作业重启成本，不得当作调度性能对比 |
| 9 | `10,000` 冷表 `0 B` 堆占用 | 受控 JVM 套件（`9,980 / 10,000` 钝化、冷→热 `P99 = 264.61 ms`）；**§8.2.16 实机控制面**：`10,000` 张源表 + `10,000` 张镜像真的建出来了，一次批量注册 `10,000/10,000` 受理、`250.9 s`，目录 `4,000` 行时列表 API 中位 `8 ms`、`10,000` 行时 `4.2 ms` | **无**（Flink 侧未做万表注册） | **受控套件 + 实机控制面（堆占用仍只有受控证据）** | 堆占用必须在拥有 `ActorSystem` 的受控套件里计数：本部署 `passivate-idle-entity-after = 30m` 且每 Pod 只允许 `4` 个并发 bootstrap，实机不可达「万表已激活」；实机能测的是控制面规模，已测。**批量注册在 `20 s` HTTP 超时处断开**（§8.2.16），需异步作业句柄 |
| 11 | 单表多流水线并发（`sub-span-parallelism` 与 `apply-parallelism`） | **§8.2.15b**：修正后三臂（臂配置已 `live:` 回读确认）`n=2/3/3`，样本 `723/1151`、`567/1154/1197`、`1194/1251/1542`；**臂内极差 `2.11x` > 臂间中位差 `1.08x`**；另 `1` 次因目标实例重启被硬拒绝 | **无**（未做 Flink 侧对照） | **阴性（量化）**：噪声比信号大一个量级，「无效」与「测不出」必须分开说 | 要测出收益需先把噪声降下来（本部署共用 `1 GiB` 目标实例，扫描期间曾重启）；两个旋钮由代码强制互斥 |
| 10 | 单源 Binlog 连接数 = `1` | 架构事实，可静态核验（`acquireStateOwnerSession` 的 `GET_LOCK`） | 每作业 `1` 条，但多作业规避隔离即倍增 | **架构差异** | 非性能对比，无需测量 |

**读法约定。** 第 `1 ~ 4` 行是本文唯一可引用的定量对比，且第 `1` 行必须与「单次采样」一同引用（§8.5）。第 `5 ~ 9` 行只能表述为「本实现在该性质上有实现与受控证据」，**不得**表述为「优于 Flink」——目前没有任何一端做过同台测量。第 `10` 行是设计取舍，不是性能结论。

**第 `5 ~ 7` 行已补齐（§8.2.12），但要按各自的限定读。** 多表只到 `N = 4`（footprint 硬上限），`200 ~ 1,000` 表仍无数据；毒丸结论是「Flink 数据流也不连坐，但作业状态持续抖动」，与原文的「20 表连坐」相反；接管是 Flink 略快。第 `8` 行已由 §8.2.15 补齐（2026-12-10）：两臂各 `3` 次，Pekko 加表期间 5 张热表停写 `0.0 s`，Flink 的等价动作（取消 + 重提 6 条 pipeline）停写 `14.2 s` `[12.1 .. 14.2]`。第 `9` 行（`10,000` 冷表）拆成了两半：**堆占用**仍只有受控套件证据（本部署 `passivate-idle-entity-after = 30m`、每 Pod 只允许 `snapshotSteps + tailSteps = 4` 个并发 bootstrap，万表「已激活」状态实机不可达）；**控制面规模**已由 §8.2.16 在实机测出（`10,000` 张表真的建出来了，一次批量注册 `10,000/10,000`、`250.9 s`，目录 `10,000` 行时列表 API `4.2 ms`）。同一轮还暴露了批量注册在 `20 s` HTTP 超时处断开这一产品缺陷。

<!-- K8S-LONG-SOAK-NOTE: 待外部 K8s 2-3h 混沌长稳压测归档导出后，可进一步在 §8.2 增补容器实机长稳 W3C P99.9 曲线 -->

---

## 9. 显式边界与非目标声明（Limitations & Non-Goals）

严格的工程论文必须明确声明系统**不承诺**的性质：
1. **不提供跨表事务瞬时原子可见性（Cross-Table Atomic Visibility）**：同一源端事务修改多张表时，各表由独立分片的 `TableActor` 异步落库，目标端保证**单表主键级因果顺序与最终一致**，不提供跨表快照隔离读视图。
2. **快照追平期的过渡态可见性**：在默认高吞吐路径（`fast-snapshot = true`）下，目标表在 `SCANNING` 与 `REPLAYING` 阶段处于右覆盖收敛途中，直至相位进入 `STREAMING` 方才严格等于源端切点状态。
3. **不内置跨流有状态关系代数（Join / Window）**：多流连接与复杂事件处理应交由下游 Apache Flink 等流式计算引擎承担。
4. **实机单表吞吐受账本表总字节数与缓存容量支配**：受控消融（§8.4）在注入延迟模型下为 `7,751 ~ 19,745 rows/s`（同一套件的两次采样，同一台机器先空闲后有并发负载）；2026-12-09 实机同口径为 `1,250 ~ 3,429 rows/s`。三轮段级实验与四个隔离 JDBC 探针把因果链拉到最后一步：（i）业务行 upsert 只要 `1 ms`/百行级；（ii）「`1.1 ms/行`」不是固有成本，而是**大账本下的现象**——同一张表清空后，同形态 277 行随机键插入只要 `0.04 ms/行`；（iii）唯一能制造 `17x` 差异的变量是**主键分布**（顺序键 `12 ms` vs 随机 SHA-256 `205 ms`）：账本主键是随机摘要，表总字节数超过实例可读缓存后，每行就是一次随机页读；（iv）表之所以无限长，是因为 `ledger-retention-minutes = 60` 已配但被 `BEFORE DELETE` 触发器拒绝，而应用侧用 `NonFatal => ()` 把失败吞了（实测 `730,405` 行 100% 超期）。§8.2.6 已落地三项修复并有端到端证据：大账本 `1,363` → 压小后中位 `2,789`、最好 `3,429`。本文同时声明：小账本下仍有本轮**未解释**的 `2x` 量级波动（`1,643 ~ 3,429`），故不把任何单一数字当作上限。
5. **接管与加表耗时强依赖拓扑，不作为架构常数**：动态加表已完成同台对照（§8.2.15，两臂各 `3` 次）：Pekko 首行中位 `4.98 s` 且**已运行 5 张表停写 `0.0 s`**（`6/6` 次观测，采样分辨率 `2 s` 下无静默窗口），Flink 的等价动作（取消 + 重提 6 条 pipeline）首行中位 `16.85 s`、同一动作下已运行表**停写 `14.2 s`** `[12.1 .. 14.2]`。该差异是架构属性（pipeline 集合在提交时固定），**首行 `3.4x` 的倍数不可引用**——它包含 Flink 整作业重启的成本。`542 ms` 的原文口径是「滚动切换 → binlog 接管」，按该口径在本仓库可复现的拓扑上重测为 **`1.86 s` 中位**（修复前 `3.57 s`，n=5）；端到端（`SIGKILL` → 目标追平）为 **`33.9 s`**、零丢失。动态加表到首行中位 **`3.6 s`**（原称 `~320 ms`）。在 sharded 设计下主导项被定位为交接期 `RetryAcquire` 的 2 秒退避，而非资源或架构；该退避已随 `LocalCaptureDomains`（`200 ms` 探针）下线，重测为：租约 `514 ms`、域可用 `2,523 ms`、用户可见 `5,308 ms`（§8.2.8），但继任者 Debezium 引擎启动仍占 `1.5 ~ 2.1 s`，因此**数据路径不是亚秒级**，除非在源端开第二条 Binlog 连接——本设计不做此交换。两者仍快于 Flink 的 Savepoint 重启（`8 ~ 35 s`，为文献/现场区间而非同台对撞），但本文**不再**把「亚秒级接管 / 亚秒级加表」当作可移植结论引用。
6. **本轮修掉六个真实缺陷，其中四个是同一种病（瞬时条件被升级为永久失败）；另有四件本轮明确未修，一并列出。**
   同一种病是「**会自愈的瞬时条件被升级成永久失败**」，四个实例分别为：
   （a）准入额度耗尽（`BootstrapAdmission.reserveRun` 与四个 `FencedJdbc` 池，五种措辞只分类了一种）；
   （b）恢复预算耗尽后升级信息自指（`automatic_recovery_exhausted: automatic_recovery_exhausted`，
       丢失了「在等什么」）；（c）失败分类**大小写敏感**（应为 `capture_not_ready` 却写作
       `CAPTURE_SUBSCRIPTION_NOT_READY`，于是 `10,000` 张表里 `8` 张被永久停车）；
   （d）reconcile tick 同时缺 `LIMIT` 与稳定排序，`10,412` 行积压使一次 tick 跑 `128 s`，
       期间所有心跳 tick 被丢弃，新表一张都起不来。四个均已修复并有测试与集群证据。

   **未修的四件**：（A）`10,000` 张表的批量注册在 Pekko HTTP `20 s` 请求超时处断开，
   客户端拿不到任何响应而服务端继续后台提交，**既无成功语义也无失败语义**，重试会重复提交；
   正确形态是异步作业句柄（立即返回 `batchId`、`accepted/total` 可查）。
   （B）公开 API 在状态库不可用时会挂住而不失败：实测 `ready=2` 与 `api=000` 同时成立两分钟，
   即**就绪探针看不见 API 不可用**，K8s 不摘流量；三条独立原因（读路径无期限、API 与 reconcile
   共用 `maxPoolSize=3` 的小池、`/ready` 只查集群成员不查真实路由）。
   （C）`subscribe` 只查订阅行不建行，而创建它的 `ensureSubscription` 全仓无调用点。
   （D）运行时镜像不含 `jcmd`/`jstack`（只有 `jfr`、`jrunscript`），控制面卡住时**拿不到线程栈**，
   这也是（B）只能记为假设而非诊断的原因。

7. **已发现但未修复的三个运维缺陷**：本轮混沌实验暴露了三处产品缺陷，如实列出以界定可用边界——（a）**日志 GC 之后的重新订阅永久失败**：`pekko_capture_consumers_v1` 指向已被回收的帧时，捕获端回答 `capture proof references a missing frame` 并静默推迟订阅（`capture_readiness` 停在 `UNKNOWN`，Worker 永不唤醒该任务），实测 `68/82` 条消费者行处于该状态，当前需用定向 `DELETE` 疏通；（b）**只滚动 Worker 会死锁集群单例**：继任者持续向已死节点地址发 `HandOverToMe`，直到 Capture 一并重启才有表被调度；（c）**`cdc_worker_active_entities` 少报**：多表 `STREAMING` 时该指标只报 `0`/`1`。三者均不影响 §8 的因果域正确性证明，但会影响大规模运维体验。
7. **与 Flink CDC 的对照覆盖八项，两项仍缺，一项为阴性**：**所有数值集中在 §8.2.0 一张表**，§8.6 逐行给出主张、两侧证据与结论强度。仍缺的两项是 `10,000` 冷表堆占用与 `200 ~ 1,000` 表规模——前者需拥有 `ActorSystem` 的受控套件计数（实机 `passivate-idle-entity-after = 30m`，进入不了「万表已激活」），后者要 `200` 表需 `13` 个 TM、已超单节点 `16` 核可比范围。另一项（单表子通道并发）是**阴性结果**：臂内极差 `2.11x` 大于臂间中位差 `1.08x`，噪声压过信号，不声明加速比。已补齐的项各有其限定：多表只到 `N = 4`（Pekko `1.54x`）；毒丸 DDL 的数据流隔离在 Flink 上也成立，差别是 Flink 作业会持续重启；接管中位 Flink `3,997 ms` 略快于 Pekko `5,308 ms`；动态加表的结论是定性的（Pekko 不打断已有表，Flink `14.2 s`），不得报倍数。**本文据此撤回「Flink 接管慢」与「Flink 单表故障必连坐」两处暗示。**

---

## 10. 下一代演进路线与开放研究方向（Future Work & Next-Generation Roadmap）

围绕现有分片虚拟 Actor 内核与四状态域恢复格（详见配套演进蓝图 [2026-12-06-pekko-cdc-roadmap.md](2026-12-06-pekko-cdc-roadmap.md)），Pekko CDC 规划了由近及远的双阶段共八项演进方向（`P1–P8`）：

### 10.1 第一阶段：生产弹性治理、自演进拓扑与单表子通道流水线（`P1–P3`，已在 `pekko-reference` 全部落地验证）
1. **P1 — 三级无锁纳米令牌桶与 CRDT QoS 热广播（已落地：`CdcTokenBucket` / `CdcQosStateCache` / `/api/v1/cdc-qos`）**：借鉴 DataX 通道流控并与 Pekko Distributed Data `LWWMap` [12] 结合，构建 `task -> capture -> global` 三级无锁 `AtomicLong` 令牌预约器；快照侧通过虚拟线程友好的 `parkNanos` 限速（配合扣除限流等待的单页活性超时），流处理侧通过 `org.apache.pekko.pattern.after` 实施零线程阻塞的异步背压，毫秒级全集群热生效。
2. **P2 — 库级正则路由与异构 `CREATE TABLE` 零停机入流（已落地：`CdcAutoRouteEvaluator` / `CdcTargetTableProvisioner` / `/api/v1/cdc-auto-routes`）**：将捕获端识别到的建表 DDL 异步旁路投递至评估池（严守捕获回调锁零阻塞），自动叠加 `CdcColumnProjection` 投影规则并在 MySQL / PostgreSQL 目标端幂等创建异构表后无缝拉起多规则扇出流式订阅。
3. **P3 — 单表 $K$ 路一致性哈希子通道流水线（已落地：`SubSpanBatchPipeline` + `ContiguousFrontierTracker`）**：借鉴 TiCDC `TableSpan`、`table_progress.go` 双向链表水位与 `slots.go` 双槽局部对齐思想 [25]，在单 `TableActor` 边界内落地：通过将目标认领锁降级为相容共享锁 `FOR SHARE`、移除组账本前向一致性读的冗余间隙锁并配合多值批重写（MySQL `rewriteBatchedStatements` / PostgreSQL `UNNEST`），使普通单键组按 $\text{MurmurHash3}(pk) \bmod K$（默认 $K = 4, W = 4$）跨多批次重叠异步落库；遭遇跨键主键迁移（`pk.d + pk.c`）时仅按升序对齐涉及的 $\min(a,b)$ 与 $\max(a,b)$ 两条子通道（其余 $K-2$ 条通道零停顿并行），遭遇 `schemaId` 在线演进时排空全部子通道越过栅栏，并通过流周期级故障熔断位（Stream-Epoch Poison Flag）与 `registrationGate` 严格保证异常恢复下的因果全序。

### 10.2 第二阶段：增量群代数、无偏物理切片、在线密码学对账与开放湖仓（`P4–P8`，已在 `pekko-reference` 全部落地验证）
4. **P4 — 基于 DBSP $\mathbb{Z}$-Set 环代数的相位感知批内归约折叠（已落地：`CdcZSetBatchFolder`）**：引入 Budiu 与 McSherry 等人在 **DBSP**（`PVLDB 2023 Best Paper`）[21] 中建立的带权整数集合（$\mathbb{Z}[A]$）阿贝尔群代数，在送入 JDBC / Parquet 前对同主键变更链实施群加法望远镜求和（Telescoping Sum），并将折叠后的 `Delete` 排在 `Upsert` 之前使单事务最多仅发 2 条批量语句。结合定理 1 的偏斜读视图边界，折叠器严格执行**相位感知归零规则**：在稳态增量期（`STREAMING`），同批内闭合的 `Create(k, v1) -> ... -> Delete(k, vn)` 精确抵消为群零元 $0_{\mathbb{Z}}$（仅写幂等账本而对业务表执行零次 DML）；而在快照追赶期（`REPLAYING`），以 `Delete` 结尾的变更链强制保留单次幂等 `Delete(k)` 以清除异时切片 $R_j \in (t_{\text{Create}}, t_{\text{Delete}})$ 可能写入的快照残影。
5. **P5 — 物理块 `ctid` 扫描与多唯一键因果槽冲突检测（已落地：`PostgresCtidSplitStrategy` & `CausalitySlotDetector`）**：针对千万行大表切片规划与二级唯一约束支持，一方面将覆盖索引步进升级为 `LIMIT 1 OFFSET` 零行传输与 PostgreSQL **PeerDB** 风格 `ctid` 物理页块切分 [24]；另一方面借鉴 **TiCDC** `pkg/causality` [25]，由 `BootstrapTarget` 自动发现二级唯一索引并将事件涉及的主键与全部非空二级唯一键前后镜像共同映射至 1,024 槽升序哈希冲突图，按需插入局部等待边，安全解除早期对二级唯一约束表的限制。
6. **P6 — 内联 `Heartbeat Datamarker` 与零写入新鲜度水位证明（已落地：`WormholeHeartbeatDatamarker`）**：扩展 Meta **Wormhole** [15] 的心跳信标思想，由活跃捕获域每 `5s` 向 `pekko_capture_control` 注入不可变源端时间戳控制帧并导出 Prometheus `cdc_replication_freshness_lag_ms{capture_id}`，使系统在业务表零写入且冷表钝化（零唤醒）的静默期仍能实时输出毫秒级物理复制新鲜度 SLA。
7. **P7 — 双围栏流式同态哈希校验（`LiveXorHashVerifier` 与 `CdcXorHash128`）**。已知源端快照、完整变更区间和目标端快照的夹具覆盖了 128 位异或摘要的差分运算。生产接口 `POST /api/v1/cdc-tasks/{id}/verify` 在有限时的源表写屏障内等待目标消费到已覆盖围栏，并建立两端读视图。释放屏障后比较行数与摘要。无法取得同水位证据时返回 `evidence_incomplete`。
8. **P8 — 开放湖仓 `IcebergParquetApplyEngine` 扩展插件（已落地：独立模块 `pekko-cdc-sink-iceberg`）**：依托 `SinkApplyEngine` SPI 构建零 Hadoop 依赖的独立模块，参考 **OLake** [26] 与 Apache Iceberg v2 规范，结合 `P4` $\mathbb{Z}$-Set 折叠直接写出标准 `PAR1` Parquet Data Files 与 Equality-Delete Files，并将 `group_ledger` 摘要原子锚定于 Iceberg Snapshot Summary 元数据中，打通 OLTP 实时同步与云原生湖仓入湖底座。

### 10.3 未来开放研究方向（Open Research Frontiers）
在此 `P1–P8` 完备工程基座之上，未来的开放探索聚焦于三个方向。前两个是理论前沿，第三个是本文遗留的**测量**缺口：

1. **跨分片轻量级因果快照读视图（Lightweight Cross-Table Causal Cut）**——研究如何利用源端事务元数据与 Wormhole 控制信标在下游构建可选的低开销多表一致性读切点，而不重新引入阻塞式全局 Checkpoint Barrier；
2. **基于 Actor 分片的增量物化视图下推（Actor-Sharded DBSP IVM）**——探索在无状态分片边缘将单表 $\mathbb{Z}$-Set 折叠推广至外键星型维表宽化（Star-Schema Enrichment）；
3. **补齐剩余两项对照（§8.6 第 `9` 行与 `200` 表规模）**——`10,000` 冷表堆占用、`200 ~ 1,000` 表并行。此前六项已于 2026-12-09 / 12-10 完成：多表 `N=4` `1.54x`、毒丸结论与原文相反、接管 Flink 略快（§8.2.12）、动态加表（§8.2.15，两臂各 `3` 次）。剩余两项所需的不是"多跑一次"，而是换实验设计：`10,000` 冷表的**堆占用**必须由拥有 `ActorSystem` 的受控套件计数（`9,980/10,000` 钝化、冷→热 `P99 = 264.61 ms`），实机上每 Pod 只允许 `4` 个并发 bootstrap，万表规模的可比「已激活」状态不可达——实机能测的是**控制面规模**（目录索引、一次正则展开为 `10,000` 个任务的受理耗时、`10,000` 行目录下的 API 延迟），这已在 §8.2.15 中分开表述；`200` 表需 `13` 个 TM 的独立节点池，当前两节点 footprint 无法容纳。

---

## 参考文献（References）

1. **[DBLog '20]** Andreas Andreakis and Ioannis Papapanagiotou. *"DBLog: A Watermark Based Change-Data-Capture Framework."* In **IEEE International Conference on Big Data (Big Data)**, pp. 3523–3532, 2020. Preprint: `arXiv:2010.12597` (`https://arxiv.org/abs/2010.12597`).
2. **[Carbone PVLDB '17]** Paris Carbone, Stephan Ewen, Gyula Fóra, Seif Haridi, Stefan Richter, and Kostas Tzoumas. *"State Management in Apache Flink: Consistent Stateful Distributed Stream Processing."* **Proceedings of the VLDB Endowment (PVLDB)**, Vol. 10, No. 12, pp. 1718–1729, 2017 (`https://www.vldb.org/pvldb/vol10/p1718-carbone.pdf`).
3. **[ABS '15]** Paris Carbone, Gyula Fóra, Stephan Ewen, Seif Haridi, and Kostas Tzoumas. *"Lightweight Asynchronous Snapshots for Distributed Dataflows."* `arXiv:1506.08603`, 2015.
4. **[Flink CDC]** Apache Software Foundation. *"Apache Flink CDC: Distributed Data Integration Framework with Incremental Snapshot Reading (FLIP-27 + Watermark Backfill)."* Release 3.6 / 3.7 (`https://github.com/apache/flink-cdc`).
5. **[Orleans '14]** Philip A. Bernstein, Sergey Bykov, Alan Geller, Gabriel Kliot, and Jorgen Thelin. *"Orleans: Distributed Virtual Actors for Programmability and Scalability."* Microsoft Research Technical Report **MSR-TR-2014-41**, 2014.
6. **[Chandy-Lamport '85]** K. Mani Chandy and Leslie Lamport. *"Distributed Snapshots: Determining Global States of Distributed Systems."* **ACM Transactions on Computer Systems (TOCS)**, Vol. 3, No. 1, pp. 63–75, 1985.
7. **[Flink '15]** Paris Carbone, Asterios Katsifodimos, Stephan Ewen, Volker Markl, Seif Haridi, and Kostas Tzoumas. *"Apache Flink: Stream and Batch Processing in a Single Engine."* **IEEE Data Engineering Bulletin**, Vol. 38, No. 4, pp. 28–38, 2015.
8. **[ARIES '92]** C. Mohan, Don Haderle, Bruce Lindsay, Hamid Pirahesh, and Peter Schwarz. *"ARIES: A Transaction Recovery Method Supporting Fine-Granularity Locking and Partial Rollbacks Using Write-Ahead Logging."* **ACM Transactions on Database Systems (TODS)**, Vol. 17, No. 1, pp. 94–162, 1992 (cf. MySQL 8.0 InnoDB Lock-Free Redo `Link_buf` prefix advancement).
9. **[Hewitt '73]** Carl Hewitt, Peter Bishop, and Richard Steiger. *"A Universal Modular ACTOR Formalism for Artificial Intelligence."* In **IJCAI**, pp. 235–245, 1973.
10. **[Armstrong '03]** Joe Armstrong. *"Making Reliable Distributed Systems in the Presence of Software Errors."* Ph.D. Thesis, **Royal Institute of Technology (KTH)**, Stockholm, Sweden, 2003 (Supervision Trees & Error Kernel Hierarchy).
11. **[Agha '86]** Gul Agha. *"Actors: A Model of Concurrent Computation in Distributed Systems."* **MIT Press**, Cambridge, MA, 1986.
12. **[Shapiro CRDT '11]** Marc Shapiro, Nuno Preguiça, Carlos Baquero, and Marek Zawirski. *"Conflict-Free Replicated Data Types."* In **Symposium on Self-Stabilizing Systems (SSS)**, LNCS Vol. 6976, pp. 386–400, Springer, 2011 (Theoretical foundation of Pekko Distributed Data `LWWMap` & `PNCounter`).
13. **[Debezium]** Red Hat / Debezium Community. *"Debezium Log-Based Change Data Capture Platform (v3.6)."* `https://debezium.io/`.
14. **[Pekko]** Apache Software Foundation. *"Apache Pekko: Actor, Cluster Sharding, Distributed Data, Persistence, and Streams Runtime (v1.1.3)."* `https://pekko.apache.org/`.
15. **[Wormhole '15]** Yogeshwer Sharma, Philippe Ajoux, Petchean Ang, ..., Robbert van Renesse, et al. *"Wormhole: Reliable Pub-Sub to Support Geo-replicated Internet Services."* In **USENIX Symposium on Networked Systems Design and Implementation (NSDI)**, pp. 189–202, 2015.
16. **[Databus '12]** Shirshanka Das, Chavdar Botev, Kapil Surlaker, et al. *"All aboard the Databus!: LinkedIn's scalable consistent change data capture platform."* In **ACM Symposium on Cloud Computing (SoCC)**, Article 18, 2012.
17. **[Chi '18]** Luo Mai, Kai Zeng, Rahul Potharaju, ..., Shivaram Venkataraman, Paolo Costa, et al. *"Chi: A Scalable and Programmable Control Plane for Distributed Stream Processing Systems."* **Proceedings of the VLDB Endowment (PVLDB)**, Vol. 11, No. 10, pp. 1303–1316, 2018.
18. **[Clonos '21]** Pedro F. Silvestre, Marios Fragkoulis, Diomidis Spinellis, and Asterios Katsifodimos. *"Clonos: Consistent Causal Recovery for Highly-Available Streaming Dataflows."* In **ACM SIGMOD International Conference on Management of Data**, pp. 1645–1657, 2021.
19. **[CALM '20]** Joseph M. Hellerstein and Peter Alvaro. *"Keeping CALM: When Distributed Consistency is Easy."* **Communications of the ACM (CACM)**, Vol. 63, No. 9, pp. 72–81, 2020.
20. **[Naiad '13]** Derek G. Murray, Frank McSherry, Rebecca Isaacs, Michael Isard, Paul Barham, and Martín Abadi. *"Naiad: A Timely Dataflow System."* In **ACM Symposium on Operating Systems Principles (SOSP)**, pp. 439–455, 2013.
21. **[DBSP '23]** Mihai Budiu, Tej Chajed, Frank McSherry, Leonid Ryzhyk, and Val Tannen. *"DBSP: Automatic Incremental View Maintenance for Rich Query Languages."* **Proceedings of the VLDB Endowment (PVLDB)**, Vol. 16, No. 7, pp. 1601–1614, 2023 (**VLDB 2023 Best Paper Award**).
22. **[Sequin]** Sequin Stream Inc. *"Sequin: Elixir/OTP & Broadway Consistent-Hashed PostgreSQL Change Data Capture Engine."* `https://github.com/sequinstream/sequin`.
23. **[SeaTunnel Zeta]** Apache Software Foundation. *"Apache SeaTunnel & Zeta Distributed Data Integration Engine."* `https://github.com/apache/seatunnel`.
24. **[PeerDB]** PeerDB Inc. / ClickHouse. *"PeerDB: Fast PostgreSQL Replication with Physical ctid Partitioning and Columnar Staging."* `https://github.com/PeerDB-io/peerdb`.
25. **[TiCDC]** PingCAP. *"TiCDC New Architecture: Actor-Based Maintainer, EventService, and TableSpan Dispatchers."* `https://github.com/pingcap/ticdc`.
26. **[OLake]** Datazip Inc. *"OLake: High-Throughput Chunked CDC to Apache Iceberg & Parquet."* `https://github.com/datazip-inc/olake`.
27. **[Little '61]** John D. C. Little. *"A Proof for the Queuing Formula: $L = \lambda W$."* **Operations Research**, Vol. 9, No. 3, pp. 383–387, 1961.
