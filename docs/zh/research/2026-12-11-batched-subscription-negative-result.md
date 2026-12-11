# 批量化订阅：已实现、未有效（2026-12-11 22:40）

## 做了什么

`SharedMySQLCapture.subscribeBatch` + reconciler 一页一次调用：共享一次 owner 校验、一次 checkpoint 读取、一次源连接与 schema 查找，只把「锚点行 + `SUBSCRIBE` marker」留在每表。

修过一次锁粒度：最初把 `commandLock` 按整页持有，而这个锁正是「marker 的事务 END ↔ 订阅下界 B」的绑定点，结果整页期间读者被封死——实机 `2,403` 个任务在流式，`190` 个订阅登记排队，`STREAMING` 计数一分钟不动。改成按表持锁后恢复推进。

## 结果：没有变快，反而略慢

| 配置 | 稳态速率 |
|---|---|
| 修复前基线 | 30 张/分钟 |
| `floor9`（未批量化） | **~65–70 张/分钟** |
| `batch13`（已批量化） | **~13–23 张/分钟** |

`batch13` 的订阅登记 45 秒只涨 10 行（约 13/分钟），页面依旧报 `reconcile appears wedged runningForMs=60000`。已回滚到 `floor9`。

## 为什么没效果

共享的三项（checkpoint、源连接、一次 owner 校验）原本只占每表成本的一小部分；页面时间主要花在**每表仍然存在的两件事**上：

1. `store.schema(table)`：每表一次连接 + 两条查询（`pekko_capture_schemas` + schema 版本帧）；
2. `store.registerAnchored` + `writeMarker`：每表两次事务。

也就是说，一页 256 个候选仍然是 256 ×（1 次 schema 往返 + 2 次事务写）。要真正提速，需要把这三件事也批掉：

- schema：一次 `IN (...)` 查回整页的 schema 行，再按需批量取版本帧；
- 锚点与 marker：整页一个事务，共享同一个 `B`（marker 的语义是「这条事务的 END 之前」，整页共用一个边界是自洽的），但需要 reader 端支持「一条 marker 覆盖多个订阅」。

后者是协议级改动，不是这次能做对的量级。

## 结论

- 空域自举已修复且验证（500/500）；
- 1 万张的稳态上限仍是 ~65/分钟（2.3 小时），这次批量化没有改变它；
- 真要「分钟级」，得动 marker 覆盖语义（一条控制事务对应多个订阅），并以 reader 与 ack 链的配套改动为前提。
