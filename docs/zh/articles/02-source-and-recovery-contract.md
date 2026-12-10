# Pekko CDC 内核剖析（二）：一条行变更的内核生命周期——事件组组装、双路队列与目标账本

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

第一篇把捕获端与消费端拆成了两个独立进程。本文顺着一条真实的 MySQL 行修改往下追，拆解它在源码里的完整生命周期：从 Debezium 吐出 `SourceRecord` 开始，怎么组装成不可变事件组，怎么在磁盘日志与内存队列两条路上流转，最后怎么在没有跨库 XA 事务的条件下落入目标表。

## 0 结论

跨进程、跨存储域传递一条数据库变更，要想既重放不重、又不打乱同一行上的因果修改顺序，整条数据面靠四个环环相扣的数据结构与规则支撑：

1. **最小原子单位是 `MySQLCdcGroup`，不是单条 `SourceRecord`**。普通增删改是一元单成员组；修改主键（`UPDATE t SET id = 2 WHERE id = 1`）被拆成的 `DELETE` 与 `CREATE` 必须在捕获侧配对成二元有序组 `Vector("pk.d", "pk.c")`，未配齐前扣住前缀确认屏障。
2. **双路传输靠单链表前驱指针 `prevSubscriptionSeq` 定序，不靠分布式锁**。捕获端写完持久表 `pekko_capture_log` 后顺带经 Artery 发出一份二进制压缩快路包；消费端只认 `g.prevSubscriptionSeq == expected`，一旦丢包、重平衡或遇到 `schemaId` 切换，直接清空内存队列回退读表。
3. **目标端幂等靠同事务写 `pekko_sync_cdc_group_ledger`，不靠行值比对**。业务 DML 与事件组摘要在同一个 InnoDB 本地事务里提交，严格区分“首次生效（`Committed`）”“崩溃重放（`AlreadyCommitted`）”与“载荷篡改冲突（`ProtocolConflict`）”。
4. **状态库进度 `J` 降级为重启回扫游标，允许有界合并刷盘**。正因为目标库 `T` 自身具备精确判重能力，流管线不必每提交一批 `T` 都同步写一次状态库 `event_journal`，在满载流量下合并刷盘即可省去 80% 以上的状态库随机写。

补充一条 2026-12-10 的更正，它不属于数据面但属于“恢复契约”的一部分：
**恢复预算耗尽时，“原因”是一个需要守卫的状态，而不是可以最后写入胜的字段。**
本条曾把 `failureDetail` 写成 `code=automatic_recovery_exhausted: automatic_recovery_exhausted`
（`code` 与 `detail` 同一个词），并把 `failureCode` 降为终态的 `unclassified_failure`——
即对自己的决定报了“原因不明”。根因是暂停后被当成瞬态重试了一次，新内核实例没有记忆，
把已变成预算码的 `failure` 写成了 `lastReason`，覆盖了 1.07 s 前那份正确的 `capture_not_ready`。
三条守卫（分类先看“决定”再看“条件”、升级原因不得等于预算码、不重启已刻意暂停的 bootstrap）
与一份反面样本（我自己写的测试曾把该 bug 锁成期望行为）见
[`2026-12-10-defect-recovery-cause-overwritten.md`](../research/2026-12-10-defect-recovery-cause-overwritten.md)。

![一行变更的内核生命周期：跨回调主键配对、双通道指针与目标账本](../../assets/dual-path-group-lifecycle.svg)

---

## 1 事件的数据组织：从 `SourceRecord` 到 `pekko_capture_log` 物理帧

### 1.1 为什么物理位点 `(file, pos)` 当不了事件唯一键？

在 MySQL `binlog_format = ROW` 下，一条 `UPDATE orders SET status = 2 WHERE user_id = 9` 如果命中了 5 行记录，Binlog 里只会写一个 `UPDATE_ROWS_EVENT` 事件头，5 行变更共享同一个 `(file, pos)`，靠事件内部的 `row = 0..4` 下标区分。如果只拿 `(file, pos)` 做去重键，后 4 行会被当成重复数据直接吞掉。

更棘手的是聚簇索引主键更新。就像 InnoDB B+Tree 内部遇到修改聚簇索引列会拆成“原记录打 Delete Mark + 插入新键记录”一样，Debezium 解析主键更新时也会吐出两条独立的 `SourceRecord`：
- 第一条是 `op = "d"`（旧主键），Header 中附带 `__debezium.newkey`；
- 第二条是 `op = "c"`（新主键），Header 中附带 `__debezium.oldkey`。

