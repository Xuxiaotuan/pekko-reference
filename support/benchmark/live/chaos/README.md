# Chaos experiments (2026-12-09)

> [!NOTE]
> **Time anchor.** Everything below was measured against the capture layer as of `3a6d599`, where
> `CaptureDomainSharding` was a Cluster Sharding entity with one active incarnation. `0a73d65` replaced it with
> `LocalCaptureDomains` (a local domain actor on every capture pod, probing the lease row and the source
> `GET_LOCK` every 200 ms). The *measurements* in this file are still valid for the commit they name; the
> *architectural explanations* are not, and the numbers they describe have been superseded:
> delete -> lease `514 ms`, -> usable domain `2,523 ms`, -> post-kill row `5,308 ms` (see
> `results/2026-12-09-local-election.log`).

Four scripts that measure the properties Pekko CDC's architecture is *claimed* to provide — per-table fault
isolation, fast capture failover, cold-table passivation, and cheap dynamic table add — against the same
deployed footprint used for the throughput comparison.

Run them on the node, with `env.sh` sourced (see `../env.example.sh`):

```bash
scp bench_lib.sh t*.sh xjw:/tmp/flink-bench/
ssh xjw 'chmod +x /tmp/flink-bench/t*.sh && /tmp/flink-bench/t0_capacity.sh 6'
```

| Script | Measures | Result on a 2-capture/2-worker, `cpu 1 / 1Gi` footprint |
| :--- | :--- | :--- |
| `t0_capacity.sh <n>` | How many tables this footprint can actually carry to `STREAMING` | **6** (`6/6` in `21 s`); 21 tables left 9 `CAPTURE_READY` and none dispatched |
| `t1_poison_ddl.sh <n>` | Poison-DDL blast radius: `n` healthy tables + 1 poisoned | **0% blast radius** — poison table `STREAMING -> PAUSED` by `t+25 s` (first `PAUSED` poll), healthy tables kept writing (`50 -> 175` rows), `0` worker restarts |
| `t2_sigkill.sh` | Capture leader `SIGKILL` -> **end-to-end catch-up at the target** | **`33.9 s`** to catch up (`5 -> 40` rows, no data lost) |
| `t2b_rolling_takeover.sh` | Graceful `SIGTERM` rollout -> **binlog takeover** (the standby owning the source) | **`1,857 ms` median** (n=5: `1,612 / 1,784 / 1,857 / 2,777 / 27,770`) after the handoff fix; `3,570 ms` before it |
| `t4_dynamic_add.sh` | POST subscribe -> first row visible in target | **`3,604 ms` median** (5 samples, `3.3 - 4.5 s`) |

## Three intervals, and a fourth number that was never measured

`t2c_handoff_breakdown.sh` splits a takeover into its parts and `t2d_takeover_e2e.sh` measures what a user
actually experiences. On a settled four-member cluster (2 capture + 2 worker, every pod `cpu 1 / 1Gi`):

| Interval | Measured | What it is |
| :--- | ---: | :--- |
| delete -> member removed | **~2.1 s** | cluster leave convergence (gossip) |
| member removed -> lease recovered | **~0.25 s** | shard re-allocation + `acquireLease` fallback |
| lease recovered -> domain usable | **~2.5 s** | state store init, startup GC, Debezium engine start |
| **delete -> table STREAMING** | **10.3 s** (n=1, owner victim) | everything above plus worker-side stream re-materialisation |

Two consequences:

1. **The number this repository quoted as its end-to-end failsafe (`542 ms`) is not reproducible under any of
   these definitions.** The closest definition - delete to lease recovered - is ~2.4 s.
2. **The number that matters is the last row.** A table stays down for roughly ten seconds, and the lease
   protocol accounts for a quarter of that.

### Why the sharded design had no "warm standby" to hand to

As of `3a6d599`, `CaptureDomainSharding` **was** a Cluster Sharding entity with a single active incarnation. Verified directly:
after a takeover, `grep -c "activated captureId=primary"` returns `1` on one capture pod and `0` on the other.
The standby pod hosts **no entity at all** - it is a pod that *can* host the shard, not one that is running
it. So:

- nothing on the standby side can notice the source `GET_LOCK` being released, because there is no actor
  there to notice anything;
- a successor's entity is created only after the cluster removes the dead member, which is why the first
  interval is cluster gossip rather than anything in this codebase;
- an earlier release of the lease row cannot help, because the row is not what gates the successor.

Two changes were tried against this and both were reverted on evidence:

- moving the lease-release shutdown task from the last phase to `PhaseBeforeServiceUnbind`: no effect
  (`2,089 ms` vs a `2,002 ms` median baseline), because there is no entity to consume the earlier release;
