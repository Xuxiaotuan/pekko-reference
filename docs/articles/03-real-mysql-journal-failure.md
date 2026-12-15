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

[`CaptureConsumerStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala) closes this hole without contending on the hot `pekko_capture_readers` writer row: it acquires a shared lock on `pekko_capture_gc_state_v1 FOR SHARE` plus a row lock on its own `consumer_id FOR UPDATE`, and invokes [`BootstrapJournalProgressVerifier.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala) (`SELECT ... FROM event_journal WHERE persistence_id=? AND sequence_number>=? ORDER BY sequence_number LIMIT 2 FOR SHARE`) inside the **same `REPEATABLE READ` State DB transaction** to verify both that `sequence_nr = r` exists undeleted and that `!r.next()` holds. Meanwhile, [`BootstrapJournal.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala) configures `RetentionCriteria.snapshotEvery(numberOfEvents = 100, keepNSnapshots = 2).withDeleteEventsOnSnapshot`, bounding cold-wake recovery replay to `<= 100` events (`O(1)`) while keeping the latest `100..200` events intact for the `LIMIT 2 FOR SHARE` zombie fence. For zero-append-bloat deployments, setting `pekko.cdc.journal.backend = "durable-state"` routes `BootstrapJournal.durableState` directly into [`DurableStateBootstrapJournal.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/DurableStateBootstrapJournal.scala) (`asBootstrapJournal`, one versioned row per table in `durable_state` with native single-row `revision` CAS, [`MonotonicRevisionFence.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/MonotonicRevisionFence.scala), and lazy `legacyLoader` dual-read migration). When `pekko-wal` is primary, `MySQLCaptureStore.verificationCut` and `CapturePrimaryWalAppender.reclaimSegments` extend both same-cut XOR verification and floor-fenced GC seamlessly over WAL segments.

### 2.3 Real Kubernetes Lifecycle Edge Cases: `Resync` Generation Races & Journal Schema Evolution
Long-lived production operation surfaced two additional state-machine invariants:
1. **`Resync` Atomic Generation Handoff (`g1` -> `g2`)**: Triggering `POST /api/v1/cdc-tasks/{id}/resync` awaits confirmation of `oldRef.ask(Stop)` before dispatching replacement generation `g2`, records `replaces_task_id = g1` in `pekko_cdc_tasks_v1`, reconciles `CANCELED` unsubscriptions strictly **before** `RUNNING` admissions, and atomically wipes and transfers `pekko_bootstrap_targets` ownership from `g1` to `g2` under `target_key FOR UPDATE` inside [`BootstrapTarget.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala).
2. **`EventSourcedBehavior` Package Migration Is a Storage-Compatibility Boundary**: Refactoring packages across modules (`cdc.bootstrap.BootstrapJournal` -> `cdc.journal.BootstrapJournal`) breaks replay if historical `event_journal` rows retain legacy manifests. [`BootstrapProtocol.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapProtocol.scala) persists the writer's `manifest` on every progress row, and [`BootstrapJournalProgressVerifier.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala) reads `event_ser_manifest` back so a row it cannot decode is rejected instead of silently misread. The `JacksonMigration` bridge that used to translate pre-split manifests was retired in `0d73b61`; journals written before the `common/capture/worker` split must therefore be drained before upgrading. That is a stated constraint, not an automatic migration, and it is cheaper to honour than to debug a half-decoded journal.

---

## 3. $O(1)$ Rolling Partition Reclamation & Multi-Tier Online Purge

A resident CDC cluster running for months appends tens of millions of frames across State DB and Target DB. Deleting millions of InnoDB rows solely via `DELETE` doubles write IOPS and fragments B+Tree extents. Pekko CDC combines **Tier-0 `RANGE (seq)` $O(1)$ `DROP PARTITION` reclamation** with three fine-grained watermarks:

### 3.0 Tier 0: Rolling `RANGE (seq)` Partitioning & `pekko_capture_log_pinned` Control Rescue
Because `pekko_capture_log.seq` is strictly monotonic, [`CaptureLogPartitionManager.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogPartitionManager.scala) partitions `pekko_capture_log` by `RANGE (seq)` (`100,000` sequences per partition plus an always-empty tail sentinel `p_max` pre-split via zero-copy `REORGANIZE PARTITION p_max`). Prior to dropping a sealed partition below `globalSafeCeiling`, the manager executes a pure server-side **`INSERT IGNORE INTO pekko_capture_log_pinned SELECT ... WHERE kind IN ('PROFILE','SCHEMA','SCHEMA_DROP','BARRIER','B_INTENT','CANCEL')`** and `SUM(OCTET_LENGTH(...))` (pulling **zero `LONGTEXT` bytes into JVM heap**) before issuing **`ALTER TABLE pekko_capture_log DROP PARTITION p_bound`**.

### 3.4 Online Checksum Diagnostics (`LiveXorHashVerifier`)
The `POST /api/v1/cdc-tasks/{id}/verify` endpoint reads each table in a separate repeatable-read transaction and returns row counts and 128-bit XOR digests. The response sets `status` to `evidence_incomplete`, `reason` to `SAME_CUT_NOT_ESTABLISHED`, and `consistent` to `null`. A same-cut comparison requires a source read view tied to a log position, retained full-image changes through the comparison point, and a target snapshot tied to that same point. The digest algebra is covered by a fixture with known boundaries. [JDBC scans](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/LiveXorHashVerifier.scala) · [XOR digest algebra](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/CdcXorHash128.scala)

> **Known defect found while measuring (2026-12-09)**: reclaiming `L` and then re-subscribing the same table can
> fail permanently. When a `pekko_capture_consumers_v1` row still points at frames that partition GC has already
> dropped, the capture answers `capture proof references a missing frame` and silently defers the subscription, so
> `capture_readiness` stays `UNKNOWN` and the worker never wakes the task. 68 of 82 consumer rows were in this state
> after a run of experiments. The current workaround is a targeted delete:
>
> ```sql
> DELETE c FROM pekko_capture_consumers_v1 c
> LEFT JOIN pekko_capture_log l ON l.capture_id = c.capture_id AND l.seq = c.journal_floor
> WHERE l.seq IS NULL;
> ```
>
> Also worth knowing operationally: restarting only the worker deployment deadlocks the cluster singleton (the
> successor keeps addressing the dead node), so capture must be restarted together with it. Both issues are listed
> in the paper's limitations (§9) and in `support/benchmark/live/chaos/README.md`.

### 3.1 Tier 1: Per-Subscription `GROUP` Frame Reclamation
If `pekko_capture_log` used a single global minimum watermark across all tables, one paused table would block GC for 999 healthy tables. Instead, [`CaptureAckChainStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala) (`reclaimConsumedGroups`) deletes `GROUP` frames **independently per `subscription_id`** up to `MIN(c.observed_floor) - 1`, and immediately purges orphaned `GROUP` frames of `CANCELED` or `CAPTURE_STOPPED` (quota-evicted) subscriptions in bounded 500-row chunks.

### 3.2 Tier 2: Monotonic `ACK` Checkpoint Anchor Folding
Startup admission (`CaptureStartupGuard`) verifies a cryptographic parent-linked chain of `ACK` frames proving that Debezium's current offset `D` is covered in `L`. Walking an unbroken chain from `seq = 1` would degrade startup from milliseconds to minutes over months of uptime, and would prevent deleting old `ACK` rows.

`checkpointAndReclaimHistoricalAcks` ([`CaptureAckChainStore.scala`](../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala)) retains the most recent `256` `ACK` frames, seals the oldest of those (`anchorSeq`, `anchorDigest`) into `pekko_capture_ack_checkpoints_v1` using a monotonic `GREATEST(checkpoint_seq, ...)` upsert, pins any `ACK` still referenced by an active `pekko_capture_fences.covered_seq`, and reclaims all older historical `ACK` rows—keeping startup verification strictly `O(1)` (`<= 256` frames).

### 3.3 Tier 3: Physical InnoDB Tablespace Reclamation & Target Ledger Sliding Purge
- **State DB Fragmentation Reclaimer**: Deleting millions of InnoDB rows frees pages internally (`DATA_FREE`) without shrinking `.ibd` files on disk when large `LONGTEXT` blobs fragment extents. Every 10 minutes, `CdcCaptureRuntime` invokes [`CaptureLogPhysicalReclaimer.scala`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/gc/CaptureLogPhysicalReclaimer.scala): when `DATA_FREE >= 32 MiB` and fragmentation ratio `>= 25%`, it runs online `ALTER TABLE pekko_capture_log ENGINE=InnoDB` (`INPLACE` rebuild in MySQL 8.0) to return disk blocks to the OS.
- **Target Ledger Sliding-Window Purge**: When `ledger-retention-minutes > 0` (e.g., `60` minutes), [`GroupLedgerStore.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala) (`trimExpiredGroupLedger`) deletes expired `pekko_sync_cdc_group_ledger` entries (`committed_at < cutoff` and `LIMIT 500`) throttled to at most once every 30 seconds per target table—keeping target storage flat over multi-year resident operation.

### 3.4 Two silent liveness defects found while decomposing snapshot latency (2026-12-10)

Both of these had the same signature: **no error, no log line, and a task that never moves**. They matter more than
any of the crash paths above, because a crash is visible and a stranded task is not.

| Defect | Mechanism | Fix |
| :--- | :--- | :--- |
| **Dispatch gave up after 60 attempts** | The retry guard was `attempt < 60`; the 61st attempt fell through to `case _ => ()`, ending the only retry chain. A task observed in `QUEUED` for over ten minutes while its five siblings finished in nine seconds. | Retry is unbounded (`1 s`, then `5 s`), with a `WARN` every 30 attempts carrying `phase` / `readiness`. Present in **both** the capture and the worker dispatcher — fixing one alone changes nothing, because the capture serves the task API. |
| **Readiness gate was circular** | A `QUEUED` task required `captureReadiness == READY`. That column is written once at submit and only refreshed by the task's *own* capture subscription, which cannot exist until the task starts. A task submitted while the capture was briefly `CAPTURE_STOPPED` could therefore never start. Proven on the cluster: the task's stored readiness stayed `CAPTURE_STOPPED` while `/api/v1/cdc-captures` reported `ADMISSION_READY / HEALTHY`. | The worker also consults the capture state it observes live; the capture no longer gates queueing on the stored snapshot. The failure is now bounded and visible: the worker's 90 s admission wait fails closed into `PAUSED` with a reason. |

Three rounds of the same benchmark pin this down, and the attribution is not flattering to the snapshot:

| Image | `rows_complete` median | bootstrap-internal median | `B_READY` median |
| :--- | ---: | ---: | ---: |
| before (`bench-101`) | `10.87 s` | `1.75 s` | `90 ms` |
| wave-aligned + fixed 5 s backoff (`bench-104`) | `7.78 s` | `8.03 s` | `6,170 ms` |
| wave-aligned + increasing backoff (`bench-105`) | **`7.14 s`** | `7.06 s` | `5,388 ms` |

The `-34%` end-to-end gain comes entirely from the `6 ~ 11 s` between accepting a task and its first bootstrap step
disappearing; `CHUNKS_DONE` is `~1 s` in all three rounds. Bootstrap-internal time got *worse*, because `B_READY` now
waits for the subscription row to become visible. **This traded a `6 ~ 11 s` silent stall for a `~5 s` visible wait;
it did not make the snapshot faster.** Quote the ratio as time-to-first-stream, never as scan throughput.

A third, non-liveness finding belongs here too: the snapshot phase that actually varies is chunk execution, and the
variation is **wave quantisation**, not throughput. `128,000` rows at `10,000` rows/chunk is 13 chunks; with four
chunks in flight that is four waves, the last carrying a single 8,000-row chunk. Measured `CHUNKS_DONE` ranged
`954 .. 3,393 ms` on identical row counts. The planner now rounds the chunk count down to a whole number of waves
(`13 -> 12`, four waves -> three) and widens the chunks to keep full coverage — see
`BootstrapSnapshot.alignedChunkStep` and its 7 unit tests.

### 3.5 A third silent defect: one wedged reconcile tick can stop the control plane for good (2026-12-10)

The two defects above are on the worker side. This one is on the **capture** side, and its blast radius is larger:
**it is the only producer of capture-side subscriptions.**

`CaptureSubscriptionReconciler.scheduleReconcile` coalesced ticks with a bare set:

```scala
if (reconcileBusy.add(id)) { try reconcileSubscriptions(entry) finally reconcileBusy.remove(id) }
```

That is correct only if a tick always returns. It runs on the domain heartbeat, so one tick blocked on a JDBC call
or a reader handshake keeps the flag set and **every later tick is dropped without a log line**: no error, no
warning, new tables sit in `QUEUED`, and the worker retries `CAPTURE_SUBSCRIPTION_NOT_READY` (`250 ms -> 8 s`) until
its budget runs out and parks the table in `PAUSED`.

The cluster evidence was decisive: `dyn_h1` got its subscription, `dyn_h2` and `dyn_h3` were submitted seconds
later and never did, **neither capture pod logged a single line for fifteen minutes**, and only a restart resumed
reconciliation. The fixed image then captured the real duration of that stall:

```text
CDC capture reconcile coalesced capture=primary runningForMs=25469 droppedSoFar=51
```

**One tick ran for 25.5 seconds.** It never crashed; it simply did not return.

The fix is `ReconcileGate`, which answers one question - how long has this tick been running - with
`Admit` / `Coalesced(ms)` / `Stuck(ms)`. Past `30 s` it **still allows only one tick**, but warns
"ticks are being dropped until it returns; subscriptions stay QUEUED" every fifth occurrence, and on every
occurrence once the tick is `>= 300 s` old.

**My first version of this fix was wrong, and worse.** It returned `TakeOver` and started a *second*
`reconcileSubscriptions` beside the wedged one, on the reasoning that a stuck tick should not stop the control
plane. Each takeover opened another control-database connection, the master pool is `maxPoolSize = 3`, and once it
was exhausted **every API request that touched the store blocked forever** - the public API accepted TCP
connections and answered nothing, including the in-memory read routes and `/health`. Reverted. Seven unit tests now
pin the property that actually matters:

```scala
decision shouldBe ReconcileGate.Stuck(DeadlineMillis)
decision should not be Admit   // a second tick is what exhausted the pool
```

**Writing the tests first paid twice.** `ConcurrentHashMap[String, Long]` unboxes `putIfAbsent`'s `null` into `0L`,
so the *first* tick of a capture looked like one that had started at epoch 0 and was reported stuck immediately;
seven tests went red together. The value type is now the boxed `java.lang.Long`, with a comment saying why.

**One unfixed defect has to be recorded alongside.** Removing the takeover only returned the fault to "silent, but
now warnable"; it did not make the tick faster. The real fix is inside the tick - a statement timeout on every JDBC
call, and a bounded permit for connection acquisition - and it is not done. The same run also showed that the
control plane is not isolated: while the state database was restarting (`Uptime = 13 s`), the public API answered
nothing for two minutes while `ready` reported `2`, i.e. **the readiness probe cannot see that the API is down**,
so Kubernetes keeps routing to it. All three causes (no deadline on the read path, the API sharing the reconciler's
small pool, `/ready` never hitting a real route) are registered and unfixed.
