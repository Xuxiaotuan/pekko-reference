# Ledger insert probes (2026-12-09)

Four standalone JDBC programs that isolate `ledgerClaim` — the phase that dominated single-table
throughput — outside the engine. They exist because three successive in-engine theories were wrong, and
each one was only settled by removing a variable.

All four use the production driver (`com.mysql.mysql-connector-j-8.0.33.jar`) and the production URL
parameters (`rewriteBatchedStatements=true`, `connectionTimeZone=UTC`, …), so the numbers are comparable to
`cdc_sink_phase_ms{phase="ledgerClaim"}`.

```bash
# compile once, locally
javac -d . Ledger*.java
# run on the benchmark node (the driver jar is inside the staged worker image)
scp Ledger*.class xjw:/tmp/flink-bench/
ssh xjw 'source /tmp/flink-bench/env.sh; cd /tmp/flink-bench && java -cp .:/tmp/flink-bench/img75/stage/lib/com.mysql.mysql-connector-j-8.0.33.jar \
  LedgerKeyOrderProbe 192.168.31.115 32373 cdc_runtime_b9f6daf cdc_control "$TGT_PASS" 277'
```

| Probe | Question | Answer it produced |
| :--- | :--- | :--- |
| `LedgerInsertProbe` | Is `addBatch` actually rewritten into one multi-value `INSERT`? | Yes — the stack shows `executeBatchWithMultiValuesClause`. Hand-written multi-value is only `3.7x` faster than the batch path, so the driver is not the problem. |
| `LedgerTableSizeProbe` | Does inserting into the 730k-row real ledger cost more than into an empty table? | No — the real table was *faster* (`11 ms` vs `25 ms`), which killed the "buffer pool is thrashed by row count" theory. |
| `LedgerSizeCurveProbe` | Does cost rise with table size for narrow and wide rows? | No — flat from 0 to 500k rows (`0.036 → 0.047 ms/row`), and flat again with 1,254 B payloads to 200k rows (`0.123 ms/row`). |
| `LedgerKeyOrderProbe` | What changes if only the primary-key distribution changes? | **Everything.** Same table, same 277 rows: sequential keys `12 ms`, random SHA-256 keys `205 ms` — `17x`, reproduced twice. |

## The number that matters

```
sequential keys  -> right-most page       rows=277  median=  12 ms  perRow= 0.043 ms
random sha256 keys -> scattered pages     rows=277  median= 205 ms  perRow= 0.740 ms
```

The ledger's primary key is a random digest, so each insert lands on a different B+tree leaf page. Once the
table's total bytes exceed what the instance can keep readable (128 MB `innodb_buffer_pool_size`, shared with
the capture log `L` and every table's journal `J`), each of those page touches becomes a disk read.

That is why `LedgerSizeCurveProbe` is flat and `LedgerKeyOrderProbe` is not: a 270 MB probe table still fits
in the host page cache, so its random keys are cheap; the 1.35 GB real ledger does not.

## Consequence

This is a *retention* problem wearing a driver problem's clothes. `pekko_sync_cdc_group_ledger` had 730,405
rows with 100% of them past the configured `ledger-retention-minutes = 60`, because a `BEFORE DELETE`
trigger raised `SQLSTATE 45000` and the apply engine swallowed it. See
[`2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../../../docs/zh/research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)
§4f and `common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql`.

`LedgerKeyOrderProbe` deliberately leaves its rows in place, because the ledger forbids `DELETE` by design in
a deployment that keeps the immutability trigger. Clean up with a prefix-scoped delete only after applying
the retention migration.
