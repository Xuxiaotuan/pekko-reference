# Apache Pekko 原理与架构精讲（七）：Pekko Persistence 与 CQRS——Event Sourcing、Durable State 与 Projection

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

在[第六篇](06-cluster-sharding-singleton-and-crdt.md)中，我们借助 Cluster Sharding 把数百万个有状态业务实体均匀分散到了集群各节点的内存中，消除了传统无状态服务每次请求都要“从数据库查出状态 → 加锁修改 → 写回数据库”的往返开销。然而，内存终究是易失的——节点重启、滚动发布、空闲钝化（Passivation）或分片再均衡（Rebalance），都会让一个实体在某台 JVM 上销毁，并在另一台 JVM 上重新拉起。

如果实体复活后失忆了，整个有状态架构就毫无意义。**Apache Pekko Persistence** 正是为解决分布式 Actor 状态持久化而生的核心引擎：它与 Cluster Sharding 严丝合缝，原生地支撑 **Event Sourcing（事件溯源）**、**Durable State（持久状态）** 两条存储范式，并通过 **Pekko Projection** 闭环 **CQRS（命令查询职责分离）** 读模型构建。

本篇从“为什么不能直接在 Actor 里调 JDBC”这一第一性问题出发，彻底拆解 Pekko Persistence 的内部状态机、Stashing 线性化保障、快照治理、故障监管、Schema 演进与 CQRS 投影的每一个工程细节。

---

## 1 第一性追问：为什么分布式 Actor 需要内置持久化引擎？

很多初学者刚接触 Pekko 时会产生一个直觉疑问：“既然我能在普通 `Behavior` 里拿到数据库连接池，收到消息后直接执行一条 `UPDATE` SQL，写成功再改内存变量，不就行了吗？为什么还要引入一套复杂的 `Pekko Persistence`？”

在真实分布式高并发场景下，手工“Actor + 外置直连 DB”会立刻踩爆三个致命结构性漏洞：

1. **异步写盘期间的并发重入与状态撕裂**：为了不阻塞 Dispatcher 线程，数据库写入必须是异步的（返回 `Future` 再 `pipeToSelf`）。但从发出写库请求到收到回执的几十毫秒内，该 Actor 的邮箱里可能又涌进了 3 条针对同一实体的新命令。如果不做严格的命令暂存与状态机隔离，第 2 条命令就会基于“尚未落盘的旧状态”甚至“尚未确认的新状态”做业务校验，直接击穿账户余额不透支、库存不超卖等核心不变量。
2. **网络超时下的“薛定谔落盘”状态**：当异步 JDBC 写入抛出 `SocketTimeoutException` 时，调用方完全无法判断这次 SQL 究竟是“数据库已经提交、但回包在半路丢了”，还是“压根没执行”。如果普通 Actor 只是捕获异常并继续服务，内存状态就会与数据库彻底分叉，后续所有更新都会在错误基线上越走越远。
3. **分片迁移或短暂网络抖动下的“双写脑裂”**：在 Cluster Sharding 再均衡或极端网络分区下，哪怕只存在 100 毫秒的窗口期同时存活了旧节点上的僵尸实体与新节点上的复活实体，如果没有数据库层的**单调版本号 / 序列号唯一约束**拦截旧实体写入，新实体的状态就会被旧实体悄无声息地覆盖掉。

**Pekko Persistence** 正是从框架内核层彻底封死了这三个漏洞。它建立在 **Single-Writer Principle（单写入者原则）** 之上：

- 每个持久化实体都拥有全集群唯一的 **`PersistenceId`**（通常配合 Sharding 构造为 `PersistenceId(EntityTypeKey.name, entityId)`，内部默认以 `|` 拼接成如 `LedgerAccount|acct-10086` 的字符串）；
- 任意时刻，同一个 `PersistenceId` 在逻辑上只允许一个写实体写入，而底层存储则通过 `(persistence_id, sequence_number)` 联合主键（Event Sourcing）或 `revision` 乐观锁 CAS（Durable State）充当最后的物理防线；
- 在写盘、恢复、快照与故障重启的全生命周期中，框架自动接管消息 Stashing 与状态机流转，确保业务代码只需要关注纯粹的领域逻辑。

### 1.1 两条并列的一等公民持久化路线

在 Apache Pekko 1.1 中，持久化引擎提供两条定位截然不同的一等公民路线：**`EventSourcedBehavior`** 与 **`DurableStateBehavior`**。

```mermaid
flowchart TB
    subgraph ES["路线 A：EventSourcedBehavior (事件溯源)"]
        C1["Command 命令"] --> CH1["commandHandler(state, cmd)<br/>纯业务校验 + 生成事实事件"]
        CH1 -->|"Effect.persist(Event)<br/>自动开启 InternalStash"| J[("event_journal 表<br/>纯顺序追加 INSERT<br/>主键 (persistence_id, seq_nr)")]
        J -->|"按 RetentionCriteria<br/>定期异步快照"| SNAP[("snapshot 表<br/>截断恢复回放长度")]
        J -->|"落盘 ACK"| EH1["eventHandler(state, evt)<br/>纯确定性左折叠新 State"]
        EH1 --> SE1["thenRun / thenReply<br/>执行外部副作用与回复"]
        J -.->|"withTagger + eventsByTag/Slices"| PRJ["Pekko Projection<br/>异步构建 CQRS 读模型"]
    end

    subgraph DS["路线 B：DurableStateBehavior (持久状态)"]
        C2["Command 命令"] --> CH2["commandHandler(state, cmd)<br/>校验并直接构造 nextState"]
        CH2 -->|"Effect.persist(nextState)<br/>自动开启 InternalStash"| DST[("durable_state 表<br/>单行原地 UPSERT + revision CAS<br/>WHERE persistence_id=? AND revision=?")]
        DST -->|"落盘 ACK"| SE2["thenRun / thenReply<br/>更新内存状态并回复"]
        DST -.->|"changesByTag / changesBySlices"| PRJ2["Pekko Projection<br/>同步最新状态视图"]
    end
```

这两条路线共享同一套单写入者并发模型与自动 Stashing 护盾，但在**存储物理形态、写放大系数、崩溃恢复复杂度与历史审计能力**上有着天壤之别。下面我们逐一钻入它们的底层内核。

---

## 2 `EventSourcedBehavior` 内核解剖：三段式状态机与 Stashing 线性化

Event Sourcing 的核心思想非常反直觉却极具威力：**数据库里不存“当前最新状态（Current State）”，只按时间顺序追加不可变的“领域事实事件（Domain Events）”**。账户当前余额 800 元不是一条被反复覆盖的记录，而是 `AccountOpened(0)` → `Deposited(1000)` → `Withdrawn(200)` 这三条不可变事实经过纯函数折叠后的自然投影：

$$S_n = f(\dots f(f(S_0, e_1), e_2) \dots, e_n)$$

### 2.1 `EventSourcedBehaviorImpl` 内部状态机流转

在 Pekko 源码底层，`EventSourcedBehavior[Command, Event, State]` 并非一个简单的消息循环，而是由 `EventSourcedBehaviorImpl` 驱动的一套严格有限状态机。它在整个生命周期里会在以下几个内部阶段之间切换：

