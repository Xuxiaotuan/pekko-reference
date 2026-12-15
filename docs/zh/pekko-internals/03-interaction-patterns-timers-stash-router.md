# Apache Pekko 原理与架构精讲（三）：Pekko Typed 交互模式与并发原语——Tell、Ask、PipeToSelf、Timer、Stash 与 Router

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

从 Classic Akka 迁移到 **Pekko Typed** 时，最大的思维冲击是：**`sender()` 没了！** 在 Typed 世界里，Actor 收到一条消息时不知道谁发来的，如果协议需要回复，发送方必须在消息里**显式携带强类型的 `replyTo: ActorRef[Response]`**。

这看似多敲了几个字，却让整个系统的消息契约在编译期 100% 可验证。这一篇系统梳理 Pekko Typed 官方提炼的 **7 种标准交互模式**，以及生产中高频使用的三大并发原语——**`Timers`、`StashBuffer` 与 `Routers`**。

---

## 1 Pekko Typed 的七大标准交互模式

```mermaid
flowchart LR
    subgraph PATTERNS["Pekko Typed 常见消息编排全景"]
        P1["1. Fire-and-Forget<br/>ref ! cmd (最低开销)"]
        P2["2. Request-Response<br/>cmd(replyTo = ctx.self)"]
        P3["3. Adapted Response<br/>ctx.messageAdapter(res => MyWrap(res))"]
        P4["4. Actor-to-Actor Ask<br/>ctx.ask(target)(replyTo => Req(replyTo))"]
        P5["5. Per-Session Child<br/>每次聚合临时 spawn 短命子 Actor"]
        P6["6. PipeToSelf<br/>ctx.pipeToSelf(future)(Try => InternalMsg)"]
        P7["7. Outside Ask<br/>AskPattern: ref.ask(Req)(timeout, scheduler)"]
    end
```

### 模式 1：Fire-and-Forget（`!` Tell）
最轻量、最推荐的默认通信方式，零超时对象、零临时回调 Actor：
```scala
metricsActor ! RecordLatency(table = "orders", millis = 12)
```

### 模式 2：Request-Response（显式 `replyTo`）
请求方把自己（或另一个下游接收者）的 `ActorRef[Response]` 塞进命令对象：
```scala
final case class GetBalance(accountId: String, replyTo: ActorRef[Balance]) extends Command
// 服务端回复：
replyTo ! Balance(accountId, amount = 500)
```
> **高级技巧（转发链）**：因为 `replyTo` 是普通参数，A 发请求给 B，B 查完路由可以直接把带着 `A` 的 `replyTo` 的消息原封不动转给 C，由 C 直接回给 A，省去 B 中转一次！

### 模式 3：Adapted Response（`ctx.messageAdapter`）
当 Actor A（协议 `CommandA`）需要向 Actor B 订阅或请求，但 B 回复的类型是 `ResponseB`（并不是 `CommandA` 的子类）时，使用 `messageAdapter` 做零耦合协议桥接：
```scala
val adapter: ActorRef[ResponseB] = ctx.messageAdapter[ResponseB](resp => WrappedResponseB(resp))
actorB ! Subscribe(adapter)
```
> **避坑注意**：`ctx.messageAdapter` 应在 `Behaviors.setup` 里只注册**一次**并复用！不要在 `receiveMessage` 里每收到一条消息就创建一个新 adapter，否则会导致内存泄漏。

### 模式 4：Actor-to-Actor `ctx.ask`（带超时的一对一请求）
当你不仅需要类型适配，还需要**严格超时控制**（比如 3 秒没回就走超时降级分支）时，用 `ctx.ask`：
```scala
implicit val timeout: Timeout = 3.seconds
ctx.ask(inventoryActor, replyTo => ReserveStock(sku, qty, replyTo)) {
  case Success(Reserved(id)) => StockReserved(id)
  case Failure(ex)           => StockReserveTimedOut(ex.getMessage)
}
```
`ctx.ask` 会在后台创建一个极轻量的临时 `PromiseActorRef`，不管成功还是超时，最终都会转化成你本 Actor 协议里的消息排入邮箱——**完全不阻塞当前 Actor 线程**！

### 模式 5：Per-Session Child Actor（聚合多个上游响应的优雅范式）
如果处理一次用户请求需要同时向“账户 Actor + 风控 Actor + 库存 Actor”三个上游发请求、凑齐三份结果再汇总回复给客户端，**千万不要把中间收集状态 `Map[reqId, PartialState]` 塞进主 Actor 里**（会迅速变成难以清理超时的泥潭）！

正确做法是**为这次请求临时 `spawn` 一个匿名短命 Session Child Actor**：它独占本次请求的局部状态和 5 秒超时定时器，凑齐 3 份回复后直接回给原始 `replyTo`，然后立刻返回 `Behaviors.stopped` 自毁！这是 Actor 并发设计中最优雅的“状态隔离”模式之一。

### 模式 6：`ctx.pipeToSelf`（桥接 `Future` 生态）
任何返回 `scala.concurrent.Future[T]` 的外部库（JDBC、Redis、HTTP 客户端、Pekko Streams）接入 Actor，**唯一安全桥梁就是 `ctx.pipeToSelf`**（详见第一篇与本仓 `TableActor` 实战）：
```scala
ctx.pipeToSelf(asyncLoadFromDb(id)) {
  case Success(row) => DbLoaded(row)
  case Failure(err) => DbLoadFailed(err)
}
```

