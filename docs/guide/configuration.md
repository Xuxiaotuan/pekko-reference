# Configuration & Account Isolation Reference

This reference matches the exact HOCON schema enforced by [`CdcPlatformSettings.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcPlatformSettings.scala) and [`MySQLCdcStateConfig.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/MySQLCdcStateConfig.scala).

---

## 1. Database Prerequisites

### 1.1 Upstream MySQL (Source DB)
Startup admission and snapshot validation enforce the following invariants (failing closed with explicit diagnostic codes if violated):
1. **Physical Instance Separation**: Source MySQL and State MySQL must have distinct `@@server_uuid` values (`sourceLineage != stateLineage`). Sharing the same MySQL instance would cause state-log writes to feed back into `provide.transaction.metadata = true` binlog events.
2. **Replication & Engine Parameters**:
   - `binlog_format = ROW`
   - `binlog_row_image = FULL`
   - `binlog_order_commits = 1`
   - Storage engine: `InnoDB` (supports single-column, composite, and `BIGINT UNSIGNED` primary keys).

### 1.2 State & Target MySQL
Provision the Pekko Persistence journal schema and the target group deduplication ledger before first boot:

```bash
# 1. Per-table EventSourcedBehavior journal schema (J: event_journal / event_tag / snapshot)
mysql -h "$CDC_STATE_HOST" -P "$CDC_STATE_PORT" -u "$CDC_ADMIN_USER" -p "$CDC_STATE_DATABASE" \
  < common/src/main/resources/db/mysql/pekko-persistence-schema.sql

# 2. Target transactional group deduplication ledger (T: pekko_sync_cdc_group_ledger)
mysql -h "$CDC_STATE_HOST" -P "$CDC_STATE_PORT" -u "$CDC_ADMIN_USER" -p "$CDC_STATE_DATABASE" \
  < common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-schema.sql
```

All control-plane tables (`pekko_cdc_tasks_v1`, `pekko_cdc_runtime_leases_v1`), shared-log tables (`pekko_capture_log`, etc.), and the source fence table (`pekko_capture_control`) are initialized idempotently on startup.

---

## 2. Full HOCON Configuration Reference

Production ConfigMap examples live in [`support/deploy/kubernetes/cdc-runtime/`](../../support/deploy/kubernetes/cdc-runtime) (`application-cdc-runtime.conf` for Capture pods and `application-cdc-worker.conf` for Worker pods).

```hocon
include classpath("application-prod.conf")

# 1. Worker HTTP Control API binding (exposed on pekko-cdc-worker)
pekko.cdc-standalone.http {
  host = "0.0.0.0" # Loopback (127.0.0.1 / localhost) is enforced in non-cluster standalone mode
  port = 8080
}

# 2. Cluster Bootstrap, Direct Artery Fast-Path Push & Capture Prometheus Exporter
pekko.cdc {
  cluster-bootstrap.enabled = true
  cluster-push.enabled = true      # Push compressed group batches over Artery TCP after appending to L
  metrics.port = 9090              # Capture-role Prometheus /metrics HTTP port (set 0 to disable)
}

# 3. State & Control Database JDBC Endpoint
pekko.cdc.mysql-cdc.state-jdbc {
  url = "jdbc:mysql://"${CDC_STATE_HOST}":"${CDC_STATE_PORT}"/"${CDC_STATE_DATABASE}"?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&rewriteBatchedStatements=true"
  username = ${CDC_STATE_USER}
  password = ${CDC_STATE_PASSWORD}
  offset-table = "capture_offsets"
  history-table = "capture_history"
  offset-flush-interval-ms = 1000
}

# 4. Resident CDC Platform & Capture Domains
pekko.cdc.cdc-platform {
  enabled = true
  runtime-role = "worker"          # "capture" | "worker" | "combined"
  poll-interval-ms = 250
  snapshot-steps = 2               # Per-pod concurrent snapshot reader permits (snapshot-steps + tail-steps <= 32)
  tail-steps = 2                   # Per-pod concurrent catch-up permits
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
      server-id = 18501            # Globally unique MySQL replication client server_id

      # Mandatory server identity verification (SELECT @@server_uuid)
      source-lineage = ${CDC_SOURCE_LINEAGE}
      state-lineage = ${CDC_STATE_LINEAGE}

      # Dedicated SDK state account (must never equal state-jdbc.username)
      exclusive-sdk-accounts = true
      sdk-state-username = ${CDC_STATE_SDK_USER}
      sdk-state-password = ${CDC_STATE_SDK_PASSWORD}

      # Capacity budgets & slow-table isolation circuit breaker
      max-log-bytes = 1073741824          # Total shared log L budget (default 128 MiB; example 1 GiB)
      per-table-max-log-bytes = 134217728 # Single-table unconsumed backlog eviction quota (default 128 MiB)
      max-spool-bytes = 536870912         # Window spool budget when fast-snapshot = false (default 64 MiB)

      # Snapshot splitting, batching & state-DB write coalescing
      chunk-rows = 10000                  # Rows per primary-key chunk range (default 32)
      page-rows = 2000                    # Rows per SQL page query (default 8)
      batch-size = 500                    # Max transaction groups per streaming batch (1..1000, default 128)
      fast-snapshot = true                # Distributed direct scan-and-apply across Worker pods (default false)
      snapshot-parallelism = 8            # Cluster-wide snapshot chunk parallelism (1..16, default 1)
      apply-parallelism = 4               # PK-hash bucketed target JDBC connections (1..16, default 1)
      coalesce-ack-batches = 8            # Coalesce J / L flushes across N batches under burst load (1..64, default 1)
      ledger-retention-minutes = 60       # Sliding-window retention for pekko_sync_cdc_group_ledger (default 0)
    }
  ]

  # Optional named heterogeneous target sinks (routed per task via "targetId")
  targets = [
    {
      id = "pg-warehouse"
      dialect = "postgres"                # "mysql" | "postgres"
      url = "jdbc:postgresql://10.0.0.30:5432/analytics"
      username = "cdc_pg_writer"
      password = "<replace>"
    }
  ]
}
```

---

## 3. Database Account Isolation Matrix

`CdcPlatformSettings` validates account separation prior to opening any connection pool, rejecting misconfigurations with `INVALID_EXCLUSIVE_SDK_ACCOUNT` or `INVALID_OBSERVER_ACCOUNT`:

| Account Key | Consuming Modules & Pools | Isolation Rule & Minimum MySQL Privileges |
| :--- | :--- | :--- |
| `captures[].username` | `capture` (Debezium dump + fence writer) & `worker` (read-only snapshot chunks) | Dedicated per `captureId`; requires `REPLICATION SLAVE`, `REPLICATION CLIENT`, `SELECT` on captured database, and DDL/DML on `pekko_capture_control` |
| `captures[].sdk-state-username` | `capture` (Offset/History tables, `GET_LOCK` owner session, `pekko_capture_log` append & GC) | **Must differ from `state-jdbc.username`** and cannot be shared across capture domains; requires DDL + `SELECT/INSERT/UPDATE/DELETE` on derived offset/history and `pekko_capture_*` tables |
| `state-jdbc.username` | `worker` & `capture` control plane (task catalog, leases, target tables & deduplication ledger) | Requires auxiliary table creation, target business table DML/DDL (when online DDL is enabled), and `pekko_sync_cdc_group_ledger` read/write |
| `source-observer-username` (optional) | Bounded release observer | Configured as a username/password pair; mandatory and distinct from `source.username` when `source-fence-v2 = true`; requires `PROCESS` privilege to verify drained sessions and `innodb_trx` |