```mermaid
stateDiagram-v2
    [*] --> RequestingRecoveryPermit: 实体启动 / 重启
    RequestingRecoveryPermit --> ReplayingSnapshot: 获取并发恢复许可(防恢复风暴)
    ReplayingSnapshot --> ReplayingEvents: 加载最高 seqNr 快照(或无快照)
    ReplayingEvents --> Running: 回放 (snapshotSeqNr, latestSeqNr] 完毕<br/>触发 RecoveryCompleted 并 unstashAll
    Running --> PersistingEvents: CommandHandler 返回 Effect.persist(...)<br/>开启 InternalStash 暂存并发新命令
    PersistingEvents --> Running: Journal 落盘 ACK<br/>执行 eventHandler 折叠 + thenRun + unstashAll
    PersistingEvents --> StoppingOrRestarting: PersistFailure (写盘结果不确定!)<br/>强制触发 SupervisorStrategy
    PersistingEvents --> Running: PersistRejected (明确拒绝)<br/>不中断运行，不折叠 State 并 unstashAll
    StoppingOrRestarting --> RequestingRecoveryPermit: restartWithBackoff 退避重启
    Running --> [*]: Effect.stop / Passivation 优雅停止
```

请特别留意图中两个极容易被忽视、却决定生产系统生死的内核机制：

1. **恢复并发限流（`RecoveryPermitter`）**：当某台拥有 50,000 个实体的节点宕机，分片瞬间全部迁移到存活节点时，如果 50,000 个实体在同一毫秒冲向数据库执行 `SELECT * FROM event_journal`，数据库瞬间就会被打穿雪崩。Pekko 内部内置了 `RecoveryPermitter` 信号量（由 `pekko.persistence.max-concurrent-recoveries` 控制，默认 `50`），所有新拉起的持久化实体必须先排队拿到恢复许可，再读快照与回放事件，期间到达该实体的业务命令全部安全暂存在 `InternalStash` 中。
2. **持久化期间的自动 Stashing（严格线性化保障）**：这是 Pekko Persistence 最值钱的工程设计。假设 `acct-10086` 当前余额 100 元，同一毫秒内邮箱连续收到两条命令：`Withdraw(80)` 和 `Withdraw(50)`。
   - 状态机在 `Running` 态取出第 1 条 `Withdraw(80)`，交给 `commandHandler` 校验：`100 >= 80` 合法，返回 `Effect.persist(Withdrawn(80))`。
   - 框架**立刻切换进入 `PersistingEvents` 内部态**，把 `Withdrawn(80)` 异步发往 Journal 插件落盘。
   - 此时第 2 条 `Withdraw(50)` 到达 Actor。因为当前处于 `PersistingEvents` 态，框架**根本不会调用 `commandHandler`**，而是把它原封不动压入内部的 `InternalStash` 队列！
   - 直到数据库返回写盘成功 ACK，框架在当前 Actor 线程内调用纯函数 `eventHandler(State(100), Withdrawn(80))` 将内存状态安全推进为 `State(20)`，随后执行 `thenRun` / `thenReply` 给第 1 个调用方回执，最后切回 `Running` 态并执行 `unstashAll()`。
   - 此时第 2 条 `Withdraw(50)` 才从 `InternalStash` 弹出进入 `commandHandler`，看到的是最新的 `State(20)`，`20 < 50`，精准拒绝透支！

整个过程**不需要任何 JVM 锁、不需要数据库悲观行锁 `SELECT ... FOR UPDATE`**，却对单个实体的全部并发命令实现了教科书级别的**严格线性化（Linearizability）**，同时在等待 DB IO 时把 Dispatcher 线程完整归还给线程池去服务其他几万个实体！

### 2.2 为什么 `EventHandler` 必须是纯确定性函数？

在 `EventSourcedBehavior` 中，写入逻辑被强制劈成两半：
- **`commandHandler: (State, Command) => ReplyEffect[Event, State]`**：只负责验证业务规则、采集当前时间戳或生成 UUID、构造待落盘的 `Event` 并返回 `Effect`；**绝对不要在这里直接修改 `State`（`State` 本身应是不可变 `case class`）**。
- **`eventHandler: (State, Event) => State`**：一个**无副作用、纯确定性**的左折叠函数。

原因极其硬核：**同一份 `eventHandler` 会在两条路径上被反复执行**——一次是在线上事件落盘确认后推进内存状态，另一次是在实体崩溃重启、分片迁移或异地灾备恢复时重放历史事件。如果在 `eventHandler` 里写了 `Instant.now()`、`UUID.randomUUID()`、`Random.nextInt()`，或者顺手发了一条发短信的 RPC，那么：
- 每次重启恢复都会算出和崩溃前截然不同的内存状态；
- 每次重启都会把历史上的每一条短信给用户重新发一遍！

所有外部副作用（回复客户端、发消息给其他 Actor、更新监控指标、发邮件）**必须且只能**写在 `Effect.persist(...).thenRun { newState => ... }` 或 `.thenReply(replyTo)(newState => ...)` 中——框架保证 `thenRun`/`thenReply` **只在实时处理命令落盘后触发一次，在崩溃恢复重放事件时绝不执行**！

### 2.3 生产级 `EventSourcedBehavior` 完整实战代码

下面以一个高并发金融账本聚合根 `LedgerAccount` 为例，完整展示 Apache Pekko 1.1 中 `EventSourcedBehavior` 的标准生产写法（包含乐观并发、原子批量写事件、快照治理、分片打 Tag、退避监管与恢复完成信号）：

