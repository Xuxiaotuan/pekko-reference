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

#### 1.2.1 Ledger retention must actually be able to delete

The ledger's primary key is a random SHA-256 digest, so every inserted row lands on a different B+tree leaf page. Measured on the same table with the same 277 rows, changing only the key distribution: sequential keys `12 ms`, random digest keys `205 ms` (`17x`). Once the table stops fitting in what the instance can keep readable, that is one disk read per inserted row.

Retention is therefore a **throughput** setting, not housekeeping. A deployment that also puts an immutability trigger on the ledger makes `ledger-retention-minutes` physically impossible to honour, and the ledger grows without bound. Apply the retention migration when retention is enabled:

```bash
# keeps BEFORE UPDATE (evidence is never rewritten) and removes BEFORE DELETE
mysql -h "$CDC_STATE_HOST" -P "$CDC_STATE_PORT" -u "$CDC_ADMIN_USER" -p "$CDC_STATE_DATABASE" \
  < common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql
```

Safety contract: `ledger-retention-minutes >= the longest window in which a table may stay un-replayed`. If a table can be down for 24 hours, use `1440`; expiring evidence inside that window would remove the proof that a group was already applied.

The worker reports this state rather than failing silently: `cdc_ledger_rows`, `cdc_ledger_rows_overdue`, `cdc_ledger_oldest_age_seconds`, `cdc_ledger_trim_deleted_total` and `cdc_ledger_trim_failed_total` on `:9090/metrics`, plus one WARN when a delete is first refused.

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
      write-strategy = { mode = "sub-span", parallelism = 4 }
      coalesce-ack-batches = 8            # Coalesce J / L flushes across N batches under burst load (1..64, default 1)
      ledger-retention-minutes = 60       # Sliding-window retention for pekko_sync_cdc_group_ledger (default 0)
    }
  ]

  # --- Measurement / tuning overrides (all off by default) -----------------------------------------
  # These let one deployed image be re-shaped for an A/B without rewriting the capture list. Each one falls
  # back to the per-capture setting above when absent, so leaving this block out changes nothing.
  #
  #   cdc.stream.push-linger-ms       : bounded accumulation window before emitting an Artery-pushed batch
  #
  # `push-linger-ms` matters only for low-rate single-table streams, where one transaction per few dozen
  # milliseconds otherwise degenerates to one group per batch and the K lanes never overlap.
  #
  # cdc.stream.push-linger-ms = 0

  # Temporary verbose instrumentation. Off by default; the Prometheus phase metrics on :9090/metrics are
  # always on and do not need this.
  # cdc.diagnostics.batch-shape = true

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

## 2b. Cluster Downing Strategy (Split-Brain Resolver)

`application-prod.conf` enables Pekko's `SplitBrainResolver` with `keep-majority` and
`stable-after = 20s`. Both are overridable without rebuilding:

```bash
PEKKO_SBR_ACTIVE_STRATEGY=keep-oldest   # default: keep-majority
PEKKO_SBR_STABLE_AFTER=10s              # default: 20s
```

`keep-majority` requires the surviving side to be a **strict majority**, so it is correct for a cluster of
three or more nodes and **undecidable on a two-node cluster**, where one failure leaves exactly 50% and the
resolver can only wait. Pekko documents `keep-oldest` for that shape.

In this system the capture deployment's write exclusion does **not** depend on cluster membership — it is a
MySQL `GET_LOCK` held on a source session — so downing the younger side cannot produce two active writers.
That is what makes `keep-oldest` safe for a two-capture deployment, and it is why the strategy is left as an
operator decision rather than a default: on an odd-sized cluster `keep-oldest` would be the wrong choice.

**Do not assume downing is the cause of a slow handoff.** Measured on a four-member cluster (two capture +
two worker pods), a takeover completed in `984 ms` while the deleted pod was still listed as `unreachable`,
i.e. the lease handoff does not wait for SBR. Confirm with
`kubectl exec <pod> -- curl -s localhost:8558/cluster/members` before changing anything; the chaos harness
(`support/benchmark/live/chaos/t2b_rolling_takeover.sh`) records that snapshot on every run.

---

## 3. Database Account Isolation Matrix

`CdcPlatformSettings` validates account separation prior to opening any connection pool, rejecting misconfigurations with `INVALID_EXCLUSIVE_SDK_ACCOUNT` or `INVALID_OBSERVER_ACCOUNT`:

| Account Key | Consuming Modules & Pools | Isolation Rule & Minimum MySQL Privileges |
| :--- | :--- | :--- |
| `captures[].username` | `capture` (Debezium dump + fence writer) & `worker` (read-only snapshot chunks) | Dedicated per `captureId`; requires `REPLICATION SLAVE`, `REPLICATION CLIENT`, `SELECT` on captured database, and DDL/DML on `pekko_capture_control`. Cluster capture recovery additionally uses `PROCESS` to verify the old reader's InnoDB transactions have drained. |
| `captures[].sdk-state-username` | `capture` (Offset/History tables, `GET_LOCK` owner session, `pekko_capture_log` append & GC) | **Must differ from `state-jdbc.username`** and cannot be shared across capture domains; requires DDL + `SELECT/INSERT/UPDATE/DELETE` on derived offset/history and `pekko_capture_*` tables |
| `state-jdbc.username` | `worker` & `capture` control plane (task catalog, leases, target tables & deduplication ledger) | Requires auxiliary table creation, target business table DML/DDL (when online DDL is enabled), and `pekko_sync_cdc_group_ledger` read/write |
| `source-observer-username` (optional) | Bounded release observer | Configured as a username/password pair; mandatory and distinct from `source.username` when `source-fence-v2 = true`; requires `PROCESS` privilege to verify drained sessions and `innodb_trx` |

## 4. PostgreSQL Physical Snapshot

For a fresh PostgreSQL capture, set `source-dialect = "postgres"`, `fast-snapshot = true`, and `postgres-ctid-snapshot = true` on both roles. Capture uses the `test_decoding` output plugin with logical WAL and records the decoder in its capture profile. Use a fresh capture identity and logical slot when enabling this on a deployment with an existing WAL profile.

The source must be a PostgreSQL 14+ primary. Eligible tables are permanent heaps in `public` with a primary key and `REPLICA IDENTITY FULL`. Supported columns include integer, numeric, boolean, and character types. Provision the target with matching columns and primary key before submitting the task. The physical snapshot requires a target without separate secondary unique indexes.


### Incremental write strategy

Set one `write-strategy` per capture: `serial` with `parallelism = 1`, or `sub-span` / `bucketed`
with `parallelism = 2..16`. `sub-span` overlaps batches using key lanes and a derived batch window;
`bucketed` processes one batch at a time but can commit independent buckets separately within that batch.
Bucketed mode falls back to serial on PostgreSQL or with secondary unique keys. Non-integral primary keys and unsupported batch shapes also remain serial. The Worker logs the effective strategy when constructing a session.

Do not mix `write-strategy` and old keys. For a legacy configuration that only sets `apply-parallelism`,
the previous four-lane `sub-span` behavior is preserved with a warning. An explicit legacy lane count of 1
allows the bucket count to take effect; explicit parallel lanes and parallel buckets are rejected together.
