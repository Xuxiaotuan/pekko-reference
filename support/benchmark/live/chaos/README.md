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
| `t2_sigkill.sh` | Capture leader `SIGKILL` -> replication resume | **`33.9 s`** to catch up (`5 -> 40` rows, no data lost) |
| `t4_dynamic_add.sh` | POST subscribe -> first row visible in target | **`3,604 ms` median** (5 samples, `3.3 - 4.5 s`) |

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
