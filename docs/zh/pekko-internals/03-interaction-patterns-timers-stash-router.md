# Apache Pekko 原理与架构精讲（三）：Pekko Typed 交互模式与并发原语——Tell、Ask、PipeToSelf、Timer、Stash 与 Router

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

从 Classic Akka（或传统多线程框架）转向 **Pekko Actor Typed** 时，工程师遇到的第一个冲击往往不是语法，而是 **`sender()` 消失了！**

在 Classic 世界里，任何 Actor 收到一条消息后都可以直接调用 `sender() ! result` 回包——看似省事，实则埋下了无数线上隐患：接收方不知道调用方期待什么类型、编译器无法校验回包协议、跨中间代理转发时一旦误用 `!` 而非 `forward` 就会把回复发给错误的人。

Pekko Typed 彻底砍掉了隐式 `sender()`，强制要求所有需要回复的协议**在消息定义中显式携带强类型回邮地址 `replyTo: ActorRef[Response]`**。这一改动把原本只能在凌晨三点线上告警里暴露的协议错配，全部提前到了编译期。

本篇系统解剖 Pekko Typed 官方提炼的 **7 大标准异步交互模式**（含底层原理、完整 Scala 代码与真实内存泄漏反例），并深入生产中最高频使用的三大并发原语——**`HashedWheelTimer` 定时器、有界 `StashBuffer` 状态机，以及 `Receptionist` 与 `Routers` 动态路由**。

---

## 1 系统解剖 Pekko Typed 官方七大异步交互模式

在真实分布式系统中，Actor 之间的协作远不止“发一条消息完事”那么简单：有单向通知、有带超时的跨实体查询、有与外部异步 `Future`（数据库/HTTP）的桥接、也有一发多收的并行聚合。下面这张全景图归纳了 7 种标准模式各自的位置：

```mermaid
flowchart LR
    subgraph P["Pekko Typed 七大官方异步交互模式全景"]
        direction TB
        M1["1. Fire-and-Forget (!)<br/>单向零开销通知（默认首选）"]
        M2["2. Request-Response<br/>显式携带 replyTo: ActorRef[Res]"]
        M3["3. Adapted Response<br/>ctx.messageAdapter 解耦跨领域协议"]
        M4["4. Actor-to-Actor Ask & Outside Ask<br/>ctx.ask 内部安全超时 / AskPattern 外部桥接"]
        M5["5. PipeToSelf<br/>ctx.pipeToSelf 安全封送外部 Future 回调"]
        M6["6. Per-Session Child Actor<br/>短命子 Actor 隔离多下游并发会话状态"]
        M7["7. General Purpose Aggregator<br/>泛化可复用的 Scatter-Gather 聚合器"]
    end
```

### 模式 1：Fire-and-Forget（`tell` / `!`）与协议封装原则

`!`（`tell`）是 Actor 模型最基本、性能最高、耦合度最低的通信原语——发送方把不可变消息压入目标 `Mailbox` 后立刻返回，**不创建临时 Promise、不挂超时定时器、不等待响应**。

**生产级协议封装两条铁律**：
1. 所有公开协议消息必须封闭在伴生对象的 `sealed trait Command` 层级中，让编译器开启穷尽匹配检查（Exhaustiveness Check）；
2. 所有消息字段必须是**深度不可变对象**（`val` + Scala 不可变集合 `Vector` / `Map` / `ByteString`），绝不允许在消息中夹带 `java.util.ArrayList`、可变 `Array[Byte]` 或数据库连接！

```scala
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors

object AuditLogger {
  // 封闭协议：外部只允许发送 AuditEvent，无法注入非法类型
  sealed trait Command
  final case class RecordAction(actorId: String, action: String, epochMillis: Long) extends Command

  def apply(): Behavior[Command] = Behaviors.receive { (ctx, msg) =>
    msg match {
      case RecordAction(actorId, action, ts) =>
        ctx.log.info("[AUDIT] actor={} action={} ts={}", actorId, action, ts)
        Behaviors.same
    }
  }
}

// 调用方：极简、零额外堆分配
// auditRef ! AuditLogger.RecordAction("order-9527", "PAID", System.currentTimeMillis())
```

---

### 模式 2：Request-Response（显式 `replyTo`）与“协议污染”陷阱

当调用方需要明确回执时，在请求消息中显式声明 `replyTo: ActorRef[Response]`：

```scala
object InventoryActor {
  sealed trait Command
  final case class ReserveStock(sku: String, qty: Int, replyTo: ActorRef[ReserveResult]) extends Command

  sealed trait ReserveResult
  final case class Reserved(sku: String, remaining: Int) extends ReserveResult
  final case class InsufficientStock(sku: String, available: Int) extends ReserveResult

  def apply(stock: Map[String, Int]): Behavior[Command] = Behaviors.receiveMessage {
    case ReserveStock(sku, qty, replyTo) =>
      val current = stock.getOrElse(sku, 0)
      if (current >= qty) {
        replyTo ! Reserved(sku, current - qty)
        apply(stock.updated(sku, current - qty))
      } else {
        replyTo ! InsufficientStock(sku, current)
        Behaviors.same
      }
  }
}
```

> **常见架构反例：严禁为了省事让 `OrderActor.Command` 直接继承 `InventoryActor.ReserveResult`！**
> 许多初学者为了能直接写 `inventoryRef ! ReserveStock(sku, 1, replyTo = ctx.self)`，被迫让订单 Actor 的协议去 `extends` 库存、支付、风控五个下游的返回 trait。这会导致严重的**协议污染（Protocol Pollution）**：订单 Actor 的公开 API 被迫对外暴露了底层所有依赖服务的内部响应类型，模块边界彻底崩坏。正确解耦方式就是紧接着要讲的 **模式 3：Adapted Response**！

---

### 模式 3：Adapted Response（`context.messageAdapter`）与内存泄漏警示

为了在不污染自身公开协议的前提下接收外部服务的回复，`ActorContext` 提供了 `messageAdapter[U](f: U => T): ActorRef[U]`。它在底层创建一个轻量的适配器引用（`MessageAdapterRef`）——当下游把 `InventoryActor.ReserveResult` 发给这个 adapter 引用时，框架会在宿主 Actor 自己的线程里调用映射函数 `f`，把结果包装成宿主私有的内部消息（`private final case class WrappedReserveResult(...) extends Command`）再进入宿主 `receiveMessage` 流程！

