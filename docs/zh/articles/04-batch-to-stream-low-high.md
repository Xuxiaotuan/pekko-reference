# Pekko CDC 内核剖析（四）：无锁全量转流与多版本 Schema——从一致性快照切分到在线加列

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

前三篇讲的是表进入稳定流之后的运行机制。而在那之前，每一张新订阅的表都要先跨过一道门槛：源表存量有几百万行，前台每秒还在不停地做增删改，甚至同步中途还执行了一条 `ALTER TABLE ADD COLUMN`——怎么在不加任何表锁（No `FTWRL`）、也不在源库拖出超长只读事务的前提下，把存量数据搬完并严丝合缝接上实时流？

## 0 结论

无锁全量转流的难点不在“扫得快”，而在**跨连接读视图不一致**与**流式表结构漂移**。当前实现由四条核心规则闭环：

1. **捕获起点 `B` 必须在任何快照连接开启前闭合**。单靠持久化分页游标跨连接续扫，在 `REPEATABLE READ` 下存在必现的漏行反例。
2. **切片查询采用短生命周期 `CONSISTENT SNAPSHOT` + SQL 行构造器（Row Constructor）元组边界**。每个切片在 `30s~120s` 内读完即主动 `rollback()` 释放 ReadView，不阻碍 InnoDB Purge 线程推进 History List；联合主键通过 ``(`k1`,`k2`) > (?,?)`` 走聚簇索引范围扫描。
3. **提供“逐窗 `LOW/HIGH` 页封存”与“跨节点并行直扫 + `(B, F]` 全镜像覆盖”两条转流路径**。后者利用 `binlog_row_image = FULL` 下每次更新/删除都是状态重置映射的性质，允许多个 Worker 节点在不同时刻各自开快照直写目标表，最后靠顺序回放 `(B, F]` 消解全部中间态差异。
4. **流内实现类“DD MVCC”的多版本 Schema 切批**。每条 `GROUP` 帧自带写入时的 `schemaId`，读取端在 `schemaId` 变化处强制切开批次，`OnlineDdlTableGraphEvolver` 卡在旧批次落完、新批次落库前的缝隙里幂等执行安全加列或类型拓宽。

![无锁并行快照转流 (B -> Chunks -> F) 与流内多版本 Schema 切批演进](../../assets/lockless-cutover-and-ddl.svg)

---

## 1 两个双会话反例：为什么朴素快照与跨连接游标会静默丢行？

在动手看 `BootstrapRunner` 之前，先用两段最小双会话 SQL 时序把常见的错误捷径证伪掉。

### 1.1 反例一：扫完全表再记位点开 Binlog

```text
Session 1 (CDC 扫描线程)                        Session 2 (在线业务写入)
─────────────────────────────────────────────  ───────────────────────────────────────
t0: START TRANSACTION WITH CONSISTENT SNAPSHOT;
    SELECT * FROM orders; -- 开始扫 1000 万行
                                               t1: UPDATE orders SET amount=99 WHERE id=5;
                                                   COMMIT; (生成 binlog pos = 1200)
t2: 全表扫描结束 (id=5 读到的仍是 t0 时的旧值!)
t3: SHOW MASTER STATUS; -- 拿到 pos = 1800, 从 1800 开始读 Binlog
```

`id = 5` 在 `t1` 的修改既不在 `t0` 的一致性读视图里，又落在了 `t3` 增量起点 `1800` 之前，目标表永远停留在了旧值。早期 `mysqldump --single-transaction --master-data=2` 之所以不丢这行，是因为它在开启快照前会短暂加一把全局读锁 `FLUSH TABLES WITH READ LOCK` 把所有写事务卡住拿到精确位点——而在共享几千张在线业务表的生产实例上，哪怕一次慢查询拖住 `FTWRL` 几秒钟，整台 MySQL 的前台写入就会全部雪崩。

### 1.2 反例二：把分页游标持久化，崩溃重启后换新连接 `WHERE id > cursor` 续扫

这是更隐蔽的一个坑。假设我们不用全局锁，只按主键分页扫表，每扫完一页把最大主键 `cursor` 存盘，宕机重启后开新连接从 `WHERE id > cursor` 接着往下扫。看下面这段真实 MySQL `REPEATABLE READ` 时序（以字符串主键或业务非自增主键为例）：

