# Pekko CDC 内核剖析（三）：跨存储域崩溃恢复与日志 Purge——`T / J / D` 如何对齐与回收

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

在 MySQL 内部，InnoDB Redo Log 与 Server 层 Binlog 分属两个模块，为了防止宕机后主从不一致，内核不得不维护内部两阶段提交（2PC）或在崩溃恢复时扫描尾块按 XID 对齐。放到外部 CDC 系统里，这个问题被进一步放大：源端读取位点 **`D`**（Debezium Offset 表）、表级消费进度 **`J`**（Pekko Persistence `event_journal`）与目标业务数据 **`T`**（目标库业务表 + `group_ledger`）干脆落在三个完全独立的事务域甚至不同物理实例上。

本文拆解两件事：一是进程死在任意两个存储域交接点时，恢复代码具体读哪张表、按什么规则对齐 `T / J / D`；二是为支撑恢复而写入的 `GROUP` 帧、`ACK` 帧和目标库 `group_ledger`，如何在不破坏证明链的前提下像 InnoDB Purge 一样持续在线回收。

## 0 结论

跨存储域恢复之所以不能写一句“重启后从上次保存的 Binlog Offset 继续扫”，是因为 `T`、`J`、`D` 记录的是三件维度不同的事，彼此既不能比大小，也不能互相顶替：

- **`D` 只代表源端日志落盘进度**，且只有在 `pekko_capture_log` 中核验完 `ACK` 父子链无断层后才可采信；通过 `pekko_capture_ack_checkpoints_v1` 锚点折叠，启动回溯深度被锁死在最近 `256` 个 `ACK` 节点以内。
- **`J` 只代表表级回扫起点与日志保留下界**。推进消费者水位 `observed_floor` 是不可逆操作（会触发日志物理删除），因此必须在同一状态库 `REPEATABLE READ` 事务内用 `SELECT ... LIMIT 2 FOR SHARE` 交叉核验 `event_journal` 最新事件未被删除且无后继抢占写者。
- **`T` 是消解未决提交（`CommitUnknown`）的最终裁决者**。遇到 `COMMIT` 阶段网络闪断（`08S01`）或 `J` 合并刷盘前宕机，重启统一从旧 `J.deltaAfter` 重读，由目标库 `group_ledger` 决定跳过还是补写。
- **常驻空间靠 `RANGE (seq)` 滚动分区 $O(1)$ `DROP PARTITION` + 三层独立水位 Purge 收敛为常数**：先将控制/Schema/围栏帧转存至 `pekko_capture_log_pinned` 后直接按分区元数据秒级淘汰历史日志，再配合订阅级 `observed_floor`、锚点下界（扣除活跃围栏 `pinned` 集合）与 60 分钟滑动时间窗清理目标库 `group_ledger`。

![四状态域崩溃恢复与共享日志 O(1) 滚动分区回收全景](../../assets/crash-recovery-and-partition-gc.svg)

---

## 1 三个真实崩溃切点的交错推演

与其罗列抽象公式，不如直接看线上最容易撞上的三个故障切点，追踪代码在重启那一刻看到的数据状态与分支走向。

### 切点一：目标端发出 `COMMIT` 后连接断开（`08S01` 提交结果未知）

这是数据库客户端最棘手的异常：`MySQLCdcApplyEngine` 执行到 `commitOrUnknown`（[`MySQLCdcApplyEngine.scala:289-295`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala)），TCP 连接突然被对端重置或超时，JDBC 抛出 `SQLRecoverableException("Communications link failure", "08S01")`。

```text
Worker                          Target MySQL
  │─── BEGIN; INSERT ledger; UPSERT rows ───►│
  │─── COMMIT ──────────────────────────────►│ (服务端可能已落盘提交, 也可能断连回滚)
  │◄─── ⚡ TCP Reset (08S01, 回复丢失) ───────X
  ▼
J 未更新 (仍停在旧 deltaAfter = 400)
```

此时客户端根本不知道目标库到底提交成功没有：如果直接放弃跳过，服务端万一回滚了就会永久丢数据；如果目标操作不是严格受账本保护的，盲目重跑就会重复叠加修改。

