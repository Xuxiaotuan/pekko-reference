# 设计说明（二）：确定性事件组身份、推拉双路衔接与目标端幂等契约

作者：xuyinyin
[系列总纲](README.md) · [01：资源与隔离域](01-why-pekko-for-resident-cdc.md) · [02：数据面契约](02-source-and-recovery-contract.md) · [03：T/J/D 恢复与回收](03-real-mysql-journal-failure.md) · [04：无锁批流汇合与 DDL](04-batch-to-stream-low-high.md) · [05：与 Flink CDC 架构对照](05-pekko-vs-flink-cdc.md)

---

## 1. 问题定义与约束条件

本节定义一条源库行变更从进入 Debezium 回调开始，经过捕获日志 `L`，最终作用于目标业务表 `T` 并更新表级进度 `J` 的数据面协议。

设计必须在以下约束下成立：
1. **无跨库两阶段提交**：状态库（存放 `L` 与 `J`）和目标库（存放 `T`）可以位于不同事务或不同实例中，不允许使用分布式 XA 锁。
2. **源端事件边界不对齐**：MySQL ROW 模式下一个物理 `(file, pos)` 可能包含多行变更；主键更新会被 Debezium 拆成两条独立 `SourceRecord`（`DELETE` 旧键 + `CREATE` 新键），且两条记录可能横跨两次不同的 `handleBatch` 回调。
3. **单表因果序不可重排**：同一主键上的 `INSERT / UPDATE / DELETE` 序列以及跨主键迁移必须严格按源端 Binlog 出现顺序生效，但不同主键的无依赖写入允许并发批量提交以提高吞吐。
4. **低延迟与解耦兼顾**：正常流式状态下端到端延迟需控制在百毫秒级，同时不能因消费端重平衡、慢写或重启而丢数或阻塞捕获端。

---

## 2. 备选方案评估与否决依据（Alternatives Considered）

### 2.1 事件幂等标识方案对比
- **备选 A1：以物理 `(binlog_file, pos)` 作为目标端幂等键**
  - *否决原因*：多行 `UPDATE_ROWS_EVENT` 共享同一个 `(file, pos)`，会导致同一物理事件包内的第 2 行起被误判为重复事件丢弃；同时无法表达跨回调的主键修改配对关系。
- **备选 A2：不记录事件幂等账本，直接把批次内记录按主键放入 `Map[PK, Row]` 去重后执行 `REPLACE / ON DUPLICATE KEY UPDATE`**
  - *否决原因*：一是破坏跨主键更新顺序（例如 `id=1` 改为 `id=2`，随后新插入一条 `id=1`，无序合并可能先删后插颠倒）；二是崩溃重放时无法区分“同一事件重放”与“源端真实发生的第二次相同值写入（ABA）”，更无法检测协议载荷不一致。
- **选定方案：构造包含 `row` 序号与跨回调主键配对的确定性事件组 `MySQLCdcGroup`（$I_g$）**，以事件组为最小持久化与目标端账本登记单元。

### 2.2 捕获端到工作节点传输方案对比
- **备选 B1：纯状态库轮询（Capture 写 `L`，Worker 定时 `SELECT` 轮询 `L`）**
  - *否决原因*：轮询间隔设置过长会拉高尾延迟，设置过短则在多表空闲时对状态库产生持续无效读 IOPS；即使有数据，每批也都必须承担一次完整的状态库写后读往返。
- **备选 B2：引入外部消息队列（如 Kafka）替代状态库 `L`**
  - *否决原因*：增加了重型外部基础设施运维依赖；更重要的是，本系统的订阅围栏 `B/K`、快照窗口围栏 `LOW/HIGH/F` 与消费者水位校验均需在状态库事务内与控制元数据做原子核对，拆到外部 MQ 会引入跨存储元数据一致性问题。
- **选定方案：以状态库 `L` 为唯一持久真相源，叠加 Pekko Artery 集群至多一次（At-Most-Once）二进制压缩旁路直推**。直推仅作为消除常规读 `L` 开销的加速路径，任何断层无条件回退读 `L`。

### 2.3 状态库进度 `J` 刷盘频率对比
- **备选 C1：每提交一个目标批次 `T`，同步强制写一次 `event_journal`（`J`）与 `consumers_v1`**
  - *否决原因*：在高吞吐或多表并发下，状态库承受与业务批次 1:1 的随机写事务放大，成为全局吞吐瓶颈。
