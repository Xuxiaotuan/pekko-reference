# 设计说明（三）：`T / J / D` 恢复协调协议与三层有界状态回收

作者：xuyinyin
[系列总纲](README.md) · [01：资源与隔离域](01-why-pekko-for-resident-cdc.md) · [02：数据面契约](02-source-and-recovery-contract.md) · [03：T/J/D 恢复与回收](03-real-mysql-journal-failure.md) · [04：无锁批流汇合与 DDL](04-batch-to-stream-low-high.md) · [05：与 Flink CDC 架构对照](05-pekko-vs-flink-cdc.md)

---

## 1. 问题定义与约束条件

本节解决常驻 CDC 运行中的两个耦合问题：
1. **跨存储域崩溃恢复问题**：源端 Debezium 位点 `D`、表级 EventSourced 进度 `J`、目标端事务账本 `T` 各自独立持久化。当进程崩溃、网络分区或提交响应丢失时，哪些持久证据组合允许系统自动恢复推进，哪些组合必须停在 `PAUSED / UNKNOWN`？
2. **有界存储回收（GC）问题**：为支撑恢复验证，系统在状态库维护了追加日志 `pekko_capture_log`（含 `GROUP` 与 `ACK` 帧），在目标库维护了幂等账本 `pekko_sync_cdc_group_ledger`。如何在 7×24 小时常驻运行中持续清理这两类历史数据，同时**不破坏任何尚未完成的恢复证明与幂等判重边界**？

---

## 2. 备选方案评估与否决依据（Alternatives Considered）

### 2.1 崩溃恢复依据对比
- **备选 A1：仅依赖 Debezium JDBC Offset 表（`D`）做启动恢复**
  - *否决原因*：Debezium 的 Offset Flush 与捕获日志 `L` 写入并非同一个原子操作，且 `D` 只反映源端读取进度，完全不包含各张表在目标端 `T` 和进度 `J` 上的消费位置。若不核验 `D` 在 `L` 中对应的 `ACK` 链完整性，一旦 Offset 指向未闭合或跨谱系的位点，直接续读会产生静默漏数。
- **备选 A2：启动时每次从最新 `ACK` 沿 `parent` 指针一路回溯到创世第 1 条 `ACK` 以验证全链完整性**
  - *否决原因*：时间复杂度与空间保留量均为 $O(\text{总运行历史})$。早期实现曾设置单次 4,096 节点与 15 秒回溯预算，在真实集群运行积累至 7,110 条 `ACK` 后即触发 `ACK proof budget exceeded` 导致回收与验证阻塞；若改用多表分页状态机逐步回溯，又会引入大量额外的分页缓存表与维护复杂度。
- **选定方案：检查点锚点折叠验证（Checkpoint Anchor Folding）+ 进程能力收据交叉核验**，利用已验证锚点的传递性将校验开销收敛至常数级增量区间，同时允许安全回收锚点之前的历史 `ACK` 帧。

### 2.2 日志与账本清理策略对比
- **备选 B1：按全局单一最小消费者位点整表清理 `pekko_capture_log`**
  - *否决原因*：存在严重的木桶效应。只要任意一张订阅表暂停或消费缓慢，整个捕获域所有高速写入表的已消费 `GROUP` 帧都无法删除，迅速打满磁盘或触发全局停机。
- **备选 B2：永久保留目标库 `pekko_sync_cdc_group_ledger` 以保证绝对幂等**
  - *否决原因*：目标账本行数与历史累计同步总行数成正比，长期运行必然演变为亿级大表，拖慢每次批次提交时的 `IN` 校验与插入性能。
- **选定方案：三层解耦在线回收**——（1）按订阅独立水位删除已消费 `GROUP` 帧（配合单表配额熔断隔离慢表）；（2）按折叠锚点删除历史 `ACK` 帧；（3）在与恢复窗口建立严格时间上界关系的前提下，按滑动时间窗在线裁剪目标库 `group_ledger`。

---

## 3. 恢复协调与在线回收协议设计

### 3.1 `T / J / D` 三坐标职责与恢复前置条件

在恢复语义上，`T`、`J`、`D` 分别回答三个不可互换的问题：