```scala
package cn.xuyinyin.example.persistence

import java.time.Instant
import scala.concurrent.duration.*
import org.apache.pekko.actor.typed.{ ActorRef, Behavior, SupervisorStrategy }
import org.apache.pekko.actor.typed.scaladsl.{ ActorContext, Behaviors }
import org.apache.pekko.pattern.StatusReply
import org.apache.pekko.persistence.typed.{ PersistenceId, RecoveryCompleted }
import org.apache.pekko.persistence.typed.scaladsl.{
  Effect,
  EventSourcedBehavior,
  ReplyEffect,
  RetentionCriteria
}

object LedgerAccount:

  // 1. 协议：所有跨网络/持久化对象需配置 Jackson CBOR 或 Protobuf 序列化
  sealed trait Command extends CborSerializable
  final case class OpenAccount(
      currency: String,
      initialCents: Long,
      replyTo: ActorRef[StatusReply[Summary]]
  ) extends Command
  final case class TransferOut(
      txId: String,
      amountCents: Long,
      feeCents: Long,
      replyTo: ActorRef[StatusReply[Summary]]
  ) extends Command
  final case class GetSummary(replyTo: ActorRef[Summary]) extends Command

  // 2. 不可变领域事件（所有非确定性信息如 occurredAt 必须在 CommandHandler 固化！）
  sealed trait Event extends CborSerializable:
    def occurredAt: Instant
  final case class AccountOpened(currency: String, initialCents: Long, occurredAt: Instant) extends Event
  final case class Debited(txId: String, amountCents: Long, occurredAt: Instant)            extends Event
  final case class FeeCharged(txId: String, feeCents: Long, occurredAt: Instant)            extends Event

  // 3. 不可变内存状态（包含幂等去重窗口）
  final case class Summary(accountId: String, currency: String, balanceCents: Long, opened: Boolean)
      extends CborSerializable

  final case class State(
      accountId: String,
      currency: String,
      balanceCents: Long,
      opened: Boolean,
      processedTxIds: Set[String]
  ) extends CborSerializable:
    def toSummary: Summary = Summary(accountId, currency, balanceCents, opened)

  // Tag 分片数：与下游 ShardedDaemonProcess 的 Projection 并发实例数严格一致
  val NumberOfTagSlices: Int = 16
  def tagFor(accountId: String): String =
    val slice = math.abs(accountId.hashCode % NumberOfTagSlices)
    s"ledger-account-$slice"

  def apply(accountId: String): Behavior[Command] =
    Behaviors.setup { ctx =>
      val persistenceId = PersistenceId("LedgerAccount", accountId)
      EventSourcedBehavior
        .withEnforcedReplies[Command, Event, State](
          persistenceId = persistenceId,
          emptyState = State(accountId, "", 0L, opened = false, processedTxIds = Set.empty),
          commandHandler = (state, cmd) => handleCommand(ctx, state, cmd),
          eventHandler = (state, evt) => handleEvent(state, evt)
        )
        // 为下游 CQRS Projection 分配均衡的分区 Tag
        .withTagger(_ => Set(tagFor(accountId)))
        // 每 100 条事件拍一次快照，保留最近 2 份快照（生产慎用 withDeleteEventsOnSnapshot）
        .withRetention(
          RetentionCriteria.snapshotEvery(numberOfEvents = 100, keepNSnapshots = 2)
        )
        // Journal 写盘失败（网络抖动/DB主从切换）时指数退避重启，重启后强制重放恢复真实状态
        .onPersistFailure(
          SupervisorStrategy.restartWithBackoff(
            minBackoff = 200.millis,
            maxBackoff = 10.seconds,
            randomFactor = 0.2
          )
        )
        .receiveSignal { case (state, RecoveryCompleted) =>
          ctx.log.debug("Account {} recovered: balance={} cents", accountId, state.balanceCents)
        }
    }

  private def handleCommand(
      ctx: ActorContext[Command],
      state: State,
      cmd: Command
  ): ReplyEffect[Event, State] = cmd match
    case OpenAccount(currency, initialCents, replyTo) =>
      if state.opened then
        Effect.reply(replyTo)(StatusReply.Error(s"Account ${state.accountId} already opened"))
      else if initialCents < 0 then
        Effect.reply(replyTo)(StatusReply.Error("Initial balance must be non-negative"))
      else
        val now = Instant.now() // 非确定性时间在 CommandHandler 采集
        Effect
          .persist(AccountOpened(currency, initialCents, now))
          .thenReply(replyTo)(updated => StatusReply.Success(updated.toSummary))

    case TransferOut(txId, amountCents, feeCents, replyTo) =>
      if !state.opened then
        Effect.reply(replyTo)(StatusReply.Error("Account not opened"))
      else if state.processedTxIds.contains(txId) then
        // 幂等重放：同一笔 txId 重试直接返回当前摘要，不重复扣款
        Effect.reply(replyTo)(StatusReply.Success(state.toSummary))
      else if amountCents <= 0 || feeCents < 0 then
        Effect.reply(replyTo)(StatusReply.Error("Invalid transfer or fee amount"))
      else if state.balanceCents < amountCents + feeCents then
        Effect.reply(replyTo)(StatusReply.Error("Insufficient funds"))
      else
        val now = Instant.now()
        // 原子批量持久化：扣款与手续费事件在同一个 AtomicWrite 事务中一起落盘！
        val events: List[Event] =
          if feeCents > 0 then List(Debited(txId, amountCents, now), FeeCharged(txId, feeCents, now))
          else List(Debited(txId, amountCents, now))
        Effect
          .persist(events)
          .thenReply(replyTo)(updated => StatusReply.Success(updated.toSummary))

    case GetSummary(replyTo) =>
      // 纯读命令：直接零 IO 读取内存状态，微秒级响应！
      Effect.reply(replyTo)(state.toSummary)

  // 纯确定性函数：严禁产生任何 I/O、随机数或系统时钟调用
  private def handleEvent(state: State, evt: Event): State = evt match
    case AccountOpened(currency, initialCents, _) =>
      state.copy(currency = currency, balanceCents = initialCents, opened = true)
    case Debited(txId, amountCents, _) =>
      state.copy(
        balanceCents = state.balanceCents - amountCents,
        processedTxIds = state.processedTxIds + txId
      )
    case FeeCharged(_, feeCents, _) =>
      state.copy(balanceCents = state.balanceCents - feeCents)
```

上面代码中隐藏着两个非常值得品味的工程技巧：
1. **`withEnforcedReplies` 编译期防遗漏**：使用 `EventSourcedBehavior.withEnforcedReplies` 后，`commandHandler` 的返回类型收紧为 `ReplyEffect[Event, State]`。如果你在某个分支忘了调用 `.thenReply(...)` 或 `Effect.noReply`，编译器会直接报错，彻底杜绝上游 `ask` 因为忘记回包而白白干等到超时！
2. **原子批写 `Effect.persist(List(Debited(...), FeeCharged(...)))`**：Pekko 会把列表中的所有事件打包成同一个 **`AtomicWrite`** 对象交给 Journal 插件。在 JDBC / R2DBC / Cassandra 插件中，这意味着这两条事件会在**同一个数据库事务 / Batch** 里要么一起落盘、要么一起失败，序列号连续递增（如 `seq=15` 和 `seq=16`），并且只需 1 次网络 RTT。

---

## 3 `DurableStateBehavior` 内核机制：为什么高频位点场景快 10 倍？

Event Sourcing 虽强，但绝不是银弹。设想一个典型的流计算或实时 CDC 场景：你用 Cluster Sharding 管理着 10,000 张 MySQL 表的同步 Actor，每张表每秒推进 5 次 Binlog 位点（`mysql-bin.000142:9823412`）。

如果用 `EventSourcedBehavior` 来记录每张表的最新同步位点，会发生什么灾难？
- **写放大与表体积爆炸**：10,000 张表 × 5 次/秒 × 86,400 秒 = 每天产生 **43 亿条毫无历史审计价值的垃圾位点事件**；
- **快照与清理噩梦**：你必须高频打快照、高频删旧事件，数据库的 WAL、Vacuum（PostgreSQL）或 Undo/Purge（MySQL）会被海量的 `INSERT` + `DELETE` 拖入死循环；
- **恢复延迟波动**：哪怕配了每 200 条打一次快照，每次复活仍要读 1 次快照 + 扫描回放最多 199 条无用历史位点，而你真正关心的其实只有最后那 1 条！

正是为了解决这类“**只需要最新状态、高频原地推进、无需历史事件审计**”的庞大场景，Pekko 提供了 **`DurableStateBehavior[Command, State]`**。

### 3.1 单行原地 `UPSERT` 与 `revision` 严格递增 CAS

`DurableStateBehavior` 彻底抛弃了 `event_journal` 和 `snapshot` 两张表，底层仅维护一张极其精简的 `durable_state` 表（以 PostgreSQL / `pekko-persistence-jdbc` 或 `pekko-persistence-r2dbc` 为例）：

```sql
CREATE TABLE IF NOT EXISTS durable_state (
    global_offset        BIGSERIAL,
    persistence_id       VARCHAR(255) NOT NULL,
    revision             BIGINT       NOT NULL,
    state_payload        BYTEA        NOT NULL,
    state_serial_id      INTEGER      NOT NULL,
    state_serial_manifest VARCHAR(255),
    tag                  VARCHAR(255),
    state_timestamp      BIGINT       NOT NULL,
    PRIMARY KEY (persistence_id)
);

CREATE INDEX IF NOT EXISTS durable_state_tag_offset_idx
    ON durable_state (tag, global_offset);
```

注意它的写入和恢复物理路径是如何做到极致轻量的：

1. **首次写入（`revision = 1`）**：执行 `INSERT INTO durable_state (persistence_id, revision, state_payload, ...) VALUES (?, 1, ?, ...)`。
2. **后续每次状态推进（`revision = r -> r + 1`）**：执行带乐观并发校验的原地更新：
   ```sql
   UPDATE durable_state
      SET revision = :newRevision,
          state_payload = :payload,
          state_serial_id = :serId,
          state_serial_manifest = :manifest,
          tag = :tag,
          state_timestamp = :ts,
          global_offset = DEFAULT
    WHERE persistence_id = :pid
      AND revision = :expectedOldRevision;
   ```
