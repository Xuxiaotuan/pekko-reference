# Pekko CDC 深入解析（四）：无锁批流融合算法、跨节点并行快照与在线 Schema 演进

作者：xuyinyin
[系列导读](README.md) · [第一篇：资源与分片模型](01-why-pekko-for-resident-cdc.md) · [第二篇：事件身份与双路传输](02-source-and-recovery-contract.md) · [第三篇：T/J/D 恢复代数](03-real-mysql-journal-failure.md) · [第四篇：无锁批流融合与 DDL](04-batch-to-stream-low-high.md) · [第五篇：Pekko vs Flink 架构思辨](05-pekko-vs-flink-cdc.md)

> **核心命题**：对一张每秒都在承受高并发增删改、使用复合或字符串主键、甚至在同步中途随时可能执行 `ALTER TABLE` 的生产大表，如何在**不加任何全局读锁（No `FTWRL`）、不阻塞共享 Binlog 捕获、不长期冻结 InnoDB Undo Purge** 的前提下，跑完数百万行存量快照并一滴不漏地切入实时流？本文从数据库隔离级别反例出发，严格推导两种无锁批流融合模式（`LOW/HIGH` 逐窗封存审计 vs `B → F` 跨节点并行直扫 + 全镜像右零半群覆盖）的数学收敛性，并剖析流式在线 Schema 演进的边界设计。

---

## 一、两个直觉陷阱：为什么朴素的“扫完全量再追增量”与“断点续扫游标”必然丢数？

在传统离线接实时的方案里，最常见的两种偷懒设计都会在无锁并发写入下产生致命的数据裂缝：

### 陷阱一：“先 `SELECT` 扫完全表，记下此刻 `SHOW MASTER STATUS` 再启动 Binlog”
假设全表扫描在 $t_0$ 打开 `REPEATABLE READ`（RR）一致性读视图，耗时 10 分钟在 $t_2$ 扫完，随后从 $t_2$ 的 Binlog 位点开始消费增量。在 $t_1 \in (t_0, t_2)$ 时刻提交的任何事务（例如修改了主键 `id = 5`）：
- 对全量查询而言，因为 RR 快照早在 $t_0$ 建立，$t_1$ 的新版本对它**不可见**，全量读到的是旧值；
- 对增量消费而言，因为从 $t_2 > t_1$ 才开始读 Binlog，$t_1$ 的变更已经被**永久跳过**！

除非在扫描期间加 `FLUSH TABLES WITH READ LOCK` 把源库彻底锁死——但这在共享数千张业务表的在线生产库上是绝对不可接受的事故级操作。

### 陷阱二：“把分页游标持久化下来，崩溃重启后开新连接 `WHERE pk > last_cursor` 继续扫”
这是更隐蔽、甚至连不少开源工具都曾踩过的深坑！让我们构造一个最小真实 MySQL 反例（以字符串主键为例，复合主键同理）：
1. 连接 $C_1$ 在时刻 $t_0$ 开启 `START TRANSACTION WITH CONSISTENT SNAPSHOT`，表中当时有 `'ord-100'`、`'ord-300'` 两行；
2. $C_1$ 第一页读完 `'ord-100'`，将游标 `last_cursor = 'ord-100'` 持久化到磁盘后进程崩溃；
3. 在 $C_1$ 开启快照后、崩溃前的时刻 $t_1 > t_0$，业务事务提交了一条字典序更靠前的新记录 **`'ord-050'`**；
4. 重启后，新连接 $C_2$ 在时刻 $t_2 > t_1$ 开启**新的 RR 读视图**，并从持久化游标续扫：`SELECT * FROM orders WHERE id > 'ord-100' ORDER BY id`！
5. 结果：**`'ord-050'` 既不在 $C_1$ 的第一页里（因为 $t_0$ 时它还不存在），又被 $C_2$ 的 `id > 'ord-100'` 过滤条件排除在外**——如果没有从 $t_0$ 之前就开始捕获并最终回放的增量日志兜底，`'ord-050'` 就这样人间蒸发了！

这两个陷阱共同指向一条铁律：**无锁全量转流要想在数学上不丢不重，捕获起点 `B` 必须在任何一行全量快照被读取之前先行在 Binlog 流中锚定闭合，且全量分片读取必须与持久化增量日志 `L` 构成严密的代数覆盖。**

---

## 二、统一状态机与两条收敛路径：审计模式 vs 跨节点极速并行模式

在 [`BootstrapRunner`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapRunner.scala) 中，一张新表从被提交到正式对外提供实时流，必须依次跨越以下不可跳过的协议阶段：

