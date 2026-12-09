# Pekko CDC（中文文档总览）

**基于 Apache Pekko Cluster Sharding 的分布式、表级隔离常驻多表 CDC 同步引擎**
构建于 **Scala 2.13 · Java 17 · Apache Pekko 1.1.3 · Debezium 3.6** · 采用 **[Apache-2.0](../../LICENSE)** 开源协议

**[English README](../../README.md)** · **[五篇内核深度设计系列](articles/README.md)** · [架构与 SPI 扩展指南 (EN)](../guide/architecture.md) · [配置参考手册 (EN)](../guide/configuration.md) · [部署与运维指南 (EN)](../guide/deployment.md) · [更新日志](../../CHANGELOG.md)

---

## 为什么构建 Pekko CDC？

传统流计算 CDC 管道通常将整库或多表同步建模为由全局 Chandy-Lamport Checkpoint Barrier 协调的静态算子拓扑（Monolithic Operator DAG）。当面对单台在线 OLTP MySQL 实例上的**数百至上千张常驻业务表**——伴随动态正则上表、显著的二八冷热倾斜（80% 以上的表在任意时刻静默无写入）以及偶发的不兼容 `ALTER TABLE` 变更时——全局算子拓扑往往面临 **Binlog 连接倍增、单表毒丸 DDL 拖垮整作业重启、以及冷表常驻堆内存开销过高** 三大痛点。

**Pekko CDC** 在内核层面将 **单连接上游采集与全局控制面（`Capture`）** 与 **无状态头部的表级分片状态机执行（`Worker`）** 彻底解耦：

![Pekko CDC 分布式 Actor 分片架构与 D/L/J/T 四状态域](../assets/arch-overview.svg)

- **单库单连接采集与双通道分发（`CaptureDomainActor`）**：`SharedMySQLCapture` 对同一上游实例仅维持 **1 条 Binlog 连接**，通过 `Link_buf` 跨回调配对器将主键变更（`DELETE old_pk + CREATE new_pk`）组装为原子事务组，使用零 AST 中间对象的 `CdcFastJson` 流式编码后写入按 `RANGE (seq)` 分区的共享日志 `L`，同时通过 **Pekko Artery TCP** 直推给下游 `TableActor`（实测 **94.6% 批次零 SQL 直推命中**）。
- **表级分片隔离与冷表零堆驻留（`TableActor`）**：每张订阅表对应集群中唯一的一个 `TableActor` 分片实体（`TableCdcSharding`），独立持有状态机、指数退避自愈预算、在线 Schema 演进器与监控指标；任意单表遇到破坏性 DDL（如 `DROP COLUMN`）仅自身转入 `PAUSED`，**兄弟表爆炸半径为 0%**；静默满 30 分钟自动触发 `Passivate` 钝化落盘，**冷表占用 `0 B` JVM 堆内存**。
- **无全局锁并行主键切片与 `(B, F]` 水位收敛（`SnapshotChunkWorker`）**：无需 `FLUSH TABLES WITH READ LOCK`，支持复合主键字典序与 `BIGINT UNSIGNED` 主键无锁切片，通过集群 `SnapshotChunkWorker` 并行拉取（2026-12-09 单节点同口径实测 **`11,839 rows/s`**；早期多 Worker 观测的 `35,585 rows/s` 在本 footprint 上不可复现），并在 `[B, F]` 闭区间上通过 `FULL` 整行幂等覆盖自愈并发写入偏斜。
- **无需分布式 XA 的端到端确定性语义（`D / L / J / T` 四状态域）**：目标端业务表与 `pekko_sync_cdc_group_ledger` 事务组 SHA-256 账本在同一本地事务 `T` 中原子提交，配合队列尾感知合并省去 **81.1%** 的状态库 Journal 写入，并能确定性自愈 `SQLState 08S01`（`CommitUnknown`）网络断连悬疑事务。

---

## 内置双层 Pekko Actor 运行时控制台（`/ui` & `/metrics`）

`pekko-cdc-capture` 原生内置零外部前端构建依赖的运行时控制台（`:8080/ui`）与 Prometheus 指标端点（`:8080/metrics`），直接映射 Pekko Cluster 物理角色、分片路由与非唤醒式跨节点 Actor 内省（`InspectActor`）：

### 1. 集群物理拓扑、主备租约与分片驻留视图（`Layer 1: Cluster Topology`）
一屏展示 `Capture` 主备 Pod（`CaptureDomainActor` 租约代次 `epoch` 与高低水位）、纯计算 `Worker` Pod（`ShardedTaskActivator` 集群单例、`SnapshotChunkWorker` 池、热驻留 `TableActor` 分片），以及底部 `0 B JVM Heap` 钝化冷表池：

![Pekko CDC 集群物理 Pod 与 Actor 分片拓扑](../assets/ui-cluster-topology.png)

