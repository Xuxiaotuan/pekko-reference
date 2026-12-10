---
title: "集群被劈成两座岛：capture 的推送永远没有协调者"
subtitle: "2026-12-10 · 一次全量 worker 替换把 ⑥⑦⑧ 三个实验同时卡死"
date: 2026-12-10
tags: [defect, cluster, discovery, bootstrap, sharding, split-brain]
---

# 集群被劈成两座岛：capture 的推送永远没有协调者

## 1. 现象

⑦（单表多流水线并发）与 ⑧（状态库写入归因）共 9 次运行，9 次全部报
`never reached STREAMING`。表停在 `QUEUED`，而控制面看起来一切正常：

| 观测 | 值 | 说明 |
| :--- | :--- | :--- |
| `phase` | `QUEUED` | 不前进 |
| `captureReadiness` | `CAPTURE_READY` | 采集侧自认就绪 |
| `desiredState` | `RUNNING` | 用户意图明确 |
| `failureCode` | 空 | **没有任何失败码** |
| `retryCount` | `0` | 连重试都没发生 |
| `executionId` | `null` | 从未被 Worker 接管 |
| `GET /api/v1/cdc-tasks` | `200`，4 ms | 控制面 API 健康 |

也就是说：**系统同时声称「我要跑」「采集就绪」「没出错」，然后什么也不做。**

真正的线索在 capture 的日志里，同一个 pod 里这条 WARN 出现了 **3,980 次**：

```text
pekko-cdc-table: No coordinator found to register. Has Cluster Sharding been
started on every node and nodes been configured with the correct role(s)?
Total [9] buffered messages.
```

`Total [9]` 正好等于 9 次运行的表数。9 条唤醒消息被永久缓冲，一条也没投递出去。

## 2. 证据链：集群是两座岛，不是一座

从两边的 pod 各取一次 `/cluster/members`（原始 JSON 已归档在
`results/splitbrain/members-{worker,capture}.json`）：

**Worker 侧看到的集群**（leader `10.233.65.147`）：

```json
{"leader":"...@10.233.65.147:2551","members":[
 {"node":"...@10.233.65.147:2551","roles":["worker","dc-default"],"status":"Up"},
 {"node":"...@10.233.65.220:2551","roles":["worker","dc-default"],"status":"Up"}]}
```

**Capture 侧看到的集群**（leader `10.233.65.130`）：

```json
{"leader":"...@10.233.65.130:2551","members":[
 {"node":"...@10.233.65.130:2551","roles":["capture","dc-default"],"status":"Up"},
 {"node":"...@10.233.65.62:2551","roles":["capture","dc-default"],"status":"Up"}]}
```

两边的 `leader` 不同，成员集合不相交，**没有任何一个节点同时出现在两个集群里**。
于是存在两个独立的 Pekko Cluster：

| 岛 | 成员 | 角色 | 有协调者吗 |
| :--- | :--- | :--- | :--- |
| 岛 A | `.147`、`.220` | `worker` ×2 | 有（分片实体在这里） |
| 岛 B | `.130`、`.62` | `capture` ×2 | **没有**（`worker` 角色成员数为 0） |

## 3. 根因：发现是单向的，而 bootstrap 只跑一次

两条放在一起看就清楚了。

**第一条：capture 只做代理，协调者必须由 `worker` 角色托管。**
`CaptureGuardian.scala:70-72` 在 capture 上初始化的是一个分片**代理**：

```scala
ClusterSharding(ctx.system).init(
  Entity(TablePushProtocol.TypeKey)(_ => Behaviors.empty[TablePushProtocol.Command]).withRole("worker")
)
```

`withRole("worker")` 的实体不会在 capture 上托管，它只把消息转给集群里**角色为 `worker` 的成员**。
capture 所在的岛里没有这样的成员，于是 `ShardRegion` 报 "No coordinator found"，并把消息
放进缓冲区——按设计它会一直缓冲到协调者出现。

**第二条：两个角色都只发现 worker，且只在启动时发现一次。**
capture 与 worker 的 `contact-point-discovery` 用的是同一个服务名：

```hocon
# application-cdc-runtime.conf（capture）与 application-cdc-worker.conf（worker）都是
pekko.management.cluster.bootstrap.contact-point-discovery {
  discovery-method = pekko-dns
  service-name = "pekko-cdc-worker-headless"
  required-contact-point-nr = 2
}
```

这带来一个不对称：

| 方向 | 能否发现 | 后果 |
| :--- | :--- | :--- |
| capture → worker | 能（DNS 只返回 worker pod） | capture 能加入 worker 的集群 |
| worker → capture | **不能**（DNS 里没有 capture） | worker **永远**不会加入只有 capture 的集群 |

而 Cluster Bootstrap 的语义是「**未加入**时才去发现」。capture 一旦成为成员，
它不再重新解析 DNS、也不再尝试合并其它集群。Pekko 不会合并两个已形成的集群。