代码的处理链条分三步：
1. **异常包装**：`commit()` 捕获异常后显式包装为 `ExecutionFailure(ExecutionFailure.CommitUnknown, "target-commit", Some(batch.batchId))`；若提交虽返回但连接归还关闭阶段抛错，则由无反射跟踪器 `ConnectionCloseTracker`（[`BootstrapReplaySink.scala:62-78`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/BootstrapReplaySink.scala)）拦截包装为 `ReleaseUnknown`。
2. **状态机退避**：`TableActor` 收到流失败信号，`ExecutionFailure.Retryable` 将 `commit_unknown` 与 `local_release_unconfirmed` 判定为可自动恢复类别（[`ExecutionFailure.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala)），启动 1s 起步的指数退避定时器。
3. **重放裁决**：退避到期后，新流从 `J` 读取到的仍是 `deltaAfter = 400`，于是从 `L` 重新拉出同一批事件组（计算出的确定性 `groupId` 与 `evidence` 分毫不差）再次进入 `MySQLCdcApplyEngine`：
   - 若刚才服务端**其实已经提交了**：`fetchExistingGroupLedger` 查到所有 `groupId` 均已存在且 `evidence` 全等，`toApply` 为空，直接返回 `AlreadyCommitted` 并补刷 `J`；
   - 若刚才服务端**其实回滚了**：`fetchExistingGroupLedger` 返回空集，本轮正常写入账本与业务行并推进 `J`。两种情况最终状态完全一致。

### 切点二：分片重平衡期间，旧 Worker 延迟写入消费者水位

在 K8s 滚动升级或节点负载波动时，Cluster Sharding 可能把某张表的 `TableActor` 从 Worker-1 迁移到 Worker-2。设想下面这种险情：

```text
时刻 t1: Worker-1 正在跑表 A (已读到 seq = 500, 准备把消费者水位推到 500)
时刻 t2: 分片漂移, Worker-2 接管表 A, 写入新的恢复事件 (sequence_number = 91)
时刻 t3: Worker-1 刚才卡在网络上的水位更新事务终于缓过神来，试图改写 pekko_capture_consumers_v1!
```

如果任由过期实例改写消费者水位表（例如旧实例带着过期的恢复状态写覆盖，或者有人伪造收据推高水位触发 GC 误删日志），一致性就会被击穿。

为此，推进保留水位被收口在 `MySQLCaptureStore.projectBootstrapVerified` 中，强制调用 `BootstrapJournalProgressVerifier.verifyOn`（[`BootstrapJournalProgressVerifier.scala:11-48`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala)）。这段校验有两个硬卡点：

第一，传入的收据对象 `PersistedProgress` 构造函数是 `private[BootstrapJournal]` 的，且只能由 `BootstrapJournal` Actor 亲手调用 `issueProgress` 登记进进程内的 `WeakHashMap`（`BootstrapJournal.scala:84-108`）；任何反序列化拼装或外部构造的对象在第一行 `require(BootstrapJournal.isActorIssuedProgress(receipt))` 就会被拦住。

第二，在更新 `pekko_capture_consumers_v1` 的**同一个 `REPEATABLE READ` 数据库事务**内，直接去锁查底层事件溯源表 `event_journal`：

```scala
// BootstrapJournalProgressVerifier.scala:32-46
val q = c.prepareStatement(
  "SELECT sequence_number,deleted,event_payload,event_ser_id,event_ser_manifest " +
  "FROM event_journal WHERE persistence_id=? AND sequence_number>=? " +
  "ORDER BY sequence_number LIMIT 2 FOR SHARE")
q.setString(1, receipt.persistenceId)
q.setLong(2, receipt.sequenceNr)
val r = q.executeQuery()
require(r.next() && r.getLong(1) == receipt.sequenceNr && !r.getBoolean(2),
  "latest bootstrap Journal event missing or deleted")
val event = serialization.deserialize(r.getBytes(3), r.getInt(4), r.getString(5)).get match {
  case x: BootstrapJournal.Advanced => x
  case _ => throw new IllegalArgumentException("unexpected bootstrap Journal event")
}
require(event.state == receipt.state && !r.next(), "bootstrap Journal progress changed")
```

注意 SQL 末尾的 **`LIMIT 2 FOR SHARE`** 和最后一行的 **`!r.next()`**：
如果 Worker-2 已经接管该 `persistenceId` 并写入了 `sequence_number = 91` 的新事件，那么拿着 `sequenceNr = 90` 的旧 Worker-1 查出来就会有两行记录，`!r.next()` 立即为 `false`，整个水位更新事务当场抛异常回滚。

*(顺带补充两处关键生产加固：① [`CaptureConsumerStore.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala) 推进消费水位时对 `pekko_capture_gc_state_v1` 仅拿相容共享锁 `FOR SHARE` 并锁自身 `consumer_id FOR UPDATE`，彻底消除了千表 Worker ACK 与主 Capture 追加线程在 `pekko_capture_readers` 上的跨角色排他锁争抢；② [`BootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala) 配置了 `RetentionCriteria.snapshotEvery(100, keepNSnapshots = 2).withDeleteEventsOnSnapshot`，既保留最新 `100~200` 条未删事件使 `LIMIT 2 FOR SHARE` 僵尸围栏 100% 完好，又将运行数月后的钝化唤醒重放步数硬封顶在 `<= 100` 步以内。)*

### 切点三：不可自愈的契约破坏（何时必须原地停机？）

自动退避重连不能滥用。如果源端把 `amount BIGINT` 窄化成了 `SMALLINT`，或者目标表被人工清掉了 `pekko_bootstrap_targets` 认领行，重试一万次也是错。

`ExecutionFailure.classifyMessage` 将错误严格划为两道分水岭：
- **基础设施抖动**（连接池借用超时、死锁 `40001`、网络断连 `08S01`、`No operations allowed after statement closed`）$\to$ 走 `TableActor` 退避自愈（最多 8 次，耗尽升格为 `retry_budget_exhausted`）；
- **语义与所有权冲突**（`protocol_conflict`、`schema_incompatible`、`target_owner_conflict`）$\to$ **0 次重试**，直接落入 `PAUSED`，把脱敏后的根因写入 `pekko_cdc_tasks_v1.failure_detail`，交由运维排查后调用 `/api/v1/cdc-tasks/{id}/resume` 恢复。

### 切点四：生产 K8s 实测踩出的两个深水区边界——`Resync` 代际竞态与 `EventSourcedBehavior` 包重构迁移

在真实 K8s 集群经历多轮灰度演进与批量表重刷（`Resync`）时，我们还抓到了两处教科书很少提及、却在长生命周期常驻引擎中必现的状态演化隐患：

1. **同表 `Resync` 世代交替时的 `STOP` 围栏竞态与 `CANCELED` 复活防御**  
   当运维对单表发起 `POST /api/v1/cdc-tasks/{id}/resync` 时，控制面会将旧代任务 `g1` 标记为 `desired_state = CANCELED`（需要向源库 `pekko_capture_control` 打入 `STOP` 标记并等待 Binlog 闭合 `K`），同时立即插入同源表的新代任务 `g2`（`desired_state = RUNNING`）。这里藏着两个并发陷阱：
   - 若 [`CdcCaptureRuntime.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CdcCaptureRuntime.scala) 的 `reconcileSubscriptions` 先扫描 `RUNNING` 任务再去处理 `CANCELED` 任务，或者在 `g1` 的 `STOP` 标记尚未流经 Debezium 闭合前就急着为 `g2` 注册订阅，`SharedMySQLCapture` 会检测到同一张物理源表存在未闭合的旧活跃订阅而抛错，导致新创建的 `g2` 无辜跌入 `PAUSED`；
   - 与此同时，若 `g1` 在被取消的那一刻恰好有一批在途 SQL 异常回调 `CdcTaskStore.updatePhase(..., PAUSED)`，无条件 `UPDATE` 会把已经 `CANCELED` 的僵尸任务重新改写回 `PAUSED`！  
   因此内核固定了四条铁律：（a）`resync` 串行等待 `oldRef.ask(Stop)` 确认停机并在任务表记录 `replaces_task_id = g1`；（b）`reconcileSubscriptions` 严格按 **`CANCELED` 退订先于 `RUNNING` 准入** 执行；（c）[`BootstrapTarget.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala) 在 `target_key FOR UPDATE` 事务内识别合法的世代接管凭证（`r("bootstrap_id") == replacesTaskId`），原子清空旧目标表与旧收据并将 `bootstrap_id` 无缝过户给 `g2`；（d）[`CdcTaskStore.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStore.scala) 所有状态回写均附带 `AND desired_state <> 'CANCELED'` 单调护栏。