```scala
object OrderProcessor {
  sealed trait Command
  final case class CreateOrder(orderId: String, sku: String, qty: Int) extends Command
  // 私有内部包装消息：外部调用方完全看不见 InventoryActor 的协议细节！
  private final case class WrappedStockResult(res: InventoryActor.ReserveResult) extends Command

  def apply(inventory: ActorRef[InventoryActor.Command]): Behavior[Command] =
    Behaviors.setup { ctx =>
      // 正确姿势：在 Behaviors.setup 阶段只创建 1 次并永久复用！
      val stockAdapter: ActorRef[InventoryActor.ReserveResult] =
        ctx.messageAdapter(res => WrappedStockResult(res))

      Behaviors.receiveMessage {
        case CreateOrder(orderId, sku, qty) =>
          inventory ! InventoryActor.ReserveStock(sku, qty, replyTo = stockAdapter)
          Behaviors.same
        case WrappedStockResult(InventoryActor.Reserved(sku, left)) =>
          ctx.log.info("Stock reserved for sku={}, remaining={}", sku, left)
          Behaviors.same
        case WrappedStockResult(InventoryActor.InsufficientStock(sku, avail)) =>
          ctx.log.warn("Insufficient stock for sku={}, avail={}", sku, avail)
          Behaviors.same
      }
    }
}
```

#### 高频生产事故警示：`messageAdapter` 内存泄漏！

**绝对禁止在 `Behaviors.receiveMessage` 每次处理消息时动态调用 `ctx.messageAdapter`！**

```scala
// 灾难反例：每来一条订单就注册一个全新的 messageAdapter -> 100% 导致内存泄漏 OOM！
Behaviors.receiveMessage {
  case CreateOrder(orderId, sku, qty) =>
    // 致命错！每次调用都会往 ActorCell 内部的 messageAdapters 列表中追加一条新记录且永不清理，
    // 直到整个 OrderProcessor Actor 停止！每秒 1,000 单，几小时内直接撑爆老年代触发 OOM！
    val leakedAdapter = ctx.messageAdapter[InventoryActor.ReserveResult](res => OrderStockResult(orderId, res))
    inventory ! InventoryActor.ReserveStock(sku, qty, leakedAdapter)
    Behaviors.same
}
```
为什么有人会犯这个错？因为他们想在 adapter 的闭包里顺便捕获当前请求的 `orderId`！**如果你需要把每个请求的上下文（如 `orderId`）与下游响应关联，且需要超时保护，千万别滥用 `messageAdapter`——请直接用下面的模式 4（`context.ask`）或模式 6（Per-Session Child）！**

---

### 模式 4：Actor-to-Actor `context.ask` vs 外部 `AskPattern.ask`

在实际业务中，请求下游时几乎总是同时需要**关联请求上下文**与**超时兜底**。Pekko Typed 将 `ask` 严格拆分为面向两个不同世界的独立 API：

#### 4.1 Actor 内部互调：`context.ask`（零线程竞态）

在 Actor A 内部向 Actor B 发起带超时的请求时，**永远使用 `ctx.ask`**，而绝不要在 Actor 内部用 `AskPattern.ask` 返回 `Future` 再自己 `.onComplete`！

```scala
import scala.util.{Failure, Success}
import scala.concurrent.duration._

object BillingActor {
  sealed trait Command
  final case class ChargeOrder(orderId: String, sku: String, qty: Int, replyTo: ActorRef[String]) extends Command
  private final case class StockCheckDone(
      orderId: String,
      replyTo: ActorRef[String],
      result: Either[String, InventoryActor.ReserveResult]
  ) extends Command

  def apply(inventory: ActorRef[InventoryActor.Command]): Behavior[Command] =
    Behaviors.receive { (ctx, msg) =>
      implicit val timeout: org.apache.pekko.util.Timeout = 3.seconds

      msg match {
        case ChargeOrder(orderId, sku, qty, replyTo) =>
          // 底层机制：
          // 1. 创建一个轻量临时一次性 PromiseActorRef 传入 replyTo；
          // 2. 挂一个 3 秒定时轮超时任务；
          // 3. 无论收到回包还是触发超时，映射函数都把 Try[Res] 转成自身 Command 塞回自己的 Mailbox！
          // 注意：映射函数本身在外部回调线程执行，因此里面【只允许】做纯数据转换，绝不能读写 Actor 状态！
          ctx.ask(inventory, (ref: ActorRef[InventoryActor.ReserveResult]) => InventoryActor.ReserveStock(sku, qty, ref)) {
            case Success(res) => StockCheckDone(orderId, replyTo, Right(res))
            case Failure(ex)  => StockCheckDone(orderId, replyTo, Left(s"inventory-timeout-or-error:${ex.getMessage}"))
          }
          Behaviors.same

        case StockCheckDone(orderId, replyTo, Right(InventoryActor.Reserved(_, left))) =>
          // 回到自身 Mailbox 串行线程：安全读写内部状态！
          replyTo ! s"OK:$orderId:remaining=$left"
          Behaviors.same

        case StockCheckDone(orderId, replyTo, Right(InventoryActor.InsufficientStock(_, avail))) =>
          replyTo ! s"OUT_OF_STOCK:$orderId:avail=$avail"
          Behaviors.same

        case StockCheckDone(orderId, replyTo, Left(err)) =>
          replyTo ! s"FAILED:$orderId:$err"
          Behaviors.same
      }
    }
}
```

#### 4.2 外部世界桥接：`AskPattern.ask` 与 `PromiseActorRef` 底层机理

当入口层是 **Pekko HTTP 路由、gRPC 服务端或 JUnit 测试代码**（本身不在 Actor 内部）时，需要拿到一个标准的 Scala `Future[Response]`（Java `CompletionStage[Response]`），此时使用 `AskPattern`：

```scala
import org.apache.pekko.actor.typed.scaladsl.AskPattern._
import org.apache.pekko.util.Timeout
import scala.concurrent.Future
import scala.concurrent.duration._

// 外部 HTTP Controller 调用 Actor
implicit val timeout: Timeout = 5.seconds
implicit val scheduler: org.apache.pekko.actor.typed.Scheduler = system.scheduler

val resultFuture: Future[InventoryActor.ReserveResult] =
  inventoryRef.ask(replyTo => InventoryActor.ReserveStock("SKU-01", 2, replyTo))
```