```mermaid
stateDiagram-v2
    [*] --> QUEUED: 提交任务意图
    QUEUED --> B_ANCHORED: SharedMySQLCapture 闭合 SUBSCRIBE 围栏 B
    B_ANCHORED --> SCANNING: 冻结上界 U, 切分无重叠主键区间 W_i = (L_i, U_i]
    SCANNING --> REPLAYING: 所有分片落盘并闭合有限追赶终点围栏 F
    REPLAYING --> ACTIVATING: 严格按序回放 L(B, F] 至目标幂等引擎
    ACTIVATING --> STREAMING: 封存 completionRoot 并交接给常驻 TableCdcGraph
    SCANNING --> PAUSED: 契约冲突或超出重试上限
    REPLAYING --> PAUSED: 目标/账本冲突
```

围绕 `SCANNING → REPLAYING` 的耦合方式，引擎在同一套状态机骨架下提供了**两种互补的算法路径**，分别服务于“极致逐页防篡改取证”与“生产大表跨节点极速吞吐”：

### 2.1 路径 A：逐窗 `LOW / HIGH` 水位折叠与 Merkle 封存（`fast-snapshot = false`）

为什么不能对一张 1 亿行的大表只开一个长达 2 小时的 `REPEATABLE READ` 事务慢慢扫？因为长事务会死死钉住 MySQL InnoDB 的 ReadView，阻止 Purge 线程清理全实例的 Undo Log，导致源库共享表空间急剧膨胀、所有查询变慢。

借鉴 Netflix DBLog 思想，逐窗模式将主键空间 $[L_0, U]$ 切分为短小的有界窗口 $W_i = (L_i, U_i]$（满足归纳连续性 $L_0 = \varnothing,\; L_i = U_{i-1}$）。每个窗口仅持有毫秒级的短事务读视图：

1. 在打开窗口扫描前，向源库控制表写入真实 Binlog 围栏 $\text{LOW}_i$；
2. 打开短连接 `CONSISTENT SNAPSHOT` 扫描 $(L_i, U_i]$ 内的存量行，随即立即关闭源库读事务释放 ReadView，并写入高水位围栏 $\text{HIGH}_i$；
3. 在内存中将该窗口的快照行与 `L` 中落入 $(\text{LOW}_i, \text{HIGH}_i]$ 区间的增量事件按主键做状态折叠：
   $$
   S_i = \text{Fold}\Bigl(\text{Snapshot}_{\text{RR}}(W_i),\; L\bigl(\text{LOW}_i, \text{HIGH}_i\bigr]\Bigr)
   $$
4. 计算每一页的 SHA-256 摘要并封存窗口 `manifest`；哪怕在写入目标表第 $k$ 页时崩溃，重启后无需重新回源扫描，只需校验 `manifest` 完整性并从 `appliedPage` 继续幂等落盘。

### 2.2 路径 B：跨节点分布式直扫直写 + `(B, F]` 右零半群覆盖（`fast-snapshot = true`）

逐窗 `LOW / HIGH` 模式的代价是每个窗口都要在源库打两次控制围栏并等待落盘中转。要让十万至千万行大表跑出数万行/秒的吞吐，我们能否**完全省去每个分片前后的 `LOW / HIGH` 围栏等待，让集群里所有 Worker Pod 同时并发直扫源表、直写目标表，最后再统一回放一次 `(B, F]` 日志**？

初看之下会让人担心：**不同分片 $W_1, W_2, \dots, W_m$ 在不同节点、不同时刻 $t_1, t_2, \dots, t_m \in [B, F]$ 各自打开独立的 RR 快照，甚至回放 `L(B, F]` 时会把 $t_m$ 之前已经在快照里见过的变更再重放一遍，最终目标表真的能精确收敛到 $F$ 时刻的一致状态吗？**

我们可以给出一个极其简明、严密的**单键状态转移完备性证明**！

> **定理（`FULL` 行镜像下的无锁并行快照收敛性）**：设源库开启 `binlog_row_image = FULL`，捕获起点围栏 $B$ 在所有分片读视图开启前闭合，追赶终点围栏 $F$ 在所有分片扫描完成后闭合。对任意主键 $k \in W_m$，令分片 $W_m$ 的一致性读视图时刻为 $t_m \in (B, F)$，记键 $k$ 在时刻 $t$ 的真实源表状态为 $\sigma_k(t) \in \text{Row} \cup \{\bot\}$（$\bot$ 表示不存在）。若阶段一将 $\sigma_k(t_m)$ 幂等写入目标表，阶段二按严格 Binlog 因果全序执行 $L(B, F]$ 中关于键 $k$ 的全部操作序列 $E_k(B, F] = \langle e_1, e_2, \dots, e_r \rangle$（其中 `Create/Update(after)` 映射为全字段覆盖 `Upsert(after)`，`Delete` 映射为 `Delete`），则阶段二结束时目标表状态恒等于 $\sigma_k(F)$。

