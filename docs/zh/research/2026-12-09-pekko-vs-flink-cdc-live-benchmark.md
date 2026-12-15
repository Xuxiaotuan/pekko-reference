---
title: "同口径对撞实验记录：Pekko CDC vs Apache Flink CDC 3.6（2026-12-09）"
subtitle: "Kubernetes 实机三方对照：全量快照 / 增量突发 / 持续压力 / 常驻内存 + 四个实机内核缺陷"
date: 2026-12-09
tags: [CDC, Apache-Flink, Apache-Pekko, Benchmark, MySQL, Kubernetes, Chaos-Engineering]
baseline: "Xuxiaotuan/pekko-reference @ 366f46d + bench-59 · Apache Flink 1.20.0 · Flink CDC 3.6.0-1.20"
---

# 同口径对撞实验记录（2026-12-09）

> 本文是 [`2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md`](2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md) §8.2 与
> [`05-pekko-vs-flink-cdc.md`](../articles/05-pekko-vs-flink-cdc.md) 的**一手实验记录**。
> 论文正文引用结论，本文承载方法、原始数据出处与失败教训。

---

## 1. 为什么必须再做一次

此前的对比数据存在两类不可比：

1. **对照对象规模不同**。旧内存结论（Pekko `1.20 GiB` 优于 Flink `2.19 ~ 5.42 GiB`）对比的是
   带 Paimon 湖仓的**大规格** Flink 部署；用它去论证"最小三 Pod Flink"同样成立是不成立的。
2. **口径没有冻结**。吞吐数字来自不同批次、不同切片数、不同目标库负载，无法直接相减。

本次把三个变量锁死：**同一台节点、同一 cgroup 上限、同一 MySQL 实例**，两套系统在同一天连续
测量，并统一以"事务 `COMMIT` 返回 → 目标表可见"为端到端延迟。

---

## 2. 环境

| 项 | Pekko CDC | Flink CDC 3.6 |
| :--- | :--- | :--- |
| 版本 | `bench-59`（Scala 2.13 / Pekko 1.11.3 / Debezium 3.6.1） | `flink:1.20.0-scala_2.12` + `flink-sql-connector-mysql-cdc:3.6.0-1.20` |
| 拓扑 | 2 × `pekko-cdc-capture` + 2 × `pekko-cdc-worker` | 1 × JobManager + 2 × TaskManager |
| 资源上限 | 每 Pod `1 GiB` / `1 CPU` | 每个 Pod `1 GiB` / `1 CPU` |
| 并发度 | 快照 2 Worker × 13 切片；增量 `sub-span-parallelism = 4` | `parallelism.default = 1` |
| Checkpoint | 无全局 Barrier（四域局部证据） | `execution.checkpointing.interval = 3s`，`EXACTLY_ONCE` |
| Sink | 内置 MySQL 幂等批写 + 同事务组账本 | JDBC upsert，`buffer-flush.max-rows = 1000`，`interval = 200ms` |
| 源库 | `192.168.31.251:32372` MySQL 8.4.5，ROW binlog | 同实例同账号，独立 `server-id` |
| 目标库 | `192.168.31.115:32373`（`state-mysql`，`1 GiB` 上限） | 同实例 |
| 负载 | 单表，`id BIGINT PK / grp INT / payload VARCHAR(256) / sent_ms BIGINT` | 同 DDL、同写入脚本 |

节点：Kubernetes `bigdata-lab`，v1.23.17，工作节点 `xjw`（16 核 / 92 GiB，测量时已有其他常驻负载）。

---

## 3. 测量方法

```mermaid
flowchart LR
    G["生成端<br/>单线程 mysql CLI<br/>逐事务 COMMIT"] -->|"记录每次 COMMIT 墙钟"| L["延迟样本"]
    G --> S[("源库")]
    S --> P["被测引擎"]
    P --> T[("目标表")]
    R["读取端<br/>20 ms 轮询<br/>COUNT(*) WHERE id IN [base, base+rows)"] --> T
    R --> C["累计可见行数曲线"]
    L --> M["P50 / P95 / P99 / 吞吐"]
    C --> M
```

**关键约束：行数统计必须按 id 区间限定。**

第一轮测量用了不带谓词的 `COUNT(*)`，而每次实验前都会插入一批预热行。结果：
- 可见行数从预热值起步，`>= total` 的收敛条件被提前满足；
- 收敛时间被低估约 40%，吞吐被高估；
- 前十几个事务的延迟被错误地计入第一个采样点。

发现后把所有非限定统计的样本（`armA_stream`、`armB_stream`、`armA_stress`、`armB_stress`、
`chaosA_burst`）**整批作废**，重跑为 `burst5kA/B` 与 `finalA/B_stress`。本文与论文只引用后者。

> 这条教训值得写进方法论：**任何"追平时间"的测量，如果目标表不是空的，就必须用主键区间或
> 水位谓词限定统计范围**，否则必然得出乐观偏差的数据。

---

## 4. 结果

> [!WARNING]
> **本节（§4）是 `bench-59` 那一轮的原始记录，已被 §5b 的 `bench-76` / `bench-77` 双盲重跑取代。**
> 保留原文是为了留下“同一批机器上数字如何随修复变化”的轨迹，以及每一条更正对应的证据。
> **任何对外引用请用 §5b 的表**：快照 `10.81 s` / `11,839 rows/s`（本节 `8.33 s` / `15,361` 含 Flink `parallelism=1` 的并行度不对等），
> 突发与压力也以 §5b 为准。

### 4.1 128,000 行全量快照（空表 → 预置 → 订阅 → 追平）

| 指标 | Pekko CDC | Flink CDC 3.6 | 比值 |
| :--- | ---: | ---: | :--- |
| 首行可见 | 7.70 s | 9.28 s | — |
| 全部追平 | **8.33 s** | 25.46 s | 3.06× |
| 端到端吞吐 | **15,361 rows/s** | 5,028 rows/s | 3.05× |
| 校验和（行数 / XOR） | `128000 / 1742414518` ✅ | `128000` ✅ | — |

**口径警告**：Pekko 走 2 Worker × 13 个切片并行直写，Flink 本次 `parallelism = 1`，单个
`SnapshotSplitReader` 串行扫描 + 串行 JDBC 写入。这 3 倍差距**包含并行度不对等**，不能直接
当作架构优势；要归因必须先把 Flink 并行度提到 2~4 再测。

### 4.2 4,995 行增量突发（37 事务 × 135 行，事务间隔 5 ms，含预热）

| 指标 | Pekko CDC | Flink CDC 3.6 |
| :--- | ---: | ---: |
| 生成端写入速率 | 2,058 rows/s | 3,205 rows/s |
| 追平耗时 | 8.48 s | **1.90 s** |
| 端到端吞吐 | 589 rows/s | **2,625 rows/s** |
| P50 / P95 / P99 | 2,330 / 7,121 / 7,136 ms | **685 / 1,404 / 1,491 ms** |
| 内存峰值（该侧全部 Pod 之和） | 1,407 MiB | **937 MiB** |

### 4.3 19,980 行持续压力（148 事务 × 135 行，无间隔，含预热）

| 指标 | Pekko CDC | Flink CDC 3.6 |
| :--- | ---: | ---: |
| 生成端写入速率 | 5,012 rows/s | 4,091 rows/s |
| 追平耗时 | 18.41 s | **5.47 s** |
| 端到端吞吐 | 1,085 rows/s | **3,652 rows/s** |
| P50 / P95 / P99 | 9,621 / 14,006 / 14,318 ms | **1,740 / 4,427 / 4,751 ms** |
| 内存峰值 | 1,252 MiB | **962 MiB** |

这是三组里信噪比最高的一组：生成端 5.0k rows/s，Flink 基本追平（3.65k/s），Pekko 落后 3.4 倍，
P95 落后 3.2 倍。

### 4.4 常驻内存

| 状态 | Pekko（4 Pod） | Flink（3 Pod） |
| :--- | ---: | ---: |
| 空闲 | 1,209 – 1,220 MiB | ~905 MiB |
| 压力中 | 1,252 – 1,570 MiB | 937 – 962 MiB |
| 单 Pod 均值 | ~305 – 390 MiB × 4 | ~300 MiB × 3 |

