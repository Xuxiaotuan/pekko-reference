# Apache Pekko 原理与架构精讲（二）：Pekko Actor Typed 内核解剖——ActorSystem、Mailbox、Dispatcher 与监管树

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

写过几行 `Behaviors.receiveMessage` 之后，如果你想真正驾驭 Apache Pekko——而不是在生产环境出现 CPU 飙高、P99 尾延迟抖动、消息无声丢失或集群莫名剔除节点时束手无策——就必须掀开抽象层，直视 Actor 在 JVM 内部的物理运行机理：

- 成千上万个 Actor 究竟是如何共享寥寥十来条 OS 线程并发执行的？
- 为什么 Actor 内部读写普通非 `volatile` 字段，在不同线程间切换时依然 100% 线程安全？
- 一个刚 `spawn` 出来的 Actor 还没构造完，外部并发发来的第一批消息为什么不会丢？
- 为什么在默认 Dispatcher 里写一行同步 JDBC 查询，会演变成整个 Pekko Cluster 脑裂的头号生产事故？

本篇我们将把 **Pekko Actor Typed 单机运行时**拆解为五大物理引擎部件，从源码类结构、JMM 内存屏障到线程池公式逐层剖透。

---

## 1 `ActorSystem` 与运行时内核类全景

### 1.1 `ActorSystem[T]` 与三棵内置 Guardian 树

每一个 Pekko 应用都以一个重型基础设施对象 **`ActorSystem[T]`** 为根。在生产环境中，**一个 JVM 进程通常只创建一个 `ActorSystem`**（它是重型对象，持有一整套线程池、定时轮调度器、Typesafe Config HOCON 配置树、序列化注册表、`EventStream` 事件总线、`DeadLetters` 死信箱以及网络引擎实例）。

在底层实现上（`org.apache.pekko.actor.typed.internal.adapter.ActorSystemAdapter`），Pekko Typed 并没有抛弃经过十余年生产锤炼的 `pekko-actor`（Classic）内核，而是将 Typed 的强类型契约严丝合缝地构建在 Classic 运行时之上。整棵 Actor 层次树由根守护者 `/` 向下分叉出三大域：

```text
pekko://order-system@10.233.65.138:2551   <── 协议 + 系统名 + 远程地址 (本地单机模式无 @host:port)
 ├── /system                              <── 系统守护者 (SystemGuardian): 日志、Cluster、Sharding、DData、Artery
 │    ├── /sharding/order-entity/17/ORD-9527#947450420
 │    └── /IO-TCP / ArteryTransport
 ├── /user                                <── 用户根守护者 (UserGuardian): 即 ActorSystem(rootBehavior, "order-system")
 │    ├── /OrderCoordinator#18293011
 │    │    ├── /PaymentWorker-1#49021882
 │    │    └── /PaymentWorker-2#49021883
 │    └── /MetricsCollector#77281904
 └── /temp                                <── 临时系统路径: 存放 AskPattern 创建的短命 PromiseActorRef ($a, $b...)
```

> **优雅停机顺序的底层秘密**：当调用 `system.terminate()` 时，Pekko 严格先停止 `/user` 下的全部用户业务 Actor，等所有用户 Actor 执行完 `PostStop` 彻底退出后，最后才关闭 `/system` 下的日志 Actor、Cluster 通信与持久化插件——这保证了用户 Actor 在关机清理期间依然可以正常打日志、向数据库刷写最终状态并向集群发送 `Leaving` 通知。

### 1.2 核心内核类：`ActorCell` 与 `RepointableActorRef`

当你调用 `context.spawn(OrderActor(), "ORD-9527")` 时，JVM 堆里究竟创建了哪些核心对象？

```mermaid
flowchart LR
    CALLER["调用方持有<br/>ActorRef[OrderCmd]<br/>(RepointableActorRef)"]
    CELL["ActorCell<br/>(运行时执行引擎)"]
    MB["Mailbox<br/>(userQueue + systemQueue)"]
    ADAPT["ActorAdapter<br/>(桥接 Classic 到 Typed Behavior)"]
    BEH["当前 Behavior[OrderCmd]<br/>(不可变状态机节点)"]
    CHILDREN["ChildrenContainer<br/>(不可变红黑树/Map 存子 Actor)"]
    WATCH["watchedBy: Set[ActorRef]<br/>(DeathWatch 观察者集合)"]

    CALLER -- "cell 指针 (volatile / Atomic)" --> CELL
    CELL --> MB
    CELL --> ADAPT
    ADAPT --> BEH
    CELL --> CHILDREN
    CELL --> WATCH
```

1. **`ActorCell`**：真正的幕后大管家。它把 `Mailbox`、`Dispatcher`、子 Actor 路由表（`ChildrenContainer`）、当前活跃的 `Behavior` 包装器以及 `DeathWatch` 监控表粘合在一起。调用方**绝对拿不到 `ActorCell` 的引用**，所有外部交互都必须经过 `ActorRef` 网关；
2. **`RepointableActorRef`（解决并发构造期的精妙设计）**：
   思考一个极易被忽视的并发竞态：线程 A 调用 `val ref = ctx.spawn(heavyActor, "worker")` 后，立刻把 `ref` 塞给另外 10 个线程并发执行 `ref ! Msg`。此时 `heavyActor` 甚至还没在目标 Dispatcher 线程上完成 `Behaviors.setup` 初始化，消息怎么办？
   Pekko 用 **`RepointableActorRef`** 完美化解了这个问题：
   - `spawn` 调用在父线程里**同步创建**一个轻量的 `RepointableActorRef`，它的内部指针最初指向一个轻量的占位单元 **`UnstartedCell`**（内含一个无锁暂存队列），然后立刻把 `ref` 返回给父 Actor（因此 `spawn` 耗时极短，绝不阻塞父线程！）；
   - 同时，Pekko 向 `Mailbox` 的系统队列投递一条 `Create` 系统消息，交由目标 `Dispatcher` 异步初始化真正的 `ActorCell` 并执行 `Behaviors.setup`；
   - 在此窗口期内，外部发往该 `ref` 的所有业务消息全部安全落入 `UnstartedCell` 的暂存链表；
   - 一旦真实 `ActorCell` 初始化完毕，框架调用 `RepointableActorRef.point()`，通过底层原子更新将内部指针从 `UnstartedCell` **一次性原子切换**为真实 `ActorCell`，并按原序把暂存期间收到的所有消息无缝冲刷（drain）进真实 `Mailbox`！

