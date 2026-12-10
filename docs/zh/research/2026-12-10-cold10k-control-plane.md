---
title: "10,000 张表的批量注册：控制面在 20 秒请求超时处断成两半"
subtitle: "2026-12-10 · 单表、单快照都很快，但这个规模下第一个倒下的不是数据面而是控制面"
date: 2026-12-10
tags: [benchmark, control-plane, scalability, 10000-tables, defect, timeout]
---

# 10,000 张表的批量注册

## 1. 做了什么

在物理集群上真的建出 **`10,000` 张源表 + `10,000` 张目标镜像**，然后用**一次**批量注册
（一个正则 `^cold_[0-9]{5}$`）要求系统把它们全部纳入复制：

| 步骤 | 结果 |
| :--- | :--- |
| 源端建表 | **`10,000` 张**，`931 s`（`~10.7 表/s`） |
| 目标端建镜像 | **`10,000` 张**，`287 s`（`~34.8 表/s`） |
| 注册时的 worker 常驻 | `762 MiB`（两个 Pod 合计） |
| 注册时的列表 API 延迟 | **`4 ms`**（空目录）→ **中位 `8 ms`**（目录约 `4,000` 行时，`min 3 / max 56`） |
| worker 常驻峰值（受理完成后） | `1,306 MiB`（两 Pod 合计） |
| **批量注册的 HTTP 响应** | **没有响应：`20 s` 请求超时** |
| 最终相位分布 | `QUEUED` `9,992` + `PAUSED` `8` |
| 服务端实际受理 | **最终 `10,000 / 10,000`，用时 `250.9 s`**，稳定期 `28 ~ 35 表/s` |

## 2. 第一个发现：批量注册在 20 秒处断开

调用 `POST /api/v1/cdc-tasks/batch` 之后，客户端拿到的是**空**（`curl` 在 `20 s` 处结束，无 body），
而 capture 侧的日志写得非常清楚：

```text
04:03:30.271 INFO [o.apache.pekko.actor.ActorSystemImpl]
  - Request timeout encountered for request [POST /api/v1/cdc-tasks/batch Strict(115 bytes)]
```

这不是「慢」，是**协议层面的失败**：Pekko HTTP 的服务端 `request-timeout` 是 `20 s`，
`submitBatch` 却在一个 Future 里同步地做「发现目录 → 正则匹配 → 逐表 `store.submit`」。
`10,000` 张表的规模下这个 Future 不可能在 `20 s` 内完成，于是：

1. 客户端**永远不知道**这次注册的结果（成功多少、失败多少、是否完成）；
2. 服务端**不会停**——它继续在后台逐表提交，这就解释了为什么任务数在我两次采样之间从
   `2,838` 涨到 `3,316` 再涨到 `3,932`；
3. 因此**同一次操作既没有成功语义，也没有失败语义**，只有一个无法观测的副作用。

对使用者的直接影响是最坏的那一种：**他重试就会重复提交，他不重试就不知道有没有生效。**

### 这不是「把超时调大」就能解决的问题

把 `request-timeout` 从 `20 s` 调到 `600 s` 只是把断点往后推。正确的形态是**异步作业语义**：
`submitBatch` 立刻返回一个 `batchId`，受理进度由它自己可查询（例如
`GET /api/v1/cdc-task-batches/{id}` 返回 `accepted/total`），就像本仓库对 bootstrap 已经做的那样
（`SnapshotTimeline` 的相位事件）。**本轮没有实现**，只登记。

## 3. 第二个发现：受理速率本身是控制面的上限

从监控采样看，受理的推进速率是 **`28.24 表/s`**（`t=0` 时 `4,211` 行 → `t=31.3 s` 时 `5,095` 行；
逐表一个事务，含 `pekko_cdc_tasks_v1` 写入 + `pekko_cdc_capture_subscription_v1` 投影）。
按这个速率，`10,000` 张表需要约 **`6` 分钟**——而客户端在第 `20` 秒就已经放弃了，
即**客户端在只走了约 `5%` 的时候就知道「什么都没有」**。

> 我最初按两次人工采样的时钟差估成 `6 表/s`，那是个**错的**估计（两次读数跨了不同的任务、时钟口径不一致）。
> 正确做法就是这里做的：同一进程内按 `t` 差值算速率。`28.24` 与 `6` 差 `4.7` 倍，足以改变「半小时级」与
> 「分钟级」的结论。

这条数字很值得写进论文，因为它把「万级表」的真实成本从「快照多快」搬到「受理要多久」：
单表快照是 `8 ~ 25 s` 量级、`CHUNKS_DONE` 是 `1 s` 量级，而**受理 `10,000` 张表是分钟量级（约 `6` 分钟）**——
比单表快照大一个数量级，但比本文件早期草稿里的「半小时」小得多。