**结论修正**：在"最小可用 Flink（1 JM + 2 TM，各 1 GiB）"这一对照下，Pekko 的 4 Pod 拓扑
反而更占内存。旧文档"低 45%~78%"的表述必须限定为"对照含 Paimon 的大规格 Flink 部署"。

### 4.5 与既有单变量消融的交叉验证

论文 §8.4 的受控消融给出：`Full System (SubSpan K=4, W=4)` = `19,745 rows/s`，
`- SubSpan (K=1, W=1)` = `6,326 rows/s`，`- Statement Batching` = `2,139 rows/s`。

本次实机 20k 压力得到 `1,085 rows/s`，**低于受控套件里最差的逐行路径（2,139）**。这说明实机
路径上还有消融矩阵未覆盖的串行点。按 `B = 128` 反推等效提交 RTT：

$$\text{RTT}_{\text{eff}} = \frac{B}{\Lambda} = \frac{128}{1085} \approx 118\ \text{ms}$$

即等效提交往返是旧标定值（`52 ms`）的 `2.27` 倍。候选原因（**尚未逐一验证，不作为结论**）：

1. 目标库 `1 GiB` 上限下 InnoDB 刷盘与组账本事务争用；
2. 每个 `TableActor` 的连接池按角色限流（`minIdle = 0`）后，冷连接重建成本进入每批路径；
3. 共享日志 `L` 回退读取的轮询周期在积压态成为额外串行点；
4. `sub-span-parallelism = 4` 在实机上未产生预期的 4 路重叠（需打开分批提交时间线埋点确认）。

这四条已列为下一步实验，不在本文给出结论。

---

## 4b. 单表吞吐定位实验（2026-12-09 补充，`bench-60` / `bench-61` / `bench-62`）

上一节的 `118 ms` 等效往返提出后，做了三组判别实验，结论与最初的猜测不同，因此单独成节。

### 4b.1 加了什么埋点

新增 `BatchShapeDiagnostics`（`common/.../model/BatchShapeDiagnostics.scala`），采样输出三类数字，全部只在存在异常时才值得保留，故默认采样率为「前 3 条 + 每 16 条」：

| 埋点位置 | 输出 |
| :--- | :--- |
| `CaptureTableGraphAccess` 的 push / 回退读路径 | 每个批次的 `rows.size`（= 组数）、来源（Artery 直推 / 回读 `L`）、组数分桶直方图 |
| `SubSpanBatchPipeline.commit` | 每批规划出的 segment 数、涉及的 distinct lane 数、批提交墙钟 |
| `TableCdcGraph.finalizeBatch` | 提交后 `J` 落盘 + `L` ACK 的耗时 |

### 4b.2 结果一：SubSpan 确实在工作，批次确实装满

实验 A（148 事务 × 135 行，无间隔，`pipelineWindow = 4`）：

```
batch-shape read  rows=49  directPush=true totalBatches=160 pushed=123 polled=37 totalGroups=19980
batch-shape commit rows=49 millis=16 commits=160 avgMillis=154 avgRowsPerCommit=124
                  multiLaneBatches=159 readBuckets[1,2-3,4-7,8-15,16-31,32-63,64+]=[1,2,2,1,4,19,131]
```

- 160 个批次里 **131 个 ≥ 64 组**，平均 `124` 组/批 → **批次是满的（上限 128）**；
- **159/160 个批次被规划成多 lane** → `SubSpanBatchPipeline` 没有退化。

所以最初的两个猜测——「每批只有 1 组」和「SubSpan 没生效」——**都被证伪**。

### 4b.3 结果二：瓶颈不在目标数据库

用 `target_commit_probe.py` 在同一个目标库上直接执行「Pekko 式批提交」——128 行 upsert + 组账本收据，同一事务：

| 形状 | 中位耗时 | 最小 | 最大 |
| :--- | ---: | ---: | ---: |
| 仅 10 行 upsert | 6.9 ms | 6.3 | 7.8 |
| 10 行 + 账本收据 | 7.1 ms | 4.1 | 8.0 |
| 仅 128 行 upsert | 10.7 ms | 4.8 | 14.6 |
| 128 行 + 账本收据 | **7.6 ms** | 6.6 | 8.9 |

**数据库侧一次 128 行 + 账本提交只要 7.6 ms**，而行数从 10 增到 128 只多 `0.5 ms`。但同一形状在 Pekko 里测得的批提交墙钟是 **平均 94 ms**（单批最好 21 ms）。

即：**约 70–85 ms / 批 的开销在 Pekko 侧，不在 MySQL。**

### 4b.4 结果三：加大批间窗口无效

把 `pipelineWindow` 从默认 `min(4, subSpanK)=4` 提到 `8`（新增可配置项 `cdc.stream.pipeline-window`，默认 0 表示沿用历史行为），同一负载重测：

| 运行 | 形状 | `pipelineWindow` | 端到端吞吐 | 追平耗时 | P50 |
| :--- | :--- | ---: | ---: | ---: | ---: |
| A | 148 × 135 | 4 | **2,066 rows/s** | 9.67 s | 2,881 ms |
| C | 148 × 135 | 4 | 1,324 rows/s | 15.09 s | 3,697 ms |
| D | 148 × 135 | **8** | 1,137 rows/s | 17.58 s | 5,193 ms |
| B | 2,000 × 10 | 4 | 291 rows/s | 68.73 s | 25,596 ms |

- 窗口 4 → 8 **没有提升**，说明瓶颈在**单个批次内部**（一次 `commit` 的 94 ms），而非批次之间；
- 同一负载三次测量在 **1,137 – 2,066 rows/s** 之间波动，方差极大（目标库 `1 GiB` 且与宿主上的其他常驻任务共享），**单点数字不可作为定论**；
- 每次事务只有 10 行时（实验 B），批次 = 1 个事务，固定批开销无法摊薄，吞吐塌到 **291 rows/s**、P50 涨到 25.6 s。

### 4b.5 结论（当前可确定的部分）

1. **没有「丢失的 2.27 倍」**：早先的 `1,085 rows/s` 是在 Capture 刚经历 fatal 退出与死锁重启后测的，属于受污染样本；干净重测落在 `1,137 – 2,066 rows/s`。
2. **吞吐公式**：`吞吐 ≈ 每批组数 / 每批墙钟`，而 **每批墙钟 ≈ 60–100 ms，其中 ~70–85 ms 与行数无关**。当前 `B = 128` 下的天花板约 `128 / 0.06 ≈ 2,100 rows/s`，与实测吻合。
3. **`SubSpan` 不是瓶颈**（159/160 批多 lane），**数据库不是瓶颈**（7.6 ms）。剩余开销指向 Pekko 侧的批内路径：`sink.commit` 的 4 段并行提交如何聚合成 94 ms、`blockingEc` 的线程调度、每段的连接获取与 JDBC 准备/执行，以及 `finalizeBatch` 的 `J + L` 两次状态库往返。
4. **`pipelineWindow = 8` 不是解**：已用实验排除。

### 4b.6 下一步（有明确判据）

在 `MySQLCdcApplyEngine.commitBatch` 内部按段埋点：`连接获取 → prepare → executeBatch → 账本 insert → commit` 五段各计一次耗时，看 4 段聚合时哪一段被放大。判据：若「连接获取」占主导 → 调 `minIdle` / `maxPoolSize`；若「executeBatch」占主导 → 是 `rewriteBatchedStatements` 与索引维护问题；若五段之和远小于 94 ms → 是 lane 排队与线程池调度。

（该实验已完成，结论见 §4c。）

---

## 4c. 段级归因：真正的原因（2026-12-09 补充，`bench-63` ~ `bench-65`）

按照 §4b.6 的计划，在 [MySQLCdcApplyEngine.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) 内部按段埋点。每次 `commitBatchConfigured` 调用（即 SubSpan 拆分后的**一个 segment**）记录 12 个相位。

