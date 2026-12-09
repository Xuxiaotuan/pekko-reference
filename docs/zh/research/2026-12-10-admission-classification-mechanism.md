---
title: "一个措辞修三次：准入额度耗尽为什么会被当成永久故障"
subtitle: "2026-12-10 · 同一个机制上的五个 `require`，只分类了其中一个"
date: 2026-12-10
tags: [defect, admission, classification, capacity, recovery, cancling]
---

# 一个措辞修三次

## 1. 现象：同一张表在「第 N 次重复」里才死

动态加表对照的第三次重复，5 张热表里 3 张落到 `PAUSED`。`failureCode` 分别是
`unclassified_failure`（两张）和 `schema_incompatible`（一张），原始 `failureDetail`：

```text
dyn_h1  unclassified_failure
        IllegalArgumentException: requirement failed: capture store connection admission timed out
dyn_h4  unclassified_failure
        IllegalStateException: bootstrap halted in phase=PAUSED
        code=automatic_recovery_exhausted: automatic_recovery_exhausted
dyn_h5  schema_incompatible
        IllegalStateException: SCHEMA_EVOLUTION_REJECTED: SOURCE_TABLE_DROPPED_OR_TRUNCATED
```

三条各自有话说，而且**没有一条是这张表本身的问题**。

先说我自己的责任：`dyn_h5` 那条是**探针的错**。`p9_4_dynamic_add.py` 每次重复都会
`DROP TABLE` 再建，而上一次重复的任务还在 `RUNNING` —— 它看到源表被删，正确地
`schema_incompatible` 停车。真正的问题不是它，而是**上一次的任务没被取消就继续持有准入额度**，
于是下一次重复的新任务抢不到池子，报出第一条
`capture store connection admission timed out`。两条告警是同一个根因的下游。
（修法在 §5：探针在 DDL 之前先 drain，与 `p10b_measure.py` 早就做过的那一步一致。）

## 2. 真正的缺陷：五个池子，只分类了一个

`capture store connection admission timed out` 来自 `MySQLCaptureStore` 里的
`FencedJdbc(slots = 4)`。它的准入超时原本是：

```scala
require(permits.tryAcquire(acquireTimeoutSeconds, TimeUnit.SECONDS), acquireErrorMessage)
```

`require` 抛的是 `IllegalArgumentException`，**不带任何错误码**。而分类器
`ExecutionFailure.classifyMessage` 是按**英文字符串**匹配的，`AdmissionBusy` 这条分支上一轮
只登记了一个片段——`BootstrapAdmission.reserveRun` 里的那句话。于是：

| 生产位置 | 消息 | 上一轮的分类 |
| :--- | :--- | :--- |
| `BootstrapAdmission.reserveRun` | `bootstrap active session budget exhausted` | ✅ `admission_busy`（上一轮刚修） |
| `BootstrapAdmission.use` | `bootstrap admission timed out` | ❌ `unclassified_failure` |
| `MySQLCaptureStore` 的 `FencedJdbc` | `capture store connection admission timed out` | ❌ `unclassified_failure` |
| `BootstrapJdbc` 的 `FencedJdbc` | `bootstrap connection budget exhausted` | ❌ `unclassified_failure` |
| `FencedJdbc` 默认 | `JDBC connection budget exhausted` | ❌ `unclassified_failure` |

**这就是"按措辞修 bug"的代价**：同一个机制（定长许可池等不到许可）有五个措辞，
我上一轮只修了碰巧先炸的那一个。`unclassified_failure` 不在 `Retryable` 里，所以池子明明
几秒后就会空出来，表却被永久停车。

## 3. 修法：把分类从措辞里拿出来

三处改动，方向一致——**让生产者自己带上码，而不是让消费者猜文案**：

1. `FencedJdbc.connection` 不再 `require`，改为抛
   `CdcExecutionException(ExecutionFailure(AdmissionBusy, ...))`。
   `ExecutionFailure.from` 对 `CdcExecutionException` 是短路取码的，因此**任何**配置下
   `FencedJdbc` 的准入失败都不再依赖字符串。