```sql
-- 初始状态: 表 t 里有 ('ord-100'), ('ord-300') 两行

-- [t0] CDC 旧进程连接 C1 开启一致性快照
C1> START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;

-- [t1] 业务连接 B1 插入一条字典序更靠前的新记录并提交
B1> INSERT INTO t VALUES ('ord-050');
B1> COMMIT;

-- [t2] C1 扫第一页 (LIMIT 1): 因 RR 快照在 t0 建立，看不到 t1 提交的 'ord-050'，第一行直接读到 'ord-100'!
C1> SELECT id FROM t ORDER BY id LIMIT 1;
-- 返回: 'ord-100'。旧进程持久化 cursor = 'ord-100'，随后进程崩溃断开 C1。

-- [t3] CDC 新进程重启，打开新连接 C2 建立新的 RR 快照，从持久化游标续扫:
C2> START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;
C2> SELECT id FROM t WHERE id > 'ord-100' ORDER BY id LIMIT 1;
-- 返回: 'ord-300' !
```

看结果：**`'ord-050'` 被彻底漏掉了**——对连接 `C1` 来说它提交得太晚（不可见），对连接 `C2` 来说它的键值又太小（被 `id > 'ord-100'` 过滤掉了）。

这也正是 [`BootstrapSnapshot.scala:10`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala) 文件头第一句注释写明 `One read view per window. Page offsets are never resumed in a replacement transaction` 的原因：**跨连接的两个 RR 读视图之间没有任何可拼接性；要想不漏掉 `'ord-050'`，唯一的办法是在 `t0` 之前就先在 Binlog 流里钉死订阅起点围栏 `B`，确保 `B1` 在 `t1` 的插入一定被捕获进持久日志 `L`，等快照扫完后再从 `B` 回放补齐。**

---

## 2 切片规划与两条无锁转流路径源码剖析

### 2.1 前置校验与联合主键行构造器切片（`BootstrapSnapshot`）

进入扫描前，`BootstrapSnapshot.validate`（[`BootstrapSnapshot.scala:41-79`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala)）先连源库做一轮硬性体检：

```scala
val f = one(query(c, "SELECT @@binlog_format AS f,@@binlog_row_image AS r,@@binlog_order_commits AS o"), ...)
require(f("f") == "ROW" && f("r") == "FULL" && f("o") == "1", "unsupported bootstrap binlog profile")
```

这里除了 `ROW` 和 `FULL`，还专门校验了 `@@binlog_order_commits == 1`（保证组提交写入 Binlog 的顺序与 InnoDB 事务提交顺序一致）。

接着是主键切片边界的构造。真实业务表经常使用多列联合主键（例如 `(tenant_id, order_no)`）或 `BIGINT UNSIGNED`（值域上限 $2^{64}-1$，超出 Java `Long.MAX_VALUE`）。如果把双列主键边界写成 `WHERE tenant_id > ? AND order_no > ?`，会直接漏掉同一 `tenant_id` 下 `order_no` 更大的所有行。

`BootstrapSnapshot`（`BootstrapSnapshot.scala:21-39, 91-96`）配合 `BootstrapRowCodec`（内部以 `BigInteger` 处理无符号 64 位整数）直接使用 SQL 标准行构造器（Row Constructor）：

```scala
// BootstrapSnapshot.scala:21-39
private val keyColsSql  = codec.primaryKeyColumns.map(k => s"`$k`").mkString(",")
private val keyTupleSql = if (codec.isCompositeKey) s"($keyColsSql)" else keyColsSql

private def bounds(lower: Option[String], upper: String): (String, Seq[Any]) = {
  val upperArgs = codec.decodeCursorJdbcArgs(upper)
  lower match {
    case None    => (s"$keyTupleSql<=$placeholderTuple", upperArgs)
    case Some(l) => (s"$keyTupleSql>$placeholderTuple AND $keyTupleSql<=$placeholderTuple",
                     codec.decodeCursorJdbcArgs(l) ++ upperArgs)
  }
}
```

对于联合主键 `(tenant_id, order_no)`，生成的切片与分页查询形如：