### 4c.1 测量结果（实验 G，干净表，148 事务 × 135 行）

单次采样（稳态，106 组/批）：

```
commit sub=... rows=118 millis=58 commits=192 avgMillis=132 avgRowsPerCommit=106
       multiLaneBatches=191 readBuckets=[...64+]=153
       segments[
         ledgerFetch=30ms/762   commit=23ms/762   ledgerInsert=13ms/762
         applyEvents=1ms/762    plan1=0ms  plan2=0ms  queueWait=0ms
         connAcquire=0ms  ledgerValidate=0ms  fold=0ms  claim=0ms  close=0ms
       ]
```

灌积压期（512 组/批）：

```
rows=512 millis=434 avgMillis=326
       segments[ ledgerFetch=230ms/36  commit=41ms/36  ledgerInsert=115ms/36
                 applyEvents=10ms/36  plan1=2ms  plan2=1ms  queueWait=0ms ... ]
```

### 4c.2 归因表

| 相位 | 106 组/批 | 占比 | 512 组/批 | 占比 | 性质 |
| :--- | ---: | ---: | ---: | ---: | :--- |
| **`ledgerFetch`**（`SELECT ... WHERE group_id IN (…)` 查重） | **30 ms** | **45%** | **230 ms** | **58%** | 纯账本，可优化 |
| **`commit`**（InnoDB 提交） | 23 ms | 34% | 41 ms | 10% | 物理下限 |
| **`ledgerInsert`**（账本批量 INSERT） | 13 ms | 20% | 115 ms | 29% | 纯账本，可优化 |
| **`applyEvents`**（真正的业务行 upsert） | **1 ms** | **1.5%** | **10 ms** | **2.5%** | 真实有效工作 |
| `plan1` / `plan2` / `queueWait` / `connAcquire` / `ledgerValidate` / `fold` / `claim` / `close` / `resolveTarget` | ≈ 0 | ≈ 0 | 3 ms | <1% | 不是瓶颈 |

**结论：账本元数据（查 30 + 写 13）是一批内 65% 的时间，而真正的业务数据写入只占 1.5%。**

按 106 组/批换算，账本开销是有效工作的 **43 倍**；按 512 组/批换算，是 **34 倍**。

### 4c.3 为什么账本这么贵

三条原因叠加，全部在 `GroupLedgerStore` 与表设计层面：

1. **账本行存了完整的组证据 JSON。** `evidence = groupEvidenceCanonical(group.canonicalJson, …)`，即每组一整段 JSON 写入 `evidence` 列。`SELECT group_id, evidence` 一次要读 106–512 行的大字段，行溢出页带来额外随机 I/O。
2. **账本永不清理。** `ledger-retention-minutes` 默认 `0`（不裁剪），实测 `pekko_sync_cdc_group_ledger` 已有 **388,410 行**，且只增不减。查重的成本随运行时间线性增长。
3. **SubSpan 把账本开销放大了 4 倍。** 埋点计数显示 **512 次 segment 调用 / 128 个批次 = 恰好 4 段/批**，说明 `SubSpanBatchPipeline` 工作正常；但**每个 segment 各自独立执行一次 `ledgerValidate + ledgerFetch + ledgerInsert + commit`**。也就是说一批的账本代价被付了 4 次，而 4 段的实测并行收益只有 **1.9×**（4 × 81 ms 的工作量在 171 ms 内完成）。

### 4c.4 修正后的吞吐公式

$$\Lambda \approx \frac{G_{\text{batch}}}{4 \times \left(t_{\text{ledgerFetch}} + t_{\text{ledgerInsert}} + t_{\text{commit}} + t_{\text{apply}}\right) \big/ 1.9}$$

代入 106 组：`106 / (4 × 67 ms / 1.9) ≈ 750 rows/s`（实测 681，吻合）。

若把账本查重与写入**提升为每批一次**（而非每段一次），并把 `evidence` 移出热路径，则同样 106 组可降至约 `(30+13)/4 + 23 + 1 ≈ 35 ms`，吞吐理论上限抬到 **≈ 2,800 rows/s**。

### 4c.5 与旧结论的关系

- 「`SubSpan` 没生效」→ **错**，实测 4 段/批、191/192 批多 lane。
- 「目标库是瓶颈」→ **错**，裸库 128 行 + 账本只需 7.6 ms。
- 「`pipelineWindow` 太小」→ **错**，4→8 反而变慢。
- **本节当时的结论：账本（`pekko_sync_cdc_group_ledger`）的读-写-提交，被 4 段重复支付，且随表行数线性恶化。**

> [!WARNING] 本节结论已被 §4d 部分推翻
> 把 `ledgerFetch`（`SELECT`）从热路径彻底删掉之后（§4d.1 的 P0-1），吞吐没有出现本节预测的
> 「≈ 2×」跃升。因此**查重 `SELECT` 不是主因**，只是其中一项。真正压住吞吐的是账本行的**写入代价**
> ——每行携带约 `1.25 KiB` 的完整 canonical JSON、在每段事务内落盘——以及它带来的毫秒级长尾。
> 本节保留为当时的推理记录，归因以 §4d 为准。

### 4c.6 修复方向（本节当时的排序；实际执行与结果见 §4d）

| 优先级 | 改动 | 预期收益 | 实际结果 |
| :--- | :--- | :--- | :--- |
| P0 | 账本查重由「先读再写」改为「先写，重复键才回读」 | 稳态零 `SELECT` | **已实施**，收益在噪声内（§4d.2） |
| P0 | `evidence` 改为定长摘要，热路径只写 `group_id + digest` | 查重从 30 ms 降到个位数 | **已实施**，见 §4d.2 |
| P1 | 开启 `ledger-retention-minutes` 并让裁剪真正跑起来 | 阻断行数继续增长 | 已开启，但裁剪速率追不上突发写入（§4d.3） |
| P1 | 稳态路径跳过查重：用"本 consumer 已 ACK 的 seq" 直接判定幂等 | 稳态零 SELECT | 未实施 |
| P2 | 段数 > 1 时让 4 段共享同一连接（串行提交）或改为 2 段 | 降低提交争用 | 未实施；实测 `K=1` 与 `K=4` 无差异 |

---

## 4d. 修复与复测（2026-12-09，`bench-69` / `bench-70` / `bench-71`）

### 4d.1 实际改了什么

| 编号 | 改动 | 位置 |
| :--- | :--- | :--- |
| P0-1 | 账本查重由「先 `SELECT` 再 `INSERT`」改为「先 `INSERT`；撞重复键才回滚到 savepoint 并回读一次，用回读结果判定重放/冲突」 | [`GroupLedgerStore.claimNewGroups`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala) |
| P0-2 | `evidence` 由完整 canonical JSON（实测均值 **1,254 B**）改为定长 **SHA-256（64 字符）**；旧行仍以「原文或原文摘要」双向匹配，避免升级期误报 `ProtocolConflict` | [`MySQLCdcApplyEngine.groupEvidenceCanonical`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) + `GroupLedgerStore.evidenceMatches` |
| 结构 | `BootstrapTarget.verifyGroup` 复用同一摘要函数，保证 bootstrap 重放与流式写入对同一组得到同一证据 | [`BootstrapTarget`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala) |
| 观测 | 新增 `srcGap` 段（流头相邻两批到达间隔），用于区分「读端供不上」与「写端来不及」 | [`TableCdcGraph`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) |

### 4d.2 逐项 A/B：谁是主因

三次实验只有一处变量不同，其余（镜像 CPU 与内存限额、148 × 135 突发、无事务间隔、同一目标库）完全一致。段级中位数直接可比：

| 实验 | 镜像 | `idx_group_ledger_committed_at` | 保留期 | `ledgerClaim` P50 / P95 | `applyEvents` P50 | `commit` P50 | `finalize` 均值 | e2e rows/s |
| :--- | :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| D1 | `bench-70` | 存在 | 60 min | **117 / 321 ms** | 2 ms | 6 ms | 258 ms | 1,400 |
| D2 | `bench-70` | **已删除** | **0（不裁剪）** | **117 / 321 ms** | 2 ms | 6 ms | — | 2,560 |
| D3 | `bench-71` | 已删除 | 0 | **76 / 218 ms** | 1 ms | 5 ms | — | 2,828 |

