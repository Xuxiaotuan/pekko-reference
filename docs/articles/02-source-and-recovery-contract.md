# Part 02: Kernel Lifecycle of a Row Mutation — Group Assembly, Dual-Path Queue & Target Ledger

**Series Navigation:** [Part 01](01-why-pekko-for-resident-cdc.md) · [Index](README.md) · **Next:** [Part 03: Four-Domain Crash Recovery & Log Purge](03-real-mysql-journal-failure.md) · **[中文版](../zh/articles/02-source-and-recovery-contract.md)**

![Row Mutation Lifecycle: Cross-Callback PK Pairing, Dual-Path Queue & Group Ledger](../assets/dual-path-group-lifecycle.svg)

---

## 1. Atomic Transaction Groups ($I_g$): Why Single-Row Replay Breaks Primary-Key Updates

### 1.1 How MySQL Binlog & Debezium Split Primary-Key Updates
Suppose an upstream OLTP transaction updates a row's primary key:

```sql
UPDATE orders SET id = 200, status = 'paid' WHERE id = 100;
```

Under `binlog_format = ROW` and `binlog_row_image = FULL`, Debezium decomposes this single SQL statement into **two consecutive `SourceRecord` events** that frequently straddle two separate SDK callbacks:
1. `DELETE(key = 100, before = {id: 100, status: 'new'})` carrying Connect header `__debezium.newkey = {id: 200}`;
2. `CREATE(key = 200, after = {id: 200, status: 'paid'})` carrying Connect header `__debezium.oldkey = {id: 100}`.

If the CDC engine treats each `SourceRecord` independently and crashes after applying `DELETE(100)` or acknowledges Callback `#0`'s offset before Callback `#1` arrives, the target table either observes a transient missing-row anomaly or permanently loses `id = 200` on restart.

### 1.2 Immutable Domain Representation & Cross-Callback Pairing

[`MySQLCdcEnvelope.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala) and [`MySQLCdcGroup.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala) model row mutations as deterministic, canonical-JSON-hashed groups ($I_g$):

```scala
final case class MySQLCdcEnvelope(
    version: Int,
    op: CdcOperation,              // Read("r") / Create("c") / Update("u") / Delete("d")
    key: JsObject,
    before: Option[JsObject],
    after: Option[JsObject],
    source: MySQLCdcSourcePosition // connectorId, db, table, file, pos, row, ts
)

final case class MySQLCdcGroup(
    groupId: String,
    members: Vector[(String, MySQLCdcEnvelope)] // Vector("single.u" -> env) or Vector("pk.d" -> d, "pk.c" -> c)
)
```

[`MySQLCdcGroupAssembler.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala) pairs split primary-key mutations across callbacks:
1. **Ordinary row event (no `newkey / oldkey` headers)**: immediately emits a single-member group `Vector(("single." + op.code) -> env)`.
2. **`DELETE` with `__debezium.newkey`**: parks the decoded member in `pendingDelete = Some(member)` without adding its `groupId` to `coveredGroups`—holding Callback `#0`'s `RetainedCallback` at the head of `pendingCallbacks` unacknowledged.
3. **Subsequent `CREATE` with `__debezium.oldkey`**: verifies `d.newKey == c.key`, `c.oldKey == d.key`, and identical `sourceOffset / valueSchema`, emits the atomic two-member group `Vector("pk.d" -> d.envelope, "pk.c" -> c.envelope)`, and unlocks both callbacks for contiguous prefix acknowledgement.

To eliminate young-generation GC churn on wide OLTP tables, [`CdcFastJson.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcFastJson.scala) encodes canonical key-sorted UTF-8 JSON directly from Debezium `Struct` payloads via a streaming Jackson `JsonGenerator` + `ThreadLocal[MessageDigest]` + zero-allocation JDK 17 `HexFormat.of().formatHex`, bypassing intermediate Spray-JSON AST allocations (`< 1.5 ms` per 8,000 SHA-256 group digests on a single core).

### 1.3 Physical Storage Format: `pekko_capture_log` & Transparent `Z1:` Compression

Assembled groups are appended to `pekko_capture_log` (`L`, defined in [`CaptureStoreSchema.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureStoreSchema.scala)):

