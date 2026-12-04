# Pekko CDC 深入解析（三）：`T / J / D` 三坐标恢复代数、未知提交消解与有界状态回收

作者：xuyinyin
[系列导读](README.md) · [第一篇：资源与分片模型](01-why-pekko-for-resident-cdc.md) · [第二篇：事件身份与双路传输](02-source-and-recovery-contract.md) · [第三篇：T/J/D 恢复代数](03-real-mysql-journal-failure.md) · [第四篇：无锁批流融合与 DDL](04-batch-to-stream-low-high.md) · [第五篇：Pekko vs Flink 架构思辨](05-pekko-vs-flink-cdc.md)

> **核心命题**：“崩溃重启后从上次保存的 Binlog Offset 继续读”是 CDC 领域流传最广、也最危险的半真话。本文解释为什么目标提交 `T`、执行日志 `J` 与源端偏移 `D` 属于三个不可通约的坐标系，系统如何在 `COMMIT` 回复丢失等不确定窗口下做出严格不丢不重的恢复决策，以及常驻系统如何在不破坏祖先证明链的前提下将无限增长的日志与账本压缩到常数级空间 $O(1)$。

---

## 一、为什么“只存一个 Offset”救不了崩溃后的 CDC？

在单机玩具原型里，恢复逻辑往往只有一行伪代码：`startDebeziumFrom(savedBinlogOffset)`。但在共享捕获与多表异步落库的真实分布式环境里，一旦进程在任意两个 I/O 边界之间被 `SIGKILL` 或遭遇网络闪断，你会同时面对三个来自不同存储系统的“进度真相”：

- **`D`（Debezium Source Offset）**：状态库 Offset 表里记录的源库 Binlog 位点。它只反映 Debezium SDK 上一次定时异步 Flush 的进度——它可能落后于实际已写入捕获日志 `L` 的最新帧，甚至在极端配置错误下指向一条尚未经过完整性核验的链路；
- **`J`（Actor Persistence Journal）**：某一张表的 [`BootstrapJournal`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournal.scala) 记录的已确认序列号 `deltaAfter` 与执行代次 `executionId`；
- **`T`（Target Ledger & Table）**：目标业务表与同事务幂等表 `pekko_sync_cdc_group_ledger` 中实际已经落盘的事件组集合。

把它们放到同一条故障时间线上，最凶险的切点一目了然：

```text
SharedMySQLCapture 写入 L(seq=500) ──> Debezium 异步刷盘 D(seq=480)
                                  └──> Worker 提交目标事务 T(seq=500) ──⚡网络闪断 (COMMIT Reply Lost)──X──> Journal J 仍停在 seq=460
```

此时进程重启：
- 如果盲目相信 `D(480)` 去截断或起读，表级进度 `J(460..480)` 的交接关系悬空；
- 如果因为查到目标表某一行的数据“看起来是最新的”就直接把 `J` 推到 `500`，你根本无法区分这行数据是当前订阅代次写入的，还是上一次取消的任务或外部人工修改留下的；
- 如果在 `T` 的 `COMMIT` 回复丢失（`SQLRecoverableException: 08S01`）时直接假定失败回滚并盲目重做非幂等动作，就会造成二次副作用；反之若假定成功跳过，一旦服务端其实回滚了，就会永久丢数。

**结论非常明确：`T`、`J`、`D` 既不能取最大值，也不能取最小值，它们是三个异构存储域上的独立断言。恢复的本质不是“找一个数字续跑”，而是重新验证三者之间的覆盖关系（Coverage Algebra）。**

---

## 二、`T / J / D` 恢复代数：用可验证证据链取代猜测

在我们的恢复模型中，系统得以安全推进并释放历史资源的充要条件，可以形式化为以下合取命题：

