# 设计：一条控制事务覆盖整页订阅（2026-12-11）

> 状态：**设计稿，未实现**。这篇文档只确定语义、约束与落地顺序，不改代码。
> 触发原因见 [batched-subscription-negative-result.md](2026-12-11-batched-subscription-negative-result.md)：把 owner 校验、checkpoint、源连接共享之后，激活速率没有提高，因为每表仍要付「一次 schema 往返 + 两次事务写」。

## 1. 现状：marker 为什么必须一表一条

订阅的建立靠源库控制表里的一行 marker（`operation_id / action / table_name / generation`）。读端在**这条 marker 所在事务的 `END`** 处才封下界：

```scala
// SharedCaptureCallbackRouter.processTransactionMetadata
require(value.getInt64("event_count") == 1L, "control marker requires its own transaction")
…
store.bind(marker.id, marker.point, cursorValue(record), stop)
store.barrierSequence(marker.id, action == "STOP")
```

三个硬约束：

1. **`event_count == 1`**：一条控制事务只允许一个行事件。多行 INSERT 会变成多个事件，直接违约。
2. **`B` 的唯一性**：订阅的下界 `B` 就是「marker 事务 END」那个位点，一表一条才有一表一个 `B`。
3. **barrier 顺序**：`barrierSequence` 产出的是该订阅自己的 barrier 帧，进 `callback.references`，参与 ack 链覆盖。

所以「一页一条 marker」不是写法问题，是**这三条都要重新定义**。

## 2. 目标语义

> 页内所有订阅共享同一个下界 `B = 批量 marker 事务的 END 位点`。

这在语义上是自洽的：它们在同一时刻登记、从同一位置开始读，不存在「谁先谁后」的问题——今天的实现里，同一页的 256 条 marker 本来就落在相邻事务里，彼此位点只差毫秒。

## 3. 需要改的四处

### 3.1 控制表：新增 `SUBSCRIBE_BATCH`

一行承载整页订阅，必须仍是**单行**（满足 `event_count == 1`）：

```text
operation_id  = batch id（content hash，保证幂等）
action        = 'SUBSCRIBE_BATCH'
table_name    = '\_batch'（占位，不参与路由）
generation    = JSON: [{"id":"...","table":"...","generation":"..."}, ...]
```

`generation` 是 `VARCHAR(128)`，装不下 256 条。两种选择：

| 方案 | 改动 | 风险 |
|---|---|---|
| A. `generation` 改成 `TEXT` | 一次 `ALTER TABLE`，控制表很小 | 旧读端 `getString` 仍可读，兼容性好 |
| B. 新建 `pekko_capture_control_batch(operation_id, payload)` | 多一张表、多一次读 | 读端要 JOIN 或二次查，破坏「单事件」的原子性 |

**建议 A**：控制表只有几百行，`ALTER` 成本可忽略；payload 用 JSON 数组，页大小 256 × ~120 字节 ≈ 30 KB，`TEXT` 足够。

### 3.2 读端：`END` 时批量绑定

`processTransactionMetadata` 增加分支：

```scala
case "SUBSCRIBE_BATCH" =>
  val items = parse(marker.generation)                      // Vector[(id, table, generation)]
  val seqs  = store.bindBatch(items, marker.point, cursor)   // 一个事务，全成或全败
  seqs.foreach(callback.references.add)
  seqs.foreach(store.barrierSequence(_, stop = false))
```

关键点：

- **`bindBatch` 必须是一个事务**。今天 `bind` 逐条提交；批量版要么全绑定、要么一条都不绑定，否则会出现「marker 已消费、部分订阅没有 `B`」的半状态——这种订阅永远进不了 `CAPTURE_READY`，且没有 marker 可以重放。
- **幂等**：重放时若发现 `B` 已存在且与本次游标一致，视为已绑定并返回既有 seq（今天的 `bind` 对「barrier changed」是抛异常后忽略，批量版要保持同样的可重放性）。
- **单条订阅的失败不能升级为 capture 级失败**：今天的注释写得很清楚——共享 binlog 连接服务于整个实例。批量版应当把整批标记为需要重试（回滚事务），而不是让读者崩掉。

### 3.3 控制面：整页一次写

`SharedMySQLCapture.subscribeBatch` 现在每表写一条 marker，改成：

1. 一次性写锚点行（`registerAnchored` 已是单表事务，可改为多行 INSERT，但**必须仍是每表一行**——锚点行不是 marker，不受 `event_count` 约束）；
2. 所有锚点提交后，写**一条** `SUBSCRIBE_BATCH`；
3. 记录 batch id → ids 的对应，供排查。

顺序不能反：读端 `store.subscription(marker.id)` 必须能找到意图行，否则今天的代码会抛 `marker without intent`。

### 3.4 兼容与滚动升级（最容易出事的一处）

旧读端的动作白名单是硬编码的：

```scala
require(Set("SUBSCRIBE", "STOP", "LOW", "HIGH", "F", "WAKE", "HEARTBEAT", "V_BEGIN", "V_END").contains(action),
  "unknown control action")
```

**滚动升级期间，如果新控制面写了 `SUBSCRIBE_BATCH` 而旧读端还在跑，旧读端会抛异常并让该回调失败。** 所以顺序只能是：

1. 先发布**只读兼容**的 capture（白名单加 `SUBSCRIBE_BATCH`，但**不写**）；
2. 确认所有副本都是新版本；
3. 再用配置开关打开「批量写」。

配置项：`cdc.capture.subscribe-batch.enabled = false`（默认关闭）。开关打开前，行为与今天完全一致。

## 4. 测试计划

| 层 | 用例 |
|---|---|
| `MySQLCaptureStore` | `bindBatch` 全部成功；中途一条已存在且 `B` 一致时幂等；一条 `B` 冲突时整批回滚，无半状态 |
| `SharedCaptureCallbackRouter` | `SUBSCRIBE_BATCH` 的 END 为 N 条订阅绑定同一游标；重放同一条 marker 不重复记账；`event_count != 1` 仍然拒绝 |
| `SharedMySQLCapture.subscribeBatch` | 锚点行先提交、marker 后写；写 marker 失败时锚点行仍存在（下次 tick 重试不会撞 `TABLE_ALREADY_SUBSCRIBED`） |
| 实机 | 500 张表：开关关/开的速率对比；1 万张：稳态速率与旧值对比；kill 一个 capture 副本在页中途，确认没有订阅卡在「无 `B`」 |

## 5. 我为什么建议单独一轮做

- 它改的是 **`B` 的定义**（一表一个 → 一页一个共享），任何一处错都会表现为「静默少读一段」，而不是报错；
- 滚动升级有明确的「先读后写」顺序要求，做错会让 capture 在升级窗口内拒绝所有订阅；
- 今天已经证明：**批量化的收益必须由 marker 语义带来**，共享连接和 checkpoint 只能省掉零头。

在动它之前，最好先把 `bindBatch` 与读端的批量分支写好单测、在 H2 上跑通，再谈上集群。
