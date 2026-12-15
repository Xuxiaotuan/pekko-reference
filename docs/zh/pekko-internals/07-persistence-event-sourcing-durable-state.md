# Apache Pekko 原理与架构精讲（七）：Pekko Persistence 与 CQRS——Event Sourcing、Durable State 与 Projection

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

传统的 CRUD 应用把内存对象直接 `UPDATE` 写回数据库，每次更新都在原地抹掉历史，并发一高就得靠悲观行锁或分布式锁兜底。**Apache Pekko Persistence** 为有状态 Actor 提供了与集群分片无缝咬合的持久化引擎，支撑 **Event Sourcing（事件溯源）**、**Durable State（持久状态）** 以及 **CQRS（命令查询职责分离）** 整套现代架构范式。

这一篇从底层原理、插件表结构、序列化演进到读模型投影，系统讲透 Pekko Persistence。

---

## 1 两条持久化路线：`EventSourcedBehavior` vs `DurableStateBehavior`

在 Apache Pekko 1.1 中，持久化一个 Actor 状态有两条并列的一等公民路径：

```mermaid
flowchart TB
    subgraph ES["路线 A：EventSourcedBehavior (事件溯源)"]
        C1["Command"] --> CH1["commandHandler(state, cmd)"]
        CH1 -->|"Effect.persist(Event)"| J[("event_journal<br/>仅顺序追加 (persistence_id, seq_nr)")]
        J -->|"每 N 条定时"| SNAP[("snapshot 表")]
        J --> EH1["eventHandler(state, evt)<br/>纯函数折叠新 State"]
    end

    subgraph DS["路线 B：DurableStateBehavior (持久状态)"]
        C2["Command"] --> CH2["commandHandler(state, cmd)"]
        CH2 -->|"Effect.persist(newState)"| DST[("durable_state 表<br/>单行原地覆盖 + revision CAS")]
    end
```

### 1.1 `EventSourcedBehavior`（事件溯源）工作原理
- **写路径极快（纯追加）**：收到命令 → 校验业务不变量 → 产出不可变事实事件（如 `OrderPaid(amount = 100)`）→ 顺序 `INSERT` 进 `event_journal`（主键 `(persistence_id, sequence_number)`）→ 写盘确认后调用纯函数 `eventHandler(state, event)` 推进内存状态 → 回复发送方；
- **内部 Stash 防并发插队**：在 `Effect.persist` 等待数据库写盘返回期间，Pekko 会**自动暂存**到达该 Actor 邮箱的后续命令，等前一条事件彻底落盘且状态折叠完毕，才处理下一条命令——**保证状态与事件流绝对严格一致**！
- **恢复路径**：实体复活时，先加载最新一条 `Snapshot`（如 `seq = 500`），再重放 `event_journal` 中 `seq > 500` 的增量事件，精准还原崩溃前的内存状态。

### 1.2 `DurableStateBehavior`（持久状态）工作原理
不是每个业务都需要保存全部历史事件（比如：任务消费游标、物联网设备最新温湿度、在线配置实体）。
- **写路径（单行带版本覆盖）**：每次 `Effect.persist(nextState)` 直接执行单行 `UPDATE durable_state SET payload=?, revision=revision+1 WHERE persistence_id=? AND revision=?`；
- **恢复路径**：永远是 **$O(1)$ 单行主键点查**，无事件重放延迟、无 `event_journal` 行数膨胀、无快照与清理任务开销！

### 1.3 架构师选型对照表
| 维度 | `EventSourcedBehavior` | `DurableStateBehavior` |
| --- | --- | --- |
| **核心存储结构** | `event_journal`（追加多行）+ `snapshot` | `durable_state`（每实体恒定 1 行） |
| **审计追踪与时间旅行** | **原生自带**（可重放任意历史时刻状态） | 无（仅保留最新状态） |
| **CQRS 多读模型派生** | **极强**（事后新增 `Projection` 从头回放事件即可建新索引/ES） | 较弱（只能捕获最新状态变更流 `changesByTag`） |
| **存储与冷唤醒成本** | 需配置 `RetentionCriteria` 快照与旧事件清理 | 表体积恒定、冷唤醒 $O(1)$ 极快 |
| **典型场景** | 电商订单、金融账务、审批流、审计强合规系统 | 同步游标（如本仓 `DurableStateBootstrapJournal`）、设备影子、计数器 |

---

## 2 快照策略与存储插件（JDBC / Cassandra / R2DBC）

Pekko Persistence 采用彻底解耦的 **插件化存储 SPI**，同一份业务 Actor 代码只需换 HOCON 配置就能跑在不同后端上：
- **`pekko-persistence-jdbc`**：对接 MySQL / PostgreSQL / Oracle / H2（中小规模及已有关系型数据库团队最省心）；
- **`pekko-persistence-cassandra`**：对接 Apache Cassandra / ScyllaDB（十亿级事件超高写入吞吐首选）；
- **`pekko-persistence-r2dbc`**：基于纯响应式非阻塞驱动对接 PostgreSQL / YugabyteDB（零阻塞连接池，天然支持高效 `eventsBySlice` 投影）。

