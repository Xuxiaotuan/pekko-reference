# Changelog

All notable architectural milestones and releases of **Pekko CDC** are documented in this file.

## [Unreleased] — 2026-12-10

Two liveness defects found by running the same benchmark repeatedly — plus two more found while decomposing the
snapshot latency into phases — and the instrumentation that made them visible. Every change here was reproduced on
the cluster before and after.

### Added — snapshot latency is now decomposeable
- **`SnapshotTimeline` + `SNAPSHOT_MARK` / `SNAPSHOT_TIMELINE` events.** Every phase of an initialization
  (`ACCEPTED -> SUBMITTED -> REGISTERED -> B_READY -> PLAN_START -> PLAN_DONE -> CHUNKS_DONE -> F_READY -> STREAMING`)
  is timestamped in epoch milliseconds, which is what makes the marks joinable across pods: the task API is served by
  the capture pods while the table entity lives on a worker pod, so a `nanoTime` delta cannot cross that boundary.
  `support/benchmark/live/p10i_timelines.py` joins the marks by task id and reports per-phase median/range.
- **The measurement this enables, on `bench-101`** (6 initializations, 128,000 rows each): end-to-end
  `8.0 ~ 16.0 s`, bootstrap-internal `1.48 ~ 4.45 s`. Inside bootstrap: `B_READY` `90 ms`, planning `34 ms`
  (of which pure slicing `8 ms`), **chunk execution `1,042 ms` median `[954 .. 3,393]`**, fence/replay/activate
  `498 ms`. Two corrections follow: the snapshot ratio in the paper is a **time-to-first-stream** number, not a
  scan-throughput number; and the long-standing `planChunks` discrepancy (`34.95` vs `63.77 ms`) was cold JDBC, not
  a slower planner.

### Fixed — two silent liveness defects (no error, no log line, task never moves)
- **Dispatch gave up after 60 attempts.** `dispatchWakeWhenReady` (capture) and `dispatchWhenCaptureReady` (worker)
  guarded retries with `attempt < 60` and fell through to `case _ => ()`, ending the only retry chain. A task was
  observed in `QUEUED` for more than ten minutes while its five siblings finished in nine seconds. Retry is now
  unbounded (`1 s`, then `5 s`) and warns every 30 attempts with `phase` / `readiness`. Both sites had to change:
  the capture serves the task API, so fixing the worker alone has no effect.
- **The readiness gate was circular.** A `QUEUED` task required the *stored* `captureReadiness` to be `READY`, but
  that column is written once at submit and only refreshed by the task's own capture subscription, which cannot
  exist until the task starts. A task submitted while the capture was briefly `CAPTURE_STOPPED` could never start
  (observed: stored readiness `CAPTURE_STOPPED` while `/api/v1/cdc-captures` reported `ADMISSION_READY / HEALTHY`).
  The worker now also consults the capture state it observes live, and the capture no longer gates queueing on that
  snapshot. The failure is bounded and visible instead: the worker's 90 s admission wait fails closed into `PAUSED`
  with a reason.

### Changed — chunk planning is aligned to execution waves
- **`BootstrapSnapshot.alignedChunkStep`.** 128,000 rows at 10,000 rows/chunk is 13 chunks; with four chunks in
  flight that is four waves, the last carrying a single 8,000-row chunk — pure tail. Measured `CHUNKS_DONE` varied
  `954 .. 3,393 ms` on identical row counts, and the variation was the wave count, not throughput. The planner now
  rounds the chunk count down to a whole number of waves (`13 -> 12`) and widens the chunks to keep full coverage,
  so every run executes three full waves. Covered by 7 unit tests (`BootstrapSnapshotChunkAlignmentSpec`).

### Fixed — fence resend and claim adoption
- **A snapshot that finished could sit in `SCANNING` forever, silently.** `BootstrapRunner` wrote the `F` fence
  control frame exactly once. If that write raced a capture restart (or the frame was collected before capture read
  it), `scheduledScan` answered `false` on every tick while the fence row existed but was not `covered`, and the
  kernel retried with a 50–250 ms backoff and **no log line at all** — all 13 windows completed, the target held
  every row, the phase never advanced. Badly: 2 of 3 runs failed. The fence is now re-sent at most once every 2 s
  (`FenceResendIntervalMillis`, idempotent on both halves: `registerFence` returns the existing row and
  `writeControl` inserts on a stable key), each resend emits `FENCE_RESEND`, and `CdcBootstrapKernel` warns roughly
  every 10 s when a step reports `didWork = false` (`phase`, `window`, `lower == upper`). After the fix: `5/5` runs
  reached `STREAMING` (`8.4 ~ 10.8 s`).
