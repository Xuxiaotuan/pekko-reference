# 配置与账号规范

本文档与 [`CdcPlatformSettings.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcPlatformSettings.scala) 及 [`MySQLCdcStateConfig.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCdcStateConfig.scala) 的解析逻辑严格一致，列出所有生效的 HOCON 配置项、源端/状态端 MySQL 准入要求及账号最小权限隔离边界。

---

## 1. 数据库前置条件

### 1.1 源端 MySQL（Source DB）
启动准入与全量快照校验器强制检查以下条件，任一不满足将拒绝启动并给出明确诊断码：
1. **实例物理隔离**：源端 MySQL 与状态端 MySQL 必须具有不同的 `@@server_uuid`（防止开启 `provide.transaction.metadata = true` 后状态库写入产生事务元数据自激反馈）。
2. **Binlog 参数**：
   - `binlog_format = ROW`
   - `binlog_row_image = FULL`
   - `binlog_order_commits = 1`
   - 存储引擎必须为 `InnoDB`（支持单列主键、联合主键与 `BIGINT UNSIGNED`）。

### 1.2 状态与目标端 MySQL（State / Target DB）
首次部署前需在状态与目标库预建 Pekko Persistence 事件日志表与完整组目标账本表：

```bash
# 1. 初始化表级事件溯源日志表 (J: event_journal / event_tag / snapshot)
mysql -h "$CDC_STATE_HOST" -P "$CDC_STATE_PORT" -u "$CDC_ADMIN_USER" -p "$CDC_STATE_DATABASE" \
  < common/src/main/resources/db/mysql/pekko-persistence-schema.sql

# 2. 初始化目标库完整组幂等账本表 (T: pekko_sync_cdc_group_ledger)
mysql -h "$CDC_STATE_HOST" -P "$CDC_STATE_PORT" -u "$CDC_ADMIN_USER" -p "$CDC_STATE_DATABASE" \
  < common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-schema.sql
```

其余控制表（`pekko_cdc_tasks_v1`、`pekko_cdc_runtime_leases_v1`）、共享捕获日志表（`pekko_capture_log` 等）与源端围栏表（`pekko_capture_control`）由运行时启动自动幂等创建。

---

## 2. 完整 HOCON 配置结构

生产部署模板可参考 [`support/deploy/kubernetes/cdc-runtime/`](../../support/deploy/kubernetes/cdc-runtime) 下的 `application-cdc-runtime.conf`（Capture 节点）与 `application-cdc-worker.conf`（Worker 节点）。