### 模式 7：从 Actor 外部调用（`AskPattern`）
在 Pekko HTTP 路由或 `main` 函数中向 Actor 要结果时，引入 `org.apache.pekko.actor.typed.scaladsl.AskPattern._`：
```scala
import org.apache.pekko.actor.typed.scaladsl.AskPattern._
implicit val timeout: Timeout     = 5.seconds
implicit val scheduler: Scheduler = system.scheduler
val res: Future[TaskView]         = controlActor.ask(replyTo => GetTask(taskId, replyTo))
```

---

## 2 `Behaviors.withTimers`：零泄露定时调度与时间轮原理

Pekko 底层 `Scheduler` 使用高效的 **HashedWheelTimer（分层时间轮）**，$O(1)$ 插入与取消大量定时任务。在 Actor 内部永远使用 `Behaviors.withTimers` 而不是直接调 `system.scheduler.scheduleOnce`：

| API | 语义与关键区别 | 典型场景 |
| --- | --- | --- |
| `startSingleTimer(key, msg, delay)` | 一次性定时；**同 `key` 再次调用会自动取消旧定时器并重新计时** | 空闲钝化（30m 无消息重置）、指数退避重试 |
| `startTimerAtFixedRate(key, msg, interval)` | 固定频率（按墙钟节拍，追赶漂移） | 心跳上报、周期指标采集 |
| `startTimerWithFixedDelay(key, msg, delay)` | 固定延迟（不追赶漂移，防止系统卡顿时消息连发雪崩） | 后台巡检、慢查询轮询、GC 清理 |

> **关键细节**：通过 `withTimers` 创建的定时器，在 Actor 发生 `Restart` 或 `Stop` 时由框架**自动取消**，且保证取消前已在途的过期消息不会被投递给新重启的实例（这是直接调用 `system.scheduler` 做不到的！）。

---

## 3 `Behaviors.withStash`：异步初始化期的有界缓冲

当 Actor 正在异步加载数据库配置（处于 `loading` 态），此时外部不断发来业务请求，如果直接丢弃会丢数据，如果阻塞又会卡死 Dispatcher。`Behaviors.withStash(capacity)` 提供了优雅的暂存与按序回放机制：

```scala
Behaviors.withStash(capacity = 512) { buffer =>
  def loading(): Behavior[Command] =
    Behaviors.receiveMessage {
      case ConfigLoaded(cfg) =>
        // 按原始到达顺序把暂存消息全部放回邮箱头部，并切入 running(cfg)！
        buffer.unstashAll(running(cfg))
      case other =>
        if (buffer.isFull) dropOrReplyBusy(other)
        else buffer.stash(other)
        Behaviors.same
    }
  loading()
}
```
> **两条工程守则**：① `capacity` 永远设合理上限，并在 `buffer.isFull` 时显式降级/拒绝（防 `StashOverflowException`）；② 确保 `unstashAll(nextBehavior)` 之前，`nextBehavior` 所需的所有内部队列已经就绪（避免本仓在第三篇实战中复盘过的“`.run()` 先于 `unstashAll` 触发空查库风暴”竞态）。

---

## 4 `Routers`：Pool Router vs Group Router

当某个无状态计算或阻塞 I/O 任务需要把消息分散给多个工作 Actor 并行执行时，Pekko 提供两类内置路由器：

| 对比维度 | **Pool Router（`Routers.pool`）** | **Group Router（`Routers.group`）** |
| --- | --- | --- |
| **子 Actor 生命周期** | 路由器自己 `spawn` 并监督这批子 Actor（同节点） | 路由目标由外部独立创建并注册到 **`Receptionist`**（可跨多台集群节点！） |
| **扩缩容方式** | 固定池大小 `poolSize` | **动态弹性**：K8s HPA 新增一个 Worker Pod 注册 `ServiceKey` 后，Group Router 自动把流量分过去！ |
| **内置路由策略** | 默认 `RoundRobin`；可选 `Random`、`ConsistentHashing`（按业务键哈希保序） | 默认 `Random`；可选 `RoundRobin`、`ConsistentHashing` |
| **本仓真实对应** | `SnapshotChunkWorker.poolBehavior`（单 Pod 内固定本地池） | `SnapshotChunkWorker.groupRouterBehavior`（跨 Worker Pod 动态快照池） |

---

## 小结

掌握了这 7 种交互模式和 3 大原语，你就能应对单机与集群内 99% 的异步编排需求——记住核心原则：**优先 `Tell`，需要超时用 `ctx.ask`，多源聚合用短命 Session Child，外部 `Future` 一律 `pipeToSelf`，定时任务一律 `withTimers`，跨节点弹性路由用 `Group Router + Receptionist`**。

当这些消息跨越 JVM 边界飞向另一台 K8s Pod 时，底层网络引擎是如何高速序列化、防止大包阻塞心跳的？下一篇深入 **Pekko Remoting 与 Artery 传输引擎**——见[第四篇：Pekko Remoting 与 Artery 引擎](04-remoting-artery-and-serialization.md)。