### 1.3 深度辨析：`ActorPath` vs `ActorRef` vs `ActorSelection`（与 `UID` 的防幽灵机制）

这三个概念是面试与排障的高频失分点，必须从生命周期和底层标识彻底划清：

| 概念 | 物理组成 | 生命周期与语义 | 生产注意事项 |
| --- | --- | --- | --- |
| **`ActorPath`** | 协议 + 地址 + 层级路径<br/>（如 `pekko://sys/user/order-1`） | 纯逻辑名称（类似“街道门牌号”），哪怕路径上没有任何活着的 Actor，路径对象本身也可以合法构造 | 不能直接发消息；同一个路径在不同时间点可能住着先后创建的两个不同实例 |
| **`ActorRef[T]`** | **`ActorPath + 32-bit 随机 UID`**<br/>（如 `/user/order-1#947450420`） | 指向某一个特定**化身（Incarnation）**的强类型句柄，不可变、可网络序列化、支持 `DeathWatch` | **Pekko Typed 唯一推荐的寻址句柄**。目标一旦停止，该 `ActorRef` 永久失效 |
| **`ActorSelection`** | 路径通配符表达式<br/>（如 `/user/worker-*`） | Classic Akka 遗留机制，每次发消息都要从根节点逐层遍历路径查找，**无类型安全、不支持 `DeathWatch`、无法感知目标重启换身** | **Pekko Typed 已正式废除**！需要按逻辑名称发现服务时，一律改用第三篇讲解的强类型 **`Receptionist`** |

**为什么 `UID` 是分布式并发安全的护城河？**
假设订单实体 `/user/order-101`（化身 `#100`）因严重异常被 `stop` 销毁，50 毫秒后业务层在同一路径 `/user/order-101` 重新 `spawn` 了一个全新实例（化身 `#200`）。此时，网络延迟导致一条原本发给旧实例 `#100` 的过期取消指令 `CancelOrder` 迟迟抵达节点：
- 由于旧指令携带的目标 `ActorRef` 内含 `UID = 100`，节点在路由比对时发现当前存活实例的 `UID = 200 != 100`；
- 框架**断然拒绝将该消息投递给 `#200`**，而是直接路由到 `DeadLetters` 并记录告警日志！
- 这就从运行时底层彻底杜绝了分布式系统最可怕的**“前世幽灵消息误杀今生实例”**漏洞。

---

## 2 不可变 `Behavior[T]` 状态机底层解释引擎

Classic Akka 使用继承 `Actor` 基类 + `var` 可变成员变量 + `Receive`（`PartialFunction[Any, Unit]`）的编程模型，编译器完全无法检查你给一个订单 Actor 发了一个字符串 `String` 的低级错误。

**Pekko Typed** 彻底重塑了这一抽象，将 Actor 定义为一个**强类型、显式返回下一状态的函数式状态机：`Behavior[T]`**。

### 2.1 `Behavior` 解释器的底层运行循环

在 `org.apache.pekko.actor.typed.internal` 包下，Typed Actor 的所有行为都归结为一组不可变的 AST 节点子类（`BehaviorImpl.ReceiveBehavior`、`DeferredBehavior`、`Interceptor`、`SameBehavior`、`StoppedBehavior`、`UnhandledBehavior`）。

每当底层 `ActorCell` 从 `Mailbox` 取出一条消息交给 `ActorAdapter` 时，运行循环的核心伪逻辑如下：

```scala
// 概念化的 Pekko Typed Behavior 解释核心循环（对应 Behavior.interpretMessage & canonicalize）
def processMessage(ctx: ActorContextImpl[T], current: Behavior[T], msg: T): Behavior[T] = {
  // 1. 执行当前 Behavior 的消息处理函数，得到原始返回值 nextRaw
  val nextRaw: Behavior[T] = current match {
    case recv: ReceiveBehavior[T]   => recv.onMessage(ctx, msg)
    case inter: Interceptor[_, T]   => inter.aroundReceive(ctx, msg, target)
    case _                          => Behavior.unhandled
  }

  // 2. 规范化（Canonicalize）状态跃迁结果：
  //    - 如果返回 Behaviors.same      -> 直接复用 current 引用（零额外状态切换）
  //    - 如果返回 Behaviors.unhandled -> 向 EventStream 发布 UnhandledMessage 事件，并复用 current
  //    - 如果返回 Behaviors.stopped   -> 触发 PostStop 信号并终止当前 ActorCell
  //    - 如果返回 DeferredBehavior    -> 立即在当前线程求值（展开 Behaviors.setup），直到收敛为具体 Receive 节点！
  val canonicalNext = Behavior.canonicalize(nextRaw, current, ctx)
  canonicalNext
}
```

这里有三个决定生产稳定性的底层细节，必须烂熟于心：

1. **`DeferredBehavior`（`Behaviors.setup`）的延迟求值魔力**：
   当你调用 `ctx.spawn(MyActor(), "my-actor")` 时，如果 `MyActor()` 返回的是 `Behaviors.setup { childCtx => ... }`，里面的闭包代码**绝对不会在父 Actor 线程里执行**！它会被包装成一个轻量的 `DeferredBehavior` 对象；直到子 Actor 自己的 `ActorCell` 在其专属 `Dispatcher` 线程上正式启动、准备接收第一条消息前，`Behavior.start` 才会触发求值。这保证了：① 所有耗时的初始化（如创建子 Actor、注册 `Receptionist`、绑定 `TimerScheduler`）都在子 Actor 自己的隔离域和线程池内完成；② 初始化阶段抛出的异常受子 Actor 外层的 `Behaviors.supervise` 保护，绝不会炸毁父 Actor！
