# Pekko CDC

**Distributed, Actor-Sharded Resident Change Data Capture Engine for Multi-Table OLTP Replication**
Built on **Scala 2.13 · Java 17 · Apache Pekko 1.1.3 · Debezium 3.6** · Licensed under **[Apache-2.0](LICENSE)**

**[简体中文 README](docs/zh/README.md)** · [Architecture & SPI Guide](docs/guide/architecture.md) · [Consistency Contract](docs/guide/consistency.md) · [Support Matrix](docs/guide/support-matrix.md) · [Configuration Reference](docs/guide/configuration.md) · [Deployment Guide](docs/guide/deployment.md) · [Operations Runbook](docs/guide/operations.md) · [v0.9 Freeze](docs/releases/v0.9-freeze.md) · [Design Deep-Dive Series (EN)](docs/articles/README.md) · [内核设计系列 (中文)](docs/zh/articles/README.md) · [Changelog](CHANGELOG.md)

---

## Why Pekko CDC?

Traditional stream-compute CDC pipelines model synchronization jobs as monolithic operator graphs coordinated by global Chandy-Lamport barriers. When replicating **hundreds or thousands of resident tables** from an online OLTP MySQL instance—with dynamic table onboarding, Pareto-skewed write traffic (80%+ tables cold at any moment), and occasional incompatible `ALTER TABLE` statements—global operator topologies suffer from binlog connection multiplication, job-wide checkpoint stalls, and high resident JVM heap overhead.

**Pekko CDC** decouples **single-connection upstream binlog capture (`Capture`)** from **per-table sharded state-machine execution (`Worker`)**:

![Pekko CDC Sharded Actor Architecture & Four State Domains](docs/assets/arch-overview.svg)

- **One Binlog Connection per Upstream Instance (`LocalCaptureDomains` + `SharedMySQLCapture`)**: Each capture pod runs a local lease contender (`FencedJdbc` epoch fencing + `2 s` TTL); the active owner reads the upstream replication stream once, pairs cross-callback primary-key updates (`Link_buf`) into atomic transaction groups via a zero-AST Jackson streaming codec (`CdcFastJson`), fuses single-callback `GROUP` appends + `last_group_seq` + cryptographic `ACK` frames into one `state-mysql` transaction (`appendBatchAndCover`), reclaims historical segments in $O(1)$ via `RANGE (seq)` `DROP PARTITION` after rescuing control frames, and pushes fast-path batches directly over **Pekko Artery TCP (`1,000 / 1,000` direct-push hit rate on both cold-waking and resident 1,000-table bursts)**.
- **Per-Table Sharded Entities with Zero Cold-Table Heap (`TableActor`)**: Each subscribed table runs as an isolated 9-state functional `TableActor` entity across headless `pekko-cdc-worker` pods—supporting non-blocking `createStreamingAsync` materialization with pre-seeded cold-wake push frames (`initialPushed`), `pause / resume / resync / cancel` lifecycle controls, isolated exponential-backoff self-healing, fail-closed online DDL evolution, and automatic 3-minute idle passivation (`180s` default, overridable via `CDC_IDLE_PASSIVATE_AFTER`, `Passivate` -> **`0 B` JVM heap**).
- **Lockless Parallel Snapshot, `F = B` Empty-Table Fast Cutover & `(B, F]` Convergence (`SnapshotChunkWorker`)**: Non-empty tables are split across wave-aligned composite/unsigned primary-key tuple boundaries without `FLUSH TABLES WITH READ LOCK` and streamed directly into target tables (`3.582 - 8.706 s` median on 128,000 rows vs. Flink `p=4` `12.79 - 12.84 s`), while empty tables take a zero-row `F = B` direct cutover combined with `SUBSCRIBE_BATCH / F_BATCH` batched markers—powering **100% cold-start and live `SAME_CUT` 128-bit XOR-hash verification across `19,996` MySQL table pairs with `0` discrepancies**.
- **Effectively-Once Without Distributed XA (`D / L / J / T`)**: Target multi-row `INSERT VALUES` / `DELETE IN` DML and a 64-byte SHA-256 optimistic savepoint group receipt (`pekko_sync_cdc_group_ledger`) commit atomically in the same local target transaction (`T`, trimmed safely under dual `TTL + scope_floor` guards verified in a 65-minute 770-round MySQL 8.0.36 soak), enabling **81.1%+ journal write coalescing (`J`, with optional `DurableStateBootstrapJournal`)**, $K=4$ `SubSpanBatchPipeline` + `parsePreboundCanonical` intra-table concurrency, and pluggable **`pekko-wal`** primary shared log (**`6,066.59 rows/s` median / `6,122.22 rows/s` peak** on 2-core equal-resource burst — `1.71x` vs. Flink CDC with `178 MiB` lower RAM), plus deterministic recovery from ambiguous network drops (`SQLState 08S01 -> CommitUnknown`).

