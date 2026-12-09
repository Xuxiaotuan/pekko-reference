# 缺陷记录：快照数据写完后静默停摆（2026-12-09）

> 观测于 P10 重复采样期间（`pekko-rep2`），**间歇性复现**：2 次中 1 次。
> 影响：测量作废（该次快照无结果），且在不加超时的调用方看来是"卡住"。

## 1. 现象

`bench.py pekko --mode snapshot` 在 `180 s` 后抛：

```
TimeoutError: bench_full_snap did not reach ('STREAMING',) in 180s
```

但目标表此时已有**全部 `128,000` 行**，校验和可对上。也就是说：**数据写完了，相位没推进**。

## 2. 证据链

| 观测点 | 内容 |
| :--- | :--- |
| 最后一条进度日志 | `00:10:41.639  Distributed snapshot chunk completed taskId=059871b484b5 window=985_2_10_0 rows=10000` |
| 之后的日志 | **零输出**。无 `Bootstrap phase transition`、无 `Bootstrap halted`、无 WARN/ERROR |
| 窗口分工 | `hgb25` 跑 6 个奇数窗口（`..._1_0`..`..._11_0`），`ktn6t` 跑 7 个偶数窗口（`..._0_0`..`..._12_0`），全部 completed |
| journal | 停在 `sequence_number=6`，manifest `BootstrapJournal$Advanced`，`writer` 只有 `a0595b88` |
| 目标表 | `128,000` 行，内容完整 |
| 任务终态 | `CANCELED`（由测试框架在超时后取消），非自然结束 |

两个 Pod 都参与了，说明分片执行正常；缺的是**最后一个窗口之后的收敛提交**。

## 3. 机制（代码层面）

`BootstrapRunLoop.stepAsync` 有一条"快扫描"捷径，前置条件之一是边界已收拢：

```scala
val canRunAsyncFastScan = runner.synchronized {
  !stepReleaseUnknown && !stop() && capture.bootstrapReady && stepPrepared &&
  !stepRestoring && !cur.cancelRequested &&
  cur.phase == BootstrapPhase.Scanning &&
  cur.window.isEmpty && cur.planned &&
  cur.nextLower != cur.upper &&          // ← 收拢后为 false
  limits.fastSnapshot
}
```

当所有窗口完成、`nextLower == upper` 时，`canRunAsyncFastScan` 变 `false`，只能走 `runner.step()`。
若 `step()` 在该状态下不推进（返回 `didWork = false`），`CdcBootstrapKernel.driveStepsAsync` 会以
`50 ~ 250 ms` 退避重试：

```scala
} else if (!result.didWork) {
  val delayMs = math.max(50L, math.min(result.nextDelayMillis, 250L)).millis
```

**这条重试路径不打日志。** 于是从外部看是"静默挂起"，与「真的卡死」无法区分。

## 4. 为什么危险

1. **无超时的调用方会永久挂住**。`bench.py` 有 `180 s` 超时所以只是丢一次样本；生产环境的运维方不会。
2. **数据已正确**，所以从「丢数据」的角度看它无害——但用户的观感是「同步停了」，且没有任何可观测信号。
3. **间歇性**（1/2）意味着回归测试很容易漏过。

## 5. 建议的修复方向（未实施）

| 优先级 | 改动 | 理由 |
| :--- | :--- | :--- |
| P0 | `didWork = false` 的重试路径**每 N 次打一条日志**（含 phase / `nextLower` / `upper` / `window` / `planned`） | 把"静默"变成"可观测"，代价是一次 `logger.debug`/`info` |
| P0 | 对「所有窗口已完成但 phase 仍为 `Scanning`」加显式推进：直接置 `ACTIVATING` | 修根因；边界收拢本身就是完成条件 |
| P1 | `BootstrapRunLoop` 暴露一个"连续 `didWork=false` 次数"计数到指标（`cdc_bootstrap_idle_ticks`） | 让此类停摆在面板上可见 |
| P1 | 在 `stepAsync` 的 `canRunAsyncFastScan` 条件中补 `cur.nextLower == cur.upper` 的收尾分支 | 避免快路径被禁用而非走另一条明确路径 |

## 5b. 更正：三次里有两次不是停摆

初判把 `pekko-rep2` 与 `pekko-rep3` 都算作停摆，**其中 rep3 是误判**。逐条核对 bootstrap 自身耗时：

| rep | taskId | `Bootstrap starting` | `ACTIVATING -> STREAMING` | bootstrap 自身 | 从注册到 STREAMING |
| :---: | :--- | :--- | :--- | ---: | ---: |
| 1 | `bd7cf4a48223` | — | `00:03:48.751` | — | `5.383 s`（含注册） |
| 2 | `059871b484b5` | 有 | **从未** | 数据写完即停 | 超时 |
| 3 | `f91b9c68aa88` | `00:17:34.491` | `00:17:36.109` | **`1.6 s`** | **`~182 s`** |

**rep3 的 bootstrap 只用了 `1.6 s`**，那 180 秒全部花在 `QUEUED` 等准入。所以 rep3 不是本缺陷，而是：

> **`snapshot-steps = 2` 的准入等待完全无日志**，且 `bench.py` 的 `180 s` 超时把「排队」与「bootstrap」混在同一个计时窗口里。

这让两件事一起暴露出来：

| 类别 | 问题 | 归属 |
| :--- | :--- | :--- |
| **系统缺陷** | rep2：窗口全部完成却不推进相位，无日志 | 本文件 §1–§5 |
| **可观测性缺口** | 准入等待（`QUEUED`）零日志，无法区分「排队」与「卡死」 | 建议 P1：`admission` 等待超过 N 秒打一条日志 |
| **测量方法错误** | 计时窗口包含排队，且注册前不等槽位空闲 | 测量脚本须先等 idle 再注册 |

