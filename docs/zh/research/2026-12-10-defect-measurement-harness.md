---
title: "三个测量装置自身的缺陷：数据看起来像产品问题，其实是探针在说谎"
subtitle: "2026-12-10 · 动态加表同台对照的取证过程"
date: 2026-12-10
tags: [measurement, harness, flink, timezone, concurrency, defect]
---

# 三个测量装置自身的缺陷

## 0. 为什么要单独立一条记录

动态加表这项对照，我前后跑了 **7 轮**才拿到可用的数字。前 6 轮的失败**没有一轮是产品问题**，
全部是测量装置自身的缺陷。如果只报告最后一次的数字，读者会以为这是一次顺利的实验；
如果只报告失败，又会被误读成产品不能用。两者的差别正好是本文的方法学主张：
**区分「系统不行」和「我看不见」**。

| # | 缺陷 | 症状 | 看起来像什么 |
| :---: | :--- | :--- | :--- |
| 1 | Flink 源表 DDL 缺 `server-time-zone` | `Global failure triggered by OperatorCoordinator`，作业无限 `RESTARTING`，5 张热表一行都写不进目标 | Flink 在 6 条 pipeline 下起不来 |
| 2 | 两个驱动进程并发写同一份产物 | 同一份 JSON 里出现旧表名、`healthy_stall_s=64.8`、`healthy_rows_during_add=-2084` | Pekko 加表时把热表写崩了 |
| 3 | `pkill` 未真正终止进程 | 被「杀掉」的驱动在 10 分钟后仍然写完盘并覆盖新结果 | 数字不可复现 |

## 1. 缺陷一：缺一个选项，被报成「作业全局失败」

Flink 侧报的是：

```text
org.apache.flink.util.FlinkException: Global failure triggered by OperatorCoordinator for
  'Source: src_dyn_h3_r1[7] -> ... -> Sink: sink_dyn_h3_r1[9]'
```

这句话里没有任何一个词指向时区。真正的 `Caused by` 在堆栈最底部：

```text
Caused by: org.apache.flink.table.api.ValidationException: The MySQL server has a timezone offset
  (28800 seconds ahead of UTC) which does not match the configured timezone Etc/UTC.
  Specify the right server-time-zone to avoid inconsistencies for time-related fields.
```

`28800 s = +08:00`，即源库在 CST，而 `mysql-cdc` 源默认按 `Etc/UTC` 校验。修法是一行：

```text
'server-time-zone' = 'Asia/Shanghai'
```

仓库里**所有能跑的 Flink 脚本**（`p9_1_flink_poison.sh`、`p9_3_multitable_matched.sh`）都带这个选项，
只有我新写的 `p9_4_dynamic_add.py` 漏了。

**这条同时纠正了一处旧记录。** 此前我把 `p9_1b_flink_poison_reps.sh` 的失败记成
「`OperatorCoordinator` 全局失败，原因未定位，已放弃该路径，不要重试」。现在知道真因就是这一个缺失的选项。
也就是说，当时我放弃的不是一条坏路径，而是一条**本来能跑**的路径——代价是毒丸实验改用原脚本串行跑，
多花了约 24 分钟。

## 2. 缺陷二：并发写同一份产物

症状是同一份 `pekko-rep1.json` 里出现**互相矛盾**的字段：

```json
{"tables": ["dyn_h1", "dyn_h2", ...], "healthy_stall_s": 64.8, "healthy_rows_during_add": -2084}
```

三个证据指向「这不是一次运行的数据」：

1. 表名是**旧命名**（`dyn_h1` 而不是 `dyn_h1_r1`）——说明写它的是打补丁之前的进程；
2. `healthy_rows_during_add` 是**负数**——这只可能发生在表在采样期间被 `DROP` 重建，合计行数下降；
3. 同一个 rep 的 `.log` 文件里明确写着 `stall=0.0 / rows=265`，与 JSON 不符。

