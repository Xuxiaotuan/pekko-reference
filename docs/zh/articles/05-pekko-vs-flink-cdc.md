# Pekko CDC 内核剖析（五）：路线裁决与实测对照——表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图

作者：xuyinyin
[系列导读](README.md) · [第一篇：执行模型与资源边界](01-why-pekko-for-resident-cdc.md) · [第二篇：行变更生命周期](02-source-and-recovery-contract.md) · [第三篇：崩溃恢复与 Purge](03-real-mysql-journal-failure.md) · [第四篇：无锁转流与多版本 Schema](04-batch-to-stream-low-high.md) · [第五篇：与 Flink CDC 的路线对照](05-pekko-vs-flink-cdc.md)

前四篇把 Pekko CDC 从双角色分片拓扑、确定性事件组 $I_g$ 与 $K=4$ 子通道流水线、跨存储域 `D / L / J / T` 崩溃恢复与双条件裁剪，到无锁 `[B, F]` 转流与多版本 Schema 切批的每一处源码细节都拆开看了一遍。来到收官篇，我们把这套架构放回工业界最成熟的参照系——与广泛部署的 **Apache Flink CDC 3.x**（源码对照固定为 `release-3.6.0` `flink-connector-mysql-cdc`，运行时基于 Flink 1.20）做一次**类级别源码架构对照、全维度实测数据对账与物理成因剖析**。

这两套引擎绝不是简单的“谁快谁慢”，而是对同一个分布式第一性问题作出了截然相反的顶层架构裁决：**当一套常驻系统同时承载成百上千乃至上万张 MySQL 表的全量快照与实时增量同步时，一致性协调、状态持久化与故障恢复的最小命运单元（Unit of Fate），究竟应该设在“作业算子图级（Job / Pipelined Region）”，还是设在“单表实体级（Sharded `TableActor`）”？**

## 0 核心结论与全维度对账总表

先把两套架构的内核机制取向与截至 **2026 年 12 月 15 日（`b33fd88`，Pekko-Native CDC v2）** 的全部实测结果浓缩成一张总表（每一项数字均附带严格测试条件与双向优劣边界）：

| 对比维度 | Flink CDC 3.6（全局 Barrier 算子图） | Pekko-Native CDC v2 `b33fd88`（双后端共享日志 `L` + 表级 Actor 状态机） | 实测结论与归因边界 |
|---|---|---|---|
| **最小恢复与调度命运单元** | **Job / 连通 Pipelined Region**（同作业管道共享枚举器与 Checkpoint 周期） | **单张表 `TableActor`**（按 `taskId` 独立寻址、建流、退避、暂停与 `Resync`，可选 `HotShardLoadBalancer` 动态均衡） | Flink 擅长作业级全局一致与有状态计算；Pekko 擅长表级自治生命周期 |
| **捕获与消费耦合方式** | TaskManager 内存队列 + Netty Credit 反压直连（中间零数据库落盘） | 可插拔共享日志 `L`（兼容 `state-mysql` 或 3 副本顺序段 WAL **`pekko-wal`**）+ `128 MiB` `CaptureRingBuffer` + 定制零拷贝 `CdcBinaryWireSerializer`（ID `20261214`）直推 | Flink 省去中间持久化 I/O；Pekko 彻底斩断慢表对源端 Binlog 的反压链，且 v2 已能拔掉数据面 `state-mysql` 瓶颈 |
| **无锁快照合并设计** | `MySqlSnapshotSplitReader` 在 **TM 堆内存**缓存整块 Split（8,096 行）并开临时 Binlog 连接折叠 `[low, high]` | `SnapshotChunkWorker` / `SnapshotWorkPullingCoordinator` 流式分页（1,000 行/页）**直写目标表**，最后顺序回放 `L(B, F]` 右覆盖收敛（空表 `F=B` 直切） | Flink 下游直接拿干净流；Pekko 堆占用恒定极小且免等全局 Checkpoint 切流 |
| **单表突发吞吐（本地严格等总资源，36 次交替运行，SHA-256 全验）** | 单核 `3×1C / 4.5GiB`：**`10,417.77 rows/s`**（P95 `996 ms`）<br/>双核 `3×2C / 4.5GiB`（`p=2`）：**`10,363.47 ~ 11,670.82 rows/s`**（P95 `558 ~ 594 ms`） | Stage 4 双核 `mysql`：**`4,068.55 rows/s`**（`2.87×`）<br/>**Stage 5 双核 `pekko-wal`（`jdbcGroupRows=0`）：`6,066.59 rows/s`（峰 `6,122.22`，`5.45×` 基线，P95 `1,901 ms`）** | **差距从初版 `8.67×` → `2.87×` 压至 `1.71×`（最佳配对 `1.68×`），且内存比 Flink 低 `178 MiB`**；剩余倍数即目标端同事务 64B `group_ledger` 防重账本与 WAL 解耦的精确物理成本 |
| **12.8 万行全量快照建流（K8s 同节点每 Pod `1C/1Gi`）** | `p=1`: `24.788 s` (`5,164 rows/s`)<br/>`p=2`: `16.667 s` (`7,680 rows/s`)<br/>`p=4`: **`12.788 ~ 12.835 s`** (`~10,000 rows/s`) | 2026-12-10 轮（`n=6`）：**`8.706 s`** (`14,703 rows/s`)<br/>2026-12-12 优化轮（`n=6`）：**`3.582 s`** (`35,734 rows/s`，注：Pekko 4 Pod 比 Flink 3 Pod 多 `1C/1Gi` 总配额) | **Pekko 端到端首流收敛更快**（直写免内存 HashMap 缓冲，且切流无需等待 `notifyCheckpointComplete`） |
| **在线动态加表（5 张活跃表运行中接入 `orders_06`）** | 取消并重提含 6 条 pipeline 的 SQL 作业：新表首行 **`16.85 s`**，**原有 5 张运行表停写中位 `14.2 s`** | 原地注册新表：新表首行中位 **`4.98 s`**，**原有 5 张运行表停写 `0.0 s`（6/6 采样零静默窗口）** | **Pekko 定性胜出**：表级动态增删改对在运健康表真正零打断 |
| **单表毒丸 `DROP COLUMN` 故障隔离** | 开启 `failover-strategy: region` 后：**其余 5 张健康表数据面不连坐继续写入**；但坏 pipeline 无限重启导致作业级状态在 **`RUNNING ↔ RESTARTING` 持续翻转** | 故障表 0 重试确定性冻结为 **`PAUSED(schema_incompatible)`**；其余健康表 `0` 重启，集群与任务级健康状态清晰可辨 | 修正早期“Flink 必全表断流”旧结论：**数据面在 `region` 策略下均可存活，核心差异在控制面运维确定性** |
| **进程 `SIGKILL` 故障接管（用户可见行落地 RTO）** | 强杀承载任务的 TaskManager：新写入标记行落地中位 **`3,997 ms`**，零丢失 | 强杀活跃 Capture Pod：租约竞选 **`245 ~ 466 ms`**，嵌入式 Debezium 冷启 `1.5 ~ 2.1 s`，新写入标记行落地中位 **`5,308 ms`**，零丢失 | **Flink 略快约 `1.3 s`**：Pekko 租约选举虽是亚秒级，但需现场拉起新 Debezium Binlog 连接 |
| **常驻内存水位（按规模双向对账）** | K8s 最小 3 Pod：`1,024 MiB`；本地等配额 3 容器双核：`1,712 MiB`；K8s 含 Paimon 湖仓作业：`5,419 MiB` | K8s 高可用 4 Pod：`1,228 ~ 1,670 MiB`；**本地等配额 3 容器双核：`1,559 MiB`（比同轮 Flink 低 `152 MiB`）** | 最小部署下 Flink 少 1 个 Pod 内存更低；等 3 容器及万表稀疏常驻下 Pekko 无 RocksDB / 钝化 `0` 堆占优 |
| **万表目录与千表冷唤醒（K8s 实机验证）** | 同作业监控万表时 `tableSchemas` 与 Split 元数据常驻 JM/TM 堆与 Checkpoint 状态（未在 `1Gi` 小规格跑万表） | **双域 `19,996` 对表同切点对账 `0` 差异**；`10,000` 行目录列表 API `4.2 ms`；**千表冷唤醒与常驻写入均 `1,000/1,000` Artery 直推命中**（冷唤醒中位 `21.7 ~ 23.3 s`，热态 `8.82 s`） | **Pekko 核心主场**：以单源 1 条连接支撑万表级常驻治理 |

