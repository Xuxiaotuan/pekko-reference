---
title: "全网顶会论文（SOSP/NSDI/SIGMOD/PVLDB）与 GitHub 新锐 CDC 引擎深挖档案"
subtitle: "Global Academic Literature & Frontier Open-Source Engines Survey for Pekko CDC"
author: Xuxiaotuan (xuyinyin)
created: 2026-12-06 21:47
updated: 2026-12-06 22:02
label: literature-survey
tags: [CDC, Literature-Survey, Wormhole, Databus, CALM-Theorem, Naiad, Chi, Clonos, DBSP, Sequin, PeerDB, SeaTunnel, OLake, Feldera, Materialize]
baseline: "Xuxiaotuan/pekko-reference @ f571524"
---

# 全网顶会论文与 GitHub 新锐 CDC / 流引擎深度调研档案

> **系列档案导航（Pekko CDC 研究与演进全集）**：
> - **核心学术论文**：[2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md](2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md)
> - **全景演进路线图（P1–P8）**：[2026-12-06-pekko-cdc-roadmap.md](2026-12-06-pekko-cdc-roadmap.md)
> - **工业主流四强横评**：[2026-12-06-pekko-cdc-industrial-engines-comparison.md](2026-12-06-pekko-cdc-industrial-engines-comparison.md)
> - **顶会论文与全网新锐深挖（本文）**：8 篇顶会经典/前沿论文 + 7 个 GitHub 异构新物种
> - **第一阶段（P1–P3）落地设计详规**：[2026-12-06-pekko-cdc-phase1-implementation-spec.md](2026-12-06-pekko-cdc-phase1-implementation-spec.md)

---

## 一、八篇必读顶会论文谱系：计算机科学坐标系中的 `Pekko CDC`

```mermaid
flowchart TD
    subgraph LogPubSub["第一脉：日志中继与内联信标 (Capture & SharedLog L)"]
        Databus["LinkedIn Databus (SoCC '12)<br/>Relay Buffer + Bootstrap 解耦"]
        Wormhole["Meta Wormhole (NSDI '15)<br/>MySQL Binlog 内联 Datamarkers"]
        Chi["Microsoft Chi (PVLDB '18)<br/>控制面消息内联进数据流通道"]
    end

    subgraph RecoveryMath["第二脉：去全局屏障与无锁一致性证明 (T < J < L < D)"]
        CALM["UC Berkeley CALM 定理 (CACM '20)<br/>逻辑单调性 <=> 无需 2PC/XA 协调"]
        Naiad["Microsoft Naiad (SOSP '13)<br/>Antichain 反链偏序进度追踪"]
        Clonos["TU Delft Clonos (SIGMOD '21)<br/>局部因果恢复 vs 全局回滚"]
    end

    subgraph AlgebraBackfill["第三脉：增量变更代数与无阻塞回填 (Snapshot & Fold)"]
        DBSP["Feldera DBSP (PVLDB '23 Best Paper)<br/>Z-Set (+1/-1) 阿贝尔群增量代数"]
        RW["RisingWave (DEBS '22 / VLDB 工业实践)<br/>快照与实时流解耦回填"]
    end

    LogPubSub --> Pekko["Pekko CDC (pekko-reference)"]
    RecoveryMath --> Pekko
    AlgebraBackfill --> Pekko
```

### 1. Meta `Wormhole`（USENIX NSDI 2015）—— 源库控制围栏 `pekko_capture_control` 的工业鼻祖
- **文献出处**：Yogeshwer Sharma, Philippe Ajoux, Petchean Ang, ..., Robbert van Renesse, et al., *"Wormhole: Reliable Pub-Sub to Support Geo-replicated Internet Services"*, **USENIX NSDI 2015**, pp. 189–202 (`https://www.usenix.org/conference/nsdi15/technical-sessions/presentation/sharma`).
- **核心思想**：无状态捕获中继 + **Datamarkers（数据流内联信标）**：直接向源端 MySQL 写入轻量特殊标记事务使其物理嵌入 Binlog 字节流，对齐快照边界、Schema 演进与端到端延迟探针。
- **对标与启发**：源库 `pekko_capture_control` 写入 `B / LOW / HIGH / F / STOP` 与 Datamarkers 同构；进一步衍生出路线图 **P6（`Heartbeat Datamarker` 零业务写入新鲜度水位证明）** 与 **P7（双围栏在线校验）**。

