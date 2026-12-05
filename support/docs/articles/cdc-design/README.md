# Pekko CDC 技术设计说明：共享捕获、全量转流与恢复协议

作者：xuyinyin

本文档集是仓库 `main` 分支 CDC 子系统（`cn.xuyinyin.magic.cdc.{model,capture,bootstrap,stream,sink,platform}`）的技术设计说明。文档的目标不是汇报阶段性测试成绩，而是记录系统在给定工程约束下的**设计取舍、被否决的备选方案、持久化状态契约、故障窗口行为以及已知边界**。早期探索阶段冻结的实验记录与历史反例归档于[技术附录](appendices/README.md)。

---

## 1. 背景约束与非目标（Goals & Non-Goals）

### 1.1 目标场景与硬约束

系统面向“单源或少量 MySQL 实例下存在大规模表目录（量级可达 $10^5 \sim 7 \times 10^5$），按需动态选择部分表执行全量初始化并转入长期实时同步”的常驻运行场景。设计必须满足四项约束：

1. **源端连接与读取共享**：同一个源数据库实例（Capture Domain）只允许维持一条活跃 Binlog Dump 连接，不能随订阅表数增加而倍增源库读取会话。
2. **表级生命周期与故障隔离**：运行期间新增订阅表、取消已订阅表，或某张表因数据异常、不兼容 DDL、目标端故障进入暂停态，不能中断同一捕获域下其他正常表的同步，也不能要求整进程重启。
3. **资源上界与目录规模解耦**：JVM 常驻内存、工作线程与数据库连接池只与活跃执行表数成正比，未订阅目录与长期空闲表不占用常驻执行资源。
4. **无跨库分布式事务下的可验证恢复**：源库、状态库与目标库之间不使用 XA 两阶段提交。进程崩溃、连接断开或 `COMMIT` 响应丢失后，系统必须依据持久化证据区分“幂等重放”与“证据不足安全暂停（Fail-Closed）”，不允许靠猜测偏移量强行推进。

### 1.2 明确的非目标（Non-Goals）

为保持边界清晰，以下能力明确不在当前设计承诺范围内：

- **不提供跨表事务原子可见性**：同一源端事务修改多张表时，各表独立落库，仅保证单表内部按主键因果保序与最终收敛，目标端不提供跨表瞬时一致读视图。
- **不内置流式计算算子引擎**：不包含多流 Join、窗口聚合、CEP 等计算拓扑；职责严格限定在表级状态复制。
- **不把冷目录检索能力等同于海量活跃表吞吐**：虽然控制面索引按数十万级冷目录设计并做过分页验证，但当前设计并未在 70 万张真实物理表同时高频写入、频繁 DDL 的条件下做容量承诺。

---

## 2. 总体运行拓扑与原语定义

生产环境仅包含两个独立的集群角色进程：**捕获节点（`pekko-cdc-capture`）**与**表级工作节点（`pekko-cdc-worker`）**，两者通过状态库持久化捕获日志 `L` 解耦，并以集群内旁路消息做低延迟唤醒。

```mermaid
flowchart LR
    subgraph Source["源端 MySQL"]
        SDB[("Source Instance<br/>InnoDB + ROW/FULL Binlog")]
    end

    subgraph Capture["捕获角色 pekko-cdc-capture"]
        CDA["CaptureDomainActor (Sharded)<br/>单 captureId 唯一活跃实例"]
        SMC["SharedMySQLCapture<br/>GET_LOCK 互斥 + 回调前缀屏障"]
        CDA --> SMC
    end

    subgraph State["状态库 MySQL (独立于源端实例)"]
        LogL[("捕获日志 L<br/>pekko_capture_log")]
        TaskCtrl[("任务与订阅控制表<br/>pekko_cdc_tasks_v1 / consumers_v1")]
        JournalJ[("事件日志 J<br/>event_journal")]
    end

    subgraph Worker["工作角色 pekko-cdc-worker"]
        TA["TableActor (Sharded)<br/>单表状态机 / 退避重试 / 空闲钝化"]
        SCW["SnapshotChunkWorker<br/>跨节点有界主键区间扫描"]
        TCG["TableCdcGraph<br/>Schema 检查 → T 提交 → J/ACK 推进"]
        TA --> TCG
        TA -.-> SCW
    end

    subgraph Target["目标端 MySQL"]
        TDB[("Target Table + 同事务账本<br/>pekko_sync_cdc_group_ledger")]
    end

    SDB -->|"Binlog Dump"| SMC
    SDB -.->|"RR 快照扫描"| SCW
    SMC -->|"微批追加写"| LogL
    SMC -.->|"Artery 旁路推送 (Hint)"| TA
    LogL -->|"按序拉取 / 缺口回退"| TCG
    SCW -->|"批量 Upsert"| TDB
    TCG -->|"同事务 DML + Ledger"| TDB
    TCG -->|"状态持久化"| JournalJ
    TCG -->|"水位投影"| TaskCtrl
```

全文统一使用以下符号与术语，不在不同章节混用含义：