下文分四节展开：第 1 节深入两套引擎源码内部，逐类对照全量切分、水位交接、状态快照与拓扑可观测性；第 2 节复盘两套设计在多租户常驻平台上的结构碰撞；第 3 节完整呈现 **K8s 同节点实验、本地 30 轮严格等资源五阶段演进、五组单变量消融矩阵与万表/千表实机测试**，并拆解每组数字背后的底层 I/O 机理；第 4 节坦诚清算自建协议的研发代价并给出三维工程选型判据。

---

## 1 源码级架构对照：Flink CDC 3.6 全局算子图 vs Pekko CDC 表级分片状态机

把两套系统的控制面、全量读取器、增量读取器与一致性落点画在同一张架构比例尺下：

![命运共同体对比：Flink CDC 全局算子 DAG vs Pekko CDC 表级分片 Actor](../../assets/pekko-vs-flink-architecture.svg)

```mermaid
flowchart TB
    subgraph FlinkDesign["Flink CDC 3.6 (release-3.6.0)：全局 Enumerator + 堆内高低水位合并 + Chandy-Lamport Barrier"]
        direction LR
        FE["JobManager: MySqlSourceEnumerator<br/>集中维护 SnapshotPendingSplitsState<br/>(remainingSplits / finishedOffsets / tableSchemas)"]
        FSR["TaskManager: MySqlSnapshotSplitReader<br/>堆内 Map 缓存整块 Split (8096行)<br/>+ 临时 Binlog 连接折叠 [low, high]"]
        FBR["TaskManager: MySqlBinlogSplitReader<br/>单并发拉取物理 Binlog + shouldEmit 水位过滤"]
        FCB["Chandy-Lamport Checkpoint Barrier<br/>对齐 SourceReaderState + 算子状态刷入存储"]
        FSK["下游算子 & Sink<br/>内存流直写 / 2PC 事务提交"]
        FE -->|"派发 MySqlSnapshotSplit"| FSR
        FSR -.->|"等待 notifyCheckpointComplete 后交接"| FBR
        FSR & FBR --> FCB --> FSK
    end

    subgraph PekkoDesign["Pekko-Native CDC v2 (b33fd88)：双后端 L (MySQL / pekko-wal) + 零拷贝线协议 + 表级 Actor 自治"]
        direction LR
        PC["Capture: LocalCaptureDomains + SharedMySQLCapture<br/>单源 1 条 Binlog + Pending 前缀屏障<br/>+ CaptureRingBuffer (128 MiB 内存热环)"]
        PL["共享日志 L (可插拔双后端)<br/>MySQL RANGE(seq) 或 pekko-wal 3副本顺序段 WAL"]
        PA["Worker: 分片 TableActor (9态纯函数 FSM)<br/>createStreamingAsync + initialPushed 预置<br/>+ BootstrapJournal / DurableState (J)"]
        PCW["Worker: SnapshotChunkWorker / WorkPulling<br/>跨 Pod 1000行流式直写 + 空表 F=B 直切"]
        PT["目标库 T: SubSpan (K=4) + MySQLCdcApplyEngine<br/>parsePreboundCanonical + 多行 SQL<br/>+ Savepoint 乐观账本 + 双条件裁剪"]
        PC -->|"1. 持久追加 L (MySQL 或 pekko-wal)"| PL
        PC ==>|"2. Artery CdcBinaryWireSerializer 直推 (100% 命中)"| PA
        PL -.->|"3. RingBuffer 异步补洞 / L 回退"| PA
        PA -->|"扇出波次对齐 / 拉取式切片"| PCW --> PT
        PA -->|"回放 L(B,F] 及实时流"| PT
    end
```

