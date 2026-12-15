# Apache Pekko 原理与架构精讲（八）：Pekko Streams、Pekko HTTP 与生产可观测调优全景

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

普通 Actor 之间的 `tell`（`!`）通信天生是**纯推模式（Pure Push）**——上游发完即忘，完全不管下游来不来得及消化。在一个 Kafka 消费或数据库批量同步场景里，如果上游生产者每秒吐出 80,000 条消息，而下游数据库落盘吞吐极限只有 8,000 条/秒，短短几十秒内无界邮箱就会被堆积的 200 万条对象撑爆，最终引发长时间 Full GC 乃至整个 JVM `OutOfMemoryError` 崩溃。

为了在**恒定有界内存**的前提下跑出逼近硬件极限的吞吐量，Apache Pekko 在 Actor 内核之上构建了完整遵循 **Reactive Streams** 标准的流式计算引擎 **Pekko Streams**，并把这一引擎贯彻到了全栈非阻塞 Web 框架 **Pekko HTTP** 的每一层字节流中。

作为八篇专栏的收官之作，本篇将彻底拆解 Pekko Streams 的动态推拉背压数学机理、算子融合与 `.async` 异步边界、自定义 `GraphStage` 与跨节点背压流 `StreamRefs`、Pekko HTTP 流式内核，并最终交付一套可以直接落地的**生产可观测性与调优全景清单**。

---

## 1 Reactive Streams 动态推拉背压（Dynamic Push-Pull）的数学与内核剖析

要理解 Pekko Streams 的精妙，必须先看清传统流控的两种极端为什么都会在工程上碰壁：

- **纯推模式（Pure Push）**：上游有数据就立刻塞给下游，吞吐高、延迟低；但一旦下游变慢（如 DB 锁竞争、GC 停顿、对端网卡拥塞），上游毫无察觉继续猛推，结果要么队列无限膨胀 OOM，要么被迫粗暴丢包（Drop）；
- **纯拉模式（Pure Pull）**：下游每次消化完 1 条，向上游发 1 次请求，上游再吐 1 条。内存绝对安全，但每处理 1 条数据都要承担 1 次跨线程/跨网络的 RTT 往返，吞吐暴跌一个数量级，且上游空闲时下游轮询白白浪费大量 CPU。

### 1.1 异步非阻塞信用协议（Credit-Based Demand）的数学不变量

**Reactive Streams** 规范（同时已进入 JDK 9+ `java.util.concurrent.Flow`）用四个极简接口定义了异步非阻塞背压协议：`Publisher[T]`、`Subscriber[T]`、`Subscription`、`Processor[T, R]`。其核心是**单调累加信用模型（Credit-Based Demand）**：

1. 下游调用 `Subscription.request(n)`（$n > 0$）向上游授信，表示“我当前的空闲缓冲槽位足以再安全接收 $n$ 个元素”；
2. 上游维护一个本地信用余额 $D$，每次收到 `request(n)` 就累加 $D \leftarrow \min(D + n, \text{Long.MaxValue})$；每向下游发送 1 个元素 `onNext(elem)`，就扣减 $D \leftarrow D - 1$；
3. 整条协议必须死守一条铁的数学不变量——在任意时刻 $t$，上游发出的元素总数永远不超过下游累计授予的需求总数：

$$\sum \text{onNext} \le \sum \text{request}(n)$$

当下游不想继续接收数据时，调用 `Subscription.cancel()` 向上游反向传播取消信号，立即停止生产并释放文件句柄、数据库游标或网络连接。

### 1.2 Pekko Streams 内部执行引擎：`GraphInterpreter` 与双水位批量补货

Pekko Streams 并不是简单照搬规范，它在 Actor 之上实现了一个极其高效的**单线程确定性事件循环引擎 `GraphInterpreter`**，并在每个异步边界（Async Boundary）之间放置了一个**固定大小的有界环形缓冲区**（由 `pekko.stream.materializer.max-input-buffer-size` 控制，默认大小 **$B = 16$**，可通过 `Attributes.inputBuffer(initial, max)` 针对局部算子覆写）。

缓冲区与下游之间采用**低水位批量补货策略（Batch Demand Refill）**：

```mermaid
sequenceDiagram
    participant Up as 上游异步阶段 (Stage A)
    participant Buf as 异步边界有界缓冲 (容量 B=16, 低水位=8)
    participant Down as 下游异步阶段 (Stage B)

    Note over Up,Down: 1. 流水线初始化
    Buf->>Up: Subscription.request(16) (预支满额初始信用 D=16)

    Note over Up,Down: 2. 场景 A：下游比上游快 (自动切换为高速 Push 模式!)
    Up->>Buf: onNext(e1..e8) (上游手握 D>0, 无需握手直接推送)
    Buf->>Down: 逐条交付 e1..e8
    Note over Buf: 已消费满 B/2 = 8 条! 触发批量补货
    Buf->>Up: Subscription.request(8) (单次信号补充 8 信用, D 始终 > 0!)

    Note over Up,Down: 3. 场景 B：下游写库变慢 (自动退化为精确 Pull 背压模式!)
    Up->>Buf: onNext(e9..e24) (迅速填满 16 个缓冲槽, D 归零 = 0)
    Note over Up: 信用 D == 0! 上游强制暂停拉取/暂停读 TCP Socket!<br/>内存占用死死锁在 16 条元素!
    Down->>Buf: 缓慢消化 8 条元素 (耗时 500ms)
    Buf->>Up: Subscription.request(8) (腾出 8 个槽位后才放行下一批)
```

