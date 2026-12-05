# Part 03: Four-Domain Crash Recovery, `CommitUnknown` Resolution & $O(1)$ Partition Purge

**Series Navigation:** [Part 02](02-source-and-recovery-contract.md) · [Index](README.md) · **Next:** [Part 04: Lockless Snapshot-to-Stream Cutover & Online DDL](04-batch-to-stream-low-high.md) · **[中文版](../zh/articles/03-real-mysql-journal-failure.md)**

![Four-Domain Crash Recovery & O(1) Rolling Partition Reclamation](../assets/crash-recovery-and-partition-gc.svg)

---

## 1. The Four-Domain Crash Matrix (`T -> J -> L -> D`)

Without distributed two-phase commit (`XA`) across Source MySQL, State MySQL, and Target MySQL, a pod crash, OOM kill, or TCP reset can strike between any two persistence steps:

```text
Step 1: Commit Target Table + pekko_sync_cdc_group_ledger (T)
          ⚡ Crash Window W1 (including lost COMMIT ACK / SQLState 08S01!)
Step 2: Append BatchCheckpoint to Pekko Event Journal (J)
          ⚡ Crash Window W2
Step 3: Advance Consumer Watermark in pekko_capture_consumers_v1 (L)
          ⚡ Crash Window W3
Step 4: Fold Contiguous Callback Prefix & Flush Debezium Offset (D)
```

Let us verify that **every crash window converges deterministically without duplicate mutations or data loss**:

| Crash Window | Durable State After Crash | Recovery Execution Path | Outcome |
| :--- | :--- | :--- | :--- |
| **Before `T` commits** | Neither `T` nor `J` reflects batch $k$ | `TableCdcGraph.materializeRecovered` resumes from `J(k-1)` and re-reads batch $k$ from `L` | Batch $k$ applies cleanly (`Committed`) |
| **W1: `T` committed (or `08S01` lost reply), `J` not updated** | `pekko_sync_cdc_group_ledger` contains all `group_id`s of batch $k$; `J` still at $k-1$ | `TableActor` classifies `CommitUnknown` as retryable (`1s..30s`), re-reads batch $k$, finds all groups in `existingMap`, skips DML, returns `AlreadyCommitted`, and advances `J(k)` | Zero duplicate writes; `J` catches up |
| **W2: `T` and `J` committed, `L` consumer ACK not updated** | `J` already at $k$; `consumers_v1.observed_floor` still at $k-1$ | Stream resumes from `J(k)` for batch $k+1$; batch $k+1$'s consumer ACK advances `observed_floor` monotonically past $k+1$ | Zero replay; GC floor catches up |
| **W3: `L` frames appended, `D` offset not flushed before Capture crash** | `pekko_capture_log` already holds `GROUP` frames; Debezium restarts from older binlog offset `D` | `MySQLCaptureStore.appendRaw` hashes `source_key`, hits existing row in `pekko_capture_log`, verifies byte-identical `digest` & `payload`, and returns the existing `seq` | Idempotent deduplication in `L` |

---

## 2. Resolving Ambiguous `COMMIT` Failures & Cross-Database Receipt Verification

### 2.1 Why `Connection.close()` Failures Cannot Be Ignored
In real JDBC drivers, a broken TCP socket during `connection.commit()` throws `SQLRecoverableException (08S01)`—leaving the client uncertain whether MySQL committed the transaction on the server milliseconds before the FIN/RST packet arrived. Worse, if `connection.close()` fails or hangs while returning a connection to the pool, an uncommitted transaction or session lock (`GET_LOCK`) may still be alive on the server!