2. **持久化事件日志 `event_journal` 的跨模块重构兼容性（`LegacyBootstrapJournalMigration`）**  
   在将工程重构拆分为 `common / capture / worker` 三模块时，`BootstrapJournal` 的全限定类名从旧包迁入了 `cn.xuyinyin.magic.cdc.journal.BootstrapJournal`。代码编译打包一切顺利，但一部署到已有存量任务的 K8s 状态库上，存量 `TableActor` 恢复回放 `event_journal` 时立即抛出 `NotSerializableException`——因为数周前写入数据库的 `event_ser_manifest` 与内嵌 JSON 类型标记依然写着旧类名！  
   这提醒我们：**任何写入 `EventSourcedBehavior` 持久表的事件类都是跨版本公开存储协议**。我们把写入方清单记进了每一行进度：[`BootstrapProtocol.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapProtocol.scala) 保存 `manifest`，[`BootstrapJournalProgressVerifier.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala) 回读 `event_ser_manifest`，解不出的行会被明确拒绝而不是静默误读。需要说清边界：早年用于翻译拆分前清单的 `JacksonMigration` 桥已在 `0d73b61` 一并退役，因此**由 `common/capture/worker` 拆分之前的版本写入的 journal 必须在升级前排空**。这是一条已知约束，不是自动迁移——守住它比调试一份半解码的 journal 便宜得多。

---

## 2 源端 `D` 的可信化：从 7,110 节点全链回溯爆预算到锚点折叠

再看捕获侧：当 `SharedMySQLCapture` 重启时，它从状态库的 Debezium Offset 表读出上次刷盘的 Binlog 位点 `D`。为什么不能直接拿这个 `D` 启动引擎，而要先去 `pekko_capture_log` 里做一轮 `verifiedOffsetSequence(offset)` 核验？

因为 Debezium 的 Offset 表刷盘与 `pekko_capture_log` 写入不在同一个事务路径里。捕获器必须确认：**`D` 所声称的那个位点，确实在 `L` 中有对应的 `ACK` 帧，且沿着 `ACK` 的 `parent` 指针往回找，中间没有任何断链或帧摘要损坏**。

在早期版本里，校验函数（保留在 `CaptureAckProof.inspect`，[`CaptureAckChainStore.scala:13-76`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala)）采用最耿直的做法：从当前 `head` 一路顺着 `parent` 查到创世第 1 条 `ACK`，为了防止死循环设了 `count < 4096` 和 `15s` 的硬预算。结果在 K8s 真实常驻集群跑出 **7,110 条 `ACK`** 时，启动和回收直接撞上 `ACK proof budget exceeded` 停摆了——这暴露了一个典型的设计缺陷：**常驻系统的启动恢复复杂度绝不能是总运行时间 $O(\text{History})$ 的函数**。

怎么把回溯复杂度砍成常数 $O(1)$？答案是引入一张只有一行的检查点锚点表 `pekko_capture_ack_checkpoints_v1(capture_id, checkpoint_seq, checkpoint_digest, updated_at)`：

既然后台守护线程已经核验过序号 `ckptSeq` 及其之前整条链是完好无损的，并把 `(ckptSeq, ckptDigest)` 封存在锚点表里，那么下次 `verifyChain` 从最新 `head` 往回走时，**只要碰上 `seq == ckptSeq && digest == ckptDigest`，就无需再往创世方向多走一步**：