$$
\text{SafeAdvance}(g) \iff \underbrace{\text{VerifiedAncestry}_L(D)}_{\text{源端连续性证明}} \;\land\; \underbrace{\text{IdempotentCover}_T(I_g, \text{schema}, \text{owner})}_{\text{目标端原子账本证明}} \;\land\; \underbrace{\text{CapabilityReceipt}_J(\text{persistenceId}, \text{seq}, \text{rev})}_{\text{表级单调收据证明}}
$$

下面我们逐一拆解这三项证明在代码中的精确实现。

```mermaid
flowchart TD
    subgraph SourceProof["1. 源端 D 与 L 的祖先链核验 (MySQLCaptureStore)"]
        D["读取 Debezium 持久位点 D"] --> Anchor["定位同 offset 最新 ACK 帧"]
        Anchor --> Walk["沿 parent 回溯至最近已验证 Checkpoint 锚点"]
        Walk -->|哈希与引用完整| DReady["确认 D 安全覆盖前缀 seq_D"]
        Walk -->|断链 / 摘要冲突| HaltD["拒绝启动 (Fail-Closed)"]
    end

    subgraph TargetProof["2. 目标端 T 的未知提交消解 (MySQLCdcApplyEngine)"]
        Batch["从 J.deltaAfter 重读 L 批次"] --> Claim["锁定 pekko_bootstrap_targets (FOR UPDATE)"]
        Claim --> Ledger["核对 pekko_sync_cdc_group_ledger"]
        Ledger -->|命中且 evidence 全等| ReplaySkip["返回 AlreadyCommitted (零重复 DML)"]
        Ledger -->|未命中| ApplyTx["同事务写入 Ledger + 业务 DML"]
        Ledger -->|命中但载荷冲突| HaltT["抛出 ProtocolConflict 熔断"]
    end

    subgraph JournalProof["3. 表级 J 的能力收据核验 (BootstrapJournalProgressVerifier)"]
        CAS["BootstrapJournal CAS 递增 revision"] --> Cap["签发进程内唯一能力收据 PersistedProgress"]
        Cap --> Share["同库 RR 事务 SELECT event_journal ... FOR SHARE 反查"]
        Share -->|序列号/未删除/反序列化全等| AdvanceFloor["安全推进消费者水位 acked_seq"]
    end

    DReady --> Batch
    ReplaySkip --> CAS
    ApplyTx --> CAS
```

### 2.1 `D` 的可信化：从 $O(N)$ 全链回溯到 $O(1)$ 增量锚点折叠

为什么不能直接信任 Debezium Offset 表里的字节串？因为 Debezium 的 Offset 表与我们的共享捕获日志 `pekko_capture_log`（`L`）是两张表。如果进程在写完 `L` 但尚未写 `ACK`、或 Offset 指向了旧谱系时崩溃，直接使用裸 Offset 就会产生捕获空洞。

因此，[`MySQLCaptureStore.verifiedOffsetSequence`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCaptureStore.scala) 要求：每次启动或推进检查点时，必须在 `L` 中找到与当前 `D` 绑定的 `ACK` 帧，并沿 `parent` 指针向前回溯校验帧摘要（`digest`）与所引用的 `GROUP / BARRIER` 序列。

这里藏着一个极具代表性的常驻系统设计陷阱：**如果 `ACK` 父子链从创世第 1 帧一直连到第 200,000 帧，每次重启或 GC 岂不是都要在数据库里做 $O(\text{总历史长度})$ 的全链回溯？** 事实上，早期版本设置单次 4,096 节点校验预算时，线上跑到第 7,110 条 `ACK` 就真实触发了 `ACK proof budget exceeded` 阻塞！