---

## Built-in Pekko Actor Runtime Console (`/ui` & `/metrics`)

`pekko-cdc-capture` serves a built-in, zero-dependency Runtime Web Console (`:8080/ui`) and Prometheus telemetry endpoint (`:8080/metrics`) backed by live Pekko Cluster Sharding metadata and non-waking Artery actor introspection (`InspectActor`):

### 1. Physical Cluster Pods, Shard Routing & Artery Bus (`Layer 1`)
Visualizes active vs. idle `Capture` pods (`CaptureDomainActor` lease epoch & watermarks; the idle pod holds no entity), headless `Worker` pods (`ShardedTaskActivator` ClusterSingleton, `SnapshotChunkWorker` Receptionist pool, materialized `TableActor` shards), and the `0 B JVM Heap` passivated subscription pool:

![Pekko CDC Cluster Topology Console](docs/assets/ui-cluster-topology.png)

### 2. Per-Table Closed-Loop Four-Domain DAG (`Layer 2`)
Drills into any table subscription to inspect both decoupled loops: upstream capture (`Source Binlog -> CaptureDomainActor -> SharedLog L + Source ACK -> Offset D [async flush]`) and downstream table execution (`SharedLog L / Artery Fast-Path -> TableActor -> Atomic Target T -> Coalesced Journal J -> Table ACK -> L GC Watermark`):

![Pekko CDC Per-Table Closed-Loop Pipeline DAG](docs/assets/ui-table-pipeline-dag.png)

### 3. Live Pekko Typed Actor & Mailbox Introspection (`Artery TCP`)
Queries materialized `TableActor` entities across Worker pods over Pekko Artery TCP (`/api/v1/cdc-tasks/{id}/actor-detail`) to inspect live incarnation `#UID`, FSM behavior state, dispatcher, 3-minute idle passivation countdown (default `180s`, overridable via `CDC_IDLE_PASSIVATE_AFTER`), Artery push counters, and child actor supervision hierarchy—without waking cold passivated entities:

![Pekko CDC Live Typed Actor & Mailbox Introspection](docs/assets/ui-actor-introspection.png)

---

## Architectural Positioning & Empirical Highlights

![Unit of Fate Comparison: Flink CDC vs Pekko CDC](docs/assets/pekko-vs-flink-architecture.svg)

### Empirical Head-to-Head vs. Flink CDC 3.6 & 10k-Table Scale Summary (historical baselines bound to `b33fd88` / `6fe4c32`, 2026-12-09 to 12-15)

> [!NOTE]
> All benchmark and failover figures below are bound to their recorded historical Git commits (`b33fd88`, `6fe4c32`, and the 2026-12-09 to 2026-12-15 logs) and do **not** represent live 3-database cluster measurements of the `v0.9` freeze candidate (`ff0e1f2` + freeze wave). See [`docs/releases/v0.9-freeze.md`](docs/releases/v0.9-freeze.md) for current candidate status (`pending_live_execution`).