```sql
SELECT `tenant_id`,`order_no`,... FROM `orders`
WHERE (`tenant_id`,`order_no`) > (?,?) AND (`tenant_id`,`order_no`) <= (?,?)
ORDER BY `tenant_id`,`order_no` LIMIT ?
```

自 MySQL 5.7.3 优化器引入 Row Constructor Range Optimization 起，上述行构造器比较在语义上等价于展开后的字典序谓词 `(tenant_id > ?) OR (tenant_id = ? AND order_no > ?)`，且优化器可直接下推至聚簇索引 B+Tree 做精准的 `range` 扫描。同时，在规划千万行大表切片边界时，`nextUpper` 采用 **`LIMIT 1 OFFSET (chunkRows - 1)` 覆盖索引单行跳读**（配合密集均匀整数主键的 **$O(1)$ 纯内存算术划分快路**与大小写不敏感 `VARCHAR` 等值前缀跨步守卫，将规划期内存分配降低 **`10,000x`**），且每页活性检查会自动扣除 `P1` 动态 QoS `parkNanos` 的主动限流等待耗时。

更重要的是每个切片连接都在 `finally` 块里立即执行 `c.rollback()` 关闭只读事务（`BootstrapSnapshot.scala:154, 208`）：哪怕整张表要扫半小时，源库 InnoDB 在任意时刻看到的都只是持续几百毫秒到几秒的短平快 ReadView，History List 长度不会失控膨胀。

### 2.2 路径一：逐窗 `LOW / HIGH` 内存折叠与页级封存（`fast-snapshot = false`）

`BootstrapRunner.scanStep` 提供了两条完成全量的路径。默认保守路径走逐窗 `LOW / HIGH` 审计模式：

```text
对每个窗口 W_i = (L_i, U_i]:
  1) 向源端控制表写入窗口低位围栏 LOW_i，等待 L 确认闭合
  2) 开启短事务 CONSISTENT SNAPSHOT 读出 W_i 内所有页写入状态库 RAW 页，立即关闭源端事务
  3) 向源端控制表写入窗口高位围栏 HIGH_i，等待 L 确认闭合
  4) 读取 L(LOW_i, HIGH_i] 内属于本表的增量组，与 RAW 页在内存中按主键做 Fold 折叠
  5) 计算每页 SHA-256 摘要写入 FINAL 页与 manifest，再逐页幂等写入目标表推进 appliedPage
```

这条路径的特点是**每走完一个窗口都留下一份带哈希封存的快照证据**，哪怕在往目标表写第 3 页时进程挂了，重启后也不用回源库重扫，校验完 `manifest` 接着写第 4 页即可；缺点也很直观——每行数据要在状态库多中转两次，且每个窗口都要等源库打两次围栏。

### 2.3 路径二：跨节点并行直扫直写 + `(B, F]` 全镜像收敛（`fast-snapshot = true`）

面对几十万到上千万行的大表，我们更关心怎么把集群里所有 Worker Pod 的网卡和连接池全用起来。

打开 `fast-snapshot = true` 后，`BootstrapSnapshotStrategy.executeFastParallel`（[`BootstrapSnapshotStrategy.scala:20-118`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala)）彻底省掉了每个窗口前后的 `LOW / HIGH` 围栏和中间 Spool 表，交给 `SnapshotChunkWorker.executeAcrossCluster`（[`SnapshotChunkWorker.scala:82-161`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotChunkWorker.scala)）执行跨节点扇出：

```scala
// SnapshotChunkWorker.scala:108-155（核心调度逻辑）
val effectiveParallelism = math.max(1, math.min(clusterParallelism, 32))
...
def executeRangeWithFailover(range: ChunkRange, attempt: Int, pool: Vector[ActorRef[Command]]) = {
  val worker = activePool(Math.floorMod(rr.getAndIncrement(), activePool.size))
  worker.ask[Reply](ExecuteChunk(taskId, windowId, range.index, range.lower, range.upper, pageRows, _))
    .flatMap {
      case ChunkSucceeded(_, wId, digest, rows, addr, elapsedMs) =>
        Future.successful(ChunkSealResult(range, wId, digest, rows, elapsedMs) -> addr)
      case ChunkFailed(_, wId, err) if attempt < 3 && !canceled() =>
        // 单个切片失败：1 秒后重新向 Receptionist 拉取存活节点列表，改派其他健康 Pod 重试!
        after(1.second, ...)(executeRangeWithFailover(range, attempt + 1, discoverLiveWorkers()))
      ...
    }
}

Source(ranges)
  .mapAsync(effectiveParallelism)(range => executeRangeWithFailover(range, 0, workers))
  .runWith(Sink.seq)
```

