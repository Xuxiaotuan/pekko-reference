# Apache Pekko 实战（四）：Pekko Persistence 状态持久化演进——从 `EventSourcedBehavior` 到 `DurableStateBehavior`

作者：xuyinyin
[教材目录](README.md) · [第一篇：Typed Actor 范式](01-pekko-typed-actor-paradigm.md) · [第二篇：Cluster 与 DData CRDT](02-pekko-cluster-ddata-coordination.md) · [第三篇：Cluster Sharding 万级治理](03-pekko-cluster-sharding-scale.md) · [第四篇：Persistence 持久化演进](04-pekko-persistence-event-to-durable.md) · [第五篇：Streams、Artery 与测试](05-pekko-streams-artery-testing.md)

当一个 Sharded Actor 被 `Passivate` 钝化或所在 Pod 被重启、随后在另一台节点上复活时，它必须恢复之前的精确状态。**Pekko Persistence** 提供了两条截然不同的持久化路线：
- **事件溯源（`EventSourcedBehavior`）**：不直接覆盖状态，而是把每次变更作为不可变事件追加进 `event_journal`，重启时先加载最近快照再重放后续事件；
- **持久状态（`DurableStateBehavior`，Pekko 1.1 一等公民）**：每个实体只维护一张 `durable_state` 表的**单行最新状态**，每次持久化做一次带 `revision` 乐观锁的原地 `UPDATE`（UPSERT）。

本仓同时实现了这两套生产级后端（[`BootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala) 与 [`DurableStateBootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala)，通过 [`CdcV2FeatureFlags.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcV2FeatureFlags.scala) 一键切换）。这一篇不仅教你两者怎么写，更把我们在生产里踩穿的 **快照清理、改包名反序列化崩盘、同 `persistenceId` 双写者泄漏与双读平滑迁移** 一次性摊开。

---

## 1 `EventSourcedBehavior` 实战：四要素与快照裁剪

写一个生产级 `EventSourcedBehavior` 需要配齐四个要素：`persistenceId`、`emptyState`、`commandHandler`（决定要持久化什么事件）与 `eventHandler`（纯函数把事件折叠到状态里）：

```mermaid
flowchart LR
    CMD["外部 Command<br/>Write(expectedRev, nextState)"] --> CH["commandHandler(state, cmd)<br/>校验 revision CAS & 状态迁移合法性"]
    CH -->|"合法"| EFF["Effect.persist(Advanced(nextState))"]
    EFF --> DB[("event_journal + snapshot")]
    DB -->|"写盘成功回调"| EH["eventHandler(state, event)<br/>纯函数折叠出新 State"]
    EH --> REP[".thenReply(replyTo)(Result(true, newState))"]
    CH -->|"revision 冲突 / 非法迁移"| REJ["Effect.reply(replyTo)(Result(false, state))"]
```

看 [`BootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala) 里的生产级配置——**新手最常忘掉的就是 `RetentionCriteria`**：

```scala
// BootstrapJournal.scala —— 必须配置快照与历史事件裁剪，否则数月后单实体冷唤醒要重放百万条事件！
EventSourcedBehavior[Command, Event, BootstrapProgress](
  persistenceId = PersistenceId.ofUniqueId("bootstrap-v1-" + id),
  emptyState = BootstrapProgress(),
  commandHandler = ...,
  eventHandler = (state, event) => event match {
    case Advanced(next) => next
  }
)
  .withRetention(
    RetentionCriteria
      .snapshotEvery(numberOfEvents = 100, keepNSnapshots = 2)
      .withDeleteEventsOnSnapshot
  )
```

**为什么要配 `snapshotEvery(100, keepNSnapshots = 2).withDeleteEventsOnSnapshot`？**
1. 如果不打快照，常驻跑 3 个月后某张表提交了 50 万次进度，下次钝化再唤醒要从 `event_journal` 查出 50 万行事件重放，冷启动直接超时；
2. 配置每 100 条打一次快照并自动删除旧事件后，冷唤醒永远只需 **1 次快照查询 + 最多 99 条增量事件**，且保留最新 2 个快照兜底崩溃回滚。

---

## 2 演进到 Pekko 1.1 `DurableStateBehavior`：为什么有时不需要事件溯源？

当表规模来到 `10,000` 张时，我们发现了一个反直觉的事实：**同步进度 `BootstrapProgress` 本质上是“最新游标快照”，业务上根本不需要回溯“3 天前第 14,203 批的中间游标历史”**！

用 `EventSourcedBehavior` 存这种纯最新状态，在万表规模下会付出三笔没必要的代价：
- `event_journal` 不断追加、每 100 次又写 `snapshot` + 批量 `DELETE` 旧事件，产生大量 InnoDB 碎片与写放大；
- 冷唤醒要先查 `snapshot` 表再扫 `event_journal` 表，至少 2 次 SQL 往返；
- 状态表行数随运行时间震荡膨胀（`10,000 × 100 = 1,000,000` 行）。