### 1.1 Flink CDC 3.6（FLIP-27 Source）的四步内核链路

翻开 `apache/flink-cdc` `release-3.6.0` 的 `flink-connector-mysql-cdc` 模块，其无锁增量快照算法（DBLog 变体）由四个核心 Java 类精密咬合而成：

1. **集中式分片协调器（`MySqlSourceEnumerator` + `MySqlHybridSplitAssigner`）**：运行在 JobManager 上，启动时通过 `MySqlChunkSplitter` 将作业内所有表按主键切分为 `MySqlSnapshotSplit` 队列，并在 `SnapshotPendingSplitsState` 中集中持有全部已发现表的 `Map<TableId, TableChanges.TableChange> tableSchemas`、剩余切片、已分配切片以及每个切片汇报回来的高低水位映射 `splitFinishedOffsets`。当监控表规模膨胀到上万张时，这份集中式枚举器状态与每次 Checkpoint 序列化的元数据体积随之线性膨胀。
2. **切片堆内缓冲与临时连接折叠（`MySqlSnapshotSplitReader` / `MySqlSnapshotSplitReadTask`）**：TaskManager 子任务领到一个切片后：① 执行 `SHOW MASTER STATUS` 记下 `lowWatermark`；② 跑区间 `SELECT` 把该切片（默认 `8,096` 行）**整块装入 JVM 堆内存 `Map<Object[], Object[]>`**；③ 扫完立刻再查一次 `SHOW MASTER STATUS` 记下 `highWatermark`；④ 若 `high > low`，开启一条**短生命周期临时 Binlog 连接**拉取 `[low, high]` 区间的日志，在堆内存 Map 中原地覆盖/删除刚才读出的行，最后把折叠干净的快照记录吐给下游算子。
3. **Checkpoint 门控的全量转流交接（`createBinlogSplit` + `BinlogSplitReader.shouldEmit`）**：当所有 `SnapshotSplit` 汇报完成后，为保证偏移量已持久化，`MySqlHybridSplitAssigner` 需等待一次完整的全局 Checkpoint 完成回调 `notifyCheckpointComplete`，随后取所有切片最低水位构造唯一的 `MySqlBinlogSplit` 下发给单并发增量 Reader。在越过最高切片水位前，`shouldEmit` 对每条增量记录反查主键所属切片区间过滤已合并变更。
4. **全局屏障对齐（Chandy-Lamport Checkpoint Barrier）**：周期性 Barrier 从 Source 流穿整张 DAG，`MySqlSourceReader.snapshotState` 与下游有状态算子统一绑定在同一个 `checkpointId` 上；一旦任一连通 Region 内某算子抛出未捕获异常，按配置触发 Region 或全局回滚至最近一次成功 Checkpoint。

### 1.2 Pekko CDC（`ed8a9ae`）的无全局 Barrier 解耦链路

面对同样的目标，Pekko CDC 拆掉了跨表共享的作业算子图，改由四个局部闭环协议协同：

