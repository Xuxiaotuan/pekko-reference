---
title: "2026-12-11 实施记录：静默异常可见化与失败分类类型化"
subtitle: "两项先做的原因、改了什么、以及两个在实施中才暴露的缺口"
date: 2026-12-11
tags: [defect, observability, failure-taxonomy, refactor]
---

# 实施记录（④ 与 ⑤ 已完成）

先说明顺序：这两项**几乎不改行为语义**（唯一例外见 §二），却是后面三项迁移的前置条件。若 `L/J/D` 迁库失败
被静默吞掉、或激活器改推式后的失败落进 `unclassified_failure`，排查成本会高于现在。先把「失败必须留痕」
变成编译期与门禁层面的约束，再动结构。

提交：`f719f73`（⑤）、`f93a1e5`（④）。全仓测试 `3 + 115 + 106 + 155 = 379` 通过，`5` 取消
（需真 MySQL 或环境门控），`check-layout` PASS。

---

## 一、⑤ 静默异常：49 → 0 未标注

### 基础设施

- `SwallowedFailures.run(site, consequence)(body)`：按站点计数 + 限速 WARN（首次立即打，之后每 60 s 一次）。
  **不重试、不改控制流、不判断失败是否重要**——只保证被忽略的失败被计数。
- `CdcMetrics.recordSwallowedFailure` / `swallowedFailureCount` / `swallowedFailureSnapshot`：进指标导出，
  日志轮转抹不掉。
- `site` 是调用方拥有的稳定标签（如 `capture.reconcile.pre-init-cancel-probe`），**不是消息**，因为消息会变。

### 分级与处置

| 档 | 判定 | 处数 | 处置 |
| :--- | :--- | ---: | :--- |
| **A** | 吞掉之后系统会基于错误假设继续运行 | **15** | 改为 `SwallowedFailures.run` |
| **B** | 清理 / 尽力而为，失败不改变结论 | 32 | 加 `// swallowed: <原因>` |
| **C** | 对象可能合法不存在 | 2 | 加 `// swallowed: <原因>` |

### 15 处 A 档（逐条列出，便于复核）

| 站点 | 吞掉之后会变成什么 |
| :--- | :--- |
| `capture.reconcile.pre-init-cancel-probe` | **归属行不释放 → 表名被已取消任务永久占用**（`target_owner_conflict`，只能手工 `DELETE`） |
| `capture.reconcile.release-ownership-row` | 同上 |
| `capture.reconcile.release-external-ownership-row` | 外部目标端保留已取消任务的归属行 |
| `capture.reconcile.finalize-cancel` | 订阅已释放但任务永远停在 `CANCELING`（再次取消要求 `CANCELING`，形成死结） |
| `capture.reconcile.sync-task-paused` | 任务行仍 `schedulable`，而订阅已停 → 被反复派发 |
| `capture.runtime.decode-quarantine` | **解码隔离罩失效**：表已不再解码，目录却报健康 |
| `capture.runtime.begin-drain.mark-draining` | 继任者粗暴接管，延迟表现为无法解释的抖动 |
| `capture.runtime.unsubscribe.reader` | reader 仍路由已认为移除的订阅 → 同一 capture 上两个 reader |
| `control.task-cancel.release-ownership-row` | 同第一行（取消主路径） |
| `control.task-cancel.release-external-claim` | 外部目标端点保留不再使用的 claim |
| `worker.table-actor.record-transient-retry` | 持久重试计数与 `RETRYING` 不写 → 换副本后计数归零 |
| `worker.table-actor.record-permanent-pause` | **行仍写 `STREAMING`，actor 已停** → 运维看到健康但永不落数 |
| `worker.activation.persist-streaming-phase` | 图在跑，目录显示卡住 |
| `worker.session-factory.persist-online-ddl-schema` | 归属行留着演进前的 `schema_id` → 重启可能拒绝或重复演进 |
| `worker.bootstrap-target.clear-previous-pg-ledger` | 前任的组收据残留 → 下一次重放误判「已应用」而跳过 |

### 门禁

`check-layout` 新增：任何未标注的裸 `catch { case NonFatal(_) => () }` 直接 FAIL 并列出位置。
**验证方式**：删掉一处注解，门禁精确报出该行；恢复后 PASS。因此清单只能减不能增。

### 测试

`SwallowedFailuresSpec` 7 项：计数、逐次累加（限速日志不影响计数）、成功不计数、**不改变控制流**（后续代码
照常执行）、consequence 落日志、进聚合快照，以及一条**负向对照**——等价的手写 `catch` 什么都不留。

---

## 二、④ 失败分类类型化

### 改法

- 新增 `CdcFailure`：`sealed trait`，每个 case 自带 `code` 与 `retryable`。
- `ExecutionFailure` 的 `code` 常量与 `Retryable` 集合**全部由 ADT 导出**，不再手写两份。
- `classify(msg): CdcFailure` 是类型化入口；`classifyMessage` 保留为 `.code` 的薄包装（持久列与运维查询用字符串）。
- `ExecutionFailure.of(failure, stage, ...)` 供抛点使用。
- **wire 兼容**：`ExecutionFailure.code` 仍是 `String`，CBOR 结构未变，滚动升级安全。

### 唯一一处语义变化

`Unclassified` 从「不可重试」改为**可重试**，由 `TableActorPolicy.maxTransientRetries` 兜住上限，之后以
`automatic_recovery_exhausted` 停车且原因保留。理由：分类器的兜底同时选择了「永久停表」与「丢弃原因」，
这是最坏的组合；重试的代价是若干次尝试，不是死循环。

### 实施中发现的真实缺口

扫描测试**第一次运行就失败**，抓到 `checkpoint_rejected`：

```text
ExecutionFailure("checkpoint_rejected", "bootstrap-journal")   // 字面量，不属于任何 case
```

这个码在 `CHANGELOG.md` 与论文 §8.2.13 里都有记录，论文对它的描述正是「瞬态条件被放大成永久失败」——
因为它既不在分类表里，也不在重试规则里。现已成为 `CdcFailure.CheckpointRejected`（`retryable = true`）。

### 门禁自身的洞（第二个发现）

扫描正则最初是 `"([a-z_]+)"`，**不匹配含数字的码**。把抛点改成 `"checkpoint_rejected_v1"` 时，测试竟然通过
——说明门禁对这类字面量是瞎的。改为 `[a-z0-9_]+` 后，同一实验正确失败：

```text
emitted failure code 'checkpoint_rejected_v1' is not owned by any CdcFailure case
```

两条并记：**一个「守护某个东西」的测试，必须用「它该失败时会不会失败」来验证，而不是「它通过了」。**

### 测试

`CdcFailureTaxonomySpec` 6 项：常量与 ADT 一一对应且可反查、`Retryable` 由 case 导出、五次历史事故全部落到
具名码、`Unclassified` 可重试而终态仍终态、以及源码扫描（任一不被 case 拥有的字面码即失败）。

---

## 三、下一步

按文档顺序，接下来是 ①（`L/J/D` 迁出）与 ②（激活器推式 + 闸门）；③ 等 ① 把方差降下来再定默认值。

两个仍需你定的前置条件：

1. **① 完成后 §8.2.0 那十行要全部重测**。论文近期要投的话，是先冻结数字还是改完统一重跑？
2. **迁移目标落在哪**：`xxt` 节点上是空的，还是已有别的库？若空着，① 的 B 档可直接落在 `xxt`，
   顺带缓解「四个 Pod 全在 `xjw`」的单机故障域。
