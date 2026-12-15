# Pekko CDC 内核剖析（三）：跨存储域崩溃恢复与日志 Purge——`D / L / J / T` 对齐、同切点对账与 $O(1)$ 分区回收

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

在 MySQL Server 内部，InnoDB Redo Log 与 Binlog 分属两套日志模块，内核靠内部两阶段提交（Internal 2PC）与崩溃恢复时的 XID 尾块扫描对齐主从一致性。放到外部解耦式 CDC 引擎里，这个挑战被放大到了跨实例尺度：源端消费位点 **`D`**（Debezium Offset 表）、共享捕获日志 **`L`**（`pekko_capture_log`）、表级恢复游标 **`J`**（Pekko Persistence `event_journal`）与目标业务数据及幂等账本 **`T`**（目标 MySQL 业务表 + `pekko_sync_cdc_group_ledger`）分布在不同物理表乃至不同 MySQL 实例上。

本文拆解三件硬核内核机制：一是进程死在任意两个状态域交接缝隙时，恢复协议如何严格按 $T \prec J \prec L \prec D$ 裁决；二是常驻运行数月后，共享日志 `L` 与目标账本 `T` 如何在绝不误删任何在途恢复证据的前提下实现 **`RANGE (seq)` $O(1)$ 分区淘汰** 与 **双条件（`TTL + scope_floor`）安全裁剪**；三是如何在源表在线写入场景下建立同切点 MVCC 读视图，完成 **19,996 对源/目标表零差异的 128 位 XOR-Hash 对账**。

## 0 结论

跨存储域恢复之所以绝不能简化成“重启后按上次存的位点接着跑”，是因为 `D / L / J / T` 守护的是四个不同维度的不可逆事实：

- **`D` 只代表源端物理 Binlog 已安全落入 `L` 的前缀承诺**。启动时必须校验 `L` 中的 `ACK` 父子密码学链完好无损；通过 `pekko_capture_ack_checkpoints_v1` 折叠锚点，启动回溯复杂度从 $O(\text{历史总长})$ 锁死为最多 `256` 跳的 $O(1)$ 常数。
- **`J` 只代表单表重启回扫起点，而 `observed_floor` 才是 `L` 的物理删除下界**。推进消费者水位会触发日志物理淘汰，因此必须在同一状态库 `REPEATABLE READ` 事务内用 `SELECT ... LIMIT 2 FOR SHARE` 锁查 `event_journal` 最新未删事件以围栏隔离分片重平衡期间的僵尸旧 Worker，同时分离 `journal_floor` 与 `observed_floor` 并自动摘除已取消任务的孤儿消费者行（`isOrphanedLeftover`）。
- **`T` 是消解未决提交（`08S01 CommitUnknown`）的唯一终审法官，其账本裁剪受 `TTL + scope_floor` 双重门控**。目标库引入 `pekko_sync_cdc_ledger_floor`（写入时持 `FOR SHARE`，推进水位时持排他锁）与 `pekko_sync_cdc_ledger_positions`：只有**既超过保留时长、又低于该表已持久化 `J` 水位 `applied_seq`** 的账本收据才允许物理删除，彻底消除了单表长暂停超过 60 分钟导致未刷 `J` 收据被误删的理论盲区！
- **在线一致性由 `LiveXorHashVerifier.verifyAtCut` 建立真同切点证明**。仅在绑定源端共享锁围栏与目标追平水位的极短握手期阻塞单表写入，随即释放源表锁并在双端独立 `REPEATABLE READ` 快照上流式计算 128 位同态 XOR-Hash，实机 `19,996` 对表 100% 验证通过。

![四状态域崩溃恢复与共享日志 O(1) 滚动分区回收全景](../../assets/crash-recovery-and-partition-gc.svg)

---

## 1 全切点崩溃恢复矩阵与四个深水区故障推演

先把一条变更从源库走向目标库途中所有可能发生 `SIGKILL`、断网或主备切换的崩溃切点列成一张完整裁决表：

