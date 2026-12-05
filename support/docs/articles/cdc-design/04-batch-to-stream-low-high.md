# 设计说明（四）：无锁全量转流协议、跨节点切片扫描与在线 Schema 演进

作者：xuyinyin
[系列总纲](README.md) · [01：资源与隔离域](01-why-pekko-for-resident-cdc.md) · [02：数据面契约](02-source-and-recovery-contract.md) · [03：T/J/D 恢复与回收](03-real-mysql-journal-failure.md) · [04：无锁批流汇合与 DDL](04-batch-to-stream-low-high.md) · [05：与 Flink CDC 架构对照](05-pekko-vs-flink-cdc.md)

---

## 1. 问题定义与约束条件

本节说明一张新订阅表如何在源表持续读写、甚至中途发生表结构变更（DDL）的条件下，完成存量历史数据复制并无缺口地切换至实时增量流（`STREAMING`）。

设计约束如下：
1. **禁止源库表锁**：不允许执行 `FLUSH TABLES WITH READ LOCK` 或 `LOCK TABLES ... READ`，不能阻塞源库在线业务事务。
2. **禁止超长只读事务**：对百万至千万行表做初始化时，不能在源库维持单个持续数十分钟的 `REPEATABLE READ` 事务，否则会阻碍 InnoDB Purge 线程回收全局 Undo Log。
3. **通用主键与数据类型支持**：必须支持有符号/无符号整型（含 `BIGINT UNSIGNED`）、字符串主键（`CHAR / VARCHAR`）以及多列联合主键 `(k_1, \dots, k_d)` 的按索引有序切片，不能退化为 `LIMIT offset, size` 深分页全表扫。
4. **流式 Schema 演进安全**：增量运行期间源表若执行加列、列类型拓宽等兼容 DDL，系统应在数据批次边界自动完成目标表结构演进；若执行删列、类型窄化或改主键等非安全 DDL，必须在写入目标表前准确拦截并暂停该表。

---

## 2. 备选方案评估与否决依据（Alternatives Considered）

### 2.1 全量与增量衔接方案对比
- **备选 A1：先执行整表 `SELECT` 导出，导出完成后读取此刻 `SHOW MASTER STATUS` 启动增量**
  - *否决原因*：快照读视图在 $t_0$ 建立，增量从导出结束时刻 $t_2$ 开始。在 $(t_0, t_2)$ 窗口内对已扫描区间发生的任何 `UPDATE / DELETE` 既不在 $t_0$ 读视图内，也在 $t_2$ 增量起点之前，必然造成数据丢失。
- **备选 A2：维护单个分页主键游标持久化到数据库，进程重启后在新连接上执行 `WHERE pk > saved_cursor` 续扫**
  - *否决原因*：**跨连接 `REPEATABLE READ` 读视图不可拼接**。设连接 1 在 $t_0$ 开启快照，表中有 `'k-100'`、`'k-300'`，读完 `'k-100'` 并持久化游标后断开；但早在 $t_1 > t_0$ 时另一并发事务已提交插入 `'k-050'`。连接 2 在 $t_2 > t_1$ 开启新读视图执行 `WHERE pk > 'k-100'`，将永久漏掉 `'k-050'`（除非在连接 1 开启前就已经在 Binlog 流中锚定了捕获起点 `B`，并在快照后重放 `B` 之后的全部增量）。
- **备选 A3：仅提供单线程逐窗 `LOW -> 扫描 -> HIGH -> 落盘 Spool 表 -> 合并写目标表` 唯一路径**
  - *否决原因*：逐页计算 SHA-256 并落盘中间表（`pekko_bootstrap_pages`）虽具备极强的逐页取证能力，但每行数据经历“源库读 → 状态库写 RAW → 状态库写 FINAL → 目标库写”三次落盘，且每个窗口均需等待源库两次控制标记往返，大表初始化吞吐受限。
- **选定方案：统一 `B → SCANNING → REPLAYING(B, F] → STREAMING` 状态机下提供双模式**——保留逐窗 `LOW / HIGH` 封存模式用于严格页级审计场景，同时提供**跨节点并行直扫直写 + `(B, F]` 全镜像幂等覆盖模式**作为生产大表默认路径。

### 2.2 在线 DDL 处理方案对比
- **备选 B1：Capture 发现表结构变化即直接修改目标表**
  - *否决原因*：违反解耦时序。Capture 看到 DDL 时，Worker 队列与日志 `L` 中往往还积压着数百批按**旧 Schema** 编码的历史行事件；若提前修改目标表结构或刷新元数据，旧批次写入可能因非空默认值或类型变化出错。**目标表 DDL 必须严格卡在旧 Schema 最后一批写完之后、新 Schema 第一批写入之前执行。**
