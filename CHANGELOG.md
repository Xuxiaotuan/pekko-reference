# Changelog

All notable architectural milestones and releases of **Pekko CDC** are documented in this file.

## [1.0.0-rc2] — 2026-12-09

Kernel fixes found by running the system under load, plus a same-footprint re-measurement that corrected
three claims the previous release note had inherited from a larger deployment.

### Fixed
- **A single malformed binlog marker can no longer take the capture node down.** `require` on a twice-observed
  END marker escalated to `FatalCaptureExitReason`, so one bad frame interrupted **every** table on that source
  instance. Marker binding is now idempotent (the persisted fence wins) and a callback-routing fallback keeps one
  bad marker local to its table.
- **Group-ledger retention actually deletes, and says so when it cannot.** `ledger-retention-minutes = 60` was
  configured but a `BEFORE DELETE` trigger raised `SQLSTATE 45000` and the apply engine swallowed it with
  `NonFatal => ()`, so 730,405 rows (100% overdue, 1.35 GB) looked exactly like a healthy empty ledger. Because
  the ledger's primary key is a random SHA-256 digest, an oversized table turns every insert into a random B+tree
  page read: same table, same 277 rows, sequential keys `12 ms` vs random digest keys `205 ms` (`17x`). Retention
  now drains in bounded batches, exports `cdc_ledger_rows` / `cdc_ledger_trim_failed_total`, and WARNs once on a
  refused delete. Migration: `common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql`.
- **Ledger retention also runs when nothing is being written.** It was only driven from the apply path, so an idle
  deployment kept rows indefinitely (observed: 8 hours of rows against a 60-minute setting,
  `cdc_ledger_trim_deleted_total = 0`). The worker's periodic reconciler now triggers a pass per configured
  MySQL target; the one-pass-per-minute-per-database and single-flight guarantees are unchanged.
- **Re-subscribing a previously-used table no longer defers forever.** Two independent causes:
  (a) `verifyChain` read each `ACK` link *before* consulting the folded checkpoint anchor, so a link reclaimed by
  partition GC threw `capture proof references a missing frame` — and because admission binds `D` through the same
  verification, the subscription was retried and deferred on every reconcile with no error surfaced. A gap that is
  strictly older than every surviving `ACK`, or older than the anchor, is now accepted as a truncated-but-sound
  proof; a gap above the anchor still fails closed.
  (b) a consumer row left behind by a cancelled subscription whose `journal_floor` frame had been reclaimed made
  admission impossible; such rows are now released and re-admitted (a live subscription in the same state still
  fails closed), and consumer rows of terminally cancelled subscriptions are dropped by GC so they stop
  accumulating (29 of 74 rows were orphaned on one deployment).

### Added
- **Always-on sink phase telemetry.** The 13 commit phases are exported as Prometheus gauges with a fixed sample
  ring (`cdc_sink_phase_ms{phase,quantile}`, `cdc_sink_phase_events_total`) instead of only existing in a debug log.
  Extracted into `CdcSinkTelemetry.scala` to keep both modules under the 700-line invariant.
- **Chaos harness for the isolation claims** (`support/benchmark/live/chaos/`): capacity, poison-DDL blast radius,
  capture `SIGKILL` failover, and dynamic table add, plus the shared `bench_lib.sh` driver.
- **Same-footprint campaign scripts and raw results** (`full_pekko.sh`, `full_flink.sh`, `snap_parallel.sh`,
  `results-2026-12-09/full/*.json`) so every published number traces to a file.

### Changed — claims re-measured on one node, one cgroup limit, one MySQL pair
- Snapshot `35,585 rows/s` -> **`11,839 rows/s`** (`10.81 s` for 128k rows). Against Flink at matched parallelism
  the lead is **`1.16x`**, not `3.06x`; Flink's first row is faster (`8.59 s` vs `9.88 s`) and Pekko's real edge is
  tail convergence (`0.93 s` vs `3.93 s`).