| 崩溃发生切点 | 宕机瞬间四域持久状态 | 重启后的精确恢复动作 | 最终一致性保证 |
|---|---|---|---|
| **C1：Capture 写 `L` 提交前或单回调 `appendBatchAndCover` 回滚** | `L` 无该批帧，`D` 停在旧位点 | 新 Capture 从旧 `D` 重读源端 Binlog 重新组装写入 `L`（若部分帧曾落盘则命中 `UNIQUE(capture_id, source_key)` 幂等返回原 `seq`） | 零丢帧、零重号 |
| **C2：Capture 单事务提交 `L + ACK` 成功，但刷 `D`（Debezium Offset）前崩溃** | `L` 已有 `GROUP + ACK`，`D` 落后 | 新 Capture 从旧 `D` 重放该段 Binlog；`MySQLCaptureStore` 通过窄列 `source_key` 探针命中幂等去重，追加新 `ACK` 锚点推进 `D` | `L` 内 `GROUP` 序号与内容逐位不变 |
| **C3：Worker 向目标库发出 `COMMIT` 后遭遇 TCP 断开（`08S01 CommitUnknown`）** | `T` **可能已提交也可能已回滚**；`J` 仍停在旧 `deltaAfter` | `MySQLCommitResponseProxySpec` 实测路径：`TableActor` 捕获 `CommitUnknown` 指数退避，从旧 `J.deltaAfter` 重读同一批组进 `MySQLCdcApplyEngine` | 若上次已提交，`claimNewGroups` 命中 `DuplicateKey` 比对 64B `evidence` 返回 `AlreadyCommitted`；若已回滚则正常补写 |
| **C4：目标库 `T` 已提交成功，但处于 `K_c=8` 合并窗口尚未刷 `J` 时 Worker 崩溃** | `T` 已含最新 1~7 批数据与收据；`J` 滞后 1~7 批 | 重启后从滞后的 `J.deltaAfter` 重新拉取这 1~7 批；目标库同事务账本逐组识别已存在收据跳过业务 DML，随即补刷 `J` | 业务表零重复修改，换取稳态 `-81%` 状态库写 IOPS |
| **C5：分片重平衡迁移瞬间，旧 Worker 延迟网络包试图覆写消费者水位** | Worker-2 已接管并写入新 `event_journal` 序号；Worker-1 持旧收据连状态库 | `BootstrapJournalProgressVerifier` 在同事务执行 `LIMIT 2 FOR SHARE` 发现存在后继序号（`r.next() == true`），当场回滚拒绝旧 Worker 水位更新 | 杜绝僵尸 Worker 篡改水位引发误 GC |

下面挑出其中最凶险的三个切点，直接对照 `b33fd88` 源码看细节。

### 1.1 切点 C3 实证：TCP 半开断连与 `08S01 CommitUnknown` 代理注入测试

分布式数据库客户端最怕的不是明确报错回滚，而是 `connection.commit()` 字节刚发进内核 Socket 缓冲区、MySQL 服务端其实已经写完 Redo/Binlog 完成提交，但返回的 `OK Packet` 在半路被防火墙 RST 或网卡闪断吞掉了——JDBC 驱动只能抛出一句 `SQLRecoverableException("Communications link failure", SQLState = "08S01")`。