从数学归纳法看，**既然历史某一个检查点 $C_k$（位于序号 $s_k$）在写入时已经完整证明了 $[0, s_k]$ 祖先链的完整性，那么任何后续状态 $s_n > s_k$ 只需回溯到最近的已封存检查点锚点 $s_k$ 并核对 $C_k$ 的摘要吻合，即可由传递性得证 $[0, s_n]$ 全链完整！**
通过引入**检查点锚点折叠（ACK Anchor Folding）**，启动校验复杂度从随时间发散的 $O(N)$ 彻底收敛为常数级 $O(\Delta \text{tail})$——无论系统连续运行一天还是一年，启动恢复校验都在 **1~2 秒**内完成。

### 2.2 `J` 的防伪能力收据：`BootstrapJournalProgressVerifier`

在表级流 [`TableCdcGraph`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcGraph.scala) 向状态库推进消费者可回收水位（`projectBootstrapVerified`）之前，系统如何确保这个水位推进请求真的来自当前合法的 `BootstrapJournal` EventSourced Actor，而不是一个过期内存引用或脏状态？

[`BootstrapJournal`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournal.scala) 与 [`BootstrapJournalProgressVerifier`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournalProgressVerifier.scala) 共同设计了一套精巧的**“进程内能力令牌（Object Capability）+ 数据库 `FOR SHARE` 交叉核验”**机制：
1. `PersistedProgress` 构造器包级私有，且由 `BootstrapJournal` 在签发时登记到受同步保护的 `WeakHashMap` 注册表中——任何非 Actor 亲手签发的实例都会被 `isActorIssuedProgress` 当场拒绝；
2. 在更新消费者水位的同一个 `REPEATABLE READ` 状态库事务中，`BootstrapJournalProgressVerifier.verifyOn` 执行：
   ```sql
   SELECT sequence_number, deleted, event_payload, event_ser_id, event_ser_manifest
   FROM event_journal
   WHERE persistence_id = ? AND sequence_number >= ?
   ORDER BY sequence_number LIMIT 2 FOR SHARE
   ```
   它当场反序列化 `event_journal` 中的最新一条持久化事件，严格断言：**该事件未删除、之后没有更新的并发事件（`!r.next()`，即当前 Actor 未被新世代抢占）、且事件载荷与内存收据逐字段全等**。只有交叉验证通过，消费者水位才允许前移。

### 2.3 `CommitUnknown` 与异常分级：什么时候自愈，什么时候必须停机？

面对形形色色的数据库与网络异常，“一律无限重试”和“一碰异常就躺平”同样糟糕——前者会在字段类型收窄或唯一键冲突时打爆日志死循环，后者会在一次普通的 K8s 网络抖动或连接空闲超时后半夜把运维叫醒。

我们在 [`ExecutionFailure`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala) 与 [`TableActor`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala) 中确立了清晰的**故障二分准则**：

| 故障分类 | 典型触发场景 | 系统处置策略 | 背后的一致性依据 |
|---|---|---|---|
| **可自愈瞬态故障（Retryable）** | `transient_infrastructure`（连接池借用超时、Socket 重置）、`commit_unknown` / `release_confirmed=false`（`COMMIT` 回复丢失）、`capture_not_ready` | `TableActor` 自动进入 `Retrying`，按 $1\text{s}\dots 30\text{s}$ 指数退避重建会话并从 `J` 重放（最多 8 次） | 目标端有 `group_ledger` 同事务幂等保护，重放已提交批次返回 `AlreadyCommitted`，重放未提交批次正常补写，可安全收敛 |
| **不可变契约冲突（Fail-Closed）** | `protocol_conflict`（账本摘要冲突）、`schema_incompatible`（删列/窄化类型等有损 DDL）、`target_owner_conflict`（目标表被其他任务占用）、重试预算耗尽 | 立即转入持久 `PAUSED`，脱敏记录完整异常根因（自动擦除 JDBC URL 密码）并释放线程资源，静待人工修复后调用 `/resume` | 继续自动重试只会扩大破坏或浪费资源，唯一正确的行为是**原地冻结单表边界** |

---

## 三、常驻系统的生死线：三层协同在线回收（Online Bounded GC）