从数学上看，这就是**动态推拉（Dynamic Push-Pull）**的惊艳之处：
- **当下游吞吐高于上游（$R_{\text{down}} > R_{\text{up}}$）时**：由于缓冲区每消费 $B / 2 = 8$ 条就提前异步补发 `request(8)`，上游手中的剩余信用 $D$ 永远严格大于 0。上游每产出一个元素立刻直推向下游，**零额外握手延迟、批量分摊控制信号开销**，吞吐与延迟媲美纯内存队列；
- **当上游吞吐高于下游（$R_{\text{up}} > R_{\text{down}}$）时**：有界缓冲在毫秒内填满至 $B = 16$，上游信用立刻跌至 $D = 0$ 并停止继续生产——如果上游是 Kafka Consumer，就停止 `poll`；如果上游是 TCP Socket，就停止注册 OS `OP_READ` 事件，让操作系统 TCP Receive Window 自动滑向 0，**把背压一路无损传导回远端发送方内核！** 整个 JVM 堆内存占用永远被锁死在常数级有界空间内。

### 1.3 蓝图（Blueprint）与物化（Materialization）

初学 Pekko Streams 时最容易混淆的概念是“定义流”与“运行流”：
- **`Source[Out, Mat]`**（1 个输出口）、**`Flow[In, Out, Mat]`**（1 进 1 出）、**`Sink[In, Mat]`**（1 个输入口）以及首尾闭合的 **`RunnableGraph[Mat]`**，全部都是**纯不可变的蓝图描述对象**（就像建筑图纸），创建它们不会启动任何线程，也没有任何副作用，同一张图纸可以反复 `.run()` 物化出 100 条互不干扰的流实例；
- 只有调用 `.run()`（底层由 `ActorSystem` 内置的 `SystemMaterializer` 接管）时，框架才会把图纸编译、融合并分配底层 `ActorGraphInterpreter` 真正跑起来，并返回一个**物化值 `Mat`**（例如 `Sink.seq` 的 `Future[Seq[T]]`、`Source.queue` 的 `BoundedSourceQueue[T]` 或 `KillSwitches.single` 的控制句柄）；
- 组合算子时用 `viaMat` / `toMat` 配合 `Keep.left`、`Keep.right`、`Keep.both`、`Keep.none` 精确决定最终保留哪一侧的控制句柄（默认的 `via` / `to` 隐式使用 `Keep.left`，而 `runWith(sink)` 使用 `Keep.right`）。

---

## 2 算子融合（Operator Fusion）与 `.async` 异步边界的深层真相

很多工程师写完一条复杂的 Pekko Streams 管道后，一压测发现 CPU 监控里**只有 1 个核心飙到 100%，剩下 15 个核心全在围观**；而另一些工程师则走向另一个极端，在每个 `.map` 后面都盲目加 `.async`，结果吞吐反而暴跌 70%。

要彻底掌握 Pekko Streams 性能调优，必须吃透 **Operator Fusion（算子融合）** 机制。

### 2.1 `Fusing.aggressive` 为什么能把吞吐拉高 5–10 倍？

在 Pekko Streams 物化一张 `RunnableGraph` 之前，编译器会自动执行 **`Fusing.aggressive`** 静态优化：只要算子之间**没有显式声明 `.async` 异步边界**，框架会把一整条链上的所有算子（例如 `Source -> map -> filter -> map -> fold -> Sink`）全部折叠压缩进**同一个 `GraphInterpreter` 实例（即单个 Actor）**里执行！

融合带来了极其可观的底层硬件红利：
- 原本 5 个算子需要 5 个 Actor、4 个并发邮箱队列、每次元素传递都要做 4 次 CAS 入队 + Volatile 内存屏障 + 跨核心 L1/L2 Cache 失效；
- 融合之后，整个流的所有 `Port` 状态被紧密排列在 `GraphInterpreter` 内部的一个平铺数组中，元素在算子之间的传递退化成了**同一线程内的普通 JVM 虚方法调用**，CPU 分支预测与缓存行局部性拉满，单核即可轻松跑出 **500 万 ~ 2000 万条/秒** 的惊人吞吐！

### 2.2 融合的天花板与 `.async` 流水线切分

然而，融合的硬币反面是：**整条融合链在同一时刻最多只能占用 1 个 CPU 线程（单核串行）**。

如果你的流中包含重量级 CPU 算子（例如 Gzip 解压、复杂 JSON/Protobuf 反序列化、正则提取、加密签名），把它们和上下游全部融在一起就会把整条流水线锁死在单核里。这时，就应该在**重计算阶段的边界处精准插入 `.async`**，将其切分为多级并行流水线（Pipelining）：

```mermaid
flowchart LR
    subgraph FUSED["默认全融合：1 个 Actor / 仅吃 1 核 CPU"]
        direction LR
        A1["Source"] --> A2["parseJson (重CPU)"] --> A3["enrich"] --> A4["compress (重CPU)"] --> A5["Sink"]
    end

    subgraph ASYNC["精准插入 .async 边界：3 个 Actor 多核并行流水线"]
        direction LR
        subgraph S1["Actor #1 (Core 1)"]
            B1["Source"] --> B2["parseJson"]
        end
        subgraph S2["Actor #2 (Core 2)"]
            B3["enrich"] --> B4["compress"]
        end
        subgraph S3["Actor #3 (Core 3)"]
            B5["Sink"]
        end
        S1 ==>|"有界缓冲区 (B=16)<br/>Dynamic Push-Pull"| S2
        S2 ==>|"有界缓冲区 (B=16)<br/>Dynamic Push-Pull"| S3
    end
```

> **黄金经验法则**：轻量级算子（简单字段投影 `map`、条件 `filter`、`collect`）**绝不要加 `.async`**，让它们免费享受算子融合的零拷贝红利；只在**重 CPU 阶段之间**或**需要把某个阻塞/慢算子隔离到专用 Dispatcher（`.withAttributes(ActorAttributes.dispatcher("..."))`）**时才插入 `.async`！

### 2.3 四大核心吞吐与并发算子选型

在真实的流式生产管道中，决定系统吞吐量级的核心算子有四个，任何一个用错都会导致性能差 10 倍以上：