- **选定方案：依托目标端同事务账本 `T` 的精确判重能力，对满载连续批次采用有界合并刷盘（尾批或停止时立即刷盘）**。

---

## 3. 数据面协议契约与源码设计

### 3.1 事件组身份 $I_g$ 与跨回调组装契约

源码落点：[`MySQLCdcEnvelope.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala)、[`MySQLCdcGroup.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala)、[`MySQLCdcGroupAssembler.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCdcGroupAssembler.scala)。

1. **组装规则**：
   - 普通插入、非主键更新、删除记录分别组装为单元素组：`Vector("single.c" | "single.u" | "single.d" -> envelope)`；
   - 当收到携带 `__debezium.newkey` 的 `DELETE` 记录时，`MySQLCdcGroupAssembler` 将其缓存在未闭合槽位中，**不触发当前回调的完成计数 `done()`**（从而借由 `AckPrefix` 屏障阻止 Debezium 提前确认该回调），直到同源分区、同 Schema 下的对应 `CREATE` 记录到达，校验前后镜像字段集合相同后，输出有序二元组 `Vector("pk.d" -> deleteEnv, "pk.c" -> createEnv)`。
2. **身份哈希定义**：
   协议头部 `MySQLCdcGroupProtocol(replicationId, generation, sourceLineage)` 绑定了订阅标识、代次与源实例 `server_uuid`。事件组 ID 定义为：

   $$
   I_g = \text{SHA256}\Bigl(\text{CanonicalJson}\bigl([\text{protocol.json},\; \text{database},\; \text{table},\; \text{file},\; \text{position},\; \text{row}]\bigr)\Bigr)
   $$

   对于双成员主键更新组，取首成员（`pk.d`）的物理位点计算 $I_g$，组内每个成员再派生 `eventId = SHA256(CanonicalJson([groupId, role]))`。
3. **规范化序列化实现约束**：
   `CanonicalJson` 要求对象键严格按字典序排列，以确保跨进程重放计算出逐字节相同的摘要。为避免热路径上逐行重复构造 JSON AST 与格式化对象，`MySQLCdcEnvelope.canonicalJson` 与 `MySQLCdcGroup.canonicalJson` 均声明为 `lazy val`，按预排好序的固定键名（`"envelope" < "eventId" < "role"`，`"groupId" < "members" < "version"`）直接拼接，并使用 JDK 17 `HexFormat.of().formatHex` 生成十六进制摘要。

### 3.2 `L` 压缩帧格式与双路因果衔接协议

源码落点：[`CapturePayloadCodec.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CapturePayloadCodec.scala)、[`CaptureTableGraphAccess.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureTableGraphAccess.scala)、[`CapturedLogReader.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CapturedLogReader.scala)。

1. **持久帧写入（写路径）**：
   `SharedMySQLCapture` 在单次回调内将已闭合的事件组暂存至缓冲列表，调用 `MySQLCaptureStore.appendBatchWithMeta` 在单个数据库事务中批量写入 `pekko_capture_log`。组载荷超过阈值时经 `CapturePayloadCodec.encodeFramePayload` 编码为 `Z1:<Base64(Deflate)>` 帧以降低日志表磁盘与网络传输体积。写入完成后，存储层为每条记录返回 `(sequence, prevSubscriptionSeq, schemaId)`，其中 `prevSubscriptionSeq` 是**该订阅上一条有效 `GROUP` 帧的全局序号**。
2. **旁路推送与连续性校验（读路径）**：
   Capture 将本批产出的 `PushedCaptureGroup` 按目标分片打包为二进制压缩消息 `PushCompressedBatch` 异步发往对应 `TableActor`，写入有界队列 `pushQueue`（容量 8192，满则静默丢弃，绝不阻塞发送方）。

   Worker 侧 `CaptureTableGraphAccess.tableSourceWithPush` 维护当前已处理序号 `current`，按以下规则在内存快路与数据库慢路之间切换：