```scala
// CaptureAckChainStore.scala:176-197
private def verifyChain(c: Connection, head: Long): Unit = {
  val ckptOpt = rows(c,
    "SELECT checkpoint_seq, checkpoint_digest FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id=?",
    captureId).headOption.map(r => r("checkpoint_seq").toLong -> r("checkpoint_digest"))

  var next = Option(head)
  while (next.nonEmpty) {
    val seq     = next.get
    val current = frame(c, seq)
    require(current("kind") == "ACK", "invalid capture proof chain")
    // 命中已验证锚点且摘要吻合：立即短路返回，回溯深度永远不超过 retainRecentAcks (默认 256)!
    if (ckptOpt.exists { case (ckptSeq, ckptDigest) => seq == ckptSeq && current("digest") == ckptDigest }) {
      return
    }
    ...
    next = if (p("parent") == JsNull) None else Some(checkParent(p("parent")))
  }
}
```

同时，如果某条 `ACK` 所引用的早期业务 `GROUP` 帧已经被下文讲的消费者 Purge 合法删掉了怎么办？看 `verifyReferencedFrame`（`CaptureAckChainStore.scala:199-214`）的处理：若该 `GROUP` 帧仍在表中，则解压校验其摘要与 `ACK` 引用摘要一致；若因低于消费者水位已被回收（查询为空），则放行继续校验 `ACK` 主干链。这样既保住了未消费区间的防篡改校验，又不会阻碍历史数据帧回收。

---

## 3 常驻运行的三层 Purge 机制（类比 InnoDB Undo Purge）

InnoDB 之所以能长年累月跑下去，靠的是后台 Purge 线程不断推进最老 ReadView 水位，把不再被任何活跃事务引用的 Undo Page 摘除复用；MySQL 8.0.30 的 `log_files_governor` 也是按最老 `Log_consumer` 水位回收 `#ib_redo` 文件。

同理，Pekko CDC 在常驻运行中会产生三类随写入量增长的历史记录：状态库 `pekko_capture_log` 里的 **`GROUP` 数据帧**、**`ACK / SCHEMA / BARRIER` 控制帧**，以及目标库的 **`pekko_sync_cdc_group_ledger` 幂等账本**。为了在高频写入下彻底根除 InnoDB B+Tree 大规模 `DELETE` 带来的页碎片与 Undo/Redo 写放大，当前内核采用**“第零层 `RANGE (seq)` 滚动分区 $O(1)$ 整块摘除 + 三层细粒度兜底 Purge”**的组合架构。

### 3.0 第零层基石：`RANGE (seq)` 滚动分区 $O(1)$ `DROP PARTITION` 与控制帧归档保活（`CaptureLogPartitionManager`）

如果只靠 `DELETE FROM pekko_capture_log WHERE seq < ?` 逐批删行，每写入 1,000 万帧就要再执行 1,000 万次二级索引与聚簇索引删除标记——不仅白白消耗一半状态库 IOPS，还会留下大量半满 B+Tree 页（`DATA_FREE` 空洞），逼着运维定期跑昂贵的 `ALTER TABLE ... ENGINE=InnoDB` 表重建。

既然 `pekko_capture_log` 的帧序号 `seq` 是严格单调递增的，为什么不能像 Kafka 分段日志（Log Segment）或时序库那样直接按 `RANGE (seq)` 分区，过期一整段就 `DROP PARTITION` 呢？

直接分区会撞上一个精妙的障碍：**`pekko_capture_log` 里不仅躺着短命的 `GROUP` 数据帧，还混着长命的 `PROFILE`、`SCHEMA`（历史多版本表结构定义）与未闭合 `BARRIER` 控制帧！** 如果一刀 `DROP PARTITION p_100000` 把整个分区物理删掉，某个滞后表回查旧版本 `SCHEMA` 指纹时就会找不到元数据。

[`CaptureLogPartitionManager.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala) 用一套非常干净的“**先救援长命控制帧，再 $O(1)$ 摘除密封分区**”协议解开了这个死结：
1. **无锁预分裂空尾分区（Zero-Copy Tail Split）**：表按 `PARTITION BY RANGE (seq)` 初始化为若干固定步长分区（默认 `100,000` 帧一段）加一个始终保持为空的哨兵尾分区 `p_max`（`VALUES LESS THAN MAXVALUE`）。当最新 `headSeq` 逼近最高有限分区上界时，后台提前对**尚无数据的空 `p_max`** 执行 `ALTER TABLE pekko_capture_log REORGANIZE PARTITION p_max INTO (PARTITION p_next ..., PARTITION p_max ...)`——由于移动行数为 0，元数据分裂在毫秒级瞬间完成；
2. **服务端零拷贝控制帧归档救援（Zero-Heap Control-Frame Rescue）**：当某个旧分区 `p_bound` 的上界严格小于全局安全下界 `globalSafeCeiling` 时，回收器利用二级索引 `idx_capture_kind_seq` 直接在数据库服务端执行 `INSERT IGNORE INTO pekko_capture_log_pinned SELECT ... WHERE kind IN ('PROFILE','SCHEMA','SCHEMA_DROP','BARRIER','B_INTENT','CANCEL')` 与 `SUM(OCTET_LENGTH(...))` 字节统计（**0 字节 `LONGTEXT` 拉回 Capture JVM 堆**，根除宽表分区回收 OOM）；
3. **$O(1)$ 物理文件级释放与分区级碎片整理**：确认控制帧全部归档后，直接执行 `ALTER TABLE pekko_capture_log DROP PARTITION p_bound` 毫秒级释放 `.ibd` 文件（[`CaptureLogPhysicalReclaimer.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/gc/CaptureLogPhysicalReclaimer.scala) 对 `RANGE` 分区表亦自动改用单分区 `OPTIMIZE PARTITION p_xxx` 避免 MySQL 8.0 `ERROR 1846`）。

