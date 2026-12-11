# 批量 marker：已实现并在实机生效，但瓶颈转移到投影（2026-12-11 23:07）

## 实现（`cfad393`）

| 部件 | 内容 |
|---|---|
| `BatchMarker` | 页内订阅列表的 JSON 编解码 + 稳定 batch id（重写幂等） |
| `CaptureSubscriptionStore.bindBatch` | **一个事务**绑定整页到同一 `B`，每订阅各自追加 BARRIER 帧；重放时保留已持久化的 `B` |
| 路由器 | 新增 `SUBSCRIBE_BATCH` 动作：逐项校验锚点行，END 时调用 `bindBatch`，把 N 个 seq 全部计入 ack 覆盖 |
| 控制面 | 所有锚点行提交**之后**写**一条**批量 marker；开关 `cdc.capture.subscribe-batch` / `CDC_SUBSCRIBE_BATCH`，默认关闭 |
| 测试 | `BindBatchSpec` 3 项（原子绑定、重放幂等、批次中一条非法时整批回滚）+ capture 132 项，全绿 |

## 实机验证：绑定成功，但任务数没跟上

开关打开后：

| 指标 | 数值 |
|---|---|
| 订阅 store 中 `CAPTURE_READY` | **2,846**（批量 marker 确实把整页绑上了） |
| 控制投影 `pekko_cdc_capture_subscription_v1` 中 `CAPTURE_READY` | 256 → 512（**每分钟 256**） |
| 任务 `STREAMING` | 2,596（基本不动） |

也就是说：**`B` 封界这一层成功了**（短时间从 2,630 涨到 2,846），但流水线的下一段——把订阅状态投影到控制表、再唤醒任务——仍然是**一页 256 个、每分钟一页**。批量 marker 把第一段提速了，瓶颈整体后移。

## 现状

- 开关已关闭（`CDC_SUBSCRIBE_BATCH=false`），回到逐表 marker 的已验证配置；
- 已用批量 marker 绑定的 2,846 条订阅不会重做（它们有 `B`），后续 7,404 条按逐表方式继续；
- 投影会以约 256/分钟把这 2,846 条逐步投影出去。

## 下一步（明确）

1. **把投影也批量化**：`publishSubscription` 目前逐条写控制表；应改为一条多行 upsert（与 `CdcTaskStore` 冷启动投影同款）。
2. 两项都批量化之后，再开 `CDC_SUBSCRIBE_BATCH` 做端到端测量——那时才有资格谈「分钟级 1 万张」。
3. 开关重新打开前，必须确认滚动升级顺序：旧读端对未知动作是硬 `require`。
