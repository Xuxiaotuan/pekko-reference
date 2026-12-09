# P10 补测：Flink 并行度扫描 + 归属接管对照（2026-12-10）

> 目的：把论文 §8.2.2 里唯一一条"未测"的对照（匹配并行度）补上，并给 §8.2.13 的三个修复留下可复现的改前/改后记录。
> 全部数字来自本机三次重复或集群同一脚本，原始 JSON 在 `support/benchmark/live/results/`（见各节"原始数据"）。

## 1. Flink 并行度扫描（`p10g`）

脚本：[`p10g_flink_parallelism.sh`](../../../support/benchmark/live/p10g_flink_parallelism.sh)

- 同一节点、同 cgroup（每 Pod `cpu 1 / 1 GiB`）、同一 MySQL 实例；`bench_p{par}_r{rep}`。
- 每次独立建表 + 独立 `server-id` 段（`6{rep}{par}1-6{rep}{par}4`），避免重复读同一张表。
- 完成时间 = 目标表行数达到 `128,000` 的时刻（`bench.py watch`，`100 ms` 采样）。
- `parallelism` 通过 `SET 'parallelism.default' = 'N'` 注入；`4` 是本 footprint 的上限（2 TM × 4 slot）。

| `parallelism` | 3 次样本 | 中位 | 极差 | 吞吐 |
| :---: | :--- | ---: | --- | ---: |
| `1` | `24.788 / 24.672 / 25.001` | `24.788 s` | `1.3%` | `5,164 rows/s` |
| `2` | `16.623 / 21.778 / 16.667` | `16.667 s` | `31%` | `7,680 rows/s` |
| `4` | `12.835 / 14.572 / 12.403` | `12.835 s` | `17%` | `9,972 rows/s` |

- `p1` 的 `1.3%` 极差是这一轮最干净的一段：Flink 侧可复现，`25.23 s`（2026-12-09）与 `24.788 s`（本轮）实质相同。
- `p2` 有一次 `21.778 s` 离群（首行也慢到 `13.919 s`），因此 `p1 → p2` 的 `1.49x` 应以"约 `1.5x`"读。
- **原始数据**：节点 `/tmp/flink-bench/results/p10g/rep{1..3}_p{1,2,4}.json`（提交日志同目录）。

## 2. Pekko 侧同轮次锚点（`p10b_measure.py`）

先 `drain` 到零活跃任务，再注册；`rows_complete` 与 `first_row` 分开计时。同一脚本在改前/改后两个镜像上各跑 3 次：

| 镜像 | 样本（`rows_complete` s） | 中位 | 成功 |
| :--- | :--- | ---: | :---: |
| `capture:bench-92` / `worker:bench-96` | `7.493 / 8.718 / 11.746` | `8.718 s` | `3/3` |
| `capture:bench-92` / `worker:bench-97` | `10.867 / 8.694 / 8.590` | `8.694 s` | `3/3` |
| **合并 `n=6`** | `7.493 / 8.590 / 8.694 / 8.718 / 10.867 / 11.746` | **`8.706 s`** | `6/6` |

- 合并中位对应吞吐 `128,000 / 8.706 ≈ 14,703 rows/s`。
- 极差 `7.493 ~ 11.746`（`57%`）：Pekko 单表快照的波动远大于 Flink 的 `p1`（`1.3%`）。这是本轮最需要写进论文的不确定性，也解释了 `3.17x` 与 `2.84x` 的差异。
- **原始数据**：节点 `/tmp/flink-bench/results/p10b_final/`（`bench-96`）、`results/p10b_b97/`（`bench-97`）。

## 3. 匹配并行度的比值（中位/中位）

| 对照 | Flink 中位 | Pekko 中位 | 比值 | 区间（交叉极差） |
| :--- | ---: | ---: | :---: | :--- |
| `p1` | `24.788 s` | `8.706 s` | `2.85x` | `2.11x ~ 3.31x` |
| `p2` | `16.667 s` | `8.706 s` | `1.91x` | `1.42x ~ 2.22x` |
| `p4` | `12.835 s` | `8.706 s` | **`1.47x`** | **`1.06x ~ 1.94x`** |