### 3.4 双围栏在线无锁同态哈希对账器（`P7`：`LiveXorHashVerifier`）

为在源表持续高频写入期间做到**零停写、零锁表、$O(1)$ 内存**的金融级逐行逐列一致性证明，控制面提供 `POST /api/v1/cdc-tasks/{id}/verify`（[`LiveXorHashVerifier.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/verify/LiveXorHashVerifier.scala) + [`CdcXorHash128.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/verify/CdcXorHash128.scala)）：将每行规范化键值映射为 128 位阿贝尔异或群元素 $(\{0,1\}^{128}, \oplus)$，在只读流式游标（`1,000` 行/页）上扫描源表摘要 $\mathcal{H}_{\text{src}}(R_i)$，同时从共享日志 $L$ 在线叠加区间 $(R_i, V_{\text{END}}]$ 的同态差分 $\Delta\mathcal{H} = \bigoplus (h_{\text{before}} \oplus h_{\text{after}})$，严格验证恒等式 $\mathcal{H}_{\text{src}}(R_i) \oplus \Delta\mathcal{H} \stackrel{?}{=} \mathcal{H}_{\text{tgt}}(V_{\text{END}})$。

在此基础上，下面三层细粒度 Purge 分别负责**尚未跨过整分区边界的慢表局部清理**、**未启用分区环境下的行级兜底**以及**目标端账本滑动裁剪**：

```text
pekko_capture_log (状态库 L · RANGE(seq) 分区)
 ├── 密封旧分区 (< globalSafeCeiling): ──[救援控制帧至 pinned ──► O(1) DROP PARTITION]──► 零碎片物理释放
 ├── GROUP 帧 (活跃分区内细粒度兜底):   ──[已删 <= safeFloor]──►│ observed_floor ... 最新 headSeq
 └── ACK 控制帧 (锚点推进):            ──[保留最近 256 条 ACK + pinned 围栏保护集]──►

pekko_sync_cdc_group_ledger (目标库 T)
 └── 账本行:                           ──[DELETE committed_at < NOW - 60min LIMIT 5000]──►
```

> **2026-12-09 实测暴露的未修缺陷**：日志 GC 回收 `L` 之后重新订阅同一张表可能**永久失败**。当 `pekko_capture_consumers_v1` 里的消费者行仍指向已被分区 GC 摘除的帧时，捕获端回答 `capture proof references a missing frame` 并静默推迟订阅，于是 `capture_readiness` 停在 `UNKNOWN`，Worker 永不唤醒该任务。一轮实验后 `82` 条消费者行里有 `68` 条处于这个状态。当前只能靠定向 `DELETE` 疏通：
>
> ```sql
> DELETE c FROM pekko_capture_consumers_v1 c
> LEFT JOIN pekko_capture_log l ON l.capture_id = c.capture_id AND l.seq = c.journal_floor
> WHERE l.seq IS NULL;
> ```
>
> 另需注意运维顺序：**只滚动 Worker 会让集群单例死锁**（继任者持续向已死节点地址发 `HandOverToMe`），必须与 Capture 一起重启。两条都记在论文 §9 的限制声明与 `support/benchmark/live/chaos/README.md` 里。

### 3.1 第一层：按订阅独立水位回收 `GROUP` 帧（`reclaimConsumedGroups`）

如果整个 `pekko_capture_log` 只取所有表的全局最小水位做删除，任何一张表稍微慢一点就会卡住所有表的垃圾回收。`CaptureAckChainStore.reclaimConsumedGroups`（[`CaptureAckChainStore.scala:254-308`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala)）利用复合索引 `deliveries(capture_id, subscription_id, seq)` 按订阅各自清理：

1. 对处于 `CAPTURE_READY` 的活跃订阅，联表查出每个订阅自己的 `MIN(c.observed_floor) - 1` 作为该订阅的 `safeFloor`；对已进入 `CANCELED / CAPTURE_STOPPED` 的退订表，其剩余全部 `GROUP` 帧均列入可删范围；
2. 单轮总预算默认 `maxDeleteRows = 5000`，每次按 `500` 条切小批执行 `DELETE FROM pekko_capture_log WHERE capture_id=? AND kind='GROUP' AND seq IN (...)`，避免大事务长时间锁住索引页影响前台追加写；
3. **字节账本原子扣减**：整个回收运行在持有 `SELECT lineage FROM pekko_capture_readers WHERE capture_id=? FOR UPDATE` 行锁的 `tx` 事务内，删完当场执行 `UPDATE pekko_capture_readers SET used_bytes = GREATEST(0, used_bytes - ?)`，与前台 `appendBatch` 的容量递增严格串行，不会出现 `used_bytes` 记成负数或漂移。

### 3.2 第二层：锚点推进与历史 `ACK` 帧回收（`checkpointAndReclaimHistoricalAcks`）