3. **脑裂僵尸拦截机制**：如果 `UPDATE` 返回的受影响行数 `rowsUpdated == 0`，说明底层数据库的 `revision` 已经被集群里另一个（合法接管分片的）实体推进过了！插件立即返回失败信号，当前僵尸实体触发 `onPersistFailure` 停止或重启，**从物理上绝对禁止脏状态覆写新状态**。
4. **恒定 $O(1)$ 崩溃恢复**：无论这个实体在过去一年里更新过 1 亿次还是 10 亿次，重启复活时永远只需要**一条主键点查** `SELECT * FROM durable_state WHERE persistence_id = ?`，读出 1 行反序列化即可立刻服务，恢复耗时恒定在 1 毫秒量级，彻底告别快照调度与历史日志清理！

### 3.2 `DurableStateBehavior` 实战示例：CDC 表同步位点状态机

```scala
package cn.xuyinyin.example.persistence

import scala.concurrent.duration.*
import org.apache.pekko.Done
import org.apache.pekko.actor.typed.{ ActorRef, Behavior, SupervisorStrategy }
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.persistence.typed.state.scaladsl.{ DurableStateBehavior, Effect, ReplyEffect }

object TableSyncCheckpoint:

  sealed trait Command extends CborSerializable
  final case class AdvanceOffset(
      binlogFile: String,
      binlogPos: Long,
      rowsProcessedDelta: Long,
      replyTo: ActorRef[Done]
  ) extends Command
  final case class MarkPhase(phase: String, replyTo: ActorRef[Done]) extends Command
  final case class QueryOffset(replyTo: ActorRef[State])              extends Command

  final case class State(
      tableId: String,
      phase: String,
      binlogFile: String,
      binlogPos: Long,
      totalRowsProcessed: Long
  ) extends CborSerializable

  def apply(tableId: String): Behavior[Command] =
    DurableStateBehavior
      .withEnforcedReplies[Command, State](
        persistenceId = PersistenceId("TableSyncCheckpoint", tableId),
        emptyState = State(tableId, phase = "INIT", binlogFile = "", binlogPos = 0L, totalRowsProcessed = 0L),
        commandHandler = (state, cmd) =>
          cmd match
            case AdvanceOffset(file, pos, delta, replyTo) =>
              // 仅在位点真正前进时才写库，避免无意义的磁盘写入
              if file == state.binlogFile && pos <= state.binlogPos then
                Effect.reply(replyTo)(Done)
              else
                val next = state.copy(
                  phase = "STREAMING",
                  binlogFile = file,
                  binlogPos = pos,
                  totalRowsProcessed = state.totalRowsProcessed + delta
                )
                Effect.persist(next).thenReply(replyTo)(_ => Done)

            case MarkPhase(newPhase, replyTo) =>
              Effect.persist(state.copy(phase = newPhase)).thenReply(replyTo)(_ => Done)

            case QueryOffset(replyTo) =>
              Effect.reply(replyTo)(state)
      )
      .withTag(s"cdc-checkpoint-${math.abs(tableId.hashCode % 8)}")
      .onPersistFailure(
        SupervisorStrategy.restartWithBackoff(200.millis, 5.seconds, 0.2)
      )
```

### 3.3 三维全景选型对比表

在架构评审时，什么时候选 `EventSourcedBehavior`，什么时候选 `DurableStateBehavior`，什么时候干脆不用 Persistence？用下面这张表一锤定音：

| 评估维度 | `EventSourcedBehavior`（事件溯源） | `DurableStateBehavior`（持久状态） | 普通 Actor + 手写外置 DB |
| --- | --- | --- | --- |
| **底层写模型** | 纯顺序追加 `INSERT`（Append-Only Log） | 单行原地 `UPDATE` + `revision` CAS | 任意业务 SQL（多表事务/关联更新） |
| **并发线性化** | 内核自动 `InternalStash`，单实体绝对线性化 | 内核自动 `InternalStash`，单实体绝对线性化 | 需手工写复杂状态机 Stash 或靠 DB 悲观锁 |
| **脑裂防双写** | `(persistence_id, seq_nr)` 联合唯一索引拦截 | `WHERE revision = ?` 乐观锁拦截 | 需业务自建版本号字段，极易遗漏 |
| **崩溃恢复复杂度** | $O(K)$（1 次快照 + 最多 $K$ 条增量事件回放） | **恒定 $O(1)$（仅 1 行主键点查）** | $O(1)$（手工查表，但容易漏状态） |
| **写放大与空间占用** | 较高（需长期存历史事件 + 定期快照） | **极低（每实体永远仅占 1 行）** | 低（原地覆盖） |
| **审计与时间旅行** | **原生完美支持**（可重放至任意历史时间点） | 不支持（旧状态已被原地覆写） | 不支持（除非另写审计日志表） |
| **CQRS 读模型同步** | 原生 `eventsByTag` / `eventsBySlices` 流式投影 | 支持 `changesByTag`（只能拿到最新状态快照，丢中间变迁） | 需靠 Debezium / CDC 抓 Binlog 或双写 |
| **最佳适用场景** | 金融账务、订单履约、审批流、风控审计、需要完整事件流的领域核心聚合 | 流计算/CDC 位点检查点、IoT 设备影子、在线任务状态机、动态配置实体 | 简单无状态 CRUD、复杂跨实体强一致多表联查报表 |

---

## 4 恢复生命周期、快照治理与持久写故障监管

线上运行半年后，Pekko Persistence 暴露出的 80% 的故障都集中在三处：**恢复慢、快照清理误删数据、写库超时导致实体死循环或丢状态**。这一节把底层机理彻底拆开。

### 4.1 完整恢复生命周期时序

当一个 `EventSourcedBehavior` 在某个节点上首次激活（或因崩溃重启）时，内部按如下严格时序完成状态重建：

```mermaid
sequenceDiagram
    participant Caller as 上游调用方
    participant Entity as EventSourcedBehaviorImpl
    participant Perm as RecoveryPermitter
    participant Snap as SnapshotStore
    participant Jour as EventJournal

    Caller->>Entity: Command #1 (实体尚在恢复中)
    Note over Entity: 自动压入 InternalStash，绝不提前执行！
    Entity->>Perm: RequestRecoveryPermit
    Perm-->>Entity: ReturnRecoveryPermit (准许恢复)
    Entity->>Snap: LoadSnapshot(pid, maxSeqNr = Long.MaxValue)
    Snap-->>Entity: SelectedSnapshot(seqNr = 500, state = S_500)
    Note over Entity: 用 S_500 替换 emptyState
    Entity->>Jour: ReplayMessages(pid, fromSeqNr = 501, toSeqNr = Long.MaxValue)
    Jour-->>Entity: ReplayedMessage(seq = 501, e_501)
    Note over Entity: state = eventHandler(S_500, e_501)
    Jour-->>Entity: ReplayedMessage(seq = 502, e_502)
    Note over Entity: state = eventHandler(S_501, e_502)
    Jour-->>Entity: RecoverySuccess(highestSeqNr = 502)
    Entity->>Perm: 归还 RecoveryPermit
    Note over Entity: 触发 RecoveryCompleted 信号<br/>切换至 Running 态<br/>unstashAll() 释放 Command #1!
    Entity->>Entity: handleCommand(S_502, Command #1)
```