| 符号 / 术语 | 设计定义 | 边界说明 |
|---|---|---|
| $N,\; S,\; A(t)$ | 目录表总数 $N$、已建立订阅表集 $S$、时刻 $t$ 正在执行快照或增量落库的活跃表集 $A(t)$ | 资源预算围绕 $A(t)$ 规划，索引结构围绕 $N$ 规划 |
| $I_g$ | 事件组确定性标识，由协议代次、源实例 `server_uuid`、库表名与物理位点 `(file, pos, row)` 计算 SHA-256 得到 | 包含跨回调主键更新（`DELETE + CREATE`）配对后的完整组语义 |
| `L` | 状态库表 `pekko_capture_log`，按单调序号保存 `GROUP`、`SCHEMA`、控制围栏与 `ACK` 帧 | 唯一可信的捕获中间记录；受单表配额与消费者水位 GC 约束 |
| `B` / `K` | 一代订阅在源库控制表写入、并经 Reader 在 Binlog 流中观测确认的**开始围栏**与**停止围栏** | 控制面写入请求状态不等于 `B` 已绑定；必须以 `L` 中围栏落盘为准 |
| `LOW` / `HIGH` / `F` | 快照窗口前后的 Binlog 围栏（`LOW`、`HIGH`），以及全量切入持续流前必须追平的回放终点围栏（`F`） | 仅在同一 `captureId`、同一 `generation` 与同一源谱系下可比较先后 |
| `T` / `J` / `D` | 目标端业务表及同事务幂等账本（`T`）、表级 EventSourced 持久化进度（`J`）、经 `ACK` 祖先链验证的源端偏移（`D`） | 分属三个独立事务域，恢复时验证覆盖关系，不能直接比较数值大小 |

---

## 3. 设计文档章节结构

本设计说明按职责拆分为五份相互衔接的文档：

| 章节 | 设计主题 | 核心解决的设计问题 |
|---|---|---|
| **[01：资源模型与隔离域设计](01-why-pekko-for-resident-cdc.md)** | 捕获与执行分层、线程与连接预算、单表故障及配额隔离 | 如何拆开 $N / S / A(t)$，防止慢表、冷表或节点切换拖垮共享 Binlog 捕获与集群调度器 |
| **[02：事件组身份与数据面契约](02-source-and-recovery-contract.md)** | 确定性组身份 $I_g$、旁路推送与持久日志双路衔接、目标端同事务账本 | 无跨库 2PC 条件下，如何处理主键更新拆包、推拉切换缺口、目标端幂等判重及状态库写放大 |
| **[03：`T / J / D` 恢复协议与有界回收](03-real-mysql-journal-failure.md)** | 三坐标恢复条件、`CommitUnknown` 处置、异常分级、三层日志/账本 GC | 崩溃落在任意两个存储域之间时如何安全恢复，以及常驻运行下如何回收历史 `GROUP`、`ACK` 与目标账本 |
| **[04：无锁全量转流与在线 Schema 演进](04-batch-to-stream-low-high.md)** | 快照读视图边界、逐窗封存与跨节点并行直写收敛条件、流式 DDL 变更 | 如何在源表持续写入下避免跨连接游标漏行与长事务 Undo 堆积，并在不中断流的情况下安全演进表结构 |
| **[05：与 Flink CDC 的架构边界对照](05-pekko-vs-flink-cdc.md)** | 表级实体状态机模型 vs 全局 Checkpoint Barrier 算子图模型 | 两种分布式范式在故障半径、状态归属、协议复杂度、吞吐上限与适用场景上的客观取舍 |

---

## 4. 源码模块映射

设计说明中涉及的核心实现可直接对照以下源码路径：

- **领域模型与错误分类（`model`）**：[`MySQLCdcEnvelope.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcEnvelope.scala) · [`MySQLCdcGroup.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala) · [`ExecutionFailure.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/ExecutionFailure.scala)
- **共享捕获与日志存储（`capture`）**：[`SharedMySQLCapture.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/SharedMySQLCapture.scala) · [`MySQLCaptureStore.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/MySQLCaptureStore.scala) · [`CaptureDomainSharding.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureDomainSharding.scala) · [`CaptureTableGraphAccess.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/capture/CaptureTableGraphAccess.scala)
- **快照初始化与 Schema 演进（`bootstrap`）**：[`BootstrapRunner.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapRunner.scala) · [`BootstrapSnapshot.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapSnapshot.scala) · [`BootstrapJournal.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/BootstrapJournal.scala) · [`OnlineDdlTableGraphEvolver.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/bootstrap/OnlineDdlTableGraphEvolver.scala)
- **分片工作节点与流管线（`stream`）**：[`ShardedCdcWorkerService.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/ShardedCdcWorkerService.scala) · [`TableActor.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableActor.scala) · [`TableCdcGraph.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/TableCdcGraph.scala) · [`SnapshotChunkWorker.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/stream/SnapshotChunkWorker.scala)
- **目标端幂等写入（`sink`）**：[`MySQLCdcApplyEngine.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/sink/MySQLCdcApplyEngine.scala)
- **连接池、任务存储与装配（`platform`）**：[`CdcBootstrapKernel.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcBootstrapKernel.scala) · [`CdcTableSessionFactory.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcTableSessionFactory.scala) · [`CdcConnectionPool.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcConnectionPool.scala) · [`CdcTaskStore.scala`](../../../../common/src/main/scala/cn/xuyinyin/magic/cdc/platform/CdcTaskStore.scala)
