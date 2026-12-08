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
- **Lockless Parallel Snapshot & `(B, F]` Convergence (`SnapshotChunkWorker`)**: Large tables are split across composite/unsigned primary-key tuple boundaries without `FLUSH TABLES WITH READ LOCK`, scanned concurrently across cluster `SnapshotChunkWorker` pools (`35,585 rows/s` on 2 vCPU), and converged deterministically via bounded `(B, F]` `FULL` row replay.
- **Effectively-Once Without Distributed XA (`D / L / J / T`)**: Target DML and a cryptographic SHA-256 group deduplication ledger (`pekko_sync_cdc_group_ledger`) commit atomically in the same local target transaction (`T`), enabling **81.1% journal write coalescing (`J`)** and deterministic recovery from ambiguous network drops (`SQLState 08S01 -> CommitUnknown`).

---

## Built-in Pekko Actor Runtime Console (`/ui` & `/metrics`)

`pekko-cdc-capture` serves a built-in, zero-dependency Runtime Web Console (`:8080/ui`) and Prometheus telemetry endpoint (`:8080/metrics`) backed by live Pekko Cluster Sharding metadata and non-waking Artery actor introspection (`InspectActor`):

### 1. Physical Cluster Pods, Shard Routing & Artery Bus (`Layer 1`)
Visualizes active vs. warm-standby `Capture` pods (`CaptureDomainActor` lease epoch & watermarks), headless `Worker` pods (`ShardedTaskActivator` ClusterSingleton, `SnapshotChunkWorker` Receptionist pool, materialized `TableActor` shards), and the `0 B JVM Heap` passivated subscription pool:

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

| Dimension | Pekko CDC (`2 Capture + 2 Worker` HA) | Monolithic Stream-DAG CDC |
| :--- | :--- | :--- |
| **Upstream Binlog Connections** | **`1`** per source instance (`CaptureDomainSharding`) | `1` per job (or `N` without job consolidation) |
| **Unit of Fate (Poison DDL Blast Radius)** | **Single Table (`0%` impact on sibling tables)** | Entire Pipelined Region / Job Restart |
| **Cold Table Memory Footprint** | **`0 B` JVM Heap** after idle `Passivate` | Resident split/schema metadata in Enumerator/Reader |
| **500-Table Pareto Resident Footprint** | **`~1.20 GiB`** total cluster container RSS | `~2.19 – 5.42 GiB` (`JM + TM` managed/JVM memory) |
| **Parallel Lockless Snapshot (`1M` rows)** | **`35,585 rows/s`** (`0` `FTWRL`, `<50 ms` ReadViews) | Comparable chunk scan; higher baseline heap |
| **Capture Warm-Standby Failover** | **`542 ms`** (`SIGKILL` -> standby lease takeover) | Seconds to tens of seconds (job/region recovery) |
| **Shared Log Space Reclamation** | **$O(1)$ `DROP PARTITION`** + pinned control archive | Checkpoint state compaction + DFS file GC |

> For stateful stream joins, windowed aggregations, or analytical lakehouse writers (Apache Paimon / Iceberg / Hudi / Doris), use **Apache Flink CDC**. For long-running, multi-tenant OLTP table replication with hundreds of dynamic tables and strict per-table fault isolation, **Pekko CDC** provides a lightweight, actor-native runtime.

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