- Capture failover: `542 ms` measured graceful rollout to binlog takeover, not end-to-end. Under its own definition
  it is **`3,570 ms`** median; `SIGKILL` to target catch-up is **`33.9 s`** (no data loss). Dynamic add `~320 ms` ->
  **`3,604 ms`** median.
  Both are still faster than a Flink savepoint restart, but neither is sub-second and both must be re-derived on the
  four-node HA topology they originally came from.
- Sustained-stress latency is at parity (P50 `1,787` vs `1,769 ms`, P95 better on Pekko); burst throughput remains
  `1.39x` behind. Resident memory at minimum-Flink scale is **`1.71x` larger** (`1,572 MiB` / 4 pods vs `920 MiB` /
  3 pods), so the `45%~78% lower` claim only holds against a Paimon-scale Flink.
- Poison-DDL blast radius **did** reproduce: 5 healthy tables kept writing with zero worker restarts while the
  poisoned table reached `PAUSED`.

### Corrected — there is no warm-standby entity, and two of my own fixes were reverted
Splitting a takeover into intervals on a settled four-member cluster shows what the single number hid:

| interval | measured |
| --- | ---: |
| delete -> member removed | ~2.1 s (cluster leave convergence) |
| member removed -> lease recovered | ~0.25 s (shard re-allocation + acquire fallback) |
| lease recovered -> domain usable | ~2.5 s (store init, startup GC, Debezium start) |

`CaptureDomainSharding` is a Cluster Sharding entity with a single active incarnation: after a takeover one
capture pod logs `activated captureId=primary` and the other logs nothing. The standby hosts no entity, so
nothing there can observe a lock release, and the documented "warm standby, instant handoff" describes an
intent rather than the implementation.

Two changes were therefore tried, measured and reverted: moving the lease-release shutdown task to the first
phase (2,089 ms vs a 2,002 ms baseline median - no effect, and there is no entity to consume an earlier
release), and, earlier, a self-driven standby probe whose apparent 3.57 s -> 1.86 s improvement came from a
contaminated baseline rather than from the change. What does help is keeping the bounded fast-retry inside the
~250 ms re-allocation window and reconciling 200 ms after election instead of 2 s.

Two measurement-protocol defects were found and are now blocked in the harness: measuring during a rollout
(the 27.7 s and 34.3 s outliers both had `ready-captures=1` and `Member removed` spaced exactly 20 s apart,
i.e. SBR `stable-after`), and picking the victim as "the oldest pod" when ownership had drifted (one run
"measured" 382 ms by deleting a pod that held no lease).

### Changed — capture ownership is local, and the lease is the authority

Capture domains no longer live in a Cluster Sharding entity. Every capture pod now runs a local domain actor per
capture (`LocalCaptureDomains`) and decides ownership from the lease row plus the previous owner's session-scoped
`GET_LOCK`, probed every 200 ms. `CaptureDomainSharding` is deleted.

Why: a Cluster Sharding entity has **one active incarnation**, so the idle pod hosted no actor at all and could
not observe anything. It learned it was wanted only when gossip removed the dead member and the shard was
re-allocated - `~2.1 s` of every handoff, and outside this codebase.

| definition | before | after |
| --- | ---: | ---: |
| delete -> successor's domain started (graceful) | `4,621 ms` median | **`2,523 ms`** median |
| delete -> post-kill row visible in the target | `6,021 ms` median | **`5,308 ms`** median |
| delete -> new owner holds the lease | not separately observable (gossip-gated) | **`514 ms`** graceful, `245-466 ms` `SIGKILL` |

The successor's own work is now `~2.0 s` and visible in one line: acquire `29-72 ms`, store init `50-80 ms`,
startup GC `200-311 ms`, **Debezium engine start `1,528-2,087 ms`**. So the *election* is sub-second and the
*data path* is not: the remaining two seconds are the engine starting, and the last two more are the first batch
being read and applied. Getting below that would mean a second binlog connection, which this design refuses to
create. Raw log: `support/benchmark/live/chaos/results/2026-12-09-local-election.log`.

