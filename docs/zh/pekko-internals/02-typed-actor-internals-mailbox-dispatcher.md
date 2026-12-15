# Apache Pekko 原理与架构精讲（二）：Pekko Actor Typed 内核解剖——ActorSystem、Mailbox、Dispatcher 与监管树

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

写过几行 `Behaviors.receiveMessage` 之后，如果你想真正驾驭 Pekko、在 CPU 飙高或消息堆积时一眼定位瓶颈，就必须搞清楚 Actor 在 JVM 内部的物理运行机理：**成千上万个 Actor 怎么共享寥寥几条 OS 线程？消息发出去之后经过了哪几层队列？子 Actor 崩溃时信号是怎么逐级上报的？**

这一篇我们把 Pekko Actor Typed 的单机运行时拆成五个物理部件逐一剖解。

---

## 1 `ActorSystem` 与层级路径（`ActorPath`）

每一个 Pekko 应用都以一个重型对象 **`ActorSystem[T]`** 为根。它持有全局配置（Typesafe Config HOCON）、所有线程池（Dispatcher）、定时器调度器（Scheduler）、序列化注册表、日志系统以及整棵 Actor 监督树的根节点：

```text
pekko://my-system@10.233.65.138:2551   <── 协议 + 系统名 + 网络地址 (本地运行无 @host:port)
 ├── /system                           <── Pekko 框架内部守护者 (日志、Sharding、DData、DeadLetters)
 │    └── /sharding/pekko-cdc-table/3/task-001#947450420
 └── /user                             <── 用户应用根守护者 (ActorSystem(rootGuardian, "my-system"))
      ├── /JournalGuardian
      ├── /ClusterStateCache
      └── /SnapshotChunkWorkerPool
```

### 辨析三个最易混淆的概念：`ActorPath` vs `ActorRef` vs `UID`
- **`ActorPath`（逻辑路径）**：像街道门牌号 `/user/order-101`，一个 Actor 死后可以在同一个路径上重新创建新实例；
- **`UID`（实例唯一编号 `#947450420`）**：每次 `spawn` 都会生成一个全局随机整型 UID，用于区分同一路径的“前世”与“今生”；
- **`ActorRef[T]`（强类型化身引用）**：等于 **`ActorPath + UID`**！如果 `order-101#100` 死了，后来在同一路径新建了 `order-101#200`，发往旧 `ActorRef(order-101#100)` 的消息**绝不会误投给新实例**，而是安全落入 `DeadLetters`——彻底杜绝并发环境下的幽灵消息错投！

---

## 2 `Behavior[T]` 的两种编程风格与性能取舍

Pekko Typed 提供 **函数式（Functional）** 与 **面向对象（OO / `AbstractBehavior`）** 两种写法，但工程界（以及本仓 `pekko-reference`）压倒性推崇**函数式不可变状态机**：

```scala
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors

object CounterActor {
  sealed trait Command
  final case class Increment(delta: Int)        extends Command
  final case class GetValue(replyTo: ActorRef[Int]) extends Command
  case object Stop                              extends Command

  def apply(initial: Int = 0): Behavior[Command] =
    Behaviors.setup { ctx =>
      ctx.log.info("CounterActor booted with initial={}", initial)
      running(initial)
    }

  private def running(current: Int): Behavior[Command] =
    Behaviors.receiveMessage {
      case Increment(delta) =>
        running(current + delta) // 返回携带新状态的新 Behavior，无任何 var！
      case GetValue(replyTo) =>
        replyTo ! current
        Behaviors.same           // 状态不变时返回 Behaviors.same 避免重复分配闭包
      case Stop =>
        Behaviors.stopped        // 优雅终止，触发 PostStop 信号
    }
}
```