**底层发生了什么？**
每次调用 `AskPattern.ask`（以及 `ctx.ask`）时，Pekko 都会在 `/temp` 路径下创建一个极轻量的临时对象 **`PromiseActorRef`**（路径类似 `/temp/$a`，它没有真正的 `Mailbox` 和 `ActorCell`，仅持有一个 Scala `Promise` 和一个定时取消句柄）：
- 目标 Actor 执行 `replyTo ! Reserved(...)` 时，`PromiseActorRef` 直接调用 `promise.trySuccess(msg)`，立即注销自身路径并取消超时定时器；
- 若达到 `Timeout` 仍未回包，定时器触发 `promise.tryFailure(new AskTimeoutException(...))` 并清理 `/temp` 注册表，**确保零内存泄漏**。
- *性能提示*：相比纯 `Tell`（`!`），`ask` 每次调用都需要分配临时 `PromiseActorRef`、注册/移除 `/temp` 并发哈希表并挂载/取消一个定时轮节点。因此在**热路径高吞吐内部流水线**上优先用纯 `Tell` + `replyTo`，只在跨边界入口或强需单点超时语义时才用 `ask`。

---

### 模式 5：`context.pipeToSelf(future)` —— 桥接外部异步 I/O 的唯一安全之门

现代 JVM 应用中，Actor 不可避免地要调用返回 `Future[T]` 的外部异步客户端（例如 R2DBC 异步数据库驱动、Pekko HTTP Client、Kafka Producer，或者丢进第二篇 `blocking-io-dispatcher` 的阻塞 JDBC 包装任务）。

在第二篇我们已经用 JMM 证明了：**任何在 `Future.onComplete` 中直接修改 Actor 私有变量或调用 `ctx.spawn` / `ctx.log` 的行为，都会瞬间击穿单线程隔离屏障**——因为 `onComplete` 回调运行在任意外部线程池上，与 Actor 自身的 `Mailbox.run()` 并发撕咬同一块内存！

**`context.pipeToSelf` 是唯一被官方认可的正确桥接模式**：它注册一个极简回调，等外部 `Future` 完成（成功或失败）后，把 `Try[T]` 包装成该 Actor 自身的私有 `Command` 投递回自己的 `Mailbox` 排队串行消化：

```scala
import scala.concurrent.Future
import scala.util.{Failure, Success}

object UserProfileActor {
  sealed trait Command
  final case class RefreshProfile(userId: String, replyTo: ActorRef[String]) extends Command
  private final case class ProfileLoaded(userId: String, replyTo: ActorRef[String], result: Either[Throwable, String])
      extends Command

  def apply(asyncRepo: String => Future[String]): Behavior[Command] =
    active(asyncRepo, cache = Map.empty)

  private def active(asyncRepo: String => Future[String], cache: Map[String, String]): Behavior[Command] =
    Behaviors.receive { (ctx, msg) =>
      msg match {
        case RefreshProfile(userId, replyTo) =>
          val futureResult: Future[String] = asyncRepo(userId)
          // 安全封送：绝不在 Future 回调里碰 cache 或 ctx，只做纯函数映射并自动 tell 给自己！
          ctx.pipeToSelf(futureResult) {
            case Success(profile) => ProfileLoaded(userId, replyTo, Right(profile))
            case Failure(ex)      => ProfileLoaded(userId, replyTo, Left(ex))
          }
          Behaviors.same

        case ProfileLoaded(userId, replyTo, Right(profile)) =>
          // 此时 100% 运行在 Actor 自身 Mailbox 线程内：安全更新不可变状态并回复！
          replyTo ! profile
          active(asyncRepo, cache.updated(userId, profile))

        case ProfileLoaded(userId, replyTo, Left(ex)) =>
          ctx.log.error("Failed to load profile for user={}", userId, ex)
          replyTo ! s"ERROR:${ex.getMessage}"
          Behaviors.same
      }
    }
}
```

---

### 模式 6：Per-Session Child Actor（短命会话子 Actor）

设想一个高频微服务聚合场景：网关收到一笔“下单预检”请求，需要**同时并行查询三个异构下游**——① 风控评分服务（`RiskActor`）、② 账户余额服务（`WalletActor`）、③ 库存服务（`InventoryActor`），要求总超时 **500ms**，三路全部返回后合并结果回复给网关，任意一路失败或超时立刻返回降级/错误。

如果你把这三路状态全部塞进主 `CheckoutGatewayActor` 里维护：
- 你必须维护 `Map[SessionId, PartialResult(risk: Option[...], wallet: Option[...], stock: Option[...])]`；
- 你要为每个 `SessionId` 单独维护取消定时器、防止超时后迟到的回包污染已清理的 Map；
- 随着下游从 3 个增加到 6 个，主 Actor 的代码迅速腐化成一团难以阅读的意大利面条。

**Pekko 的大师级解法是 Per-Session Child Actor**：既然一个 Actor 的堆内存开销只有约 **300~400 字节**，那就**为每一笔并发聚合会话 `ctx.spawnAnonymous` 一个短命的专属子 Actor**！

```mermaid
sequenceDiagram
    participant GW as CheckoutGateway (主入口 Actor)
    participant SESS as PreCheckSession (短命会话子 Actor)
    participant RISK as RiskActor
    participant WALLET as WalletActor
    participant STOCK as InventoryActor

    GW->>SESS: spawnAnonymous(PreCheckSession(orderId, replyTo))
    Note over SESS: 启动后立刻并行发出三路请求 + 挂载 500ms 内部单次超时 Timer
    par 并行分散 (Scatter)
        SESS->>RISK: CheckRisk(userId, replyTo = riskAdapter)
        SESS->>WALLET: GetBalance(userId, replyTo = walletAdapter)
        SESS->>STOCK: ReserveStock(sku, qty, replyTo = stockAdapter)
    end
    STOCK-->>SESS: Reserved(sku, 98)
    WALLET-->>SESS: Balance(50000)
    RISK-->>SESS: RiskPassed(score = 92)
    Note over SESS: 三路齐备 -> 聚合结果回复原调用方 -> 返回 Behaviors.stopped 自我销毁！
    SESS->>GW: (直接回原 replyTo) PreCheckApproved(...)
```