- **A cancelled initialisation no longer wedges its target table.** The claim in `pekko_bootstrap_targets` is written
  *before* the first snapshot page lands and the cluster cancel path (`BootstrapRunLoop.stepAsync`, driven by
  `TableActor`) never reaches `BootstrapRunner.cancelStep`, so the row outlived every cancelled task. Re-creating the
  target table and re-submitting the same table name then failed with `target_owner_conflict` ("target already
  belongs to another initialization") even though there was nothing left to protect — the P10 campaign only kept
  running because each repetition used a unique `_rN` table name. A claim is now only binding while its target holds
  rows: `BootstrapTarget.adoptClaim` takes the row over when the target is empty (updating `bootstrap_id` and
  logging `reason=empty-target`), and a populated target still requires an explicit `replacesTaskId`.
  `releaseOwnership()` is scoped the same way, so releasing a populated target cannot leave it ownerless.
  A/B on one script and one table name (`support/benchmark/live/p10f_claim_adopt.py`): `bench-95` ends in `PAUSED`
  with `target_owner_conflict`; `bench-96` reaches `STREAMING` with the row now owned by the new task.

### Measured
- **`p10f_claim_adopt.py`** is the regression script for the second defect: create and seed a table, bootstrap it,
  cancel it, drop and re-create *only the target*, then submit the same name again. It fails closed with an explicit
  `FAIL` line instead of hanging, which is what makes the before/after comparison legible. Result on one script and
  one table name: `bench-95` `FAIL` (`target_owner_conflict`), `bench-96` / `bench-97` `PASS` (the claim is adopted).
- **Flink's snapshot parallelism is now measured, not assumed.** `p10g` runs `parallelism = 1 / 2 / 4` three times
  each (128,000 rows, fresh table and `server-id` range per run): `24.788 s` `[24.672 .. 25.001]`,
  `16.667 s` `[16.623 .. 21.778]`, `12.835 s` `[12.403 .. 14.572]`. Pekko's own snapshot over six runs
  (`bench-96` / `bench-97`) is `8.706 s` `[7.493 .. 11.746]`. At `parallelism=4` that is **`1.47x` on the median**,
  not the `1.16x` the paper used to quote — and because the slowest Pekko sample (`11.746 s`) against the fastest
  Flink `p4` sample (`12.403 s`) is only `1.06x`, the paper now states the interval instead of a point.
- **The Pekko snapshot ratio is `2.85x ~ 3.17x` depending on the round, and that spread is Pekko's.** Flink's
  `parallelism=1` number moved `25.23` -> `24.788 s` (`1.3%`) between rounds while Pekko's six samples span
  `7.493 ~ 11.746 s` (`57%`), so the ratio should be read as "about 3x", never to two decimals.

### Measured — the first post-fix A/B, and what it did not fix
- **`bench-104` (wave-aligned planning + dispatch/readiness fixes), 6/6 completed.** `rows_complete` median
  `7.78 s [7.49 .. 12.66]` versus `10.87 s [7.50 .. 15.28]` on `bench-101`. **Wave alignment only trims the tail,
  as designed:** `CHUNKS_DONE` median stayed `1,042 -> 1,043 ms` while its maximum fell `3,393 -> 1,850 ms` (`-45%`).
- **The same round made `B_READY` the bottleneck (`90 -> 6,170 ms` median), and that was my regression.** The new
  time-budgeted recovery used a fixed 5 s backoff, so one transient `CAPTURE_SUBSCRIPTION_NOT_READY` cost the full
  step. Replaced with an increasing schedule (`250 ms -> 500 ms -> 1 s -> 2 s -> 4 s -> 8 s`, ~24 s window, budget 8,
  4 unit tests). **Its effect was not measured.**

### Measured — the increasing schedule, and what actually got faster
- **`bench-105` (wave-aligned planning + increasing backoff), 6/6 completed:** `rows_complete` median
  `7.14 s [6.72 .. 11.13]`, `to_streaming` median `7.66 s [7.24 .. 11.64]` — down from `10.87 s` / `11.48 s`
  before this work (`-34%`) and from `7.78 s` / `8.63 s` with the fixed 5 s step.
- **The gain is not in the snapshot, and saying otherwise would be wrong.** `CHUNKS_DONE` stayed ~`1 s` in all
  three rounds. What disappeared is the `6 ~ 11 s` between accepting a task and its first bootstrap step
  (the 60-attempt give-up plus the readiness self-lock). Bootstrap-internal time actually got **worse**
  (`1.75 -> 7.06 s`) and its bottleneck moved to `B_READY` (`5,388 ms` median), which is almost entirely the
  `CAPTURE_SUBSCRIPTION_NOT_READY` retries. Net: a `6 ~ 11 s` silent stall became a `~5 s` visible wait.
- **`CHUNKS_DONE` minimum of `87 ms` is an outlier**, seen in every round: a chunk that is tiny or reused from
  an already-completed split. It must not be read as a normal per-chunk cost.

### Measured — poison-DDL blast radius, three repetitions (Flink side)
- **Data flow is not fate-shared; job health is.** Six pipelines in one job graph, `region` failover,
  `ALTER TABLE p9_p1 DROP COLUMN payload` with the mirror still declaring `payload NOT NULL`. All three
  repetitions: the poisoned table's mirror froze at `204` rows, the five healthy tables advanced `+311 ~ +315`
  rows over the 80 s window (`+7 ~ +8` per table per 10 s) with **no plateau**, and the exception count was `10`
  every time (`Column 'payload' cannot be null`, then `Writing records to JDBC failed`).
- **Two job-health shapes, not one.** `1/3` stayed `RESTARTING` after the first failure; `2/3` flapped
  `RUNNING <-> RESTARTING` (`+40 s` down, `+50 s` recovered, `+60 s` down again). So the correct statement is
  "zero fate sharing in the data plane, continuous flapping in the control plane" — not "isolation", and not
  "fate sharing".
- Records: `docs/zh/research/2026-12-10-p9-poison-3reps.md`, raw logs under
  `support/benchmark/live/p9/results/poison-3reps/`.

### Fixed — cold start parked in `PAUSED / checkpoint_rejected` (self-inflicted regression)
- New tables could land in `PAUSED / checkpoint_rejected`: `1/6` healthy when six were submitted at once, and
  one-at-a-time registration failed too, so it was not a concurrency problem.
- Diagnosed by adding observation instead of guessing: `checkpoint_rejected` is only raised after nine rejected
  journal writes, and a write is valid only if a conjunction of eight predicates holds, so the error could not
  say which. `BootstrapJournalWriteRejections` now names the failing predicate and warns once per reason per
  process. One reproduction gave the answer: `reason=recovery_attempts_out_of_range expectedRevision=4
  actualRevision=4` - `expected == actual`, so it was **not** a revision race.
- Root cause: **two independently edited limits.** This round raised the `capture_not_ready` recovery budget
  from `3` to `8` while the journal's write validation still capped `recoveryAttempts` at the literal `3`. After
  the fourth attempt every write for that table was invalid, so no phase could advance and nine retries ended
  in `PAUSED`. It presented as a mysterious cold-start bug; it was my own regression.
- Fix: a single shared constant `BootstrapPhases.MaxRecoveryAttempts`, referenced by the validation, the
  diagnostic classifier and the runner's budget, plus tests that the budget can never exceed the ceiling and
  that a legal eighth attempt is not reported as a rejection.
- Cluster verification, same reproduction (six 2,000-row tables at once): `1/6` -> **`5/6`** healthy,
  `checkpoint_rejected` from 5 tables to 0, journal rejections from some to 0.
- **The remaining table had the same disease, one layer down.** `cq_3`'s `failureDetail` was
  `bootstrap active session budget exhausted; leave request in durable scheduler`: the limiter is
  `snapshotSteps + tailSteps = 4`, so the fifth and sixth tables of a six-table batch could not reserve a slot.
  The message says the request should wait in the durable scheduler, but it matched no known fragment, so it
  classified as `unclassified_failure` - not retryable - and the kernel parked the table. Added
  `ExecutionFailure.AdmissionBusy` (retryable) with the same time-bounded recovery as `capture_not_ready`
  (budget 8, `250 ms -> 8 s`), so a table really waits for a slot instead of burning three quick attempts.
  Also reclassified `bootstrap target columns differ from source` as `schema_incompatible`; it had been
  falling through to `unclassified` because it says "columns differ" rather than "bootstrap columns". Both
  codes are non-retryable, so only the reported reason changes.
- **Verified in three steps on the same reproduction** (six tables submitted at once): `1/6` healthy with
  `checkpoint_rejected` -> `5/6` with one `unclassified_failure` -> **`6/6`, every table `STREAMING` with
  `mirror == source` row count**.
- **A measurement bug in the probe itself, fixed:** the first version seeded with a single-alias cross join,
  and `information_schema.columns` has only 1,490 rows on this instance, so each table received 1,470 rows
  while the script still printed "target 12000" - a goal it could never reach. Same class as the earlier
  "expected 128,000, seeded 58,000" mistake. It now cross-joins two aliases, asserts the seeded count, and
  prints `source` vs `mirror` per table so snapshot completeness is a readable fact.

### Known, not fixed — `subscribe` only looks the row up
- `SharedMySQLCapture.subscribe` and `CaptureControlClient.subscribe` both *look up* the subscription row and
  throw `CAPTURE_SUBSCRIPTION_NOT_READY` when it is absent, while the server-side path that creates it,
  `CdcCaptureRuntime.ensureSubscription`, has **no call site anywhere in the repository**. Whether a newly
  submitted table can subscribe therefore depends on the task store's submit-time upsert being visible to the
  capture already - a race, which is why a capture rollout briefly refused every new table.
- This is *not* the same defect as the recovery-ceiling bug fixed above, and it did not invalidate the
  `bench-105` numbers: those repetitions all completed 6/6.
- The fix is to make `subscribe` drive creation, but that changes capture admission semantics and needs its own
  verification round.

### Measured — the two P2 items, and why one of them produces a negative result
- **`sub-span-parallelism` does not move the snapshot.** Four settings, five repetitions each (`bench-113`,
  128,000 rows, unique table name per run): medians `19.46 / 18.58 / 19.18 / 19.29 s`, i.e. **0.88 s apart (4.7%),
  every one inside its own range**. That is structurally correct - K governs the *incremental* write path, the
  snapshot is planned by chunking and wave width - and it is worth stating so that the two paths' gains are never
  borrowed from one another. The `K=1` sample of `74.13 s` is an outlier coincident with a cold rollout; it is
  left in the record and excluded from the median, because deleting it would be a lie rather than a cleanup.
- **K=1 vs K=4 on the incremental path: 1,264 vs 1,423 rows/s, ranges overlapping.** So no speedup can be
  claimed. `K=1` ranged `[633 .. 1354]`, `K=4` `[1262 .. 1424]`; the slowest K=4 run is faster than the fastest
  K=1 run by `1.13x` on the median only, and the fastest K=1 sample beats the slowest K=4 sample. `K=8` produced
  **no numbers** (3/3 runs never reached STREAMING) and the cause was not finished being diagnosed.
  **I first reported this as `2.25x` after seeing a single sample (`633`, the first run after a rollout)** - the
  third time the same evening that I turned one observation into a ratio.
- **What does hold, and does not depend on sampling:** write amplification is flat in K. Instance-level
  `Innodb_rows_inserted + updated` per business row is `3.039 / 3.048 / 3.057` at K=1 and
  `3.053 / 3.049 / 3.055` at K=4, and the group ledger is **exactly one row per business row**
  (`6,000/6,000`, six runs). So the lanes were never buying throughput with extra writes - that implementation
  error is ruled out even though the throughput gain is not there.
- Likely reason the gain is absent (unverified): Little's Law gives `Λ ≈ B / RTT_commit`, and K only raises
  `W_inflight`; at `RTT_commit ≈ 52 ms` with the ledger and COMMIT dominating, the target is already the
  saturation point. Measuring K's benefit needs the target moved out of the way (NVMe, sharding) or its latency
  deliberately inflated. **Neither was done.**
- Fifth harness defect of the round, same shape as the others but worse: `p2_ktput_sweep.sh` restores the
  ConfigMap when it finishes, which rolls the worker pods and **destroys the logs of the runs that just failed**.
  All evidence for the three K=8 failures was gone before it could be read. Diagnostic evidence has to be
  archived before the restore, not after.

### Fixed — classification matched strings case-sensitively, and 8 of 10,000 tables paid for it
- A `10,000`-table batch registration accepted `10,000/10,000` in `250.9 s`, and then `8` of them sat in
  `PAUSED / unclassified_failure` (`0.08%`). Six said
  `code=automatic_recovery_exhausted: capture_not_ready`, two said `SCHEMA_NOT_READY`.
- Both are conditions that clear by themselves, but `classifyMessage` compared raw strings: the fragments that
  should have matched are spelled `CAPTURE_SUBSCRIPTION_NOT_READY` (upper case) and `schema` (lower case), while
  the messages were `capture_not_ready` (lower) and `SCHEMA_NOT_READY` (upper). Nothing matched, so both became
  `unclassified_failure`, which is not retryable.
- Fixed by folding to lower case once and matching against lower-cased fragments, and by adding
  `SCHEMA_NOT_READY` to the transient set. The terminal `SCHEMA_EVOLUTION_REJECTED` is still checked *after* the
  transient conditions, so the broad word `schema` cannot swallow it. 10 unit tests, three of which use the two
  `failureDetail` strings verbatim from the cluster.
- **This also confirms the `RECOVERY_EXHAUSTED` event added earlier the same day.** The detail now reads
  `automatic_recovery_exhausted: capture_not_ready` instead of the self-referential
  `automatic_recovery_exhausted: automatic_recovery_exhausted`; without it, the reason for those six tables could
  not have been recovered at all.

### Measured — 10,000 tables on the physical cluster
- 10,000 source tables (`931 s`, `~10.7/s`) and 10,000 target mirrors (`287 s`, `~34.8/s`), then one batch
  registration of a single regex: **`10,000/10,000` accepted, `250.9 s`**, steady `28 ~ 35 tables/s`.
- **The control plane holds up.** The task list API stayed at `4 ms` on an empty catalog, `8 ms` median with
  ~4,000 tasks, `4.2 ms` with 10,000 - so the `O(active)` claim holds on the read path. Worker resident set went
  `762 -> 1,306 MiB`.
- **But the batch endpoint cannot answer at this size.** `submitBatch` discovers the catalog, matches the regex
  and calls `store.submit` per table inside one Future, which cannot finish inside Pekko HTTP's 20 s request
  timeout: `Request timeout encountered for request [POST /api/v1/cdc-tasks/batch Strict(115 bytes)]`. The client
  gets no body while the server keeps working, so the operation has neither success nor failure semantics, only
  an unobservable side effect - and a retry duplicates it. The shape should be an async batch handle with a
  queryable accepted/total. **Not implemented.**
- Not measured, and stated as such: how long 10,000 tables take to *drain*. The window was five minutes and the
  estimate is hour-scale. The `0 B` cold-table figure also stays with the controlled suite, because this
  deployment passivates after 30m and admits only 4 concurrent bootstraps per pod.
- The harness was wrong four times, all in the "a broken harness looks like a broken product" shape. The worst:
  a mysql wrapper without `-e`, so every statement was read as a database name and every count came back empty -
  an empty count is indistinguishable from "no rows". All reads now go through `cold10k_query.py`.
- Record: `docs/zh/research/2026-12-10-cold10k-control-plane.md`.

### Measured — dynamic table addition, both arms, same footprint
- Five tables streaming at 1 row/s each, then a sixth is added, with the sum of the five mirrors sampled every
  `2 s`. The reported number is `healthy_stall_s`: the longest interval in which that sum did not grow.
- **Pekko: the five running tables never stopped writing.** `healthy_stall_s = 0.0 s` in `6/6` observations
  (`bench-108` x3, `bench-109` x3); first row `4.98 s` median, `STREAMING` at `5.02 s` median (`n=3`, the three
  `bench-108` runs agree at `4.53 ~ 4.74 s`).
- **Flink: the same action necessarily interrupts them for `12 ~ 14 s`.** Cancelling and resubmitting the six
  pipelines (there is no in-place add) gave `healthy_stall_s` `14.2 / 14.2 / 12.1 s`, first row
  `16.79 ~ 16.91 s` median `16.85 s`, full sync `18.90 ~ 19.87 s`.
- **Do not quote the `3.4x` ratio as a scheduling comparison.** It includes the cost of cancelling and
  resubmitting Flink's whole job, which is the thing being measured, not an implementation detail.
- **`healthy_rows_during_add` has no discriminative power and is not used:** both arms land at `265 ~ 270` rows
  because it counts up to the end of the window and therefore includes the catch-up writes after a stall.
- Records: `docs/zh/research/2026-12-10-p9-dynamic-add.md`, raw JSON under `support/benchmark/live/results/p9_4b/`.

### Fixed — the cluster was split into two islands by a routine rollout
- **`pekko-cdc-table` had no coordinator, permanently.** Capture hosts only a Sharding *proxy* for role `worker`,
  so its cluster needs a worker-role member before a coordinator can exist; and both roles' Cluster Bootstrap
  pointed at `pekko-cdc-worker-headless`, which only ever returns worker pods. Capture could find workers, workers
  could never find capture — and bootstrap does not re-run once a node is a member. Replacing every worker
  therefore stranded capture on a cluster whose `worker` role count was zero, forever: **3,980**
  `No coordinator found` warnings, `Total [9] buffered messages` equal to the nine tables under test, while the
  control plane still reported `CAPTURE_READY` / `desiredState=RUNNING` / `failureCode` empty. Nine of nine runs
  reported `never reached STREAMING`, which is indistinguishable from "the feature does not help".
- **Fix:** one headless Service (`pekko-cdc-cluster-headless`) selecting both roles, both roles pointed at it.
  Verified by redoing the operation that broke it — a worker-only rollout now yields
  `cluster OK: 4 members, roles=capture+worker`, with the surviving capture pods and the new workers in one
  cluster. `ClusterDiscoverySymmetrySpec` pins the invariant (shared service-name, `clusterIP: None`,
  `publishNotReadyAddresses`, port `2551`, and the label on the **pod template** rather than the Deployment
  object, because a label on the Deployment is not inherited and would satisfy a naive grep while breaking
  discovery). Mutation-checked: reverting one `service-name` fails it.
- **`assert_cluster.py`** is now run after every rollout inside `p2_apply_sweep.sh`, and the arm aborts with
  `exit 2` instead of producing a `None` that reads like a performance result.
- **Not fixed:** capture does not escalate "my cluster has no `worker` role"; it only logs the sharding WARN
  every 2 s.

### Fixed — a correct diagnosis lived 1.07 s before its own retry overwrote it
- `failureDetail` was persisted as `code=automatic_recovery_exhausted: automatic_recovery_exhausted` with
  `failureCode` `unclassified_failure`: the system reporting "cause unknown" for a decision it made deliberately.
  The budget halt was recorded correctly (`detail=capture_not_ready`); then `classifyMessage` — which did not know
  the budget code but did recognise `capture_not_ready` inside the same message — returned the **retryable**
  `CaptureNotReady`, so `TableActor` restarted the halted bootstrap 1.07 s later; that fresh run had no memory of
  the cause and wrote its own already-replaced `failure` back as `lastReason`; last-write-wins erased the truth.
- **Fix:** classify the decision before the condition it names (the budget code is not retryable);
  `BootstrapRunner.exhaustionReason` never returns the budget code as a cause and prefers admitting
  `Unclassified`; the kernel no longer re-drives a deliberately `PAUSED` bootstrap.
- **Verified on the cluster:** the same failure now persists
  `failureCode=automatic_recovery_exhausted` / `failureDetail=...: capture_not_ready`, with no second
  `Bootstrap starting` line.
- **Recorded as a negative sample:** a test added earlier the same day asserted the now-wrong classification and
  so locked this bug in as expected behaviour. That assertion is reversed, with the reason in the comment.

### Fixed — the reconcile tick spent its time opening connections for rows that needed nothing
- `runningForMs=6976 droppedSoFar=51` against a `1.5 s` heartbeat: a tick returned ~199 rows, each row was read
  from the store **twice**, and `publishSubscription` **opened a new control connection per call** — for rows whose
  `state` and `capture_readiness` already matched the subscription status, so the `UPDATE`'s own `WHERE` skipped
  them anyway. The control pool is `maxPoolSize = 3`, which is also why the public API went unresponsive in the
  same window.
- **Fix:** reuse the single store read; `SELECT` also fetches `capture_readiness` and the projection is skipped
  when it already matches. Measured: tick `6,976 ms → 439 ms` (**`15.9x`**), dropped ticks `51 → 1`.
- **Reverted, and kept on the record:** my first attempt ranked actionable states first with `ORDER BY CASE`.
  `OFFSET` skips the first N rows of the ordered result, so hoisting the actionable rows to the front means every
  tick with `offset > 0` skips exactly the rows that must not be skipped. A reverse assertion now prevents it
  coming back.
- **Not claimed:** that `capture_not_ready` is eliminated. The tick cost is measured; the end-to-end
  subscription latency is load-dependent and I contaminated my own measurement by running the sweep concurrently.

### Retracted — the three-arm comparison measured one configuration nine times
- The `k1a1` / `k4a1` / `k1a4` table (n=3 each, `9/9` succeeded) is **void**. The sweep's ConfigMap snapshot was
taken with `kubectl get -o json`, which includes `metadata.resourceVersion`; every arm write was therefore
rejected with `Operation cannot be fulfilled ... the object has been modified`, and the script had no `set -e`
and did not check the exit code, so it went on to `rollout restart` and measure. **All three arms ran the shipped
configuration.** `rollout restart` only proved pods were ready - never that the setting had changed.
- The conclusion I drew from it ("the three arms cannot be distinguished, consistent with Little's Law") was an
**error that happened to agree with theory**, which is why it survived review: a wrong experiment produced a
plausible result. The real warning sign - no evidence that the independent variable ever moved - was read as the
finding.
- What those nine runs still support, with a different identity: **repeated measurements of the shipped
  configuration**, i.e. baseline variance. Range `598 .. 1523 rows/s` (**`2.55x`**) across nine runs of one
  config; the `598` outlier coincided with `to_streaming = 42.99 s` and `p50 = 6,536 ms`, so the low end is
  arrival cost. The other eight sit in `1,300 .. 1,523` (`1.17x`). This is now an argument for caution: **any
  speedup below `2.5x` is not credible at n=3** - including single-point ratios elsewhere in this document.
- Fixed in `p2_apply_sweep.sh`: snapshot only `data` (`-o jsonpath`, no metadata); write through a fresh
  GET-modify-apply so `resourceVersion` is always current, failing with `exit 2` on error; read the applied
  values back and assert them (`live: apply-parallelism=1 sub-span-parallelism=1`) **before measuring**; and
  verify the restore by asserting the `sub-span-parallelism` line is gone, instead of printing `DONE`.
  Full account: `docs/zh/research/2026-12-10-defect-arm-config-never-applied.md`.

### Measured — corrected three-arm comparison: noise exceeds the signal by an order of magnitude
- Arms now provably applied: the sweep reads the values back before measuring
  (`live: apply-parallelism=1 sub-span-parallelism=1` per arm) and verifies the restore (only
  `apply-parallelism = 4` remains, the `sub-span` line is gone).
- One rep is **rejected, not averaged**: `k1a1` rep 1 reported `state writes -3500064` - a cumulative server
  counter cannot go backwards within one rep, so the target instance restarted mid-run (`Uptime = 567 s` after
  a ten-minute sweep). `p2_ktput.py` now refuses such a rep.

  | arm | K | apply | n | samples (rows/s) | within-arm spread |
  | :--- | :---: | :---: | :---: | :--- | ---: |
  | `k1a1` | 1 | 1 | 2 | `723 / 1151` | `1.59x` |
  | `k4a1` | 4 | 1 | 3 | `567 / 1154 / 1197` | **`2.11x`** |
  | `k1a4` | 1 | 4 | 3 | `1194 / 1251 / 1542` | `1.29x` |

- **No speedup is claimable, and this time the reason is quantified:** within-arm spread reaches `2.11x`
  while the between-arm median difference (`k1a4` over `k4a1`) is `1.08x`. Across all eight valid samples the
  range is `567 .. 1,542` (`2.72x`). At this noise level nothing below roughly `2.5x` is resolvable.
- So "`applyParallelism = 4` is ineffective" **is not established by this experiment**. What is established is
  that this deployment's measurement noise (`2.1x`) exceeds whatever the mechanism could contribute. Those are
  different claims, and the first one is what I wrongly published in the retracted version.
- Separately worth recording: the target is a `1 GiB` MySQL that also hosts the group ledger and the state store,
  and it restarted under a 6,000-row burst. Any single-number comparison on this footprint inherits that risk.

### Measured — the write budget, attributed per table (a negative result)
- `3.05` instance writes per business row is a *sum*, and it cannot justify any optimization. Attribution
  (`n=2`, same table, same `60 x 100` burst, exact `COUNT(*)` deltas):

  | table | rep 1 | rep 2 |
  | :--- | ---: | ---: |
  | `business_mirror` | `1.000` | `1.000` |
  | `shared_log_capture` | `1.003` | `1.004` |
  | `group_ledger` | `0.000` | `1.000` |
  | `state_journal` | `0.006` | `0.009` |
  | `consumer_watermarks` | `0.000` | `0.000` |

- **`state_journal` is already `0.2%` of the budget.** The planned P2 item ("offload state-store writes
  further, converge by a time-bounded max window") therefore has no target: its ceiling would be `0.2%`,
  unmeasurable on this deployment. The remaining `~3.0` is `1.0` business write + `1.0` ledger receipt +
  `1.0` shared-log source, all three of which are load-bearing. **P2's state-store item should be dropped or
  demoted, not left on the roadmap.**
- **The ledger column is a natural experiment, and it condemns the probe.** The same probe read `0.000` in
  rep 1 and `1.000` in rep 2 while `business_mirror` was exactly `1.000` in both. The ledger and the business
  DML commit in one transaction, so it cannot have written once and not the other. Cause: `COUNT(*)` delta is
  inserts minus deletes, and retention deletes old rows continuously (`MIN(committed_at)` sits exactly 60
  minutes behind `NOW()`, matching `ledger-retention-minutes = 60`; the table is unpartitioned, so no
  `DROP PARTITION` is bypassing the counter).

### Retracted — both earlier arm-comparison datasets measured one configuration
- **Both** the earlier `n=2` table and the later `n=3` table are void, for the same reason: the sweep's ConfigMap
  snapshot carried `metadata.resourceVersion`, so every arm write was rejected with `Operation cannot be
  fulfilled ... the object has been modified`. The script swallowed it and measured anyway. Neither dataset has
  an arm contrast in it.
- What the runs do support, as repeated measurements of the shipped configuration (`apply-parallelism = 4`):
  the same config produced `598 .. 1523 rows/s` (**`2.55x`**) across nine runs, with the `598` sample matching
  `to_streaming = 42.99 s` and `p50 = 6,536 ms`, so the low end is arrival cost. The other eight sit in
  `1,300 .. 1,523` (`1.17x`).
- **That variance is the useful result:** any speedup below about `2.5x` is not credible at `n=3`, including
  single-point ratios elsewhere in this document. Write amplification stayed at `3.041 .. 3.088` throughout.
- The two knobs remain **mutually exclusive by code**
  (`if (subSpanK > 1 || hasSecUk) baseCfg.copy(applyParallelism = 1)`), so with the shipped `K=4` the
  target-side PK-bucket parallelism had never executed. Whether turning it on helps is **not answered here**.

### Fixed — three defects in the measurement harness itself, all of which looked like product failures
- **A missing `server-time-zone` was reported as a Flink job failure.** Without it the `mysql-cdc` source fails
  inside `SourceCoordinator.start` with `ValidationException: The MySQL server has a timezone offset (28800
  seconds ahead of UTC) which does not match the configured timezone Etc/UTC`, and Flink surfaces that as
  `Global failure triggered by OperatorCoordinator` - a sentence with no mention of a timezone. Six rounds were
  spent on this. It also re-labels an older entry: `p9_1b` was recorded as "cause not located, path abandoned"
  and the cause was this single missing option, so the path I abandoned was one that worked.
- **Two drivers writing one output file.** `pekko-rep1.json` ended up with old table names,
  `healthy_stall_s = 64.8` and `healthy_rows_during_add = -2084`, while its own `.log` said `0.0 / 265` -
  a negative delta is only possible if the tables were dropped and recreated mid-sampling. `run_dyn.sh` now takes
  the output directory from the caller and refuses to start without a `mkdir` lock.
- **`pkill` did not kill a `setsid nohup` driver**, which then ran for another ten minutes and overwrote the new
  result. Killing is now verified by PID rather than assumed.
- All three share one shape: **when the harness is broken, it produces the same signal as a broken product.**
  Records: `docs/zh/research/2026-12-10-defect-measurement-harness.md`.

### Fixed — a reconcile tick that never returns is now reported
- **Reconciliation is the only producer of capture-side subscriptions**, and it runs on the domain heartbeat. It
  was coalesced with a bare `ConcurrentHashMap.newKeySet`: `if (busy.add(id)) { try reconcile finally busy.remove }`.
  That is correct only if a tick always finishes. One tick that blocks stops every later tick **with no log line**,
  so newly submitted tables sit in `QUEUED` while the worker retries `CAPTURE_SUBSCRIPTION_NOT_READY`
  (`250 ms -> 8 s`) until its budget runs out. Observed: `dyn_h1` was materialised, `dyn_h2` and `dyn_h3` were
  submitted seconds later and never were, neither capture pod logged anything for fifteen minutes, and only a
  restart resumed reconciliation.
- Replaced with `ReconcileGate`, which answers one question - how long has this tick been running - and returns
  `Admit` / `Coalesced(ms)` / `Stuck(ms)`. **A stuck tick is reported, never re-entered**: at `30 s` it warns
  `reconcile appears wedged ... ticks are being dropped until it returns`, repeating every fifth tick and always
  once past `300 s`. Concurrency stays at exactly one tick.
- **The first version of this fix made things worse and was reverted.** It returned `TakeOver` and started a fresh
  `reconcileSubscriptions` beside the wedged one; each takeover opened another control connection, the master pool
  is `maxPoolSize = 3`, and once it was exhausted every API request that touched the store blocked. The public API
  then accepted TCP connections and answered nothing for minutes. Seven tests now pin the property that matters:
  a tick past its deadline is reported and **not** admitted.
- Writing the tests first paid twice: `ConcurrentHashMap[String, Long]` unboxes `putIfAbsent`'s `null` to `0L`, so
  the first tick of a capture looked like one that had started at epoch 0 and was reported stuck immediately.
  Seven tests failed on that; the value type is now boxed with a comment saying why.

### Known, not fixed — the public API hangs while the state database is unavailable
- With the state MySQL restarting (`SHOW GLOBAL STATUS LIKE 'Uptime'` -> `13`), `http://<node>:31380/api/v1/...`
  accepted the connection, received the request (verbose curl shows `GET /health HTTP/1.1` sent) and then returned
  **zero bytes** until the client gave up. Even `/api/v1/cdc-captures`, which only reads an in-memory map, hung.
- **`/ready` still returned `200` throughout**, measured every ~25 s: `03:17:52 ready=2 api=000`, `03:18:21 ready=2
  api=000`, and `03:19:37 ready=2 api=200` once the database was back. So Kubernetes keeps routing to a control
  plane whose API cannot answer.
- Three separable causes, all unfixed: (i) the API's read path has no deadline, so a missing connection blocks a
  request thread forever instead of returning `503`; (ii) the API and the reconciler share one small pool
  (`maxPoolSize = 3`) with no isolation; (iii) `/ready` checks cluster membership only, never a real HTTP route.
- The runtime image also ships no `jcmd`/`jstack` (only `jfr`, `jrunscript`), so no thread dump was obtainable
  while it was happening. That is why this is a hypothesis and not a diagnosis.
- **Attribution, since it matters for the numbers:** the dynamic-add repetition that failed at `03:10 ~ 03:14`
  failed because of this, not because of the reconcile change (the change was reverted in `bench-111` and the
  symptom reproduced identically). The Flink arm of the comparison therefore has **no measurement at all**.

## [1.0.0-rc2] — 2026-12-09

Kernel fixes found by running the system under load, plus a same-footprint re-measurement that corrected
three claims the previous release note had inherited from a larger deployment.

### Fixed
- **A single malformed binlog marker can no longer take the capture node down.** `require` on a twice-observed
  END marker escalated to `FatalCaptureExitReason`, so one bad frame interrupted **every** table on that source
  instance. Marker binding is now idempotent (the persisted fence wins) and a callback-routing fallback keeps one
  bad marker local to its table.
- **Group-ledger retention actually deletes, and says so when it cannot.** `ledger-retention-minutes = 60` was
  configured but a `BEFORE DELETE` trigger raised `SQLSTATE 45000` and the apply engine swallowed it with
  `NonFatal => ()`, so 730,405 rows (100% overdue, 1.35 GB) looked exactly like a healthy empty ledger. Because
  the ledger's primary key is a random SHA-256 digest, an oversized table turns every insert into a random B+tree
  page read: same table, same 277 rows, sequential keys `12 ms` vs random digest keys `205 ms` (`17x`). Retention
  now drains in bounded batches, exports `cdc_ledger_rows` / `cdc_ledger_trim_failed_total`, and WARNs once on a
  refused delete. Migration: `common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql`.
- **Ledger retention also runs when nothing is being written.** It was only driven from the apply path, so an idle
  deployment kept rows indefinitely (observed: 8 hours of rows against a 60-minute setting,
  `cdc_ledger_trim_deleted_total = 0`). The worker's periodic reconciler now triggers a pass per configured
  MySQL target; the one-pass-per-minute-per-database and single-flight guarantees are unchanged.
- **Re-subscribing a previously-used table no longer defers forever.** Two independent causes:
  (a) `verifyChain` read each `ACK` link *before* consulting the folded checkpoint anchor, so a link reclaimed by
  partition GC threw `capture proof references a missing frame` — and because admission binds `D` through the same
  verification, the subscription was retried and deferred on every reconcile with no error surfaced. A gap that is
  strictly older than every surviving `ACK`, or older than the anchor, is now accepted as a truncated-but-sound
  proof; a gap above the anchor still fails closed.
  (b) a consumer row left behind by a cancelled subscription whose `journal_floor` frame had been reclaimed made
  admission impossible; such rows are now released and re-admitted (a live subscription in the same state still
  fails closed), and consumer rows of terminally cancelled subscriptions are dropped by GC so they stop
  accumulating (29 of 74 rows were orphaned on one deployment).

### Added
- **Always-on sink phase telemetry.** The 13 commit phases are exported as Prometheus gauges with a fixed sample
  ring (`cdc_sink_phase_ms{phase,quantile}`, `cdc_sink_phase_events_total`) instead of only existing in a debug log.
  Extracted into `CdcSinkTelemetry.scala` to keep both modules under the 700-line invariant.
- **Chaos harness for the isolation claims** (`support/benchmark/live/chaos/`): capacity, poison-DDL blast radius,
  capture `SIGKILL` failover, and dynamic table add, plus the shared `bench_lib.sh` driver.
- **Same-footprint campaign scripts and raw results** (`full_pekko.sh`, `full_flink.sh`, `snap_parallel.sh`,
  `results-2026-12-09/full/*.json`) so every published number traces to a file.

### Changed — claims re-measured on one node, one cgroup limit, one MySQL pair
- Snapshot `35,585 rows/s` -> **`11,839 rows/s`** (`10.81 s` for 128k rows). Against Flink at matched parallelism
  the lead is **`1.16x`**, not `3.06x`; Flink's first row is faster (`8.59 s` vs `9.88 s`) and Pekko's real edge is
  tail convergence (`0.93 s` vs `3.93 s`).
- Capture failover: `542 ms` measured graceful rollout to binlog takeover, not end-to-end. Under its own definition
  it is **`3,570 ms`** median; `SIGKILL` to target catch-up is **`33.9 s`** (no data loss). Dynamic add `~320 ms` ->
  **`3,604 ms`** median.
  Both are still faster than a Flink savepoint restart, but neither is sub-second and both must be re-derived on the
  four-node HA topology they originally came from.
- Sustained-stress latency is at parity (P50 `1,787` vs `1,769 ms`, P95 better on Pekko); burst throughput remains
  `1.39x` behind. Resident memory at minimum-Flink scale is **`1.71x` larger** (`1,572 MiB` / 4 pods vs `920 MiB` /
  3 pods), so the `45%~78% lower` claim only holds against a Paimon-scale Flink.
- Poison-DDL blast radius **did** reproduce: 5 healthy tables kept writing with zero worker restarts while the
  poisoned table reached `PAUSED`.

### Corrected — there is no warm-standby entity, and two of my own fixes were reverted
Splitting a takeover into intervals on a settled four-member cluster shows what the single number hid:

| interval | measured |
| --- | ---: |
| delete -> member removed | ~2.1 s (cluster leave convergence) |
| member removed -> lease recovered | ~0.25 s (shard re-allocation + acquire fallback) |
| lease recovered -> domain usable | ~2.5 s (store init, startup GC, Debezium start) |

`CaptureDomainSharding` is a Cluster Sharding entity with a single active incarnation: after a takeover one
capture pod logs `activated captureId=primary` and the other logs nothing. The standby hosts no entity, so
nothing there can observe a lock release, and the documented "warm standby, instant handoff" describes an
intent rather than the implementation.

Two changes were therefore tried, measured and reverted: moving the lease-release shutdown task to the first
phase (2,089 ms vs a 2,002 ms baseline median - no effect, and there is no entity to consume an earlier
release), and, earlier, a self-driven standby probe whose apparent 3.57 s -> 1.86 s improvement came from a
contaminated baseline rather than from the change. What does help is keeping the bounded fast-retry inside the
~250 ms re-allocation window and reconciling 200 ms after election instead of 2 s.

Two measurement-protocol defects were found and are now blocked in the harness: measuring during a rollout
(the 27.7 s and 34.3 s outliers both had `ready-captures=1` and `Member removed` spaced exactly 20 s apart,
i.e. SBR `stable-after`), and picking the victim as "the oldest pod" when ownership had drifted (one run
"measured" 382 ms by deleting a pod that held no lease).

### Changed — capture ownership is local, and the lease is the authority

Capture domains no longer live in a Cluster Sharding entity. Every capture pod now runs a local domain actor per
capture (`LocalCaptureDomains`) and decides ownership from the lease row plus the previous owner's session-scoped
`GET_LOCK`, probed every 200 ms. `CaptureDomainSharding` is deleted.

Why: a Cluster Sharding entity has **one active incarnation**, so the idle pod hosted no actor at all and could
not observe anything. It learned it was wanted only when gossip removed the dead member and the shard was
re-allocated - `~2.1 s` of every handoff, and outside this codebase.

| definition | before | after |
| --- | ---: | ---: |
| delete -> successor's domain started (graceful) | `4,621 ms` median | **`2,523 ms`** median |
| delete -> post-kill row visible in the target | `6,021 ms` median | **`5,308 ms`** median |
| delete -> new owner holds the lease | not separately observable (gossip-gated) | **`514 ms`** graceful, `245-466 ms` `SIGKILL` |

The successor's own work is now `~2.0 s` and visible in one line: acquire `29-72 ms`, store init `50-80 ms`,
startup GC `200-311 ms`, **Debezium engine start `1,528-2,087 ms`**. So the *election* is sub-second and the
*data path* is not: the remaining two seconds are the engine starting, and the last two more are the first batch
being read and applied. Getting below that would mean a second binlog connection, which this design refuses to
create. Raw log: `support/benchmark/live/chaos/results/2026-12-09-local-election.log`.

Three defects were found by measuring, and all three are worth knowing:

- **The probe first asked the wrong server.** `IS_USED_LOCK` was queried on the *source* connection, but
  `SharedMySQLCapture.acquireStateOwnerSession` takes the lock on the **state** connection. The probe therefore
  always answered "free", every idle pod stole the lease once per heartbeat, and `owner_epoch` reached 1393 in
  under a minute. Lock name and target server now come from one place (`SourceCaptureEngineFactory`), shared with
  the engines, so they cannot drift.
- **A cleanly stopped pod could leave the capture unowned.** `beginDrain` released with state `DRAINING`, which
  also clears `lease_expires_at`; the takeover path did not accept `DRAINING` at all, so the row stayed there
  with nobody willing to take it. `DRAINING` is now a first-class state with a bounded grace deadline, and a
  deadline-less drain (the old shape) is treated as drained.
- **`GET_LOCK` cannot detect a killed owner.** MySQL keeps a silently dead client - killed container, SNAT'd
  socket - in `Sleep` and keeps its user locks until TCP keepalive gives up; measured on this cluster, the pod
  had been gone and `IS_USED_LOCK` still returned connection `48531` **51 s** later. The lease TTL is therefore the
  authority (`2 s`, heartbeat `500 ms`) and the lock is only a fast path that can enable a takeover, never block
  one. This also retires the old `owner recovered after source lock release` path as a latency claim.

The probe interval and the acquire grace are operator knobs: `pekko.cdc.capture.handoff.probe-interval-ms` (default
`200`) and `pekko.cdc.capture.handoff.acquire-grace-ms` (default `8000`, how long an `ACQUIRING` peer is believed
to be alive before its bootstrap may be stolen).

**This is where the architecture stops, by decision.** The remaining `~2.0 s` of a takeover is the successor
starting a Debezium engine, and the only way to remove it is a pre-warmed standby reader - which needs a second
physical binlog connection on the source. `1 connection per source instance` is the promise this system makes to
the source (load, grants, and `server_id` hygiene), so it is not traded away for a few seconds of failure window.
`2.5 s` to a usable domain and `5.3 s` to a row is therefore the end of this direction, not a backlog item;
going lower would mean changing the trade-off, not optimising the implementation.

### Docs — every measured number now states whether it can be reproduced

A full audit of the paper against this codebase found that six quantitative claims were being read as
constants when they are single samples, and that five links pointed at files which no longer exist.

- **A reproducibility ledger (paper §8.5) separates structure from sampling.** State-DB write counts
  (`10` vs `64`), the `84.4%` reduction, and the snapshot heap envelope (`+118 ~ 119 MiB`, independent of
  row count) reproduce exactly. Single-table throughput (`19,745 rows/s`), the `SubSpan` speed-up
  (`3.12x`) and `planChunks` (`34.95 ms`) do not: the same spec on the same 16-core box, run while
  another build held the CPU, produced `7,751 rows/s`, `1.31x` and `90.74 ms`. Those rows are now labelled
  *sampled* and carry a range instead of one number.
- **`Full System` is not the throughput-optimal variant, and the paper now says so.** It trails
  `- Artery` and `- Coalesce` by `1.78x` / `2.00x` in the contended run, because the objective is tail
  latency and write reduction, not peak rate. Closing that gap costs about `6.4x` state-DB writes.
- **`check-layout.py` had been validating 48% of the Markdown links.** It stripped inline code before
  matching, and most links use a backticked filename as their anchor text, so the anchor itself was erased
  and the link was silently skipped. It now checks all `556` relative links, skips URL schemes, and reports
  `file:line`. That immediately surfaced nine real breaks, now fixed.
- **`LegacyBootstrapJournalMigration` never existed in this tree.** It was removed in `0d73b61`; article 03
  now states the actual constraint: journals written before the `common/capture/worker` split must be
  drained, because the manifest bridge is gone.
- **Two benchmark assertions no longer fail on a busy machine.** An absolute floor
  (`> 1000 groups/s`) became a structural ratio, and the `Full System > - SubSpan` comparison retries once
  before asserting, since that ratio ranges from `1.31x` to `3.12x` with load.
- **The Flink comparison now states its own coverage (paper §8.6).** Ten claims are listed with the evidence
  on each side. Only four are same-footprint head-to-head (snapshot, burst, sustained stress, resident
  memory); five have no controlled Flink counterpart (multi-table scale, poison-DDL isolation, capture
  takeover, dynamic add, `10k` cold-table heap), and one is an architectural fact rather than a measurement.
  What each gap would take to close is written down: `200` tables needs `13` TaskManagers to match slots,
  poison-DDL needs an equivalent `DROP COLUMN` injection plus watermarks for the healthy tables, and takeover
  needs a savepoint restore on the Flink side. Until then the paper does not claim those five advantages.
- **The mirror between the vault and `docs/zh/research/` is now scripted, and it refuses to lose content.**
  Two hand copies in a row had produced `file:///Users/...` links, which pass a link checker that skips URL
  schemes but are useless to anyone else. `support/scripts/sync-research-mirrors.py` rewrites both the absolute
  and the vault-relative forms into `../../../` in the `--direction to-repo` direction, and `--check` fails when
  a mirror has drifted.

  It previously defaulted to copying **vault -> repo unconditionally**, which silently reverted four sections of
  the paper (191 lines) inside a commit believed to be additions only - while exiting `0`, printing
  `updated <path>` and having `--check` say "in sync". It is now three changes about refusing to lose work:
  document headings present in the target but not the source abort the write and are listed (both directions,
  `--force` to override); the direction is explicit and printed on every line (default `to-vault`, because the
  documents are edited in the repository); and the tracked set is derived from the directory instead of a
  hard-coded list, which had been silently skipping five notes. Comparison is done in the repository's canonical
  link form so a document whose links merely resolve differently is `in sync` rather than rewritten into broken
  links on the other side. Full account: `docs/zh/research/2026-12-10-defect-sync-overwrote-authored-content.md`.
- **Section numbering has no gap any more.** `8.2.6` was missing; the isolation/takeover subsections are now
  contiguous (`8.2.7` isolation, `8.2.8` user-visible takeover, `8.2.9` local election), and every `§8.2.x`
  cross-reference in the paper was renumbered with the sections rather than left pointing one section off.

### Fixed — a benchmark helper that never cancelled anything

`full_pekko.sh`'s `cancel_bench()` wrote its JSON keys as bare identifiers (`json.load(...).get(items,[])`,
`t[table]`, `t[phase]`). Python raised `NameError` on every call, the `| while read` pipeline swallowed the
traceback, and no task was ever cancelled. On a footprint where `snapshot-steps = 2` allows four
concurrent tables, the leftovers then starve the next repetition of table slots — which is exactly how one
P10 repetition was lost before the bug was found. The helper now quotes its keys, filters on
`CANCELED`/`COMPLETED`/`FAILED`, and waits until the live count actually reaches zero instead of sleeping
a guessed four seconds.

### Measured — the head-to-head is now 3 repetitions per arm, and two claims moved

The paper's §8.2.2 table used to rest on one run per arm. Repeating both arms three times changed three
conclusions, and the corrected numbers are now generated from JSON rather than transcribed.

- **Snapshot: `3.17x`, and Pekko is now ahead on first row too.** Pekko `7.97 s` [`7.16 .. 8.25`] vs
  Flink `25.23 s` [`24.96 .. 25.65`]; first row `7.05 s` vs `9.18 s`. The previous text said Flink's
  first row was *faster*; it no longer is, because the Pekko side moved from `bench-77` to `bench-92`
  (local election). The spread is `13%` and `2.7%`, so this row can carry a quantitative claim.
- **Burst and sustained stress cannot be attributed to the engine.** The generator itself varied
  `1,674 -> 3,349 rows/s` (burst, `2.00x`) and `2,514 -> 5,244 rows/s` (stress, `2.09x`) between
  repetitions, and throughput and P50 moved with it. Flink's stress P50 jumping from `1,545` to
  `5,368 ms` is a repetition where the source only fed half the rows, not a regression.
- **`1.16x` (matched `parallelism=4`) is withdrawn, not reproduced.** The campaign script only runs
  `parallelism=1`; the follow-up script exists but has no data yet, so the paper now marks that row as not yet measured.

Supporting numbers, all from three runs: `Full System` `20,671 [18,799 .. 22,273] rows/s`,
`SubSpan` `2.84 [2.67 .. 3.27]x`, batch-vs-row `9.42 [8.88 .. 10.21]x`, state-DB writes `10 / 64`
identical every run, heap delta `119 [118 .. 119] MiB`. `planChunks` is the one metric that disagrees
with the paper (`63.77 [39.20 .. 77.64] ms` vs `34.95`), so only its structural claim survives.

### Fixed — two benchmark harness bugs that invalidated measurements

- **`bench_full_snap` "timeouts" were two different problems.** One repetition genuinely stalled (all 13
  windows completed, data complete, phase never advanced, zero log output — recorded separately as a
  defect). Another spent 178 s of its 180 s budget in `QUEUED`: `snapshot-steps = 2` gates each new
  table and **the admission wait is not logged at all**, so queue wait and deadlock are
  indistinguishable. `p10b_measure.py` drains to zero live tasks before registering, uses a unique table
  per repetition, and times first-row / rows-complete / to-STREAMING separately: `3/3` succeeded,
  `7.97 s` median. (The unique-name workaround was only needed because a cancelled task used to keep its
  target claim forever; `Unreleased` removes that constraint.)
- **A poller that read only page 1 of the task list never saw its own task.** The list holds 250+ rows
  and has no get-by-id endpoint, so the phase query must page through everything. The first version of
  the corrected script polled page 1 forever while the task sat `STREAMING` on page 3.

### Measured — three Flink comparisons that the paper had listed as missing

§8.6 of the paper grades ten claims by evidence. Three of the five with no Flink counterpart were
measured on 2026-12-09 against the same footprint (`cpu 1 / 1 GiB` per pod, same node, same MySQL
pair). Two of the results contradict earlier claims, and both are recorded as such.

- **Four-table parallel snapshot, first head-to-head.** 4 tables x 20,000 rows = 80,000 rows:
  Pekko `10,546 ms` median (`8,577 / 10,546 / 11,001`) vs Flink `16,256 ms` median
  (`14,721 / 16,256 / 17,019`). Pekko leads `1.54x`. Same direction as the single-table result
  (`1.16x ~ 2.62x`), not a multiple. `N` is capped at 4 by the deployed `snapshot-steps = 2`; `200`
  tables would need 13 TaskManagers, which does not fit on two 16-core nodes.
- **Poison-DDL isolation does not reproduce the way the paper said.** With one job holding six
  pipelines and `failover-strategy: region`, an equivalent `DROP COLUMN` on one source table left the
  other five writing continuously (`211 -> 276` rows over 90 s, no plateau). What Flink does instead is
  flap the whole job between `RUNNING` and `RESTARTING` while the poisoned pipeline retries forever
  (9 exceptions in 90 s). So the blast radius is zero for data flow and non-zero for job health; the
  old "20 healthy tables all restart" observation predates region failover.
- **Flink failover is not slow.** Force-deleting the TaskManager that actually hosts the pipeline
  gives `3,997 ms` median to a post-kill row (`3,951 / 3,997 / 10,255`), zero loss. That is the same
  order as Pekko's `5,308 ms` and much faster than the `8 ~ 35 s` savepoint range the paper used to
  quote. The paper now withdraws the implication that Flink takes tens of seconds to recover.

Method, raw logs and the four measurement traps hit along the way:
`docs/zh/research/2026-12-09-p9-coverage-measurements.md`, scripts under `support/benchmark/live/p9/`.

### Fixed — a failover used to be able to leave a table `PAUSED` for good

The symptom was always the same line, repeated on every retry until an operator intervened:

```
IllegalArgumentException: requirement failed: bootstrap replay target claim missing or changed
```

Two separate defects sat behind it. Both are only reachable once a table stops being `STREAMING`, which is why a
failover is where they surfaced — but the failover was not the cause.

1. **A missing claim row was read as "another task owns this target".** `BootstrapReplaySink` is bound twice:
   `CoalescePhase.Replaying` for bootstrap replay **and** `CoalescePhase.Streaming` for the tail. So
   `beforeTargetWrite` re-asserted the `pekko_bootstrap_targets` row on **every incremental batch**, long after
   bootstrap had finished. If that row was gone — operator cleanup, a released subscription, a target restored
   from backup — every batch threw and the actor paused with the journal, the target data and
   `initializationEvidence` all intact. An absent row cannot mean "someone else owns it": it means **nobody**
   does. The sink now re-adopts an orphaned target inside the batch transaction (one WARN, then normal service);
   a row owned by a *different* `bootstrap_id` is still fatal, and bootstrap replay still refuses an absent
   claim, because adopting there would let two initializations interleave writes.
   `BootstrapClaimAdoptionSpec` pins all four cases (present / absent+streaming / absent+replaying /
   foreign owner). Live check on `bench-86`: the row was deleted under a streaming table, the next batch logged
   `re-adopted target=target_rows_p0`, the marker row reached the target, and the table never left
   `STREAMING / HEALTHY` (22:26:50).
2. **`resume` and the activator could choose "full bootstrap" where "resume" was meant.** The activator asked
   `task.phase == STREAMING` and `resume` used the actor's in-memory `wasStreaming`; after a failover both are
   volatile or lossy. The `Start` path is destructive against an already-populated target — it either fails on
   `target already belongs to another initialization`, or rewrites the target when the task carries
   `replacesTaskId`. Both decision points now key off durable evidence instead:
   `wakeWithRecovery(phase, initializationEvidence)` and `Resume(replyTo, recoverOnly)`. `WakeDecisionSpec`
   covers every phase with and without evidence.

### Measured — what a takeover costs end to end

`chaos/t2e_takeover_dataflow.sh`: delete the pod that actually holds the capture lease, then time a row written
400 ms **after** the kill until it is visible in the target.

| sample | delete -> row | write -> row |
| --- | ---: | ---: |
| 1 | 6,017 ms | 5,473 ms |
| 2 | 6,496 ms | 5,946 ms |
| 3 | 6,021 ms | 5,494 ms |
| **median** | **6,021 ms** | **5,494 ms** |

3/3 samples, 0 misses, raw log committed at
`support/benchmark/live/chaos/results/2026-12-09-takeover-dataflow.log`. Preflight required 2 ready captures and
0 unreachable members, a warm-up row was proven replicated *before* each kill, and the victim was resolved from
capture activity rather than pod age. This is a **third** definition and is not comparable with `542 ms`
(switchover -> binlog takeover), `~2.4 s` (lease recovered) or `~2.5 s` (domain usable): none of those wait for
a row written during the gap.

### Fixed — failover latency was driven by two timers, not by the architecture
Measured handoff spent **2.03 s of its 3.49 s** waiting for the activator to send its first `EnsureActive`
after election, and the remaining time waiting out a fixed 2 s lease-busy backoff. Neither is inherent.

- `HandoffRetryPolicy` retries a busy lease every **200 ms** for a bounded window (15 attempts ~ 3 s, enough
  for a pod to exit), then falls back to the 2 s steady cadence so a capture legitimately owned by another
  live pod is not polled forever. Activation *failures* keep the conservative 3 s delay and do not consume
  the handoff budget.
- The activator's first reconcile after election is now **200 ms** instead of 2 s.

Same script, same topology: **3,570 ms -> 1,857 ms median** (n=5), with every non-outlier sample under
2.8 s against a floor of 2.97 s before.

### Fixed — `cdc_worker_active_entities` could report 0 while tables were streaming
Two owners report the same table's materialization and their windows overlap: `runTableBootstrap` releases the
table when the bootstrap future completes, `buildTableGraph` takes its own reference at almost the same
moment. With a plain set, whichever callback ran last won, so an actively streaming table could be erased.
`EntityHotness` reference-counts per owner, and a release can never drive the count negative. Live check:
four tables under write across two workers now report `2 + 2 = 4` entities.

Note this does **not** make an idle passivated table count — a streaming table with zero lag has no
materialized actor by design, and reporting `0` for it is correct.

### Failover: the old figure measured a different event
`542 ms` was introduced in `aabd46e` as "rolling switchover -> **binlog takeover**" — a graceful `SIGTERM`
rollout, stopping the clock when the standby owns the source stream. It was never `SIGKILL` -> target catch-up.
Re-measured under its own definition (`chaos/t2b_rolling_takeover.sh`, timed off the capture's own
`owner recovered after source lock release` line): **`3,570 ms` median**, n=5, `2,971 - 4,950 ms`.

The cause is structural, not noise: handoff is poll-driven. `CaptureDomainSharding` ticks a heartbeat every
1 s, and when the lease is still held it arms a *single* 2 s `RetryAcquire` timer (3 s on activation failure),
so the standby almost always waits out the full backoff. `542 ms` is only reachable when the 1 s heartbeat
happens to land after the lock is already free — a lucky sample, not the median. The ~10x between the two
definitions is consumer re-admission plus replay, not switchover cost.

One sample measured `27.8 s` and was initially blamed on SBR waiting out `stable-after = 20 s`. That was
wrong, and the correction matters more than the number: the harness now snapshots cluster shape at handoff,
and five further runs gave `984 / 1,420 / 2,281 / 2,347 / 3,168 ms` -- one of them `984 ms` while the deleted
pod was still listed `unreachable`. The lease handoff does not wait for downing. The outlier is therefore
unexplained, not diagnosed, and every run now logs `membership at takeover: members=N unreachable=M` so a
recurrence is attributable in one line.

SBR strategy and stable-after became overridable (PEKKO_SBR_ACTIVE_STRATEGY, PEKKO_SBR_STABLE_AFTER) with
the defaults unchanged. keep-majority is correct from three nodes up and undecidable at exactly two, where
keep-oldest is the documented choice; capture write exclusion is a MySQL GET_LOCK rather than cluster
membership, so switching cannot produce two active writers. It stays an operator decision rather than a new
default because it would be the wrong choice on an odd-sized cluster.

### Confirmed by a 4x-resource control
Re-running both retracted experiments with every pod at `cpu 4 / memory 4Gi` on the same 4-pod topology gave
`SIGKILL` catch-up **`33.0 s`** and dynamic-add median **`3,405 ms`** — identical, within noise, to the `cpu 1`
figures (`33.9 s` / `3,604 ms`). So the distance to `542 ms` / `~320 ms` is **not** CPU or memory starvation; those
numbers must come from a different measurement definition (lease handoff only) or a different topology. Raising
`requests` instead of only `limits` made the pods unschedulable (`Insufficient cpu`), which is worth knowing before
anyone else tries this.

### Known limitations
- The two-node footprint carries **6 concurrent tables** (`snapshot-steps + tail-steps` = 4 per worker by default).
- Cold-table `0 B` is still supported only by the controlled JVM suite; the live footprint cannot reach 10,000 tables.
- Restarting only the worker deployment deadlocks the cluster singleton; restart capture together with it.
- `cdc_worker_active_entities` under-reports (shows `0`/`1` while several tables stream).
- **`STREAMING / HEALTHY` does not mean "in sync".** If a table stays paused long enough for the shared log's
  frames to be trimmed, `Resume` reattaches at its durable cursor and *waits* — the hole cannot be replayed, and
  the task keeps reporting `STREAMING / HEALTHY` with a frozen `journalRevision`. Measured on
  `source_rows_p0`: **884 of 4,505** source rows were missing while the task read healthy for seven minutes.
  `Resync` is the remedy (fresh bootstrap): `QUEUED -> STREAMING` in ~5 s, target `3,621 -> 4,505` rows.
  Anything that must be exact should compare counts — which is what `t2e_takeover_dataflow.sh` does before it
  agrees to measure a table.

## [1.0.0-rc1] — 2026-12-05

### Highlights
- **Flink JobManager / TaskManager Role Split Across Three Compiler-Isolated Modules (`common` / `capture` / `worker`)**:
  - `pekko-cdc-common`: shared domain algebra, `cdc.spi` dialect interfaces, `cdc.control` task catalog & cluster telemetry store (`pekko_cdc_cluster_nodes_v1`), fenced JDBC pools, range-partitioned shared log (`L`), event-sourced table journal (`J`), and cluster wire protocol (zero `io.debezium` or `pekko-http` dependencies).
  - `pekko-cdc-capture` (**Master Coordinator & Source Manager**): exclusive owner of `io.debezium` and `pekko-http`, hosting the global REST Control Plane (`/api/v1/*`), `/api/v1/cdc-cluster` node aggregation, Flink/Spark-style Master Runtime Web UI (`:8080/ui`), active/warm-standby `CaptureDomainSharding`, and `Link_buf` prefix callback barrier.
  - `pekko-cdc-worker` (**Headless Elastic TaskManager**): pure background execution node hosting sharded `TableActor` entities with 30-minute cold-table passivation (`Passivate`), distributed lockless `SnapshotChunkWorker` pool, `:9090/metrics` exporter, and multi-dialect target sinks (**zero `io.debezium` JARs and zero `pekko-http` JARs at runtime**).

### Added
- **Built-in Real-Time Runtime Web UI (`GET /ui`) & CLI (`support/scripts/cdc-ctl.sh`)**:
  - Zero-CDN, offline-ready live console displaying `D -> L -> J -> T` pipeline telemetry, throughput sparklines, hot vs passivated `TableActor` counts, upstream catalog table discovery, regex batch onboarding, and per-table `Pause / Resume / Resync / Cancel` controls.
- **Batch Table Discovery & Full Lifecycle Control Plane**:
  - `GET /api/v1/cdc-captures/{captureId}/tables?pattern=` for upstream PK-table discovery.
  - `POST /api/v1/cdc-tasks/batch` for regex/list multi-table onboarding in one HTTP call.
  - `POST /api/v1/cdc-tasks/{taskId}/{pause,resume,resync}` for zero-data-loss day-2 operations.
- **Pluggable `cdc.spi` Extension Layer & Multi-Dialect Target Routing (`mysql | postgres`)**:
  - `SourceCaptureEngine`, `SnapshotSourceReader`, `SinkApplyEngine`, and `TargetSchemaEvolver` traits.
  - `PostgresSinkApplyEngine` (`INSERT ... ON CONFLICT DO UPDATE` + co-committed ledger) and `BootstrapTarget(dialect = "postgres")`, dynamically routable per task via `pekko.cdc.cdc-platform.targets` and `targetId`.
- **Rolling `RANGE (seq)` Shared-Log Partitioning & $O(1)$ `DROP PARTITION` Reclamation**:
  - `CaptureLogPartitionManager` pre-splits ahead-of-write windows via $O(1)$ `REORGANIZE PARTITION p_max`, rescues long-lived control metadata (`PROFILE / SCHEMA / BARRIER / B_INTENT` & pinned `ACK`s) into `pekko_capture_log_pinned`, and unlinks consumed partitions via `DROP PARTITION` with zero InnoDB undo-log churn.
- **Low-Allocation Streaming Codec (`CdcFastJson`)**:
  - Jackson strict streaming parser + `ThreadLocal` SHA-256 & `StringBuilder` canonical serializer preserving 100% byte-for-byte digest compatibility while eliminating intermediate AST allocations.
- **Observability, Quickstart, Chaos & 500-Table Pareto Benchmark Suites**:
  - Prometheus `/metrics` with `cdc_sink_commit_duration_seconds` latency histograms + [`support/grafana/pekko-cdc-overview.json`](support/grafana/pekko-cdc-overview.json).
  - One-command local Docker Compose verification ([`support/deploy/local/quickstart.sh`](support/deploy/local/quickstart.sh)).
  - 500-table Pareto skewed benchmark & row-level CRC32 XOR verifier ([`support/benchmark/pareto-500-tables.py`](support/benchmark/pareto-500-tables.py)) and 5-scenario Kubernetes chaos suite ([`support/chaos/k8s-chaos-verify.sh`](support/chaos/k8s-chaos-verify.sh)).
- **Open-Source Licensing & Bilingual Technical Deep-Dive Series**:
  - Licensed under [Apache License, Version 2.0](LICENSE) with 5 English ([`docs/articles/`](docs/articles/README.md)) and 5 Chinese ([`docs/zh/articles/`](docs/zh/articles/README.md)) kernel design articles.
