# Part 04: Lockless Snapshot-to-Stream Cutover, Composite PK Splitting & Online DDL Evolution

**Series Navigation:** [Part 03](03-real-mysql-journal-failure.md) · [Index](README.md) · **Next:** [Part 05: Pekko CDC vs. Apache Flink CDC 3.6](05-pekko-vs-flink-cdc.md) · **[中文版](../zh/articles/04-batch-to-stream-low-high.md)**

![Lockless Parallel Snapshot Cutover & Multi-Version Schema Evolution](../assets/lockless-cutover-and-ddl.svg)

---

## 1. Why Resuming `REPEATABLE READ` Cursors Across Pooled Connections Drops Rows

Acquiring `FLUSH TABLES WITH READ LOCK` (`FTWRL`) on a busy production MySQL master to align snapshot reads with a binlog coordinate is unacceptable in multi-table resident CDC—onboarding 50 tables dynamically during business hours would repeatedly stall OLTP commits.

Yet naively paging a table across pooled `REPEATABLE READ` (`RR`) connections without a binlog lower-bound fence silently loses data. Consider this interleaving:

```text
t0: Connection C1 opens RR ReadView_1, scans page 1: WHERE id <= 'ord-100' (last seen key = 'ord-100')
t1: Concurrent OLTP tx B1 commits: INSERT INTO orders VALUES ('ord-050', ...)  <-- key < 'ord-100'!
t2: Connection C2 opens RR ReadView_2, resumes from cursor: WHERE id > 'ord-100' ORDER BY id LIMIT 1000
```

**`'ord-050'` is permanently lost**: it committed too late to be visible in `C1`'s `ReadView_1`, and its primary key is too small to pass `C2`'s `id > 'ord-100'` predicate!

As documented at the top of [`BootstrapSnapshot.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala) (*"One read view per window. Page offsets are never resumed in a replacement transaction"*), two independent `RR` read views cannot be stitched together by primary-key cursor alone. The **only** lock-free guarantee is to seal a binlog subscription lower boundary `B` in `pekko_capture_log` (`L`) **before** opening the first chunk's `ReadView`, ensuring `B1`'s `INSERT('ord-050')` is durably captured in `L` and replayed over the snapshot baseline prior to entering `STREAMING`.

---

## 2. Composite Primary-Key Splitting & Two Lockless Cutover Paths

### 2.1 SQL Row-Constructor Splitting & `BIGINT UNSIGNED` Safety
Production OLTP schemas frequently use multi-column composite primary keys (e.g., `(tenant_id, order_no)`) or `BIGINT UNSIGNED` (`[0, 2^{64}-1]`, exceeding `Long.MAX_VALUE`). Writing `WHERE tenant_id > ? AND order_no > ?` skips every remaining `order_no` under the current `tenant_id`.

[`BootstrapSnapshot.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala) (implementing [`SnapshotSourceReader`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/SnapshotSourceReader.scala)) pairs `BootstrapRowCodec` (`BigInteger` unsigned arithmetic) with SQL-standard **Row Constructors** and `LIMIT 1 OFFSET (chunkRows - 1)` boundary planning (plus an $O(1)$ arithmetic fast path for evenly distributed integer PKs and a case-insensitive `VARCHAR` collation step guard, cutting 10M-row split-planning allocations by `10,000x` while deducting `P1` QoS `parkNanos` wait times from per-page liveness timeouts):

```sql
SELECT `tenant_id`,`order_no`,... FROM `orders`
WHERE (`tenant_id`,`order_no`) > (?,?) AND (`tenant_id`,`order_no`) <= (?,?)
ORDER BY `tenant_id`,`order_no` LIMIT ?
```

Since MySQL 5.7.3's Row Constructor Range Optimization, the optimizer pushes this tuple inequality directly into a clustered B+Tree index range scan (`(tenant_id > ?) OR (tenant_id = ? AND order_no > ?)`), avoiding `OFFSET` scan degradation. Crucially, every chunk immediately executes `c.rollback()` in `finally`—so even a 30-minute multi-gigabyte backfill only ever holds sub-second read views on the upstream MySQL master, preventing InnoDB History List Length bloat.