Two complementary benchmark harnesses anchor every claim below:
1. **Strictly Equal Total-Resource Local Container Benchmark (`36` alternating runs, 2026-12-14 to 12-15)**: Both engines capped to **3 containers at `1,536 MiB` RAM each** (`1 Capture + 1 Worker + 1 state-mysql` vs. `1 JM + 1 TM + 1 SQL Gateway`) against identical source/target MySQL containers (`1` seed + `5,000` warm-up + `20,000`-row burst; all `36` runs verified exact `25,001`-row SHA-256 parity).
2. **Kubernetes Same-Node & 10,000-Table Multi-Domain Validation (`bigdata-lab`, 2026-12-09 to 12-15)**: `1 CPU / 1 GiB` per pod for Flink `p=1..4` snapshot, dynamic table addition, poison-pill `DROP COLUMN`, and `SIGKILL` failover, plus full `10,000`-table cold-start, `1,336`-table primary recovery, `1,000`-table cold-wake ablation, and `build-57` zero-downtime `9,997`-table rollout verification.

| Scenario & Resource Budget | Pekko-Native CDC v2 (`b33fd88`) | Flink CDC 3.6 (`release-3.6.0`) | Ratio / Outcome |
| :--- | ---: | ---: | :--- |
| **Single-table 20k burst (`3 x 1 CPU / 4.5 GiB` equal budget)** | **`2,725.55 rows/s`** (`+144.8%` vs `1,113.44` baseline), P95 `6,350 ms`, RAM `1,463 MiB` | **`10,417.77 rows/s`** (`p=1`), P95 `996 ms`, RAM `1,586 MiB` | Flink `3.82x` faster (`-123 MiB` RAM on Pekko) |
| **Single-table 20k burst — Stage 4 `mysql` (`3 x 2 CPU / 4.5 GiB`)** | **`4,068.55 rows/s`** (peak **`4,362.08`**, `3.65x` baseline), P95 **`3,371 ms`**, RAM **`1,559 MiB`** | **`11,670.82 rows/s`** (`slots=2, p=2`), P95 `558 ms`, RAM `1,712 MiB` | Gap narrowed from `8.67x` to **`2.87x`** (`-152 MiB` RAM) |
| **Single-table 20k burst — Stage 5 `pekko-wal` (`3 x 2 CPU / 4.5 GiB`)** | **`6,066.59 rows/s`** (peak **`6,122.22`**, **`5.45x`** baseline, `jdbcGroupRows=0`), P95 **`1,901 ms`**, RAM **`1,560 MiB`** | **`10,363.47 rows/s`** (`slots=2, p=2`), P95 `594 ms`, RAM `1,738 MiB` | Gap narrowed to **`1.71x` median (`1.68x` paired)**; Pekko uses **`178 MiB` less RAM** |
| **128,000-row snapshot to `STREAMING`** (K8s `1C/1Gi` per pod) | **`8.706 s`** (`2026-12-10`, `n=6`) / **`3.582 s`** (`2026-12-12`, `n=6`, 4 pods) | `24.788 s` (`p=1`) / `16.667 s` (`p=2`) / **`12.788 - 12.835 s`** (`p=4`, 3 pods) | Pekko **`1.47x - 3.57x` faster** end-to-end cutover |
| **Dynamic online table onboarding** (while 5 tables actively write) | `4.98 s` to first row; **existing 5 tables stall `0.0 s`** (`6/6` zero-stall) | `16.85 s` to first row (cancel + resubmit 6 pipelines); **existing tables stall `14.2 s`** | **Qualitative win**: zero disruption to running tables |
| **Poison-pill `DROP COLUMN` isolation** (`5` healthy + `1` bad table) | Bad table deterministically `PAUSED`; **5/5 healthy tables `0` restarts** | Under `region` failover: **5/5 healthy data streams keep writing**, but job status flaps `RUNNING <-> RESTARTING` | Both preserve healthy data under `region`; Pekko isolates operational state |
| **Process `SIGKILL` failover RTO** (row written 400 ms post-kill visible) | Lease elected in **`245 - 466 ms`**, Debezium cold start `1.5 - 2.1 s`, **row visible `5,308 ms`** | Kill active TaskManager: **row visible `3,997 ms`** | Flink `~1.3 s` faster (Pekko pays fresh Debezium binlog connect) |
| **10k-table cold-start & live `SAME_CUT` reconciliation** | **`19,996 / 19,996` table pairs verified (`0` diffs)** across isolated 10k + primary `9,997 STREAMING` domains; 10k catalog list API **`4.2 ms`** | Not run at 10k tables on `1 GiB` pods (`tableSchemas` + splits reside in JM/checkpoint state) | Core multi-tenant scale target |
| **1,000-table cold-wake & resident fan-out** (1 Worker + `2C/2G state-mysql`) | **`1,000 / 1,000` Artery direct push (`log_poll = 0`)** on both cold wake (**P50 `21.72 - 23.27 s`**, `-39%`) and resident write (**P50 `8.82 s` / P95 `16.37 s`**) | N/A | Pre-seeded `initialPushed` eliminates `state-mysql` initial poll storm |