2. **`Behaviors.same` vs `Behaviors.empty` vs `Behaviors.ignore`**：
   - `Behaviors.same`：保持当前行为和状态不变（返回全局单例对象，**零堆内存分配**）；
   - `Behaviors.unhandled`：表示当前状态刻意不接受该消息，框架保持当前行为不变，同时向 `EventStream` 发送 `UnhandledMessage`（生产监控可捕获异常状态流转！）；
   - `Behaviors.ignore`：吞掉所有后续消息但保持 Actor 存活；
   - `Behaviors.stopped`：优雅停止当前 Actor，并在退出前触发 `PostStop` 信号（可选传入 `() => cleanup()` 回调）。
3. **有限状态机（FSM）的编译期不变量保护**：
   把状态建模为不同的函数（携带该状态专属的不可变参数），而不是把 15 个可空 `var` 字段塞进同一个类里，可以把无数难以追踪的 `NullPointerException` 和非法状态组合消灭在代码结构阶段：

```scala
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors

object OrderFsmActor {
  sealed trait Command
  final case class SubmitPayment(txId: String, amount: Long, replyTo: ActorRef[String]) extends Command
  final case class ConfirmSettled(txId: String) extends Command
  final case class Cancel(reason: String, replyTo: ActorRef[String]) extends Command

  // 态 1：待支付（根本不存在 txId 字段，编译期杜绝未支付就结算的脏数据）
  def awaitingPayment(orderId: String, expectedAmount: Long): Behavior[Command] =
    Behaviors.receiveMessage {
      case SubmitPayment(txId, amt, replyTo) if amt == expectedAmount =>
        replyTo ! s"ACCEPTED:$txId"
        // 状态跃迁：直接返回携带 txId 的新 Behavior 闭包！
        paying(orderId, txId, expectedAmount)
      case SubmitPayment(_, amt, replyTo) =>
        replyTo ! s"REJECTED:expected=$expectedAmount,actual=$amt"
        Behaviors.same
      case Cancel(reason, replyTo) =>
        replyTo ! s"CANCELLED:$reason"
        Behaviors.stopped // 终态直接释放内存！
      case _: ConfirmSettled =>
        Behaviors.unhandled // 待支付态收到结算确认 -> 记录 UnhandledMessage 告警
    }

  // 态 2：支付中（必须持有非空 txId，拒绝重复支付）
  private def paying(orderId: String, txId: String, amount: Long): Behavior[Command] =
    Behaviors.receiveMessage {
      case ConfirmSettled(confirmedTx) if confirmedTx == txId =>
        completed(orderId, txId, amount)
      case SubmitPayment(_, _, replyTo) =>
        replyTo ! s"DUPLICATE_PAYMENT_IN_PROGRESS:$txId"
        Behaviors.same
      case Cancel(_, replyTo) =>
        replyTo ! "CANNOT_CANCEL_WHILE_PAYING"
        Behaviors.same
      case _ =>
        Behaviors.unhandled
    }

  // 态 3：已完成终态
  private def completed(orderId: String, txId: String, amount: Long): Behavior[Command] =
    Behaviors.receiveMessage {
      case Cancel(_, replyTo) =>
        replyTo ! "ORDER_ALREADY_COMPLETED"
        Behaviors.same
      case _ =>
        Behaviors.same
    }
}
```

### 2.2 函数式闭包（Functional）vs 面向对象（`AbstractBehavior`）性能对比

在超高吞吐场景（单 Actor 每秒处理 50 万+ 条高频计数器消息）中，工程团队常纠结：**每次状态变更都返回一个新的 `Behaviors.receiveMessage` 闭包对象，会不会造成严重的 GC 压力？**

我们做一次基于 JVM HotSpot 内存分配机制的客观对比：

| 对比维度 | 函数式风格 (`Behaviors.receiveMessage` 递归传参) | 面向对象风格 (继承 `AbstractBehavior[T]` + `private var`) |
| --- | --- | --- |
| **堆内存分配** | 每次状态变更需在 Eden 区 TLAB 分配 1 个小闭包对象（约 24~40 字节）；若返回 `Behaviors.same` 则 **0 分配** | 整个生命周期只分配 1 个 `AbstractBehavior` 实例，更新 `var` 字段 **0 分配** |
| **Young GC 影响** | 在现代 G1GC / ZGC 下，绝大多数短命闭包在 Young GC 瞬间回收，每秒 10 万次切换仅约 3~4 MB/s 分配率，通常可忽略；但在百万 TPS 极热点单 Actor 上可见明显分配速率 | 极低内存分配率，适合每毫秒都在疯狂修改内部 RingBuffer 或高频指标聚合的极端热点 Actor |
| **状态机表达力** | **极佳**：每个状态一个独立函数，天然杜绝非法字段访问，无共享 `var` 被异步回调误改的风险 | 较弱：多状态共存于一个类时，容易充斥 `Option[X] = None` 与 `if (state == ...)` 嵌套 |
| **并发安全** | 天然不可变，绝对安全 | 只要 `private var` 绝不泄露给外部线程（如 `Future.onComplete`），同样由 Mailbox JMM 屏障保障 100% 线程安全！ |

**工程选型建议**：**95% 的业务状态机首选函数式风格**（清晰、无隐式可变状态、易做状态转移评审）；仅在经过 JFR（Java Flight Recorder）火焰图实测确认分配率成为瓶颈的极少数超热点聚合 Actor 中，再降级使用 `AbstractBehavior` + `private var`。

---

## 3 `Mailbox` 底层队列与 JMM 内存屏障真相

这是整篇最核心的硬核章节。很多资深 Java 工程师读完“Actor 内部普通 `var` 不加 `volatile` 也线程安全”时都会满腹狐疑：**“明明这条消息在 Thread-1 上执行，下一条消息被 ForkJoinPool 调度到 Thread-2 上执行，如果变量不是 `volatile`，Thread-2 怎么保证不会从自己的 L1 Cache 里读到 Thread-1 修改前的陈旧脏值？JVM 不会指令重排吗？”**

要彻底解答这个疑问，必须把消息从发送端进入 `Mailbox` 到在 `Dispatcher` 线程中被消费的完整链路拆开来看。

### 3.1 双队列结构：`userQueue` 与高优先级 `systemQueue`

每一个 `Mailbox` 对象内部并非只有一条队列，而是严格隔离着**两条物理队列**：