1. **单源单连接与单事务持久落盘（`LocalCaptureDomains` + `SharedMySQLCapture` + `MySQLCaptureStore.appendBatchAndCover`）**：双副本 Capture 通过 `2 s` TTL 租约纪元围栏（`FencedJdbc`）选出唯一写者持有 1 条物理 Binlog 连接；`Pending` 前缀屏障在内存中完成跨回调 `pk.d + pk.c` 配对与控制标记 `END` 闭合，锁外完成 `CdcFastJson` 编码与 `ThreadLocal[Deflater]` `"Z1:"` 压缩，锁内**单事务原子写入 `GROUP`、`last_group_seq` 与密码学 `ACK` 帧**即推进源端位点——**下游某张表就算卡死三天，也绝不会阻塞源端 Binlog 半步**。
2. **表级分片状态机与冷唤醒直推预置（`TableCdcSharding` + `TableActor` + `createStreamingAsync`）**：万表目录静默躺在 MySQL B+Tree 中，活跃表按 `taskId` 分片为 9 态纯函数 `TableActor`（空闲自动 `Passivate` 归零堆占用）；冷表被 Artery 直推消息唤醒时，先将直推帧收集入 `pendingWakePushes`，在阻塞池异步完成元数据（60s TTL 缓存）与 `BootstrapJournal` 恢复后，**先向 `CapturePushInbox` 预置唤醒帧再启动 `.run()`**，达成冷/热双态 100% 直推命中。
3. **零堆缓冲跨节点直写与 `(B, F]` 右覆盖（`BootstrapRunner` + `SnapshotChunkWorker`）**：既不在 JVM 堆里攒 `8,096` 行 HashMap，也不开任何临时 Binlog 连接，更不用等全局 Checkpoint 周期：闭合起点 `B` 后（空表直接 `F = B` 秒切），跨集群 Worker 流式分页（`1,000` 行/页）直写目标表，落盘即打终点 `F` 顺序回放 `L(B, F]` `FULL` 镜像抹平读视图时间差。
4. **单表 $K=4$ 子通道、显式多行 SQL 与双条件账本（`SubSpanBatchPipeline` + `MySQLCdcApplyEngine` + `GroupLedgerStore`）**：单表内部按主键一致性哈希切出 4 条异步 FIFO 通道（跨键修改走双槽局部栅栏，二级唯一键挂载 1,024 槽因果检测器），经 DBSP $\mathbb{Z}$-Set 批内折叠后显式编译为单条多行 `INSERT VALUES (...),(...) ON DUPLICATE KEY UPDATE` 与 `DELETE WHERE pk IN (...)`，与 Savepoint 乐观认领的 64 字节收据同事务提交，并由 `TTL + scope_floor` 双条件安全淘汰历史收据。

### 1.3 运行时可观测性范式差异：算子 Vertex DAG vs 双层 Actor 实时控制台

- **Flink Web UI**：一等公民是**算子顶点（Operator Vertex）**，几百张表折叠在同一个 `MySqlSource` 方框内，很难在 UI 上直接查看第 372 张表的独立落后水位、单独暂停第 372 张表，或观察它占了多少堆内存；
- **Pekko CDC 控制台（`:8080/ui`）**：天然分为上下两层——**Layer 1 集群分片视图**展示主备 Capture 租约、无头 Worker 负载、100 分片矩阵与 `0 B Heap` 钝化冷表池；点击任意单表即下钻至 **Layer 2 单表四域闭环 DAG**，实时呈现该表独立的 `D -> L -> T -> J -> ACK -> D` 水位与 Zero-Wake `InspectActor` 抓取的 `#UID` 及钝化倒计时：

![Pekko CDC 单表闭环 DAG 与实时水位控制台](../../assets/ui-table-pipeline-dag.png)

---

## 2 全维度实测数据对账与底层物理成因剖析

为了杜绝“拿不同规格硬件或只挑有利口径比大小”，我们的实测体系由两套互补实验组成：**① K8s `bigdata-lab` 生产集群同节点全场景对照**（覆盖快照并行度扫描、动态加表、毒丸 DDL、`SIGKILL` 接管、万表冷启动与千表冷唤醒）；**② 2026-12-14 本地隔离容器严格等总资源 30 轮交替单表突发基准**（消除 K8s 4 Pod vs 3 Pod 的总核数差，精确标定单表吞吐极限）。

### 2.1 实验一：本地隔离容器严格等总资源单表突发五阶段演进（2026-12-14，30 次运行）

- **公平性契约**：源 MySQL 与目标 MySQL 配额完全固定（单核组各 `2 CPU`，双核组各 `4 CPU`）；引擎侧两侧均为 **3 个容器、每容器硬限 `1,536 MiB` 内存**：
  - Pekko 侧：`1 Capture + 1 Worker + 1 state-mysql`（把 Pekko 必需的状态库也算进引擎侧总预算内，绝不占便宜！）；
  - Flink 侧：`1 JobManager + 1 TaskManager + 1 SQL Gateway`（单核组 `parallelism = 1`；双核组同步开放 `numberOfTaskSlots = 2, parallelism = 2`）。
- **工作负载与校验**：每轮先写 `1` 行种子 + `5,000` 行预热，再注入 **`20,000` 行多事务突发**，Pekko 与 Flink 严格交替运行 3 轮（5 个阶段共 **30 次完整运行**），每次运行结束后对源表与目标表全量 `25,001` 行计算 SHA-256（`3fc51a0f3a4ba7b241f3e5415f24e892d58bca391c668fdbca800ed930f5790d`），**30/30 次逐字节 100% 一致**。

