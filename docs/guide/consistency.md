# Consistency, Ownership, GC Retention & Recovery Contract

This document freezes the v0.9 state dictionary, source acknowledgement (`D`) protocol, downstream commit (`T -> J -> Table ACK`) contract, physical shared-log GC retention invariants, and failure-handoff taxonomy (`M01–M09`) against commit `ff0e1f2` and the v0.9 freeze wave.

Related guides: [Architecture & Sequence Flows](architecture.md) · [Support Matrix & DDL](support-matrix.md) · [Configuration Reference](configuration.md) · [v0.9 Freeze Manifest](../releases/v0.9-freeze.md)

---

## 1. Identity & State Dictionary (`orders_06` Reference)

Every operator, test script, and recovery procedure MUST distinguish identity keys from monotonic progress spaces. Conflating any two columns below invalidates recovery proofs.

### 1.1 Entity & Ownership Identifiers

| Identifier | Source / Storage Location | Construction & Lifecycle | Example (`orders_06`) |
| :--- | :--- | :--- | :--- |
| `requestId` | [`CdcTaskModels.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/CdcTaskModels.scala) (`pekko_cdc_tasks_v1.request_id`) | Caller-supplied idempotency token (`[A-Za-z0-9_-]{1,128}`). Reusing the same `requestId` with an identical body returns `created = false`; changing any field rejects with `CONFLICT`. | `req-orders_06-g1` |
| `taskId` | `CdcTaskRequest.taskId` (`pekko_cdc_tasks_v1.task_id`) | `SHA-256(captureId + "|" + requestId)` (64-char hex). Primary key of the control catalog. | `9f3a...` (64 hex) |
| `definitionFingerprint` | `CdcTaskRequest.fingerprint` (`pekko_cdc_tasks_v1.definition_hash`) | `SHA-256` of canonical JSON (`version`, `requestId`, `captureId`, `table`, `generation`, `targetTable`, optional `targetId`, optional non-identity `columnProjection`). | `4c1e...` (64 hex) |
| `subscriptionId` | `pekko_capture_subscriptions.request_id` / `BootstrapRunner.id` | In platform runtime, bound 1:1 to `taskId` for the table's active generation. Identifies the `[B, K]` routing interval in `L`. | `9f3a...` (same as `taskId`) |
| `generation` | `CdcTaskRequest.generation` / `pekko_capture_subscriptions.generation` | Monotonic operator/resync label (`[A-Za-z0-9_-]{1,128}`). `(captureId, table_name, generation)` is unique across `pekko_cdc_tasks_v1`. Resync allocates a new generation so stale callbacks cannot advance the replacement. | `g1`, `g2` |
| `executionId` | `BootstrapProgress.executionId` (`event_journal`) | Random UUID minted once per bootstrap initialization run and carried into `TableGraphSettings` and `SinkApplyEngine.commit`. | `uuid-v4` |
| `owner` (`owner_attempt`, `owner_epoch`, `incarnation`, `lease_id`) | [`CdcRuntimeLeaseStore.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcRuntimeLeaseStore.scala) (`pekko_cdc_capture_owner_v1`) | Capture-domain active leadership tuple combined with a session-scoped MySQL `GET_LOCK("pekko_capture_<captureId>")` held by the active `SharedMySQLCapture` State DB connection. | `owner_epoch = 36`, `state = ACTIVE` |
| `consumerId` | [`CaptureConsumerStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala) (`pekko_capture_consumers_v1.consumer_id`) | 64-char hex hash: `CaptureConsumerIdentity.bootstrap(captureId, subscriptionId, generation)` for `BOOTSTRAP` consumers (or workflow consumer hash for `WORKFLOW`). | `SHA-256(...)` (64 hex) |
| `Journal persistenceId` | [`BootstrapJournalProgressVerifier.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala) (`event_journal.persistence_id`) | Strictly `"bootstrap-v1-" + captureId + "-" + subscriptionId`. Verified inside `REPEATABLE READ` before advancing `journal_floor`. | `bootstrap-v1-primary-9f3a...` |

### 1.2 Strictly Non-Interchangeable Progress & Sequence Spaces

| Field | Domain / Table | Monotonic Scope | Never Conflate With |
| :--- | :--- | :--- | :--- |
| `controlRevision` | Control (`pekko_cdc_tasks_v1.control_revision`) | Control-plane mutations (`submit`, `pause`, `resume`, `cancel`) | `BootstrapProgress.revision` or `L.seq` |
| `revision` | Journal (`BootstrapProgress.revision`) | Optimistic CAS version of `BootstrapProgress` state transitions | `event_journal.sequence_number` (may differ across snapshots/commands) |
| `sequenceNr` | Journal (`event_journal.sequence_number`) | Pekko Persistence event sequence for one `persistence_id` (`LIMIT 2 FOR SHARE` verifier key) | `L.seq` or `batchSequence` |
| `L.seq` / `deltaAfter` | Shared Log (`pekko_capture_log.seq`, `BootstrapProgress.deltaAfter`, `observed_floor`, `journal_floor`) | Per-`captureId` strictly monotonic frame sequence across `PROFILE`, `SCHEMA`, `BARRIER`, `GROUP`, `ACK` | Source row count, `batchSequence`, or binlog `pos` |
| `batchSequence` | Streaming (`BootstrapProgress.batchSequence`, `BatchCheckpoint.batchSequence`) | Per-subscription monotonic streaming batch counter (`0, 1, 2, ...`) | `L.seq` (one batch packs up to `batch-size` groups) |
| Source `offset` | Source / `D` (`file`, `pos`, `event`, `row`, `gtids`) | Upstream MySQL binlog coordinates in `capture_offsets_*` and `CapturePoint` | `L.seq` (non-linear mapping; filtered tables consume source offsets without emitting `GROUP` frames) |

