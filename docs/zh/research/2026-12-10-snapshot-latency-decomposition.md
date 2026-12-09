# 快照延迟分解与两个静默活性缺陷（2026-12-10）

> 目的：解释"同一张 128,000 行表，端到端 8.0 ~ 16.0 s、快照阶段 0.95 ~ 3.39 s"的波动来自哪里，
> 并修掉调查过程中暴露的两个真实缺陷。**本文只写已经测到的数**；修复后的 A/B 未完成，见 §6。

## 1. 方法：把一次初始化切成可归因的阶段

新增 `SnapshotTimeline`（`worker/.../bootstrap/SnapshotTimeline.scala`）与两类事件：

| 事件 | 来源 | 用途 |
| :--- | :--- | :--- |
| `SNAPSHOT_MARK {bootstrapId, phase, atMillis}` | 每次到达一个阶段 | 带**绝对毫秒**，因此可以跨 Pod 关联 |
| `SNAPSHOT_TIMELINE {deltas, totalMillis, wallClock}` | 到达 `STREAMING` 时 | 进程内权威口径，一次给出全部相位差 |

阶段序：`ACCEPTED → SUBMITTED → REGISTERED → B_READY → PLAN_START → PLAN_DONE → CHUNKS_DONE → F_READY → ACTIVATED → STREAMING`。

**为什么必须带绝对时间**：任务 API 由 capture Pod 提供，而表实体在 worker Pod 上，前两个阶段与后面的阶段
落在**不同 JVM**，`nanoTime` 差值无法跨进程相减；epoch 毫秒可以（本部署所有 Pod 共享节点内核时钟）。

分析脚本：`support/benchmark/live/p10i_timelines.py`（遍历全部 Pod，按 `bootstrapId` 合并两类事件）。

## 2. 结果：一半以上的"快照延迟"根本不是快照

`bench-101`（capture `bench-92` + worker `bench-101`），6 次独立初始化，每次 `128,000` 行、每次唯一表名：

| 口径 | 中位 | 极差 |
| :--- | ---: | :--- |
| 端到端（POST → `STREAMING`） | `11.48 s` | `8.00 .. 16.00 s` |
| **bootstrap 内部**（首个 step → `STREAMING`） | **`1.75 s`** | **`1.48 .. 4.45 s`** |

也就是说：**`6 ~ 11 s` 花在"任务受理 → 首次 bootstrap step"之间**，快照阶段本身只占 `1.5 ~ 4.5 s`。

bootstrap 内部逐相位（ms）：

| 相位 | 中位 | 极差 | 说明 |
| :--- | ---: | :--- | :--- |
| `REGISTERED → B_READY` | `90` | `75 .. 219` | 订阅 + 捕获位点 `B` 就绪 |
| `B_READY → PLAN_START` | `26` | `22 .. 27` | `source.maximum()` + 进入规划 |
| `PLAN_START → PLAN_DONE` | `8` | `4 .. 30` | `planChunks`（含 `MIN(id)` 往返） |
| **`PLAN_DONE → CHUNKS_DONE`** | **`1,042`** | **`954 .. 3,393`** | **分片执行，唯一的波动来源** |
| `CHUNKS_DONE → STREAMING` | `498` | `410 .. 940` | `F` 围栏 → 重放 → 激活 |

两个结论：

1. **波动在 `CHUNKS_DONE`，而不是规划。** 规划实测 `8 ms`（`22 ~ 27 ms` 含 `maximum()`），
   这同时**闭合了一个未结项**：论文旧值 `34.95 ms` 与后续实测 `63.77 ms` 的差异不是规划变慢，
   两者都不代表当前口径——现在的规划是**十几毫秒**，此前那次 `63.77 ms` 应包含冷 JDBC 首次往返。
2. **`CHUNKS_DONE` 的极差是"波次量化"，不是吞吐下降。** 同一张表、同样 `128,000` 行：
   `10,000` 行/片 → `13` 片；集群同时可跑 `4` 片 → 需要 `4` 波，最后一波只有 `1` 片（`8,000` 行），
   纯属尾巴。日志里可直接看到：前 `6` 片各 `650 ~ 710 ms`，最后 `3` 片 `2,668 ~ 2,675 ms`（它们在等槽位）。

## 3. 缺陷一：派发在 60 次之后静默放弃（capture 与 worker 各一份）

`dispatchWhenCaptureReady` / `dispatchWakeWhenReady` 的匹配守卫写成：

```scala
case Some(view) if ... && attempt < 60 => scheduleOnce(1.second, ...)
case _ => ()          // 第 61 次起，链路就在这里结束，没有任何日志
```

后果：任务停在 `QUEUED`，**永不重试**，且日志里没有任何一行说明原因。实测到过一次 `QUEUED` 超过 10 分钟、
而同批次其余 5 次都在 `9 s` 内完成的样本。

修复：重试**永不终止**（前 60 次 `1 s`，之后 `5 s`），并且每 `30` 次打一条 `WARN`，带上
`phase / readiness / desiredState`。两侧都改（只改 worker 无效——真实派发者是 capture）。

