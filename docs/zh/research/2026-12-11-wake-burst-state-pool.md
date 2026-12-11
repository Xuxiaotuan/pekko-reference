# 2026-12-11 万表激活为什么慢：唤醒风暴打穿状态连接池

## 结论先说

慢的不是 Actor，是**唤醒**。

单张空表的 bootstrap 本体是快的（`SNAPSHOT_MARK` 里 `REGISTERED` 的 p50 = 0 ms、`B_READY` 的 p50 = 124 ms）。
真正把 1 万张表卡死的是这段日志：

```
ShardedTaskActivator reconciled candidates=3025 routed=3025 pendingSubscriptionWork=3894
```

激活器的每一次 pass 都把**全部 3,025 张**可唤醒表一次性叫醒。每张表醒来第一件事是去拿一条 state 连接；
而单 Pod 的 state 池只有 6 条。于是同一瞬间 3,025 个 `TableActor` 排队抢 6 条连接：

```
WARN TableActor scheduling transient self-heal retry=1/8 in 1s
  code=transient_infrastructure
  reason=SQLTransientConnectionException: cdc-runtime-state-... Connection is not available,
         request timed out after 15000ms
```

每轮 15 秒超时、1 秒后重试，重试又撞同一堵墙。表在 `transient_infrastructure` 里打转，永远走不到 `SCANNING`。

## 现场观测（修复前）

节点 `xjw`，4 个 worker Pod 全部 `1/1 Running`，capture `maxActiveSteps=32`。

```
23:55:50 stream=2825 queued=7175
23:56:20 stream=2825 queued=7175
23:56:50 stream=2825 queued=7175
23:57:20 stream=2825 queued=7175
23:57:51 stream=2825 queued=7175
23:58:21 stream=2825 queued=7175
23:58:51 stream=2825 queued=7175
23:59:21 stream=2825 queued=7175
```

**7 分 30 秒，激活 0 张。** 同期 `routed=3025`、`phase transition QUEUED -> SCANNING` 只有个位数。
旧 Pod 上 `Connection is not available` 各 59 / 62 次，新 Pod 上 0 次——差别只在有没有在跑旧的激活器。

这条也解释了之前几天的"逐级衰减"：不是表越多越慢的排队曲线，而是唤醒批次越大、连接池越彻底被打穿，
成功数就越接近 0。表数量少的时候（几百张）碰撞概率低，看起来"还能跑"。

## 三处改动

1. **唤醒分批 + 轮转**（`WakeOrder.next`，`WakeBudgetPerPass = 32`）：
   每 pass 只叫醒 32 张，并从上一次的游标之后继续，一圈覆盖全量，不会有表被固定前缀饿死。
2. **reconcile tick 30 s → 1 s**：pass 本来就有 `ActivatorSweepGate` 单飞保护，慢 pass 不会重叠；
   原来的 30 秒只是把吞吐压到 `batch/30s`。
3. **state 池 6 → 12**（`CdcJdbcConnections.state`）：6 条低于流水线自己配置的并发度
   （`snapshot-steps + tail-steps = 32`），是唤醒风暴变成排队的直接原因。

## 修复后（同一批 7,175 张表）

激活器日志变成：

```
ShardedTaskActivator reconciled candidates=2834 routed=32 pendingSubscriptionWork=3905
```

速率：

<!-- RATE_TABLE -->

## 复现命令

```bash
# 激活器每 pass 唤醒多少张（修复前 3025，修复后 32）
kubectl -n bigdata-lab logs deploy/pekko-cdc-worker | grep "ShardedTaskActivator reconciled" | tail -3

# 池等待（修复后应为 0）
kubectl -n bigdata-lab logs deploy/pekko-cdc-worker | grep -c "Connection is not available"

# 进度
mysql ... -e 'SELECT SUM(phase="STREAMING"), SUM(phase="QUEUED") FROM pekko_cdc_tasks_v1
              WHERE table_name LIKE "coldx\_%"'
```

## 遗留

- `CdcPlatformLimits` 硬性要求 `snapshotSteps + tailSteps <= 32`。本轮用 16/16；`64/64` 会让 capture
  启动即 `IllegalArgumentException` 崩在 `CdcPlatformLimits.<init>`（已踩过，别直接改大）。
- 唤醒预算 32 是按 12 条连接估的。如果后续把池继续放大，预算要跟着放大，否则预算成为新的天花板。
