# Pekko CDC

**Distributed, Actor-Sharded Resident Change Data Capture Engine for Multi-Table OLTP Replication**
Built on **Scala 2.13 · Java 17 · Apache Pekko 1.1.3 · Debezium 3.6** · Licensed under **[Apache-2.0](LICENSE)**

**[简体中文 README](docs/zh/README.md)** · [Architecture & SPI Guide](docs/guide/architecture.md) · [Configuration Reference](docs/guide/configuration.md) · [Deployment Guide](docs/guide/deployment.md) · [Design Deep-Dive Series (EN)](docs/articles/README.md) · [内核设计系列 (中文)](docs/zh/articles/README.md) · [Changelog](CHANGELOG.md)

---

## Why Pekko CDC?

Traditional stream-compute CDC pipelines model synchronization jobs as monolithic operator graphs coordinated by global Chandy-Lamport barriers. When replicating **hundreds or thousands of resident tables** from an online OLTP MySQL instance—with dynamic table onboarding, Pareto-skewed write traffic (80%+ tables cold at any moment), and occasional incompatible `ALTER TABLE` statements—global operator topologies suffer from binlog connection multiplication, job-wide checkpoint stalls, and high resident JVM heap overhead.

**Pekko CDC** decouples **single-connection upstream binlog capture (`Capture`)** from **per-table sharded state-machine execution (`Worker`)**:

![Pekko CDC Sharded Actor Architecture & Four State Domains](docs/assets/arch-overview.svg)

- **One Binlog Connection per Upstream Instance (`CaptureDomainActor`)**: `SharedMySQLCapture` reads the upstream replication stream once, pairs cross-callback primary-key updates (`Link_buf`) into atomic transaction groups via a low-allocation Jackson streaming codec (`CdcFastJson`), appends `Z1:` Deflate frames to a range-partitioned shared log (`L`, reclaimed in $O(1)$ via `DROP PARTITION` after rescuing control frames), and pushes fast-path batches directly over **Pekko Artery TCP (`94.6%` zero-SQL hit rate)**.
- **Per-Table Sharded Entities with Zero Cold-Table Heap (`TableActor`)**: Each subscribed table runs as an isolated `TableActor` entity across `pekko-cdc-worker` pods—supporting regex batch onboarding (`/api/v1/cdc-tasks/batch` & `cdc-ctl.sh`), `pause / resume / resync / cancel` lifecycle controls, isolated exponential-backoff self-healing, fail-closed online DDL evolution, and automatic 30-minute idle passivation (`Passivate` -> **`0 B` JVM heap**).
- **Lockless Parallel Snapshot & `(B, F]` Convergence (`SnapshotChunkWorker`)**: Large tables are split across composite/unsigned primary-key tuple boundaries without `FLUSH TABLES WITH READ LOCK`, scanned concurrently across cluster `SnapshotChunkWorker` pools (`11,839 rows/s` measured on the 2026-12-09 `cpu 1`-per-pod footprint; an earlier multi-node run reported `35,585 rows/s`, not reproducible at this scale), and converged deterministically via bounded `(B, F]` `FULL` row replay.
- **Effectively-Once Without Distributed XA (`D / L / J / T`)**: Target DML and a cryptographic SHA-256 group deduplication ledger (`pekko_sync_cdc_group_ledger`) commit atomically in the same local target transaction (`T`), enabling **81.1% journal write coalescing (`J`)** and deterministic recovery from ambiguous network drops (`SQLState 08S01 -> CommitUnknown`).

---

## Built-in Pekko Actor Runtime Console (`/ui` & `/metrics`)

`pekko-cdc-capture` serves a built-in, zero-dependency Runtime Web Console (`:8080/ui`) and Prometheus telemetry endpoint (`:8080/metrics`) backed by live Pekko Cluster Sharding metadata and non-waking Artery actor introspection (`InspectActor`):

### 1. Physical Cluster Pods, Shard Routing & Artery Bus (`Layer 1`)
Visualizes active vs. idle `Capture` pods (`CaptureDomainActor` lease epoch & watermarks; the idle pod holds no entity), headless `Worker` pods (`ShardedTaskActivator` ClusterSingleton, `SnapshotChunkWorker` Receptionist pool, materialized `TableActor` shards), and the `0 B JVM Heap` passivated subscription pool:

![Pekko CDC Cluster Topology Console](docs/assets/ui-cluster-topology.png)

### 2. Per-Table Closed-Loop Four-Domain DAG (`Layer 2`)
Drills into any table subscription to inspect its live closed-loop pipeline (`Source Binlog -> CaptureDomainActor -> SharedLog L / Artery Fast-Path -> TableActor -> Atomic Target T -> Coalesced Journal J -> Consumer ACK -> Offset Release D`):

![Pekko CDC Per-Table Closed-Loop Pipeline DAG](docs/assets/ui-table-pipeline-dag.png)

### 3. Live Pekko Typed Actor & Mailbox Introspection (`Artery TCP`)
Queries materialized `TableActor` entities across Worker pods over Pekko Artery TCP (`/api/v1/cdc-tasks/{id}/actor-detail`) to inspect live incarnation `#UID`, FSM behavior state, dispatcher, 30-minute passivation countdown, Artery push counters, and child actor supervision hierarchy—without waking cold passivated entities:

![Pekko CDC Live Typed Actor & Mailbox Introspection](docs/assets/ui-actor-introspection.png)

---

## Architectural Positioning & Empirical Highlights

![Unit of Fate Comparison: Flink CDC vs Pekko CDC](docs/assets/pekko-vs-flink-architecture.svg)