任何依赖持久化日志 `L` 和目标幂等账本 `group_ledger` 实现精确一致性的系统，都必须正面回答一个灵魂拷问：**如果系统 7×24 小时跑上一年，这两张表会不会涨到几百 GB 把 MySQL 磁盘撑爆？如果把旧记录删了，前面讲的幂等和祖先证明岂不是全破功了？**

这正是区分“Demo 级架构”与“生产常驻架构”的分水岭。关键在于精确识别**每一份历史状态在什么时刻彻底失去被重放或被引用的可能**，从而设计互不越界的三层协同在线回收：

```mermaid
flowchart LR
    subgraph Consumers["各订阅消费者水位"]
        C1["表 A acked_seq = 10500"]
        C2["表 B acked_seq = 9800"]
    end

    subgraph LogGC["第一层 & 第二层：捕获日志 L 双轨 GC"]
        GGC["按订阅独立回收 GROUP 帧<br/>表 A 删 <=10500, 表 B 删 <=9800<br/>(保留活跃 B/LOW/HIGH/F 围栏)"]
        AGC["折叠 ACK 锚点并回收历史 ACK 帧<br/>清理早于安全 Checkpoint 锚点的旧 ACK"]
        Reclaim["CaptureLogPhysicalReclaimer<br/>低峰期受控表空间碎片整理"]
        GGC --> Reclaim
        AGC --> Reclaim
    end

    subgraph LedgerGC["第三层：目标账本滑动窗口裁剪"]
        Trim["MySQLCdcApplyEngine.maybeTrimGroupLedger<br/>保留最近 60 分钟 committed_at 窗口<br/>在线无锁索引 + LIMIT 5000 小批删除"]
    end

    C1 --> GGC
    C2 --> GGC
    GGC -.->|"因果联动约束：已 ACK 的帧永不再重放"| Trim
```

### 3.1 第一层：按订阅水位独立回收 `GROUP` 数据帧（消除木桶效应）
如果所有表共用一个全局最小消费位点做 GC，只要有一张表慢一点，全库所有表的历史 `GROUP` 帧都删不掉。因此 `MySQLCaptureStore` 按 `subscription_id` 独立追踪每个活跃消费者的 `acked_seq`：只要某张表的 `J` 收据已通过验证将水位推至 $s$，且不存在未闭合的快照窗口围栏引用，该表 $\le s$ 的 `GROUP` 数据帧即刻分批（小事务 `LIMIT`）删除；若有慢表积压超限，则由第一篇所述的 `per-table-max-log-bytes` 单表熔断器兜底驱逐。

### 3.2 第二层：历史 `ACK` 控制帧回收与物理空间归还
许多系统只记得删业务数据帧，却忘了删每批回调产生的 `ACK` 元数据帧——高频写入一天就能产生数十万条 `ACK` 帧占满上百 MiB。依托 2.1 节的**检查点锚点折叠**，一旦新的安全锚点确立且不再有任何挂起订阅依赖更早的 `ACK` 祖先，早于安全下界的历史 `ACK` 帧会被后台守护任务自动小批清除。配合 [`CaptureLogPhysicalReclaimer`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureLogPhysicalReclaimer.scala)，线上实测清除了十余万条历史帧后，`pekko_capture_log` 常驻体积稳定保持在 **`< 1 MiB`**。

### 3.3 第三层：目标端 `pekko_sync_cdc_group_ledger` 滑动时间窗裁剪与安全边界
目标端的 `group_ledger` 能不能按时间窗口（默认保留 60 分钟，每 60 秒节流触发一次 `DELETE ... WHERE committed_at < UTC_TIMESTAMP(6) - INTERVAL ? MINUTE LIMIT 5000`，自动维护 `ALGORITHM=INPLACE, LOCK=NONE` 在线二级索引）安全裁剪？