有三个工程细节非常关键：
- **快照反序列化失败怎么办？** 默认情况下如果最新快照损坏（比如改了 `State` 类结构且未做兼容），整个实体恢复会直接失败。若你的完整历史事件仍在 `event_journal` 中，可以通过 `.withRecovery(Recovery.withSnapshotSelectionCriteria(SnapshotSelectionCriteria.none))` 临时绕过快照、从 `seq=1` 全量事件重新折叠出最新 `State` 并拍新快照——这也是为什么**生产环境对 `State` 快照的兼容要求可以略低于 `Event`，前提是你没有物理删掉历史事件**！
- **无状态回放模式（`Recovery.disabled`）**：在极少数只把 Actor 当作高性能日志追加器、内存中不需要恢复历史状态的场景，可显式配置 `.withRecovery(Recovery.disabled)` 跳过全部读取，但切记此时 `sequence_nr` 仍会从 1 开始写，仅适合配合外部去重或特定插件。
- **`RecoveryFailed` 信号**：如果恢复阶段数据库直接挂了，实体会触发 `RecoveryFailed(cause)` 信号并停止（若外层套了 `SupervisorStrategy` 才会按策略重启），因此一定要在 Sharding 或外层配置退避监管。

### 4.2 快照治理（`RetentionCriteria`）的三角权衡与删事件陷阱

快照不是越频繁越好，也不是越稀疏越好。它本质上是**写放大、恢复耗时、存储空间**三者之间的精确权衡：

- **快照过密（如每 10 条事件拍一次）**：如果 `State` 对象很大（比如持有一个 50 KB 的订单明细 Map），每 10 条几十字节的小事件就要把 50 KB 完整序列化写进 `snapshot` 表，造成严重的磁盘写放大和序列化 CPU 飙升；
- **快照过疏（如每 100,000 条拍一次或不开快照）**：节点重启或分片迁移时，单个实体要从数据库拉取 10 万条事件逐条反序列化回放，导致该实体卡死数十秒，上游 `ask` 大面积超时。

工业界通常根据事件体积与状态体积比值设定 **`snapshotEvery(numberOfEvents = 100 ~ 1000, keepNSnapshots = 2)`**（保留 2 份而不是 1 份，是为了防止最新快照写入一半损坏或删除竞态）。此外，还可以用 `.snapshotWhen { (state, event, seqNr) => ... }` 在关键业务里程碑（如订单进入 `Completed`、日切结账完成）主动触发精准快照。

> **【生产高危红线】慎用 `.withDeleteEventsOnSnapshot`！**
>
> `RetentionCriteria.snapshotEvery(100, keepNSnapshots = 2).withDeleteEventsOnSnapshot` 会在每次快照成功后，自动向 Journal 发送 `DeleteMessagesTo(seqNr)` 物理删除早于最老保留快照的历史事件。
>
> **这会引发两个灾难性后果**：
> 1. **CQRS Projection 永久丢数据**：假设快照在 `t=10:00` 拍完并立刻删掉了 `seq 1..100` 的事件，而下游某个异步消费的 `Pekko Projection` 当时正因为重启落后了 3 分钟还在消费 `seq=40`——等它追过来时，`seq 41..100` 已经从 `event_journal` 蒸发了，读模型从此出现永久性账实不符！
> 2. **无法重建新读模型**：业务半年后需要新增一个风控报表 Projection，要求从头重放所有历史事件，却发现历史事件早已被清理干净。
>
> **正确实践**：如果业务存在 Projection 或审计诉求，**永远不要开启 `withDeleteEventsOnSnapshot`**；若历史数据确实太大需要冷热分层，应通过后台离线归档任务（确认所有 Projection Offset 都已越过水位线后，按数据库时间分区 `DROP PARTITION` 或归档至对象存储）来安全卸载旧分区。

### 4.3 区分 `PersistRejected` 与 `PersistFailure`：故障监管铁律

当 Journal 插件返回错误时，Pekko Persistence 内部严格区分两类截然不同的异常：

| 失败类型 | 触发原因 | 底层落盘确定性 | 框架默认行为 | 工程处理原则 |
| --- | --- | --- | --- | --- |
| **`PersistRejected`** | 序列化失败、事件对象非法、自定义校验拦截、业务约束冲突（在真正写库前就明确失败） | **100% 确定未落盘** | **不停止 Actor**！记录错误日志，丢弃本次 `Effect`，不调用 `eventHandler`，释放 `InternalStash` 继续处理后续命令 | 修复代码/序列化器，切勿把业务校验推迟到序列化阶段 |
| **`PersistFailure`** | 数据库连接断开、SQL 执行超时、`RevisionMismatch` 乐观锁冲突、死锁回滚、磁盘满 | **不确定是否已落盘（薛定谔态）！** | **强制停止该 Actor**！若配置了 `.onPersistFailure(SupervisorStrategy.restartWithBackoff(...))`，则按指数退避重启并强制走 Recovery 流程重新对齐真实库状态 | **必须配置 `restartWithBackoff`**！绝不可吞掉异常继续运行，且 `minBackoff` 不能设为 0（防止 DB 宕机瞬间打死 CPU 形成重启风暴） |

同时还必须警惕 **`StashOverflowException`**：`InternalStash` 默认容量由 `pekko.persistence.typed.stash-capacity` 控制（默认 `4096`）。当下游数据库因为慢查询锁表导致单次 `Effect.persist` 耗时飙升到 10 秒时，热点实体的 `InternalStash` 会在一两秒内被积压命令塞满。如果使用默认策略 `pekko.persistence.typed.stash-overflow-strategy = "fail"`，实体会抛出 `StashOverflowException` 并崩溃；对于可容忍降级的非核心请求，可以显式调大 `stash-capacity` 或改为 `"drop"` 策略并在外层通过背压/限流保护写库。

---

## 5 Event Adapter 与 Schema 演进工程：给“不可变历史”做热升级

上线第一天跑通 Event Sourcing 很简单，真正考验架构功力的，是**上线 18 个月后你要修改一个核心事件的数据结构**。

记住 Event Sourcing 的第一条铁律：**已写入 `event_journal` 的字节流是不可变的历史化石，你永远不能指望靠停机跑脚本去把线上几十亿条序列化后的事件全部反序列化再重新写回去。** 如果你直接修改 `OrderCreated` 的字段名、改变字段类型（如 `Int` 改 `BigDecimal`），或者重构了 Scala 包名导致类路径变化，那么下一次发布上线后，旧订单一复活回放历史事件，反序列化立刻抛异常，整个实体变成毒丸（Poison Pill）彻底瘫痪！

工业界成熟的 Schema 演进必须建立**双层防线**：

### 5.1 第一层防线：线协议与序列化器向后兼容

1. **Protobuf（最强推荐）**：
   - 永远不要修改已有字段的 Tag 编号（如 `1`, `2`, `3`）；
   - 永远不要复用已废弃字段的编号（使用 `reserved 4, 5;` 显式锁死）；
   - 新增字段全部用默认值/Optional 语义，业务代码处理缺省值；
   - 领域层使用纯 Scala `case class`，持久化边界用专用 Serializer 映射到 Protobuf 消息，实现“领域类随便重构改包名，底层二进制协议稳如泰山”。
2. **Jackson CBOR / JSON + `JacksonMigration`**：
   - 如果使用 `pekko-serialization-jackson`，切记在 `Event` 中为新增字段提供默认值，并注册 `JacksonMigration`；
   - 当版本升级时，Jackson 在反序列化成 Scala 对象之前，会先把旧版本的 `JsonNode`（AST 树）和 `fromVersion` 交给 `JacksonMigration.transform(fromVersion, json)`，允许你在 JSON 树层面重命名字段、补全缺失节点、拆分结构，然后再绑定到新版本 `case class`！

### 5.2 第二层防线：`EventAdapter[Event, PersistedEvent]` 领域向上转型（Upcasting）

有时候数据结构发生了剧烈的语义重构——例如 v1 版本的 `OrderCreatedV1(totalCents: Long)` 被业务拆分成 v2 版本的 `OrderCreatedV2(items: List[LineItem], currency: String, totalCents: Long)`，甚至一条旧复合事件需要拆分成两条细粒度新事件。这时，**`EventAdapter[E, P]`** 就是最优雅的解法。