- **选定方案：每条日志帧绑定 `schemaId`，读取端在 `schemaId` 切换点强制切批，写入端在批次入口前置执行幂等 Schema 演进。**

---

## 3. 核心协议与算法设计

### 3.1 订阅围栏绑定与主键区间切分

源码落点：[`BootstrapRunner.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapRunner.scala)、[`BootstrapSnapshot.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapSnapshot.scala)、[`BootstrapRowCodec.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapRowCodec.scala)。

1. **前置条件（`B` 闭合与目标认领）**：
   任务启动后，必须先由 `SharedMySQLCapture` 向源库控制表写入 `SUBSCRIBE` 标记并在 Binlog 流中确认事务闭合，生成不可变的起点序号 `B.sequence`；随后 `BootstrapTarget.claim` 在目标库创建独占空表并登记 `pekko_bootstrap_targets` 所有权记录。**在 `B` 闭合前绝不允许打开任何快照查询。**
2. **联合主键字典序区间切分**：
   对于主键列向量 $K = (k_1, k_2, \dots, k_d)$，`BootstrapSnapshot` 首先查询当前最大主键值冻结为上界 $U$（空表则直接跳入 `REPLAYING`），随后通过主键聚簇索引按步长 `windowRows` 切分出无重叠左开右闭区间序列：

   $$
   W_1 = (-\infty, U_1],\quad W_2 = (U_1, U_2],\quad \dots,\quad W_m = (U_{m-1}, U]
   $$

   查询单个区间 $(L_i, U_i]$ 时，对复合主键自动展开标准字典序比较谓词（避免错误生成 `k1 > ? AND k2 > ?`）：

   $$
   K > V \iff \bigvee_{j=1}^{d} \left( \bigwedge_{p=1}^{j-1} (k_p = v_p) \;\land\; (k_j > v_j) \right)
   $$

   `BootstrapRowCodec` 使用 `BigInteger` 编码 `BIGINT UNSIGNED`（最高支持 $2^{64}-1$），并对 `DATE`、`TIME`、`TIMESTAMP`、`DECIMAL`、`FLOAT/DOUBLE`、`JSON` 与 `BLOB` 列做无损类型映射。

### 3.2 双模式收敛机制证明

#### 模式一：逐窗 `LOW / HIGH` 封存模式（`fast-snapshot = false`）
每个窗口 $W_i$ 独立经历以下步骤：
1. 请求源端写入窗口低水位围栏 $\text{LOW}_i$；
2. 开启短生命周期 `START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY`，按页读取 $W_i$ 存量数据后**立即关闭连接释放 InnoDB ReadView**；
3. 请求源端写入窗口高水位围栏 $\text{HIGH}_i$；
4. 读取 `L` 中序号落入 $(\text{LOW}_i, \text{HIGH}_i]$ 的本表事件组，在内存中按主键折叠：`Delete` 移除该键，`Create / Update` 以完整 `after` 镜像覆盖该键，生成封存页与页级 SHA-256 `manifest`；
5. 按 `appliedPage` 逐页幂等写入目标表；全部窗口完成后写入终点围栏 `F`，再从 `B.sequence` 顺序回放至 `F.sequence`。

#### 模式二：跨节点并行直扫直写模式（`fast-snapshot = true`）
源码落点：[`ParallelChunkSnapshotExecutor.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/ParallelChunkSnapshotExecutor.scala)、[`SnapshotChunkWorker.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/SnapshotChunkWorker.scala)。

在并行模式下，省略每窗前后的 `LOW / HIGH` 围栏与中间 Spool 表：`BootstrapRunner` 通过 Pekko `Receptionist` 发现集群中所有 Worker 节点上的 `SnapshotChunkWorker` Actor，在集群级并发预算 `snapshot-parallelism` 约束下将 $W_1 \dots W_m$ 轮询分发至各节点并发执行 `scanDirect` + 批量 `ON DUPLICATE KEY UPDATE` 直写目标表（单切片若遇瞬态连接异常，自动改派其他节点重试最多 3 次）。所有切片写完后，闭合围栏 `F` 并调用 `BootstrapReplaySink` 严格按序回放 `L(B, F]` 区间内的全部事件组。

```mermaid
sequenceDiagram
    participant Runner as BootstrapRunner
    participant Cap as SharedMySQLCapture / L
    participant Workers as Cluster SnapshotChunkWorkers
    participant Target as Target MySQL T

    Runner->>Cap: 1. 确认订阅起点围栏 B 已闭合 (seq = s_B)
    Runner->>Runner: 2. 冻结主键上界 U, 切分互不相交区间 W_1..W_m
    par 集群有界并发直扫直写 (任意切片读视图 t_i 均满足 s_B < t_i < s_F)
        Runner->>Workers: 分发切片 W_i
        Workers->>Target: 短事务 RR 读取 + 批量 INSERT ... ON DUPLICATE KEY UPDATE
    end
    Workers-->>Runner: 全部切片返回行数与摘要
    Runner->>Cap: 3. 写入并确认有限追赶终点围栏 F (seq = s_F)
    Runner->>Cap: 4. 顺序读取 L(s_B, s_F] 全部事件组
    Runner->>Target: 5. 按 Binlog 严格全序应用 Upsert(after) / Delete 并登记 group_ledger
    Runner->>Runner: 6. 校验通过, CAS 切换BootstrapJournal 为 STREAMING (deltaAfter = s_F)
```

**并行直写 + `(B, F]` 顺序回放的收敛性证明**：
由于各切片互不相交（$W_i \cap W_j = \varnothing$），并行扫描阶段不同节点不会写同一主键（注：若快照期间业务发生了跨切片边界的主键修改 `k1 -> k2`，也会在回放阶段被双成员组 `pk.d(k1) + pk.c(k2)` 精确修正）。对任意主键 $k$，设其在覆盖它的切片读视图时刻 $t_i \in (B, F)$ 的状态为 $\sigma_k(t_i) \in \text{Row} \cup \{\bot\}$（若 $k > U$ 未被任何切片扫描，则初态为 $\bot$），设 `L(B, F]` 中涉及键 $k$ 的有序操作序列为 $E_k = \langle e_1, \dots, e_r \rangle$：
- **情况 1（$r = 0$，即 $(B, F]$ 期间键 $k$ 未发生任何变更）**：必有 $\sigma_k(B) = \sigma_k(t_i) = \sigma_k(F)$，切片阶段写入的 $\sigma_k(t_i)$ 即为 $F$ 时刻的精确终态；
- **情况 2（$r \ge 1$，即 $(B, F]$ 期间键 $k$ 发生过至少一次插入、更新或删除）**：由于强制要求源库 `binlog_row_image = FULL`，每条 `Create / Update` 均包含完整的全列镜像 `after`，对应的 `INSERT ... ON DUPLICATE KEY UPDATE` 与 `DELETE` 均为**不依赖目标表旧值的全状态重置操作**（即对任意初态 $x$ 与重置操作 $e_r$，恒有 $e_r(x) = \sigma_k(\text{after } e_r)$）。因此无论阶段一写入的目标表初态是 $\bot$ 还是某个中间版本 $\sigma_k(t_i)$，当阶段二按严格因果全序执行完 $e_1 \dots e_r$ 后，目标表在键 $k$ 上的状态唯一由最后一次事件 $e_r$ 决定，恒等于 $\sigma_k(F)$。

### 3.3 流式在线 Schema 演进协议（`OnlineDdlTableGraphEvolver`）

源码落点：[`CdcSchemaEvolution.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/CdcSchemaEvolution.scala)、[`CapturedLogReader.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CapturedLogReader.scala)、[`OnlineDdlTableGraphEvolver.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/OnlineDdlTableGraphEvolver.scala)。