这里有两处非常务实的工程细节：
1. **`clusterParallelism` 是集群总并发上限，而不是“每台 Worker 乘一份”**。我们在 K8s 压测时曾踩过一个真实线上故障：当目标 MySQL Pod 只有 `1Gi` 内存限制时，如果按 Worker 副本数倍增并发写入连接，16 路大批量 `rewriteBatchedStatements` 同时往里灌会直接把目标 MySQL 打到 OOMKilled。改成集群全局共享 `effectiveParallelism`（默认 8）轮询分发后，无论 Worker HPA 扩容到几个副本，打在源库和目标库上的并发流始终稳定可控；在双 Worker Pod 实测下，2026-12-09 同口径 128,000 行全量扫描落库耗时 **`10.81s`（`11,839 rows/s`）**，首行 `9.88s`、首行到完成只用 `0.93s` 即切入 `STREAMING`；早期多 Worker 观测的 `3.60s` / `4.16s` 在本 footprint 上不可复现。
2. **为什么不同节点在不同时刻 $t_1, t_2 \dots t_m$ 各自开快照直写目标表，中间连 `LOW/HIGH` 都没打，最后回放一遍 `(B, F]` 就能保证一模一样？**

把任意一个主键 $k$ 在 `[B, F]` 期间的生命周期摊开看就全明白了：

```text
Binlog 时间轴:  B (seq=100) ───────────► t_i (切片 W_i 快照读时刻) ───────────► F (seq=850)
键 k 的变化:       初值 v0   ──[e1: 改为 v1]──► 切片读到 v1 写入目标表 ──[e2: 改为 v2]──► 终态 v2
```

等所有切片全部写完后，`BootstrapRunner` 在源端打下终点围栏 `F(seq=850)`，随后进入 `REPLAYING` 阶段，从 `B(seq=100)` 到 `F(seq=850)` **按严格 Binlog 顺序回放每一条事件**：
- 如果键 $k$ 在 `(B, F]` 里根本没动过：切片写进去的就是最终值，回放阶段没有任何关于 $k$ 的事件，结果正确；
- 如果键 $k$ 动过（比如经历了 `e1(v1) -> e2(v2)`，甚至最后被 `e3` 删除了）：因为源库强制开了 **`binlog_row_image = FULL`**，回放时的每一次 `Upsert` 带的都是**完整的全列新镜像**（而不是相对增量 `amount = amount + 1`）。回放 `e1` 时把目标表覆盖成 `v1`（幂等无变化），接着回放 `e2` 时覆盖成 `v2`（若最后是 `e3` 删除则删掉该行）。
- 哪怕键 $k$ 是在快照冻结上界 $U$ 之后才新插入的（所有切片都没扫到它，目标表里初态为空），它的 `Create` 事件也一定完整躺在 `(B, F]` 里，回放完照样精确落库。

换句话说，**在 `FULL` 行镜像下，每一条行级事件都是一个不依赖目标旧值的“全状态覆盖算子”**，按因果全序把 `(B, F]` 刷过一遍之后，切片阶段因读视图时间差留下的所有新旧参差都会被彻底抹平，精确收敛到 `F` 这一刻的一致快照（因此在任务状态正式从 `REPLAYING` 跳到 `STREAMING` 之前，业务侧不应提前读取尚处于过渡态的目标表）。

### 2.4 当全量快照撞上并发 `ALTER TABLE`：`MySQL Error 1412 (ER_TABLE_DEF_CHANGED)` 的成因与自愈

如果源表不是在进入 `STREAMING` 之后才改表结构，而是在**正在跑全量快照切片的半路上**，DBA 突然在源库执行了一条在线 `ALTER TABLE ... ADD COLUMN` 呢？