1. **`mapAsync(parallelism)` vs `mapAsyncUnordered(parallelism)`**：
   - 两者都用于在流中安全集成返回 `Future[T]` 的异步 I/O（如 HTTP 调用、R2DBC 写库、Actor `ask`），且严格遵守背压——在途未完成 `Future` 数量达到 `parallelism` 时立即停止向上游拉取。
   - **关键差异**：`mapAsync` 内部维护了一个长度为 `parallelism` 的 FIFO 槽位队列，**严格保证输出顺序与输入顺序 100% 一致**。但这也埋下了**队头阻塞（Head-of-Line Blocking）**隐患：假设 `parallelism = 16`，第 1 条记录调用外部接口卡了 5 秒，哪怕第 2~16 条在 10 毫秒内全部完成了，它们也必须死等第 1 条完成才能向下游交付！
   - 如果下游操作不依赖跨元素顺序（例如幂等写入 ES、按独立主键 `UPSERT` 数据库、并发推送通知），**务必切换为 `mapAsyncUnordered(parallelism)`**，谁先完成谁立刻出队腾出并发槽，彻底消灭单条长尾请求拖死整条流的事故。
2. **`groupedWithin(n, d)` 微批聚合（写库吞吐放大器）**：
   - 流计算写入数据库、Kafka 或对象存储时，单条提交往往受限于网络 RTT 与磁盘 fsync，吞吐惨不忍睹；
   - `groupedWithin(maxBatchSize = 500, maxWait = 50.millis)` 会在“攒满 500 条”或“距本批第 1 条到达已过 50ms”这两个条件任意一个满足时立即打包发射一个 `Seq[T]`，再交由 `mapAsync` 执行单次批量 `INSERT` / PostgreSQL `COPY`，**既在高峰期把写库吞吐拉高 10~30 倍，又在低峰期把端到端延迟死死封顶在 50ms 以内**！
3. **`buffer(size, overflowStrategy)` 与六大溢出策略选型**：
   当上游是一个无法暂停的“热源”（Hot Source，如股票行情推送、IoT UDP 传感器、高频监控打点）时，单纯背压会导致上游缓冲区直接丢包或断连。此时需要在热源后显式挂载 `.buffer(size, OverflowStrategy.xxx)` 吸收毛刺：

| `OverflowStrategy` | 缓冲满时的行为 | 典型生产适用场景 |
| --- | --- | --- |
| **`backpressure`** | 停止向上游拉取，向上传导背压（默认最安全） | 金融流水、订单履约、CDC 同步等**绝不允许丢数据**的管道 |
| **`dropHead`** | 丢弃缓冲区中**最老**的元素，把最新元素塞入队尾 | 实时股价行情、GPS 车辆定位、监控大盘（**永远优先展示最新状态**） |
| **`dropTail`** | 丢弃缓冲区中**最新已入队**的元素，腾位给刚到达的 | 极少用（保留最早事件和最新事件，牺牲倒数第二条） |
| **`dropNew`** | 直接丢弃刚到达的新元素，保留缓冲区已有数据 | 限流降级保护、优先保证先到达的请求完成处理 |
| **`dropBuffer`** | 瞬间清空整个缓冲区，放入刚到达的新元素 | 周期性全量快照覆盖、极端拥塞下快速“一键止血” |
| **`fail`** | 立即抛出 `BufferOverflowException` 终止整条流 | 严格 SLA 监控管道，要求出现积压时立刻失败告警并触发外层重启/熔断 |

---

## 3 高阶流工程模式实战

当内置算子无法满足复杂的字节阈值切分、永不停止的流自愈以及跨集群流式传输时，下面三把利器是 Pekko Streams 高阶工程的杀手锏。

### 3.1 手写生产级自定义算子：`GraphStage[FlowShape[In, Out]]`

内置的 `groupedWithin(n, d)` 只能按“**元素条数**”和“**时间窗口**”切批，但在真实 CDC 或日志写 Kafka/Parquet 的生产系统里，不同记录的体积相差悬殊（有的行 200 字节，有的带大文本列高达 50 KB）。如果只按 1000 条切批，遇到大行时一批高达 50 MB，直接打爆 Kafka `max.request.size` 甚至撑爆堆内存！

下面我们利用 `GraphStage` + `TimerGraphStageLogic` 手写一个生产级**三维度背压感知批聚合算子 `ByteAwareBatchStage`**（满足任一条件即刷出：`条数 >= maxCount`、`累计字节 >= maxBytes`、或 `距首条到达超时 >= maxWait`）：

