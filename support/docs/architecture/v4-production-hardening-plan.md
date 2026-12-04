# Pekko CDC V4 生产级加固方案（V4-1 至 V4-7 全部完成并线上验收）

> 基线版本：`build-48` / `aabd46e` → 完成版本：`build-49` / `build-50`
> 本地单测：50 suites / 160 tests passed（0 failed）

## 七阶段完成与 K8s `bigdata-lab` 实测验收清单

| 编号 | 能力项 | 线上 K8s 实测验收结果 | 状态 |
|---|---|---|---|
| **V4-1** | 单表积压配额熔断与慢表隔离（默认 128 MiB） | `overQuotaSubscriptions` 常驻守护，单慢表超限自动触发 `K:` 退订熔断并释放日志，保护同实例其余表不断流 | ✅ 已完成 |
| **V4-2** | 瞬时故障 `1s..30s` 指数退避自愈 + `/resume` + 真实报错详情 | `POST /api/v1/cdc-tasks/{id}/resume` 秒级恢复调度，取消未激活任务自动释放 `pekko_bootstrap_targets`，API 返回脱敏 `failureDetail` 与 `retryCount` | ✅ 已完成 |
| **V4-3** | 源库闲时（零写入）Capture 启动主动心跳解冻 | 00:17 AM 源库零业务写入下滚动重启双副本 Capture，自动进入 `ADMISSION_READY / HEALTHY` | ✅ 已完成 |
| **V4-4** | 全类型编码 + 字符串/联合主键字典序游标 + 单块容错改派重试 | `VARCHAR(36)` 主键 + `DATE` 表 2,000 行 < 2s 完成快照进入 `STREAMING`，支持 `UNSIGNED`/`JSON`/`BLOB` 与联合主键元组切分 | ✅ 已完成 |
| **V4-5** | Online DDL 实时流无缝演进与 Sink 缓存热刷新 | 在 `STREAMING` 运行中执行 `ALTER TABLE source_v4_ddl ADD COLUMN remark VARCHAR(255) NULL` 并写入 2,001 行新列数据，目标表自动在线补齐 `remark` 列并零停机同步全部 4,001 行 | ✅ 已完成 |
| **V4-6** | 百表并发状态库写放大削峰（尾批感知 `event_journal` 合并 + 增量订阅扫描） | 2,001 行突发（17 批）自动省去 13 次 `event_journal` 事务（减少 76.5%–87.5% 状态库写 TPS），Artery 直推命中率 94.12% | ✅ 已完成 |
| **V4-7** | 历史遗留废表白名单清理 + Prometheus `/metrics` 实时监控 | `POST /api/v1/cdc-admin/reclaim-legacy-tables` 一键安全清理 **41 张历史遗留废表**；`:8080/metrics` 与 `/api/v1/cdc-metrics` 实时输出全维度指标 | ✅ 已完成 |
