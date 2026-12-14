# Pekko CDC（三）：COMMIT 回复丢了，恢复从哪里开始

作者：xuyinyin

[系列导读](README.md) · [第一篇：一条 Binlog，怎样服务多表](01-why-pekko-for-resident-cdc.md) · [第二篇：一条变更的旅程](02-source-and-recovery-contract.md) · [第四篇：从存量扫描切到实时流](04-batch-to-stream-low-high.md) · [第五篇：和 Flink CDC 的取舍](05-pekko-vs-flink-cdc.md)

目标 MySQL 已经收到 `COMMIT`，但网络在回复返回前断开。Worker 不知道事务到底提交还是回滚。跳过这批可能丢数据；重试又可能重复执行。恢复逻辑必须面对这个“提交结果未知”，不能把超时当成失败，也不能把连接关闭当成回滚证据。

## 四份状态，回答四个不同问题

跨库 CDC 没有一个事务同时涵盖源端位点、共享日志、Worker 进度和目标业务数据。Pekko CDC 把证据放在四个状态域：

| 符号 | 位置 | 它能证明什么 |
|---|---|---|
| `D` | Debezium Offset | Capture 重启时从哪个源端位置继续 |
| `L` | 状态库共享日志 | 哪些事件组已持久覆盖，Worker 还能重读什么 |
| `J` | Pekko Persistence Journal | 该表接受到哪个阶段和恢复游标 |
| `T` | 目标表与组账本 | 业务变更是否随对应的事件组收据提交 |

它们组成两条因果链，而不是一条 `T → J → L → D` 的线性顺序：

```mermaid
flowchart LR
  subgraph Capture[捕获侧]
    L["L: 事件组持久覆盖"] --> ACK["确认 Debezium 回调前缀"] --> D["D: Offset 持久化"]
  end
  subgraph Worker[消费侧]
    READ["从 L 读取"] --> T["T: 目标事务提交"] --> J["J: Journal 进度"] --> FLOOR["L: 消费水位投影"]
  end
```

捕获侧的 ACK 证明源位置已被日志覆盖；消费侧的 `J` 可以短暂落后于 `T`。这两条链的故障切点不同，应分别核验。

## 提交未知时重读并让目标裁决

假设 Worker 从 `J` 恢复时仍指向旧游标。它从 `L` 重新读取这组数据，并用确定性的组 ID 和摘要查询目标账本：

1. **找到相同收据**：对应目标事务已提交，跳过业务 DML，并将 Worker 进度补到新位置。
2. **没有收据**：没有观察到该组的已提交证据，重新在目标事务中应用业务行和收据。
3. **组 ID 相同、摘要不同**：这是协议身份冲突，不能把它当作普通重试。

```text
Worker                         Target
  │── BEGIN; ledger + rows ─────►│
  │── COMMIT ──────────────────►│
  │◄── TCP reset, no reply ─────X
  │
  ├─ 重启，从旧 J 游标重读 L
  └─ 查询 group_ledger：已有收据就跳过，没有则重新应用
```

这个裁决的关键前提是：收据与对应业务写入在同一个目标事务中提交。若有一条路径先独立提交账本、再写业务表，那么账本存在并不能证明业务数据已落地。批次并行化、分桶提交和二级唯一键都可能改变实际事务边界，必须逐条路径检查。

