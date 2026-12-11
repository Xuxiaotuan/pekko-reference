
## 十三、实例故障注入：状态库重启（2026-12-11 18:49–18:56）

目的：确认 `state-mysql` 独立重启后，状态域在 PVC 上活下来，且平台能自己恢复。**数据面通过了，控制面没通过。**

### 通过的部分

- `kubectl rollout restart deploy/state-mysql`（`Recreate`，PVC `state-mysql-data` 20 GiB `local-path`），14 秒后 Ready。
- 目录完整：`pekko_cdc_tasks_v1` 仍是 10,022 行，相位直方图与重启前逐项相同（`STREAMING 202 / QUEUED 9,804 / CANCELED 14 / PAUSED 2`）。
- 恢复后数据面仍然正确：往 `actv3_1796962627` 插一行，源端 2 → 3、目标镜像 2 → 3，`/verify` 返回 `consistent=true`。

### 没通过的部分：10,000 行队列在场时，capture 冷启动起不来

现象是稳定的循环，不是偶发：

1. 两个 capture Pod 同时重启，日志停在 `CDC persistence schema ensured` 之后再无输出，HTTP 未绑定；
2. 存活探针（`initialDelay=20s`、`period=5s`、`failureThreshold=6`，约 66 秒）判定失败并 SIGTERM（退出码 143），Pod 重启，再重复；
3. 这段循环期间 HPA 把 worker 从 2 扩到 6，进一步加重状态库负载。

**定位手段**：`kubectl exec ... kill -3 1` 取线程转储（`jcmd` 在镜像里不可用）。主线程栈是：

```text
sun.nio.ch.NioSocketImpl.timedRead
  ... com.mysql.cj.NativeSession.execSQL
  ... FencedJdbc.update / BootstrapJdbc.update
  ... CdcTaskStore.syncCaptureSubscription(CdcTaskStore.scala:88)
```

即：启动路径在对 `pekko_cdc_tasks_v1` 做一次 UPDATE，**卡在行锁等待上**。两个 Pod 同时启动、都要做同一条订阅行的同步，彼此把对方挡住；谁都没能在 66 秒探针期限内完成启动，于是两边一起被打死、再一起重来。

**验证**：删掉实验产生的 10,000 行（`table_name LIKE 'coldx\_%'` 的任务与订阅行）后，同一个镜像、同一个探针参数，两个 Pod 在几十秒内全部 1/1。也就是说，代码没变，变的只是启动时要同步的行。单副本时另有一条明确证据：`Discovered [1] contact points, confirmed [1], which is less than the required [2], retrying`——capture 需要 2 个成员才继续，所以「先缩到 1 个再恢复」本身也会卡住。

### 结论与待办

- **数据面可信**：状态域在 PVC 上，重启不丢；目标端不受影响；恢复后复制与 `/verify` 正常。
- **控制面在规模下不可自愈**：启动同步按行加锁 + 多副本并发 + 66 秒存活探针，三者叠加成死循环。**这一条比激活慢 30/分钟更严重**，因为它让「重启即恢复」不成立。
- 修法有两条，且都需要改代码而不是改参数：
  1. 启动同步不要阻塞在行锁上（`SELECT ... FOR UPDATE NOWAIT` / `SKIP LOCKED`，或对同一行的同步做进程内单飞）；
  2. 冷启动阶段放宽存活探针，或让探针区分「正在加入集群」与「已就绪但无响应」。
- 已知代价：这一轮为了恢复现场，**删除了实验的 1 万行目录与订阅**（`coldx_*`）。源端 1 万张表与目标端 1 万张镜像**保留**，重新注册只需一次正则（约 60–90 秒），不必再等 26 分钟建表。