### Claim-by-claim verification status

Several headline numbers in this README previously came from a four-node HA deployment at a larger scale. They
are kept below with an explicit status so they are not read as same-footprint results.

| Claim | Baseline value | Re-measured 2026-12-09 | Status |
| :--- | :--- | :--- | :--- |
| Upstream binlog connections | `1` per source instance | `1` | ✅ architectural |
| Poison DDL blast radius | `0%` over 20 healthy tables | `0%` over 5 healthy tables: poison table `STREAMING -> PAUSED` by `t+25 s` (first `PAUSED` observation), healthy tables kept writing (`50 -> 175` rows), **0 worker restarts** | ✅ reproduced, smaller N |
| Cold table heap & 10k catalog scale | `9,980 / 10,000` tables at `0 B` | Controlled JVM suite (`9,980/10,000` at `0 B`) + live K8s **`10,000/10,000` cold-start & `19,996` `SAME_CUT`-verified tables** (`10k` catalog list API `4.2 ms`, `1,000/1,000` cold-wake direct push) | ✅ verified across controlled + live 10k domains |
| Resident cluster memory | `~1.20 GiB` | `1,228 - 1,670 MiB` (4-pod K8s HA) vs minimal 3-pod Flink `1,024 MiB`; **at equal 3-container 2-core budget, Pekko uses `1,559 MiB` vs Flink `1,712 MiB` (`-152 MiB`)** | ✅ depends on pod count & workload scale |
| Snapshot throughput | `35,585 rows/s` | `14,703 rows/s` (`8.706 s`, `2026-12-10`) to `35,734 rows/s` (`3.582 s`, `2026-12-12` wave-aligned + fast publish, `n=6`) vs Flink `p=4` `12.79 - 12.84 s` | ✅ `1.47x - 3.57x` faster end-to-end cutover |
| **Capture failover** | **`542 ms`** | Ownership is local now: every capture pod runs a domain actor and elects through the lease row plus the previous owner's `GET_LOCK`, with no gossip in front of it. **delete -> new owner holds the lease: `514 ms` median (graceful), `245-466 ms` (`SIGKILL`)**; delete -> successor's domain started **`2,523 ms`** (was `4,621`); **delete -> a row written after the kill is visible: `5,308 ms` median** (was `6,021`). `SIGKILL` -> target catch-up on the two-node footprint: **`33.9 s`** (no data lost). | ❌ `542 ms` not reproducible under any definition |
| Dynamic add table to first row | `~320 ms` | **`4.98 s` median** (`n=6`, **existing 5 tables stall `0.0 s`** vs Flink `16.85 s` first row & `14.2 s` stall) | ✅ zero stall on running tables (`320 ms` retracted) |
| Shared log & target ledger reclamation | `O(1) DROP PARTITION` | `RANGE (seq)` `DROP PARTITION` + `isOrphanedLeftover` cleanup + dual `TTL + scope_floor` target ledger trim (65-min 770-round MySQL 8.0.36 soak, `0` errors) | ✅ verified in soak & live migration |