```mermaid
flowchart TD
    Poll["pushQueue.poll(50ms)"] --> HasMsg{"收到推送帧 first?"}
    HasMsg -->|否: 空闲或非集群模式| ReadDB["调用 CapturedLogReader.readBatch 从 L 顺序读取"]
    HasMsg -->|是| CheckSeq{"检查序号与 Schema:<br/>1. first.sequence <= current (重复旧帧: 忽略继续取)<br/>2. first.prevSubscriptionSeq == current (严格连续)<br/>3. first.schemaId 与本批一致"}
    CheckSeq -->|严格连续| Coalesce["继续非阻塞排空同 schemaId 连续帧 (上限 batchSize)<br/>内存直接构造 CdcCapturedBatch (零 L 表查询)"]
    CheckSeq -->|出现缺口 prevSubscriptionSeq > current| Fallback["存在丢包或刚发生分片漂移:<br/>立即 pushQueue.clear() 并回退调用 readBatch(after=current)"]
    ReadDB --> Emit["向下游 TableCdcGraph 发射批次并更新 current"]
    Coalesce --> Emit
    Fallback --> Emit
```

   **正确性保证**：由于同一订阅的合法帧通过 `prevSubscriptionSeq` 构成严格单链表，任何网络丢包、队列溢出或 Actor 重平衡都会立即表现为 `g.prevSubscriptionSeq > expected`，触发 `pushQueue.clear()` 并回退至持久表 `L` 从 `current` 精确补齐；而当相邻帧 `schemaId` 发生变化时，排空循环主动在变界前停止，确保一个 `CdcCapturedBatch` 内永远不会混装两个 Schema 版本的数据。

### 3.3 目标端同事务账本契约（`MySQLCdcApplyEngine`）

源码落点：[`MySQLCdcApplyEngine.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sink/MySQLCdcApplyEngine.scala)、[`BootstrapReplaySink.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapReplaySink.scala)。

目标库写入以单个本地 InnoDB 事务取代跨库 2PC，严格执行以下四步协议：

1. **目标表所有权排他校验（`beforeTargetWrite`）**：
   在业务事务内执行 `SELECT bootstrap_id, table_name, schema_id FROM pekko_bootstrap_targets WHERE target_key = ? FOR UPDATE`，校验当前订阅 ID、目标表名以及批次携带的 `schemaFingerprint` 与目标认领记录完全一致。若任务已被取消释放、目标表被其他任务接管或 Schema 未完成前置演进，事务在写入任何业务行前直接回滚报错。
2. **批量读取目标幂等账本**：
   对批次内每个事件组构造规范化证据串 `evidence = {"group":...,"identity":...,"targetTable":...}`，通过单条 `SELECT group_id, payload_digest FROM pekko_sync_cdc_group_ledger WHERE group_id IN (...)` 查出已存在记录：
   - 未命中：加入待执行集合 `toApply`；
   - 命中且 `saved == evidence`：判定为崩溃后的合法重放，跳过业务 DML；
   - 命中但 `saved != evidence`：抛出不可重试的 `ExecutionFailure.ProtocolConflict`。
3. **同事务批量写账本与业务 DML**：
   - 当 `toApply` 为空时，提交只读事务并返回 `AlreadyCommitted(checkpoint)`；
   - 当配置 `applyParallelism > 1`、待写组数 `>= 16` 且均为单成员组（无跨主键迁移对）时，按目标主键值哈希（`partitionByPrimaryKeyHash`）将待写组分入互不相交的并行桶。**同一主键值固定落入同一桶的连接事务中按原序批量写入账本与 DML**，不同桶在阻塞池上并发提交；
   - 其余情况（含存在主键修改双成员组或小批次）在当前连接单个事务内依次执行 `insertGroupLedgerBatch` 与 `applyEventsBatched`（相同 SQL 模板连续操作自动合并进同一个 `PreparedStatement.addBatch()`）。
4. **无反射连接关闭确认（`ConnectionCloseTracker`）**：
   `MySQLCdcApplyEngine` 静态伴生对象维护按 `host:port/db/table/schemaFingerprint` 隔离的 30 秒目标列元数据缓存，避免每批查询 `INFORMATION_SCHEMA`；同时通过原子计数器 `openCount / closeCount / closeError` 跟踪本批所有连接（含分桶连接）的物理关闭结果。若 `COMMIT` 抛错则标记为 `CommitUnknown`；若连接关闭阶段异常未确认释放则标记为 `ReleaseUnknown`。

