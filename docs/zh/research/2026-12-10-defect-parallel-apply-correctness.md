---
title: "并行写入的两个正确性缺陷：账本先于数据，同一主键分到两个桶"
subtitle: "2026-12-10 · 外部审查复现，已在真实引擎上确认并修复"
date: 2026-12-10
tags: [defect, correctness, mysql-sink, parallel-apply, p0, idempotency]
---

# 并行写入的两个正确性缺陷

## 0. 来源

这两个缺陷不是我发现的。一份外部审查用项目自己的 `MySQLCdcApplyEngine` + H2 复现了它们，
给了我输入、预期、以及旧代码上的实测结果。我做的三件事：在代码里确认、写能失败的回归用例、修复。

**必须先说清一件事：现有测试套件漏了这两条执行路径。** 账本套件从不注入「账本已提交、业务行还没写」
这个窗口的故障；也没有任何用例把同一个主键作为插入和删除各送一次。审查方重跑了账本与 MySQL 类型
相关的两个套件，12 项全过，而两个新用例仍然复现——这正是「测试覆盖不到、但代码确实有洞」的典型形态。

## 1. P0-① 账本先提交：失败重试会跳过从未写入的数据

### 因果

并行分支原来的顺序是：

```scala
val toApply = GroupLedgerStore.claimNewGroups(connRef, expectedByGroup)  // 主连接写账本
...
connRef.commit()                    // ← 账本在这里就durable了
closeTracked(connRef, null)
val buckets = partitionByPrimaryKeyHash(toApply, ...)
buckets.map { bucket => Future {      // 分桶这时才开自己的连接
  bucketConn = openTracked(...)
  ...写业务表...
  bucketConn.commit()
}}
```

只要故障落在 `connRef.commit()` 之后、分桶写入之前，账本就比业务数据多走一步。而
`claimNewGroups` 是**唯一的去重判据**，于是重试看到每个组都已受理，直接返回 `AlreadyCommitted`
并跳过写入。

外部复现（32 条新增，在分桶开连接时注入失败，再清除故障原样重试）：

| 时点 | 去重账本 | 目标表 | 引擎结果 |
| :--- | ---: | ---: | :--- |
| 首次写入后 | 32 | 0 | 批次失败 |
| 原样重试后 | 32 | 0 | `AlreadyCommitted` |

**我在旧代码上独立复现了同一结果**（见 §3 的用例 1：`32 was not equal to 0`）。

### 修法

把「认领 + 同事务业务 DML + 提交」压到**每个桶自己的一个事务**里：

```scala
val toApply = GroupLedgerStore.claimNewGroups(bucketConn, bucket)   // 与写入同一连接、同一事务
using(new JdbcStatementScope(bucketConn)) { statements => ...applyEventsBatched... }
commitOrUnknown(bucketConn, batch.batchId, "target-parallel-bucket-commit")
toApply.size                                                        // 报告真正认领的数量
```

两处连带改动，都是这次改动本身要求的：

1. **路由决策前移到认领之前。** 原来用 `toApply` 判断能否分片，而现在分片路径里不存在批次级认领，
   所以判据改用 `expectedByGroup`。两者是同一组 group（`toApply ⊆ expectedByGroup`），
   `forall(_._3.size == 1)` 这条性质不变。
2. **返回值改为「真正认领的数量」而非 bucket 大小。** 否则一次纯重放会被计成进度，
   `Committed` / `AlreadyCommitted` 的区分就失效了。

## 2. P0-② 同一主键的插入与删除可能分到不同桶

### 因果

```scala
case Some(Upsert(values)) =>                                   // 逐列折叠
  target.primaryKeys.foldLeft(1)((acc, pkCol) =>
    31 * acc + values.find(_._1.name.equalsIgnoreCase(pkCol.name)).map(_._2.hashCode()).getOrElse(0))
case Some(Delete(keys))   => keys.hashCode()                   // 整个 Vector 取哈希
```

同一行数据，两个操作算出两个哈希，于是可能进两个桶；桶是并发执行的，**最后一个提交的桶决定最终状态**。

外部复现（32 个主键，每个先插入再删除，预期空表；同一单线程执行器按桶顺序执行，无故障注入）：