我们来严密推导它的安全性边界：
- 什么时候某个 `group_id` 会被第二次送到目标端 `T`？**当且仅当 `T` 已经提交了该批次，但 `J` 尚未推进水位之前发生了崩溃重放！**
- 在正常流式运行中，`TableCdcGraph` 的 `J` 合并刷盘最大时间窗口仅为 **`500ms`**；即便遇到 Pod 重启或分片漂移，恢复也在数秒至数十秒内完成，远小于 **60 分钟**的账本保留窗口；
- 一旦 `J` 完成推进，下次重启只会从 `J.deltaAfter` **之后**读取 `L`，此前的数据帧甚至已经在 `L` 中被第一层 GC 物理删除了，**永远不可能再次穿越回目标端**！
- 唯一的极端例外是什么？是某个 Worker 线程在 `T` 提交前卡死了整整超过 60 分钟（早已超过 JDBC `socketTimeout = 30s` 和 Hikari 生命周期上限，必然先一步连接超时中断）。因此，60 分钟滑动窗口在工程超时上界与存储有界性之间构成了严密的闭环，使目标库幂等账本永远保持在轻量级常数规模。

---

## 四、四个经典恢复反例：少掉任何一环会发生什么？

1. **反例一：目标行值相等 $\neq$ 当前批次已提交**  
   如果删掉 `group_ledger` 只靠查目标表主键是否存在来判重：当源表发生 `UPDATE a=1 → a=2 → a=1`（ABA 问题），或者上一代已取消任务碰巧留下了相同行值时，凭行值判断会直接跳过本应执行的更新或掩盖代次冲突。
2. **反例二：`ACK` 最新序号更大 $\neq$ 订阅起点 `B` 已被覆盖**  
   如果新捕获器启动时只看 `head > oldHead` 就放行，而不验证 `B` 的控制围栏确实落在当前 `ACK` 引用链内，在主从切换或残留未提交控制事务的场景下，就会把尚未纳入捕获范围的表误判为 `CAPTURE_READY`。
3. **反例三：没有目标表独占锁（`pekko_bootstrap_targets`），两任务同写一表**  
   如果用户误操作提交了两个指向同一张 `targetTable` 的同步任务，没有 `beforeTargetWrite` 中的 `FOR UPDATE` 所有权核验，两个 `TableActor` 就会互相覆盖对方的数据并把各自的 `group_ledger` 混作一团。
4. **反例四：临时恢复 Actor 未及时销毁导致同 `persistenceId` 双活**  
   在全量快照转流交接的瞬间，如果驱动快照阶段的临时 `BootstrapJournal` Actor 没有在进入 `STREAMING` 前立即停止（`BootstrapJournal.Stop`），紧接着启动的流式 `TableCdcGraph` 就会拉起第二个拥有相同 `persistenceId` 的 EventSourced Actor，破坏事件溯源的单写者假设。因此生命周期边界的显式销毁与数据协议同等重要。

---

## 五、本篇小结

`T / J / D` 恢复代数的核心思想，是承认分布式异构存储之间**不存在免费的全局瞬时一致性**，转而通过：
- **不可变组身份 $I_g$ 与同事务账本 `T`** 消解提交不确定性；
- **进程能力收据与 `FOR SHARE` 反查 `J`** 锁定执行世代；
- **折叠锚点 `ACK` 链 `D`** 保证源端无空洞；
- **三层因果联动的滑动窗口 GC** 将所有中间状态压缩为常数空间。

至此，我们已经解决了“存量稳定流”的资源隔离、事件传输与崩溃恢复。但任何一张表在进入稳定流之前，都必须先闯过最复杂的一关：**当源表每秒都在发生增删改、甚至中途执行了 `ALTER TABLE ADD COLUMN` 时，如何不加任何表锁地扫完几千万行历史存量，并一滴不漏地无缝切入实时增量流？**

请进入[第四篇：无锁批流融合算法与在线 Schema 演进](04-batch-to-stream-low-high.md)。
