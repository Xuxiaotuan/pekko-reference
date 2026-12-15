# Pekko CDC 内核剖析（二）：一条行变更的内核生命周期——事件组组装、双路队列与目标账本

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

第一篇把捕获端与消费端拆进了两个物理隔离的集群角色。本文顺着一条真实的 MySQL 行修改（`UPDATE` / 主键修改）一路往下追，拆解它在 `b33fd88`（Pekko-Native CDC v2）内核中的完整生命周期：从 Debezium 吐出 `SourceRecord` 开始，怎么跨回调组装成不可变事件组 $I_g$，怎么写入双后端共享日志 `L`（兼容 `state-mysql` 或原生 3 副本顺序段 WAL `pekko-wal`）并经定制二进制线协议与 `CaptureRingBuffer` 热环直推，最后怎么穿过 `parsePreboundCanonical` 零重编码通道、$K=4$ 子通道与 DBSP $\mathbb{Z}$-Set 折叠器，在没有跨库 XA 事务的条件下精确落入目标 MySQL。

## 0 结论

跨进程、跨 MySQL 实例传递一条变更，要想同时做到“崩溃重放零重复、同主键修改强保序、热路径高吞吐低分配”，整条数据面靠五条环环相扣的内核机制支撑：

1. **最小原子重放单元是 `MySQLCdcGroup`，而不是单条 `SourceRecord`**。普通增删改是一元单成员组 `single.c/u/d`；修改主键（`UPDATE orders SET id = 2 WHERE id = 1`）被拆出的 `Delete` 与 `Create` 必须在捕获侧配对成二元有序组 `Vector("pk.d", "pk.c")`，未配齐前扣住 `Pending` 前缀屏障绝不确认源端位点。
2. **单回调捕获采用 `appendBatchAndCover` 单事务原子合并 + 事务外零 AST 预压缩**。在 `state-mysql` 事务锁外部完成 `CdcFastJson` 流式规范化编码、SHA-256 指纹与 `ThreadLocal[Deflater]` `"Z1:"` 压缩；进事务后一次性写入 `GROUP` 帧、推进订阅表 `last_group_seq`、追加覆盖 `ACK` 帧并更新 `pekko_capture_readers`，把捕获端状态库事务提交次数砍半。
3. **双路传输靠订阅级单向链表前驱指针 `prevSubscriptionSeq` 无锁衔接**。`CaptureBatchStage` 只认 `head.prevSubscriptionSeq == expected` 且 `schemaId` 一致的连续前缀；一旦丢包、分片漂移或跨 Schema 变界，无需任何分布式协调锁，直接切换 `CapturedLogReader`（先做单语句无锁 MVCC 预检）从 `L` 精确补齐。
4. **目标端幂等靠同事务乐观认领 `pekko_sync_cdc_group_ledger` + 64 字节定长证据摘要**。常态走 Savepoint 保护下的多行 `INSERT VALUES` 乐观认领（零前置 `SELECT` 查询），仅在唯一键冲突重放时回滚 Savepoint 比对 64 字节 SHA-256 证据摘要，严格区分 `Committed`、`AlreadyCommitted` 与 `ProtocolConflict`。
5. **单表吞吐经六阶段演进实现 `5.45×` 跃升（最高 `6,122 rows/s`）**。在 Stage 4 打磨跨事务合批、显式多行 SQL、单次解析 $K=4$ `SubSpanBatchPipeline` 与 `appendBatchAndCover` 达到双核 `4,068.55 rows/s` 的基础上，Stage 5（Pekko-Native CDC v2）引入 **定制大端序 `CdcBinaryWireSerializer`（ID `20261214`）+ `128 MiB` `CaptureRingBuffer` + `pekko-wal` 主写日志（数据面 `jdbcGroupRows = 0`）+ `CapturePayloadCodec` V2 批头去重 + Worker `parsePreboundCanonical` 零重编码**，在严格等总资源下把单表突发吞吐进一步推升至中位 **`6,066.59 rows/s`**（峰值 **`6,122.22 rows/s`**，P95 **`1,901 ms`**），对同配额 Flink CDC 的差距压到 **`1.71×`**。

![一行变更的内核生命周期：跨回调主键配对、双通道指针与目标账本](../../assets/dual-path-group-lifecycle.svg)

---

## 1 事件的数据组织：从 `SourceRecord` 到 `pekko_capture_log` 压缩帧

### 1.1 为什么物理 Binlog 位点 `(file, pos)` 当不了事件唯一键？

在 MySQL `binlog_format = ROW` 下，一条 `UPDATE orders SET status = 'PAID' WHERE buyer_id = 42` 如果命中了 10 行记录，Binlog 中只记录一个 `UPDATE_ROWS_EVENT` 事件头，10 行变更共享完全相同的 `(file, pos)`，仅靠事件体内部的 `row = 0..9` 下标区分。若只拿 `(file, pos)` 当幂等键，同一语句的后 9 行会被当成重复事件直接静默吞掉。