**分情况证明**：
1. **区间 $(B, F]$ 内键 $k$ 无任何变更（$E_k(B, F] = \varnothing$）**：此时 $\sigma_k(B) = \sigma_k(t_m) = \sigma_k(F)$。阶段一直接写入 $\sigma_k(t_m) = \sigma_k(F)$，阶段二无操作，目标终态精确等于 $\sigma_k(F)$。
2. **区间 $(B, F]$ 内键 $k$ 至少发生过一次变更（$r \ge 1$）**：
   因为 `binlog_row_image = FULL`，每一条 `Create/Update` 事件 $e_j$ 都携带**不依赖前序状态的完整行镜像 `after_j`**，每一个操作在状态空间 $\text{Row} \cup \{\bot\}$ 上都是一个**常数重置映射（Constant Reset Function，代数上构成右零半群 Right-Zero Semigroup：$f \circ g = g$）**！
   无论阶段一在 $t_m$ 时刻向目标表写入的初态是 $\sigma_k(t_m)$（哪怕包含了 $e_1 \dots e_p$ 的中间结果），当阶段二按严格因果序依次作用 $e_1, e_2, \dots, e_r$ 时，中间状态被逐次确定性覆盖，最终状态**唯一取决于最后一条事件 $e_r$ 的完整镜像**——若 $e_r$ 为 `Create/Update`，终态必为 `after_r` = $\sigma_k(F)$；若 $e_r$ 为 `Delete`，终态必为 $\bot = \sigma_k(F)$！
3. **跨分片范围边界的新增行（如主键 $k > U$ 在 $t_0$ 后新插入）**：即使 $k$ 落在快照冻结上界 $U$ 之外未被任何分片扫描（初态 $\bot$），因 $k$ 必在 $B$ 之后才产生 `Create` 事件，其完整生灭史必然完整包含在 $E_k(B, F]$ 中，回放后同样精确收敛至 $\sigma_k(F)$！ $\blacksquare$

正是这条优美的代数性质，赋予了 [`SnapshotChunkWorker`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/SnapshotChunkWorker.scala) 极大的工程自由度：

```mermaid
sequenceDiagram
    participant R as BootstrapRunner (主控分片)
    participant P as Pekko Receptionist 集群发现
    participant W1 as Worker Pod 1 (SnapshotChunkWorker)
    participant W2 as Worker Pod 2 (SnapshotChunkWorker)
    participant T as Target MySQL T

    R->>R: 1. 确认 B 已闭合, 规划互不重叠切片 W_1..W_m
    R->>P: 2. 发现集群全部在线 SnapshotChunkWorker 节点
    par 有界集群并发预算 (snapshot-parallelism 轮询派发)
        R->>W1: ExecuteChunk(W_1, W_3, ...)
        R->>W2: ExecuteChunk(W_2, W_4, ...)
        W1->>T: 独立 RR 流式读取 + rewriteBatchedStatements 批量 Upsert
        W2->>T: 独立 RR 流式读取 + rewriteBatchedStatements 批量 Upsert
    end
    Note over R,W2: 单分片失败自动改派健康节点重试 (最多 3 次)
    W1-->>R: ChunkCompleted(rows, digest)
    W2-->>R: ChunkCompleted(rows, digest)
    R->>R: 3. 写入并闭合 F 围栏, 按序回放 L(B, F] 消解并发增量
    R->>R: 4. 聚合确定性 completionRoot, 无缝切入 STREAMING
```

在 K8s 双 Worker 集群实测中，128,000 行记录切分为无重叠分片跨双节点并行直扫直写，纯快照扫描写入仅耗时 **`3.60 秒`（`35,585 rows/s`）**，算上 `B → F` 围栏闭合与切换校验，端到端 **`4.16 秒`**即进入实时 `STREAMING`。

---

## 三、全类型主键与联合主键字典序元组游标

真实生产库远不止单列有符号 `BIGINT id`。无符号大整数（`BIGINT UNSIGNED`，值域突破 `Long.MaxValue` 达 $2^{64}-1$）、业务字符串主键（`VARCHAR(36)` UUID/订单号）以及多租户**联合主键 `(tenant_id, order_no)`** 随处可见。

如果在多列联合主键上错误地写成 `WHERE tenant_id > ? AND order_no > ?`，会直接漏掉同一 `tenant_id` 下剩余的所有订单！
[`BootstrapRowCodec`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapRowCodec.scala) 与 [`BootstrapSnapshot`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapSnapshot.scala) 对任意维度的联合主键 $(k_1, k_2, \dots, k_d)$ 自动展开标准**字典序元组谓词（Lexicographical Tuple Cursor）**：

