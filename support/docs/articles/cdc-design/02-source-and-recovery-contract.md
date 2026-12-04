# Pekko CDC 深入解析（二）：确定性事件组身份、双路推拉传输与同事务幂等契约

作者：xuyinyin
[系列导读](README.md) · [第一篇：资源与分片模型](01-why-pekko-for-resident-cdc.md) · [第二篇：事件身份与双路传输](02-source-and-recovery-contract.md) · [第三篇：T/J/D 恢复代数](03-real-mysql-journal-failure.md) · [第四篇：无锁批流融合与 DDL](04-batch-to-stream-low-high.md) · [第五篇：Pekko vs Flink 架构思辨](05-pekko-vs-flink-cdc.md)

> **核心命题**：在源库 MySQL、共享捕获日志 `L`、目标库 MySQL `T` 与进度日志 `J` 四个独立存储域之间，不存在跨库 XA 两阶段提交。一条业务 `UPDATE` 凭什么在经历网络重传、进程崩溃、分片漂移甚至跨回调拆包后，依然在目标端产生**恰好一次（Effectively-Once）且因果保序**的业务效果？本文从物理 Binlog 事件的最小原子性出发，拆解确定性事件组身份 $I_g$、Artery 直推与持久日志混合双路传输，以及目标端同事务账本与状态库写合并的内在逻辑。

---

## 一、从误区开始：为什么“Binlog `(file, pos)` + 按主键去重”是错的？

许多自研 CDC 系统在初期都会做两个看似极其自然的假设：
1. 用 Binlog 文件名加偏移量 `(file, pos)` 作为一条变更事件的唯一幂等键；
2. 为了加速落库，把一个批次内的变更放进 `Map[PrimaryKey, Row]` 折叠成“每个主键只保留最后一行”再批量 Upsert。

这两个假设在真实 MySQL ROW 模式生产流量下，都会直接制造静默数据损坏：

### 1.1 `(file, pos)` 定位的是物理 Event 包，不是单行变更，更防不住主键修改拆包
在 MySQL ROW 格式 Binlog 中，一条多行 `UPDATE t SET amount = amount + 1 WHERE tenant_id = 10` 只对应同一个物理 `UPDATE_ROWS_EVENT` 头部偏移 `(file, pos)`，内部包含 `row = 0, 1, 2...` 多条行镜像。更棘手的是**修改主键值**（例如 `UPDATE orders SET id = 200 WHERE id = 100`）：Debezium 会将其拆解为两条独立的 `SourceRecord`——先发一条携带 `__debezium.newkey` 头部的 `DELETE(id=100)`，紧接着发一条 `CREATE(id=200)`。

最致命的边界在于：**这两条记录完全可能被 Debezium 的微批队列切开，落在前后两次不同的 `handleBatch` 回调里！** 如果在第一次回调结束时就把 `DELETE(id=100)` 单独确认并推给下游，一旦此时切换或重放，主键迁移的原子语义就会被撕裂。

### 1.2 无序 `Map[PK, Row]` 折叠会破坏因果顺序
假设同一批次内发生了主键交换或循环复用：`DELETE(id=1) → INSERT(id=1, v2)`，或者主键迁移 `UPDATE(id=1 → 2)` 后紧跟 `INSERT(id=1, v3)`。一旦把批次塞进无序哈希表按操作类型重排执行顺序，原本严格有序的 `DELETE` 与 `INSERT` 就会颠倒覆盖，造成目标端唯一键冲突或数据凭空蒸发。

---

## 二、确定性事件组身份 $I_g$：给每一次物理变更铸造不可伪造的“指纹”