2. `BootstrapAdmission` 的 `reserveRun` 与 `use` 同样改为抛带码异常。
3. 保留字符串分类作为**兜底**（历史上已经落盘的 `failureDetail` 还要能被读懂），
   但把它收敛成唯一列表 `ExecutionFailure.admissionPhrases`，并用测试断言"代码里存在的池子数量
   = 列表长度"，这样**第六个池子**不可能再被静默漏掉。

## 4. 顺带修掉「什么都没说」的升级路径

`dyn_h4` 的一条更难看：`code=automatic_recovery_exhausted: automatic_recovery_exhausted`。
码和详情是同一句话，等于告诉运维"它放弃了"，不告诉他"它在放弃什么"。

根因在 `BootstrapRunner.recover`：额度耗尽时把 `failure` 直接覆盖成 `BudgetExhausted`，
把最后一次真实原因丢了。现在升级时多发一条事件：

```text
RECOVERY_EXHAUSTED {reason, lastReason, attempts, budget}
```

`CdcBootstrapKernel` 在码为 `automatic_recovery_exhausted` 时优先用 `lastReason` 作为
`failureDetail`。**没有这条事件，上面那张表里的第一行就是唯一的线索**——而第一行本身是下游症状。

## 5. 探针自己的两个错误

| 错误 | 后果 | 修法 |
| :--- | :--- | :--- |
| 重复开始前不 drain 上一次的任务 | 旧任务看到源表被删 → `PAUSED` 且 `desiredState` 仍是 `RUNNING` → 继续占准入额度 → 新一轮报 `admission timed out` | DDL 前 `cancel_tables()`，与 `p10b_measure.py` 一致 |
| `Sampler` 把停止标志存成 `self._stop` | `threading.Thread.join` 内部就调 `self._stop()`，于是每次测完抛 `TypeError`，**整轮 JSON 丢失** | 改名 `_halt` |

第二条值得单独说：它不影响测量本身，只在**测完之后**炸，所以第一轮 rep1 打了 "STREAMING at 4.77s"
却什么也没落盘。这类错误只有"跑完并检查产物"才会暴露——只跑一次、只看 stdout，会以为一切正常。

## 6. 一个仍未收敛的状态：`CANCELING` 没有期限

同一批里还暴露了一个**真的产品缺陷**，只是它不影响本次测量：两张表停在
`phase=CANCELING, desiredState=CANCELED`，永不收敛。

原因是终态的唯一写者是**表实体自己**：`BootstrapJournal` 的迁移表里
`CANCELING -> CANCELED`，而这行记录只有在那个 worker 实体还在时才写得出。我把 worker 缩到 0
再拉起来，实体就没了，于是这类行永远停在 `CANCELING`，并且在 API 的「活跃任务」计数里一直算活着。

这和本轮修的两个缺陷是同一类问题：**状态机假设了某个写者一定存在，但没有任何期限或兜底**。
修法应该是给 `CANCELING` 加一个基于 `observed_at` 的收割（超时后由 store 直接落 `CANCELED`
并写明证据来源），本轮**没有做**，只在这里登记。

## 7. 验证

| 项 | 结果 |
| :--- | :--- |
| `sbt test`（四模块） | `1 + 93 + 82 + 136 = 312`，全过，`exit=0` |
| `AdmissionBusyClassificationSpec` | 7 条：五条池子文案全部归为 `admission_busy`；`FencedJdbc` 抛类型化异常且不泄漏许可；`BootstrapAdmission` 同；终端类错误不被吞 |
| 集群 | `bench-109`（含本修复）2/2 Ready；动态加表重复见 `2026-12-10-p9-dynamic-add.md` |

**这一节要写清的不确定性**：类型化之后，`admission_busy` 会走 `waitBoundedFor` 的时间预算
（`8` 次、`250 ms → 8 s`），也就是**最长约 24 秒**的等待。如果某个池子真的长期被占满，表会在
24 秒后仍然 `PAUSED`，只是那时原因写的是 `automatic_recovery_exhausted` 加上真实原因——
这是有意的：容量不足不该无限重试，但必须说清楚是容量不足。
