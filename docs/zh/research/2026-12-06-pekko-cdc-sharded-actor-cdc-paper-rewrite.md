---
title: "Pekko CDC：基于共享日志与分片 Actor 的常驻多表变更捕获"
subtitle: "Per-Table Cutover and Recovery over a Shared Change Log"
author: "许小团（Xuxiaotuan / xuyinyin）"
label: paper
status: "重写定稿（含 2026-12-14 单核/双核等资源对比与千表冷唤醒闭环实证）"
implementation_reference: "pekko-reference @ ed8a9ae"
---

# Pekko CDC：基于共享日志与分片 Actor 的常驻多表变更捕获

**Pekko CDC: Per-Table Cutover and Recovery over a Shared Change Log**

**作者：**许小团（Xuxiaotuan / xuyinyin）

## 摘要

常驻多表变更数据捕获（CDC）面临一个粒度冲突：MySQL 为整台实例提供一条 Binlog，但上线、暂停和恢复往往只涉及其中一张表。Pekko CDC 将两种粒度分开：每个 MySQL 捕获域由单个活跃读者写入持久共享日志，订阅表由独立的分片 Actor 编排快照、回放和增量应用。本文证明，在源变更覆盖完整、目标独占且写入符合逐键重置语义的条件下，即使切片在不同时间读取，回放起止围栏之间的完整行镜像与删除仍能使目标收敛到同一切点。本文还区分两条恢复因果链：捕获端在日志持久化后确认源位点；消费端在目标提交后记录表级进度，再投影消费水位。两条链均不要求跨表全局检查点，但共享捕获与存储仍构成共同故障域。

在 2026 年 12 月 12 日的同节点部署对照中，128,000 行从任务提交到目标齐行的中位数为 Pekko CDC 3.582 秒、Flink CDC 在并行度 4 时 12.788 秒（两套部署集群总限额不同，衡量建流体验而非纯扫描速度）；在 2026 年 12 月 14 日的本地等总资源单表突发复测（五组各三轮交替，共 30 次运行双端 25,001 行 SHA-256 全部一致）中，每臂 3 × 1 CPU / 1.5 GiB 单核约束下未做热路径收敛前 Flink CDC 吞吐中位数为 9,655.12 行/秒（P95 756 ms），是 Pekko CDC 1,113.44 行/秒（P95 16,093 ms）的 8.67 倍；经事务跨界攒批、Journal/ACK 合并、多行 `INSERT VALUES` / `DELETE IN` 显式编译、`SubSpan` + `pipelineWindow` 单次解析流水线、Capture 原生压缩器复用、Logback `TurboFilter` 禁用级短路及单回调 `appendBatchAndCover` 单事务原子合并四轮无损收敛后，单核中位吞吐累计提升 144.8% 至 2,725.55 行/秒（P95 6,350 ms，最优轮 5,841 ms，倍数差距 3.82 倍）；保持每容器 1.5 GiB 内存不变并将两侧引擎同步扩展至 3 × 2 CPU 双核等总资源（Flink 同步放开 `numberOfTaskSlots = 2` 与 `parallelism = 2`）后，Pekko CDC 吞吐中位数再提升 49.3% 至 4,068.55 行/秒（单轮最高 4,362.08 行/秒，P95 降至 3,371 ms、最优 3,267 ms），而单连接顺序解码 Binlog 的 Flink CDC 为 11,670.82 行/秒（P95 558 ms），单表短突发差距收敛至中位 2.87 倍（配对轮最低 2.60 倍，且 Pekko 结束内存仍低 152 MiB），精确标定了持久共享日志与目标同事务收据在单表高吞吐突发下的固定代价。多表规模与长稳方面：原域 1,336 个历史暂停任务经新代替换后稳定维持 9,996 张表流式在线，独立域完成 10,000 张非空表分批冷启动，两域共 19,996 张在线表按逐表独立切点完成源与目标行数及摘要零差异对账；65 分钟（3,904 秒、770 轮）真实 MySQL 8.0.36 账本保留实验在跨越 60 分钟 TTL 后安全淘汰 59 条过期收据并拒绝越界迟到重放，生产目标库 `target-mysql` 亦已完成逻辑备份与在线保留迁移（13,732 条存量收据零损保留）。千表并发冷转热实验表明，未退避时约 1,200 个驻留源每秒约 2,450 次重事务空回读叠加首次推流回退，会使上限为 3 的共享日志连接池持续排队（P95 波动于 76.5–515.2 秒）。经连续空读有界指数退避、单查询无锁 MVCC 空读/重注册快查、持久前驱 `prevSubscriptionSeq` 预热、订阅表 `last_group_seq` 巡检去子查询，以及冷唤醒推流帧预注入与非阻塞 `createStreamingAsync` 异步建流（加会话级不可变元数据缓存）五阶段收敛后，在状态库还原为 2 CPU / 2 GiB 基线的条件下，2,000 个驻留活跃源的单次读耗时由 97.50 ms 降至 0.69–0.85 ms、队列等待由 569.32 ms 降至 0.07–0.13 ms，不仅已驻留千表并发写入实现 1,000/1,000 直推命中且 P50 / P95 收敛至 8.82 / 16.37 秒，未物化冷 Actor 首次千表唤醒也从 0/1,000 直推退化跃升为 1,000/1,000 直推命中（`initial` 持久回读归零），冷唤醒 P50 下降约 40% 至 21.72–23.27 秒（P95 39.38–41.23 秒）。常驻多表系统能否扩展，不仅取决于目录受理速度或 Actor 数量，更取决于共享状态库的锁竞争与读放大控制。

**关键词：**变更数据捕获；分片 Actor；增量快照；共享日志；恢复水位

### Abstract

