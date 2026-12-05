# 设计说明（五）：与 Flink CDC 3.x 的运行时状态归属及架构取舍对照

作者：xuyinyin
[系列总纲](README.md) · [01：资源与隔离域](01-why-pekko-for-resident-cdc.md) · [02：数据面契约](02-source-and-recovery-contract.md) · [03：T/J/D 恢复与回收](03-real-mysql-journal-failure.md) · [04：无锁批流汇合与 DDL](04-batch-to-stream-low-high.md) · [05：与 Flink CDC 架构对照](05-pekko-vs-flink-cdc.md)

---

## 1. 对照目的与方法边界

在设计并实现一套基于 Pekko Cluster Sharding 与持久化捕获日志的 CDC 系统时，最直接的参照系是工业界广泛使用的 Apache Flink CDC（本文以 Flink CDC 3.6.0 MySQL Source 源码与公开运行模型为对照基准）。

本节的目的不是做泛化的优劣评判，而是回答一个具体的系统设计问题：**当面对相同的“全量转流 + 崩溃恢复 + 多表同步”需求时，以“全局异步快照 Barrier + 有向无环算子图（Flink）”为核心的设计，与以“共享持久日志 + 表级自治 Actor 状态机（Pekko CDC）”为核心的设计，分别把状态放在了哪里、各自省去了什么工作、又各自承担了什么结构性代价？**

> **边界说明**：本节中关于 Flink CDC 的分析基于其公开源码（`MySqlSourceEnumerator`、`MySqlHybridSplitAssigner`、`MySqlSourceReader`）及同 K8s 集群下的常驻内存观察；我们并未在同一源表数据集、同一故障切点和同一目标 MySQL 上跑对等的 Flink 极限吞吐基准测试，因此不作脱离前提的性能数字宣称。

---

## 2. 核心抽象差异：作业级命运单元 vs 表级命运单元

两套架构最底层的分歧在于**一致性与故障恢复的最小边界（Unit of Fate）**不同：

```mermaid
flowchart TB
    subgraph FlinkArch["Flink CDC 3.x：全局 Checkpoint Barrier 对齐模型"]
        direction LR
        FE["MySqlSourceEnumerator<br/>维护全局 Split 分配状态"] --> FR["MySqlSourceReader<br/>SnapshotSplit / BinlogSplit"]
        FR --> FB["Chandy-Lamport Barrier<br/>对齐算子状态写入 StateBackend"]
        FB --> FSK["Stateful DAG & Sink<br/>流式算子 / 两阶段提交"]
    end

    subgraph PekkoArch["Pekko CDC：共享日志 L + 表级实体自治模型"]
        direction LR
        PC["SharedMySQLCapture<br/>单源捕获写持久日志 L"] --> PL["pekko_capture_log<br/>+ Artery 旁路推送"]
        PL --> PA["TableActor A<br/>独立 T/J/D 与退避/暂停"]
        PL --> PB["TableActor B<br/>独立 T/J/D 与空闲钝化"]
    end
```

- **Flink CDC 将多张表收敛进同一个流式作业图（Job DAG）**：
  Source 的分片分配状态（`SnapshotPendingSplitsState`）、Reader 当前偏移量、中间算子状态以及 Sink 事务句柄，全部由 JobManager 周期性注入的 Checkpoint Barrier 统一快照对齐。**一致性由流计算运行时统一兜底，代价是作业内的所有表共享同一个恢复与重启边界。**
- **Pekko CDC 取消了横跨多表的全局 Barrier**：
  捕获端与执行端通过持久化日志 `L` 断开同步耦合；每张表是 Cluster Sharding 中独立寻址、独立持久化的 `TableActor`。**单张表的初始化、重试、暂停、取消与空闲卸载完全自治，代价是系统必须在应用协议层自行维护 `L`、`T`、`J`、`D` 四者之间的恢复证明与容量回收。**

---

## 3. 六个关键设计维度的具体取舍对照