更凶险的是聚簇索引主键修改。就像 InnoDB B+Tree 内部把修改主键拆成“旧主键记录打 Delete Mark + 插入新主键记录”一样，Debezium 解析主键更新时也会吐出两条独立的 `SourceRecord`：
- 第一条是 `op = "d"`（旧主键），Header 携带 `__debezium.newkey`；
- 第二条是 `op = "c"`（新主键），Header 携带 `__debezium.oldkey`。

这两条记录不仅分属两次调用，甚至经常**恰好卡在 Debezium `max.batch.size` 边界上，被拆进前后两次不同的 `handleBatch` 回调里**！如果第一批回调结束就单独放行了 `DELETE(id=1)`，下游一旦在两批之间发生故障切换、重放或按主键哈希分入不同并发子通道，`id=1 -> id=2` 的原子迁移语义就会被彻底撕裂。

### 1.2 内存代数：`MySQLCdcEnvelope`、`MySQLCdcGroup` 与跨回调配对器

内核在 `common` 模块中将物理行事件抽象为两层不可变代数结构（[`MySQLCdcEnvelope.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala)、[`MySQLCdcGroup.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala)）：

```scala
// MySQLCdcEnvelope.scala —— 单条行变更全列镜像 (要求 binlog_row_image = FULL)
final case class MySQLCdcEnvelope(
    version: Int,
    op: CdcOperation,              // Read("r") / Create("c") / Update("u") / Delete("d")
    key: JsObject,
    before: Option[JsObject],
    after: Option[JsObject],
    source: MySQLCdcSourcePosition // connectorId, db, table, file, pos, row, ts
)

// MySQLCdcGroup.scala —— 跨存储域传递与目标账本判重的最小原子单元
final case class MySQLCdcGroup(
    groupId: String,
    members: Vector[(String, MySQLCdcEnvelope)] // Vector("single.u" -> e) 或 Vector("pk.d" -> d, "pk.c" -> c)
)
```

确定性组身份 `groupId`（即 $I_g$）由订阅协议三元组 `(replicationId, generation, sourceLineage)` 加上库名、表名以及首成员的三维物理坐标 `(file, pos, row)` 经规范化 JSON 计算 SHA-256 派生：

```scala
// MySQLCdcGroup.scala —— 确定性组身份派生：同一谱系重放 100 次结果逐位相同，Resync 换代自动隔离
def id(protocol: MySQLCdcGroupProtocol, e: MySQLCdcEnvelope): String = {
  val s = e.source
  hash(canonical(JsArray(Vector(
    protocol.json, JsString(s.database), JsString(s.table),
    JsString(s.file.get), JsNumber(s.position.get), JsNumber(s.row.get)
  ))))
}
```

跨回调主键配对由 [`MySQLCdcGroupAssembler.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala) 严格守卫：
1. 普通行变更（无 `__debezium.newkey / oldkey` 头）直接封装为一元组 `Vector(("single." + op.code) -> env)`；
2. 带 `__debezium.newkey` 的 `Delete` 暂存入 `half = Some(d)` 槽位，**绝不提前输出**，其所属回调的 `Pending.remaining` 保持 `> 0`，扣住源端位点不刷盘；
3. 下一条记录到达（哪怕跨越了 Debezium 回调边界）时，强制核验 `op == Create && d.newKey == c.key && c.oldKey == d.key` 且源位点上下文连续，配对输出二元组 `Vector("pk.d" -> d.envelope, "pk.c" -> c.envelope)` 并清空 `half`，前后两个回调的完成计数才一并归零。

### 1.3 捕获端热路径的三次火焰图消融：`CdcFastJson`、`TurboFilter` 陷阱与 `ThreadLocal[Deflater]`

为了让跨 JVM 的 SHA-256 摘要逐字节一致，`canonicalJson` 要求所有 JSON 对象键严格按字典序输出。在高频突发压测抓取异步 CPU / Allocation 火焰图时，我们在捕获热路径上连续抓出并消灭了三处隐蔽的性能杀手：

1. **零 AST 流式编码器（[`CdcFastJson.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcFastJson.scala)）**：彻底绕开为每行构造多层不可变 `Spray-JSON` `JsObject` AST 树的年轻代分配风暴，直接基于 Jackson Streaming `JsonGenerator` 按预排序字段流式写出规范化 UTF-8 字节，配合 `ThreadLocal[MessageDigest]` 与 JDK 17 零分配 `HexFormat.of().formatHex` 一步算出 `groupId` 与帧摘要；
2. **Logback `TurboFilter` 导致的 `Struct.toString()` 隐式全量字符串格式化**：火焰图曾意外暴露：即便日志级别设为 `INFO`，Debezium 内部高频调用的 `logger.trace("...", record)` 在装有全局 `TurboFilter` 时仍会先行求值参数或触发高开销路径，在每秒数千行下白白烧掉大量 CPU！清理捕获热路径冗余格式化与诊断开销后，捕获线程分配率骤降；
3. **`ThreadLocal[Deflater]` 复用、`CapturePayloadCodec` V2 与无 `LONGTEXT` 存在性探测（[`CapturePayloadCodec.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/codec/CapturePayloadCodec.scala)）**：采用 `ThreadLocal[Deflater]` + `reset()` 零 JNI 分配复用，V2 协议进一步对同表同协议均匀微批提取共享批头并跳过 `< 2 KiB` 小载荷无谓 Deflate 压缩（完全向后兼容 V1）；幂等探测重复帧时只查窄索引列 `SELECT seq, subscription_id, schema_id, digest FROM pekko_capture_log WHERE capture_id=? AND source_key IN (...)`（不读 `LONGTEXT payload`），彻底消除重复解压与大字段页读取。

### 1.4 物理表结构与 `appendBatchAndCover` 单事务原子合并

组装好的事件组写入状态库的 `pekko_capture_log`（表结构定义见 [`CaptureStoreSchema.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureStoreSchema.scala)），同时同步维护订阅目录表的窄列水位 `last_group_seq`：

