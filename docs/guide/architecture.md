# Architecture, Package Hierarchy & SPI Extension Guide

This guide documents Pekko CDC's two-role deployment topology, end-to-end subscription and initialization flows, five-module acyclic compile boundary (`common`, `storage`, `capture`, `worker`, and optional `iceberg`), cohesive sub-package hierarchy, `cdc.spi` extension points, the four persistent state domains (`D / L / J / T`), and the REST & Artery introspection control plane.

Related freeze contracts: [Consistency & Recovery Contract](consistency.md) · [Support Matrix & Compatibility](support-matrix.md) · [Configuration Reference](configuration.md) · [v0.9 Freeze Manifest](../releases/v0.9-freeze.md)

![Pekko CDC Sharded Actor Architecture & Four State Domains](../assets/arch-overview.svg)

---

## 1. Deployment Roles, Data Flow & Single-Writer Boundaries

Pekko CDC deploys strictly **two runtime roles** (`role=capture` and `role=worker`). There is **no third coordinator or broker role**; cluster coordination combines Pekko Cluster Bootstrap / Sharding with durable fencing in the State DB.

```mermaid
flowchart TB
  subgraph SRC["Source MySQL (Dedicated Instance, @@server_uuid = U_src)"]
    SRC_TBL["Business Tables (e.g. orders_06)<br/>InnoDB · binlog_format=ROW · binlog_row_image=FULL"]
    SRC_CTRL["pekko_capture_control<br/>SUBSCRIBE / STOP / LOW / HIGH / F / WAKE"]
  end

  subgraph CAP["Role 1: pekko-cdc-capture (CaptureMain -> CdcCaptureRuntimeMain -> CaptureGuardian)"]
    CAP_API["Control HTTP API (:8080)<br/>CdcTaskRoutes · /api/v1/* · /ui · /ready · /metrics"]
    CAP_DOM["LocalCaptureDomains<br/>Per-pod CaptureDomainActor (1 Active Owner via Lease + GET_LOCK)"]
    CAP_READ["SharedMySQLCapture<br/>Debezium 3.6.1 · Pending Callback Barrier · Group Assembler"]
    CAP_GC["CaptureGarbageCollector<br/>ACK Folding · RANGE(seq) DROP PARTITION · GROUP GC · Quota Breaker"]
    CAP_PROXY["WorkerTableShardProxy<br/>Artery TCP PushCompressedBatch (best-effort fast path)"]
  end

  subgraph STATE["State MySQL (Dedicated Instance, @@server_uuid = U_state != U_src)"]
    CTRL_DB["Control & Lease Tables<br/>pekko_cdc_tasks_v1 · pekko_cdc_capture_subscription_v1<br/>pekko_cdc_capture_owner_v1 · pekko_cdc_cluster_nodes_v1"]
    D_STORE["Domain D: Debezium Offsets & History<br/>capture_offsets_* · capture_history_*"]
    L_STORE["Domain L: Shared Log & GC Watermarks<br/>pekko_capture_log RANGE(seq) · pekko_capture_log_pinned<br/>pekko_capture_subscriptions · pekko_capture_fences<br/>pekko_capture_consumers_v1 · pekko_capture_ack_checkpoints_v1"]
    J_STORE["Domain J: Per-Table Journal<br/>event_journal · event_tag · snapshot"]
  end

  subgraph WRK["Role 2: pekko-cdc-worker (WorkerMain -> CdcRuntime -> WorkerGuardian · 0 Debezium / 0 HTTP JARs)"]
    WRK_ACT["ShardedTaskActivator (ClusterSingleton)<br/>Reconciles desired tasks -> TableCdcSharding"]
    WRK_SNAP["SnapshotChunkWorkerPool / Router<br/>Lockless PK Range Scans (fast-snapshot=true)"]
    WRK_TBL["TableActor (ClusterSharding · 100 Shards · 3m Passivation)"]
    WRK_BOOT["BootstrapRunner & BootstrapSnapshotStrategy<br/>B -> Snapshot -> F -> Replay(B, F] -> Audit -> STREAMING"]
    WRK_GRAPH["TableCdcGraph (ensureSchema -> Sink -> J -> Table ACK)<br/>SubSpanBatchPipeline / MySQLCdcApplyEngine"]
  end

  subgraph TGT["Target MySQL (Dedicated Instance, @@server_uuid = U_tgt != U_state)"]
    T_STORE["Domain T: Target Mirrors & Deduplication Ledger<br/>Target Tables · pekko_sync_cdc_group_ledger<br/>pekko_sync_cdc_ledger_floor · pekko_bootstrap_targets"]
  end

  CAP_API -->|"Task CRUD / desired_state"| CTRL_DB
  CAP_DOM -->|"Lease election & heartbeat"| CTRL_DB
  CAP_DOM --> CAP_READ
  CAP_DOM --> CAP_GC
  CAP_READ -->|"1 Binlog connection (ROW/FULL)"| SRC_TBL
  CAP_READ -->|"Idempotent marker writes"| SRC_CTRL
  CAP_READ -->|"GROUP / SCHEMA / BARRIER / ACK"| L_STORE
  CAP_READ -->|"Async flush after L cover (D)"| D_STORE
  CAP_READ -->|"Fast-path batch push"| CAP_PROXY
  CAP_GC -->|"3-tier GC under owner lease"| L_STORE

  CAP_PROXY -.->|"Artery TCP Push (hint; L is fallback)"| WRK_TBL
  WRK_ACT -->|"Poll active catalog"| CTRL_DB
  WRK_ACT -->|"Wake / schedule"| WRK_TBL
  WRK_TBL --> WRK_BOOT
  WRK_TBL --> WRK_GRAPH
  WRK_BOOT -->|"Read-only RR chunks"| SRC_TBL
  WRK_SNAP -->|"Parallel RR chunks"| SRC_TBL
  WRK_BOOT -->|"Request B / LOW / HIGH / F / STOP"| CAP_API
  WRK_BOOT -->|"Direct snapshot / (B,F] replay"| T_STORE
  WRK_BOOT -->|"BootstrapProgress events"| J_STORE
  WRK_GRAPH -->|"Durable pull fallback & Table ACK"| L_STORE
  WRK_GRAPH -->|"Atomic DML + Group Ledger"| T_STORE
  WRK_GRAPH -->|"Coalesced checkpoints & verified receipts"| J_STORE
```

