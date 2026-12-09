---
title: "P9 覆盖实测：毒丸 DDL、故障接管、四表并行快照（2026-12-09）"
subtitle: "把论文 §8.6 中三条「缺失/弱」的对照，第一次放到与 Flink CDC 同口径的 footprint 上"
date: 2026-12-09
tags: [CDC, Apache-Flink, Apache-Pekko, Benchmark, Poison-DDL, Failover, Snapshot]
baseline: "Xuxiaotuan/pekko-reference @ 0a73d65 · Apache Flink 1.20.0 · Flink CDC 3.6.0-1.20"
---

# P9 覆盖实测（2026-12-09）

> 这是一手记录。论文 §8.6 的结论引用本文，方法与原始日志在这里。
> 原始输出：[`support/benchmark/live/p9/results/`](../../../support/benchmark/live/p9/results)
> 脚本：[`p9_1_flink_poison.sh`](../../../support/benchmark/live/p9/p9_1_flink_poison.sh) ·
> [`p9_2_flink_takeover.sh`](../../../support/benchmark/live/p9/p9_2_flink_takeover.sh) ·
> [`p9_3b_pekko_multitable.sh`](../../../support/benchmark/live/p9/p9_3b_pekko_multitable.sh)

## 0. 为什么做这一轮

论文 §8.6 把十条主张逐行分级，其中五项没有 Flink 的等价注入或同规模测量。本轮补上了其中三项：多表并行快照、单表毒丸 DDL、捕获故障接管。

## 1. 环境

| 项 | 值 |
| :--- | :--- |
| 集群 | Kubernetes `bigdata-lab`，节点 `xjw`（16 核 / 92 GiB） |
| Flink | `flink:1.20.0-scala_2.12` + `flink-sql-connector-mysql-cdc:3.6.0-1.20`，1 JM + 2 TM，每 TM 4 slots，每 Pod `cpu 1 / 1 GiB`，`failover-strategy: region`，checkpoint `3s` `EXACTLY_ONCE` |
| Pekko | 2 capture + 2 worker，每 Pod `cpu 1 / 1 GiB`，`snapshot-steps = 2` / `tail-steps = 2`（**未调参**，即部署原样） |
| 源 / 目标 | `192.168.31.251:32372` / `192.168.31.115:32373`，两臂共用 |

Pekko 的 `2 + 2` steps 意味着这个 footprint 天然只能并行 4 张表。本轮因此把多表对照定在 **N = 4**，而不是为了对齐论文里的 200 张去改配置——那样比的是配置，不是系统。

---

## 2. 单表毒丸 DDL（Flink 侧）

**方法**：6 张表放进**同一个** Flink SQL 作业（`EXECUTE STATEMENT SET`，六个 pipeline 一个 job graph），每表独立 `server-id`。全部同步完成后，对 `p9_p1` 执行 `ALTER TABLE ... DROP COLUMN payload`（目标镜像仍声明 `payload NOT NULL`），同时**六张表都持续写入**——包括被下毒的那张。

> 第一版脚本只写健康表，结果毒丸表管道空转、从不读取任何事件，于是"证明"了从未被触发的隔离性。必须让坏表也有流量。

**结果**（原始日志 `results/p9_1_run6.out`）：

| 时刻 | 作业状态 | 顶点状态 | `p9_p1` 镜像 | 五张健康表 |
| :--- | :--- | :--- | ---: | ---: |
| `t+10s` | `RESTARTING` | `FAILED=1, RUNNING=5` | 204 | 211 |
| `t+20s` | `RESTARTING` | `FAILED=1, RUNNING=5` | 204 | 220 |
| `t+30s` | `RUNNING` | `RUNNING=6` | 204 | 228 |
| `t+50s` | `RUNNING` | `RUNNING=6` | 204 | 244 |
| `t+60s` | `RESTARTING` | `FAILED=1, RUNNING=5` | 204 | 252 |
| `t+90s` | `RESTARTING` | `FAILED=1, RUNNING=5` | 204 | **276** |

**结论（三点，都要一起说）**：

1. **数据流没有被连坐。** 五张健康表 90 秒内从 `211` 单调涨到 `276` 行，没有平台期，期间作业状态反复翻转。
2. **但作业状态在翻转。** `region` 失效转移把坏 pipeline 单独重启，可它每次都撞同一行错误再失败，于是整个作业在 `RUNNING ↔ RESTARTING` 之间来回。**用户看到的作业健康度是不稳定的**，即使健康表一直在动。
3. **毒丸表自己完全不前进**：`p9_p1` 90 秒停在 `204`，异常 `Column 'payload' cannot be null` 累计 **9** 次。

> 因此"Flink 单表故障会连坐 20 张表"这个说法，在 `failover-strategy: region` + 单作业多 pipeline 的形态下**不成立**。代价是作业永远处于重启循环，且失败表无限重试。论文 §8.6 原先把这一行标为「弱（无受控注入）」，现在应改为「有，但结论与原文相反」。