由此得到两条**确定**结论：

1. **账本二级索引与保留期裁剪都不是瓶颈。** 把 `idx_group_ledger_committed_at` 整个删掉、并把裁剪彻底关掉，`ledgerClaim` 的中位数与分位数**逐位相同**（117 / 321 ms）。此前怀疑的「右端索引页争用」被排除。
2. **`evidence` 的体积确实是热路径成本。** 同样的查询与插入逻辑，只把载荷从 1,254 B 换成 64 B，`ledgerClaim` 中位数 `117 → 76 ms`（**−35%**），P95 `321 → 218 ms`（**−32%**）。这是本轮唯一一个在段级上可复现的改动效果。

### 4d.3 为什么端到端只从 1,400 涨到 2,828，而不是 4 倍

因为实测到的吞吐分布是**双峰**的，而不是连续提升的。`bench-71` 上共做了四次同口径运行（两个不同表名，同一镜像同一配置）：

```
bench_diag72（段级采集）   2,828
bench_fix_stream r1        2,244
bench_fix_stream r2        1,416
bench_fix_stream r3        2,432
```

同一张表（`bench_fix_stream`）的三次是 `2,244 / 1,416 / 2,432`，均值 `2,030`；加上 `bench_diag72` 的四次均值 `2,230`。作为对照，`bench-69/70`（仅 F1）的六次为 `1,400 / 1,409 / 1,485 / 1,400 / 2,560 / 2,727`，均值 `1,830`。也就是说两项修复合计带来约 `+11% ~ +22%` 的均值提升（取决于是否把 `2,828` 计入），但**同一张表的紧邻两次仍然跨过两个模式**：`1,416` 与 `2,432` 相差 `1.72×`。段级数据说明这不是账本的问题：慢模式里 `srcGap`（读端相邻批到达间隔）从 P50 `108 ms` 抬到 `142 ms`，P95 冲到 `2.6 s`；`commit` P99 从 `222 ms` 冲到 `577 ms`。**读端和写端同时出现秒级抖动**，指向宿主上的共享资源，而不是某一个阶段的算法。

已知的共享资源只有一个：目标/状态 MySQL 实例只有 **1 GiB**，且与本机其他常驻负载共用同一节点。这就是当前**最大的、无法在应用侧消除的测量变量**。

### 4d.4 剩下的账本成本还在哪

修完之后，一段的账本成本是 `76 ms`（P50），而真正写业务行只要 `1 ms`。

> [!WARNING] 本小节当时把剩下的 `76 ms` 归因为「每段一次事务 `fsync`」，并建议改为「一批一事务」。§4e 的 A/B 已把这个推断推翻：`K=1`（一批一事务）实测 `1,250 rows/s`，比 `K=4` 的 `3,002` 慢 `2.4x`；真正的成本是账本的 **~1.1 ms/行**，线性于行数，与事务个数无关。

所以还能做的、有明确收益的两件事：

| 优先级 | 改动 | 依据 |
| :--- | :--- | :--- |
| P1 | 稳态跳过账本：用「本 consumer 已 ACK 的 seq 水位」判定幂等，只在恢复/重放期查账本 | 账本在稳态是纯成本，`applyEvents` 只占 1 ms |
| P1 | 降低每行账本成本（`group_id`/`evidence` 改 `BINARY(32)`，并验证 `rewriteBatchedStatements` 是否真生效） | 实测 `1.1 ms/行`，而手写多值 INSERT 应该是个位数 ms 级 |
| P2 | 把 `evidence` 挪出主表（或改成 `BINARY(32)`） | 已从 1,254 B 降到 64 B，剩余收益有限 |

---

## 4e. 五个卡点的处理结果（2026-12-09 第二轮，`bench-72` ~ `bench-74`）

> 本轮把埋点变成**常开指标**，把卡点当具体缺陷去修；然后用同镜像同表的 A/B 重验两条旧结论。
> 结果推翻了我自己上一轮写的两条判断（§4e.3）。

### 4e.1 已修的三项

| 卡点 | 改法 | 验证 |
| :--- | :--- | :--- |
| **#4 阶段无可观测性** | `CdcMetrics.recordSinkPhase` 变成**常开**：每阶段固定 `1024` 样本环，Prometheus 输出 `cdc_sink_phase_ms{phase,quantile}` + `cdc_sink_phase_events_total`；节点级 `/metrics` 与集群级渲染器都输出，不再依赖 `cdc.diagnostics.batch-shape` 开关 | 新增 `CdcSinkPhaseMetricsSpec`；实机已能从 worker `:9090/metrics` 直接读到 `ledgerClaim=84` |
| **#5 同表无法重测** | ① `register` 前先回收「永远不会被绑定」的残留（`B_PENDING` 且 `b_point IS NULL` 且拥有它的控制任务已终态或已不存在）置为 `CANCELED`；拥有 `B` 区间的行**永不**动。② 被 `TABLE_ALREADY_SUBSCRIBED` 暂停的后继任务，在前驱消失后由 reconciler 自动回表为 `QUEUED` | 新增 `CaptureRegistrationResidueSpec` 4 条：可回收 / 任务行缺失也可回收 / 前驱仍活则保持严格拒绝 / 有 `B` 区间绝不回收 |
| **#1 目标库不可控** | 先量化：`state-mysql` 是 `cpu 1 / memory 1Gi` + **`emptyDir`**，且同时承载控制表、共享日志 `L`、各表 `J` **和基准目标表**。交付隔离清单 `support/benchmark/live/target-mysql.yaml`（独立 Namespace、`2 CPU / 3Gi`、`innodb_flush_log_at_trx_commit=2`）与交错 A/B 脚本 `abba.sh` | 已在清单与脚本层交付；**未**现场切换（`emptyDir` 无 PVC，重启会清空平台状态） |

### 4e.2 关键发现：账本 INSERT 是 **~1.1 ms/行**，线性于行数

把 `sub-span-parallelism` 设为 `1`（即卡点 #2 设想的「一批一事务」）后，同一镜像、同一张表：

| 配置 | 每段/批组数 | `ledgerClaim` P50 | `finalize` P50 | e2e rows/s | converge |
| :--- | ---: | ---: | ---: | ---: | ---: |
| **`K = 4`**（默认） | ~69/段 | **84 ms** | 65 ms | **3,002** | 6.66 s |
| **`K = 1`**（一批一事务） | ~277/批 | **304 ms** | 23 ms | **1,250** | 15.98 s |

单位成本：`84 / 69 ≈ 1.22 ms/行`，`304 / 277 ≈ 1.10 ms/行`，**两次几乎一致**。

这个线性关系同时否定了两件事：

1. **账本代价不是「每段一次 fsync」。** 如果是，`K=1` 应把 4 次 `fsync` 变 1 次，时间应接近 `1/4`，而不是涨到 `3.6` 倍。
2. **`K=4` 的四条 lane 不是白付。** 它把一个 `277` 行的大 INSERT 拆成 4 个 `69` 行的 INSERT 并发执行，把 `304 ms` 压到 `84 ms`，并行收益 `3.6x`；上一轮写的「实测零收益」是错的。

于是单表吞吐写成一个可直接验证的式子：

$$\Lambda \approx \frac{K}{t_{\text{ledger}} + K \cdot (t_{\text{commit}} + t_{\text{finalize}}/8)} \approx \frac{K}{1.1\ \text{ms} + K \cdot 0.02\ \text{ms}}$$

代入 `K=4` 得 `≈ 3,100 rows/s`，与实测 `3,002` 吻合。**当前目标库上，单表吞吐 ≈ `K / 1.1 ms`；想再快只有三条路：提高 `K`、降低每行账本成本、或减少账本行数。**

### 4e.3 对上一轮两条结论的更正