```hocon
include classpath("application-prod.conf")

# 1. Worker HTTP 管控 API 绑定地址 (仅 pekko-cdc-worker 暴露对外服务)
pekko.cdc-standalone.http {
  host = "0.0.0.0" # 非集群单机模式下强制要求回环地址 127.0.0.1 / localhost
  port = 8080
}

# 2. 集群自举与跨节点 Artery 直推开关
pekko.cdc {
  cluster-bootstrap.enabled = true
  cluster-push.enabled = true      # Capture 落盘 L 后通过 Artery TCP 直推至目标 TableActor
}

# 3. 状态与控制库连接配置
pekko.cdc.mysql-cdc.state-jdbc {
  url = "jdbc:mysql://"${CDC_STATE_HOST}":"${CDC_STATE_PORT}"/"${CDC_STATE_DATABASE}"?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&rewriteBatchedStatements=true"
  username = ${CDC_STATE_USER}
  password = ${CDC_STATE_PASSWORD}
  offset-table = "capture_offsets"
  history-table = "capture_history"
  offset-flush-interval-ms = 1000
}

# 4. 常驻 CDC 平台与捕获域定义
pekko.cdc.cdc-platform {
  enabled = true
  runtime-role = "worker"          # 可选值: "capture" | "worker" | "combined"
  poll-interval-ms = 250
  snapshot-steps = 2               # 单节点并发快照读取槽位 (snapshot-steps + tail-steps <= 32)
  tail-steps = 2                   # 单节点并发增量追赶槽位
  candidate-page = 32
  max-pending-operations = 64
  tail-delay-ms = 500

  captures = [
    {
      id = "primary"
      host = ${CDC_SOURCE_HOST}
      port = ${CDC_SOURCE_PORT}
      database = ${CDC_SOURCE_DATABASE}
      username = ${CDC_SOURCE_USER}
      password = ${CDC_SOURCE_PASSWORD}
      server-id = 18501            # 源实例全局唯一的 MySQL 复制客户端 ID

      # 必填物理实例谱系校验 (SELECT @@server_uuid)
      source-lineage = ${CDC_SOURCE_LINEAGE}
      state-lineage = ${CDC_STATE_LINEAGE}

      # 捕获域专属 SDK 状态库账号 (严禁与 state-jdbc 控制账号同名复用)
      exclusive-sdk-accounts = true
      sdk-state-username = ${CDC_STATE_SDK_USER}
      sdk-state-password = ${CDC_STATE_SDK_PASSWORD}

      # 容量与单表慢消费熔断保护
      max-log-bytes = 1073741824          # 共享日志 L 总预算 (默认 128 MiB, 示例 1 GiB)
      per-table-max-log-bytes = 134217728 # 单表未消费积压熔断阈值 (默认 128 MiB)
      max-spool-bytes = 536870912         # 保守快照模式窗口封存预算 (默认 64 MiB)

      # 全量切片、批量写入与状态库减负参数
      chunk-rows = 10000                  # 主键切片行数 (默认 32)
      page-rows = 2000                    # 单次查询分页行数 (默认 8)
      batch-size = 500                    # 流批次最大事务组数 (1..1000, 默认 128)
      fast-snapshot = true                # 开启跨 Worker Pod 直扫直写无锁快照 (默认 false)
      snapshot-parallelism = 8            # 集群级快照切片并发度 (1..16, 默认 1)
      apply-parallelism = 4               # 单主键批次目标端哈希分桶并发连接数 (1..16, 默认 1)
      coalesce-ack-batches = 8            # 流阶段合并刷写 J / L 的批次数 (1..64, 默认 1)
      ledger-retention-minutes = 60       # 目标库去重账本滑动窗口回收分钟数 (默认 0 不自动删)
    }
  ]
}
```

---

## 3. 账号职责与强制隔离规则

`CdcPlatformSettings` 在启动阶段会对数据库账号执行静态互斥检查，违反将直接抛出 `INVALID_EXCLUSIVE_SDK_ACCOUNT` 或 `INVALID_OBSERVER_ACCOUNT`：

| 账号配置项 | 使用模块与连接池角色 | 强制隔离要求与最小权限 |
| :--- | :--- | :--- |
| `captures[].username` | `capture`（Debezium Binlog dump + 控制围栏写入）与 `worker`（快照只读扫描） | 每个 `captureId` 独立不可跨源复用；需具备 `REPLICATION SLAVE`、`REPLICATION CLIENT`、源库 `SELECT` 及 `pekko_capture_control` 建表与写入权限 |
| `captures[].sdk-state-username` | `capture`（Debezium Offset/History、`GET_LOCK` 排他锁、`pekko_capture_log` 写入与 GC） | **严禁与 `state-jdbc.username` 相同**，也不可跨多个 `captureId` 复用；需具备状态库派生表及 `pekko_capture_*` 表的建表与读写删权限 |
| `state-jdbc.username` | `worker` 与 `capture` 控制面（任务表、租约表、快照封存、目标表 DML 与幂等账本） | 具备状态/目标库的辅助表创建、业务目标表读写与 `pekko_sync_cdc_group_ledger` 读写权限 |
| `source-observer-username`（可选） | 关闭释放核验观察器 | 成对配置用户名与密码；启用 `source-fence-v2 = true` 时必填且不可与 `source.username` 相同，需具备源实例 `PROCESS` 权限以核验残留会话与事务排空 |