光删 `GROUP` 不删 `ACK` 行不行？我们在线上吃过这个亏：高频压测跑完十几万行后，`GROUP` 帧全删干净了，`pekko_capture_log` 里却留下了 `189,037` 条历史 `ACK` 帧，白白占着 `125 MiB` 表空间。

`checkpointAndReclaimHistoricalAcks`（[`CaptureAckChainStore.scala:310-366`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala)）专门负责回收 `ACK` 帧，但这里有一个非常容易写漏的安全约束——**不能把正在做初始化的围栏锚点给删了**：

```scala
// CaptureAckChainStore.scala:342-363
val pinned = scala.collection.mutable.Set[Long](ckpt)
rows(c, "SELECT DISTINCT covered_seq FROM pekko_capture_fences WHERE capture_id=? AND covered_seq IS NOT NULL", captureId)
  .foreach(r => pinned += r("covered_seq").toLong)
rows(c, "SELECT payload FROM pekko_capture_log WHERE capture_id=? AND kind='B_INTENT'", captureId)
  .foreach { r =>
    r("payload").parseJson.asJsObject.fields.get("ack").foreach {
      case JsNumber(v) => pinned += v.toLongExact
      case _           => ()
    }
  }

val candidates = rows(c,
  "SELECT seq, ... FROM pekko_capture_log WHERE capture_id=? AND kind='ACK' AND seq<? ORDER BY seq ASC LIMIT ?",
  captureId, ckpt, maxDeleteRows
).filterNot(r => pinned.contains(r("seq").toLong))
```

逻辑很清楚：先保留最近 `retainRecentAcks = 256` 条 `ACK` 并将第 256 条升格写入 `pekko_capture_ack_checkpoints_v1`；再把 `pekko_capture_fences`（快照 `LOW/HIGH/F` 围栏引用）和 `B_INTENT`（挂起订阅写前锚点）正在引用的 `ACK` 序号全部加入 `pinned` 保护集；最后只删除 `< ckpt` 且不在 `pinned` 中的旧 `ACK`。删除积累出表空间空洞（`DATA_FREE`）后，再由 `CaptureLogPhysicalReclaimer` 在满足碎片阈值时调用 `ALTER TABLE pekko_capture_log ENGINE=InnoDB, ALGORITHM=INPLACE, LOCK=NONE` 把物理磁盘归还操作系统，使常驻表体积稳定在 `1 MiB` 以内。

### 3.3 第三层：目标库 `group_ledger` 滑动窗口裁剪与参数边界账

最后看目标库的 `pekko_sync_cdc_group_ledger`（[`MySQLCdcApplyEngine.scala:298-320`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) + [`GroupLedgerStore.scala:95-134`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala)）。因为目标库和状态库物理上可能完全隔离，目标库没法跨实例去 `JOIN` 状态库的 `event_journal` 查最小水位，所以代码采用基于提交时间戳的滑动窗口裁剪：
- 伴生对象静态 Map `lastLedgerTrimAt` 按 `host:port/database` 节流，每 `60 秒` 最多触发一次（早期曾误将该 Map 放在每次新建的实例上，导致每批都跑一次 `DELETE`，已在代码审计中修正为进程级静态缓存）；
- 首次执行时自动检查并以 `ALGORITHM=INPLACE, LOCK=NONE` 在线补齐 `idx_group_ledger_committed_at(committed_at)` 二级索引，避免按时间删行扫全表；
- 每次执行 `DELETE FROM pekko_sync_cdc_group_ledger WHERE committed_at < (UTC_TIMESTAMP(6) - INTERVAL ? MINUTE) LIMIT 5000`（默认保留 `60` 分钟）。

**这笔时间账必须算清楚：60 分钟保留期在什么极端情况下会不够用？**
- 正常运行时，`T` 提交后 `J` 最多隔 `500ms` 就会合并刷盘；一旦 `J` 推进，重启再也不会回头读这批数据，账本哪怕 1 分钟后删掉也绝对安全。
- **唯一会触碰边界的情况是**：某张表恰好在“目标事务 `T` 刚提交成功、但 `J` 还没来得及刷盘”的那几百毫秒窗口内遭遇故障进入 `PAUSED`，并且**人工停机超过了 60 分钟**才调用 `/resume`，此时同一目标库上其他仍在运行的表触发了定时裁剪，把这最后未刷 `J` 的几批账本记录删掉了。
  - 若这几批全是单主键增删改：由于业务表执行的是 `FULL` 镜像全列覆盖 `ON DUPLICATE KEY UPDATE` 和 `DELETE WHERE pk = ?`，重放一遍在最终行值上依然是幂等的；
  - 若这几批里恰好包含主键迁移组（`pk.d + pk.c`）且中间穿插了相关键重用，失去账本保护就可能产生冲突。因此，生产环境若预计单表故障人工响应时间可能达到数小时，应将配置项 `ledger-retention-minutes` 调大至覆盖最大人工排障周期（例如 `1440`，即 24 小时）。

### 3.4 拆分快照延迟时抓到的两个「静默」活性缺陷（2026-12-10）

这两个缺陷的签名完全一样：**没有错误、没有日志、任务就是不动**。它们比上面那些崩溃路径更值得写下来，
因为崩溃看得见，而"悬着的任务"看不见。