```mermaid
flowchart LR
    subgraph SENDERS["多生产者并发发送 (Thread-A, B, C, Netty IO...)"]
        U_MSG["业务消息<br/>actorRef ! OrderCmd"]
        S_MSG["系统控制信号<br/>Create / Watch / Terminate / Supervise"]
    end

    subgraph MAILBOX["Mailbox (同时实现 Runnable & ForkJoinTask)"]
        SQ["systemQueue<br/>无界无锁链表 (LatestFirstSystemMessageList)<br/>【最高优先级：每次循环必先清空】"]
        UQ["userQueue (MessageQueue)<br/>可插拔业务队列 (MPSC / Bounded / Priority)"]
        STAT["status: Int (VarHandle / Unsafe CAS)<br/>状态位: Open / Scheduled / Idle / Closed / SuspendCount"]
    end

    subgraph EXEC["Dispatcher 工作线程 (ForkJoinPool / ThreadPool)"]
        RUN["Mailbox.run()<br/>1. processAllSystemMessages()<br/>2. processMailbox(left = throughput)<br/>3. setAsIdle() + 复查队列重调度"]
    end

    S_MSG -- "CAS 无锁头插" --> SQ
    U_MSG -- "enqueue()" --> UQ
    SQ --> RUN
    UQ --> RUN
    STAT <-->|"CAS 状态跃迁<br/>(Acquire / Release 屏障)"| RUN
```

**为什么要把 `systemQueue` 独立出来？**
试想一个失控的业务 Actor 邮箱里已经积压了 500 万条待处理消息，此时父监管者下达了 `Stop` 停止指令或监控的远端节点崩溃发来 `Terminated` 信号。如果系统信号和业务消息挤在同一个 FIFO 队列里，停止指令就要排在 500 万条垃圾消息后面永远无法执行！
因为 `Mailbox.run()` 在处理**每一条**业务消息前后都会优先调用 `processAllSystemMessages()` 清空 `systemQueue`，所以无论业务邮箱堵成什么样，监管控制、生命周期终结与故障上报都能做到**亚毫秒级插队响应**！

### 3.2 四种内置 `Mailbox` 底层队列源码拆解

Pekko 的 `userQueue` 通过 `MessageQueue` SPI 支持按需替换，内置四大核心实现（均位于 `org.apache.pekko.dispatch`）：

| Mailbox 类型 | 底层数据结构 | 核心特性与源码机理 | 适用场景与潜在陷阱 |
| --- | --- | --- | --- |
| **`UnboundedMailbox`** | `ConcurrentLinkedQueue`（Michael-Scott 无锁队列） | 多生产者无锁入队，多消费者安全出队；永不阻塞发送者 | 通用默认队列之一。**风险**：下游极慢且上游无限涌入时，堆内存持续增长最终触发 OOM |
| **`SingleConsumerOnlyUnboundedMailbox`** | `AbstractNodeQueue`（受 JCTools 启发的定制单向无锁链表） | **专攻 MPSC（多生产者、单消费者）**：由于同一时刻只有一个线程消费同一个 Actor 的邮箱，出队端无需重型 CAS 循环，缓存行竞争远低于 `ConcurrentLinkedQueue` | **高吞吐推荐**：百万级本地消息吞吐下延迟与 CPU 占用最优；同样无界，需在业务层结合背压协议 |
| **`BoundedMailbox`** | `LinkedBlockingQueue(capacity)` | 队列满时发送方等待 `mailbox-push-timeout-time`（默认 `10s`，生产强烈建议设 `0ms` 或极小值），超时后**丢弃消息并转投 `DeadLetters`** | 内存硬上限保护。**致命陷阱**：若 `push-timeout > 0`，发送方线程会被 `LinkedBlockingQueue.offer(msg, timeout)` **直接阻塞**，引发调用方 Dispatcher 线程饥饿雪崩！ |
| **`UnboundedPriorityMailbox`**<br/>(`BoundedPriorityMailbox`) | `PriorityBlockingQueue` + `PriorityGenerator` | 按用户自定义整型优先级（数值越小优先级越高）堆排序出队，入队/出队复杂度 $O(\log N)$ | 需要心跳/取消指令插队于普通任务之前。**陷阱**：若高优先级消息源源不断涌入，低优先级消息会被**永久饿死（Starvation）** |

> **关键认知**：千万别迷信“把所有邮箱改成 `BoundedMailbox` 就能实现背压”！`BoundedMailbox` 满后只能粗暴丢弃消息（落入死信）或阻塞上游线程，这都不是真正的背压。真正的端到端流控应当依赖 **Work-Pulling 协议**或第八篇要讲的 **Pekko Streams**。

### 3.3 硬核解剖：为什么普通非 `volatile` 字段在跨线程切换时依然 100% 线程安全？

现在我们用 **Java 内存模型（JMM / JSR-133）** 与 Pekko `Mailbox.scala` 的真实状态机转换，给出严密的数学证明。

在 `org.apache.pekko.dispatch.Mailbox` 中，核心并发控制靠一个受原子 CAS（底层 `Unsafe` / `VarHandle`）保护的整型字段 `currentStatus` 实现，其核心位掩码设计如下：
- `Open = 0`：空闲就绪，未被调度，可以被任意线程抢占调度；
- `Scheduled = 2`（第 1 位）：已被提交到线程池，正在排队或正在某条工作线程上执行；
- `Closed = 1`（第 0 位）：邮箱已关闭，拒绝继续调度；
- 高位比特（`>= 4`，步长 `suspendUnit = 4`）：记录监管暂停计数（`Suspend`），用于重启期间冻结业务消息消费。

观察一条消息从 Thread-1 执行完毕、切换到 Thread-2 执行下一条消息的完整内存同步链条：