根因：我 03:19 启动的驱动在 03:28 被 `pkill` 过一次，但它没死（见缺陷三），
而我 03:21 又启动了第二个驱动。两个进程写同一个 `results/p9_4/pekko-rep1.json`。

修法两条，缺一不可：

- **锁**：`run_dyn.sh` 用 `mkdir` 做互斥（`results/<out>/.driver.lock`），拿不到锁就拒绝启动并说明原因；
- **每次运行独立输出目录**：`run_dyn.sh results/p9_4b pekko:1 flink:1 ...`。
  这样比较两次运行是**两个目录的 diff**，而不是一场「哪个文件是哪次写的」的争论。

第二条是我上一轮就该做的：`p10b_measure.py` 早就有 `.lock`，而这次我复制它的结构时把这一条丢了。

## 3. 缺陷三：`pkill` 没杀掉，而我以为它死了

`pkill -f p9_4_dynamic_add` 返回 0，`pgrep` 当时也确实空了，但进程仍在跑。原因是那个进程
以 `setsid nohup` 启动，`pkill` 匹配不到每一个形态。两次尝试后，真正的做法是按 PID 确认：

```console
$ ps -o pid,stat,etime,command -p $(pgrep -f "p9_4_dynamic_add|run_dyn")
  PID STAT     ELAPSED COMMAND
25341 SNs        01:22 /bin/bash ./run_dyn.sh flink:1 flink:2 flink:3
38196 SN         00:03 python3 ./p9_4_dynamic_add.py --arm flink --rep 2 ...
$ kill -9 25341 38196
```

这里的教训不是「要用 kill -9」，而是：**「我杀掉了它」必须是一个被验证的事实，而不是一个被假设的事实。**
这和我前面批评探针「只跑一次、只看 stdout」是同一类错误，只是这次我自己犯了。

## 4. 三个缺陷的共同点

三者都满足同一个形状：**装置出错时产生的信号，与「产品出错」的信号长得一样**。

| 装置出错 | 产品出错时也会看到 |
| :--- | :--- |
| 缺时区选项 | 作业起不来、目标无数据 |
| 并发覆盖产物 | 数字互相矛盾、出现负增量 |
| 进程没死 | 同一次实验出现两种结果 |

因此这三条不能只写在「实验环境」一节里当作脚注。它们的正确处理方式是：
**在报告任何一项数字之前，先用一个可独立验证的判据排除装置自身的错误。**
本项目已积累的判据是：

- 每张表 `source` 与 `mirror` 行数必须相等（排除「快照没灌满」）；
- `healthy_rows_during_add` 必须为正（排除「表被重建」）；
- 同一 rep 的 `.log` 摘要与 `.json` 必须一致（排除「文件不是同一次运行写的」）；
- 目标表在 `STREAMING` 之前不采信任何吞吐数字。

## 2. 第二批（`p2_apply_sweep` 三臂对照期间的五个新缺陷）

| # | 缺陷 | 症状 | 看起来像什么 |
| :---: | :--- | :--- | :--- |
| 4 | 只重启 worker，不重启 capture | 9/9 次 `never reached STREAMING`，`No coordinator found ... Total [9] buffered messages` 刷了 3,980 次 | 三个臂全部跑不动，像产品不支持 |
| 5 | 每个 rep 结束时不停表 | 同一臂内基线逐 rep 升高；第 6 个 rep 时新表会在 `capture_not_ready` 上耗尽 8 次退避（~42 s）而被 `PAUSED` | `sub-span` 或 `apply-parallelism` 不稳定 |
| 6 | 偶数个样本也报「中位」 | `n=2` 的 `[1264, 1355]` 被报成中位 `1355`（取的是上中位数，实际就是较大值） | 看起来像一个中心趋势，实际只是较大的那个样本 |
| 7 | 镜像在 arm64 上构建、集群是 x86_64 | `exec /opt/docker/bin/pekko-cdc-worker: exec format error`，Pod `CrashLoopBackOff` | 新代码启动就崩，像改坏了一行 |
| 8 | 用 jar 做 `grep` 判断代码是否在镜像里 | `grep -c` 返回 `0`，于是我一度判断「部署的是旧镜像」 | 代码没打包进去 |