### 3.4 尾批感知的 `Journal` 与消费者水位合并契约

源码落点：[`TableCdcGraph.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcGraph.scala)。

由于目标端业务变更与 `pekko_sync_cdc_group_ledger` 已经在步骤 3.3 中原子提交，状态库中的 `BootstrapJournal`（`J`）与消费者水位表不再承担“防止目标重复写入”的职责，而是承担“记录安全重启回扫起点与日志 GC 下界”的职责。

因此，`TableCdcGraph` 在 `coalesceAckBatches > 1` 时按以下条件决定是否立即刷写 `J` 与消费者 ACK：

$$
\text{shouldFlush} = (\text{batchesSinceAck} \ge K) \;\lor\; (\Delta t \ge 500\text{ms}) \;\lor\; \bigl(|\text{batch.rows}| < \max(2,\; \text{batchSize}/4)\bigr)
$$

- 在持续满批高吞吐期间，每 $K$ 批（或满 `500ms`）才持久化一次 `J` 与消费者水位，大幅削减状态库随机写事务；
- 一旦上游流量回落产生不满批的**尾批（`isTailBatch`）**，或流收到停止信号触发 `rawDone` 收尾回调时，`pendingUnflushed` 中暂存的最后一批进度会被**立即刷盘**，确保流量停止后消费者水位不会滞后在半空中阻碍 `L` 的垃圾回收。

---

## 4. 关键故障窗口分析（Failure Windows）

| 故障切点 | 重启或下一周期的系统状态 | 处置结果 |
|---|---|---|
| **主键修改拆包：收到 `pk.d` 后、收到 `pk.c` 前 Capture 崩溃** | `pk.d` 仅在内存组装器中，`Pending.remaining > 0`，该回调未写 `ACK` 也未通知 Debezium 推进 `D` | 重启后 Debezium 从上一个已确认 `D` 重新投递包含 `pk.d` 与 `pk.c` 的完整事务，无半组残留 |
| **Capture 已写 `L`，但 Artery 直推消息因 Worker 重启丢失** | Worker 新实例内存 `pushQueue` 为空，或收到后续推送帧发现 `prevSubscriptionSeq > after` | 自动忽略不连续推送，调用 `CapturedLogReader.readBatch` 从 `L` 补齐缺失区间后恢复直推 |
| **目标端 `T` 已成功 `COMMIT`，但在合并刷写 `J` 之前 Worker 宕机** | `J.deltaAfter` 停留在数个批次之前；`T` 的业务表与 `group_ledger` 已包含这几批的完整记录 | 重启后从 `J.deltaAfter` 重读这几个批次，`MySQLCdcApplyEngine` 查账本全部命中相同 `evidence`，返回 `AlreadyCommitted` 无副作用滑过并补齐 `J` |
| **并行分桶写入时，4 个桶中有 2 个桶成功提交、2 个桶超时回滚** | 整个批次返回 `CommitUnknown` 失败，`J` 不推进 | `TableActor` 退避重试同一批次：已提交的 2 个桶内各组命中 `group_ledger` 自动跳过，回滚的 2 个桶正常执行写入，最终 4 个桶全部收敛一致 |

---

## 5. 设计代价与未覆盖边界（Trade-offs & Open Limits）

1. **目标库额外写入负载**：同事务幂等契约要求在目标库维护 `pekko_sync_cdc_group_ledger`，每个事件组除业务 DML 外还需在同一事务内批量插入一行账本记录并做一次 `IN` 主键查询。这是在不引入两阶段提交锁定的前提下实现精确重放所支付的必要存储与 IOPS 成本。
2. **分桶并行的适用前提**：PK-Hash 分桶并发提交将单个批次拆成了多个独立的目标库本地事务，因此中间时刻其他并发读连接可能先看到桶 1 的更新、几毫秒后才看到桶 2 的更新；若存在主键本身被修改的双成员组（`pk.d + pk.c`），代码会自动退回单连接串行事务以防跨桶竞态。
3. **暂未覆盖的操作类型**：`CdcOperation.parse` 明确拒绝 `TRUNCATE TABLE`（操作码 `"t"`）等非行级事件；源表执行 `TRUNCATE` 时捕获器会按协议报错阻断，不会静默清空目标表。
