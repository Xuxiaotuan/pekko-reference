# Pekko CDC（二）：一条变更怎样从 Binlog 走到目标表

作者：xuyinyin

[系列导读](README.md) · [第一篇：一条 Binlog，怎样服务多表](01-why-pekko-for-resident-cdc.md) · [第三篇：提交结果未知时如何恢复](03-real-mysql-journal-failure.md) · [第四篇：从存量扫描切到实时流](04-batch-to-stream-low-high.md) · [第五篇：和 Flink CDC 的取舍](05-pekko-vs-flink-cdc.md)

业务把 `orders.id` 从 `30` 改成 `130`。在关系模型里这是一项主键更新；在 MySQL ROW Binlog 的解码结果里，它可能是旧键删除和新键创建。更棘手的是，这两条记录可能落在相邻的 Debezium 回调里。

如果 Capture 先确认删除，再等创建，那么在两次回调之间崩溃时，恢复点就可能越过一个不完整的逻辑变更。本文从这个反例出发，沿事件组、共享日志和目标账本走一遍数据路径。

## 物理坐标不是逻辑身份

`(binlog file, position)` 定位一个物理事件，不一定定位唯一一行：一次 `UPDATE_ROWS_EVENT` 可以包含多行，它们共享事件坐标。项目还使用行序号 `row`，并结合复制协议身份、generation、source lineage、库表信息，计算确定性的 `groupId`。

普通插入、更新和删除形成单成员组。主键迁移由 `pk.d` 和 `pk.c` 两个成员按顺序组成同一组。成员身份与组身份区分开来：组代表可原子重放的逻辑单位，成员标记这组操作里的具体角色。

```scala
final case class MySQLCdcGroup(
  groupId: String,
  members: Vector[(String, MySQLCdcEnvelope)]
)
```

组身份的用途不是让数据“看起来唯一”，而是让重放与当时的批次形状脱钩。同一个源事件无论这次被放进哪个 Worker 批次，都能得到相同组 ID；目标端还会校验证据摘要，避免同一 ID 被不同内容冒用。实现见 [`MySQLCdcGroup`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala) 和 [`MySQLCdcGroupAssembler`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala)。

## 回调前缀屏障：先覆盖，再确认

`SharedMySQLCapture` 为尚未覆盖的 Debezium 回调保留 `Pending`。普通组写入 `pekko_capture_log` 后，回调对应的未完成计数减少；控制标记要等事务 `END` 才能绑定，主键删除半组则要等后续创建配对。确认器只检查队首连续完成的回调。

```mermaid
sequenceDiagram
  participant D as Debezium
  participant C as SharedMySQLCapture
  participant A as GroupAssembler
  participant L as Capture Log L
  D->>C: 回调 A: DELETE(id=30)
  C->>A: 暂存主键迁移半组
  Note over C: 保留 A 的句柄，尚不能确认
  D->>C: 回调 B: CREATE(id=130)
  C->>A: 校验旧键、新键及源坐标
  A->>L: 追加完整事件组
  L-->>C: 返回持久序号和覆盖证据
  C->>D: 按 A、B 的顺序确认连续前缀
```

这个机制像一个有界的前缀屏障：后面的普通回调可以先完成自身处理，但只要队首还有未闭合记录，源端确认就不能越过它。队列有数量和驻留字节上限；超限时系统必须显式失败，不能靠丢弃半组来“恢复吞吐”。

要区分两个时刻：调用 `markProcessedAndFinished()` 表示 Capture 通知 Debezium 这段输入已被覆盖；Debezium Offset `D` 何时刷盘，是另一层持久化结果。当队列中仅有单个待确认回调且末尾没有悬空的主键删除半组时，`SharedCaptureCallbackRouter` 会通过 `MySQLCaptureStore.appendBatchAndCover` 将 `GROUP` 批量写入、订阅 `last_group_seq` 推进、加密哈希链 `ACK` 证明帧及 `pekko_capture_readers` 头游标（`next_seq, used_bytes, frontier`）合并进**单次状态库围栏事务**提交，既省去一半 `FOR UPDATE` 头锁与 InnoDB `COMMIT` fsync，也消除了“已落 `GROUP` 未落 `ACK`”的中间崩溃窗；跨回调主键迁移或控制帧则自动回退两阶段刷盘与前缀确认。之后重启时，Capture 还会验证 Offset 所声称的位置是否对应 `L` 中有效的 ACK 覆盖链。相关代码在 [`SharedMySQLCapture`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala) 与 [`MySQLCaptureStore`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala)；状态链的验证见第三篇。

## Artery 快路为何需要订阅前驱

事件写入 `L` 后，Capture 可以通过 Artery 把它推给目标表 Actor。Worker 也可以只轮询日志，但那样每批都要再次查询状态库。快路要解决的是延迟与读放大，不是可靠投递。

