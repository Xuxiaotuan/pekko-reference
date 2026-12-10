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