> [!IMPORTANT]
> **`542 ms` measure a narrower event than the one a user experiences, and the successor is now warm but still not instant.**
>
> **Ownership is local.** Every capture pod runs a domain actor per capture; it polls the lease row and the
> previous owner's session-scoped `GET_LOCK` every 200 ms (`LocalCaptureDomains`). `CaptureDomainSharding` is gone,
> because a Cluster Sharding entity has one active incarnation and the idle pod therefore hosted nothing at all -
> the successor only woke when gossip removed the dead member.
>
> **Four definitions, four numbers, none interchangeable** (medians, 3 samples each, raw log in
> [`results/2026-12-09-local-election.log`](support/benchmark/live/chaos/results/2026-12-09-local-election.log)):
> delete -> new owner holds the lease **`514 ms`** (graceful) / **`245-466 ms`** (`SIGKILL`); delete -> successor's
> domain started **`2,523 ms`**; delete -> a row written 400 ms after the kill is visible **`5,308 ms`**; and
> `SIGKILL` -> target catch-up on the two-node footprint **`33.9 s`**.
>
> **The election is sub-second; the data path is not, and the difference is not ownership.** The successor's own
> timing line splits its `~2.0 s` into acquire `29-72 ms`, store init `50-80 ms`, startup GC `200-311 ms` and
> **Debezium engine start `1,528-2,087 ms`**. Below that would require a second binlog connection, which this
> design refuses to create - by decision, not for lack of a mechanism: one physical binlog connection per source
> instance is the promise made to the source, and it is not traded for a few seconds of failure window.
> `2.5 s` to a usable domain and `5.3 s` to a row is therefore the end of this direction. The old `542 ms` never
> included any of it - it stopped at "binlog takeover", sampled once inside a 1 s heartbeat window.
>
> **CPU was tested and ruled out.** Re-running every experiment with each pod at `cpu 4 / memory 4Gi`
> (4x the limits, same 4-pod topology) gave `SIGKILL` catch-up `33.0 s` and dynamic-add median
> `3,405 ms` — identical within noise to the `cpu 1` numbers. So neither gap is resource starvation.
>
> The failover and dynamic-add rows are the two places where this README previously overstated. Recovery is
> automatic and lossless, but it is seconds, not milliseconds — and dynamic add is `~11x` slower end to end
> than the quoted `320 ms`.
>
> **The definition a user actually experiences is the last one.**
> [`chaos/t2e_takeover_dataflow.sh`](support/benchmark/live/chaos/t2e_takeover_dataflow.sh) deletes the pod that
> holds the lease, then times a row written 400 ms **after** the kill until it appears in the target:
> **`5,308 ms` median** (`4,879 / 5,326 / 5,308`), 3/3 samples, 0 misses, raw log in
> [`results/2026-12-09-local-election.log`](support/benchmark/live/chaos/results/2026-12-09-local-election.log).
> It was `6,021 ms` before ownership moved into the pods. None of the interval figures wait for a row written
> during the gap, so they answer different questions and must not be averaged or substituted for one another.
>
> **A failover also used to be able to leave a table `PAUSED` for good** — not because of the failover, but because
> a missing `pekko_bootstrap_targets` row was read as "another task owns this target" on every incremental batch.
> The row is gone after an operator cleanup or a released subscription, and nothing re-established it, so the
> table paused with its journal, data and `initializationEvidence` intact. The tail sink now re-adopts an orphaned
> target inside the batch transaction (`BootstrapClaimAdoptionSpec`); a row owned by a *different* `bootstrap_id`
> is still fatal. Two `resume`/activator decision points were also switched from volatile phase to durable
> `initializationEvidence` (`WakeDecisionSpec`) so a failover cannot choose a destructive full bootstrap.