| 旧结论 | 新数据 | 处理 |
| :--- | :--- | :--- |
| 「`K=1` 与 `K=4` 实测无差异」 | `K=1` = `1,250`，`K=4` = `3,002`（`2.4x`） | **作废**。上次是两个不同表、不同时段各跑一次，落在双峰的两个模式；本轮同镜像同表相邻两次才可比 |
| 「剩余成本是每段一次的事务 `fsync` 边界」 | `ledgerClaim` 对行数线性（`1.1 ms/行`），与事务数无关 | **作废**。成本在**账本行本身**，不在提交次数 |

正确的归因是：**`pekko_sync_cdc_group_ledger` 在这个 `1 CPU` 实例上的行插入成本约 `1.1 ms`，而业务行 `applyEvents` 只要 `1 ms`/百行级**。

> [!WARNING] 本小节这两条又被 §4f 推翻了两次
> ① `~1.1 ms/行` 不是固有成本，而是**大账本（73 万行 / 1.35 GB）下的现象**；同一张表清空后，同样 277 行随机键插入只要 `0.04 ms/行`。
> ② 「一批一事务」不只是没用，而是相反方向：`K=1` = `1,250` vs `K=4` = `3,002`，四路并行是必需的。
> 真正的变量是**账本总字节数是否超出实例可读缓存**（§4f.2），而账本之所以无限长是因为保留期被触发器拦住而代码把异常吞了（§4f.3）。

### 4e.4 下一步（带判据）

| 优先级 | 实验 | 判据 |
| :--- | :--- | :--- |
| P0 | `K = 8` 重跑同一突发 | e2e 跳到 `≈ 5,000` → 成本是**每连接往返**，继续加 lane；不变 → 是 DB 端 `1` 核上限，只能换实例 |
| P0 | 手写一条 `INSERT ... VALUES (...),(...)` 直接跑 277 行 | 降到个位数 ms → `addBatch` 未被 `rewriteBatchedStatements` 重写，是驱动/参数问题 |
| P1 | 稳态跳过账本（用本 consumer 已 ACK 的 seq 水位判幂等） | 把 `1.1 ms/行` 从热路径拿掉 |

---

## 4f. 真因：保留期从未生效，账本无限增长（2026-12-09 第三轮）

§4e 把 `1.1 ms/行` 当成了结论，但它只是现象。隔离 JDBC 探针把它推翻了：向空表插 277 行只要 **0.037 ~ 0.12 ms/行**，与引擎里的 `1.1 ms/行` 差 **9 倍**。继续拆分变量后，因果链闭合到一条完全不同的结论。

### 4f.1 三个被排除的解释

| 假说 | 实验 | 结果 |
| :--- | :--- | :--- |
| JDBC 没重写批量语句 | 同驱动同 URL，`addBatch` vs 手写多值 INSERT，277 行 | 重写确实生效（栈里有 `executeBatchWithMultiValuesClause`）；`33 ms` vs `9 ms`，**手写只快 3.7x，不是 27x** |
| 表太大装不进 buffer pool | 新建探针表，行数 0 → 500,000 逐级测（窄行） | **曲线是平的**（`0.036 → 0.047 ms/行`）；改成 1,254 B 宽行到 200,000 行，仍然平（`0.123 ms/行`） |
| 二级索引页争用 | 删掉 `idx_group_ledger_committed_at` | `ledgerClaim` P50/P95 **逐位不动** |

### 4f.2 唯一的变量是主键分布 × 总字节数

在**真实账本表**上只换主键形态，其余全部相同：

| 主键 | 277 行耗时 | 每行 |
| :--- | ---: | ---: |
| 顺序 `q00000001_001_042` | **12 ms** | 0.043 ms |
| 随机 SHA-256（生产实际形态） | **205 ms** | 0.740 ms |

**17 倍**，两次独立复现（`192 ms` / `205 ms`）。机制：主键是随机摘要，每次插入落到 B+tree 不同叶子页；当表总字节数远大于该实例可读缓存时，每次就是一次随机页读。

> 探针表为何复现不出来：它的 200,000 宽行 ≈ 270 MB，能留在宿主 page cache；真实账本 1.35 GB，而这个 MySQL 同时装着共享日志 `L` 与各表 `J`，缓存是共享的。**所以「行数」不是变量，能命中缓存的字节数才是。**

### 4f.3 表为何无限增长：保留期被触发器拦住，而异常被吞了

账本表上有两个触发器（不在仓库里，是部署环境手工加的）：

```
pekko_ledger_no_update  BEFORE UPDATE → SQLSTATE 45000 'ledger immutable'
pekko_ledger_no_delete  BEFORE DELETE → SQLSTATE 45000 'ledger immutable'
```

实测：`ledger-retention-minutes = 60`，而表内 **730,405 行 100% 超过 60 分钟** —— `trimExpiredGroupLedger` 从未成功删过一行。原因是代码里的 `catch { case NonFatal(_) => () }`：**一次被拒绝的 DELETE 和一次空队列完全不可区分**。

### 4f.4 已实施的三项修复

| 编号 | 改动 | 效果 |
| :--- | :--- | :--- |
| **F5** | `trimExpiredGroupLedger` 有界批量排空（每次最多 8 × 5000 行），被拒时返回 `blockedReason` 而非静默 | 积压能在一次 pass 内真正下降 |
| **F6** | 保留期被拒时打**一次** WARN（按状态迁移去重），并新增 `cdc_ledger_trim_deleted_total` / `cdc_ledger_trim_failed_total` / `cdc_ledger_rows` / `cdc_ledger_rows_overdue` / `cdc_ledger_oldest_age_seconds` | 限制不再可能静默失效 |
| **F7** | 新增迁移 [`pekko-sync-cdc-group-ledger-retention.sql`](../../../common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql)：保留 `BEFORE UPDATE`（防篡改），删掉 `BEFORE DELETE`（让保留期可用），写清契约 `retention >= 最长不可回放窗口` | 解决「配了保留期但物理上不可能生效」的矛盾 |

### 4f.5 端到端验证：只清空账本，同镜像同配置

| 账本行数 | e2e rows/s | converge |
| :--- | ---: | ---: |
| 487,864 | **1,363** | 14.66 s |
| 0 | 2,789 | 7.16 s |
| ~20,000 | 1,643 | 12.16 s |
| ~40,000 | **3,429** | **5.83 s** |
| ~60,000 | 2,640 | 7.57 s |

怎么读这组数（不能读成单调）：

- **大账本确定更慢。** 48.8 万行只测到 `1,363`（`ledgerClaim` P50 = `52 ms`，随机键探针 `205 ms`）。
- **中/小账本之间没有单调关系。** `0 / 2 万 / 4 万 / 6 万` 行分别是 `2,789 / 1,643 / 3,429 / 2,640`，均值 `2,625`、中位 `2,715`。
- 所以结论应写成：**保留期失效会把吞吐拉到 `~1,360` 这个低位档；把账本保持在几万行内能到 `2,600 ~ 3,400`，但该区间内仍存在 `2x` 量级的残留波动，本轮未能归因到单一变量。**

> [!IMPORTANT] 更正两条旧表述
> ① 「双峰 = 宿主随机噪声」→ 至少有一半是**账本增长**造成的，是可以控制的；剩下那一半仍然未知。
> ② 「账本成本 ~1.1 ms/行」→ 这是**大账本下的现象**，不是常量；同一个表清空后同形态插入只要 `0.04 ms/行`。

### 4f.6 修复后的运行时证据

从 worker 的 `:9090/metrics` 直接读到（`bench-76`）：

```
cdc_ledger_rows 60075
cdc_ledger_rows_overdue 0
cdc_ledger_oldest_age_seconds 446
cdc_ledger_trim_deleted_total 0
cdc_ledger_trim_failed_total 0
```

关键对比：修复前在同一张表上实测 `older_than_60m = 730405`（总数也是 `730405`，即 **100% 超期**）且无任何报警；现在是 `overdue = 0`、最老行 `446 s`。保留期从「配了但不可能生效」变成「生效且可观测」。