### 缺陷 4：测量脚本自己的 `rollout restart` 把集群劈成了两座岛

这是本批最贵的一条：它直接葬送了 7 与 8 两个实验的九次运行。根因不在扫描脚本的逻辑里，而在它的
**前置动作**——换臂时要 `rollout restart deploy/pekko-cdc-worker`，两个 worker 一起被换掉，而 capture
没有重启，于是 capture 留在了一座没有 `worker` 角色成员的集群上。完整因果链、证据链与修复见
[`2026-12-10-defect-cluster-split-island.md`](2026-12-10-defect-cluster-split-island.md)。

修复分两层，缺一不可：

1. **环境**：发现对称（一个 headless Service 选中两个角色）。
2. **脚本**：`roll()` 之后立即断言 `assert_cluster.py`——一个集群、两个角色都在、成员数正确，
   不满足就 `exit 2`。**一个测量脚本必须验证它所依赖的前置条件，而不是假设它。**

### 缺陷 5：不停表，于是后一个 rep 测的是更重的前置负载

`p2_ktput.py` 每个 rep 建一张新表，跑完就留在 `STREAMING` 里。九个 rep 下来留了 9 张活表，
而同时段看到的两个 `capture_not_ready` 耗尽都出现在后段的 rep。

这不是猜测：本轮 9 个 rep 中恰好 2 个失败，且都在后来的臂（`k4a1` 的 rep2、`k1a4` 的 rep2）。
更重要的是它是**系统性**的——它让同一臂内的 rep 之间不可比，而「中位数」这个统计量假设它们可比。

修复：每个 rep 结束后 `cancel_tables([table])`。在修好之前，不允许把任何一臂的中位数写进论文。

### 缺陷 6：“中位数”在偶数样本上不是中位数

```python
report["e2e_median"] = vals[len(vals) // 2]   # n=2 -> vals[1] -> 较大的那个
```

这个错误不会报错，只会安静地把一个极值当成中心趋势。`k4a1` 的 `n=2` 因此被写成
`median 1355 [1264 .. 1355]`——看上去完全合理。

修复：`n >= 3` 才计算中位数，否则写 `None` 并显式报出样本与极差；同时把 `n`、`e2e_samples`、
`failed_reps` 写进产物 JSON。

### 缺陷 7：跨架构构建不报错，只在运行时报 `exec format error`

在 Apple Silicon 上 `docker build` 得到的镜像，推到 `x86_64` 节点上加载**完全成功**，
`docker load` / `kubectl set image` 都无异常，直到 Pod 启动才报：

```text
exec /opt/docker/bin/pekko-cdc-worker: exec format error
```

这句话很容易被读成“入口脚本坏了”或“新代码崩了”。修法：`docker buildx build --platform linux/amd64`，
并在推送前用 `docker image inspect <tag> --format '{{.Architecture}}'` 断言 `amd64`。

### 缺陷 8：用 `grep` 查 jar，然后相信了那个 0

排查“镜像里到底有没有对账代码”时，我执行了：

```bash
grep -ac "reconciled RUNNING tasks" /opt/docker/lib/cn.xuyinyin.pekko-cdc-worker-0.1.jar
# -> 0
```

并据此否定了“代码不在镜像里”这个假设。**这个判据是无效的**：zip/jar 的条目是压缩的，
字符串不会以明文出现在字节流里。一个返回 0 的 `grep` 既不能证明“没有”，也不能证明“有”。

正确的判据是时间戳与提交的先后关系（jar 内嵌时间 vs 该行代码的提交时间），
或者解包后再看。本条与上一条共享同一个教训：
**一个看起来“没有”的探针结果，不能当作否定证据。**
