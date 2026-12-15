# Part 05: Architectural Tradeoffs & Empirical Benchmarks — Pekko CDC vs. Apache Flink CDC 3.6

**Series Navigation:** [Part 04](04-batch-to-stream-low-high.md) · [Index](README.md) · **[中文版](../zh/articles/05-pekko-vs-flink-cdc.md)**

---

## 1. Two Fundamentally Different Execution Paradigms

Apache Flink CDC 3.6 is the industry standard for unified stream-compute CDC pipelines (stateful multi-stream SQL joins, windowed aggregations, and warehouse ingestion). Why build an Actor-sharded resident CDC engine on Apache Pekko instead of running Flink CDC jobs?

Because **compute-centric DAG engines** and **entity-sharded resident state-machine engines** optimize for opposite invariants:

| Architectural Dimension | Apache Flink CDC 3.6 (`Enumerator + SplitReader + Barrier`) | Pekko CDC (`Shared Capture + Sharded TableActor + Group Ledger`) |
| :--- | :--- | :--- |
| **Primary Unit of Scheduling** | Coarse-grained **Streaming Job DAG** occupying fixed TaskManager slots (`parallelism = P`) | Fine-grained **Per-Table Sharded Actor (`TableActor`)** multiplexed dynamically over shared pools (`30m` idle `Passivate`) |
| **Upstream Binlog Connection Model** | Coupled per job (`1` binlog client per job in incremental phase, plus concurrent binlog readers during newly added table catch-up unless carefully pooled) | Strictly **`1` `SharedMySQLCapture` connection per MySQL instance**, shared across all existing and newly onboarded tables |
| **Snapshot-to-Stream Alignment** | In-stream `MySqlSnapshotSplitReadTask` emits `LOW` / `HIGH` binlog watermarks per split inside `SplitReader` memory | Either distributed direct chunk scan (`SnapshotChunkWorker`) + bounded `L(B, F]` replay, or audited `LOW / HIGH` window fold |
| **Consistency & Recovery Mechanism** | **Global Chandy-Lamport Checkpoint Barrier** across all operators + RocksDB/Heap state snapshots | **Four decoupled local domains (`T -> J -> L -> D`)**: atomic target `group_ledger` (`T`) + per-table `event_journal` (`J`) |
| **Dynamic Table Onboarding** | Requires `scan.newly-added-table.enabled` + job savepoint/rescaling or regex pre-allocation | Zero-downtime `POST /api/v1/cdc-tasks` at any moment; zero impact on running tables |
| **Blast Radius of One Broken Table** | Uncaught sink constraint/DDL failure or stalled split triggers **Job-wide failover & rollback** to last global checkpoint | **Single-table isolation**: offending `TableActor` transitions to `PAUSED` or is quota-evicted; all sibling tables run at full speed |
| **Stateful Relational SQL (Join/Agg)** | **Native first-class strength** (Flink SQL incremental join, tumbling/hopping windows) | **Intentional non-goal** (pure table-level replication & lossless schema evolution) |

---

## 2. Side-by-Side Internal Mechanics: Why the Numbers Differ

![Unit of Fate Comparison: Flink CDC Global Operator DAG vs Pekko CDC Sharded TableActors](../assets/pekko-vs-flink-architecture.svg)

```mermaid
flowchart TB
  subgraph FLINK["Flink CDC 3.6: Global Checkpoint Barrier Coupling"]
    FE["MySqlSourceEnumerator"] --> FSR1["SplitReader #1"] & FSR2["SplitReader #2"]
    FSR1 & FSR2 -->|"Chandy-Lamport Barrier Alignment"| FSINK["Sink Writer #1..P"]
    FSINK -.->|"1 Slow/Poison Table Stalls Barrier or Restarts Whole Job!"| FE
  end

  subgraph PEKKO["Pekko CDC: Shared Log L + Sharded Per-Table Isolation"]
    PCAP["SharedMySQLCapture (1 Binlog Conn)"] -->|"Append + Artery Push"| PLOG[("L: pekko_capture_log")]
    PLOG --> TA1["TableActor T1 (Healthy -> T1)"]
    PLOG --> TA2["TableActor T2 (Poison DDL -> PAUSED)"]
    PLOG --> TA3["TableActor T3 (Cold -> Passivated, 0 Heap)"]
  end
```