```sql
CREATE TABLE pekko_capture_log (
  capture_id      VARCHAR(64),
  seq             BIGINT,               -- Strictly monotonic per-capture sequence (1, 2, 3...)
  source_key      CHAR(64) NOT NULL,    -- SHA-256 occurrence key preventing duplicate inserts
  kind            VARCHAR(16) NOT NULL, -- PROFILE / SCHEMA / BARRIER / GROUP / ACK
  table_name      VARCHAR(128) NOT NULL,
  subscription_id VARCHAR(128) NOT NULL,
  schema_id       CHAR(64) NOT NULL,    -- Active captured schema fingerprint at append time
  payload         LONGTEXT NOT NULL,    -- Canonical JSON or Z1:<Base64(Deflate)>
  digest          CHAR(64) NOT NULL,    -- SHA-256 over uncompressed logical payload + metadata
  point_json      TEXT NULL,
  resume_json     LONGTEXT NULL,
  PRIMARY KEY (capture_id, seq),
  UNIQUE KEY occurrence (capture_id, source_key),
  INDEX deliveries (capture_id, subscription_id, seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
```

[`MySQLCaptureStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala) and [`CapturePayloadCodec.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/codec/CapturePayloadCodec.scala) pre-compute canonical JSON, `Z1:` Deflate payloads (`>= 256` bytes), and SHA-256 `digest`s **outside** the State DB JDBC transaction lock, and cache the latest `16,384` `(seq -> digest)` pairs in `CaptureAckChainStore` so `coverSequence` never re-reads or re-inflates newly written `LONGTEXT` frames.

---

## 2. Dual-Path Delivery: Healing Push/Pull Reordering with One `prevSubscriptionSeq` Pointer

Polling `SELECT ... FROM pekko_capture_log WHERE subscription_id = ? AND seq > ?` is 100% reliable, but doubles State DB I/O and adds polling latency. Pushing newly appended groups directly over Pekko Artery TCP to the sharded `TableActor` eliminates State DB reads on the hot path—yet introduces a classic distributed systems hazard:

```text
1. Table T1 has consumed up to seq = 100.
2. Capture appends three T1 frames: seq = 105, seq = 108, seq = 112 (seq 106, 107 belong to table T2!).
3. During a Shard rebalance or TCP blip, packet seq = 105 is dropped while seq = 108 arrives at Worker's pushQueue!
```

Because `seq` is a **global monotonic counter shared across all tables in the capture domain**, `T1`'s valid sequence numbers (`100 -> 105 -> 108`) naturally contain gaps! When `TableActor` receives `seq = 108` after `100`, how can it distinguish *"101..107 belonged to other tables (safe to apply!)"* from *"packet 105 for T1 was lost (gap!)"*?

The solution in [`SharedMySQLCapture.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala) threads a **per-subscription singly linked list** at append time:

```scala
batch.zip(appended).foreach { case ((_, onCovered), (_, metaOpt)) =>
  val meta = metaOpt.getOrElse(throw new IllegalArgumentException("group lost its durable route"))
  val prev = lastPushedSeqBySub.getOrElse(meta.subscriptionId, -1L)
  lastPushedSeqBySub.update(meta.subscriptionId, meta.sequence)
  pushed += meta.copy(prevSubscriptionSeq = prev) // Exact previous seq belonging to THIS subscription!
  callbackEntry.references += meta.sequence
  onCovered()
}
```

On the Worker side, [`CaptureTableGraphAccess.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala) validates `g.prevSubscriptionSeq == expected` in `O(1)` without locks:
1. `g.sequence <= expected`: duplicate push frame—discard and continue;
2. `batchSchema.exists(_ != g.schemaId)`: online DDL boundary—leave in `pushQueue` for the next batch so `TargetSchemaEvolver` runs cleanly between batches;
3. `g.prevSubscriptionSeq == expected`: exact causal predecessor match—append to fast-path batch (`Zero SQL` against `pekko_capture_log`, `94.59%` hit rate under 5,000-row bursts);
4. Otherwise (`prevSubscriptionSeq != expected`): packet loss or shard migration detected—`pushQueue.clear()` and fall back to `reader.readBatch(...)` over `pekko_capture_log` to heal the gap seamlessly.

