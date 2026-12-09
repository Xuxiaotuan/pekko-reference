# Chaos experiments (2026-12-09)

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

The handoff is not event-driven. `CaptureDomainSharding` drives it with three timers, and the first two
below were both 2 s:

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

> [!NOTE]
> The `27,770 ms` sample was originally blamed on SBR, and that turned out to be wrong. The script now records
> cluster shape at handoff time, and five further runs gave `984 / 1,420 / 2,281 / 2,347 / 3,168 ms` — including
> one at `984 ms` where the deleted pod was still listed as **`unreachable`**. A takeover therefore does not wait
> for downing at all: the lease moves independently of membership.
>
> So the single `27,770 ms` sample remains **unexplained**, not diagnosed. The leading suspicion is a stale
> terminating pod from the rollout that had just completed, but that is not proven and should not be quoted as
> if it were. What changed is that it can now be attributed in one line: every run logs
> `membership at takeover: members=N unreachable=M`, so a recurrence will show immediately whether downing was
> involved.

## Things that will bite you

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