### 1.3 Cross-Store Consistency Contract Matrix

| Object | Source Location | Boundary & Observation Point | Authoritative Writer | Transaction & Isolation | Recovery Reader | Rejection / Fail-Closed Condition | Mandatory Counterexample |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| Request & Resubscribe | `CdcTaskModels.scala`, `CdcTaskStore.scala` | `taskId = hash(captureId\|requestId)`; `definitionFingerprint` binds full request body; resync enters via new generation | Control API (`capture`) | Local State DB tx (`FOR UPDATE OF t`) + unique `(capture_id, table_name, generation)` | Control API & `ShardedTaskActivator` | `CONFLICT` on same `requestId` with modified body, or duplicate `(captureId, table, generation)` | Same `requestId` with altered `targetTable` MUST NOT succeed as idempotent retry; identical retry MUST NOT spawn a second task |
| Capture Ownership | `LocalCaptureDomains.scala`, `CdcRuntimeLeaseStore.scala` | `owner_attempt`, `owner_epoch`, `incarnation`, `lease_id`, lease `state`, physical `GET_LOCK` session | Active `CaptureDomainActor` (`capture`) | State DB tx on `pekko_cdc_capture_owner_v1` + session-scoped `GET_LOCK` | Peer `LocalCaptureDomains` + `CaptureStartupGuard` | `CAPTURE_STARTING` / lease fencing on lost `GET_LOCK` or epoch conflict | `/ready` returning 200 does not prove Reader admission; missed heartbeat does not prove old source transactions have drained |
| Table Execution Ownership | `TableActor.scala`, `BootstrapRunLoop.scala` | ClusterSharding entity (`TableActor`), bootstrap `GET_LOCK("bootstrap-...")`, target claim row (`pekko_bootstrap_targets`) | Single sharded `TableActor` (`worker`) | Bootstrap session `GET_LOCK` + target-DB `FOR UPDATE` claim inside apply tx | Rebalanced `TableActor` + `BootstrapJournal` | `target_owner_conflict` if owned by another `bootstrap_id`; `bootstrap already running` on concurrent `GET_LOCK` | Stopping `TableCdcGraph` does not guarantee in-flight JDBC transactions have drained; there is NO separate Worker `TaskLease` table |
| Subscription `B` & Cancel `K` | `CaptureSubscriptionStore.scala`, `BootstrapRunner.scala` | Subscription status (`B_PENDING -> CAPTURE_READY -> CAPTURE_STOPPED / CANCELED`), `b_seq`, `k_seq`, generation | Active `SharedMySQLCapture` (`capture`) | State DB tx under reader head lock; bound on source marker tx `END` | `BootstrapRunner`, `CapturedLogReader`, `CaptureGarbageCollector` | `CAPTURE_SUBSCRIPTION_NOT_READY`, `subscription request conflict`; unknown `B` cannot enter `CAPTURE_READY` | Unknown `B` outcome MUST NOT claim `READY`; stale generation callbacks cannot advance a new generation |
| Initial Snapshot & `F` | `BootstrapSnapshotStrategy.scala`, `BootstrapRunner.scala`, `BootstrapAuditor.scala` | Fast parallel (`registerDirectPlan` + `completionRoot` + `(B,F]`); Window (`LOW/HIGH` + spool + `BootstrapFold`); Empty (`directEmptyCutover` at `F = B`) | Owning `BootstrapRunner` & `SnapshotChunkWorker` (`worker`) | Short `REPEATABLE READ` chunk scans on Source; atomic page/chunk writes on Target; `BootstrapJournal` updates | `BootstrapAuditor` & `BootstrapRunner.prepareStep` | Missing/replaced chunk range, `F` uncovered, missing target activation proof | PK migration across already-scanned range (resolved by `(B,F]` FULL-image replay); seeing physical `F` frame alone does not prove `ACTIVATING -> STREAMING` completed |
| `L` & Raw Prefix | `SharedMySQLCapture.scala`, `SharedCaptureCallbackRouter.scala`, `CaptureAckChainStore.scala` | `Pending` callback id, `remaining` counter, `L.seq`, `ACK` parent/reference chain (`singleCoverOpt` vs queue path) | Active `SharedMySQLCapture` (`capture`) | Single fenced State DB tx (`appendBatchAndCover` or `appendBatchWithMeta` + `coverSequence`) | `CaptureStartupGuard`, `CapturedLogReader`, `CaptureAckProof` | `retained callback budget exceeded`, `capture occurrence content conflict`, `capture frame corrupted` | Callback 2 fully appended while Callback 1 still holds an unfinished cross-callback PK group MUST NOT advance `D` past Callback 1 |
| Debezium `D` | `SharedMySQLCapture.scala`, `CdcPlatformSettings.scala` | Derived offset/history tables (`capture_offsets` / `capture_history`), source lineage, `RAW_ACK_BEGIN` / `RAW_ACK_RETURNED`, independent-connection offset read | Debezium JDBC storage owned by active `SharedMySQLCapture` (`capture`) | Debezium periodic JDBC flush (`offset-flush-interval-ms = 1000`) | `CaptureStartupGuard` & restarting Debezium engine | `actual D ACK offset conflict`, missing anchor in `L`/`pekko_capture_log_pinned` | `RAW_ACK_RETURNED` before JDBC flush: restart safely replays from older `D`, but GC MUST NOT reclaim below `D`'s provable anchor |
| Target `T` | `MySQLCdcApplyEngine.scala`, `GroupLedgerStore.scala`, `SubSpanBatchPipeline.scala` | Target JDBC connections, per-bucket / per-segment transactions, `group_id` + 64-byte SHA-256 `evidence`, business rows + ledger | Owning `Worker` (`worker`) | Local InnoDB ACID tx per serial/bucket/sub-span segment (business DML + `pekko_sync_cdc_group_ledger` + `pekko_sync_cdc_ledger_floor FOR SHARE`) | Replaying `MySQLCdcApplyEngine` (`claimNewGroups` savepoint) | `ProtocolConflict` on differing evidence for existing `group_id`; `replay overlaps retired target ledger history` | Dropped commit reply (`08S01` `CommitUnknown`) re-batched on retry: group identity deduplicates safely; NEVER assume a parallel batch is one single DB transaction |
| Journal `J` | `BootstrapJournal.scala`, `TableCdcGraph.scala` | Persisted `BootstrapJournal.Advanced` events; distinct `sequenceNr`, `revision`, `batchSequence`, `deltaAfter` | Owning `TableActor` / `BootstrapRunner` (`worker`) | Pekko Persistence JDBC (`event_journal` InnoDB) with `expected` revision CAS | `TableCdcGraph.materializeRecovered` & `BootstrapJournalProgressVerifier` | `checkpoint_rejected` after revision CAS retries; `bootstrap Journal definition identity changed` | Batches `42` and `43` committing before `41` MUST NOT advance `J` to `43` until `41` commits |
| Table ACK | `TableCdcGraph.scala`, `CaptureTableGraphAccess.scala`, `CaptureConsumerStore.scala` | `journal.persist` -> `acknowledgeTableBatch` (`observed_floor`) -> `afterAck` (`journal_floor`) | Owning `Worker` (`worker`) | State DB tx on `pekko_capture_consumers_v1` with `barrier_status = 'OPEN' FOR SHARE` | `CaptureGarbageCollector` & `CaptureLogPartitionManager` | `consumer Journal observation regressed`, `consumer Journal revision conflict`, `consumer checkpoint beyond L` | `J` committed then Table ACK fails: recovery rebuilds progress strictly from durable `J`, never from stale in-memory state |
| Verified Proof Receipt | `BootstrapJournalProgressVerifier.scala`, `CaptureConsumerStore.scala` | Process-local actor-issued `PersistedProgress` receipt verified in same `REPEATABLE READ` tx against `event_journal ... LIMIT 2 FOR SHARE` and `@@server_uuid, DATABASE()` | Owning `Worker` (`projectBootstrapVerified`) | Single State DB `REPEATABLE READ` tx locking reader head, GC state, consumer row, and `event_journal` tail (`LIMIT 2 FOR SHARE`) | `CaptureAckChainStore`, `CaptureLogPartitionManager`, `CapturePrimaryWalAppender` | `bootstrap Journal receipt capability missing`, `bootstrap Journal database changed`, `bootstrap Journal progress changed`, `verified bootstrap Journal floor conflict` (`journal_floor > observed_floor`) | Process-local receipt cannot be serialized across restarts; missing row, wrong definition hash, or wrong DB UUID MUST fail closed |
| Historical ACK GC | `CaptureAckChainStore.scala` | `checkpointAndReclaimHistoricalAcks` writes monotonic `checkpoint_seq` + digest, clamps to `capture_offsets` floor, retains pinned anchors | Active `CaptureGarbageCollector` (`capture`) | Fenced State DB tx under capture `withGcTransaction` + owner lease check | `CaptureAckChainStore.verifyChain`, `CaptureStartupGuard` | `ACK checkpoint anchor corrupted`, `capture proof references a missing frame` | Must keep `checkpoint_seq`, all `pekko_capture_fences.covered_seq`, all `B_INTENT` `ack` refs, and `D`'s offset anchor |
| `GROUP` GC | `CaptureAckChainStore.scala` | Active `CAPTURE_READY` uses `MIN(safe_floor) - 1` where `BOOTSTRAP` enforces `LEAST(observed_floor, journal_floor)`; `CANCELED` / `CAPTURE_STOPPED` drained via separate branch | Active `CaptureGarbageCollector` (`capture`) | Fenced State DB tx (`reclaimConsumedGroups`) | `CapturedLogReader` | Refuses deletion above `LEAST(observed_floor, journal_floor) - 1`; `releaseTerminalConsumers` skips `CAPTURE_STOPPED` | `observed_floor = 120`, `journal_floor = 80`: `GROUP` frames `80..119` MUST NOT be deleted; stopping subscription draining last batch MUST NOT lose its consumer row |
| Partition GC | `CaptureLogPartitionManager.scala` | `computeGlobalSafeDropCeiling` takes `MIN` across all captures of `checkpoint_seq`, consumer floor (`LEAST(observed_floor, journal_floor)`), and `next_seq - 1`; returns `0L` if any `B_PENDING` or missing checkpoint | Active `CaptureGarbageCollector` (`capture`) | Rescue control/pinned frames to `pekko_capture_log_pinned`, then MySQL `ALTER TABLE ... DROP PARTITION` | `CaptureLogPartitionManager.lookupFrameRow` (`pekko_capture_log` + `pekko_capture_log_pinned`) | Refuses dropping non-`p_<N>` or sentinel `p_max`; returns `0L` fail-closed on `B_PENDING` or un-floored consumer | Slow sibling table across any capture domain or newly registered `B_PENDING` subscription MUST prevent dropping partitions it still needs |
| Target Ledger GC | `GroupLedgerStore.scala`, `CdcTableSessionFactory.scala` | Deletes `pekko_sync_cdc_group_ledger` rows ONLY when BOTH `committed_at < NOW() - ledger_retention_minutes` AND `upper_seq <= pekko_sync_cdc_ledger_floor.applied_seq` | Worker background retention tick (`worker`) | Target DB transactions only (explicitly NOT atomic with State DB `J`/`L`) | `GroupLedgerStore.claimNewGroups` & `guardInterval` | `incomplete target ledger migration`, `replay overlaps retired target ledger history`, `BEFORE DELETE` trigger refusal logged + counted | Advancing State DB `J` while Target DB disconnects during floor publication MUST NEVER be described as cross-DB atomic |