## 4. 缺陷二：就绪判定自锁（`QUEUED` 永远等不到 `READY`）

`isEligibleToWake` 要求 `QUEUED` 任务的 `captureReadiness == READY`。但该值在 `submit` 时写入一次，
之后只由**该任务自己的订阅行**刷新（`COALESCE(s.capture_readiness, t.capture_readiness)`）——
而订阅行只有任务启动后才会存在。于是：

> 在 capture 短暂 `CAPTURE_STOPPED` 的瞬间提交的任务，永远不可能变成 `READY`；因为变 `READY` 需要启动，
> 而启动需要已经是 `READY`。

实测证据：该样本的 `captureReadiness` 一直是 `CAPTURE_STOPPED`，同时 capture 侧 `/api/v1/cdc-captures`
报告 `ADMISSION_READY / HEALTHY`——即全局就绪，该任务的存储快照早已过期。

修复：worker 侧同时参考**本进程当前观测到的 capture 状态**；capture 侧不再用这个快照给排队设闸。
代价有界且可观测：worker 的准入等待（`poll("B")`，`90 s` 上限）会失败关闭为 `PAUSED` 并带原因，
而不是把任务静默悬在 `QUEUED`。

## 5. 波动收敛：按并发波次对齐分片数

`BootstrapSnapshot.alignedChunkStep`：自然片数 `n = ceil(span / chunkRows)`，若 `n % waveWidth != 0`，
把片数**向下取整到整波**并加宽每片以覆盖同样的 key 区间（至少保留一波）。

`128,000` 行、`10,000` 行/片、`waveWidth = 4`：`13` 片 → `12` 片，`4` 波 → `3` 波，覆盖不变。
单元测试 `BootstrapSnapshotChunkAlignmentSpec`（7 条）钉住：完整覆盖、整波性、不因对齐退化成单片、退化输入无操作。

## 5b. 修复后实测（`bench-104`，6/6 完成）

`bench-104` = 波次对齐 + 派发/就绪修复，capture `bench-93`，表名 `bench_s7` 之前的一轮（`p10r`，前缀 `bench_s6_snap`）：

| 口径 | 修复前（`bench-101`，6 次） | 修复后（`bench-104`，6 次） |
| :--- | ---: | ---: |
| `rows_complete` 中位 | `10.87 s` | **`7.78 s`** |
| `rows_complete` 极差 | `7.50 .. 15.28 s` | `7.49 .. 12.66 s` |
| `CHUNKS_DONE` 中位 | `1,042 ms` | `1,043 ms`（不变，符合预期） |
| **`CHUNKS_DONE` 最大值** | **`3,393 ms`** | **`1,850 ms`**（降 `45%`） |
| `CHUNKS_DONE` 极差 | `2,439 ms` | `1,783 ms` |

**波次对齐按预期只压缩尾部，不动中位。** 这是它该有的行为：3 波与 4 波的中位差别不大，被削掉的是
"多出来的那一波"（`3,393 → 1,850 ms`）。同时 `CHUNKS_DONE` 出现过一次 `67 ms`——那是分片极小或复用了已完成分片，
不应当作正常样本。

**但 `B_READY` 变成了新的瓶颈**：修复后该相位中位 `6,170 ms [5,426 .. 11,200]`（修复前 `90 ms`）。
原因是 5 s 的固定退避：第一次 `capture.subscribe` 撞上 `CAPTURE_SUBSCRIPTION_NOT_READY`，然后整整等 5 s。
已改为递增退避 `250 ms → 500 ms → 1 s → 2 s → 4 s → 8 s`（总窗口 `~24 s`，预算 `8` 次），
单元测试 4 条钉住"起点小、总窗口够、封顶 8 s、其他原因不受影响"。
**这一改动的效果未测到**——部署 `bench-105` 后环境进入下一节的阻塞状态。

## 5c. 递增退避实测（`bench-105`，6/6）

| 镜像 | `rows_complete` 中位 | `to_streaming` 中位 | bootstrap 内部中位 |
| :--- | ---: | ---: | ---: |
| `bench-101`（改前） | `10.87 s` `[7.50 .. 15.28]` | `11.48 s` `[8.00 .. 16.00]` | `1.75 s` |
| `bench-104`（波次对齐，**固定 5 s 退避**） | `7.78 s` `[7.49 .. 12.66]` | `8.63 s` `[8.03 .. 13.19]` | `8.03 s` |
| **`bench-105`（波次对齐 + 递增退避）** | **`7.14 s` `[6.72 .. 11.13]`** | **`7.66 s` `[7.24 .. 11.64]`** | `7.06 s` |

**结论一：端到端 `10.87 → 7.14 s`（`-34%`），但改善来源不是快照。** 快照阶段 `CHUNKS_DONE` 三轮都在 `1.0 s` 左右，
变的是"受理 → 首个 step"那一段：`bench-101` 里它占 `6 ~ 11 s`（派发 `60` 次后放弃 + 就绪自锁），现在几乎消失。

