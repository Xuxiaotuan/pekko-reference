# Apache Pekko 实战（一）：Pekko Typed 响应式编程范式——告别锁、线程泄露与阻塞 Dispatcher

作者：xuyinyin
[教材目录](README.md) · [第一篇：Typed Actor 范式](01-pekko-typed-actor-paradigm.md) · [第二篇：Cluster 与 DData CRDT](02-pekko-cluster-ddata-coordination.md) · [第三篇：Cluster Sharding 万级治理](03-pekko-cluster-sharding-scale.md) · [第四篇：Persistence 持久化演进](04-pekko-persistence-event-to-durable.md) · [第五篇：Streams、Artery 与测试](05-pekko-streams-artery-testing.md)

从传统 Java/Spring 多线程模型切到 **Apache Pekko Typed** 时，90% 的开发者会犯两个经典错误：要么把 Actor 写成带 `synchronized` 和 `var` 字段的普通 Service Bean，要么在 `Behaviors.receiveMessage` 里直接执行阻塞 I/O 或 `Await.result` 把整个集群的心跳线程饿死。

这一篇我们不写玩具代码，直接拆解 `pekko-reference` 生产运行时的核心守护树与核心实体——[`TableActor.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala)、[`CaptureGuardian.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/cluster/CaptureGuardian.scala) 与 [`WorkerGuardian.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/WorkerGuardian.scala)——一次性吃透 Pekko Typed 的六条黄金法则。

---

## 1 Actor 模型的本质：单线程邮箱 + 不可变行为切换

传统的并发思维是“**多个线程争抢同一块可变内存**（于是不得不加 `synchronized` / `ReentrantLock` / `ConcurrentHashMap`）”；Pekko Typed 把它反过来了——**每个 Actor 永远严格串行处理邮箱（Mailbox）里的下一条消息，状态通过函数参数在 `Behavior` 切换时传递，彻底消灭锁竞争**。

```mermaid
stateDiagram-v2
    [*] --> idle: 实体首次被唤醒
    idle --> startingSnapshot: Start / WakeStart (有全量任务)
    idle --> recovering: Start / WakeStart (流式恢复)
    idle --> awaitingPushAutoRecover: PushCapturedGroups (冷表直推唤醒)
    awaitingPushAutoRecover --> recovering: autoRecover=true (预置 pendingWakePushes)
    startingSnapshot --> catchingUp: Snapshot 完成
    catchingUp --> streaming: CatchUp 完成 (物化流)
    recovering --> streaming: createStreamingAsync 完成 (先预置帧再 .run)
    streaming --> backoffWaiting: 瞬态失败 (1s..30s 指数退避)
    backoffWaiting --> recovering: BackoffTimer 到期重试
    streaming --> paused: 永久故障 (schema_incompatible / protocol_conflict)
    streaming --> [*]: Passivate (空闲超时卸载 -> 0 Heap)
```

上面这张图就是生产类 [`TableActor.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala) 真实的 **9 态纯函数有限状态机（FSM）**。翻遍整整 983 行源码，你找不到一把 `synchronized` 锁，也找不到一条 `java.sql.Connection` 或 `Await.result`——每一个状态都是一个纯粹的递归方法，返回一个新的 `Behavior[Command]`：

```scala
// TableActor.scala —— 用方法参数承载不可变状态，用返回值表达状态迁移
private def streaming(
    handle: TableCdcGraph.Handle,
    retryAttempt: Int,
    lastActivityAtMs: Long,
    stats: ActorRuntimeStats): Behavior[Command] =
  Behaviors.receiveMessage {
    case PushGroups(groups) =>
      handle.offer(groups)
      // 状态变更不是改字段，而是携带新快照返回下一个 Behavior
      streaming(handle, retryAttempt = 0, lastActivityAtMs = System.currentTimeMillis(), stats.recordPush(groups))

    case StreamFailed(cause) =>
      handle.close()
      if (ExecutionFailure.isRetryable(cause) && retryAttempt < maxRetries) {
        val delay = backoffDelay(retryAttempt)
        timers.startSingleTimer(RetryTimerKey, RetryTick, delay)
        backoffWaiting(retryAttempt + 1, cause)
      } else {
        paused(cause)
      }

    case Passivate =>
      handle.close()
      Behaviors.stopped
  }
```

> **新手心法 1：为什么状态机拆成多个 `private def stateX(...): Behavior[Command]` 比在一个 `receiveMessage` 里写十个 `if (phase == ...)` 好一万倍？**
> 因为编译器和类型系统会帮你约束每个状态下**合法携带的数据**：`idle` 态里根本不存在 `handle: TableCdcGraph.Handle`，绝不会出现空指针；`paused` 态里根本没有活跃流，收到重连定时器消息也不会误操作。