---

## 2. Source ACK & Debezium `D` Protocol (A2.2)

[`SharedMySQLCapture.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala) and [`SharedCaptureCallbackRouter.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala) enforce a strict bounded prefix barrier between Debezium callbacks and `L`:

1. **Bounded Retained Callback Queue (`Pending`)**:
   - Every Debezium `accept(records, handle)` call runs serially under `commandLock`, checks `active()` and `assertOwner()` (verifying the MySQL `GET_LOCK`), and enqueues a `Pending(id, offset, handle, remaining = records.size, bytes, references)` entry.
   - Hard capacity guard: `pending.size < 8` callbacks and cumulative `pending.map(_.bytes).sum <= 32 MiB`. Exceeding either fails the capture attempt immediately rather than exhausting heap.
2. **Single-Callback Fused Fast Path (`singleCoverOpt`)**:
   - When `pending.size == 1 && (pending.head eq callbackEntry)` and the trailing staged `GROUP` batch covers all remaining records (`callback.remaining == stagedHookCount`), `SharedCaptureCallbackRouter.flushFinalStagedGroups` executes `store.appendBatchAndCover(...)`.
   - This fuses `GROUP` inserts, `last_group_seq` update, covering cryptographic `ACK` insert, `pekko_capture_fences.covered_seq` updates, and `pekko_capture_readers` head/frontier advancement into **one** fenced State DB transaction.
   - Immediately after commit, `onCovered(ackSeq)` emits `RAW_ACK_BEGIN`, invokes `handle.markProcessedAndFinished()`, sets `confirmedAckSequence = ackSeq`, dequeues `callbackEntry`, and emits `RAW_ACK_RETURNED`.
