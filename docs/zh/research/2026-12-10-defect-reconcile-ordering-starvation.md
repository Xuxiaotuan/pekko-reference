---
title: "轮转保证了「总会轮到」，却没保证「多久轮到」"
subtitle: "2026-12-10 · 新表在 449 条终态行后面排队 69 秒，而 Worker 只等 42 秒"
date: 2026-12-10
tags: [defect, capture, reconcile, ordering, latency, backpressure]
---

# 轮转保证了「总会轮到」，却没保证「多久轮到」

## 1. 现象

一张刚提交的表在 `CAPTURE_READY` 与 `PAUSED` 之间反复失手：

```text
10:42:15.500  Bootstrap starting taskId=6b5d8055bec2 table=bench_k1_104055_r2 initialPhase=QUEUED
10:42:57.833  CDC event=RECOVERY_EXHAUSTED attempts=8 budget=8 reason=capture_not_ready
10:42:57.855  Bootstrap halted ... code=automatic_recovery_exhausted detail=capture_not_ready
10:43:24.782  （订阅行才变成 CAPTURE_READY —— 比表被暂停晚了 26.5 秒）
```

两边各自的数字都对：

| 一侧 | 额度 | 实测 |
| :--- | :--- | :--- |
| Worker 等待预算 | `8` 次退避 ≈ `42.3 s` | `10:42:15.5 → 10:42:57.8` |
| Capture 创建订阅耗时 | 无显式预算 | `10:42:15.5 → 10:43:24.8` ≈ **`69 s`** |

**`69 s > 42 s`。** 所以这不是「capture 坏了」，而是两边的独立超时彼此不知情：
capture 正常地排着队，worker 正常地等着，然后正常地放弃。

这是同一张表的第三次同类失败（`bench_k4_102433_r2`、`bench_k1_103142_r2`、
`bench_k1_104055_r2`）。前两次的诊断被覆盖，只看到 `PAUSED`；这一次诊断留下来了，
于是「为什么」第一次变得可读。

## 2. 根因：新行的时间戳最新，于是排在最后

`CaptureSubscriptionReconciler.reconcileSubscriptions` 的查询：

```sql
SELECT ... FROM pekko_cdc_capture_subscription_v1
WHERE capture_id=? AND (updated_at>=? OR state IN ('QUEUED','B_PENDING','CANCELING')
      OR (desired_state='CANCELED' AND capture_readiness IN ('CAPTURE_READY','B_PENDING')))
ORDER BY updated_at ASC, task_id ASC LIMIT ? OFFSET ?
```

这段查询此前已经修过两次，两条性质都是对的：

| 性质 | 为什么必须有 |
| :--- | :--- |
| `LIMIT`（`256`） | 没有它时一个 tick 是 `O(backlog)`，实测 `runningForMs=127993` |
| `OFFSET` 轮转（`64` 槽） | 固定窗口会让卡住的行永久堵住后面，实测 `backlogPasses=6651` |

但它还缺第三条，而且是同一个查询的第三种失败方向：

> **轮转只保证「在 `64` 个 tick 内被访问到」，不保证「尽快被访问到」。**

而 `ORDER BY updated_at ASC` 把**最新**的行放在**最后**。一张刚提交的订阅行时间戳最新，
于是它排在队尾：当时队列里有 `449` 条 `CAPTURE_STOPPED` + `31` 条 `CANCELED`，
新行位于约第 `480` 位；批大小 `256`、`64` 个偏移槽，它只在 `OFFSET = 0` 那一个槽里可见。

```text
可见概率 = 1 / 64 个 tick
一个 tick ≈ 1.5 s（域心跳）
最坏等待 ≈ 63 × 1.5 s ≈ 94 s
```

**实测 `69 s`，落在 `[0, 94]` 内。** 这不是拟合，是同一套算术给出的上界。

## 3. 第一个修复（已撤回）：把需要动作的行排到前面

```sql
ORDER BY CASE WHEN state IN ('QUEUED','B_PENDING','CANCELING') THEN 0
              WHEN desired_state='CANCELED' AND capture_readiness IN ('CAPTURE_READY','B_PENDING') THEN 1
              ELSE 2 END ASC,
         updated_at ASC, task_id ASC
LIMIT ? OFFSET ?
```