在仓库集成测试 `MySQLCommitResponseProxySpec` 中，我们在 Worker 与真实 MySQL 之间架设了一个字节级 TCP 代理，专门拦截 `COMMIT` 响应包制造真实 `08S01` 切点。内核在 [`MySQLCdcApplyEngine.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) 与 [`GroupLedgerStore.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala#L167-L196) 中的三步闭环如下：

```scala
// GroupLedgerStore.scala —— Savepoint 乐观认领 + 冲突回退精确裁决
def claimNewGroups(
    connection: Connection,
    entries: Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])]
  ): Vector[(MySQLCdcGroup, String, Vector[PlannedEvent])] = {
  val savepoint = try Some(connection.setSavepoint()) catch { case NonFatal(_) => None }
  try {
    insertGroupLedgerRows(connection, entries) // 常态：单条多行 INSERT VALUES 一次成功，0 SELECT!
    entries
  } catch {
    case error: SQLException if isDuplicateKey(error) && savepoint.isDefined =>
      connection.rollback(savepoint.get)       // 08S01 重放命中主键冲突：仅回滚到 Savepoint，保持外层事务与 FOR SHARE 锁!
      val existing = fetchExistingGroupLedger(connection, entries.map(_._1.groupId))
      entries.foreach { case (group, evidence, _) =>
        existing.get(group.groupId).foreach { seen =>
          if (!GroupLedgerStore.evidenceMatches(seen, evidence))
            throw new CdcExecutionException(ExecutionFailure(ExecutionFailure.ProtocolConflict, ...), ...)
        }
      }
      val fresh = entries.filterNot { case (group, _, _) => existing.contains(group.groupId) }
      insertGroupLedgerRows(connection, fresh) // 支持部分桶/部分组重放补齐
      fresh
  }
}
```

### 1.2 切点 C5 围栏：`LIMIT 2 FOR SHARE` 僵尸 Worker 拦截与 `Resync` 世代过户铁律

当 K8s 节点扩缩容触发分片漂移时，旧节点上的 Worker-1 可能正卡在 GC 或慢网络里准备更新 `pekko_capture_consumers_v1` 水位，而新节点上的 Worker-2 已经接管同一 `persistenceId` 并写入了新进度事件。[`BootstrapJournalProgressVerifier.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala) 在更新消费者水位的**同一个状态库事务**内执行硬核反查：

```scala
// BootstrapJournalProgressVerifier.scala —— 同事务锁查最新未删事件且断言无后继写者
val q = c.prepareStatement(
  "SELECT sequence_number,deleted,event_payload,event_ser_id,event_ser_manifest " +
  "FROM event_journal WHERE persistence_id=? AND sequence_number>=? " +
  "ORDER BY sequence_number LIMIT 2 FOR SHARE"
)
q.setString(1, receipt.persistenceId)
q.setLong(2, receipt.sequenceNr)
val r = q.executeQuery()
require(r.next() && r.getLong(1) == receipt.sequenceNr && !r.getBoolean(2),
  "latest bootstrap Journal event missing or deleted")
...
require(event.state == receipt.state && !r.next(), "bootstrap Journal progress changed")
```

只要 Worker-2 已经接管写出了 `sequenceNr + 1`，`LIMIT 2` 就会查出第 2 行，末尾 `!r.next()` 立即断言失败回滚整个事务！配合 `BootstrapJournal` 配置的 `RetentionCriteria.snapshotEvery(100, keepNSnapshots = 2).withDeleteEventsOnSnapshot`，既保证 `event_journal` 始终留有最新 `100 ~ 200` 条未删事件供 `LIMIT 2 FOR SHARE` 校验，又将长稳运行数月后的 Actor 冷唤醒回放步数硬封顶在 `<= 100` 步以内。

> **Pekko-Native CDC v2 演进（Track A `DurableStateBootstrapJournal`）**：开启 `pekko.cdc.journal.backend = "durable-state"` 后，[`BootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala) 直接委托 [`DurableStateBootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala) 的 `asBootstrapJournal` 驱动 Pekko 1.1 `DurableStateBehavior`：万张表在 `durable_state` 中恒定只占 `10,000` 行单版本覆盖记录，冷唤醒恢复变为 $O(1)$ 单行主键查询，原生 `revision` 单行 CAS 配合 [`MonotonicRevisionFence.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/MonotonicRevisionFence.scala) 同样彻底拦截僵尸旧 Worker，并内置 `legacyLoader` 支持从历史 `event_journal` 惰性无损双读迁移。

同样地，在对原域 **1,336 张历史异常表**执行批量新世代重建与 `Resync` 恢复实战中，我们固化了四条世代交替铁律：
1. `reconcileSubscriptions` 严格按 **`CANCELED` 退订闭合先于 `RUNNING` 新订阅准入** 顺序执行，根除同源表新旧订阅区间重叠冲突；
2. [`CdcTaskStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStore.scala) 所有异步失败状态回写均携带 `AND desired_state <> 'CANCELED'` 单调护栏，严防已取消旧任务的在途异常回调把 `CANCELED` 僵尸复活成 `PAUSED`；
3. [`BootstrapTarget.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala) 在 `target_key FOR UPDATE` 事务内校验 `replaces_task_id` 合法世代接管凭证，原子清空旧目标表与历史收据并将所有权无缝过户给新世代任务；
4. 针对控制面 `ReconcileGate` 巡检曾遇到的单次慢查询占锁饥饿问题（见 [`2026-12-10-defect-reconcile-ordering-starvation.md`](../research/2026-12-10-defect-reconcile-ordering-starvation.md)），通过消除每行重复读与冗余建连将单 tick 耗时从 `6,976 ms` 压至 **`439 ms`（提速 `15.9×`）**，同时严守单飞门控不并发打爆控制连接池。

---

## 2 源端 `D` 锚点链折叠与共享日志 `L` 的 $O(1)$ 滚动分区回收

### 2.1 从 7,110 节点回溯爆预算到 `pekko_capture_ack_checkpoints_v1` 常数级折叠

为什么 Capture 启动时读出 Debezium Offset `D` 后，还要去 `pekko_capture_log` 跑一轮 `verifiedOffsetSequence(offset)`？因为 Debezium 异步刷 Offset 表与写 `L` 不在同一事务内，必须核验 `D` 指向的 `ACK` 帧真实存在且父子哈希链完整无损。

早期版本顺着 `ACK.parent` 一路回溯到创世第 1 条 `ACK`，结果在 K8s 常驻集群攒下 `7,110` 条 `ACK` 后直接撞上 `count < 4096` 安全预算报错停机。引入单行折叠锚点表 `pekko_capture_ack_checkpoints_v1(capture_id, checkpoint_seq, checkpoint_digest)` 后（[`CaptureAckChainStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala)），后台每推进一次锚点就把已验明正身的 `(ckptSeq, ckptDigest)` 封存入库；下次启动校验从 `head` 往回走时，**一碰上 `seq == ckptSeq && digest == ckptDigest` 立即短路返回**，启动校验耗时从早期的 `60.5 s` 永久压降至 **`1.75 ~ 2.41 s`** 的 $O(1)$ 常数级：

```scala
// CaptureAckChainStore.scala —— 命中已签名折叠锚点立即短路，回溯深度恒 <= retainRecentAcks (256)
private def verifyChain(c: Connection, head: Long): Unit = {
  val ckptOpt = rows(
    c,
    "SELECT checkpoint_seq, checkpoint_digest FROM pekko_capture_ack_checkpoints_v1 WHERE capture_id=?",
    captureId
  ).headOption.map(r => r("checkpoint_seq").toLong -> r("checkpoint_digest"))

  var next = Option(head)
  while (next.nonEmpty) {
    val seq     = next.get
    val current = frame(c, seq)
    require(current("kind") == "ACK", "invalid capture proof chain")
    if (ckptOpt.exists { case (ckptSeq, ckptDigest) => seq == ckptSeq && current("digest") == ckptDigest }) {
      return
    }
    ...
    next = if (p("parent") == JsNull) None else Some(checkParent(p("parent")))
  }
}
```

### 2.2 `RANGE (seq)` 滚动分区 $O(1)$ `DROP PARTITION` 与零堆控制帧救援

如果对每天写入数千万帧的 `pekko_capture_log` 只用 `DELETE FROM pekko_capture_log WHERE seq < ?` 逐批删行，每写一千万行就要再付出一次一千万行的聚簇索引+二级索引删除标记与 Undo/Redo 写放大，还会留下满地半空 B+Tree 页碎片（`DATA_FREE`）。

既然 `seq` 是严格单调递增整数，最彻底的物理淘汰当然是像 Kafka 分段日志那样按 `RANGE (seq)` 切分区，整段过期直接 `ALTER TABLE DROP PARTITION`！但要把这件事在真实 MySQL 8.0 上跑通，必须啃下三块硬骨头：

1. **MySQL 8.0 分区唯一键铁律（`ERROR 1503`）**：InnoDB 规定分区表上的每一个 `UNIQUE KEY` 都必须包含分区表达式列 `seq`，因此旧版二级唯一键 `UNIQUE KEY occurrence(capture_id, source_key)` 会直接阻断原地分区化升级。[`CaptureLogPartitionManager.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala) 在 `ensureMySqlPartitioned` 启动迁移时自动将其转换为普通二级索引，改由 `pekko_capture_readers FOR UPDATE` 单写者围栏事务内的窄列探针同时联查活跃表与 `pinned` 归档表保证 `source_key` 幂等唯一。
2. **短命数据帧与长命控制帧混居难题**：旧分区里不仅躺着已被消费完的短命 `GROUP` 数据帧，还躺着滞后表或在线演进随时可能回查的长命 `PROFILE`、`SCHEMA`（历史多版本列结构）与活跃 `BARRIER` 控制帧！直接 `DROP PARTITION` 会把历史 Schema 元数据一并抹掉。
   `CaptureLogPartitionManager` 用**“空尾预分裂 + 服务端零拷贝控制帧救援 + 双表透明回退读取 + $O(1)$ 摘除密封分区”**四步协议漂亮破局：

```scala
// CaptureLogPartitionManager.scala —— 空尾分区零拷贝预分裂 + 控制帧双表透明回退查询
def buildPreSplitSql(upperExclusive: Long, tableName: String = "pekko_capture_log"): String = {
  val pName = s"p_$upperExclusive"
  s"""ALTER TABLE `$tableName` REORGANIZE PARTITION p_max INTO (
     |  PARTITION $pName VALUES LESS THAN ($upperExclusive),
     |  PARTITION p_max VALUES LESS THAN MAXVALUE
     |)""".stripMargin // p_max 恒为空哨兵分区，移动行数 = 0，毫秒级元数据分裂!
}

private[cdc] def lookupFrameRow(
    jdbc: FencedJdbc, conn: Connection, captureId: String, sequence: Long
  ): Option[Map[String, String]] =
  jdbc.query(conn, "SELECT * FROM pekko_capture_log WHERE capture_id = ? AND seq = ?", captureId, sequence)
    .headOption
    .orElse(
      jdbc.query(conn, "SELECT * FROM pekko_capture_log_pinned WHERE capture_id = ? AND seq = ?", captureId, sequence)
        .headOption
    )
```

   - 当某旧分区上界严格低于全局安全水位 `globalSafeCeiling` 时，回收器直接利用二级索引 `idx_capture_kind_seq` 在 MySQL 服务端执行 `INSERT IGNORE INTO pekko_capture_log_pinned SELECT ... WHERE kind IN ('PROFILE','SCHEMA','SCHEMA_DROP','BARRIER','B_INTENT','CANCEL')`（Capture JVM 堆内存 **0 字节 `LONGTEXT` 拉取**，彻底避免宽表 GC OOM），随后一键 `ALTER TABLE pekko_capture_log DROP PARTITION p_xxx` 秒级释放底层 `.ibd` 磁盘文件！（[`CaptureLogPhysicalReclaimer.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/gc/CaptureLogPhysicalReclaimer.scala) 对分区表亦自动改用单分区 `OPTIMIZE PARTITION` 规避 MySQL `ERROR 1846`。）
3. **旧消费者残留行锁死 GC 与重订阅失败的闭环根治**：
   在 12 月 9 日的早期混沌测试中，曾暴露过一个棘手问题：当某张表被取消退订后，`pekko_capture_consumers_v1` 里残留的旧消费者行指向已被分区 GC 摘除的早期 `seq`，导致同表重新订阅时报错 `capture proof references a missing frame` 卡死在 `UNKNOWN`。
   在后续架构收敛中，[`CaptureConsumerStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala) 明确分离了 `journal_floor`（恢复证据核验水位）与 `observed_floor`（日志保留物理下界），推进水位时对 `pekko_capture_gc_state_v1` 仅持 `FOR SHARE` 相容共享锁（消除千表 Worker ACK 与 Capture 追加写之间的排他锁争抢），并引入 **`isOrphanedLeftover` 孤儿消费者自动识别与清理**——已进入 `CANCELED / CAPTURE_STOPPED` 终态或已被新世代取代的旧消费者行自动从保留下界计算中剥离并清理，既不阻碍分区 `DROP PARTITION`，也彻底打通了任意表的反复退订与重订阅（正是靠这一闭环，原域 `1,336` 张暂停表才得以 100% 重建恢复并完成对账）。

---

## 3 目标账本 `T` 的双条件（`TTL + scope_floor`）安全裁剪与 65 分钟长稳浸泡

再看目标库 `pekko_sync_cdc_group_ledger` 的回收。第二篇提到：账本表的主键 `group_id` 是随机分布的 64 位 SHA-256 十六进制串；一旦任由账本无限增长超出目标 MySQL 的 `innodb_buffer_pool_size`（例如早期曾被一个测试库上的不可变 `BEFORE DELETE` 触发器静默拦住删除而暴涨到 73 万行 / 1.35 GB），每次插入新收据都会退化成一次磁盘随机 B+Tree 页读取（同实例实测 277 行顺序键仅 `10 ~ 12 ms`，随机 SHA-256 键暴涨至 `192 ~ 205 ms`，慢 **`17 ~ 19×`**）！

但反过来，**只按单一时间窗 `WHERE committed_at < NOW() - INTERVAL 60 MINUTE` 删账本行够不够安全？**
我们在架构自审中推演出了它的唯一理论漏洞：
> 假设表 `orders_06` 在 `12:00:00` 刚向目标库提交了第 105 批（含主键迁移 `pk.d + pk.c`），但恰好在 `K_c = 8` 合并刷 `J` 之前的 `200 ms` 窗口内遭遇故障停在了 `PAUSED`（此时状态库 `J` 仍指在第 100 批）；如果运维直到 **90 分钟后**（`13:30:00`）才排障完毕点击 `/resume`，而这期间同目标库上其他活跃表触发了纯 60 分钟 TTL 裁剪，把 `orders_06` 第 101~105 批的账本收据给删掉了——那么 `13:30:00` 恢复重放第 101~105 批时就会失去账本保护！

为了把这个跨实例恢复盲区彻底焊死，[`GroupLedgerStore.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala#L82-L124) 在目标库内引入了两张轻量级水位协同表——`pekko_sync_cdc_ledger_floor(scope_id, applied_seq)` 与 `pekko_sync_cdc_ledger_positions(group_id, scope_id, upper_seq)`：

1. **写入侧共享围栏（`checkFloor` + `recordPositions`）**：每个增量批次在目标事务内认领收据前，先执行 `SELECT applied_seq FROM pekko_sync_cdc_ledger_floor WHERE scope_id = ? FOR SHARE` 断言当前批次区间未落入已退役历史（`first > applied_seq`），并在同事务内将新收据的保守上界序号 `(group_id, scope_id, upper_seq)` 批量记入 `positions` 表；
2. **确认侧水位投射**：只有当状态库 `BootstrapJournal`（`J`）真正完成持久化刷盘后，Worker 才将已确认安全落入 `J` 的序号单调推进至目标库 `pekko_sync_cdc_ledger_floor.applied_seq`；
3. **裁剪侧双条件交集淘汰（`trimExpiredGroupLedger`）**：后台有界排空循环（每批 `LIMIT 5000`，单轮最多 `8` 批，拒绝静默吞异常并导出 `cdc_ledger_rows / cdc_ledger_trim_failed_total` 指标）执行的删除语句严格同时检查时间窗与 `J` 水位：

```sql
DELETE FROM pekko_sync_cdc_group_ledger
WHERE committed_at < (UTC_TIMESTAMP(6) - INTERVAL ? MINUTE)
  AND group_id IN (
    SELECT p.group_id
    FROM pekko_sync_cdc_ledger_positions p
    JOIN pekko_sync_cdc_ledger_floor f ON f.scope_id = p.scope_id
    WHERE p.upper_seq <= f.applied_seq
  )
LIMIT 5000;
```

看懂这条 SQL 的威力了吗？**如果 `orders_06` 停在 `PAUSED` 哪怕三天三夜没推进 `J`，它的 `f.applied_seq` 就一直停在第 100 批，第 101~105 批未刷 `J` 的收据因为 `p.upper_seq > f.applied_seq` 会被永久豁免保留；而正常流转的表每 500ms 推进一次 `applied_seq`，到期收据被丝滑批量清空！**

我们在真实 MySQL 8.0.36 上完成了两项严苛验收：
- **线上 `target-mysql` 平滑迁移**：对生产集群既有 `13,732` 条存量收据执行在线无损建表纳管，零停机切换；
- **65 分钟（770 轮）高并发长稳浸泡（Soak Test）**：在高频持续增量写入、随机暂停重放与后台高频裁剪同时并发运行的 65 分钟（770 轮循环）内，**`0` 次锁超时或协议异常，双端行集与账本水位 100% 精确收敛**。

---

## 4 在线同切点 128 位同态对账：`LiveXorHashVerifier.verifyAtCut` 与 19,996 表实证

文章最后回答一个所有 CDC 平台负责人都会被灵魂拷问的问题：**“系统显示 `STREAMING` 且 `lag = 0`，你怎么向业务方数学证明源端和目标端的两万张表此刻真的一行不差、一列不错？”**

难点在于**同切点（Same Cut）**：如果你只是先后在源库和目标库各开一个 `REPEATABLE READ` 事务扫全表算哈希，在源表每秒有写入时，两份读视图根本不对应同一个复制逻辑时刻，算出来不一样也无法判断是“真丢了数据”还是“在途未同步”（此时接口必须诚实返回 `status = evidence_incomplete, reason = SAME_CUT_NOT_ESTABLISHED`，绝不假报一致）。

在 [`LiveXorHashVerifier.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/LiveXorHashVerifier.scala#L177-L258) 与 [`CdcXorHash128.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/CdcXorHash128.scala) 中，`verifyAtCut` 用一套精巧的“**短锁握手绑定双端 MVCC 读视图 + 锁外 $O(1)$ 堆内存流式异或扫描**”协议实现了真同切点对账：

```scala
// LiveXorHashVerifier.scala (verifyAtCut 握手核心流程)
// 1. 守护看门狗硬限 5s (innodb_lock_wait_timeout=2s)，绝不允许对账锁长期挂死业务表
Using.resource(openSource()) { lock =>
  execute(lock, "SET SESSION lock_wait_timeout=2, innodb_lock_wait_timeout=2")
  lock.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
  lock.setAutoCommit(false)
  // 2. 在 lock 连接上走主键索引加共享 Next-Key 锁 (含末尾 supremum gap)，短暂冻结该单表新写入
  statement.executeQuery(s"SELECT 1 FROM $srcTable FORCE INDEX (PRIMARY) FOR SHARE")

  // 3. 立即在独立 src 连接上开启 REPEATABLE READ 只读快照并触发首读建立源端 ReadView!
  configureSnapshot(src)
  execute(src, s"SELECT 1 FROM $srcTable LIMIT 1")

  // 4. 向源端控制表打入对账围栏 requestFence()，等待该围栏流经 L -> T 在目标端确认追平 (appliedCut)
  requestFence()
  while (alive.get() && position.isEmpty) { Thread.sleep(25); position = appliedCut() }

  // 5. 目标端追平到围栏位点的瞬间，在 tgt 连接上开启 REPEATABLE READ 只读快照建立目标端 ReadView!
  configureSnapshot(tgt)
  execute(tgt, s"SELECT 1 FROM $tgtTable LIMIT 1")
} // 6. 退出 Using 块：物理关闭 lock 连接释放源表共享锁！后续全表大数据量扫描在无锁 MVCC 快照上异步完成!
```

看清楚第 6 步的精妙之处：**源表共享锁只维持“打入一条轻量围栏并等该单表追平在途尾巴”的几十毫秒握手窗口；真正耗时的大表全量行扫描（使用 MySQL 流式游标 `setFetchSize(Integer.MIN_VALUE)`，JVM 堆占用恒为 $O(1)$）是在 `lock` 连接已经物理关闭、源表完全恢复正常读写之后，在刚才绑定的 `src` 与 `tgt` 两个精确同切点 MVCC 快照上并行的！** 若发现摘要不等且表行数 `<= 4,096`，`diagnose` 还能在同一对打开的快照内直接定位出 `missing / extra / changed` 行数及差异列名列表（不泄露业务敏感明文）。

在 2026 年 12 月 13 日至 15 日的终验与 `build-57` 线上回归中，这套对账器（已兼容 `pekko-wal` 模式下的 WAL 感知 `verificationCut` 切点计算与 `reclaimPrimaryWalSegments()` 段级内存/磁盘回收）跑完了两个域的全部生产级表矩阵：
- **独立万表冷启动域**：**`10,000 / 10,000` 张表**（含全部非空业务表）同切点校验 `status = "verified"`, `consistent = true`，不一致表数 **`0`**；
- **原生产恢复域（`bigdata-lab`）**：全部 **`9,996 / 9,996` 张独立源表**（对应 `9,997` 个 `STREAMING` 任务）同切点校验 `consistent = true`，不一致表数 **`0`**；`build-57` 流水线滚动发布后对 10 张实时写入/更新/清理表抽检 `5/5` + `3/3` 次 `/verify` 全部 `consistent = true`（`116 ~ 283 ms`）。

---

## 小结

把崩溃恢复、在线对账与四层 Purge 摆在一起看，整套协议其实只坚持了一条底层工程哲学：**拒绝靠“大概齐的时间等待”或脆弱的跨库分布式锁赌运气，让每一次恢复裁决都有密码学哈希链或同事务行锁收据撑腰，同时给每一份持久化收据配齐可被数学证明安全的淘汰水位（`observed_floor` 与 `TTL + scope_floor`）**。

前三篇讲透了进入实时流之后的稳态运行、恢复与回收。下一篇我们回到一切开始之前的那几秒钟：当一张存量已有几十万行、前台每秒还在高并发增删改甚至中途执行 `ALTER TABLE ADD COLUMN` 的老表在线接入时，怎么做到不加表锁、不拖长事务、跨多个 Worker 节点并行扫完并分毫不差切入实时流？见[第四篇：无锁全量转流与多版本 Schema](04-batch-to-stream-low-high.md)。