[`ExecutionFailure.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala) and [`FencedJdbc.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/FencedJdbc.scala) separate **error retryability** from **resource release confirmation (`releaseConfirmed: Boolean`)**:
- `CommitUnknown` (`releaseConfirmed = true` once rollback/close completes) triggers bounded retry so the target ledger resolves the ambiguity;
- `ReleaseUnknown` (`releaseConfirmed = false`, e.g., `close()` threw on an active session) immediately marks the local handle unhealthy and blocks reuse until [`CaptureResourceObserver.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureResourceObserver.scala) confirms via `information_schema.processlist` and `innodb_trx` that zero orphan sessions or transactions remain.

### 2.2 Cross-Verifying `J` Before Advancing GC Watermarks in `L`
Suppose a buggy or stale Worker attempts to acknowledge batch $k$ in `pekko_capture_consumers_v1` (`L`), which would authorize background GC to delete `GROUP` frames `<= seq(k)`—before `event_journal` (`J`) actually persisted `sequenceNr = r`! If the Worker then crashed, `J` would ask to replay deleted frames from `L`.

[`CaptureConsumerStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala) closes this hole via [`BootstrapJournalProgressVerifier.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala), querying `SELECT ... FROM event_journal WHERE persistence_id=? AND sequence_number>=? ORDER BY sequence_number LIMIT 2 FOR SHARE` inside the **same `REPEATABLE READ` State DB transaction** to verify both that `sequence_nr = r` exists undeleted and that `!r.next()` holds (fencing out any stale Worker superseded by `sequence_nr = r + 1`).

### 2.3 Real Kubernetes Lifecycle Edge Cases: `Resync` Generation Races & Journal Schema Evolution
Long-lived production operation surfaced two additional state-machine invariants:
1. **`Resync` Outgoing `STOP` (`g1`) vs. Incoming Generation (`g2`) Ordering**: Triggering `POST /api/v1/cdc-tasks/{id}/resync` marks outgoing generation `g1` as `desired_state = CANCELED` (requiring an upstream `STOP` fence `K`) while inserting replacement generation `g2` (`RUNNING`). [`CdcCaptureRuntime.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CdcCaptureRuntime.scala) reconciles `CANCELED` unsubscriptions strictly **before** `RUNNING` admissions and keeps `g2` queued while `g1`'s `STOP` marker is still in flight through Debezium; meanwhile, [`CdcTaskStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStore.scala) guards all phase/retry updates with `AND desired_state <> 'CANCELED'` so late exceptions from `g1` can never resurrect a canceled task back into `PAUSED`.
2. **Zero-Downtime `EventSourcedBehavior` Package Migration**: Refactoring packages across modules (`cdc.bootstrap.BootstrapJournal` -> `cdc.journal.BootstrapJournal`) breaks replay if historical `event_journal` rows retain legacy manifests. [`LegacyBootstrapJournalMigration.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/LegacyBootstrapJournalMigration.scala) (`JacksonMigration` wired in `reference.conf`) plus startup manifest normalization ensures seamless rolling upgrades across existing journals.

---

## 3. $O(1)$ Rolling Partition Reclamation & Multi-Tier Online Purge

A resident CDC cluster running for months appends tens of millions of frames across State DB and Target DB. Deleting millions of InnoDB rows solely via `DELETE` doubles write IOPS and fragments B+Tree extents. Pekko CDC combines **Tier-0 `RANGE (seq)` $O(1)$ `DROP PARTITION` reclamation** with three fine-grained watermarks:

### 3.0 Tier 0: Rolling `RANGE (seq)` Partitioning & `pekko_capture_log_pinned` Control Rescue
Because `pekko_capture_log.seq` is strictly monotonic, [`CaptureLogPartitionManager.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala) partitions `pekko_capture_log` by `RANGE (seq)` (`100,000` sequences per partition plus an always-empty tail sentinel `p_max` pre-split via zero-copy `REORGANIZE PARTITION p_max`). Because sealed partitions may still hold long-lived `PROFILE`, `SCHEMA`, or `BARRIER` frames alongside consumed `GROUP` frames, the manager first rescues non-`GROUP` control frames into `pekko_capture_log_pinned` (`INSERT IGNORE`, transparently queried via `UNION` by `CapturedLogReader`) before executing metadata-only **`ALTER TABLE pekko_capture_log DROP PARTITION p_bound`** for any partition strictly below `globalSafeCeiling`—returning `.ibd` disk space to the OS in $O(1)$ milliseconds with zero Undo/Redo amplification.

### 3.1 Tier 1: Per-Subscription `GROUP` Frame Reclamation
If `pekko_capture_log` used a single global minimum watermark across all tables, one paused table would block GC for 999 healthy tables. Instead, [`CaptureAckChainStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala) (`reclaimConsumedGroups`) deletes `GROUP` frames **independently per `subscription_id`** up to `MIN(c.observed_floor) - 1`, and immediately purges orphaned `GROUP` frames of `CANCELED` or `CAPTURE_STOPPED` (quota-evicted) subscriptions in bounded 500-row chunks.

### 3.2 Tier 2: Monotonic `ACK` Checkpoint Anchor Folding
Startup admission (`CaptureStartupGuard`) verifies a cryptographic parent-linked chain of `ACK` frames proving that Debezium's current offset `D` is covered in `L`. Walking an unbroken chain from `seq = 1` would degrade startup from milliseconds to minutes over months of uptime, and would prevent deleting old `ACK` rows.

`checkpointAndReclaimHistoricalAcks` ([`CaptureAckChainStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala)) retains the most recent `256` `ACK` frames, seals the oldest of those (`anchorSeq`, `anchorDigest`) into `pekko_capture_ack_checkpoints_v1` using a monotonic `GREATEST(checkpoint_seq, ...)` upsert, pins any `ACK` still referenced by an active `pekko_capture_fences.covered_seq`, and reclaims all older historical `ACK` rows—keeping startup verification strictly `O(1)` (`<= 256` frames).

### 3.3 Tier 3: Physical InnoDB Tablespace Reclamation & Target Ledger Sliding Purge
- **State DB Fragmentation Reclaimer**: Deleting millions of InnoDB rows frees pages internally (`DATA_FREE`) without shrinking `.ibd` files on disk when large `LONGTEXT` blobs fragment extents. Every 10 minutes, `CdcCaptureRuntime` invokes [`CaptureLogPhysicalReclaimer.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/gc/CaptureLogPhysicalReclaimer.scala): when `DATA_FREE >= 32 MiB` and fragmentation ratio `>= 25%`, it runs online `ALTER TABLE pekko_capture_log ENGINE=InnoDB` (`INPLACE` rebuild in MySQL 8.0) to return disk blocks to the OS.
- **Target Ledger Sliding-Window Purge**: When `ledger-retention-minutes > 0` (e.g., `60` minutes), [`GroupLedgerStore.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala) (`trimExpiredGroupLedger`) deletes expired `pekko_sync_cdc_group_ledger` entries (`committed_at < cutoff` and `LIMIT 500`) throttled to at most once every 30 seconds per target table—keeping target storage flat over multi-year resident operation.
