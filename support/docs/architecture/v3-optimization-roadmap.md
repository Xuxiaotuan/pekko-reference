# Pekko CDC V3 架构演进路线图（Phase 1–6 全部完成并线上验收）

> 基线提交：`8295ae1`（`build-45`） → 线上完成版本：`build-48`（`adf27d8` 及收尾修正）

## 六大架构演进项与 K8s `bigdata-lab` 实测验收结果

| 阶段 | 优化项 | 核心实现 | 线上 K8s 实测指标 | 状态 |
|---|---|---|---|---|
| **Phase 1** | **`ACK` 链锚点折叠 + 历史 `ACK` 自动回收** | `pekko_capture_ack_checkpoints_v1` 持久化已验证锚点，`verifyChain` 有界回溯（≤ 256 步）；后台 GC 自动回收锚点前未被 `covered_seq`/`B_INTENT` 引用的历史 `ACK` | 一次性回收 **189,037 条 `ACK`（释放 125.24 MiB）**，`ACK` 常驻稳定 **~299 行**；Capture 启动从 **60.5s → 1.75–2.41s** | ✅ 已完成 |
| **Phase 2** | **`pekko_sync_cdc_group_ledger` 滑动窗口裁剪** | 自动在线建立 `idx_group_ledger_committed_at`（`ALGORITHM=INPLACE, LOCK=NONE`），按 `ledger-retention-minutes`（默认 60 分钟）小批量 `LIMIT 5000` 裁剪 | 索引零锁上线，账本表体积从 `O(历史总行数)` 收敛为 `O(活跃窗口)` | ✅ 已完成 |
| **Phase 3** | **消除增量链路“四重事务写放大”** | 保持每批 `T + ledger` 与 `BootstrapJournal` 强一致，将 `pekko_capture_consumers_v1` 水位投影合并为每 `coalesce-ack-batches = 8` 批或 500ms 批量推进 | 5,000 行热态突发 **3.85s 跑完（持续 1,519 / 峰值 2,448 rows/s，首包延迟 178ms）** | ✅ 已完成 |
| **Phase 4** | **超大表跨 Worker 分布式快照** | `SnapshotChunkWorker` 注册至 Pekko `Receptionist`，`TableActor` 通过非阻塞 `Source.mapAsync` 将 `ChunkRange` 扇出至集群所有活跃 Worker Pod | **128,000 行（13 chunks）跨双 Worker Pod 仅 3.60s 完成（35,585 rows/s，端到端 4.16s 进 `STREAMING`）** | ✅ 已完成 |
| **Phase 5** | **Capture 多源分片高可用（Sharded HA）** | `CaptureDomainSharding` 将 `captureId` 封装为 `role = "capture"` Cluster Sharding 实体，`capture-deployment` 升级为 2 副本 `RollingUpdate` | 双副本 Capture Pod 常驻热备（主 `351Mi` / 备 `252Mi`），实测滚动切换 Binlog 接管仅 **542ms** | ✅ 已完成 |
| **Phase 6** | **数据通路去 JSON 化 + `Z1:` 压缩帧存储** | `CapturePayloadCodec` 实现 Artery 批量二进制 `Deflate` 压缩直推（`CompressedPushBatch` + `prebound` 免二次解析）及 `pekko_capture_log` 向后兼容 `Z1:` 压缩帧 | 4,363 条 ~350B 备注行 `GROUP` 帧均长压至 **598.6B**（省 > 55% I/O），突发后 16s 自动 GC 回落至 **0.602 MiB** | ✅ 已完成 |
