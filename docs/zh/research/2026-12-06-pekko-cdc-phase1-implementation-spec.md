---
title: "Pekko CDC 第一阶段三大支柱（P1–P3）工程落地详细规范"
subtitle: "Phase 1 Implementation Blueprint: Dynamic 3-Tier QoS · Regex Auto-Route · SubSpanBatchPipeline"
author: Xuxiaotuan (xuyinyin)
created: 2026-12-06 21:38
updated: 2026-12-06 22:02
label: implementation-spec
tags: [CDC, Implementation-Plan, Token-Bucket, CRDT, Auto-Route, Schema-Provisioning, SubSpan, Pipeline]
baseline: "Xuxiaotuan/pekko-reference @ f571524"
---

# Pekko CDC 第一阶段三大支柱（P1–P3）工程落地详细规范

> **系列档案导航（Pekko CDC 研究与演进全集）**：
> - **核心学术论文**：[2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md](2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md)
> - **全景演进路线图（P1–P8）**：[2026-12-06-pekko-cdc-roadmap.md](2026-12-06-pekko-cdc-roadmap.md)
> - **工业主流四强横评**：[2026-12-06-pekko-cdc-industrial-engines-comparison.md](2026-12-06-pekko-cdc-industrial-engines-comparison.md)
> - **顶会论文与全网新锐深挖**：[2026-12-06-pekko-cdc-academic-and-frontier-survey.md](2026-12-06-pekko-cdc-academic-and-frontier-survey.md)
> - **第一阶段（P1–P3）落地设计详规（本文）**：待当前 K8s 压测收官后直接按本规范编码合入

---

## 一、已评审锁定的默认参数与四条工程红线

1. **已锁定的默认参数**：
   - **P1 动态 QoS 粒度**：同时支持 `"task:<taskId>"` $\to$ `"capture:<captureId>"` $\to$ `"global"` 三级无锁 CAS 令牌桶串联；
   - **P2 自动路由建表**：`autoCreateTarget = true`（自动按 MySQL $\leftrightarrow$ PostgreSQL 方言映射幂等执行 `CREATE TABLE IF NOT EXISTS` 并提任务入流）；
   - **P3 单表并发子通道**：`subSpanParallelism = 4`（跨批最大重叠窗口 `W = 4`）。
2. **四条工程红线**：
   - 零跨表/跨节点分布式 Barrier，严守 $T \prec J \prec L \prec D$ 恢复偏序格；
   - 捕获回调锁（`commandLock`）内零远端建表 DDL；
   - Pekko Stream 线程零 `Thread.sleep`（一律经 `org.apache.pekko.pattern.after` 非阻塞挂起）；
   - `common / capture / worker` 零交叉包，且全仓所有 `.scala` 文件严格 `< 700` 行。

---

## 二、模块级代码落点与 `< 700` 行预算核对表

| 模块 | 新增 / 修改文件 | 变更性质 | 预计行数 / 变更后总行数 | `< 700` 行裕度 |
| :--- | :--- | :---: | :---: | :---: |
| `common` | `config/CdcQosModels.scala` | **新增** | ~90 行 | 充裕 |
| `common` | `telemetry/CdcTokenBucket.scala` | **新增** | ~110 行 | 充裕 |
| `common` | `cluster/ddata/CdcQosStateCache.scala` | **新增** | ~120 行 | 充裕 |
| `common` | `control/CdcAutoRouteStore.scala` | **新增** | ~195 行 | 充裕 |
| `common` | `schema/CdcTargetTableProvisioner.scala` | **新增** | ~175 行 | 充裕 |
| `capture` | `runtime/CdcAutoRouteEvaluator.scala` | **新增** | ~160 行 | 充裕 |
| `capture` | `api/CdcAutoRouteAndQosRoutes.scala` | **新增** | ~180 行 | 充裕 |
| `capture` | [SharedCaptureCallbackRouter.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala) | 微改接线 | `332 -> ~348` 行 | 余 352 行 |
| `capture` | [CdcCaptureControlService.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcCaptureControlService.scala) | 微改接线 | `360 -> ~395` 行 | 余 305 行 |
| `worker` | `stream/SubSpanBatchPipeline.scala` | **新增** | ~210 行 | 充裕 |
| `worker` | [BootstrapSnapshot.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala) | 微改接线 | `258 -> ~272` 行 | 余 428 行 |
| `worker` | [TableCdcGraph.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) | 微改接线 | `309 -> ~345` 行 | 余 355 行 |

---

## 三、分步实施规格与验收单测