## 3.5 第四个发现：10,000 张里有 8 张停车，原因又是**大小写敏感的字符串匹配**

受理是 `10,000 / 10,000` 全部完成的，但最终相位不是全 `QUEUED`：

| 相位 | 数量 |
| :--- | ---: |
| `QUEUED` | `9,992` |
| `PAUSED` | **`8`** |

这 `8` 张的 `failure_code` 全是 `unclassified_failure`（不可重试）。它们的 `failure_detail` 只有两种：

```text
6 张  IllegalStateException: bootstrap halted in phase=PAUSED
      code=automatic_recovery_exhausted: capture_not_ready
2 张  CdcPlatformException: SCHEMA_NOT_READY
```

两种都是**会自己好的条件**，却被判成永久失败。原因在 `ExecutionFailure.classifyMessage`：
片段匹配是 `message.contains(fragment)`，**大小写敏感**。

| 应匹配的片段 | 实际出现的写法 | 结果 |
| :--- | :--- | :--- |
| `CAPTURE_SUBSCRIPTION_NOT_READY`（大写） | `capture_not_ready`（小写，我本轮新加的升级原因） | 匹配不到 |
| `schema`（小写） | `SCHEMA_NOT_READY`（大写） | 匹配不到 |

所以这 8 张被 `PAUSED`。**这与本轮前面修掉的三个缺陷是同一个病**：
「会自己好的条件」被升级成「永久失败」，只是这次的原因不是枚举漏项，而是**字符大小写**。

修法：`classifyMessage` 改为对消息做一次 `toLowerCase(Locale.ROOT)` 再匹配（片段表也一并小写化），
并把 `SCHEMA_NOT_READY` 明确归入瞬态（它是「schema 还没发现」，不是「schema 不兼容」）；
终态的 `SCHEMA_EVOLUTION_REJECTED` 仍在瞬态判断**之后**才检查，以免被 `schema` 这个宽词吞掉。
10 条单元测试，其中三条直接以本节这两行 `failureDetail` 为输入。

**同时要记一个正面的验证：** 上面第一行 `code=automatic_recovery_exhausted: capture_not_ready`
里的 `capture_not_ready` 就是本轮新增的 `RECOVERY_EXHAUSTED` 事件带来的。改之前这里是
`automatic_recovery_exhausted: automatic_recovery_exhausted`——码和详情是同一句话，什么也没说。
现在它在 10,000 张表的规模上明确指出了「耗尽时等的是什么」。**没有这个改动，本节这 6 张表的原因根本查不出来**，
它们只会显示为同一个自指的字符串。

## 4. 第三个发现：我的准入分类修复在这里第一次被大规模验证

所有排队中的任务，`failure_code` 都是 **`admission_busy`**：

```text
cold_01551  QUEUED  admission_busy
cold_01560  QUEUED  admission_busy
cold_01554  QUEUED  admission_busy
```

这是本轮修复的直接效果。修复前这些行会写 `unclassified_failure`（不可重试），
意味着表会被**永久停车**；现在它们明确表达「容量不足，等一个槽位」，
而这个语义在这个规模下是唯一正确的——每 Pod 只允许 `snapshotSteps + tailSteps = 4`
个并发 bootstrap，`10,000` 张表必然要排队。

需要诚实标注的一点：`admission_busy` **可见**不代表这个队列是**高效**的。
本轮没有测「`10,000` 张表的排空时间」——按每 Pod `4` 个并发、单表快照 `8 ~ 25 s` 估算，
总排空时间在**小时级**，而 `cold10k.sh` 的观察窗口只有 `5` 分钟。这个数字**没有产出**，
不是「跑得快到测不出来」，而是我这一轮的窗口设计不够长。写在这里以免被误读。

## 5. 探针自身的四个缺陷（同一个晚上）

（本节之后补记了第五、第六个，见 §5b。）

这一轮为了拿到上面那几行数字，探针错了四次，全部属于「装置出错但信号像产品出错」：