### 2. 单表四状态域闭环执行管道（`Layer 2: Execution Pipeline DAG`）
下钻任意订阅表，直观呈现 `Source Binlog -> CaptureDomainActor -> SharedLog L / Artery 直推 -> TableActor -> 目标事务 T -> 合并位点 J -> 消费水线 ACK -> 上游位点释放 D` 的完整闭环流向与实时序列延迟：

![Pekko CDC 单表四状态域闭环 DAG](../assets/ui-table-pipeline-dag.png)

### 3. 跨节点实时 Pekko Typed Actor 与邮箱内省（`Pekko Actor & Mailbox`）
通过 Artery TCP 实时查询远端 `Worker` 堆内活跃 `TableActor`（`/api/v1/cdc-tasks/{id}/actor-detail`），查看真实 Actor 实例 `#UID`、行为状态（`StreamingActive`）、Dispatcher、30 分钟钝化倒计时、Artery 直推流量与父子监管树（`ShardRegion -> Shard -> TableActor -> BootstrapJournal / KillSwitch`），且对已钝化冷表保持非唤醒零打扰：

![Pekko CDC 实时 Typed Actor 内省与监管树](../assets/ui-actor-introspection.png)

---

## 架构定位与实测核心指标（对标单作业全局流图）

![故障爆炸半径对比：Flink CDC 全局算子图 vs Pekko CDC 表级分片 Actor](../assets/pekko-vs-flink-architecture.svg)

| 对比维度 | Pekko CDC（`2 Capture + 2 Worker` 高可用） | 传统全局流式算子图 CDC |
| :--- | :--- | :--- |
| **上游 Binlog 连接数** | **单源实例固定 `1` 条**（`LocalCaptureDomains` 复用） | 单作业 `1` 条（拆多作业规避故障隔离则连接倍增） |
| **故障命运共同体（毒丸 DDL 爆炸半径）** | **单表级隔离（兄弟表受影响率 `0%`）** | 整条 Pipelined Region / 整作业重启回滚 |
| **静默冷表内存占用** | 空闲满阈值自动 `Passivate` -> **`0 B` JVM Heap** | 源端 Enumerator / Reader 持续持有全量表结构与切片元数据 |
| **500 张表二八冷热常驻总内存** | **`~1.20 GiB`**（集群 4 Pod 容器总 RSS；四节点 HA 口径） | `~2.19 – 5.42 GiB`（`JM + TM` 托管与堆内存） |

> 内存与快照两行都依赖对照规模：2026-12-09 同 cgroup 口径下 Pekko 4 Pod `1,572 MiB` vs 最小三 Pod Flink `920 MiB`（Pekko 反而高 `1.71x`），快照 `14,703 rows/s`（2026-12-10，`6` 次中位 `8.706 s`）vs Flink `parallelism=4` 的 `9,972 rows/s`（`1.47x`，见 [文章 05](articles/05-pekko-vs-flink-cdc.md) §3.1b 注 1）。
| **100 万行无锁并行全量快照** | **`11,839 rows/s`**（2026-12-09 同口径 12.8 万行；零 `FTWRL`，短事务 `<50 ms`；早期 `35,585 rows/s` 不可复现） | 同级并行切片吞吐，但常驻基线内存更高 |
| **Capture 故障切换耗时** | binlog 接管 **`1.86s` 中位**（优雅滚动，n=5；修复前 `3.57s`）；端到端追平 **`33.9s`**（两节点强杀主 Pod，零丢失） | 秒级至十秒级（全局算子拓扑重调度与状态恢复） |
| **共享日志空间回收机制** | **$O(1)$ `DROP PARTITION`** + 控制帧归档表保活 | Checkpoint 状态压缩 + 分布式存储文件 GC |

---

## 四模块编译期物理隔离（`common` / `capture` / `worker` / `iceberg`）

工程采用严格的 4 模块 SBT 编译隔离（零跨模块同名包拆分），并通过 `cn.xuyinyin.magic.cdc.spi` 暴露源端采集与目标端数据库/湖仓扩展契约：