我们在真实 K8s 压测中正面撞上了这个经典的 MySQL 8.0 内核边界，报错信息一字不差如下：

```text
java.sql.SQLException: Table definition has changed, please retry transaction (ErrorCode = 1412, SQLState = HY000)
```

为什么无锁 `INSTANT / INPLACE` DDL 也会让正在读快照的 JDBC 连接报错？这要回到 MySQL 8.0 数据字典（Data Dictionary）与 InnoDB MVCC 的交互规则：
1. 时刻 $t_0$：`SnapshotChunkWorker` 开启只读事务 `START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY`，此时事务拿到了时间点 $t_0$ 的一致性 `ReadView`；
2. 时刻 $t_1$（$t_1 > t_0$）：源库上的 `ALTER TABLE` 提交，更新了数据字典中该表的结构定义版本号（Table Definition Version / MDL 演化时间戳）；
3. 时刻 $t_2$：`SnapshotChunkWorker` 在 $t_0$ 的事务内发出 `SELECT ... FROM source_table WHERE pk > ?`。MySQL 发现**该表的数据字典定义版本（$t_1$）晚于当前事务 `ReadView` 的建立时刻（$t_0$）**，由于 InnoDB 无法用新表结构安全解释旧 `ReadView` 下的历史 Undo 版本，内核直接拒绝执行并返回错误码 **`1412`（`ER_TABLE_DEF_CHANGED`）**，明确要求客户端关闭当前事务重试！

在早期未识别该错误码时，`1412` 会被归为 `unclassified_failure` 直接把任务打进 `PAUSED`。想透上面的时间轴后，自愈方案水到渠成：
- **精确归类为瞬态可重试错误**：[`ExecutionFailure.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala) 将 MySQL 错误码 `1412`（以及连接闪断与分片 `AskTimeout`）识别为 `TransientInfrastructure`；
- **切片级原地开新事务重扫**：`SnapshotChunkWorker` 捕获异常后自动关闭旧连接，1 秒后在**最新表结构定义**下开启新的短 `CONSISTENT SNAPSHOT` 重扫当前失败的那一个切片（此前已落库的几十个切片完全不必重扫）；
- **`(B, F]` + 多版本 Schema 兜底收敛**：由于起点 `B` 早已闭合，那条 `ALTER TABLE` 事件本身及其前后的所有行变更都已带着各自的 `schemaId` 躺在共享日志 `L(B, F]` 中。等切片扫完进入 `REPLAYING` 时，`BootstrapRunner.replay` 按 `schemaId` 截断边界精准推进游标并前置调用 `schemaEvolver`（对配置了 `CdcColumnProjection` 的任务亦同步传入投影后 Schema 视图），实现快照期并发 DDL 的零人工干预自愈。

### 2.5 PostgreSQL `ctid` 物理块切分与二级唯一约束表解锁（`P5`）

1. **PostgreSQL 物理堆页区间规划（[`PostgresCtidSplitStrategy.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/postgres/PostgresCtidSplitStrategy.scala)）**：针对 PostgreSQL 源端超宽复合主键或随机 `UUIDv4` 表，直接读取 `pg_class.relpages` 以 $O(1)$ 纯算术划分为互不相交的 `ctid >= '(p_start,1)'::tid AND ctid < '(p_end,1)'::tid` 物理块区间（最末块保持右开以兜底新分配页）。
2. **多唯一键因果槽冲突检测器（[`CausalitySlotDetector.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/causality/CausalitySlotDetector.scala)）**：[`BootstrapTarget.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala) 启动时通过 JDBC `DatabaseMetaData.getIndexInfo` 自动探测目标表全部二级唯一索引（`UNIQUE KEY`）。当存在二级唯一约束时，`SubSpanBatchPipeline` 借鉴 TiCDC `pkg/causality` 将每条事件组涉及的 `PK + 所有非空 UK 前后镜像元组` 同时映射到 1,024 槽位升序冲突数组：无冲突事件跨多通道并发直通，而共享唯一键的移位重用（如 `DELETE(id=1, email='a') -> INSERT(id=2, email='a')`）自动沿因果边严格串行执行，彻底解除早期版本对二级唯一索引表的同步限制！