`EventAdapter` 像一道拦截闸门，坐落在 `EventSourcedBehavior` 与底层 Serializer/Journal 之间：
- **写路径（`toJournal`）**：把领域事件 `E` 转换成带版本标识的持久化模型 `P`（以及通过 `manifest(event)` 打上显式版本标签，如 `"order-created-v2"`）；
- **读/恢复路径（`fromJournal`）**：根据持久化模型 `P` 和 `manifest` 字符串，把历史上落盘的 v1、v2 旧事件统一向上转型（Upcasting）为最新领域事件，并封装进 `EventSeq`（支持 1 对 1 `EventSeq.single`、1 拆多 `EventSeq.create(List(...))`，甚至对彻底废弃的僵尸事件返回 `EventSeq.empty` 直接跳过！）。

```scala
package cn.xuyinyin.example.persistence

import org.apache.pekko.persistence.typed.{ EventAdapter, EventSeq }

// 持久化层信封：显式隔离不同版本的历史数据结构，永不删除旧 V1 类！
sealed trait PersistedOrderEvent extends CborSerializable
final case class OrderCreatedV1(orderId: String, totalCents: Long) extends PersistedOrderEvent
final case class OrderCreatedV2(
    orderId: String,
    currency: String,
    items: List[LineItem],
    totalCents: Long
) extends PersistedOrderEvent
final case class LineItem(sku: String, qty: Int, unitCents: Long) extends CborSerializable

// 领域层最新事件：EventHandler 永远只需要处理最新版本，彻底告别满屏 if(v1) else if(v2)！
sealed trait OrderDomainEvent
final case class OrderCreated(
    orderId: String,
    currency: String,
    items: List[LineItem],
    totalCents: Long
) extends OrderDomainEvent
final case class LegacyDiscountApplied(orderId: String, cents: Long) extends OrderDomainEvent

/**
 * 生产级 EventAdapter：把历史 V1 向上转型为最新领域事件，保持 EventHandler 极度干净。
 */
final class OrderEventAdapter extends EventAdapter[OrderDomainEvent, PersistedOrderEvent]:

  override def toJournal(e: OrderDomainEvent): PersistedOrderEvent = e match
    case OrderCreated(orderId, currency, items, totalCents) =>
      OrderCreatedV2(orderId, currency, items, totalCents)
    case other =>
      throw new IllegalArgumentException(s"Unsupported outbound domain event: $other")

  override def manifest(event: OrderDomainEvent): String = event match
    case _: OrderCreated => "order-created-v2"
    case _               => ""

  override def fromJournal(p: PersistedOrderEvent, manifest: String): EventSeq[OrderDomainEvent] =
    p match
      // 兼容 18 个月前的历史 V1 数据：自动补齐默认币种 CNY 与占位明细行
      case OrderCreatedV1(orderId, totalCents) =>
        val syntheticItem = LineItem(sku = "LEGACY-MIGRATED", qty = 1, unitCents = totalCents)
        EventSeq.single(OrderCreated(orderId, currency = "CNY", List(syntheticItem), totalCents))

      case OrderCreatedV2(orderId, currency, items, totalCents) =>
        EventSeq.single(OrderCreated(orderId, currency, items, totalCents))
```

在构造 `EventSourcedBehavior` 时只需挂上一行 `.eventAdapter(new OrderEventAdapter)`，核心业务逻辑中的 `eventHandler` 就再也不用被几年前的历史脏结构污染，实现了完美的**读写模型演进解耦**。

---

## 6 CQRS 与 `Pekko Projection`：构建端到端高可靠读模型闭环

写侧 `EventSourcedBehavior` 在单实体并发写入、一致性与内存点查上已经做到了极致，但它天生有一个无法回避的短板：**无法高效支持跨实体复杂查询**。

举个例子：你的集群里跑着 500 万个 `OrderEntity`，每个实体只知道自己的 `orderId`。此时运营后台要查“过去 7 天华东大区客单价大于 500 元、且状态为待发货的 Top 100 订单”。你绝不可能把 500 万个实体全部激活发一遍 `GetOrder`，也绝对不能直接拿 SQL 去全表扫描 `event_journal`（里面存的是二进制 CBOR/Protobuf 字节数组，且强扫写库会把线上写事务的 IOPS 彻底打死）。

这就是 **CQRS（Command Query Responsibility Segregation，命令与查询职责分离）** 与 **Pekko Projection** 登场的历史使命：
- **写侧（Write Side）**：`ClusterSharding` + `EventSourcedBehavior`，按 `persistenceId` 极致并发写日志，只管业务规则校验与事实落盘；
- **读侧（Read Side）**：**`Pekko Projection`** 像一条条异步流式传送带，持续订阅写侧产生的事件流，在集群后台把事件实时物化成任意形态的查询视图（PostgreSQL 宽表、Elasticsearch 全文索引、ClickHouse 分析表、Redis 排行榜、甚至发送下游 Kafka 领域事件）。

### 6.1 CQRS 完整分布式投影架构图

```mermaid
flowchart LR
    subgraph WRITE["写侧集群 (Cluster Sharding)"]
        E1["Entity: order-101<br/>tag: order-slice-1"]
        E2["Entity: order-205<br/>tag: order-slice-2"]
        E3["Entity: order-998<br/>tag: order-slice-N"]
    end

    J[("event_journal 表<br/>按 (tag, ordering) 或<br/>(slice, db_timestamp) 索引")]

    E1 -->|"Effect.persist"| J
    E2 -->|"Effect.persist"| J
    E3 -->|"Effect.persist"| J

    subgraph PROJ["读侧投影集群 (ShardedDaemonProcess 常驻 N 个分区)"]
        P1["Projection Worker #1<br/>订阅 slice-1"]
        P2["Projection Worker #2<br/>订阅 slice-2"]
        PN["Projection Worker #N<br/>订阅 slice-N"]
    end

    J -->|"EventSourcedProvider<br/>eventsBySlices / eventsByTag"| P1
    J -->|"EventSourcedProvider"| P2
    J -->|"EventSourcedProvider"| PN

    subgraph READ["多元读模型与位点存储"]
        RDB[("PostgreSQL 读库<br/>order_summary 宽表 +<br/>pekko_projection_offset_store<br/>(同库 ACID 事务 = Exactly-Once!)")]
        ES[("Elasticsearch / Kafka<br/>(At-Least-Once + 幂等写入)")]
    end

    P1 --> RDB
    P2 --> RDB
    PN --> ES
```

### 6.2 为什么必须按 Hash 分片打 Tag，以及 R2DBC `eventsBySlices` 的进化？

很多团队第一次落 CQRS 时，会偷懒给所有订单事件都打上同一个 Tag：`.withTagger(_ => Set("all-orders"))`。结果上线大促时，整个集群只能跑 **1 个单线程 `Projection`** 去消费全平台的订单事件，投影延迟瞬间从 200ms 飙升到 3 小时！

正确做法是**水平分片消费**：
1. 写侧在 `withTagger` 中按实体 ID 哈希把事件均匀打散到 `N` 个 Tag（如 `order-0` .. `order-15`，与[第六篇](06-cluster-sharding-singleton-and-crdt.md)讲过的 `ShardedDaemonProcess` 的 `numberOfInstances = 16` 一一对应）；
2. **保证同实体严格保序**：因为是按 `entityId` 而不是按随机事件取模，同一个订单的所有事件必然落入同一个 Tag / Slice，由同一个 Projection Worker 严格按顺序消费，绝对不会出现 `OrderPaid` 跑在 `OrderCreated` 前面覆盖读库的乱序事故！
3. **从旧式 JDBC `eventsByTag` 升级到现代 R2DBC `eventsBySlices`**：
   - 在传统 `pekko-persistence-jdbc` 中，自增主键 `ordering` 在并发事务提交时存在经典的**事务提交间隙问题**（事务 A 拿到 `ordering=100` 还没提交，事务 B 拿到 `ordering=101` 先提交了；此时 `eventsByTag` 扫到 101 推进了位点，如果不开启 `gap-detection` 回溯扫描就会永久漏掉 100！）；
   - 在官方主推的 **`pekko-persistence-r2dbc`** 插件中，底层按固定 `0..1023` 的 **Slice 空间**划分，并使用数据库自身时间戳与精确的 `TimestampOffset` 回溯窗口（`backtracking`）配合 PostgreSQL/MySQL 高效索引查询，**既不需要手工写 `withTagger`，又彻底解决了高并发下的事件遗漏与空轮询耗尽 CPU 问题**。