改用 Pekko 1.1 **`DurableStateBehavior`**（[`DurableStateBootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala)）后，整张 `durable_state` 表变成了极简的 **10,000 张表 = 永远只有 10,000 行**：

```scala
// DurableStateBootstrapJournal.scala —— Pekko 1.1 单行版本覆盖 + 原生 revision CAS + 惰性双读迁移
DurableStateBehavior[BootstrapJournal.Command, BootstrapProgress](
  persistenceId = PersistenceId.ofUniqueId("bootstrap-ds-v2-" + id),
  emptyState = BootstrapProgress(),
  commandHandler = { (rawState, cmd) =>
    // 首次读取时若 revision == 0，可选通过 legacyLoader 从旧 event_journal 惰性迁入一次！
    val s =
      if (rawState.revision == 0L) legacyLoader.flatMap(_()).filter(_.revision > 0L).getOrElse(rawState)
      else rawState
    cmd match {
      case BootstrapJournal.Read(r) =>
        if (rawState.revision == 0L && s.revision > 0L) Effect.persist(s).thenReply(r)(identity)
        else Effect.reply(r)(s)

      case BootstrapJournal.Write(expected, next, r) if validTransition(s, expected, next) =>
        // 单行 UPDATE durable_state SET state_payload=?, revision=revision+1 WHERE persistence_id=? AND revision=?
        Effect.persist(next).thenReply(r)(persisted => BootstrapJournal.Result(true, persisted))
      ...
    }
  }
)
```

### `EventSourcedBehavior` vs `DurableStateBehavior` 实战选型表

| 维度 | `EventSourcedBehavior` | `DurableStateBehavior` |
| --- | --- | --- |
| **适用领域模型** | 需要完整审计历史、事后重放派生新投影（如订单账务、金融流水） | 只需最新权威状态（如任务游标、设备影子、配置实体） |
| **数据库表体积** | 随事件流追加 + 定期快照删除震荡 | **恒定 $O(\text{实体数})$**（万实体永远 1 万行） |
| **冷唤醒恢复耗时** | 1 次 Snapshot 查询 + $0 \sim N$ 条 Event 重放 | **$O(1)$ 单行主键点查** |
| **脑裂写冲突防护** | `sequence_number` 唯一键冲突 | `revision` 乐观锁 CAS（配合 [`MonotonicRevisionFence.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/MonotonicRevisionFence.scala)） |

---

## 3 生产三大血泪红线（官方文档不会大声告诉你的坑）

### 红线一：同一个 `persistenceId`，全集群任何时刻绝不允许有两个存活 Actor！
这是 Pekko Persistence 最致命的规则。早期我们在全量阶段（`BootstrapRunner`）和流式阶段（`TableCdcGraph`）分别 `spawn` 了指向同一个 `persistenceId` 的 `BootstrapJournal` Actor——如果全量阶段退出时漏掉停掉前任 Actor，两个 Actor 各自在内存里缓存了不同的 `sequenceNr`，下一秒立刻撞出主键冲突或把进度静默覆盖倒退！

**解法**（见 [`CdcBootstrapKernel.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala)）：
- 严格遵守单写者交接：全量结束前在 `finally` 块里显式发 `BootstrapJournal.Stop` 并等待退出，才允许流式阶段挂载同一个 `persistenceId`；
- 并在集群内通过 `ClusterSharding` 或 `JournalGuardian` 按 `entityId` 统一托管持久化 Actor。

### 红线二：重构包名/类名是“存储兼容性核弹”！
当你给一个 `Event` 或 `State` 类执行了 IDE 的 `Refactor -> Move Package`（例如把 `cn.xuyinyin.cdc.bootstrap.BootstrapJournal$Advanced` 挪到 `cn.xuyinyin.cdc.journal.BootstrapJournal$Advanced`），**代码编译全绿、单元测试全绿——但一发布到生产环境，重启读取历史 `event_journal` 里的旧数据时，Jackson CBOR 序列化器按旧 `event_ser_manifest` 类名反射加载当场报 `ClassNotFoundException` 瘫痪！**

**工程规范**：
1. 持久化事件与状态类的**包名、类名、字段名属于持久化存储协议**，不要随意重命名；
2. 若必须演进，要么配置显式 `JacksonMigration` 做版本升级，要么像本仓 [`BootstrapProtocol.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapProtocol.scala) 一样在协议层显式校验 `event_ser_manifest` 并在切换存储形态时提供 `legacyLoader` 惰性双读迁移。

### 红线三：如何证明“持久化收据”确实出自本进程真实落盘？
在 [`BootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala#L126-L167) 和 [`DurableStateBootstrapJournal.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala#L44-L58) 中，有一个很精巧的 Scala 能力令牌技巧：把收据类构造函数设为 `private[BootstrapJournal]`，并用 `WeakHashMap` 记录本 Actor 真实持久化后签发的实例引用——防止外部代码伪造一个假的 `PersistedProgress` 骗过下游水位校验！

---

## 4 动手实验：用 `PersistenceTestKit` 零数据库跑通持久化测试

Pekko 提供了极其好用的内存版 **`PersistenceTestKit` / `PersistenceTestKitPlugin`**，不用启动 MySQL 就能完整测试事件落盘、重启恢复、并发 CAS 冲突与惰性迁移：

```bash
# 1. 运行 DurableStateBehavior 单行 revision CAS、重启恢复与 legacyLoader 惰性双读迁移测试
sbt "pekko-cdc-common/testOnly cn.xuyinyin.magic.cdc.journal.DurableStateBootstrapJournalSpec"

# 2. 运行 EventSourced 写拒绝分类与不变量测试
sbt "pekko-cdc-common/testOnly cn.xuyinyin.magic.cdc.journal.BootstrapJournalWriteRejectionsSpec"
```

**思考练习**：打开 [`DurableStateBootstrapJournalSpec.scala`](../../../common/src/test/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournalSpec.scala)，看看测试用例是如何在内存里 `stop` 掉旧 Actor、再以相同 `persistenceId` `spawn` 一个新 Actor 来精准验证“崩溃重启后状态与 `revision` 依然存在”的？

到这里，Actor、Cluster、Sharding、Persistence 四大支柱已经全部打通。最后一片拼图——高吞吐流处理（**Pekko Streams**）、需求拉取（**WorkPulling**）、跨节点流传输（**StreamRefs**）与极致性能的 **Artery 定制 `ByteBufferSerializer`**——见[第五篇：Pekko Streams、Artery 定制零拷贝协议与工程测试体系](05-pekko-streams-artery-testing.md)。
