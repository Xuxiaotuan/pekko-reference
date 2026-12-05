# Changelog

All notable architectural milestones and releases of **Pekko CDC** are documented in this file.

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