| 模块目录 | SBT 工程 ID | 运行角色与交付镜像 | 核心职责与运行期依赖边界 |
| :--- | :--- | :--- | :--- |
| [`common/`](../../common/src/main/scala/cn/xuyinyin/magic/cdc) | `pekko-cdc-common` | 公共内核库 | 核心领域代数与 `CdcFastJson` 零 AST 编码（`model`）、DBSP $\mathbb{Z}$-Set 相位感知折叠（`algebra`）、128 位同态 XOR-Hash 在线对账（`verify`）、三级 CRDT 令牌桶 QoS 与心跳信标（`telemetry`）、方言契约（`spi`）、任务/路由/QoS 目录（`control`）、分区共享日志 `L`（`sharedlog.*`）、表级事件溯源（`journal`）、异构建表与 Schema 演进（`schema`）及 Artery 协议（`cluster`）。**零 `io.debezium`、零 `pekko-http` 依赖。** |
| [`capture/`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture) | `pekko-cdc-capture` | 镜像 `pekko-cdc-capture`<br/>（`CaptureMain`, `role=capture`） | **上游日志采集与全局控制面**。全仓唯一依赖 `io.debezium` 与 `pekko-http` 的模块：承载 REST API（含 `/cdc-qos`、`/cdc-auto-routes`、`/verify`）、Prometheus `/metrics` 与双层 Actor 控制台（`:8080/ui`）、`CaptureDomainSharding` 主备运行时、正则自动建表入流（`CdcAutoRouteEvaluator`）、$O(1)$ 滚动分区回收及 MySQL / PostgreSQL 双引擎采集内核。 |
| [`worker/`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker) | `pekko-cdc-worker` | 镜像 `pekko-cdc-worker`<br/>（`WorkerMain`, `role=worker`） | **纯计算分片执行引擎（Headless Worker）**。承载 `ShardedTaskActivator` 集群单例、100 分片 `TableActor` 状态机、$K=4$ `SubSpanBatchPipeline` 与 `CausalitySlotDetector` 多唯一键调度、无锁 `SnapshotChunkWorker`（MySQL 行构造器与 PostgreSQL `ctid` 物理块切分）、MySQL 批量重写引擎与 PostgreSQL `UNNEST` 列数组引擎。**运行期零 `io.debezium`、零 `pekko-http` JAR。** |
| [`iceberg/`](../../iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg) | `pekko-cdc-sink-iceberg` | 可选开放湖仓模块 | 零 Hadoop 依赖的 Apache Iceberg v2 `SinkApplyEngine` 插件，直写标准 `PAR1` Parquet Data / Equality-Delete 文件并基于 Snapshot Summary 原子提交 `group_ledger` 收据。 |

---

## 快速体验与构建校验

### 1. 一键启动本地端到端集群

前置条件：**JDK 17+**、**SBT 1.9.x**、**Docker**、**jq**。

```bash
./support/deploy/local/quickstart.sh
# 启动完成后浏览器访问 http://127.0.0.1:18080/ui 查看实时 Actor 拓扑控制台
```

### 2. 编译、格式化与全量测试

```bash
sbt 'Test / compile'
sbt testAll
python3 support/scripts/check-layout.py
```

---

## 五篇内核深度技术文章（[`docs/zh/articles/`](articles/README.md)）

1. **[为什么用 Apache Pekko 构建常驻多表 CDC 引擎](articles/01-why-pekko-for-resident-cdc.md)** —— 深入剖析 `Capture`（采集与全局控制面）与无 HTTP 头部的 `Worker`（分片 `TableActor`）物理拆分、冷表 `Passivate` 零堆驻留，以及基于 Artery TCP 的跨节点 `InspectActor` 实时内省协议。
2. **[一行变更的全生命周期：跨回调主键配对、双通道传输与事务组账本](articles/02-source-and-recovery-contract.md)** —— 追踪一次修改主键的 `UPDATE` 如何经 `Link_buf` 跨回调配对、`CdcFastJson` 零 AST 序列化、`prevSubscriptionSeq` 双通道因果校验、目标端本地事务账本去重（支持 MySQL 与 PostgreSQL `UNNEST`），最终省去 81.1% 的状态库写入。
3. **[四状态域故障恢复矩阵与共享日志 O(1) 分区回收](articles/03-real-mysql-journal-failure.md)** —— 拆解 `T -> J -> L -> D` 三处崩溃窗口与 `08S01 CommitUnknown` 确定性裁决、`LIMIT 2 FOR SHARE` 僵尸节点围栏、`RANGE (seq)` 滚动分区 $O(1)$ `DROP PARTITION` + 控制帧归档保活，以及生产实测中的 `Resync` 竞态与 `JacksonMigration` 演进实录。
4. **[无锁并行全量快照、高低水位无损追平与在线 Schema 演进](articles/04-batch-to-stream-low-high.md)** —— 详解复合/无符号主键无锁切片、`B -> Chunks -> F` 右覆盖收敛数学证明、快照期间并发 DDL 触发 `MySQL 1412 (ER_TABLE_DEF_CHANGED)` 的分片级自愈，以及流内多版本 Schema 自动切批演进。
5. **[架构对标与选型边界：Pekko CDC vs Apache Flink CDC 3.6](articles/05-pekko-vs-flink-cdc.md)** —— 从命运共同体粒度、内存模型、存储 GC 到 Kubernetes 实测基准（100 万行快照、500 表二八冷热驻留、毒丸 DDL 故障注入、`SIGKILL` 混沌接管）给出客观的工程选型边界。
