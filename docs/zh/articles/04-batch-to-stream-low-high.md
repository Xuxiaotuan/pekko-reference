# Pekko CDC（四）：一张新表怎样从快照切入实时流

作者：xuyinyin

[系列导读](README.md) · [第一篇：一条 Binlog，怎样服务多表](01-why-pekko-for-resident-cdc.md) · [第二篇：一条变更的旅程](02-source-and-recovery-contract.md) · [第三篇：提交结果未知时如何恢复](03-real-mysql-journal-failure.md) · [第五篇：和 Flink CDC 的取舍](05-pekko-vs-flink-cdc.md)

`orders_06` 已经开始被业务修改。现在要把它的历史行搬到目标端，同时接住扫描期间的增删改。如果先扫表、扫完再读取 Binlog 位点，两者之间会有一个空隙：某次提交可能既不在快照读视图里，也早于增量起点，最终永远漏掉。

因此初始化要定义两个边界：捕获从哪一刻开始 `B`，以及本次快照最终要追平到哪一刻 `F`。本文先从一个跨连接分页反例说明为什么需要 `B`，再推导并行扫描如何借助 `(B,F]` 收敛。

## 分页游标并不保存读视图

考虑字符串主键 `ord-050`、`ord-100`、`ord-300`。旧连接先开启一致性快照。此后业务插入 `ord-050`；旧连接看不到新行，却扫到 `ord-100` 并保存该键作为游标。进程崩溃后，新连接开启新的读视图，从 `id > 'ord-100'` 继续，`ord-050` 仍然被排除。

```sql
-- 旧连接的视图看不到稍后插入的 ord-050
START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;
SELECT id FROM orders ORDER BY id LIMIT 1; -- ord-100，保存 cursor

-- 重启后开新事务，跨视图沿旧 cursor 续扫
SELECT id FROM orders WHERE id > 'ord-100' ORDER BY id LIMIT 1;
-- ord-300；ord-050 被永久跳过
```

游标保存的是键的位置，不是 InnoDB 的历史 ReadView。项目的规则因此是：在任何扫描连接启动前，先让订阅起点 `B` 闭合；源端后续变更写入 `L`，扫描完成后再回放补齐。每个短窗口使用自己的 `CONSISTENT SNAPSHOT` 并在读取结束后关闭，不把长时间 ReadView 留在源库。

复合主键也必须按完整字典序处理。`(tenant_id, order_id) > (?, ?)` 与相同顺序的 `ORDER BY` 对齐；拆成两个互不关联的 `>` 条件会漏掉同一租户下的后续订单。具体查询规划见 [`BootstrapSnapshot`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala)。

## 两条路径：封存窗口，或最终追到 F

项目有两种初始化路径。保守的 LOW/HIGH 窗口路径逐段封存输入和结果：

```text
LOW_i 闭合
   │
   ├─ 短读事务扫描窗口 W_i，形成 RAW 页
   │
HIGH_i 闭合
   │
   ├─ 读取该表的 L(LOW_i, HIGH_i]
   ├─ 按键折叠：删除旧值、应用新镜像
   └─ 写 FINAL 页摘要和应用进度
```

每个窗口都有边界、日志输入和输出摘要。失败时，已封存页可以复用并继续应用；代价是要在状态库暂存和校验中间页，并为窗口建立两侧围栏。

快速路径则把主键范围切成多个分片，由 Worker 并行建立短读视图并直接写目标端。因为每个分片读取的时刻不同，基线完成时目标表可能混合不同时刻的值。它必须先闭合 `F`，再从 `B` 开始按序回放整段 `(B,F]`（针对经一致性快照确认 `0` 行的空表，运行时支持 `F = B` 零 Binlog 往返直通切流，非空表严格禁止跳过；多表批量上线则支持 `F_BATCH` 单控制行批量闭合终点围栏）：

```mermaid
sequenceDiagram
  participant S as 源 MySQL
  participant L as 共享日志
  participant W1 as 快照分片 1
  participant W2 as 快照分片 2
  participant T as 受控目标
  S->>L: 闭合订阅起点 B
  W1->>S: 读范围 A 的一致性快照
  S->>L: 记录 B 之后的行变更
  W2->>S: 读范围 B 的另一读视图
  W1->>T: 写基线页
  W2->>T: 写基线页
  S->>L: 闭合终点 F
  L->>T: 按顺序回放 (B,F]
  Note over T: 验证并切入 STREAMING
```