3. **Cross-Callback Queue Path (`acknowledgeCoveredCallbacks`)**:
   - When a primary-key update (`DELETE(oldPk) + CREATE(newPk)` with `__debezium.oldkey` / `__debezium.newkey`) spans two adjacent callbacks, Callback 1's `remaining` stays `> 0` until Callback 2 supplies the second half and the paired `pk.d + pk.c` group is appended to `L`.
   - `acknowledgeCoveredCallbacks()` drains strictly from the head: `while (pending.headOption.exists(_.remaining == 0))`. Even if Callback 2 reaches `remaining == 0` first, it **cannot** overtake Callback 1.
4. **Control & DDL Boundaries**:
   - Any `SchemaChangeValue`, `TransactionMetadataValue` (`status == "END"` matching queued control markers), `pekko_capture_control` row, or `TRUNCATE` (`op == "t"`) immediately flushes `stagedGroups` to `L` and clears `routeCache`, guaranteeing that schema versions and `B / K / LOW / HIGH / F` fences bind at exact binlog transaction boundaries.

### 2.1 Mandatory Crash-Point Analysis

| Crash Point | Durable State at Crash | Recovery Trajectory | Forbidden Violation |
| :--- | :--- | :--- | :--- |
| **Crash Point 1**: After `L` commits `GROUP` + `ACK` (`coverSequence` / `appendBatchAndCover`), **before** `handle.markProcessedAndFinished()` | `L` contains the frames and covering `ACK`; Debezium `D` still points to the prior offset | Restarting Capture reads `D`, replays binlog events from the older offset; `L` deduplicates every frame by `(capture_id, source_key)` and verifies identical `digest` | Content mismatch for an existing `source_key` MUST fail closed (`capture occurrence content conflict`), never overwrite |
| **Crash Point 2**: After `handle.markProcessedAndFinished()` (`RAW_ACK_RETURNED`), **before** Debezium JDBC offset flush (`offset-flush-interval-ms = 1000`) | `L` is covered and `confirmedAckSequence` advanced in memory, but persisted `D` in `capture_offsets_*` still lags | Restarting Capture resumes from persisted `D` (older than `L` frontier), re-validates `CaptureStartupGuard` proof chain from `D`'s anchor, and deduplicates overlapping frames in `L` | GC MUST NOT delete the `ACK` anchor corresponding to persisted `D` (`checkpointAndReclaimHistoricalAcks` clamps `anchorSeq` to `dOffsetFloorOpt`), nor may Capture jump ahead to an uncovered offset |

### 2.2 Observing True Persisted `D`

Never infer persisted `D` from `RAW_ACK_RETURNED` or from the `1000 ms` flush interval. To inspect authoritative persisted `D` during verification, open a **separate read-only JDBC connection** to the State DB and query the capture's derived offset table (configured via `pekko.cdc.mysql-cdc.state-jdbc.offset-table`, default `capture_offsets`):

```sql
SELECT id, offset_key, offset_val, record_insert_ts, record_insert_seq
FROM capture_offsets
ORDER BY record_insert_seq DESC
LIMIT 5;
```