MySQL exposes an instance-wide binary log, but a long-running CDC service must onboard, pause, and recover individual tables. Pekko CDC separates these scopes: one active MySQL reader per capture domain writes a durable shared log, while sharded per-subscription actors orchestrate snapshots, replay, and continuous apply. We prove that replaying full row images and deletes between two covered fences reconciles independently timed snapshot chunks to one source cut, provided that target mutations implement per-key resets and the target is exclusively owned. Recovery has two dependency chains: durable log coverage precedes source-offset acknowledgment; target commit precedes journal progress and its projection into consumer watermarks. Neither chain needs a cross-table checkpoint barrier, but capture and storage remain shared failure domains. Empirically, in a December 12, 2026 deployment comparison (different aggregate budgets), median submission-to-128,000-row completion was 3.582 s for Pekko CDC versus 12.788 s for Flink CDC at parallelism four; conversely, across five three-round equal-resource single-table burst suites on December 14, 2026 (30 SHA-256-verified 25,001-row runs), under 3 × 1 CPU / 1.5 GiB per engine Flink CDC initially achieved 9,655.12 rows/s (P95 756 ms) versus Pekko CDC's 1,113.44 rows/s (P95 16,093 ms, 8.67×), and after cross-transaction callback and partial-batch journal/ACK coalescing, explicit multi-row `INSERT VALUES` / `DELETE IN` compilation across `SubSpan` parse-once pipelines, thread-local native deflater reuse, disabled-level `TurboFilter` short-circuiting, and single-transaction `appendBatchAndCover` atomic fusion of `GROUP` append plus `ACK` coverage, Pekko CDC rose 144.8% to 2,725.55 rows/s median (P95 6,350 ms, 3.82× gap). Scaling both engines equally to 3 × 2 CPU / 1.5 GiB (with Flink unlocked to `numberOfTaskSlots = 2, parallelism = 2`) raised Pekko CDC another 49.3% to 4,068.55 rows/s median (4,362.08 rows/s peak, P95 halved to 3,371 ms and 3,267 ms best) against Flink's 11,670.82 rows/s (P95 558 ms), narrowing the single-table burst gap to 2.87× median (2.60× best paired round, using 152 MiB less container memory) while quantifying the irreducible cost of shared-log persistence and transactional target receipts. Across scale and longevity tests, Pekko CDC replaced 1,336 legacy paused tasks to sustain 9,996 streaming tables in the primary domain, cold-started 10,000 nonempty tables in an isolated domain, reconciled all 19,996 online tables at per-table cuts with zero row or SHA-256 mismatches, passed a 65-minute (3,904 s, 770-round) MySQL 8.0.36 ledger TTL soak that retired 59 expired receipts while rejecting late replays, and migrated the production target ledger online preserving all 13,732 existing receipts. Finally, combining bounded exponential idle-poll backoff, lock-free MVCC empty-poll/re-admission preflights, durable `prevSubscriptionSeq` warmup, narrow-column `last_group_seq` sweeps, and pre-seeded cold-wake push frames with non-blocking `createStreamingAsync` activation reduced per-read SQL service time at 2,000 resident sources from 97.50 ms to 0.69–0.85 ms (queue wait 569.32 ms to 0.07–0.13 ms on a 2 CPU / 2 GiB state DB), achieving 1,000/1,000 Artery direct-push hits for both resident 1,000-table bursts (P50 8.82 s, P95 16.37 s) and unmaterialized cold 1,000-table wake-ups (P50 reduced ~40% from 36.09–38.01 s to 21.72–23.27 s, P95 39.38–41.23 s, zero initial SQL fallback reads).

## 1. 问题：接入一张表，要不要动已经在跑的表？

假设一个 MySQL 实例已经向目标库复制数百张表。现在要接入一张大表，还要允许另一张表因不兼容 DDL 停下。可以给每张表运行独立作业，但会重复读取共享的源日志；也可以把它们放进一个作业，复用读取器，但订阅变化、恢复和资源调度便受该作业的组织方式约束。本文的问题是：**在只使用一条活跃 Binlog 连接的前提下，能否把上线、暂停和恢复的单位缩小到单张订阅表？**

Pekko CDC 在源读取器和表执行器之间引入持久共享日志。捕获端不等慢表落库才确认源位点；慢表则在保留窗口内从自己的恢复位置重读，不必为了其他表的进度跳过数据。系统为此支付一层持久化写入、路由元数据和回收协调成本。共享日志容量、数据库连接与捕获可用性并未因 Actor 分片而消失。

本文贡献有三项：

1. 给出单读者与多表独立执行的实现，说明持久路径、推送快路和表级故障隔离各自负责什么。
2. 证明异时主键切片在有界日志回放后收敛到共同切点；区分抽象表状态与真实 SQL 约束下的可执行性。
3. 将恢复拆成两条因果链，明确目标提交不确定、日志回收和证据保留的边界，并用实机结果区分受理、全量齐行、正式上线与故障后可见。

## 2. 体系结构