- **`Behaviors.same`**：在高频消息且状态未变时返回单例对象 `Behaviors.same`，零额外对象分配；
- **`Behaviors.unhandled`**：声明当前状态不处理该消息（会发布到 `EventStream` 的 `UnhandledMessage` 便于排障，且不销毁 Actor）；
- **`Behaviors.ignore`**：静默丢弃所有后续消息但不停止 Actor；
- **`Behaviors.stopped`**：停止当前 Actor，并可通过 `Behaviors.stopped(() => cleanup())` 注册停止后清理回调。

---

## 3 `Mailbox` 与 `Dispatcher`：百万 Actor 如何跑在 8 条 CPU 线程上？

**新手最大的误解**：以为“1 个 Actor = 1 条 OS 线程”。实际上 **1 个空闲的 Actor 在 JVM 里只占约 300~500 字节堆内存、消耗 `0` 条线程**！

秘密在于 **`Mailbox`（邮箱队列）与 `Dispatcher`（线程池调度器）的 M:N 解耦**：

```mermaid
flowchart LR
    subgraph ACTORS["内存中的 10,000 个 Actor 实例 (仅占几 MB 堆)"]
        M1["Actor #1 Mailbox (非空, 3条待处理)"]
        M2["Actor #2 Mailbox (空, 休眠状态)"]
        M3["Actor #3 Mailbox (非空, 12条待处理)"]
    end

    subgraph DISP["Dispatcher (ForkJoinPool, 8 条工作线程)"]
        T1["Worker Thread 1"]
        T2["Worker Thread 2"]
    end

    M1 -->|"作为 Runnable 投递进池"| T1
    M3 -->|"作为 Runnable 投递进池"| T2
    T1 -->|"消费完 throughput=5 条后归还线程"| M1
```

### 3.1 调度过程的三步真相
1. 当外部调用 `actorRef ! msg` 时，消息被无锁入队到该 Actor 专属的 **`Mailbox`**（默认基于高性能无锁 MPSC 队列 `NodeMessageQueue`）；
2. 若该 Mailbox 此前为空，Pekko 会以 CAS 原子标记将其设为“已调度”，并把 `Mailbox` 本身作为一个 `Runnable` 提交给 **`Dispatcher`** 的线程池；
3. 某条工作线程领到该 `Mailbox` 后，连续弹出并执行最多 **`throughput`（默认 `5`）** 条消息，随后立刻归还线程给其他活跃 Actor（防止一个高频热点 Actor 饿死同池的其他 9,999 个 Actor）。
4. **内存可见性保证（Happens-Before）**：即使第 1 条消息在 Thread-1 执行、第 2 条消息在 Thread-4 执行，Pekko 的 `Mailbox` 调度器通过内存屏障（`Unsafe` / `VarHandle` volatile 状态位）严格保证了**“前一条消息的所有内存写操作，对后一条消息 100% 可见”**——这就是 Actor 内绝不需要 `volatile` 或 `synchronized` 的底层原理！

### 3.2 四类生产常用 `Mailbox`
| Mailbox 类型 | 底层特征 | 适用场景 |
| --- | --- | --- |
| **`SingleConsumerOnlyUnboundedMailbox`（默认）** | MPSC 无锁单消费者链表队列，极低延迟 | 95% 常规 Actor（需配合上层协议或 Streams 做背压） |
| **`BoundedMailbox`** | 有界队列，满后阻塞发送方或超期丢进 `DeadLetters` | 需要硬内存上限的防护型边界 Actor（慎用阻塞模式以免反卡发送方） |
| **`UnboundedPriorityMailbox`** | 基于堆的优先级队列 | 控制指令（如 `Stop`/`Cancel`）必须插队越过积压数据消息的场景 |
| **`UnboundedControlAwareMailbox`** | 双队列分离，`ControlMessage` 永远优先出队 | 比全排序优先级队列开销低得多的紧急控制面通道 |

### 3.3 Dispatcher 隔离：保护 `default-dispatcher` 的铁律
在 HOCON 配置中，任何同步阻塞调用（JDBC、磁盘 fsync、阻塞 HTTP）**必须显式隔离到独立的 `ThreadPoolExecutor` Dispatcher**，绝不污染全局默认的 `ForkJoinPool`：

