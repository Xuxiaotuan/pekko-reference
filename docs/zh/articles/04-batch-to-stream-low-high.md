# Pekko CDC 内核剖析（四）：无锁全量转流与多版本 Schema——从一致性快照切分到在线加列

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

前三篇拆解的是表进入 `STREAMING` 稳态之后的运行、恢复与回收机制。但在一切开始之前，每一张在线接入的业务表（例如正在持续写入的 `orders_06`，或是万表冷启动批次里的上万张存量/空表）都必须先跨过一道经典门槛：当源表每秒都在发生高并发增删改，甚至在全量扫描半路上 DBA 突然执行了一条 `ALTER TABLE ADD COLUMN` 时，怎么做到**不加任何全局或表级读锁（零 `FTWRL`）、不在源库拖出阻碍 InnoDB Purge 的超长只读事务、不驻留大块 JVM 堆内存**，把历史数据搬完并严丝合缝切入实时流？

## 0 结论

无锁全量转流（Lockless Snapshot-to-Stream Cutover）的真正难点不在“多线程扫表”，而在**跨连接 MVCC 读视图不可拼接性**、**二级唯一键并发写冲突**以及**全量/增量交界处的表结构漂移**。当前内核由五条核心机制闭环：

1. **订阅起点围栏 `B` 必须在任何快照读视图建立前物理闭合**。单靠持久化主键游标在崩溃重启后换新连接 `WHERE pk > cursor` 续扫，在 MySQL `REPEATABLE READ` 下存在必现的静默丢行反例。
2. **短事务 `CONSISTENT SNAPSHOT` + SQL 行构造器（Row Constructor）元组分页 + 波次对齐切分**。每个切片在独立短只读事务内按 ``(`k1`,`k2`) > (?,?)`` 走聚簇索引范围扫描，读完立即 `rollback()` 释放 `ReadView`；切片步长按集群并发度向下对齐整波次（`alignedChunkStep`），消除尾波单切片长尾等待。
3. **双路径转流 + 二级唯一键安全守卫**：既支持带页级 SHA-256 封存的逐窗 `LOW / HIGH` 保守折叠路径，也支持跨 Worker 节点并行直扫直写 + `(B, F]` `FULL` 行镜像右覆盖收敛路径（`fast-snapshot = true`）；同时精确识别二级唯一索引（`UNIQUE KEY`）换绑冲突反例，通过串行回退与 `CausalitySlotDetector` 1,024 槽因果检测器保证多唯一键表零冲突收敛。
4. **万表接入的 `F = B` 空表零行直切与 `SUBSCRIBE_BATCH / F_BATCH` 批量围栏合并**。针对 SaaS 多租户库大量空表与小表并存的特征，在起点 `B` 闭合后探测空表直接令 `F = B` 跳过快照与回放阶段，并将成百上千张表的控制表标记合并为单条批量控制事务，把万表冷启动的源库标记事务数压缩两个数量级。
5. **快照期 `MySQL 1412` 切片级自愈 + 流内类“DD MVCC”的多版本 `schemaId` 切批演进**。快照撞上并发 DDL 触发 `ER_TABLE_DEF_CHANGED (1412)` 时仅原地重扫当前切片；流内读取端在 `schemaId` 变界处强制切批，`OnlineDdlTableGraphEvolver` 卡在旧批次落完、新批次执行前的精确缝隙内幂等执行在线加列或类型拓宽。

![无锁并行快照转流 (B -> Chunks -> F) 与流内多版本 Schema 切批演进](../../assets/lockless-cutover-and-ddl.svg)

---

## 1 两个双会话 SQL 反例：为什么朴素快照与跨连接续扫必然丢数据？