为了在无跨库事务的环境中实现安全重放，事件在离开捕获器的第一刻，就必须获得一个**跨进程重启不变、自包含校验、且保持事务内严格全序**的最小原子单位——我们称之为 **`MySQLCdcGroup`**（[`MySQLCdcGroup.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala)）。

### 2.1 跨回调状态机组装（`MySQLCdcGroupAssembler`）

[`MySQLCdcGroupAssembler`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCdcGroupAssembler.scala) 位于 `SharedMySQLCapture` 内部，专门负责将原始 `SourceRecord` 序列收敛为合法的完整事件组：

- **普通单键变更**：生成单成员事件组 `Vector("single.c" | "single.u" | "single.d" -> envelope)`；
- **主键修改配对**：当检测到带 `__debezium.newkey` 的 `DELETE` 记录时，组装器将其暂存为未闭合半组，并**扣留当前 Debezium 回调句柄的 `remaining` 计数**（不释放 `AckPrefix` 前缀屏障），直到下一条同源分区、同 Schema 的 `CREATE(newkey)` 抵达，核验前后镜像字段集一致后，合并封装为有序双成员组 `Vector("pk.d" -> deleteEnv, "pk.c" -> createEnv)`。同时对跨回调驻留半组施加严格的回调跨度（最多跨 2 个待确认回调）与内存字节上限保护。

### 2.2 规范化 JSON 与确定性哈希 $I_g$

事件组的身份 $I_g$ 由协议代次（含订阅 ID、generation、源库 `server_uuid` 谱系）与物理三维坐标 `(file, pos, row)` 唯一派生：

$$
I_g = \text{SHA256}\Bigl(\text{CanonicalJson}\bigl([\text{Protocol}(r, g, \text{uuid}),\; \text{db},\; \text{table},\; \text{file},\; \text{pos},\; \text{row}]\bigr)\Bigr)
$$

这里有两个关键的底层工程细节：
1. **为什么必须定义 `CanonicalJson`？** 标准 JSON 对象的字段顺序是未定义的，不同 JVM 实例或序列化路径打印出的字典序若有差异，SHA-256 摘要就会完全不同。`MySQLCdcGroup.canonical` 严格保证所有 JSON 键按字节字典序递归排序输出。
2. **热路径零 AST 往返优化**：在早期实现中，构造规范化 JSON 与 SHA-256 极易写出“每行反复 `.parseJson` 重建 AST 再序列化”以及 `.map(b => f"${b & 0xFF}%02x").mkString`（单次哈希触发 32 次 `String.format` 格式化器分配）的 CPU 热点。当前实现利用 `lazy val canonicalJson` 按固定字典序（`"envelope" < "eventId" < "role"`、`"groupId" < "members" < "version"`）O(1) 零解析直拼，并采用 Java 17 原生无分配 `HexFormat.of().formatHex` 计算摘要，在保持 **100% 字节级输出等价**的前提下将单核哈希吞吐提升了 30 倍以上。

---

## 三、混合双路传输架构：如何同时拥有“内存直推的毫秒级延迟”与“持久日志的解耦韧性”？

事件组装成 `MySQLCdcGroup` 后，如何从 `pekko-cdc-capture` 传给 `pekko-cdc-worker`？这是架构设计中最核心的一次权衡：

- **纯持久化轮询模式（Capture → MySQL Log `L` ← Worker Poll）**：解耦最彻底，Worker 宕机重启零丢失；但每一批数据都要经历“序列化落盘 → SQL 轮询查询 → 反序列化”，尾延迟动辄数百毫秒，且多表并发轮询会把状态库读 IOPS 打满。
- **纯内存网络直推模式（Capture → TCP Push → Worker）**：延迟极低（亚毫秒级）；但一旦某个 Worker 重平衡、网络闪断或目标库慢写，Capture 要么在内存里无限堆积消息导致 OOM，要么被迫阻塞源库 Binlog 读取。

我们的解法是**“持久日志 `L` 兜底 + Artery 二进制压缩直推快路”的混合双路协议**（[`CaptureTableGraphAccess.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureTableGraphAccess.scala) + [`CapturePayloadCodec.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CapturePayloadCodec.scala)）：

```mermaid
sequenceDiagram
    participant C as SharedMySQLCapture
    participant L as Durable Log L (MySQL)
    participant A as Artery TCP (Deflate Batch)
    participant Q as CaptureTableGraphAccess (Worker)
    participant T as Target MySQL T

    C->>L: 1. 单事务微批写入 Z1: 压缩 GROUP 帧 (分配单调 sequence)
    L-->>C: 返回每条帧的 (sequence, prevSubscriptionSeq, schemaId)
    par 快路异步直推 (Fire-and-Forget, 不阻塞 Capture)
        C->>A: PushCompressedBatch (按订阅路由至分片 TableActor)
        A->>Q: 解压入队 pushQueue (唤醒 poll, 延迟 <1ms)
    end
    alt 快路连续命中 (g.prevSubscriptionSeq == expected 且 schemaId 未变)
        Q->>T: 直接组装 CdcCapturedBatch 落库 (零 L 表读查询!)
    else 发生丢包 / 乱序缺口 (gapFound) / 刚启动追赶 / Schema 边界切换
        Q->>Q: 立即清空 pushQueue 残余乱序帧
        Q->>L: 透明回退 readBatch(after = current) 精确补齐
        L-->>Q: 返回持久连续帧并无缝恢复快路
    end
```

这套双路设计的精妙之处在于**用单订阅因果前驱指针 `prevSubscriptionSeq` 消除了推拉切换的一切竞态**：

1. **快路零状态库读放大**：Capture 在写入 `L` 时，顺手为同一订阅的相邻帧打上 `(prevSubscriptionSeq, sequence)` 链表指针，经 `CapturePayloadCodec` 二进制 Deflate 压缩（平均单帧仅约 `600 Bytes`）通过 Pekko Artery TCP 直推给对应分片 `TableActor`。Worker 侧 `Source.unfoldAsync` 只要核验 `g.prevSubscriptionSeq == current`，即可在内存中直接拼出满批（如 128 组）交付目标 Sink，**彻底省去对 `pekko_capture_log` 的 SQL 读取**（线上实测直推命中率稳定在 **94%–95%+**，首包端到端延迟低至 **178ms**）。
2. **慢路无损兜底与 Schema 边界自动切批**：Artery 直推被刻意设计为 **Best-Effort（至多一次，绝不反压 Capture）**。一旦发生 Pod 滚动升级、分片漂移、队列满丢弃而出现 `g.prevSubscriptionSeq > current`（序号断层），Worker 只需丢弃内存队列、无缝切回 `L` 按 `after = current` 顺序读取追平，追上最新位点后下一批自动重回内存直推快路。遇到 Online DDL 导致相邻帧 `schemaId` 变化时，组装循环在边界处主动截断切批，确保下游 Schema 演进器总是在新结构数据到来前精确介入。

---

## 四、目标端同事务幂等契约（`T`）与状态库写合并（`J`）

当一批 `CdcCapturedBatch` 送达 [`MySQLCdcApplyEngine`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sink/MySQLCdcApplyEngine.scala) 时，真正的挑战才刚开始：**如何在不使用 XA 分布式事务的前提下，让目标表业务数据与进度证据严格原子同步？**

### 4.1 把幂等账本塞进业务 DML 的同一个本地 InnoDB 事务

既然跨库无法原子提交，最可靠的分布式范式就是**将幂等收据与业务副作用放进同一个目标数据库的同一个本地 ACID 事务里**：

```scala
connection.setAutoCommit(false)
// 1. 校验独占目标契约 (FOR UPDATE 防止过期 Worker 或跨任务误写同一张目标表)
beforeTargetWrite(connection, config, subscriptionId, batch)

// 2. 单条 IN 查询批量核对本批所有 group_id 在目标账本中的历史证据
val existingMap = fetchExistingGroupLedger(connection, expectedByGroup.map(_._1.groupId))

// 3. 严格三分法判定：新事件组 / 合法幂等重放 / 协议冲突
expectedByGroup.foreach { case (group, expectedEvidence, events) =>
  existingMap.get(group.groupId) match {
    case Some(saved) if saved == expectedEvidence => // 合法重放：跳过业务 DML，杜绝二次副作用
    case Some(_) => throw ProtocolConflict           // 同一 groupId 载荷不一致：立即熔断报错！
    case None    => newGroups += ((group, expectedEvidence, events))
  }
}

// 4. 在同一个本地事务内：批量插入 pekko_sync_cdc_group_ledger + 批量执行业务 Upsert/Delete
insertGroupLedgerBatch(statements, toApply)
applyEventsBatched(statements, target, toApply.flatMap(_._3))
connection.commit()
```

请注意这里的 `expectedEvidence`（由字典序 O(1) 构造的 `{"group":...,"identity":...,"targetTable":...}`）为什么不只存一个 `groupId`？
- 如果进程在 `connection.commit()` 成功后、更新 `Journal(J)` 前崩溃，重启重放同一批事件时，`existingMap` 命中完全相同的 `expectedEvidence`，引擎安全返回 `AlreadyCommitted`，**业务表不会发生第二次修改**；
- 反之，如果因为某种严重的配置污染导致相同 `groupId` 携带了不同的字段内容或目标表名，`saved != expectedEvidence` 会立刻抛出不可重试的 `ProtocolConflict`，绝不把数据篡改静默吞掉。

同时，[`BootstrapReplaySink`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapReplaySink.scala) 在 `beforeTargetWrite` 中通过 `SELECT ... FROM pekko_bootstrap_targets WHERE target_key=? FOR UPDATE` 锁住目标表所有权契约，并通过零反射原子计数器 `ConnectionCloseTracker` 确认本批次打开的每一条连接都已干净关闭——哪怕发生了“网络在 `COMMIT` 返回瞬间断开，旧事务可能仍在服务端存活”的极端情况，也会被标记为 `CommitUnknown / ReleaseUnknown`，交由第三篇的恢复协议闭环处理。

### 4.2 保序前提下的主键哈希分桶并行写（PK-Hash Bucketing）

单线程串行执行 JDBC Batch 受限于单连接网络 RTT，而盲目多线程并发写又会打乱同一主键的修改顺序。`MySQLCdcApplyEngine` 利用代数可交换律做了一层安全的并行加速：
- **不同主键的 DML 操作在数据库层面是天然可交换的（Commutative），只有相同主键的事件才存在因果偏序依赖**；
- 当单批新事件组规模较大（`>= 16`）且不包含跨主键迁移双成员组时，引擎按目标主键列向量的确定性哈希值 `partitionByPrimaryKeyHash` 将批次切分为 $K$ 个互不相交的桶（`applyParallelism`）；
- **同一个主键值永远落入同一个桶、在同一条连接事务内严格按 Binlog 原序批量执行**，而不同桶在有界阻塞池上并发 `executeBatch()`（配合 `rewriteBatchedStatements=true`），既守住了单行因果一致性，又吃满了多连接写入带宽。

### 4.3 为什么目标端强幂等允许我们砍掉 80%+ 的状态库 `Journal` 写入？

理解了 `T`（目标表 + `group_ledger` 原子提交）之后，就能推导出一个极具价值的架构推论（落地于 [`TableCdcGraph.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcGraph.scala)）：