### Step 1 — P1：三级动态 QoS 令牌桶与 DData 热广播
- **核心设计**：
  - `CdcQosPolicy(scope, maxSnapshotRowsPerSec, maxSnapshotBytesPerSec, maxStreamRowsPerSec, updatedAt)`；
  - `CdcTokenBucket` 采用单 `AtomicLong` 维护 `nextFreeTicketNanos`（允许 `0.5s` 突发窗口，零后台补充线程）；三级串联取最大等待纳秒数 `max(delayTask, delayCapture, delayGlobal)`；
  - `CdcQosStateCache` 基于 `LWWMapKey[String, CdcQosPolicy]("pekko-cdc-qos-policies-lww")` 秒级推送至全体 Worker，持久化落表 `pekko_cdc_qos_policies_v1`；
  - REST API：`GET / PUT / DELETE /api/v1/cdc-qos/{scope}`。
- **专项单测**：`CdcQosRateLimiterSpec`（并发无锁扣减误差 `< 5%`、动态热升降速、Pekko Stream 非阻塞反压验证）。

### Step 2 — P2：库级正则路由与 `CREATE TABLE` 自动建表入流
- **核心设计**：
  - 状态表 `pekko_cdc_auto_routes_v1(route_id, capture_id, table_pattern, target_prefix, target_suffix, target_id, projection_json, auto_create_target, enabled, created_at)`；
  - `CdcTargetTableProvisioner` 结合 `CdcColumnProjection.projectSchema` 生成幂等 MySQL / PostgreSQL `CREATE TABLE IF NOT EXISTS`（含 `UNSIGNED / DECIMAL(p,s) / DATETIME(fsp) / JSONB / BYTEA` 精确映射）；
  - MySQL 侧由 `SharedCaptureCallbackRouter.rememberSchemas` 异步触发 `CdcAutoRouteEvaluator`；PostgreSQL 侧由 `CaptureSubscriptionReconciler` 周期目录对比触发；支持 `"onboardExisting": true` 存量一键入流；
  - REST API：`GET / POST / DELETE /api/v1/cdc-auto-routes`。
- **专项单测**：`CdcAutoRouteOnboardingSpec`（模拟源端新建分表 + 列投影裁剪重命名，验证 MySQL 与 PG 双方言建表及自动任务生成）。

### Step 3 — P3：单表 $K$ 路一致性哈希子通道流水线（`SubSpanBatchPipeline`）
- **核心设计**：
  - 独立包裹 `SinkApplyEngine`，同时赋能 MySQL 与 PostgreSQL `UNNEST` 目标端；
  - 单键组按 `MurmurHash3(canonicalKey) & (K - 1)` 路由至专属 FIFO Lane，跨 `W = 4` 批重叠提交；
  - 遇双成员主键迁移（`pk.d + pk.c`）或 `schemaFingerprint` 演进时，自动 `Future.sequence` 排空全部在途 Lane，单事务执行栅栏批次后恢复并行；
  - 内置连续批次完成位图追踪器，严格按无空洞连续前缀推进 `BootstrapJournal`（$J$）与消费地板（$L$）。
- **专项对抗单测**：`SubSpanBatchPipelineSpec`（注入奇偶通道异构延迟制造跨批完成乱序 + 同键连续 20 次修改 + 跨键主键迁移 + `08S01` 故障重试，验证最终表状态与 $J$ 游标 100% 等价于串行执行）。

---

## 四、混沌压测收官后一键执行总清单（Post-Chaos Verified Runbook：Step 0 $\to$ Step 6）

> 当前状态：**Step 1 $\to$ Step 6 已全部在 `pekko-reference` 编码落地并通过全仓 62 套测试集（`195/195` 用例零警告通过，单文件最高 `699` 行）**；仅剩外部 K8s 长稳压测日志归档（`Step 0`）按需导出。以下每一条均经过五轮端到端全生命周期源码逐行对质（共锁定 `#1–#26` 项发现）与对抗性并发单测检验：

- [ ] **Step 0 — 收敛压测期工作区补丁 & 归档混沌长稳基线数据**
  - 检查并提交 `/Users/xujiawei/magic/scala-workbench/pekko-reference` 中 K8s 压测前的 PG 方言接线改动；
  - 导出本轮 2–3h 混沌压测的 W3C `CdcTraceContext` **P50 / P95 / P99 / P99.9** 尾延迟分布与 Pod 内存/GC/故障接管曲线。