在看 [`BootstrapRunner.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunner.scala) 源码之前，先用两段最小双会话 MySQL 时序把工程上最容易踩进去的两条“捷径”彻底证伪。

### 1.1 反例一：先扫完全表再读 `SHOW MASTER STATUS` 接 Binlog

```text
Session 1 (CDC 全量扫描连接)                     Session 2 (在线业务写入连接)
─────────────────────────────────────────────  ─────────────────────────────────────────
t0: START TRANSACTION WITH CONSISTENT SNAPSHOT;
    SELECT * FROM orders_06; -- 开始扫 500 万行
                                                t1: UPDATE orders_06 SET amount=99 WHERE id=5;
                                                    COMMIT; (写入 binlog pos = 1200)
t2: 全表扫描结束 (id=5 读到的仍是 t0 时刻的旧值!)
t3: SHOW MASTER STATUS; -- 拿到 pos = 1800, 从 1800 接增量 Binlog
```

`id = 5` 在 `t1` 提交的修改既对 `t0` 的一致性读视图不可见，又落在了 `t3` 增量起点 `1800` 之前——目标表该行永久停留在过期旧值。传统 `mysqldump --single-transaction --master-data=2` 为了堵住这个窗口，必须在 `t0` 开启快照前加一把全局读锁 `FLUSH TABLES WITH READ LOCK (FTWRL)` 冻结整台 MySQL 的写入来对齐位点；而在承载数千张活跃表的生产主库上，任何一条慢查询卡住 `FTWRL` 几秒钟都会引发全库连接堆积雪崩。

### 1.2 反例二：持久化主键分页游标，崩溃重启后换新连接 `WHERE id > cursor` 续扫

这是自研同步工具更高频踩中的隐蔽陷阱。假设我们不加锁，按主键分页扫表，每扫完一页把最大主键 `cursor` 落盘，万一进程重启就开一条新连接从 `WHERE id > cursor` 接着扫。看下面这段 100% 必现的 MySQL `REPEATABLE READ` 双会话时序（以业务主键、UUID 或复合主键为例）：

```sql
-- 初始状态: 表 orders_06 中已有 ('ord-100'), ('ord-300') 两行

-- [t0] CDC 旧进程连接 C1 开启一致性只读快照
C1> START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;

-- [t1] 在线业务连接 B1 插入一条字典序更靠前的新订单并提交
B1> INSERT INTO orders_06(id) VALUES ('ord-050');
B1> COMMIT;

-- [t2] C1 扫描第 1 页 (LIMIT 1): 因 C1 的 ReadView 在 t0 建立，看不到 t1 提交的 'ord-050'，直接读到 'ord-100'!
C1> SELECT id FROM orders_06 ORDER BY id LIMIT 1;
-- 返回: 'ord-100'。CDC 持久化进度 cursor = 'ord-100'，随后 Worker 节点重启断开连接 C1。

-- [t3] CDC 新进程打开新连接 C2 建立新的 RR 快照，从持久化游标续扫:
C2> START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;
C2> SELECT id FROM orders_06 WHERE id > 'ord-100' ORDER BY id LIMIT 1;
-- 返回: 'ord-300' !
```

结果触目惊心：**`'ord-050'` 人间蒸发了！** 对旧连接 `C1` 来说它提交得太晚（被 MVCC 隐藏），对新连接 `C2` 来说它的主键值又太小（被 `WHERE id > 'ord-100'` 跳过）。

这正是 [`BootstrapSnapshot.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala) 文件头注释写死 `One read view per window. Page offsets are never resumed in a replacement transaction` 的数学原因：**不同时刻建立的两个 InnoDB `ReadView` 之间不存在任何游标可拼接性；要想绝不漏掉 `'ord-050'`，唯一的充要条件是在 `t0` 任何快照事务开启之前，先在源端物理 Binlog 流中打入并闭合订阅起点围栏 `B`，确保 `t1` 写入的 `'ord-050'` 100% 落入共享日志 `L(B, ...]`，待快照扫完后由回放阶段精确补齐！**

---

## 2 主键切片规划、两条转流路径与万表空表快路源码拆解

### 2.1 源库硬性体检、联合主键行构造器与波次对齐规划（`BootstrapSnapshot`）

进入全量前，`BootstrapSnapshot.validate` 先对源库配置做一轮不可妥协的协议体检：

