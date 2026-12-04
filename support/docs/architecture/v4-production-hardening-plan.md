# Pekko CDC V4 生产级加固方案（7 大核心短板全量修复计划）

> 基线版本：`build-48` / `aabd46e`
> 目标：在 V3 高吞吐与双层分片高可用基础上，补齐**单慢表配额熔断、瞬时故障退避自愈与 `/resume` 闭环、闲时启动自动心跳解冻、全类型与复合/字符串主键快照、Online DDL 实时无感演进、百表并发状态库写削峰、历史元数据表瘦身与 Prometheus 可观测性**七大生产级能力。

## 七阶段清单

1. **V4-1（P0）单表积压配额熔断与慢表隔离**：按订阅统计未消费 `GROUP` 字节数，超 `per-table-max-log-bytes`（默认 128 MiB）仅熔断该慢表并释放日志，防止单慢表撑爆全局 `SharedMySQLCapture`。
2. **V4-2（P0）瞬时故障指数退避自愈 + `/resume` 接口 + 详细错误诊断**：新增 `CdcFailureClassifier` 区分 `TRANSIENT` / `FATAL`，`TableActor` 内置 `1s..30s` 指数退避自动重连续传；`pekko_cdc_tasks_v1` 新增 `failure_detail` / `retry_count`；新增 `POST /api/v1/cdc-tasks/{id}/resume` 并在 `cancel` 时释放未完成初始化的目标表锁。
3. **V4-3（P0）源库闲时（零写入）Capture 启动主动心跳解冻**：流启动后若 `durableAck == floor` 超过 1.5s，自动发送幂等 `wake` 控制脉冲推进 1 个真实 `ACK`，确保闲时 ≤ 3s 进入 `ADMISSION_READY`。
4. **V4-4（P1）全类型编码 + 复合/字符串主键 + 分布式快照单块重试**：扩展 `BootstrapRowCodec` 支持 `UNSIGNED`、字符串主键、联合主键字典序元组游标及 `DATE`/`TIME`/`TIMESTAMP`/`JSON`/`BLOB`；`SnapshotChunkWorker` 移除 10 分钟硬编码上限并支持单 chunk 跨节点自动故障改派重试。
5. **V4-5（P1）Online DDL 实时流无缝演进与 Sink 缓存热刷新**：将 `OnlineDdlTableGraphEvolver` 接入 `TableCdcGraph` 增量主链路，源端加列/安全拓宽类型时自动在线演进目标表并失效刷新 `MySQLCdcApplyEngine` 元数据缓存。
6. **V4-6（P1）百表并发状态库写放大削峰**：依托目标端 `group_ledger` 原子幂等能力合并 `BootstrapJournal.Advanced` 提交（减少 85%+ `event_journal` 随机写 TPS），并将 `reconcileSubscriptions` 改为按 `updated_at` 增量扫描。
7. **V4-7（P2）历史遗留元数据表瘦身 + Prometheus 指标暴露**：收敛清理历史实验遗留空表，并在 `:8080/metrics` 与 `/api/v1/cdc-metrics` 暴露表级吞吐、复制延迟、直推命中率及日志水位指标。