注意 `cdc_ledger_trim_deleted_total = 0` 与 `overdue = 0` 必须**一起**读：这是「没有过期行可删」的健康态，而不是旧版那种「有 73 万行过期但删除被拒、计数又不存在」的盲态。这正是 F5/F6 想分开的两件事。


---

## 5. 实机暴露并修复的四个内核缺陷

这轮压测最大的产出不是数字，而是四个**只在真实流量 + 真实重启下才会现形**的缺陷。

### 5.1 `barrier changed` 把整个 Capture 进程打挂（致命）

- **现象**：注册新表时 `CaptureSubscriptionStore.bind` 抛
  `IllegalArgumentException: requirement failed: barrier changed`；异常发生在 Debezium 回调线程内，
  被 `CaptureGuardian` 判为 `FatalCaptureExitReason`，**整个 Capture Pod 优雅退出**，该实例上
  所有表同时中断。
- **根因**：Capture 重启或 reconciler 与该回调并发时，同一个 marker 事务被再次观察，END 位点
  与已持久化的围栏位点不同；原实现用 `require(previous.contains(point))` 把"重放"当"冲突"。
- **修复**：`bind` 对已绑定订阅改为幂等（以持久化围栏为准）；`SharedCaptureCallbackRouter`
  增加兜底，单个 marker 异常不再升级为全局 fatal。
- **文件**：[`CaptureSubscriptionStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSubscriptionStore.scala)、
  [`SharedCaptureCallbackRouter.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala)

### 5.2 冷启动准入死锁：重启后新订阅永远 `CAPTURE_STARTING`

- **现象**：全量滚动重启后，Capture 已在消费 binlog、旧订阅仍在，但任何新订阅都被
  `CaptureAdmissionException: CAPTURE_STARTING` 拒绝。
- **根因**：准入证据要求 `durableAck <= confirmedAck`，而 `confirmedAck` 只能靠下游消费者实时
  ACK 推进；表全空闲时没有流量 → 没有 ACK → 永不满足；而消费者又需要 Capture 先准入才能启动，
  形成死锁。
- **修复**：保留严格判据，但在 `30 s` 宽限后允许"仅凭已加密校验的 durable ACK 链"准入
  （`durable > floor`），并打 WARN 日志。新增 2 个单测覆盖宽限内外与低于水位三种情形。
- **文件**：[`CaptureStartupGuard.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureStartupGuard.scala)

### 5.3 状态库死锁 → 整个 Capture 致命退出

- **现象**：`Deadlock found when trying to get lock`（MySQL `1213` / SQLState `40001`）在状态写
  事务中抛出，同样触发 `FatalCaptureExitReason`。
- **根因**：Capture 回调、GC、分区维护并发写同一状态库，InnoDB 锁反转是**瞬态**结果，但代码
  把它当不可恢复错误。
- **修复**：`MySQLCaptureStore.tx` 对 `1213/40001` 做最多 4 次退避重试，事务整体原子重放。
- **文件**：[`MySQLCaptureStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala)

### 5.4 目标表归属不清：`target_owner_conflict`

- **现象**：取消任务并 DROP 目标表后重新订阅，报
  `target already belongs to another initialization`。
- **根因**：`pekko_bootstrap_targets` 的归属行在任务取消 / 目标表重建后仍残留，新 bootstrap
  无法认领。
- **现状**：本次通过清理归属行绕过（脚本已固化在
  [`reset_pair.sh`](../../../support/benchmark/live/reset_pair.sh)）；建议后续把"取消任务"与
  "目标表 DROP"接入自动释放。

> **共性风险**：单条 binlog 连接承载全部表，任何一处未分类的异常都会升级为全局不可用。
> 建议统一收敛为 `recoverable / transient / fatal` 三分类，只有真正的证据损坏才允许 fatal。

---

## 5b. 全面同口径复测（2026-12-09 第四轮，两臂均为新数据）

§4 的对比混用了不同时段的数据（Pekko 侧是修复前、Flink 侧是旧栈）。本节把**两臂全部重测**，条件完全一致。

### 5b.1 条件

| 项 | 值 |
| :--- | :--- |
| cgroup | 每 Pod `cpu 1 / memory 1Gi` |
| Pekko 拓扑 | 2 capture + 2 worker = 4 Pod（`bench-76` / `bench-77`） |
| Flink 拓扑 | 1 JM + 2 TM = 3 Pod，TM 各 4 slots |
| 计数 | 仅 `id ∈ [base, base+rows)`，排除预热残留 |
| 目标库 | 两臂共用 `1 CPU` MySQL，`innodb_buffer_pool_size = 128 MB` |

### 5b.2 结果

| 场景 | Pekko | Flink | Pekko/Flink |
| :--- | ---: | ---: | ---: |
| 128k 快照，Flink `parallelism=1` | **10.81 s / 11,839 rows/s** | 28.27 s / 4,527 rows/s | **2.62×** |
| 128k 快照，Flink `parallelism=2` | 同上 | 17.86 s / 7,168 rows/s | 1.65× |
| **128k 快照，Flink `parallelism=4`** | 同上 | 12.52 s / 10,226 rows/s | **1.16×** |
| 4,995 行突发（37×135，间隔 5 ms） | 1,873 rows/s，P50 `971` / P95 `1,435` | **2,600 rows/s**，P50 `599` / P95 `1,414` | 0.72× |
| **19,980 行压力（148×135，无间隔）** | 3,187 rows/s，P50 `1,787` / **P95 `4,204`** | **3,865 rows/s**，P50 `1,769` / P95 `4,340` | **0.82×** |
| 常驻内存峰值 | **1,572 MiB / 4 Pod** | **920 MiB / 3 Pod** | 1.71× |

### 5b.3 三条必须写清的更正

1. **「快照快 3 倍」不成立。** 那个数字是拿 Pekko（2 worker 并行）对 Flink `parallelism=1`（串行）得来的。把 Flink 提到 `parallelism=4` 后，Pekko 只领先 **1.16×**，且 Flink 的**首行时间反而更快**（8.59 s vs 9.88 s）——Pekko 的优势在尾段收敛（0.93 s vs 3.93 s）。
2. **压力场景的延迟已经打平。** P50 `1,787` vs `1,769` ms（1.01×），**P95 Pekko 反而更好**（4,204 vs 4,340 ms）。唯一差距是吞吐 `1.21×`，来源是收敛慢 1.1 s。
3. **突发场景 Flink 仍明显胜出**（吞吐 1.39×、P50 1.62×），但 **P95 打平**（1,435 vs 1,414 ms）。尾延迟相同而中位差 1.62×，说明 Pekko 是**每批稳定多花一点**，不是偶发卡顿——与「每批多付一次账本写入 + 一次 `L` 落盘」的设计一致。

### 5b.4 与自己相比

| 场景 | 修复前 | 修复后 | 提升 |
| :--- | ---: | ---: | ---: |
| 4,995 行突发 | 589 rows/s，P50 `2,330` | **1,873**，P50 `971` | **3.18×**，延迟降至 42% |
| 19,980 行压力 | 1,085 rows/s，P50 `9,621` | **3,187**，P50 `1,787` | **2.94×**，延迟降至 19% |

### 5b.5 仍未覆盖

- 快照每个配置只测 1 次，`1.16×` 与噪声同量级，需 3 次重复才能定论。
- **Pekko 的主场完全没测**：多表（200~1,000 张）、单表毒丸 DDL、Capture `SIGKILL`。「反压解耦、`0%` 连坐、亚秒级接管」这三条本轮一条都没验证。
- Flink 只用 3 Pod / 8 slots，加 TM 还能再推高。

---

## 5c. 隔离性与运维成本实测（2026-12-09，`support/benchmark/live/chaos/`）

§5b 只覆盖了吐吞。Pekko 真正的主张（故障隔离、接管、冷表、加表）本轮也补测了，结果有三处与仓库旧口径不一致。

### 5c.0 四倍资源对照：`33.9 s` 不是资源饥饿