推理看起来没问题：新行是 `QUEUED`，落第 `0` 组，第 `0` 组很小，于是下一个 tick 就轮到它。

**这个修复是错的，已撤回。原因很直接：`OFFSET` 跳过的是「排序后结果集的前 N 行」。**
把需要动作的行排到最前面，等于让每一个 `OFFSET > 0` 的 tick **正好跳过**那些绝不能被跳过的行。
轮转与优先级在同一份 `ORDER BY` 里互相打架。

这也解释了为什么它看不出效果：部署该版本后，同一张新表仍然在 `QUEUED` 上停留数十秒。
一个让重要行更容易被跳过的「修复」，比不修更糟。

> 方法学教训：我先把「新行排在最后」当成了根因，写下了 `3` 段自洽的推理与一个看起来很优雅的
> `CASE`，然后才去问「这个查询到底返回了什么」。直接跑一次带 `OFFSET 0` 的原查询、
> 并把 487 行按分支计数（`wm=199 / queued=1 / cancel=0`），五分钟就能看出排序不是矛盾点。

## 3b. 真正的成本：每行两次 store 读 + 每次发布一条新连接

把 tick 本身测出数字之后，问题就变了：

```text
CDC capture reconcile coalesced capture=primary runningForMs=6976 droppedSoFar=51
```

一个 tick 耗 `6976 ms`，而心跳是 `1.5 s`，于是 `51` 个 tick 被合并丢弃。慢在哪里：

| 位置 | 代价 |
| :--- | :--- |
| 循环体每行一次 `entry.store.subscription(requestId)` | 一次 store 读 |
| 循环尾再一次 `entry.store.subscription(requestId)` | **同一次读做了两次** |
| `publishSubscription` | **每调用一次就 `openControl()` 开一条新连接** |

而一个 tick 返回约 `199` 行（`wm` 分支），其中绝大多数是**已经落定的终态行**——它们的
`state` 与 `capture_readiness` 都已经等于订阅状态，`UPDATE` 的 `WHERE` 子句本来就会跳过它们。
也就是说：每 tick 花 `199` 次连接开关 + `199` 次空写，做了一件什么也没改变的事。

修复（两处，小且安全）：

1. **复用 `current`**，不再对同一行读两次 store。
2. **发布前先比较**：`SELECT` 多取一列 `capture_readiness`，若
   `subscription.status == phase && subscription.status == readiness` 则完全跳过 `publishSubscription`。
   正确的依据是：该 `UPDATE` 的 `WHERE` 子句本就要求至少有一列不同，所以跳过与不跳过的**写入效果相同**，
   差別只在于不再为了写个空而开连接。

**实测效果：**

| 指标 | 修复前 | 修复后 |
| :--- | ---: | ---: |
| tick 耗时 | `6,976 ms` | **`439 ms`** |
| 丢弃的 tick | `51` | `1` |

`15.9x`。这一条是**已验证**的：它直接对应上面的日志数字。

## 4. 为什么不能靠「把 worker 的等待预算调大」

那是最容易想到的「修复」，也是错的：

1. 它把因果倒置。问题不是 worker 等得不够久，是 capture 让一张新表排在 449 条死行后面。
   调大预算只是**掩盖**排序缺陷，并让每次真失败多花几倍时间。
2. 它没有上界。积压是用户行为（反复建表、取消），预算若跟着积压走，就永远不够。
3. 两侧独立超时本身就是缺陷类别。正确的表述是：
   **「capture 为一张新表创建订阅的耗时有上界」是一个必须由 capture 自己保证的性质**，
   而不是由调用方的耐心来兜底。

## 5. 测试

`ReconcileBatchBoundSpec` 增加一条并改写一条（该 spec 的既有做法就是断言它实际发出的 SQL）：

| 断言 | 保护的性质 |
| :--- | :--- |
| `ORDER BY updated_at ASC, task_id ASC` 仍是唯一稳定序 | 轮转的精确性 |
| 源码中**不得**出现 `ORDER BY CASE WHEN state IN` | 防止把「优先级 + OFFSET」的错标重新加回去 |

