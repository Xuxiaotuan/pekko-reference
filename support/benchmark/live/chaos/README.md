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
| `t2b_rolling_takeover.sh` | Graceful `SIGTERM` rollout -> **binlog takeover** (the standby owning the source) | **`3,570 ms` median** (n=5: `2,971 / 3,315 / 3,570 / 3,669 / 4,950`) |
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

### Why even the narrow number is `3.5 s` and not `542 ms`

The handoff is not event-driven. `CaptureDomainSharding` drives it with two timers:

- `HeartbeatTick` every **1 s** (`CaptureDomainSharding.scala:68`)
- on `ActivationCompleted(false)` — the lease is still busy — a **single** `RetryAcquire` timer at **2 s**
  (`:122`), and **3 s** on `ActivationFailure` (`:130`)

So the standby usually arrives while the old owner still holds `GET_LOCK`, backs off for two full seconds,
and only then acquires. That is the ~2 s component in every sample above. `542 ms` is reachable **only** if
the 1 s heartbeat happens to land after the lock is already free, i.e. it was a single optimistic sample
inside one tick window rather than the median.

Which also names the fix: retrying at heartbeat granularity during handoff (or making lock release the
event rather than a poll) should cut this by roughly the 2 s backoff. Not done here — this commit only
records the measurement.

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