---

## 2 协议设计铁律：`sealed trait Command` + 内外消息隔离

在 Pekko Typed 里，`ActorRef[T]` 是**强类型**的——外部只能发送 `T` 及其子类型。一个非常优雅的生产习惯是把**对外公开命令**和**内部异步回调消息**放进同一个 `sealed trait`，但用 `private` 隐藏内部消息：

```scala
// CdcClusterStateCache.scala / TableActor.scala 通用范式
object MyEntity {
  // 1. 公开协议：跨节点传输的消息混入 CborSerializable 标记接口
  sealed trait Command extends CborSerializable
  final case class Start(replyTo: ActorRef[Ack]) extends Command
  case object Stop                               extends Command

  // 2. 内部私有协议：只能由本 Actor 内部的 pipeToSelf / timers / messageAdapter 产生
  sealed private trait InternalCommand extends Command
  private case object RetryTimerTick   extends InternalCommand
  private final case class AsyncLoaded(result: Try[Session]) extends InternalCommand
}
```

这样做有两个立竿见影的工程收益：
1. 外部调用者完全看不到 `AsyncLoaded` 或 `RetryTimerTick`，不可能误发内部消息破坏状态机；
2. 内部异步回调不需要跨网络序列化，不必受限于 Jackson/CBOR 序列化约束（可以直接携带非序列化的 `Throwable`、`Stream Handle` 等本地对象）。

---

## 3 核心红线：绝不在 Actor 线程里阻塞——`pipeToSelf` + 专用阻塞池

**这是 Pekko 生产系统最容易翻车的第 1 号红线。**

Pekko 默认使用 `default-dispatcher`（ForkJoinPool，线程数约等于 CPU 核数，例如 K8s 2 核 Pod 里往往只有 4~8 条线程）。整个集群的 **Gossip 心跳、Phi Accrual 故障检测、Sharding 路由、所有 Actor 的消息派发** 全部共享这几条线程！

如果你在 `Behaviors.receiveMessage` 里直接写了一句 `jdbc.executeQuery(...)` 或 `Thread.sleep(5000)`：
- 只要有 8 张表同时遇上 MySQL 行锁等待（`socketTimeout = 30s`），`default-dispatcher` 瞬间 100% 卡死；
- 该节点发不出集群心跳，10 秒后被其他节点判定 `Unreachable` 踢出集群，触发分片雪崩迁移！

**标准解法（本项目全仓严格遵守）**：
1. 为所有阻塞型 I/O 分配独立的固定线程池（[`CdcBootstrapKernel.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala) 中的 `cdc-graph-blocking` 专用 `ExecutionContext`，以及 [`CdcCaptureControlService.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcCaptureControlService.scala) 中的 `controlBlockingEc`）；
2. 在 Actor 内部启动异步 `Future` 后，**立刻返回当前或过渡态 `Behavior`**，通过 **`ctx.pipeToSelf`** 把 `Future` 的完成结果包装成一条内部消息投递回本 Actor 邮箱！

```scala
// TableActor.scala —— 异步物化标准范式：0 阻塞 Actor 线程
ctx.pipeToSelf(createStreamingAsync()) {
  case Success(graph) => InternalGraphReady(graph)
  case Failure(err)   => InternalGraphFailed(err)
}
// 立刻返回等待态，Actor 线程马上腾出来服务其他几百个表！
materializing(pendingWakePushes)
```

> **为什么一定要用 `ctx.pipeToSelf`，而不能在 `future.onComplete { ... }` 里直接改变量或发指令？**
> 因为 `future.onComplete` 运行在外部线程池上，如果直接读写 Actor 内部状态立刻产生线程安全竞争！而 `ctx.pipeToSelf` 保证回调被安全转化为一条普通消息，按顺序排进 Actor 邮箱，在 Actor 自己的单线程上下文里处理。

---

## 4 用 `Behaviors.withTimers` 彻底消灭 `ScheduledExecutorService`

在传统 Java 项目里，定时心跳、重试退避、后台 GC 往往到处 `Executors.newScheduledThreadPool(1)`，结果停机时忘记 `shutdownNow()` 导致线程泄露、或者定时线程和业务线程并发改状态互相踩踏。