| 缺陷 | 机制 | 修复 |
| :--- | :--- | :--- |
| **派发 60 次后静默放弃** | 重试守卫写成 `attempt < 60`，第 61 次落到 `case _ => ()`，唯一的重试链就此结束。实测到一次 `QUEUED` 超过 10 分钟，而同批其余 5 次都在 `9 s` 内完成。 | 重试永不终止（`1 s`，之后 `5 s`），每 `30` 次打一条 `WARN` 带 `phase` / `readiness`。**capture 与 worker 两处都有**——任务 API 由 capture 提供，只改 worker 不起作用。 |
| **就绪判定自锁** | `QUEUED` 要求 `captureReadiness == READY`。该列在提交时写一次，之后只由**该任务自己的**订阅行刷新，而订阅行要任务启动后才存在。于是在 capture 短暂 `CAPTURE_STOPPED` 时提交的任务永远起不来。集群证据：任务的存储就绪值一直是 `CAPTURE_STOPPED`，同时 `/api/v1/cdc-captures` 报 `ADMISSION_READY / HEALTHY`。 | worker 同时参考本进程实时观测到的 capture 状态；capture 不再用这个快照给排队设闸。代价有界且可观测：worker 的 `90 s` 准入等待会失败关闭为带原因的 `PAUSED`。 |

第三条不属于活性，但同源：快照里真正波动的是分片执行，而波动来自**波次量化**而不是吞吐。
`128,000` 行按 `10,000` 行/片切是 13 片，同时跑 4 片就是 4 波，最后一波只有一片 8,000 行。
同样行数下实测 `CHUNKS_DONE` 在 `954 ~ 3,393 ms` 之间。现在按并发波次把片数向下取整到整波
（`13 → 12`，4 波 → 3 波）并加宽每片保持完整覆盖——见 `BootstrapSnapshot.alignedChunkStep` 与配套 7 条单元测试。

还有一个口径问题必须写清楚：端到端 `8.0 ~ 16.0 s` 里 bootstrap 只占 `1.5 ~ 4.5 s`，其余 `6 ~ 11 s` 在
"任务受理 → 首个 bootstrap step"之间（`bench-101`、6 次）。所以对外说"快照快 3 倍"时，说的是
**用户可见的首流时间**，不是扫表吞吐。

三轮镜像的实测把这件事钉死了：

| 镜像 | `rows_complete` 中位 | bootstrap 内部中位 | `B_READY` 中位 |
| :--- | ---: | ---: | ---: |
| 改前（`bench-101`） | `10.87 s` | `1.75 s` | `90 ms` |
| 波次对齐 + 固定 5 s 退避（`bench-104`） | `7.78 s` | `8.03 s` | `6,170 ms` |
| 波次对齐 + 递增退避（`bench-105`） | **`7.14 s`** | `7.06 s` | `5,388 ms` |

端到端 `-34%` 全部来自"受理 → 首个 step"那一段消失，快照阶段三轮都是 `~1 s`；bootstrap 内部反而变慢，
因为 `B_READY` 现在要等订阅行可见。**这是用"可见的 5 秒等待"换掉"6~11 秒的静默停摆"，不是把快照变快了。**

### 3.5 第三个静默缺陷：一个卡住的 reconcile tick 能让控制面永久停摆（2026-12-10）

前两个缺陷都在 worker 侧。第三个在 **capture** 侧，而且它的破坏范围更大：**它是 capture 订阅的唯一生产者。**

`CaptureSubscriptionReconciler.scheduleReconcile` 原本用一个裸集合做合并：

```scala
if (reconcileBusy.add(id)) { try reconcileSubscriptions(entry) finally reconcileBusy.remove(id) }
```

这个写法只在「tick 一定会返回」时成立。它跑在 domain heartbeat 上，所以一个阻塞在 JDBC 或
reader 握手上的 tick 会永久占住标志位，之后**每次心跳的 tick 都被静默丢弃**：不报错、不打日志，
新提交的表停在 `QUEUED`，worker 反复重试 `CAPTURE_SUBSCRIPTION_NOT_READY`（`250 ms → 8 s`）直到预算耗尽转 `PAUSED`。

集群证据是决定性的：`dyn_h1` 拿到了订阅，`dyn_h2`/`dyn_h3` 在其后几秒提交却始终没有，
**两个 capture Pod 十五分钟内一行日志都没有**，只有重启 capture 才恢复。事后在修复版上抓到了
这次卡住的真实时长：

```text
CDC capture reconcile coalesced capture=primary runningForMs=25469 droppedSoFar=51
```

**一次 tick 跑了 25.5 秒。** 它没有崩溃，只是不返回。

修法是 `ReconcileGate`：只回答「这个 tick 跑了多久」，返回 `Admit` / `Coalesced(ms)` / `Stuck(ms)`。
超过 `30 s` 时**仍然只允许一个 tick**，但会告警「ticks are being dropped until it returns;
subscriptions stay QUEUED」，每 5 次重复，且 `≥ 300 s` 时每次都报。

**我第一版改错了，而且更糟。** 第一版在超时后返回 `TakeOver` 并**再起一个** `reconcileSubscriptions`
与卡住的 tick 并行，理由是「卡住的不该让控制面停摆」。代价是每次接管多开一条控制库连接，
而主控制池只有 `maxPoolSize = 3`；池一满，**所有经过 store 的 API 请求就永久排队**——
公开 API 接受 TCP 连接却一个字节都不返回，连纯内存读路由和 `/health` 都不响应。已撤回。
7 条单元测试现在钉住真正要保的性质：