## `(B,F]` 如何覆盖分片间的时间差

对任意主键 `k`，分成两种情况：

- 若 `(B,F]` 内没有 `k` 的变更，扫描范围中读到的基线值应仍是 `F` 时刻的值。
- 若有变更，完整 `after` 镜像会把目标行重置为该时刻的全部列值；依源顺序应用后，最后一条镜像给出 `F` 前最终值。若最后一项是删除，目标键也被删除。

例如基线分片读到了 `v0`，期间发生 `v0 → v1 → v2`。回放先写 `v1` 再写 `v2`，最后结果不依赖分片最初读到 `v0` 还是 `v1`。快照期间新建的键由创建镜像补上。

这证明的是**在一组前提下达到 F 时刻最终表状态**，而不是扫描期间业务始终能观察到一个一致目标快照。前提包括：`B` 前置闭合；日志连续覆盖到 `F`；扫描覆盖全部键范围；事件镜像足以重建整行；回放顺序正确；目标写入语义与键模型兼容；Schema 能正确解释每个事件。

尤其要留意二级唯一键。按主键而言，最终状态可能完全正确，但中间 SQL 仍可能冲突：假设快照先写入新键 `(id=2,email='a')`，回放较早的旧镜像时又尝试写入 `(id=1,email='a')`，数据库会在释放旧唯一值前拒绝写入。串行回放并不能自动解决这个冲突。目标表要么满足证明所需的写入语义，要么实现针对唯一键的因果协调；否则就不能仅凭最终状态代数宣称 SQL 路径正确。

## Schema 版本也是流边界

若源表在扫描或实时消费中执行 `ALTER TABLE ADD COLUMN`，旧事件和新事件需要不同的列定义。Capture 给事件组记录 `schemaId`；读取端在版本变化处切开批次；Worker 先提交旧版本批次，再执行允许的 Schema 演进，然后提交新版本数据。删列、缩窄类型和不兼容变更不能视为安全加列。

快照期间的 DDL 还可能使 MySQL 返回 `ER_TABLE_DEF_CHANGED (1412)`。这说明当前短读事务不能继续使用原表定义。Worker 关闭失败事务并按策略重扫当前切片，其余已成功切片保持已完成；稍后通过 `B` 到 `F` 的回放处理变更。捕获边界、切片重试和 Schema 版本三者缺一不可。实现见 [`BootstrapSnapshotStrategy`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala) 和 [`OnlineDdlTableGraphEvolver`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala)。

## 性能数字不替代正确性条件

2026 年 12 月 12 日的同节点部署测量中，128,000 行从提交到目标齐行，Pekko CDC 六次中位为 **3.582 秒**，Flink CDC 并行度 4 三次中位为 **12.788 秒**。两边每 Pod 限额相同，但 Pekko 部署总资源多一个 CPU 和 1 GiB 内存。计时包含受理、快照与进入实时的过程，所以这代表这次部署的端到端建流时间，不是纯扫描吞吐或普遍加速比。随后在 12 月 13 至 14 日的多表规模验收中，独立捕获域完成了 **10,000 张非空表**分批冷启动进入 `STREAMING`，并与原域新代恢复后的 **9,996 张在线表**（合计 **19,996 对表**）逐表按独立围栏切点完成 `/verify` 行数与摘要零差异对账。样本范围、负面结果和环境细节见[论文重写定稿](../research/2026-12-06-pekko-cdc-sharded-actor-cdc-paper-rewrite.md)、[12 月 12 日验证记录](../research/2026-12-12-pekko-cdc-correctness-validation.md)与[性能档案](../research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)。

本篇的结论可以压成一个顺序：闭合 `B`，建立基线，闭合 `F`，顺序回放并验证，然后才进入 `STREAMING`。下一篇把这套按表生命周期和 Flink CDC 的作业级状态协调放到同一张比较图里。