```scala
package cn.xuyinyin.example.streams

import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration.FiniteDuration
import org.apache.pekko.stream.{ Attributes, FlowShape, Inlet, Outlet }
import org.apache.pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler, TimerGraphStageLogic }

/**
 * 生产级自定义 GraphStage：按条数、字节大小、最大等待时间三阈值自适应切批，
 * 严格遵守 Reactive Streams 背压契约，且在流正常结束时自动刷出尾部残留批次。
 */
final class ByteAwareBatchStage[T](
    maxCount: Int,
    maxBytes: Long,
    maxWait: FiniteDuration,
    sizeEstimator: T => Long
) extends GraphStage[FlowShape[T, Vector[T]]]:

  require(maxCount > 0, "maxCount must be positive")
  require(maxBytes > 0L, "maxBytes must be positive")

  private val in: Inlet[T]          = Inlet("ByteAwareBatch.in")
  private val out: Outlet[Vector[T]] = Outlet("ByteAwareBatch.out")
  override val shape: FlowShape[T, Vector[T]] = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new TimerGraphStageLogic(shape):
      private val FlushTimerKey = "batch-flush-timer"
      private val buf           = new ArrayBuffer[T](math.min(maxCount, 1024))
      private var currentBytes  = 0L
      private var upstreamDone  = false

      private def flushIfPossible(): Unit =
        if buf.nonEmpty && isAvailable(out) then
          cancelTimer(FlushTimerKey)
          val batch = buf.toVector
          buf.clear()
          currentBytes = 0L
          push(out, batch)
          if upstreamDone then completeStage()
          else if !hasBeenPulled(in) then pull(in)

      setHandler(
        in,
        new InHandler:
          override def onPush(): Unit =
            val elem      = grab(in)
            val elemBytes = math.max(1L, sizeEstimator(elem))

            // 若单条新元素加入会导致超字节上限且当前已有缓存，先刷出已有批次
            if buf.nonEmpty && (currentBytes + elemBytes > maxBytes) && isAvailable(out) then
              val batch = buf.toVector
              buf.clear()
              currentBytes = 0L
              cancelTimer(FlushTimerKey)
              buf += elem
              currentBytes = elemBytes
              scheduleOnce(FlushTimerKey, maxWait)
              push(out, batch)
            else
              if buf.isEmpty then scheduleOnce(FlushTimerKey, maxWait)
              buf += elem
              currentBytes += elemBytes
              if buf.size >= maxCount || currentBytes >= maxBytes then
                // 达标：若下游已经准备好就立刻推送，否则静静等待 onPull 触发（自然传导背压！）
                flushIfPossible()
              else
                // 未达标且尚有容量：继续向上游拉取下一条
                if !hasBeenPulled(in) then pull(in)

          override def onUpstreamFinish(): Unit =
            upstreamDone = true
            if buf.isEmpty then completeStage()
            else flushIfPossible() // 若下游此时未拉取，等 onPull 到来时再刷出并结束
      )

      setHandler(
        out,
        new OutHandler:
          override def onPull(): Unit =
            if upstreamDone then
              if buf.nonEmpty then flushIfPossible()
              else completeStage()
            else if buf.size >= maxCount || currentBytes >= maxBytes then
              flushIfPossible()
            else if !hasBeenPulled(in) then
              pull(in)
      )

      override protected def onTimer(timerKey: Any): Unit =
        if timerKey == FlushTimerKey then flushIfPossible()
```

编写自定义 `GraphStage` 时必须牢记两条核心并发契约：
1. **`onPush` / `onPull` / `onTimer` 永远在同一个 `GraphInterpreter` 线程内串行执行**，因此内部的 `ArrayBuffer` 和 `currentBytes` 无需任何锁或 `volatile`，极致高效；
2. **严禁在外部异步回调线程（如 `Future.onComplete`、Netty IO 线程）里直接调用 `push`、`pull` 或修改 `buf`！** 如果必须把外部异步事件注入 `GraphStage`，唯一合法路径是提前注册 `val cb = getAsyncCallback[Result](res => ...)`，然后在外部线程里调 `cb.invoke(res)`，由引擎安全切回 `GraphInterpreter` 线程执行。

### 3.2 流式自愈与可控停机：`KillSwitch` + `RestartSource` + `Supervision.Decider`

线上流式任务（如消费 Kafka、监听 Binlog、抓取外部事件流）必须具备两大生产韧性能力：**脏数据隔离不崩流**、**底层断网自动指数退避自愈**、以及**停机时精准优雅排空**。

```scala
package cn.xuyinyin.example.streams

import scala.concurrent.Future
import scala.concurrent.duration.*
import org.apache.pekko.{ Done, NotUsed }
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.stream.{ ActorAttributes, KillSwitches, RestartSettings, Supervision, UniqueKillSwitch }
import org.apache.pekko.stream.scaladsl.{ Keep, RestartSource, Sink, Source }

object ResilientPipeline:

  final case class ParseError(msg: String) extends RuntimeException(msg)

  def start(
      fetchUpstream: () => Source[String, NotUsed],
      writeBatchToDb: Vector[String] => Future[Done]
  )(using system: ActorSystem[?]): (UniqueKillSwitch, Future[Done]) =

    // 1. 精细化异常决策器：脏数据跳过(Resume)，网络/数据库故障立即中止(Stop)交由外层 RestartSource 重建！
    val decider: Supervision.Decider =
      case _: ParseError => Supervision.Resume
      case _             => Supervision.Stop

    // 2. 指数退避自愈包装：下游 DB 闪断或上游 TCP 重置时自动重建流，绝不静默死亡
    val restartSettings = RestartSettings(
      minBackoff = 500.millis,
      maxBackoff = 30.seconds,
      randomFactor = 0.2
    ).withMaxRestarts(count = 20, within = 10.minutes)

    val resilientSource: Source[String, NotUsed] =
      RestartSource.withBackoff(restartSettings) { () =>
        fetchUpstream()
      }

    // 3. 串联 KillSwitch + 字节感知批处理 + 并发写库
    resilientSource
      .viaMat(KillSwitches.single)(Keep.right)
      .map { raw =>
        if raw.isBlank then throw ParseError("blank payload")
        raw.trim
      }
      .via(new ByteAwareBatchStage[String](maxCount = 500, maxBytes = 512 * 1024L, maxWait = 100.millis, _.length.toLong))
      .async // 把重 I/O 批量落库与上游解析切分到异步边界
      .mapAsyncUnordered(parallelism = 4)(batch => writeBatchToDb(batch))
      .withAttributes(ActorAttributes.supervisionStrategy(decider))
      .toMat(Sink.ignore)(Keep.both)
      .run()
```

注意 `KillSwitch` 提供的两个截然不同的关停动词：
- `killSwitch.shutdown()`：**优雅排空**——立刻向上游发 `cancel()` 停止接收新数据，但允许已经在流水线缓冲区和 `mapAsync` 在途中的最后几批数据全部落库完毕后，才以 `Success(Done)` 正常结束流；
- `killSwitch.abort(ex)`：**紧急熔断**——立即以异常 `ex` 贯穿整条管道强行终止。

### 3.3 跨 JVM 分布式背压流：`StreamRefs`（`SourceRef` / `SinkRef`）

在分布式集群中，经常会遇到这样一种需求：节点 A 上运行着一个存储引擎或 CDC 捕获节点，节点 B 需要拉取节点 A 上一个高达 50 GB 的查询结果集或实时变更流。