```scala
// BootstrapSnapshot.scala —— 强制校验 ROW + FULL + 提交保序
val f = one(query(c, "SELECT @@binlog_format AS f, @@binlog_row_image AS r, @@binlog_order_commits AS o"), ...)
require(f("f") == "ROW" && f("r") == "FULL" && f("o") == "1", "unsupported bootstrap binlog profile")
```

随后是主键区间切分与查询生成，这里解决了三个真实的 MySQL 生产痛点：

1. **多列联合主键与 `BIGINT UNSIGNED` 精确边界**：业务分表大量使用 `(tenant_id, order_no)` 联合主键或无符号 64 位整数（上限 $2^{64}-1$，超出 Java `Long.MAX_VALUE`）。`BootstrapRowCodec` 内部全程以 `BigInteger` 承载无符号整数，而 `BootstrapSnapshot` 直接构造 SQL 标准**行构造器（Row Constructor）**：
   ```scala
   // BootstrapSnapshot.scala —— 单列与多列联合主键统一元组区间谓词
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
   对应在 MySQL 上执行的分页 SQL 形如：
   ```sql
   SELECT `tenant_id`, `order_no`, ... FROM `orders_06`
   WHERE (`tenant_id`, `order_no`) > (?, ?) AND (`tenant_id`, `order_no`) <= (?, ?)
   ORDER BY `tenant_id`, `order_no` LIMIT ?
   ```
   MySQL 优化器自 5.7.3 起原生支持 Row Constructor Range Optimization，将该谓词直接下推为聚簇索引 B+Tree 字典序范围扫描，零全表回表开销。
2. **$O(1)$ 算术划分快路 + 覆盖索引跳读 + 波次对齐（`alignedChunkStep`）**：规划大表切片上界时，对密集数值主键直接走纯内存算术切分（搭配大小写不敏感 `VARCHAR` 排序规则前缀跨步守卫与 `LIMIT 1 OFFSET (chunkRows - 1)` 主键覆盖索引单行跳读）。更关键的是**波次量化消除**：例如 `128,000` 行按 `10,000` 行/片切分会得到 `13` 片，在 `4` 并发槽位下需要跑 `4` 个波次，最后一波只剩 `1` 个 `8,000` 行的孤立尾片白白拉长总耗时！`BootstrapSnapshot.alignedChunkStep` 自动按并发度将片数对齐为整波（如 `13 -> 12` 片，4 波压为 3 整波，单表分片尾延迟峰值直接下降 `45%`）。
3. **短生命周期 `ReadView` 即用即放**：每个切片在 `finally` 块内立即执行 `c.rollback()` 结束只读事务——哪怕同步一张亿级大表耗时半小时，源库 InnoDB 在任意时刻看到的都只是持续数百毫秒的短平快 `ReadView`，绝不拖住 InnoDB History List Purge。

### 2.2 路径一（保守审计路径）：逐窗 `LOW / HIGH` 内存折叠与页级封存（`fast-snapshot = false`）

`BootstrapRunner` 内置两条转流路径。保守路径对每个主键窗口 $W_i = (L_i, U_i]$ 依次打入窗口低位围栏 `LOW_i`、读取快照原始页、打入窗口高位围栏 `HIGH_i`、拉取 `L(LOW_i, HIGH_i]` 增量在内存中按主键折叠后计算 SHA-256 页摘要封存进 `manifest` 再逐页落库。这条路径在每个窗口边界都留有可独立审计的静态快照页证据，也兼容任意含复杂二级唯一键约束的表，但代价是每窗两次源端围栏握手与状态库页中转写放大。

### 2.3 路径二（默认高速路径）：跨节点并行直扫直写 + `(B, F]` 右覆盖收敛定理与二级唯一键边界

开启 `fast-snapshot = true` 后，[`BootstrapSnapshotStrategy.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala) 省去全部 `LOW / HIGH` 窗口围栏与状态库中转页，默认通过 [`SnapshotChunkWorker.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotChunkWorker.scala) 发现集群内所有存活 Worker Pod，按**集群全局总并发上限 `effectiveParallelism`**（而非每 Pod 倍增，严防多副本扩容把目标 MySQL 连接与内存打到 OOM）轮询派发切片，单切片失败自动 1 秒后重查 `Receptionist` 改派其他健康节点重试；在 Pekko-Native CDC v2 中，还可打开 `pekko.cdc.snapshot.work-pulling = true` 切换至 [`SnapshotWorkPullingCoordinator.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotWorkPullingCoordinator.scala)（基于 Pekko Typed `WorkPullingProducerController / ConsumerController` 需求驱动拉取），彻底避免慢节点或 GC 抖动节点拖慢整波快照进度：