### 2.2 Path A: Per-Window `LOW / HIGH` In-Memory Fold (`fast-snapshot = false`)
For strict window-by-window auditability, [`BootstrapRunner.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunner.scala) seals `LOW_i` before scanning chunk $W_i$, spools `RAW` pages, seals `HIGH_i`, folds `L(LOW_i, HIGH_i]` mutations over the `RAW` pages in memory, seals SHA-256 page manifests, and applies `FINAL` pages idempotently.

### 2.3 Path B: Cluster-Wide Direct Scan + Bounded `(B, F]` Convergence (`fast-snapshot = true`)
For large tables where throughput and low I/O amplification dominate, [`BootstrapSnapshotStrategy.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala) bypasses per-chunk fences and intermediate spool tables, delegating range fan-out to [`SnapshotChunkWorker.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotChunkWorker.scala) across all live Worker pods discovered via Pekko `Receptionist` (or, with `pekko.cdc.snapshot.work-pulling = true`, demand-driven dispatch via [`SnapshotWorkPullingCoordinator.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotWorkPullingCoordinator.scala) so slow/GC workers never stall an entire wave; sealed schema versions and `DROP/TRUNCATE` fences are managed by the dedicated [`CaptureSchemaStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSchemaStore.scala)):

```scala
val effectiveParallelism = math.max(1, math.min(clusterParallelism, 32))
val completedFuture = Source(ranges)
  .mapAsync(effectiveParallelism)(range => executeRangeWithFailover(range, 0, initialWorkers))
  .runWith(Sink.seq)
```

1. **Cluster-wide concurrency cap (`effectiveParallelism <= 32`)**: Scaling Worker pods via HPA distributes chunk load across more JVMs and NICs without multiplying total concurrent queries against the upstream master. On the 2026-12-09 two-node, `cpu 1`-per-pod footprint a 128,000-row snapshot completed in `10.81 s` (`11,839 rows/s`, first row `9.88 s`, then only `0.93 s` to finish) — an earlier multi-worker observation of `3.60 s` / `35,585 rows/s` is not reproducible at this footprint, see [Part 05](05-pekko-vs-flink-cdc.md) §3.1b.
2. **Per-chunk failover without full-table restart**: If Pod-2 is evicted mid-chunk, `executeRangeWithFailover` refreshes `Receptionist` after 1 second and re-dispatches only that single `ChunkRange` to a healthy pod.
3. **Why `(B, F]` replay converges without per-chunk `LOW / HIGH` watermarks**: Every chunk reads a state $S_i$ at some timestamp $t_i \in (t_B, t_F)$. Because `L(B, F]` contains **full row images (`FULL`)** in strict binlog commit order for every mutation between $t_B$ and $t_F$, replaying `L(B, F]` sequentially after all chunks finish (`INSERT ... ON DUPLICATE KEY UPDATE` / `DELETE`) deterministically overwrites stale chunk rows with the exact post-$F$ state—proven by induction per primary key!

### 2.4 Concurrent DDL Mid-Snapshot: Resolving MySQL Error `1412 (ER_TABLE_DEF_CHANGED)`
What happens if an online `ALTER TABLE ... ADD COLUMN` commits on the upstream MySQL master at $t_1$ **after** a `SnapshotChunkWorker` opened `START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY` at $t_0$, right before the chunk executes `SELECT ... WHERE pk > ?` at $t_2$?

MySQL 8.0 detects that the Data Dictionary table definition version ($t_1$) is newer than the transaction's MVCC `ReadView` ($t_0$) and aborts the query with **`SQLException (ErrorCode = 1412, ER_TABLE_DEF_CHANGED): Table definition has changed, please retry transaction`**. [`ExecutionFailure.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala) classifies Error `1412` as `Transient` so `SnapshotChunkWorker` closes the stale read transaction and retries only that single `ChunkRange` under a fresh short `ReadView`, while `BootstrapRunner.replay` slices `(B, F]` batches cleanly at `schemaId` boundaries and invokes `schemaEvolver` before each replay slice.

