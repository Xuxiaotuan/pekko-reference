---
title: "同一处代码，我修错了两次：reconcile 窗口的队头阻塞"
subtitle: "2026-12-10 · `bench-113` 是回归，`bench-114` 才修对"
date: 2026-12-10
tags: [defect, capture, reconcile, head-of-line, regression, self-correction]
---

# 同一处代码，我修错了两次

## 1. 事情经过

`reconcile` 的 tick 是 capture 侧订阅的唯一生产者。它的两个属性在这一晚被连续破坏两次：

| 版本 | 状态 | 症状 |
| :--- | :--- | :--- |
| `bench-112` | 无 `LIMIT`、无排序优先级 | 一次 tick 处理 `10,412` 行、跑 **`128 s`**（`runningForMs=127993`），期间所有心跳 tick 被丢弃 |
| **`bench-113`** | 我加了 `LIMIT 256` + 状态优先排序 + **截断时保持水位** | **`backlogPasses=6651`**，同一批 `256` 行被反复处理，新表永远轮不到 |
| `bench-114` | `LIMIT 256` + **`OFFSET` 轮转** + `ORDER BY updated_at, task_id` | 每行在 `64` 个 tick 内必被访问 |

## 2. `bench-113` 的错误推理

我当时的注释写的是：

> 「截断时不推水位，下一次 tick 会从同一位置开始，**并且仍然能推进**，
> 因为这一轮处理过的行的 `state` 或投影已经被写入；推水位才会静默跳过剩余行。」

这句话有两个前提，**两个都不成立**：

1. **「处理过的行会被写入，所以下一次不会再选中它」** —— 错。被处理的 `QUEUED` 行**状态没有变化**
   （它仍在等 capture 侧建订阅），所以下一个 tick 的 `WHERE` 仍然选中它。
2. **「水位是限制范围的手段」** —— 错。那条 SQL 里有
   `OR state IN ('QUEUED','B_PENDING','CANCELING')`，**这几类行完全无视水位**。
   所以「保持水位」对它们没有任何作用，唯一的效果是让 `updated_at` 那一支也停在原地。

结果是一个**完美的队头阻塞**：`256` 行永远被选中、永远处理、永远不消失，
而排在它们后面的新表**一次都没被看到**。

## 3. 诊断器早就说了，是我没读

`bench-113` 的 WARN 是：

```text
CDC capture reconcile batch was full capture=primary processed=256 backlogPasses=6651
  - watermark held so the remaining rows are retried next tick
```

`backlogPasses = 6651` 单调增长。我当时把它读成「批次满，说明有积压，正在处理」——
**「正在处理」和「没有前进」在日志上的区别，就是 `backlogPasses` 是否收敛。**

这是我这一晚第二次犯同一类错误：**诊断器把证伪摆在我面前，我按预期去读它。**
（第一次是 `runningForMs=127993` 出现时，我把它当成"已登记"而不是"必须修"。）

## 4. 正确解法：轮转，而不是保持

```sql
ORDER BY updated_at ASC, task_id ASC LIMIT ? OFFSET ?
```

- `ORDER BY updated_at, task_id`：**确定性**。`OFFSET` 配非确定排序会同时跳过某些行、重复另一些行。
  用 `updated_at` 与主键组成全序，才能保证「第 N 个窗口」的边界是稳定的。
- `OFFSET = floorMod(tick, WindowSlots) × ReconcileBatchSize`，`WindowSlots = 64`，即最多覆盖
  `64 × 256 = 16,384` 行。**无论前面有多少行卡住，任何一行都会在 `64` 个 tick 内被访问到。**
- 水位**无条件推进**：覆盖性由 `OFFSET` 保证，不再依赖「保持水位」这个错误机制。

代价是 `WindowSlots` 定义了延迟上界：`64` 个 tick × 心跳 `1.5 s ≈ 96 s`。
这是一个**明确的、可写进文档的上界**，而不是「希望能推进会」。

## 5. 测试

`ReconcileBatchBoundSpec` 9 条，其中三条直接针对这次错误：

| 断言 | 防的是什么 |
| :--- | :--- |
| 必须有 `OFFSET ?` 且绑定 `windowOffset(tick)` | 固定窗口的队头阻塞 |
| 源码中**不得**再出现 `watermark held so the remaining rows are retried next tick` | 那条注释本身就是错误推理的化石，留着会误导下一个人 |
| `lastReconciledUpdatedAt.put` **不得**出现在 `if (truncated)` 分支内 | 水位必须在截断时也推进 |
| `windowOffset` 在一个周期内遍历全部 `64` 个槽位且回绕 | 覆盖性是算术性质，可以纯函数验证 |
| `64 × 1500 ms ≤ 180 s` | 延迟上界是有意的 |

其中「不得再出现那条注释」是我特意加的：**注释会以代码的可信度被相信**，
一条写错的注释比没有注释更危险。

## 6. 方法与代价

| 项 | 数字 |
| :--- | :--- |
| 因 `bench-113` 回归而作废的测量 | `K=1` 与 `K=8` 各 `3` 次（`p2_ktput.py`），共 `6` 次运行、约 `20` 分钟 |
| 定位耗时 | 从「`K=1` 三次全 `never reached STREAMING`」到找到 `backlogPasses=6651` 约 `2` 分钟（因为 WARN 已经存在） |
| 修复 + 测试 + 部署 | 约 `25` 分钟 |
| 全仓测试 | `331` 条通过（`1 + 109 + 85 + 136`） |

**`K=4` 的 `1,423 rows/s` 与 `3.05` 写放大未受影响**：它们跑在 `bench-112` 上，
早于 `bench-113` 的回归，因此仍然有效。这一点必须写清，否则读者会以为那批数据也作废了。

## 7. 判据（这一次是可操作的）

> **如果一个计数器的值单调增长而系统声称"正在处理"，那它不是在处理，是没有前进。**
>
> 具体的：`backlogPasses` 应当收敛（积压排空后回到 `0`）；`runningForMs` 应当回到毫秒级。
> 两者任一不收敛，就是缺陷，不是负载。