在传统设计中，每在目标端 `T` 提交一个批次，都必须同步向状态库的 Pekko Persistence `event_journal`（`J`）和消费者水位表 `pekko_capture_consumers_v1` 各写一次。当集群同时运行几百张活跃表时，状态库会承受巨大的随机小事务写放大。

但仔细审视我们的不变量就会发现：**真正保护业务数据不重不漏的是目标库的同事务账本 `T`，而 `J` 和消费者水位本质上只是“崩溃重启时从 `L` 的哪个位点开始回扫”的游标下界（Checkpoint Hint）！**
- 假如 `T` 已经连续原子提交了第 $101, 102, 103, 104$ 批，而我们只在第 $104$ 批（或流进入空闲尾批、或达到 `500ms` 窗口、或流正常关闭 `rawDone` 时）合并持久化一次 `J(104)`；
- 万一在第 $103$ 批刚提交完 `T` 时 Worker 进程突然断电，重启后 `J` 仍停留在 $100$，Worker 从 `L` 重新拉取第 $101 \sim 103$ 批送入 `MySQLCdcApplyEngine`；
- 目标端 `pekko_sync_cdc_group_ledger` 瞬间识别出这三批全部命中历史账本并返回 `AlreadyCommitted`，毫秒级滑过并继续处理第 $104$ 批，**零数据丢失、零重复写入**！