$$
(k_1, k_2) > (v_1, v_2) \iff (k_1 > v_1) \;\lor\; (k_1 = v_1 \land k_2 > v_2)
$$

配合 `BigInteger` 无损承载 `UNSIGNED` 64 位整数，以及对 `DATE`、`TIME`、`TIMESTAMP`、`DECIMAL`、`FLOAT/DOUBLE`、`JSON` 与二进制 `BLOB` 列的精确 JDBC 类型编解码，确保切片区间严丝合缝且完全命中源表主键聚簇索引（Clustered Index），绝不退化为全表扫描。

---

## 四、零停机在线 Schema 演进：把表结构纳入流式状态坐标

常驻 CDC 运行数月，业务表执行 `ALTER TABLE orders ADD COLUMN remark VARCHAR(255) NULL` 或将 `INT` 拓宽为 `BIGINT` 是家常便饭。如果把表结构当成启动时加载一次的静态常量，源库一旦加列，旧目标表就会因列数不匹配立即报错停机。

在我们的架构中，**`Schema` 不是静态配置，而是与事件流同步流动的版本化状态坐标**：

1. **源端多版本 Schema 账本**：`SharedMySQLCapture` 在消费 Debezium Schema History 流时，通过 [`CdcSchemaEvolution`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/CdcSchemaEvolution.scala) 实时比对前后表结构，为每个版本生成不可变指纹 `schemaId` 存入 `pekko_capture_schemas`，并将当时生效的 `schemaId` 烙印在每一条写入 `L` 的 `GROUP` 帧上；
2. **读取端在 `schemaId` 边界精确切批**：无论是内存直推快路还是 `CapturedLogReader.readBatch` 日志慢路，一旦探测到下一条事件组的 `schemaId` 与当前批次首帧不同（`takeWhile(_.schemaId == batchSchemaId)`），**立即在变界前截断当前批次**！这保证了任何一个 `CdcCapturedBatch` 内部永远只包含单一 Schema 版本的数据，绝不出现半批旧结构、半批新结构的混合帧；
3. **写入前幂等在线演进（[`OnlineDdlTableGraphEvolver`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/OnlineDdlTableGraphEvolver.scala)）**：在 `TableCdcGraph` 将新批次交给 `MySQLCdcApplyEngine` 之前，`ensureSchema` 检测到批次携带了新的 `schemaId`：
   - **安全无损演进（Additive / Widening）**：如新增可空/带默认值列、整型拓宽（`INT → BIGINT`）、字符串长度扩容（`VARCHAR(32) → VARCHAR(128)`），演进器在目标库幂等生成并执行在线 `ALTER TABLE`（检查目标列已存在则自动跳过，天然支持崩溃重入），同步更新 `pekko_bootstrap_targets.schema_id` 契约与审计表，随后新批次平滑写入新列，**全程 0 停机、0 人工干预**；
   - **破坏性变更安全熔断（Fail-Closed）**：如删除列（默认禁用防误删）、缩窄精度（`BIGINT → INT`）、修改主键列，演进器拒绝盲目修改目标表，立即抛出 `ExecutionFailure.SchemaIncompatible` 将该单表精确冻结为 `PAUSED`，保护历史目标数据不被截断损毁。

---

## 五、本篇小结

回顾无锁批流融合与在线演进的完整设计，它之所以能在高并发生产库上做到既快又稳，靠的不是黑魔法，而是三条清晰的不变量：
1. **用预锚定 `B` 与 `(B, F]` 全镜像右零半群回放**，彻底消除了跨时间点并发扫描读视图不一致与跨重启游标漂移的漏数隐患；
2. **用 `SnapshotChunkWorker` 集群级有界分片直扫 + 字典序元组游标**，让大表全量同步摆脱了单节点瓶颈与长事务 Undo 膨胀；
3. **用每帧 `schemaId` 烙印 + 边界切批 + 幂等前置演进**，让无损 Online DDL 成为数据流内部自然消化的常规事件。

前四篇完整拆解了 Pekko CDC 从底层存储、网络双路、恢复代数到批流融合的内在逻辑。在全系列的收官篇中，我们将跳出单一框架的视角，与当前业界最主流的 **Apache Flink CDC 3.x** 做一次剥离营销口号、直击分布式本质的硬核架构思辨——[第五篇：Actor 实体状态机与 Flink 全局数据流图的分布式架构思辨](05-pekko-vs-flink-cdc.md)。