| 阶段与内核改动 | 引擎 3 容器总资源 | Pekko 中位吞吐 `[最小, 最大]` | Pekko P95 / P99 延迟 | Pekko 总 CPU / 结束内存 | 同组配对 Flink 中位吞吐（P95 / 结束内存） | 等资源吞吐差距 |
|---|---|---:|---:|---:|---:|---:|
| **Stage 0 基线**（事务断批 + JDBC 逐条批 + 双事务 ACK） | `3 × 1C / 4.5GiB` | `1,113.44 rows/s` `[1,098, 1,126]` | `16,093 / 16,280 ms` | `1.51C / 1,431 MiB` | `9,655.12 rows/s` (`1,084 ms / 1,574 MiB`) | `8.67×` |
| **Stage 1**（跨事务合批 + 捕获热路径瘦身 + `ThreadLocal[Deflater]`） | `3 × 1C / 4.5GiB` | `1,425.66 rows/s` (`+28.0%`) | `12,184 / 12,410 ms` | `1.56C / 1,440 MiB` | `10,112.40 rows/s` (`1,021 ms / 1,580 MiB`) | `7.09×` |
| **Stage 2+3**（显式多行 `INSERT VALUES` / `DELETE IN` + 单次解析 `SubSpan K=4`） | `3 × 1C / 4.5GiB` | `2,659.94 rows/s` (`+138.9%`) | `6,612 / 6,790 ms` | `1.63C / 1,455 MiB` | `10,305.18 rows/s` (`1,004 ms / 1,582 MiB`) | `3.87×` |
| **Stage 4 单核**（`d3bd216` 单回调 `appendBatchAndCover` 单事务合并） | `3 × 1C / 4.5GiB` | **`2,725.55 rows/s`** `[2,347, 2,823]` (**`+144.8%`**) | **`6,350 / 6,410 ms`** | `1.645C / 1,463 MiB` | **`10,417.77 rows/s`** (`996 ms / 1,586 MiB`) | **`3.82×`** |
| **Stage 4 双核**（两侧同步升 `2C`，Flink 开放 `slots=2, p=2`） | **`3 × 2C / 4.5GiB`** | **`4,068.55 rows/s`** `[3,929, 4,362]` (**`3.65×` 基线**) | **`3,371 / 3,394 ms`** | `2.776C / 1,559 MiB` | **`11,670.82 rows/s`** (`558 ms / 1,712 MiB`) | **`2.87×`（配对最低 `2.60×`）** |
| **Stage 5 双核（Pekko Native v2）**（`pekko-wal` 主写 + `ByteBufferSerializer` + `CaptureRingBuffer`，`jdbcGroupRows = 0`） | **`3 × 2C / 4.5GiB`** | **`6,066.59 rows/s`** `[6,052, 6,122]` (**`5.45×` 基线，较 Stage 4 再涨 `+49.1%`**) | **`1,901 / 1,920 ms`**（P95 再降 **`43.6%`**） | `3.472C / 1,560 MiB` | **`10,363.47 rows/s`** (`594 ms / 1,738 MiB`) | **`1.71×`（配对最低 `1.68×`，内存低 `178 MiB`）** |

**底层物理成因拆解——为什么从 `8.67×` → `2.87×` 最终追到 `1.71×`，而最后这 `1.71×` 是物理定律级的架构交换？**
1. **Stage 0 → Stage 4 砍掉的 `5.8×` 纯属实现层低效**：跨普通事务 `BEGIN/END` 不断批让微批填满，单次 JSON 解析消除双倍 CPU，显式编译多行 `INSERT VALUES / DELETE IN` 把目标库每子批数十次 SQL 执行压成 1~2 次，`appendBatchAndCover` 把写状态库事务减半，双核流水重叠直接推至 `4,069 ~ 4,362 rows/s`。
2. **Stage 4 → Stage 5 再涨 `+49.1%` 突破 `6,067 rows/s`（峰 `6,122`），彻底消除数据面 `state-mysql` 瓶颈**：切换到 `pekko-wal` 主写日志 + `CdcBinaryWireSerializer`（大端序零拷贝二进制帧）+ `128 MiB` `CaptureRingBuffer` 后，热路径 `jdbcGroupRows = 0`，P95 延迟再降 `43.6%` 至 `1,901 ms`，三容器内存反比配对 Flink 低 **`178 MiB`**！
3. **最后剩下的 `1.68× ~ 1.71×` 是实打实的架构契约账单**：Flink 是 `Source JVM -> Netty -> Target MySQL (只写业务表)`；而 Pekko-Native v2 是 `Capture JVM -> pekko-wal 顺序落盘 -> Artery 二进制直推 -> Target MySQL (业务表 + 64B group_ledger + positions 同事务 fsync)`，并保留规范化 JSON 契约确保 SHA-256 账本证据跨版本兼容。用这 `1.71×` 换来**单源万表互不反压、免疫 `08S01 CommitUnknown`、免 2PC 锁、表级独立重放与在线 XOR 对账**，已稳稳落在工程甜点区内。

### 2.2 实验二：K8s 同节点功能、快照、动态加表与故障注入对照（每 Pod `1 CPU / 1 GiB`）

在同一 K8s 工作节点、统一每 Pod `1 CPU / 1 GiB` cgroup 限额下的实机对照（配套详细记录见 [`2026-12-09-pekko-vs-flink-cdc-live-benchmark.md`](../research/2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)、[`2026-12-10-p9-dynamic-add.md`](../research/2026-12-10-p9-dynamic-add.md)）：