这种**“尾批感知合并落盘（Tail-Aware Journal Coalescing）”**利用突发流量时满批延迟刷盘、流量回落出现不满批（Tail Batch）或流停止时立即刷盘的自适应策略，在不牺牲任何一致性也不增加空闲水位延迟的前提下，线上实测直接消除了 **80% 以上**的状态库 `event_journal` 写入压力。

---

## 五、本篇小结：什么时候一条变更才算真正“被接受”？

回看整条链路，一条 MySQL 变更从产生到彻底落地，绝不是某一个布尔返回值，而是依次跨越四个不可逆的事实阶梯：

| 事实阶段 | 持久化锚点 | 已经证明了什么 | **尚未**证明什么 |
|---|---|---|---|
| **1. 捕获覆盖（`L_COVERED`）** | `pekko_capture_log` 写入 `GROUP` + `ACK` 帧 | 源端回调句柄可安全释放，Worker 即使宕机也可从 `L` 完整重读 | 目标库 `T` 是否已写入 |
| **2. 目标幂等落盘（`T_COMMITTED`）** | 目标库单事务提交业务 DML + `group_ledger` | 业务数据已生效，且任何后续重放均由 `I_g` 账本幂等拦截 | 状态库重启游标 `J` 是否已跟进 |
| **3. 进度交接（`J_ACCEPTED`）** | `BootstrapJournal` CAS 推进 `deltaAfter` 并投影消费者水位 | 重启后无需再回扫该批次之前的日志，`L` 中对应历史 `GROUP` 具备逻辑回收资格 | 源端崩溃恢复位点 `D` 的祖先链是否闭合 |

当系统风平浪静时，这四步顺畅推进。但分布式系统的试金石永远在异常时刻：**如果 `T` 的 `COMMIT` 在网络上超时结果未知、如果 `J` 与 `D` 处于不同步状态、或者长期运行后 `ACK` 链与 `group_ledger` 积累了数千万条历史记录，系统该如何在不破环可恢复证明的前提下自愈与瘦身？**

请继续阅读[第三篇：`T / J / D` 三坐标恢复代数、未知提交消解与有界状态回收](03-real-mysql-journal-failure.md)。
