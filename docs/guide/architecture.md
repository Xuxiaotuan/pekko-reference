# Architecture, Package Hierarchy & SPI Extension Guide

This guide documents Pekko CDC's five-module acyclic compile boundary (`common`, `storage`, `capture`, `worker`, and optional `iceberg`), cohesive sub-package hierarchy, `cdc.spi` extension points for new database and lakehouse dialects, Pekko-Native CDC v2 switches (`CdcV2FeatureFlags`), the four persistent state domains (`D / L / J / T`), and the REST & Artery introspection control plane.

![Pekko CDC Sharded Actor Architecture & Four State Domains](../assets/arch-overview.svg)

---

## 1. Module Isolation & Dependency Graph

[`build.sbt`](../../build.sbt) enforces strict compile-time separation between upstream binlog capture and downstream table execution:

```mermaid
flowchart BT
  common["common (pekko-cdc-common)<br/>cdc.{spi, model, algebra, telemetry, config, jdbc, journal, schema, cluster}"]
  storage["storage (pekko-cdc-storage)<br/>cdc.{sharedlog.*, control, verify}"]
  capture["capture (pekko-cdc-capture)<br/>cdc.capture.{., api, runtime, guard, gc, mysql, postgres}"]
  worker["worker (pekko-cdc-worker)<br/>cdc.worker.{., kernel, stream, causality, bootstrap.*, sink.mysql, sink.postgres}"]
  iceberg["iceberg (pekko-cdc-sink-iceberg)<br/>cdc.sink.iceberg"]

  storage -->|"Compile"| common
  capture -->|"Compile"| storage
  worker -->|"Compile"| storage
  iceberg -->|"Compile"| storage
  worker -.->|"Test Scope Only (In-JVM E2E)"| capture
```

- **Zero Split Packages**: Every Scala package belongs to exactly one SBT module, ensuring clean encapsulation and module boundaries.
- **Capture / Worker Role Separation & Minimal Blast Radius**: `pekko-cdc-capture` (`role=capture`) serves as the upstream Binlog Capture & Cluster Control Plane (exclusively owning `pekko-http` + `io.debezium`), while `pekko-cdc-worker` (`role=worker`) runs as a headless sharded execution engine shipping **zero `io.debezium` and zero `pekko-http` JARs** in production.

---

## 2. Sub-Package Map & Key Source Files

### 2.1 `common/` — Core Domain Models, Pure SPIs, Wire Codecs & Journal (`J`)

