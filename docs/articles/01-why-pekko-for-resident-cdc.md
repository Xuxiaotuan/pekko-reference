# Part 01: From Connection-Bound Pipelines to Sharded Decoupling — Execution Model & Resource Boundaries for Multi-Table Resident CDC

**Series Navigation:** [Index](README.md) · **Next:** [Part 02: Kernel Lifecycle of a Row Mutation](02-source-and-recovery-contract.md) · **[中文版](../zh/articles/01-why-pekko-for-resident-cdc.md)**

---

## 1. Three Structural Mismatches in Multi-Table Resident CDC

Synchronizing a handful of high-throughput tables into a data warehouse is a well-solved problem for distributed stream processors. Synchronizing **hundreds or thousands of OLTP tables** from a shared MySQL instance as a **long-lived, dynamically mutating resident service** exposes three sharp structural mismatches in static operator-graph engines:

### 1.1 Upstream Binlog Coupling vs. Slow-Table Backpressure
A MySQL master executes `COM_BINLOG_DUMP_GTID` on a dedicated dump thread per replication client. Opening one Debezium reader per table (or per small job) multiplies network egress and binlog disk reads linearly. Yet multiplexing 500 tables over a single in-memory stream operator graph couples every fast table's progress to the slowest table: if a single downstream table hits a 45-second target row-lock wait or a poison-pill schema mismatch, TCP/channel backpressure stalls the shared binlog reader—freezing all 499 healthy tables.

### 1.2 Power-Law Table Activity vs. Resident JVM Memory
In real multi-tenant or microservice MySQL instances, table write rates follow a steep power law: 5% of hot tables generate 95% of binlog volume, while 95% of catalog tables receive sporadic updates hours apart. Allocating permanent operator slots, off-heap network buffers, and global checkpoint state entries for thousands of cold tables wastes gigabytes of resident memory on idle metadata.

**Measured at 10,000 tables on the physical cluster (2026-12-10).** 10,000 source tables and 10,000 target
mirrors really were created, and one batch registration accepted **10,000/10,000 in `250.9 s`** (28-35 tables/s
steady). What matters for this section is that the **control-plane read path does not grow with the catalog**:
the task-list API answered `4 ms` on an empty catalog, `8 ms` median at ~4,000 rows and **`4.2 ms` at 10,000
rows** - direct evidence for `O(A(t))` rather than `O(N)`. Worker resident set went `762 -> 1,306 MiB` for two
pods, i.e. it did **not** scale with 10,000.

**Two things the same run exposed, both stated here rather than buried.** First, the batch endpoint cannot
answer at this size: `submitBatch` discovers the catalog, matches the regex and calls `store.submit` per table
inside one Future, which cannot finish inside Pekko HTTP's 20 s request timeout. The client gets no body while
the server keeps submitting, so the operation has neither success nor failure semantics, and a retry duplicates
it. The right shape is an async batch handle with a queryable accepted/total; **not implemented**. Second, 8 of
the 10,000 (`0.08%`) parked in `PAUSED` because failure classification matched strings **case-sensitively** -
the fragment is spelled `CAPTURE_SUBSCRIPTION_NOT_READY` while the message said `capture_not_ready`, so a
self-healing condition was treated as permanent. Fixed (fold to lower case, treat `SCHEMA_NOT_READY` as
transient, 10 tests).

**And one thing not measured:** how long 10,000 tables take to *drain*. The observation window was five
minutes and the estimate is hour-scale, because each pod admits only `snapshotSteps + tailSteps = 4` concurrent
bootstraps. Likewise the `0 B` cold-table figure stays with the controlled suite: this deployment passivates
after 30 minutes and cannot reach a "10,000 tables activated" state at all.

### 1.3 Non-Blocking Event Loops vs. Blocking JDBC Calls
Actor systems and reactive runtimes multiplex tens of thousands of state machines over a small fork-join dispatcher. Relational CDC, however, relies heavily on blocking JDBC (`ResultSet.next()`, `PreparedStatement.executeBatch()`, `Connection.commit()`). Executing JDBC directly inside an actor message handler lets a few slow `socketTimeout = 30s` queries starve the cluster dispatcher—delaying gossip heartbeats and triggering false split-brain downing.

