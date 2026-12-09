---
title: "reconcile tick 的工作量必须是有界的：10,412 次取消如何让新表一张都起不来"
subtitle: "2026-12-10 · 我上一条只让它可观测，这一条才是修它"
date: 2026-12-10
tags: [defect, capture, reconcile, liveness, backpressure, batch]
---

# reconcile tick 的工作量必须是有界的

## 1. 现象：五张表注册成功，一张都没动

K 通道扫描的 `K=1` 轮次连续 5 次得到同样的结果：

```text
########## rep 1/5 ##########
  seeded 128000 rows
  registered (created=1)
  rep 1: {'first_row_s': None, 'rows_complete_s': None, 'to_streaming_s': None}
```

注册返回 `created=1`，说明任务受理成功；但目标表**一行数据都没有**。
worker 日志里 `Bootstrap starting` **一次都没出现**——不是启动失败，是**从未被启动**。

查存储：

```text
bench_p2k1_r1   CANCELED   capture_readiness=CAPTURE_STOPPED
```

而同一时刻 capture 自己报：`{"readiness":"ADMISSION_READY","runtimeHealth":"HEALTHY"}`。

## 2. 上一轮加的诊断把它指出来了

`ReconcileGate`（`334a4a8`）本来就是为「tick 卡住但没有任何输出」写的。这次它直接给出了答案：

```text
04:19:39 WARN CDC capture reconcile appears wedged capture=primary
         runningForMs=127993 warnings=196
         - ticks are being dropped until it returns; subscriptions stay QUEUED
```

**一次 tick 跑了 128 秒**，`04:17 → 05:09` 整个 `K=1` 轮次都在这个窗口里，
所以这个轮次的每一张表都没有被 reconcile 到，也就永远不会订阅成功。

上一轮我明确写了这条是「已登记、未修」。这一轮它变成了实际测量数据的阻塞点，所以必须修。

## 3. 根因有两层，都在同一条 SQL 里

```sql
SELECT task_id, table_name, ... FROM pekko_cdc_capture_subscription_v1
WHERE capture_id=? AND (updated_at >= ? OR state IN ('QUEUED','B_PENDING','CANCELING')
      OR (desired_state='CANCELED' AND capture_readiness IN ('CAPTURE_READY','B_PENDING')))
ORDER BY CASE WHEN desired_state='CANCELED' OR state='CANCELED' THEN 0 ELSE 1 END, updated_at ASC
```

### 层一：没有 `LIMIT`，所以一次 tick 的成本是 `O(backlog)`

循环体对每一行做「store 读 + 投影写」，即每行至少两次 JDBC 往返。
我自己在前一步把 `10,412` 张任务直接 `UPDATE` 成 `CANCELED`，
于是一个 tick 要处理 `10,412` 行 → 实测 `128 s`。

这个 tick 跑在 **domain heartbeat** 上，而 `ReconcileGate` 在它不返回期间会丢弃所有后续 tick。
于是「慢」直接变成了「停摆」。

### 层二：`ORDER BY` 把取消排在最前，所以新表被饿死

即使有 `LIMIT`，原来的排序也会先走完所有 `CANCELED` 行。
`10,412` 条取消排在新提交的 5 张表**前面**，那么每个 tick 的处理预算全部花在取消上，
新表永远轮不到。**这一层是本次失败的直接原因**，而且它与「慢不慢」无关——
即使 tick 快 10 倍，`10,412 > LIMIT` 仍然会挡住。

## 4. 修法：有界 + 待处理优先 + 水位只在排空时推进

| 项 | 改动 |
| :--- | :--- |
| 单 tick 上限 | `LIMIT ?` 绑定 `ReconcileBatchSize = 256` |
| 排序 | `CASE WHEN state IN ('QUEUED','B_PENDING') THEN 0 WHEN state='CANCELING' THEN 1 ELSE 2 END` —— **待处理在最前，取消在最后** |
| 水位 | 只有**未截断**时才推进 `lastReconciledUpdatedAt`；截断时保持原值，让剩余行在下一个 tick 重新被看到 |
| 可见性 | 每 10 个截断 tick 打一条 WARN，写明 `processed` 与 `backlogPasses` |

「截断时不推水位」是关键的正确性点：如果推了，下一次 tick 就从更晚的位置开始，
**剩余行会被静默跳过**。而保持水位不会死循环，因为这一轮处理过的行的 `state`/投影已被写入，
下一轮对它们是廉价的空操作，且会继续向后推进。

代价是有界且可预期的：`10,000` 条积压按 `256/tick`、心跳 `1.5 s` 排空约 **40 个 tick ≈ 1 分钟**，
期间每张表最多等一轮，而不是整体停摆。

## 5. 测试

`ReconcileBatchBoundSpec` 4 条，直接断言那条 SQL 的形状（因为这两处错误都不是类型错误，
编译器不会管）：

- 必须有 `LIMIT ?` 且绑定 `ReconcileBatchSize`；
- 排序必须把 `QUEUED`/`B_PENDING` 放 `0`，取消放最后，且**不得**再出现
  `desired_state='CANCELED' OR state='CANCELED' THEN 0` 这一旧表达式；
- 必须有 `truncated` 判定与「水位保持」的分支；
- `ReconcileBatchSize` 落在 `(0, 1024]`。

全仓 `326` 条测试通过（`1 + 104 + 85 + 136`）。

## 6. 这一轮的方法学教训

**「让它可观测」与「修好它」是两件事，而前者会被误当成后者。**
上一轮我把这个 tick 的卡死变成了有 WARN 的事件，就在文档里写「已登记、未修」，
语气上很像已经处理完了。实际上它仍然是 P0：只要它一发生，整个 capture 侧订阅就停了。
这一轮它让五轮测量全部作废，才被真正修掉。

判据应该是：**如果我只能改一行日志，这个缺陷会不会仍然让用户受损？**
会——那就还没修。