全局 `seq` 由一个捕获域中的多张表共享。例如表 A 收到序号 `105` 和 `108`，中间的 `106`、`107` 可能属于表 B。因此 `108 != 105 + 1` 不代表 A 丢了消息。Capture 为每个订阅记录上一条该表组序号 `prevSubscriptionSeq`：若 Worker 期待 `105`，只有后继的 `prevSubscriptionSeq == 105` 才能直接衔接。若前驱不匹配、Schema 变化要求切批或队列状态失效，Worker 放弃不连续快路并从 `L` 按订阅游标回读。

```text
全局 L:   100(A) ─ 101(B) ─ 105(A) ─ 106(B) ─ 108(A)
订阅 A:   100 ───────────── 105 ───────────── 108
前驱:      -               100               105
```

这是一个很实用的工程折中：日志承担耐久性和顺序依据，Actor 内存队列承担尽力而为的低延迟。为了让冷表与切主后的首批数据也不退化回 SQL 轮询，`MySQLCaptureStore` 会结合订阅 `last_group_seq`、`F` 围栏与 `B` 序号持久恢复每张表的 `prevSubscriptionSeq`；而在未物化的冷 `TableActor` 收到推流自动唤醒时，`TableCdcGraph.materializeRecovered` 会在流图 `.run()` 拉取首个元素之前将唤醒推流帧预注入 `CapturePushInbox`，避免因 Actor `unstash` 晚于流图首次拉取而触发多余的 `Initial` 持久回读。它免掉了分布式快路的重传协议，但也意味着一旦真正出现序号缺口，必须能读到仍处于保留期内的日志。

## 目标端从哪一步开始可以判重

Worker 收到事件组后，目标端需要判断该逻辑单位是否已经提交。MySQL 路径把组证据写入 `pekko_sync_cdc_group_ledger`，并将对应业务 DML 放进同一目标事务：新组正常应用；相同组、相同摘要表示已提交，可跳过业务行；相同组但摘要不同属于协议冲突，应停止处理。

```text
BEGIN
  校验目标所有权和既有 group_id
  新组: 写组账本 + 写业务行
  COMMIT
        └─ 提交成功后，收据和业务结果一起可见
```

因此账本是提交收据，不是对业务表做事后猜测。状态库 `Journal J` 可以合并进度写入；若目标提交后 Worker 崩溃、`J` 还停在旧位置，恢复会重读该组，再让目标端收据判定是否重做。

注意这段证明依赖事务边界。并发 Sink 的每个分支必须保证它所认领的账本证据不会先于对应业务 DML 独立提交。项目曾在并行分桶路径发现过账本先行窗口，并已调整实现；旧失败证据留在[正确性修复记录](../research/2026-12-10-defect-parallel-apply-correctness.md)，不能与当前路径混为一谈。不同目标方言和二级唯一约束也会改变可用的并行策略。

## 批次归并不能越过语义边界

多个键互不相关时，可以按目标主键分桶并在每个键的因果顺序内并发提交。连续更新同一键时，批内归并能减少重复 SQL；删除、插入、主键迁移和 Schema 切换则要保留足以重建结果的顺序。

例如 `Create(k) → Update(k) → Delete(k)` 在稳定流里可能折叠成零次业务行写入，但快照回放期间，某个异时快照分片可能已经写入 `k`。此时删除不能简单抵消，否则残影会留下。归并规则必须知道自己处于 `STREAMING` 还是 `REPLAYING` 相位。

项目里的 `SubSpanBatchPipeline`、显式编译的多行 `INSERT VALUES (...),(...) ON DUPLICATE KEY UPDATE` / 单主键 `DELETE ... WHERE pk IN (...)` 批写与阶段感知折叠都是在这些约束内优化。早期集群对照因共享环境噪声较大未能剥离单表流水线收益；2026 年 12 月 14 日在隔离容器中固定严格相等的总资源复测（5,000 行预热 + 20,000 行事务突发，30 次运行双端 25,001 行 SHA-256 全部一致）后，多行批写、单次解析 `SubSpan` 4 通道流水线与 `appendBatchAndCover` 单事务合并在 `3 × 1 CPU / 1.5 GiB` 单核下将吞吐中位数从 `1,113.44` 提升 **144.8%** 至 **2,725.55 行/秒**，在 `3 × 2 CPU / 1.5 GiB` 双核等资源下进一步提升 **49.3%** 至 **4,068.55 行/秒**（单轮最高 **4,362.08 行/秒**，P95 **3,371 ms**），将与双核 Flink CDC（`p=2`，中位 `11,670.82 行/秒`）的单表短突发差距收窄至中位 **2.87 倍**（配对轮最低 **2.60 倍**）。详细样本见[论文重写定稿](../research/2026-12-06-pekko-cdc-sharded-actor-cdc-paper-rewrite.md)与[对照测量档案](../research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)。

一条主键变更现在有了稳定身份、持久覆盖位置、可缺口回退的传输路径和目标收据。下一篇讨论最棘手的交界：目标可能已提交，但 Worker 没收到 `COMMIT` 回复。