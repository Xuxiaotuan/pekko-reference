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

## 3. 已排除的解释

| 假设 | 检验 | 结论 |
| :--- | :--- | :--- |
| 账本保留策略（`ledger-retention-minutes = 60`）在窗口内裁掉了 500 行 | `cdc_ledger_trim_deleted_total` = `0`；worker 日志无 trim 记录 | **不能据此排除**：该计数器随 Pod 重启归零，而扫描脚本每臂都重启 worker，所以「0」只覆盖重启之后 |
| 目标端丢行 | `bench_k4_110917_r3_mirror` = `11,000`，恰为 seed + burst | 排除 |
| 表名冲突（同名表的历史任务） | 每次运行的表名带 `run_tag`（`110917`），且每 rep 唯一 | 排除 |
| 该 rep 的行数被重复计数 | `rows` 来自 `txns × rows_per_tx = 60 × 100`，与 burst 循环一致 | 排除 |

`trim_deleted_total` 归零这一点本身也值得记：**一个随进程重启归零的计数器，不能用来证明「某段时间里没发生」。**
要用它，就必须在窗口内不重启。

## 4. 现在的状态：未定，不写成已修

按本项目的判据，一个数字要么带证据，要么标未测。这一条属于**既不能确认也不能否认**：

- 若 `5,500` 是真实的净减少，那是**严重缺陷**（业务行生效但无账本存证）；
- 若它是并发删除造成的净增量偏差，那只是**探针缺陷**（结构量测法用错）；
- 我目前**没有**能区分这两者的证据。

因此本轮的处置是：

1. **撤回无条件表述。** 「账本恰 `1.000` 行/行」改为「`6` 次观测为 `1.000`，第 `7` 次为 `0.9167`（原因未定）」。
   任何依赖「结构精确」的论证（如「`K` 通道不是靠重复写换吞吐」）必须改为依赖
   `Innodb_rows_inserted` 这类单调查计数器，而不是账本行数差分。
2. **给出可判定的实验**（未做）：在**不重启**的窗口内，用
   `SELECT COUNT(*) ... WHERE committed_at >= <burst_start_epoch_ms>` 计数，
   并同时读取 `cdc_ledger_trim_deleted_total` 的同一窗口增量。若二者之和等于 `6,000`，则属净增量偏差；
   若不等，则是真实缺账，需按严重缺陷处理。
3. **记录探针缺陷**：`p2_ktput.py` / `p2_write_breakdown.py` 的 `group_ledger` 计数在
   retention 开启时**不是结构量**。修法是表格加一列 `table_name`（或按 `committed_at` 窗口计数），
   本轮未做。

## 5. 这一条的真正教训

这与今天其它几条缺陷是**同一类错误的两个方向**：

| 方向 | 例子 |
| :--- | :--- |
| 把**瞬态**当成永久失败 | 准入耗尽被分类成 `unclassified_failure` |
| 把**永久失败**当成无限瞬态 | 集群发现不对称、协调者永久缺失 |
| 把**采样量**当成结构量 | 本轮：`COUNT(*)` 差分被当成插入量 |

第三类最危险，因为它不产生任何异常信号。前两类至少还有 `PAUSED`、还有 `queued` 不动；
而一个被误标为「结构量」的采样量会安静地进入论文的论证链，并在下一次运行时反咬一口。
