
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

尝试过的一版修复（`coldstart2`）：让 `observed()` 对「只是还没就绪」的判定（`CONTROL_TABLE_MISSING` / `CHECKPOINT_MISSING` / `CAPTURE_STARTING`）允许重新评估，而 `CHECKPOINT_UNCOVERED` 仍然钉死。单测 13/13 通过，镜像已上线，但两副本都换成新镜像后订阅仍然全部被 `CAPTURE_STARTING` 拒绕。

第二轮诊断（`diag3`）加了进准入门控的输入打点（phase / snapshot / checkpoint / ackFloor / durable / confirmed / grace）。部署后**这行日志一次也没出现**，说明 `observed()` 根本没被调到。结合代码：`refreshStartupEvidence` 只在 phase 为 `STARTING` / `ADMISSION_READY` 时才调 `observed()`；而 `starting()` 只在 `evaluateStartupAdmission` 里把 `NEW` 推成 `STARTING`。所以只要那一次评估里在 `starting()` 之前或之后抛了异常（或 `fail()` 把 phase 推成 `FAILED`），域就永久停在不可重评的状态，重启 Pod 也只是重复一次同样的失败。

与此同时，`pekko_capture_readers` 里已有 `next_seq=4730`、`used_bytes=2.4MB`、frontier 带 `snapshot: INITIAL`，说明 Debezium 引擎实际在跑、在写入日志（那就是那 34,225 条 schema change 的重放）。**所以不是「什么都没发生」，而是「引警在跑、准入状态机自己走不出去」**。下一步应直接打印 `startupEvidence.phase`（当前只能推断是 `NEW` 或 `FAILED`），而不是继续在 `observed()` 里猜。

## 现场影响与遗留

- 目标库 1 万张镜像、源端 1 万张表都保留；重建的只是状态域（`L/J/D`、订阅、任务目录）。
- 之前删除 743 条 `pekko_capture_subscriptions` 行是错误操作：它破坏了 ACK 链对 checkpoint 的覆盖证明，直接把域锁在 `CHECKPOINT_UNCOVERED`。正确路径应是先 cancel 任务、再让域自己回收，或同时清理 ACK/日志。这条要写进运维说明。
- 2026-12-11 的三臂压测与万表数字都是在重建之前测的，仍然成立；重建之后尚未重测。
- **当前实验集群的 CDC 尚未恢复**：域已能激活、准入已放行（见下），但 reconciler 仍对每个订阅拿到 `CAPTURE_STARTING`，订阅停在 `QUEUED`。

## 后半段定位（19:27–19:30）

两个实测结论，都是线程转储与日志直接给出的：

1. **每次读启动证据都新建一条 JDBC 连接，驱动在建连时做反向 DNS 解析。** 线程栈：`requireAdmission → startupEvidence → readCheckpoint → stateConnection → InetAddress.getHostName()`，卡在 `getHostByAddr`。这解释了「tick 一直 wedged、单表约 0.7 秒」。已给 capture 加 `-Dsun.net.inetaddr.ttl=60` 等参数（部署级）。
2. **准入门槛量纲不一致。** 诊断行：`phase=STARTING snapshot=UNKNOWN durableAck=0 confirmedAck=0 ackFloor=6428`。`ackFloor` 是日志的 ACK 头，`durable` 来自 checkpoint（无 checkpoint 时为 0）。已改成 checkpoint 非 `COMPLETE` 时 floor 取 0；之后日志开始出现 `admitted an empty domain ... ackFloor=0 durable=0`，域也在 `19:29:01` 报 `CaptureDomainActor activated`。

剩下的唯一阻塞点：准入已放行，但 reconciler 手里的 reader 仍然回 `CAPTURE_STARTING`——两者不是同一个状态实例。下一步应把启动状态做成每个 capture 唯一的共享对象（或让 `subscribe` 读 `bootstrapReady`），而不是每个 reader 各持一份。

## 下一步

1. 修空域自举：让 `freshDomain` 在「数据库被清空、owner 行与 log 都为空」时也成立（或在无日志时允许 `durableAck == floor == 0` 的首次准入），并补一个「drop 后自举」的用例。
2. 修完再用 500 张表拿到分段计时，然后决定批量化订阅先改哪一段。
3. 最后重跑 1 万张的激活速率，与今天记录的 30 张/分钟对比。