### 2. LinkedIn `Databus`（ACM SoCC 2012）—— 共享中继日志解耦快慢消费者的奠基之作
- **文献出处**：Shirshanka Das, Chavdar Botev, Kapil Surlaker, et al., *"All aboard the Databus!: LinkedIn's scalable consistent change data capture platform"*, **ACM SoCC 2012**, Article 18 (`https://doi.org/10.1145/2391229.2391247`).
- **核心思想**：内存环形缓冲 `Relay` + 落后消费者回退 `Bootstrap Server`。
- **对标与超越**：`Pekko CDC` 以 `Artery 内存快路 + MySQL RANGE(seq) 持久分区日志 L + prevSubscriptionSeq 单链表自愈`，彻底消除了 Databus 环形缓冲溢出被迫重做全表 Bootstrap 的重型惩罚。

### 3. UC Berkeley `CALM 定理`（Communications of the ACM 2020）—— 免 XA / 免全局 Barrier 的充要代数条件
- **文献出处**：Joseph M. Hellerstein and Peter Alvaro, *"Keeping CALM: When Distributed Consistency is Easy"*, **CACM**, Vol. 63, No. 9, pp. 72–81, 2020 (`https://arxiv.org/abs/1901.01930`).
- **核心思想**：分布式程序存在免协调一致性实现 $\Longleftrightarrow$ 状态转移算子在并半格（Join-Semilattice）上逻辑单调递增；仅在非单调有序点（Points of Order）需局部协调。
- **对标与沉淀**：已作为**推论 1** 正式载入论文 §7.1，严格解释了 $T \prec J \prec L \prec D$ 积半格为何天然免除 XA，以及为何 `pk.d + pk.c` 与 Online DDL 只需单 `TableActor` 内部局部栅栏排空。

### 4. Microsoft `Chi`（PVLDB 2018）—— 反应式流控制面与数据面合一
- **文献出处**：Luo Mai, Kai Zeng, Rahul Potharaju, ..., Shivaram Venkataraman, Paolo Costa, et al., *"Chi: A Scalable and Programmable Control Plane for Distributed Stream Processing Systems"*, **PVLDB**, Vol. 11, No. 10, pp. 1303–1316, 2018 (`http://www.vldb.org/pvldb/vol11/p1303-mai.pdf`).
- **核心思想**：将流算子建模为异步反应式 Actor，控制消息内联进数据通道，在精确序列边界原地重配置（Zero Global Pause）。

### 5. TU Delft `Clonos`（ACM SIGMOD 2021）—— 局部因果恢复替代全局级联回滚
- **文献出处**：Pedro F. Silvestre, Marios Fragkoulis, Diomidis Spinellis, and Asterios Katsifodimos, *"Clonos: Consistent Causal Recovery for Highly-Available Streaming Dataflows"*, **ACM SIGMOD 2021**, pp. 1645–1657 (`https://arxiv.org/abs/2103.00912`).
- **核心思想**：论证全局 Chandy-Lamport 快照下的级联回滚（Cascading Rollback）在大规模多租户流图中的高昂连坐成本，提出算子级局部因果恢复。

### 6. Microsoft `Naiad / Timely Dataflow`（ACM SOSP 2013）—— 反链偏序进度追踪 `Antichain Frontier`
- **文献出处**：Derek G. Murray, Frank McSherry, Rebecca Isaacs, Michael Isard, Paul Barham, and Martín Abadi, *"Naiad: A Timely Dataflow System"*, **ACM SOSP 2013**, pp. 439–455 (`https://dl.acm.org/doi/10.1145/2517349.2522738`).
- **核心思想**：以偏序集上的反链（Antichain）追踪多通道/多源活跃进度前沿，是一维 `Link_buf` 向多源分库分表合流（Fan-In Merge）推广的完备数学工具。

