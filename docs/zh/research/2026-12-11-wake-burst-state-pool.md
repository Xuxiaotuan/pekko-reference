# 2026-12-11 万表冷启动观测与代码复核

## 历史观测

以下数字来自早期部署。多个窗口跨越滚动更新，不能用来估计单项改动的收益，也不能代表本次本地修改后的性能。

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

这 211 秒内，STREAMING 表数没有净增长。当时出现过单轮唤醒 3,025 个任务、连接等待超过 15 秒的日志。Capture 的一次调度运行了 264,497 ms，线程采样命中 `registerAnchored → verifiedOffsetSequence → routes`。单次采样无法将线程累计 CPU 时间分摊到某个方法。

历史部署先限制每轮唤醒、把调度周期从 30 秒改为 1 秒，并将 state 连接池上限从 6 调到 12（A）。随后把路由校验改为每页一次（B），并在批量失败时回退到逐条准入（D）。

| 阶段 | 区间 | 增量 | 折算 |
|---|---|---|---|
| 只改 A（唤醒 32 + 池 12 + tick 1s） | 00:00:27 → 00:03:28 | 2848 → 3109 | **+261 / 3 min ≈ 87 /min** |
| 加上 B（路由校验每页一次） | 00:05:05 → 00:07:35 | 3188 → 3264 | +76 / 2.5 min ≈ 30 /min（期间滚动重启） |
| 加上 D（失败逐条回退） | 00:09:25 起 | — | 上线后 4 min 内 `deferred` 计数为 0 |

| 滚动更新期间 | 00:13:17 → 00:18:17 | 3527 → 3926 | 约 79.8 张/分钟 |
| 长窗口 | 00:21:39 → 02:07:22 | 3953 → 4730 | 约 7.35 张/分钟 |
| 后续窗口 | 02:07:22 → 12:55:49 | 4730 → 4975 | 约 0.38 张/分钟 |

00:07:24 有一页 238 个请求因 `requirement failed: capture proof references a missing frame` 推迟。02:07 的 367 条日志合并统计了 `deferred` 和 `wedged`，不能当作批量拒绝次数。此前记录的 36 次 Worker 启动属于另一时间窗口。

## ACK 证据边界

02:07 的活动日志序号为 1 至 53,149，共 41,715 行，pinned 表为空，next_seq 为 53,150。B_PENDING 当时为 0，控制表有 5,964 条 QUEUED，消费者数量为 4,734。三个计数对应不同对象。

- 序号跨度与行数之差 11,434 无法说明缺失的类型、位置、原因或引用关系。最大序号尚未达到首个分区上界 100,000，pinned 为空不能证明归档失效。
- 证明链的 floor 取活动表与归档表的最小 ACK 序号。启动观测的 ackFloor 不能代替该值。保留 256 条 ACK 也不能用最大日志序号减 256 来推算删除位置。
- 本地双连接测试复现了验证父帧期间 GC 提交的竞态。缺帧时重新读取一次 checkpoint，仍要求缺口低于原保留边界，或由可读取且摘要匹配的更新锚点覆盖。线上归因仍需关联 head、from、missingSeq、floor 和 checkpoint。

## 本地修复与待验证事项

- 调度按实际消耗推进数据库游标，独立轮转流式任务。`candidatePage` 限制单轮数量，`maxPendingOperations` 限制未完成的兜底请求。请求超时后 Actor 可能仍在执行。
- 路由目录使用一个 SQL 快照读取，仍逐项检查屏障。每页在同一事务验证共享 ACK 并注册意图。单行拒绝移除对应请求后重试，共享故障触发退避。
- 批量 Marker 默认关闭。源控制表的 generation 容量不足时回退到单条写入。上线前需确认所有读端均认识 `SUBSCRIBE_BATCH`。
- 早期 18.2 秒样本包含多个启动阶段，无法据此判断线程排队占比。复测需要按完整任务 ID、时间戳和启动轮次分别测量等待连接、执行 SQL、Marker 往返及 Actor 调度耗时，同时记录大目录内存、事务持锁时长和端到端上线率。

## 复现命令

```bash
# 每次 pass 唤醒多少张（结合 candidatePage 和未完成请求数观察）
kubectl -n bigdata-lab logs deploy/pekko-cdc-worker | grep "ShardedTaskActivator reconciled" | tail -3

# 池等待（按 Pod 和时间窗统计超时）
kubectl -n bigdata-lab logs deploy/pekko-cdc-worker | grep -c "Connection is not available"

# capture 侧 pass 是否卡死（修复前 runningForMs 每次 +2.5s 递增到 264s）
kubectl -n bigdata-lab logs deploy/pekko-cdc-capture | grep -E "wedged|coalesced" | tail -3

# 进度
mysql ... -e 'SELECT SUM(phase="STREAMING"), SUM(phase="QUEUED") FROM pekko_cdc_tasks_v1
              WHERE table_name LIKE "coldx\_%"'
```