如果直接用普通 Actor 消息一条条发，节点 A 会瞬间把节点 B 的 Artery 网络缓冲和邮箱打爆；如果拆成 RPC 分页查询，又会丢掉流式低延迟。Pekko 提供的 **`StreamRefs`（`SourceRef[T]` / `SinkRef[T]`）** 完美把 Reactive Streams 背压无缝延伸到了跨 JVM 网络之上！

- **底层机理**：节点 A 调用 `source.runWith(StreamRefs.sourceRef())` 把一条本地流物化成一个轻量级、可序列化的 `SourceRef[T]` 句柄（本质是一个指向本地 `SourceRefStageImpl` Actor 的引用包装），再通过普通 Actor 消息发给节点 B；
- 节点 B 拿到 `sourceRef` 后，直接调用 `sourceRef.source.via(...).runWith(...)` 当成本地 `Source` 消费；
- 底层通过 Artery TCP 双向传输封装好的 `SequencedOnNext` 数据帧与 **`CumulativeDemand`（累积需求信用帧）**——哪怕跨了物理机房，节点 B 消费慢下来，背压也会经由 `CumulativeDemand` 精确传导回节点 A 的数据库游标！并且内置 `subscription-timeout`（默认 30 秒），若远端拿到 `SourceRef` 却一直不订阅，源端会自动取消流并释放连接，绝不泄漏资源。

```scala
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.stream.SourceRef
import org.apache.pekko.stream.scaladsl.{ Source, StreamRefs }

// 协议消息（可直接经由 Artery 发送到集群任意节点）
final case class ExportQuery(table: String, replyTo: ActorRef[ExportStreamReady]) extends CborSerializable
final case class ExportStreamReady(dataStream: SourceRef[String])                 extends CborSerializable

// 生产端（Node A）：把本地数据库游标流物化为跨节点 SourceRef 返回
val sourceRef: SourceRef[String] =
  Source
    .fromIterator(() => queryLargeTableCursor(table))
    .runWith(StreamRefs.sourceRef())
replyTo ! ExportStreamReady(sourceRef)

// 消费端（Node B）：像本地 Source 一样无缝背压消费，全程恒定内存！
// exportReady.dataStream.source.via(transformFlow).runWith(writeToIcebergSink)
```

此外，当一个流需要向动态增减的多个下游广播或汇聚时，可以配合 **`BroadcastHub`**（动态扇出：所有在线订阅者按最慢者统一背压，无订阅者时自动暂停上游）与 **`MergeHub`**（动态扇入：多个外部生产者并发注入同一条聚合消费流）构建极高灵活度的集群事件总线。

---

## 4 Pekko HTTP 流式内核剖析与工程最佳实践

很多开发者第一次用 Pekko HTTP 时，会被它与 Spring MVC / Tomcat 截然不同的编程范式惊艳到：**Pekko HTTP 根本没有传统 Servlet 容器那种“一请求一阻塞线程 + 整包读进 `byte[]`”的架构，它从底层 TCP Socket 到 HTTP 协议帧解析再到业务路由，100% 构建在 Pekko Streams 之上！**

### 4.1 全链路流式架构与端到端背压传导

```mermaid
flowchart LR
    TCP["Tcp().bind()<br/>Source[IncomingConnection]"]
    FRAME["HttpServerBluePrint<br/>TCP ByteString 流 -> HTTP/1.1 & HTTP/2 Framing"]
    REQ["HttpRequest<br/>(entity.dataBytes 本身是 Source[ByteString])"]
    ROUTE["Routing DSL<br/>Route = RequestContext => Future[RouteResult]"]
    RESP["HttpResponse<br/>(HttpEntity.Chunked 也是 Source[ByteString])"]
    NET["Socket Outbound<br/>TCP Send Buffer"]

    TCP ==> FRAME ==> REQ ==> ROUTE ==> RESP ==> NET
    NET -.->|"客户端接收慢 -> 内核写缓冲满<br/>背压反向传导直至暂停读上游 DB 游标!"| ROUTE
    ROUTE -.->|"服务端解析慢 -> 暂停向 Socket 拉取<br/>TCP Window=0 限速上传客户端!"| TCP
```

理解了这张图，你就瞬间看懂了 Pekko HTTP 的两大核心威力与一个经典大坑：

1. **大文件上传下载天生零 OOM**：上传一个 10 GB 的 NDJSON 日志文件，或者导出 5,000 万行 CSV 报表，Pekko HTTP 不会把 10 GB 整包加载到堆里，而是把请求体暴露为 `request.entity.dataBytes: Source[ByteString, Any]`，把响应体暴露为 `HttpEntity.Chunked(ContentTypes.`application/x-ndjson`, sourceOfChunks)`，整条链路用不到 10 MB 堆内存就能跑满千兆网卡！
2. **【必记经典大坑】永远消费或显式丢弃 `entity.dataBytes`！**
   因为 HTTP/1.1 Keep-Alive 连接上多个请求复用同一条底层 TCP 流，如果你收到一个 `HttpRequest`（比如客户端发了个带 Body 的 `POST`，而你的鉴权拦截器直接返回了 `401 Unauthorized` 却既没读 `entity.dataBytes` 也没调 `request.discardEntityBytes()`），底层背压机制会一直卡住等待消费者来读走那段未消费的请求体——结果就是这条 TCP 连接上的后续请求被永久挂死直到触发 `subscription-timeout` 强制断链！

### 4.2 零 OOM 流式 NDJSON 导入/导出与 `CoordinatedShutdown` 优雅停机实战

