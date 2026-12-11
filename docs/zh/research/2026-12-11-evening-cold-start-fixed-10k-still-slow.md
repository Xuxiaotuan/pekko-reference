# 2026-12-11 晚：空状态域自举已修，1 万张仍不达标

## 已修复并验证

重建 `cdc_state` 后，capture 能启动、`/ready` 200，但所有订阅被 `CAPTURE_STARTING` 拒绝，500 个探针任务长期停在 `QUEUED`。两个独立原因，均已修复（`f3634ea`）：

1. **准入被每次心跳重置。** `observed()` 每调用一次就重算 `allowed` 并写回 phase，只要一次样本不满足（快照 `UNKNOWN`/`SKIPPED`、无 checkpoint 时很常见）就把 `ADMISSION_READY` 打回 `STARTING`；而 `requireAdmission()` 正是采样这个字段，于是约一半的订阅请求看到「未就绪」。现改为闭锁：只有 `pause` / `fail` / `stop` 能撤销准入。
2. **拒绝原因不可见。** `requireAdmission` 只抛出异常码。现补充 reader 身份、`started`/`closed`/`sharedLogOnly` 与 phase 的日志，正是它把「域未就绪」和「这个 reader 从未 start」区分开。

**实机验证**：500 个订阅全部 `CAPTURE_READY`，任务进入 `STREAMING`（342 个在数分钟内完成，其余在自举）。

## 1 万张仍不达标

把剩下 9,500 张注册进去之后（21:00 前后）：

| 时刻 | STREAMING | QUEUED | 订阅 store 行数 |
|---|---|---|---|
| 20:55 | 500 | 9,500 | — |
| 21:19 | 502 | 9,498 | 2,008 |
| 21:51 | 508 | 9,492 | 2,016 |

即订阅登记约 **15 个/分钟**（实测 45 秒内 2,008 → 2,019），而任务进入 `STREAMING` 只有约 **6 个/8 分钟**。按此外推，9,500 张需要数天。这与修复前「30 张/分钟」相比更慢，原因是现在有 500 张表在同时流式写入，而 reconciler 仍是**一页 256 个候选串行处理**，并且 tick 持续报 `reconcile appears wedged`（单次 tick 超过截止时间未返回，后续 tick 全部丢弃）。

结论：**空域自举是另一条路径的问题，修好它并不会让 1 万张变快。** 规模化的瓶颈仍然是 capture 逐表订阅，必须做成批处理（这正是此前记录、尚未实施的「批量化订阅」）。

## 当前集群

- capture `pekko-cdc-capture:id8`（含闭锁修复），1 副本；worker 2 副本。
- 目录：10,000 个任务，508 `STREAMING` / 9,492 `QUEUED`；订阅 store 2,016 行。
- 源端 1 万表、目标端 1 万镜像完好。

## 下一步

1. 批量化订阅：页面内合并 schema 校验、checkpoint 读取与 marker 写入；否则 1 万张永远跑不完。
2. 批量化后再测速率，并与 30 张/分钟的历史基线对比。
3. 之后才是论文 §8.2.0 重测。