### 生产必须配置的 `RetentionCriteria`
对于 `EventSourcedBehavior`，绝不要让事件无限制增长：
```scala
.withRetention(
  RetentionCriteria
    .snapshotEvery(numberOfEvents = 100, keepNSnapshots = 2)
    .withDeleteEventsOnSnapshot // 打完快照后自动裁剪旧于最老保留快照的事件
)
```
> **警告**：如果你下游还有 `PersistenceQuery` / `Projection` 正在异步消费 `event_journal`，开启 `withDeleteEventsOnSnapshot` 时必须确保 `keepNSnapshots` 留足滞后消费窗口，或者把事件留作长期审计账本而不开启删除（仅靠快照加速恢复）。

---

## 3 序列化演进与 Schema Evolution（长期常驻系统的生死线）

持久化的事件一旦写进数据库，可能会在磁盘里躺上 **3 年甚至 5 年**。这期间你的业务代码必然会不断加字段、改字段名甚至重构包结构——如果处理不当，新版本上线读不出 2 年前的老事件，实体就会直接复活失败！

**三条铁律**：
1. **事件/状态必须使用带 Manifest 的二进制或结构化协议（Protobuf / Jackson CBOR）**，禁止裸类名隐式绑定；
2. **字段只增不删、新增字段必带默认值（`Option` / Protobuf optional）**：老版本事件反序列化到新类时自动填默认值；
3. **复杂结构演化用 `EventAdapter` 或 `JacksonMigration`**：
   - 在读路径挂载 `JacksonMigration`，根据写入时记录的 `currentVersion` 把 `v1` JSON 树原地转换为 `v2` 结构后再反序列化为最新 Scala `case class`；
   - **千万别直接改持久化类的包名或类名**，除非你在序列化器里保留了旧 `manifest -> 新 Class` 的显式映射！

---

## 4 完整的 CQRS 闭环：写模型（Cluster Sharding）+ 读模型（`Pekko Projection`）

Event Sourcing 有一个天然局限：每个实体按 `persistenceId` 孤立存储，你**没法直接在 `event_journal` 上执行 `SELECT * FROM orders WHERE buyer_id = 42 AND status = 'PAID' ORDER BY created_at DESC`**！

标准答案就是 **CQRS（Command Query Responsibility Segregation）**：

```mermaid
flowchart LR
    subgraph WRITE["写侧 (Command Side — 强一致)"]
        API1["POST /orders/pay"] --> SHARD["ClusterSharding<br/>OrderEntity (EventSourced)"]
        SHARD -->|"打标签 Tag: order-slice-3"| J[("event_journal")]
    end

    subgraph PROJ["异步投影层 (Pekko Projection + ShardedDaemonProcess)"]
        Q["PersistenceQuery<br/>eventsByTag / eventsBySlice"]
        H["ProjectionHandler<br/>(幂等更新读库 + 推进 Offset)"]
        J --> Q --> H
    end

    subgraph READ["读侧 (Query Side — 任意复杂查询)"]
        RDB[("MySQL 宽表 / Elasticsearch / ClickHouse")]
        API2["GET /orders?buyer=42"] --> RDB
    end

    H --> RDB
```

1. **写入时打标签（`.withTagger`）**：给每个实体事件按哈希打上固定数量的分片标签（如 `"order-0" .. "order-7"`）；
2. **后台多分区投影（`ShardedDaemonProcess` + `Pekko Projection`）**：全集群自动拉起 8 个常驻 Projection 进程，通过 `PersistenceQuery.eventsByTag("order-i", lastOffset)` 流式消费事件；
3. **精确一次写读库（Exactly-Once Projection）**：如果读库是 MySQL / PostgreSQL，**Pekko Projection JDBC** 可以在**同一个本地数据库事务**里同时更新业务查询宽表并推进 `pekko_projection_offset_store` 的偏移量——无需 XA 分布式事务即可实现读模型精确一次收敛！

---

## 小结

Pekko Persistence 把分布式系统最难缠的“并发写入 + 崩溃恢复 + 复杂查询”拆成了清晰的两半：
- **写侧**由 `Cluster Sharding + EventSourced / DurableState` 做到单实体零锁强一致；
- **读侧**由 `PersistenceQuery + Pekko Projection` 异步派生任意多套宽表、搜索引擎或数仓视图。

走到这里，还差最后一块高吞吐数据处理拼图——**Pekko Streams 动态背压流引擎、Pekko HTTP 以及完整的生产调优与监控清单**。见收官篇[第八篇：Pekko Streams、Pekko HTTP 与生产调优全景](08-streams-http-and-production-tuning.md)。