**结论的写法**：`p4` 下"中位仍有 `1.47x`、区间下界接近持平"。旧引用的 `1.16x` 对应 Pekko 约 `10.8 s` 的一轮，Flink 侧未变（`12.52` → `12.835 s`），因此差异来自 Pekko 侧，不可跨轮次相减。

## 4. 归属接管改前/改后（`p10f`）

脚本：[`p10f_claim_adopt.py`](../../../support/benchmark/live/p10f_claim_adopt.py)。固定流程：建表并灌 `20,000` 行 → 首建到 `STREAMING` → 取消 → **只**重建空目标表 → 用**同一个表名**再提交。

| 镜像 | 取消后归属行 | 同名重提 | 输出 |
| :--- | :--- | :--- | :--- |
| `bench-95`（改前） | `1` 条（`3316a9c6…`） | `PAUSED`，`failureCode=target_owner_conflict` | `FAIL` |
| `bench-96`（改后） | `1` 条（`612d59e1…`） | `STREAMING`，归属行为新任务 `fe0687ec…` | `PASS` |
| `bench-96`（再跑，从"改前"留下的卡死态开始） | 旧行 `3316a9c6…` | `STREAMING`，归属行被新任务接管 | `PASS` |
| `bench-97`（最终镜像） | `1` 条 | `STREAMING`，归属行被新任务 `dd17e71b…` 接管 | `PASS` |

第二行没有手工清表也能通过：这正是"空目标上的归属行不构成所有权"这条规则要保证的行为。改前的 `bench-95` 还顺带证明了另一件事——**集群取消路径不会释放归属行**，所以任何"取消时释放"的修复都必须先让 `stepAsync` 有终态收尾，而不是加一个 hook。

## 5. 未闭合项（本轮新增）

| 项 | 现状 | 建议 |
| :--- | :--- | :--- |
| `p2` 有一次 `21.778 s` 离群，原因未定位 | 首行同步变慢（`13.919 s`），说明不是尾段问题 | 若要写趋势，`p2` 至少要 `5` 次 |
| Pekko 快照极差 `57%` | `bench-96/97` 两个镜像各 3 次都出现 | 需要定位是否为快照分片分配不均（`planChunks` 与论文原值不符可能同源） |
| 集群取消不释放归属行 | 已由"空目标可接管"绕开 | 正确做法仍是给 `stepAsync` 补终态收尾 |

## 6. 原始数据存档

节点上的 `/tmp/flink-bench/` 是临时目录，本轮跑完后已复制回仓库：

```
support/benchmark/live/results-2026-12-10/
  p10g/            Flink parallelism 1/2/4 各 3 次（每份 JSON + 提交日志）
  p10b_final/      Pekko 快照 3 次（worker:bench-96）
  p10b_b97/        Pekko 快照 3 次（worker:bench-97）
  p10f/            bench-96 上的接管对照（PASS）
  p10f_before/     bench-95 上的接管对照（FAIL / target_owner_conflict）
  p10f_after2/     bench-96 从卡死态再跑（PASS）
  p10f_b97/        bench-97 上的接管对照（PASS）
  p10g.out / p10h.out / p10h97.out / p10f_*.out   各轮完整控制台输出
```

镜像与时间点：

| 角色 | 镜像 | 说明 |
| :--- | :--- | :--- |
| Capture | `pekko-cdc-capture:bench-92` | 本轮未改 |
| Worker（改前） | `pekko-cdc-worker:bench-95` | 含 D1/D2 修复，不含归属接管 |
| Worker（改后） | `pekko-cdc-worker:bench-96` | 含 `adoptClaim` |
| Worker（最终） | `pekko-cdc-worker:bench-97` | `bench-96` + `FENCE_RESEND` 进入可观测事件集合 |
| Flink | `flink:1.20.0-scala_2.12` + `mysql-cdc:3.6.0-1.20` | 1 JM + 2 TM，`parallelism` 由 `SET 'parallelism.default'` 注入 |