| 坐标 | 物理存储载体 | 证明的事实 | 不能单独替代的事实 |
|---|---|---|---|
| **`D`** | Debezium Offset 表 + `L` 中 `ACK` 帧链 | 源库 Binlog 截至某位点已无缺口地进入持久日志 `L` | 下游任何一张表是否已写入目标库 |
| **`J`** | `event_journal`（`BootstrapJournal`）+ `pekko_capture_consumers_v1` | 指定表在当前 `executionId` 下已确认完成至 `deltaAfter` 序号 | `deltaAfter` 之后的在途目标事务是否已提交 |
| **`T`** | 目标业务表 + `pekko_sync_cdc_group_ledger` + `pekko_bootstrap_targets` | 特定组标识 $I_g$ 在当前目标认领契约下已原子生效 | 状态库重启游标与源端位点是否已推进 |

因此，系统在重启或分片迁移后恢复某张表的增量同步，必须依次满足以下验证顺序：

```mermaid
sequenceDiagram
    participant CR as SharedMySQLCapture (捕获恢复)
    participant L as pekko_capture_log
    participant TA as TableActor / TableCdcGraph
    participant J as BootstrapJournal & Verifier
    participant T as Target & group_ledger

    CR->>L: 1. 读取持久位点 D, 定位同 offset 的最新 ACK 帧
    CR->>L: 2. 沿 parent 回溯至最近已验证 Checkpoint 锚点, 核验摘要与引用无缺口
    L-->>CR: 验证通过, 确认源端连续性基线
    TA->>J: 3. 读取最新持久化 BootstrapProgress (获取 executionId, deltaAfter, batchSequence)
    TA->>L: 4. 从 after = deltaAfter 开始拉取未确认批次
    TA->>T: 5. 在目标事务内锁检 bootstrap_targets 并核对 group_ledger
    T-->>TA: 已存在组返回 AlreadyCommitted / 未存在组原子写入返回 Committed
    TA->>J: 6. CAS 更新 revision 并签发 PersistedProgress 能力收据
    J->>L: 7. 同库 RR 事务 FOR SHARE 反查 event_journal 无误后, 推进消费者 acked_seq
```

### 3.2 `D` 的增量锚点折叠校验（`MySQLCaptureStore`）