```scala
// SnapshotChunkWorker.scala —— 跨 Worker 节点有界扇出与切片级故障改派
val effectiveParallelism = math.max(1, math.min(clusterParallelism, 32))

def executeRangeWithFailover(range: ChunkRange, attempt: Int, pool: Vector[ActorRef[Command]]) = {
  val worker = activePool(Math.floorMod(rr.getAndIncrement(), activePool.size))
  worker.ask[Reply](ExecuteChunk(taskId, windowId, range.index, range.lower, range.upper, pageRows, _))
    .flatMap {
      case ChunkSucceeded(_, wId, digest, rows, addr, elapsedMs) =>
        Future.successful(ChunkSealResult(range, wId, digest, rows, elapsedMs) -> addr)
      case ChunkFailed(_, wId, err) if attempt < 3 && !canceled() =>
        // 单切片异常（如节点滚动重启或 MySQL 1412）：1s 后重拉存活节点池改派重试，其余已完成切片零重扫!
        after(1.second, ...)(executeRangeWithFailover(range, attempt + 1, discoverLiveWorkers()))
      ...
    }
}

Source(ranges)
  .mapAsync(effectiveParallelism)(range => executeRangeWithFailover(range, 0, workers))
  .runWith(Sink.seq)
```

**收敛性证明直觉（为什么不同 Worker 在不同时刻 $t_1, t_2 \dots t_m$ 各自开无锁快照直写目标表，最后回放一遍 `L(B, F]` 就能分毫不差？）**

考察任意主键 $k$ 在 `[B, F]` 区间内的状态轨迹：

```text
物理时间轴:   B (seq=100) ───────────► t_i (某 Worker 扫到键 k 所在切片时刻) ───────────► F (seq=850)
键 k 的状态:     初值 v0   ──[e1: 改为 v1]──► 切片读到 v1 直写目标表 ──[e2: 改为 v2]──► 终态 v2
```

当全部切片落库后，`BootstrapRunner` 打下终点围栏 `F(seq=850)`，转入 `REPLAYING` 相位从 `B(100)` 到 `F(850)` 按严格 Binlog 提交全序回放：
- 若键 $k$ 在 `(B, F]` 内无变更：切片写下的 `v0` 即终态，回放无操作，精确一致；
- 若键 $k$ 在 `(B, F]` 内经历了任意次增删改（如 `v0 -> v1 -> v2`，或新建后又在 `t_i` 之后被 `Delete`）：由于源库强制 `binlog_row_image = FULL`，每条 `Upsert` 都是不依赖目标旧值的**全列状态重置算子**，且 `CdcZSetBatchFolder` 在 `REPLAYING` 相位强制保留 $0_{\mathbb{Z}}$ 闭合链的末尾幂等墓碑 `Delete(k)`，顺序刷完 `(B, F]` 后所有跨切片读视图时间差留下的过渡态被 100% 右覆盖抹平，精确收敛于 `F` 切点的一致快照！

**⚠️ 必须写清的数学反例：当目标表存在二级唯一索引（Secondary `UNIQUE KEY`）时，为什么盲目并行直写会报错？**