因此：**本缺陷的真实发生率是 3 次中 1 次**（而非 2/3），但「排队无日志」使任何超时都看起来像停摆——这本身是同一个可观测性问题的两面。

## 6. 对 P10 测量的处理

- `pekko-rep2` 的**快照项作废**（真停摆）。
- `pekko-rep3` 的**快照项也作废**，但理由是排队饥饿（`182 s` 中 `180 s` 在 `QUEUED`），不是缺陷。
- 因此 Pekko 快照在本轮只有 **1 个有效样本**（rep1 `5.383 s`）。要得到 `n=3` 必须重测：注册前确认槽位空闲、并把排队时间单独计时。
- `pekko-rep2` 的**突发与压力项也标注为受污染**：停摆任务占用了 `snapshot-steps = 2` 的额度，
  该次 `burst = 895 rows/s`（rep1 为 `2,386`）不能作为正常运行的代表值。
- 论文只引用未受污染的样本，并在表注中说明样本数与剔除原因。

## 7. 已修复项与验证（2026-12-10）

本轮把三个缺陷真正落到代码里，并在集群上做了改前/改后对照。

| 编号 | 缺陷 | 修复位置 | 验证 |
| :--- | :--- | :--- | :--- |
| D1 | fence 控制帧只写一次，丢失后 `scheduledScan` 永远返回 `false` | `BootstrapRunner.resendFence`（2 s 限频重发 + `FENCE_RESEND` 事件） | `bench-93` 连跑 5 次：5/5 到达 STREAMING，改前 3 次里 2 次失败 |
| D2 | 静默：`didWork=false` 重试零日志 | `CdcBootstrapKernel.noteIdle`（约每 10 s 一条 WARN，带 phase / window / `lower==upper`） | `bench-93` 日志中可见 idle 告警，不再"静默" |
| D3 | 归属行永不释放，取消后的表名被永久占用 | `BootstrapTarget.adoptClaim`（空目标上的归属行可被接管） | 见下 |

### 7.1 D3 的真实根因（与初判不同）

初判以为"取消时没有释放归属行"，于是把释放挂在 `BootstrapRunner.cancelStep` 上。但集群路径根本走不到那里：

| 路径 | 驱动 | 取消时是否经过 `cancelStep` |
| :--- | :--- | :--- |
| 单机 `BootstrapRunner.run` | `BootstrapRunLoop.runUntilStopped` | 是（`if (canceled) cancelStep()`） |
| 集群（`TableActor` → kernel） | `BootstrapRunLoop.stepAsync` | **否**：`stepAsync` 只检查 `canRunAsyncFastScan`，没有任何分支调用 `cancelStep` |

因此 `bench-94` / `bench-95` 上跑完的 5 次任务，归属行全部留存（`bench_v95_r1_mirror`、`bench_v95_r2_mirror` 各 1 条），`ownershipReleased` 事件 0 条。这不是"挂接漏了一条路径"，而是"这条路径在集群里不存在"。

### 7.2 采用的规则：空目标上的归属行不构成所有权

`claim()` 在**第一页快照落库之前**就写入 `pekko_bootstrap_targets`。所以任何被取消、被杀、或 worker 掉线的初始化，都会留下一条"表里一行数据都没有"的归属行。这条行保护不了任何东西，却让后来者永远拿到：

```
target already belongs to another initialization
```

新规则只有一句：**归属行只在其目标表非空时才有约束力；空（或不存在）的目标表可以被下一次初始化接管。**

- 接管时更新 `bootstrap_id` 并打 WARN（`reason=empty-target`），可审计。
- 目标表非空时**不接管**：那里归属是真的，接管必须显式走 `replacesTaskId`（该路径会先清空目标表）。
- `releaseOwnership()` 同样按"目标表为空"收缩，避免把仍有数据的表放成无主状态。

### 7.3 改前 / 改后对照（同一脚本、同一表名）

验证脚本：`support/benchmark/live/p10f_claim_adopt.py`。流程固定为「首建 → 到 STREAMING → 取消 → 只重建空目标表 → 用**同一个表名**再提交」，这正是 P10 期间被迫用 `_r1/_r2` 唯一表名绕开的场景。

| 镜像 | 第一步 | 取消后归属行 | 第二步（同名重提） | 结论 |
| :--- | :--- | :--- | :--- | :--- |
| `bench-95`（改前） | STREAMING | 1 条（`3316a9c6…`） | `PAUSED`，`failureCode=target_owner_conflict` | **FAIL** |
| `bench-96`（改后） | STREAMING | 1 条（`612d59e1…`） | `STREAMING`，归属行为新任务 `fe0687ec…` | **PASS** |

`bench-95` 的失败是"表已 drop 并重建为空、无任何数据可保护"却仍被拒；`bench-96` 在同一状态下接管成功。两次跑的都是同一脚本、同一个表名 `bench_adopt`，差异只在镜像。

### 7.4 仍然保留的技术债

| 项 | 现状 | 为什么没在本轮修 |
| :--- | :--- | :--- |
| 集群取消不释放归属行 | 依赖 §7.2 的接管规则绕开 | 正确做法是让 `stepAsync` 也有终态收尾；改动面涉及 kernel/journal 生命周期，单独一轮做 |
| `PAUSED` + 非空目标 + 换任务 | 仍需 `replacesTaskId` 或人工处理 | 这是**设计意图**（有数据的表不能被静默抢走），不是缺陷 |
| 准入等待（`QUEUED`）零日志 | 未修 | 已在 §5b 记录，建议 P1 |
