# From Shared Capture to Per-Table Sharding: Pekko CDC Kernel Design Series

**Author:** xuyinyin · **[中文版系列目录](../zh/articles/README.md)** · **[Architecture & SPI Guide](../guide/architecture.md)**

Consider an upstream OLTP MySQL instance hosting tens or hundreds of thousands of tables. Downstream consumers selectively subscribe to hundreds or thousands of those tables—requiring an initial consistent backfill followed by continuous low-latency replication, dynamic runtime table addition and removal without restarting running streams, and strict fault isolation so a poison-pill DDL or target lock timeout on one table never stalls its siblings.

This five-part technical design series dissects how **Pekko-Native CDC v2** (`b33fd88`) solves multi-table resident replication across five acyclic, compiler-isolated modules (`common`, `storage`, `capture`, `worker`, and optional lakehouse module `iceberg`) and pure `cdc.spi` contracts—moving from **execution, CRDT QoS & auto-routing**, through **the end-to-end lifecycle of a row mutation (`CdcBinaryWireSerializer`, `CaptureRingBuffer`, `pekko-wal`, `SubSpanBatchPipeline` & DBSP $\mathbb{Z}$-Set folding)**, **four-domain crash recovery (`DurableState`, online XOR-hash verification & $O(1)$ partition/WAL segment purge)**, and **lockless parallel snapshot cutover (`SnapshotWorkPullingCoordinator` / secondary-UK causality) with online DDL**, to **an architectural and equal-resource empirical comparison against Apache Flink CDC 3.6 (Stage 5 `pekko-wal`: `6,067 rows/s`, `1.71x` gap, `-178 MiB` lower RAM)**.

---

## Runtime Topology at a Glance

Production deployments separate upstream log capture & cluster control from per-table execution across two Pekko Cluster roles: `pekko-cdc-capture` (`role=capture`) owns the single upstream Binlog dump connection per `captureId`, appends deterministic transaction groups into the range-partitioned shared log `pekko_capture_log` (`L`), and hosts the global REST API, Prometheus `/metrics`, and two-layer Actor Runtime Console (`:8080/ui`); `pekko-cdc-worker` (`role=worker`) shards per-table lifecycles across headless Worker pods with **zero `io.debezium` and zero `pekko-http` dependencies**.

![Pekko CDC Sharded Actor Architecture & Four State Domains](../assets/arch-overview.svg)

```text
Source MySQL (ROW + FULL + binlog_order_commits=1)
  │
  │ ① Single Binlog Dump Connection (1 active owner per captureId)
  ▼
pekko-cdc-capture (Cluster Sharding, role=capture, Active + Warm Standby)
  ├── CaptureControlPlane (:8080/ui · REST · /metrics · Artery InspectActor)
  └── CaptureDomainActor ──► SharedMySQLCapture (implements SourceCaptureEngine SPI)
                                ├── pending[0..7] Prefix Barrier (analogous to InnoDB Link_buf)
                                ├── Dual-backend Shared Log L (MySQL RANGE-partitioned or pekko-wal 3-replica WAL)
                                ├── CaptureRingBuffer (128 MiB hot ring + Active-Leader gap responder)
                                └── Artery CdcBinaryWireSerializer (ID 20261214) Push ─┐
                                                                                       │
pekko-cdc-worker (Cluster Sharding, role=worker, 0 HTTP / 0 Debezium, HPA 2..N)        ▼
  ├── ShardedDaemonTaskActivator / HotShardLoadBalancer (reconcile & rebalance)        │
  └── TableActor (sharded across 100 buckets, 30m idle Passivate -> 0 Heap) ◄──────────┘
        ├── Snapshot Phase: SnapshotChunkWorker / SnapshotWorkPullingCoordinator
        └── Streaming Phase: TableCdcGraph (pushQueue / RingBuffer gap-fill / L pull)
                               ├── CdcTokenBucket QoS (task -> capture -> global CRDT LWWMap)
                               ├── OnlineDdlTableGraphEvolver (TargetSchemaEvolver SPI)
                               ├── SubSpanBatchPipeline (K=4 PK-Hash + parsePreboundCanonical + DBSP Z-Set)
                               ├── SinkApplyEngine (MySQL / PostgreSQL UNNEST / Iceberg v2 Parquet)
                               └── BootstrapJournal / DurableStateBootstrapJournal (coalesced J)
```