为确保表结构变更严格对齐数据批次边界，演进协议由捕获、切批与前置执行三步组成：

1. **多版本 Schema 登记**：`MySQLCaptureStore.rememberSchema` 对比新旧列定义。若发生变更，调用 `CdcSchemaEvolution` 校验并分配新 `schemaId`（定义规范化 JSON 的 SHA-256），存入历史版本表 `pekko_capture_schemas`（不覆盖旧版本，以便滞后消费者仍能按旧 `schemaId` 解析积压帧），后续写入 `L` 的 `GROUP` 帧均携带新 `schemaId`。
2. **数据批次在 `schemaId` 变界处切分**：`CapturedLogReader.readBatch` 与内存快路在组装批次时，仅合并与本批首条记录具有相同 `schemaId` 的连续帧（`entries.takeWhile(_.schemaId == batchSchemaId)`）。一旦遇到新 `schemaId`，当前批次立即封口返回，新 `schemaId` 帧留待下一批次处理。
3. **目标写入前幂等演进**：`TableCdcGraph` 在调用 `sink.commit` 前先调用 `schemaEvolver.ensureSchema(subscriptionId, batch)`：
   - **允许自动演进的兼容变更**：末尾或中间新增可空列/带默认值列（`ADD COLUMN`）、同族整数拓宽（如 `TINYINT -> SMALLINT -> INT -> BIGINT`）、字符串最大长度扩容（如 `VARCHAR(32) -> VARCHAR(128)`）。演进器先查目标表当前实际列元数据，仅对尚未落地的变更生成并执行 `ALTER TABLE`，写入 `pekko_cdc_ddl_audit_v1` 审计记录，同步更新 `pekko_bootstrap_targets.schema_id`（并在 `MySQLCdcApplyEngine` 中以新 `schemaFingerprint` 自然切换列元数据缓存键）；
   - **拒绝自动演进的破坏性变更**：删除列（`DROP COLUMN`，默认关闭）、类型窄化或跨族变更（如 `BIGINT -> INT`、`VARCHAR -> INT`）、新增无默认值 `NOT NULL` 列、主键列变更。此时直接抛出 `SCHEMA_EVOLUTION_REJECTED`，由 `TableActor` 捕获并归类为 `schema_incompatible` 转入 `PAUSED`。