看这段清爽到令人愉悦的工业级 Scala 实现：

```scala
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import scala.concurrent.duration._

object PreCheckSession {
  // 最终对外聚合响应
  sealed trait PreCheckOutcome
  final case class Approved(orderId: String, riskScore: Int, balance: Long, stockLeft: Int) extends PreCheckOutcome
  final case class Rejected(orderId: String, reason: String) extends PreCheckOutcome

  // 会话子 Actor 内部私有协议
  sealed trait SessionEvent
  private final case class RiskArrived(score: Int) extends SessionEvent
  private final case class BalanceArrived(cents: Long) extends SessionEvent
  private final case class StockArrived(res: InventoryActor.ReserveResult) extends SessionEvent
  private case object SessionTimeout extends SessionEvent

  def apply(
      orderId: String,
      userId: String,
      sku: String,
      qty: Int,
      riskRef: ActorRef[(String, ActorRef[Int])],
      walletRef: ActorRef[(String, ActorRef[Long])],
      inventoryRef: ActorRef[InventoryActor.Command],
      replyTo: ActorRef[PreCheckOutcome]
  ): Behavior[SessionEvent] =
    Behaviors.withTimers { timers =>
      Behaviors.setup { ctx =>
        // 1. 挂载单次 500ms 总超时；一旦此子 Actor 提前 stopped，Timer 自动销毁零残留！
        timers.startSingleTimer("session-timeout", SessionTimeout, 500.millis)

        // 2. 在 setup 中一次性创建轻量 adapter 并并行触发三路下游
        val riskAdapter   = ctx.messageAdapter[Int](RiskArrived.apply)
        val walletAdapter = ctx.messageAdapter[Long](BalanceArrived.apply)
        val stockAdapter  = ctx.messageAdapter[InventoryActor.ReserveResult](StockArrived.apply)

        riskRef ! (userId, riskAdapter)
        walletRef ! (userId, walletAdapter)
        inventoryRef ! InventoryActor.ReserveStock(sku, qty, stockAdapter)

        waiting(orderId, replyTo, risk = None, balance = None, stockLeft = None)
      }
    }

  private def waiting(
      orderId: String,
      replyTo: ActorRef[PreCheckOutcome],
      risk: Option[Int],
      balance: Option[Long],
      stockLeft: Option[Int]
  ): Behavior[SessionEvent] =
    Behaviors.receiveMessage {
      case RiskArrived(score) if score < 60 =>
        replyTo ! Rejected(orderId, s"risk-score-too-low:$score")
        Behaviors.stopped // 快速失败，立刻释放内存与定时器！
      case RiskArrived(score) =>
        tryComplete(orderId, replyTo, Some(score), balance, stockLeft)

      case BalanceArrived(cents) =>
        tryComplete(orderId, replyTo, risk, Some(cents), stockLeft)

      case StockArrived(InventoryActor.Reserved(_, left)) =>
        tryComplete(orderId, replyTo, risk, balance, Some(left))
      case StockArrived(InventoryActor.InsufficientStock(sku, avail)) =>
        replyTo ! Rejected(orderId, s"insufficient-stock:$sku:$avail")
        Behaviors.stopped

      case SessionTimeout =>
        replyTo ! Rejected(orderId, s"precheck-timeout(risk=${risk.isDefined},bal=${balance.isDefined},stock=${stockLeft.isDefined})")
        Behaviors.stopped
    }

  private def tryComplete(
      orderId: String,
      replyTo: ActorRef[PreCheckOutcome],
      risk: Option[Int],
      balance: Option[Long],
      stockLeft: Option[Int]
  ): Behavior[SessionEvent] =
    (risk, balance, stockLeft) match {
      case (Some(r), Some(b), Some(s)) =>
        replyTo ! Approved(orderId, r, b, s)
        Behaviors.stopped // 使命达成，干脆自毁！
      case _ =>
        waiting(orderId, replyTo, risk, balance, stockLeft)
    }
}
```

---

### 模式 7：General Purpose Response Aggregator（通用泛化聚合器）

当系统中存在大量同构的 **Scatter-Gather（分散-聚合）** 查询（例如：同时向 8 个分片节点发查表请求，收齐 8 份分片统计或超时后合并返回）时，每次都手写一个 Session Actor 显得繁琐。我们可以把模式 6 抽像成一个**50 行通用泛型 `Aggregator[Reply, Aggregate]` 组件**，在全项目任意复用：

```scala
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import scala.concurrent.duration.FiniteDuration
import scala.reflect.ClassTag

object Aggregator {
  sealed trait Command
  private case object ReceiveTimeout extends Command
  private final case class WrappedReply[R](reply: R) extends Command

  def apply[Reply: ClassTag, Aggregate](
      sendRequests: ActorRef[Reply] => Unit,
      expectedReplies: Int,
      replyTo: ActorRef[Aggregate],
      aggregateReplies: IndexedSeq[Reply] => Aggregate,
      timeout: FiniteDuration
  ): Behavior[Command] =
    Behaviors.withTimers { timers =>
      Behaviors.setup { ctx =>
        timers.startSingleTimer("agg-timeout", ReceiveTimeout, timeout)
        val replyAdapter = ctx.messageAdapter[Reply](WrappedReply.apply)
        sendRequests(replyAdapter)

        def collecting(replies: Vector[Reply]): Behavior[Command] =
          Behaviors.receiveMessage {
            case WrappedReply(r: Reply) =>
              val updated = replies :+ r
              if (updated.size == expectedReplies) {
                replyTo ! aggregateReplies(updated)
                Behaviors.stopped
              } else {
                collecting(updated)
              }
            case ReceiveTimeout =>
              // 超时后按已收集到的部分结果做降级聚合，不阻塞上游
              replyTo ! aggregateReplies(replies)
              Behaviors.stopped
          }

        if (expectedReplies <= 0) {
          replyTo ! aggregateReplies(Vector.empty)
          Behaviors.stopped
        } else {
          collecting(Vector.empty)
        }
      }
    }
}
```

### 七大交互模式快速选型矩阵