> [!IMPORTANT]
> `GET /ready` on `pekko-cdc-capture` (`:8080`) checks process startup, Pekko cluster membership, and a lightweight query to the State DB. It is a **control-plane liveness/readiness helper only**—it does NOT prove that `SharedMySQLCapture` has reached `ADMISSION_READY` or that downstream Worker tables have caught up. Inspect `/api/v1/cdc-captures`, `/api/v1/cdc-tasks/{taskId}`, and Prometheus metrics (`:8080/metrics` on Capture, `:9090/metrics` on Worker) to judge data-plane health.

### 1.1 Durable Store Single-Writer & Cross-Role Failure Matrix

Every persistent store maps to a single authoritative writer (or strictly partitioned single-writer keyspace):

| Durable Store / Table | Physical Instance | Single Authoritative Writer | Fencing / Atomicity Mechanism | Cross-Role Failure Impact |
| :--- | :--- | :--- | :--- | :--- |
| `pekko_capture_control` | Source DB | Active `SharedMySQLCapture` (`role=capture`) | Capture owner lease + State DB `GET_LOCK`; idempotent marker keys | Capture down pauses new `B / LOW / HIGH / F / K` markers; running Workers continue draining already-appended `L` frames |
| `capture_offsets_*` & `capture_history_*` (`D`) | State DB | Active `SharedMySQLCapture` (`role=capture`, via Debezium JDBC storage) | Exclusive `sdk-state-username`; advances only along contiguous `L`-covered callback prefix | Lagging `D` flush causes benign replay from older `D` on Capture restart (deduplicated in `L`); Workers unaffected |
| `pekko_capture_log` (`RANGE(seq)`), `pekko_capture_log_pinned`, `pekko_capture_subscriptions`, `pekko_capture_fences`, `pekko_capture_ack_checkpoints_v1` (`L`) | State DB | Active `SharedMySQLCapture` & `CaptureGarbageCollector` (`role=capture`) | Reader head lock (`pekko_capture_readers FOR UPDATE`) + owner `GET_LOCK` + `FencedJdbc` | Capture crash halts new `L` appends until standby Capture elects; Workers keep reading/applying existing `L` and fail closed on missing frames |
| `pekko_capture_consumers_v1` (`L` GC watermarks) | State DB | Per-subscription owning `Worker` (`TableCdcGraph` / `BootstrapRunner`) for `observed_floor` & `journal_floor`; Capture GC deletes rows ONLY for terminal `CANCELED` subscriptions | `projectConsumerJournal` enforces monotonic floor; `projectBootstrapVerified` runs in `REPEATABLE READ` + `event_journal ... LIMIT 2 FOR SHARE` | Worker crash stops advancing its subscription's floor, pinning `L` GC safely (up to `per-table-max-log-bytes` quota breaker) without affecting sibling tables |
| `pekko_cdc_tasks_v1` & `pekko_cdc_capture_subscription_v1` | State DB | Control API (`role=capture`) owns desired intent & catalog mutations; Capture projects `capture_readiness`; Worker updates execution phase/failure status per `task_id` | Row-level `FOR UPDATE` + `control_revision` + `definition_hash` uniqueness | Control API outage blocks new submissions/pause/cancel; active Worker streams keep replicating |
| `pekko_cdc_capture_owner_v1` | State DB | `LocalCaptureDomains` (`role=capture`) | Monotonic `owner_epoch` + `owner_attempt` + TTL lease + `GET_LOCK` | Capture pod kill triggers standby election (~hundreds of ms) + Debezium restart (seconds) |
| `event_journal`, `event_tag`, `snapshot` (`J`) | State DB | Single active sharded `TableActor` / `BootstrapJournal` entity per `(captureId, subscriptionId)` (`role=worker`) | Pekko Cluster Sharding single-entity guarantee + `BootstrapProgress.revision` CAS + `BootstrapJournalProgressVerifier` | Worker pod crash triggers shard rebalance onto surviving Worker; recovery resumes from last durable `J` event (`deltaAfter`) |
| Target business tables, `pekko_sync_cdc_group_ledger`, `pekko_sync_cdc_ledger_floor`, `pekko_bootstrap_targets` (`T`) | Target DB | Owning `Worker` (`BootstrapRunner` / `MySQLCdcApplyEngine` / `SubSpanBatchPipeline`) per target table | Per-table `pekko_bootstrap_targets` claim (`FOR UPDATE`) + same-tx `GroupLedgerStore` SHA-256 receipts + `pekko_sync_cdc_ledger_floor FOR SHARE` | Target outage pauses affected table(s) with bounded backoff (`CommitUnknown` / `Transient`); Capture keeps writing `L` independently |

