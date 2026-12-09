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

## 6. 残余的那一张：准入额度耗尽被当成永久失败（已修）

第一轮修完后 `cq_3` 仍停在 `PAUSED / unclassified_failure`。它的 `failureDetail` 其实已经把答案写在
字段里：

```text
IllegalArgumentException: requirement failed: bootstrap active session budget exhausted;
  leave request in durable scheduler
```

这是 `BootstrapAdmission.reserveRun()` 的失败——每 Pod 的 runner 额度是
`snapshotSteps + tailSteps = 4`，而 6 张表同时启动，第 5、6 张抢不到额度。这条消息本身写着
"leave request in durable scheduler"（即应当排队等待），但因为**没有任何片段匹配**，
`ExecutionFailure.from` 把它归为 `unclassified_failure`；该码不在 `Retryable` 里，
于是 kernel 直接置 `PAUSED`。**同一种病：瞬时容量条件被升级为永久失败。**

修法两步：
1. 新增 `ExecutionFailure.AdmissionBusy = "admission_busy"`，由
   `"bootstrap active session budget exhausted"` 分类得到，并加入 `Retryable`；
2. 它的恢复策略与 `capture_not_ready` 一样是**按时间**而非按次数有界
   （`waitBoundedFor`：预算 `8`，递增退避 `250 ms → 8 s`），所以真的会等一张表跑完再启动，
   而不是三次快速重试后放弃。

顺带修了一个既有漏洞：`bootstrap target columns differ from source` 说的是"columns differ"而不是
"bootstrap columns"，此前落到 `unclassified_failure`。两个码都不可重试，因此只影响运维看到的原因，
不影响行为，已归入 `schema_incompatible`。

### 6.1 集群验证（同一复现条件，6 张表一次性提交）

| 镜像 | 健康表 | 坏表的 `failureCode` | 镜像行数 |
| :--- | :---: | :--- | :--- |
| `bench-106` | 1/6 | `checkpoint_rejected` ×5 | 合计 `1,438`（只有 1 张在写） |
| `bench-107`（修上限） | 5/6 | `unclassified_failure` ×1（准入额度） | 合计 `7,282` |
| **`bench-108`（修准入分类）** | **6/6** | 无 | 每张 `mirror = 源`（`1,470 ~ 1,490`） |

`bench-108` 上六张表全部 `STREAMING`，且逐表 `mirror == 源行数`，说明快照是完整的，不是"相位到了但数据没齐"。

### 6.2 探针自身的一个测量缺陷（已修）

首版探针用单别名交叉连接灌种子：`information_schema.columns a, (SELECT @r:=0) x LIMIT 2000`。
该实例上 `information_schema.columns` 只有 `1,490` 行，所以每表实际只灌了 `1,470` 行，
而脚本仍打印 "target 12000" —— 一个永远达不到的目标。这与更早那次"期望 128,000 却只灌 58,000"是同一类错误。
现在改成双别名交叉连接，并**断言灌入行数等于请求行数**，不一致就打 WARN；同时逐表打印
`source` 与 `mirror` 行数，让"快照是否完整"成为可直接读的事实。

## 7. 复现

```bash
# 6 张表一次性提交，95 s 后打印相位、journal 拒绝原因、halted 事件
support/benchmark/live/coldstart_probe.sh 6 cq
```