| 交互模式 | 核心 API | 是否支持超时 | 临时对象开销 | 适用场景与关键避坑 |
| --- | --- | --- | --- | --- |
| **1. Fire-and-Forget** | `ref ! cmd` | 否 | **0（最低）** | 事件上报、异步流水线推进；永远作为第一选择 |
| **2. Request-Response** | `ref ! Req(replyTo)` | 否 | 0 | 同一领域内可信 Actor 双向确认；勿把 `ctx.self` 暴露给异构域 |
| **3. Adapted Response** | `ctx.messageAdapter` | 否 | 低（固定复用） | 解耦跨领域协议；**必须在 `setup` 里一次性创建，严禁按消息创建** |
| **4. Actor-to-Actor Ask** | `ctx.ask(...)` | **是** | 中（`PromiseActorRef` + Timer） | Actor 间带超时单点 RPC；回调映射函数内**禁读写 Actor 状态** |
| **4b. Outside Ask** | `AskPattern.ask` | **是** | 中（同上） | 仅用于 HTTP/gRPC/测试等 Actor 世界外部入口 |
| **5. PipeToSelf** | `ctx.pipeToSelf(fut)` | 取决于外部 Future | 低 | 唯一安全接入外部异步 `Future`（DB/HTTP）的方式；**严禁裸 `onComplete` 改状态** |
| **6. Per-Session Child** | `ctx.spawnAnonymous` | **是（独立 Timer）** | 中（~400B 短命 Actor） | 异构多下游并行聚合、有状态多步交互会话；完成即 `Behaviors.stopped` |
| **7. General Aggregator** | 泛化 `Aggregator` | **是** | 同上 | 同构多节点/多分片 Scatter-Gather 聚合查询 |

---

## 2 `Behaviors.withTimers` 与 `HashedWheelTimer` 底层原理

定时任务（心跳检测、空闲钝化、重试退避、批处理窗口刷盘）是有状态 Actor 的家常便饭。但你**绝对不应该**在 Actor 里使用以下两种写法：
- **反例 A：`java.util.Timer` / `ScheduledExecutorService`**：脱离 Pekko 生命周期监管，Actor 重启或停止后定时线程继续疯狂回调，造成严重线程与内存泄漏；且回调线程不在 Mailbox 串行域内，直接破坏线程安全！
- **反例 B：裸调 `context.scheduleOnce(delay, ctx.self, TimeoutMsg)`**：虽然消息安全落入 Mailbox，但如果该 Actor 在定时到期前发生了 `Restart` 或逻辑状态已切换，**旧的定时任务不会自动取消**，几秒后那条“前世的超时消息”突然砸到新状态上，触发极其诡异的**幽灵超时（Phantom Timeout）**！

### 2.1 `LightArrayRevolverScheduler`：时间轮（HashedWheelTimer）的 $O(1)$ 秘密

Pekko 全局默认定时器引擎是 `org.apache.pekko.actor.LightArrayRevolverScheduler`，底层采用了经典的 **HashedWheelTimer（哈希时间轮）** 算法（借鉴自 George Varghese 的论文与 Netty 实现）：

```text
                HashedWheelTimer (默认 512 个 Bucket 槽位, tick-duration = 10ms)
                              ┌──────────┐
                        ┌────►│ Slot 0   │───► [Task A, rounds=0] ──► [Task B, rounds=3]
                        │     └──────────┘
                 ┌──────┴───┐              ┌──────────┐
                 │ Slot 511 │              │ Slot 1   │───► [Task C, rounds=0]
                 └──────┬───┘              └────┬─────┘
                        │    指针每 10ms        │
                        │    顺时针走一格       ▼
                        │        (Tick)     ┌──────────┐
                        │                   │ Slot 2   │
                        │                   └────┬─────┘
                        └───────── ... ◄─────────┘
```

- **数据结构**：底层维护一个固定长度的环形数组（`pekko.scheduler.ticks-per-wheel = 512`，2 的幂次便于位掩码取模），配合一条专属高精度后台滴答线程，每隔 `pekko.scheduler.tick-duration`（默认 `10ms`）将指针拨动一格；
- **插入与取消复杂度为 $O(1)$**：提交一个延迟 `delay` 的定时任务时，直接算出目标槽位 `slot = (currentTick + ticks) & (wheelSize - 1)` 与需要绕行的剩余圈数 `remainingRounds = ticks / wheelSize`，以无锁 CAS 挂入对应槽位链表即可！相比 JDK `ScheduledThreadPoolExecutor` 基于二叉最小堆的 $O(\log N)$ 堆调整与锁竞争，时间轮在**同时挂载数十万个连接超时/实体钝化定时器**时，CPU 与 GC 开销几乎恒定；
- **精度与适用边界**：时间轮是**近似粗粒度定时器**（默认分辨率 10ms，且若系统发生 GC 停顿会延后触发）。它天生为百万级网络超时与业务定时而生，但**绝对不能**用作微秒级高频撮合精准时钟，也绝不能在调度回调中执行阻塞耗时操作（会卡死整条滴答线程！）。

### 2.2 `TimerScheduler` 核心 API 与防幽灵超时机制

**`Behaviors.withTimers`** 是在 `LightArrayRevolverScheduler` 之上专为 Actor 打造的生命周期绑定封装：

```scala
import org.apache.pekko.actor.typed.{Behavior}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import scala.concurrent.duration._

object DeviceTwinActor {
  sealed trait Command
  final case class Telemetry(temp: Double) extends Command
  private case object IdleTimeout extends Command
  private case object PeriodicFlush extends Command

  // 定时器 Key（用于精准覆盖或取消特定任务）
  private case object IdleTimerKey
  private case object FlushTimerKey

  def apply(deviceId: String): Behavior[Command] =
    Behaviors.withTimers { timers =>
      // 1. startTimerWithFixedDelay（推荐）：上次触发并投递完成后间隔 5 秒再触发下一次，避免积压雪崩
      //    对比 startTimerAtFixedRate：严格按固定墙钟频率触发，若 Actor 偶发卡顿可能导致瞬间连发多条补账！
      timers.startTimerWithFixedDelay(FlushTimerKey, PeriodicFlush, initialDelay = 5.seconds, delay = 5.seconds)

      // 2. startSingleTimer（单调覆盖神器）：如果同一个 Key 已有旧定时任务，自动先取消旧的再挂新的！
      timers.startSingleTimer(IdleTimerKey, IdleTimeout, 30.seconds)

      active(deviceId, timers, buffer = Vector.empty)
    }

  private def active(
      deviceId: String,
      timers: org.apache.pekko.actor.typed.scaladsl.TimerScheduler[Command],
      buffer: Vector[Double]
  ): Behavior[Command] =
    Behaviors.receive { (ctx, msg) =>
      msg match {
        case Telemetry(temp) =>
          // 每次收到设备心跳遥测，用同一个 IdleTimerKey 自动重置 30 秒空闲倒计时（防抖/续租）
          timers.startSingleTimer(IdleTimerKey, IdleTimeout, 30.seconds)
          active(deviceId, timers, buffer :+ temp)

        case PeriodicFlush =>
          if (buffer.nonEmpty) {
            ctx.log.info("[{}] Flushing {} samples", deviceId, buffer.size)
          }
          active(deviceId, timers, Vector.empty)

        case IdleTimeout =>
          ctx.log.info("[{}] Idle for 30s, passivating device twin...", deviceId)
          Behaviors.stopped // 停止时 TimerScheduler 自动取消 FlushTimerKey，零泄漏！
      }
    }
}
```