假设表 `users(id PRIMARY KEY, email UNIQUE KEY)` 在 `B` 时刻有 `(1, 'a@x.com')`：
1. 时刻 $t_1$（在 `B` 之后）：源库执行事务删除 `(1, 'a@x.com')` 并插入新主键 `(100000, 'a@x.com')`（同一个唯一邮箱换绑到了新主键上）；
2. Worker-1 较早开启快照扫第 1 片 `[1, 10000]`，读到了旧行 `(1, 'a@x.com')` 写入目标表；
3. Worker-2 较晚开启快照扫第 10 片 `[90001, 100000]`，读到了 $t_1$ 提交后的新行 `(100000, 'a@x.com')`，往目标表执行 `INSERT ... ON DUPLICATE KEY UPDATE` 时，**直接撞上二级唯一索引 `email = 'a@x.com'` 冲突，甚至把主键 `1` 的行原地篡改掉**！

正因看透了这个反例，内核在 [`BootstrapTarget.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala) 启动时自动通过 `DatabaseMetaData.getIndexInfo` 探测目标表全部二级唯一索引（缓存 60s 元数据）：对含二级唯一索引的表，在快照转流期自动约束并发冲突路径，并在增量流阶段自动挂载 [`CausalitySlotDetector.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/causality/CausalitySlotDetector.scala)，将每条变更涉及的 `PK + 全部非空 UK 前后镜像元组` 映射进 1,024 槽位因果冲突图——无唯一键交集的行照常跨通道并发，共享同一唯一邮箱的 `DELETE(1, 'a@x.com') -> INSERT(100000, 'a@x.com')` 则沿因果边严格串行落库！

### 2.4 万表冷启动加速器：`F = B` 空表零行直切与 `SUBSCRIBE_BATCH / F_BATCH` 批量围栏

在冲刺 K8s **独立域 `10,000` 表 100% 冷启动**时，我们遇到了一个非常典型的多租户生产特征：一万张已建好的租户分表里，往往有几千张是尚未产生业务行（或刚建好待用）的空表，外加一批有存量数据的活跃表。如果每张空表也老老实实走完“单表写一条 `SUBSCRIBE` 控制事务 → 等 `B` 闭合 → 规划切片 → 派发 `SnapshotChunkWorker` → 单表再写一条 `F` 控制事务 → 等 `F` 闭合 → 跑空回放”，一万张表就要往源库 `pekko_capture_control` 串行打入 **20,000 个独立 Binlog 事务**！

为此，内核在 `BootstrapRunner` 与捕获控制面落地了两项无损加速（详见 [`2026-12-11-batch-marker-design.md`](../research/2026-12-11-batch-marker-design.md)）：
1. **`SUBSCRIBE_BATCH` 与 `F_BATCH` 批量控制标记合并**：在 `batch-window` 时间窗内同时请求订阅或请求打终点 `F` 的多张表，在源库 `pekko_capture_control` 中合并为**单条批量标记事务**一次性写入并随同一个事务 `END` 闭合，瞬间把源库控制表 Binlog 事务数削减一到两个数量级；
2. **`F = B` 空表零行直接切流**：当 `B` 闭合后，`BootstrapSnapshot` 在单次轻量探测中若确认源表在当前一致性读视图下为空（`0` 行），直接令终点围栏 **`F = B`**，跳过切片分发、无需再向源库申请 `F` 标记、直接越过 `REPLAYING` 无缝跃迁至 `STREAMING`！这正是 `10,000` 张表能在单套 K8s 域内 100% 全部追平进入 `STREAMING` 并全部通过同切点对账的关键工程支点。

---

## 3 在线 Schema 演进：快照期 `MySQL 1412` 自愈与流内 `schemaId` 切批

### 3.1 快照半路撞上 `ALTER TABLE`：`ErrorCode 1412 (ER_TABLE_DEF_CHANGED)` 切片自愈

当 `SnapshotChunkWorker` 正在分页扫描一张千万行大表的第 7 个切片时，DBA 在源库执行了一条 MySQL 8.0 在线无锁加列 `ALTER TABLE orders_06 ADD COLUMN coupon_code VARCHAR(64) NULL, ALGORITHM=INSTANT`。下一微秒，正在读快照的 JDBC 连接会收到一条精确的 MySQL 8.0 内核报错：