本仓全仓 **0 个业务 `ScheduledExecutorService`**，所有周期与单次定时任务全部使用 `Behaviors.withTimers`（例如 [`CdcNodeTelemetryActor.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcNodeTelemetryActor.scala) 与 [`CaptureGuardian.scala`](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/cluster/CaptureGuardian.scala)）：

```scala
// CdcNodeTelemetryActor.scala —— 声明式周期定时器，随 Actor 停止自动回收
Behaviors.setup { ctx =>
  Behaviors.withTimers { timers =>
    timers.startTimerAtFixedRate(PulseTimerKey, PulseTick, 2.seconds)

    Behaviors
      .receiveMessage[Command] { case PulseTick =>
        emitPulse()
        Behaviors.same
      }
      .receiveSignal { case (_, PostStop) =>
        // Actor 停止时：定时器自动取消，无需手动管理线程句柄！
        stateCache ! CdcClusterStateCache.RemoveNode(nodeId)
        Behaviors.same
      }
  }
}
```

**三大优势**：
- **生命周期自动绑定**：Actor 一停（`Behaviors.stopped` 或父监督重启），所有定时器自动销毁，绝无线程泄露；
- **同键覆盖幂等**：`timers.startSingleTimer(IdleTimerKey, PassivateTick, 30.minutes)` 每次收到新数据重新调用会自动重置旧定时器，一行代码实现空闲钝化滑窗；
- **天然串行无锁**：定时器触发的是普通消息，和业务消息在同一个邮箱排队，零并发竞争。

---

## 5 监督树（Supervision Tree）与 `Behaviors.withStash` 实战坑

### 5.1 监督策略：把“可恢复抖动”和“致命崩溃”分开治

Pekko Typed 默认策略是：**子 Actor 抛未捕获异常时直接停止（Stop）**（与经典 Akka 默认 Restart 不同！）。因此在生产常驻守护 Actor 上必须显式包裹 `Behaviors.supervise`：

```scala
// CdcNodeTelemetryActor.scala —— 带抖动指数退避重启，防止故障风暴打爆 CPU/日志
Behaviors
  .supervise[Command](runningBehavior)
  .onFailure(SupervisorStrategy.restartWithBackoff(
    minBackoff = 1.second,
    maxBackoff = 15.seconds,
    randomFactor = 0.2
  ))
```

在 [`WorkerGuardian.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/WorkerGuardian.scala) 中可以看到完整的生产监督树分层：
- 根 Guardian 启动时按依赖顺序拉起 `JournalGuardian`、`SnapshotChunkWorkerPool`、`CdcClusterStateCache`、`TableCdcSharding`、`ShardedDaemonTaskActivator`、`CdcNodeTelemetryActor`；
- 任何外围遥测 Actor 异常重启，绝不会波及核心 `TableCdcSharding` 数据面。

### 5.2 生产踩坑复盘：`Behaviors.withStash` 的“满溢出”与“释放时机”

在等待异步初始化完成前，如果外部不断发来业务消息，Pekko 提供了 `Behaviors.withStash(capacity = 1024)` 暂存消息，初始化完成后调用 `stash.unstashAll(nextBehavior)` 回放。但我们在千表并发压测中踩过两个真实深坑：

1. **必须设硬上限且防 `StashOverflowException`**：无限大的 Stash 会把堆内存撑爆；本仓在冷表唤醒时显式有界收集（超过上限丢弃直推提示，交由后续持久化日志兜底，因为推流只是加速提示而非唯一数据源）；
2. **警惕 `unstashAll` 与副作用启动的时序竞态**：`TableActor` 曾因在 `unstashAll` **之前**就调用了下游流 `.run()`，导致流在首次拉取时看到空队列、1,000 张冷表同时打爆数据库查询！最终改为在 `materializing` 阶段用 `pendingWakePushes` 显式收集并在 `.run()` **之前**预注入队列（第三篇会深入剖析这场战役）。

---

## 6 动手实验：亲手跑通本篇源码与单测

打开终端，在本仓根目录直接运行下面两条零外部依赖的测试，亲眼观察 `TableActor` 纯函数异步物化与 `CdcNodeTelemetryActor` 定时器行为：

```bash
# 1. 验证 TableActor 异步物化、冷唤醒预置帧与非阻塞状态切换
sbt "pekko-cdc-worker/testOnly cn.xuyinyin.magic.cdc.worker.stream.TableActorAsyncMaterializeSpec"

# 2. 阅读重点源码（推荐顺序）
#   - worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/WorkerGuardian.scala
#   - common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcNodeTelemetryActor.scala
#   - worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala
```

**思考练习**：翻开 [`CdcNodeTelemetryActor.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcNodeTelemetryActor.scala)，看看它在第 126 行是怎么处理每 30 秒一次的 JDBC 持久化镜像（`durableStoreOpt`）的——为什么它把 SQL 放进 `Future(blocking { ... })` 而不是直接在 `PulseTick` 分支里同步调用？

掌握了单节点 Actor 的编写纪律后，下一篇我们把多台机器连成集群，学习 Pekko Cluster 的角色隔离、服务发现、分布式锁取舍与 CRDT 最终一致数据——见[第二篇：Pekko Cluster、角色隔离与分布式协调](02-pekko-cluster-ddata-coordination.md)。