---

## 3. 捕获故障接管（Flink 侧）

**方法**：单表 pipeline，`2,000` 行快照完成后，先写一预热行确认流是通的，然后 `--force --grace-period=0` 强杀**实际承载该 pipeline 的** TaskManager，`400 ms` 后写入标记行，轮询目标直到可见。

> 定位受害者必须精确。第一版取 `head -1` 的 TM，杀的是空闲 TM，测出 `1,047 ms` 的"接管"——那只是正常复制延迟。1.20 的 REST 不再提供 `vertices/:vid/subtasks`，最终用 **TM 日志里是否出现该表名**来判定宿主。

**结果**：

| 样本 | 杀 TM → 行可见 | 写入 → 行可见 | 数据丢失 |
| :--- | ---: | ---: | :--- |
| 1 | `3,951 ms` | `3,425 ms` | 无（`2002/2002`） |
| 2 | `3,997 ms` | `2,958 ms` | 无（`2002/2002`） |
| 3 | `10,255 ms` | `9,522 ms` | 无（`2004/2004`） |
| **中位** | **`3,997 ms`** | `3,425 ms` | 无 |

**结论**：

- Flink 在 `checkpoint 3s` + `region` 失效转移下，单表接管中位 **`4.0 s`**，与 Pekko 的 **`5,308 ms`**（`0a73d65` 后同口径）**处于同一量级，Flink 略快**。
- 论文此前引用的「Flink Savepoint 重启 `8 ~ 35 s`」是文献/现场区间，**不是**强杀 TM 的自动失效转移，两者不可混用。本轮实测说明：**开启 region failover 的 Flink 恢复接管的代价远低于 savepoint 重启**。
- 第 3 个样本 `10.3 s` 明显偏慢，且其被害 TM 是刚被重建的新 Pod；样本量不足以判定是冷启动惩罚还是噪声，如实保留。

---

## 4. 四表并行快照（两臂，同 footprint）

**方法**：4 张表各预置 `20,000` 行（共 `80,000` 行）于源库，然后分别计时「注册/提交 → 四个目标镜像全部写满」。

- Flink：一个作业、四条 pipeline（`EXECUTE STATEMENT SET`），`parallelism.default = 1`。
- Pekko：一次 `POST /api/v1/cdc-tasks/batch` 注册 4 张表，`snapshot-steps = 2`。

两臂**每次使用全新的表名前缀**。复用同名表会撞上两个已被文档记录的保护：`target_owner_conflict`（孤立的 `pekko_bootstrap_targets` 行）与 `SCHEMA_EVOLUTION_REJECTED: SOURCE_TABLE_DROPPED_OR_TRUNCATED`。

**结果**：

| 臂 | 样本 | 中位 | 折算吞吐 |
| :--- | :--- | ---: | ---: |
| Flink CDC | `14,721 / 16,256 / 17,019 ms` | **`16,256 ms`** | `4,921 rows/s` |
| Pekko CDC | `8,577 / 10,546 / 11,001 ms` | **`10,546 ms`** | `7,586 rows/s` |

**比值：Pekko 快 `1.54x`。**

**结论**：

- 这是**第一次**有同口径、同 footprint 的 4 表并行快照对照。论文此前只有单表快照（`1.16x ~ 2.62x`），多表一行标为「无」。
- 幅度比单表小：单表匹配并行度时 `1.16x`，4 表时 `1.54x`。方向一致，但都不足以支撑"数倍优势"的表述。
- **仍未覆盖 `200 ~ 1,000` 表**。`13` 个 TM 已超出单节点 `16` 核的可比范围，需要独立节点池；Pekko 侧也需要相应扩容。§8.6 第 5 行只能从「缺失」升为「N=4 有，N≥200 仍无」。

---

## 5. 本轮踩到的三个测量陷阱（写给下一个人）

| 陷阱 | 现象 | 判据 |
| :--- | :--- | :--- |
| 多条 `INSERT` 当成一个作业 | SQL client 为每条 `INSERT` 单独提交一个 job，于是"单作业多表"的失效语义根本没被测到 | 用 `EXECUTE STATEMENT SET`，并核对 `/jobs/overview` 里只有 1 个作业 |
| 杀错 TaskManager | 测出 `1,047 ms` 的"接管"，实际杀的是空闲 TM | 用 TM 日志里是否出现该表名来定位宿主；被杀 TM 必须正在跑该 pipeline |
| 正则与生成表名不匹配 | 注册返回 `created: 4`，但任务列表里查无此表，计时窗口全是空转 | 注册后立刻分页查询任务列表确认表名存在；`^p9[a-z]_[0-9]+$` 匹配不到 `p9p_235148_1` |

另有一条：脚本从 ssh 会话里用 `nohup ... &` 启动会随会话回收，必须 `setsid`。两个实例并发时会给同一批表重建镜像，导致行数"凭空消失"——`p9_3` 现在用 `flock` 拒绝并发。