```sql
CREATE TABLE pekko_capture_log (
  capture_id      VARCHAR(64)  NOT NULL,
  seq             BIGINT       NOT NULL, -- 捕获域内严格单调递增序号 (1, 2, 3...)
  source_key      CHAR(64)     NOT NULL, -- 发生源唯一键哈希, 防重复追加
  kind            VARCHAR(16)  NOT NULL, -- PROFILE / SCHEMA / BARRIER / GROUP / ACK
  table_name      VARCHAR(128) NOT NULL,
  subscription_id VARCHAR(128) NOT NULL,
  schema_id       CHAR(64)     NOT NULL, -- 事件发生时刻生效的多版本 Schema 指纹
  payload         LONGTEXT     NOT NULL, -- 规范化 JSON 或 Z1:<Base64(Deflate)> 压缩帧
  digest          CHAR(64)     NOT NULL, -- 基于未压缩逻辑 JSON 计算的 SHA-256 帧摘要
  point_json      TEXT         NULL,
  resume_json     LONGTEXT     NULL,
  PRIMARY KEY (capture_id, seq),
  INDEX idx_occurrence (capture_id, source_key), -- 分区表遵守 MySQL ERROR 1503: 唯一性由围栏单写者 + 索引探针保证
  INDEX deliveries (capture_id, subscription_id, seq),
  INDEX idx_capture_kind_seq (capture_id, kind, seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  PARTITION BY RANGE (seq) (...);
```

再看 [`MySQLCaptureStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala)（已按职责拆分为门面 + [`CaptureSchemaStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSchemaStore.scala) + [`CaptureMySqlBatchAppender.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureMySqlBatchAppender.scala) + [`CapturePrimaryWalAppender.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CapturePrimaryWalAppender.scala) 四协作类）中 `appendBatchAndCover` 的两段式流水设计：
- **锁外预备阶段（`preparedGroups`）**：在进入 `tx` 获取 `pekko_capture_readers FOR UPDATE` 行锁**之前**，先把整批组的内存校验、`canonicalJson`、`"Z1:"` Deflate 压缩、`sourceKeyHash` 与 UTF-8 字节预算全部算完；
- **锁内单事务原子提交阶段**：锁内仅做内存/缓存路由匹配、一条多行批量 `INSERT INTO pekko_capture_log VALUES ...`、按订阅批量推进 `UPDATE pekko_capture_subscriptions SET last_group_seq = GREATEST(last_group_seq, ?)`，随即在同一事务连接 `c` 上直接调用 `ackChainStore.coverSequenceInBatchTx` 追加 `ACK` 帧并执行**唯一一次** `UPDATE pekko_capture_readers SET next_seq=?, used_bytes=?, frontier=?`。此外，源端普通业务事务的 `BEGIN / END` 元数据在无挂起控制标记时**不再强行切断 `stagedGroups` 微批**，让跨小事务的连续行修改自然聚合成满载微批一次刷盘！

### 1.5 Pekko-Native CDC v2 数据面跃迁：`CdcBinaryWireSerializer`、`CaptureRingBuffer` 与 `pekko-wal` 主写日志

当 Stage 4 把 `state-mysql` 路径优化到双核 `4,069 rows/s` 后，瓶颈已彻底收敛在 InnoDB B+Tree 事务刷盘与通用序列化开销上。Pekko-Native CDC v2（Track C2）在不改写上层 `D/L/J/T` 契约的前提下，对数据面热路径做了三层原生替换：