This architecture deliberately trades away two non-goals:
1. **No cross-table instantaneous atomic visibility**: multi-table upstream transactions are applied independently per `TableActor`, guaranteeing strict per-table causal primary-key order and eventual cross-table convergence rather than distributed two-phase commit across target tables.
2. **No embedded stateful SQL Join / Window DAG**: multi-stream relational analytics belong in downstream stream processors or OLAP engines. In exchange, Pekko CDC achieves **one binlog connection per source instance, zero heap footprint for cold tables, and single-table blast-radius isolation**.

---

## Series Index

| Part | Core Engineering Question | Key Data Structures & Source Files |
| :--- | :--- | :--- |
| **[Part 01: Execution Model & Resource Boundaries for Multi-Table Resident CDC](01-why-pekko-for-resident-cdc.md)** | Why static operator graphs struggle under resident multi-table workloads; how two cluster roles, three runtime paths, and four persistent state domains (`D / L / J / T`) decouple upstream binlog capture from per-table threads and cold-table metadata | [`LocalCaptureDomains.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) · [`SharedMySQLCapture.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala) · [`TableActor.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala) · [`CdcBootstrapKernel.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala) |
| **[Part 02: Kernel Lifecycle of a Row Mutation: Group Assembly, Dual-Path Queue & Target Ledger](02-source-and-recovery-contract.md)** | How cross-callback primary-key updates (`DELETE + CREATE`) pair into immutable transaction groups ($I_g$); how a single `prevSubscriptionSeq` pointer heals Artery push gaps lock-free; how target-side group ledgers eliminate XA and cut state-DB writes by 80%+ | [`MySQLCdcGroup.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala) · [`MySQLCdcGroupAssembler.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala) · [`CaptureTableGraphAccess.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala) · [`MySQLCdcApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) |
| **[Part 03: Four-Domain Crash Recovery, `CommitUnknown` Resolution & $O(1)$ Partition Purge](03-real-mysql-journal-failure.md)** | How `T`, `J`, `L`, and `D` reconcile after mid-flight crashes or lost TCP `COMMIT` responses (`SQLState 08S01`); how `Resync` generation races and `EventSourcedBehavior` package migrations resolve safely; how `RANGE (seq)` `DROP PARTITION` + `pekko_capture_log_pinned` reclaims millions of frames in $O(1)$ | [`CaptureLogPartitionManager.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala) · [`CaptureAckChainStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala) · [`BootstrapJournalProgressVerifier.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala) · [`BootstrapProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapProtocol.scala) |
| **[Part 04: Lockless Snapshot-to-Stream Cutover, Composite PK Splitting & Online DDL](04-batch-to-stream-low-high.md)** | Why resuming `REPEATABLE READ` cursors across pooled JDBC connections silently drops rows; how cluster-wide lockless chunk scanning + bounded `(B, F]` replay converges deterministically; how `schemaId`-aligned batches evolve target DDL safely | [`BootstrapSnapshot.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala) · [`BootstrapSnapshotStrategy.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala) · [`SnapshotChunkWorker.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotChunkWorker.scala) · [`OnlineDdlTableGraphEvolver.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala) |
| **[Part 05: Architectural Tradeoffs & Empirical Benchmarks: Pekko CDC vs. Apache Flink CDC 3.6](05-pekko-vs-flink-cdc.md)** | Side-by-side internal comparison against Flink CDC 3.6 (`Enumerator + SplitReader + Global Checkpoint Barrier`), K8s `bigdata-lab` (`9,997 STREAMING` tables + `build-57` live rollout) & 36-run equal-resource evolution (`1,113` -> `4,069` -> Stage 5 `pekko-wal` **`6,067 rows/s`**, **`1.71x`** gap, **`-178 MiB`** lower RAM) | [`PekkoVsFlinkNicheBenchmarkSpec.scala`](../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoVsFlinkNicheBenchmarkSpec.scala) · [`PekkoCdcE2EComparisonSpec.scala`](../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoCdcE2EComparisonSpec.scala) |
