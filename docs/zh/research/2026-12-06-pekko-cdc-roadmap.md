---
title: "Pekko CDC 下一代演进全景路线图（P1–P8 双阶段蓝图）"
subtitle: "Next-Generation Architectural Roadmap: From Production Elasticity to Algebraic & Lakehouse Frontier"
author: Xuxiaotuan (xuyinyin)
created: 2026-12-06 21:56
updated: 2026-12-07 01:31
label: roadmap
tags: [CDC, Apache-Pekko, Roadmap, QoS, Auto-Route, TableSpan, DBSP, Z-Set, Wormhole, PeerDB, Iceberg]
baseline: "Xuxiaotuan/pekko-reference @ f571524"
---

# Pekko CDC 下一代演进全景路线图（P1–P8）

> **系列档案导航（Pekko CDC 研究与演进全集）**：
> - **核心学术论文**：[2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md](2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md)
> - **全景演进路线图（P1–P8，本文）**：双阶段八大演进方向总纲
> - **工业主流四强横评**：[2026-12-06-pekko-cdc-industrial-engines-comparison.md](2026-12-06-pekko-cdc-industrial-engines-comparison.md)
> - **顶会论文与全网新锐深挖**：[2026-12-06-pekko-cdc-academic-and-frontier-survey.md](2026-12-06-pekko-cdc-academic-and-frontier-survey.md)
> - **第一阶段（P1–P3）落地设计详规**：[2026-12-06-pekko-cdc-phase1-implementation-spec.md](2026-12-06-pekko-cdc-phase1-implementation-spec.md)
> - **冲击顶会四大软肋歼灭方案**：[2026-12-06-pekko-cdc-sigmod-rebuttal-and-tuning-plan.md](2026-12-06-pekko-cdc-sigmod-rebuttal-and-tuning-plan.md)
>
> **架构红线**：（1）零跨表全局 Barrier，严守 $T \prec J \prec L \prec D$ 无 XA 局部偏序格；（2）捕获回调热路径零阻塞；（3）Pekko Stream 线程零 `Thread.sleep`；（4）`common / capture / worker` 零交叉包且单文件严格 `< 700` 行。

---

## 全景演进矩阵总览

```mermaid
flowchart LR
    subgraph Phase0["基线已就绪 (f571524)"]
        B0["SharedLog L + Sharded TableActor<br/>MySQL & PG 双向引擎 · 列投影 API · W3C Trace"]
    end

    subgraph Phase1["第一阶段：生产弹性、自演进与单表并发 (P1–P3, 已全部落地验证)"]
        P1["P1: 三级无锁纳米令牌桶 QoS<br/>(task / capture / global + CRDT 热广播)"]
        P2["P2: 库级正则路由 & CREATE TABLE 自动入流<br/>(autoCreateTarget=true · MySQL/PG 双方言)"]
        P3["P3: 单表 SubSpanBatchPipeline<br/>(默认 K=4 一致性哈希流水线 + 局部栅栏排空)"]
    end

    subgraph Phase2["第二阶段：代数折叠、无偏物理切片、密码学对账与湖仓底座 (P4–P8, 已全部落地验证)"]
        P4["P4: DBSP Z-Set 批内事务代数折叠<br/>(同键合并 & INSERT..DELETE 零元抵消)"]
        P5["P5: PG ctid 物理块 & 分位数无偏切片<br/>(攻克随机 UUIDv4 / 联合字符串主键倾斜)"]
        P6["P6: Wormhole Heartbeat Datamarker<br/>(零业务写入下的毫秒级复制新鲜度 SLA 证明)"]
        P7["P7: 在线双围栏 XOR-Hash 增量对账器<br/>(零停机、零锁表密码学逐列一致性验证)"]
        P8["P8: IcebergParquetApplyEngine 湖仓插件<br/>(Parquet + Equality-Delete 直写实时湖仓)"]
    end

    Phase0 ==> Phase1 ==> Phase2
```