于是只要 worker 被**整体替换**，两座岛的结局就固定了：

```text
07:48:54  capture 用当时的 worker 地址 10.233.65.101/.35 加入「老集群」
          （日志原文：Joining ... .130:2551 to existing cluster [101:2551, 35:2551]）
   ...    worker 全部被替换 —— 老集群里最后一个 worker 成员消失
10:08:07  新 worker 启动，DNS 只返回 worker（.163/.220/.147），三个都回 0 个 seed-node
10:08:12  .147 自加入，形成「新集群」
          （日志原文：Expecting node [10.233.65.147:0] to perform the self-join）
   ...    capture 仍是老集群的成员 → 永不重新 bootstrap → 永远待在岛 B
```

**reconcile 也没有把它救回来**：capture 侧的 `reconcileSubscriptions` 只管订阅行，
不检查「我的集群里还有没有 worker」。这个状态在系统里唯一的表达形式，就是那条 2 秒一次的
WARN，重复了 3,980 次，永远不会升级成错误，也永远不会触发重启。

这与本批已修的四个缺陷是**同一种病**，只是方向相反：那四个把**瞬态**升级成了**永久失败**；
这个则把**永久失败**降级成了**无限瞬态**。判断标准仍然是同一句话：
*一个可以永远持续、又永远不升级的状态，等于没有状态。*

## 4. 立即恢复：让 capture 重新发现一次

`kubectl rollout restart deploy/pekko-cdc-capture` 之后，capture 重新跑一次 bootstrap，
DNS 这次返回的是**当前**的 worker 地址：

```json
{"leader":"...@10.233.65.147:2551","members":[
 {"node":"...@10.233.65.128:2551","roles":["capture","dc-default"],"status":"Up"},
 {"node":"...@10.233.65.147:2551","roles":["worker","dc-default"],"status":"Up"},
 {"node":"...@10.233.65.220:2551","roles":["worker","dc-default"],"status":"Up"},
 {"node":"...@10.233.65.93:2551","roles":["capture","dc-default"],"status":"Up"}],
 "oldestPerRole":{"worker":"...@10.233.65.147:2551"}}
```

一座岛、4 个成员、`oldestPerRole.worker` 存在。同一个 pod 上 "No coordinator found"
的计数从 **3,980 → 0**，并且一次全新的提建立刻走到了 `STREAMING`：

| 观测 | 值 |
| :--- | :--- |
| 到达 `STREAMING` | `36.35 s` |
| 端到端吞吐 | `620 rows/s` |
| `p99` 可见延迟 | `465.3 ms` |
| 组账本行数 | `+500 / 500` 业务行 |
| 实例写入 `Innodb_rows_inserted+updated` | `1,530 / 500` = `3.06` 行/业务行 |

`3.06` 与 ⑦ 之前测到的 `3.04–3.06` 一致，说明恢复后的写入路径没有变化，只是不再被卡住。

## 5. 结构性修复（已落地）

重启只是**人肉恢复**，不是修复。真正的修复是让发现对称，并把这条不变量变成测试。

**(a) 一个 headless Service 同时选中两个角色。** 两个 pod 模板都打 `pekko-cdc-cluster: "true"`，
新增 `pekko-cdc-cluster-headless` 选这个标签，两个角色的
`contact-point-discovery.service-name` 都指向它（`support/deploy/kubernetes/cdc-runtime/cluster-service.yaml`）。
这样任一方向被整体替换时，新起的 pod 都能看见幸存的那座岛并加入它——而加入一个「只有 capture 的岛」
会让 `worker` 角色成员数从 0 变成 1，协调者随之出现。

**验证方式不是「看起来对」，而是让故障场景自己复现一次。** 在集群上打上同样的标签与服务后，
三臂对照脚本每跑一臂都会**只重启 worker**（`kubectl rollout restart deploy/pekko-cdc-worker`，
原策略 `maxSurge:0, maxUnavailable:2`，即两个 worker 一起换）。这正是当初劈开集群的那个操作。
修复后的实测：

```text
deployment "pekko-cdc-worker" successfully rolled out
cluster OK: 4 members, roles=capture+worker, leader=...@10.233.65.15:2551
```

且新 worker（`.15`、`.50`）与**未被重启的** capture（`.164`、`.188`）在同一个集群里。
修复前同一条路径上 `.147`/`.220` 会自成一个新集群，`.130`/`.62` 留在旧岛——4 个 pod、两座岛、
一个协调者都没有。

**(b) 把这条不变量变成测试。** `ClusterDiscoverySymmetrySpec` 断言：

| 断言 | 不加会怎样 |
| :--- | :--- |
| 两个角色用同一个 `service-name` | 退回今天这个故障 |
| 该名字指向一个 `clusterIP: None` 的 Service | 解析成 ClusterIP，所有 pod 加入同一个地址 |
| `publishNotReadyAddresses: true` | 正在 bootstrap 的 pod 对同伴不可见 |
| 该 Service 的端口是 `2551`（artery 实际绑定端口） | 发现出来的地址连不上 |
| 两个 Deployment 的**pod 模板**都带该选择器的标签 | 标签打在 Deployment 对象上不会被 pod 继承，grep 能过、发现全废 |

