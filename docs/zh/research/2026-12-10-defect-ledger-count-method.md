---
title: "账本行数不是「行数」：一次 0.917 的结构量异常，原因未定"
subtitle: "2026-12-10 · 一个原本被当作「可精确计数」的判据，本身有问题"
date: 2026-12-10
tags: [defect, ledger, measurement, structural-quantity, open]
---

# 账本行数不是「行数」：一次 0.917 的结构量异常，原因未定

## 1. 我此前的主张

本文多次用过这样一句话：

> `pekko_sync_cdc_group_ledger` 的行数是**结构量**，可以精确计数：
> 每一条业务行对应恰好 `1.000` 条账本行，`6,000 / 6,000`。

这个主张在 6 次运行里都成立（`1.000`；`6,000/6,000`）。本轮第 7 次运行出现了 `0.9167`：

```text
rep 1  rows 6000  ledger 6000  per_row 1.0000   table bench_k4_110917_r1
rep 2  rows None  ledger None  per_row None     err never_streaming
rep 3  rows 6000  ledger 5500  per_row 0.9167   table bench_k4_110917_r3
```

**少 500 条。** 而目标镜像那一侧是完整的：

```sql
SELECT COUNT(*) FROM bench_k4_110917_r3_mirror;   -- 11,000 = 5,000 seed + 6,000 burst
```

也就是说：**6,000 行业务数据全部落库，但账本只增加了 5,500 行。**
如果这个读数是真实的，就意味着有 500 条业务变更在**没有存证**的情况下生效了——这是本文
「同事务写账本、靠账本判重」这一核心不变量的直接反例。因此它必须被查清，或被明确标为未查清。

## 2. 为什么这个读数可能本身就不可信

`p2_ktput.py` 的取数方式是**全局净增量**：

```python
ledger_before = SELECT COUNT(*) FROM pekko_sync_cdc_group_ledger
... burst ...
ledger_after  = SELECT COUNT(*) FROM pekko_sync_cdc_group_ledger
ledger_rows_added = ledger_after - ledger_before
```

而 `pekko_sync_cdc_group_ledger` 的表结构只有三列：

```text
group_id, evidence, committed_at
```

**没有 `table_name`。** 于是：

1. 无法把账本行归因到某一张表或某一次 burst；
2. 净增量 = 插入 − 删除，任何并发删除都会让这个数**偏小**；
3. 因此 `per_row = 1.000` 成立的前提是「该窗口内没有任何删除」——这是一个**未声明的假设**，
   不是结构性质的证明。

这条与本文其它「结构量」的性质不同。例如实例级 `Innodb_rows_inserted` 是单调查计数器，
净增量就是插入量；而 `COUNT(*)` 的差分不是。**我把一个差分当成了计数。**

## 3. 已排除与已证实

### 3.1 决定性证据：保留边界就在 60 分钟

```sql
SELECT MIN(committed_at), MAX(committed_at), COUNT(*),
       TIMESTAMPDIFF(MINUTE, MIN(committed_at), NOW()) AS oldest_min
FROM pekko_sync_cdc_group_ledger;
-- 2026-12-10 02:22:14  |  2026-12-10 03:22:19  |  105,400  |  oldest_min = 60
```

`oldest_min` **恰好等于 60**，而 `ledger-retention-minutes = 60`。这不是巧合：它证明
**保留机制在持续地把超过 60 分钟的行删掉**，并且删除是成批的（保留 tick 每 `30 s` 跑一次）。

账本表未分区：

```sql
SELECT PARTITION_NAME FROM information_schema.PARTITIONS
WHERE TABLE_NAME='pekko_sync_cdc_group_ledger' AND TABLE_SCHEMA=...;
-- NULL  (unpartitioned)
```

所以没有「`DROP PARTITION` 绕过行计数」这条路径；删除就是真实的行删除。

于是净增量恒等式成立：