这两条记录不仅分属两次调用，甚至可能**恰好卡在 `max.batch.size` 边界上，被拆进前后两次不同的 `handleBatch` 回调里**。如果第一批回调结束就放行了孤立的 `DELETE`，下游一旦在这时发生故障切换或分桶重排，主键迁移的原子语义就被撕开了。

### 1.2 内存结构：`MySQLCdcEnvelope`、`MySQLCdcGroup` 与跨回调组装

代码在 `model` 包里把物理事件抽象为两层不可变结构（[`MySQLCdcEnvelope.scala:36-61`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala)、[`MySQLCdcGroup.scala:42-64`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala)）：

```scala
// MySQLCdcEnvelope.scala:36-42 —— 单条行变更镜像
final case class MySQLCdcEnvelope(
    version: Int,
    op: CdcOperation,              // Read("r") / Create("c") / Update("u") / Delete("d")
    key: JsObject,
    before: Option[JsObject],
    after: Option[JsObject],
    source: MySQLCdcSourcePosition // connectorId, db, table, file, pos, row, ts
)

// MySQLCdcGroup.scala:42-52 —— 事务内保序的最小重放与幂等单元
final case class MySQLCdcGroup(
    groupId: String,
    members: Vector[(String, MySQLCdcEnvelope)] // "single.u" 或 ("pk.d", "pk.c")
)
```

组身份 `groupId`（即 $I_g$）由协议三元组 `(replicationId, generation, sourceLineage)` 加上库名、表名和首成员的物理三维坐标 `(file, pos, row)` 共同计算 SHA-256 得到：

```scala
// MySQLCdcGroup.scala:56-63
def id(protocol: MySQLCdcGroupProtocol, e: MySQLCdcEnvelope): String = {
  val s = e.source
  hash(canonical(JsArray(Vector(
    protocol.json, JsString(s.database), JsString(s.table),
    JsString(s.file.get), JsNumber(s.position.get), JsNumber(s.row.get)
  ))))
}
```

跨回调的主键配对逻辑位于 `MySQLCdcGroupAssembler`（[`MySQLCdcGroupAssembler.scala:149-201`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala)）与 `SharedMySQLCapture` 的 `stagedBuffer` 中：
1. 收到普通记录（无 `__debezium.newkey / oldkey` 头）时，直接封装为单成员组 `Vector(("single." + op.code) -> env)`；
2. 收到带 `__debezium.newkey` 的 `Delete` 时，将其存入槽位 `half = Some(m)`，**此时不把它加入就绪列表 `ready`，该记录所属的回调因 `covered` 未包含该组 ID 而停在 `pending` 队头无法确认**；
3. 下一条记录到达（哪怕来自下一次 Debezium 回调）时，强制校验 `op == Create`、`d.newKey == m.key`、`m.oldKey == d.key` 以及两条记录的 `sourceOffset / valueSchema` 完全一致，配对组装成 `Vector("pk.d" -> d.envelope, "pk.c" -> m.envelope)` 后清空 `half`，前后两个回调的确认条件才一并满足。