In the Runtime Console (`Table Pipeline & Actor`), this dual-path transport and four-domain closed-loop watermark pipeline (`D -> L -> T -> J -> ACK -> D`) is rendered live per table:

![Pekko CDC Per-Table Closed-Loop Pipeline DAG](../assets/ui-table-pipeline-dag.png)

---

> **Measured status (2026-12-09)**: resuming from `D` is `O(1)` in *metadata* terms — the folded `ACK` anchor means no
> ancestry walk — but that is not the same as end-to-end recovery time. Hard-killing the capture pod that holds the
> lease (`--grace-period=0 --force`) and measuring until the target table caught up took **`33.9 s`** on a two-node,
> `cpu 1`-per-pod footprint (`5 -> 40` rows, nothing lost). The old `542 ms` measured a narrower event — graceful
> rollout to binlog takeover — and under that definition it is `3.57 s` median (now `1.86 s` after the retry-policy
> fix). Nothing in those definitions waits for a row written *during* the gap: delete the pod that holds the lease
> and time a post-kill row until it is visible in the target, and the figure is **`6,021 ms` median** (3/3 samples,
> `6,017 / 6,496 / 6,021`). See [Part 05](05-pekko-vs-flink-cdc.md) §3.1b.

---

## 3. Target Apply (`T`): Atomic Group Ledger, PK-Hash Bucketing & 80%+ Journal Write Coalescing