```text
COUNT(*) 差分 = 本窗口插入 − 本窗口删除（删的是 60 分钟前的旧行，与本次 burst 无关）
```

`0.9167`（少 `500`）与 `0.5667`（少 `2,600`）因此都是**探针缺陷**：一次成批 trim 恰好落在
burst 窗口内，就会把净增量拉低相应行数。前 `6` 次恰好 `1.000`，是因为那些窗口里没有 trim 落地。

### 3.2 逐条排除

| 假设 | 检验 | 结论 |
| :--- | :--- | :--- |
| 账本分区 `DROP PARTITION`（不计数） | `information_schema.PARTITIONS` → `NULL`，表未分区 | **排除** |
| 目标端丢行 | `bench_k4_110917_r3_mirror` = `11,000`，恰为 seed + burst | **排除** |
| 表名冲突（同名表的历史任务） | 表名带 `run_tag`（`110917` / `111616`），每 rep 唯一 | **排除** |
| 行数被重复计数 | `rows = txns × rows_per_tx = 60 × 100` | **排除** |
| 保留策略在窗口内删旧行 | 保留边界恰好 `60` 分钟；`105,400` 行存量足够供成批删除 | **已证实（净增量偏差）** |

`cdc_ledger_trim_deleted_total = 0` **不能**用作反证：该计数器随 Pod 重启归零，
而扫描脚本每臂都重启 worker，所以「0」只覆盖重启之后。
**一个随进程重启归零的计数器，不能用来证明「某段时间里没发生」。**

## 4. 结论：探针错，产品目前未被冤枉，但结论仍不可引用

两条路已分开：

| 问题 | 结论 |
| :--- | :--- |
| 「业务行生效但无账本存证」这一严重懷疑 | **不成立**。短少行数可由同窗口的成批 trim 完整解释；镜像行数也对 |
| 「账本行数可作为结构量计数」这一方法主张 | **不成立**。它是 `COUNT(*)` 净增量，不是插入计数 |

因此仍需执行的动作是：

1. **撤回无条件表述。** 「账本恰 `1.000` 行/行」改为「`6` 次观测为 `1.000`，另 `2` 次为 `0.9167` 与 `0.5667`
   （同窗口成批 trim 造成的净增量偏差）」。
2. 「`K` 通道不是靠重复写换吞吐」这一论点改由实例级 `Innodb_rows_inserted + updated` 支撑：
   它是**单调递增计数器**，净增量就是插入量，不受删除干扰；实测 `3.05 ~ 3.06` 行/业务行，
   与 `K` 无关。这个证据本身仍然成立。
3. **正确的账本计数法（未改代码，已写入待办）**：按 `committed_at` 窗口计数，
   即 `COUNT(*) WHERE committed_at >= <burst_start>`，并在**同一窗口**同时取
   `cdc_ledger_trim_deleted_total` 的增量，二者之和即为插入量。
   更彻底的做法是给账本行加一张表归属（现在只有 `group_id / evidence / committed_at`，无法归因到表）。

## 5. 这一条的真正教训

这与今天其它几条缺陷是**同一类错误的两个方向**：

| 方向 | 例子 |
| :--- | :--- |
| 把**瞬态**当成永久失败 | 准入耗尽被分类成 `unclassified_failure` |
| 把**永久失败**当成无限瞬态 | 集群发现不对称、协调者永久缺失 |
| 把**采样量**当成结构量 | 本轮：`COUNT(*)` 差分被当成插入量 |

第三类最危险，因为它不产生任何异常信号。前两类至少还有 `PAUSED`、还有 `queued` 不动；
而一个被误标为「结构量」的采样量会安静地进入论文的论证链，并在下一次运行时反咬一口。

这条还额外展示了另一件事：**它是在第 `7` 次运行才暴露的。**前 `6` 次全部 `1.000`，
如果我只跑 `3` 次就收工，这个错误的测法会一直坐在论文里。重复次数不只是为了区间，
也是为了让「一个尚未被想到的干扰项」有机会出现。