### 2.5 PostgreSQL `ctid` Physical Block Splitting & Unlocking Secondary `UNIQUE` Keys (`P5`)
1. **PostgreSQL Physical Heap-Page Partitioning ([`PostgresCtidSplitStrategy.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/postgres/PostgresCtidSplitStrategy.scala))**: For ultra-wide composite primary keys or random UUIDv4 keys on PostgreSQL sources, `pg_class.relpages` is partitioned in $O(1)$ into sequential `ctid >= '(p_start,1)'::tid AND ctid < '(p_end,1)'::tid` block ranges (leaving the final block right-open).
2. **Multi-Unique-Key Causality Slot DAG ([`CausalitySlotDetector.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/causality/CausalitySlotDetector.scala))**: [`BootstrapTarget.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala) discovers all secondary `UNIQUE` key column sets via JDBC `DatabaseMetaData.getIndexInfo`. When secondary unique constraints exist, `SubSpanBatchPipeline` maps every group's `PK` and non-null `UK` before/after tuples into a 1,024-slot sorted conflict array (inspired by TiCDC `pkg/causality`), serializing conflicting swaps such as `DELETE(id=1, email='a') -> INSERT(id=2, email='a')` while keeping non-conflicting rows concurrent.

---

## 3. Schema-Aligned Batches & Fail-Closed Online DDL Evolution

When an upstream DBA executes `ALTER TABLE orders ADD COLUMN coupon_code VARCHAR(32) NULL` during live streaming, applying post-DDL rows before altering the target table throws `Unknown column 'coupon_code'`, whereas altering too early or across mixed-schema batches risks type mismatches.

Pekko CDC coordinates three components cleanly:
1. **Schema-tagged frames in `L`**: `SharedMySQLCapture` intercepts `SchemaChangeValue` events, registers the new `schema_id` fingerprint in `pekko_capture_schemas`, and tags every subsequent `GROUP` frame with that `schema_id`.
2. **Strict batch splitting at `schemaId` boundaries**: Both the fast push queue ([`CaptureTableGraphAccess.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala)) and the fallback log reader ([`CapturedLogReader.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CapturedLogReader.scala), `allEntries.takeWhile(_.schemaId == batchSchemaId)`) guarantee every `CdcCapturedBatch` contains rows from **at most one `schemaId`**.
3. **Pre-commit `TargetSchemaEvolver` hook**: Before `sink.commit` runs in `TableCdcGraph`'s `mapAsync(1)` pipeline, [`OnlineDdlTableGraphEvolver.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala) (implementing [`TargetSchemaEvolver`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/spi/TargetSchemaEvolver.scala)) diffs `current` vs. `latest` via [`CdcSchemaEvolution.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/CdcSchemaEvolution.scala):
   - **Compatible additive/widening changes** (`ADD NULLABLE COLUMN`, `INT -> BIGINT`, `VARCHAR(32) -> VARCHAR(128)`): generates idempotent MySQL DDL, executes it on Target DB, updates `activeSchema`, and lets the batch commit cleanly;
   - **Destructive or narrowing changes** (`DROP COLUMN`, PK change, `BIGINT -> INT`): throws `CdcSchemaEvolutionException`, cleanly pausing **only** that table (`schema_incompatible`) while all sibling tables keep streaming uninterrupted.

---

## 3.5 Where an Initialization Actually Goes (measured 2026-12-10)

The mechanisms above explain *how* a table moves from snapshot to streaming, but "how long does it take" cannot be
answered with one end-to-end number. With every phase timestamped, six independent initializations of a
128,000-row table give:

| Measurement | Median | Range |
| :--- | ---: | ---: |
| end-to-end (submit -> `STREAMING`) | `7.66 s` | `7.24 .. 11.64 s` |
| of which bootstrap itself | `7.06 s` | - |
| of which chunk execution | `0.97 s` | `0.09 .. 1.78 s` |
| of which commit/activation | `0.46 s` | `0.42 .. 0.55 s` |

1. **The snapshot is about one second.** Moving 128,000 rows is bounded by the network and by batched writes, not by
   the planner or the coordinator. The rest is subscription readiness, phase finalisation and activation.
2. **The variance is wave quantisation, not throughput jitter.** 128,000 rows at 10,000 rows/chunk is 13 chunks;
   with four chunks in flight that is four waves, and the last one carries a single 8,000-row chunk — pure tail.
   The log shows it directly: the first six chunks take `650 ~ 710 ms` each, the last three `2,668 ~ 2,675 ms`
   because they are queued behind the others. Aligning the chunk count to whole waves (`13 -> 12`, four waves ->
   three) and widening the chunks to keep coverage cut the maximum from `3,393 ms` to `1,850 ms` (`-45%`) with the
   median unchanged, which is exactly what trimming a tail should do.

**One counter-intuitive result is recorded too.** After fixing "a cancelled task never releases its target claim"
and "a queued task is never woken again", end-to-end dropped from `10.87 s` to `7.14 s` (`-34%`) — but the snapshot
phase did **not** get faster. What disappeared was the `6 ~ 11 s` silent stall between accepting the task and its
first bootstrap step. Meanwhile `B_READY` (subscription readiness) went from `90 ms` to a `5,388 ms` median, because
the subscription row is now waited on rather than assumed. That is a trade, not a pure gain.