```scala
package cn.xuyinyin.example.http

import scala.concurrent.Future
import scala.concurrent.duration.*
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, StatusCodes }
import org.apache.pekko.http.scaladsl.server.Directives.*
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.stream.scaladsl.{ Framing, Sink, Source }
import org.apache.pekko.util.ByteString

object StreamingHttpServer:

  def routes(exportRows: String => Source[String, Any])(using system: ActorSystem[?]): Route =
    import system.executionContext

    concat(
      // 1. 零 OOM 大文件 NDJSON 流式上传：逐行解码 + 批处理，恒定几 MB 堆内存！
      path("api" / "v1" / "ingest") {
        post {
          extractRequestEntity { entity =>
            // 显式关闭默认 8MB 整包严格大小限制，转为无限流式消费
            val streamingEntity = entity.withoutSizeLimit()
            val countFuture: Future[Long] =
              streamingEntity.dataBytes
                .via(Framing.delimiter(ByteString("\n"), maximumFrameLength = 1024 * 1024, allowTruncation = true))
                .map(_.utf8String.trim)
                .filter(_.nonEmpty)
                .groupedWithin(500, 100.millis)
                .mapAsync(4)(batch => persistBatchAsync(batch))
                .runWith(Sink.fold(0L)(_ + _))

            onSuccess(countFuture) { total =>
              complete(StatusCodes.OK -> s"""{"ingested":$total}""")
            }
          }
        }
      },
      // 2. 零 OOM 海量数据流式 Chunked 导出：下游客户端消费速度自动背压数据库游标！
      path("api" / "v1" / "export" / Segment) { table =>
        get {
          val byteChunks: Source[ByteString, Any] =
            exportRows(table).map(line => ByteString(line + "\n"))
          complete(HttpEntity.Chunked.fromData(ContentTypes.`application/json`, byteChunks))
        }
      }
    )

  private def persistBatchAsync(batch: Seq[String]): Future[Long] =
    Future.successful(batch.size.toLong)

  def bindAndRegisterShutdown(route: Route)(using system: ActorSystem[?]): Future[Http.ServerBinding] =
    import system.executionContext
    val bindingFuture = Http().newServerAt("0.0.0.0", 8080).bind(route)

    // 关键：挂载进 Pekko CoordinatedShutdown 优雅停机链！
    // K8s 发送 SIGTERM 后：先摘除新连接(unbind) -> 最多等 15s 排空所有在途请求 -> 再关 Cluster/Sharding!
    bindingFuture.foreach { binding =>
      binding.addToCoordinatedShutdown(hardTerminationDeadline = 15.seconds)
    }
    bindingFuture
```

### 4.3 HTTP 客户端连接池背压保护

使用 Pekko HTTP 客户端调用外部微服务时，高并发下最容易遇到 `BufferOverflowException: Exceeded configured max-open-requests value of [32]`。这其实正是 Pekko HTTP 连接池的**防打爆保护机制**在起作用：
- `Http().singleRequest(...)` 底层默认把请求塞进一个无背压的池化队列，超过 `pekko.http.host-connection-pool.max-open-requests`（默认 `32`，必须为 2 的幂）就会立刻快速失败保护本机内存；
- 如果你本身就在 Pekko Streams 管道里发 HTTP 请求，**强烈推荐使用流式连接池 `Http().cachedHostConnectionPool[Context](host, port)` 或 `Http().superPool[Context]()`**，直接用 `.via(poolFlow)` 接入管道——这样连接池满载时会自动向上游发出标准的 Reactive Streams 背压，而不会直接抛 `BufferOverflowException`！

---

## 5 Apache Pekko 生产可观测性与调优全景指南

写出能跑通的分布式代码只走完了一半路；真正决定系统能否在 7×24 小时、大促峰值与基础设施抖动下稳如磐石的，是**可观测性、JVM/容器底层调优以及上线前的系统性压测自查**。

### 5.1 必须盯紧的六大黄金监控指标矩阵

在接入 Prometheus + Grafana（配合 Cinnamon/Kamon、OpenTelemetry 或自研埋点）时，以下六层指标缺一不可：

| 监控层级 | 核心观测指标 | 告警红线参考 | 异常时的典型根因与排查方向 |
| --- | --- | --- | --- |
| **Dispatcher 调度器** | 活跃线程比、`Queue Size`、任务调度延迟（Dispatch Delay） | 活跃比持续 > 85%；调度延迟 P99 > 50ms | **首号元凶**：在默认 `ForkJoinPool` 里写了阻塞 JDBC / 同步 HTTP / `Await.result` 导致线程饥饿 |
| **Mailbox 邮箱** | 单 Actor 邮箱积压深度、消息驻留时间（Time-in-Mailbox）、`DeadLetters` 速率 | 驻留时间 P99 > 200ms；非停机期间 `DeadLetters` 突增 | 热点实体消费能力不足（需批处理或拆分）；Actor 异常崩溃重启但上游仍在猛发消息 |
| **Artery 网络传输** | Outbound 缓冲区积压、单帧序列化耗时、大消息占比、`Quarantine` 计数 | 序列化耗时 P99 > 5ms；任意非预期 `Quarantine` | 误用了低效序列化器或超大数据包塞进普通通道；跨机房丢包或 TCP 写拥塞 |
| **Cluster & SBR** | `Phi Accrual` 心跳得分峰值、Gossip 收敛耗时、`Unreachable` 成员数、SBR 裁决次数 | `phi` 频繁 > 4.0（未达阈值但已预警）；Gossip 收敛 > 1s | **GC 长 STW 停顿**、**K8s CFS CPU Throttling**、或 Cluster 专用 `internal-dispatcher` 未隔离 |
| **Cluster Sharding** | 活跃 Entity 总数、Passivation 卸载速率、Shard 迁移次数、Region Buffer 溢出 | 活跃实体数只增不减逼近堆上限；频繁 Rebalance 震荡 | 忘记开 Passivation；分片数过少引发单节点倾斜；节点反复重启触发连环迁移 |
| **Persistence & Streams** | Journal 写盘 P99/P999、Recovery 回放耗时、Stash 峰值、Stream 异步缓冲满载率 | Journal 写 P99 > 200ms；Stash 峰值 > 容量 50% | DB 索引缺失或锁竞争；快照间隔过大导致回放慢；流下游瓶颈反向顶满整条链路 |