| 编号 | 演进特性 | 灵感来源（论文 / GitHub） | 核心改动模块 | 阶段与状态 |
| :---: | :--- | :--- | :--- | :---: |
| **P1** | **三级动态字节/行数无锁令牌桶（QoS）** | `alibaba/DataX` + Shapiro CRDT (`SSS '11`) | `common/telemetry`, `common/cluster/ddata`, `worker` | **Phase 1（已落地并通过单测）** |
| **P2** | **库级正则路由与 `CREATE TABLE` 零停机自动入流** | `apache/flink-cdc` YAML Pipeline | `common/control`, `common/schema`, `capture/runtime` | **Phase 1（已落地并通过单测）** |
| **P3** | **单表 $K$ 路一致性哈希子通道流水线（`SubSpanBatchPipeline`）** | `pingcap/ticdc` TableSpan + `CALM` (`CACM '20`) | `worker/stream/SubSpanBatchPipeline.scala` | **Phase 1（已落地并通过单测）** |
| **P4** | **基于 $\mathbb{Z}$-Set 群代数的相位感知批内归约折叠器** | Feldera `DBSP` (`PVLDB '23 Best Paper`) | `common/algebra/CdcZSetBatchFolder.scala`, `worker`, `iceberg` | **Phase 2（已落地并通过单测）** |
| **P5** | **PG `ctid` 物理块 + `LIMIT 1 OFFSET` 零内存切片 + 二级唯一键冲突槽图** | `PeerDB` + `Flink ChunkSplitter` + `TiCDC pkg/causality` | `worker/bootstrap/postgres`, `worker/causality` | **Phase 2（已落地并通过单测）** |
| **P6** | **内联 `Heartbeat Datamarker` 与静默表新鲜度 SLA 水位** | Meta `Wormhole` (`NSDI '15`) | `common/telemetry/WormholeHeartbeatDatamarker.scala`, `capture` | **Phase 2（已落地并通过单测）** |
| **P7** | **双围栏在线增量校验（`Live XOR-Hash Verifier`）** | Meta `Wormhole` + 阿贝尔群同态摘要 | `common/verify/LiveXorHashVerifier.scala`, `capture/api` | **Phase 2（API 已使用有限时的源表写屏障建立同水位读视图，差分补偿仍为实验路径）** |
| **P8** | **Apache Iceberg / Parquet 开放湖仓直写插件** | `datazip-inc/olake` + `apache/iceberg` | 独立可选模块 `iceberg` (`pekko-cdc-sink-iceberg`) | **Phase 2（已落地并通过单测）** |

---

## 第一阶段（Phase 1）：生产弹性治理、自演进拓扑与单表并发突破（P1 – P3）

> `P1–P8` 双阶段全部特性现已在 `pekko-reference`（四模块 218 个 Scala 源文件、66 套测试集、`203/203` 用例零警告通过）完成编码落地与对抗验证。

### P1：动态三级无锁令牌桶与 CRDT 秒级热广播
- **锁定默认策略**：支持 `"task:<taskId>"` $\to$ `"capture:<captureId>"` $\to$ `"global"` 三级串联限流；`0` 表示不限速。
- **核心机制**：
  - 单 `AtomicLong` 维护 `nextFreeTicketNanos`（零后台补充线程、一次 CAS 计算纳秒级预约等待时间）；
  - 快照扫描线程采用 `LockSupport.parkNanos`（虚拟线程友好）；`TableCdcGraph` 增量流采用 `org.apache.pekko.pattern.after` 纯异步定时器反压上游；
  - 控制面 `PUT /api/v1/cdc-qos/{scope}` 双写状态表 `pekko_cdc_qos_policies_v1` 与 Pekko Distributed Data `LWWMap`，毫秒级全集群热生效。

### P2：库级正则路由与 `CREATE TABLE` 零停机自动建表入流
- **锁定默认策略**：`autoCreateTarget = true`，支持 `"onboardExisting": true` 存量表一键纳管。
- **核心机制**：
  - 状态表 `pekko_cdc_auto_routes_v1` 维护 `(captureId, tablePattern, targetPrefix, targetSuffix, columnProjection, autoCreateTarget)`；
  - MySQL 源由 `SharedCaptureCallbackRouter` 识别 `CREATE` DDL 后异步投递至 `CdcAutoRouteEvaluator`（严禁在捕获回调锁内执行远端 DDL）；PostgreSQL 源由 `CaptureSubscriptionReconciler` 周期目录发现触发；
  - `CdcTargetTableProvisioner` 自动结合 `CdcColumnProjection` 生成并幂等执行 MySQL / PostgreSQL 目标端 `CREATE TABLE IF NOT EXISTS`，随即自动提交任务切入流式复制。