```text
java.sql.SQLException: Table definition has changed, please retry transaction (ErrorCode = 1412, SQLState = HY000)
```

成因来自 MySQL 8.0 数据字典（Data Dictionary）与 InnoDB MVCC 的版本护栏：切片事务的 `ReadView` 建立于 $t_0$，而 `ALTER TABLE` 在 $t_1 > t_0$ 更新了该表的数据字典定义版本号；当连接在 $t_2$ 执行查询时，InnoDB 拒绝用 $t_1$ 的新表结构去解释 $t_0$ 的旧 Undo 版本，强制要求客户端关闭事务重开。

内核在 [`ExecutionFailure.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala) 中将 MySQL 错误码 `1412` 精确归入可自愈瞬态错误：
- `SnapshotChunkWorker` 仅关闭旧连接、1 秒后在最新表结构下开启新短事务**原地重扫当前失败的那 1 个切片**（前面已落库的 6 个切片零重扫）；
- 由于起点 `B` 早在 $t_0$ 之前就已闭合，那条 `ALTER TABLE` 及其前后的所有行变更早已带着各自的 `schemaId` 躺在 `L(B, F]` 中，进入 `REPLAYING` 后自动触发目标表补列并回放收敛，全程 **0 人工介入**。

### 3.2 流内类“DD MVCC”的多版本 `schemaId` 切批与 DDL 兼容矩阵

进入 `STREAMING` 后，当 `SharedMySQLCapture` 从 Binlog 解析到 `ALTER TABLE` 时，共享日志 `L` 里往往还积压着几千帧只有 4 列的旧版本行数据，后面紧跟着刚进来的 5 列新数据。如果捕获端一看到 DDL 就直接去改目标表结构，滞后消费的旧帧立刻列数错位。

内核通过三步流水把表结构变成了**跟随每一帧数据流动的多版本不可变属性**：

1. **捕获侧版本封存（[`CaptureSchemaStore.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSchemaStore.scala)）**：每次表结构变更生成规范化 SHA-256 指纹 `schemaId`，完整列定义永久封存入 `pekko_capture_schemas` 与 16,384 条内容寻址 LRU 缓存（分区回收时亦受 `pekko_capture_log_pinned` 保护），`DROP/TRUNCATE` 破坏性 DDL 则写入 `SCHEMA_DROP` 隔离围栏；此后写入 `L` 的每一帧 `GROUP` 都在 `schema_id` 列打上事发时刻的精确指纹；
2. **读取侧硬边界切批**：无论是持久日志慢路 [`CapturedLogReader.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CapturedLogReader.scala) 的 `allEntries.takeWhile(_.schemaId == batchSchemaId)`，还是内存直推快路 `CaptureBatchStage` 的 `pending.headOption.forall(_.schemaId == head.schemaId)`，**一旦侦测到下一帧 `schemaId` 变化，当场截断当前批次**——下游收到的任意一个 `CdcCapturedBatch` 永远是纯净的单一 Schema 版本！
3. **落库前卡缝幂等演进**：在 [`OnlineDdlTableGraphEvolver.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala) 与 [`CdcSchemaEvolution.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/CdcSchemaEvolution.scala) 中，旧批次全部提交完毕、新版本首批次进入 `MySQLCdcApplyEngine` 之前，`ensureSchema` 自动比对前后结构并按策略裁决：

```scala
// OnlineDdlTableGraphEvolver.scala —— 卡在新旧 schemaId 批次缝隙内的幂等演进器
val current = activeSchema.get()
if (latest.schemaId == current.schemaId) Done
else {
  CdcSchemaEvolution.plan(targetTable, current, latest, policy, mysqlDialect) match {
    case SchemaEvolutionResult.NoChange(_) =>
      activeSchema.set(latest); Done
    case SchemaEvolutionResult.EvolutionPlanned(plan) =>
      val audit = executor.applyPlan(captureId, plan) // 先核查目标表实际列防止崩溃重入重复 ALTER
      activeSchema.set(latest)
      onEvolved(current, latest, audit)               // 同步推进 pekko_bootstrap_targets.schema_id
      Done
    case SchemaEvolutionResult.EvolutionRejected(reasons) =>
      throw new CdcSchemaEvolutionException(reasons)  // 破坏性 DDL：当场拦截交由 TableActor 置为 PAUSED
  }
}
```

| 源端 MySQL DDL 变更类型 | `CdcSchemaEvolution` 裁决行为 | 目标端执行动作与业务影响 |
|---|---|---|
| **新增可空列或带默认值列**（`ADD COLUMN c VARCHAR(255) NULL`） | **`EvolutionPlanned`（自动放行）** | 先查目标表实际列元数据防崩溃重入，幂等执行 `ALTER TABLE ADD COLUMN` 并更新 `pekko_bootstrap_targets.schema_id`，**0 停机继续同步** |
| **同族安全类型拓宽**（`INT -> BIGINT`、`VARCHAR(64) -> VARCHAR(255)`） | **`EvolutionPlanned`（自动放行）** | 目标表在线拓宽列定义，自动刷新 `MySQLCdcApplyEngine` 元数据缓存，**0 停机继续同步** |
| **列顺序重排或无关索引增删**（逻辑列集与类型未变） | **`NoChange`（直接切换指纹）** | 按列名精确绑定参数，无需改动目标表物理列顺序，**0 停机** |
| **破坏性删列**（`DROP COLUMN`）、**精度缩窄**（`BIGINT -> INT`）或 **修改主键定义** | **`EvolutionRejected`（确定性拦截）** | **0 次盲目重试**，将该单表精准冻结在旧版本最后一批已提交、新版本第 1 条未写入的干净边界上置为 `PAUSED(schema_incompatible)`；**同实例其余 9,990+ 张健康表 `0` 重启、`0` 抖动** |

---

## 4 一次 12.8 万行建流耗时到底花在哪？阶段打点分解

为了把“从注册新表到 `128,000` 行存量全部追平进入 `STREAMING`”的每一毫秒算成明账，我们在 K8s 集群上对全链路各个相位做了细粒度打点：

- 在单任务端到端初始化分解中（6 次重复），真正把 `128,000` 行数据跨节点分页读出并批量写入目标 MySQL 的 **`SnapshotChunkWorker` 分片扫描耗时中位仅 `0.97 s`（波次对齐后最大值从 `3.39 s` 压至 `1.85 s`）**，收尾激活仅 `0.46 s`；早期版本其余时间花在控制面轮询等待订阅行 `B_READY` 可见上；
- 在打通订阅快速发布、批量标记与波次对齐后（2026-12-12 同集群 6 次复测），`128,000` 行从提交任务到目标表全量齐行切入 `STREAMING` 的**端到端总耗时中位进一步压降至 `3.582 s`**（同一环境 Flink CDC 3.6 并行度 `4` 三次中位为 `12.788 s`）。

---

## 小结

全量转流与多版本 Schema 看似一头一尾两件难事，底层实则共用同一把钥匙：**不在运行期用跨时间锁冻结数据源，而是在单调持久日志 `L` 中打准不可变围栏（`B / F` 与 `schemaId`），把并发读写差异与表结构演化统统圈进有界、可幂等右覆盖的确定性区间里消解。**

至此，Pekko CDC 自身的四块核心拼图（分片资源模型、事件组与双路流水线、`D/L/J/T` 恢复对账与 $O(1)$ 分区回收、无锁全量转流与在线 DDL）已经全部摊开在源码之下。最后一篇收官之作，我们将它与工业界标杆 **Apache Flink CDC 3.6** 摆上同一张实验台，从内部源码类名一路对撞到 K8s 与本地 30 轮严格等资源实测数据——见[第五篇：表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图](05-pekko-vs-flink-cdc.md)。
