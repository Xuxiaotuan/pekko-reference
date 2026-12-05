# Pekko CDC

**Distributed, Actor-Sharded Resident Change Data Capture Engine for Multi-Table OLTP Replication**
Built on **Scala 2.13 · Java 17 · Apache Pekko 1.1.3 · Debezium 3.6** · Licensed under **[Apache-2.0](LICENSE)**

[Architecture & SPI Guide](docs/guide/architecture.md) · [Configuration Reference](docs/guide/configuration.md) · [Deployment Guide](docs/guide/deployment.md) · [Design Deep-Dive Series (EN)](docs/articles/README.md) · [内核设计系列 (中文)](docs/zh/articles/README.md) · [Changelog](CHANGELOG.md)

---

## Why Pekko CDC?

Traditional stream-compute CDC pipelines model every synchronization job as a static, monolithic operator graph coordinated by global Chandy-Lamport barriers. When synchronizing **hundreds or thousands of resident tables** from a single upstream MySQL instance—with dynamic table onboarding, skewed update frequencies, and occasional poison-pill schema changes—static operator topologies suffer from binlog connection multiplication, global checkpoint stalling, and high idle memory overhead.

**Pekko CDC** decouples **single-connection upstream binlog capture** from **per-table distributed state-machine execution**:
- **One Binlog Connection per Upstream Instance**: `SharedMySQLCapture` reads the upstream replication stream once, pairs cross-callback primary-key updates into atomic transaction groups via a low-allocation Jackson streaming codec (`CdcFastJson`), appends `Z1:` compressed frames to a range-partitioned shared log (`L`, reclaimed in $O(1)$ via `DROP PARTITION`), and broadcasts low-latency fast-path batches over Pekko Artery TCP.
- **Per-Table Sharded Entities with Zero Cold-Table Footprint**: Each subscribed table runs as an independent, non-blocking `TableActor` sharded across `pekko-cdc-worker` pods—supporting regex batch onboarding (`/api/v1/cdc-tasks/batch` & `cdc-ctl.sh`), `pause / resume / resync` lifecycle controls, isolated exponential-backoff retries, fail-closed online DDL evolution, and automatic 30-minute idle passivation (`Passivate`).
- **Lockless Parallel Snapshot & Watermark Alignment**: Large tables are split across composite/unsigned primary-key ranges without `FLUSH TABLES WITH READ LOCK`, scanned in parallel across cluster `SnapshotChunkWorker` nodes, and converged deterministically against bounded `(B, F]` shared-log replay.
- **Effectively-Once Without Distributed XA**: Target DML and a cryptographic group deduplication ledger (`pekko_sync_cdc_group_ledger`) commit atomically in the same local target transaction (`T`), enabling 80%+ journal write coalescing (`J`) without risking duplicate or lost changes.

---

## System Architecture & Four State Domains (`D / L / J / T`)

```mermaid
flowchart LR
  subgraph SRC["Source Database"]
    BINLOG["ROW/FULL Binlog +<br/>pekko_capture_control"]
    TABLES["Upstream InnoDB Tables"]
  end

  subgraph CAP["pekko-cdc-capture (Master & Capture Role)"]
    API["Master Control Plane & Web UI<br/>(:8080/ui + /api/v1/*)"]
    CDS["CaptureDomainSharding<br/>(Active / Warm-Standby HA)"]
    SMC["SharedMySQLCapture<br/>(Link_buf Prefix Barrier)"]
  end

  subgraph STATE["State / Control Database"]
    D[("D: Offset / History")]
    L[("L: pekko_capture_log<br/>(Z1 Frames + SHA-256 ACK Chain)")]
    J[("J: event_journal<br/>(Per-Table EventSourced Progress)")]
  end

  subgraph WRK["pekko-cdc-worker (Worker Role >= 2)"]
    SCW["SnapshotChunkWorker<br/>(Cluster-Wide Lockless Chunks)"]
    TA["TableCdcSharding / TableActor<br/>(Per-Table FSM + Idle Passivate)"]
    TCG["TableCdcGraph<br/>(mapAsync(1) + ACK Coalescing)"]
  end

  subgraph TGT["Target Database"]
    T[("T: Target Tables +<br/>pekko_sync_cdc_group_ledger")]
  end

  BINLOG --> CDS --> SMC
  SMC -->|"1. Durable Append"| L
  SMC -->|"Contiguous Prefix ACK"| D
  SMC -.->|"2. Artery TCP Fast Push"| TA
  L -->|"Gap-Healing Fallback Pull"| TCG
  TABLES -->|"Lockless PK Range Scan"| SCW --> T
  TA --> TCG
  TCG -->|"1. Atomic Upsert + Ledger"| T
  TCG -->|"2. Coalesced Progress"| J
  TCG -->|"3. Consumer Watermark ACK"| L
```

**Core Ordering Invariant**: Target DML and its group ledger commit atomically first (`T`), followed by the per-table event-sourced journal (`J`), then consumer watermark acknowledgement in the shared log (`L`), and finally upstream Debezium restart offset release (`D`) strictly across contiguous covered callback prefixes.

---

## Modular Architecture & Extensibility (`cdc.spi`)

The repository is split into three compiler-isolated SBT modules with cohesive, non-overlapping sub-packages and a clean Service Provider Interface (`cn.xuyinyin.magic.cdc.spi`) for adding new source/sink database dialects:

| Module | SBT Project ID | Deliverable | Responsibility & Classpath Isolation |
| :--- | :--- | :--- | :--- |
| [`common/`](common/src/main/scala/cn/xuyinyin/magic/cdc) | `pekko-cdc-common` | Shared Kernel Library | Core domain algebra (`model`), pluggable dialect traits (`spi`), control catalog & cluster telemetry (`control`), fenced JDBC & pools (`jdbc`), shared log `L` store/ACK/codec (`sharedlog.*`), table journal (`journal`), schema AST (`schema`), config (`config`), and cluster wire protocol (`cluster`). **Zero `io.debezium` or `pekko-http` dependencies.** |
| [`capture/`](capture/src/main/scala/cn/xuyinyin/magic/cdc/capture) | `pekko-cdc-capture` | Container `pekko-cdc-capture`<br/>(`CaptureMain`) | **Master Coordinator & Source Manager** (Flink JobManager / Spark Master counterpart). Exclusive owner of `io.debezium` and `pekko-http`: hosts the global REST control plane & cluster-aggregated Runtime Web UI (`capture.api` on `:8080/ui`), sharded HA runtime (`capture.runtime`), startup/release guards (`capture.guard`), tablespace GC (`capture.gc`), and MySQL Debezium capture (`capture.mysql`). |
| [`worker/`](worker/src/main/scala/cn/xuyinyin/magic/cdc/worker) | `pekko-cdc-worker` | Container `pekko-cdc-worker`<br/>(`WorkerMain`) | **Headless Elastic TaskManager** (Flink TaskManager / Spark Executor counterpart). Hosts session kernel (`worker.kernel`), sharded actors & stream graphs (`worker.stream`), lockless bootstrap coordinator (`worker.bootstrap`), MySQL snapshot/sink dialects (`worker.bootstrap.mysql`, `worker.sink.mysql`), and PostgreSQL sink dialect (`worker.sink.postgres`). **Zero `io.debezium` and zero `pekko-http` JARs at runtime.** |

---

## Quick Start & Build Verification

### 1. End-to-End Local Demo (1 Command)

Prerequisites: **JDK 17+**, **SBT 1.9.x**, **Docker**, **jq**.

Spin up a complete local cluster (`source-mysql`, `state-mysql`, `1` Capture container, and `2` Worker containers), onboard a seeded `orders -> orders_mirror` table task, verify snapshot convergence, and replicate live `INSERT / UPDATE / DELETE` transactions end-to-end:

```bash
./support/deploy/local/quickstart.sh
```

### 2. Build, Lint & Test Suite

```bash
# 1. Compile all 3 modules (main + test) with strict scalac lint checks
sbt 'Test / compile'

# 2. Run all unit and end-to-end integration test suites across common, capture, and worker
sbt testAll

# 3. Verify Scalafmt formatting (maxColumn = 120)
cs launch org.scalameta:scalafmt-cli_2.13:3.5.9 -- --check --config .scalafmt.conf \
  common/src capture/src worker/src

# 4. Build both production container images locally (pekko-cdc-capture & pekko-cdc-worker)
sbt dockerBuild

# 5. Verify canonical 3-module package layout, license files, and documentation tree
python3 support/scripts/check-layout.py
```

---

## Documentation

### Engineering Reference Guides ([`docs/guide/`](docs/guide))
- **[Architecture & SPI Extension Guide](docs/guide/architecture.md)** — Sub-package map, `cdc.spi` extension contracts for custom sources/sinks, `D / L / J / T` database schema inventory, and REST API endpoints.
- **[Configuration & Account Isolation](docs/guide/configuration.md)** — Complete `pekko.cdc.*` HOCON reference, MySQL binlog prerequisites, and least-privilege account isolation rules.
- **[Deployment & Operations](docs/guide/deployment.md)** — Local dual-role execution, Docker Compose topology, `cdc-ctl.sh` lifecycle ops, [Grafana Dashboard](support/grafana/pekko-cdc-overview.json), and production Kubernetes Kustomize deployment (`CaptureDomainSharding` + `Worker HPA`).

### Technical Design Deep-Dive Series
 Five in-depth systems engineering articles dissecting the core protocols, failure matrices, and empirical benchmarks against Apache Flink CDC 3.6:
- **English Edition**: [`docs/articles/README.md`](docs/articles/README.md) ([01](docs/articles/01-why-pekko-for-resident-cdc.md) · [02](docs/articles/02-source-and-recovery-contract.md) · [03](docs/articles/03-real-mysql-journal-failure.md) · [04](docs/articles/04-batch-to-stream-low-high.md) · [05](docs/articles/05-pekko-vs-flink-cdc.md))
- **Chinese Edition (中文版)**: [`docs/zh/articles/README.md`](docs/zh/articles/README.md) ([01](docs/zh/articles/01-why-pekko-for-resident-cdc.md) · [02](docs/zh/articles/02-source-and-recovery-contract.md) · [03](docs/zh/articles/03-real-mysql-journal-failure.md) · [04](docs/zh/articles/04-batch-to-stream-low-high.md) · [05](docs/zh/articles/05-pekko-vs-flink-cdc.md))

---

## License

Licensed under the [Apache License, Version 2.0](LICENSE) (same license as [Apache Pekko](https://pekko.apache.org/)). See [`NOTICE`](NOTICE) for attribution details.