Three defects were found by measuring, and all three are worth knowing:

- **The probe first asked the wrong server.** `IS_USED_LOCK` was queried on the *source* connection, but
  `SharedMySQLCapture.acquireStateOwnerSession` takes the lock on the **state** connection. The probe therefore
  always answered "free", every idle pod stole the lease once per heartbeat, and `owner_epoch` reached 1393 in
  under a minute. Lock name and target server now come from one place (`SourceCaptureEngineFactory`), shared with
  the engines, so they cannot drift.
- **A cleanly stopped pod could leave the capture unowned.** `beginDrain` released with state `DRAINING`, which
  also clears `lease_expires_at`; the takeover path did not accept `DRAINING` at all, so the row stayed there
  with nobody willing to take it. `DRAINING` is now a first-class state with a bounded grace deadline, and a
  deadline-less drain (the old shape) is treated as drained.
- **`GET_LOCK` cannot detect a killed owner.** MySQL keeps a silently dead client - killed container, SNAT'd
  socket - in `Sleep` and keeps its user locks until TCP keepalive gives up; measured on this cluster, the pod
  had been gone and `IS_USED_LOCK` still returned connection `48531` **51 s** later. The lease TTL is therefore the
  authority (`2 s`, heartbeat `500 ms`) and the lock is only a fast path that can enable a takeover, never block
  one. This also retires the old `owner recovered after source lock release` path as a latency claim.

The probe interval and the acquire grace are operator knobs: `pekko.cdc.capture.handoff.probe-interval-ms` (default
`200`) and `pekko.cdc.capture.handoff.acquire-grace-ms` (default `8000`, how long an `ACQUIRING` peer is believed
to be alive before its bootstrap may be stolen).

**This is where the architecture stops, by decision.** The remaining `~2.0 s` of a takeover is the successor
starting a Debezium engine, and the only way to remove it is a pre-warmed standby reader - which needs a second
physical binlog connection on the source. `1 connection per source instance` is the promise this system makes to
the source (load, grants, and `server_id` hygiene), so it is not traded away for a few seconds of failure window.
`2.5 s` to a usable domain and `5.3 s` to a row is therefore the end of this direction, not a backlog item;
going lower would mean changing the trade-off, not optimising the implementation.

### Fixed — a failover used to be able to leave a table `PAUSED` for good

The symptom was always the same line, repeated on every retry until an operator intervened:

```
IllegalArgumentException: requirement failed: bootstrap replay target claim missing or changed
```

Two separate defects sat behind it. Both are only reachable once a table stops being `STREAMING`, which is why a
failover is where they surfaced — but the failover was not the cause.

1. **A missing claim row was read as "another task owns this target".** `BootstrapReplaySink` is bound twice:
   `CoalescePhase.Replaying` for bootstrap replay **and** `CoalescePhase.Streaming` for the tail. So
   `beforeTargetWrite` re-asserted the `pekko_bootstrap_targets` row on **every incremental batch**, long after
   bootstrap had finished. If that row was gone — operator cleanup, a released subscription, a target restored
   from backup — every batch threw and the actor paused with the journal, the target data and
   `initializationEvidence` all intact. An absent row cannot mean "someone else owns it": it means **nobody**
   does. The sink now re-adopts an orphaned target inside the batch transaction (one WARN, then normal service);
   a row owned by a *different* `bootstrap_id` is still fatal, and bootstrap replay still refuses an absent
   claim, because adopting there would let two initializations interleave writes.
   `BootstrapClaimAdoptionSpec` pins all four cases (present / absent+streaming / absent+replaying /
   foreign owner). Live check on `bench-86`: the row was deleted under a streaming table, the next batch logged
   `re-adopted target=target_rows_p0`, the marker row reached the target, and the table never left
   `STREAMING / HEALTHY` (22:26:50).