### 3.1 Why Upsert Alone Cannot Replace `pekko_sync_cdc_group_ledger`
Even with `binlog_row_image = FULL`, raw `INSERT ... ON DUPLICATE KEY UPDATE` + `DELETE` cannot replace an atomic target ledger ([`MySQLCdcApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) + [`GroupLedgerStore.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala)):
1. **Primary-key updates (`DELETE(k1) + INSERT(k2)`)** require atomic group-level replay tracking if recovery occurs before `J` advances;
2. **Protocol & lineage tamper detection (`ProtocolConflict`)**: each ledger row records the canonical hash of `{"group": ..., "identity": ..., "targetTable": ...}`, halting immediately if a misrouted subscription ever collides on `group_id`;
3. **Target ownership fencing without sibling lane contention**: [`BootstrapReplaySink.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/BootstrapReplaySink.scala) acquires a compatible shared read lock (`SELECT bootstrap_id, table_name, schema_id FROM pekko_bootstrap_targets WHERE target_key = ? FOR SHARE`) held across each sub-span transaction while `GroupLedgerStore` uses non-locking consistent `SELECT`s—eliminating InnoDB `REPEATABLE READ` gap-lock deadlocks (`1213`) across concurrent lanes while still mutually excluding concurrent DDL or re-claim `UPDATE` (`X`) locks.

### 3.2 Intra-Table $K$-Way `SubSpanBatchPipeline` & Phase-Aware DBSP $\mathbb{Z}$-Set Coalescing
Beyond single-batch PK-hash bucketing, [`SubSpanBatchPipeline.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala) pipelines `W = 4` overlapping batches across `K = 4` asynchronous FIFO primary-key lanes inside a single `TableActor`:
- **Cross-Batch Same-PK Causal Chaining & Dual-Slot Partial Barrier**: Ordinary single-key mutations hash to `MurmurHash3(canonicalPk) mod K` so fast lanes overtake slow I/O on sibling lanes; when a cross-key primary-key migration (`pk.d + pk.c`) arrives, only the two involved lanes `min(a, b)` and `max(a, b)` synchronize while all remaining `K - 2` lanes keep running uninterrupted, and an $O(1)$ doubly-linked [`ContiguousFrontierTracker`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala) advances `J` and `L` strictly along the hole-free completed prefix.
- **DBSP $\mathbb{Z}$-Set Phase-Aware Batch Folding ([`CdcZSetBatchFolder.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/algebra/CdcZSetBatchFolder.scala))**: Prior to issuing JDBC batches (`rewriteBatchedStatements=true` / PG `UNNEST`), same-PK chains telescope algebraically (`Update^50 -> 1 Update`, `Create -> Update -> Create`). Critically, a transient `Create(k) -> ... -> Delete(k)` cycle annihilates to $0_{\mathbb{Z}}$ (`0` business-table DML statements while still recording all `group_ledger` receipts) **only in `STREAMING` phase**; during `(B, F]` `REPLAYING`, it folds to **1 idempotent `Delete(k)`** so any row written by a skewed snapshot read view $R_j \in (t_{\text{Create}}, t_{\text{Delete}})$ is deterministically scrubbed.

### 3.2b The `3.12x` did not reproduce on the cluster (2026-12-10)

The controlled suite's `3.12x` was measured against an in-memory target that models batch latency as
`1.5 + 0.07 x rows` ms and state-DB I/O as `1 ms`. The same code on the physical cluster, varying only
`sub-span-parallelism`:

| `K` | n | e2e median | range | instance writes / row | ledger rows / row |
| :---: | :---: | ---: | --- | --- | :---: |
| `1` | `3` | **`1,264 rows/s`** | `[633 .. 1,354]` | `3.039 / 3.048 / 3.057` | `1.000` |
| `4` | `3` | **`1,423 rows/s`** | `[1,262 .. 1,424]` | `3.053 / 3.049 / 3.055` | `1.000` |
| `8` | - | no numbers produced | - | - | - |

**The ratio is `1.13x` and the ranges overlap** (`K=1`'s maximum of `1,354` exceeds `K=4`'s minimum of `1,262`),
so by this project's own rule no speedup may be claimed: on the cluster, "lanes raise single-table throughput"
**does not hold**. `K=8` failed all three runs at "never reached STREAMING" while `K=1` succeeded all three in the
same round, so load does not explain it; **the cause is not fully diagnosed** - the window closed when the sweep
restored the ConfigMap, which rolled the pods and destroyed their logs.

**Most likely explanation, unverified:** Little's Law gives `Lambda = B / RTT_commit`, and K only raises
`W_inflight`; at `RTT_commit ~ 52 ms` with the ledger and COMMIT dominating, the target is already the saturation
point. Measuring K's benefit requires moving the target out of the way (NVMe, sharding by primary key) or
deliberately inflating its latency. **Neither was done.**

**What does hold regardless of throughput:** write amplification is flat in K. Instance writes per row are
`3.04 - 3.06` in both arms, and the group ledger is **exactly one row per business row** (`6,000/6,000`, six
runs). That rules out the implementation error of buying concurrency with duplicate writes - the lanes did not
trade writes for throughput even though they did not deliver throughput either.

### 3.3 Coalescing 80%+ of State-DB `event_journal` Writes
Because `T` (`target table + pekko_sync_cdc_group_ledger`) is already idempotently committed, replaying batches `101..103` after a crash when `J` still points to `100` is a side-effect-free `AlreadyCommitted` lookup! [`TableCdcGraph.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) exploits this invariant to coalesce `J` (`event_journal`) and `L` (`consumers_v1`) flushes across `coalesceAckBatches` (or `500ms`), with two safety valves:
- **`isTailBatch`**: any partial batch (`< batchSize / 4`) at the end of a burst flushes immediately so consumer GC watermarks never lag;
- **`rawDone` shutdown flush**: graceful `KillSwitch` stop or passivation flushes `pendingUnflushed` before completing the stream—cutting State DB journal write IOPS by **81.1%** in production burst benchmarks.

### 3.4 Heterogeneous Sink Dialect Extensions: PostgreSQL `UNNEST` & Apache Iceberg v2 (`cdc.spi`)
Because the recovery invariant only requires committing target mutations and `group_ledger` receipts atomically inside one local transaction or optimistic catalog commit, [`SinkApplyEngine.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SinkApplyEngine.scala) generalizes cleanly across both RDBMS and Lakehouse targets:
1. **PostgreSQL Typed `UNNEST` Array Batching ([`PostgresSinkApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala))**: Preserves `group_id IN (...)` ledger deduplication while packing folded `Delete` and `Upsert` rows into typed JDBC column arrays (`INSERT INTO target SELECT * FROM UNNEST(?::bigint[], ?::numeric[], ?::bytea[], ?::jsonb[], ...) ON CONFLICT (pk) DO UPDATE`), applying an entire batch in a single round-trip with lossless `BYTEA` Base64 decoding and `DECIMAL` precision.
2. **Open Lakehouse Iceberg v2 + Parquet ([`IcebergParquetApplyEngine.scala`](../../iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg/IcebergParquetApplyEngine.scala))**: Pre-folds batches via `CdcZSetBatchFolder`, writes spec-valid `PAR1` Parquet Data Files (`content = 0`) and Equality-Delete Files (`content = 2`, `equality-ids`), and embeds `pekko.cdc.ledger-digest` inside Iceberg v2 Snapshot Summary metadata committed via atomic `version-hint.text` CAS.

