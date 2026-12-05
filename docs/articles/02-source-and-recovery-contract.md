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

Assembled groups are appended to `pekko_capture_log` (`L`, defined in [`CaptureStoreSchema.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureStoreSchema.scala)):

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

[`MySQLCaptureStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala) and [`CapturePayloadCodec.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/codec/CapturePayloadCodec.scala) compute `digest` over the uncompressed canonical JSON first, then compress `GROUP` payloads `>= 256` bytes with `Deflater.BEST_SPEED` under a `"Z1:"` prefix (`~600B` average frame size in production). On read, frames are transparently inflated and verified against `digest`—slashing State DB disk and network I/O without altering protocol-level hashes.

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
  val prev = lastPushedSeqBySub.getOrElse(meta.subscriptionId, 0L)
  lastPushedSeqBySub.update(meta.subscriptionId, meta.sequence)
  pushed += meta.copy(prevSubscriptionSeq = prev) // Exact previous seq belonging to THIS subscription!
  callbackEntry.references += meta.sequence
  onCovered()
}
```

On the Worker side, [`CaptureTableGraphAccess.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala) validates `g.prevSubscriptionSeq == expected` in `O(1)` without locks:
1. `g.sequence <= expected`: duplicate push frame—discard and continue;
2. `batchSchema.exists(_ != g.schemaId)`: online DDL boundary—leave in `pushQueue` for the next batch so `TargetSchemaEvolver` runs cleanly between batches;
3. `g.prevSubscriptionSeq == expected`: exact causal predecessor match—append to fast-path batch (`Zero SQL` against `pekko_capture_log`, `94.59%` hit rate under 5,000-row bursts);
4. Otherwise (`prevSubscriptionSeq != expected`): packet loss or shard migration detected—`pushQueue.clear()` and fall back to `reader.readBatch(...)` over `pekko_capture_log` to heal the gap seamlessly.

In the Runtime Console (`Table Pipeline & Actor`), this dual-path transport and four-domain closed-loop watermark pipeline (`D -> L -> T -> J -> ACK -> D`) is rendered live per table:

![Pekko CDC Per-Table Closed-Loop Pipeline DAG](../assets/ui-table-pipeline-dag.png)

---

## 3. Target Apply (`T`): Atomic Group Ledger, PK-Hash Bucketing & 80%+ Journal Write Coalescing

### 3.1 Why Upsert Alone Cannot Replace `pekko_sync_cdc_group_ledger`
Even with `binlog_row_image = FULL`, raw `INSERT ... ON DUPLICATE KEY UPDATE` + `DELETE` cannot replace an atomic target ledger ([`MySQLCdcApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) + [`GroupLedgerStore.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala)):
1. **Primary-key updates (`DELETE(k1) + INSERT(k2)`)** require atomic group-level replay tracking if recovery occurs before `J` advances;
2. **Protocol & lineage tamper detection (`ProtocolConflict`)**: each ledger row records the canonical hash of `{"group": ..., "identity": ..., "targetTable": ...}`, halting immediately if a misrouted subscription ever collides on `group_id`;
3. **Target ownership fencing**: [`BootstrapReplaySink.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/BootstrapReplaySink.scala) locks `SELECT bootstrap_id, table_name, schema_id FROM pekko_bootstrap_targets WHERE target_key = ? FOR UPDATE` inside the same target transaction, fencing out zombie Workers if a task was canceled or re-bound.

### 3.2 Safe Parallelism via Primary-Key Hash Bucketing
When `applyParallelism > 1`, `toApply.size >= 16`, and `toApply.forall(_._3.size == 1)` (pure single-key mutations with no cross-key `pk.d + pk.c` pairs), `MySQLCdcApplyEngine` partitions groups across `applyParallelism` connections by deterministic primary-key hash (`B_i ∩ B_j = ∅`). Same-key mutations execute strictly in binlog order on one connection, while disjoint buckets commit concurrently—and if 2 of 4 buckets commit before a network timeout, retry automatically skips the 2 committed buckets via `existingMap` lookup in `pekko_sync_cdc_group_ledger`.

### 3.3 Coalescing 80%+ of State-DB `event_journal` Writes
Because `T` (`target table + pekko_sync_cdc_group_ledger`) is already idempotently committed, replaying batches `101..103` after a crash when `J` still points to `100` is a side-effect-free `AlreadyCommitted` lookup! [`TableCdcGraph.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) exploits this invariant to coalesce `J` (`event_journal`) and `L` (`consumers_v1`) flushes across `coalesceAckBatches` (or `500ms`), with two safety valves:
- **`isTailBatch`**: any partial batch (`< batchSize / 4`) at the end of a burst flushes immediately so consumer GC watermarks never lag;
- **`rawDone` shutdown flush**: graceful `KillSwitch` stop or passivation flushes `pendingUnflushed` before completing the stream—cutting State DB journal write IOPS by **81.1%** in production burst benchmarks.

### 3.4 Heterogeneous Sink Dialect Extension: PostgreSQL `UNNEST` Batching (`cdc.spi`)
Because the recovery invariant only requires committing target DML and `pekko_sync_cdc_group_ledger` atomically inside one local RDBMS transaction, [`SinkApplyEngine.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SinkApplyEngine.scala) generalizes cleanly across target dialects. [`PostgresSinkApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala) preserves identical `group_id = ANY(?)` ledger deduplication while packing contiguous `Upsert` / `Delete` rows into typed column arrays (`INSERT INTO target SELECT * FROM UNNEST(?::bigint[], ?::text[], ...) ON CONFLICT (pk) DO UPDATE`), applying entire batches in a single network round-trip with zero changes to `TableActor` or `TableCdcGraph`.