```hocon
my-blocking-io-dispatcher {
  type = Dispatcher
  executor = "thread-pool-executor"
  thread-pool-executor {
    fixed-pool-size = 16
  }
  throughput = 1 # 阻塞任务每条都很耗时，设 1 避免单个 Actor 垄断线程
}
```
在代码里通过 `ctx.system.dispatchers.lookup(DispatcherSelector.fromConfig("my-blocking-io-dispatcher"))` 获取该 `ExecutionContext` 给 `Future` 使用，或 `ctx.spawn(behavior, "db-worker", DispatcherSelector.fromConfig(...))` 直接绑定给专职 Actor。

---

## 4 生命周期信号、`DeathWatch` 与监督树（Supervision）

Actor 不仅接收业务消息，还通过 `.receiveSignal` 处理框架发出的**系统信号（`Signal`）**：

| 系统信号 | 触发时机 | 典型用法 |
| --- | --- | --- |
| **`PreRestart`** | 被 `SupervisorStrategy` 捕获异常、即将重启前 | 释放当前已损坏的数据库连接、网络 Socket 或临时文件句柄 |
| **`PostStop`** | Actor 彻底停止（自身返回 `stopped`、父节点停掉或系统关闭） | 注销外部资源、从 DData/注册表摘除本节点、刷出最后一批缓冲 |
| **`Terminated(ref)`** | 被 `ctx.watch(childRef)` 监控的另一个 Actor（本地或跨节点）死亡 | 清理对该子 Actor 的路由映射、触发故障重派或任务重试 |
| **`ChildFailed(ref, cause)`** | `Terminated` 的子类，表明被监控子 Actor 是因抛异常而非正常退出死亡 | 区分“正常停机”与“异常崩溃”，按异常类型做差异化恢复 |

### 4.1 Pekko Typed 的监督机制与 Classic Akka 的关键区别
- **默认行为不同**：Pekko Typed 默认**不重启**——子 Actor 抛未捕获异常时默认直接 `Stop`，并把 `ChildFailed` 信号发给监控它的父 Actor；
- **显式包裹 `Behaviors.supervise`**：若希望异常自愈，必须在子 Behavior 外层显式套壳：

```scala
val resilientChild: Behavior[Command] =
  Behaviors
    .supervise(
      Behaviors
        .supervise(workerBehavior)
        .onFailure[IllegalStateException](SupervisorStrategy.stop) // 不可恢复逻辑错：直接停止隔离
    )
    .onFailure[SQLException](
      SupervisorStrategy.restartWithBackoff(
        minBackoff = 1.second,
        maxBackoff = 30.seconds,
        randomFactor = 0.2 // 随机抖动防集群惊群效应！
      ).withMaxRestarts(10)
    )
```

> **重要细节**：如果希望 Actor 在重启时**不丢失已初始化的只读上下文**，可以把 `Behaviors.setup` 放在 `Behaviors.supervise` **外部**；反之如果想重启时彻底重建一切依赖，就把 `Behaviors.setup` 放在 `supervise` **内部**！

---

## 小结

这一篇把 Pekko 单机运行时的底层机制摊开在了阳光下：
- **`ActorRef = ActorPath + UID`** 保证永不向“同名重生实体”误投幽灵消息；
- **`Mailbox` + `Dispatcher`** 用 M:N 调度 + 内存屏障让数万个 Actor 共享几条线程且零锁安全；
- **阻塞池与 `default-dispatcher` 物理隔离**是集群心跳永不假死的生命线；
- **`Behaviors.supervise` + `PreRestart / PostStop / DeathWatch`** 构成了声明式自愈与故障隔离闭环。

理解了单个 Actor 怎么跑之后，下一篇我们系统梳理多个 Actor 之间协作的 **7 种标准 Typed 交互模式、定时器、Stash 与 Router 路由**——见[第三篇：Pekko Typed 交互模式与并发原语](03-interaction-patterns-timers-stash-router.md)。