**`TimerScheduler` 的两大底层保命设计**：
1. **重启自动清零（Zero Phantom Timeout）**：每当 Actor 发生 `PreRestart` 或 `PostStop`，`TimerScheduler` 拦截器会自动遍历取消该 Actor 名下所有挂起任务，并递增内部代数编号（`timerGen`）。即便有一条旧定时器消息在重启前 1 微秒已经飞进了 `Mailbox`，被 `TimerScheduler` 拦截器比对出 `gen != currentGen` 时也会被**静默丢弃**，彻底消灭“前世定时器误杀今生状态机”的疑难杂症；
2. **`startSingleTimer` 原子重置**：用固定 `key` 反复调用 `startSingleTimer` 会自动替换同 key 旧定时器并屏蔽其在途残余消息，写空闲超时检测、心跳续期与防抖（Debounce）只需一行代码。

---

## 3 有界 `Behaviors.withStash(capacity)` 状态机实战

在有状态实体的生命周期中，经常出现**“启动加载未就绪”**或**“故障重连缓冲期”**：例如一个订单或表采集 Actor 刚被激活，必须先异步从数据库加载初始元数据（耗时 20ms），但在这 20ms 窗口内，外部已经源源不断发来了业务写入指令。

既不能阻塞线程等数据库，又不能轻易丢弃业务消息——此时就要请出 **`Behaviors.withStash(capacity)`**。

### 3.1 完整生产级「初始化加载 + 有界暂存 + 保序重放」状态机

```scala
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.scaladsl.{Behaviors, StashBuffer}
import scala.concurrent.Future
import scala.util.{Failure, Success}

object ConfigAwareWorker {
  sealed trait Command
  final case class ProcessOrder(orderId: String, replyTo: ActorRef[String]) extends Command
  private final case class ConfigLoaded(cfg: String) extends Command
  private final case class ConfigLoadFailed(ex: Throwable) extends Command

  def apply(loadConfigAsync: () => Future[String]): Behavior[Command] =
    // 铁律一：永远使用明确的有界容量，绝对不要传无限大的数字！
    Behaviors.withStash(capacity = 512) { stash =>
      Behaviors.setup { ctx =>
        // 启动即异步加载配置，并通过 pipeToSelf 封送结果
        ctx.pipeToSelf(loadConfigAsync()) {
          case Success(cfg) => ConfigLoaded(cfg)
          case Failure(ex)  => ConfigLoadFailed(ex)
        }
        initializing(stash)
      }
    }

  // 阶段 1：初始化中 —— 只处理加载结果，其他业务消息有界暂存
  private def initializing(stash: StashBuffer[Command]): Behavior[Command] =
    Behaviors.receive { (ctx, msg) =>
      msg match {
        case ConfigLoaded(cfg) =>
          ctx.log.info("Config ready ({}), unstashing {} buffered commands...", cfg, stash.size)
          // 核心：先构造完全就绪的下一阶段 Behavior，再调用 unstashAll 保序插队重放！
          stash.unstashAll(running(cfg, processedCount = 0))

        case ConfigLoadFailed(ex) =>
          // 若初始化失败准备重启/停止，先明确拒绝已暂存的带 replyTo 请求，避免上游傻等超时！
          stash.foreach {
            case ProcessOrder(id, replyTo) => replyTo ! s"INIT_FAILED:$id"
            case _                         => ()
          }
          stash.clear()
          throw ex // 交给外层 Behaviors.supervise(restartWithBackoff) 退避重试

        case cmd @ ProcessOrder(id, replyTo) =>
          // 铁律二：stash 前必须先判断 isFull！否则直接抛 StashOverflowException 炸毁 Actor！
          if (stash.isFull) {
            ctx.log.warn("Stash buffer full (512), fast-rejecting order {}", id)
            replyTo ! s"BUSY_INITIALIZING:$id"
          } else {
            stash.stash(cmd)
          }
          Behaviors.same
      }
    }

  // 阶段 2：正常运行态
  private def running(cfg: String, processedCount: Long): Behavior[Command] =
    Behaviors.receiveMessage {
      case ProcessOrder(id, replyTo) =>
        replyTo ! s"PROCESSED:$id:cfg=$cfg:seq=${processedCount + 1}"
        running(cfg, processedCount + 1)
      case _ =>
        Behaviors.same
    }
}
```

### 3.2 `StashBuffer` 底层执行语义与三大避坑指南

1. **严格保序插队机制**：调用 `stash.unstashAll(nextBehavior)` 时，Pekko **不会**把暂存消息塞回 `Mailbox` 尾部（那会导致乱序！），而是直接在当前调用栈内将 `StashBuffer` 中的消息按原先进先出顺序**依次同步喂给 `nextBehavior` 的解释器**，等全部重放完毕后再继续消费 `Mailbox` 里新到达的后续消息！这保证了 `M1(暂存) → M2(暂存) → M3(新到)` 的绝对因果序。
2. **警惕 `StashOverflowException` 连环炸毁**：如果外部故障恢复长达 1 分钟、业务消息持续涌入，未检查 `stash.isFull` 就直接 `stash.stash(msg)` 会立刻抛出 `StashOverflowException` 导致 Actor 崩溃（若配了重启策略，重启后又在加载期塞满再崩，形成死循环）。**务必先判 `isFull`，做快速拒绝（Fast Fail）或丢弃非关键心跳**。
3. **谨防“无条件重入 Stash”死循环与状态未就绪竞态**：
   - 如果 `nextBehavior` 在处理某条重放消息时又因某种条件把它重新 `stash` 并在同一轮里立即触发 `unstashAll`，会瞬间把 CPU 打到 100% 死循环；
   - 确保传入 `unstashAll(nextBehavior)` 的目标状态其内部所有数据结构和子 Actor 已经**在 `unstashAll` 之前完全初始化完毕**——避免重放的第一条消息就触发空指针或空查询风暴！