| 测试场景与样本数 | Pekko CDC 实测表现 | Flink CDC 3.6 实测表现 | 核心机理说明 |
|---|---|---|---|
| **128,000 行全量快照建流**<br/>（Flink 扫 `p=1/2/4` 各 3 次；Pekko 6 次） | 2026-12-10 轮中位 **`8.706 s`** `[7.49, 11.75]` (`14,703 rows/s`)；<br/>2026-12-12 优化轮中位 **`3.582 s`** (`35,734 rows/s`) | `p=1`: `24.788 s` (`5,164 rows/s`)<br/>`p=2`: `16.667 s` (`7,680 rows/s`)<br/>`p=4`: **`12.788 ~ 12.835 s`** (`~10,000 rows/s`) | Pekko 全量直写目标库不经 `L` 中转、无 TM 堆内 8,096 行 Map 合并，且切片落完立即打 `F` 转流，无需等待 Flink 的下一个 Checkpoint 完成回调（注：K8s 上 Pekko 为 4 Pod 共 4C/4Gi，Flink 为 3 Pod 共 3C/3Gi） |
| **4 表 × 2 万行并发初始化** | 中位 **`10,546 ms`** 完成全部建流 | 同作业 4 条 pipeline 中位 **`16,256 ms`** | Pekko 领先 `1.54×`，跨表切片共享集群 `SnapshotChunkWorker` 池平滑交错 |
| **动态在线接入第 6 张表 `orders_06`**<br/>（5 张表持续高频写入中，`n=3~6`） | 新表首行可见中位 **`4.98 s`**；<br/>**原有 5 张表停写窗口：`0.0 s`（零静默采样窗）** | 取消并重提 6 表 SQL 作业：新表首行中位 **`16.85 s`**；<br/>**原有 5 张表最长停写中位：`14.2 s`** `[12.1, 14.2]` | Flink Pipeline 集合在作业提交期静态绑定，变更表集合需停机重提（或打 Savepoint 重启）；Pekko 表级实体完全正交，加表零全局扰动 |
| **单表毒丸 `DROP COLUMN` 注入**<br/>（5 张健康表 + 1 张坏表，`n=3`） | 坏表 0 重试确定性停在 **`PAUSED(schema_incompatible)`**；**5/5 健康表持续推进零抖动** | 开启 `region` failover 后：**5/5 健康表在 90s 观察窗内持续写入无断流**；但坏 pipeline 无限重启使作业状态在 **`RUNNING ↔ RESTARTING` 间高频闪烁** | 实事求是修正早期认知：Flink `region` 策略同样保住了健康管道数据流，但输在**作业级控制面健康度失真与无限重试噪音** |
| **捕获/执行进程 `SIGKILL` 接管**<br/>（故障后 400ms 写入标记行何时可见，`n=3`） | 租约夺取 **`245 ~ 466 ms`** → Domain 就绪 `2.52 s` → **目标行可见中位 `5,308 ms`**（零丢失） | 强杀承载任务的 TaskManager：**目标行可见中位 `3,997 ms`**（零丢失） | Flink JM 直接在存活槽位从内存/最近快照拉起 Region 略快 `1.3s`；Pekko 虽亚秒夺得租约，但嵌入式 Debezium 冷启动建连固定耗时 `1.5 ~ 2.1 s` |

### 2.3 实验三：受控单变量五组消融矩阵（[`CdcPaperAblationAndCeilingSpec.scala`](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/CdcPaperAblationAndCeilingSpec.scala)）

在受控基准环境（`4,096` 行、`32` 批、`B = 128`、C2 JIT 预热、3 次独立重复复核）下，每次仅关闭一项内核机制，定量剥离各组件贡献：

| 消融变体（每次仅翻转单一机制开关） | 单表吞吐（`rows/s`） | 批次延迟 `P50 / P95 / P99` | 状态库 `J+L` 写次数 | 单变量归因结论 |
|---|---:|---:|---:|---|
| **Full System（`Artery + K_c=8 + SubSpan K=4 + Batch SQL`）** | **`19,745`** (`3` 次中位 `20,671`) | **`5.76 / 12.08 / 16.36 ms`** | **`10`** | 4 路子通道跨批重叠填平单飞网络与事务提交空泡 |
| **`- SubSpan`（退化为 $K=1, W=1$ 单飞串行）** | `6,326` (`-68.0%`) | `16.58 / 26.35 / 96.08 ms` | `10` | $K=4$ 子通道在高 RTT 存储下带来 **`2.84× ~ 3.12×`** 吞吐加速 |
| **`- Artery Direct Push`（退化为纯查 `L` 轮询）** | `21,153` | `5.51 / 7.37 / 7.95 ms` | `10`（外加 `32` 次读 `L`） | Artery 直推核心价值在于**消除千表空闲轮询延迟与状态库读风暴** |
| **`- Coalesced Journal J`（退化为 `K_c=1` 逐批刷 `J`）** | `22,474` | `5.26 / 6.36 / 11.18 ms` | **`64`（`6.40×` 写放大）** | 尾感知合并直接砍掉 **`84.4%`** 状态库进度表随机写 IOPS |
| **`- Statement Batching`（退化为逐行单条执行）** | **`2,139`（`-89.2%`）** | `59.61 / 65.75 / 66.65 ms` | `10` | 多行批量 SQL 编译是吞吐地基，较逐行路径提速 **`9.23× ~ 9.42×`** |

### 2.4 实验四：万表双域全量对账与千表冷唤醒十轮实证（`ed8a9ae`）

