# 冷启动 `PAUSED / checkpoint_rejected`：根因是两处上限不一致（2026-12-10）

> 状态：**已定位、已修复、已在集群验证**（`1/6` → `5/6`，journal 拒绝 0 条）。
> 这个缺陷是我本轮自己引入的，所以整条链都写下来，包括我错在哪一步。

## 1. 现象

准备「动态加表」对照时，一次性注册 5 张热表：`1/5` 健康，其余 `PAUSED / checkpoint_rejected`。
改成逐张注册仍然失败，说明与并发无关。随后用 6 张表复现，稳定得到 `1/6`。

## 2. 诊断方法（先观测，不猜）

`checkpoint_rejected` 只在一个地方产生：`BootstrapJournal.update` 以读到的 `revision` 提交写入，
被拒后重读重试共 `9` 次（`loop(8)`），全被拒即抛错。而 `Write` 的合法性是**八个谓词的合取**，
错误信息本身无法指出是哪一个。

于是加了 `BootstrapJournalWriteRejections`（`common/.../journal/`）：纯观测，把失败的谓词分类命名，
每个原因在一个进程内只打一条 WARN。分类先判 `revision`，再判相位/身份，因此能区分
「版本竞争」与「相位或身份不匹配」——这两者的修法完全不同。

部署后一次复现就给出答案：

```text
bootstrap journal write rejected bootstrapId=primary-11ca8ba2…
  reason=recovery_attempts_out_of_range
  expectedRevision=4 actualRevision=4 currentPhase=QUEUED proposedPhase=QUEUED
```

`expected == actual`：**不是版本竞争**。

## 3. 根因：重试预算与 journal 上限是两处独立编辑的数字

| 位置 | 本轮之前 | 本轮我改成 | 结果 |
| :--- | :--- | :--- | :--- |
| `BootstrapRunner.recoveryBudget` | `3` | `capture_not_ready` → `8` | 允许把 `recoveryAttempts` 推到 8 |
| `BootstrapJournal` 的 `Write` 校验 | `n.recoveryAttempts <= 3`（字面量） | **没改** | 第 4 次起，任何写入都非法 |

于是：一旦某张表累计了 4 次恢复尝试，它的**每一次** journal 写入都被拒——相位再也无法推进，
9 次重试耗尽后转 `PAUSED / checkpoint_rejected`。表现是"神秘冷启动 bug"，实质是两个上限不一致。

这也解释了时间线：`bench-104`/`105` 之前失败罕见，因为预算 3 与上限 3 恰好一致；我把预算提到 8 之后，
任何经历 4 次以上 `capture_not_ready` 的表都会永久卡死。**是我这一轮引入的回归。**

## 4. 修法：把上限变成唯一常量

`BootstrapPhases.MaxRecoveryAttempts = 8`，三处统一引用：
- `BootstrapJournal` 的写入校验（原字面量 `3`）
- `BootstrapJournalWriteRejections.classify`（诊断口径必须与实际校验一致，否则诊断会撒谎）
- `BootstrapRunner.recoveryBudget`（预算不得超过上限）

并加回归测试：`recoveryBudget(reason) <= MaxRecoveryAttempts` 对**所有** reason 成立；
诊断器对"合法的第 8 次"不得报 `recovery_attempts_out_of_range`（这正是旧诊断器会犯的错）。

## 5. 集群验证（同一复现条件：6 张 2,000 行的表一次性提交）

| 镜像 | 健康表 | `checkpoint_rejected` | journal 拒绝条数 | 95 s 后镜像总行数 |
| :--- | :---: | :---: | :---: | ---: |
| `bench-106`（改前） | **1/6** | 5 张 | `recovery_attempts_out_of_range`（限流后 2 条） | `1,438`（目标 `12,000`） |
| `bench-107`（改后） | **5/6** | **0 张** | **0** | `7,282` |

`bench-107` 的 `t=+10s → +20s` 从 `1,466` 跳到 `7,282`，说明其余 5 张在同时推进；
`bench-106` 全程停在 `1,438`（只有那 1 张健康的在写）。

## 6. 仍未闭合的残余（不掩饰）

`cq_3` 仍落到 `PAUSED / unclassified_failure`，日志里只有 `Bootstrap starting ... initialPhase=QUEUED`
一行，之后既无相位推进、也无 `FAILURE`、也没有我加的 `Bootstrap idle` 告警（说明它不在
`stepAsync` 的空转路径上，卡在更早的会话构建或准入等待）。这与本轮修的缺陷不同因，**未诊断完**。

因此「动态加表」与「万级冷表」两项对照仍**没有产出数字**。下一步应先定位 `cq_3` 这一类
（`1/6` 的单例卡死），再谈这两项对照。

## 7. 复现

```bash
# 6 张表一次性提交，95 s 后打印相位、journal 拒绝原因、halted 事件
support/benchmark/live/coldstart_probe.sh 6 cq
```