2. **`resume` and the activator could choose "full bootstrap" where "resume" was meant.** The activator asked
   `task.phase == STREAMING` and `resume` used the actor's in-memory `wasStreaming`; after a failover both are
   volatile or lossy. The `Start` path is destructive against an already-populated target — it either fails on
   `target already belongs to another initialization`, or rewrites the target when the task carries
   `replacesTaskId`. Both decision points now key off durable evidence instead:
   `wakeWithRecovery(phase, initializationEvidence)` and `Resume(replyTo, recoverOnly)`. `WakeDecisionSpec`
   covers every phase with and without evidence.

### Measured — what a takeover costs end to end

`chaos/t2e_takeover_dataflow.sh`: delete the pod that actually holds the capture lease, then time a row written
400 ms **after** the kill until it is visible in the target.

| sample | delete -> row | write -> row |
| --- | ---: | ---: |
| 1 | 6,017 ms | 5,473 ms |
| 2 | 6,496 ms | 5,946 ms |
| 3 | 6,021 ms | 5,494 ms |
| **median** | **6,021 ms** | **5,494 ms** |

3/3 samples, 0 misses, raw log committed at
`support/benchmark/live/chaos/results/2026-12-09-takeover-dataflow.log`. Preflight required 2 ready captures and
0 unreachable members, a warm-up row was proven replicated *before* each kill, and the victim was resolved from
capture activity rather than pod age. This is a **third** definition and is not comparable with `542 ms`
(switchover -> binlog takeover), `~2.4 s` (lease recovered) or `~2.5 s` (domain usable): none of those wait for
a row written during the gap.

### Fixed — failover latency was driven by two timers, not by the architecture
Measured handoff spent **2.03 s of its 3.49 s** waiting for the activator to send its first `EnsureActive`
after election, and the remaining time waiting out a fixed 2 s lease-busy backoff. Neither is inherent.

- `HandoffRetryPolicy` retries a busy lease every **200 ms** for a bounded window (15 attempts ~ 3 s, enough
  for a pod to exit), then falls back to the 2 s steady cadence so a capture legitimately owned by another
  live pod is not polled forever. Activation *failures* keep the conservative 3 s delay and do not consume
  the handoff budget.
- The activator's first reconcile after election is now **200 ms** instead of 2 s.

Same script, same topology: **3,570 ms -> 1,857 ms median** (n=5), with every non-outlier sample under
2.8 s against a floor of 2.97 s before.

### Fixed — `cdc_worker_active_entities` could report 0 while tables were streaming
Two owners report the same table's materialization and their windows overlap: `runTableBootstrap` releases the
table when the bootstrap future completes, `buildTableGraph` takes its own reference at almost the same
moment. With a plain set, whichever callback ran last won, so an actively streaming table could be erased.
`EntityHotness` reference-counts per owner, and a release can never drive the count negative. Live check:
four tables under write across two workers now report `2 + 2 = 4` entities.

Note this does **not** make an idle passivated table count — a streaming table with zero lag has no
materialized actor by design, and reporting `0` for it is correct.

### Failover: the old figure measured a different event
`542 ms` was introduced in `aabd46e` as "rolling switchover -> **binlog takeover**" — a graceful `SIGTERM`
rollout, stopping the clock when the standby owns the source stream. It was never `SIGKILL` -> target catch-up.
Re-measured under its own definition (`chaos/t2b_rolling_takeover.sh`, timed off the capture's own
`owner recovered after source lock release` line): **`3,570 ms` median**, n=5, `2,971 - 4,950 ms`.