### 3.5 Pekko-Native CDC v2 Hot-Path Evolution: `CdcBinaryWireSerializer`, `CaptureRingBuffer` & `pekko-wal` (`b33fd88`)
To remove the remaining `state-mysql` InnoDB write amplification from the single-table hot path while keeping the exact four-domain contract intact, Pekko-Native CDC v2 introduces four composable upgrades controlled via [`CdcV2FeatureFlags.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcV2FeatureFlags.scala):
1. **Zero-copy Big-Endian Artery wire serializer ([`CdcBinaryWireSerializer.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala), ID `20261214`)** + **`CapturePayloadCodec` V2** uniform batch-header deduplication (`< 2 KiB` skip-Deflate) + **`MySQLCdcGroup.parsePreboundCanonical`** eliminating Worker-side JSON re-encoding (preserving bit-for-bit identical 64B `group_ledger` SHA-256 receipts).
2. **`128 MiB` in-memory `CaptureRingBuffer` ([`CaptureRingBuffer.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ring/CaptureRingBuffer.scala))** with Active-Leader-only `CaptureRingResponder` and non-blocking `CaptureRingClient.fetchGapAsync` for sub-millisecond gap healing before falling back to durable storage.
3. **Pluggable 3-replica sequential segment WAL (`pekko.cdc.shared-log.backend = "pekko-wal"`)**: [`CapturePrimaryWalAppender.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CapturePrimaryWalAppender.scala) routes streaming `GROUP / ACK` frames directly into [`PekkoWalPrimaryLog.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalPrimaryLog.scala) (`CRC32C` + 4 KB BloomFilter + 2/3 Artery Quorum replication via `PekkoWalClusterCoordinator`), achieving **`jdbcGroupRows = 0`** on the data plane.
4. **Equal-resource Stage 5 leap (`3 x 2 CPU / 4.5 GiB`, 20,000-row burst, SHA-256 verified)**: single-table median throughput jumped from Stage 0 `1,113.44 rows/s` -> Stage 4 `4,068.55 rows/s` -> **Stage 5 `pekko-wal` `6,066.59 rows/s` (peak `6,122.22 rows/s`, `5.45x` baseline, P95 `1,901 ms`, end RAM `1,560 MiB` — `178 MiB` lower than paired Flink CDC `10,363.47 rows/s`)**, closing the equal-resource gap to **`1.71x` (best pair `1.68x`)**.