### 7. Feldera `DBSP`（PVLDB 2023 Best Paper & SIGMOD Research Highlight）—— $\mathbb{Z}$-Set 增量变更环代数
- **文献出处**：Mihai Budiu, Tej Chajed, Frank McSherry, Leonid Ryzhyk, and Val Tannen, *"DBSP: Automatic Incremental View Maintenance for Rich Query Languages"*, **PVLDB**, Vol. 16, No. 7, pp. 1601–1614, 2023 (`https://www.vldb.org/pvldb/vol16/p1601-budiu.pdf`).
- **核心思想**：将 `INSERT (+1)`、`DELETE (-1)`、`UPDATE (-old + new)` 统一进 $\mathbb{Z}$-Set 阿贝尔群；直接催生路线图 **P4（批内事务代数归约与零元抵消）**。

### 8. `RisingWave`（ACM DEBS 2022）—— 云原生解耦流数据库与局部性感知回填
- **文献出处**：Yanghao Wang and Zhi Liu, *"A Sneak Peek at RisingWave: A Cloud-Native Streaming Database"*, **ACM DEBS 2022**, pp. 188–189 (`https://github.com/risingwavelabs/risingwave`).

---

## 二、GitHub 七大异构新锐开源框架存档对照表

| GitHub 仓库 | 语言 / 运行时 | 架构亮点与核心绝活 | 对 `Pekko CDC` 的长期对比坐标 |
| :--- | :---: | :--- | :--- |
| **[sequinstream/sequin](https://github.com/sequinstream/sequin)** | **Elixir (BEAM OTP)** | `SlotProcessorServer` (`GenServer`) + `SinkPipeline` (`Broadway` `:partition_by`)；PG 14+ 直接用原生 **`pg_logical_emit_message`** 发零表膨胀心跳（`slot_processor_server.ex:507`） | **最接近的 Actor 同路人**：其 `pg_logical_emit_message` 无表写入心跳可直接赋能我方 PG 捕获与 **P6 新鲜度水位**（零死元组、零 `VACUUM` 负担） |
| **[PeerDB-io/peerdb](https://github.com/PeerDB-io/peerdb)** | **Go + Rust** | ClickHouse 收购：`snapshot_flow.go:233` `ctid` 物理块切片 + `snapshot_activity.go:124` `ExportTxSnapshot` 跨连接共享快照 | PeerDB 在数小时快照期内必须由 `MaintainTx` 一直挂住源库事务（阻塞 PG `VACUUM` 推进 `xmin`）；而我方靠 $(B, F]$ 右覆盖可支持短事务 `ctid` 分块而不长持 `xmin`！ |
| **[apache/seatunnel](https://github.com/apache/seatunnel)** | **Java (Zeta)** | 为摆脱 Flink/Spark 重内存开销自研 **Zeta 引擎**：多表动态线程共享 + Disruptor WAL | 目标场景重叠度高；但 Zeta 仍受限于作业级全局分布式 Checkpoint，无冷表 `0 B` 钝化 |
| **[datazip-inc/olake](https://github.com/datazip-inc/olake)** | **Go** | 零 JVM/Kafka 依赖，单二进制并行切片直写 **Apache Iceberg / Parquet** | 直接启发路线图 **P8（`IcebergParquetApplyEngine` 开放湖仓插件）** |
| **[feldera/feldera](https://github.com/feldera/feldera)** | **Rust** | VLDB 最佳论文 DBSP 官方实现：百万行/秒级 $\mathbb{Z}$-Set 增量物化计算 | 直接启发路线图 **P4（批内事务代数折叠与零元抵消）** |
| **[MaterializeInc/materialize](https://github.com/MaterializeInc/materialize)** | **Rust** | Differential Dataflow + `Upper/Since Frontier` 水位压缩 | 偏序水位压缩与 `Pinned Control Rescue + DROP PARTITION` 互为印证 |
| **[estuary/flow](https://github.com/estuary/flow)** | **Rust + Go** | 无 Broker 对象存储共享日志 `Gazette` + 实时 Schema 投影演进 | 为未来云原生对象存储版 `SharedLogSPI` 提供架构参考 |