---

## 3 流内多版本 Schema：怎么把 `ALTER TABLE` 精准卡在批次缝隙里？

表切入 `STREAMING` 之后，跑着跑着源表执行了一条 `ALTER TABLE source_v4_ddl ADD COLUMN remark VARCHAR(255) NULL`。

在数据库内核里（比如 PolarDB 的 Nonblock DDL），解决 DDL 与 DML 并发的核心思路是**给数据字典（DD）引入多版本**：旧事务绑定旧版本 DD 读视图，新事务绑定新版本 DD 读视图。放到异步解耦的 CDC 管道里，这个矛盾更突出：当 `SharedMySQLCapture` 从 Binlog 读到 `ALTER TABLE` 语句时，状态库 `pekko_capture_log` 里可能还躺着前几秒钟写入的 2,000 行**只有 4 列**的旧数据，紧接着后面进来的才是**有 5 列**的新数据。如果捕获端一看到 DDL 就跑去改目标表或者覆盖唯一的表结构记录，滞后消费的旧数据立刻就会错位。

代码通过三步配合把 Schema 做成了跟着数据流走的多版本属性：

### 第一步：捕获侧保留历史版本，给每条 `GROUP` 帧打上当时的 `schemaId`
`SharedMySQLCapture.rememberSchemas` 解析到 Debezium 表结构变更事件时，`MySQLCaptureStore.rememberSchema` 为新结构算出规范化 SHA-256 指纹 `schemaId`，同时把历史每个版本的完整列定义保留在版本库中（可通过 `store.schemaVersion(table, schemaId)` 按指纹精确反查）；此后追加进 `pekko_capture_log` 的每一行 `GROUP` 记录，都在 `schema_id` 列写死该事件发生那一刻生效的指纹。

### 第二步：读取侧在 `schemaId` 变化的精确位置切开批次
看 [`CapturedLogReader.scala:120-126`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CapturedLogReader.scala) 从 `L` 读一批数据的写法（上一篇看过的内存快路 `CaptureTableGraphAccess.scala:67, 86` 也有完全对称的拦截）：

```scala
// CapturedLogReader.scala:122-125
val batchSchemaId = allEntries.head.schemaId
val entries       = allEntries.takeWhile(_.schemaId == batchSchemaId)
val idJson        = identityForSchema(id, sub, batchSchemaId)
```

假设一次查出来 128 条记录，前 50 条是 `schema_v1`（4 列），第 51 条开始变成 `schema_v2`（5 列）。`takeWhile` 会在第 50 条处直接截断，先把这 50 条封成一个纯 `schema_v1` 的批次发往下游；剩下的 78 条留到下一轮拉取，封成纯 `schema_v2` 的批次。**这保证了下游拿到的任何一个 `CdcCapturedBatch` 永远不会出现新旧列混装。**

### 第三步：落库前卡缝执行幂等演进（`OnlineDdlTableGraphEvolver`）
在 `TableCdcGraph` 的 `mapAsync(1)` 串行管道里，每个批次调 `sink.commit` 之前都先经过 `OnlineDdlTableGraphEvolver.ensureSchema`（[`OnlineDdlTableGraphEvolver.scala:51-82`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala)）：

```scala
// OnlineDdlTableGraphEvolver.scala:64-80
val current = activeSchema.get()
if (latest.schemaId == current.schemaId) Done
else {
  CdcSchemaEvolution.plan(targetTable, current, latest, policy, mysqlDialect) match {
    case SchemaEvolutionResult.NoChange(_) =>
      activeSchema.set(latest); Done
    case SchemaEvolutionResult.EvolutionPlanned(plan) =>
      val audit = executor.applyPlan(captureId, plan) // 查目标表实际列元数据，幂等执行 ALTER TABLE
      activeSchema.set(latest)
      onEvolved(current, latest, audit)               // 同步更新 pekko_bootstrap_targets.schema_id!
      Done
    case SchemaEvolutionResult.EvolutionRejected(reasons) =>
      throw new CdcSchemaEvolutionException(reasons)  // 破坏性变更：抛异常由 TableActor 冻结为 PAUSED
  }
}
```

