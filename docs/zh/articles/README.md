# 从共享捕获到表级执行：Pekko CDC 五篇内核剖析

作者：xuyinyin

一个源实例只有一条 Binlog 流，业务却希望按表接入、暂停和恢复。新表需要先复制存量，再无缝追上增量；某张表变慢或遇到不兼容变更时，其他订阅最好仍能工作。这个系列沿着一张新表 `orders_06` 的接入过程，解释 Pekko CDC 如何拆分捕获、执行与恢复。

阅读顺序是一条数据路径：先看共享 Reader 和表级执行，再跟随一条主键更新，接着处理提交结果未知，随后证明快照如何追到实时，最后与 Flink CDC 对照。源码机制放在各篇正文，形式化证明、完整样本与限制集中在[论文重写定稿（@ `ed8a9ae`）](../research/2026-12-06-pekko-cdc-sharded-actor-cdc-paper-rewrite.md)与[验证档案](../research/2026-12-12-pekko-cdc-correctness-validation.md)。

## 系统结构

Capture 按捕获域读取源 Binlog，将已路由事件持久化到共享日志 `L`；Worker 按表运行快照与流式消费。Debezium 和外部控制 API 位于 Capture，表级 Actor、快照工作和目标 Sink 位于 Worker，共享协议、日志和 Journal 基础设施放在 `common`。

```text
MySQL Binlog ─► Capture ─► 持久共享日志 L ─► 表级 Worker ─► 目标表
                                      ▲           │
源表基线 ────────────────────────────┘           ├─► Journal J
                                                  └─► 目标收据 T
```

这套结构不提供跨表事务的瞬时原子可见性，也不内置多流 Join 或窗口计算。共享日志会增加状态库写入和存储依赖；表级执行则带来更细的订阅控制与恢复边界。单表暂停不会自动隔离共享 Capture、状态库或目标端等所有共同依赖，因此故障隔离必须结合故障类型描述。

## 五篇目录

| 篇目 | 要回答的问题 |
|---|---|
| [一：一条 Binlog，怎样接入一万张表](01-why-pekko-for-resident-cdc.md) | 为什么把源捕获共享、把表消费拆开？目录规模、活跃实体和并发资源如何区分？ |
| [二：一条变更怎样从 Binlog 走到目标表](02-source-and-recovery-contract.md) | 主键迁移怎样跨回调组成事件组？Artery 快路如何在缺口时回到持久日志？ |
| [三：COMMIT 回复丢了，恢复从哪里开始](03-real-mysql-journal-failure.md) | `D/L/J/T` 各自证明什么？目标结果未知和旧 Worker 延迟时如何判断？日志回收又会缩短什么恢复范围？ |
| [四：一张新表怎样从快照切入实时流](04-batch-to-stream-low-high.md) | 为什么跨连接续扫会漏行？`B`、`F` 和 `(B,F]` 在什么前提下收敛？ |
| [五：表级 Actor 与 Flink CDC，取舍在哪里](05-pekko-vs-flink-cdc.md) | 两种状态组织方式如何影响加表、故障处理、资源成本和团队维护责任？ |

## 证据怎么读

正文中的源码行为、故障注入结果和性能测量不是同一种证据。所有数字都应连同测试日期、资源规格、工作负载、样本数和计时边界一起阅读。万表登记不代表万表活跃吞吐；从任务提交到目标齐行也不等于纯扫描速度。负面结果和未验证边界同样保留在[论文重写定稿](../research/2026-12-06-pekko-cdc-sharded-actor-cdc-paper-rewrite.md)与[验证档案](../research/2026-12-12-pekko-cdc-correctness-validation.md)，避免正文的单个数字被误读成普遍结论。
