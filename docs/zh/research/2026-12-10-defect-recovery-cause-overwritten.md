---
title: "修复把病因写成了自己：自动恢复耗尽后，诊断被自己的重试擦掉"
subtitle: "2026-12-10 · 一次「已修复」的回归，以及它为什么只在第二次耗尽时出现"
date: 2026-12-10
tags: [defect, recovery, diagnosis, classification, self-correction]
---

# 修复把病因写成了自己：自动恢复耗尽后，诊断被自己的重试擦掉

## 1. 现象

一张表停在 `PAUSED`，`failureCode` 是 `unclassified_failure`，`failureDetail` 是：

```text
IllegalStateException: bootstrap halted in phase=PAUSED
code=automatic_recovery_exhausted: automatic_recovery_exhausted
```

`code` 与 `detail` 是同一个词。它还恰好是**最没有信息量的那个词**——「自动恢复用完了」——
而「用完的是哪一次恢复、真正的原因是什么」正是运维唯一需要的字段。

更糟的是 `failureCode` 变成了 `unclassified_failure`。按本仓库的定义，这个码的意思是
**「我不知道这是什么」**，且它不在 `Retryable` 里，因此是终态。也就是说：系统对一个**它自己做出的、
有明确原因的决定**，报告了「原因不明」。

## 2. 这一条我以前修过，而且当时确实「验证」过

2026-12-10 早些时候，我修过一次同名的缺陷，做法是：让 `RECOVERY_EXHAUSTED` 事件带上
`reason` / `lastReason`，让内核在 code 等于预算码时优先取 `lastReason`。当时的验证是一次
`capture_not_ready` 的场景，修复后 `detail` 正确显示为 `capture_not_ready`。

**那次修复对「只耗尽一次」成立，对「耗尽两次」不成立。** 而第二次耗尽的场景一直都在，
只是我没有让故障走到那一步。

## 3. 证据：一份正确的诊断存活了 1.07 秒

worker 日志（`bench_k4_102433_r2`，原文，只删了时间戳以外的空白）：

```text
10:25:50.105 INFO  Bootstrap starting ... initialPhase=QUEUED
10:26:32.406 INFO  CDC event=RECOVERY_EXHAUSTED detail={"attempts":8,"budget":8,
                     "reason":"capture_not_ready","lastReason":"capture_not_ready"}
10:26:32.430 INFO  Bootstrap phase transition QUEUED -> PAUSED
10:26:32.430 WARN  Bootstrap halted ... code=automatic_recovery_exhausted
                     detail=capture_not_ready
10:26:33.504 INFO  Bootstrap starting ... initialPhase=PAUSED
10:26:33.504 WARN  Bootstrap halted ... code=automatic_recovery_exhausted
                     detail=automatic_recovery_exhausted
```

第 5 行是关键：**已经在 `PAUSED` 的表在 1.07 秒后被重新启动了一次**，而这次启动做的第一件事
就是把自己那份空白的诊断写回去，覆盖掉第 4 行那份正确的。

## 4. 因果链（四步，每一步都可独立验证）

**第一步：预算耗尽被正确地记录了。**
`BootstrapRunner.recover()` 在 `recoveryAttempts >= budget` 时发出
`RECOVERY_EXHAUSTED{reason, lastReason}`，并把 `failure` 置为预算码。
此时 `s.failure` 还是真实原因 `capture_not_ready`，所以事件是对的。

**第二步：分类器把「决定」当成「条件」，于是允许重试。**

暂停时抛出的异常消息是
`bootstrap halted in phase=PAUSED code=automatic_recovery_exhausted: capture_not_ready`。
`ExecutionFailure.classifyMessage` 里没有任何分支认识 `automatic_recovery_exhausted`，
于是它落到第一个匹配的片段——`capture_not_ready`——返回 `CaptureNotReady`，而
`CaptureNotReady` 在 `Retryable` 里。

于是 `TableActorSupport.classifyFailure` 判定「这是可自愈的瞬态」，安排了一次
`backoffSec = 1 s` 的重试。**1.07 秒正是这个退避。** 消息里那段本该用来解释原因的
`capture_not_ready`，反过来成了触发重试的理由。

这里面有一条值得单独写下来的判断错误：
> **`Retryable` 应该描述「这个条件会不会自己消失」，而不是「这条消息里提到了一个会自己消失的条件」。**
> 当系统已经明确停止尝试时，它面临的不再是那个条件，而是一个决定。

**第三步：第二次启动没有记忆，于是把自己的结论写成了原因。**
重试走的是完整的 `bootstrap()` 入口。新的内核实例里
`lastRecoveryCause = None`、`lastErrorSummary = None`，而持久化的 `failure` 已经是预算码本身。
于是 `recover()` 里的 `s.failure.getOrElse(...)` 取到的就是预算码，
`lastReason` 于是等于 `automatic_recovery_exhausted` —— **自指**。