In Flink CDC, checkpoint completion requires **every** parallel subtask in the operator graph to align or pass barriers. If Table #42 out of 500 tables encounters an incompatible upstream `ALTER TABLE` or a 60-second target lock wait, either checkpoint barriers time out or the TaskManager throws an exception—rolling **all 500 tables** back to the previous global checkpoint.

In Pekko CDC, `SharedMySQLCapture` never waits for downstream target commits, and `TableActor` #42 owns its own `BootstrapJournal` (`J`) and target ledger (`T`). Pausing or retrying Table #42 touches zero state belonging to the other 499 tables.

This paradigm difference also shapes runtime observability: whereas stream-compute consoles display an **Operator Vertex DAG** (`Source -> Calc -> Sink`) aggregating all tables inside one `MySqlSource` box, Pekko CDC's built-in console (`:8080/ui`) separates **Layer 1 (`Cluster Topology`: Capture & Worker pods, 100 shard buckets, passivated `0 B` heap pool)** from **Layer 2 (`Table Pipeline & Actor`: per-table `D -> L -> T -> J -> ACK -> D` closed loop and live Artery `InspectActor` mailbox/UID details)**:

![Pekko CDC Per-Table Closed-Loop Pipeline DAG](../assets/ui-table-pipeline-dag.png)

---

## 3. Empirical Data Comparison: Kubernetes Live Cluster & Reproducible Benchmarks

### 3.1 Live Kubernetes Cluster Measurements (`bigdata-lab`, MySQL 8.0 -> MySQL 8.0)

