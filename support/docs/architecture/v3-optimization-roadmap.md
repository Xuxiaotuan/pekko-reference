# Pekko CDC V3 架构演进路线图

> 基线提交：`8295ae1`（`build-45`）

## 六大架构演进项

1. **Phase 1 — `ACK` 链锚点折叠 + 历史 `ACK` 自动回收**
   - 引入 `pekko_capture_ack_checkpoints_v1` 持久化已验证的 `ACK` 锚点，启动 `verifyChain` 仅需回溯至最近锚点（≤ 256 步，耗时从 ~60s 降至 < 100ms）。
   - 保护 `pekko_capture_fences.covered_seq` 与 `B_INTENT` 引用的关键 `ACK` 帧，其余锚点之前的历史 `ACK` 帧由后台 GC 分批安全回收，彻底释放百兆级历史 `ACK` 占用。
   - 修正 `recoveryInventory` 头一致性校验以兼容已回收的 `GROUP`/`ACK` 序列空洞。

2. **Phase 2 — `pekko_sync_cdc_group_ledger` 滑动窗口自动裁剪**
   - 为目标端幂等账本增加可配置的滑动窗口保留期（`ledger-retention-minutes`，生产默认 60 分钟）与 `committed_at` 索引，后台按小批量 `LIMIT 5000` 自动清理过期账本行，使账本表体积从 `O(历史总行数)` 收敛为 `O(窗口活跃行数)`。

3. **Phase 3 — 消除增量链路“四重事务写放大”**
   - 保持每批目标事务 `T + ledger` 与 `BootstrapJournal` 强一致落盘（故障恢复零回退），将仅用于 GC 保护水位的 `pekko_capture_consumers_v1` 投影与 `projectBootstrapVerified` 聚合为按时间/批次窗口（如每 8 批或 500ms）批量推进，砍掉每批 2 次冗余跨表锁事务。

4. **Phase 4 — 超大表跨 Worker 分布式快照（Work-Pulling Splits）**
   - 将单表 `ChunkRange` 提升为集群级任务分片，允许所有空闲 Worker Pod 协同并行拉取同一张亿级大表的不同主键区间。

5. **Phase 5 — Capture 多源分片高可用（Sharded Capture HA）**
   - 将 `captureId` 封装为 Pekko Cluster Sharding 实体，支持多副本 Capture Pod 自动分摊多个源库实例并在节点故障时秒级漂移接管。

6. **Phase 6 — 数据通路去 JSON 化 + Batch Zstd 块存储**
   - 集群直推采用紧凑二进制列编码，`pekko_capture_log` 将单批多行压缩为单条 Zstd BLOB 帧，进一步降低 70%+ I/O 与序列化 CPU 开销。