| # | 缺陷 | 症状 | 修法 |
| :---: | :--- | :--- | :--- |
| 1 | `mysql` 包装函数漏 `-e` | 每条语句被当成**数据库名**：`Identifier name 'SELECT COUNT(*) ...' is too long`、`Access denied ... to database 'SELECT ...'`。所有计数返回**空**，而空与「没有行」无法区分 | 显式 `-e "$1"`；并把所有读取集中到 `cold10k_query.py`，不再套 3 层引号 |
| 2 | 内联 `python3 -c` 的 f-string 自我转义 | `SyntaxError: unexpected character after line continuation character`，`submitted/created` 从未打印 | 响应先落盘 `accept.json`，再用**不带嵌套引号**的 `%` 格式化 |
| 3 | 嵌套 f-string | `SyntaxError` × 2 | 同上，拆成两步 |
| 4 | `SRC_RAW`/`TGT_RAW` 与 `SRC`/`TGT` 的职责混淆 | 第一次跑时无法判断「源端到底建了多少表」 | 建表用 `_RAW`（不走 `-e`），计数只用 `cold10k_query.py` |

第 1 条最危险：**一个返回空的计数器会让人以为「系统什么都没做」**，而实际情况可能是
「我的查询根本没执行」。这就是为什么本轮之后，所有报告出来的数字都必须能由一个
**独立的、带断言的**查询复现。

## 5b. 又两个：同一个修复没有在同类工具间传播

### 5b.1 重复使用同名表 → 任务停在 `QUEUED`，且没有任何失败码

`p2_apply_sweep.sh` 的三个 arm 各跑三次，**九次全部 `never reached STREAMING`**：

```text
########## K=1 rep 1/3 (bench_k1_r1) ##########
  FAIL: never reached STREAMING
```

目录里它们是 `QUEUED`，`failure_code` 为空，worker 日志里**零条** `Bootstrap starting`，
capture 侧**零条** reconcile 告警。查订阅表：

```text
bench_k1_r1   CAPTURE_STOPPED
```

根因：**取消任务不会删掉它的 capture 订阅行**，而 `p2_ktput.py` 用固定表名
（`bench_k1_r1..r3`）。上一轮同一张表成功跑过，留下的 `CAPTURE_STOPPED` 行让新任务撞上旧订阅，
于是它一直排队、永不启动、也不报错。

**这个 bug 我在 `p9_4_dynamic_add.py` 里已经修过**（那时叫「重复使用同名表 → `TABLE_ALREADY_SUBSCRIBED`」），
写 `p2_ktput.py` 时没有把它带过去。这不是新知识缺失，是**修复没有在同类工具间传播**。
现在两个脚本都有 `cancel_tables()` + 每次运行独立的表名（`run_tag`），并在注释里写明了它曾在另一个脚本里发生过。

### 5b.2 归档日志的时机错了一步

`p2_apply_sweep.sh` 的第一版在每次 `rollout` 完成后立刻归档 worker 日志。
于是 `k1a1.worker.log` 只有 `146` 行、时间戳停在 `08:44:22`——那是 Pod 刚启动的五秒，
而 arm 从 `08:44:17` 跑到 `08:58:08`。**arm 期间的全部日志都没被抓到。**

这与「恢复 ConfigMap 触发 pod 滚动销毁证据」是同一个错误的两种形态：
**证据必须在证据还存在时抓。** 现在改为 arm 前后各抓一次（`-pre` 与结束后），
并保留 `--tail=20000` 以免只取到最后几行。

## 6. 结论

| 主张 | 状态 |
| :--- | :--- |
| 源端/目标端可以容纳 `10,000` 张表，且列表 API 在 `4,000` 行目录下仍是 `8 ms` 中位 | **实测**（`10,000` / `10,000` 张，`931 s` / `287 s`） |
| 批量注册 `10,000` 张表会在 `20 s` HTTP 请求超时处失败，且服务端继续后台执行 | **实测**（日志 + 任务数持续增长） |
| 受理速率 `28.24 表/s`，`10,000` 张约需 `6` 分钟 | **实测**（同一进程内按 `t` 差值计算） |
| 排队语义现在是 `admission_busy`（可重试、可观测） | **实测**（`3,932` 行全部为该码） |
| `10,000` 张表里 `8` 张停车（`0.08%`），原因是大小写敏感的片段匹配 | **已定位并修复**（`toLowerCase` 归一 + `SCHEMA_NOT_READY` 归入瞬态 + 10 条测试） |
| `10,000` 张表的完整排空时间 | **没有产出数字**（观察窗口只有 `5` 分钟，估算为小时级）。注意 `10,000` 张全部处于 `QUEUED` 且每 Pod 只允许 `4` 个并发 bootstrap，实际只会有一小部分进入快照 |
| `10,000` 冷表的堆占用是否仍为 `0 B` | **不适用**：本部署 `passivate-idle-entity-after = 30m`，且每 Pod 只允许 `4` 个并发 bootstrap，实机不可达「万表已激活」状态。该性质只能由拥有 `ActorSystem` 的受控套件计数（`NICHE-BENCH-1`：`9,980/10,000` 钝化、冷→热 `P99 = 264.61 ms`） |