### 5.2 JVM GC 停顿与 `Phi Accrual` 心跳检测的致命联动

Pekko Cluster 的稳定性高度依赖[第五篇](05-cluster-gossip-failure-detector-sbr.md)深入分析过的 **Phi Accrual 故障检测器**。这里藏着一条极其经典的线上雪崩链条：

1. 默认配置下，Cluster 心跳间隔 `heartbeat-interval = 1s`，最大可容忍心跳静默 `acceptable-heartbeat-pause = 3s`，故障阈值 `threshold = 8.0`；
2. 某节点遭遇流量突增，JVM 老年代堆里分配了大量大数组或临时字节块，G1GC 触发了一次退化式的 Full GC，**STW（Stop-The-World）卡顿了 3.8 秒**；
3. 在这 3.8 秒里，该节点发不出任何心跳；远端节点的 `Phi` 值瞬间飙破 `12.0`，立刻把该节点标记为 `Unreachable`；
4. 紧接着 **Split Brain Resolver（SBR）** 在 `stable-after` 窗口到期后冷酷地把这台其实只是 GC 卡了一下的健康节点直接踢出集群并隔离（`Quarantine`），强制触发自杀重启——进而把它的几万个分片瞬间甩给剩余节点，引发剩余节点连锁 Full GC，最终**整套集群雪崩**！

**生产级破局方案（双管齐下）**：
- **首选 JDK 21+ 分代 ZGC（Generational ZGC）**：启用 `-XX:+UseZGC -XX:+ZGenerational`，将哪怕 32 GB ~ 128 GB 大堆的 STW 停顿死死压进 **`< 1 毫秒`**，从根源上消灭 GC 触发心跳误判！
- **若仍使用 G1GC**：显式设置 `-XX:MaxGCPauseMillis=100`、合理调大 `-XX:G1HeapRegionSize=16m`（避免大型 `ByteString` 变成 Humongous 大对象直接进老年代）、强制 `-Xms == -Xmx` 并开启 `-XX:+AlwaysPreTouch` 避免运行期动态扩堆卡顿；
- **合理放宽心跳容忍窗口**：在公有云或跨可用区（Multi-AZ）部署下，将 `acceptable-heartbeat-pause` 从默认 `3s` 调整为 `5s ~ 8s`，`threshold` 设为 `12.0`，用多 3 秒的故障探测灵敏度换取集群零误杀的绝对稳健。

### 5.3 容器化（Kubernetes）CPU Limit 与 `parallelism-factor` 经典陷阱

把 Pekko 集群跑在 Kubernetes 容器里，有一个比 GC 更隐蔽的杀手——**Linux CFS（Completely Fair Scheduler）CPU Throttling 饿死心跳！**

原理解析如下：
- 假设宿主机物理机有 64 核，你的 Pod 配置了 `requests.cpu: 2000m`、`limits.cpu: 2000m`（每 100ms 的 CFS 调度周期最多只给 200ms CPU 时间片）；
- 如果你没有注意 Dispatcher 的 `parallelism-max` 或在容器里跑了太多重线程池（例如 default-dispatcher 开 32 线程 + blocking-pool 开 32 线程 + GC 线程），突发流量到来时，20 个并发线程同时猛跑，仅仅 **10 毫秒**就把整整 200ms 的 CPU 配额全部烧光！
- 接下来的 **90 毫秒**内，Linux 内核会把整个 Pod 里的所有线程（**包括 Cluster 心跳线程、Artery IO 线程和定时器线程！**）全部强行冻结挂起！在容器监控 `container_cpu_cfs_throttled_periods_total` 飙升的背景下，你会看到诡异的现象：Pod CPU 使用率看着只有 60%，却频繁发生心跳超时和节点失联！

**Kubernetes 容器化生产调优三板斧**：
1. **严格隔离 `internal-dispatcher`**：绝对不要让业务计算和 Pekko Cluster/Sharding 内部心跳共用 `default-dispatcher`！在配置中专门为 `pekko.actor.internal-dispatcher` 分配独立的小型高优先级线程池，同时给所有阻塞 JDBC/文件 I/O 配置独立 `blocking-io-dispatcher`；
2. **按 Pod 真实可用核数收紧 `parallelism-min/max`**：确保 JDK 17/21 正确识别 cgroup v2 CPU 核数，不要盲目把 `parallelism-max` 设为 64，通常保持 `parallelism-factor = 1.0 ~ 2.0`，`parallelism-max` 不超过 `Pod CPU Limit × 2`；
3. **生产强烈建议对高敏感有状态集群 Pod 考虑 Guaranteed QoS（`requests == limits`）或按平台规范审慎评估是否取消过严的 CPU Limit**（保留 Memory Limit 防 OOM，避免突刺流量触发 CFS 周期性冻结）。

```hocon
pekko {
  actor {
    # 1. 生产严禁回退 JavaSerializer（慢且有反序列化安全漏洞！）
    allow-java-serialization = off
    warn-about-java-serializer-usage = on

    # 2. 默认业务 Dispatcher：紧密贴合容器真实 CPU 配额，避免过度线程上下文切换与 CFS 限流
    default-dispatcher {
      type = Dispatcher
      executor = "fork-join-executor"
      fork-join-executor {
        parallelism-min = 4
        parallelism-factor = 1.5
        parallelism-max = 16
      }
      throughput = 5
    }

    # 3. 物理隔离核心内核与 Cluster 心跳调度器，业务跑满也绝不饿死集群心跳！
    internal-dispatcher {
      type = Dispatcher
      executor = "fork-join-executor"
      fork-join-executor {
        parallelism-min = 2
        parallelism-factor = 1.0
        parallelism-max = 4
      }
      throughput = 5
    }
  }

  cluster {
    # 4. 生产必开 Split Brain Resolver (SBR)！
    downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
    split-brain-resolver {
      active-strategy = keep-majority
      stable-after = 20s
      down-all-when-unstable = on
    }

    # 5. 与 JVM GC / 云上网络抖动对齐的心跳检测参数
    failure-detector {
      acceptable-heartbeat-pause = 6s
      threshold = 12.0
    }

    # 6. 结合 K8s Pod terminationGracePeriodSeconds 优雅离开集群
    shutdown-after-unsuccessful-join-seed-nodes = 60s
  }

  coordinated-shutdown {
    exit-jvm = on
    phases {
      service-unbind.timeout = 10s
      service-requests-done.timeout = 20s
      cluster-sharding-shutdown-region.timeout = 20s
      cluster-leave.timeout = 15s
    }
  }
}
```

