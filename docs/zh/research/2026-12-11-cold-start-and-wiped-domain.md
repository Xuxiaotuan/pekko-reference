
# 2026-12-11 冷启动修复与「清空状态域后无法自举」

## 改了什么

1. **目录投影改批量**：`CdcTaskStoreSchema.initialize` 不再对每个任务执行 `SELECT` + upsert（1 万任务是每 Pod 2 万次往返），改成每 200 行一条多行 upsert。两个 Pod 同时启动时不再逐行抢锁。
2. **启动探针**：capture / worker 两个 Deployment 增加 `startupProbe`（8s × 30 = 240s）。存活探针在启动完成前不计数，「正在初始化」不再被当作「已挂」。
3. **测试**：`CdcTaskStoreProjectionSpec` 覆盖 450 行跨批次边界与原地更新（2/2 通过）。
4. **订阅分段计时**：`SharedMySQLCapture.subscribe` 的 schema / source-verify / checkpoint / register / marker 五段已埋点，每 200 次输出均值。已随镜像上线。

镜像 `coldstart1`（linux/amd64）已滚动到 capture 2/2、worker 2/2。

> 构建踩坑：首次 `sbt dockerBuild` 产出 arm64，节点是 amd64，Pod 直接 `exec format error`。必须 `DOCKER_DEFAULT_PLATFORM=linux/amd64`。

## 清空状态域之后：卡在 `CAPTURE_STARTING`

为了让实验重跑，我重建了 `cdc_state`（drop + create），目标是让 capture 从零建 schema、从当前 binlog 位点开始。结果：

- capture 与 worker 都能启动、HTTP `/ready` 返回 200，Pod 1/1；
- 但域状态停在 `CAPTURE_STARTING`，所有订阅投递被拒：
  `CaptureAdmissionException: CAPTURE_STARTING`；
- 重启 Pod 无效，报同样的原因；
- 因此 500 张表的探针全部停在 `QUEUED`，激活速率无法测量。

按代码，`CaptureStartupGuard.ready` 要求 `durableAck > floor && durableAck <= confirmedAck`。空域下 `0 > 0` 不成立，需要 `freshDomain` 分支兜底（上一轮为「空域准入死锁」加的），本次在该场景下没有生效。**这是清空状态域后无法自举的真实缺陷，不是测量脚本问题。**

尝试过的一版修复（`coldstart2`）：让 `observed()` 对「只是还没就绪」的判定（`CONTROL_TABLE_MISSING` / `CHECKPOINT_MISSING` / `CAPTURE_STARTING`）允许重新评估，而 `CHECKPOINT_UNCOVERED` 仍然钉死。单测 13/13 通过，镜像已上线，但两副本都换成新镜像后订阅仍然全部被 `CAPTURE_STARTING` 拒绕。说明实际卡住的位置不在 `PAUSED_UNPROVEN` 这个分支上，下一次要直接打点 `startupEvidence.phase`（它现在看起来停在 `NEW`，因此 `observed()` 根本不进入分支），不要继续猜。

## 现场影响与遗留

- 目标库 1 万张镜像、源端 1 万张表都保留；重建的只是状态域（`L/J/D`、订阅、任务目录）。
- 之前删除 743 条 `pekko_capture_subscriptions` 行是错误操作：它破坏了 ACK 链对 checkpoint 的覆盖证明，直接把域锁在 `CHECKPOINT_UNCOVERED`。正确路径应是先 cancel 任务、再让域自己回收，或同时清理 ACK/日志。这条要写进运维说明。
- 2026-12-11 的三臂压测与万表数字都是在重建之前测的，仍然成立；重建之后尚未重测。
- **当前实验集群的 CDC 尚未恢复**：capture 两副本 Ready、API 正常，但域停在 `CAPTURE_STARTING`，不接受任何订阅。需要先把上面第 1 条修好。

## 下一步

1. 修空域自举：让 `freshDomain` 在「数据库被清空、owner 行与 log 都为空」时也成立（或在无日志时允许 `durableAck == floor == 0` 的首次准入），并补一个「drop 后自举」的用例。
2. 修完再用 500 张表拿到分段计时，然后决定批量化订阅先改哪一段。
3. 最后重跑 1 万张的激活速率，与今天记录的 30 张/分钟对比。