**第四步：覆盖是单向的，因为「最后写入胜」。**
`onPhaseDetail(PAUSED, code, detail)` 是普通更新，不区分「已有诊断」与「新诊断」。
第二次写入把第一次那份正确的原因抹掉了，而第一次写下的内容**已经不在任何地方**：
它只存在于一行日志里。

## 5. 修复（三处，均在源码，且各有测试）

**(a) 分类器先看「决定」，再看「条件」。**
`classifyMessage` 增加首分支：消息含预算码即返回 `BudgetExhausted`。
该码不在 `Retryable` 中，所以 `TableActor` 不再重试一个已经停下的 bootstrap。
原因不会因此丢失——它仍在 `failureDetail` 里。

**(b) 升级原因不允许等于预算码。**
新增 `BootstrapRunner.exhaustionReason(lastFailure)`：真实原因原样返回；
`None` / 空白 / 预算码本身一律返回 `Unclassified`。
**宁可承认「不知道」，也不能把预算码当成原因**——后者看起来像诊断，实际什么也没说。
同时 `recover()` 在 `phase == Paused` 时直接返回：预算决定是终局且只写一次。

**(c) 不再重启一个已被刻意暂停的 bootstrap。**
内核在 `initial.phase == "PAUSED"` 时不再驱动状态机，只回一句
`bootstrap already halted phase=PAUSED code=...`。它本来也无事可做：`driveStepsAsync`
在第一跳就会看到 `PAUSED` 并立即 `finishWithProgress`。真相是这次重启唯一的效果就是**覆盖诊断**。

**(d) 内核不再让空白的 `lastReason` 覆盖真实原因。**
`extraObserve` 里只在 `r != BudgetExhausted` 时才写入 `lastRecoveryCause`。

## 6. 测试，以及一次必须记录的「测试写错了」

| 测试 | 断言 |
| :--- | :--- |
| `AdmissionBusyClassificationSpec` | `...code=automatic_recovery_exhausted: capture_not_ready` → `BudgetExhausted`，且**不可重试** |
| 同上 | 纯 `CAPTURE_SUBSCRIPTION_NOT_READY` 仍是 `CaptureNotReady`，仍可重试 |
| `RecoveryExhaustionReasonSpec` | 真实原因透传；预算码 / 空值 / 空白 → `Unclassified` |
| 同上 | 连续调用两次仍正确（正是重试造成的场景） |

**需要明说的是：`AdmissionBusyClassificationSpec` 里原来那条断言被我改反了。**
它原本断言上面那个消息应分类为 `CaptureNotReady`，理由是「小写的原因必须被识别」。
大小写折叠是对的，**顺序是错的**——那条断言等于把「重试一个已停止的 bootstrap」固化成了期望行为。
它是我在同一天早些时候自己加的，也就是说：**我写了一个测试，把后来的 bug 锁了进去。**

## 7. 这一条对论文/交付意味着什么

1. `unclassified_failure` 的含义必须被守住：它只能表示「未知」，不能用来装「我没接上分类」。
   本批已经在 `admission_busy`（5 种拼写）、`SCHEMA_NOT_READY`、`capture_not_ready` 上犯过三次同样的错，
   这一次是第四次，而且发生在**我自己的修复路径上**。
2. 「已修复」的判据要加一条：**修复必须在「同一故障第二次发生」时仍然成立。**
   本次的第一次耗尽记录正确，第二次才把它抹掉——只测一次是测不出来的。
3. **诊断是状态，不是日志。** 一份正确的 `failureDetail` 存活了 1.07 秒就被自己的重试覆盖，
   而它此前从未被持久化到任何可查询的地方。凡是「最后写入胜」的诊断字段，都需要明确
   「谁有权覆盖、在什么条件下」。

## 8. 未验证的部分（不写成已修）

- 修复后的镜像**尚未在集群上复跑同一场景**：需要一次能让 `capture_not_ready` 持续超过 8 次退避
  （约 42 秒）的运行，才能确认 `PAUSED` 时 `failureDetail` 保留的是 `capture_not_ready`
  且 `failureCode` 是 `automatic_recovery_exhausted`。当前只有单元测试与代码路径证据。
- 更根本的问题没有解决：**为什么 capture 在这张表上 42 秒都没把订阅准备好**。
  `capture_not_ready` 只是被正确地记录了下来，它的触发条件不在本文范围内。
  这一条与 `2026-12-10-defect-cluster-split-island.md` 相互独立，但可能是同一批
  订阅物化延迟的另一面。