`542 ms` 与 `~320 ms` 这两个旧数字在两节点、每 Pod `cpu 1 / 1 GiB` 的 footprint 上都不复现（前者口径已在 §5c.3 定位）。第一反应是「容器太小」，
所以做了一次单变量对照：**拓扑不变**（2 Capture + 2 Worker，同一目标库、同一脚本），只把每 Pod 限额从
`cpu 1 / 1 GiB` 提到 `cpu 4 / 4 GiB`。

| 实验 | `cpu 1 / 1 GiB` | `cpu 4 / 4 GiB` | 结论 |
| :--- | ---: | ---: | :--- |
| 捕获 `SIGKILL` 端到端追平 | `33.9 s` | **`33.0 s`** | 不变（噪声内） |
| 动态加表到首行（中位） | `3,604 ms` | **`3,405 ms`** | 不变（噪声内） |

`requests` 保持 `250m / 512Mi`（提高 `requests` 会让 Pod 因 `Insufficient cpu` 无法调度——这条本身也是有用的部署知识）。

**所以旧数字与实测的差距不是 CPU/内存不足**。剩下两种解释：（i）旧口径只统计**租约交接**那一刻，不含消费者重新准入与
位点重放；（ii）原始测量确实在不同拓扑上完成（例如备用副本已预热且不含新建 Pod 的调度延迟）。本文据此把端到端接管
表述为「`30 s` 量级」，不再宣称亚秒；`542 ms` 的口径已另行定位见 §5c.3，`~320 ms` 仍待重新定义。

### 5c.1 可行容量（先测再下结论）

| 项 | 实测 |
| :--- | :--- |
| 出厂默认 `snapshot-steps=2` / `tail-steps=2` | 每 worker 节点最多 4 个表步骤；注 21 张表后只有 9 张 `CAPTURE_READY`、**0 张被调度** |
| 提到 `16 + 16` 后 | **6 张并发**可达 `STREAMING`（实测 `6/6`，`21 s`） |

> 所以下文毒丸与冷表都只能在 N=6 这个天花板下测，无法复现论文里的 20 张健康表 / 1 万张冷表。

### 5c.2 毒丸 DDL：隔离性成立（0% 连坐）

5 张健康表 + 1 张毒丸表全部 `STREAMING` 后，对毒丸表投 `DROP COLUMN payload`（目标仍声明 `payload NOT NULL`）：

| 指标 | 结果 |
| :--- | :--- |
| 毒丸表相位 | `STREAMING` → **`PAUSED`，首个轮询窗口 `t+25 s`** |
| 健康表写入 | 持续增长：目标行数 **`50` → `175`** |
| 健康表相位 | **`5/5` 仍 `STREAMING`** |
| Worker 重启 | **`0` / `0`** |

**结论：单表故障零连坐这条成立**。但有两个陷阱：

1. **窄化 DDL 不是毒丸。** `MODIFY payload VARCHAR(4)` 不会产生违规行——超长写入在**源端**就被拒，binlog 里根本没有事件。必须删列或加 `NOT NULL` 无默认值列才能真致命。
2. 失效识别不是瞬时：本次 `DROP COLUMN` 在 `t+20 s` 仍为 `STREAMING`、`t+25 s` 才 `PAUSED`，即终止延迟处于“秒级十位数”量级。它不影响隔离性结论（健康表全程未受影响），但不能引来当“立即 Fail-Closed”。

### 5c.3 接管的两个口径：`3.57 s`（binlog 接管）与 `33.9 s`（端到端追平）

`542 ms` 这个数字一直带着一个误解：它测的不是「强杀之后目标表追平」。查 `aabd46e`（2026-12-04，该数字首次出现的提交，只改文档、无配套脚本）的原文：

> 双副本 Capture Pod 常驻热备（主 `351Mi` / 备 `252Mi`），实测**滚动切换 Binlog 接管**仅 `542ms`

所以它测的是 **优雅 `SIGTERM` 滚动升级 → 备用副本拿到 binlog 流所有权**。两件事都不包含：`SIGKILL`、目标表追平。为此补了 `t2b_rolling_takeover.sh` 按原口径重测，判定点用捕获端自己的日志行 `CDC capture owner recovered after source lock release`：

| 口径 | 触发 | 停止计时于 | 实测 |
| :--- | :--- | :--- | ---: |
| `t2b_rolling_takeover.sh` | `SIGTERM`（正常滚动） | 捕获端日志宣告拿到源锁 | **`1,857 ms` 中位**（n=5：`1,612 / 1,784 / 1,857 / 2,777 / 27,770`；修复前 `3,570 ms`） |
| `t2_sigkill.sh` | `SIGKILL`（`--grace-period=0 --force`） | 目标表行数追平 | **`33.9 s`** |

**为什么原口径也是 `3.5 s` 而非 `542 ms`**：交接不是事件驱动，而是轮询。以下解释针对 `3a6d599` 的 sharded 设计（`CaptureDomainSharding` 已在 `0a73d65` 被 `LocalCaptureDomains` 取代，本节的三个定时器随之下线；新设计的接管数字见 `support/benchmark/live/chaos/results/2026-12-09-local-election.log`）。`CaptureDomainSharding` 当时用 `HeartbeatTick` 每 `1 s` 检查一次（`:68`），租约仍被占用时走 `ActivationCompleted(false)` 分支起一个**单次 `2 s`** 的 `RetryAcquire`（`:122`），`ActivationFailure` 则 `3 s`（`:130`）。备用副本几乎总会先撞上「租约还忙」，白等 2 秒——这就是每个样本里那 ~2 s 的来源。`542 ms` 只有 1 秒心跳恰好落在锁释放之后才可能，是**单次乐观采样**。

**两个口径之间约 `10x` 的差额**是消费者重新准入 + 停机期间写入经 `L` 重放，不是切换成本。

**该缺陷已修复并复测。** 交接延迟由三个 2 秒量级定时项叠加：心跳 1 秒、租约忙时单次 2 秒 `RetryAcquire`，以及主导项——单例选举后 activator 等 2 秒才发第一个 `EnsureActive`（实测占 3.49 秒中的 2.03 秒）。修复：`HandoffRetryPolicy` 让租约忙时以 **200 ms** 重试、上限 15 次（约 3 秒）后回落 2 秒稳态；activator 首次 reconcile 2 秒 → **200 ms**。复测中位 **`1,857 ms`**，除一个离群外均低于 `2.8 s`（修复前最低 `2.97 s`）。

离群 `27,770 ms` 不属于租约重试：它发生在 Pod 刚成为 owner 后 7 秒，滚动升级的成员视图未稳定，死节点未干净 leave，只能等 SBR（`keep-majority`、`stable-after = 20s`）。这是独立缺陷——偶数成员时 `keep-majority` 无法 down 单个故障，两节点应使用 `keep-oldest`。本轮未改，因其会改变所有规模的 downing 语义。

### 5c.3b `SIGKILL` 端到端那一组（原始记录）

强杀持有租约的 capture Pod（`--grace-period=0 --force`，连写不断）：

| 指标 | 实测 | 旧声称 |
| :--- | ---: | ---: |
| 端到端追平 | **`33.9 s`**（4 CPU 复测 `33.0 s`） | `542 ms` |
| 数据丢失 | 无（`40/40`） | — |
| 任务相位 | 恢复后 `STREAMING` | — |

数据不丢，但端到端是**秒级**而非毫秒级。`542 ms` 与这一组不是同一个量，二者不可直接相除。

### 5c.4 动态加表到首行：`3.6 s`，不是 `320 ms`

5 次独立加表，从 `POST /batch` 到目标表出现首行：

```
3299 / 3335 / 3604 / 4482 / 4489 ms   → 中位 3,604 ms
```

是旧口径 `320 ms` 的约 **11 倍**。差距可能来自「从已热连接激活」与「从零建订阅 + 快照 + 绑定」的口径不同，但**运维可见的实际代价是 3.6 秒**。

### 5c.5 另发现三个环境/内核问题