### Same-footprint head-to-head vs Flink CDC 3.6 (measured 2026-12-09)

Both arms were re-measured on one node, with **every pod capped at `cpu 1 / memory 1Gi`**, against the same MySQL
pair. Counting is scoped to an `id` range so warm-up rows cannot inflate convergence. Flink snapshot rows show
three parallelisms because the first comparison was parallelism-mismatched and that turned out to matter a lot.

| Scenario | Pekko CDC | Flink CDC 3.6 | Ratio |
| :--- | ---: | ---: | ---: |
| **128k snapshot**, Flink `parallelism=1` | **10.81 s / 11,839 rows/s** | 28.27 s / 4,527 rows/s | 2.62x |
| 128k snapshot, Flink `parallelism=2` | same | 17.86 s / 7,168 rows/s | 1.65x |
| **128k snapshot, Flink `parallelism=4`** | same | 12.52 s / 10,226 rows/s | **1.16x** |
| **Snapshot tail convergence** (first row to complete) | **0.93 s** | 3.93 s | **4.2x faster** |
| **4,995-row burst** (37 tx, 5 ms apart) | 1,873 rows/s, P50 `971` / P95 `1,435 ms` | **2,600 rows/s**, P50 `599` / P95 `1,414 ms` | 0.72x |
| **19,980-row stress** (148 tx, no gap) | 3,187 rows/s, P50 `1,787` / **P95 `4,204` ms** | **3,865 rows/s**, P50 `1,769` / P95 `4,340 ms` | **0.82x** |
| **Resident memory** | 1,572 MiB / 4 pods | **920 MiB** / 3 pods | 1.71x |

Read this way, the trade is narrow and specific:

- **Sustained-stress latency is at parity.** P50 `1,787` vs `1,769 ms`; P95 is **better** on Pekko. The remaining
gap is throughput (`1.21x`), which comes from converging `1.1 s` slower.
- **Burst latency is mid-tail, not tail.** P50 is `1.62x` worse but P95 is identical, i.e. Pekko pays a steady small
amount per batch (one group-ledger write plus one `L` append) rather than stalling occasionally.
- **The snapshot win is tail convergence, not throughput.** Flink's *first row* actually arrives sooner (`8.59 s`
vs `9.88 s`); Pekko finishes its tail faster.

### Claim-by-claim verification status

Several headline numbers in this README previously came from a four-node HA deployment at a larger scale. They
are kept below with an explicit status so they are not read as same-footprint results.

| Claim | Baseline value | Re-measured 2026-12-09 | Status |
| :--- | :--- | :--- | :--- |
| Upstream binlog connections | `1` per source instance | `1` | ✅ architectural |
| Poison DDL blast radius | `0%` over 20 healthy tables | `0%` over 5 healthy tables: poison table `STREAMING -> PAUSED` by `t+25 s` (first `PAUSED` observation), healthy tables kept writing (`50 -> 175` rows), **0 worker restarts** | ✅ reproduced, smaller N |
| Cold table heap footprint | `9,980 / 10,000` tables at `0 B` | not reproduced | ⚠️ footprint caps at ~6 concurrent tables, see below |
| Resident cluster memory | `~1.20 GiB` | `1,572 MiB` (4 pods) vs Flink `920 MiB` (3 pods) | ⚠️ `1.20 GiB` is 4-node HA; **at minimum-Flink scale Pekko is `1.71x` larger** |
| Snapshot throughput | `35,585 rows/s` | `11,839 rows/s` single node; `1.16x` vs Flink at matched parallelism | ⚠️ scale-dependent |
| **Capture failover** | **`542 ms`** | Ownership is local now: every capture pod runs a domain actor and elects through the lease row plus the previous owner's `GET_LOCK`, with no gossip in front of it. **delete -> new owner holds the lease: `514 ms` median (graceful), `245-466 ms` (`SIGKILL`)**; delete -> successor's domain started **`2,523 ms`** (was `4,621`); **delete -> a row written after the kill is visible: `5,308 ms` median** (was `6,021`). `SIGKILL` -> target catch-up on the two-node footprint: **`33.9 s`** (no data lost). | ❌ `542 ms` not reproducible under any definition |
| Dynamic add table to first row | `~320 ms` | **3,604 ms median** (5 samples, `3.3 - 4.5 s`) | ❌ not reproduced as stated |
| Shared log reclamation | `O(1) DROP PARTITION` | observed (`deletedGroups`/`freedBytes` in GC logs) | ✅ architectural |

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
- **Rolling restart hazard:** restarting only the worker deployment left the cluster singleton retrying
  `HandOverToMe` against the dead node's address, so no table was scheduled until capture was restarted too.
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

### Engineering Reference Guides ([`docs/guide/`](docs/guide))
- **[Architecture & SPI Extension Guide](docs/guide/architecture.md)** — Sub-package map, `cdc.spi` extension contracts, `D / L / J / T` database schema inventory, and REST / Actor introspection APIs.
- **[Configuration & Account Isolation](docs/guide/configuration.md)** — Complete `pekko.cdc.*` HOCON reference, MySQL binlog prerequisites, and least-privilege database account isolation rules.
- **[Deployment & Operations](docs/guide/deployment.md)** — Local dual-role execution, Docker Compose topology, `cdc-ctl.sh` batch/lifecycle ops, [Grafana Dashboard](support/grafana/pekko-cdc-overview.json), and Kubernetes Kustomize deployment (`CaptureDomainSharding` + `Worker HPA`).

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