### 3.1 故障隔离半径（Blast Radius）
- **Flink CDC**：同一个 Job 内若同步 500 张表，当其中 1 张表遇到无法解析的脏数据、不支持的非兼容 DDL 或下游对应目标表唯一键/约束报错时，算子抛出异常将触发整个 Job（或 Pipelined Region，由于共享单一 `BinlogSplitReader`，整个拓扑通常位于同一连通 Region）回滚至最近一次 Checkpoint 并整体重启。若该毒丸事件持续存在，其余 499 张正常表会随作业反复重启而中断。
- **Pekko CDC**：单表异常被封闭在该表的 `TableActor` 状态机内部。瞬态错误仅触发该表自身的退避重连，非兼容 DDL 或协议冲突仅将该单表置为 `PAUSED`；配合捕获层的单表日志配额熔断（`per-table-max-log-bytes`），即使某张表长期暂停也不会拖累共享 `L` 或阻塞其余 499 张表的实时同步。

### 3.2 动态表生命周期与冷目录资源模型
- **Flink CDC**：通过 `MySqlSourceEnumerator` 支持基于正则的表发现与 `scan.newly-added-table.enabled`，但在平台化场景下按任意单表粒度随时动态订阅、单独取消某张表并清理其历史状态，往往仍需配合 Savepoint 重启或上层多作业编排；已纳入作业的每张表在 Enumerator 和 Checkpoint 元数据（如 `tableSchemas`、`finishedOffsets`）中持续驻留，且 JobManager + TaskManager + Managed Memory 具有较高的基础内存水位（同集群实测最小常驻约 `2.2 GiB ~ 5.4 GiB`）。
- **Pekko CDC**：面向“目录规模 $N$ 远大于活跃规模 $A(t)$”设计。新增订阅只需写入任务控制记录并向源端打入 `B` 标记，取消订阅只需写入 `STOP` 标记并销毁对应 `TableActor`，全程零进程重启；未激活目录仅占数据库索引行，长期无流量的表经 `Passivate` 自动释放堆内存（双 Capture HA + 双 Worker 四节点集群常驻总内存约 `1.2 GiB`）。

### 3.3 全量转流（Incremental Snapshot）的内存与连接机制
对照 Flink CDC `MySqlSnapshotSplitAssigner` / `MySqlSnapshotSplitReader` 与本系统设计说明四：

| 机制环节 | Flink CDC 3.x 设计 | Pekko CDC 设计 | 取舍影响 |
|---|---|---|---|
| **高低位点合并位置** | Reader 在 TaskManager **JVM 堆内存**中缓存整个 Snapshot Split 的扫描行，读取 `[low, high]` Binlog 在内存中完成合并后再向下游算子发射 | 审计模式落盘逐页封存；默认并行模式通过 `SnapshotChunkWorker` 流式分页（每页 1000 行）**直接批量 Upsert 目标表**，最后由 `(B, F]` 全镜像回放按右零半群性质幂等覆盖 | Flink 下游算子能直接收到合并干净的快照流（支持下游接非幂等算子），但大宽表或大 Split 易造成 TM 堆内存压力；Pekko 堆内存恒定极小，但强依赖目标存储支持按主键幂等覆盖写 |
| **源端 Binlog 连接** | 快照读取期间为核对高低位点需开启临时 Binlog 读取连接，所有 Split 完成后收敛为单一 `BinlogSplitReader` | 始终只由 `SharedMySQLCapture` 维持单条源端 Binlog 连接；快照 Worker 仅使用受全局预算限制的普通只读 JDBC 连接 | 多表并发启动全量初始化时，Pekko 不会在源库产生瞬时多条 Binlog Dump 流 |
| **单切片失败代价** | Split 读取异常导致算子失败并回滚至全局 Checkpoint | 单切片异常在内存调度层自动改派其他 Worker 节点重试（最多 3 次），已完成切片不受影响 | Pekko 大表快照局部容错代价更低 |

### 3.4 恢复状态归属与实现复杂度
- **Flink CDC**：一致性协议内聚在框架层。Source 只需在 `snapshotState` 中导出待分配/已分配 Split 与当前偏移，配合下游两阶段提交（`TwoPhaseCommitSinkFunction` / `CommittingSink`），恢复时由 Checkpoint Coordinator 统一回滚到同一 `checkpointId`。连接器侧无需自行发明日志表、祖先链校验或账本裁剪。
- **Pekko CDC**：由于拆掉了全局 Checkpoint，一致性责任全部转移到显式业务协议层——必须同时维护 `pekko_capture_log`（`L`）、`BootstrapJournal`（`J`）、`pekko_sync_cdc_group_ledger`（`T`）、`ACK` 锚点链（`D`）以及三层协同 GC。协议设计与验证成本显著高于编写一个标准 Flink 连接器，任何一环边界考虑不周（如连接关闭未确认、缓存误失效或孤儿 Actor 未销毁）都需要在代码层逐一闭环。