### Footprint limits observed while measuring

These are deployment facts, not architecture claims, and they bound what a single-node run can show:

- **Concurrent tables:** with the shipped `snapshot-steps = 2` / `tail-steps = 2`, a worker node activates at
  most 4 table steps. Registering 21 tables left 9 `CAPTURE_READY` and none dispatched. Raising both to `16`
  gave a measured ceiling of **6 concurrent tables** on 2 workers at `cpu 1`.
- **Rolling restart symmetry (resolved):** asymmetric per-role headless Services previously allowed a worker-only rollout restart to strand capture proxies in a coordinator-less cluster island (`3,980` `No coordinator found` warnings); unified symmetric headless Service discovery (`ClusterDiscoverySymmetrySpec`) eliminates split islands across role rollouts.
- **Cluster downing was suspected for the failover tail, and ruled out.** One handoff in ten measured `27.7 s`,
  which fits SBR's `stable-after = 20s` suspiciously well. It is not SBR: the harness now records cluster shape at
  handoff, and a later run completed in **`984 ms` while the deleted pod was still listed `unreachable`** — the
  lease moves independently of membership. That sample is therefore unexplained rather than diagnosed, and every
  run now logs `membership at takeover: members=N unreachable=M` so a recurrence is attributable in one line.
  The SBR strategy is overridable (`PEKKO_SBR_ACTIVE_STRATEGY`, `PEKKO_SBR_STABLE_AFTER`) for deployments where
  `keep-majority` is genuinely undecidable, i.e. exactly two cluster members; see
  [configuration.md](docs/guide/configuration.md).

For stateful stream joins, windowed aggregations, or analytical lakehouse writers (Apache Paimon / Iceberg /
Hudi / Doris), use **Apache Flink CDC**. For long-running, multi-tenant OLTP table replication with hundreds of
dynamic tables and strict per-table fault isolation, **Pekko CDC** provides a lightweight, actor-native runtime.

---

## Modular Architecture & Extensibility (`cdc.spi`)

The codebase is organized into four compiler-isolated SBT modules with zero split packages and a clean Service Provider Interface (`cn.xuyinyin.magic.cdc.spi`) for adding source/sink database and lakehouse dialects:

| Module | SBT Project ID | Deliverable | Responsibility & Classpath Isolation |
| :--- | :--- | :--- | :--- |
| [`common/`](common/src/main/scala/cn/xuyinyin/magic/cdc) | `pekko-cdc-common` | Shared Kernel Library | Core domain algebra (`model`, `CdcFastJson`), DBSP $\mathbb{Z}$-Set folding (`algebra`), live 128-bit XOR-hash verification (`verify`), three-tier CRDT token-bucket QoS & Wormhole heartbeats (`telemetry`), pluggable dialect traits (`spi`), task/route/QoS catalogs (`control`), fenced JDBC pools (`jdbc`), range-partitioned shared log `L` (`sharedlog.*`), per-table journal (`journal`), schema/DDL provisioner (`schema`), and Artery wire protocols (`cluster`). **Zero `io.debezium` or `pekko-http` dependencies.** |
| [`capture/`](capture/src/main/scala/cn/xuyinyin/magic/cdc/capture) | `pekko-cdc-capture` | Container `pekko-cdc-capture`<br/>(`CaptureMain`, `role=capture`) | **Upstream Log Capture & Cluster Control Plane**. Exclusive owner of `io.debezium` and `pekko-http`: hosts REST API (`/api/v1/cdc-tasks`, `/cdc-qos`, `/cdc-auto-routes`, `/verify`), Prometheus `/metrics`, and two-layer Actor Runtime Console (`:8080/ui`), sharded HA lease runtime, regex auto-onboarding (`CdcAutoRouteEvaluator`), $O(1)$ partition GC, MySQL Binlog capture, and PostgreSQL logical slot capture. |
| [`worker/`](worker/src/main/scala/cn/xuyinyin/magic/cdc/worker) | `pekko-cdc-worker` | Container `pekko-cdc-worker`<br/>(`WorkerMain`, `role=worker`) | **Headless Sharded Execution Engine**. Hosts worker session kernel, `ShardedTaskActivator` ClusterSingleton, sharded `TableActor` entities, $K=4$ `SubSpanBatchPipeline` & `CausalitySlotDetector`, lockless `SnapshotChunkWorker` (MySQL tuple & PostgreSQL `ctid` splitters), MySQL batch-rewrite sink, and PostgreSQL `UNNEST` sink. **Zero `io.debezium` and zero `pekko-http` JARs at runtime.** |
| [`iceberg/`](iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg) | `pekko-cdc-sink-iceberg` | Optional Lakehouse Sink | Zero-Hadoop Apache Iceberg Format v2 `SinkApplyEngine` writing `PAR1` Parquet Data & Equality-Delete files with atomic Snapshot Summary `group_ledger` commits. |