系统以 `captureId` 标识捕获域，以订阅 ID 和代次标识表任务。本文的协议及对照实验以 **MySQL 源和关系型目标**为主。Scala/Pekko Typed 实现有三个核心模块：`capture` 运行 Debezium、维护捕获所有权并提供管理 API；`common` 提供共享日志、进度协议和 JDBC 持久化；`worker` 托管表分片以及快照执行器。PostgreSQL 与可选 Iceberg 模块共享部分接口，但其方言和提交协议不由本文的 MySQL 路径覆盖。[模块与入口](../../guide/architecture.md#1-module-isolation--dependency-graph)

### 2.1 两条传输路径，一个重放依据

MySQL 源端主键迁移可能被 Debezium 拆成删除旧键和创建新键，甚至分到相邻回调。捕获器把这两条记录配成一个变更组。在配对完成并被持久日志覆盖之前，持有删除半组的回调不能被确认；后续回调即使先完成，也不能越过未覆盖的回调前缀。[捕获端前缀确认](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala#L386)

共享日志序号覆盖整个捕获域，对某个订阅并不稠密。例如一张表的合法序列是 `100 → 105 → 108`，仅看到 `108 > 100` 无法判断中间是否漏了本表记录。推送帧携带该订阅的前驱 `prevSubscriptionSeq`。Worker 只采用与当前序号衔接的推送前缀；若不能从队列继续，就回到 `L` 顺序读取。Artery 因此是延迟和读负载优化，不是持久交付承诺。这里的“免查日志”指命中快路时不用读取日志行，不包含元数据查询、进度写入和目标事务。[快慢路径实现](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala)

### 2.2 表级执行的隔离边界

`TableActor` 管理订阅的生命周期和异步执行；快照任务可交给独立的切片执行器。单表遇到已分类的非兼容 DDL 时可转入 `PAUSED`，不要求对其他表做全局回滚。空闲钝化可以释放该表的 Actor 实例和流图，不会抹掉目录元数据、持久进度或共享缓存中的条目。本文不声称常驻系统中每张冷表占用严格为零，也不承诺固定唤醒延迟。

表级故障和捕获域故障是两类事件。捕获读者失效、共享日志不可用或状态库连接耗尽时，多张表仍可能停顿。所有权探测也不等于数据接管：拿到租约后，新读者还需启动引擎、恢复位置并重新交付。对外恢复应另计从故障到新提交行可见的时间。

## 3. 快照与有界回放

### 3.1 协议与假设

设 `B` 为订阅生效的起点围栏，`F` 为快照后的终点围栏；二者都是写入源端控制表并在共享日志中确认覆盖的边界。令 $S(p)(k)$ 表示源键 $k$ 在提交切点 $p$ 的整行，缺失记作 $\bot$。设 $I_k$ 为 $(B,F]$ 内所有影响 $k$ 的操作，包括主键迁移的移出端与移入端。

1. **封闭起点。** 等 `B` 在共享日志中确认，再读取冻结主键上界 $U$、规划不重叠的区间。对于观测 $U$，只要求它不漏掉区间内始终存在的键；`B` 后插入到 $U$ 之外的键也由日志负责。
2. **执行切片。** 每个主键区间在自己的 MySQL 一致性读视图中分页读取，直接写入目标。不同切片不共享读视图。失败后的新事务不能拿旧事务的页游标当作同一视图；重新执行应以可验证的计划、目标所有权和封存状态为准。
3. **封闭终点。** 等基线写入完成后写入 `F`，确认日志覆盖；禁止旧快照写者在回放阶段覆盖目标。
4. **有界追平。** 按订阅的有效顺序重放 $(B,F]$。确认有限区间已消费并完成目标激活后进入 `STREAMING`。

证明要求：源采用可解释为提交序列的 `ROW/FULL` 行日志，谱系不变，所有相关变更均被路由入 `L`；切片在 `B` 之后、`F` 之前观察到各自的合法源状态，持久快照结果与已认可的切片计划一致；源与目标的键等价关系一致，目标起点为空，且不接受外部写入。给定固定 schema 或已经证明语义等价的投影，目标每次删除或整行写入必须成功并实现声明的状态变换；不能把任意在线 DDL、跨键约束或有副作用的 SQL 包进这个假设。

### 3.2 定理：右覆盖收敛

**定理 1。** 满足上述条件且有界回放完成时，对所有键 $k$，有 $T_{\mathrm{final}}(k)=S(F)(k)$。

**证明。** 固定任意键 $k$。若 $I_k$ 为空，$k$ 在整个区间里状态不变。如果它存在，读取 $U$ 时它就存在，故其所属切片必能读出 $S(F)(k)$；如果它不存在，空目标和切片均不会引入该键。如果 $I_k$ 非空，取对 $k$ 的最后一次操作：删除将它重置为 $\bot$，整行写入将它重置为完整后像。两种结果都与快照读到什么无关，并分别等于 $S(F)(k)$。因此结论对所有键成立。∎

这一定理给出的不是快照期的事件历史等价。比如源键从 `x` 迁到 `y`，一个切片在迁移前读到 `x`，另一个切片在迁移后读到 `y`，目标基线可以同时含两行。回放必须保留对 `x` 的删除，不能用“只保留扫描结果”或不区分阶段的事件抵消代替。同样，如果没有先建立 `B`，跨连接从 `pk > lastKey` 续扫时，插到游标左边的新行可能既不在旧读视图里，也不会被新的分页谓词或后续日志覆盖。

### 3.3 从抽象操作到实际 SQL

以二级唯一列 `u` 为例。源端可先将 `(id=1,u=a)` 改为 `(1,b)`，再写 `(2,a)`；异时扫描可能在目标基线中已经得到 `(1,b)` 和 `(2,a)`。若较早的回放事件要先写回 `(1,a)`，它与目标上的 `(2,a)` 冲突。MySQL 的 `ON DUPLICATE KEY UPDATE` 还可能按二级唯一键识别冲突行，而不是按源主键执行重置。串行化只能固定顺序，不能消除这种冲突。因此，**逐键收敛定理不等于带任意二级唯一约束的快照回放协议已获证明**。结论同样不扩展到未协调 DDL、触发器外部副作用或跨表事务可见性。

实现中，快速主键路径按单切片建立只读事务，应用侧按页处理；目标直写复用单个切片事务，并以计划版本、封存和激活状态约束迟到写者。对 $P$ 个同时执行的切片、每页最多 $q$ 行，**应用层行数据缓冲**按 $O(Pq)$ 计；若度量字节，还要乘行宽。这不包括分片计划、JDBC 驱动缓冲、数据库事务状态或 JVM 固定开销，也不是总堆的实测上界。常规 `LOW/HIGH` 窗口折叠和 PostgreSQL CTID 路径有不同前提，不套用此实现结论。[扫描实现](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala#L346) · [计划与封存](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala#L37) · [目标直写](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala#L410)

## 4. 两条因果链：不依赖跨表检查点的恢复

| 符号 | 持久证据 | 它回答的问题 |
| --- | --- | --- |
| `D` | 源连接器的恢复位点 | 重启源读者从哪里继续？ |
| `L` | 共享日志、捕获覆盖证据和消费进度 | 哪些事件可重放，哪些历史仍须保留？ |
| `J` | 单表恢复 Journal | Worker 应从哪个已确认位置恢复？ |
| `T` | 目标业务行、组收据及所有权记录 | 该组是否已在这个目标事务域生效？ |

这四类证据不是一个批次依次经过的四个提交点。两条路径分别是：

- **捕获侧：`L` 追加与连续覆盖 → `D` 确认。** 只有完全被持久证据覆盖的回调前缀可交给连接器确认。`D` 的推进不等待 Worker，也不等待任何一张目标表。
- **消费侧：读 `L` → `T` 提交 → `J` 推进 → 投影消费进度到 `L`。** 目标事务先成功，才允许记录跳过该批的恢复位置。进度合并允许 `J` 暂时落后于 `T`，不能反过来。并行应用时，推进的是已经完成的连续前缀，不是任意成功桶的最大序号。

### 4.1 目标提交结果未知时能保证什么

**命题 2。** 对目标端的一个变更组，假定重放能找回同一组、组身份及证据稳定，且目标本地事务将业务 DML 与组收据原子提交。若目标继续独占，不存在越过安全回放边界的迟到写入，且所需收据未被回收，则提交结果未知后的重试不会让该组的目标事务副作用重复提交。

证明分两种情况。如果首次事务未提交，业务行与收据都没有生效，重试可重新认领并写入。如果首次事务实际提交但回包丢失，重试读到匹配的收据，跳过该组的 DML；证据不匹配应停止，而非当成正常重复。如果一批被拆成多个桶且只提交了一部分，逐个判断各桶内的组，仍只补未提交的部分。该命题只覆盖这个本地事务内的效果；不承诺跨表原子可见、任意外部副作用的恰好一次，以及持续故障下的有限时间恢复。[MySQL 目标提交](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala)

| 中断位置 | 恢复依赖 |
| --- | --- |
| 捕获日志已追加，源位点尚未确认 | 源端可能重送；依赖稳定组身份与覆盖验证继续确认 |
| 目标提交前，或目标提交结果未知 | 从旧 `J` 重放，以目标收据区分已提交和未提交 |
| `T` 已提交，`J` 尚未持久化 | 允许重放窗口变大，不允许用内存游标跳过事件 |
| `J` 已持久化，消费进度尚未投影 | 从 `J` 恢复；进度投影可落后，不得因此提前删除日志 |
| 所有权切换时旧执行者迟到 | 需要独立的所有权、代次和恢复版本校验；Actor 邮箱串行不等于数据库写入已被隔离 |

### 4.2 回收：恢复证据的另一半

协议有两项独立的保留义务。第一，`L` 不能删掉合法恢复仍需重读的日志。第二，`T` 不能删掉合法重放仍需查重的收据。收据年龄本身不足以证明安全：若某表停跑超过 TTL，旧批仍可能被合法重放。MySQL 的新收据清理同时检查年龄和受保护的回放下界；缺少位置的收据不据此删除。停表超出保留窗口时，需要明确的暂停、拒绝或重新初始化策略，不能用略过缺失日志来维持“在线”。

当前实现的普通确认推进 `observed_floor`；单独的 Journal 收据核验检查精确进度及是否已有更新事件，再推进 `journal_floor`。**实际分区回收上界读取 `observed_floor`**，并结合捕获锚点、订阅状态和日志头部边界。因而不能拿 `journal_floor` 路径的 `LIMIT 2 FOR SHARE` 检查，直接替代对物理回收路径的安全论证。这里将“回收前沿不超过任何可恢复位置”列为应验证的不变量，而不是由命题 2 推出的结论。[消费水位](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala#L151) · [分区回收上界](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala#L204)

实现先归档需要长留的控制帧，再删除已封存的旧 `RANGE(seq)` 分区，避免逐行删除整个旧分区。该优化省去按旧日志行执行 `DELETE` 的成本，不意味着整次回收耗时严格为常数；控制帧归档、分区数量、元数据锁和存储实现都会影响耗时。ACK 折叠锚点减少长历史重启时的回溯，也不等于目录发现、引擎启动或全部表恢复是常数时间。

针对目标端收据表 `T` 的保留边界，2026 年 12 月 14 日在隔离的真实 MySQL 8.0.36 实例上完成了迁移兼容演练、40,000+1 行批量裁剪与 65 分钟连续保留实验（3,904 秒、770 轮，TTL 设为 60 分钟）。每轮在同一目标事务内校验回放下界、写入组收据与位置映射、单调推进 `scope_floor`，并注入一次越过已发布下界的迟到重放断言其被 `overlaps retired` 拒绝后回滚，随后执行 `trimExpiredGroupLedger`。在 `elapsed < 3,599` 秒区间内淘汰行数为 0；跨过 60 分钟阈值后共线性淘汰 59 条已过期且已被下界覆盖的收据，位置映射同步级联清理，而无位置旧收据、未超龄收据及超水位收据始终完整保留。该结果验证了目标收据的年龄与水位双条件回收契约；同日生产目标库 `target-mysql`（`cdc_target`）在完成 `mysqldump --single-transaction` 逻辑备份后在线执行了 `pekko-sync-cdc-group-ledger-retention.sql` 迁移，存量 13,732 条收据零损保留，`pekko_sync_cdc_ledger_floor`、`pekko_sync_cdc_ledger_positions` 及防更新触发器已在线生效。

## 5. 实证评估

### 5.1 单节点对照：建流、稳态与接管应分开

2026 年 12 月 12 日，两套系统在同一节点分时运行，共用源库和目标库。每 Pod 上限 1 CPU、1 GiB；Pekko 为 2 Capture + 2 Worker，Flink 为 1 JobManager + 2 TaskManager，因此前者集群总限额多 1 CPU、1 GiB。Flink 使用 1.20.0 与 MySQL CDC 3.6，Pekko 常规场景使用 `42f25a2`，连续接管使用修复后的 `6fe4c32`。以下是部署级对照，不是当前源码版本的结果，也不是等总资源的引擎微基准。

| 场景 | Pekko CDC | Flink CDC | 解释 |
| --- | ---: | ---: | --- |
| 128,000 行齐行，Flink `p=1` | 3.582 s | 25.438 s | 耗时中位数之比 7.10；并行度影响显著 |
| 同上，Flink `p=2` | 同一组样本 | 16.527 s | 耗时中位数之比 4.61 |
| 同上，Flink `p=4` | 3.582 s [3.003, 5.903] | 12.788 s [12.510, 13.025] | 耗时中位数之比 3.57；不是纯扫描速度 |
| 四表齐行，共 80,000 行 | 3.323 s | 14.207 s | 每侧一次，不能外推到数百张表 |
| 增量突发，4,995 行 | 2,474 行/s；P95 1,538 ms | 3,019 行/s；P95 1,099 ms | 观测结果对 Flink 有利 |
| 持续压力，19,980 行 | 3,520 行/s；P95 4,354 ms | 5,452 行/s；P95 2,862 ms | 两侧写入端速率不同，不做单因果归因 |
| 负载期 Pod 内存合计峰值 | 1,647 MiB | 1,264 MiB | 不是空闲常驻堆测量 |
| 强制删 Pod → 探针行可见 | 8.621 s [8.348, 8.690] | 2.181 s [2.164, 3.483] | 本轮 Flink 更快；不代表跨节点接管 |

快照自提交计时，到目标齐行结束，包含任务受理，不含预先完成的服务和源结构初始化；齐行与 `STREAMING` 不是同一个结束点。Pekko 快照六次，Flink 每档三次；增量和接管各侧三次。方括号表示样本最小值与最大值，不是置信区间。增量延迟从提交算起，但发送完全部事务后才启动轮询，早期样本可能被高估；持续压力写入端中位速率分别为 4,579 和 6,505 行/s。[方法与排除记录](../../../support/benchmark/live/results-2026-12-12/README.md) · [Pekko 汇总](../../../support/benchmark/live/results-2026-12-12/pekko/verified-summary.json) · [Flink 汇总](../../../support/benchmark/live/results-2026-12-12/flink/summary.json)

### 5.1.2 本地等总资源单表突发复测（2026-12-14）

5.1 节集群部署对照中 Pekko 比 Flink 多 1 CPU、1 GiB 总配额。为消除总资源不对等并隔离共享集群干扰，2026 年 12 月 14 日在单机容器环境中按严格相等的总资源进行了三轮交替串行复测（轮次顺序为 Pekko→Flink、Flink→Pekko、Pekko→Flink）。每臂引擎固定为 3 个 `amd64` 容器，各限 1 CPU、1,536 MiB（合计 3 CPU、4.5 GiB；Pekko 为 1 Capture + 2 Worker，镜像为合入非阻塞空轮询与低基数诊断指标的 `diag-88dd991223a2`；Flink 为 1 JobManager + 2 TaskManager，版本 1.20.0 + MySQL CDC 3.6.0，SQL 并行度 1），每臂另配两台隔离的源/目标 MySQL 8.0.36 `arm64` 容器（各限 2 CPU、1,536 MiB）。每轮写入 1 行种子并预热 5,000 行，静置 2 秒后连续提交 200 个源端事务（每事务 100 行，共 20,000 行突发，终态 25,001 行）。

| 引擎（等总资源 3 × 1 CPU / 1,536 MiB） | 吞吐中位数（行/s）[最小, 最大] | P95 延迟（ms） | P99 延迟（ms） | 平均 CPU（核） | 起 / 止内存快照（MiB） |
| --- | ---: | ---: | ---: | ---: | ---: |
| Pekko CDC 基线诊断版（`diag-88dd991223a2`） | 1,113.44 [980.01, 1,220.60] | 16,093 [14,743, 18,427] | 16,382 [15,002, 19,029] | 1.711 [1.676, 1.768] | 1,401 / 1,481 |
| Flink 1.20.0 + MySQL CDC 3.6.0（基线配对轮） | 9,655.12 [8,249.70, 11,838.70] | 756 [703, 1,217] | 778 [729, 1,282] | 1.022 [0.997, 1.038] | 1,697 / 1,574 |
| Pekko CDC 攒批与热路径收敛版（Wave 1+2，`8657182`） | 1,425.66 [1,392.50, 1,467.46] | 12,395 [12,241, 12,533] | 12,561 [12,336, 12,681] | 1.653 [1.604, 1.745] | 1,476 / 1,498 |
| Flink 1.20.0 + MySQL CDC 3.6.0（Wave 1+2 配对轮） | 11,340.75 [10,328.04, 12,904.43] | 579 [512, 807] | 600 [522, 860] | 0.938 [0.830, 0.947] | 1,669 / 1,683 |
| **Pekko CDC 多行批量落库与异步流水线版（Wave 3，`e2f1587`，3 × 1 CPU）** | **2,659.94 [2,122.74, 2,963.09]** | **6,448 [5,776, 8,083]** | **6,467 [5,817, 8,171]** | **1.674 [1.617, 1.743]** | **1,480 / 1,546** |
| Flink 1.20.0 + MySQL CDC 3.6.0（Wave 3 配对轮，3 × 1 CPU） | 10,095.38 [9,630.82, 12,151.99] | 801 [610, 1,066] | 972 [740, 1,253] | 0.951 [0.759, 1.038] | 1,708 / 1,709 |
| **Pekko CDC `appendBatchAndCover` 单事务原子合并版（Wave 4，3 × 1 CPU）** | **2,725.55 [2,347.17, 2,823.49]** | **6,350 [5,841, 6,870]** | **6,410 [5,869, 6,956]** | **1.645 [1.637, 1.690]** | **1,443 / 1,463** |
| Flink 1.20.0 + MySQL CDC 3.6.0（Wave 4 单核配对轮，3 × 1 CPU） | 10,417.77 [9,871.51, 11,746.78] | 996 [594, 1,039] | 1,052 [621, 1,245] | 0.910 [0.809, 0.933] | 1,566 / 1,586 |
| **Pekko CDC `appendBatchAndCover` 双核扩展对照（Wave 4，3 × 2 CPU）** | **4,068.55 [3,928.62, 4,362.08]** | **3,371 [3,267, 3,689]** | **3,394 [3,293, 3,703]** | **2.776 [2.739, 2.866]** | **1,496 / 1,559** |
| Flink 1.20.0 + MySQL CDC 3.6.0（Wave 4 双核配对轮，3 × 2 CPU，`p=2`） | 11,670.82 [11,325.01, 13,087.41] | 558 [250, 567] | 631 [608, 657] | 1.252 [1.102, 1.386] | 1,704 / 1,712 |

五组共三十次运行双端均精确收敛至 25,001 行，按主键排序的全表 SHA-256 摘要全部匹配独立预期值。在 Wave 1+2 消除普通业务事务 `BEGIN/END` 刷盘断批与小批次 Journal/ACK 绕过（`+28.0%`）以及 Wave 3 显式编译多行 `INSERT VALUES (...),(...)` / 单主键 `DELETE IN`、打通单次解析流水线与 `TurboFilter` 热路径减负的基础上，Wave 4 进一步在**不改任何表结构、不削弱任何 `source_key` 幂等去重与加密哈希链校验**的前提下，将单回调满覆盖时的 `appendBatchWithMeta`（`GROUP` 落盘）与 `coverSequence`（`ACK` 证明帧及 `frontier` 推进）原子融合为单次状态库围栏事务 `appendBatchAndCover`（每次回调少一次 `pekko_capture_readers FOR UPDATE` 加锁、两次头表 `UPDATE` 与一次 InnoDB `COMMIT` fsync，同时消除“已落 `GROUP` 未落 `ACK`”的中间崩溃窗）。在 3 × 1 CPU / 1,536 MiB 单核约束下，Pekko CDC 吞吐中位数升至 **2,725.55** 行/s（较基线 `1,113.44` 行/s 提升 **144.8%**，结束内存 `1,463` MiB 低于 Flink 的 `1,586` MiB，倍数差距 **3.82×**）。进一步在保持每容器 `1,536` MiB 内存不变的前提下将两侧引擎同步扩展至 **3 × 2 CPU**（合计 6 CPU / 4.5 GiB，源/目标 MySQL 同步放宽至 4 CPU，Flink 同步开放 `numberOfTaskSlots = 2` 与 `parallelism.default = 2`）后，Pekko 因解除单核下 Capture 与 Worker 4 条 `SubSpan` 并行通道的 CPU 争用，吞吐中位数再提升 **49.3%** 至 **4,068.55** 行/s（单轮最高 **4,362.08** 行/s，较单核初始基线累计提升 **3.65×**），P95 尾延迟近乎减半至 **3,371** ms（最优 **3,267** ms），而单连接顺序解码 Binlog 的 Flink 仅增长 12.0% 至 **11,670.82** 行/s；双核等总资源下两者的单表短突发差距收敛至 **中位 2.87×（配对轮 `r1` 仅 2.60×）**，且 Pekko 结束内存（`1,559` MiB）仍比 Flink（`1,712` MiB）低 152 MiB。剩余约 2.6–2.9 倍差距直接对应第 2 节与第 4 节的结构取舍：Flink 将 Binlog 解析后在算子内存流水线中直接批量刷入目标 JDBC；Pekko 则必须先在状态库中完成持久帧与覆盖证明写入，再由 Worker 消费并在目标事务内同写业务行、位置索引与幂等组收据。该实验仅覆盖持续数秒的单表突发，不能外推为多表隔离能力或长期稳态上限，但它明确标定了“为表级独立恢复引入持久共享日志”在单表热路径上支付的吞吐与尾延迟成本。

### 5.2 单表上线与停表：架构能力不等于每轮零停顿

**单表 DDL 隔离。** 六表实验中对一张表注入不兼容 `DROP COLUMN`。Pekko 将该表转入 `PAUSED`，Flink 被测作业的状态持续重试或切换。两侧五张健康表在相邻的 10 秒采样点上均继续增长。因此可报告表级处理方式和运维状态的区别，不能说 Flink 的健康表一定停止，也不能排除采样间隙内的短时抖动。

**动态加表。** Pekko 在原运行实例注册新订阅；本实验中的 Flink SQL 作业通过取消后重提完成同一管理目标。新表首行中位分别为 10.232 秒和 18.86 秒。五张已运行表的合计行数，按 2 秒间隔观测，最长停顿的逐轮中位为 0 和 14.2 秒。但 Pekko 有一轮观察到 24.031 秒平台并伴随 Capture 换主，原因未确定，另两轮未观测到平台。因此，“不必主动停作业就能加表”是架构性质；“加表过程从不暂停健康表”不是本轮结果。对照只涉及所配置的 Flink SQL 加表方式。[换主现场记录](../../../support/benchmark/live/results-2026-12-12/pekko/dynamic1-observation.json)

**目标库重启。** 单次保留 PVC 的目标重启中，在目标不可达期间提交了一笔含更新、删除和插入的源事务。目标恢复可达后 4.297 秒追平，最终 102 行逐列相同。这是此版本、此故障和该样本范围内的对账证据，不是全部提交不确定窗口的故障验证。[目标库重启记录](../../../support/benchmark/live/results-2026-12-12/target-restart.jsonl)

### 5.3 万表：受理不等于上线

独立实验在 `6fe4c32` 上注册 10,000 张空源表。首次尝试返回 HTTP 503，核实目录为空后重试。下表以**重试 POST** 为零点；不计首次准备、失败尝试和预先建表的时间。运行期间 Worker 副本数曾随 HPA 变化。

| 第一次观测到的阶段 | 重试提交后累计时间 |
| --- | ---: |
| API 返回创建 10,000 条目录任务 | 2.930 s |
| 第一张 `STREAMING` | 15.020 s |
| 10,000 张全部完成 `CAPTURE_READY` 绑定 | 517.916 s |
| 5,000 张 `STREAMING` | 2,209.948 s |
| 10,000 张 `STREAMING` | 3,398.319 s |

绑定与执行有重叠；全部绑定到全部上线，仍相隔约 48 分钟。这批表为空，不能用该结果推算万张非空表的扫表时间，也不能由采样把这段等待全归因于某项调度策略。全表在线后只在前 100 张表各写一行。停写后重扫 10,000 对，验证了这 100 行及剩余空表的一致性，没有验证万表并发写入。后续绑定投影与唤醒优化未在该轮运行，不能从这些数字估算优化收益。[万表验收与原始采样](2026-12-12-pekko-cdc-correctness-validation.md#合并前的万表基线)

### 5.4 万张非空表冷启动、新代恢复对账与千表冷转热瓶颈（2026-12-13 至 12-14）

为补齐 5.3 节“全空表”与“历史异常暂停表未清零”的证据缺口，2026 年 12 月 13 日至 14 日在双节点集群（`xjw`、`xxt`）上完成了两域对账与多表冷转热实测（期间状态库 `state-mysql` 临时升配至 4 CPU / 4 GiB，验收结束后已回滚至 2 CPU / 2 GiB）：

1. **原域新代替换恢复与独立域 10,000 张非空表冷启动。** 原域（镜像 `20bb1e3`）针对历史遗留暂停表执行受控新代替换（释放旧任务目标认领并注册 `recovery-20bb1e3-v1` 新代订阅），累计 1,336 对新旧任务全部闭环匹配，最终稳定维持 **9,996** 张表 `STREAMING`，仅按边界保留 2 张历史归属冲突表（`coldx_03667`、`coldx_04495`）与 2 张证据不完整冒烟表（`coldx_00547`、`coldx_00548`）处于 `PAUSED`。独立捕获域（镜像 `be5078f`）在预置每表 1 行种子数据（合计 10,000 行非空基线）后，按每批 100 张顺序注册并推进至 **10,000** 张表全部 `STREAMING`。
2. **两域 19,996 张在线表逐表切点对账。** 通过 `/api/v1/cdc-tasks/{id}/verify` 对原域全部 9,996 张在线表（9,996 个独立切点，含 100 张非空表共 100 行与 9,896 张空表）及独立域全部 10,000 张非空表（10,000 个独立切点，源与目标各 10,000 行）逐表核对行数与内容摘要，两域失败与差异均为 **0**。需注意：逐表 `/verify` 证明每张订阅表在各自受控切点上源与目标一致，不构成跨 10,000 张表的同一瞬时全局原子快照。此外，原域执行了一次受控的跨节点 Capture 正常终止交接：主节点 `xjw`（epoch 46）在请求发出后 408 ms 进入 `DRAINING`，对端节点 `xxt` 成功接管 epoch 47 且 9,996 张流式表目录完整无损；但因外部观测脚本在 `DRAINING` 后异常退出，本轮未采集到首次 `ACTIVE` 时刻与新写入端到端 RTO。
3. **百表与千表冷转热激活及状态库连接池排队。** 在独立域 10,000 张在线表上抽取不重叠表集注入单行增量写入（集群 `idle-entity.timeout = 30m`，该实验测量已驻留空闲表从写入到目标可见的尾延迟，未直接证明 Actor 钝化回收）：
   - **100 表样本**：多轮独立试验全部在窗口内完整收敛，P95 可见延迟介于 **3.77 秒至 13.93 秒**（如基线三轮 P95 分别为 8.26 s、9.20 s、13.93 s）。
   - **1,000 表样本**：暴露显著排队尾延迟。改为非阻塞定时器空轮询前，首轮 1,000 表耗时 548.2 s 收敛（P95 **515.2 s**），紧随的第二轮在 600 s 观测窗内仅 608/1,000 可见（窗口超时判失败，随后无人工干预只读复查收敛至 1,000/1,000 精确一致）。在独立 Worker 试用非阻塞空轮询与诊断指标后，重启后首轮（驻留活跃源较少）千表收敛降至 85.2 s（P95 **76.5 s**）；但在不重启连续复测、驻留活跃源升至约 1,200–1,300 个后，复测一 P95 回升至 **359.8 s**，复测二在 600 s 内仅 804/1,000 可见（随后同样只读追平至 1,000/1,000），带指标的新键样本整体可见 162.7 s（P95 **150.0 s**）。
   - **瓶颈机理与分级消融实证**：优化前（`state-mysql` 4 CPU / 4 GiB），两个连续 20 秒空闲窗口显示约 1,200 个驻留源每秒发起 **2,432–2,481 次** 空 Durable Read；每次回读在 `CaptureLogQuerySupport.readInternal` 中开启显式事务并对全局单行 `pekko_capture_readers` 加 `FOR SHARE` 锁，竞争单 Worker 上限为 **3** 的 `capture-log` 连接池（16 次采样中 13 次 `waiters=1`）；冷表重物化 `registerConsumer` 还对同一头记录加 `FOR UPDATE` 锁，而 Capture 内存 `lastPushedSeqBySub` 未命中时发出 `prevSubscriptionSeq = 0` 又迫使驻留表回退 SQL。随后在 `state-mysql` 还原为 **2 CPU / 2 GiB** 基线的独立域上，按相同 1,000 表单行事务负载进行了两阶段对照（全部 7 轮 7,000 次写入均 1,000/1,000 精确一致）：

| 阶段（`state-mysql` 2C/2G） | 轮次与驻留活跃源规模 | 试前空读速率（次/s） | 直推 / 日志轮询批数 | 单次读均值 / 队列均值（ms） | P50 / P95 / 总可见时间（s） |
| --- | --- | ---: | ---: | ---: | ---: |
| Stage 0：仅连续空读有界指数退避（`84c5538`） | R1 冷唤醒（`0 → 1,000`） | 0.0 | 0 / 1,000 | 62.15 / 118.18 | 43.80 / 51.13 / 59.66 |
| 同上 | R2 驻留背景冷唤醒（`1,000 → 2,000`） | 240.2 | 0 / 1,000 | 65.71 / 226.36 | 44.95 / 55.53 / 63.39 |
| 同上 | R3 已驻留表二次写入（`2,000` 驻留） | 459.6 | 705 / 295 | 97.50 / 569.32 | 22.82 / 37.86 / 45.20 |
| Stage 1+2：叠加无锁 MVCC 快查 + 持久 `prevSubscriptionSeq` 预热 | R1 冷唤醒（`0 → 1,000`） | 0.0 | 0 / 1,000 | 34.39 / 6.72 | 38.01 / 49.43 / 57.18 |
| 同上 | R2 驻留背景冷唤醒（`1,000 → 2,000`） | 263.7 | 0 / 1,000 | 16.83 / 9.26 | 36.09 / 44.10 / 51.95 |
| 同上 | R3 已驻留表写入（`2,000` 驻留） | 512.5 | **1,000 / 0** | **1.63 / 0.12** | **11.49 / 19.10 / 26.76** |
| 同上 | R4 重启 Capture 清空内存后写驻留表（`2,000` 驻留） | 481.8 | **1,000 / 0** | **1.03 / 0.08** | **10.67 / 18.52 / 26.37** |
| **Stage 5：叠加冷唤醒推流帧预注入 + 非阻塞 `createStreamingAsync` + 元数据缓存** | R1 冷唤醒（`0 → 1,000`） | 0.0 | **1,000 / 0** | **0.70 / 0.07** | **23.27 / 41.23 / 50.37** |
| 同上 | R2 驻留背景冷唤醒（`1,000 → 2,000`） | 250.2 | **1,000 / 0** | **0.69 / 0.09** | **21.72 / 39.38 / 50.34** |
| 同上 | R3 已驻留表写入（`2,000` 驻留） | 498.0 | **1,000 / 0** | **0.85 / 0.13** | **8.82 / 16.37 / 23.96** |

   数据清晰剥离了四层机制各自的贡献：第一，有界指数退避（Stage 0）将 1,000 驻留源空读压低约 10 倍至 `240.2 次/s`，消除了不重启连续轮次的 600 秒超时退化（P95 稳定至 55.53 秒），但 2,000 驻留源下每次重事务空读仍耗时 97.50 ms、排队 569.32 ms，导致 295 个驻留表因在途空读阻塞而错失直推；第二，单查询无锁 MVCC 空读与已准入消费者重注册快查（Stage 1）消除了空读路径上的 `pekko_capture_readers` 行锁与显式回滚事务，将 2,000 驻留源下的单次读耗时压缩约 60–95 倍至 `1.03–1.63 ms`、执行器排队压缩至 `0.08–0.12 ms`；第三，`appendBatchWithMeta` 基于共享日志与 `F/B` 围栏恢复持久 `prevSubscriptionSeq`（Stage 2）后，即使单独重启 Capture 清空全部内存状态（R4），已驻留千表仍实现 `1,000/1,000` Artery 直推命中（`gap = 0`），P95 降至 **18.52 秒**；第四，Stage 1+2 中未物化冷 Actor 首次唤醒仍出现 `0 / 1,000` 直推退化，根因在于 `TableCdcGraph.materialize` 启动流图触发首次 `onPull()` 早于 `TableActor` 将暂存（stashed）的 `PushCapturedGroups` 推入队列，迫使 1,000 张唤醒表并发发起 7 步 `CaptureReads.Initial` SQL 回读（累计耗时 385.5 秒）。在 `TableCdcGraph.materializeRecovered` 启动 `.run()` 前预注入唤醒推流帧、改用 `createStreamingAsync` 非阻塞异步恢复 `BootstrapJournal` 并缓存已验证不可变 Schema 与目标索引/账本作用域（Stage 5）后，**未物化千表冷唤醒（R1/R2）同样实现 `1,000/1,000` Artery 直推命中（`initial_hits = 0, gap = 0`）**，`capture-log` 读均值从 `16.83–34.39 ms` 降至 **`0.69–0.70 ms`**（排队 `0.07–0.09 ms`），冷唤醒 **P50 从 `36.09–38.01 s` 大幅下降约 40% 至 `21.72–23.27 s`**、P95 降至 **`39.38–41.23 s`**，2,000 驻留源下的千表写入（R3）进一步收敛至 **P50 `8.82 s` / P95 `16.37 s`**（其中源端串行提交 1,000 笔事务本身耗时 6.91 s）。此时单 Worker 冷 JVM 首次唤醒千表剩余的 ~39–41 s P95 已完全脱离共享日志争用，纯粹由每 Pod 6 并发建流许可下 1,000 个 `pekko-persistence-jdbc` 事件日志回放与万表目标库首次 `information_schema` 唯一索引探测决定（钝化后二次唤醒直接命中会话缓存）。

## 6. 与相关工作的区别

**Databus 和 Wormhole。** Databus [1] 用日志中继将源抽取和下游消费解耦；Wormhole [2] 展示将控制标记写入实际数据流的用法。Pekko CDC 采用这两个方向，把持久重放、订阅围栏和表级执行结合起来。差别不是首先发明日志中继或控制标记，而是如何将它们用于长期存在、可独立操作的表订阅。

**DBLog 和 Flink CDC。** DBLog [3] 在片段的高低水位之间继续发日志，并从快照结果剔除冲突键。Flink CDC 的 MySQL 增量快照 [4] 把读取拆分为多个 split，并在读取端处理窗口内的变更。Pekko 的快速路径将折叠推到目标：接受快照期的中间可见状态，利用统一的 $(B,F]$ 区间完成纠正。比较时，必须区分输出变更历史、切点表状态和作业恢复范围。Flink 异步屏障快照 [5] 处理流作业内的状态一致性，不自动保证任意外部写入的副作用；其实际故障行为也不能只由“有 Barrier”推断。

**Orleans 和 MillWheel。** Orleans [6] 区分逻辑实体与物理激活；本文借鉴这一点来组织按订阅寻址的执行单元。MillWheel [7] 将稳定记录身份、持久状态和重试去重一起处理；本文针对关系型目标，把防止提交不确定后重复落库的条件具体化为同事务收据与可执行的保留边界。

## 7. 局限与结论

本文不承诺跨表瞬时事务视图、无约束的在线 DDL、绝对零冷表内存或固定接管时间。定理 1 是对抽象状态变换的数学论证，命题 2 是条件化的目标事务恢复论证；两者不是对 Scala 与数据库实现的机器检验或完整故障验证。经过 2026 年 12 月 14 日的闭环实测，等总资源单表突发对比（四轮递进无损热路径优化与 `appendBatchAndCover` 单事务原子合并后，3 × 1 CPU 单核中位吞吐提升 144.8% 至 2,725.55 行/s；扩展至 3 × 2 CPU 双核等资源后中位吞吐达 4,068.55 行/s、最高 4,362.08 行/s，P95 降至 3.37 s、最优 3.27 s，与开启双并行度的 Flink CDC 差距由最初 8.67× 收窄至中位 2.87×、配对轮最低 2.60×）、万张非空表冷启动与两域 19,996 表逐表切点对账、0 行空表 `F = B` 免回环切流与非空多表 `F_BATCH` 批量围栏、订阅表 `last_group_seq` 在线迁移与窄表巡检减负、以及单实例 MySQL 65 分钟收据 TTL 淘汰与迟到重放拒绝均已获得直接代码与实测支撑。当前剩余的核心缺口集中在四处：第一，在同一运行中分别中断目标提交、Journal 持久化和 ACK 投影并叠加并发回收与迟到写者，做端到端断电故障矩阵验证；第二，用真实排序规则、二级唯一键交换与并发 DDL 检验切流边界；第三，补齐双节点跨机接管的端到端数据可见 RTO（含解除单节点绑定后的 Worker 跨机迁移）及集群 30 分钟空闲钝化实证；第四，在无锁空读、持久前驱预热、冷唤醒推流帧预注入与非阻塞异步建流已将未物化千表冷唤醒与 2,000 驻留源千表激活全部收敛至 `1,000/1,000` Artery 直推（驻留千表 P50 `8.82 s` / P95 `16.37 s`，冷 JVM 首次千表唤醒 P50 `21.7–23.3 s` / P95 `39.4–41.2 s`）的基础上，未来若需进一步压缩冷 JVM 首次建流耗时，可将万表目标唯一索引元数据与 `BootstrapJournal` 快照读取由逐表串行改为按分片批量预取。

Pekko CDC 的贡献是让**单源捕获与表级生命周期各用适合自己的协调范围**。它不消除协调：捕获仍需所有权与连续覆盖，目标仍需本地事务，回收仍需可信水位。但新增或停止一张订阅表，不再要求系统为其他表重新建立同一个全局恢复切点。

## 参考文献与复现入口

1. S. Das et al. *All Aboard the Databus! LinkedIn’s Scalable Consistent Change Data Capture Platform*. SoCC, 2012.
2. Y. Sharma et al. *Wormhole: Reliable Pub-Sub to Support Geo-Replicated Internet Services*. [NSDI, 2015](https://www.usenix.org/conference/nsdi15/technical-sessions/presentation/sharma).
3. A. Andreakis and I. Papapanagiotou. *DBLog: A Watermark Based Change-Data-Capture Framework*. [IEEE Big Data, 2020](https://arxiv.org/abs/2010.12597).
4. Apache Software Foundation. [Apache Flink CDC 3.6: MySQL CDC Connector](https://nightlies.apache.org/flink/flink-cdc-docs-release-3.6/docs/connectors/flink-sources/mysql-cdc/).
5. P. Carbone et al. *State Management in Apache Flink: Consistent Stateful Distributed Stream Processing*. [PVLDB, 2017](https://www.vldb.org/pvldb/vol10/p1718-carbone.pdf).
6. P. A. Bernstein et al. *Orleans: Distributed Virtual Actors for Programmability and Scalability*. MSR-TR-2014-41, 2014.
7. T. Akidau et al. *MillWheel: Fault-Tolerant Stream Processing at Internet Scale*. [PVLDB, 2013](https://research.google/pubs/millwheel-fault-tolerant-stream-processing-at-internet-scale/).

实现叙述以 `ed8a9ae` 为参照（协议主体承接 `a892f94` / `4b7a481`，并包含 `5892837` 无锁空读与持久前驱、`8657182` 跨事务攒批与 `F=B` / `F_BATCH`、`e2f1587` `last_group_seq` 窄表巡检与多行 `VALUES` 流水线、`d3bd216` 单回调 `appendBatchAndCover` 原子合并，以及 `ed8a9ae` 冷唤醒推流预注入与非阻塞 `createStreamingAsync` 建流）；集群部署对照（`42f25a2` / `6fe4c32`）、合并前万表空表基线（`6fe4c32`）、原域新代恢复（`20bb1e3`）、独立域万表非空冷启动（`be5078f`）及本地等总资源初始基线（`diag-88dd991223a2`）各自标注精确版本，不互相替代。参见[原长稿与历史轮次](2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md)、[架构与正确性研究](2026-12-12-pekko-cdc-architecture-deep-dive.md)、[合并验收与证据缺口](2026-12-12-pekko-cdc-correctness-validation.md)。