- the self-driven standby probe (`HandoffRetryPolicy`) does still matter, but only inside the ~250 ms window
  after re-allocation - it is not the 2 s, and its earlier 3.57 s -> 1.86 s improvement was against a
  contaminated baseline (see below).

## Two failover numbers, two different questions

`t2_sigkill.sh` and `t2b_rolling_takeover.sh` deliberately measure different things, and the repository
used to quote only the second while everyone read it as the first:

| Script | Trigger | Stops the clock at | Measured |
| :--- | :--- | :--- | ---: |
| `t2b_rolling_takeover.sh` | `SIGTERM` (normal rollout) | `CDC capture owner recovered after source lock release` | `3,570 ms` median |
| `t2_sigkill.sh` | `SIGKILL` (`--grace-period=0 --force`) | target table row count catches up | `33.9 s` |

The gap between them is *not* the graceful shutdown. It is:

- **consumer re-admission** — the replacement capture has to re-register every consumer before the worker
  can read, and
- **replay** — everything written during the outage has to flow through `L` to the target.

### Why the pre-fix number was `3.5 s` and not `542 ms`

The handoff was not event-driven. Under the sharded design `CaptureDomainSharding` drove it with three timers, and
the first two below were both 2 s:

- `HeartbeatTick` every **1 s** (`CaptureDomainSharding.scala`)
- on `ActivationCompleted(false)` — the lease is still busy — a **single** `RetryAcquire` timer at **2 s**,
  and **3 s** on `ActivationFailure`
- the activator's first reconcile after election waited **2 s** before sending the first `EnsureActive`

A measured handoff spent **2.03 s of its 3.49 s** inside that last one: singleton identified at `t+1.51 s`,
first activation attempt at `t+3.49 s`. So the standby was not even trying; it was waiting for a tick.
`542 ms` is reachable **only** if the 1 s heartbeat happens to land after the lock is already free, i.e. it
was a single optimistic sample inside one tick window rather than the median.

### After the fix

`HandoffRetryPolicy` retries a busy lease every **200 ms** for a bounded window (15 attempts ≈ 3 s, enough
for a pod to exit) and only then falls back to 2 s, so a capture legitimately owned by another live pod is
still not polled forever. The activator's first reconcile dropped from 2 s to 200 ms.

| | median | samples |
| :--- | ---: | :--- |
| before (`bench-78`) | `3,570 ms` | `2,971 / 3,315 / 3,570 / 3,669 / 4,950` |
| after (`bench-79`) | **`1,857 ms`** | `1,612 / 1,784 / 1,857 / 2,777 / 27,770` |

Every non-outlier sample is now under 2.8 s, against a floor of 2.97 s before.

> [!WARNING]
> **Two protocol errors were found in the earlier measurements, and both are now guarded against.**
>
> 1. *Measuring during a rollout.* The `27.7 s` and `34.3 s` samples own logs show a rollout pod still starting
>    when the delete was issued, `Member removed` arriving exactly 20 s after the previous one (= SBR
>    `stable-after`), and `ready-captures=1`. That is a measurement defect, not a product defect.
>    `wait_for_settled_cluster` now refuses to measure unless two capture pods are ready, no member is
>    unreachable, and the previous takeover is at least 25 s old.
> 2. *Killing a pod that did not hold the lease.* The victim was chosen as "the oldest pod", but ownership
>    drifts. One run reported a triumphant `382 ms` end-to-end because the deleted pod had never been the
>    owner - it measured nothing. Both scripts now pick the pod that actually holds a source MySQL session, and
>    refuse to run when no pod has one. Under that rule the same measurement gives `10.3 s`.

## The end-to-end number, and the third definition it is not

`t2e_takeover_dataflow.sh` answers the only question a user asks: **delete the capture owner, then how long
until a row written after the kill is visible in the target?** On a settled four-member cluster with a proven
live warm-up row before each kill: **`6,017 / 6,496 / 6,021 ms`, median `6,021 ms`** (`write -> row` median
`5,494 ms`), 3/3 samples, 0 misses. Raw log:
[`results/2026-12-09-takeover-dataflow.log`](results/2026-12-09-takeover-dataflow.log).

Do not convert between these figures. They time different events:

| script | clock stops at | median |
| --- | --- | ---: |
| `t2b_rolling_takeover.sh` | the capture's own `owner recovered after source lock release` line | `1,857 ms` (was `3,570 ms` before the retry-policy fix) |
| `t2c_handoff_breakdown.sh` | lease recovered / domain usable (`delete -> member removed -> lease -> domain`) | `~2.1 s` / `~0.25 s` / `~2.5 s` |
| `t2e_takeover_dataflow.sh` | a **row written during the gap** appears in the target | `6,021 ms` |

The old `542 ms` claim was the first definition, measured once, by luck of a 1 s heartbeat landing after the
lock was already free.

## Ownership is local now: `t2f_takeover_election.sh`