第二条是反向断言（`should not include`），写作形式与其它回归测试一致：记下「不可再回去的地方」而不是
只记「当前长什么样」。因为前者才是一个测试能长期起作用的原因。

**关于「我写的测试锁住了后来要改的行为」：**本轮曾先把 `CASE` 写进测试作为期望行为，撤回时又把这条断言改成
反向。问题不在断言本身，而在于**先写断言、后验证假设**——我把未经验证的排序当成了已经成立的结论。

## 6. 这一条补上了整条链的最后一块

把今天 ⑥⑦⑧ 的三条缺陷串起来看，它们恰好是同一个查询的三个方向：

| 版本 | 缺陷 | 症状 | 判据 |
| :--- | :--- | :--- | :--- |
| 无 `LIMIT` | 成本 `O(backlog)` | 一个 tick 跑 `128 s`，心跳全丢 | 单次 tick 耗时必须 `O(batch)` |
| 固定窗口 | HEAD 阻塞 | `backlogPasses=6651` 刷同一批 256 行 | 每行必须在有界 tick 内被访问 |
| 轮转 + `updated_at ASC` | 新行排在队尾 | 新表等 `69 s`，worker 只等 `42 s` 就放弃 | **需要动作的行不得排在只需重读的行之后** |

第三条最值得写进方法学，因为它不是「漏了一个条件」，而是**一个正确的机制在一个错误的维度上
被当成了充分条件**：轮转解决了「公平性（会不会轮到）」，我误以为它也解决了「及时性（多久轮到）」。
两者在 `LIMIT` 存在时是两个不同的问题。

## 7. 未验证与未修复

### 7.1 tick 在突发负载下仍然慢，且未修完

空闲时 `427 ms`，同一个镜像在扫描负载下测得 `17,504 ms`（`droppedSoFar` 从 `1` 升到 `101`）。
两者是同一修复的不同工况，不是矛盾：剩下的成本是**每行一次 store 读**，而突发写入在同一个 MySQL 实例上
与它争抢，单行读被拉到约 `88 ms`。窗口内约 `199` 行，于是 `199 × 88 ms ≈ 17.5 s`。

我评估过一个看起来安全的跳过方案，并**没有采纳**：

> 若 `desired=RUNNING` 且 `state=CAPTURE_READY` 且 `capture_readiness=CAPTURE_READY`，则跳过该行的 store 读。

看起来能省掉 `199` 次读中的几乎全部。但它不安全：`state` 是订阅状态的**投影**，
它只能证明「订阅曾经存在」，不能证明「现在仍然存在」。如果订阅行已被删除，
`current.isEmpty` 是唯一的重新订阅信号；跳过读取会静默地让恢复永不发生。
把一个低频但严重的错误换一点延迟，不划算。

**正确的修法是把这些读批量化**（窗口内一次 `WHERE task_id IN (...)` 取全部状态，而不是逐行 PK 读），
或者让 reconcile 不与 apply 共用同一个实例。两条都**未做**，已写入待办。

### 7.2 三臂扫描仍有 rep 失败（已记录，不当作性能结论）

在同一镜像上，每臂 `3` 个 rep 中仍有 `1` 个因 `capture_not_ready` 耗尽预算而 `PAUSED`。
因果链已完整掌握（新表建订阅耗时在这张部署上仍可能超过 worker 的 `42.3 s` 预算），
但**尚未把它消除**。因此本文中任何一臂的中位数都必须同时给出 `n` 与失败 rep 的位置，
不得把 `n=2` 的中位数当作 `n=3` 用。

### 7.3 `69 s` 是单次观测

不是区间。同一套算术给出的上界 `94 s` 是结构量，可以引用；具体耗时是采样量，
目前只有一个样本，所以只写「一次 `69 s`」。

### 7.4 终态行是否应该被扫描，是未解的设计问题

如果 `CAPTURE_STOPPED` / `CANCELED` 对 capture 已无动作可做，正确的做法是让查询根本不返回它们，
而不是只省开销。本文的优化只是「不再为它们开连接、不再为它们空写」。改 `WHERE` 需要先证明
「无动作可做」对所有终态都成立，**未做**。