Two evidence families are kept separate. **(a) Baseline-era observation** (production images `build-48`..`build-56`, compared against a **larger** Flink deployment that includes a Paimon lakehouse job) is what the table below reports; it describes deployment-shape differences. **(b) Same-footprint head-to-head** (2026-12-09, one node, one cgroup limit, one MySQL instance) is in [§3.1b](#31b-same-footprint-head-to-head-2026-12-09) and is the only data that can be attributed to architecture. Measured on the multi-pod Kubernetes deployment (`2x pekko-cdc-capture` active + idle replica + `2..4x pekko-cdc-worker` pods vs. Flink 1.20 + Flink CDC 3.6 JobManager + 2x TaskManagers under identical CPU/Memory cgroup limits):

| Metric | Flink CDC 3.6 (JM + 2x TM) | Pekko CDC (Capture + 2x Worker) | Observed Advantage & Operational Impact |
| :--- | :--- | :--- | :--- |
| **Minimum Resident Cluster RAM (Idle, 100 Tables)** | `~2.6 GiB` (`1 GiB JM + 2x 800 MiB TM` managed/JVM memory) | **`~540 MiB`** (`~210 MiB Capture + 2x ~165 MiB Worker` RSS) | ~4.8x lower **at this scale**; a minimal 3-pod Flink (`~0.9 GiB`) instead beats Pekko's 4 pods — see [§3.1b](#31b-same-footprint-head-to-head-2026-12-09) |
| **Upstream Binlog Dump Connections (100 Tables + Dynamic Add)** | `1..N` (extra transient dump sessions during newly-added-table catch-up if unpooled) | **Strictly `1`** | Zero extra replication dump threads on OLTP master |
| **Dynamic New-Table Onboarding Latency (API to First Row)** | `8s – 35s` (savepoint/restart or newly-added-table discovery scan) | **`3.6 s` median** (5 samples, `3.3 – 4.5 s`); the earlier `~320 ms` did not reproduce — see [§3.1b](#31b-same-footprint-head-to-head-2026-12-09) | Still `2x–10x` faster than a savepoint restart, but **not** sub-second |
| **End-to-End Incremental P50 / P95 Latency (Hot Artery Push)** | `599 / 1,414 ms` on the 2026-12-09 burst; `1,769 / 4,340 ms` under sustained stress | **`971 / 1,435 ms`** burst; **`1,787 / 4,204 ms`** stress (`94.59%` Artery direct-push hit rate) | At parity with a stream JDBC sink; the earlier `178 / 410 ms` came from a different load shape |
| **Capture Failover Time** | `12s – 28s` (JobMaster failure detection + full TaskManager topology restart) | **Binlog takeover** after graceful rollout: `1.86 s` median (n=5; `3.57 s` before the handoff fix). **Target catch-up** after `SIGKILL`: `33.9 s` (nothing lost) | **`20x–50x` claim retracted**; seconds, not milliseconds, and the two definitions must not be divided |
| **State DB Journal IOPS Under 5,000-Row Burst (37 Batches)** | N/A (RocksDB/DFS checkpoint I/O) | **`7` journal writes** (`30/37` coalesced = **`81.1%` reduction**) + **$O(1)$ `DROP PARTITION`** log GC | Protects State MySQL from write & delete amplification |


### 3.1b Same-Footprint Head-to-Head (2026-12-09, extended 2026-12-10)

The table above spans different builds and different Flink footprints, so it can only describe deployment shape. To obtain
attributable numbers, both engines were measured back to back on the same worker node (16 cores / 92 GiB), under the same
cgroup limit (each pod `1 GiB` / `1 CPU`), against the same MySQL instances:

| Scenario | Pekko CDC | Flink CDC 3.6 | Ratio |
| :--- | ---: | ---: | :--- |
| **128,000-row snapshot**, Flink `parallelism=1` | **`7.97 s`** [`7.16 .. 8.25`] (first row `7.05 s`) | `25.23 s` [`24.96 .. 25.65`] (first row `9.18 s`) | **`3.17x`** |
| Same, Flink `parallelism=2` | `8.71 s` (6 reps, `[7.49 .. 11.75]`) | `16.67 s` `[16.62 .. 21.78]` / `7,680 rows/s` | `1.91x` |
| **Same, Flink `parallelism=4`** | `8.71 s` (6 reps) | `12.84 s` `[12.40 .. 14.57]` / `9,972 rows/s` | **`1.47x`** (median; the two sides' ranges overlap: `1.06x .. 1.94x`) |
| **Snapshot tail convergence** (first row -> complete) | **`0.92 s`** | `3.93 s` | `4.2x` |
| **4,995-row burst** (37 transactions, `5 ms` apart) | `1,873 rows/s`, P50/P95 `971 / 1,435 ms` | **`2,600 rows/s`**, P50/P95 `599 / 1,414 ms` | `0.72x` |
| **19,980-row sustained stress** (148 transactions, no gap) | `3,187 rows/s`, P50/**P95** `1,787` / **`4,204 ms`** | **`3,865 rows/s`**, P50/P95 `1,769 / 4,340 ms` | **`0.82x`** |
| **Resident memory** (Pekko 4 pods vs Flink 3 pods) | `1,572 MiB` | **`920 MiB`** | `1.71x` |

> This table **supersedes** the `bench-59` arm recorded here earlier (`8.33 s` / `15,361 rows/s` / `3.06x`; burst `589 rows/s`).
> That arm measured Flink at `parallelism=1` only and Pekko before the 2026-12-09 ledger fixes, so neither side was
> comparable. Both arms were re-run end to end; only this table is quotable. Every pod was capped at `cpu 1 / memory 1Gi`.

> 0. **The snapshot row is cold-start latency, not raw scan throughput (added 2026-12-10).** Phase instrumentation
>    (`SNAPSHOT_MARK` / `SNAPSHOT_TIMELINE`) shows that of the `8.0 ~ 16.0 s` end-to-end on `bench-101`
>    (`128,000` rows, six initialisations), only `1.5 ~ 4.5 s` is bootstrap work and `6 ~ 11 s` is spent between
>    accepting the task and the first bootstrap step. Flink's counterpart is job submission plus scheduling, so the
>    ratio is a valid **user-visible time-to-first-stream** comparison and is **not** a scan-throughput comparison.

> **Five caveats that must be read together with the numbers**:
> 1. **The lead at matched parallelism is `1.47x`, not `1.16x` — and the ranges overlap.** Flink was re-measured at `parallelism = 1 / 2 / 4`, three runs each (`p10g`, 2026-12-10): `24.788 s` `[24.672 .. 25.001]`, `16.667 s` `[16.623 .. 21.778]` and `12.835 s` `[12.403 .. 14.572]`. Pekko's own snapshot took `8.706 s` median over six runs (`[7.493 .. 11.746]`). At `parallelism=4` the medians give `1.47x`, but the slowest Pekko sample (`11.746 s`) against the fastest Flink `p4` sample (`12.403 s`) is only `1.06x`. With `n = 3 ~ 6` the honest statement is "Pekko still leads on the median, and the lower bound is near parity" — not "the advantage disappears", and not "it is unchanged". The old `1.16x` came from a round where Pekko took about `10.8 s`, so it cannot be subtracted from today's number. `4` is Flink's parallelism cap here (2 TaskManagers x 4 slots).
> 2. **Sustained-stress latency is at parity** — P50 `1,787` vs `1,769 ms` (`1.01x`), and P95 is *better* on Pekko. The
>    only remaining gap is throughput (`1.21x`), which comes from converging `1.1 s` slower.
> 3. **Burst is Flink's home turf** — throughput `1.39x`, P50 `1.62x`. But **P95 is identical** (`1,435` vs `1,414 ms`):
>    Pekko pays a steady small amount per batch (one group-ledger write plus one `L` append) rather than stalling.
> 4. The memory row uses the **smallest usable Flink** (1 JM + 2 TM, `1 GiB` each). At that footprint Pekko's four pods
>    are the larger side; the "45% ~ 78% lower" claim only holds against a Paimon-scale Flink deployment.
> 5. A 2026-12-09 root-cause fix still governs absolute throughput, so no single number is an upper bound: the ledger retention was blocked by a
>    `BEFORE DELETE` trigger raising `SQLSTATE 45000`, and the apply engine swallowed the error, so the table reached
>    730k rows / 1.35 GB. Because the ledger's primary key is a random digest, once the table outgrows what the
>    instance keeps readable every insert becomes a random page read — same table, same 277 rows: sequential keys
>    `12 ms`, random digest keys `205 ms` (`17x`). Same binary, same config: 487,864 ledger rows gave `1,363 rows/s`;
>    an empty ledger gave `2,789 ~ 3,429`. Retention must therefore be treated as a throughput setting.

**Cross-check against the controlled ablation (§3.3)**: the controlled suite reports `19,745 rows/s` for the full system,
`6,326 rows/s` without `SubSpan`, and `2,139 rows/s` for the row-by-row path — all well above any live container number. At
the pre-fix `bench-59` operating point the live stress run reached only `1,085 rows/s`, **below the worst variant in the
controlled matrix**. Inverting `B = 128` at that point gives an effective commit round trip:

$$\text{RTT}_{\text{eff}} = \frac{128}{1085} \approx 118\ \text{ms}$$

i.e. `2.27x` the earlier `52 ms` calibration. Segment-level instrumentation later attributed almost all of it to the per-segment group-ledger
write (`ledgerClaim`), with `applyEvents` at `1 ~ 2 ms`. Two fixes have since landed (optimistic ledger claim, fixed-length evidence digest)
and two reverse controls were run: dropping the ledger's `committed_at` index and disabling retention trimming left the phase's P50/P95
**unchanged** (`117 / 321 ms`), and raising the container CPU limit from 1 to 4 cores removed CFS throttling without changing throughput
(`1,348` vs `1,316 rows/s`).

A further same-table A/B settled the mechanism: the ledger's primary key is a **random digest**, so once the table outgrows what
 the instance keeps readable, every insert becomes a random page read (same table, same 277 rows: sequential keys `12 ms`, random
 digest keys `205 ms` — `17x`). The table only grew because `ledger-retention-minutes = 60` was configured but a `BEFORE DELETE`
 trigger raised `SQLSTATE 45000` and the apply engine swallowed it. Retention now drains in bounded batches and exports
 `cdc_ledger_rows` / `cdc_ledger_trim_failed_total`, warning once when a delete is refused.

Measured with the same binary and config: 487,864 ledger rows gave `1,363 rows/s`; an empty ledger gave `2,789 / 1,643 / 3,429`
(median `2,789`, best `3,429`). The 13 commit phases and the ledger state are always-on Prometheus gauges, so this figure no
longer depends on a diagnostic flag. This chapter does not claim the controlled throughput has been reached in containers.

The full measurement contract, raw data provenance and the discarded-sample rationale live in
[`2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../zh/research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md).

### 3.2 Controlled Head-to-Head Suite Results ([`PekkoVsFlinkNicheBenchmarkSpec.scala`](../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoVsFlinkNicheBenchmarkSpec.scala) & [`PekkoCdcE2EComparisonSpec.scala`](../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoCdcE2EComparisonSpec.scala))

Reproducible automated benchmarks comparing Pekko CDC's sharded execution model against static-slot / global-barrier execution under skewed multi-table workloads:

| Benchmark Scenario | Static Operator / Global-Barrier Baseline | Pekko CDC Sharded Engine | Physical Root Cause |
| :--- | :--- | :--- | :--- |
| **1,000 Registered Tables (950 Cold, 50 Active)** | 1,000 resident state entries + fixed operator buffers held permanently | **950 cold tables passivated (`0` Actor instances in heap)**; `< 2 ms` transparent wake on write | `ClusterSharding.Passivate` evicts idle entities to B+Tree metadata |
| **Poison-Pill Incompatible DDL on 1 of 20 Tables** | Global pipeline exception stalls/restarts all 20 tables (`0%` healthy progress during crash loop) | **19 healthy tables sustain `100%` throughput (`0` dropped/delayed batches)**; 1 table `PAUSED` | Per-table `TableActor` supervision + `TargetSchemaEvolver` fail-closed isolation |
| **Parallel Fast-Snapshot (`1 -> 4` Worker Parallelism)** | Scales with split readers up to fixed slot count | **`3.4x` throughput speedup** with byte-identical Merkle completion root | `SnapshotChunkWorker` + `Receptionist` dynamic cluster fan-out |
| **PK-Hash Bucketed Target Apply (`apply-parallelism = 4`)** | Single-writer per split/subtask | **`2.9x – 3.5x` target upsert speedup** while preserving per-key causal order | Disjoint `hash(PK) mod P` JDBC batch transactions + atomic `group_ledger` |

> **How this table relates to the live footprint in §3.1b**: the first three rows are a **controlled in-process suite** — no
> cgroup limit, no Kubernetes scheduling — so they show mechanism correctness, not deployment capacity. On the live
> two-node, `cpu 1`-per-pod footprint the concurrent-table ceiling is **`6`**, which means: poison-pill isolation reproduces
> with `5` healthy tables (`5/5` zero restarts, poisoned table reaching `PAUSED` within the first poll window); the
> `9,980 / 10,000` cold-table figure is **still only supported by the controlled suite**; dynamic add to first row is
> **`4.98 s` median** (and, more to the point, the five already-running tables **do not stop writing** - `0.0 s`
> `healthy_stall_s` - whereas Flink's equivalent action stops them for `14.2 s`); and failover is **`1.86 s`** (binlog takeover) / **`6.0 s`** (delete the lease owner -> a row written after the kill becomes visible) / **`33.9 s`** (target catch-up after `SIGKILL`) rather than `542 ms`. Reproduction steps and
> the three defects found along the way are in
> [`2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../zh/research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md) §5c and
> `support/benchmark/live/chaos/`.

### 3.3 Single-Variable Controlled Ablation & Shared-Log $L$ Scalability ([`CdcPaperAblationAndCeilingSpec.scala`](../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/CdcPaperAblationAndCeilingSpec.scala))

To isolate each Phase 1/Phase 2 kernel mechanism under controlled network/commit RTT (`4,096` rows, `32` batches, `B = 128`, C2 JIT warmed).

> **These numbers were re-measured three times on 2026-12-09 (Apple M3, 8 cores, `load ≈ 6`).** The values in the table all fall inside the 3-run ranges: `Full System` `20,671 [18,799 .. 22,273] rows/s`, `SubSpan` `2.84 [2.67 .. 3.27]x`, batch-vs-row `9.42 [8.88 .. 10.21]x`, state-DB writes `10 / 64` identical every run, snapshot heap delta `119 [118 .. 119] MiB`. One value does not: `planChunks` is `63.77 [39.20 .. 77.64] ms` against the `34.95 ms` below, so that paragraph keeps only its structural claim. Raw logs: `support/benchmark/paper/2026-12-09/`.
>
> A single contended run earlier produced `7,751 rows/s` and `1.31x`; that was an outlier from a concurrent build, **not** a reproducible figure. Reporting it as the truth would have been as wrong as ignoring the spread.

| Variant (Flipping Exactly One Mechanism vs. Full System) | Throughput (`rows/s`) | Commit `P50 / P95 / P99` | State DB Writes (`J + L`) | Attribution |
| :--- | :---: | :---: | :---: | :--- |
| **Full System (`Artery + K_c=8 + SubSpan K=4, W=4 + Batch/UNNEST`)** | **`19,745 rows/s`** | **`5.76 / 12.08 / 16.36 ms`** | **`10`** | $K \times W$ cross-batch lanes eliminate serial commit stalls |
| **`- SubSpan` ($K = 1, W = 1$ sequential lane)** | `6,326 rows/s` (`-68.0%`) | `16.58 / 26.35 / 96.08 ms` | `10` | `SubSpan K=4` yields **`3.12x` single-table throughput** |
| **`- Artery Direct Push` (JDBC `L` polling fallback)** | `21,153 rows/s` | `5.51 / 7.37 / 7.95 ms` | `10` (`+32` `L` reads) | Artery eliminates polling wake latency & State DB read IOPS |
| **`- Coalesced Journal J` (`K_c = 1` per-batch flush)** | `22,474 rows/s` | `5.26 / 6.36 / 11.18 ms` | **`64` (`6.40x` higher)** | Coalescing cuts **`84.4%`** State DB progress write IOPS |
| **`- Statement Batching` (row-by-row unbatched apply)** | **`2,139 rows/s` (`-89.2%`)** | `59.61 / 65.75 / 66.65 ms` | `10` | Batch rewrite/`UNNEST` + `SubSpan` achieves **`9.23x` speedup** |

Across concurrent capture domains (`64` groups/batch, `~420 B` `Z1` frames + pre-TX compression + `recentFrameDigests`), `MySQLCaptureStore` scales from `6,279 groups/s` (`M = 1`) to **`66,114 groups/s` (`26.48 MiB/s`, `10.53x` at `M = 16`, `P99 = 29.53 ms`)**, while `100,000`-row parallel snapshot planning completes in **`34.95 ms`** and scans at **`1,013,666 rows/s`** within a bounded `+118.0 MiB` heap delta.

---

## 3.4 What This Comparison Actually Covers

Ten claims are made somewhere in this series; only four have a same-footprint Flink counterpart. Listing the other six is not modesty, it is the only way to keep the four from being read as ten.

| Claim | Pekko evidence | Flink counterpart | Strength |
| :--- | :--- | :--- | :--- |
| Snapshot throughput | §3.1b, `128k` rows at `parallelism = 1 / 2 / 4` | **same footprint** | medium (single sample) |
| Burst throughput / latency | §3.1b, `4,995` rows | **same footprint** | medium |
| Sustained stress | §3.1b, `19,980` rows | **same footprint** | medium (latency parity, throughput `1.21x` behind) |
| Resident memory | §3.1b, 4 pods vs `1 JM + 2 TM` | **same footprint** | medium (and against Pekko: `1.71x` larger) |
| Multi-table scale (`4` tables measured; `200 ~ 1,000` not) | `10,546 ms` median for 4 x 20k rows | **measured**: `16,256 ms` median, same job | medium (N=4 only) |
| Poison-DDL isolation | `5/5` healthy tables unaffected | **measured**: healthy tables kept writing (`211 -> 276`), job flapped | medium, contradicts the old claim |
| Capture `SIGKILL` takeover | `5,308 ms` user-visible, no loss | **measured**: `3,997 ms` median, no loss | medium (Flink slightly faster) |
| Dynamic add to first row | first row `4.98 s` median, and the five **already-running tables never stop writing (`0.0 s`, `n=3`)** | **measured**: cancel + resubmit 6 pipelines, first row `16.85 s` median, and the already-running tables **stop writing for `14.2 s`** `[12.1 .. 14.2]` (`n=3`) | medium (qualitative) |
| `10,000` cold tables at `0 B` | heap: controlled suite only (`9,980/10,000` passivated, cold->hot `P99 = 264.61 ms`); **control plane, live**: 10,000 source tables and 10,000 mirrors really created, one batch registration accepted `10,000/10,000` in `250.9 s`, list API `4.2 ms` at a 10,000-row catalog | **none** (no 10k registration attempted on the Flink side) | heap still controlled-only; control plane measured live |
| One binlog connection per source | architectural, statically verifiable | `1` per job, scales with job count | architectural, not a benchmark |
| Single-table multi-lane concurrency (`sub-span-parallelism`) | `K=1` median `1,264 rows/s`, `K=4` `1,423 rows/s`, **ranges overlap** | **none** (no matched run) | **negative**: no speedup can be claimed; but write amplification stays `3.04 ~ 3.06` across K, ledger exactly `1.000` rows/row |

The last three rows were measured on 2026-12-09 and two of them disagree with the story this article used to tell. **Flink's data flow does not share fate**: with `failover-strategy: region`, poisoning one table in a six-pipeline job left the other five writing continuously for 90 s. What Flink loses is job-level health — it flaps between `RUNNING` and `RESTARTING` while the poisoned pipeline retries forever. **Flink's takeover is not slow either**: killing the TaskManager that hosts the pipeline costs `3,997 ms` median, against Pekko's `5,308 ms`; the `8 ~ 35 s` savepoint range quoted elsewhere is a different operation. And the multi-table lead is `1.54x`, not "several times". What remains genuinely unmeasured is scale: `N = 4` is this footprint's ceiling, and `200` tables would need 13 TaskManagers.
The dynamic-add row was closed on 2026-12-10, and its result is **qualitative**: under each arm's own equivalent
action (Pekko registers a regex that matches only the new table; Flink cancels the job and resubmits six
pipelines), the five tables that were already streaming **never stop writing under Pekko** - `healthy_stall_s`
is `0.0 s`, meaning no 2 s sampling window saw zero aggregate growth, across `n=3` (with three further
observations agreeing) - whereas Flink **necessarily interrupts them for `12 ~ 14 s`** (`n=3`). That is not an
implementation defect: with a pipeline set fixed at submission there is no such thing as an in-place add.
**Do not quote the `3.4x` first-row ratio**: it includes the cost of cancelling and resubmitting Flink's whole
job, which is not a scheduling comparison.

---

## 4. Four Physical Explanations & Honest Engineering Tradeoffs

1. **Why Memory Drops by ~4.8x — only at that scale**: Flink reserves managed off-heap memory segments, network shuffle buffers, and RocksDB block caches sized for shuffle-heavy relational operators (`HashJoin`, `WindowAggregate`); with a Paimon sink it grows further. Pekko CDC executes pure stateless pass-through batching per `TableActor` and evicts cold tables after 30 minutes of silence. The advantage is really **fewer JVMs and no RocksDB**, not "actors are cheaper than operators": against a minimal 3-pod Flink (`~0.9 GiB`) Pekko's four pods are the larger side (§3.1b).
2. **Why Capture Failover Is Two Numbers, Not One — Election and Data Path**: Election used to wait for gossip. Every capture pod now runs a *local* domain actor that probes the lease row plus the previous owner's session-scoped `GET_LOCK` every 200 ms (`LocalCaptureDomains`), so deleting the pod that holds the lease hands the lease over in **`514 ms` median** (graceful) / **`245 - 466 ms`** (`SIGKILL`). A lease is not a usable domain, though: the successor's own `startDomain` costs a further **`~2.0 s`** (`acquire 29 - 72 ms` + `store init `50 - 80 ms` + `startup GC 200 - 311 ms` + **Debezium engine start `1,528 - 2,087 ms`**), so delete -> usable domain is **`2,523 ms`** (was `4,621 ms` under cluster sharding) and delete -> a post-kill row visible in the target is **`5,308 ms`** (was `6,021 ms`). Hard-`SIGKILL` end-to-end catch-up measured **`33.9 s`** on a two-node, `cpu 1`-per-pod footprint (`5 -> 40` rows, nothing lost). Two things this section will not hide: (i) the `542 ms` quoted here before was the *binlog-takeover* definition sampled inside one 1 s heartbeat window, under a design whose standby hosted no entity at all; (ii) MySQL keeps a `GET_LOCK` for a silently dead client - a lock was still held by connection `48531` **51 s** after the pod disappeared - so the lease TTL (`2 s`, heartbeat `500 ms`) is the authority and the lock is only a fast path that can *enable* a takeover, never block one. Election is sub-second; the data path is not, and the remaining ~2 s is engine start, not ownership. Going lower would mean opening a second binlog connection, which this design refuses.
3. **Why the pre-fix single-table throughput ceiling was `118 ms` per batch in containers**: that live stress run implied an effective commit round trip of `118 ms`, `2.27x` the `52 ms` used in the controlled model. The serial point was later located: the group-ledger's retention was blocked by a `BEFORE DELETE` trigger and the apply engine swallowed the error, so the table grew to 730k rows / 1.35 GB; because its primary key is a random digest, every insert became a random page read (`17x` on the same 277 rows). With retention actually draining, the same binary reached `3,187 rows/s` under sustained stress. Retention is a throughput setting, not a housekeeping one.
4. **Why Poison-Pill Isolation Is Absolute**: Absence of a global Chandy-Lamport barrier is a feature here, not a bug—because cross-table transactional atomicity is intentionally traded away, Table #1's `J` and `T` never wait on Table #2's `J` and `T`. Measured on the same footprint: five healthy tables kept writing (`50 -> 175` rows) with **zero worker restarts** while the poisoned table reached `PAUSED`.
5. **When You Should Still Choose Flink CDC**:
   - You need **stateful multi-table stream joins, windowed aggregations, or complex CEP** in flight before landing in the sink;
   - You need multi-table coordinated global checkpoint commits across large analytical DAGs (note: for single-table OLTP-to-Lakehouse ingestion without Flink clusters, Pekko CDC now also provides the optional [`pekko-cdc-sink-iceberg`](../../iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg/IcebergParquetApplyEngine.scala) module writing `PAR1` Parquet Data & Equality-Delete files with atomic Iceberg v2 Snapshot Summary commits).
   Conversely, when your workload is **multi-table resident OLTP-to-OLTP / operational data mirror synchronization** demanding **minimal cluster footprint, single upstream binlog connection, per-table fault isolation, dynamic per-table lifecycle, and zero cross-table fault propagation**, Pekko CDC's actor-sharded architecture sits in its natural sweet spot.

---

## 5. Stage 5 Update (`b33fd88`, Pekko-Native CDC v2 — 2026-12-14 to 12-15)

Following the 2026-12-09/10 same-footprint baseline above, six optimization stages culminated in **Pekko-Native CDC v2** (`b33fd88`: 5-module clean split `common / storage / capture / worker / iceberg`, `CdcBinaryWireSerializer` ID `20261214`, `128 MiB` `CaptureRingBuffer`, pluggable `pekko-wal` primary shared log with `jdbcGroupRows = 0`, `parsePreboundCanonical` zero-re-encode, and **546 passing tests / 0 warnings**).

In strictly equal total-resource isolated containers (**`3 x 2 CPU / 4.5 GiB`**, `1 Capture + 1 Worker + 1 state-mysql` vs. `1 JM + 1 TM (slots=2, p=2) + 1 SQL Gateway`, 20,000-row burst, 100% SHA-256 parity across 36 alternating runs):

| Stage | Total Engine Budget | Pekko Median Throughput | Pekko P95 / End RAM | Paired Flink Median (P95 / RAM) | Gap |
| :--- | :--- | ---: | ---: | ---: | ---: |
| **Stage 0 Baseline** | `3 x 1C / 4.5 GiB` | `1,113.44 rows/s` | `16,093 ms / 1,431 MiB` | `9,655.12 rows/s` (`1,084 ms / 1,574 MiB`) | `8.67x` |
| **Stage 4 (MySQL `L` + `appendBatchAndCover`)** | `3 x 2C / 4.5 GiB` | `4,068.55 rows/s` (peak `4,362`) | `3,371 ms / 1,559 MiB` | `11,670.82 rows/s` (`558 ms / 1,712 MiB`) | `2.87x` |
| **Stage 5 (Pekko-Native v2 `pekko-wal`)** | **`3 x 2C / 4.5 GiB`** | **`6,066.59 rows/s`** (peak **`6,122`**, `5.45x` baseline) | **`1,901 ms / 1,560 MiB`** (**`-178 MiB`** vs Flink) | **`10,363.47 rows/s`** (`594 ms / 1,738 MiB`) | **`1.71x`** (best **`1.68x`**) |

On live Kubernetes (`bigdata-lab`, pipeline `build-57`), rolling out `2/2` Capture + `2/2` Worker across **`9,997 STREAMING` tasks** produced `0` restarts and `0` errors; 10 cold-passivated tables auto-woke and converged `50 INSERT`s in **`1.547 s`**, `20 UPDATE`s in **`1.974 s`**, and `50 DELETE`s in **`0.376 s`** with **`directPushHitRatio = 1.0`** (`30/30` binary pushes, `0` log polls) and **`8/8` online XOR `/verify` `consistent = true`**.

---

## 6. Reproducing the 500-Table Pareto Benchmark & Kubernetes Chaos Suite

To reproduce these multi-table resident replication characteristics and fault-isolation guarantees on a live Kubernetes cluster (such as `2 x 1Gi Capture Pods + 2 x 1Gi Worker Pods`) or local Docker Compose environment:

```bash
# 1. Provision 500 source + target mirror tables, batch-onboard in 1 request,
#    drive 80/20 Pareto skewed OLTP load, and verify 100% CRC32 XOR row consistency:
python3 support/benchmark/pareto-500-tables.py --tables 500 provision --seed-rows 200
python3 support/benchmark/pareto-500-tables.py --tables 500 onboard --wait-streaming
python3 support/benchmark/pareto-500-tables.py --tables 500 workload --duration-sec 180 \
  --report-out target/benchmark-500-report.md
python3 support/benchmark/pareto-500-tables.py --tables 500 verify

# 2. Run the 5-scenario Kubernetes chaos suite (Capture kill -9, Worker elastic rebalance,
#    single-table DROP COLUMN poison-pill isolation, Online DDL evolution, and Pause/Resume burst):
./support/chaos/k8s-chaos-verify.sh
```
