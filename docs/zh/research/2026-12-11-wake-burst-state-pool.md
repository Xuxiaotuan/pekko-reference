# 2026-12-11 万表激活为什么慢：三个串行点，不是 Actor 不够并发

## 结论

单张空表的 bootstrap 本体很快：`SNAPSHOT_MARK` 里 `REGISTERED` 的 p50 = 0 ms、`B_READY` 的 p50 = 124 ms。
7,175 张排队表卡住，是因为**三处代码把并发折成了串行**，每一处单独都能把吞吐压到接近 0。

| # | 串行点 | 现场证据 | 改法 |
|---|---|---|---|
| A | 激活器每 pass 唤醒**全部** 3,025 张表 | `ShardedTaskActivator reconciled candidates=3025 routed=3025`，随后单 Pod 上 `Connection is not available, request timed out after 15000ms` 各 59/62 次 | 每次唤醒 32 张 + 游标轮转（`WakeOrder`） |
| B | capture 每注册**一张**表就做一次全目录路由校验 | 线程栈停在 `registerAnchored → verifiedOffsetSequence → routes`；reconcile pass `runningForMs=264497`，单线程烧掉 62 s CPU 在 `StringValueEncoder.getBytes` | 路由校验每页做一次（`checkRouting = false`） |
| C | 激活器 tick = 30 s | `ShardedTaskActivator pass still running after 30s; skipped this tick (skips=58)` | tick 30 s → 1 s（pass 本来就有 `ActivatorSweepGate` 单飞保护） |
| D | 一次 `subscribeBatch` 失败会丢掉**整页** 256 条准入 | `CDC capture batch subscribe deferred size=238 reason=requirement failed: capture proof references a missing frame`；同时 6,079 条订阅停在 `QUEUED` | 批量失败不再标记整页为已处理，回退到逐条准入，坏表单独隔离 |

配套：单 Pod state 连接池 6 → 12（`CdcJdbcConnections.state`）。6 条低于流水线自己配置的并发度
（`snapshot-steps + tail-steps`），是唤醒风暴变成排队的直接原因。

## 修复前（同一天 23:55–23:59）

4 个 worker Pod 全部 `1/1 Running`，capture `maxActiveSteps=32`：

```
23:55:50 stream=2825 queued=7175
23:56:20 stream=2825 queued=7175
23:56:50 stream=2825 queued=7175
23:57:20 stream=2825 queued=7175
23:57:51 stream=2825 queued=7175
23:58:21 stream=2825 queued=7175
23:58:51 stream=2825 queued=7175
23:59:21 stream=2825 queued=7175
```

**7 分 30 秒，激活 0 张。** 这解释了之前几天的"逐级衰减"：不是表越多越慢的排队曲线，
而是唤醒批次越大、连接池与路由校验越彻底被打穿，成功数就越接近 0。几百张表时碰撞概率低，看起来"还能跑"。

## 修复后

改动按 A → B → D 的顺序上线，每步都在集群上测了，所以能看到每一步的增益：

| 阶段 | 区间 | 增量 | 折算 |
|---|---|---|---|
| 只改 A（唤醒 32 + 池 12 + tick 1s） | 00:00:27 → 00:03:28 | 2848 → 3109 | **+261 / 3 min ≈ 87 /min** |
| 加上 B（路由校验每页一次） | 00:05:05 → 00:07:35 | 3188 → 3264 | +76 / 2.5 min ≈ 30 /min（期间滚动重启） |
| 加上 D（整页失败不再丢） | 00:09:25 起 | — | 上线后 4 min 内 `deferred` 计数为 0 |

峰值一段（00:01:27 → 00:01:57）是 **+91 / 30 s ≈ 180 /min**，说明只要准入链不断，单页 256 条的节奏是能起来的。
但区间平均仍只有几十张/分钟，因为期间我在反复滚动镜像，每次 capture 重启都会把在跑的订阅重置回 `QUEUED`。

> 结论边界：这三处修复把"完全不前进"变成了"稳定前进"，但 1 万张表还没到秒级/分钟级。
> 现在压住它的是第 D 条背后的数据问题——`capture proof references a missing frame`。

## 20 分钟静默窗口（00:21 → 02:07，无任何重启）

```
00:21:39  3953 / 10000
02:07:22  4730 / 10000      +777 / 106 min ≈ 7.3 /min
```