### P3：单表 $K$ 路一致性哈希子通道流水线（`SubSpanBatchPipeline`）
- **锁定默认策略**：`subSpanParallelism = 4`（可配 `1..16`），最大跨批重叠窗口 `W = 4`。
- **核心机制**：
  - **同键保序**：单键操作组按 `MurmurHash3(canonicalPk) & (K - 1)` 路由至专属 FIFO 子通道异步提交，统一加速 MySQL 与 PostgreSQL `UNNEST` Sink；
  - **CALM 有序点局部排空（Fence Drain）**：遇双成员主键迁移（`pk.d + pk.c`）或 `schemaFingerprint` 演进时，自动等待在途 $K$ 条子通道排空后以单事务原子执行栅栏批次，随后恢复并行；
  - **连续前缀水位提交**：内部维护类 `Link_buf` 连续完成追踪器，仅当批次 $b$ 及之前全部批次落库后，才单调推进 `BootstrapJournal`（$J$）与共享日志消费水位（$L$）。

---

## 第二阶段（Phase 2）：面向学术与工业双巅峰的五大高阶方向（P4 – P8）

### P4：基于 DBSP $\mathbb{Z}$-Set 环代数的**相位感知**批内事务折叠器（Phase-Aware Algebraic Batch Coalescing）
- **理论支撑**：精读 Mihai Budiu, Frank McSherry et al., *"DBSP"* (**PVLDB 2023 Best Paper**, `arXiv:2203.16684` `relational.tex` §3.1) 原始定义 $\mathbb{Z}[A] : A \to \mathbb{Z}$。
- **解决痛点**：热点行（如秒杀库存、高频计数器、临时状态行）在单个微批窗口内经历数十次连续 `UPDATE`，甚至在同一批内 `INSERT` 后紧接着 `DELETE`，传统逐组重放仍会产生大量冗余数据库写 I/O。
- **关键数学边界（精读 `relational.tex` 对照定理 1 抓出的致命陷阱！）**：
  - 对同 `schemaId` 且无跨键迁移依赖的同主键变更序列实施群加法望远镜化简：
    1. $\text{Create}(k, v_1) \circ \text{Update}(k, v_1 \to v_2) \Longrightarrow \text{Create}(k, v_2)$；
    2. $\text{Update}(k, v_1 \to v_2) \circ \text{Update}(k, v_2 \to v_3) \Longrightarrow \text{Update}(k, v_1 \to v_3)$；
    3. **相位感知归零规则（Phase-Aware Zero-Cancellation）**：当同批内出现 $\text{Create}(k, v_1) \circ \dots \circ \text{Delete}(k, v_n)$（净 $\mathbb{Z}$ 权重为 $0_{\mathbb{Z}}$）：
       - **仅在 `STREAMING` 相位（越过围栏 $F$ 后，初始表状态严格满足 $T(k) = \perp$）** 可直接抵消为零元 $\emptyset$（仅批量写 `group_ledger` 收据，对业务表执行 **0 次 DML**）；
       - **在 `REPLAYING` 相位（$(B, F]$ 快照追平期）严禁省略 `DELETE`！** 因为异时快照切片读视图 $R_j$ 若恰好落在 $(t_{\text{Create}}, t_{\text{Delete}})$ 之间，切片已将中间态 $(k, v_1)$ 写入 $T_{\text{snap}}$；此时必须折叠为 **1 次幂等 `Delete(k)`** 才能清除快照残影、严格守住定理 1 收敛性！