1. **零拷贝二进制线协议（[`CdcBinaryWireSerializer.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala)，`serializerId = 20261214`）**：实现 Pekko Artery `ByteBufferSerializer`，强制统一 `ByteOrder.BIG_ENDIAN` 与边界长度校验，直接对 `PushCapturedGroups`、`FetchRingGap` 及 WAL 复制帧执行零中间对象二进制编解码；
2. **`128 MiB` 捕获端内存热环与异步非阻塞补洞（[`CaptureRingBuffer.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ring/CaptureRingBuffer.scala)）**：捕获端每批提交后同步写入 128 MiB 定容内存环；仅 Active Capture Leader 注册 `CaptureRingResponder` 响应 Worker 的 `CaptureRingClient.fetchGapAsync` 非阻塞补洞请求，短时网络抖动或断链直接在内存微秒级愈合，命中失败再回退持久存储；
3. **可插拔 `pekko-wal` 3 副本顺序段 WAL（[`PekkoWalSegmentStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalSegmentStore.scala) + [`PekkoWalPrimaryLog.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalPrimaryLog.scala) + [`PekkoWalReplicationActor.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalReplicationActor.scala)）**：通过 `pekko.cdc.shared-log.backend = "pekko-wal"` 开启（集中配置见 [`CdcV2FeatureFlags.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcV2FeatureFlags.scala)）。流式稳态表的 `GROUP / ACK` 经 [`CapturePrimaryWalAppender.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CapturePrimaryWalAppender.scala) 直接顺序追加至 64B 帧头 + `CRC32C` 校验 + 4 KB 段级 BloomFilter 的滚动段文件，并由 `PekkoWalClusterCoordinator` 通过 Pekko Receptionist 驱动 2/3 Quorum 副本复制与 `StreamRefs` 追赶——**数据面 `jdbcGroupRows = 0`**，同时在 Worker 端通过 `MySQLCdcGroup.parsePreboundCanonical` + `withCanonicalRowsHint()` 直接复用已规范化 JSON 跳过二次重编码，保证目标库 64 字节 `group_ledger` SHA-256 证据逐位不变。

---

## 2 双路衔接：一条 `prevSubscriptionSeq` 指针怎么无锁消除推拉乱序？

日志落入 `pekko_capture_log` 后，如果 Worker 只靠定时跑 SQL 轮询 `L` 表，每批数据都要在状态库经历“写盘 + 查询读出”双倍 I/O，且轮询间隔直接垫高了端到端延迟；反过来，如果 Capture 在 `tx` 提交成功的下一微秒顺手经 Artery TCP 把刚落盘的这批组直推给目标 `TableActor`，就会立刻遇上经典的**推拉并发乱序难题**：

```text
1. 表 orders_06 当前已消费到全局序号 seq = 100
2. Capture 连续落盘三帧属于 orders_06 的数据: seq = 105, seq = 108, seq = 112
   (注意中间的 101..104, 106..107 属于同实例其他表 orders_01 / orders_02!)
3. Artery 网络抖动或分片刚迁移: seq = 105 的推送包丢了，seq = 108 先进了 orders_06 的内存队列!
```

问题来了：**因为 `seq` 是整个捕获域所有表共享的全局递增序号，单张表自己的合法帧序号 `100 -> 105 -> 108` 本来就是跳号的！** Worker 看到 `expected = 100` 而队头躺着 `seq = 108` 时，怎么区分“101~107 全是别的表的帧（`108` 紧接 `100`，零丢包）”与“中间漏掉了属于本表自己的 `105`（发生了丢包）”？

解法非常优雅——捕获端在事务内分配序号时，顺手用 `lastSubSeqCache`（持久化恢复时自动从 `last_group_seq` / 日志回填）为每个订阅串起一条**订阅私有的单向链表指针 `prevSubscriptionSeq`**：
- 帧 `105` 携带 `prevSubscriptionSeq = 100`；
- 帧 `108` 携带 `prevSubscriptionSeq = 105`。

现在翻开消费端 [`CaptureTableGraphAccess.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala#L272-L323) 中 `CaptureBatchStage.pump()` 的状态机代码，快慢双路切换连一把锁都不用加：

```scala
// CaptureTableGraphAccess.scala (CaptureBatchStage.pump 核心逻辑)
val queue    = inbox.queue
var head     = queue.peek()
var expected = pending.lastOption.fold(current)(_.sequence)

while (
  head != null && pending.size < batchSize && (
    head.sequence <= expected || (
      expected > 0 &&
      head.prevSubscriptionSeq == expected &&
      pending.headOption.forall(_.schemaId == head.schemaId)
    )
  )
) {
  queue.poll()
  if (head.sequence > expected) {
    pending :+= head
    expected = head.sequence // 前驱指针严丝合缝且同 Schema：拼入内存快路批次!
  }
  head = queue.peek()
}

val groups = pending
pending = Vector.empty
val gap = groups.isEmpty && head != null
if (gap) queue.clear() // 发现前驱断层 (如 expected=100 却收到 prev=105)：一键清空队列切回查 L!
```

四个分支把所有边界封得滴水不漏：
1. **重复推送旧帧（`head.sequence <= expected`）**：直接弹出忽略，既不发 SQL 也不重置空闲退避计时器；
2. **前驱指针吻合且 `schemaId` 相同（`head.prevSubscriptionSeq == expected`）**：零 SQL 读取直接在内存组装 `CdcCapturedBatch` 推往下游；
3. **撞上 Online DDL 的新 `schemaId` 边界**：`forall(_.schemaId == head.schemaId)` 为 `false`，精准停在队头留给下一批，确保单个批次内绝不混装新旧两种表结构；
4. **发生网络丢包、分片重平衡或刚从长暂停积压恢复（`gap == true`）**：`queue.clear()` 清空乱序内存包，回退调用 `CapturedLogReader.readBatch` 从持久表 `L` 精确拉取 `(current, ...]`（若处于追赶积压态还会自动触发 `boosted` 4 倍扩批加速追平），追上最新水位后下一帧推送自动重新接回 `prevSubscriptionSeq` 内存快路！

*(注：这里还藏着一个我们在实机验证中补齐的跨阶段衔接细节：当一张非空表刚完成 `[B, F]` 回放转入 `STREAMING`，或 `TableActor` 重启恢复时，`current` 游标可能停在终点围栏 `BARRIER(F, seq=200)` 上，而该订阅上一条 `GROUP` 帧是 `seq=185`，因此下一条增量帧携带的 `prevSubscriptionSeq` 是 `185` 而非围栏序号 `200`；内核通过在 `CaptureSubscription` 与恢复游标间对齐最后有效订阅帧序号，加上第一篇讲的 `initialPushed` 唤醒帧预置，使冷唤醒与热态均达成 `100%` 直推衔接。)*

在运行时控制台（`:8080/ui`）的单表 `Table Pipeline & Actor` 视图中，这条由 `Artery Push` 快路、`poll (B, F]` 慢路以及 `Commit T -> Persist J -> Consumer ACK (L) -> Partition GC & Release D` 组成的四域闭环实时可见：

![单表四状态域双通道与水位闭环实时 DAG](../../assets/ui-table-pipeline-dag.png)

---

## 3 目标端落库：乐观账本认领、显式多行 SQL 与 $K=4$ 子通道流水线

批次离开 `CaptureBatchStage` 后，就进入了决定单表吞吐上限与数据一致性的核心引擎：[`SubSpanBatchPipeline.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala) 与 [`MySQLCdcApplyEngine.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala)。

### 3.1 为什么不能省掉 `pekko_sync_cdc_group_ledger`？以及如何把账本开销压到极致？

一个常见的疑问是：既然源库开了 `binlog_row_image = FULL`，目标端直接跑 `INSERT ... ON DUPLICATE KEY UPDATE` 和 `DELETE WHERE pk = ?` 不就幂等了吗？为什么非要在目标库同事务维护一张 `pekko_sync_cdc_group_ledger` 收据表？

三个硬性场景决定了裸业务表自证不了精确恢复：
1. **主键迁移组（`pk.d + pk.c`）与后续键重用交错**：若批次内含 `DELETE(1) + INSERT(2)`，提交 `T` 成功但 `08S01` 断连未推进 `J`；重放时若不查收据表，根本无法区分“上次没提交”与“上次已提交且后续状态已演进”；
2. **协议与谱系防篡改（`ProtocolConflict`）**：账本不仅记 `group_id`，还存绑定了 `(group, streamIdentity, targetTable)` 的证据指纹 `evidence`。一旦重放发现同 `group_id` 对应不同 `evidence`，立即抛出 `ProtocolConflict` 原地熔断，严防错配路由静默污染生产表；
3. **目标表共享所有权围栏（`FOR SHARE`）**：每次目标事务开启先走 [`BootstrapReplaySink.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/BootstrapReplaySink.scala) 执行 `SELECT bootstrap_id, table_name, schema_id FROM pekko_bootstrap_targets WHERE target_key = ? FOR SHARE`——既允许同一表内 $K=4$ 条子通道 `S + S` 相容零等待并发提交，又严密互斥并发 `ALTER TABLE` 演进或 `Resync` 新世代接管时的 `FOR UPDATE`（`X` 锁）。

但在早期的实机压测中，账本表曾把单表等效提交 RTT 拖慢到 `118 ms`（吞吐掉到 `~1,085 rows/s`）。我们在 [`GroupLedgerStore.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala#L127-L217) 中用三项外科手术把账本写入耗时压回了 `1 ~ 2 ms`：
- **证据定长化（`1.25 KiB LONGTEXT -> 64 B CHAR(64)`）**：将完整组 JSON 替换为不可逆 SHA-256 摘要（`evidenceMatches` 同时向下兼容旧明文行），彻底消灭 InnoDB 溢出页（Off-Page Blob）写入；
- **Savepoint 乐观认领（`claimNewGroups`）**：99.99% 的正常流批次都是首次到达，以前每批先跑一条 `SELECT group_id, evidence FROM pekko_sync_cdc_group_ledger WHERE group_id IN (...)` 纯属空转随机读！现在直接在 `connection.setSavepoint()` 后执行单条多行 `INSERT INTO pekko_sync_cdc_group_ledger(group_id, evidence) VALUES (?,?),(?,?)...`——**正常路径零 `SELECT` 读取**；唯有撞上 `DuplicateKey`（崩溃重放）时才回滚到 Savepoint 查出已存在收据比对 `evidence` 并滤出未提交新组补写；
- **双条件有界保留裁剪**：确保随机 SHA-256 主键的账本表体积始终驻留在 `innodb_buffer_pool_size` 热缓存之内（第三篇详述）。

### 3.1b 真实缺陷警示：并行分桶落库时，收据认领与业务 DML 绝不能跨连接拆事务！

在审计并压测 `apply-parallelism > 1` 分桶并发落库路径时，我们曾抓到一个足以酿成静默丢数据的致命事务边界缺陷（完整复盘见 [`2026-12-10-defect-parallel-apply-correctness.md`](../research/2026-12-10-defect-parallel-apply-correctness.md)）：

- **旧错误写法**：主连接 `connRef` 先调 `claimNewGroups` 并执行 `connRef.commit()` 把整批 `32` 行的账本收据全部提交落盘，然后再把业务 DML 分成 4 个主键哈希桶交给 4 条子连接去写业务表！一旦第 2 个桶在建连或执行 DML 时抛错中断，**账本已经永久领先于业务表数据**——等 `TableActor` 1 秒后退避重试重新送入这 `32` 行时，`claimNewGroups` 看到 `32` 条收据全在账本里，当场返回 `AlreadyCommitted`，目标表永久少掉失败桶的数据！
- **同期抓到的第二个分桶对称性缺陷**：旧代码里 `Upsert` 按主键值逐列哈希分桶，而 `Delete` 却误对包装后的 `Vector[BoundValue]` 对象取哈希，导致同一主键的 `INSERT` 与紧随其后的 `DELETE` 落入不同并发桶乱序执行，`32` 个主键先插后删在 4 并发下竟残留了 `15` 行幽灵数据！

**根治铁律**（见上文 `MySQLCdcApplyEngine.scala:293-310`）：先释放主连接，**每个哈希桶必须在自己独立的单条 JDBC 连接与同一个本地事务内，原子完成 `beforeTargetWrite(FOR SHARE) + guardInterval + claimNewGroups + DML + COMMIT`**；且 `Upsert` 与 `Delete` 严格提取同一组目标主键列值通过同一个分桶函数路由。

### 3.2 单次解析贯通 $K=4$ `SubSpanBatchPipeline`、DBSP $\mathbb{Z}$-Set 折叠与显式多行 SQL 编译

为什么在 12 月 10 日的早期实机测试中打开 `SubSpanBatchPipeline (K=4)` 没能测出显著加速，而在 12 月 14 日的五轮打磨后，单表突发吞吐从 **`1,113.44 rows/s` 一路飙升到单核 `2,725.55 rows/s`、双核 `4,068.55 rows/s`（峰值 `4,362.08 rows/s`）**？

因为之前有三条隐藏的串行枷锁把 $K=4$ 子通道给“饿死”了：
1. **源端 `BEGIN/END` 断批导致每批只有寥寥几行**：捕获侧原先一遇到普通业务事务 `BEGIN/END` 就立刻切批刷盘，导致下游拿到的 `CdcCapturedBatch` 碎成极小批次，$K=4$ 子通道根本分不到足够重叠的组；
2. **双倍 JSON 反序列化开销**：`SubSpanBatchPipeline` 为了提取主键计算 `MurmurHash3(canonicalPk) mod K` 把整批 `rawGroups` 解析了一遍 `MySQLCdcGroup`，切分成 `SingleLaneRun` 交给 `MySQLCdcApplyEngine` 后，底层居然丢掉已解析对象、又把原始 JSON 字符串重新解析了一遍！现在 `CdcCapturedBatch` 挂载惰性解析缓存 `parsedGroups(protocol)` 并随 `SingleLaneRun` 直传底层，消除双倍解析；
3. **JDBC `executeBatch` 多语句往返 vs 显式多行 SQL 编译（关键一跃！）**：以前依赖 JDBC `PreparedStatement.addBatch()`，即便开启 `rewriteBatchedStatements=true`，删除语句 `DELETE FROM t WHERE id = ?` 也不会被 MySQL Connector/J 改写为单条 `IN` 语句（100 行删除仍是 100 条 SQL 执行计划开销），且混合批次拆包效率受限。现在 `MySQLCdcApplyEngine` 直接显式编译生成：
   - **批量 Upsert**：`INSERT INTO target (c1, c2, ...) VALUES (?, ?, ...), (?, ?, ...) AS new_row ON DUPLICATE KEY UPDATE c2 = new_row.c2, ...`（按 256 行分块，1 次编译执行写完整个子批）；
   - **单主键批量 Delete**：`DELETE FROM target WHERE pk IN (?, ?, ...)`（复合主键亦自动编译为行构造器 `WHERE (k1, k2) IN ((?,?), (?,?))`）。

在这套干净利落的编译层之上，单表内部的两级代数加速才真正火力全开：

- **$K=4$ 跨批主键哈希子通道 + 双槽局部栅栏（[`SubSpanBatchPipeline.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala)）**：单键组按规范化主键哈希固定路由至专属异步通道 `laneLocks(i)`，严格保证跨批同主键修改 FIFO 串行，而不同主键跨 4 条连接重叠执行填平网络与 `fsync` RTT；一旦遇到跨键主键修改 `pk.d(k_old -> lane a) + pk.c(k_new -> lane b)`，生成 `DualLaneBarrier(min(a,b), max(a,b))` **仅同步涉及的两条通道**（其余 $K-2$ 条通道零停顿继续并发），若表含二级唯一索引则自动挂载 `CausalitySlotDetector` 按 1,024 因果槽追踪全唯一键冲突边；所有乱序完成的批次由 $O(1)$ 双向链表 `ContiguousFrontierTracker` 汇总出无空洞连续前缀水位推进 `J` 与 `L`。
- **DBSP $\mathbb{Z}$-Set 相位感知批内折叠（[`CdcZSetBatchFolder.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/algebra/CdcZSetBatchFolder.scala)）**：在编译 SQL 前对子批内同主键变更链做代数望远镜归约（如同一行连续 20 次 `Update` 折叠为最终 1 次 `Update`，且所有 `Delete` 排在 `Upsert` 之前确保单子批最多执行 1 条 `DELETE IN` + 1 条 `INSERT VALUES`）。**相位安全不变量**：同批内 `Create(k) -> ... -> Delete(k)` 净权重归零（$0_{\mathbb{Z}}$）时，**仅在 `STREAMING` 相位抵消为 0 次业务表 DML**（账本收据仍照写不误）；而在全量转流 **`REPLAYING` `(B, F]` 相位则强制保留一条幂等墓碑 `Delete(k)`**，确保抹除异步快照切片可能在 `Create` 与 `Delete` 之间读到并写入目标表的中间态残影！

### 3.3 严格等总资源六阶段演进实证（36 次运行，双端 `25,001` 行 SHA-256 100% 一致）

2026 年 12 月 14 日至 15 日，我们在本地隔离容器中固定源库/目标库配额，将 Pekko CDC（`1 Capture + 1 Worker + 1 state-mysql`）与 Flink CDC 3.6（`1 JM + 1 TM + 1 SQL Gateway`）锁死在**完全相等的 3 容器总 CPU 与总内存（每容器 `1,536 MiB`）**下，用同一套工作负载（`1` 行种子 + `5,000` 行预热 + `20,000` 行事务突发，每次运行校验源目 `25,001` 行 SHA-256 `3fc51a0f...5790d`）完成了六阶段各 3 轮交替实测：

| 演进阶段（每组 Pekko 与 Flink 交替跑 3 轮，共 36 次运行） | 引擎侧 3 容器总配额 | Pekko 中位吞吐（区间） | Pekko P95 / P99 延迟 | 同组配对 Flink 中位吞吐 | 等资源吞吐比值 |
|---|---|---:|---:|---:|---:|
| **基线（`BEGIN/END` 断批 + JDBC 逐条批 + 双事务 ACK）** | `3 × 1 CPU / 4.5 GiB` | `1,113.44 rows/s` `[1,098, 1,126]` | `16,093 / 16,280 ms` | `9,655.12 rows/s` (`p=1`) | `8.67×` |
| **Stage 1（跨事务合批 + 捕获热路径瘦身 + `ThreadLocal[Deflater]`）** | `3 × 1 CPU / 4.5 GiB` | `1,425.66 rows/s` (`+28.0%`) | `12,184 / 12,410 ms` | `10,112.40 rows/s` (`p=1`) | `7.09×` |
| **Stage 2+3（显式多行 `INSERT VALUES` / `DELETE IN` + 单次解析 `SubSpan K=4`）** | `3 × 1 CPU / 4.5 GiB` | `2,659.94 rows/s` (`+138.9%`) | `6,612 / 6,790 ms` | `10,305.18 rows/s` (`p=1`) | `3.87×` |
| **Stage 4 单核（单回调 `appendBatchAndCover` 单事务合并）** | `3 × 1 CPU / 4.5 GiB` | `2,725.55 rows/s` `[2,347, 2,823]` (`+144.8%`) | `6,350 / 6,410 ms` | `10,417.77 rows/s` (`p=1`) | `3.82×` |
| **Stage 4 双核（两侧同步升配，Flink 开放 `slots=2, p=2`）** | `3 × 2 CPU / 4.5 GiB` | `4,068.55 rows/s` `[3,929, 4,362]` (`3.65×` 基线) | `3,371 / 3,394 ms` | `11,670.82 rows/s` (`p=2`) | `2.87×`（最低 `2.60×`） |
| **Stage 5 双核（Pekko-Native v2 `pekko-wal` + 二进制线协议 + 热环，`jdbcGroupRows = 0`）** | **`3 × 2 CPU / 4.5 GiB`** | **`6,066.59 rows/s`** `[6,052, 6,122]` (**`5.45×` 基线，较 S4 再涨 `+49.1%`**) | **`1,901 / 1,920 ms`**（P95 再降 `43.6%`） | **`10,363.47 rows/s`** (`p=2`) | **`1.71×`（最佳配对 `1.68×`）** |

每一档跃升都能在物理 I/O 上精确对账：拔掉数据面 `state-mysql` 切至 `pekko-wal` 后，Pekko CDC 不仅跑出了中位 **`6,066.59 rows/s`**（峰值 **`6,122.22 rows/s`**）、P95 延迟从 `16.09 s` 压到 **`1.90 s`**，三容器结束驻留内存合计 **`1,560 MiB`**，比同轮 Flink CDC 的 **`1,738 MiB`** 低 **`178 MiB`**；最后剩下的 **`1.71×`** 差距，几乎全部对应目标端同事务维护 64 字节 `group_ledger` 幂等收据（防 `08S01` 重复写）与捕获端 JSON 载荷编解码的刻意架构取舍。

### 3.4 状态库 `J` 的尾感知写合并：用目标账本反哺砍掉 80%+ 的 `event_journal` 随机写

正因为目标库 `T` 的 `pekko_sync_cdc_group_ledger` 已经兜住了所有重放幂等性，[`TableCdcGraph.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) 根本不需要每提交一批 `T` 都同步去状态库写一次 `event_journal`（`J`）和消费者水位！

```scala
// TableCdcGraph.scala —— 尾感知合并刷盘 (默认 coalesceEvery = 8, 时间窗 500ms)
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

- **满载突发期**：每 8 个连续满载批次合并写 1 次 `J` 与 `pekko_capture_consumers_v1`，实测直接削减 **`81.1% ~ 84.4%`** 的状态库进度写 IOPS；
- **流量收尾期（`isTailBatch`）与流停止钩子（`rawDone`）**：一旦最后一批不满载尾批到达或流正常钝化停止，当场把最新水位刷入状态库，绝不留尾巴阻碍共享日志 `L` 的分区回收。

*(补充一处恢复诊断护栏：当某张表重试预算耗尽转入终态 `PAUSED` 时，内核严格保护最初捕获到的真实底层根因不被外层预算耗尽码 `automatic_recovery_exhausted` 覆盖，确保运维一眼看到真实的 `capture_not_ready` 或 SQL 错误，详见 [`2026-12-10-defect-recovery-cause-overwritten.md`](../research/2026-12-10-defect-recovery-cause-overwritten.md)。)*

---

## 小结

顺着一条 MySQL 变更走完全程可以看到：系统没有引入脆弱的跨库 2PC/XA 锁，而是靠捕获侧的**跨回调组配对（$I_g$）与双后端共享日志 `L`（`state-mysql` 单事务合并或 `pekko-wal` 顺序段 WAL）**守住源端原子边界，靠**定制 `CdcBinaryWireSerializer` + `128 MiB` `CaptureRingBuffer` + `prevSubscriptionSeq` 链表指针**无锁贯通热冷通道，最后靠**Savepoint 乐观账本 + `parsePreboundCanonical` 零重编码 + 显式多行 SQL + $K=4$ `SubSpanBatchPipeline`** 跑出双核六千行/秒的精确一次落库。

那么，如果客户端恰好死在目标库 `COMMIT` 发出去之后、TCP 响应包回来之前（`SQLState 08S01`），或者集群连跑数月产生数千万帧 `pekko_capture_log` 与目标账本行，系统怎么在不漏判任何未决提交的前提下做到 $O(1)$ 零碎片回收，又怎么在不停写的情况下给两万张表做同切点逐行对账？下一篇进入崩溃恢复、在线对账与 Purge 内核——见[第三篇：跨存储域崩溃恢复与日志 Purge](03-real-mysql-journal-failure.md)。