把前 50 条旧批次和后 78 条新批次连起来看执行顺序：
1. 第 1 批（前 50 条，`v1`）到达：`latest == current (v1)`，`ensureSchema` 直接放行，4 列旧数据正常写入 4 列目标表；
2. 第 2 批（后 78 条，`v2`）到达：`latest (v2) != current (v1)`，`CdcSchemaEvolution.plan` 比对前后结构：
   - 若属于无损兼容演进（新增可空/带默认值列、整数同族拓宽如 `INT -> BIGINT`、`VARCHAR` 长度扩容），`executor.applyPlan` 先核查目标表列是否已存在（防止上次刚跑完 `ALTER TABLE` 还没来得及更新状态就崩溃重入报错），幂等执行 `ALTER TABLE` 并把 `pekko_bootstrap_targets.schema_id` 更新为 `v2`；紧接着 `MySQLCdcApplyEngine` 因为缓存键包含 `schemaFingerprint` 自动加载新表 5 列元数据，78 条新数据丝滑落库，全程 0 停机；
   - 若属于删列（默认禁用防误删数据）、缩窄精度或修改主键，`plan` 返回 `EvolutionRejected`，当场抛出异常把这张表精准停在第 50 条已提交、第 51 条未写入的干净边界上。

---

## 3.5 一次初始化到底花在哪：阶段分解（2026-12-10 实测）

上面讲的是机制，但"建流要多久"这个问题不能只给一个端到端数字。给每个相位打点之后，`128,000` 行、
六次独立初始化的结果是：

| 口径 | 中位 | 极差 |
| :--- | ---: | ---: |
| 端到端（提交 → `STREAMING`） | `7.66 s` | `7.24 .. 11.64 s` |
| 其中 bootstrap 自身 | `7.06 s` | — |
| 其中分片执行 | `0.97 s` | `0.09 .. 1.78 s` |
| 其中提交/激活收尾 | `0.46 s` | `0.42 .. 0.55 s` |

两条必须说清的结论：

1. **快照本身只占约 1 秒。** 想过 `128,000` 行的传输要多久，答案是被网络与批次写入决定的不到 1 秒；
   剩下的是订阅就绪、相位收尾与激活。
2. **波动来自"波次量化"，不是吞吐抖动。** `10,000` 行切一片是 13 片，集群同时跑 4 片就是 4 波，
   最后一波只装 1 片（`8,000` 行）——纯尾巴。日志里能直接看到：前 6 片各 `650 ~ 710 ms`，
   末 3 片 `2,668 ~ 2,675 ms`（它们在排队等槽位）。现在按并发波次把片数向下取整到整波（`13 → 12`，
   4 波 → 3 波）并加宽每片以保持完整覆盖，最大值从 `3,393 ms` 降到 `1,850 ms`（`-45%`），中位不变——
   这正是"只削尾巴"该有的样子。

**还有一个反直觉的结果，也照写**：把「取消后目标归属不释放」和「排队不唤醒」两个缺陷修掉之后，
端到端从 `10.87 s` 降到 `7.14 s`（`-34%`），但快照阶段**没有变快**，变的是"受理 → 首个 bootstrap step"
那 `6 ~ 11 s` 的静默停摆。同期 `B_READY`（订阅就绪）从 `90 ms` 升到 `5,388 ms`，
因为订阅行要等 capture 侧异步建行可见。**这是一次取舍，不是纯收益**。

---

## 小结

全量转流和多版本 Schema 表面上是两个独立功能，底层靠的其实是同一个思想：**不要试图用一把跨时间的全局锁去冻结变化，而是在单调日志流里打准围栏（`B / F` 与 `schemaId`），把并发变化约束进可重放、可幂等覆盖的有界区间里解决**。

到这里，Pekko CDC 自身的四个核心机制（分片资源模型、事件组与双路队列、`T/J/D` 恢复与 Purge、无锁转流与在线 DDL）已经全部拆完。最后一篇我们把镜头拉远，将这套“共享日志 + 表级 Actor 状态机”设计与业界最成熟的 **Apache Flink CDC 3.x** 放在同一张桌面上做一次源码级的路线对照——见[第五篇：表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图](05-pekko-vs-flink-cdc.md)。
