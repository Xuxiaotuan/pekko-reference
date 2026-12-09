# 毒丸 DDL 爆炸半径：三次独立重复（2026-12-10）

> 目的：把论文 §8.2.12 里唯一仍是"单次 90 s 观测"的混沌项变成区间量。
> 原始日志：`support/benchmark/live/p9/results/poison-3reps/`（`run-1.log` / `run-2.log` / `run-3.log` + 提交日志）。

## 1. 口径

- **一套 Flink SQL 作业装 6 条 pipeline**（`EXECUTE STATEMENT JOIN` → `EXECUTE STATEMENT SET`，一个 job graph）。
  六条独立 `INSERT` 会变成六个作业，各有独立 failover 域，那不是"一个作业承载多表"，也就测不到 fate sharing。
- 每表源/目标各 seed `200` 行；注入 `ALTER TABLE p9_p1 DROP COLUMN payload`，而镜像表仍声明 `payload NOT NULL`。
- 注入后对**六张表都继续写**（每秒 1 行/表）。被毒的表也必须继续收到写入——源表空闲的 pipeline 永远读不到坏数据，
  那就等于没测。
- 观测 `90 s`，每 `10 s` 采一次：作业状态、vertex 状态分布、五张健康表的镜像行数、被毒表的镜像行数。
- 每次重复前重建全部六对表、取消上一个作业，使用独立 `server-id` 段。

## 2. 三次结果

| 重复 | 作业状态轨迹（t=+10s → +90s） | 健康表镜像（5 表合计） | 被毒表镜像 | 异常条数 | 最终状态 |
| :---: | :--- | ---: | ---: | ---: | :--- |
| 1 | `RUNNING, RUNNING, RESTARTING ×7` | `1058 → 1372`（`+314`） | `204` 恒定 | `10` | `RESTARTING` |
| 2 | `RUNNING ×3, RESTARTING, RUNNING, RESTARTING ×4` | `1060 → 1375`（`+315`） | `204` 恒定 | `10` | `RESTARTING` |
| 3 | `RUNNING ×3, RESTARTING, RUNNING, RESTARTING ×4` | `1059 → 1370`（`+311`） | `204` 恒定 | `10` | `RESTARTING` |

单表视角（每张健康表）：`212 → 275 / 212 → 275 / 212 → 274`，即每 `10 s` 稳定 `+7 ~ +8` 行，**三次都没有出现任何平台期**。

## 3. 三条结论

1. **数据流不连坐，三次一致。** 六条 pipeline 同处一个 job graph，坏表 `p9_p1` 的镜像冻结在 `204`，
   其余五张在 `90 s` 内各推进 `62 ~ 63` 行（对应 1 行/秒的注入速率，差额来自 sink 的 `200 ms` flush 与
   checkpoint 对齐）。论文原先"20 张健康表全部连坐重启"的表述在 `region` 失效转移下**不成立**，本轮三次重复确认了这一点。
2. **作业健康度确实抖动，而且形态有两种。** rep1 掉队后一直停在 `RESTARTING`；rep2 / rep3 在
   `RUNNING ↔ RESTARTING` 之间**来回翻转**（`+40s` 掉、`+50s` 恢复、`+60s` 再掉）。三次都只坏 `1/6` 个 vertex。
   因此正确表述是"**数据面零连坐、控制面持续抖动**"，而不是"隔离"或"连坐"任一个词。
3. **根因固定且可解释。** 三次的异常条数都是 `10`，root 分别是
   `java.sql.SQLIntegrityConstraintViolationException: Column 'payload' cannot be null` 与
   `Writing records to JDBC failed` / `Could not perform checkpoint ... Sink: sink_p9_p1`。
   即坏表的 sink 因目标端 `NOT NULL` 约束持续失败，触发 checkpoint 失败进而重启**该 pipeline**，
   而 `region` 策略把重启限制在坏 pipeline 的区域内。

## 4. 与 Pekko 侧的对照（口径不同，不可相减）

Pekko 侧此前测得：5/5 健康表零重启，坏表在 `t+25 s` 转 `PAUSED`。
两侧的差异不在"是否隔离"，而在**失败后的归宿**：

| | Flink（本轮，`n=3`） | Pekko（此前，`n=5` 表） |
| :--- | :--- | :--- |
| 健康表数据 | 不中断 | 不中断 |
| 坏表归宿 | 无限重启循环（作业始终 `RESTARTING`） | 确定性 `PAUSED`，带原因 |
| 运维可见性 | 需读 REST 异常历史才知道坏在哪条 pipeline | 任务相位直接可见 |
| 作业级健康 | 持续翻转，checkpoint 无法完成 | 其余表不受影响 |

## 5. 复现

```bash
# 三次重复；每次约 12 分钟（每 tick 6 次镜像计数 + 4 次 Flink REST 读，都是 kubectl exec 往返）
support/benchmark/live/p9/p9_1c_poison_remaining.sh 1 2 3
```

**踩过的坑，写在脚本里免得重犯**：
- `kubectl logs deploy/x` 只跟一个 Pod；跨 Pod 关联必须自己解析 label selector 再逐 Pod 读。
- `sql-client.sh -f` 在流式作业上是挂住的，后台提交要 `setsid`，否则 ssh 会话结束时被回收。
- 一开始为提速写的精简脚本（`p9_1b_*.sh`）在作业启动阶段就触发
  `Global failure triggered by OperatorCoordinator`，六条 pipeline 全部 `CANCELED`；原因未定位，
  因此三次重复仍用已验证的 `p9_1_flink_poison.sh`，代价是每次约 12 分钟。