Compare `offset_val` (canonicalized via `file`, `pos`, `event`, `row`, `gtids`, `snapshot`) against `pekko_capture_log` (`kind = 'ACK'`) and `pekko_capture_readers.frontier`.

---

## 3. Downstream Commit Contract (`T -> J -> Table ACK`) (A2.3)

[`TableCdcGraph.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala), [`MySQLCdcApplyEngine.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala), [`SubSpanBatchPipeline.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala), and [`GroupLedgerStore.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala) enforce `T < J < Table ACK` without distributed XA:

### 3.1 Write Strategies & Transaction Boundaries

| Strategy | Effective Scope | Transaction Boundary in Target `T` | Replay & Partial-Commit Semantics |
| :--- | :--- | :--- | :--- |
| `serial` (`parallelism = 1`) | Single connection; mandatory fallback for non-integral PKs, PK-update groups (`\|members\| > 1`), or `preserveCrossKeyOrder = true` | One Target InnoDB tx per batch: `beforeTargetWrite` (claim lock) -> `GroupLedgerStore.guardInterval` (`FOR SHARE` on `pekko_sync_cdc_ledger_floor`) -> `claimNewGroups` -> `recordPositions` -> business DML -> `COMMIT` | All-or-nothing per batch; retry after `08S01` (`CommitUnknown`) sees either 0 groups claimed (`Committed`) or all groups already claimed (`AlreadyCommitted`) |
| `bucketed` (`parallelism = 2..16`) | Intra-batch PK-hash partitioning (`applyGroupedBatchAsync`, requires `>= 16` single-member groups & integral PKs) | **One Target InnoDB tx per PK hash bucket** (NOT one tx for the entire batch!). Each bucket opens its own connection, acquires `beforeTargetWrite`, claims its own subset of `pekko_sync_cdc_group_ledger`, applies its DML, and commits independently | Parent waits for **all** bucket futures before returning or throwing (`ApplyParallelismCorrectnessSpec`). On partial failure, already-committed buckets return `AlreadyCommitted` on retry while failed buckets apply cleanly |
| `sub-span` (`parallelism = 2..16`, K8s default `4`) | Cross-batch $K$-way PK-hash lane pipelining (`SubSpanBatchPipeline`) with `pipelineWindow` overlap in `TableCdcGraph` | Each lane executes single-lane runs sequentially; cross-key PK updates (`pk.d + pk.c`) synchronize ONLY their two lanes (`min(a,b), max(a,b)`) via `DualLaneBarrier`. Each underlying segment commits DML + ledger atomically in `T` | On any segment failure, `currentAborted` poisons the stream epoch so subsequent lanes abort without mutating `T`; recovery replays from durable `J` and deduplicates already-committed groups via `GroupLedgerStore` |

### 3.2 Same-Transaction Group Ledger & Coalesced `J` / Table ACK

1. **Optimistic Savepoint Claim (`GroupLedgerStore.claimNewGroups`)**:
   - Attempts a multi-row `INSERT INTO pekko_sync_cdc_group_ledger(group_id, evidence)` behind a JDBC `Savepoint` (zero `SELECT` overhead on the steady-state non-replay path).
   - On duplicate key, rolls back to the savepoint, queries `SELECT group_id, evidence ...`, verifies `evidenceMatches(stored, expected)` (accepting either the 64-byte SHA-256 digest or legacy canonical JSON hashing to it), fails closed with `ProtocolConflict` on any mismatch, and inserts only the remaining `fresh` groups.
2. **Coalesced Journal & Table ACK (`coalesce-ack-batches = 8`)**:
   - `TableCdcGraph.finalizeBatch` commits `J` (`journal.persist(checkpoint) -> revision`), then calls `capture.acknowledgeTableBatch` (updating `pekko_capture_consumers_v1.observed_floor`), then invokes `journal.afterAck` (running `BootstrapJournalProgressVerifier` to advance `journal_floor`).
   - Flush triggers on: (a) the **first** batch after materialization (`first = true`), (b) every `coalesceAckBatches` batches, (c) a **150 ms** one-shot idle timer (`arm()`), or (d) graceful stream completion (`flush()`).
   - Because `T` commits the group ledger atomically on every batch, losing coalesced `J` state on a crash causes safe replay from the last durable `J` checkpoint (`AlreadyCommitted`).

### 3.3 Out-of-Order Commit Hole Walkthrough (Batches `41–43`)

Assume `J` has durably persisted batch `40` (`deltaAfter = seq_40`), and `sub-span` / `pipelineWindow > 1` has batches `41`, `42`, and `43` concurrently in flight in `T`:

1. Batch `42` and batch `43` finish committing their disjoint-PK segments in `T` while batch `41` is still blocked on an InnoDB row lock.
2. `ContiguousFrontierTracker.markCompleted(42)` and `markCompleted(43)` remove nodes `42` and `43` from the in-flight list, leaving `head = 41`; `resolvedBatchSequence` stays at `head.seq - 1 = 40`. Simultaneously, `TableCdcGraph`'s ordered `.mapAsync(effectiveWindow)` stage delivers `(batch, result)` downstream to `.mapAsync(1)(finalizeBatch)` strictly in sequence order (`41`, then `42`, then `43`).
3. Therefore, **`43` is NEVER persisted to `J` and NEVER acknowledged to `L` while `41` is unresolved.**
4. **If the Worker crashes now**:
   - On restart, `TableCdcGraph.materializeRecovered` reads `deltaAfter = seq_40`, `nextBatchSequence = 41` from `J`.
   - Batch `41` is re-read from `L`, claimed in `pekko_sync_cdc_group_ledger`, and committed to `T` (`Committed`).
   - Batches `42` and `43` are re-read from `L`; `GroupLedgerStore.claimNewGroups` finds all their `group_id` receipts with matching SHA-256 `evidence`, skips duplicate DML, and returns `AlreadyCommitted`.
   - Only then does `J` advance through `41 -> 42 -> 43`.