这个测试做过变异检查：把 capture 的 `service-name` 改回
`pekko-cdc-worker-headless`，`should use one shared Service name for every role` 立刻 FAILED；
改回来则 3/3 通过。

**(c) 仍未做的：`worker` 角色缺失的升级。** 现在的实现只有分片层每 2 秒一次的 WARN，
既不限流也不升级。正确的加固是 capture 在 `cluster-push.enabled` 为真时检查成员集合，
缺失 `worker` 角色超过阈值就 ERROR 一次并触发 `CoordinatedShutdown`。这一条**没有实现**，
因为它已经不是当前故障的必要条件——(a) 从根上消掉了那个状态。写在待办里，不写成已修。


## 6. 顺带发现的第二件事：`QUEUED` 没有可证明的持久归属

恢复集群之后，27 条 `QUEUED` 行仍然不动（30 秒内计数不变）。它们不是本次故障产生的：
它们由**已经被替换掉的** capture pod 在故障期间受理，全部满足
`desiredState=RUNNING`、`captureReadiness=CAPTURE_READY`、`phase=QUEUED`，
按 `isEligibleToWake` 的定义**是可唤醒的**。

代码里唤醒只有两个入口：

| 入口 | 位置 | 生命周期 |
| :--- | :--- | :--- |
| 提交时启动的重试循环 | `ShardedCdcWorkerService.dispatchWhenCaptureReady`（只有 `submit`/`submitBatch` 调它） | `scheduleOnce` 闭包，**绑在受理请求的那个 JVM 上** |
| Worker 侧周期对账 | `reconcileRunningTasks`，ClusterSingleton，每 30 s | 理论上应当补上 |

第二个入口**在 8 分钟里没有产生任何日志**（既没有 `reconciled RUNNING tasks`，
也没有它的失败分支）。排查记录：

| 假设 | 检验 | 结论 |
| :--- | :--- | :--- |
| 部署的是旧镜像 | jar 内嵌时间 `2026-12-10 02:59`，而对账代码来自 `218f451`（`12-06`） | **排除**，代码在镜像里 |
| 阻塞池被打满，`Future(blocking(...))` 排不上 | `kill -3` 线程转储：8 个 `cdc-graph-blocking-*` 全部 `WAITING`（空闲） | **排除**，不是饿死 |
| 在 `reconcileRunningTasks` 里卡住 | 转储里没有任何线程的栈含 `reconcile` | **排除** |
| 定时器没触发 | 调度线程存在且空闲；actor 于 `10:08:11.903` 创建，`+12 s` 应有首跳 | **未定位** |

因此本文对这一项只记录**观测到的事实**，不写机制：

> 一个 `QUEUED` 任务的可唤醒性，取决于「受理它的那个 JVM 还活着」。该 JVM 消失后，
> 没有任何被观测到的机制把它重新接管；表停在 `QUEUED`，`failureCode` 为空。

要区分「定时器不触发」与「触发但内部静默失败」，只需一个实验：提交一张新表，
在它离开 `QUEUED` 之前杀掉受理请求的那个 pod，然后看 60 秒内是否被重新接管。
这个实验**还没有做**，写在待办里，不当作结论。

## 7. 这一条对论文意味着什么

⑦ 的三臂对照（`k1a1 / k4a1 / k1a4`）在故障期间的 9 次运行全部无效——不是「没有加速」，
而是**根本没跑**。把 `never reached STREAMING` 当成「性能没差异」写进论文，就是拿环境故障
冒充实验结果。所以本批的处理是：

1. 先证明故障存在（本文 §1–§3 的观测）；
2. 修复到能跑（§4，可复现的恢复步骤与恢复后的健康读数）；
3. 重跑，并只引用修复后的数据；
4. 把未自愈的部分写进限制（§5c），把未定位的部分写成待办（§6）。

---

## 附：复现命令

```bash
# 两座岛的判定（必须从两个角色的 pod 各取一次，只取一边会看不出问题）
for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-worker -o name); do
  kubectl -n bigdata-lab exec $p -- curl -s http://127.0.0.1:8558/cluster/members; echo
done
for p in $(kubectl -n bigdata-lab get pods -l app=pekko-cdc-capture -o name); do
  kubectl -n bigdata-lab exec $p -- curl -s http://127.0.0.1:8558/cluster/members; echo
done

# 「协调者缺失」的计数（不要只 tail，它每 2 秒一条，会淹没其它日志）
kubectl -n bigdata-lab logs <capture-pod> | grep -c "No coordinator found"

# 线程转储（镜像里没有 jstack/jcmd，SIGQUIT 会把转储写进容器 stdout）
kubectl -n bigdata-lab exec <worker-pod> -- sh -c 'kill -3 1'
```