- [x] **Step 1 — 落地底层真实性能金矿与全链路 `#1–#26` Bug 修复（已编码合入工作区并通过全仓 37 套单测）**
  1. **补齐批量重写参数**：为 `CdcJdbcConnections`、`MySQLCdcApplyEngine.jdbcUrl`、`BootstrapReplaySink.open` 统一开启 MySQL `rewriteBatchedStatements=true` 及 PG `reWriteBatchedInserts=true`；
  2. **兑现 PG 真正批量写入**：将 [PostgresSinkApplyEngine.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala#L261-L292) 从逐行 `executeUpdate()` 升级为按操作类型分组 `UNNEST` 列数组批写（及 `executeBatch`），并在 `BootstrapTarget.claimPostgres` 对齐唯一约束检查；
  3. **PG 复制槽长连接复用**：将 [PostgresSlotWalStreamSource.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresSlotWalStreamSource.scala#L74-L96) 从每 `25ms` 裸调 `DriverManager.getConnection` 升级为单长连接复用（断连自愈）；
  4. **千万行快照边界规划 `10,000x` 减负**：将 [BootstrapSnapshot.scala:132](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala#L132) `nextUpper` 从拉取整块 `LIMIT chunkRows` 升级为 `LIMIT 1 OFFSET (chunkRows - 1)`（配合均匀整数主键 $O(1)$ 算术快路 + 大小写不敏感 `VARCHAR` 等值前缀防死循环守卫）；
  5. **状态库 $L$ 事务锁瘦身、去跨角色锁争用与消除回调双倍解压**：
     - 在 [MySQLCaptureStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala#L445-L509) `appendBatchWithMeta` 中将双倍 JSON、`Z1` 压缩与 3 次 `SHA-256` 移至 `tx` 锁外预计算，并用启动恢复高水位位点 + 近期 `LRU` 短路稳态随机 `source_key` 查重（**不加破坏幂等性的 `seq >= ?`**）；
     - 在 [CaptureAckChainStore.scala:164](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala#L164) 缓存最近已提交 `(seq -> digest)`，消除每次回调刚写完又把 128 条 `LONGTEXT` 拉回来重复 Zlib 解压重算 SHA-256 的双倍开销；
     - 在 [CaptureConsumerStore.scala:126](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala#L126) `projectConsumerJournal` 中移除对主写入行 `pekko_capture_readers FOR UPDATE` 的争抢（改用 `gc_state FOR SHARE` + 自身 `consumer_id FOR UPDATE` + 轻量元数据列核验），让千表 Worker ACK 与主 Capture 追加彻底无锁并行；
  6. **修复联合主键更新崩溃 Bug、`J` 快照折叠与钝化竞态自唤醒**：
     - [MySQLCdcGroupAssembler.scala:226](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala#L226)：将 `fields().size() == 1` 修复为 `!fields().isEmpty`（防止联合主键修改主键列击穿共享 Capture），并将初始未知 `prevSubscriptionSeq` 设为 `-1L`；
     - [BootstrapJournal.scala:153](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala#L153)：补齐 `.withRetention(RetentionCriteria.snapshotEvery(100, keepNSnapshots = 2).withDeleteEventsOnSnapshot)`（兼容 `LIMIT 2 FOR SHARE` 僵尸围栏，消除长稳运行 30 天后钝化唤醒的百万事件线性重放）；
     - [TableActor.scala:639](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala#L639)：补上 `Passivate` 排空期收到推送后的自动重唤醒信号，并在 `CaptureTableGraphAccess` 开启积压弹性微批（`128 -> 512`）；
  7. **修复分区 GC 内存拉爆与列投影交界处的 4 个真 Bug（#14–#17）**：
     - [CaptureLogPartitionManager.scala:289](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala#L289)：将 `archiveControlFramesInWindow` 从拉取整分区 `100,000` 行 `LONGTEXT` 进 JVM 改为纯服务端 `INSERT IGNORE ... SELECT ... WHERE kind IN (...)` 与 `SUM(OCTET_LENGTH)` 聚合查询（根除 Capture GC OOM 隐患），并在 `CaptureLogPhysicalReclaimer:68` 兼容分区表 `OPTIMIZE PARTITION`；
     - [CdcTableSessionFactory.scala:198, 343-361](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala#L343-L361)：修复 `OnlineDdlTableGraphEvolver` 未传投影后 Schema 导致 Online DDL 后 `pekko_bootstrap_targets.schema_id` 指纹永久错位崩溃的 Bug，以及 `PostgresSinkConfig` 未传重命名后主键列名的 Bug；
  8. **修复第五轮端到端全链路走查锁定的 9 个跨生命周期隐藏 Bug（#18–#26）**：
     - **快照期并发 Online DDL 回放与恢复核验（#18, #26）**：修复 [BootstrapRunner.scala:275](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunner.scala#L275) 与 [BootstrapRunLoop.scala:108](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunLoop.scala#L108) 在 `CapturedLogReader` 按 Schema 边界截断批次时抛 `"capture finite replay moved"` 崩溃及跳过后续事务的 Bug，并在 `(B, F]` 回放期接入 `schemaEvolver`；
     - **控制面 `cancel` 外部目标库释放与 `POST /resync` 原子世代过户（#19, #21, #22, #23）**：① `cancel` 面向真实外部 `targetId` 释放未激活 `pekko_bootstrap_targets`；② `resync` 先等待旧 `TableActor` 确认 `Stop`，再通过 `replaces_task_id` 在 `target_key FOR UPDATE` 下原子清表并过户 `pekko_bootstrap_targets`（彻底打通 `STREAMING` 任务一键重同步）；③ `CaptureGarbageCollector.enforcePerTableQuota` 熔断时同步向分片 `TableActor` 投递 `RemotePause`；④ 闭合 `ShardedCdcWorkerService` 快照至建图间隙的 `activeLocalEntitySet` 计数释放；
     - **多方言类型与主键无损对齐 + Capture 单表解码隔离罩（#20, #24, #25）**：① 修复 [PostgresSlotWalStreamSource.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresSlotWalStreamSource.scala#L284-L505) `KEY_SEQ` 排序与多列主键完整提取（替代硬取第 1 列）；② 在 `PostgresSinkApplyEngine` `UNNEST` 改造中按目标列 JDBC 类型无损绑定 `BigDecimal / Temporal / BYTEA Base64 解码 / JSONB`（并兼容空格分隔时间戳）；③ 在 [MySQLSourceRecordDecoder.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLSourceRecordDecoder.scala#L112-L134) 原生支持 `Enum / EnumSet / Year / Bits`，并在 `SharedCaptureCallbackRouter` 增加单表解码异常隔离罩（仅 `PAUSED` 故障订阅表，绝不击穿共享 Capture 域）。
- [x] **Step 2 — 编码落地 `P1`（三级无锁令牌桶 QoS + DData 热广播）并通过 `CdcQosRateLimiterSpec`（`3/3` 通过）**
  - 已实现 `CdcQosModels`、`CdcTokenBucket`、`CdcQosStateCache`、`CdcQosStore` 及 `/api/v1/cdc-qos` 端点；同步将 `BootstrapSnapshot.scan / scanDirect` 的硬编码 `30s / 120s` 总时长断言升级为「扣除 QoS 等待后的单页活性超时」，防止低速限流误触发超时中断！
- [x] **Step 3 — 编码落地 `P2`（库级正则路由 + 异构 `CREATE TABLE` 自动建表入流）并通过 `CdcAutoRouteOnboardingSpec`（`1/1` 双引擎通过）**
  - 已实现 `CdcAutoRouteStore`、`CdcTargetTableProvisioner`、`CdcAutoRouteEvaluator`、`CdcAutoRouteAndQosRoutes`（支持同一源表多规则按 `auto-${routeId}-g1` 同时扇出至 MySQL 与 PostgreSQL 目标端）。
- [x] **Step 4 — 解锁底层锁前提并落地 `P3`（单表 $K=4$ `SubSpanBatchPipeline`）并通过 `SubSpanBatchPipelineSpec`（`2/2` 对抗乱序与 `08S01` 重试通过）**
  - **必做前置与并发不变量全部兑现**：① `GroupLedgerStore.fetchExistingGroupLedger` 移除 `FOR UPDATE` 消除 InnoDB `REPEATABLE READ` 间隙锁死锁（`1213`）；② `BootstrapReplaySink.beforeTargetWrite` 将 `pekko_bootstrap_targets` 排他锁 `FOR UPDATE` 改为随子通道事务持有的共享锁 `FOR SHARE`；③ 子通道内设 `applyParallelism = 1` 防止 $4 \times 4 = 16$ 连接池膨胀，并将 `MySQLCdcApplyEngine.maybeTrimGroupLedger` 改为后台异步触发；④ 采用 TiCDC `table_progress.go` 同款 $O(1)$ 双向链表 `ContiguousFrontierTracker` 追踪乱序批次连续完成前沿，对 `pk.d + pk.c` 采用 `slots.go` 升序双通道局部对齐，并新增流周期级故障熔断位（`currentAborted`）与 `TableCdcGraph` 入队顺序门（`registrationGate`）确保 `W=4` 重叠窗口下的严格因果序！
- [x] **Step 5 — 运行顶会补强基准套件（`CdcPaperAblationAndCeilingSpec`，`3/3` 通过）**
  - 实测产出：5 组受控单变量消融矩阵（`SubSpan K=4` 达 **`19,745 rows/s`**，较 $K=1$ 提速 **`3.12x`**，较未批化逐行写提速 **`9.23x`**；合并水位削减 **`84.4%`** 状态库写 IOPS）、`M = 1..16` 并发捕获域共享日志 $L$ 扩展曲线（峰值 **`66,114 groups/s` / `26.48 MiB/s`**，`10.53x` 扩展比）及 `100,000` 行宽表并行快照恒定堆内存包络（规划 `34.95 ms`，扫描吞吐 **`1,013,666 rows/s`**，堆增量仅 `+118.0 MiB`）。
- [x] **Step 6 — 回填论文 `POST-CHAOS-BENCHMARK-SLOT`（含恢复 PG `UNNEST` 实测表述）并同步文档入仓（`docs/research/`）**