---

## 2. End-to-End Subscription & Initialization Sequence (`orders_06`)

The diagram below traces a full subscription lifecycle for `orders_06` across both independent acknowledgement loops (**Source ACK -> `D`** vs. **`T -> J -> Table ACK`**) and all three initialization branches implemented in [`BootstrapRunner.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunner.scala) and [`BootstrapSnapshotStrategy.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala).

```mermaid
sequenceDiagram
  autonumber
  participant API as Client / Capture HTTP
  participant CAP as Capture (SharedMySQLCapture)
  participant SRC as Source DB (orders_06 + control)
  participant D as Debezium D (Offsets)
  participant L as Shared Log L (State DB)
  participant WRK as Worker (TableActor / Bootstrap / Graph)
  participant T as Target DB T (Mirror + Ledger)
  participant J as Journal J (EventSourced)

  Note over API,J: Phase 1 - Task Admission & Lower Boundary B
  API->>L: POST /api/v1/cdc-tasks (orders_06, gen=g1) -> taskId + B_PENDING intent
  CAP->>SRC: Verify schema & write SUBSCRIBE marker (pekko_capture_control)
  SRC-->>CAP: Binlog stream delivers SUBSCRIBE + TX END
  CAP->>L: Bind subscription B (CAPTURE_READY) + append BARRIER & ACK frame

  rect rgb(235, 245, 255)
    Note over CAP,D: Swimlane A - Source ACK -> D (Decoupled from Workers)
    CAP->>CAP: Contiguous prefix of Pending callbacks covered in L
    CAP->>D: handle.markProcessedAndFinished() (RAW_ACK_BEGIN -> RAW_ACK_RETURNED)
    D-->>D: Periodic JDBC flush (offset-flush-interval-ms = 1000)
  end

  WRK->>L: registerConsumer(BOOTSTRAP) + claim target in T
  WRK->>SRC: source.maximum() -> frozen upper PK (or None if empty)

  Note over WRK,J: Phase 2 - Three Initialization Branches
  alt Branch (a): Non-Empty Fast Parallel Snapshot (fast-snapshot = true, K8s default)
    WRK->>T: registerDirectPlan(revision, upper, PK ranges)
    WRK->>SRC: Parallel RR chunk scans via SnapshotChunkWorker pool / local pool
    SRC-->>WRK: Disjoint PK chunk pages
    WRK->>T: Direct chunk writes (withDirectWriter) -> foldCompletionRoot + sealDirectPlan
    WRK->>J: Persist Scanning completion (nextLower == upper, completionRoot)
    WRK->>CAP: requestFence(id_F, action="F")
    CAP->>SRC: Write physical F marker -> binlog END -> cover in L
    WRK->>L: Read bounded (B, F] GROUP frames
    WRK->>T: Replay (B, F] (FULL-image right-overwrite + Group Ledger)
    WRK->>J: Advance Replaying -> Activating (deltaAfter = F.seq)
  else Branch (b): Non-Empty Windowed Spool Fold (fast-snapshot = false)
    loop For each PK window [lower, upper]
      WRK->>CAP: requestFence(w_L, action="LOW") -> covered in L
      WRK->>SRC: RR scan window into RAW spool pages
      WRK->>CAP: requestFence(w_H, action="HIGH") -> covered in L
      WRK->>L: Read (LOW, HIGH] GROUP frames -> BootstrapFold (Z-Set) -> SEALED manifest
      WRK->>T: Apply verified FINAL pages + record completionRoot in J
    end
    WRK->>CAP: requestFence(id_F, action="F") -> covered in L
    WRK->>L: Read bounded (B, F] GROUP frames -> Replay to T -> Activating (deltaAfter = F.seq)
  else Branch (c): Direct Empty Cutover (directEmptyCutover, non-CTID empty table)
    Note over WRK,L: upper == None, index == 0, completionRoot == "" -> NO physical F marker emitted
    WRK->>J: Emit F_READY(directEmptyCutover=true), reuse B (id_B) as logical boundary F = B
    WRK->>J: Transition directly to Activating (fence = id_B, deltaAfter = B.seq)
  end

  Note over WRK,J: Phase 3 - Activation & Streaming Materialization
  WRK->>T: target.activate(auditProof)
  WRK->>J: Persist phase = STREAMING
  WRK->>WRK: Materialize TableCdcGraph from durable J (deltaAfter)

  rect rgb(240, 252, 240)
    Note over CAP,J: Swimlane B - Incremental Streaming (T -> J -> Table ACK)
    SRC-->>CAP: Live DML binlog events for orders_06
    CAP->>L: appendBatchAndCover (single-callback fast path) + Artery push hint
    CAP->>D: Source ACK (independent of Worker)
    CAP-->>WRK: Artery PushCompressedBatch (or pull fallback from L)
    WRK->>T: ensureSchema -> atomic DML + pekko_sync_cdc_group_ledger commit
    WRK->>J: Coalesced persist (coalesce-ack-batches=8 or 150ms idle timer) -> revision
    WRK->>L: acknowledgeTableBatch -> observed_floor (pekko_capture_consumers_v1)
    WRK->>L: afterAck -> projectBootstrapVerified (RR + LIMIT 2 FOR SHARE -> journal_floor)
  end

  Note over API,J: Phase 4 - Cancellation & Ownership Release
  API->>L: POST /api/v1/cdc-tasks/{taskId}/cancel
  alt Subscription still B_PENDING
    WRK->>CAP: cancelPending(id) (no STOP marker required)
  else Subscription CAPTURE_READY
    WRK->>CAP: unsubscribe(id) -> write STOP marker -> bind upper boundary K in L
    WRK->>L: Drain remaining groups through K -> apply to T -> persist J
  end
  WRK->>J: Persist phase = CANCELED
  WRK->>T: target.releaseOwnership()
```