这是 Flink 单作业模式在小内存规格下难以涉足、而 Pekko CDC 专门为此而生的核心战场：
1. **双域共 `19,996` 对真实 MySQL 表全量 `STREAMING` 与同切点对账**：独立空域 `10,000 / 10,000` 表 100% 冷启动成功 + 原生产域 `1,336` 张暂停表新世代恢复达 `9,997 STREAMING`（`9,996` 张独立源表），`LiveXorHashVerifier` 同切点 128 位 XOR-Hash 对账 **`19,996 / 19,996` 表 `0` 差异**；`10,000` 行目录分页查询响应稳定在 **`4.2 ms`**。
2. **千表并发冷唤醒与热态扇出 `1,000 / 1,000` 直推命中**：在 `10,000` 表域单 Worker + `2C/2G state-mysql` 上，落地 `createStreamingAsync` 与 `initialPushed` 唤醒帧预置后，`0 -> 1,000` 与 `1,000 -> 2,000` 两轮千表冷唤醒均实现 **`direct_push = 1,000 / log_poll = 0`（`Initial` 读库风暴从 `1,000` 次降为 `0` 次，单次读耗时从 `34.39 ms` 降至 `0.70 ms`）**，冷唤醒 P50 缩短近 **40%** 至 **`21.72 ~ 23.27 s`**；`2,000` 表已驻留状态下千表并发写入 P50 仅 **`8.82 s`**、P95 **`16.37 s`**（含源端串行写 1,000 事务本身的 `6.91 s`）。

---

## 3 自建内核的代价清算与三维工程选型矩阵

### 3.1 拆掉 Flink 全局 Checkpoint Barrier 后，我们实打实背上的三项工程代价

架构没有银弹。拆掉现成的计算引擎全局 Barrier，意味着以下三件事必须由内核研发团队自己兜底：

1. **极高的跨存储域协议研发与形式化回归门槛**：在 Flink 里一行 `env.enableCheckpointing(10000)` 就能托付给框架的一致性，在 Pekko CDC 里必须拆解成 `FencedJdbc` 租约纪元、`Pending` 前缀屏障、跨回调 `pk.d + pk.c` 配对、`appendBatchAndCover` / `pekko-wal` 顺序段 Quorum、`prevSubscriptionSeq` 链表校验、`LIMIT 2 FOR SHARE` / `DurableState` 僵尸围栏、Savepoint 乐观账本、`TTL + scope_floor` 双条件裁剪、`RANGE (seq)` 控制帧救援分区淘汰以及 `createStreamingAsync` 唤醒帧预置。漏掉任何一个并发切点都会在万表高压或 `08S01` 断网下现出原形——为此全仓通过 5 模块无环分层（`common / storage / capture / worker / iceberg`）并配套了 **`546` 条自动化单元与故障注入集成测试（0 失败 0 警告）** 锁死每一条协议不变量。
2. **不提供跨表事务瞬时原子可见性**：同一源库事务同时修改 `orders` 与 `order_items` 时，目标库两张表由两个独立 `TableActor` 异步落库，仅保证**单表内按主键强因果一致 + 跨表最终一致**。
3. **不内置跨流有状态 SQL 算子**：不支持在同步管道内部直接执行五表双流 Join、Hop/Tumble 窗口聚合或 CEP 模式匹配。

### 3.2 三个正交设计维度与工程选型决策表

把整场对照还原成三个彼此正交的架构旋钮，选型就一目了然：

```text
维度一：源端捕获与下游消费如何耦合？
  ├── [A1] 内存队列反压直连 (Flink CDC)            ──► 零中间库落盘，单表突发万行/秒级 (10.4k~11.7k rows/s)；慢表直接反压全局
  └── [A2] 可插拔持久日志 L (MySQL / pekko-wal) + 零拷贝直推 (Pekko v2) ─► 双核单表 6,067 rows/s (峰 6,122，仅差 1.71× 且内存低 178 MiB)；换来万表与源端彻底解耦

维度二：无锁全量切片与增量日志在哪里合并？
  ├── [B1] Source 堆内 Map 缓冲折叠 (Flink CDC)     ──► 下游直接拿干净流（可接非幂等有状态算子）；宽表大 Split 吃 TM 堆内存
  └── [B2] 流式直写目标 + (B,F] 全镜像右覆盖 (Pekko) ──► 堆占用恒定极小、空表 F=B 秒切、免等全局 Checkpoint；要求目标按主键幂等写

维度三：调度、隔离与恢复的最小粒度是什么？
  ├── [C1] 作业级 DAG + Region Failover (Flink CDC) ──► 框架统一兜底 2PC 与算子状态；加减表需重提/Savepoint，坏表致作业状态翻转
  └── [C2] 表级分片 TableActor + D/L/J/T 账本 (Pekko) ─► 在线加表旧表 0.0s 停顿、坏表确定性 PAUSED、冷表 Passivate 0 堆内存
```

| 你的核心业务场景特征 | 推荐技术路线 | 决定性理由 |
|---|---|---|
| **流式 ETL 宽表加工 / 多表双流 Join / 窗口实时指标聚合 / 入湖仓（Paimon / Doris / StarRocks）** | **Flink CDC 3.x（`A1 + B1 + C1`）** | 原生有状态 SQL 算子生态与两阶段提交湖仓 Sink 不可替代 |
| **少量核心大表（几张到几十张）长期每秒数万行极限写入的纯吞吐管道** | **Flink CDC 3.x（`A1 + B1 + C1`）** | 免除中间持久化与目标账本 `T` 的双重开销，单表上限仍高 `~1.71×` |
| **多租户 SaaS / 分库分表实例常驻 MySQL 表级镜像平台（单源挂数千至数万张表，二八冷热偏斜）** | **Pekko CDC（`A2 + B2 + C2`）** | 单源死守 1 条 Binlog 连接、冷表零堆驻留、千表冷唤醒 100% 直推扇出 |
| **高频自助运维平台（每天频繁在线加表、单表暂停排障、单表 `Resync` 重刷、绝不容忍毒丸 DDL 干扰大盘）** | **Pekko CDC（`A2 + B2 + C2`）** | 在线加表旧表 `0.0 s` 停顿，毒丸表确定性 `PAUSED` 零告警风暴，支持 `LiveXorHashVerifier` 同切点逐表对账 |