项目中的真实故障实验曾停在目标提交之后、Journal 持久化之前，并比较同一输入的重放结果。旧实现对某些重新分批后的恢复未能保持一致；这推动事件身份从“运行时批次”改为稳定的逻辑事件组。历史失败材料很重要，但它们不能被当成当前实现已经通过同样故障注入的证据。[历史 COMMIT 故障材料](https://github.com/Xuxiaotuan/pekko-reference/tree/14476fe/support/docs/experiments/2026-11-22-graph-fence-v2)

## 旧 Worker 的水位为何必须重新验

Cluster Sharding 迁移实体后，旧 Worker 可能仍有一个迟到的数据库操作。若它把过期消费位置写进共享水位，回收器就可能认为某些日志已经不再需要。`BootstrapJournalProgressVerifier` 因此会检查进度凭证对应的持久化事件，并在写水位的事务里锁定读取结果，拒绝已被后继 Journal 事件取代的旧凭证。

```sql
SELECT sequence_number, deleted, event_payload, event_ser_id, event_ser_manifest
FROM event_journal
WHERE persistence_id = ? AND sequence_number >= ?
ORDER BY sequence_number
LIMIT 2 FOR SHARE
```

读取一行验证凭证，两行则表示凭证后面已有新进度，旧持有者不能继续投影。这个检查保护的是 Journal 凭证到消费水位的投影，不代表所有日志删除路径都已由它证明安全。

这里有一个必须正面说明的实现边界：常规消费确认推进 `observed_floor`，独立 Journal 核验维护 `journal_floor`，而当前分区回收使用 `observed_floor`。因此，不能拿 `journal_floor` 的锁定验证替代对实际 GC 下界的审计。要证明分区回收安全，必须继续检查 `observed_floor` 如何推进、缺少消费者记录时如何处理、活动快照围栏如何保护，以及分区边界如何计算。

## Purge 会缩小能够恢复的历史

`L` 的 GROUP 数据、ACK 链、长期控制帧和目标 `group_ledger` 都可能随运行时间增长。系统分别采用订阅消费水位清理 GROUP、检查点锚点限制 ACK 回溯、控制帧归档至 `pekko_capture_log_pinned` 后按 `RANGE(seq)` 物理删分区，以及对目标收据做受水位约束的保留裁剪。

这些回收动作服务不同的证明，不能合并成一句“日志已经 GC”。两类真实踩过的边界在 2026 年 12 月 13 至 14 日均已补齐闭环：第一，早期取消过的表重新订阅时曾因 `pekko_capture_consumers_v1` 残留旧水位指向已删分区而静默挂起，现由 `CaptureConsumerStore.isOrphanedLeftover` 仅在“引用帧已被回收 **且** 订阅已非 `CAPTURE_READY`”时安全清理孤儿行并重准入，而活跃订阅缺帧仍严格报错；第二，目标收据若只按时间 TTL 删除，停跑超过 TTL 的表恢复重放时会失去去重保护，因此新收据清理引入 `pekko_sync_cdc_ledger_floor` 与 `pekko_sync_cdc_ledger_positions`，要求“超龄 **且** 已被 `scope_floor` 覆盖”才可删除，越过已发布下界的迟到重放直接硬拒绝——该机制已在真实 MySQL 8.0.36 上跑通 65 分钟（3,904 秒、770 轮）连续 soak（跨越 60 分钟阈值后淘汰 59 条过期收据并拦截全部越界迟到重放），并在生产目标库 `target-mysql` 完成逻辑备份与在线迁移（13,732 条存量收据零损保留）。即便如此，把目标提交、Journal 持久化、水位投影和并发分区回收串进同一次运行做逐点断电故障矩阵，仍属于待补的后续验证。 [论文重写定稿](../research/2026-12-06-pekko-cdc-sharded-actor-cdc-paper-rewrite.md) · [12 月 12 日验收记录](../research/2026-12-12-pekko-cdc-correctness-validation.md) · [日志回收实现](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala)

## 当前结论的适用范围

可成立的条件化结论是：当事件组已完整写入 `L`，目标账本和业务行原子提交，Journal 进度凭证经验证，且恢复所需的日志与收据仍在保留范围内时，系统可以通过重读和目标判重处理提交未知。

这不是跨表全局一致性检查点，也不保证任意长时间暂停、任意目标约束或所有 Sink 并发路径自动正确。恢复正确性不仅取决于提交协议，也取决于保留策略和重放 SQL 能否通过真实的目标约束。下一篇转到新表启动阶段：`B`、快照和 `F` 如何定义一次可追平的初始化区间。