---

## Quick Start & Build Verification

### 1. One-Command Local End-to-End Cluster

Prerequisites: **JDK 17+**, **SBT 1.9.x**, **Docker**, **jq**.

Spin up a complete local stack (`source-mysql`, `state-mysql`, `1` `pekko-cdc-capture` container, and `2` `pekko-cdc-worker` containers), onboard a seeded `orders -> orders_mirror` subscription, verify lockless snapshot convergence, and replicate live `INSERT / UPDATE / DELETE` transactions end-to-end:

```bash
./support/deploy/local/quickstart.sh
# Open the Runtime Console at http://127.0.0.1:18080/ui
```

### 2. Build, Lint & Test Suite

```bash
# 1. Compile all 3 modules (main + test) with strict scalac checks
sbt 'Test / compile'

# 2. Run all unit and end-to-end integration test suites across common, capture, and worker
sbt testAll

# 3. Verify Scalafmt formatting (maxColumn = 120)
cs launch org.scalameta:scalafmt-cli_2.13:3.5.9 -- --check --config .scalafmt.conf \
  common/src capture/src worker/src

# 4. Build both production container images locally (pekko-cdc-capture & pekko-cdc-worker)
sbt dockerBuild

# 5. Verify 3-module package isolation, license files, English purity, and Markdown links
python3 support/scripts/check-layout.py
```

---

## Documentation

### Engineering Reference Guides ([`docs/guide/`](docs/guide)) & Release Contracts ([`docs/releases/`](docs/releases))
- **[Architecture & SPI Extension Guide](docs/guide/architecture.md)** — Two-role deployment boundaries, `orders_06` 3-path bootstrap sequence diagram, sub-package map, `cdc.spi` extension contracts, `D / L / J / T` database schema inventory, and REST / Actor introspection APIs.
- **[Consistency, Ownership, GC Retention & Recovery Contract](docs/guide/consistency.md)** — Identity & progress dictionary, Source ACK & Debezium `D` protocol, `T -> J -> Table ACK` contract (including `41–43` commit-hole handling), A2.4 `LEAST(observed_floor, journal_floor)` GC proof, and `M01–M09` failure handoff matrix.
- **[Support Matrix, DDL Policy & Reconciliation Contract](docs/guide/support-matrix.md)** — Evidence grades, MySQL 8.0 PK & data-type boundary matrix, fail-closed online DDL whitelist/rejections, task conflict/resubscribe rules, and 4-class reconciliation & immutable failure archival.
- **[Configuration & Account Isolation](docs/guide/configuration.md)** — Converged `pekko.cdc.profile` matrix (`stable` / `performance` / `experimental`), 3-minute passivation & frozen v0.9 defaults, complete `pekko.cdc.*` HOCON reference, MySQL binlog prerequisites, and least-privilege database account isolation rules.
- **[Deployment Guide](docs/guide/deployment.md)** — Local dual-role execution, Docker Compose topology, `cdc-ctl.sh` batch/lifecycle ops, [Grafana Dashboard](support/grafana/pekko-cdc-overview.json), and Kubernetes Kustomize deployment (`LocalCaptureDomains` + `Worker HPA`).
- **[Operations & Reliability Runbook](docs/guide/operations.md)** — Day-2 runbooks, observability dashboards, failure diagnostics, and operational recovery procedures.
- **[v0.9 Architecture Freeze Manifest](docs/releases/v0.9-freeze.md)** & **[Evidence Index](docs/releases/evidence-index.csv)** — Frozen candidate manifest (`ff0e1f2`), 3-database preflight/handover checklists, `M01–M11` / `S01–S03` / `E01–E02` / `H01–H03` / `V01–V04` index, and A5 freeze gate sign-off table.