这里经历了两轮扎实的 CPU 与 GC 热路径打磨：`canonicalJson` 要求所有 JSON 对象键严格按字典序排列，以便跨 JVM、跨语言算出逐字节一致的 SHA-256 摘要。第一轮优化先消除了 `.parseJson` 反复解析与 `String.format("%02x")` 分配；第二轮优化则在 [`CdcFastJson.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcFastJson.scala) 中进一步引入了基于 Jackson Streaming `JsonGenerator` 的零 AST 直写编码器：
- 在捕获端解析 Debezium `Struct` 时，直接按字典序字段流式写出规范化 UTF-8 JSON，配合 `ThreadLocal[MessageDigest]` 与 JDK 17 无分配 `HexFormat.of().formatHex` 一步算出 `groupId` 与帧摘要；
- 彻底绕开了在高频大宽表写入下为每一行构造多层不可变 `Spray-JSON` `JsObject / JsValue` AST 树所带来的年轻代对象分配压力，单核做 8,000 次规范化编码 + SHA-256 的耗时压到了 `1.5ms` 以内。

### 1.3 磁盘格式：`pekko_capture_log` 表结构与 `Z1:` 透明压缩

组装好的事件组通过 `MySQLCaptureStore` 写入状态库的 `pekko_capture_log`（即持久日志 `L`）。表结构定义在 [`CaptureStoreSchema.scala:83-102`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureStoreSchema.scala)：

```sql
CREATE TABLE pekko_capture_log (
  capture_id      VARCHAR(64),
  seq             BIGINT,               -- 捕获域内严格单调递增序号 (1, 2, 3...)
  source_key      CHAR(64) NOT NULL,    -- 发生源唯一键哈希, 防重复插入
  kind            VARCHAR(16) NOT NULL, -- PROFILE / SCHEMA / BARRIER / GROUP / ACK
  table_name      VARCHAR(128) NOT NULL,
  subscription_id VARCHAR(128) NOT NULL,
  schema_id       CHAR(64) NOT NULL,    -- 写入时刻该表生效的 Schema 指纹
  payload         LONGTEXT NOT NULL,    -- 规范化 JSON 或 Z1:<Base64(Deflate)>
  digest          CHAR(64) NOT NULL,    -- 基于未压缩逻辑 payload 计算的帧摘要
  point_json      TEXT NULL,
  resume_json     LONGTEXT NULL,
  PRIMARY KEY (capture_id, seq),
  UNIQUE KEY occurrence (capture_id, source_key),
  INDEX deliveries (capture_id, subscription_id, seq),
  INDEX idx_capture_table_kind (capture_id, table_name, kind, subscription_id),
  INDEX idx_capture_kind_seq (capture_id, kind, seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
```

注意 `payload` 与 `digest` 两个字段的配合方式（[`MySQLCaptureStore.scala:107-175`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala) + [`CapturePayloadCodec.scala:20-36`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/codec/CapturePayloadCodec.scala)）：
- 写入前先在状态库事务锁（`tx`）**外部**预计算规范化 JSON、`digest` 以及 `Deflater.BEST_SPEED` `"Z1:"` 压缩帧，并在 `CaptureAckChainStore` 内维护 `16,384` 槽位的最近 `(seq -> digest)` 内存缓存，彻底消除 `coverSequence` 回调期重读 `LONGTEXT` 重复解压的双倍开销；
- 读取 `frame()` 时先透明解压还原出逻辑 JSON，再重新计算 `frameDigest` 与 `digest` 列比对。这样既把状态库的磁盘与网络 I/O 压小，又没有改变上层恢复与对账协议看到的逻辑字节串。

---

## 2 双路衔接：一条 `prevSubscriptionSeq` 指针怎么消除推拉乱序？

有了 `pekko_capture_log`，Worker 最稳妥的消费方式是循环跑 `SELECT ... WHERE capture_id=? AND subscription_id=? AND seq > ? ORDER BY seq LIMIT 128`。但纯轮询有两个硬伤：每批数据都要在状态库经历“写盘 → SQL 查询读出”两次 I/O，且空闲轮询间隔直接垫高了同步延迟。

能不能在 `SharedMySQLCapture` 写完 `L` 的同一刻，顺手通过 Pekko Artery TCP 把这批组直接推给目标表所在的 `TableActor` 内存队列？

直接推会立刻碰到分布式系统里经典的**推拉并发乱序问题**。设想下面这个时序：

```text
1. 表 T1 当前已消费到 seq = 100
2. Capture 连续写入三批属于 T1 的帧: seq = 105, seq = 108, seq = 112 (注意中间的 106,107 属于别的表 T2!)
3. Artery 网络抖动或 TableActor 刚重平衡迁移: seq = 105 的推送包丢了，seq = 108 先到了 Worker 的 pushQueue!
```

看问题所在：**因为 `pekko_capture_log` 的 `seq` 是全捕获域所有表共用的全局递增序号，T1 自己的合法帧序号 `100 -> 105 -> 108` 本来就是跳着长的！** Worker 收到 `seq = 108` 时，怎么知道 `100` 和 `108` 之间到底是“本来就只有别的表的帧（连续命中）”，还是“漏掉了属于 T1 自己的 `105`（发生丢包）”？

解法非常干净——在捕获端落盘时，为每个订阅顺手维护最后一个发出的帧序号，把全局跳号串成**订阅私有的单向链表**：

```scala
// SharedMySQLCapture.scala:427-434
batch.zip(appended).foreach { case ((_, onCovered), (_, metaOpt)) =>
  val meta = metaOpt.getOrElse(throw new IllegalArgumentException("group lost its durable route"))
  val prev = lastPushedSeqBySub.getOrElse(meta.subscriptionId, -1L)
  lastPushedSeqBySub.update(meta.subscriptionId, meta.sequence)
  pushed += meta.copy(prevSubscriptionSeq = prev) // 关键字段: 本订阅上一条有效帧的 seq!
  p.references += meta.sequence
  onCovered()
}
```

在上面的例子里，`105` 携带 `prevSubscriptionSeq = 100`，而 `108` 携带 `prevSubscriptionSeq = 105`。

现在再看 Worker 侧 [`CaptureTableGraphAccess.scala:54-127`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala) 的消费循环，所有分支一目了然：

```scala
// CaptureTableGraphAccess.scala:57-114（核心判断摘录）
val first = pushQueue.poll(50L, TimeUnit.MILLISECONDS)
if (first != null) {
  def consider(g: PushedCaptureGroup): Boolean = {
    if (g.sequence <= expected) {
      true                                     // ① 重复推送的旧帧：直接忽略，继续往后取
    } else if (batchSchema.exists(_ != g.schemaId)) {
      false                                    // ② 撞上 Online DDL 的新 Schema 边界：停在队列里留给下一批!
    } else if (g.prevSubscriptionSeq == expected) {
      if (batchSchema.isEmpty) batchSchema = Some(g.schemaId)
      contiguous += g
      expected = g.sequence                    // ③ 前驱指针严丝合缝：拼入快路批次，推进 expected
      true
    } else {
      gapFound = true                          // ④ 出现断层 (如 expected=100 却收到 prev=105)：标记缺口!
      false
    }
  }
  ...
  val fastGroups = contiguous.result()
  if (fastGroups.nonEmpty) {
    // 快路命中：直接在内存里组装 CdcCapturedBatch，对 pekko_capture_log 零 SQL 读取
    val batch = reader.batchFromPushed(subscriptionId, fastGroups, sourceNodeId, executionId, nextSequence)
    Some(((fastGroups.last.sequence, nextSequence + 1L), Some(batch)))
  } else {
    // 慢路兜底：清空乱序的 pushQueue，回退查库精确读出 (current, ...] 补齐断层
    pushQueue.clear()
    reader.readBatch(subscriptionId, current, batchSize, sourceNodeId, executionId, nextSequence, Some(consumerId)) ...
  }
}
```

这套推拉配合把两条路径的职责切得很清楚：
- **Artery 直推包**（由 `CapturePayloadCodec.packPushBatch` 二进制流式压缩，不带任何可靠性重传负担，`pushQueue` 满 8192 条即静默丢弃）只负责“大概率命中时省掉一次读库 SQL 和轮询等待”；在 K8s 实测 5,000 行突发写入下，快路命中率达 **`94.59%`**（37 批里 35 批走纯内存直推，仅刚启动和收尾 2 批查库）；
- **持久表 `pekko_capture_log`** 负责兜底一切异常：不管是丢包、Pod 滚动升级、分片漂移还是新表刚追完快照切流，只要前驱指针接不上，`pushQueue.clear()` 一行代码切回 `readBatch`，连半点状态锁都不用加。

在运行时控制台的 `Table Pipeline & Actor` 视图中，这条由 `Artery Push` 快路、`poll (B, F]` 查表慢路以及 `Commit T -> Persist J -> Consumer ACK (L) -> GC L & Release D` 组成的单表闭环回路一目了然：

![单表四状态域双通道与水位闭环实时 DAG](../../assets/ui-table-pipeline-dag.png)

---

> **2026-12-09 实测口径**：从 `D` 恢复在**元数据层面**是 $O(1)$（锚点折叠后不再回溯祖先链），但这不等于端到端恢复耗时。强杀持有租约的 Capture Pod（`--grace-period=0 --force`）到目标表追平，在两节点、每 Pod `cpu 1` 的 footprint 上是 **`33.9s`**（`5 -> 40` 行，零丢失）。早先的 `542ms` 测的是更窄的事件（优雅滚动 → binlog 接管），按该口径重测为 `3.57s` 中位（重试策略修复后 `1.86s`）。以上都不等一行在故障窗口内写入的数据落地：删 Pod 后新写入行到达目标表中位 **`6,021ms`**（3/3 样本）。见[第五篇](05-pekko-vs-flink-cdc.md) §3.1b。

---

## 3 目标端落库：同事务账本、分桶并发与状态库写合并

批次拿到手之后，进入整条链路最关键的一步：`MySQLCdcApplyEngine.commitBatchConfigured`（[`MySQLCdcApplyEngine.scala:96-286`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala)）。

### 3.1 为什么不能省掉 `pekko_sync_cdc_group_ledger`？

有人会问：既然源端开了 `binlog_row_image = FULL`，目标端直接对所有插入/更新跑 `INSERT ... ON DUPLICATE KEY UPDATE`、对删除跑 `DELETE WHERE id = ?`，不就已经天然幂等了吗，为什么还要在目标库多建一张 `pekko_sync_cdc_group_ledger` 账本表？

原因有三点：
1. **带主键修改的批次无法靠单行 `Upsert` 自证重放安全**：设批次里有一条 `UPDATE t SET id = 2 WHERE id = 1`（对应 `DELETE(1) + INSERT(2)`），提交成功后进度 `J` 没来得及更新就崩溃了；重启前，如果有后续操作或人工干预涉及相关键，或者需要精确知道这批到底有没有提交过，裸业务表给不出答案；
2. **检测协议与路由污染（`ProtocolConflict`）**：账本里存的不只是 `group_id`，而是规范化证据串 `{"group":<完整组JSON>,"identity":<源表与Schema身份>,"targetTable":<目标表名>}`。如果某次重放拿着相同的 `group_id` 却算出了不同的 `evidence`，说明源谱系或订阅路由发生了严重错乱，必须当场抛异常停机，而不能糊里糊涂覆盖业务表；
3. **跨任务目标表无争用共享围栏（`FOR SHARE`）**：在写账本与业务行之前，`BootstrapReplaySink.beforeTargetWrite`（[`BootstrapReplaySink.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/BootstrapReplaySink.scala)）会在每个子通道事务内持有相容共享锁：
   ```sql
   SELECT bootstrap_id, table_name, schema_id
   FROM pekko_bootstrap_targets
   WHERE target_key = ? FOR SHARE
   ```
   同时 `GroupLedgerStore` 采用无间隙锁的一致性读 `SELECT`——这既允许同一 `TableActor` 内部多条子通道 `S + S` 零等待并发执行、根除 InnoDB `REPEATABLE READ` 间隙锁死锁（`1213`），又严密互斥并发 Online DDL 或重同步抢占的 `UPDATE`（`X` 锁）。

完整的单事务落库骨架如下（`MySQLCdcApplyEngine.scala:166-255` + [`GroupLedgerStore.scala:26-57`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala)）：

```scala
connection.setAutoCommit(false)
beforeTargetWrite(connection, config, workflowId, batch)        // ① FOR UPDATE 锁检目标表独占契约
validateGroupLedgerCached(connection, target.name, cacheKey)    // ② 进程级 30s 缓存, 避免每批查元数据

// ③ 单条 WHERE group_id IN (...) 批量捞出已落盘的历史组证据
val existingMap = fetchExistingGroupLedger(connection, expectedByGroup.map(_._1.groupId))
expectedByGroup.foreach { case item @ (group, evidence, _) =>
  existingMap.get(group.groupId) match {
    case Some(saved) if saved == evidence => ()                 // 合法重放：跳过，不进 toApply
    case Some(_) => throw new CdcExecutionException(            // 摘要冲突：立即熔断!
                      ExecutionFailure(ExecutionFailure.ProtocolConflict, ...), ...)
    case None    => newGroups += item                           // 首次到达：加入待写列表
  }
}

val toApply = newGroups.result()
if (toApply.isEmpty) {
  connection.commit()
  AlreadyCommitted(checkpoint)
} else {
  using(new JdbcStatementScope(connection)) { statements =>
    insertGroupLedgerBatch(statements, toApply)                 // ④ 批量写 group_ledger
    applyEventsBatched(statements, target, toApply.flatMap(_._3)) // ⑤ 批量执行业务 Upsert / Delete
  }
  connection.commit()                                           // ⑥ 账本与业务数据同事务原子生效
  Committed(checkpoint)
}
```

### 3.1b 两条落库路径，事务边界必须在同一条连接上

上面这段骨架是**单连接路径**（`apply-parallelism = 1`），账本与业务 DML 共用一条连接，所以 ⑥ 一次
`COMMIT` 就能让收据和数据一起生效。

`apply-parallelism > 1` 是另一条路径：批次先按目标表主键哈希分桶，每个桶开自己的连接、各自提交。
这条路径此前有一个真实缺陷——**主连接先把整批的账本行提交了，各桶才开始写业务表**。一旦在两者之间失败，
账本已经领先于数据，而账本正是唯一的去重判据，于是重试会把每一组都判成「已应用」并跳过写入：
实测送出 `32` 行、注入分桶建连失败后重试，账本是 `32`、目标表是 `0`、引擎返回 `AlreadyCommitted`。

修复后每个桶在自己的一个事务里完成**认领 + 折叠 + DML + 提交**，因此恢复时成功的桶可以跳过、失败的桶必须补写。
同一批里还修掉了第二个缺陷：插入/更新按主键值逐列哈希、删除却对整个 `Vector[BoundValue]` 取哈希，
同一主键的插入与删除会进不同的桶，`32` 个主键各自「先插入再删除」在并行度 `4` 下残留 `15` 行。
现在两侧都按目标表主键定义取同一组值、走同一个分桶函数。

两个缺陷都需要 `apply-parallelism > 1` 才会触发，而出厂 `K = 4` 会把 `apply-parallelism` 压成 `1`，
所以**既有实验数据不受影响**；详细证据见
[`2026-12-10-defect-parallel-apply-correctness.md`](../research/2026-12-10-defect-parallel-apply-correctness.md)。

### 3.2 单表 $K$ 路跨批子通道流水线（`SubSpanBatchPipeline`）与 DBSP $\mathbb{Z}$-Set 相位感知折叠

为打破单飞批次（$W = 1$）等待网络 RTT 的吞吐瓶颈，[`SubSpanBatchPipeline.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala) 在单 `TableActor` 边界内构建了 `K = 4, W = 4` 的跨批主键一致性哈希流水线（**受控套件**实测较 $K=1$ 提速 **`3.12x`**）：
- **跨批同键 FIFO 串联与双槽局部对齐栅栏**：单键组按 `MurmurHash3(canonicalPk) mod K` 路由至专属异步通道；遇到跨键主键迁移组（`pk.d + pk.c`）时，借鉴 TiCDC `slots.go` 仅按升序同步涉及的 $\min(a,b)$ 与 $\max(a,b)$ 两条子通道（其余 $K-2$ 条子通道零停顿继续并发），并由双向链表 `ContiguousFrontierTracker` 严格按无空洞连续前缀推进 `J` 与 `L`。
- **DBSP $\mathbb{Z}$-Set 相位感知批内归约折叠（`P4`，[`CdcZSetBatchFolder.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/algebra/CdcZSetBatchFolder.scala)）**：在生成批量 SQL（MySQL `rewriteBatchedStatements=true` / PG `UNNEST`）前，对同主键变更链做望远镜化简（如热点键连续 50 次 `Update` 折叠为 1 次 `Update`，且所有 `Delete` 排在 `Upsert` 之前使单事务最多仅发 2 条批量语句）。特别地，针对同批闭合的 `Create(k) -> ... -> Delete(k)`（净权重 $0_{\mathbb{Z}}$）：**仅在 `STREAMING` 相位抵消为 0 次业务表 DML**（仍完整写 `group_ledger` 收据）；而在 `(B, F]` **`REPLAYING` 相位强制保留 1 次幂等 `Delete(k)`**，确保清除异时快照切片 $R_j \in (t_{\text{Create}}, t_{\text{Delete}})$ 可能写入的中间态残影！

#### 3.2b 这个 `3.12x` 在实机上没复现出来（2026-12-10）

受控套件的 `3.12x` 是在注入 `1.5 + 0.07·rows` ms 批量延迟、`1 ms` 状态库 I/O 的内存模型下测的。
同一套代码在物理集群上、只改 `sub-span-parallelism`，得到的是：

| `K` | n | e2e 中位 | 极差 | 实例写入 / 业务行 | 组账本行 / 业务行 |
| :---: | :---: | ---: | --- | --- | :---: |
| `1` | `3` | **`1,264 rows/s`** | `[633 .. 1,354]` | `3.039 / 3.048 / 3.057` | 见下 |
| `4` | `3` | **`1,423 rows/s`** | `[1,262 .. 1,424]` | `3.053 / 3.049 / 3.055` | 见下 |
| `8` | — | 没有产出数字 | — | — | — |

**比值 `1.13x`，而两侧极差重叠**（`K=1` 的最大 `1,354` 高于 `K=4` 的最小 `1,262`）。
按本文的判据，这个差异**不能**写成加速比，所以实机上「子通道提升单表吞吐」**不成立**。

`K=8` 三次全部失败于「从未到达 `STREAMING`」。**原因已定位（2026-12-10 修正）：不是负载，也不是 `K` 的性能，
而是扫描脚本自己把集群劈成了两座岛。** 当时记的是「原因未诊断完，诊断窗口被恢复 ConfigMap 触发的 pod 滚动
销毁了」——那只解释了日志为什么没了，没解释为什么没到 `STREAMING`。

真相是：换臂时要 `rollout restart deploy/pekko-cdc-worker`，两个 worker 一起被换掉；而 capture 对
`pekko-cdc-table` 只托管分片**代理**（`withRole("worker")`），协调者必须由 worker 托管，且 Cluster Bootstrap
只在**未加入**时发现一次。于是 capture 留在了一座没有 `worker` 成员的岛上，9 条唤醒被永久缓冲：
日志里是 **3,980 次 `No coordinator found`**，而控制面同时报 `CAPTURE_READY` / `RUNNING` / `failureCode` 为空。

所以「`never reached STREAMING`」不是 `K=8` 不行，而是**那九次根本没跑**。修复方式是让两个角色共用一个
headless Service（发现对称），并让脚本每臂先断言「一个集群、两个角色都在」（`assert_cluster.py`），
不满足就 `exit 2` —— 不再产出可被误读的 `None`。详见
[`2026-12-10-defect-cluster-split-island.md`](../research/2026-12-10-defect-cluster-split-island.md)。

**最可能的解释（未验证）**：§8.2.1 的利特尔法则给 `Λ ≈ B / RTT_commit`，`K` 只提高 `W_inflight`；
当目标端 `RTT_commit`（实测 `~52 ms`，组账本与 `COMMIT` 占主要部分）本身成为饱和点，
`K` 就不再是限制项。要测出 `K` 的收益，得先把目标端移出瓶颈（NVMe、按主键分库）
或人为注入目标端延迟——**两条都未做**。

**一个与吞吐无关但成立的正面结果**：写放大几乎不随 `K` 变化。
两组实例写入都在 `3.04 ~ 3.06`。

**关于组账本行数，必须更正一句。**我曾写成「恰好每业务行 `1` 条（`6,000/6,000`，六次相同）」
并当作结构量。2026-12-10 的另 `2` 次运行出现 `0.9167` 与 `0.5667`。原因**已定位，是探针缺陷**：
探针取的是 `COUNT(*)` 全局**净增量**（= 插入 − 删除），而保留机制在持续删旧行——
决定性证据是 `MIN(committed_at)` 距 `NOW()` **恰好 `60` 分钟**，与 `ledger-retention-minutes = 60` 完全吻合。
一次成批 trim 落在 burst 窗口内，就会把净增量拉低（少 `2,600` / 少 `500`）。“业务行生效但无存证”
这一严重懷疑**不成立**；但“账本行数可作结构量”**也不成立**。因此「`K` 通道不是靠重复写换吞吐」
改由实例级 `Innodb_rows_inserted`（单调递增计数器）支撑。记录：
[`2026-12-10-defect-ledger-count-method.md`](../research/2026-12-10-defect-ledger-count-method.md)。
这排除了「并发靠重复写实现」——**子通道没有用多写换吞吐**，即使它没能提高吞吐。

### 3.3 顺水推舟的优化：砍掉 80%+ 的状态库 `event_journal` 写入

把目标端 `T` 的同事务账本想明白之后，再看 [`TableCdcGraph.scala:157-195`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) 的流式主循环，就能看懂一个非常划算的设计交换。

在没有目标端强账本的系统里，每往目标库写一批，都必须紧接着往状态库的 `event_journal`（`J`）和 `pekko_capture_consumers_v1` 刷一次进度；100 张活跃表每秒各跑 20 批，状态库就要扛每秒 4,000 次小事务写入。

但在我们的协议里，**哪怕 Worker 刚提交完 `T` 的第 101、102、103 批就断电重启，只要 `J` 还指在第 100 批，重启后重新把 101~103 批送进 `MySQLCdcApplyEngine`，目标账本 `existingMap` 查一次 `IN` 就会全部返回 `AlreadyCommitted`，对业务表零副作用**。这意味着 `J` 根本不需要每批都刷！

```scala
// TableCdcGraph.scala:167-182
batchesSinceAck += 1
val now         = System.currentTimeMillis()
val isTailBatch = coalesceEvery > 1 && batch.rows.size < math.max(2, activeSettings.batchSize / 4)
val shouldFlush = coalesceEvery <= 1 || isTailBatch ||
                  batchesSinceAck >= coalesceEvery || (now - lastAckFlushMs) >= 500L
if (!shouldFlush) {
  pendingUnflushed.set(Some((batch, checkpoint)))
  Future.successful(Done)
} else {
  batchesSinceAck = 0
  lastAckFlushMs = now
  persistAndAck(batch, checkpoint)
}
```

这段逻辑有两个保护阀门，缺一不可：
1. **`isTailBatch`（尾批立即刷盘）**：上游突发写入时，每批都是满载 128 组，走合并分支省掉状态库写 I/O；一旦突发结束，最后一批不满载的尾批（`< batchSize / 4`）到达，`isTailBatch` 立即为 `true`，当场把进度和消费者水位刷到最新，不会留着尾巴阻碍捕获日志 `L` 的后台回收；
2. **`rawDone` 收尾刷盘（`TableCdcGraph.scala:190-195`）**：当流因为取消、重平衡或钝化通过 `KillSwitch` 正常停止时，收尾回调检查 `pendingUnflushed.getAndSet(None)`，把最后暂存的一批补刷入库后再宣告流完成。线上实测 5,000 行突发同步共拆成 37 个批次，其中 **30 次状态库 `event_journal` 写入被直接合并省去（削减 81.1%）**。

### 3.4 异构方言与开放湖仓扩展契约：PostgreSQL `UNNEST` 与 Apache Iceberg v2（`cdc.spi`）

由于整套幂等证明只要求目标存储支持**“原子提交业务变更与 `group_ledger` 收据”**，[`SinkApplyEngine.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SinkApplyEngine.scala) 自然延伸至异构关系库与开放湖仓：
1. **PostgreSQL 强类型 `UNNEST` 列数组单次往返压入（[`PostgresSinkApplyEngine.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala)）**：在同一事务内校验 `pekko_sync_cdc_group_ledger` 后，结合目标表列元数据无损绑定 `BigDecimal / BYTEA Base64 解码 / 时间戳 / JSONB`，通过 `INSERT INTO target SELECT * FROM UNNEST(?::bigint[], ?::numeric[], ?::bytea[], ...) ON CONFLICT (pk) DO UPDATE` 在 1 次网络 RTT 内完成整批写入。
2. **开放湖仓 Apache Iceberg v2 + Parquet 直写插件（`P8`，[`IcebergParquetApplyEngine.scala`](../../../iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg/IcebergParquetApplyEngine.scala)）**：独立可选模块 `pekko-cdc-sink-iceberg` 先经 `CdcZSetBatchFolder` 折叠热点变更并抵消 $0_{\mathbb{Z}}$ 瞬态行，随后零 Hadoop 依赖写出标准 `PAR1` Parquet **Data Files**（`content = 0`）与 **Equality-Delete Files**（`content = 2`，携带主键 `equality-ids`），并将 `pekko.cdc.ledger-digest` 原子封存入 Iceberg v2 Snapshot Summary 元数据（基于 `version-hint.text` 乐观锁 CAS 提交），无需外挂关系库即可实现湖仓端到端精确一次落盘。

---

## 小结

走完一条 `UPDATE` 的全路径可以看到：系统没有借用任何跨库分布式锁，而是靠捕获侧的**跨回调组配对（$I_g$）**守住原子边界，靠**单链表前驱指针 `prevSubscriptionSeq`** 打通内存直推与磁盘日志，最后靠**目标库同事务账本**接住所有重放并反哺状态库减负。

但故事还没完：如果进程偏偏死在目标端 `connection.commit()` 发出去之后、MySQL 响应包传回来之前（即客户端只拿到一个 `08S01 Communications link failure`），或者系统连跑半年后 `pekko_capture_log` 与 `pekko_sync_cdc_group_ledger` 攒下了几千万条记录，这套机制怎么自证安全并清理现场？下一篇进入恢复与 Purge 内核——见[第三篇：跨存储域崩溃恢复与日志 Purge](03-real-mysql-journal-failure.md)。