```scala
decision shouldBe ReconcileGate.Stuck(DeadlineMillis)
decision should not be Admit   // 第二个 tick 才是把池子打满的原因
```

**写测试先行在这里赚了两次。** `ConcurrentHashMap[String, Long]` 会把 `putIfAbsent` 的 `null`
拆箱成 `0L`，于是某个 capture 的**第一个** tick 看起来像「从 epoch 0 开始跑」、立刻被判为卡死，
7 条测试同时红。值类型改成装箱的 `java.lang.Long`，并在注释里写明原因。

**仍有一个未修的缺陷要一起记下。** 撤掉接管只让故障变回「有告警的静默」，没让 tick 变快。
真实修法在 tick 内部——每条 JDBC 调用要有 statement timeout，连接获取要有上限——本轮未做。
同一批还暴露了控制面的隔离性问题：状态库重启期间（`Uptime=13 s`），公开 API 连续两分钟
`ready=2` 但 `api=000`，即**就绪探针看不见 API 不可用**，K8s 不会摘流量。三条原因（读路径无期限、
API 与 reconcile 共用小池、`/ready` 不覆盖真实路由）都已登记、都未修。

### 3.6 第四个方向：轮转保证了「总会轮到」，没保证「多久轮到」（2026-12-10）

同一个查词，当天第三次出错，而且前两次的修法都是对的：

| 版本 | 缺陷 | 实测指纹 |
| :--- | :--- | :--- |
| 无 `LIMIT` | 单 tick 成本 `O(backlog)` | `runningForMs=127993` |
| 固定窗口 | HEAD 阻塞，前 256 行永久占位 | `backlogPasses=6651` |
| 轮转 + `updated_at ASC` | **新行时间戳最新，排在队尾** | 新表等 `69 s`，worker 只等 `42.3 s` |

第三条的完整时间线（这就是诊断修好之后才看得见的那一层）：

```text
10:42:15.500  Bootstrap starting ... initialPhase=QUEUED
10:42:57.833  RECOVERY_EXHAUSTED attempts=8 budget=8 reason=capture_not_ready
10:43:24.782  （订阅行才变成 CAPTURE_READY）
```

Worker 的额度（`8` 次退避 ≈ `42.3 s`）与 capture 的实际耗时（≈ `69 s`）**各自都是对的**，
只是互相不知情。而当队列里有 `449` 条 `CAPTURE_STOPPED` 时，新行约在第 `480` 位，
批 `256` × `64` 个偏移槽 → 它只在 `OFFSET = 0` 的槽里可见：

```text
最坏等待 = 63 × 1.5 s ≈ 94 s    实测 69 s ∈ [0, 94]
```

修法：**先试的方案是错的，已撤回。** 把需要动作的行用 `CASE` 排到最前，看似直接，但与 `OFFSET` 互相矛盾——
`OFFSET` 跳过的是排序后结果集的前 N 行，把重要行排到最前等于让每个 `OFFSET > 0` 的 tick 正好跳过它们。

真正的成本在 tick 内部，且可被直接量到：

```text
CDC capture reconcile coalesced capture=primary runningForMs=6976 droppedSoFar=51
```

一个 tick 约返回 `199` 行，而每行被 `store.subscription()` 读了**两次**，再加上
`publishSubscription` **每调用一次就开一条新控制连接**。其中绝大多数是已落定的终态行——
`UPDATE` 的 `WHERE` 本就要求至少一列不同，所以那些连接与写全是空转。而控制池是 `maxPoolSize = 3`。

修复后：

| 指标 | 修复前 | 修复后 |
| :--- | ---: | ---: |
| tick 耗时 | `6,976 ms` | **`439 ms`** |
| 丢弃的 tick | `51` | `1` |

**`15.9x`。** 只声称 tick 变快，不声称 `capture_not_ready` 已消除——端到端指标要单独测，而我在测它时
同时跑着三臂扫描，两者互相干扰。

**不要靠调大 Worker 的等待预算。** 积压由用户行为决定，预算跟着积压走就永远不够；
而「capture 为新表建订阅有耗时上界」必须由 capture 自己保证。

这是本篇文章里最值得单独记的方法学点：**一个正确的机制在一个错误的维度上被当成了充分条件。**
轮转解决的是公平性（会不会轮到），我误以为它也解决了及时性（多久轮到）；在 `LIMIT` 存在时，
这是两个独立问题。而我的第一个修法又让两者打了一架。完整记录：
[`2026-12-10-defect-reconcile-ordering-starvation.md`](../research/2026-12-10-defect-reconcile-ordering-starvation.md)。

---

## 小结

把恢复和 Purge 合在一起看，整套设计其实做了一件很朴素的事：**用局部确定性证据链（折叠锚点 `ACK` + `event_journal` 行锁反查 + 目标同事务账本）替代脆弱的跨库全局锁，再为每一份证据配好严格的过期条件**。

前三篇谈的都是表进入稳定流之后的运行机制。但一张存量已有几千万行的老表刚加进来时，源表每秒还在不停地增删改，甚至中途还加了一列字段，怎么不锁表把历史数据搬完并严丝合缝接上实时流？下一篇进入初始化与演进内核——见[第四篇：无锁全量转流与多版本 Schema](04-batch-to-stream-low-high.md)。