| Package | Key Classes | Responsibility |
| :--- | :--- | :--- |
| `cdc.spi` | [`SourceCaptureEngine.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SourceCaptureEngine.scala), [`SharedLogBackend.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SharedLogBackend.scala), [`SnapshotSourceReader.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SnapshotSourceReader.scala), [`SinkApplyEngine.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SinkApplyEngine.scala), [`TargetSchemaEvolver.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/TargetSchemaEvolver.scala) | Pure Service Provider Interfaces decoupling the scheduling kernel from MySQL/WAL/storage implementations (zero reverse dependency on `storage`) |
| `cdc.model` | [`CdcDomainAliases.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcDomainAliases.scala), [`CdcLifecycleTypes.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcLifecycleTypes.scala), [`TablePhase.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/TablePhase.scala), [`CdcFastJson.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcFastJson.scala), [`MySQLCdcEnvelope.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala), [`MySQLCdcGroup.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala), [`CdcCapturedBatch.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcCapturedBatch.scala), [`ExecutionFailure.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala), [`CdcMetrics.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcMetrics.scala) | Dialect-neutral domain aliases, sealed lifecycle ADTs, low-allocation Jackson streaming codec, `parsePreboundCanonical` zero-re-encode hints, atomic transaction groups (`I_g`), failure algebra, and metrics |
| `cdc.config` | [`CdcPlatformSettings.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcPlatformSettings.scala), [`CdcV2FeatureFlags.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcV2FeatureFlags.scala), [`BootstrapAdmission.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/BootstrapAdmission.scala), [`CdcTaskModels.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcTaskModels.scala) | Typed HOCON configuration parsing, centralized v2 feature switches (`pekko-wal`, `durable-state`, `work-pulling`, `external-allocation`), UUID lineage validation, concurrency semaphores, and API payload models |
| `cdc.jdbc` | [`FencedJdbc.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/FencedJdbc.scala), [`CdcConnectionPool.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/CdcConnectionPool.scala), [`JdbcUrlNormalizer.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/JdbcUrlNormalizer.scala) | Pre/post-commit epoch-fenced JDBC transactions and role-isolated HikariCP connection pools |
| `cdc.journal` | [`BootstrapJournal.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala), [`DurableStateBootstrapJournal.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala), [`BootstrapJournalProgressVerifier.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala), [`MonotonicRevisionFence.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/MonotonicRevisionFence.scala), [`BootstrapProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapProtocol.scala) | Per-table progress journal supporting both `EventSourcedBehavior` (`LIMIT 2 FOR SHARE` verifier) and unified Pekko 1.1 `DurableStateBehavior` (`asBootstrapJournal` + lazy dual-read migration) |
| `cdc.schema` | [`CdcTableSchema.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/CdcTableSchema.scala), [`CdcSchemaEvolution.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/CdcSchemaEvolution.scala) | Canonical table schema AST and lossless online DDL compatibility planner |
| `cdc.cluster` | [`CdcBinaryWireSerializer.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala), [`TablePushProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/TablePushProtocol.scala), [`CaptureRingProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CaptureRingProtocol.scala), [`WalWireProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/WalWireProtocol.scala), [`CdcRuntimeLeaseStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcRuntimeLeaseStore.scala) | Zero-copy Artery `ByteBufferSerializer` (ID `20261214`), sharded push/lifecycle/InspectActor protocols, DData CRDT caches (`CdcNodeTelemetrySink`), and capture lease fencing |

### 2.1b `storage/` — Shared Log (`L` / `pekko-wal`), Control Stores & Live XOR Verify

| Package | Key Classes | Responsibility |
| :--- | :--- | :--- |
| `cdc.sharedlog.store` | [`MySQLCaptureStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala), [`CaptureSchemaStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSchemaStore.scala), [`CaptureMySqlBatchAppender.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureMySqlBatchAppender.scala), [`CapturePrimaryWalAppender.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CapturePrimaryWalAppender.scala), [`CaptureLogPartitionManager.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala), [`CaptureSubscriptionStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSubscriptionStore.scala) | Modularized shared-log facade, content-addressed schema LRU + DDL fences, MySQL `RANGE(seq)` batch appender, primary `pekko-wal` routing appender, $O(1)$ `DROP PARTITION` GC, and `[B, K]` interval routing |
| `cdc.sharedlog.wal` | [`PekkoWalSegmentStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalSegmentStore.scala), [`PekkoWalPrimaryLog.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalPrimaryLog.scala), [`PekkoWalSharedLogBackend.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalSharedLogBackend.scala), [`PekkoWalReplicationActor.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalReplicationActor.scala), [`PekkoWalClusterCoordinator.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalClusterCoordinator.scala) | Track C2 sequential rolling segment WAL (`CRC32C` + 4 KB BloomFilter + `.idx`), 2/3 Artery Quorum replication, `StreamRefs` follower catch-up, and consumer-floor segment reclamation |
| `cdc.sharedlog.ring` | [`CaptureRingBuffer.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ring/CaptureRingBuffer.scala) | `128 MiB` in-memory hot frame ring with Active-Leader-only `CaptureRingResponder` and non-blocking `CaptureRingClient.fetchGapAsync` |
| `cdc.sharedlog.ack` | [`CaptureAckChainStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala), [`CaptureConsumerStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala), [`CaptureWake.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureWake.scala) | SHA-256 `ACK` coverage chain, monotonic anchor folding, per-subscription GC watermarks, and idle-source `WAKE` slots |
| `cdc.sharedlog.codec` | [`CapturePayloadCodec.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/codec/CapturePayloadCodec.scala) | `Z1:` Deflate frame compression and V2 uniform batch-header deduplication (`< 2 KiB` skip-Deflate) |
| `cdc.sharedlog.client` | [`CaptureControlClient.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureControlClient.scala), [`CaptureTableGraphAccess.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala), [`CapturedLogReader.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CapturedLogReader.scala) | Worker-side shared-log client and lock-free `prevSubscriptionSeq` push/ring/pull switchover |
| `cdc.control` | [`CdcTaskStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStore.scala), [`CdcTaskBatchStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskBatchStore.scala), [`CdcClusterTelemetryStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcClusterTelemetryStore.scala), [`CdcSourceCatalogDiscovery.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcSourceCatalogDiscovery.scala), [`CdcMetricsRegistry.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcMetricsRegistry.scala) | Durable task/batch catalog, cluster-wide node heartbeat & telemetry aggregation (`pekko_cdc_cluster_nodes_v1`), and upstream catalog PK discovery |
| `cdc.verify` | [`LiveXorHashVerifier.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/LiveXorHashVerifier.scala), [`CdcXorHash128.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/CdcXorHash128.scala) | Same-cut online 128-bit homomorphic XOR-Hash verifier supporting both MySQL and WAL verification cuts |

### 2.2 `capture/` — Upstream Binlog Capture, Cluster Control Plane & Runtime UI

| Package | Key Classes | Responsibility |
| :--- | :--- | :--- |
| `cdc.capture` | [`CaptureMain.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureMain.scala), [`CdcCaptureRuntimeMain.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CdcCaptureRuntimeMain.scala) | Capture process entrypoint wiring HTTP `:8080/ui`, Artery push/control proxy, `CdcClusterNodeReporter`, and `LocalCaptureDomains` |
| `cdc.capture.api` | [`CdcTaskRoutes.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcTaskRoutes.scala), [`CdcCaptureControlService.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcCaptureControlService.scala), [`CdcTopologyInspector.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcTopologyInspector.scala), [`CdcTopologyModels.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcTopologyModels.scala), [`CdcRuntimeConfigView.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcRuntimeConfigView.scala), [`CdcApiJsonCodecs.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcApiJsonCodecs.scala) | Cluster `/api/v1/*` REST control plane, `/api/v1/cdc-topology`, Artery `InspectActor` introspection, strongly-typed DTO JSON codecs, redacted config view, and two-layer Pekko Actor Runtime Console (`/ui`) |
| `cdc.capture.runtime` | [`CdcCaptureRuntime.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CdcCaptureRuntime.scala), [`LocalCaptureDomains.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) | Local domain election on every pod (`CaptureOwnershipClassifier`), subscription reconciliation, per-table quota circuit breaker, and $O(1)$ partition + 3-tier GC |
| `cdc.capture.guard` | [`CaptureStartupGuard.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureStartupGuard.scala), [`CaptureReleaseGuard.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureReleaseGuard.scala), [`CaptureResourceObserver.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureResourceObserver.scala) | Fail-closed startup recovery admission and bounded close/session release verification |
| `cdc.capture.gc` | [`CaptureLogPhysicalReclaimer.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/gc/CaptureLogPhysicalReclaimer.scala) | Fragmentation-triggered online InnoDB tablespace reclamation (`ALTER TABLE ... ENGINE=InnoDB`) |
| `cdc.capture.mysql` | [`SharedMySQLCapture.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala), [`MySQLCdcGroupAssembler.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala), [`MySQLSourceRecordDecoder.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLSourceRecordDecoder.scala), [`DebeziumEngineAccess.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/DebeziumEngineAccess.scala) | MySQL implementation of `SourceCaptureEngine`: `GET_LOCK` fencing, `Link_buf` callback barrier, and PK-update pairing |

### 2.3 `worker/` — Headless Sharded Execution Engine, Distributed Snapshot & Target Sink

| Package | Key Classes | Responsibility |
| :--- | :--- | :--- |
| `cdc.worker` | [`WorkerMain.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/WorkerMain.scala), [`CdcRuntime.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/CdcRuntime.scala) | Headless Worker entrypoint (`0` HTTP / `0` Debezium JARs) booting Pekko Cluster, `ShardedTaskActivator` ClusterSingleton, `TableCdcSharding`, and `CdcClusterNodeReporter` |
| `cdc.worker.kernel` | [`CdcBootstrapKernel.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala), [`CdcTableSessionFactory.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala), [`CdcJdbcConnections.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcJdbcConnections.scala) | Dedicated `cdc-graph-blocking` thread pool, 7-role JDBC pool isolation, and per-table session assembly |
| `cdc.worker.stream` | [`TableActor.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala), [`TableCdcGraph.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala), [`SnapshotChunkWorker.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotChunkWorker.scala), [`ShardedCdcWorkerService.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/ShardedCdcWorkerService.scala) | Pure functional sharded table FSM, `mapAsync(1)` ordered graph with ACK coalescing, and cluster-wide chunk worker pool |
| `cdc.worker.bootstrap` | [`BootstrapRunner.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunner.scala), [`BootstrapAuditor.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapAuditor.scala) | Dialect-agnostic `B -> Snapshot -> F -> Replay(B, F]` state machine and cryptographic window auditor |
| `cdc.worker.bootstrap.mysql` | [`BootstrapSnapshot.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala), [`BootstrapSnapshotStrategy.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala), [`OnlineDdlTableGraphEvolver.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala) | MySQL implementation of `SnapshotSourceReader` (SQL row-constructor PK splitting) and `TargetSchemaEvolver` |
| `cdc.worker.sink.mysql` | [`MySQLCdcApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala), [`GroupLedgerStore.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala), [`MySQLRowValueBinder.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLRowValueBinder.scala) | MySQL implementation of `SinkApplyEngine`: PK-hash bucketed batch upserts and atomic `pekko_sync_cdc_group_ledger` |
| `cdc.worker.sink.postgres` | [`PostgresSinkApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala) | PostgreSQL implementation of `SinkApplyEngine`: `INSERT ... ON CONFLICT (pk) DO UPDATE` upserts, PK-mutation `DELETE + UPSERT`, and single-transaction ledger deduplication |

---

## 3. Extending Pekko CDC (`cdc.spi`)

To add a new upstream source or downstream target dialect without modifying the Pekko Cluster Sharding or stream-execution kernel:

1. **Adding a New Target Sink (e.g., `cdc.worker.sink.clickhouse`; see [`PostgresSinkApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala) as a reference dialect)**:
   - Implement [`SinkApplyEngine`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SinkApplyEngine.scala) (`commit(subscriptionId, executionId, batch): Future[BatchCommitResult]`), ensuring deterministic deduplication by `batchId` / `groupId` on recovery.
   - Optionally implement [`TargetSchemaEvolver`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/TargetSchemaEvolver.scala) (`ensureSchema`) or pass `TargetSchemaEvolver.NoOp`.
   - Wire the new sink in `CdcTableSessionFactory`—`TableActor` and `TableCdcGraph` require zero changes.
2. **Adding a New Upstream Source Dialect (e.g., `cdc.capture.postgres` + `cdc.worker.bootstrap.postgres`)**:
   - Implement [`SourceCaptureEngine`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SourceCaptureEngine.scala) in `capture/` to decode WAL/redo records into canonical `CdcGroup` frames in `L` and advance `D` along contiguous covered callback prefixes.
   - Implement [`SnapshotSourceReader`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SnapshotSourceReader.scala) in `worker/` to perform repeatable-read primary-key chunk scans (`maximum`, `nextUpper`, `scanDirect`).

---

## 4. State Domains & REST Control Endpoints

### 4.1 Persistent Tables Across `D / L / J / T`

| Domain | Physical Tables | Instance | Provisioning | Role |
| :--- | :--- | :--- | :--- | :--- |
| **Fence** | `pekko_capture_control` | Source DB | Auto-created by Capture | Idempotent `SUBSCRIBE / STOP / LOW / HIGH / F / WAKE` marker transactions |
| **`D`** | `<offset>_<sha256>`, `<history>_<sha256>` | State DB | Auto-created per `captureId` | Debezium JDBC restart offset and captured DDL history |
| **`L`** | `pekko_capture_log` (`RANGE(seq)`), `pekko_capture_log_pinned`, `pekko_capture_subscriptions`, `pekko_capture_fences`, `pekko_capture_consumers_v1`, `pekko_capture_ack_checkpoints_v1` | State DB | Auto-created by `MySQLCaptureStore` | Rolling range-partitioned frame log ($O(1)$ `DROP PARTITION`), pinned control archive, `[B, K]` routing intervals, snapshot fences, and GC watermarks |
| **Control** | `pekko_cdc_tasks_v1`, `pekko_cdc_capture_subscription_v1`, `pekko_cdc_runtime_leases_v1`, `pekko_cdc_cluster_nodes_v1` | State DB | Auto-created on boot | Task metadata catalog, readiness projection, capture leases, and live Capture/Worker node heartbeats |
| **`J`** | `event_journal`, `event_tag`, `snapshot` | State DB | Pre-created via `pekko-persistence-schema.sql` | Per-table event-sourced state machine journal |
| **`T`** | Target tables + `pekko_sync_cdc_group_ledger` + `pekko_bootstrap_targets` | Target DB | Ledger pre-created via `pekko-sync-cdc-group-ledger-schema.sql` | Atomic target DML + transaction-group deduplication ledger |

### 4.2 Cluster REST API & Runtime Web UI (`pekko-cdc-capture`, Port `8080`)

| Endpoint | Description |
| :--- | :--- |
| `GET /` &rarr; `GET /ui` | Built-in Two-Layer Pekko Actor Runtime Console (`Cluster Topology`, per-table `Execution Pipeline DAG`, live `Pekko Actor & Mailbox` introspection, `D/L/J/T` watermarks, and parameters) |
| `GET /ready` | Capture API readiness. Checks startup, cluster membership, and a query to the control database. |
| `GET /metrics` | Prometheus text exposition endpoint (task phase gauges, fast-path vs fallback counters, snapshot/sink metrics) |
| `GET /api/v1/cdc-v2/status` | Live Pekko-Native CDC v2 telemetry (`CdcBinaryWireSerializer` counters, `CaptureRingBuffer` utilization/hits/misses, and primary/shadow `pekko-wal` segment stats) |
| `GET /api/v1/cdc-status` | Overall platform health, active sharded entity count, and concurrency capacity |
| `GET /api/v1/cdc-cluster` | Cluster-wide aggregated node heartbeats (`capture` + `worker` pods), shared-log `L` ledger usage, and summed KPIs |
| `GET /api/v1/cdc-topology` | Live Pekko Cluster Sharding placement (`GetClusterShardingStats`), active/standby domains, Receptionist pools, and passivated subscriptions |
| `GET /api/v1/cdc-config` | Sanitized effective HOCON & runtime configuration parameters (`pekko.cdc.*`, cluster roles, and limits) |
| `GET /api/v1/cdc-metrics` | Cluster-aggregated JSON telemetry summary and per-phase task distribution |
| `GET /api/v1/cdc-captures` | Readiness (`ADMISSION_READY`, etc.) and runtime health for every configured `captureId` |
| `GET /api/v1/cdc-captures/{captureId}/tables?pattern=` | Discover upstream base tables, ordered PK columns, and estimated row counts |
| `POST /api/v1/cdc-tasks` | Submit a single resident table sync task (`captureId`, `table`, `targetTable`, `generation`) |
| `POST /api/v1/cdc-tasks/batch` | Batch-onboard multiple PK tables by regex `tablePattern` or explicit `tables` list |
| `POST /api/v1/cdc-task-batches` | Accept the same batch definition as a durable job and return HTTP 202 with a job ID. Send an `Idempotency-Key` of 1–128 letters, digits, underscores, or hyphens. Reusing the key for a different definition in the same capture returns HTTP 409. |
| `GET /api/v1/cdc-task-batches/{jobId}?after=&pageSize=` | Read job status and a page of table results. Start at `after=0` and pass the returned `nextAfter` to continue. A submitted item has a durable task record. Query the task to see its replication phase. |
| `POST /api/v1/cdc-tasks/batch-action` | Execute bulk lifecycle transitions (`resume`, `pause`, `cancel`) across task IDs or phase filters |
| `GET /api/v1/cdc-tasks?after=&pageSize=&phase=` | Cursor-paginated list of tasks (up to `100` per page, optional `phase` filter) |
| `GET /api/v1/cdc-tasks/{taskId}` | Detailed status, recovery evidence, and credential-redacted failure diagnostics for one task |
| `GET /api/v1/cdc-tasks/{taskId}/actor-detail` | Non-waking Artery `InspectActor` introspection (incarnation `#UID`, FSM behavior, dispatcher, passivation countdown, and supervision tree) |
| `POST /api/v1/cdc-tasks/{taskId}/pause` | Gracefully drain current batch and pause a `TableActor` while retaining its `L` subscription |
| `POST /api/v1/cdc-tasks/{taskId}/resume` | Resume a `PAUSED` table directly from its last durable checkpoint without re-snapshotting |
| `POST /api/v1/cdc-tasks/{taskId}/resync` | Cancel current generation and trigger a clean lockless resync under the next `generation` |
| `POST /api/v1/cdc-tasks/{taskId}/cancel` | Idempotently cancel a table task, stopping its `TableActor` stream and sealing `STOP` (`K`) in `L` |
| `POST /api/v1/cdc-tasks/{taskId}/verify` | Verify a streaming task at a covered source fence. The verifier briefly holds a source-table write barrier while the target reaches the fence and both repeatable-read views open. It releases that barrier before hashing rows. A completed check reports `status: verified`, `fenceSequence` and a Boolean `consistent`. A busy task, unsupported relation or unproven cut reports `evidence_incomplete` with `consistent: null`. |
| `GET / PUT / DELETE /api/v1/cdc-qos/{scope}` | Manage three-tier dynamic token-bucket QoS policies (`task:<id> -> capture:<id> -> global`, hot-broadcast via Pekko DData `LWWMap`) |
| `GET / POST / DELETE /api/v1/cdc-auto-routes` | Manage database-level regex auto-onboarding rules with idempotent MySQL / PostgreSQL `CREATE TABLE IF NOT EXISTS` provisioning |