### 5.4 上线前 12 条硬核压测与运维自查清单

在把任何一套基于 Apache Pekko 的分布式系统推上生产前，请逐项核对以下 12 条生死红线：

1. **【序列化安全】** 是否已在生产配置强制关闭 `pekko.actor.allow-java-serialization = off`，且所有跨节点消息、持久化 Event 与 Snapshot 均已绑定 Jackson CBOR 或 Protobuf 并通过序列化往返单测？
2. **【防脑裂必开】** 是否已启用 `SplitBrainResolverProvider`（优先 `keep-majority` 或 `lease-majority`），并确认集群初始规模为奇数节点（如 3 / 5 节点）？
3. **【零静态 Seed】** 在 Kubernetes 环境下，是否已用 `Pekko Management + Cluster Bootstrap`（基于 Kubernetes API / DNS SRV 自动发现）替代写死的静态 `seed-nodes` IP？
4. **【线程池隔离】** 是否已确认所有阻塞 I/O（JDBC、同步 SDK、重磁盘读写）均已隔离至独立 `blocking-io-dispatcher`，且 `internal-dispatcher` 与业务池完全分离？
5. **【Sharding 分片定型】** `number-of-shards` 是否按未来 3 年最大预期节点数 `× 10` 一次性规划到位（谨记上线后不可修改）？是否已开启实体空闲 `Passivation` 或 `active-entity-limit` 防止堆内存无限增长？
6. **【持久化防线】** `EventSourcedBehavior` / `DurableStateBehavior` 是否全部配置了 `onPersistFailure(SupervisorStrategy.restartWithBackoff(...))`？是否已禁用或审慎评估 `withDeleteEventsOnSnapshot` 对下游 Projection 的影响？
7. **【流与 HTTP 防泄漏】** 所有 HTTP 非流式错误拦截路径是否都正确处理或调用了 `discardEntityBytes()`？流式客户端调用外部服务是否使用了连接池背压而非裸 `singleRequest`？
8. **【优雅停机对齐】** K8s Deployment 的 `terminationGracePeriodSeconds`（建议 ≥ 60s）是否严格大于 `CoordinatedShutdown` 各阶段超时之和，且在 `preStop` 钩子中预留了 5s 让 Service/Ingress 摘除 Endpoint 流量？
9. **【JVM 与容器齐步】** 容器 JVM 是否启用了 Generational ZGC（或调优后的 G1GC）、显式固定 `-Xms/-Xmx` 留足 25% 堆外空间给 Netty/Artery DirectBuffer，并核实了 `container_cpu_cfs_throttled` 接近于 0？
10. **【背压与慢消费者压测】** 压测不仅要测“正常高速通流”，更必须人为把下游 DB/HTTP 注入 500ms 延迟，验证系统内存是否维持水平直线（零 OOM）、背压是否顺畅反传！
11. **【混沌断网与杀节点演练】** 上线前必须实操演练 `kill -9` 杀掉 Oldest 节点（验证 `ShardCoordinator`、`ClusterSingleton` 与 `ShardedDaemonProcess` 秒级自愈接管）以及用 `iptables`/`tc` 制造网络分区验证 SBR 精准裁决少数派自杀！
12. **【全链路告警就位】** 是否已为 `Unreachable`、SBR 裁决、Dispatcher 延迟、Journal 写盘 P99、`DeadLetters` 突增和容器 CFS Throttling 配置了分钟级告警？

---

## 全系列结语：构建面向未来的弹性分布式系统

至此，**《Apache Pekko 原理与架构精讲（八篇全集）》**全部完结。回顾这八篇从单机内核到分布式集群再到生产调优的完整旅程：

- 在[第一篇](01-actor-model-and-reactive-foundation.md)至[第三篇](03-interaction-patterns-timers-stash-router.md)中，我们以 Actor 模型的第一性原理重塑了并发心智——用不可变消息、隔离状态、Typed 状态机与监管树取代脆弱的共享内存锁；
- 在[第四篇](04-remoting-artery-and-serialization.md)至[第六篇](06-cluster-sharding-singleton-and-crdt.md)中，我们借由 Artery 多通道传输、去中心化 Gossip、Phi Accrual、Split Brain Resolver 与 Cluster Sharding/CRDT，把内存级并发计算无缝延展到了横跨数十台节点的无中心弹性集群；
- 在[第七篇](07-persistence-event-sourcing-durable-state.md)与本篇中，我们用 Event Sourcing / Durable State、CQRS Projection、Reactive Streams 动态背压与全栈 Pekko HTTP，补齐了分布式系统持久一致性、端到端流量控制与生产可观测落地的最后拼图。

如果你希望立刻动手把这些原理敲成可运行的真实工程代码，欢迎继续阅读本仓库配套的两套深度实战专栏：
- [《用生产级 CDC 项目学透 Apache Pekko（5 篇实战教材）》](../pekko-guide/README.md)——逐行拆解可运行测试代码；
- [《Pekko CDC 内核剖析（5 篇）》](../articles/README.md)——深入万表 MySQL 实时同步与 Flink CDC 基准对撞的真实架构现场；
- 或返回[八篇原理精讲总目录](README.md)按需查阅。
