# Live head-to-head benchmark harness (Pekko CDC vs Flink CDC 3.6)

Reproduces the 2026-12-09 measurements recorded in
[`results-2026-12-09/`](results-2026-12-09/summary.json) and in
[`docs/zh/research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../../../docs/zh/research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md).

## Preconditions

- `kubectl` context pointing at the target cluster, namespace `bigdata-lab`.
- The acceptance deployment (`pekko-cdc-capture`, `pekko-cdc-worker`) already running, and the
  control API reachable (default `http://127.0.0.1:31380`).
- Endpoints and credentials from [`env.example.sh`](env.example.sh) — copy it to `env.sh`, fill it in, and
  `source` it before running anything. **No address or password is stored in this directory**: the harness
  takes them from the environment so the repository carries no cluster topology.
- Flink comparing stack deployed from [`flink-bench.yaml`](flink-bench.yaml) with the three jars
  (`flink-sql-connector-mysql-cdc-3.6.0-1.20.jar`, `flink-connector-jdbc-3.4.0-1.20.jar`,
  `mysql-connector-j-8.4.0.jar`) on the node at `/tmp/flink-bench/jars`.

## Scripts

| File | Purpose |
| :--- | :--- |
| `bench.py` | Load generator and measurement harness (`fixtures`, `seed`, `register`, `burst`, `pekko`, `watch`). |
| `reset_pair.sh` | Recreates one source table and its `_mirror` target, and clears the stale bootstrap claim. |
| `run_stress.sh` | 19,980-row / 148-transaction burst with no inter-transaction gap. |
| `flink_job.sh` | Submits one Flink CDC MySQL → JDBC job for a single table. |
| `flink-bench.yaml` | 1 × JobManager + 2 × TaskManager with the connector jars mounted from the node. |
| `restore.sh` | Cancels benchmark tasks, drops benchmark tables, deletes the Flink stack. |
| `chaos/` | Poison-DDL blast radius, `SIGKILL` failover, dynamic-add and concurrency-capacity probes. See [`chaos/README.md`](chaos/README.md). |
| `env.example.sh` | Endpoint contract (`SRC_*`, `TGT_*`, `CDC_API`, `NS`, `JM`). Copy to `env.sh` and `source` it. |
| `target_commit_probe.py` | Measures the raw MySQL cost of one Pekko-shaped batch commit (row upsert + ledger receipt) to separate database cost from Pekko-side overhead. |
| `ledger_lookup_probe.py` | Times the bare `SELECT group_id, evidence ... WHERE group_id IN (...)` on the ledger PK, isolated from the apply engine. |
| `ledger_concurrency_probe.py` | Repeats the same lookup at 1 / 2 / 4 / 8 concurrent connections to expose database-side contention. |
| `probes/Ledger*.java` | Four JDBC probes that isolate the group-ledger insert cost. See [`ledger-insert-probe.md`](ledger-insert-probe.md) — the decisive result is that the same 277 rows cost `12 ms` with sequential keys and `205 ms` with random SHA-256 keys on the same table. |
| `target-mysql.yaml` | A dedicated, PVC-optional benchmark target MySQL. The acceptance instance is `cpu 1 / memory 1Gi` with an `emptyDir` volume and also serves the control plane, which is why an unchanged binary measures `1,416` and `2,432 rows/s` minutes apart. |
| `abba.sh` | Interleaved A/B runner. Alternates the arms (A B B A ...) and reports the per-round ratio plus each arm's median, so host drift cancels instead of biasing one arm. |

## Measurement contract

Every figure in the results directory is produced by the same loop:

1. The generator commits one transaction and records the wall-clock time of `COMMIT`.
2. A reader polls `SELECT COUNT(*) ... WHERE id >= base AND id < base + rows` every 20 ms.
3. A transaction's latency is the first poll where its cumulative expected count is visible.
4. Throughput is `rows / (last visible - first commit)`.

> [!IMPORTANT]
> Counting **must** be scoped by id range. An unscoped `COUNT(*)` counts rows left by warm-up
> runs, so convergence appears to finish early and throughput is inflated. The earlier
> unscoped runs were discarded for exactly this reason; only `burst5k*`, `finalA_stress` and
> `finalB_stress` are valid and archived here.

## Known interference to avoid

- **The group ledger must stay bounded, or throughput drops by ~2x.** Its primary key is a random digest, so each
  insert lands on a different B+tree leaf page. Measured on the same table with the same 277 rows: sequential keys
  `12 ms`, random digest keys `205 ms` (`17x`). Once the table stops fitting in what the instance keeps readable
  (128 MB `innodb_buffer_pool_size`, shared with `L` and every table's `J`), that becomes one disk read per row.
  A deployment had 730,405 ledger rows with 100% past retention because a `BEFORE DELETE` trigger raised
  `SQLSTATE 45000` and the apply engine swallowed it. Check `cdc_ledger_rows` and `cdc_ledger_trim_failed_total`
  before trusting any throughput number, and empty the ledger before a measurement series:

  ```sql
  -- only after applying common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql
  TRUNCATE TABLE pekko_sync_cdc_group_ledger;
  ```

  Observed effect, same binary and config: 487,864 ledger rows -> `1,363 rows/s`; empty ledger -> `2,789` and
  `3,429 rows/s`.

- **The target MySQL is the control-plane MySQL.** `state-mysql` in namespace `cdc-runtime-acceptance` is capped at
  `cpu 1 / memory 1Gi`, runs on an `emptyDir` volume, and holds the control tables, the capture shared log `$L$`,
  the per-table journals `$J$` *and* the benchmark target tables. Every control-plane write competes with the
  measured workload. Bringing up `target-mysql.yaml` and pointing the task at it is the only way to attribute a
  remaining gap to Pekko rather than to that instance.
- **The same binary is bimodal.** Across eight same-shape runs the end-to-end throughput splits into a `~1,400` and a `~2,800 rows/s`
  mode with no configuration change in between (`fixPOST_r*`, `d70_D*`, `fixP71_r*`). Slow runs show `srcGap` P95 and `commit` P99 both
  leaving the millisecond range, i.e. reader and writer degrade together. Treat any single run as a sample, never as a ceiling.
- Run one arm at a time; concurrent arms share one node and one 1 GiB MySQL target.
- Flink needs a globally unique `server-id` per job. Reusing a range leaves the previous job in
  `RESTARTING` with `Error 1236` (server-id conflict). Always cancel and wait for
  `No running jobs` before resubmitting, and pick a fresh range.
- `reset_pair.sh` must not run while another arm is measuring, otherwise the table is dropped
  underneath the reader (`ERROR 1146`). Serialise with `flock`.