---

## 全系列总结

回看这五篇内核深潜长文，Pekko CDC 里的每一张元数据表、每一条行锁 `FOR SHARE` 和每一段 Actor 状态转移，都不是拍脑袋堆砌的“炫技优化”，而是从第一性约束一步步倒推出来的必然结构：

1. 为了在万表常驻下同时保住**“单源 1 条 Binlog 连接”**与**“单表生命周期彻底自治”**，我们垫入共享持久日志 `L`，用 `LocalCaptureDomains` 租约纪元 + `Pending` 前缀屏障守住捕获端，用 9 态纯函数 `TableActor`、`createStreamingAsync` 与预置唤醒直推帧实现万表常驻与千表 `1,000 / 1,000` 直推冷唤醒（[第一篇](01-why-pekko-for-resident-cdc.md)）；
2. 拆开进程边界后，为了在无跨库 XA 的条件下既保精确一次又跑满多核吞吐，我们定义了跨回调主键配对组 $I_g$、可插拔双后端共享日志 `L`（`state-mysql` / `pekko-wal`）、定制 `CdcBinaryWireSerializer` 与 `CaptureRingBuffer` 热环，以及由 Savepoint 乐观账本 + `parsePreboundCanonical` + 显式多行 SQL + $K=4$ `SubSpanBatchPipeline` 驱动的目标落库引擎，在严格等总资源下把单表吞吐推至双核 **`6,067 rows/s`**（峰值 `6,122 rows/s`）（[第二篇](02-source-and-recovery-contract.md)）；
3. 当状态横跨 `D / L / J / T` 四个存储域时，为了经受住 `08S01 CommitUnknown`、分片漂移与数月常驻运行考验，我们构建了 `LIMIT 2 FOR SHARE` / `DurableState` 僵尸围栏、`RANGE (seq)` 控制帧救援 $O(1)$ `DROP PARTITION`、`pekko-wal` 段级 GC、`TTL + scope_floor` 双条件账本裁剪与 `LiveXorHashVerifier` 同切点对账，在 `19,996` 对实机表、65 分钟浸泡与 `build-57` 线上滚动回归中交出零差异答卷（[第三篇](03-real-mysql-journal-failure.md)）；
4. 为了在源表不停写、DDL 不停改的生产现场无锁接入历史存量，我们用预闭合起点 `B`、行构造器波次对齐直扫（含 `SnapshotWorkPullingCoordinator` 拉取模式）、`F = B` 空表快路、`SUBSCRIBE_BATCH / F_BATCH` 批量围栏与多版本 `schemaId` 卡缝演进打通了从零到流的最后一公里（[第四篇](04-batch-to-stream-low-high.md)）；
5. 最后与 Flink CDC 3.6 把源码设计与 36 轮严格等资源对撞数据全部摊开在阳光下（[第五篇](05-pekko-vs-flink-cdc.md)），既坦诚目标端同事务幂等账本与解耦持久化带来的 `1.71×` 单表成本，也用实打实的工程数据立住了表级分片 Actor 架构在万表多租户常驻领域的独特领地。

---

## 附录：一键复现偏斜压测、混沌演练与受控消融套件

仓库内置了自动化偏斜 OLTP 压测对账脚本（[`support/benchmark/pareto-500-tables.py`](../../../support/benchmark/pareto-500-tables.py)）、Kubernetes 混沌故障注入套件（[`support/chaos/k8s-chaos-verify.sh`](../../../support/chaos/k8s-chaos-verify.sh)）以及受控消融与隔离基准测试（[`PekkoVsFlinkNicheBenchmarkSpec.scala`](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/PekkoVsFlinkNicheBenchmarkSpec.scala)、[`CdcPaperAblationAndCeilingSpec.scala`](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/CdcPaperAblationAndCeilingSpec.scala)）：

```bash
# 1. 运行全套 546 条单元、协议边界与消融基准测试（5 模块无环构建）
sbt -batch 'Test / compile' testAll

# 2. 在 K8s 集群一键创建多表 -> 批量接入 -> 二八偏斜写入 -> LiveXorHash / 行级对账
python3 support/benchmark/pareto-500-tables.py --tables 500 provision --seed-rows 200
python3 support/benchmark/pareto-500-tables.py --tables 500 onboard --wait-streaming
python3 support/benchmark/pareto-500-tables.py --tables 500 workload --duration-sec 180 \
  --report-out target/benchmark-500-report.md
python3 support/benchmark/pareto-500-tables.py --tables 500 verify

# 3. 执行 K8s 五大混沌演练（Capture SIGKILL 接管、Worker 滚动漂移、DROP COLUMN 毒丸隔离、在线加列、暂停积压追平）
./support/chaos/k8s-chaos-verify.sh
```