### 3.5 数据通路物理吞吐上限
- **Flink CDC**：增量数据在 TaskManager 内存与 Netty 通道间直接流水线传输，中间不经过外部关系型数据库落盘中转。在单表每秒数万行以上的极高频写入场景下，纯内存流管道具有更高的单表吞吐上限。
- **Pekko CDC**：为换取捕获与消费的持久解耦，Capture 端每批数据必须先经微批压缩写入状态库 `pekko_capture_log`（尽管读取端通过 Artery 旁路推送省去了约 95% 的读库操作，写库路径仍是必经之路）。在小规格 MySQL 状态库上，单表增量吞吐处于数千行/秒量级，适合常规 OLTP 业务表复制，不以替代高吞吐流式消息总线为目标。

### 3.6 流计算拓扑与异构生态边界
- **Flink CDC**：天然与 Flink SQL、状态后端（RocksDB）、时间窗口、多流维表/双流 Join 以及 Paimon / Iceberg / Doris / StarRocks 等湖仓生态融为一体，适合“采集即计算、直接入湖仓”的数据工程主干链路。
- **Pekko CDC**：专注于关系型数据库表级状态复制与精细化常驻控制面，不提供跨表事务对齐栅栏，也不内置复杂流式计算算子。

---

## 4. 适用场景决策矩阵

综合上述技术取舍，两套架构并非替代关系，而是分别对应不同的主导约束：

| 主导工程约束 | 更契合的设计模型 | 决策依据 |
|---|---|---|
| 源实例表目录庞大（万级至十万级）、活跃表稀疏，要求常驻服务支持秒级按表动态启停、单表异常/非兼容 DDL 绝对隔离（零全局重启），且集群常驻内存受限 | **Pekko CDC（共享日志 + 表级 Actor 分片模型）** | 资源开销收敛于 $O(A(t))$，故障隔离粒度收敛于单表 $O(1)$，无全局作业重启代价 |
| 同步链路中间需要执行有状态流计算（多表 Join、聚合清洗）、需要写入数据湖/分析型数仓生态，或单表增量写入速率长期处于万行/秒以上 | **Flink CDC 3.x（全局 Checkpoint DAG 模型）** | 纯内存流水线无中转库写瓶颈，统一状态后端与异构 Sink 生态成熟完整 |

---

## 5. 全系列设计总结

回看整套设计说明的五个部分，所有的模块划分与状态表结构其实都由最初的一条取舍推导而来：

1. 为了在海量目录表常驻场景下实现**单源单 Binlog 连接 + 单表级故障与生命周期完全隔离**，我们放弃了全局同步算子图，选择用持久化捕获日志 `L` 将 `SharedMySQLCapture` 与分片 `TableActor` 解耦（[设计说明一](01-why-pekko-for-resident-cdc.md)）；
2. 解耦之后没有跨库事务，为了保证重放不重不漏并兼顾低延迟，我们定义了包含跨回调主键配对的确定性事件组身份 $I_g$、Artery 旁路直推与 `L` 无缝回退协议，以及目标端同事务 `group_ledger` 与状态库合并刷盘契约（[设计说明二](02-source-and-recovery-contract.md)）；
3. 当 `T`、`J`、`D` 分布在三个独立存储域时，为了在崩溃与 `COMMIT` 未知窗口下不靠猜测恢复，我们建立了检查点锚点折叠 `ACK` 校验、能力收据 `FOR SHARE` 反查、异常二分退避策略以及三层有界在线 GC（[设计说明三](03-real-mysql-journal-failure.md)）；
4. 为了在源表持续写入与 DDL 变更下无锁切入这套流协议，我们用预锚定 `B` 与 `(B, F]` 全镜像右零半群覆盖支撑跨节点并行快照，并在 `schemaId` 批次边界前置执行幂等在线演进（[设计说明四](04-batch-to-stream-low-high.md)）；
5. 最后与 Flink CDC 的全局 Barrier 模型对照（[设计说明五](05-pekko-vs-flink-cdc.md)），清楚标定这套设计换取了什么、牺牲了什么、以及在哪里停下。