---

## 4. 关键故障窗口分析（Failure Windows）

| 故障切点 | 重启后的持久证据 | 恢复处置方式 |
|---|---|---|
| **并行快照已完成 15/20 个切片时某台 Worker Pod 重启** | 若只是远程 `SnapshotChunkWorker` 节点断开，主控 `BootstrapRunner` 捕获单切片超时/异常；若主控节点自身重启，`Journal` 仍处于 `SCANNING` 且尚未写入 `F` | 前者直接将失败切片改派存活 Worker 重试；后者重启后因目标表支持 `ON DUPLICATE KEY UPDATE` 全列覆盖，重跑切片并在 `(B, F]` 回放后收敛至精确一致态 |
| **`REPLAYING` 回放 `(B, F]` 半途崩溃** | `BootstrapJournal` 保存了已确认的 `deltaAfter` 与固定终点围栏 `F` | 重启后从 `deltaAfter` 继续向 `F` 回放，已提交批次由 `group_ledger` 幂等跳过，不会重新触发全表快照扫描 |
| **在线 DDL 已在目标表执行成功，但在更新 `pekko_bootstrap_targets.schema_id` 前进程崩溃** | 目标物理表已包含新列，`bootstrap_targets.schema_id` 仍为旧指纹，新批次尚未提交 | 重启重放该批次时，`CdcSchemaEvolutionExecutor` 检查目标表列已存在，幂等跳过 `ALTER TABLE`，补齐 `bootstrap_targets.schema_id` 更新后正常写入该批次 |
| **初始化期间用户主动发起 `Cancel`** | 任务尚未进入 `STREAMING`，`BootstrapJournal` 置为取消态 | 控制面安全释放 `pekko_bootstrap_targets` 独占认领记录（允许后续重建同名目标表任务），并视 `B` 是否已绑定选择 `cancelPending` 或发送 `STOP` 围栏 |

---

## 5. 设计代价与未覆盖边界（Trade-offs & Open Limits）

1. **初始化期间目标表的中间态不可见性假设**：在并行快速快照（`fast-snapshot = true`）完成 `REPLAYING(B, F]` 并切入 `STREAMING` 之前，目标表处于“部分切片在 $t_i$ 的状态 + 尚未回放完 $(B, F]$ 删除与更新”的过渡态。因此业务查询方必须以任务状态达到 `STREAMING` 作为目标表可读的准入信号，不能在 `SCANNING / REPLAYING` 期间将目标表暴露给强一致业务读取。
2. **回放窗口内的日志保留要求**：在某张大表执行全量扫描的整个耗时窗口 $[t_{\text{start}}, t_{\text{end}}]$ 内，该表从 `B` 起产生的增量 `GROUP` 帧必须在 `L` 中完整保留供 `REPLAYING` 阶段读取。若某张超大表全量耗时极长且在此期间自身写入量超过 `per-table-max-log-bytes`（默认 `128 MiB`），会触发单表日志配额保护暂停，需针对大表同步调大单表配额上限。
3. **复杂 DDL 语法边界**：当前在线演进器基于结构化前后 Schema 差异生成目标端标准 `ALTER TABLE`，不直接透传源库原始方言 DDL 文本（例如分区表维护语句、外键约束变更、存储过程或生成列虚拟表达式），遇到不支持的结构差异会保守暂停。