```mermaid
sequenceDiagram
    participant T1 as Worker Thread-1 (处理消息 M1)
    participant MEM as 主存 / Mailbox.currentStatus (CAS 原子变量)
    participant Q as Mailbox.userQueue (无锁队列)
    participant T2 as Worker Thread-2 (处理消息 M2)

    Note over T1: 1. T1 持有执行权 (status = Scheduled)
    T1->>T1: 修改 Actor 内部普通字段 state = 42<br/>(无 volatile / 无 synchronized)
    Note over T1: 2. 达到 throughput 上限或队列暂时为空
    T1->>MEM: setAsIdle() -> CAS(Scheduled -> Open)<br/>【Release 内存屏障：刷新 T1 所有本地写缓冲区到主存！】

    Note over Q,MEM: 3. 此时某生产者向 Q 放入 M2，并调用 registerForExecution()
    Q-->>MEM: setAsScheduled() -> CAS(Open -> Scheduled) 成功！<br/>将 Mailbox 重新提交给 ForkJoinPool

    Note over T2: 4. ForkJoinPool 将 Mailbox 分配给 T2 执行 run()
    MEM->>T2: T2 进入 run() 前先读取/校验 status (volatile/CAS 读)<br/>【Acquire 内存屏障：作废 T2 本地失效缓存，强制从主存读取最新值！】
    T2->>Q: dequeue() 取出 M2
    T2->>T2: 读取 Actor 内部普通字段 state -> 必然精确读到 42！
```

根据 JMM 规范的 **Synchronizes-With（同步顺序）** 与 **Happens-Before 传递性定理**：

1. **线程内程序顺序（Program Order Rule）**：在 Thread-1 内，`write(state = 42)` *happens-before* `CAS(currentStatus: Scheduled -> Open)`；
2. **原子变量同步规则（Volatile/CAS Rule）**：对同一个 `currentStatus` 变量的原子释放写（Release Write），严格 *happens-before* 后续任意线程对该变量的原子获取读/CAS（Acquire Read / CAS，以及线程池 `execute()` 提交任务到 Worker 线程开始执行 `run()` 之间的内置 Happens-Before 边）；
3. **线程内程序顺序**：在 Thread-2 内，读取 `currentStatus` 并开始执行 `processMailbox()` *happens-before* `read(state)`；
4. **传递性推导结论**：
   $$\text{Thread-1 写普通字段} \xrightarrow{\text{hb}} \text{setAsIdle() CAS} \xrightarrow{\text{hb}} \text{setAsScheduled() + Pool 调度} \xrightarrow{\text{hb}} \text{Thread-2 读普通字段}$$

除此之外，生产者线程向 `userQueue` 执行 `enqueue(M2)`（无锁 `lazySet`/`compareAndSet`）与 Thread-2 执行 `dequeue()` 之间同样构成了严格的 Happens-Before 边，确保**不可变消息对象 `M2` 内部的所有字段在消费者线程中 100% 完整可见，绝不会出现半初始化对象**！

#### 唯一能击穿这道铜墙铁壁的“禁忌后门”

这套完美的内存安全保障建立在一个前提之上：**所有对 Actor 私有状态的读写，都必须发生在 `Mailbox.run()` 的同步调用栈内**。如果你在 Actor 内部干了下面这种事：

```scala
// 灾难反例：把 Actor 私有字段暴露给外部 Future 回调线程！
class BrokenActor(ctx: ActorContext[Cmd]) extends AbstractBehavior[Cmd](ctx) {
  private var balance: Long = 1000L // 本受 Mailbox 内存屏障保护

  override def onMessage(msg: Cmd): Behavior[Cmd] = msg match {
    case AsyncDebit(amount) =>
      implicit val ec = ctx.executionContext
      // 致命错误！onComplete 运行在另一条任意线程上，完全绕过了 Mailbox 串行锁与内存屏障！
      callExternalPaymentApi(amount).onComplete { _ =>
        this.balance -= amount // 并发竞态 + 缓存可见性损坏 + 账务幽灵丢失！
      }
      this
  }
}
```
这种代码会**瞬间击碎 Actor 的单线程幻觉**——正确的做法永远是通过 `context.pipeToSelf(future)` 将异步结果封送回自己的 Mailbox 串行处理（详见第三篇）。

---

## 4 `Dispatcher` 调度引擎、`throughput` 调优与阻塞隔离生命线

如果说 `Mailbox` 是仓库，`ActorCell` 是流水线车间，那么 **`Dispatcher`（调度器）** 就是给整座工厂供电的涡轮发电机。Pekko 通过 M:N 调度模型，将成千上万个实现了 `Runnable`（且在 ForkJoin 模式下直接继承 `ForkJoinTask`）的 `Mailbox` 映射到少量 OS 线程上。

### 4.1 四大底层执行器（Executor）全景对比

| 执行器类型 | HOCON 配置值 | 底层原理与适用场景 |
| --- | --- | --- |
| **`ForkJoinExecutor`** | `executor = "fork-join-executor"` | **Pekko 默认执行器**。每条工作线程拥有私有双端队列（Deque），空闲线程从其他线程队尾窃取任务（Work-Stealing），大幅降低全局队列锁争用。**专精短平快、纯非阻塞的异步 Actor 调度** |
| **`ThreadPoolExecutor`** | `executor = "thread-pool-executor"` | 经典固定大小/弹性线程池 + 共享阻塞队列。**专精阻塞 I/O（同步 JDBC、旧版阻塞 HTTP、文件大块读写）的隔离池**，防止阻塞任务破坏 ForkJoin 的任务窃取假设 |
| **`PinnedDispatcher`** | `type = PinnedDispatcher` | 为每一个绑定它的 Actor **独占分配 1 条专属 OS 线程**。仅用于极少数必须绑定 `ThreadLocal` 上下文或执行超长底层 JNI/原生阻塞轮询的特殊 Actor（严禁用于大量动态创建的实体！） |
| **`VirtualThreadExecutor`** | `executor = "virtual-thread-executor"` | **Pekko 1.1+ & JDK 21+ 新增支持**！底层使用 `Executors.newVirtualThreadPerTaskExecutor()`，非常适合挂载大量同步阻塞 I/O 任务同时极度节省内存（仍需注意旧驱动 `synchronized` pinning） |

### 4.2 定量拆解 `throughput` 与 `throughput-deadline-time`

为什么一条线程从 `Mailbox` 里取出 1 条消息处理完后，不立刻释放线程去服务下一个 Actor？翻开 Pekko 的 `reference.conf`，你会看到这两个极其关键的参数：