| 目标端并行度 | 去重账本 | 目标表剩余行数 | 引擎结果 |
| :--- | ---: | ---: | :--- |
| `1` | 64 | **0** | `Committed` |
| `4` | 64 | **15** | `Committed` |

### 修法

让**所有操作**用同一条规则取主键：按目标主键列名逐列提取，再对同一组值取同一个哈希。

```scala
private def primaryKeyValues(event: PlannedEvent, target: TargetTable): Vector[BoundValue] =
  event match {
    case Upsert(values) => target.primaryKeys.map(pk => values.collectFirst { ... }.getOrElse(throw ...))
    case Delete(keys)   => keys            // 已按 target.primaryKeys 对齐，并校验长度
  }
```

**顺带修掉同一缺陷的下一层。** `BoundValue` 是 case class 层级，但 `BinaryValue` 包的是
`Array[Byte]`，它的 `hashCode` 是**身份哈希**：内容相同的两个数组会算出不同的桶。所以哈希不直接
取 `BoundValue.hashCode`，而是先渲染成规范字符串（二进制按十六进制展开）。否则二进制主键会以完全
相同的方式再错一次。

## 3. 回归用例：五个，全部在旧代码上失败

`ApplyParallelismCorrectnessSpec`（H2）。

| 用例 | 旧代码失败信息 | 断言的性质 |
| :--- | :--- | :--- |
| 全部桶在写入前失败 | `32 was not equal to 0`（账本 32、表 0） | 失败时账本与数据都不可见；干净重试写满 32；再次重放保持 32 且报 `AlreadyCommitted` |
| 部分桶已提交后失败 | `32 was not equal to 17`（账本超前） | 已提交的部分恰是账本记录的部分；重试补齐到 32 |
| 同键插入+删除（并行 4） | 残留 `13` 行 | 目标为空 |
| 复合主键 | 残留 `21` 行 | 目标为空 |
| 单路 vs 四路同一输入 | `24 vs 27` | 并行度不可从结果中观察出来 |

**为什么必须验证「在旧代码上失败」：**本次工作已经出现过两次「测试写好了、但守的是错的行为」。
一个只在修复后通过的用例，无法区分「修复生效」和「用例本来就不测这个」。

顺带记录一个测试装置陷阱：`beforeTargetWrite` 在一个分片批次里会被调用**两次**——
一次在主连接的批次序言（在任何认领之前），一次在每个桶的事务内。我第一版注入打在序言上，
在认领之前就同步抛出，于是「验证」的是序言而不是接缝。现在第一调用被消费为序言，只对桶注入。

## 4. 与论文核心主张的关系

论文把「业务 DML 与组账本摘要在同一个 InnoDB 本地事务里提交」作为幂等与崩溃恢复的基础。
这两个缺陷说明该主张**在并行分支上曾经不成立**：

- ①破坏了原子性的边界（账本与业务行跨事务）；
- ②破坏了「同一行的事件串行处理」这一隐含前提（同键被拆到并发桶）。

两者都只在 `applyParallelism > 1` 时可达。出厂配置是 `K = 4` 且 `subSpanK > 1` 时
`applyParallelism` 被强制为 `1`，所以**既有实验数据不受影响**——这与审查方的判断一致：
本次复现不能推断已有测量已失真。

论文相应章节需要加一句限定：该原子性主张的适用范围是**单连接路径**；
分片路径的原子性在 2026-12-10 之后才成立，且此前从未被执行过。

## 5. 未修（本次范围外，已确认存在）

| 项 | 状态 |
| :--- | :--- |
| 多位 `BIT(n)` 被读成布尔 | **已确认**（`BootstrapRowCodec` 与 `LiveXorHashVerifier` 都是 `Types.BOOLEAN \| Types.BIT => getBoolean`）。H2 的 `BIT` 是 `BOOLEAN` 别名，验不出真值，**必须有真 MySQL** |
| PostgreSQL 短表名路由 / 回退模式漏 `TRUNCATE` | 未改 |
| 单主机部署（两个角色都在 `xjw`） | 未改（部署决策，非代码） |
| 压测护栏 | **已修**：样本不足返回非 0、每 rep 校验目标内容、滚动策略快照并恢复 |