短窗口里能跑到 80–155/min，跑一小时却掉到 7.3/min。这不是"表越多越慢"，是**准入链在积累失败**：
同一时刻 capture 侧 `deferred`（批量准入被拒）**367 次 / 5 分钟 ≈ 1.2 次/秒**，
而 5 分钟内 worker 侧 `Bootstrap starting` 只有 36 次。

## 决定性数据（只读查询，2026-12-12 02:07）

```
pekko_capture_log          seq 1..53149，实际 41,715 行  -> 缺 11,434 帧
pekko_capture_log_pinned   0 行
readers                    next_seq=53150
subs B_PENDING             0        <- capture 侧根本没建出行
control 投影 state=QUEUED  5,964    <- 全卡在"等待准入"
consumers                  4,734
```

两件事因此可以定性：

1. **`pekko_capture_log_pinned` 是空的**。`lookupFrameRow` / `lookupBySourceKey` 都把它当作"分区被回收后的兜底"，
   但一旦真的发生回收，兜底里什么都没有，引用就直接断。
2. **缺的 11,434 帧落在 `floor` 之上**。`verifyChain` 的容忍条件是
   `toleratedGap(seq) = seq < floor || anchorAttests(seq)`；启动观测到 `ackFloor=42212`，日志最大 seq=53149，
   所以 42212..53149 之间被回收的帧一律不被容忍；`anchorAttests` 也必然为 false（它要求 `seq < ckptSeq`
   且 checkpoint 锚帧本身还在）。

结论：**回收与证明链的 floor 没有一起推进**。`checkpointAndReclaimHistoricalAcks(retainRecentAcks=256)` 删的是
"最新 256 条之前"的 ACK——在 5 万级 seq 上是 52,893 以下的一大段，而 floor 停在 42,212。
每回收一轮就有更多帧落进"已删但 floor 未过"的区间，`verifyChain` 逐次硬失败，准入永久卡住。

这条我没有动：它是密码学证明链的容忍语义 + 回收策略，改错会静默放过真正的缺口（那正是论文 §8 要证明的东西）。

## 仍未解决

- **`capture proof references a missing frame`**：这是现在真正压住吞吐的错误。`verifyBarrier` 会为某个 barrier
  去找对应的 frame 行，找不到就抛 `IllegalArgumentException`。日志分区被 `maintainPartitions` 回收过之后，
  历史 barrier 引用的 frame 已经不在了。要么让校验对"已回收区间"宽容，要么在回收时同时清理引用。
  这一条没有在这次修：它属于数据保留语义，改错了会静默放过真正的缺口。
- `CdcPlatformLimits` 硬性要求 `snapshotSteps + tailSteps <= 32`。本轮 16/16；`64/64` 会让 capture
  启动即崩在 `CdcPlatformLimits.<init>`（已踩过，别直接改大）。
- `verifiedOffsetSequence` 的路由校验即使每页一次，仍是 `O(目录)` 次查询（1 万表 ≈ 1 万次 `routes`）。
  要真正做到秒级，需要把它改成一条集合查询（`GROUP BY table_name HAVING COUNT(*) > 1` 找重叠区间），
  而不是逐表调用 `routes`。
- 每张空表的 bootstrap 仍有约 18 s（`Bootstrap starting → B_READY`）。这 18 s 不在 SQL 里，
  在 `cdc-graph-blocking`（32 线程）上排队：200 多个 bootstrap 同时在飞，每个要串行走十几个阻塞步骤。

## 复现命令

```bash
# 每次 pass 唤醒多少张（修复前 3025，修复后 128）
kubectl -n bigdata-lab logs deploy/pekko-cdc-worker | grep "ShardedTaskActivator reconciled" | tail -3

# 池等待（修复后应为 0）
kubectl -n bigdata-lab logs deploy/pekko-cdc-worker | grep -c "Connection is not available"

# capture 侧 pass 是否卡死（修复前 runningForMs 每次 +2.5s 递增到 264s）
kubectl -n bigdata-lab logs deploy/pekko-cdc-capture | grep -E "wedged|coalesced" | tail -3

# 进度
mysql ... -e 'SELECT SUM(phase="STREAMING"), SUM(phase="QUEUED") FROM pekko_cdc_tasks_v1
              WHERE table_name LIKE "coldx\_%"'
```
