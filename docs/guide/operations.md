# Operations Runbook: Control API, Observability, Diagnostics & Rollback

This runbook defines the v1.0 MySQL production baseline operational contracts for Pekko CDC:

1. **Control Plane REST API Contract & Idempotency Matrix** ([`CdcTaskRoutes.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcTaskRoutes.scala), [`CdcApiJsonCodecs.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcApiJsonCodecs.scala)).
2. **Prometheus Metric Dictionary, Alert Thresholds & 10k-Table Cardinality Budget** ([`CdcMetrics.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcMetrics.scala), [`CdcSinkTelemetry.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcSinkTelemetry.scala), [`CdcMetricsRegistry.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcMetricsRegistry.scala)).
3. **Four-State On-Call Diagnostics Playbook** for separating control-plane health from data-plane readiness and backlog.
4. **Kubernetes Standard Deployment, Digest Pinning & Rollback Runbook** ([`kustomization.yaml`](../../support/deploy/kubernetes/cdc-runtime/kustomization.yaml), [`cdc-runtime.yml`](../../.github/workflows/cdc-runtime.yml)).

For cluster architecture and initial setup, see [Architecture Guide](architecture.md), [Configuration Reference](configuration.md), and [Deployment Guide](deployment.md).

---

## 1. Control Plane REST API Contract & Idempotency Matrix

All control-plane endpoints are served by `pekko-cdc-capture` on HTTP port `8080` under `/api/v1`.

### 1.1 Endpoint Catalog

| Method & Path | Purpose | Success Status |
|---|---|---|
| `GET /api/v1/cdc-status` | Platform enablement, owner state (`ACTIVE` / `DEGRADED` / `STOPPING`), and step capacity | `200 OK` |
| `GET /api/v1/cdc-captures` | Per-capture domain admission readiness (`ADMISSION_READY` / `STARTING` / `FAILED`) and health | `200 OK` |
| `GET /api/v1/cdc-captures/{captureId}/tables?pattern={regex}` | Upstream source catalog discovery (primary-key metadata and row estimates) | `200 OK` |
| `GET /api/v1/cdc-cluster` | Cluster-wide Capture Master and Worker TaskManager heartbeats, shared-log ledgers, and phase counts | `200 OK` |
| `GET /api/v1/cdc-metrics` | Cluster-aggregated JSON telemetry snapshot | `200 OK` |
| `GET /api/v1/cdc-topology` | Live sharding, entity ownership, and domain topology view | `200 OK` |
| `GET /api/v1/cdc-config` | Sanitized effective runtime configuration view (credentials excluded) | `200 OK` |
| `POST /api/v1/cdc-tasks` | Idempotently register a single table replication task | `202 Accepted` |
| `GET /api/v1/cdc-tasks?after={taskId}&pageSize={1..100}&phase={phase}` | Keyset-paginated list of tasks ordered by `taskId ASC` | `200 OK` |
| `GET /api/v1/cdc-tasks/{taskId}` | Detailed control and data-plane state for one task | `200 OK` |
| `GET /api/v1/cdc-tasks/{taskId}/actor-detail` | On-demand per-table actor and shard placement diagnostics | `200 OK` |
| `POST /api/v1/cdc-tasks/{taskId}/pause` | Pause a running or queued task while keeping its shared-log subscription open | `202 Accepted` |
| `POST /api/v1/cdc-tasks/{taskId}/resume` | Resume a paused task from its durable checkpoint | `202 Accepted` |
| `POST /api/v1/cdc-tasks/{taskId}/cancel` | Cancel a task and release non-initialized ownership claims | `202 Accepted` |
| `POST /api/v1/cdc-tasks/{taskId}/resync` | Atomically cancel the current generation and submit a clean replacement generation | `202 Accepted` |
| `POST /api/v1/cdc-tasks/{taskId}/verify` | Trigger checksum verification against a proven cut (when verification source is configured) | `200 OK` |
| `POST /api/v1/cdc-tasks/batch` | Synchronous batch onboarding for explicit tables or regex patterns | `202 Accepted` |
| `POST /api/v1/cdc-tasks/batch-action` | Batch `pause`, `resume`, or `cancel` for up to 200 `taskIds` | `202 Accepted` |
| `POST /api/v1/cdc-task-batches` | Durable asynchronous batch onboarding (requires `Idempotency-Key` header) | `202 Accepted` |
| `GET /api/v1/cdc-task-batches/{jobId}?after={0..}&pageSize={1..100}` | Paginated status of a durable async batch job | `200 OK` |
| `GET /metrics` | Prometheus text exposition (cluster-aggregated on Capture; node-local on Worker `:9090/metrics`) | `200 OK` |

### 1.2 Golden Request & Response Samples

#### Register Task (`POST /api/v1/cdc-tasks`)

Request:

```json
{
  "requestId": "orders-prod-g1",
  "captureId": "primary",
  "table": "orders",
  "generation": "g1",
  "targetTable": "orders_mirror",
  "targetId": "business"
}
```

Validation rules:
- Required fields: `requestId` (`[A-Za-z0-9_-]{1,128}`), `captureId` (`[A-Za-z0-9_-]{1,64}`), `table` (`[A-Za-z_][A-Za-z0-9_]{0,127}`), `generation` (`[A-Za-z0-9_-]{1,128}`), `targetTable` (`[A-Za-z_][A-Za-z0-9_]{0,127}`).
- Optional fields: `targetId` (`[A-Za-z0-9_-]{1,64}`), `columnProjection` (`renameColumns`, `dropColumns`, `computedDefaults`). Unknown JSON keys are rejected with `400 INVALID_DEFINITION`.
- Deterministic identity:
  - `taskId = sha256(captureId + "|" + requestId)` (64 lowercase hex characters).
  - `definitionFingerprint = sha256(canonicalJson)`.

Response (`202 Accepted`):

```json
{
  "created": true,
  "task": {
    "taskId": "8f3c...64-hex-chars...",
    "requestId": "orders-prod-g1",
    "captureId": "primary",
    "table": "orders",
    "generation": "g1",
    "targetTable": "orders_mirror",
    "targetId": "business",
    "columnProjection": null,
    "definitionFingerprint": "2a91...64-hex-chars...",
    "desiredState": "RUNNING",
    "controlRevision": 1,
    "phase": "QUEUED",
    "journalRevision": 0,
    "executionId": null,
    "captureReadiness": "UNKNOWN",
    "initializationEvidence": null,
    "runtimeHealth": "WAITING",
    "releaseStatus": "RELEASED",
    "failureCode": null,
    "failureDetail": null,
    "retryCount": 0,
    "observedAt": 1765814400000,
    "lastVerifiedAt": null,
    "cancelAllowed": true,
    "cancellationEvidence": null
  }
}
```

#### Platform Status (`GET /api/v1/cdc-status`)

```json
{
  "enabled": true,
  "ownerState": "ACTIVE",
  "reason": null,
  "activeSteps": 2,
  "maxActiveSteps": 4
}
```

#### Capture Readiness (`GET /api/v1/cdc-captures`)

```json
{
  "items": [
    {
      "captureId": "primary",
      "database": "shop",
      "readiness": "ADMISSION_READY",
      "runtimeHealth": "HEALTHY",
      "reason": null
    }
  ]
}
```

#### Paginated Task Listing (`GET /api/v1/cdc-tasks?after={taskId}&pageSize=50&phase=PAUSED`)

```json
{
  "items": [ "...CdcTaskView objects..." ],
  "nextAfter": "9b10...64-hex-chars..."
}
```

Pagination boundary rules:
- `pageSize` defaults to `50` and must be in `[1, 100]`; values outside this range return `400 INVALID_PAGE`.
- `after` must be a valid 64-character lowercase hex `taskId`; malformed cursors return `400 INVALID_TASK_ID` or `400 INVALID_PAGE`.
- Ordering is strictly `task_id ASC` using keyset pagination (`WHERE task_id > ? LIMIT pageSize + 1`). When `nextAfter` is `null`, the caller has reached the final page.
- Note: `phase` filters the fetched keyset page; iterate until `nextAfter == null` to enumerate all matching tasks reliably.

#### Lifecycle Operations (`pause`, `resume`, `cancel`, `resync`)

- `POST /api/v1/cdc-tasks/{taskId}/pause` with optional body `{"reason": "target index maintenance"}` -> `202 Accepted` returning updated `CdcTaskView`.
- `POST /api/v1/cdc-tasks/{taskId}/resume` (empty body) -> `202 Accepted` returning updated `CdcTaskView`.
- `POST /api/v1/cdc-tasks/{taskId}/cancel` (empty body) -> `202 Accepted` returning updated `CdcTaskView`.
- `POST /api/v1/cdc-tasks/{taskId}/resync` with optional body `{"generation": "g2"}` -> `202 Accepted` returning `CdcTaskAcceptance` (`created`, `task`) for the replacement generation. If `generation` is omitted, the service derives the next monotonic generation automatically.

### 1.3 Idempotency & Concurrency Matrix

| Scenario | Outcome | Notes |
|---|---|---|
| `POST /api/v1/cdc-tasks` with same `(captureId, requestId)` and **identical** canonical body | `202 Accepted`, `created: false` | Returns existing task; never creates a duplicate task |
| `POST /api/v1/cdc-tasks` with same `(captureId, requestId)` and **conflicting** body (`definitionFingerprint` mismatch) | `409 Conflict` (`CONFLICT`) | Rejected atomically inside `SELECT ... FOR UPDATE` transaction |
| `POST /api/v1/cdc-tasks` with different `requestId` but duplicate `(captureId, table, generation)` | `409 Conflict` (`CONFLICT`) | Enforced by catalog uniqueness check and DB unique index |
| HTTP timeout or `503` during `POST /api/v1/cdc-tasks` | Unknown acceptance | Caller **must** retain and retry the exact original `requestId`, or query `GET /api/v1/cdc-tasks/{sha256(captureId|requestId)}` |
| `POST /api/v1/cdc-task-batches` with same `Idempotency-Key` and identical normalized batch body | `202 Accepted` | Replays durable batch receipt without creating duplicate jobs |
| `POST /api/v1/cdc-task-batches` without valid `Idempotency-Key` header (`[A-Za-z0-9_-]{1,128}`) | `400 Bad Request` (`INVALID_DEFINITION`) | Header is mandatory for async batch enqueue |
| `POST .../pause` on an already `PAUSED` task | `202 Accepted` | Idempotent no-op returning current `PAUSED` view |
| `POST .../pause` on `CANCELED` or `CANCELING` task | `409 Conflict` (`CONFLICT`) | Canceled tasks cannot be paused |
| `POST .../pause` or `.../resume` when `releaseStatus == "UNKNOWN"` | `503 Service Unavailable` (`OWNER_RELEASE_UNPROVEN`) | Blocked until previous owner release is proven |
| `POST .../resume` on `CANCELED`, `CANCELING`, or terminal unverified failure (`RELEASE_UNKNOWN`, `COMMIT_UNKNOWN`, `PROGRESS_UNKNOWN`) | `409 Conflict` (`CONFLICT`) | Operator must inspect ledger/target state and use `resync` if re-bootstrapping is required |
| `POST .../cancel` on an already `CANCELED` task | `202 Accepted` | Idempotent; returns current `CANCELED` view |
| `POST .../cancel` when `releaseStatus == "UNKNOWN"` | `409 Conflict` (`CANCEL_NOT_PERMITTED`) | Cancellation prohibited while writer ownership release is unproven |
| `POST .../resync` with `generation` equal to current task generation | `409 Conflict` (`CONFLICT`) | Replacement generation must differ from the canceled generation |

### 1.4 HTTP Error Codes & Response Sanitization

Every API failure returns the uniform envelope `{"error": {"code": "<CODE>", "message": "<MESSAGE>"}}`:

| HTTP Status | Error Codes | Client Action |
|---|---|---|
| `400 Bad Request` | `INVALID_DEFINITION`, `INVALID_PAGE`, `INVALID_TASK_ID`, `CAPTURE_NOT_CONFIGURED`, `TARGET_NOT_CONFIGURED` | Fix request syntax, pagination bounds, or configured capture/target ID; do not blind-retry |
| `404 Not Found` | `NOT_FOUND` | Verify `taskId` or `jobId` |
| `409 Conflict` | `CONFLICT`, `CANCEL_NOT_PERMITTED` | Inspect current task via `GET /api/v1/cdc-tasks/{taskId}`; resolve body/state conflict |
| `503 Service Unavailable` | `OWNER_RELEASE_UNPROVEN`, `CDC_PLATFORM_STOPPING`, `CDC_PLATFORM_BUSY`, `RELEASE_UNKNOWN`, `STORAGE_UNAVAILABLE`, `CDC_PLATFORM_DISABLED` | Back off and retry using the original `requestId` |

**Response Sanitization Invariant:** Control-plane endpoints never emit database passwords, raw JDBC credentials, or business row payloads in API responses or error messages. `failureDetail` is capped at 1,024 characters and carries only sanitized technical diagnostics.

---

## 2. Prometheus Metric Dictionary, Alerting & Cardinality Budget

`pekko-cdc-capture` exposes cluster-aggregated metrics on `:8080/metrics`, and each `pekko-cdc-worker` exposes node-local metrics on `:9090/metrics`. Import [`support/grafana/pekko-cdc-overview.json`](../../support/grafana/pekko-cdc-overview.json) for the default dashboard.

### 2.1 Metric Dictionary

#### A. Source Lag & Capture Reader Health

| Metric | Type | Labels | Meaning |
|---|---|---|---|
| `cdc_capture_binlog_lag_ms` | Gauge | `capture` | Upstream MySQL binlog-to-shared-log (`L`) append lag in ms |
| `cdc_replication_freshness_lag_ms` | Gauge | `capture_id` | End-to-end Wormhole inline heartbeat freshness lag in ms (valid even at zero business writes) |
| `pekko_cdc_capture_owner_epoch` | Gauge | `capture`, `state` | Monotonic fenced lease epoch per capture domain (`state="ACTIVE"` when owning reader is healthy) |
| `cdc_capture_groups_appended_total` | Counter | `capture` | Cumulative CDC transaction groups appended to shared log `L` |
| `pekko_cdc_capture_next_seq` | Counter | `capture` | Authoritative next sequence cursor in `pekko_capture_readers` |
| `pekko_cdc_capture_subscriptions_active` | Gauge | `capture` | Open subscriptions currently registered in shared log `L` |

#### B. Consumer Backlog, Oldest Blocker & Catch-Up Estimation

| Metric | Type | Labels | Meaning |
|---|---|---|---|
| `pekko_cdc_capture_ack_checkpoint_seq` | Gauge | `capture` | Global folded ACK safe ceiling across all active subscriptions (pins GC floor) |
| `cdc_capture_log_used_bytes` | Gauge | `capture` | Current bytes retained in `pekko_capture_log` (`L`) |
| `cdc_capture_log_max_bytes` | Gauge | `capture` | Configured shared-log capacity ceiling for `L` |
| `cdc_capture_log_freed_bytes_total` | Counter | `capture` | Cumulative shared-log bytes reclaimed by GC |
| `cdc_capture_log_partitions_dropped_total` | Counter | — | Sealed range partitions dropped in O(1) DDL time |
| `cdc_capture_log_control_archived_total` | Counter | — | Control/anchor frames archived prior to partition drop |
| `cdc_batches_received_total` | Counter | `source` (`direct_push` \| `log_poll`) | Batches delivered via Artery TCP fast path vs durable `L` polling |
| `cdc_direct_push_hit_ratio` | Gauge | — | Cluster-wide Artery fast-path ratio (`0.0..1.0`); drops when consumers lag behind live push |
| `cdc_rows_applied_total` | Counter | — | Cumulative incremental CDC rows/groups applied to target tables (`T`) |
| `cdc_snapshot_rows_total` | Counter | — | Cumulative baseline snapshot rows scanned and written |
| `cdc_subscription_replication_lag_ms` | Gauge | `subscription` (16-char prefix) | Latest observed source-to-target apply lag per subscription (capped at `MaxTrackedSubscriptions`) |
| `cdc_subscription_rows_applied_total` | Counter | `subscription` (16-char prefix) | Per-subscription incremental groups applied |
| `cdc_capture_sources_active` | Gauge | — | Active durable capture log reader streams |
| `cdc_capture_durable_reads_total` | Counter | `reason` (`initial`\|`gap`\|`idle`\|`backlog`), `result` (`hit`\|`empty`\|`error`) | Durable `L` read attempts classified by trigger reason and outcome |
| `cdc_capture_durable_queue_seconds` / `cdc_capture_durable_read_seconds` | Histogram | `le` | Queue wait and execution latency of durable `L` read queries |

Derived backlog and catch-up PromQL formulas:
- **Unacknowledged sequence backlog (GC pin gap):**
  `pekko_cdc_capture_next_seq{capture="primary"} - pekko_cdc_capture_ack_checkpoint_seq{capture="primary"}`
- **Shared log utilization ratio:**
  `cdc_capture_log_used_bytes{capture="primary"} / clamp_min(cdc_capture_log_max_bytes{capture="primary"}, 1)`
- **Estimated catch-up time (seconds):**
  `(pekko_cdc_capture_next_seq{capture="primary"} - pekko_cdc_capture_ack_checkpoint_seq{capture="primary"}) / clamp_min(rate(cdc_rows_applied_total[5m]) - rate(cdc_capture_groups_appended_total{capture="primary"}[5m]), 0.001)`
  *(Positive only when consumer drain rate exceeds ingress rate; if drain <= ingress, backlog is diverging.)*
- **Identifying the exact oldest blocker:** Query `GET /api/v1/cdc-cluster` (`captureLedgers[].ackCheckpointSeq`) and inspect the lowest `acked_seq` row in `pekko_capture_consumers` on State MySQL, or cross-reference `GET /api/v1/cdc-tasks?phase=PAUSED`.

#### C. Target Sink Commit Latency & Group Ledger Retention

| Metric | Type | Labels | Meaning |
|---|---|---|---|
| `cdc_sink_commit_duration_seconds` | Histogram | `le` (`0.005`..`2.5`, `+Inf`) | Node-local target sink batch commit latency histogram |
| `cdc_sink_commit_latency_ms` | Gauge | `quantile` (`0.50`, `0.95`, `0.99`) | Cluster-aggregated sink commit latency quantiles |
| `cdc_sink_commit_count_total` | Counter | — | Cluster-wide atomic target sink batch commits |
| `cdc_sink_phase_ms` | Gauge | `phase`, `quantile` (`0.50`, `0.95`, `0.99`, `mean`) | Per-commit-phase latency ring (`queueWait`, `ledgerClaim`, `applyEvents`, `commit`, `finalize`) |
| `cdc_sink_phase_events_total` | Counter | `phase` | Samples recorded per sink commit phase |
| `cdc_ledger_rows` | Gauge | — | Current row count in `pekko_sync_cdc_group_ledger` (`T`) |
| `cdc_ledger_rows_overdue` | Gauge | — | Ledger rows past configured `ledger-retention-minutes` window |
| `cdc_ledger_oldest_age_seconds` | Gauge | — | Age in seconds of the oldest retained group-ledger row |
| `cdc_ledger_trim_deleted_total` | Counter | — | Expired group-ledger rows removed by retention |
| `cdc_ledger_trim_failed_total` | Counter | — | Retention delete passes that failed (e.g., blocked by trigger/privilege) |
| `cdc_zset_events_coalesced_total` / `cdc_zset_zero_annihilated_total` | Counter | — | DML events folded or annihilated by Z-Set batch coalescing |

#### D. Quota, Failures, Activator Liveness & Cluster Nodes

| Metric | Type | Labels | Meaning |
|---|---|---|---|
| `cdc_tasks_by_phase` | Gauge | `phase` | Current task count per lifecycle phase (`QUEUED`, `SCANNING`, `STREAMING`, `PAUSED`, `CANCELED`, etc.) |
| `cdc_quota_evictions_total` | Counter | — | Slow-table spool quota circuit-breaker isolations (`subscription_log_quota_exceeded`) |
| `cdc_transient_retries_total` | Counter | — | Automatic exponential-backoff transient retries |
| `cdc_online_ddl_evolutions_total` | Counter | — | Lossless online DDL schema evolutions applied without pausing |
| `cdc_journal_writes_coalesced_total` | Counter | — | State DB journal transactions saved via tail-aware coalescing |
| `cdc_swallowed_failures_total` | Counter | `site` | Count of exceptions explicitly handled without rethrowing, keyed by stable call site |
| `cdc_activator_reconcile_skips_total` | Counter | — | Activator sweeps skipped because the previous sweep was still executing |
| `cdc_activator_stuck_wake_hints_total` | Counter | — | Tasks woken repeatedly without advancing progress |
| `cdc_worker_active_entities` | Gauge | — | Hot sharded `TableActor` entities currently materialized in Worker JVM heap |
| `pekko_cdc_cluster_nodes_active` | Gauge | `role` (`capture` \| `worker`) | Active Pekko Cluster members per role |
| `pekko_cdc_node_heap_used_bytes` / `_max_bytes` / `_gc_time_ms_total` / `_threads_live` / `_hosted_shards` | Gauge / Counter | `node`, `role` | Per-node JVM heap, GC pause time, threads, and Cluster Sharding shard distribution |

### 2.2 Recommended Alert Thresholds & Root-Cause Discrimination

| Alert | Condition (PromQL) | Warning | Critical | Root Cause Indicated |
|---|---|---|---|---|
| **Capture Owner Inactive** | `absent(pekko_cdc_capture_owner_epoch{state="ACTIVE"})` | `for: 30s` | `for: 1m` | No active Capture Reader owns the domain lease |
| **Upstream Binlog Lag** | `max(cdc_capture_binlog_lag_ms)` | `> 2000` for `2m` | `> 10000` for `2m` | Source MySQL paused/throttled, network stall, or Debezium capture bottleneck |
| **End-to-End Freshness Lag** | `max(cdc_replication_freshness_lag_ms)` | `> 5000` for `2m` | `> 30000` for `3m` | End-to-end replication stalled (check binlog lag vs sink latency to isolate side) |
| **Shared Log Spool Pressure** | `cdc_capture_log_used_bytes / clamp_min(cdc_capture_log_max_bytes, 1)` | `> 0.70` for `5m` | `> 0.85` for `2m` | GC pinned by a stalled/paused subscription or slow consumer |
| **Slow Target Sink Commit** | `cdc_sink_commit_latency_ms{quantile="0.95"}` | `> 250` for `3m` | `> 1000` for `2m` | Target DB I/O contention, lock wait, or unindexed target writes (inspect `cdc_sink_phase_ms`) |
| **Ledger Retention Blocked** | `cdc_ledger_rows_overdue > 10000` or `increase(cdc_ledger_trim_failed_total[5m]) > 0` | `> 10000` for `5m` | `trim_failed > 0` | `pekko_sync_cdc_group_ledger` is growing unbounded (causes random PK B-tree page stalls) |
| **Table Isolated / Paused** | `sum(cdc_tasks_by_phase{phase="PAUSED"}) > 0` | `> 0` for `1m` | `> 0` for `15m` | Terminal DDL, quota eviction, or operator pause isolating one or more tables |
| **Quota Eviction Fired** | `increase(cdc_quota_evictions_total[5m]) > 0` | `> 0` | `> 3` in `15m` | Slow table tripped `per-table-max-log-bytes` circuit breaker |
| **Swallowed Failure Spike** | `increase(cdc_swallowed_failures_total[5m]) > 0` | `> 0` | `> 10` in `5m` | Non-fatal cleanup or ownership release failure hidden from foreground path |
| **Worker Missing / Stuck Wakes** | `pekko_cdc_cluster_nodes_active{role="worker"} < 2` or `increase(cdc_activator_stuck_wake_hints_total[5m]) > 5` | `for: 2m` | `for: 5m` | Worker pod unavailable or shard coordinator unreachable |

**Discriminating the 3 primary failure modes from metrics alone:**
1. **Source paused / capture stalled:** `cdc_capture_binlog_lag_ms` and `cdc_replication_freshness_lag_ms` rise while `rate(cdc_capture_groups_appended_total[1m])` drops to `0`, `cdc_sink_commit_latency_ms` stays low, and `pekko_cdc_capture_next_seq - pekko_cdc_capture_ack_checkpoint_seq` remains near `0`.
2. **Slow target sink:** `rate(cdc_capture_groups_appended_total[1m])` stays normal and `cdc_capture_binlog_lag_ms` stays low, while `cdc_sink_commit_latency_ms{quantile="0.95"}` and `cdc_sink_phase_ms{phase="applyEvents"|"commit"}` spike, `cdc_direct_push_hit_ratio` falls, and `pekko_cdc_capture_next_seq - pekko_cdc_capture_ack_checkpoint_seq` climbs.
3. **GC / ledger retention blocker:** `cdc_capture_log_used_bytes` grows monotonically even though healthy tables continue streaming (check `cdc_tasks_by_phase{phase="PAUSED"}` and `ack_checkpoint_seq` frozen), or `cdc_ledger_rows_overdue` / `cdc_ledger_trim_failed_total` climbs causing `cdc_sink_phase_ms{phase="ledgerClaim"}` to degrade.

### 2.3 Cardinality Budget at 10,000 Tables

In [`CdcMetrics.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcMetrics.scala), per-subscription maps (`tableRowsApplied`, `tableLastLagMs`) are bounded by `MaxTrackedSubscriptions = 16384` and truncate the `subscription` label to 16 characters.

| Metric Category | Series Count Formula | Estimated Series (2 Capture, 4 Worker, 10,000 Tables) |
|---|---|---|
| Cluster & global counters/histograms | Constant (~35 series) | ~35 |
| Per-capture ledger & lag gauges (`1` capture) | `10 * N_captures` | ~10 |
| Per-node JVM/GC/Shard metrics (`6` nodes) | `9 * N_nodes` | ~54 |
| Per-phase task gauges & sink phase rings | ~35 | ~35 |
| Per-subscription metrics (`cdc_subscription_rows_applied_total`, `cdc_subscription_replication_lag_ms`) | `2 * min(N_tables, 16384)` | **20,000** (hard ceiling: 32,768) |

**Operational guideline for 10,000-table clusters:**
- Keep alert rules and dashboards anchored on cluster-level, per-capture, and per-phase metrics (~135 series total, O(1) with respect to table count).
- Use the on-demand REST API (`GET /api/v1/cdc-tasks/{taskId}` and `GET /api/v1/cdc-tasks/{taskId}/actor-detail`) for single-table inspection instead of adding `table` or `taskId` labels to high-frequency histograms.
- If a single Prometheus instance scrapes multiple 10k-table clusters and scrape payload size must stay minimal, drop `cdc_subscription_.*` via Prometheus `metric_relabel_configs` while retaining all capture, phase, and sink latency series.

---

## 3. Four-State On-Call Diagnostics Playbook

Control-plane HTTP `200 OK` proves only that the Capture API server is alive; it does **not** imply that data-plane replication is healthy. Use this matrix to classify the system into one of four states within 2 minutes.

| State | Primary API Signal | Primary Metric Signal | Immediate Operator Action |
|---|---|---|---|
| **1. API Healthy, Capture Reader Not Ready** | `GET /api/v1/cdc-status` -> `200 OK`; `GET /api/v1/cdc-captures` -> `readiness != "ADMISSION_READY"` | `pekko_cdc_capture_owner_epoch{state!="ACTIVE"}` or missing; tasks stuck in `phase="QUEUED"` with `captureReadiness="UNKNOWN"` | Inspect capture logs, MySQL `GET_LOCK` lease, `server_uuid` lineage, and binlog/GTID privileges |
| **2. Table Still Bootstrapping** | `GET /api/v1/cdc-tasks/{id}` -> `desiredState="RUNNING"`, `phase` in `QUEUED\|B_PENDING\|SCANNING\|REPLAYING\|ACTIVATING`, `initializationEvidence=null` | `cdc_tasks_by_phase{phase="SCANNING"} > 0`; `rate(cdc_snapshot_rows_total[1m]) > 0` | Wait for `STREAMING_ACTIVATED`; if snapshot rate is `0`, inspect `cdc_activator_stuck_wake_hints_total` and Worker health |
| **3. Table Paused on Terminal / DDL Error** | `GET /api/v1/cdc-tasks/{id}` -> `phase="PAUSED"`, `failureCode` non-null, `failureDetail` explains cause | `cdc_tasks_by_phase{phase="PAUSED"} > 0`; `cdc_quota_evictions_total` or `cdc_capture_log_used_bytes` rising | Isolate cause via `failureCode`; fix schema/target; run `resume` (if safe) or `resync` under a new generation |
| **4. Streaming with Consumer Backlog** | `GET /api/v1/cdc-tasks/{id}` -> `phase="STREAMING"`, `initializationEvidence="STREAMING_ACTIVATED"` | `pekko_cdc_capture_next_seq - pekko_cdc_capture_ack_checkpoint_seq` growing; `cdc_direct_push_hit_ratio` falling; `cdc_sink_commit_latency_ms` or `cdc_ledger_rows_overdue` elevated | Inspect `cdc_sink_phase_ms` and `cdc_ledger_rows_overdue`; relieve target bottleneck or scale Workers |

### State 1: API Healthy, Capture Reader Not Ready

**Symptoms:**
- `curl -s http://<capture>:8080/api/v1/cdc-status` returns `200 OK` (`enabled: true`, `ownerState: "ACTIVE"` or `"DEGRADED"`).
- `curl -s http://<capture>:8080/api/v1/cdc-captures` shows `readiness: "STARTING"` or `"FAILED"`, `runtimeHealth: "WAITING"` or `"FAILED"`.
- Newly submitted tasks stay in `phase: "QUEUED"` with `captureReadiness: "UNKNOWN"`.

**Triage commands:**

```bash
curl -s http://<capture>:8080/api/v1/cdc-status | jq .
curl -s http://<capture>:8080/api/v1/cdc-captures | jq .
curl -s http://<capture>:8080/api/v1/cdc-cluster | jq '.captureLedgers'
```

**Checks & remediation:**
1. If `readiness == "FAILED"`, check `reason` in `/api/v1/cdc-captures` and Capture pod logs for lineage mismatch (`CDC_SOURCE_LINEAGE` / `CDC_STATE_LINEAGE`), missing `REPLICATION SLAVE` / `REPLICATION CLIENT` / `PROCESS` grants, or unreachable MySQL.
2. If `readiness == "STARTING"` for >60s, verify that no orphaned session holds the capture MySQL `GET_LOCK` on State MySQL (`SELECT * FROM performance_schema.metadata_locks WHERE OBJECT_TYPE='USER LEVEL LOCK'`) and that source MySQL allows `pekko_capture_control` `WAKE` writes.
3. Do **not** submit production cutover traffic until `/api/v1/cdc-captures` reports `readiness == "ADMISSION_READY"`.

### State 2: Table Still Bootstrapping

**Symptoms:**
- `GET /api/v1/cdc-tasks/{taskId}` shows `desiredState: "RUNNING"`, `initializationEvidence: null`, and `phase` in `QUEUED`, `B_PENDING`, `SCANNING`, `REPLAYING`, or `ACTIVATING`.
- Target table is not yet published as streaming-consistent.

**Triage commands:**

```bash
curl -s http://<capture>:8080/api/v1/cdc-tasks/<taskId> | jq '{phase, captureReadiness, runtimeHealth, retryCount, failureCode, observedAt}'
curl -s http://<capture>:8080/api/v1/cdc-tasks/<taskId>/actor-detail | jq .
```

**Checks & remediation:**
1. Verify `rate(cdc_snapshot_rows_total[1m]) > 0` and `observedAt` advances steadily — if so, bootstrap is healthy and waiting for `(B, F]` catch-up.
2. If stuck in `QUEUED` with `captureReadiness == "CAPTURE_READY"`, check `pekko_cdc_cluster_nodes_active{role="worker"}` and `cdc_activator_stuck_wake_hints_total`. A value of `0` workers or rising stuck wake hints indicates a Cluster Bootstrap/sharding connectivity issue between Capture and Worker pods.
3. If `retryCount > 0` and `runtimeHealth == "RETRYING"`, inspect `failureDetail` for transient source/target connection timeouts.

### State 3: Table Paused on Terminal or DDL Error

**Symptoms:**
- `GET /api/v1/cdc-tasks/{taskId}` shows `phase: "PAUSED"`, `runtimeHealth: "PAUSED"`, and a non-null `failureCode`.
- Sibling tables on the same Capture domain continue in `phase: "STREAMING"` without interruption.
- Because the subscription remains registered unless canceled or quota-evicted, monitor `cdc_capture_log_used_bytes` so a long-paused table does not pin shared-log GC indefinitely.

**Triage & recovery matrix by `failureCode`:**

| `failureCode` | Cause | Recovery Action |
|---|---|---|
| `OPERATOR_PAUSED` | Explicitly paused via `/pause` | Run `POST /api/v1/cdc-tasks/{taskId}/resume` once maintenance completes |
| `schema_incompatible` | Destructive/narrowing upstream DDL (`DROP COLUMN`, PK change, narrowing type) | Reconcile target DDL or configure `columnProjection`, then `POST .../resume` (or `POST .../resync` if schema diverged irreversibly) |
| `subscription_log_quota_exceeded` | Table lagged past `per-table-max-log-bytes`; Capture sealed `STOP` (`K`) to protect healthy tables | Fix downstream target bottleneck, then run `POST /api/v1/cdc-tasks/{taskId}/resync` under a new generation |
| `budget_exhausted` | Transient retry budget exhausted | Fix underlying DB/network fault; run `POST .../resume` (if journal revision is resumable) or `POST .../resync` |
| `release_unknown`, `commit_unknown`, `progress_unknown` | Unproven writer release or unknown commit outcome | `/resume` is intentionally blocked (`409 CONFLICT`); verify target table and `pekko_sync_cdc_group_ledger`, then cancel/resync once ownership is proven |

### State 4: Streaming with Consumer Backlog

**Symptoms:**
- `GET /api/v1/cdc-tasks/{taskId}` shows `phase: "STREAMING"`, `initializationEvidence: "STREAMING_ACTIVATED"`.
- `pekko_cdc_capture_next_seq - pekko_cdc_capture_ack_checkpoint_seq` grows, `cdc_capture_log_used_bytes` climbs, and `cdc_direct_push_hit_ratio` falls below `0.90` as Workers fall back to `log_poll`.

**Triage commands:**

```bash
# 1. Inspect sink phase latency breakdown and ledger retention health
curl -s http://<worker>:9090/metrics | grep -E '^(cdc_sink_phase_ms|cdc_ledger_|cdc_sink_commit_duration_seconds)'

# 2. Check cluster-wide ledger gap and Worker CPU/heap/GC
curl -s http://<capture>:8080/api/v1/cdc-cluster | jq '{directPushHitRatio, sinkP95Ms, sinkP99Ms, captureLedgers, nodes: [.nodes[] | {nodeId, role, activeEntities, heapUsedBytes, gcTimeMs}]}'
```

**Checks & remediation:**
1. If `cdc_sink_phase_ms{phase="ledgerClaim"}` is high and `cdc_ledger_rows_overdue > 0`, check `cdc_ledger_trim_failed_total` and remove any trigger or privilege restriction blocking retention deletes on `pekko_sync_cdc_group_ledger`.
2. If `cdc_sink_phase_ms{phase="applyEvents"|"commit"}` is high, inspect target MySQL `SHOW PROCESSLIST`, lock waits, and disk IOPS; verify `rewriteBatchedStatements=true` is enabled on the target JDBC URL.
3. If target MySQL has headroom but Worker CPU or `pekko_cdc_node_gc_time_ms_total` is saturated, scale `pekko-cdc-worker` replicas (`kubectl -n bigdata-lab scale deployment/pekko-cdc-worker --replicas=4`) so `LeastShardAllocationStrategy` rebalances hot `TableActor` shards.

---

## 4. Kubernetes Standard Deployment, Digest Pinning & Rollback Runbook

Production Kubernetes manifests live in [`support/deploy/kubernetes/cdc-runtime/`](../../support/deploy/kubernetes/cdc-runtime/kustomization.yaml).

### 4.1 Pre-Release Verification & CI Path Coverage

Before promoting a release candidate from [`.github/workflows/cdc-runtime.yml`](../../.github/workflows/cdc-runtime.yml):

1. **Verify module test coverage:** Confirm that changes in `common/**`, `storage/**`, `capture/**`, `worker/**`, and `support/deploy/kubernetes/cdc-runtime/**` all ran `python3 support/scripts/check-layout.py` and `sbt -batch 'Test / compile' testAll`. *(Note: if `storage/**` was modified without touching `common/capture/worker`, trigger `workflow_dispatch` or confirm `storage/**` is included in the workflow `paths` filter so storage fixes are never bypassed by CI.)*
2. **Verify symmetric cluster discovery:** Both [`capture-deployment.yaml`](../../support/deploy/kubernetes/cdc-runtime/capture-deployment.yaml) and [`worker-deployment.yaml`](../../support/deploy/kubernetes/cdc-runtime/worker-deployment.yaml) carry `pekko-cdc-cluster: "true"` and discover peers via `pekko-cdc-cluster-headless` so neither role can strand on a split island.
3. **Verify v1.0 baseline guardrails:**
   - `source-fence-v2 = false` in `application-cdc-runtime.conf` (do not claim automatic source fencing from dual replicas alone).
   - State MySQL (`L`/`J`/`D`) and Business Target MySQL (`T`) are separate instances (`CDC_TARGET_URL` distinct from `CDC_STATE_HOST`).
   - Base Kustomize render contains zero plaintext credentials and zero hardcoded business-domain endpoints.

### 4.2 Immutable Image Digest Pinning & Server-Side Dry-Run

Never deploy mutable tags (`:dev` or `:latest`) to production. Resolve and pin the exact GHCR SHA-256 digest produced by CI:

```bash
# 1. Resolve immutable digests from the verified commit SHA
COMMIT_SHA="<verified-40-char-sha>"
CAPTURE_DIGEST="$(docker buildx imagetools inspect "ghcr.io/xuxiaotuan/pekko-reference/cdc-capture:${COMMIT_SHA}" --format '{{json .Manifest.Digest}}' | tr -d '"')"
WORKER_DIGEST="$(docker buildx imagetools inspect "ghcr.io/xuxiaotuan/pekko-reference/cdc-worker:${COMMIT_SHA}" --format '{{json .Manifest.Digest}}' | tr -d '"')"

CAPTURE_REF="ghcr.io/xuxiaotuan/pekko-reference/cdc-capture@${CAPTURE_DIGEST}"
WORKER_REF="ghcr.io/xuxiaotuan/pekko-reference/cdc-worker@${WORKER_DIGEST}"

# 2. Record release metadata for rollback provenance
echo "CAPTURE_REF=${CAPTURE_REF}"
echo "WORKER_REF=${WORKER_REF}"

# 3. Render Kustomize manifests with pinned digests and audit before applying
kubectl kustomize support/deploy/kubernetes/cdc-runtime \
  | sed -e "s#ghcr.io/xuxiaotuan/pekko-reference/cdc-capture:dev#${CAPTURE_REF}#g" \
        -e "s#ghcr.io/xuxiaotuan/pekko-reference/cdc-worker:dev#${WORKER_REF}#g" \
  > /tmp/cdc-runtime-release.yaml

# 4. Confirm zero business secrets leaked and run server-side dry-run against target namespace ONLY
kubectl --context=<isolated-context> -n bigdata-lab apply --dry-run=server -f /tmp/cdc-runtime-release.yaml
```

### 4.3 Controlled Rollout & Single-Pod Restart Drill

Apply with server-side apply and monitor rollouts sequentially:

```bash
kubectl --context=<isolated-context> -n bigdata-lab apply \
  --server-side --field-manager=cdc-runtime-pipeline -f /tmp/cdc-runtime-release.yaml

kubectl --context=<isolated-context> -n bigdata-lab rollout status deployment/pekko-cdc-capture --timeout=180s
kubectl --context=<isolated-context> -n bigdata-lab rollout status deployment/pekko-cdc-worker --timeout=180s
```

Rollout invariants:
- `pekko-cdc-capture` uses `replicas: 2`, `maxUnavailable: 1, maxSurge: 0`, `terminationGracePeriodSeconds: 60`, and pod anti-affinity across nodes. Restarting the active Capture pod triggers single-active lease handover without halting Worker streaming.
- `pekko-cdc-worker` uses `replicas: 2`, `maxUnavailable: 0, maxSurge: 1`, and `terminationGracePeriodSeconds: 60`. New Worker pods pass `/ready` (`:8558`) before old pods terminate, rebalancing `TableActor` shards smoothly from `J` and `T`.
- Both deployments use `startupProbe` (`failureThreshold: 30, periodSeconds: 8` = 240s) so large-catalog startup projections never trigger premature liveness kills.

**Single-process restart drill (pre-release sign-off):**

```bash
# Restart one Capture pod and verify lease epoch increments and readiness returns to ADMISSION_READY
kubectl -n bigdata-lab delete pod "$(kubectl -n bigdata-lab get pod -l app=pekko-cdc-capture -o jsonpath='{.items[0].metadata.name}')"
kubectl -n bigdata-lab rollout status deployment/pekko-cdc-capture --timeout=180s
curl -s http://<capture>:8080/api/v1/cdc-captures | jq .

# Restart one Worker pod and verify active entities converge with zero paused tasks
kubectl -n bigdata-lab delete pod "$(kubectl -n bigdata-lab get pod -l app=pekko-cdc-worker -o jsonpath='{.items[0].metadata.name}')"
kubectl -n bigdata-lab rollout status deployment/pekko-cdc-worker --timeout=180s
curl -s http://<capture>:8080/api/v1/cdc-cluster | jq '{workerNodesActive, workerActiveEntities, tasksByPhase}'
```

### 4.4 Image & Configuration Rollback Procedure

If a release causes `ADMISSION_READY` failure, rising `PAUSED` tasks, or unexpected sink latency degradation:

#### Fast Image Rollback (Deployment Revision)

```bash
# Inspect recorded deployment revision history
kubectl -n bigdata-lab rollout history deployment/pekko-cdc-capture
kubectl -n bigdata-lab rollout history deployment/pekko-cdc-worker

# Roll back both roles to the previous verified revision
kubectl -n bigdata-lab rollout undo deployment/pekko-cdc-capture
kubectl -n bigdata-lab rollout undo deployment/pekko-cdc-worker

kubectl -n bigdata-lab rollout status deployment/pekko-cdc-capture --timeout=180s
kubectl -n bigdata-lab rollout status deployment/pekko-cdc-worker --timeout=180s
```

#### Full Manifest + ConfigMap Rollback (Git-Pinned Last-Known-Good)

Because `kustomization.yaml` sets `disableNameSuffixHash: true` on `pekko-cdc-capture-config` and `pekko-cdc-worker-config`, `kubectl rollout undo` reverts only the Pod template spec and **does not** revert modified ConfigMap files. To roll back configuration changes cleanly:

```bash
# 1. Check out the last-known-good Git tag or commit in a clean worktree
git show <last-known-good-sha>:support/deploy/kubernetes/cdc-runtime/application-cdc-runtime.conf > /tmp/lkg-capture.conf
git show <last-known-good-sha>:support/deploy/kubernetes/cdc-runtime/application-cdc-worker.conf > /tmp/lkg-worker.conf

# 2. Re-apply the archived last-known-good rendered manifest (includes both ConfigMaps and pinned digests)
kubectl --context=<isolated-context> -n bigdata-lab apply \
  --server-side --field-manager=cdc-runtime-pipeline -f /path/to/archive/cdc-runtime-<last-known-good-sha>.yaml

# 3. Force a controlled restart so pods reload the restored ConfigMap content
kubectl -n bigdata-lab rollout restart deployment/pekko-cdc-capture deployment/pekko-cdc-worker
kubectl -n bigdata-lab rollout status deployment/pekko-cdc-capture --timeout=180s
kubectl -n bigdata-lab rollout status deployment/pekko-cdc-worker --timeout=180s
```

#### Post-Rollback Sign-Off Checklist

1. `GET /api/v1/cdc-status` returns `ownerState: "ACTIVE"`.
2. `GET /api/v1/cdc-captures` returns `readiness: "ADMISSION_READY"` for every configured capture domain.
3. `GET /api/v1/cdc-cluster` shows expected `captureMastersActive` (`2`) and `workerNodesActive` (`>= 2`), with `pekko_cdc_capture_owner_epoch{state="ACTIVE"}` strictly monotonic.
4. `cdc_tasks_by_phase{phase="PAUSED"}` has zero unexpected increases and `pekko_cdc_capture_next_seq - pekko_cdc_capture_ack_checkpoint_seq` drains back to steady state.
5. For any table touched during an incident, run [`RowByRowReconciler`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/RowByRowReconciler.scala) against a quiescent cut and archive `diff.json` confirming `matched == true` (`missingInTargetCount == 0`, `extraInTargetCount == 0`, `fieldMismatchCount == 0`).