---

## 4 `Receptionist` 服务发现与 `Routers`（Pool vs Group）

在第二篇我们提到，Pekko Typed 废除了不安全、无类型的 `ActorSelection`。那么当 Actor A 不知道 Actor B 的 `ActorRef`（甚至 B 运行在 Kubernetes 另一台刚刚水平扩容出来的 Pod 上）时，如何动态发现并把流量负载均衡地路由给它？答案就是 **`Receptionist` + `Routers`** 这对黄金搭档。

### 4.1 `Receptionist` 与 `ServiceKey[T]` 的分布式 Gossip 真相

`Receptionist` 是每个 `ActorSystem` 内置的**强类型服务注册与订阅中心**，通过唯一的 **`ServiceKey[T](id)`** 绑定协议类型与服务名称：

```scala
import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}

// 1. 定义强类型服务键（全局唯一标识协议类型与名称）
val SnapshotWorkerKey: ServiceKey[SnapshotCommand] =
  ServiceKey[SnapshotCommand]("snapshot-chunk-worker")

// 2. Worker 启动时向本地 Receptionist 注册自己（停止时 DeathWatch 自动注销！）
ctx.system.receptionist ! Receptionist.Register(SnapshotWorkerKey, ctx.self)

// 3. 消费方订阅该 ServiceKey 的实时变动列表
val listingAdapter = ctx.messageAdapter[Receptionist.Listing](WorkersUpdated.apply)
ctx.system.receptionist ! Receptionist.Subscribe(SnapshotWorkerKey, listingAdapter)
```

**生产必知的底层分布式真相**：
- **单机模式**：`Receptionist` 退化为一个纯本地内存注册表，注册与发现几乎瞬时同步；
- **Pekko Cluster 集群模式**：`ClusterReceptionist` 底层直接构建在 **`pekko-distributed-data`（CRDT `ORMultiMap`）** 之上，通过节点间的 **Gossip 协议最终一致同步**！
  - 这意味着：当新扩容的 Pod B 启动并执行 `Receptionist.Register` 后，Pod A 上的 `Receptionist` 通常需要 **数百毫秒到 1~2 秒** 才能通过 Gossip 收敛看到新 Worker；
  - 当 Pod B 宕机并被 Cluster 标记为 `Down/Removed` 或 Worker 自身 `PostStop` 时，`Receptionist` 会自动将其从 `ORMultiMap` 中移除，并推送一份全新的 `Listing` 给所有订阅者。
  - **关键避坑**：绝不要把 `Receptionist` 当成“注册上百万个业务实体”的全局数据库！Gossip 会全量/增量同步整个 CRDT 映射表，**`Receptionist` 只适合注册几十到几千个基础设施级服务/Worker 池节点**；百万级业务实体请一律使用第六篇的 **Cluster Sharding**！

### 4.2 `Routers.pool` vs `Routers.group` 深度架构对决

当面对高并发无状态计算、协议编解码或阻塞数据库查询（例如将一份大表快照切分成 500 个 Chunk 并行拉取）时，我们需要把发往同一个 `ActorRef` 的消息自动分发到一组 Worker Actor 上并行处理。Pekko Typed 提供两类内置路由器：

```mermaid
flowchart LR
    subgraph POOL["Pool Router (单机本地自托管池)"]
        direction TB
        PR["Routers.pool(poolSize = 4)<br/>【路由器自己 spawn 并监督 4 个子 Worker】"]
        PW1["Child Worker 1"]
        PW2["Child Worker 2"]
        PW3["Child Worker 3"]
        PW4["Child Worker 4"]
        PR --> PW1
        PR --> PW2
        PR --> PW3
        PR --> PW4
    end

    subgraph GROUP["Group Router (跨节点集群弹性池)"]
        direction TB
        GR["Routers.group(ServiceKey)<br/>【订阅 Receptionist，不负责生命周期】"]
        REC["Cluster Receptionist<br/>(Distributed Data CRDT Gossip)"]
        GW1["Pod-1 Worker A"]
        GW2["Pod-2 Worker B"]
        GW3["Pod-3 (HPA新扩容) Worker C"]
        REC -. "动态推送存活列表" .-> GR
        GR -- "Artery 跨节点路由" --> GW1
        GR -- "Artery 跨节点路由" --> GW2
        GR -- "新 Pod 就绪后自动分流!" --> GW3
    end
```

| 对比维度 | **Pool Router（`Routers.pool`）** | **Group Router（`Routers.group`）** |
| --- | --- | --- |
| **Worker 生命周期归属** | 路由器自身在**同一个 JVM 内** `spawn` 并直接监管这批子 Worker | Worker 由各节点独立创建并向 **`Receptionist`** 注册，**可横跨多台集群节点** |
| **弹性扩缩容能力** | 固定池大小 `poolSize`（单节点静态并发） | **云原生动态弹性**：K8s HPA 扩容出新 Worker Pod 并注册 `ServiceKey` 后，Group Router 自动感知并把流量均摊过去 |
| **故障恢复责任** | 必须为子 Worker Behavior 显式套上 `Behaviors.supervise`；否则子 Worker 异常死亡后池子会**永久缩水直至空池**！ | 由所在节点各自的父监管者负责重启；若整台 Pod 宕机，Receptionist 自动剔除，流量无缝切往健康 Pod |
| **默认路由策略** | 默认 **`RoundRobin`（轮询）**；支持 `Random`、`ConsistentHashing` | 默认 **`Random`（随机）**（避免跨节点同步局部计数器偏斜）；支持 `RoundRobin`、`ConsistentHashing` |
| **初始空池陷阱** | 无（启动瞬间子 Worker 已同步创建好） | **有！** 节点刚启动尚未收到 Gossip `Listing` 时，Group Router 路由表为空，此时发来的消息会直接丢进 `DeadLetters`（需等待就绪或配置重传） |