### P5：零内存开销切片规划与多唯一键因果槽冲突检测器（Zero-Heap Split & Multi-Unique-Key Causality）
- **源码审计基础与理论支撑**：
  - 经精读 [BootstrapSnapshot.scala:132](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala#L132)，现有 `nextUpper` 已采用覆盖索引步进查询（天然不受随机 `UUIDv4` 范围倾斜影响），但在规划切片时拉取了整块 `LIMIT chunkRows` 到 JVM 内存；同时 [BootstrapTarget.scala:100](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala#L100) 为防并发桶乱序撞唯一键，在 `v1` 中禁止了目标表含二级唯一约束（`UNIQUE KEY`）。
  - 对标 **`PeerDB` 物理页切分**、**`Flink CDC` `MySqlChunkSplitter` 分布因子** 与 **`PingCAP TiCDC` `pkg/causality/slot.go` 冲突检测 DAG**，分三层演进：
    1. **切片边界规划 `10,000x` 减负（提前至 Phase 1 Step 1 落地）**：将 `nextUpper` 升级为 `LIMIT 1 OFFSET (chunkRows - 1)`，并对分布因子 $\frac{\max - \min + 1}{\text{approxRows}} \in [0.5, 2.0]$ 的密集整数主键直接走 $O(1)$ 纯算术划分；
    2. **PostgreSQL 物理块模式（`PostgresCtidSplitStrategy`）**：利用 `pg_class.relpages` 按物理页区间 `ctid >= '(p_start,1)' AND ctid < '(p_end,1)'` 顺序扫描超宽复合主键表；
    3. **解锁二级唯一索引表（`CausalitySlotDetector`）**：当表含二级唯一索引 `uk_1, ..., uk_m` 时，借鉴 TiCDC `pkg/causality` 将每条事件涉及的 `PK + 所有 UK 前后镜像值` 同时哈希进固定槽数组 `slots[FNV1a(key) % S]`，构建轻量级有向无环等待边（无唯一键冲突的事件并行直通、仅在共享唯一键发生移位重用如 `DELETE(id=1, email='a') -> INSERT(id=2, email='a')` 时按因果边保序），彻底解除 `v1` 对二级唯一约束表的限制！

### P6：内联 `Heartbeat Datamarker` 与零写入新鲜度 SLA 水位证明（Freshness Watermark）
- **理论支撑**：Yogeshwer Sharma, Robbert van Renesse et al., *"Wormhole: Reliable Pub-Sub to Support Geo-replicated Internet Services"* (**USENIX NSDI 2015**).
- **解决痛点**：传统 CDC 用“最后一条已提交业务行的时间戳”计算延迟；一旦某张低频表凌晨数小时无写入，监控无法区分**「源表静默无变更」**与**「捕获/投递链路静默卡死」**。
- **架构设计**：
  - `CaptureDomainActor` 利用现成 `Behaviors.withTimers` 每 `5s` 向源端 `pekko_capture_control` 写入幂等心跳信标 `HEARTBEAT(sourceEpochMs)`；
  - 信标随物理 Binlog / WAL 顺序进入捕获流，化为轻量水位帧经 Artery 广播至本域当前活跃 `TableActor`（已钝化冷表无需唤醒，直接在 Capture 侧按 `globalObservedFloor` 推导）；
  - Prometheus 导出全新核心指标 `cdc_replication_freshness_lag_ms{capture_id}`：**即使业务表 0 行写入，也能实时给出精确到毫秒的端到端物理复制新鲜度证明**。

### P7：同水位校验与双围栏增量对账设计

当前 `POST /api/v1/cdc-tasks/{id}/verify` 在源表写屏障内等待已覆盖的 `V_END` 围栏和目标持久化进度，并建立两端读视图。屏障的时间预算为 5 秒，全表摘要比较在释放屏障后进行。未能建立读视图时返回 `evidence_incomplete`。

以下描述无锁增量补偿的研究设计。
- **理论支撑**：流内双围栏切点对齐 + 交换群同态哈希（Abelian Homomorphic Checksum）。
- **解决痛点**：传统数据校验工具（如 `pt-table-checksum` 或离线全表比对）在源库持续高频写入时要么加锁，要么因两端采样时刻不同而产生大量假阳性差异（False Positives）。
- **架构设计**：
  - 将规范化后的行映射为 128 位摘要，按位异或满足交换律、结合律与自逆性 $x \oplus x = 0$。对账同时比对行数与摘要，摘要相等仍有碰撞可能。
  - 双围栏增量补偿的流程
    1. 向源端打入起始校验信标 `V_BEGIN`；
    2. 异步开启源表只读短事务切片计算扫描摘要 $\mathcal{H}_{\text{src}}(R_i)$，同时捕获流在不中断正常同步的前提下，精确累加区间 $(R_i, V_{\text{END}}]$ 内每条变更的增量差分 $\Delta \mathcal{H}_i = \bigoplus (h_{\text{old}} \oplus h_{\text{new}})$；
    3. 当目标端 `TableActor` 消费到达 `V_END` 精确切点时，计算目标表切片摘要 $\mathcal{H}_{\text{tgt}}(V_{\text{END}})$ 并验证恒等式：
       $$\bigoplus_{i=1}^{m} \big( \mathcal{H}_{\text{src}}(R_i) \oplus \Delta \mathcal{H}_i \big) \stackrel{?}{=} \mathcal{H}_{\text{tgt}}(V_{\text{END}})$$
  - **实现条件**：每个源端读视图都需要可证明的日志位置，补偿区间内的变更必须完整保留，目标端需要在已提交到同一位置的读视图中扫描。当前 API 在证据不足时返回 `evidence_incomplete`。

### P8：开放湖仓 `IcebergParquetApplyEngine` 扩展插件（OLTP-to-Lakehouse 统一底座）
- **工程对标**：`datazip-inc/olake`、`apache/iceberg` v2 Row-Level Deletes。
- **架构设计**：
  - 严守核心模块纯净度，新增独立可选模块 `pekko-cdc-sink-iceberg` 实现 `SinkApplyEngine` SPI；
  - 在 `TableActor` 侧按微批或时间窗口（如 `30s / 64 MiB`）结合 **P4（$\mathbb{Z}$-Set 折叠）** 在流式写入器中直接生成 Parquet **Data Files**（承载 `Create / UpdateAfter`）与 **Equality-Delete Files**（承载主键 `Delete / pk.d`）；
  - 将 `group_ledger` 批次收据编码进 Iceberg Snapshot Summary Metadata（`pekko.cdc.lastSeq` / `pekko.cdc.ledgerDigest`），利用 Iceberg Catalog 自身的乐观并发原子 `CommitTransaction` 天然满足假设 **A6**，无需外部关系库即可实现湖仓端到端幂等恢复！

---

## 第三阶段（Phase 3）：测量完备性（P9 – P10）

`P1 – P8` 解决的是「系统该具备什么性质」。这一阶段解决的是另一个问题：**这些性质里，哪些已经与 Flink CDC 在同条件下比过**。论文 §8.6 已把十条主张逐行分级，其中五条只有本实现的证据。方法与结论分开写，是这一阶段存在的理由。

| 编号 | 方向 | 现状 | 关闭所需的实验条件 |
| :--- | :--- | :--- | :--- |
| **P9** | **三项同台对照：多表规模、毒丸 DDL 隔离、捕获故障接管** | **已完成（2026-12-09）**：4 表 × 2 万行 Pekko `10,546 ms` vs Flink `16,256 ms`（`1.54x`）；毒丸 DDL 下 Flink 数据流**不连坐**但作业持续翻转；接管 Flink `3,997 ms` 中位略快于 Pekko `5,308 ms`。详见论文 §8.2.12 与 [`2026-12-09-p9-coverage-measurements.md`](2026-12-09-p9-coverage-measurements.md) | 剩余未覆盖：`200 ~ 1,000` 表规模（需 `13` 个 TM 的独立节点池）、动态加表（需先定义 Flink 侧等价动作）、`10,000` 冷表（需万表实机） |
| **P10** | **采样量转为区间量：每档 `3` 次重复 + 中位/极差** | **已完成（2026-12-09）**：本机受控消融 3 次（`support/benchmark/paper/2026-12-09/`），集群两臂各 3 次。`Full System` `20,671 [18,799 .. 22,273] rows/s`、`SubSpan` `2.84 [2.67 .. 3.27]x`、批写 `9.42 [8.88 .. 10.21]x`；写次数与堆包络逐次全同。**并撤回上一版两条结论**：`3.12x` 实际可复现（`1.31x` 是并发构建离群），`Full System` 与 `- Artery` 实质持平。集群侧两臂各 3 次：快照 Pekko `7.97 s` vs Flink `25.23 s`（`3.17x`，极差 `13%`/`2.7%`），且首行 Pekko 也已更快（`7.05` vs `9.18 s`）；**并撤回 `1.16x`**（`parallelism=4` 本轮无数据）；**2026-12-10 补测 `parallelism = 1/2/4` 各 3 次**（`p10g`，Flink `24.788 / 16.667 / 12.835 s`）+ Pekko `6` 次中位 `8.706 s`：`p4` 下中位领先 `1.47x`，区间 `1.06x ~ 1.94x`（两侧极差重叠） | 毒丸 DDL 已于 2026-12-10 补足 **`3` 次重复**（`n=3`：健康表 `3/3` 无平台期、坏表每次停 `204`、异常每次 `10` 条；`1/3` 停 `RESTARTING`、`2/3` 来回翻转，见 [`2026-12-10-p9-poison-3reps.md`](2026-12-10-p9-poison-3reps.md)）；`planChunks` 已定位并关闭（冷 JDBC 首次往返，集群实测规划 `34 [26 .. 57] ms`、纯切片 `8 ms`，见论文 §8.2.14） |

**判据与状态**：`P9` 与 `P10` 的主判据**均已达成**。`P9`：§8.6 第 `5 ~ 7` 行从「缺失/弱」升为「有」，各附限定（多表仅 `N=4`、毒丸结论与原文相反、接管 Flink 略快）。`P10`：§8.5 的「采样」行全部换成中位与极差，论文表格由 `results.json` 生成，不再手抄单次值。**`P9`/`P10` 的两项遗留均已于 2026-12-10 闭合**：毒丸 DDL 补足 `3` 次重复，`planChunks` 定位为冷 JDBC 首次往返。