These three constraints dictate two architectural axioms:
1. **Decouple capture from consumption via an addressable, per-subscription evictable shared log (`L`)** so slow or paused tables never backpressure the upstream binlog reader.
2. **Decouple logical table identity (`TableActor`) from physical blocking threads and connection pools** so cold tables consume zero heap and slow SQL never touches the actor dispatcher.

---

## 2. Overall Architecture: Two Node Roles, Three Runtime Paths, Four State Domains

### 2.1 Physical Topology & Compiler-Isolated Roles

Production deployments run two stateless container roles inside one Pekko Cluster (Artery TCP `:2551`), backed by Source, State/Control, and Target databases:

![Pekko CDC Sharded Actor Architecture & Four State Domains](../assets/arch-overview.svg)

On a live Kubernetes cluster (`2 Capture + 2 Worker` pods), the built-in Runtime Console (`:8080/ui`) renders these two role deployments, shard placements, and `0 B JVM Heap` passivated cold tables directly from Pekko Cluster Sharding metadata:

![Pekko CDC Live Cluster Topology Console](../assets/ui-cluster-topology.png)

The codebase enforces strict classpath isolation at compile time across **five acyclic SBT modules** (`common -> storage -> capture / worker / iceberg`, zero split packages, zero circular package imports):
- **`pekko-cdc-common`**: houses pure `cdc.spi` contracts (`SourceCaptureEngine`, `SharedLogBackend`, `SinkApplyEngine`, `SnapshotSourceReader`, `TargetSchemaEvolver`), domain models (`CdcFastJson`, `MySQLCdcGroup.parsePreboundCanonical`), centralized v2 feature switches ([`CdcV2FeatureFlags.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcV2FeatureFlags.scala)), DBSP $\mathbb{Z}$-Set batch algebra ([`CdcZSetBatchFolder.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/algebra/CdcZSetBatchFolder.scala)), `BootstrapJournal` + unified [`DurableStateBootstrapJournal.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala), zero-copy Artery `ByteBufferSerializer` ([`CdcBinaryWireSerializer.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala), ID `20261214`), epoch-fenced JDBC, and cluster DData/wire protocols.
- **`pekko-cdc-storage`**: houses the pluggable dual-backend shared log `L`—both the modularized MySQL `RANGE(seq)` log ([`MySQLCaptureStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala) + `CaptureSchemaStore` + `CaptureMySqlBatchAppender` + `CapturePrimaryWalAppender`) and the 3-replica sequential segment WAL **`pekko-wal`** ([`PekkoWalSegmentStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalSegmentStore.scala), [`PekkoWalPrimaryLog.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalPrimaryLog.scala), [`PekkoWalReplicationActor.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalReplicationActor.scala))—alongside the `128 MiB` [`CaptureRingBuffer.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ring/CaptureRingBuffer.scala), control-plane catalog stores (`CdcTaskStore`, `CdcTaskBatchStore`, `CdcClusterTelemetryStore`), and online 128-bit XOR-hash verification ([`LiveXorHashVerifier.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/LiveXorHashVerifier.scala)).
- **`pekko-cdc-capture`** ([`CaptureMain.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureMain.scala), `role=capture`): exclusively owns `io.debezium` and `pekko-http` dependencies. It implements [`SourceCaptureEngine`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SourceCaptureEngine.scala) (MySQL Binlog and PostgreSQL logical slots), asynchronously evaluates regex `CREATE TABLE` auto-onboarding rules ([`CdcAutoRouteEvaluator.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CdcAutoRouteEvaluator.scala)), pulses Wormhole-style `HEARTBEAT` freshness datamarkers, appends frames to `L` (`mysql` or `pekko-wal`), pushes zero-copy binary batches via `CdcBinaryWireSerializer`, and serves the REST API (`/api/v1/cdc-tasks`, `/api/v1/cdc-v2/status`, `/api/v1/cdc-qos`, `/api/v1/cdc-auto-routes`), Prometheus `/metrics`, and two-layer Actor Runtime Console (`:8080/ui`).
- **`pekko-cdc-worker`** ([`WorkerMain.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/WorkerMain.scala), `role=worker`): ships **zero `io.debezium` JARs and zero `pekko-http` JARs**, runs `ShardedTaskActivator` / [`ShardedDaemonTaskActivator.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/ShardedDaemonTaskActivator.scala) and optional [`HotShardLoadBalancer.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/cluster/HotShardLoadBalancer.scala), shards `TableActor` entities across 100 hash buckets, enforces three-tier lock-free CRDT QoS rate limits (`task -> capture -> global`), and registers `SnapshotChunkWorker` + [`SnapshotWorkPullingCoordinator.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotWorkPullingCoordinator.scala) for elastic cluster-wide snapshot execution.
- **`pekko-cdc-sink-iceberg`** ([`IcebergParquetApplyEngine.scala`](../../iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg/IcebergParquetApplyEngine.scala)): optional zero-Hadoop lakehouse extension writing spec-compliant `PAR1` Parquet Data and Equality-Delete files with atomic Iceberg v2 Snapshot Summary ledger commits.

### 2.2 Three Orthogonal Runtime Paths

1. **Control & Cold/Warm Lifecycle Path**: `POST /api/v1/cdc-tasks` persists task metadata in `pekko_cdc_tasks_v1`. Only active tasks wake sharded `TableActor` instances; tables with 30 minutes of inactivity passivate out of JVM heap automatically.
2. **Distributed Lockless Snapshot Path**: On onboarding, `BootstrapRunner` seals lower binlog fence `B` in `pekko_capture_control`, fans out disjoint primary-key chunks across all live `SnapshotChunkWorker` pods, seals upper fence `F`, and replays `L(B, F]` row images to converge into `STREAMING` without table locks.
3. **Dual-Path Incremental Replication (Hot Push + Durable Pull)**: After flushing a micro-batch to `pekko_capture_log`, `SharedMySQLCapture` sends a Deflate-packed `CompressedPushBatch` over Artery TCP directly to the target `TableActor` (`94.6%` live hit rate; end-to-end P50 `971 ms` for a 4,995-row burst and `1,787 ms` under sustained stress on the 2026-12-09 `cpu 1`-per-pod footprint, where an older `~178 ms` figure came from a different load shape — see [Part 05](05-pekko-vs-flink-cdc.md) §3.1b). Any dropped packet, shard rebalance, or slow-table lag triggers an immediate lock-free fallback to `CapturedLogReader` over `L`.

### 2.3 Four Persistent State Domains (`D / L / J / T`)

Instead of a global distributed barrier, consistency is factored across four strictly ordered persistent state domains:

| Domain | Physical Storage | Writer | Guarded Fact | Module & Sub-Packages |
| :--- | :--- | :--- | :--- | :--- |
| **`D`** | Debezium Offset table + `pekko_capture_ack_checkpoints_v1` | `SharedMySQLCapture` | Contiguous upstream binlog prefix durably covered in `L` | `capture/` (`cdc.capture.mysql`) |
| **`L`** | `pekko_capture_log` (`RANGE(seq)`) or **`pekko-wal`** sequential segments + `128 MiB` `CaptureRingBuffer` | Capture (append) / Worker (ACK) | Monotonic `sequence`-ordered stream of `GROUP / BARRIER / ACK` frames | `storage/` (`cdc.sharedlog.*`) |
| **`J`** | Pekko Persistence `event_journal` or v2 `durable_state` (+ `pekko_cdc_tasks_v1`) | Per-table `BootstrapJournal` / `DurableStateBootstrapJournal` | Table phase (`SCANNING / REPLAYING / STREAMING`) and durable cursor `deltaAfter` | `common/` (`cdc.journal`) + `storage/` (`cdc.control`) + `worker/` |
| **`T`** | Target business table + `pekko_sync_cdc_group_ledger` | `MySQLCdcApplyEngine` | Target rows, atomic transaction-group deduplication receipts, and active `schema_id` | `worker/` (`cdc.worker.sink.mysql`) |

---

## 3. Capture Kernel: Dual-Layer Mutual Exclusion & `Link_buf` Prefix Barrier

### 3.1 Sharded Routing + Session-Scoped MySQL `GET_LOCK`

At the cluster layer, every `pekko-cdc-capture` pod runs a **local** domain actor per capture ([`LocalCaptureDomains.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala)) and they elect through the lease row plus the previous owner's session-scoped MySQL `GET_LOCK`, probed every 200 ms. That matters because the older design used a Cluster Sharding entity, which has a single active incarnation: the idle pod hosted no actor at all and could only learn it was wanted after gossip removed the dead member (`~2.1 s` of every handoff, outside this codebase). Measured with local election: delete -> new owner holds the lease **`514 ms` median** (graceful) and **`245-466 ms`** after a `SIGKILL`; delete -> successor's domain started **`2,523 ms`**; and the number a user experiences — deleting the pod that holds the lease and timing a row written 400 ms later until it appears in the target — **`5,308 ms` median** (3/3 samples). The election is sub-second; the rest is Debezium engine start (`1.5-2.1 s`) plus first-batch catch-up, neither of which is ownership. End-to-end catch-up after a hard `SIGKILL` measured **`33.9 s`** on a two-node, `cpu 1`-per-pod footprint. The `542 ms` this section used to quote was the binlog-takeover definition, sampled inside one 1 s heartbeat window; see [Part 05](05-pekko-vs-flink-cdc.md) §3.1b. Because cluster membership views can briefly overlap during network partitions, true write exclusion is enforced on the state database session inside [`SharedMySQLCapture.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala):

```scala
// capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala:281-292
private def acquireStateOwnerSession(sourceUuid: String): Unit = {
  owner = stateConnection()
  val stateUuid = query(owner, "SELECT @@server_uuid").head
  require(stateUuid != sourceUuid,
    "capture state must use a different MySQL instance: transaction metadata feedback")
  require(query(owner, s"SELECT GET_LOCK('$captureOwnerLock', 0)").head == "1",
    "another shared Reader owns this capture")
  ownerId = query(owner, "SELECT CONNECTION_ID()").head.toLong
}
```

Two subtle invariants are enforced here:
1. **`stateUuid != sourceUuid`**: Debezium runs with `provide.transaction.metadata = true` to observe transaction `END` boundaries. Hosting `pekko_capture_log` on the same MySQL instance as the captured source would cause every log append to emit a new binlog transaction, creating an infinite feedback loop.
2. **Non-crashing standby retry**: If the previous pod's TCP session has not yet closed its `GET_LOCK`, `CaptureDomainActor` stays in `standby()` and schedules `timers.startSingleTimer("retry-acquire", RetryAcquire, 2.seconds)` rather than crash-looping the container.

### 3.2 Contiguous Callback Prefix Barrier (Analogous to InnoDB 8.0 `Link_buf`)

In MySQL 8.0, InnoDB's redo `Link_buf` allows concurrent mini-transactions (`mtr`) to copy log records out of order, while `log_writer` advances `m_tail` strictly across the **longest contiguous prefix without holes**.

`SharedMySQLCapture.accept(records, handle)` faces an isomorphic problem. Debezium delivers batches of `SourceRecord`s alongside a `CdcBatchCommitHandle`:
- Unsubscribed table records finish immediately;
- Ordinary row changes finish once flushed in a micro-batch to `pekko_capture_log`;
- **Control markers (`SUBSCRIBE / STOP / LOW / HIGH / F`)** cannot bind until their enclosing MySQL transaction's `END` metadata record arrives in a potentially later callback;
- **Primary-key update `DELETE` half-groups** at the end of Callback `#0` cannot emit until the matching `CREATE` arrives at the head of Callback `#1`.

`SharedMySQLCapture` therefore bounds in-flight callbacks inside a `pending` queue (`max 8 callbacks / 16 MiB`, [`SharedMySQLCapture.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala)):

```scala
private def acknowledgeCoveredCallbacks(): Unit =
  while (pending.headOption.exists(_.remaining == 0)) {
    val ready = pending.head
    assertOwner()
    val ack = store.coverSequence(ready.offset, ready.references.toVector)
    ready.handle.markProcessedAndFinished()
    confirmedAckSequence = ack
    pending.dequeue()
  }
```

```text
Callback #0: [ ordinary row r1, control marker SUBSCRIBE(tx=T99, awaiting END) ]
  └─ r1 appended to L(seq=10), p0.remaining: 2 -> 1  ==> head remaining != 0, D held!

Callback #1: [ transaction END(tx=T99), ordinary row r2 ]
  ├─ END seals T99 BARRIER(seq=11), invokes p0.markDone() ==> p0.remaining == 0!
  ├─ r2 appended to L(seq=12), p1.remaining == 0
  └─ acknowledgeCoveredCallbacks():
       1) dequeue p0: write ACK(seq=13, refs=[10,11]) -> h0.markProcessedAndFinished()
       2) dequeue p1: write ACK(seq=14, parent=13, refs=[12]) -> h1.markProcessedAndFinished()
```

### 3.3 Slow-Table Quota Eviction, Startup `WAKE` & Wormhole `HEARTBEAT` Freshness SLA
- **Per-Table Backlog Circuit Breaker (`per-table-max-log-bytes`)**: `CdcCaptureRuntime` periodically checks `store.overQuotaSubscriptions`. If a stalled table exceeds its quota (default `128 MiB`), `CaptureGarbageCollector` unsubscribes that single table (`STOP` fence), marks its task `PAUSED`, and immediately dispatches `TablePushProtocol.RemotePause("PER_TABLE_LOG_QUOTA_EXCEEDED")` to the remote Worker `TableActor`.
- **Per-Table Decode Quarantine**: If an upstream table encounters an unexpected record decoding error, `SharedCaptureCallbackRouter` quarantines and pauses **only** that single subscription while keeping all sibling tables on the shared Binlog connection running uninterrupted.
- **Zero-Traffic Startup `WAKE` & Inline `HEARTBEAT` Freshness Datamarkers**: Startup admission pulses `wake:<captureId>` into `pekko_capture_control` during quiet deployments; once active, [`WormholeHeartbeatDatamarker.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/telemetry/WormholeHeartbeatDatamarker.scala) pulses an immutable `HEARTBEAT(sourceEpochMs)` row every 5 seconds so Prometheus exports `cdc_replication_freshness_lag_ms{capture_id}` with millisecond accuracy even when business tables have zero writes—without waking passivated cold `TableActor`s.
- **Dynamic Three-Tier CRDT QoS & Regex Auto-Onboarding**: Operators can hot-update lock-free `AtomicLong` token buckets across `task:<id> -> capture:<id> -> global` via `PUT /api/v1/cdc-qos/{scope}` ([`CdcTokenBucket.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/telemetry/CdcTokenBucket.scala), broadcast in milliseconds via Pekko Distributed Data `LWWMap`), and register database-level regex auto-routing rules (`POST /api/v1/cdc-auto-routes`) that idempotently provision MySQL or PostgreSQL target tables (`CREATE TABLE IF NOT EXISTS` with `CdcColumnProjection`) off the capture callback lock.

---

## 4. Worker Execution Kernel: Four-Tier Granularity & Blocking Isolation

```text
Control Catalog CdcTaskStore (N = 100,000+ rows)        <-- MySQL B+Tree rows only; 0 bytes in JVM heap
  └── Sharded Entity TableActor (S_warm = active tables) <-- Non-blocking FSM; 30m idle Passivate
        └── Stream Pipeline TableCdcGraph (mapAsync(1))   <-- Ordered batches + J/L ACK coalescing
              └── cdc-graph-blocking + 7-Role HikariCP     <-- Fixed thread & connection pools per pod
```

### 4.1 Pure Non-Blocking `TableActor` + Role-Isolated Pools
Across all 450+ lines of [`TableActor.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala), there is not a single `java.sql.Connection` or `Await.result`. Every snapshot, recovery, and stream completion transitions via `context.pipeToSelf`:
- **Transient self-healing**: Network blips, deadlocks, and `CommitUnknown` errors schedule bounded exponential-backoff retries (`1s, 2s, 4s ... max 30s`, up to 8 attempts).
- **Fail-closed isolation**: Destructive DDLs (`schema_incompatible`) or ledger tampering (`protocol_conflict`) transition only that `TableActor` to `Paused` while redacting credentials from persisted error details.
- **7-Role Pool Separation**: [`CdcJdbcConnections.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcJdbcConnections.scala) isolates HikariCP pools by `(role, jdbcUrl, username)` (`source`, `source-observer`, `state`, `capture-log`, `material`, `journal`, `control`) alongside a dedicated `cdc-graph-blocking` `ExecutionContext`, preventing snapshot scans from ever starving journal writes or gossip heartbeats.

### 4.2 Avoiding Dual-Writer `persistenceId` Leaks Across Cutover
Both `BootstrapRunner` (snapshot/replay phase) and `TableCdcGraph` (resident streaming phase) persist state into `BootstrapJournal` (`persistenceId = "bootstrap-v1-" + captureId + "-" + taskId`). [`CdcBootstrapKernel.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala) enforces strict single-writer handoff: `runBootstrapUntilStreaming` stops its temporary `BootstrapJournal` actor in `finally` before returning, and `TableCdcGraph` guards its `onClosed` hook with an `AtomicBoolean` so the streaming `BootstrapJournal` stops and decrements `activeLocalEntities` exactly once on termination or passivation.

### 4.3 Cross-Role Artery Control & Non-Waking Typed Actor Introspection (`InspectActor`)
Because `pekko-cdc-worker` runs headless without HTTP, `pekko-cdc-capture` binds a Cluster Sharding proxy (`role = worker`) for [`TablePushProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/TablePushProtocol.scala) to dispatch `WakeStart`, `RemotePause`, `RemoteResume`, and `RemoteStop` directly over Artery TCP (`:2551`), backed by periodic reconciliation from the `ShardedTaskActivator` ClusterSingleton.

For live runtime observability (`GET /api/v1/cdc-tasks/{id}/actor-detail`), naively calling `entityRef.ask(InspectActor)` on a passivated cold table would cause Cluster Sharding to re-materialize the cold actor into JVM heap! [`CdcCaptureControlService.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/api/CdcCaptureControlService.scala) avoids this anti-pattern via **two-phase non-waking introspection**:
1. It first inspects `ShardRegion.GetClusterShardingStats` to verify whether `taskId` is currently materialized in an active shard; if passivated, it returns `Passivated (0 JVM Heap)` immediately with zero Artery wakeups.
2. Only when materialized in heap does it ask `InspectActor` over Artery TCP, extracting the live incarnation `#<uid>` from `ActorPath.toSerializationFormat` (100% public Pekko API), FSM state, dispatcher, 30-minute passivation countdown, Artery batch counters, and supervision hierarchy:

![Pekko CDC Live Typed Actor & Mailbox Introspection](../assets/ui-actor-introspection.png)

### 4.4 Live Production Rollout Validation (`build-57`, 2026-12-15)
Deploying Pekko-Native CDC v2 (`build-57-3b96361ecd72`, with `rollingUpdate: maxUnavailable=1, maxSurge=0` for 2-node `podAntiAffinity`) onto `bigdata-lab` rolled `2/2` Capture and `2/2` Worker pods with **0 restarts and 0 errors** while preserving all **`9,997 STREAMING` tasks**. A controlled 10-table cold-passivated verification (`50 INSERT` + `20 UPDATE` + `50 DELETE` cleanup) converged in **`1.547 s` (cold wake INSERT)**, **`1.974 s` (warm UPDATE)**, and **`0.376 s` (DELETE)** with **`directPushHitRatio = 1.0` (`30/30` Artery binary pushes via `CdcBinaryWireSerializer`, `0` SQL log polls)** and **`8/8` online XOR `/verify` checks returning `consistent = true` (`116–283 ms`)**.