### 2.1 Logical Boundary `F` vs. Physical Fence Markers

Test suites MUST NOT demand the same physical control-table markers across all three initialization paths:

| Initialization Branch | Trigger Condition | Physical Markers Written to `pekko_capture_control` | Logical Activation Boundary `F` |
| :--- | :--- | :--- | :--- |
| **Fast Parallel Snapshot** (`fast-snapshot = true`) | Non-empty table (`source.maximum().isDefined`) | `SUBSCRIBE` (`B`), `F` (`id_F`), plus `STOP` (`K`) on cancel | Covered physical fence `id_F` (`(B, F]` replayed) |
| **Windowed Spool Fold** (`fast-snapshot = false`) | Non-empty table (`source.maximum().isDefined`) | `SUBSCRIBE` (`B`), per-window `LOW` (`w_L`) and `HIGH` (`w_H`), `F` (`id_F`), plus `STOP` (`K`) on cancel | Covered physical fence `id_F` (`(B, F]` replayed) |
| **Direct Empty Cutover** (`directEmptyCutover`) | Empty MySQL table (`!postgresCtid && upper.isEmpty && index == 0 && completionRoot.isEmpty`) | `SUBSCRIBE` (`B`) only (plus `STOP` (`K`) on cancel); **zero** `LOW`, `HIGH`, or physical `F` markers | Synthetic activation fence reusing `id_B` (`F.seq = B.seq`, empty `(B, F]` replay) |