| # | 问题 | 现象 |
| :--- | :--- | :--- |
| 1 | **日志 GC 后无法重订阅** | consumer 行指向已回收的 frame → `capture proof references a missing frame` → 订阅被静默 defer（`capture_readiness` 永远 `UNKNOWN`，worker 不调任务）。实测 82 行 consumer 中 **68 行**处于该状态 |
| 2 | **只滚动 worker 会死锁集群单例** | 后继节点持续向已死节点地址发 `HandOverToMe`，直到连 capture 一起重启才恢复调度 |
| 3 | **重启后可观测性缺口** | `cdc_worker_active_entities` 在有多个表 `STREAMING` 时仍报 `0`/`1`，与实际活跃表数不符 |

第 1 条对运维影响最大：表现上像「订阅卡住」，实际需要手工清 consumer 行：

```sql
DELETE c FROM pekko_capture_consumers_v1 c
LEFT JOIN pekko_capture_log l ON l.capture_id = c.capture_id AND l.seq = c.journal_floor
WHERE l.seq IS NULL;
```

---

## 6. 结论与下一步

**可以直接写进论文的结论**

1. 两臂同口径复测（§5b，均为新数据）的结果：**突发场景 Flink 快 `1.39×`、P50 低 `1.62×`**；**持续压力场景两者延迟已打平（P50 `1.01×`、P95 Pekko 反而略有），吞吐 Flink 领先 `1.21×`**。
2. **快照不再宣称「快 3 倍」**。Pekko 对 Flink `parallelism=1` 是 `2.62×`，但提到 `parallelism=4` 后只有 **`1.16×`**，且 Flink 首行更快；Pekko 的优势在尾段收敛（`0.93 s` vs `3.93 s`）。旧记录的 `3.06×` 是并行度不对等造成的。
3. Pekko 修复后相比自己：突发 `589 → 1,873`（`3.18×`）、压力 `1,085 → 3,187`（`2.94×`），P50 延迟分别降至 `42%` 与 `19%`。四个内核缺陷的修复（其中两个此前会直接导致整个 Capture 不可用）仍是本轮最大产出。
4. 常驻内存：Pekko `1,572 MiB / 4 Pod` vs Flink `920 MiB / 3 Pod`（`1.71×`）。「内存低 45%~78%」只对含 Paimon 的大规格 Flink 成立，**在最小三 Pod 配置下 Pekko 反而更贵**。
5. 单表吞吐的可观测性已产品化：13 个提交阶段 + `finalize` + 账本保留期状态均以常开 Prometheus 指标输出。**这一条比数字更重要**——前三轮的所有错設假设都是因为缺它才产生的。
6. 单表吞吐受**账本表总字节数**支配，而账本表之所以无限增长是因为**保留期被数据库触发器拦住且代码把异常吞了**。修复三项后：大账本（48.8 万行）`1,363 rows/s`，账本在几万行内时 `2,640 ~ 3,429`。
7. `SubSpan` 四路并行是必需的，不是开销：`K=4` = `3,002` vs `K=1` = `1,250`。

**不能写进论文的结论**

- 任何"内存低 45%~78%"的普遍化表述；
- 任何"`2,448 rows/s` 是当前单表上限"的表述；
- 任何把 128k 快照优势直接归因于架构的表述；
- 任何「账本 `SELECT` 是主因」的表述 —— 已被 §4d.2 推翻；
- 任何「账本 `fsync` 是主因」或「`SubSpan` 零收益」的表述 —— 已被 §4e.2 推翻；
- 任何「账本成本 = 常量 `1.1 ms/行`」的表述 —— 已被 §4f.5 推翻（这是大账本下的现象）；
- 任何「双峰纯属宿主噪声」的表述 —— 已被 §4f.5 推翻（至少一半来自账本增长）。

**已知卡点（第三轮后）**

| # | 卡点 | 现状 | 影响 |
| :--- | :--- | :--- | :--- |
| 1 | 目标 MySQL = 控制库，`cpu 1 / 1Gi` / `buffer_pool 128 MB`，与共享日志 `L`、各表 `J` 共用缓存 | 已量化 + 交付隔离清单 `target-mysql.yaml`；现场未切 | 账本能命中多少缓存直接决定吞吐，而与 `L`/`J` 的竞争无法在应用侧消除 |
| 2 | 账本主键是随机 SHA-256，大表下每行一次随机页读 | **已定位**：同表同 277 行，顺序键 `12 ms` vs 随机键 `205 ms`（`17x`）。缓解措施已落地（保留期）；根治需改主键形态或稳态跳过账本 | 大账本时直接吃掉一段的大半时间 |
| 3 | 保留期配置无效（触发器拦住 DELETE，异常被吞） | **已修**：有界排空 + 拒绝可见（WARN + `cdc_ledger_trim_failed_total`）+ 迁移脚本 | 730,405 行 / 1.35 GB 积压不再可能静默发生 |
| 4 | 阶段无可观测性 | **已修**：常开 Prometheus 阶段指标 + 账本增长指标 | 可直接从 `/metrics` 读到任一阶段 P50/P95/P99 与 `cdc_ledger_rows` |
| 5 | `TABLE_ALREADY_SUBSCRIBED` 阻止同表重测 | **已修**：回收死亡注册残留 + 后继任务自愈回表 | 同表可重复注册/重测 |
| 6 | 小账本下仍有 `2x` 量级的残留吞吐波动 | **未解释** | `2,789 / 1,643 / 3,429` 三个点跨度很大，尚不能归因到单一变量 |

**下一步实验（按性价比排序）**

1. **保留期常态化验证**：把 `ledger-retention-minutes` 设成能在一个会话内生效的值（如 `5`），连续跑 10 次，看 `cdc_ledger_rows` 是否稳定在几千行、吞吐是否也稳定——这一条同时能回答卡点 #6。
2. `K = 8` 重跑同一突发，确认 `Λ ≈ K / t_ledger` 是否继续成立。
3. 稳态跳过账本（用已 ACK 的 seq 水位判幂等）：唯一能把随机主键写入从热路径拿掉的改法。
4. 把目标库换成不与其他负载共享的独立实例（`target-mysql.yaml`），并单独调大 `innodb_buffer_pool_size`。
5. Flink 用 `parallelism = 2 / 4` 重跑快照与压力，得到同并行度的公平对比。
6. 补 Pekko 主场：200~1,000 张表 + 单表毒丸 DDL + Capture `SIGKILL`。

---

## 7. 原始数据

| 文件 | 内容 |
| :--- | :--- |
| [`results-2026-12-09/summary.json`](../../../support/benchmark/live/results-2026-12-09/summary.json) | 全部有效数字的结构化汇总（含出处） |
| `results-2026-12-09/burst5kA.json` / `burst5kB.json` | 4,995 行突发（Pekko / Flink） |
| `results-2026-12-09/fixPOST_r1..r3.json` | 仅 P0-1（乐观账本认领），`bench-69` |
| `results-2026-12-09/d70_D1.json` / `d70_D2.json` / `d70_D3.json` | 段级 A/B：D1 索引在、D2 索引删除、D3 证据改 64 B 摘要 |
| `results-2026-12-09/fixP71_r1..r3.json` | 两项修复全开的三次重复（`bench-71`） |
| `results-2026-12-09/ph_k4b.json` / `ph_k4c.json` / `ph_k1.json` | 常开阶段指标的 A/B：`K=4` 两次（`2,751` / `3,002`）vs `K=1`（`1,250`） |
| `results-2026-12-09/ph_big.json` | 账本 48.8 万行时的对照（`1,363`） |
| `results-2026-12-09/ph_small.json` / `ph_small2.json` / `ph_small3.json` | 账本压小后的三次重复（`2,789` / `1,643` / `3,429`） |
| `results-2026-12-09/ph_live.json` | 部署后的实测（`2,640`，当时账本 60,075 行、`overdue = 0`） |
| `support/benchmark/live/ledger-insert-probe.md` | 四个 JDBC 隔离探针的源码与原始输出 |
| `results-2026-12-09/finalA_stress.json` / `finalB_stress.json` | 19,980 行压力（Pekko / Flink） |
| `results-2026-12-09/armB_snapshot.json` | 128k 快照（Flink） |
| [`support/benchmark/live/`](../../../support/benchmark/live/README.md) | 可复现脚本与测量契约 |