**结论二：bootstrap 内部反而变慢了（`1.75 → 7.06 s`），且瓶颈换成了 `B_READY`。** `bench-105` 上
`B_READY` 中位 `5,388 ms [2,694 .. 9,135]`，`CHUNKS_DONE` 只有 `974 ms [87 .. 1,782]`。
`B_READY` 是"发起订阅 → 捕获把 `B` 位点封好"，而这一轮它几乎全部花在 `CAPTURE_SUBSCRIPTION_NOT_READY` 的
重试上：递增退避的等待值 `250 / 500 / 1000 / 2000 ms` 叠加正好落在几秒量级，与实测吻合。

**这是一个必须写下来的取舍，而不是"修好了"**：把 `6 ~ 11 s` 的**静默停摆**换成 `~5 s` 的**可见等待**，
净收益 `-3.7 s` 且不再有永久悬置的任务。真正的根治是让订阅行在受理时同步可见，
即给 `CaptureControlClient.subscribe` 接上已经存在但**无人调用**的 `CdcCaptureRuntime.ensureSubscription`
（`grep` 全仓无任何调用点），本轮未做。

**结论三：`CHUNKS_DONE` 的最小值 `87 ms` 是异常样本**，不该当作正常分片耗时——它出现在分片极小或复用了已完成分片的
情形，三轮重复都出现过，需单独排查。

## 5d. 阻塞缺陷（已绕过，未修复）：capture 重启后新表无法建立订阅

`bench-105` 上第一次提交即失败，日志序列：

```text
Bootstrap starting taskId=df90145d table=bench_s7_snap_r1 initialPhase=QUEUED
FAILURE code=capture_not_ready  CaptureAdmissionException: CAPTURE_SUBSCRIPTION_NOT_READY   (x4, 按新退避 0.3/0.5/0.8/1.3 s)
-> PAUSED, failureCode=checkpoint_rejected
```

定位到的代码路径（`SharedMySQLCapture.subscribe`，`sharedLogOnly` 分支）：

```scala
if (sharedLogOnly.get()) {
  store.subscription(id).map(...).getOrElse(throw new CaptureAdmissionException("CAPTURE_SUBSCRIPTION_NOT_READY"))
}
```

即：在 shared-log-only 模式下，**订阅行必须由 capture 侧的 reconciler 预先建好**，`subscribe` 只做查表，
查不到就拒绝。capture 重启后，reconciler 没有为新任务建行，于是所有新表都被拒；重试预算耗尽后转为
`checkpoint_rejected`（另一个相位）。这是**可用性缺陷**，与本文修掉的两个"静默"缺陷同源：
瞬态条件被放大成永久失败。

**它后来自己恢复了**：`bench-105` 上重新提交的新表在 `~20 s` 内建流（探针 `bench_probe4`，300 行）。
因此 §5c 的 6 次 A/B 有效；失败的 `bench_s7_snap_r1` 是它在 capture 滚动期间被受理、随后被停的个例。

根因已定位到**客户端侧**而非服务端：`CaptureControlClient.subscribe` 同样只查表、查不到就抛
`CAPTURE_SUBSCRIPTION_NOT_READY`，而服务端建行要走 `CdcCaptureRuntime.ensureSubscription` ——
那个方法**全仓没有任何调用点**。所以"订阅行何时出现"完全取决于 `CdcTaskStore` 在受理时的 upsert 是否
已对 capture 可见，这是一个竞态。修复方案明确（让 `subscribe` 自己驱动建行），但会动到 capture 的准入语义，
需要单独一轮验证，本轮未做。

## 6. 未完成的部分（不许当成已完成）

| 项 | 状态 |
| :--- | :--- |
| 递增退避（`bench-105`）的效果 | **未测到**：环境进入 §5c 的阻塞缺陷，第一次提交即 `PAUSED / checkpoint_rejected`。 |
| §5c 的阻塞缺陷 | 未修。已在代码里定位到 `SharedMySQLCapture.subscribe` 的 shared-log-only 分支只查表、不建行；需要修 capture 侧 reconciler/admission 并重新验证。 |
| `6 ~ 11 s` 的受理段细分 | 只测到"在首个 step 之前"，未再细分到"派发等待"与"会话构建"。`SUBMITTED` 标记落在接收请求的 Pod，本次运行的日志里没有出现，说明该段主要在 capture 侧。 |
| 三阶段路线图的 P2（单表多流水线并发、状态库写入下沉）、P3 长尾对照（动态加表、万级冷表实机） | 未开始。注：万级冷表**已有受控套件**数据（`NICHE-BENCH-1`：`10,000` 表目录索引 `137 ms`，`9,980` 冷表激活 `0` 个 Actor，冷→热 `P99 = 264.61 ms`），但未在物理集群拉满。 |

## 7. 复现

```bash
# 1) 部署带打点的镜像后，跑 N 次干净快照（每次唯一表名，注册前先 drain）
python3 support/benchmark/live/p10b_measure.py --reps 6 --table bench_s5_snap --out results/p10r

# 2) 从两个 Pod 的日志里按 bootstrapId 关联阶段
python3 support/benchmark/live/p10i_timelines.py --since 30m --alias bench-103
```