### 6.3 投递语义的终极对决：At-Least-Once vs 同库事务 Exactly-Once

`Pekko Projection` 提供了三种核心投递语义模型，生产选型清晰明了：

1. **`exactlyOnce`（强推用于关系型读库）**：
   - **原理**：当读模型表（例如 `order_summary`）与 Projection 的位点表（`pekko_projection_offset_store`）位于**同一个关系型数据库**中时，`JdbcProjection.exactlyOnce` 或 `R2dbcProjection.exactlyOnce` 会把“业务读模型 SQL 更新”和“推进消费位点 `UPDATE pekko_projection_offset_store`”包裹在**同一个本地数据库 ACID 事务**中提交！
   - **威力**：不需要昂贵且脆弱的 XA 两阶段提交（2PC），却能做到**100% 严格一次精确生效**——哪怕 JVM 在提交瞬间断电，要么读表和位点一起生效，要么一起回滚重来，绝无重复累加金额或漏统计的可能！
2. **`atLeastOnce` / `atLeastOnceAsync`（用于 Elasticsearch、Redis、Kafka、下游微服务）**：
   - **原理**：先执行业务 Handler 把数据写入外部系统，成功后（或攒满 `saveOffsetAfterEnvelopes = 100` / `saveOffsetAfterDuration = 500.millis` 批量攒齐后）再把位点写入 Offset Store；
   - **要求**：如果写入 ES 成功但还没来得及存位点就宕机了，重启后会重放最近一小批事件，因此下游写入必须是**幂等的**（例如按 `orderId` 作为 ES 文档 `_id` 执行幂等 `UPSERT`，或用版本号比较过滤旧事件）。
3. **`groupedWithin` 批处理加速**：
   - 当写侧 TPS 达到每秒数万条时，逐条提交读库事务会遇到磁盘 fsync 瓶颈。使用 `JdbcProjection.groupedWithin` 或 `R2dbcProjection.groupedWithin` 把 200 条事件或 100 毫秒内的事件打包成一个 `Seq[EventEnvelope[Event]]` 批量 `UPSERT` 并单次提交位点，吞吐可直接拉升 10 倍以上！

### 6.4 完整 `Pekko Projection` + `ShardedDaemonProcess` 生产级代码

```scala
package cn.xuyinyin.example.projection

import scala.concurrent.duration.*
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.scaladsl.ShardedDaemonProcess
import org.apache.pekko.persistence.jdbc.query.scaladsl.JdbcReadJournal
import org.apache.pekko.persistence.query.Offset
import org.apache.pekko.projection.{ ProjectionBehavior, ProjectionId }
import org.apache.pekko.projection.eventsourced.EventEnvelope
import org.apache.pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import org.apache.pekko.projection.jdbc.JdbcSession
import org.apache.pekko.projection.jdbc.scaladsl.{ JdbcHandler, JdbcProjection }
import org.apache.pekko.projection.scaladsl.{ ExactlyOnceProjection, SourceProvider }
import cn.xuyinyin.example.persistence.LedgerAccount

/**
 * 同库事务 Exactly-Once Handler：
 * 这里的 JdbcSession 由 Pekko Projection 托管生命周期，
 * 与 pekko_projection_offset_store 的位点更新处于同一个 JDBC 本地事务中！
 */
final class LedgerReadModelHandler
    extends JdbcHandler[EventEnvelope[LedgerAccount.Event], MyJdbcSession]:

  override def process(session: MyJdbcSession, envelope: EventEnvelope[LedgerAccount.Event]): Unit =
    val accountId = envelope.persistenceId.stripPrefix("LedgerAccount|")
    envelope.event match
      case LedgerAccount.AccountOpened(currency, initialCents, occurredAt) =>
        session.withConnection { conn =>
          val ps = conn.prepareStatement(
            """INSERT INTO ledger_account_view (account_id, currency, balance_cents, updated_at)
              |VALUES (?, ?, ?, ?)
              |ON CONFLICT (account_id) DO UPDATE
              |SET balance_cents = EXCLUDED.balance_cents, updated_at = EXCLUDED.updated_at
              |""".stripMargin
          )
          ps.setString(1, accountId)
          ps.setString(2, currency)
          ps.setLong(3, initialCents)
          ps.setLong(4, occurredAt.toEpochMilli)
          ps.executeUpdate()
          ps.close()
        }

      case LedgerAccount.Debited(_, amountCents, occurredAt) =>
        updateBalance(session, accountId, -amountCents, occurredAt.toEpochMilli)

      case LedgerAccount.FeeCharged(_, feeCents, occurredAt) =>
        updateBalance(session, accountId, -feeCents, occurredAt.toEpochMilli)

  private def updateBalance(
      session: MyJdbcSession,
      accountId: String,
      deltaCents: Long,
      ts: Long
  ): Unit =
    session.withConnection { conn =>
      val ps = conn.prepareStatement(
        """UPDATE ledger_account_view
          |   SET balance_cents = balance_cents + ?, updated_at = ?
          | WHERE account_id = ?
          |""".stripMargin
      )
      ps.setLong(1, deltaCents)
      ps.setLong(2, ts)
      ps.setString(3, accountId)
      ps.executeUpdate()
      ps.close()
    }

object LedgerProjectionBootstrap:

  def init(system: ActorSystem[?], sessionFactory: () => MyJdbcSession): Unit =
    // 利用 ShardedDaemonProcess 在集群所有节点间均匀常驻 16 个 Projection 守护进程
    ShardedDaemonProcess(system).init(
      name = "ledger-read-model-projection",
      numberOfInstances = LedgerAccount.NumberOfTagSlices,
      behaviorFactory = sliceIndex =>
        val tag = s"ledger-account-$sliceIndex"
        val sourceProvider: SourceProvider[Offset, EventEnvelope[LedgerAccount.Event]] =
          EventSourcedProvider.eventsByTag[LedgerAccount.Event](
            system = system,
            readJournalPluginId = JdbcReadJournal.Identifier,
            tag = tag
          )

        val projection: ExactlyOnceProjection[Offset, EventEnvelope[LedgerAccount.Event]] =
          JdbcProjection
            .exactlyOnce(
              projectionId = ProjectionId("LedgerReadModel", tag),
              sourceProvider = sourceProvider,
              sessionFactory = sessionFactory,
              handler = () => new LedgerReadModelHandler
            )
            // 读库抖动时自动指数退避重试，绝不让投影静默死亡
            .withRestartBackoff(minBackoff = 1.second, maxBackoff = 30.seconds, randomFactor = 0.2)

        ProjectionBehavior(projection),
      stopMessage = ProjectionBehavior.Stop
    )
```

### 6.5 写后即读（Read-Your-Own-Writes）与最终一致性延迟治理

引入 CQRS 之后，写侧落盘成功与读侧视图可见之间必然存在几十到几百毫秒的最终一致性窗口（Eventual Consistency Lag）。如果用户刚点完“提交订单”，页面立刻跳转到“我的订单列表”却刷不出来，体验就会出问题。工程上通常用三种组合拳优雅化解：