The cause is structural, not noise: handoff is poll-driven. `CaptureDomainSharding` ticks a heartbeat every
1 s, and when the lease is still held it arms a *single* 2 s `RetryAcquire` timer (3 s on activation failure),
so the standby almost always waits out the full backoff. `542 ms` is only reachable when the 1 s heartbeat
happens to land after the lock is already free — a lucky sample, not the median. The ~10x between the two
definitions is consumer re-admission plus replay, not switchover cost.

One sample measured `27.8 s` and was initially blamed on SBR waiting out `stable-after = 20 s`. That was
wrong, and the correction matters more than the number: the harness now snapshots cluster shape at handoff,
and five further runs gave `984 / 1,420 / 2,281 / 2,347 / 3,168 ms` -- one of them `984 ms` while the deleted
pod was still listed `unreachable`. The lease handoff does not wait for downing. The outlier is therefore
unexplained, not diagnosed, and every run now logs `membership at takeover: members=N unreachable=M` so a
recurrence is attributable in one line.

SBR strategy and stable-after became overridable (PEKKO_SBR_ACTIVE_STRATEGY, PEKKO_SBR_STABLE_AFTER) with
the defaults unchanged. keep-majority is correct from three nodes up and undecidable at exactly two, where
keep-oldest is the documented choice; capture write exclusion is a MySQL GET_LOCK rather than cluster
membership, so switching cannot produce two active writers. It stays an operator decision rather than a new
default because it would be the wrong choice on an odd-sized cluster.

### Confirmed by a 4x-resource control
Re-running both retracted experiments with every pod at `cpu 4 / memory 4Gi` on the same 4-pod topology gave
`SIGKILL` catch-up **`33.0 s`** and dynamic-add median **`3,405 ms`** — identical, within noise, to the `cpu 1`
figures (`33.9 s` / `3,604 ms`). So the distance to `542 ms` / `~320 ms` is **not** CPU or memory starvation; those
numbers must come from a different measurement definition (lease handoff only) or a different topology. Raising
`requests` instead of only `limits` made the pods unschedulable (`Insufficient cpu`), which is worth knowing before
anyone else tries this.

### Known limitations
- The two-node footprint carries **6 concurrent tables** (`snapshot-steps + tail-steps` = 4 per worker by default).
- Cold-table `0 B` is still supported only by the controlled JVM suite; the live footprint cannot reach 10,000 tables.
- Restarting only the worker deployment deadlocks the cluster singleton; restart capture together with it.
- `cdc_worker_active_entities` under-reports (shows `0`/`1` while several tables stream).
- **`STREAMING / HEALTHY` does not mean "in sync".** If a table stays paused long enough for the shared log's
  frames to be trimmed, `Resume` reattaches at its durable cursor and *waits* — the hole cannot be replayed, and
  the task keeps reporting `STREAMING / HEALTHY` with a frozen `journalRevision`. Measured on
  `source_rows_p0`: **884 of 4,505** source rows were missing while the task read healthy for seven minutes.
  `Resync` is the remedy (fresh bootstrap): `QUEUED -> STREAMING` in ~5 s, target `3,621 -> 4,505` rows.
  Anything that must be exact should compare counts — which is what `t2e_takeover_dataflow.sh` does before it
  agrees to measure a table.

## [1.0.0-rc1] — 2026-12-05

### Highlights
- **Flink JobManager / TaskManager Role Split Across Three Compiler-Isolated Modules (`common` / `capture` / `worker`)**:
  - `pekko-cdc-common`: shared domain algebra, `cdc.spi` dialect interfaces, `cdc.control` task catalog & cluster telemetry store (`pekko_cdc_cluster_nodes_v1`), fenced JDBC pools, range-partitioned shared log (`L`), event-sourced table journal (`J`), and cluster wire protocol (zero `io.debezium` or `pekko-http` dependencies).
  - `pekko-cdc-capture` (**Master Coordinator & Source Manager**): exclusive owner of `io.debezium` and `pekko-http`, hosting the global REST Control Plane (`/api/v1/*`), `/api/v1/cdc-cluster` node aggregation, Flink/Spark-style Master Runtime Web UI (`:8080/ui`), active/warm-standby `CaptureDomainSharding`, and `Link_buf` prefix callback barrier.
  - `pekko-cdc-worker` (**Headless Elastic TaskManager**): pure background execution node hosting sharded `TableActor` entities with 30-minute cold-table passivation (`Passivate`), distributed lockless `SnapshotChunkWorker` pool, `:9090/metrics` exporter, and multi-dialect target sinks (**zero `io.debezium` JARs and zero `pekko-http` JARs at runtime**).

