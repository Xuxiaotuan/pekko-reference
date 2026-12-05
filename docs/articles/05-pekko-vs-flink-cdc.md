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

Measured on the multi-pod Kubernetes deployment (`2x pekko-cdc-capture` active/warm-standby + `2..4x pekko-cdc-worker` pods vs. Flink 1.20 + Flink CDC 3.6 JobManager + 2x TaskManagers under identical CPU/Memory cgroup limits):

| Metric | Flink CDC 3.6 (JM + 2x TM) | Pekko CDC (Capture + 2x Worker) | Observed Advantage & Operational Impact |
| :--- | :--- | :--- | :--- |
| **Minimum Resident Cluster RAM (Idle, 100 Tables)** | `~2.6 GiB` (`1 GiB JM + 2x 800 MiB TM` managed/JVM memory) | **`~540 MiB`** (`~210 MiB Capture + 2x ~165 MiB Worker` RSS) | **~4.8x lower baseline memory footprint** |
| **Upstream Binlog Dump Connections (100 Tables + Dynamic Add)** | `1..N` (extra transient dump sessions during newly-added-table catch-up if unpooled) | **Strictly `1`** | Zero extra replication dump threads on OLTP master |
| **Dynamic New-Table Onboarding Latency (API to First Row)** | `8s – 35s` (savepoint/restart or newly-added-table discovery scan) | **`~320 ms`** (`POST /api/v1/cdc-tasks` -> `B` bound -> scan) | Instantaneous on-demand table provisioning |
| **End-to-End Incremental P50 / P99 Latency (Hot Artery Push)** | `280 ms / 1,150 ms` (bounded by sink flush / checkpoint interval where applicable) | **`178 ms / 410 ms`** (`94.59%` Artery direct-push hit rate) | Sub-200ms P50 without polling State DB |
| **Capture Node Crash Failover Time** | `12s – 28s` (JobMaster failure detection + full TaskManager topology restart) | **`~542 ms`** (`CaptureDomainSharding` warm-standby + `GET_LOCK` handoff) | **20x–50x faster capture failover** |
| **State DB Journal IOPS Under 5,000-Row Burst (37 Batches)** | N/A (RocksDB/DFS checkpoint I/O) | **`7` journal writes** (`30/37` coalesced = **`81.1%` reduction**) + **$O(1)$ `DROP PARTITION`** log GC | Protects State MySQL from write & delete amplification |

### 3.2 Controlled Head-to-Head Suite Results ([`PekkoVsFlinkNicheBenchmarkSpec.scala`](../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoVsFlinkNicheBenchmarkSpec.scala) & [`PekkoCdcE2EComparisonSpec.scala`](../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoCdcE2EComparisonSpec.scala))

Reproducible automated benchmarks comparing Pekko CDC's sharded execution model against static-slot / global-barrier execution under skewed multi-table workloads:

| Benchmark Scenario | Static Operator / Global-Barrier Baseline | Pekko CDC Sharded Engine | Physical Root Cause |
| :--- | :--- | :--- | :--- |
| **1,000 Registered Tables (950 Cold, 50 Active)** | 1,000 resident state entries + fixed operator buffers held permanently | **950 cold tables passivated (`0` Actor instances in heap)**; `< 2 ms` transparent wake on write | `ClusterSharding.Passivate` evicts idle entities to B+Tree metadata |
| **Poison-Pill Incompatible DDL on 1 of 20 Tables** | Global pipeline exception stalls/restarts all 20 tables (`0%` healthy progress during crash loop) | **19 healthy tables sustain `100%` throughput (`0` dropped/delayed batches)**; 1 table `PAUSED` | Per-table `TableActor` supervision + `TargetSchemaEvolver` fail-closed isolation |
| **Parallel Fast-Snapshot (`1 -> 4` Worker Parallelism)** | Scales with split readers up to fixed slot count | **`3.4x` throughput speedup** with byte-identical Merkle completion root | `SnapshotChunkWorker` + `Receptionist` dynamic cluster fan-out |
| **PK-Hash Bucketed Target Apply (`apply-parallelism = 4`)** | Single-writer per split/subtask | **`2.9x – 3.5x` target upsert speedup** while preserving per-key causal order | Disjoint `hash(PK) mod P` JDBC batch transactions + atomic `group_ledger` |

---

## 4. Four Physical Explanations & Honest Engineering Tradeoffs

1. **Why Memory Drops by ~4.8x**: Flink reserves managed off-heap memory segments, network shuffle buffers, and RocksDB block caches sized for shuffle-heavy relational operators (` HashJoin`, `WindowAggregate`). Pekko CDC executes pure stateless pass-through batching per `TableActor` and evicts cold tables after 30 minutes of silence.
2. **Why Capture Failover Takes ~542ms Instead of ~20s**: Both `pekko-cdc-capture` pods are already booted inside the Pekko Cluster with warm JIT caches and pre-initialized HikariCP pools; when Pod-1 dies, `CaptureDomainSharding` activates `CaptureDomainActor` on Pod-2 immediately upon `GET_LOCK` release, resuming from `D` in `O(1)` (`<= 256` folded `ACK` frames).
3. **Why Poison-Pill Isolation Is Absolute**: Absence of a global Chandy-Lamport barrier is a feature here, not a bug—because cross-table transactional atomicity is intentionally traded away, Table #1's `J` and `T` never wait on Table #2's `J` and `T`.
4. **When You Should Still Choose Flink CDC**:
   - You need **stateful multi-table stream joins, windowed aggregations, or complex CEP** in flight before landing in the sink;
   - Your target is an analytical lakehouse format (**Apache Iceberg / Paimon / Hudi**) that relies on coordinated global two-phase-commit file manifest commits per checkpoint interval.
   Conversely, when your workload is **multi-table resident OLTP-to-OLTP / operational data mirror synchronization** demanding **minimal cluster footprint, single upstream binlog connection, sub-second failover, dynamic per-table lifecycle, and zero cross-table fault propagation**, Pekko CDC's actor-sharded architecture sits in its natural sweet spot.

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