---

## 3. Module Isolation & Dependency Graph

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

## 4. Sub-Package Map & Key Source Files

### 4.1 `common/` — Core Domain Models, Pure SPIs, Wire Codecs & Journal (`J`)

| Package | Key Classes | Responsibility |
| :--- | :--- | :--- |
| `cdc.spi` | [`SourceCaptureEngine.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SourceCaptureEngine.scala), [`SharedLogBackend.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SharedLogBackend.scala), [`SnapshotSourceReader.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SnapshotSourceReader.scala), [`SinkApplyEngine.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SinkApplyEngine.scala), [`TargetSchemaEvolver.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/TargetSchemaEvolver.scala) | Pure Service Provider Interfaces decoupling the scheduling kernel from MySQL/WAL/storage implementations (zero reverse dependency on `storage`) |
| `cdc.model` | [`CdcDomainAliases.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcDomainAliases.scala), [`CdcLifecycleTypes.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcLifecycleTypes.scala), [`TablePhase.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/TablePhase.scala), [`CdcFastJson.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcFastJson.scala), [`MySQLCdcEnvelope.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala), [`MySQLCdcGroup.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala), [`CdcCapturedBatch.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcCapturedBatch.scala), [`ExecutionFailure.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala), [`CdcMetrics.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcMetrics.scala) | Dialect-neutral domain aliases, sealed lifecycle ADTs, low-allocation Jackson streaming codec, `parsePreboundCanonical` zero-re-encode hints, atomic transaction groups (`I_g`), failure algebra, and metrics |
| `cdc.config` | [`CdcPlatformSettings.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcPlatformSettings.scala), [`CdcV2FeatureFlags.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcV2FeatureFlags.scala), [`BootstrapAdmission.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/BootstrapAdmission.scala), [`CdcTaskModels.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcTaskModels.scala) | Typed HOCON configuration parsing, centralized v2 feature switches (`pekko-wal`, `durable-state`, `work-pulling`, `external-allocation`), UUID lineage validation, concurrency semaphores, and API payload models |
| `cdc.jdbc` | [`FencedJdbc.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/FencedJdbc.scala), [`CdcConnectionPool.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/CdcConnectionPool.scala), [`JdbcUrlNormalizer.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/JdbcUrlNormalizer.scala) | Pre/post-commit epoch-fenced JDBC transactions and role-isolated HikariCP connection pools |
| `cdc.journal` | [`BootstrapJournal.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala), [`DurableStateBootstrapJournal.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala), [`BootstrapJournalProgressVerifier.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala), [`MonotonicRevisionFence.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/MonotonicRevisionFence.scala), [`BootstrapProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapProtocol.scala) | Per-table progress journal supporting both `EventSourcedBehavior` (`LIMIT 2 FOR SHARE` verifier) and unified Pekko 1.1 `DurableStateBehavior` (`asBootstrapJournal` + lazy dual-read migration) |
| `cdc.schema` | [`CdcTableSchema.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/CdcTableSchema.scala), [`CdcSchemaEvolution.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/CdcSchemaEvolution.scala) | Canonical table schema AST and lossless online DDL compatibility planner |
| `cdc.cluster` | [`CdcBinaryWireSerializer.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala), [`TablePushProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/TablePushProtocol.scala), [`CaptureRingProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CaptureRingProtocol.scala), [`WalWireProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/WalWireProtocol.scala), [`CdcRuntimeLeaseStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcRuntimeLeaseStore.scala) | Zero-copy Artery `ByteBufferSerializer` (ID `20261214`), sharded push/lifecycle/InspectActor protocols, DData CRDT caches (`CdcNodeTelemetrySink`), and capture lease fencing |

### 4.2 `storage/` — Shared Log (`L` / `pekko-wal`), Control Stores & Live XOR Verify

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

### 4.3 `capture/` — Upstream Binlog Capture, Cluster Control Plane & Runtime UI

| Package | Key Classes | Responsibility |
| :--- | :--- | :--- |
| `cdc.capture` | [`CaptureMain.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureMain.scala), [`CdcCaptureRuntimeMain.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CdcCaptureRuntimeMain.scala) | Capture process entrypoint wiring HTTP `:8080/ui`, Artery push/control proxy, `CdcClusterNodeReporter`, and `LocalCaptureDomains` |
| `cdc.capture.api` | [`CdcTaskRoutes.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcTaskRoutes.scala), [`CdcCaptureControlService.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcCaptureControlService.scala), [`CdcTopologyInspector.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcTopologyInspector.scala), [`CdcTopologyModels.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcTopologyModels.scala), [`CdcRuntimeConfigView.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcRuntimeConfigView.scala), [`CdcApiJsonCodecs.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcApiJsonCodecs.scala) | Cluster `/api/v1/*` REST control plane, `/api/v1/cdc-topology`, Artery `InspectActor` introspection, strongly-typed DTO JSON codecs, redacted config view, and two-layer Pekko Actor Runtime Console (`/ui`) |
| `cdc.capture.runtime` | [`CdcCaptureRuntime.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CdcCaptureRuntime.scala), [`LocalCaptureDomains.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) | Local domain election on every pod (`CaptureOwnershipClassifier`), subscription reconciliation, per-table quota circuit breaker, and $O(1)$ partition + 3-tier GC |
| `cdc.capture.guard` | [`CaptureStartupGuard.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureStartupGuard.scala), [`CaptureReleaseGuard.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureReleaseGuard.scala), [`CaptureResourceObserver.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureResourceObserver.scala) | Fail-closed startup recovery admission and bounded close/session release verification |
| `cdc.capture.gc` | [`CaptureLogPhysicalReclaimer.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/gc/CaptureLogPhysicalReclaimer.scala) | Fragmentation-triggered online InnoDB tablespace reclamation (`ALTER TABLE ... ENGINE=InnoDB`) |
| `cdc.capture.mysql` | [`SharedMySQLCapture.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala), [`MySQLCdcGroupAssembler.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala), [`MySQLSourceRecordDecoder.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLSourceRecordDecoder.scala), [`DebeziumEngineAccess.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/DebeziumEngineAccess.scala) | MySQL implementation of `SourceCaptureEngine`: `GET_LOCK` fencing, `Link_buf` callback barrier, and PK-update pairing |

### 4.4 `worker/` — Headless Sharded Execution Engine, Distributed Snapshot & Target Sink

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

## 5. Extending Pekko CDC (`cdc.spi`)

To add a new upstream source or downstream target dialect without modifying the Pekko Cluster Sharding or stream-execution kernel:

1. **Adding a New Target Sink (e.g., `cdc.worker.sink.clickhouse`; see [`PostgresSinkApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala) as a reference dialect)**:
   - Implement [`SinkApplyEngine`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SinkApplyEngine.scala) (`commit(subscriptionId, executionId, batch): Future[BatchCommitResult]`), ensuring deterministic deduplication by `batchId` / `groupId` on recovery.
   - Optionally implement [`TargetSchemaEvolver`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/TargetSchemaEvolver.scala) (`ensureSchema`) or pass `TargetSchemaEvolver.NoOp`.
   - Wire the new sink in `CdcTableSessionFactory`—`TableActor` and `TableCdcGraph` require zero changes.
2. **Adding a New Upstream Source Dialect (e.g., `cdc.capture.postgres` + `cdc.worker.bootstrap.postgres`)**:
   - Implement [`SourceCaptureEngine`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SourceCaptureEngine.scala) in `capture/` to decode WAL/redo records into canonical `CdcGroup` frames in `L` and advance `D` along contiguous covered callback prefixes.
   - Implement [`SnapshotSourceReader`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SnapshotSourceReader.scala) in `worker/` to perform repeatable-read primary-key chunk scans (`maximum`, `nextUpper`, `scanDirect`).

---

## 6. State Domains & REST Control Endpoints

### 6.1 Persistent Tables Across `D / L / J / T`

| Domain | Physical Tables | Instance | Provisioning | Role |
| :--- | :--- | :--- | :--- | :--- |
| **Fence** | `pekko_capture_control` | Source DB | Auto-created by Capture | Idempotent `SUBSCRIBE / STOP / LOW / HIGH / F / WAKE` marker transactions |
| **`D`** | `<offset>_<sha256>`, `<history>_<sha256>` | State DB | Auto-created per `captureId` | Debezium JDBC restart offset and captured DDL history |
| **`L`** | `pekko_capture_log` (`RANGE(seq)`), `pekko_capture_log_pinned`, `pekko_capture_subscriptions`, `pekko_capture_fences`, `pekko_capture_consumers_v1`, `pekko_capture_ack_checkpoints_v1` | State DB | Auto-created by `MySQLCaptureStore` | Rolling range-partitioned frame log ($O(1)$ `DROP PARTITION`), pinned control archive, `[B, K]` routing intervals, snapshot fences, and GC watermarks |
| **Control** | `pekko_cdc_tasks_v1`, `pekko_cdc_capture_subscription_v1`, `pekko_cdc_runtime_leases_v1`, `pekko_cdc_cluster_nodes_v1` | State DB | Auto-created on boot | Task metadata catalog, readiness projection, capture leases, and live Capture/Worker node heartbeats |
| **`J`** | `event_journal`, `event_tag`, `snapshot` | State DB | Pre-created via `pekko-persistence-schema.sql` | Per-table event-sourced state machine journal |
| **`T`** | Target tables + `pekko_sync_cdc_group_ledger` + `pekko_bootstrap_targets` | Target DB | Ledger pre-created via `pekko-sync-cdc-group-ledger-schema.sql` | Atomic target DML + transaction-group deduplication ledger |

### 6.2 Cluster REST API & Runtime Web UI (`pekko-cdc-capture`, Port `8080`)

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