```hocon
pekko.actor.default-dispatcher {
  throughput = 5
  throughput-deadline-time = 0ms
}
```

当工作线程抢占到某个 Actor 的执行权后，会在单次 `Mailbox.run()` 中**连续批量处理最多 `throughput`（默认 5）条消息**，然后主动通过 `setAsIdle()` 让出线程，如果邮箱里还有剩余消息，则重新将自己放回调度队列尾部等待下一轮调度。

这是一场**吞吐量（Throughput）与公平性/尾延迟（Fairness & Tail Latency）之间的精密博弈**：

- **若设 `throughput = 1`**：每个 Actor 每次只处理 1 条消息就发生线程切换与重新入队。频繁的 `CAS(Scheduled -> Open -> Scheduled)` 竞争加上 CPU L1/L2 Cache 中该 Actor 热状态被不断冲刷，**整体吞吐可能暴跌 30%~50%**；
- **若设 `throughput = 200`**：某个持续涌入消息的“大户 Actor”会连续霸占一条核心线程长达数十毫秒，同池中另外 500 个只需要 0.1ms 处理时间的小 Actor 被迫在队列里干等，**P99/P999 尾延迟瞬间飙升**；
- **经验黄金法则**：
  - 混合业务默认池保持 **`throughput = 5`**（平衡点极佳）；
  - 纯计算密集或单条消息耗时 > 1ms 的重型任务池调低至 **`throughput = 1` 或 `2`**，并配 **`throughput-deadline-time = 10ms`**（一旦连续执行满 10ms，即便没凑够 `throughput` 条数也强制让出线程，彻底杜绝线程饿死！）；
  - 极轻量高频消息转发/计数专用池（单条耗时 < 5 微秒）可适当调高至 **`throughput = 20 ~ 50`** 榨干 CPU 缓存局部性。

### 4.3 一号生产事故复盘：在 `default-dispatcher` 里写阻塞 I/O 如何酿成集群脑裂？

在无数真实 Pekko / Akka 生产事故复盘中，排名第一的罪魁祸首几乎永远是同一件事：**开发同学在普通的 `Behaviors.receiveMessage` 里，直接调用了同步阻塞的 JDBC `PreparedStatement.executeQuery()`、同步 `OkHttp.execute()` 或 `Thread.sleep()`！**

看一场真实灾难在 8 核 Kubernetes Pod 上如何以多米诺骨牌方式在 10 秒内爆发：

```mermaid
flowchart TD
    A["业务代码在 default-dispatcher 中<br/>直接调用同步 JDBC 查询（单次慢 SQL 耗时 8 秒）"]
    B["8 核容器 default-dispatcher 默认并行度 = 8 条线程<br/>突发 8 个并发请求瞬间占满全部 8 条 OS 线程！"]
    C["同 JVM 内的 Pekko Cluster 内部 Actor<br/>（HeartbeatSender / Gossip / Phi Failure Detector）<br/>【默认也共享或受阻于核心调度资源】无法获得 CPU 时间片！"]
    D["连续超过 acceptable-heartbeat-pause (默认 3~5s)<br/>邻节点收不到本节点心跳，Phi 值突破阈值 8.0！"]
    E["整个集群将该健康 Pod 标记为 Unreachable<br/>-> Split Brain Resolver (SBR) 触发 Down & 强制自杀重启！"]
    F["流量瞬间涌向剩余存活节点 -> 剩余节点也因慢 SQL 阻塞线程<br/>-> 整座生产集群连锁雪崩（Cascading Failure）！"]

    A --> B --> C --> D --> E --> F

    style A fill:#fff3e0,stroke:#ef6c00
    style E fill:#ffebee,stroke:#c62828,stroke-width:2px
    style F fill:#ffebee,stroke:#c62828,stroke-width:2px
```

#### 铁律：物理隔离阻塞 I/O 与集群内部调度！

在任何上线生产的 Pekko 应用中，必须落实**两道绝对防线**：

**防线一：为集群内核配置独立专用调度器**（在 `application.conf` 中显式启用）：
```hocon
pekko.cluster.use-dispatcher = "pekko.cluster.internal-dispatcher"
pekko.cluster.internal-dispatcher {
  type = Dispatcher
  executor = "fork-join-executor"
  fork-join-executor {
    parallelism-min = 2
    parallelism-max = 4
  }
  throughput = 5
}
```
哪怕业务默认池被意外打满，集群心跳和 Gossip 依然拥有独立的 2~4 条 VIP 线程保命！

**防线二：为所有同步阻塞 I/O 定义独立的 `blocking-io-dispatcher` 并显式绑定**：
```hocon
my-app.blocking-io-dispatcher {
  type = Dispatcher
  executor = "thread-pool-executor"
  thread-pool-executor {
    # 关键计算公式：fixed-pool-size 绝对不要无脑设成 500！
    # 若后端连接池（如 HikariCP）最大连接数只有 32，这里设成 200 只会让 168 条线程空等连接白占栈内存。
    # 经验公式：N_io = min(连接池最大连接数, N_cpu * (1 + W / C))，通常 16 ~ 64 之间
    fixed-pool-size = 32
  }
  # 阻塞任务每次只处理 1 条就让出，最大程度保证排队公平性
  throughput = 1
}
```

在 Scala Typed 代码中有两种标准方式将阻塞操作隔离到该池中：

```scala
import org.apache.pekko.actor.typed.{Behavior, DispatcherSelector}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import scala.concurrent.{ExecutionContext, Future}

// 方式 A：整个叶节点 Worker Actor 专属运行在阻塞池上（配合 Error Kernel 极佳）
val dbWorker = context.spawn(
  behavior = JdbcQueryWorker(),
  name = "jdbc-worker-1",
  props = DispatcherSelector.fromConfig("my-app.blocking-io-dispatcher")
)

// 方式 B：主 Actor 留在 default-dispatcher，仅把单次同步 Future 丢进阻塞池执行，并用 pipeToSelf 取回结果
def queryingBehavior(): Behavior[Command] = Behaviors.setup { ctx =>
  val blockingEc: ExecutionContext =
    ctx.system.dispatchers.lookup(DispatcherSelector.fromConfig("my-app.blocking-io-dispatcher"))

  Behaviors.receiveMessage {
    case LoadUser(userId, replyTo) =>
      val fut: Future[UserRow] = Future {
        // 真正阻塞的 JDBC 调用安全运行在 blocking-io-dispatcher 上！
        legacyJdbcRepo.findByIdBlocking(userId)
      }(blockingEc)
      ctx.pipeToSelf(fut)(res => UserLoaded(res, replyTo))
      Behaviors.same
  }
}
```