### 3.4 Secondary Unique Key & Collation Restriction

- **Secondary `UNIQUE` indexes**: Hashing solely by primary key breaks `DELETE(id = 1, email = 'a@x')` followed by `INSERT(id = 2, email = 'a@x')` across parallel lanes (`1062 Duplicate entry`). [`CausalitySlotDetector.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/causality/CausalitySlotDetector.scala) extracts canonical tokens for both PK and all non-`NULL` secondary unique tuples (`before` and `after` images), mapping them onto `1024` conflict slots acquired in strictly ascending slot index order (deadlock-free). `bucketed` mode falls back to `serial` when secondary unique keys are present or on PostgreSQL.
- **Non-integral PKs & collations**: Text primary keys can have SQL collation equality (case/accent/trailing-space sensitivity) that differs from JVM string equality. Until routing is collation-aware, `MySQLCdcApplyEngine` enforces `strictOrder = true` (serial execution) whenever any PK column is outside `{TINYINT, SMALLINT, INTEGER, BIGINT}`.
- **Verification rule**: Final-state row hashes alone CANNOT distinguish a clean commit from an illegal transient duplicate write or out-of-order overwrite that happened to converge. Tests MUST assert ledger receipts, `J` monotonicity, and zero constraint violations alongside row-level comparison.

---

## 4. Physical GC Retention Proof & A2.4 Verified-Floor Invariant (A2.4)

[`CaptureGarbageCollector.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CaptureGarbageCollector.scala) executes three reclamation tiers under `entry.reader.withGcTransaction` (holding the active capture owner lease), plus WAL segment reclamation when `pekko-wal` is active.

### 4.1 Exact A2.4 Verified-Floor SQL Guard

In `pekko_capture_consumers_v1`, ordinary Table ACKs advance `observed_floor`, whereas `BootstrapJournalProgressVerifier` advances `journal_floor` **only** inside a `REPEATABLE READ` transaction after verifying the actor-issued `PersistedProgress` receipt against `event_journal ... LIMIT 2 FOR SHARE` (`Zombie-Worker Fence`) and confirming `@@server_uuid` + `DATABASE()` + `definition` hash.

To guarantee that physical deletion can NEVER outrun verified durable `J` state, **all three physical reclamation SQL paths**—[`CaptureAckChainStore.reclaimConsumedGroups`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala), [`CaptureLogPartitionManager.computeGlobalSafeDropCeiling`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala), and [`CapturePrimaryWalAppender.reclaimSegmentsWithReport`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CapturePrimaryWalAppender.scala)—enforce the exact same SQL floor expression:

```sql
CASE
  WHEN c.consumer_kind = 'BOOTSTRAP'
       AND (c.journal_floor > 0 OR COALESCE(g.discovery_status, 'UNKNOWN') = 'COMPLETE')
    THEN LEAST(c.observed_floor, c.journal_floor)
  ELSE c.observed_floor
END
```

### 4.2 Counterexample Re-Calculation (`observed_floor = 120`, `journal_floor = 80`)

Consider a single active `CAPTURE_READY` `BOOTSTRAP` consumer with `discovery_status = 'COMPLETE'`, `observed_floor = 120`, `journal_floor = 80`, `ACK checkpoint_seq = 150`, `next_seq = 201`, and zero `B_PENDING` subscriptions:

| Reclamation Path | Effective Safe Floor (with A2.4 Guard) | Maximum Reclaimable Sequence | Outcome on Frames `80..119` |
| :--- | :--- | :--- | :--- |
| **`GROUP` intra-partition deletion** (`reclaimConsumedGroups`) | `LEAST(120, 80) = 80` | `80 - 1 = 79` (`seq <= 79`) | Frames `80..119` are **strictly retained** until `journal_floor` advances |
| **MySQL `RANGE(seq)` `DROP PARTITION`** (`computeGlobalSafeDropCeiling`) | `min(150, LEAST(120, 80), 200) = 80` | Partitions with `upperExclusive <= 80` | Even under a toy `partitionStep = 100`, partition `p_100` (`[0, 100)`) is **NOT dropped** because `100 > 80`; default production step is `100,000` (`p_100000`) |
| **WAL segment GC** (`reclaimSegmentsWithReport`) | `LEAST(120, 80) = 80` | Sealed WAL segments strictly `< 80` | Segments covering `80..119` are **pinned** until `journal_floor` catches up |

### 4.3 Additional Fail-Closed GC Invariants

1. **Historical `ACK` Chain Folding (`checkpointAndReclaimHistoricalAcks`)**:
   - Retains the latest `retainRecentAcks = 256` `ACK` frames, computes `anchorSeq = min(rawAnchorSeq, dOffsetFloor)` where `dOffsetFloor` resolves current `capture_offsets` rows back to their `ACK` frames in `L`, upserts `pekko_capture_ack_checkpoints_v1` monotonically (`GREATEST`), and pins `checkpoint_seq`, every `pekko_capture_fences.covered_seq`, and every `B_INTENT` `ack` reference before deleting older `ACK` rows.