### Technical Design Deep-Dive Series (5 Articles)

| # | English Edition ([Index](docs/articles/README.md)) | 中文深度系列 ([总目录](docs/zh/articles/README.md)) | Core Focus |
| :---: | :--- | :--- | :--- |
| **01** | [Why Build a Resident Multi-Table CDC Engine on Apache Pekko?](docs/articles/01-why-pekko-for-resident-cdc.md) | [为什么用 Apache Pekko 构建常驻多表 CDC 引擎](docs/zh/articles/01-why-pekko-for-resident-cdc.md) | `Capture` vs headless `Worker` split, `100` shards, idle `Passivate` (`0 B` heap), Artery `InspectActor` |
| **02** | [Anatomy of a Row Change: PK Pairing, Dual-Path Transport & Group Ledger](docs/articles/02-source-and-recovery-contract.md) | [一行变更的全生命周期：跨回调主键配对、双通道传输与事务组账本](docs/zh/articles/02-source-and-recovery-contract.md) | `Link_buf` cross-callback PK pairing, `CdcFastJson`, `prevSubscriptionSeq`, `81.1%` journal coalescing |
| **03** | [Four-Domain Crash Matrix & $O(1)$ Shared-Log Reclamation](docs/articles/03-real-mysql-journal-failure.md) | [四状态域故障恢复矩阵与共享日志 O(1) 分区回收](docs/zh/articles/03-real-mysql-journal-failure.md) | `08S01 CommitUnknown`, `LIMIT 2 FOR SHARE` zombie fence, `RANGE` `DROP PARTITION` + pinned control rescue |
| **04** | [Lockless Parallel Snapshot (`B -> Chunks -> F`) & Online DDL](docs/articles/04-batch-to-stream-low-high.md) | [无锁并行全量快照、高低水位无损追平与在线 Schema 演进](docs/zh/articles/04-batch-to-stream-low-high.md) | Composite/unsigned PK splitting, `(B, F]` `FULL` overwrite, `ER_TABLE_DEF_CHANGED`, multi-version DDL |
| **05** | [Pekko CDC vs. Apache Flink CDC 3.6: Architecture & Benchmarks](docs/articles/05-pekko-vs-flink-cdc.md) | [架构对标与选型边界：Pekko CDC vs Apache Flink CDC 3.6](docs/zh/articles/05-pekko-vs-flink-cdc.md) | Unit-of-fate tradeoffs, K8s `1M`-row / `500`-table Pareto / `SIGKILL` chaos benchmarks & selection matrix |

---

## License

Licensed under the [Apache License, Version 2.0](LICENSE) (same license as [Apache Pekko](https://pekko.apache.org/)). See [`NOTICE`](NOTICE) for attribution details.