---

## 5 监管策略（`Behaviors.supervise`）、生命周期信号与 `DeathWatch`

在第一篇我们确立了“Let It Crash”的顶层哲学，现在我们来看 Pekko Typed 在运行时究竟是如何执行异常捕获、重启自愈与跨节点死亡监听的。

### 5.1 必须牢记的默认行为反转：Classic 默认 Restart vs Typed 默认 Stop

这是从 Classic Akka 迁移到 Pekko Typed 时最容易踩中的大坑：
- 在 **Classic Akka** 中，当子 Actor 抛出普通 `Exception` 时，默认监管策略是 **`Restart`（自动重启）**；
- 在 **Pekko Typed** 中，官方彻底反转了这一默认行为——**如果没有显式包裹 `Behaviors.supervise`，子 Actor 抛出任何未捕获异常时，默认策略直接是 `Stop`（立即停止）**，同时向父 Actor 发送一条 `ChildFailed(childRef, cause)` 信号！如果父 Actor 没有在 `receiveSignal` 中显式处理 `ChildFailed`（或 `Terminated`），父 Actor 会抛出 `DeathPactException` 跟着一起崩溃，故障一路向上冒泡直至整棵子树停止！

**为什么 Pekko Typed 要改成默认 `Stop`？**
因为盲目的自动重启极易掩盖致命 Bug（比如空指针或非法配置导致每毫秒崩溃重启一次，瞬间把 CPU 打满、日志塞爆磁盘）。Typed 强制要求开发者**显式声明哪些特定异常类型具备自愈语义，以及应该以何种节奏退避重启**。

### 5.2 四大监管策略与 `restartWithBackoff` 抖动数学公式

```scala
import org.apache.pekko.actor.typed.{Behavior, PostStop, PreRestart, SupervisorStrategy}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import java.io.IOException
import java.sql.SQLTransientException
import scala.concurrent.duration._

object ResilientWorker {
  sealed trait Command
  final case class SyncBatch(batchId: Long) extends Command

  def apply(workerId: String): Behavior[Command] = {
    // 位置 1：放在 supervise 外部的 setup —— 重启时【不会】重新执行，只读配置/不可变依赖得以复用
    Behaviors.setup { outerCtx =>
      val metricsTag = s"worker-$workerId"

      // 内层按异常类型精准分流监管策略（最具体的异常放内层或优先匹配）
      val supervised =
        Behaviors
          .supervise(
            Behaviors
              .supervise(
                // 位置 2：放在 supervise 内部的 setup —— 每次重启都会【彻底重新执行】，丢弃旧连接/脏缓存！
                innerWorker(metricsTag)
              )
              .onFailure[IllegalArgumentException](SupervisorStrategy.resume) // 仅跳过单条非法数据（慎用！）
          )
          .onFailure[SQLTransientException](
            SupervisorStrategy
              .restartWithBackoff(
                minBackoff = 1.second,
                maxBackoff = 30.seconds,
                randomFactor = 0.2 // ±20% 随机抖动，打散集群内数百个实体同时重连数据库的惊群风暴！
              )
              .withMaxRestarts(15)            // 窗口内最多重启 15 次，超过则彻底 Stop 上报父级熔断
              .withResetBackoffAfter(2.minutes) // 连续稳定运行 2 分钟后，退避计数归零
              .withStopChildren(true)          // 重启时是否同时停止其名下所有子 Actor（默认 true）
          )
          .onFailure[IOException](SupervisorStrategy.restart.withLimit(maxNrOfRetries = 5, withinTimeRange = 1.minute))

      supervised
    }
  }

  private def innerWorker(metricsTag: String): Behavior[Command] =
    Behaviors.setup { ctx =>
      val conn = openFreshConnection() // 重启时会重新打开全新健康连接
      Behaviors
        .receiveMessage[Command] { case SyncBatch(id) =>
          conn.execute(id)
          Behaviors.same
        }
        .receiveSignal {
          case (_, PreRestart) =>
            // 在即将重启、销毁当前实例前触发：必须安全关闭旧句柄防止泄漏！
            ctx.log.warn("[{}] PreRestart triggered, closing stale connection", metricsTag)
            conn.closeQuietly()
            Behaviors.same
          case (_, PostStop) =>
            // 仅在 Actor 彻底停止（含 Stop 策略或父级关闭）时触发，普通 Restart 不触发 PostStop！
            ctx.log.info("[{}] PostStop triggered, releasing resources", metricsTag)
            conn.closeQuietly()
            Behaviors.same
        }
    }

  private def openFreshConnection(): DummyConn = new DummyConn
  private final class DummyConn {
    def execute(id: Long): Unit = ()
    def closeQuietly(): Unit = ()
  }
}
```

#### 关键工程细节拆解

1. **指数退避与随机抖动（Jitter）的必要性**：
   当下游数据库发生 10 秒闪断，集群中 5,000 个表采集 Actor 同时抛出 `SQLTransientException`。如果用固定 `restart` 或固定 3 秒间隔重试，5,000 个 Actor 会在同一毫秒齐刷刷向刚恢复的数据库发起连接冲击（**Thundering Herd 惊群效应**），瞬间把数据库再次打挂。`restartWithBackoff` 第 $k$ 次重启的延迟遵循：
   $$d_k = \min\big(d_{\max},\; d_{\min} \cdot 2^k\big) \times \big(1 + U(-r, +r)\big)$$
   其中 $r = \text{randomFactor}$（通常取 `0.2`），自动把重试流量平滑摊开到整个时间窗口，同时在退避等待期间，发往该 Actor 的消息会被自动丢弃到 `DeadLetters` 或暂存（可通过 `withStashCapacity` 控制，或由上游重试机制处理）。