`t2e` answers "how long until a row lands". This one answers "how long until somebody else owns the capture", and
separates that from the work the successor still has to do:

```bash
bash support/benchmark/live/chaos/t2f_takeover_election.sh graceful 3   # SIGTERM
bash support/benchmark/live/chaos/t2f_takeover_election.sh force 3      # --grace-period=0 --force
```

It polls `owner_epoch` (no log scraping for the trigger) and then reads the successor's own
`CDC capture domain started ... totalMs=N` line. Measured on a settled four-member cluster:

| | graceful | `SIGKILL` |
| --- | ---: | ---: |
| delete -> new owner holds the lease | `514 ms` (median of 3) | `245-466 ms` |
| delete -> successor's domain started | `2,523 ms` (median of 3) | `2,559 ms` |
| delete -> post-kill row visible (`t2e`) | `5,308 ms` (median of 3) | — |

The successor's `totalMs` splits into acquire `29-72 ms`, store init `50-80 ms`, startup GC `200-311 ms`,
**Debezium engine start `1,528-2,087 ms`**. Election is sub-second; the data path is not, and that remainder is
engine start, not ownership.

Two traps this script had to clear, both worth remembering:

- **`grep -q` inside a pipeline under `set -o pipefail` reports failure.** `grep -q` exits at the first match, the
  log stream gets SIGPIPE, the pipeline returns non-zero and the owner lookup silently finds nothing. Count matches
  instead of short-circuiting.
- **`kubectl logs --tail=400` will not contain the activation line** of a long-running owner. Search far enough
  back (`--tail=100000`) or match against the epoch in the lease row.

## A paused table after a failover is usually a missing claim row, not a broken failover

Verified the hard way: a table can sit in `PAUSED` forever with

```
IllegalArgumentException: requirement failed: bootstrap replay target claim missing or changed
```

even though the journal, the target data and `initializationEvidence` are intact. `BootstrapReplaySink` is bound
as the *tail* sink too, so `beforeTargetWrite` re-asserts the `pekko_bootstrap_targets` row on every incremental
batch, and nothing used to re-create it. Since `bench-86` an absent row is re-adopted inside the batch
transaction (`WARN ... re-adopted target=...`); a row owned by a different `bootstrap_id` still fails closed.
If you see the old message on an older image, this clears it:

```sql
-- ONLY when you are certain no other task owns this target table.
DELETE FROM pekko_bootstrap_targets WHERE table_name='<target_table>';
```

(After `bench-86` you no longer have to: resume the task and the sink adopts the orphan itself.)

## Things that will bite you

- **`STREAMING / HEALTHY` is not a freshness signal.** A table paused for long enough loses its unreplayed frames
  to shared-log trimming; `Resume` then reattaches at its durable cursor and waits forever while the task still
  reads `STREAMING / HEALTHY` and `journalRevision` stops advancing. Observed: 884 of 4,505 rows missing for seven
  minutes. `Resync` (fresh bootstrap) closed it in ~5 s. `t2e` refuses to measure a table whose source and target
  counts differ, for exactly this reason.

- **`make_table` must create both the source table and its `_mirror`.** Creating only the source leaves the task
  in `PAUSED` with `unclassified_failure: bootstrap target table not found`.
- **A narrowing DDL alone is not a poison.** `ALTER TABLE ... MODIFY payload VARCHAR(4)` does not produce
  violating rows, because writes that do not fit are rejected at the *source* and never reach the binlog. Use
  `DROP COLUMN` on a column the target declares `NOT NULL`.
- **Re-subscribing a previously-cancelled table name can fail permanently.** Once log GC has reclaimed the frames
  a `pekko_capture_consumers_v1` row points at, the capture answers `capture proof references a missing frame`
  and defers the subscription silently (`capture_readiness` stays `UNKNOWN`, so the worker never wakes the task).
  68 of 82 consumer rows were in this state after a session of experiments. `t1_poison_ddl.sh` therefore appends a
  per-run suffix to its table names. Erasing the stale rows unblocks it:

  ```sql
  DELETE c FROM pekko_capture_consumers_v1 c
  LEFT JOIN pekko_capture_log l ON l.capture_id = c.capture_id AND l.seq = c.journal_floor
  WHERE l.seq IS NULL;
  ```

- **Restarting only the worker deployment can deadlock the cluster singleton.** The successor keeps sending
  `HandOverToMe` to the dead node's address, so no table is scheduled until capture is restarted as well.
  Restart both roles together.
- **`snapshot-steps` + `tail-steps` cap concurrency.** Shipped defaults (`2 + 2`) allow 4 steps per worker node.
  These runs used `16 + 16`.
- The control API caps `pageSize` at 100 and paginates with `nextAfter`; requesting more returns `INVALID_PAGE`.
  `bench_lib.sh` drains all pages.