1. **写响应携带最新实体摘要（最常用）**：在 `Effect.persist(...).thenReply(replyTo)(updated => updated.toSummary)` 中直接把最新状态返回给前端，前端利用返回值直接乐观渲染详情页或局部插入列表，根本不需要立刻回头查读库；
2. **针对单实体详情直连写侧**：点开某个订单的详情页（已知 `orderId`）时，直接向写侧 `ClusterSharding.entityRefFor(OrderTypeKey, orderId)` 发 `GetSummary`——写侧实体常驻内存，**零 DB IO 且 100% 强一致**；只有跨实体搜索、分页列表和聚合报表才走读库；
3. **单调序列号屏障（Sequence Barrier）**：极少数强校验场景，写接口返回最新 `sequenceNr`，前端或网关把该版本号带给读接口，若读库中该实体的 `last_seq_nr < expectedSeqNr`，则短轮询等待 50ms 再读。

---

## 7 生产避坑手册与底层插件配置调优

下面这 7 条都是真实线上故障用血汗换来的避坑清单，以及一份可直接抄作业的生产级 HOCON 模板。

### 7.1 Pekko Persistence 生产避坑 Top 7

1. **严禁在 `EventHandler` 内调用任何非确定性 API**：`Instant.now()`、`System.currentTimeMillis()`、`UUID.randomUUID()`、`ThreadLocalRandom` 必须全部收口在 `CommandHandler` 中生成并写入 `Event` 字段；同时在单元测试中务必开启 `PersistenceTestKit` 或在开发期设置 `pekko.persistence.typed.recovery-event-timeout` 做“写入 → 强制重启实体 → 断言 State 字节级等价”的回归校验。
2. **JDBC 插件必须严格隔离阻塞线程池**：`pekko-persistence-jdbc` 底层执行阻塞式 JDBC 调用，如果未指定专用阻塞 Dispatcher，一旦数据库出现慢查询，会瞬间占满默认 `ForkJoinPool` 进而**饿死 Cluster 心跳线程导致节点被 SBR 误杀**！如果技术栈允许，PostgreSQL/MySQL 生产新项目优先直接采用全异步非阻塞的 **`pekko-persistence-r2dbc`**。
3. **`event_journal` 索引缺失与单表膨胀**：随着事件表突破上亿行，`SELECT ... WHERE tags LIKE '%slice-1%' ORDER BY ordering` 如果缺少合适的组合索引或 PostgreSQL GIN/表达式索引，查询计划会退化成全表扫描。生产必须：
   - 核对官方插件最新 DDL（特别确认 `event_tag` 拆分表或 R2DBC `slice` 分区索引）；
   - 按 `ordering` 或时间戳做数据库原生分区表（Partitioning），避免单表 B-Tree 深度过大拖垮写盘 P99。
4. **单条事件严禁塞入超大 Payload（> 100 KB）**：不要把整张高清图片、几 MB 的 PDF 或整份大 JSON 快照塞进 `Event`！大对象应先上传至 S3 / OSS，只在 `Event` 中持久化其不可变对象 Key 与 SHA-256 校验和。
5. **开启 `Passivation` 控制常驻实体堆内存上限**：千万不要以为用了 Persistence 就可以无限保留激活实体。必须配合 Cluster Sharding 配置合理的 `passivate-idle-entity-after`（例如 `15m ~ 30m`）或新版的 `active-entity-limit`（LRU 淘汰上限），把不活跃实体及时踢出 JVM 堆，让热点实体独享内存与缓存局部性。
6. **避免盲目对每个实体都上 Event Sourcing**：像定时心跳记录、爬虫抓取进度、实时指标计数器这类没有历史回溯价值的高频变更实体，果断使用 `DurableStateBehavior` 或直接用内存中 CRDT / 周期刷盘，避免制造海量无用事件垃圾。
7. **警惕大批量恢复触发数据库连接池打满**：合理控制 `pekko.persistence.max-concurrent-recoveries`（通常设为 JDBC/R2DBC 连接池大小的 `40% ~ 60%`），给正常在线写请求永远留出充裕的数据库连接余量！

### 7.2 生产级 Persistence & Projection 核心 HOCON 配置模板

```hocon
pekko {
  persistence {
    # 生产推荐使用 R2DBC (非阻塞) 或 JDBC + 独立阻塞池
    journal.plugin = "jdbc-journal"
    snapshot-store.plugin = "jdbc-snapshot-store"
    state.plugin = "jdbc-durable-state-store"

    # 限制同时执行崩溃恢复的实体并发数，保护 DB 连接池不被节点故障迁移打穿
    max-concurrent-recoveries = 32

    typed {
      # 持久化期间单实体自动暂存的最大并发命令数
      stash-capacity = 4096
      stash-overflow-strategy = "fail"
      # 防护超慢回放卡死启动流程
      recovery-event-timeout = 30s
    }
  }
}

# 专用阻塞 I/O 线程池：与默认 default-dispatcher 和 cluster internal-dispatcher 物理隔离
persistence-blocking-dispatcher {
  type = Dispatcher
  executor = "thread-pool-executor"
  thread-pool-executor {
    # 线程数略小于或等于 HikariCP 最大连接数，避免多余线程无意义等待连接
    fixed-pool-size = 32
  }
  throughput = 1
}

pekko-persistence-jdbc {
  shared-databases {
    slick {
      profile = "slick.jdbc.PostgresProfile$"
      db {
        url = "jdbc:postgresql://pg-primary:5432/pekko_prod?reWriteBatchedInserts=true"
        user = ${?PEKKO_DB_USER}
        password = ${?PEKKO_DB_PASSWORD}
        driver = "org.postgresql.Driver"
        numThreads = 32
        maxConnections = 32
        minConnections = 16
        connectionTimeout = 5000
      }
    }
  }
}

jdbc-journal {
  use-shared-db = "slick"
  plugin-dispatcher = "persistence-blocking-dispatcher"
}

jdbc-snapshot-store {
  use-shared-db = "slick"
  plugin-dispatcher = "persistence-blocking-dispatcher"
}

jdbc-durable-state-store {
  use-shared-db = "slick"
  plugin-dispatcher = "persistence-blocking-dispatcher"
}

jdbc-read-journal {
  use-shared-db = "slick"
  refresh-interval = "500ms"
  max-buffer-size = "500"
  # 开启事务提交乱序间隙检测，防止并发事务导致的 eventsByTag 漏事件
  add-shutdown-hook = true
}
```

---

## 小结与收官预告

到这里，我们已经把分布式有状态系统的存储内核彻底打通：
- 当业务需要**严格审计、时间旅行与完整 CQRS 事件流**时，用 `EventSourcedBehavior` 配合 `RetentionCriteria`、`EventAdapter` 与同库事务 `Pekko Projection` 构建闭环；
- 当业务只需要**高频原地推进最新状态与 $O(1)$ 极速恢复**时，果断切换 `DurableStateBehavior`，以 1/10 的写放大换来极致稳定的性能；
- 无论走哪条路线，内核级的 `InternalStash` 线性化、唯一序列号/乐观锁防双写以及 `PersistFailure` 退避重启监管，共同铸就了分布式 Actor 永不撕裂的一致性底线。

在系列的最终篇[第八篇：Pekko Streams、Pekko HTTP 与生产可观测调优全景](08-streams-http-and-production-tuning.md)中，我们将补上响应式架构的最后两块拼图——深入剖析遵循 Reactive Streams 标准的**动态推拉背压引擎**、算子融合与 `StreamRefs` 跨节点背压流、全栈流式 **Pekko HTTP**，并交付一份可以直接用于上线前压测与故障排查的**生产调优全景清单**。