### Added
- **Built-in Real-Time Runtime Web UI (`GET /ui`) & CLI (`support/scripts/cdc-ctl.sh`)**:
  - Zero-CDN, offline-ready live console displaying `D -> L -> J -> T` pipeline telemetry, throughput sparklines, hot vs passivated `TableActor` counts, upstream catalog table discovery, regex batch onboarding, and per-table `Pause / Resume / Resync / Cancel` controls.
- **Batch Table Discovery & Full Lifecycle Control Plane**:
  - `GET /api/v1/cdc-captures/{captureId}/tables?pattern=` for upstream PK-table discovery.
  - `POST /api/v1/cdc-tasks/batch` for regex/list multi-table onboarding in one HTTP call.
  - `POST /api/v1/cdc-tasks/{taskId}/{pause,resume,resync}` for zero-data-loss day-2 operations.
- **Pluggable `cdc.spi` Extension Layer & Multi-Dialect Target Routing (`mysql | postgres`)**:
  - `SourceCaptureEngine`, `SnapshotSourceReader`, `SinkApplyEngine`, and `TargetSchemaEvolver` traits.
  - `PostgresSinkApplyEngine` (`INSERT ... ON CONFLICT DO UPDATE` + co-committed ledger) and `BootstrapTarget(dialect = "postgres")`, dynamically routable per task via `pekko.cdc.cdc-platform.targets` and `targetId`.
- **Rolling `RANGE (seq)` Shared-Log Partitioning & $O(1)$ `DROP PARTITION` Reclamation**:
  - `CaptureLogPartitionManager` pre-splits ahead-of-write windows via $O(1)$ `REORGANIZE PARTITION p_max`, rescues long-lived control metadata (`PROFILE / SCHEMA / BARRIER / B_INTENT` & pinned `ACK`s) into `pekko_capture_log_pinned`, and unlinks consumed partitions via `DROP PARTITION` with zero InnoDB undo-log churn.
- **Low-Allocation Streaming Codec (`CdcFastJson`)**:
  - Jackson strict streaming parser + `ThreadLocal` SHA-256 & `StringBuilder` canonical serializer preserving 100% byte-for-byte digest compatibility while eliminating intermediate AST allocations.
- **Observability, Quickstart, Chaos & 500-Table Pareto Benchmark Suites**:
  - Prometheus `/metrics` with `cdc_sink_commit_duration_seconds` latency histograms + [`support/grafana/pekko-cdc-overview.json`](support/grafana/pekko-cdc-overview.json).
  - One-command local Docker Compose verification ([`support/deploy/local/quickstart.sh`](support/deploy/local/quickstart.sh)).
  - 500-table Pareto skewed benchmark & row-level CRC32 XOR verifier ([`support/benchmark/pareto-500-tables.py`](support/benchmark/pareto-500-tables.py)) and 5-scenario Kubernetes chaos suite ([`support/chaos/k8s-chaos-verify.sh`](support/chaos/k8s-chaos-verify.sh)).
- **Open-Source Licensing & Bilingual Technical Deep-Dive Series**:
  - Licensed under [Apache License, Version 2.0](LICENSE) with 5 English ([`docs/articles/`](docs/articles/README.md)) and 5 Chinese ([`docs/zh/articles/`](docs/zh/articles/README.md)) kernel design articles.