2. **Control-Frame Rescue Before `DROP PARTITION`**:
   - `archiveControlFramesInWindow` copies `PROFILE`, `SCHEMA`, `SCHEMA_DROP`, `BARRIER`, `B_INTENT`, and pinned `ACK`s from `[lowerInclusive, upperExclusive)` into `pekko_capture_log_pinned` via `INSERT IGNORE` before issuing `ALTER TABLE pekko_capture_log DROP PARTITION p_<upper>`.
   - `computeGlobalSafeDropCeiling` returns `0L` (drops nothing) whenever **any** capture domain lacks a checkpoint anchor, has any `B_PENDING` subscription, or has a `CAPTURE_READY` subscription with no tracked consumer (`COALESCE(..., 0)`).
3. **Cancellation & Stopping Consumers**:
   - `reclaimConsumedGroups` deletes `GROUP` frames for `CANCELED` and `CAPTURE_STOPPED` subscriptions, then calls `releaseTerminalConsumers` **only** for `status = 'CANCELED'` (`CAPTURE_STOPPED` rows are preserved while a Worker finishes draining its final batch).
   - If an orphaned consumer row remains from a past cancelled subscription whose `journal_floor` frame was already reclaimed, `CaptureConsumerStore.registerConsumer` cleans it up only when BOTH the floor frame is gone AND the subscription is no longer `CAPTURE_READY` (`isOrphanedLeftover`).