2. **`SupervisorStrategy.resume` 为何必须极度慎用？**：
   `resume` 不会触发 `PreRestart`，也不会重建 Actor 内存状态，仅仅吞掉导致崩溃的那一条消息后继续跑。如果抛异常前已经修改了一半的内部集合或外部连接处于半闭合状态，用 `resume` 等于亲手违背“Let It Crash”原则，保留了污染状态！它**只适用于确定无副作用的纯参数校验异常**。
3. **`Behaviors.setup` 放在 `supervise` 外部 vs 内部**：
   这是 Typed 架构中最优雅也最容易写反的开关——需要**跨重启存活的只读元数据或昂贵共享池引用**放外层；需要**随重启彻底清空重建的易腐状态/连接/Timer**必须放内层！
4. **注意 `PreRestart` 与 `PostStop` 互斥边界**：
   在 Pekko Typed 中，触发 `Restart` 时会发出 `PreRestart` 信号（**不会**发 `PostStop`）；触发彻底终止时发出 `PostStop` 信号（不会发 `PreRestart`）。因此任何需要防泄漏的资源句柄（Socket、JDBC 连接、文件锁），**必须在两个信号分支里都做好幂等关闭**！

### 5.3 `DeathWatch`（`watch` / `watchWith`）的本地与跨节点底层原理

监管（Supervision）严格受限于父子血缘关系——只有父 Actor 能决定子 Actor 的重启策略。但在实际系统中，Actor A 往往需要感知**任意一个非血缘 Actor B（甚至远在另一台 Kubernetes Pod 上的远程 Actor）**何时彻底死亡，以便清理本地路由表、释放分布式锁或切换备用节点。这就是 **`DeathWatch`** 的职责。

```scala
// 推荐在 Typed 中优先使用 watchWith：把冰冷的 Terminated 信号直接映射为强类型领域消息！
sealed trait RouterCommand
final case class WorkerDown(workerId: String) extends RouterCommand

context.watchWith(targetWorkerRef, WorkerDown(workerId))
```

**为什么 `watchWith` 比裸 `watch` 更优雅？**
使用裸 `context.watch(ref)` 时，目标死亡会送来一条底层信号 `Terminated(ref)`（若是子 Actor 异常死亡则送来子类 `ChildFailed(ref, cause)`），如果你忘了在 `.receiveSignal` 中匹配该信号，观察者自身会立刻抛出 `DeathPactException` 殉葬！而 `watchWith(ref, customMsg)` 直接把死亡事件转换成了强类型自定义业务消息送入正常 `receiveMessage` 流程，并天然携带业务上下文（如 `workerId`），无需额外维护 `Map[ActorRef, String]` 反查表！

**底层双轨机制**：
- **本地 Watch**：调用 `context.watch(B)` 时，底层向 B 的 `systemQueue` 投递一条 `Watch(watchee = B, watcher = A)` 系统消息，B 将 A 登记进自身 `ActorCell.watchedBy` 集合。当 B 停止（或发 `Watch` 时 B 已经死了），B 的终止清理逻辑遍历 `watchedBy`，向每个观察者投递 `DeathWatchNotification`，最终触发 A 的 `Terminated` / 自定义消息；
- **跨节点远程 Watch**：当 A 在节点 1 上监控位于节点 2 的 B 时，除了向节点 2 登记 `Watch` 外，本地的 `ClusterRemoteWatcher` 还会同步订阅 **Pekko Cluster 成员状态事件**。即使节点 2 突然拔网线断电、根本来不及发出任何死亡报文，只要集群通过 Phi Accrual 故障检测与 SBR 将节点 2 裁决为 `Down` 并移除，节点 1 的 `ClusterRemoteWatcher` 就会在本地**自动合成 `Terminated`（`AddressTerminated`）通知 A**！

这就让开发者用完全同一套 `context.watchWith` 代码，既处理了单机 Actor 优雅退出，又透明接管了分布式集群的宕机容灾。

---

## 小结

这一篇我们把 Apache Pekko Typed 单机运行时的引擎盖彻底掀开，锁定了五个最关键的底层真相：

1. **`ActorRef = ActorPath + UID` 与 `RepointableActorRef`**：`UID` 从物理层面杜绝“同名重生实例误收前世幽灵消息”；`RepointableActorRef` 通过 `UnstartedCell` 暂存与原子切换，让并发创建期间的消息零丢失；
2. **不可变 `Behavior[T]` 解释器**：`DeferredBehavior` 确保初始化发生在子 Actor 自己的线程与监管保护伞内；函数式状态跃迁在编译期消灭非法状态，配合 `Behaviors.same` 零分配；
3. **`Mailbox` 双队列与 JMM Happens-Before 屏障**：`systemQueue` 保障控制信号永远优先插队；`currentStatus` 的 CAS Release/Acquire 屏障构成了跨线程严格 Happens-Before 链，这正是 Actor 内部非 `volatile` 字段依然 100% 线程安全的底层根源；
4. **`Dispatcher` 与阻塞隔离生命线**：`throughput = 5` 平衡吞吐与尾延迟；永远为集群内核开启独立 `use-dispatcher`，并将一切同步阻塞 JDBC/HTTP 隔离进独立的 `blocking-io-dispatcher`；
5. **显式监管与 `DeathWatch`**：牢记 Pekko Typed 默认策略是 `Stop` 而非 `Restart`；善用 `restartWithBackoff` 抖动防惊群，区分 `setup` 在 `supervise` 内外层的语义差异，用 `watchWith` 优雅接管本地与跨节点死亡清理。

彻底吃透单个 Actor 在 JVM 中如何呼吸与调度之后，下一篇我们聚焦**多个 Actor 之间如何安全、优雅地协同作战**——系统解剖 Pekko Typed 官方提炼的 **7 大标准异步交互模式**，以及工业级并发三件套：**`HashedWheelTimer` 定时器、有界 `StashBuffer` 状态机与 `Receptionist` / `Routers` 动态路由**——见[第三篇：Pekko Typed 交互模式与并发原语](03-interaction-patterns-timers-stash-router.md)。