源码落点：[`MySQLCaptureStore.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCaptureStore.scala)。

每一条写入 `L` 的 `ACK` 帧都记录 `parent`（前一条 `ACK` 的序号）、本批覆盖的 `GROUP / BARRIER` 序号列表以及帧内容 SHA-256 `digest`。
- 当捕获器推进持久检查点时，在校验完从上一次检查点锚点 $s_{\text{prev}}$ 到当前 `ACK` 头节点 $s_{\text{curr}}$ 的父子链连续性与摘要一致后，将 $(s_{\text{curr}}, \text{digest}_{\text{curr}})$ 封存为新的可信锚点；
- 下一次重启调用 `verifiedOffsetSequence` 时，只需从当前 `D` 对应的 `ACK` 帧沿 `parent` 回溯至 $s_{\text{curr}}$ 并核对摘要吻合，即可由归纳传递性确认 $[0, s_{\text{curr}}]$ 区间未发生断链或篡改，无需再遍历早于 $s_{\text{curr}}$ 的历史 `ACK` 节点。

### 3.3 `J` 的能力收据与同库事务交叉校验（`BootstrapJournalProgressVerifier`）

源码落点：[`BootstrapJournal.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournal.scala)、[`BootstrapJournalProgressVerifier.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournalProgressVerifier.scala)。

消费者水位 `pekko_capture_consumers_v1.acked_seq` 一旦前移，对应的 `L` 日志帧就会被后台 GC 物理删除——这是一个**不可逆动作**。为防止过期 Actor 实例、并发重平衡残影或内存脏状态错误推高 `acked_seq` 导致未落盘日志被误删，代码在推进水位时施加了双层校验：

1. **进程内不可伪造能力令牌**：`PersistedProgress` 的构造函数为 `private[BootstrapJournal]`，仅在 `EventSourcedBehavior` 确认 `lastSequenceNumber(ctx) > 0` 时调用 `issueProgress` 创建，并登记到受同步锁保护的 `WeakHashMap` 中；外部无法自行实例化通过 `isActorIssuedProgress` 检查的对象。
2. **状态库 `REPEATABLE READ` 事务内 `FOR SHARE` 反查**：
   `BootstrapJournalProgressVerifier.verifyOn` 在更新消费者水位的同一个数据库事务中执行：
   - 核验当前连接 `@@server_uuid` 与 `DATABASE()` 未发生漂移（该校验器按 `captureId` 在 `CdcTableSessionFactory` 中缓存复用，避免每次建表会话重复查询 `information_schema`）；
   - 以 `SELECT ... FROM event_journal WHERE persistence_id = ? AND sequence_number >= ? ORDER BY sequence_number LIMIT 2 FOR SHARE` 锁定并反序列化最新日志事件，断言该事件未被标记删除、内容与收据一致，且**不存在 `sequence_number` 更大的后继事件（`!r.next()`）**。若另一个新分片实例已经接管并写入了更高序号的事件，旧实例的水位更新事务会立即在断言处回滚失败。

### 3.4 异常分类与恢复决策矩阵（`ExecutionFailure`）

源码落点：[`ExecutionFailure.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala)、[`TableActor.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala)。

当流式管线或快照阶段抛出异常时，恢复器不能一概重试或一概停机，而是依据副作用确定性做严格分流：

1. **自动指数退避恢复类（`ExecutionFailure.Retryable`）**：
   包含 `transient_infrastructure`（连接池耗尽、网络超时、死锁回滚、Statement 关闭）、`commit_unknown`（目标事务 `COMMIT` 阶段连接中断）、`local_release_unconfirmed` 与 `capture_not_ready`。
   - **处置**：`TableActor` 保留当前任务运行意图，按 $\min(30\text{s},\; 2^{\text{attempt}-1}\text{s})$ 退避（默认最多 8 次）后重建表级流，通过重读 `J` 并核对 `T` 的 `group_ledger` 消解未决状态。
   - 若连续退避达到上限仍未恢复，错误码自动升级为 `retry_budget_exhausted` 并转入持久 `PAUSED`。
2. **立即安全熔断类（Fail-Closed `PAUSED`）**：
   包含 `protocol_conflict`（同一 $I_g$ 在目标账本中摘要不匹配）、`schema_incompatible`（检测到删列、列类型窄化等非安全 DDL）、`target_owner_conflict`（`pekko_bootstrap_targets` 归属权不匹配）及 `unclassified_failure`。
   - **处置**：不消耗重试周期，立即将控制表任务状态置为 `PAUSED`，写入经过正则脱敏（自动抹除 `password=...` 等凭据）的 `failure_detail`，等待人工排查修复后通过 `POST /api/v1/cdc-tasks/{id}/resume` 显式恢复。

### 3.5 三层有界状态在线回收（GC）设计及安全条件

常驻运行下，三类历史数据按各自的生命周期条件独立回收：

| 回收对象 | 触发位置与频率 | 允许删除的精确前置条件 | 破坏边界的防护措施 |
|---|---|---|---|
| **1. `L` 中的 `GROUP` 数据帧** | `CdcCaptureRuntime` 周期性后台任务 | 帧所属 `subscription_id` 的已验证消费者水位 `acked_seq >= frame.seq`，且该帧不在任何未完成快照窗口围栏（`B / LOW / HIGH / F`）保护区间内 | 按订阅独立计算可删上界，单次小批量 `LIMIT` 删除避免长事务锁表；暂停表由 `per-table-max-log-bytes` 配额熔断兜底 |
| **2. `L` 中的历史 `ACK` 帧与物理表空间** | `CdcCaptureRuntime` + [`CaptureLogPhysicalReclaimer`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureLogPhysicalReclaimer.scala) | 新的检查点锚点已持久封存，且没有任何 `B_PENDING` 或活跃恢复锚点引用更早的 `ACK` 节点 | 始终保留最新锚点及之后的所有 `ACK` 帧；满足空间回收阈值时在低峰窗口执行受控表空间整理 |
| **3. 目标库 `pekko_sync_cdc_group_ledger`** | [`MySQLCdcApplyEngine.maybeTrimGroupLedger`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sink/MySQLCdcApplyEngine.scala)（按库每 60 秒节流触发一次） | `committed_at < UTC_TIMESTAMP(6) - INTERVAL retention MINUTE`（默认 `retention = 60` 分钟），单次 `LIMIT 5000`；首次运行自动以 `ALGORITHM=INPLACE, LOCK=NONE` 补齐 `committed_at` 索引 | 见下方时序安全性约束推导 |

**目标账本滑动窗口裁剪的安全性推导**：
设目标账本保留时长为 $T_{\text{retain}} = 60\text{ min}$，JDBC 套接字超时为 $T_{\text{socket}} = 30\text{ s}$，`TableCdcGraph` 最大进度合并延迟为 $T_{\text{coalesce}} = 500\text{ ms}$。
某个已写入目标库 `T` 的事件组 $I_g$ 发生重放的唯一途径是：**`T` 提交成功，但对应的 `J.deltaAfter` 尚未推进**。
- 若 Worker 正常存活，`J` 至多在 $T_{\text{coalesce}} = 500\text{ ms} \ll T_{\text{retain}}$ 内推进；一旦 `J.deltaAfter` 越过该帧，重启永远只从 `deltaAfter` 之后拉取 `L`，不再访问旧账本；
- 若 Worker 在 `T` 提交途中发生网络僵死或进程崩溃，旧连接至多存活 $T_{\text{socket}} = 30\text{ s}$；
- 唯一需要注意的运维边界是：**如果某张表在 `T` 提交成功、`J` 未更新的瞬间恰好崩溃进入 `PAUSED` 停机超过 60 分钟，人工恢复时该最后一批（至多 $K$ 个合并批次）的账本记录可能已被其他同库活跃表的滑动裁剪清理**。由于普通业务写入走幂等 `INSERT ... ON DUPLICATE KEY UPDATE`（基于 `FULL` 镜像全列覆盖）与幂等 `DELETE WHERE pk = ?`，重放这几个批次在单主键及无主键迁移场景下仍收敛到相同行状态；若业务对超长停机窗口后的跨主键迁移组重放有严格审计要求，可将 `ledger-retention-minutes` 调大至大于最大人工故障响应 SLA（例如 24–72 小时）。把这个隐含假设明确写出来，是配置该参数时的必要依据。

---

## 4. 关键故障窗口分析（Failure Windows）

| 故障切点 | 持久证据表现 | 恢复行为 |
|---|---|---|
| **`T` 提交的网络响应丢失（`08S01`），实际服务端已提交** | 抛出 `CommitUnknown`；`J` 未推进；`group_ledger` 中已存在该批次 $I_g$ | `TableActor` 1 秒后退避重试同一批次，账本命中返回 `AlreadyCommitted`，补齐 `J` 后继续正常流 |
| **`T` 提交的网络响应丢失，实际服务端已回滚** | 抛出 `CommitUnknown`；`J` 未推进；`group_ledger` 与业务表均无该批次记录 | 退避重试同一批次，账本未命中，正常执行写入并推进 `J` |
| **分片重平衡期间，旧 Worker 延迟尝试更新消费者水位** | 新 Worker 已向 `event_journal` 写入更高 `sequence_number` 的事件 | 旧 Worker 在 `BootstrapJournalProgressVerifier` 的 `FOR SHARE` 查询中发现 `r.next() == true`，断言失败回滚，不会用旧水位覆盖新进度 |
| **状态库中 `L` 的历史帧被人为删除导致 `D` 锚点断链** | `verifiedOffsetSequence` 回溯 `parent` 失败或摘要不匹配 | Capture 启动阶段直接拒绝进入 `ADMISSION_READY` 并报错，防止在日志空洞上静默运行 |

---

## 5. 设计代价与未覆盖边界（Trade-offs & Open Limits）

1. **状态表与校验查询复杂度**：相比只存单一 Offset 的方案，本协议额外维护了 `event_journal`、`pekko_capture_consumers_v1`、`pekko_bootstrap_targets` 与 `ACK` 锚点校验逻辑。每次消费者水位刷盘都包含一次同库 `event_journal` 的 `FOR SHARE` 读取校验（已通过第 2 节所述的批次合并刷盘将调用频率降低 80% 以上）。
2. **管理员级篡改不在防护范围内**：`ACK` 摘要链与 `BootstrapJournalProgressVerifier` 用于防御分布式进程竞态、半提交故障与过期 Actor 残影，不属于密码学防篡改系统；拥有状态库写权限的外部人员若同时修改日志表与事件表，协议无法自行恢复。
3. **长时 `PAUSED` 与账本保留窗口的耦合**：如 3.5 节所析，`group_ledger` 采用基于时间的滑动窗口而非基于全局最小 `J` 水位的引用计数（因为目标库不能反向跨库查询状态库所有任务的 `J`），因此生产配置 `ledger-retention-minutes` 应大于预期的人工排障恢复窗口。