4. **WAL Segment GC (`pekko-wal` Experimental Backend)**:
   - Tracked separately from MySQL `RANGE(seq)` partitions in [`CapturePrimaryWalAppender.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CapturePrimaryWalAppender.scala).
   - Caught-up cold `CAPTURE_READY` tables (`safe_floor >= latestKnownSeq(subId)`) advance their effective floor to `walTailFloor` so quiet tables do not pin sealed WAL segments created solely for hot tables.
   - Untracked subscriptions (`consumer_cnt == 0`), `B_PENDING` subscriptions, and lagging tables (`safe_floor < latestKnownSeq`) strictly pin WAL segments from their safe floor upward. Exceeding `maxRetainedBytes` logs `laggingBlockers` and NEVER deletes recoverable frames.
5. **Target Ledger Trimming (`GroupLedgerStore`)**:
   - Independent from `L` GC. Runs on Target DB only when both `pekko_sync_cdc_ledger_floor` and `pekko_sync_cdc_ledger_positions` exist (incomplete migration fails closed). Deletes only rows satisfying BOTH `committed_at < cutoff` (`ledger-retention-minutes`) AND `upper_seq <= applied_seq`.

---

## 5. Failure Taxonomy & Handoff Contract (`M01–M09`) (A2.5)

All operator-visible failure codes are closed under [`CdcFailure.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcFailure.scala) and [`ExecutionFailure.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala).

### 5.1 Recovery Mode Classification

- **Automatic Recovery (`retryable = true`)**: `commit_outcome_unknown`, `progress_outcome_unknown`, `transient_infrastructure`, `capture_not_ready`, `admission_busy`, `local_release_unconfirmed`, `execution_interrupted`, `checkpoint_rejected`, `unclassified_failure` (bounded by `maxTransientRetries` / `BootstrapRunner.recoveryBudget`, then escalates to `PAUSED` with `automatic_recovery_exhausted` while preserving `lastReason`).
- **Fail-Closed Pause (`retryable = false`, Operator Intervention Required)**: `protocol_conflict`, `schema_incompatible`, `target_owner_conflict`, `subscription_log_quota_exceeded`, `capture_subscription_resync_required`, `automatic_recovery_exhausted`.

### 5.2 Scenario Handoff Matrix (`M01–M09`)

| Case | Fault / Lifecycle Cut Point | Last Trusted Durable Progress | Next Read Cursor on Recovery | Retry / Handoff Owner | Recovery Class & Rejection / Failure Codes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **M01** | Request submission, `B` admission (`B_PENDING -> CAPTURE_READY`), duplicate/conflict, cancel, resync | `pekko_cdc_tasks_v1` row + `pekko_capture_subscriptions` (`B_PENDING` or `CAPTURE_READY` with `b_seq`) | Re-emit idempotent `SUBSCRIBE` if `B_PENDING`; resume at `b_seq` once `CAPTURE_READY` | Capture reconciler (`B` marker) + `BootstrapRunner` (time-bounded backoff for `capture_not_ready`) | Auto-retry (`capture_not_ready`); fail-closed (`CONFLICT`, `INVALID_DEFINITION`, `BLOCKED_SCHEMA`); stale generation rejected (`subscription request conflict`) |
| **M02** | Initial snapshot across Fast Parallel (`fast-snapshot=true`), Window (`LOW/HIGH`), and Empty (`directEmptyCutover`), plus `(B, F]` replay & activation | `BootstrapProgress` in `J` (`planned`, `upper`, `completionRoot`, `window`/`manifest`/`appliedPage`, `fence`, `deltaAfter`) + `pekko_bootstrap_targets` | Fast parallel resets baseline cleanly if interrupted mid-plan before `completionRoot`; Window resumes from sealed `FINAL` page or abandons unsealed window (`attempt + 1`); Replay resumes from `deltaAfter` up to `F` | `BootstrapRunner` under per-table `GET_LOCK` | Auto-retry (`execution_interrupted`, `transient_infrastructure`, `admission_busy`, `FENCE_RESEND` every `2s`); fail-closed (`target_owner_conflict`, missing/altered chunk plan) |
| **M03** | Capture crash after `L` cover before Debezium ACK, OR after Debezium ACK before `D` JDBC flush | Persisted `D` in `capture_offsets_*` + immutable `ACK` chain in `L` / `pekko_capture_log_pinned` | Debezium restarts from persisted `D`; `L` deduplicates covered prefix by `source_key` + `digest` | Active `SharedMySQLCapture` + `CaptureStartupGuard` | Auto-recovery via standby Capture; fail-closed on `capture occurrence content conflict`, `actual D ACK offset conflict`, or missing `D` anchor |
| **M04** | Capture pod `SIGKILL` / rolling failover / lease loss / stale owner fencing | `pekko_cdc_capture_owner_v1` (`owner_epoch`, `state`) + `L` committed `ACK` frontier + `D` | Successor Capture acquires higher `owner_epoch` + `GET_LOCK`, validates `CaptureStartupGuard`, restarts Debezium from `D` | Standby `LocalCaptureDomains` (`capture`) | Auto-handoff (seconds: lease acquire + startup GC + Debezium connect); fail-closed pause on unconfirmed release (`local_release_unconfirmed`) |
| **M05** | Target `T` drop mid-commit (`SQLState 08S01`) or partial bucket failure in `bucketed`/`sub-span` | `pekko_sync_cdc_group_ledger` rows committed atomically with business DML in `T` + last durable `J` | Re-read `L` from `J.deltaAfter`; `GroupLedgerStore.claimNewGroups` skips already-committed groups (`AlreadyCommitted`) and applies missing buckets/groups | `TableActor` exponential backoff (`AutoRetryTimerKey`) | Auto-retry (`commit_outcome_unknown`, `transient_infrastructure`); fail-closed (`protocol_conflict` if same `group_id` has different `evidence`, `replay overlaps retired target ledger history`) |
| **M06** | Crash between `T` commit, coalesced `J` persist, Table ACK (`observed_floor`), and `afterAck` (`journal_floor` verification) | Durable `T` ledger + durable `J` (`event_journal` `sequence_number` / `deltaAfter`) | `TableCdcGraph.materializeRecovered` resumes strictly from durable `J.deltaAfter` (never in-memory cursor); `T` ledger deduplicates replayed coalesced tail | Rebalanced/restarted `TableActor` (`worker`) | Auto-retry (`progress_outcome_unknown`, `checkpoint_rejected`); fail-closed (`bootstrap Journal progress changed` / zombie-worker `LIMIT 2 FOR SHARE` rejection) |
| **M07** | Parallel `sub-span` (`K=4`) / `bucketed` out-of-order completion (`41–43` hole) or secondary unique-key conflict | `ContiguousFrontierTracker` holds `resolvedBatchSequence = 40`; `J` remains at `40` until `41` commits | Re-read from `40`; `41` applies (`Committed`), `42–43` deduplicate (`AlreadyCommitted`); `CausalitySlotDetector` serializes `PK ∪ UK` conflicts | `SubSpanBatchPipeline` (epoch poison on error) + `TableActor` retry | Auto-retry on transient/deadlock; fail-closed (`protocol_conflict` / `schema_incompatible`) |
| **M08** | Shared-log `L` GC (`ACK` fold, `DROP PARTITION`, `GROUP` delete), WAL segment GC, and Target ledger trim racing slow/bootstrapping/restarting consumers | `pekko_capture_ack_checkpoints_v1`, `pekko_capture_consumers_v1` (`LEAST(observed_floor, journal_floor)`), `pekko_capture_gc_pins_v1`, `pekko_sync_cdc_ledger_floor` | Any surviving consumer reads from `J.deltaAfter >= safeFloor` (never reclaimed); control frames remain in `pekko_capture_log_pinned` | `CaptureGarbageCollector` (`capture`) & ledger retention tick (`worker`) | Fail-closed (`capture proof references a missing frame`, `capture_subscription_resync_required`, `subscription_log_quota_exceeded` single-table circuit breaker) |
| **M09** | Worker pod `SIGKILL` / rebalance / 3-minute idle passivation & cold-wake push | Durable `J` (`event_journal`) + `pekko_cdc_tasks_v1` + `pekko_capture_consumers_v1` | Surviving Worker re-materializes `TableActor` from `J.deltaAfter` (using pre-seeded `initialPushed` if contiguous with `deltaAfter`, else durable pull from `L`) | Pekko Cluster Sharding + `ShardedTaskActivator` + Artery push wake (`autoRecoverOnPush`) | Auto-recovery (no separate Worker `TaskLease`; `GET_LOCK` protects bootstrap steps; `LIMIT 2 FOR SHARE` fences zombie journal projection) |

### 5.3 Generation Isolation & `source-fence-v2 = false` Restriction

1. **Strict Generation Isolation**: Every `BootstrapRunner` and `BootstrapJournalProgressVerifier` binds `boundDefinition` (which includes `capture`, `lineage`, `database`, `table`, `generation`, `target`, `schema`). A stale generation's `TableActor`, `PersistedProgress` receipt, or late callback can NEVER acknowledge, verify, or overwrite a newer generation's state (`bootstrap Journal definition identity changed` / `subscription request conflict`).
2. **Explicit Limit When `source-fence-v2 = false` (K8s Template Default)**:
   - Both [`application-cdc-runtime.conf`](../../support/deploy/kubernetes/cdc-runtime/application-cdc-runtime.conf) and [`application-cdc-worker.conf`](../../support/deploy/kubernetes/cdc-runtime/application-cdc-worker.conf) currently ship with `source-fence-v2 = false`.
   - Under `source-fence-v2 = false`, the separate `source-observer-username` (`PROCESS` / `innodb_trx` drain verification on Source DB) is **not enforced**. Therefore, v0.9 **MUST NOT claim v2 source-side observer fencing or cross-partition split-brain immunity on the Source DB** until `source-fence-v2 = true` with a dedicated observer account is explicitly enabled and verified on a multi-node cluster.