### 4.3 工业级 `Pool Router` 与 `Group Router` 完整代码示例

```scala
import org.apache.pekko.actor.typed.{Behavior, DispatcherSelector, SupervisorStrategy}
import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.{Behaviors, Routers}
import scala.concurrent.duration._

object ChunkWorkerRouting {
  sealed trait ChunkCmd
  final case class FetchChunk(tableId: String, chunkSeq: Int) extends ChunkCmd

  val WorkerServiceKey: ServiceKey[ChunkCmd] = ServiceKey[ChunkCmd]("chunk-worker-service")

  // 单个 Worker 行为：带独立指数退避自愈，防单次数据库抖动导致 Pool 缩水！
  def workerBehavior(): Behavior[ChunkCmd] =
    Behaviors
      .supervise(
        Behaviors.receive[ChunkCmd] { (ctx, msg) =>
          msg match {
            case FetchChunk(tableId, seq) =>
              ctx.log.debug("Executing chunk table={} seq={}", tableId, seq)
              Behaviors.same
          }
        }
      )
      .onFailure[Exception](
        SupervisorStrategy.restartWithBackoff(1.second, 30.seconds, 0.2)
      )

  // 方案 A：单 Pod 本地 Pool Router（所有子 Worker 隔离运行在 blocking-io-dispatcher 上！）
  def localPoolRouter(): Behavior[ChunkCmd] =
    Routers
      .pool(poolSize = 8)(workerBehavior())
      // 关键配置：只把子 Worker 放进阻塞池，路由器本身留在 default-dispatcher 高速分发！
      .withRouteeProps(DispatcherSelector.fromConfig("my-app.blocking-io-dispatcher"))
      // 若希望同一张表的 Chunk 尽量落到同一个 Worker 保持局部缓存或顺序，切换一致性哈希路由：
      .withConsistentHashingRouting(
        virtualNodesFactor = 10,
        mapping = { case FetchChunk(tableId, _) => tableId }
      )

  // 方案 B：跨集群动态 Group Router（配合各 Worker Pod 注册 Receptionist）
  def registerRemoteWorker(workerId: String): Behavior[ChunkCmd] =
    Behaviors.setup { ctx =>
      val worker = ctx.spawn(
        workerBehavior(),
        s"worker-$workerId",
        DispatcherSelector.fromConfig("my-app.blocking-io-dispatcher")
      )
      // 向集群 Receptionist 登记，Gossip 自动同步至全集群所有 Group Router
      ctx.system.receptionist ! Receptionist.Register(WorkerServiceKey, worker)
      Behaviors.empty
    }

  def clusterGroupRouter(): Behavior[ChunkCmd] =
    Routers
      .group(WorkerServiceKey)
      .withRoundRobinRouting() // 也可用 .withRandomRouting() 或 .withConsistentHashingRouting(...)
}
```

#### `Routers` 生产避坑三条黄金守则

1. **严禁把 `ConsistentHashingRouter` 当作“强一致分布式分片”来用！**
   一致性哈希路由仅仅是**尽力而为（Best-Effort）的流量亲和路由**：当集群新增或下线一台 Worker Pod 时，哈希环立刻局部重映射，在 Gossip 收敛的几百毫秒窗口内，同一把 `tableId` 的消息可能会被不同节点同时路由到两台不同的 Worker 上并行执行！如果业务要求“全集群任意时刻针对 `orderId` 绝对只能有唯一一个权威状态实例”，**必须使用第六篇的 `Cluster Sharding`**，而不是 `Routers`！
2. **Pool Router 的子 Worker 必须显式包裹 `Behaviors.supervise`**：
   再次牢记第二篇讲过的默认策略反转——Pekko Typed 默认异常直接 `Stop`！如果你给 `Routers.pool(8)(rawWorker)` 传入一个没套 `supervise` 的 Worker，只要连续出现 8 次异常，池子里 8 个子 Worker 就会死得精光，路由器本身不会自动补苗，后续所有消息全部石沉大海！
3. **阻塞池只绑给 `withRouteeProps`，不要绑给 Router 自身**：
   路由器只负责纳秒级内存哈希与转发，应保留在默认的非阻塞 `ForkJoinPool` 上；只有真正干活的子 Worker 才通过 `.withRouteeProps(DispatcherSelector.fromConfig("..."))` 隔离到阻塞线程池。

---

## 小结

掌握了本篇的 **7 大标准异步交互模式**与 **3 大高频并发原语**，你已经具备了编写工业级高质量 Pekko Typed 并发系统的全套武器库。牢记以下工程口诀：

- **通信选型**：内部热路径默认用 **`Tell`（`!`）**；跨领域解耦用 **`setup` 期一次性创建的 `messageAdapter`**；Actor 间带超时点对点用 **`ctx.ask`**；多下游并行聚合毫不犹豫上 **短命 `Per-Session Child` / 泛化 `Aggregator`**；外部异步 `Future` 一律 **`ctx.pipeToSelf`** 封送回邮箱，严禁在 `onComplete` 中触碰 Actor 状态；
- **定时与暂存**：定时任务一律 **`Behaviors.withTimers`**（依托 $O(1)$ 时间轮 + 重启自动防幽灵超时）；异步初始化期间用 **有界 `Behaviors.withStash`** 配合 `isFull` 快速降级与 `unstashAll` 保序重放；
- **动态路由**：无状态并发池单机用 **`Pool Router`（务必给子 Worker 套 `supervise` + `withRouteeProps`）**，跨集群弹性池用 **`Group Router + Receptionist`**，严格唯一有状态实体交给后续的 Cluster Sharding。

至此，单机 JVM 内部的全部 Actor 运行机理与编排模式已经彻底打通。当消息第一次跨越网卡、通过 TCP 或 Aeron 飞向另一台 Kubernetes Pod 时，底层网络传输引擎如何防止 10 MB 业务大包阻塞 100 字节集群心跳？零拷贝序列化该如何选型？下一篇我们进入分布式网络引擎层——见[第四篇：Pekko Remoting 与 Artery 引擎](04-remoting-artery-and-serialization.md)。
