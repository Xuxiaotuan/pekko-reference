# Pekko CDC（中文文档总览）

**基于 Apache Pekko Cluster Sharding 的分布式、表级隔离常驻多表 MySQL CDC 同步引擎**
构建于 **Scala 2.13 · Java 17 · Apache Pekko 1.1.3 · Debezium 3.6** · 采用 **[Apache-2.0](../../LICENSE)** 开源协议

**[English README](../../README.md)** · **[五篇内核深度剖析专栏](articles/README.md)** · **[五篇 Apache Pekko 实战教材](pekko-guide/README.md)** · **[八篇 Apache Pekko 原理与架构](pekko-internals/README.md)** · **[六篇 Scala 2/3 深入解析](scala-guide/README.md)** · **[系统架构论文定稿](research/2026-12-06-pekko-cdc-sharded-actor-cdc-paper-rewrite.md)** · [架构与 SPI 扩展指南 (EN)](../guide/architecture.md) · [配置参考手册 (EN)](../guide/configuration.md) · [部署与运维指南 (EN)](../guide/deployment.md) · [更新日志](../../CHANGELOG.md)

---

## 为什么构建 Pekko CDC？

传统流计算 CDC 管道通常将多表同步建模为由全局 Chandy-Lamport Checkpoint Barrier 协调的作业级算子图（Job-Scoped Operator DAG）。当面对单台在线 OLTP MySQL 实例上的**数千至数万张常驻业务表**——伴随高频在线加表/重刷、显著的二八冷热偏斜（绝大多数表处于静默冷态，偶发批量任务同时唤醒上千张表）以及偶发的破坏性 `ALTER TABLE` 变更时——静态作业拓扑往往面临 **Binlog 连接随作业拆分倍增、动态加减表打断在运健康表、以及万表元数据常驻堆内存** 三大结构摩擦。

**Pekko-Native CDC v2（生产基线 `3d67e28`，5 模块无环架构：`common / storage / capture / worker / iceberg`）** 在内核层面将 **单连接上游采集与全局控制面（`Capture`）** 与 **零 HTTP / 零 Debezium 头部的表级分片执行引擎（`Worker`）** 彻底解耦：

![Pekko CDC 分布式 Actor 分片架构与 D/L/J/T 四状态域](../assets/arch-overview.svg)

- **单源单连接采集与 `appendBatchAndCover` 单事务原子合并（`LocalCaptureDomains` + `SharedMySQLCapture`）**：每个 Capture Pod 本地竞争 `2 s` TTL 租约纪元（`FencedJdbc` 围栏防脑裂），全局唯一活跃 owner 仅维持 **1 条物理 Binlog 连接**；通过类 InnoDB `Link_buf` 的 `Pending` 前缀屏障完成跨回调主键更新（`pk.d + pk.c`）配对，锁外执行 `CdcFastJson` 零 AST 流式编码与 `ThreadLocal[Deflater]` `"Z1:"` 压缩，锁内单事务原子写入按 `RANGE (seq)` 分区的共享日志 `L`、订阅窄列 `last_group_seq` 与密码学 `ACK` 锚点，同时经 **Pekko Artery TCP** 旁路直推至下游 `TableActor`（**千表冷唤醒与热态扇出均实现 `1,000 / 1,000` 零查库直推命中**）。
- **9 态纯函数表级状态机与冷表零堆驻留（`TableActor` + `createStreamingAsync`）**：每张活跃表对应集群 100 个哈希分片上的独立 `TableActor` 状态机，零 JDBC 阻塞引用；冷表被 Artery 消息唤醒时自动通过 `initialPushed` 预置首帧直推包并异步恢复会话，彻底消除状态库 `Initial` 读风暴；任意单表遇到破坏性 DDL（如 `DROP COLUMN`）0 重试确定性冻结于 `PAUSED`，其余九千多张健康表 `0` 重启；空闲满 30 分钟自动 `Passivate` 卸载回 **`0 B` JVM 堆内存**。
- **无锁波次对齐快照、`F = B` 空表秒切与 `(B, F]` 右覆盖收敛（`SnapshotChunkWorker`）**：零 `FTWRL` 全局锁，短事务 `CONSISTENT SNAPSHOT` 支持联合主键行构造器与 `BIGINT UNSIGNED` 区间扫描，空表自动走 `F = B` 零行直切配合 `SUBSCRIBE_BATCH / F_BATCH` 批量控制围栏——实机支撑 **双域 `19,996` 对源/目标 MySQL 表 100% 同步并通过 `LiveXorHashVerifier` 同切点 128 位 XOR-Hash 对账（`0` 差异）**。
- **无跨库 XA 的精确一次落库与双条件账本裁剪（`D / L / J / T` 四状态域）**：单表内部经 $K=4$ `SubSpanBatchPipeline`（含双槽局部栅栏与 1,024 槽二级唯一键因果检测器）与 DBSP $\mathbb{Z}$-Set 折叠后，显式编译为多行 `INSERT VALUES (...),(...) ON DUPLICATE KEY UPDATE` 与 `DELETE WHERE pk IN (...)`，与 Savepoint 乐观认领的 64 字节收据同事务原子提交（`T`），反哺省去 **81.1%+** 的状态库 `event_journal` 写入（`J`），并通过 `TTL + scope_floor` 双条件安全裁剪收据（MySQL 8.0.36 65 分钟 770 轮浸泡 `0` 异常）。

---

## 内置双层 Pekko Actor 运行时控制台（`/ui` & `/metrics`）

`pekko-cdc-capture` 原生内置零外部前端构建依赖的运行时控制台（`:8080/ui`）与 Prometheus 指标端点（`:8080/metrics`），支持非唤醒式跨节点 Actor 实时内省（Zero-Wake `InspectActor`）：

### 1. 集群物理拓扑、主备租约与分片驻留视图（`Layer 1: Cluster Topology`）
一屏展示 `Capture` 主备租约节点、无头 `Worker` 计算节点、100 个分片路由矩阵与底部 `0 B JVM Heap` 钝化冷表池：

![Pekko CDC 集群物理 Pod 与 Actor 分片拓扑](../assets/ui-cluster-topology.png)

### 2. 单表四状态域闭环执行管道（`Layer 2: Execution Pipeline DAG`）
下钻任意订阅表，直观呈现 `D -> L / Artery 直推 -> T -> J -> Consumer ACK -> Partition GC` 的闭环水位与异常根因诊断：

![Pekko CDC 单表四状态域闭环 DAG](../assets/ui-table-pipeline-dag.png)

### 3. 非唤醒式跨节点 Pekko Typed Actor 与邮箱内省（`Zero-Wake InspectActor`）
先核查 `ShardRegion` 在驻路由快照避免误唤醒钝化冷表，仅对堆内热态 `TableActor` 经 Artery TCP 实时采集实例 `#UID`、FSM 状态、剩余钝化倒计时与子 Actor 监管树：

![Pekko CDC 实时 Typed Actor 内省与监管树](../assets/ui-actor-introspection.png)

---

## 核心实证与 Flink CDC 3.6 对账总表（截至 2026-12-15，`3d67e28`）

![命运共同体对比：Flink CDC 全局算子图 vs Pekko CDC 表级分片 Actor](../assets/pekko-vs-flink-architecture.svg)

| 对照场景与资源口径 | Pekko-Native CDC v2（`3d67e28`） | Flink CDC 3.6（`release-3.6.0`） | 实测结论与物理成因 |
| :--- | :--- | :--- | :--- |
| **本地严格等总资源单表突发（单核 `3×1C / 4.5GiB`，交替 3 轮）** | **`2,725.55 rows/s`**（较初版 `1,113.44` 提速 **`+144.8%`**，P95 `6,350 ms`，内存 `1,463 MiB`） | **`10,417.77 rows/s`**（`p=1`，P95 `996 ms`，内存 `1,586 MiB`） | 源目 `25,001` 行 SHA-256 全一致；Pekko 内存低 `123 MiB` |
| **本地严格等总资源单表突发 — Stage 4 `mysql`（双核 `3×2C / 4.5GiB`）** | **`4,068.55 rows/s`**（峰 `4,362.08`，P95 `3,371 ms`，内存 `1,559 MiB`） | **`11,670.82 rows/s`**（`slots=2, p=2`，P95 `558 ms`，内存 `1,712 MiB`） | 差距收敛至 `2.87×`（内存低 `152 MiB`） |
| **本地严格等总资源单表突发 — Stage 5 `pekko-wal`（双核 `3×2C / 4.5GiB`）** | **`6,066.59 rows/s`**（峰 **`6,122.22`**，**`5.45×`** 基线，P95 **`1,901 ms`**，`jdbcGroupRows=0`，内存 **`1,560 MiB`**） | **`10,363.47 rows/s`**（`slots=2, p=2`，P95 `594 ms`，内存 `1,738 MiB`） | 差距压至 **`1.71×`（最佳配对 `1.68×`）** 且内存低 **`178 MiB`**；剩余倍数即目标端 64B `group_ledger` 精确一次防重与 WAL 解耦成本 |
| **128,000 行无锁全量快照建流（K8s 同节点每 Pod `1C/1Gi`）** | 2026-12-10 轮 **`8.706 s`**（`14,703 rows/s`）；2026-12-12 优化轮 **`3.582 s`**（`35,734 rows/s`，`n=6`） | `p=1`: `24.788 s` / `p=2`: `16.667 s` / **`p=4`: `12.788 ~ 12.835 s`**（`~10,000 rows/s`） | 直写免 TM 堆内 8,096 行 Map 缓冲，且切片落完免等全局 Checkpoint 立即切流 |
| **在线动态加表（5 表高频写入中接入第 6 表）** | 新表首行 **`4.98 s`**，**原有 5 张运行表停写 `0.0 s`**（`6/6` 采样零静默窗） | 取消并重提 6 表 SQL 作业：首行 `16.85 s`，**原有 5 表停写中位 `14.2 s`** | 表级实体正交调度，动态加减表对在运健康表零打断 |
| **单表毒丸 `DROP COLUMN` 隔离** | 故障表 0 重试确定性冻结于 **`PAUSED`**；健康表 `0` 重启 | `region` failover 下健康表数据流同样不断流，但坏管道致作业在 `RUNNING ↔ RESTARTING` 翻转 | `region` 策略下数据面均可存活，核心差异在控制面运维确定性 |
| **进程 `SIGKILL` 故障接管（新写入行可见 RTO）** | 租约选举 **`245 ~ 466 ms`**，Debezium 冷启 `1.5 ~ 2.1 s`，**行可见中位 `5,308 ms`** | 强杀承载任务的 TM：**行可见中位 `3,997 ms`** | Flink 略快 `1.3 s`（Pekko 死守单源 1 条连接，接管需现场建连） |
| **万表双域冷启动、恢复与千表冷唤醒（K8s 实机）** | **双域 `19,996 / 19,996` 对表同切点对账 `0` 差异**；10k 目录 API **`4.2 ms`**；**千表冷唤醒与热态均 `1,000/1,000` 直推命中**（冷唤醒中位 `21.72 ~ 23.27 s`，热态 `8.82 s`） | 未在 `1 GiB` 小规格跑万表（`tableSchemas` 与切片状态随表数驻留枚举器与快照） | 单源 1 条连接支撑万表级多租户常驻治理 |

---

## 四模块编译期物理隔离（`common` / `capture` / `worker` / `iceberg`）

| 模块目录 | SBT 工程 ID | 运行角色与交付镜像 | 核心职责与运行期依赖边界 |
| :--- | :--- | :--- | :--- |
| [`common/`](../../common/src/main/scala/cn/xuyinyin/magic/cdc) | `pekko-cdc-common` | 公共内核库 | 事件组代数与 `CdcFastJson` 零 AST 编码（`model`）、DBSP $\mathbb{Z}$-Set 相位感知折叠（`algebra`）、`LiveXorHashVerifier` 同切点 128 位 XOR-Hash 对账（`verify`）、CRDT QoS 与心跳信标（`telemetry`）、`RANGE (seq)` 分区共享日志 `L` 与窄列 `last_group_seq`（`sharedlog.*`）、表级事件溯源 `BootstrapJournal`（`journal`）、Schema 演进（`schema`）及 Artery 协议（`cluster`）。**零 `io.debezium`、零 `pekko-http` 依赖。** |
| [`capture/`](../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture) | `pekko-cdc-capture` | 镜像 `pekko-cdc-capture`<br/>（`CaptureMain`, `role=capture`） | **单源日志采集与全局控制面**。全仓唯一依赖 `io.debezium` 与 `pekko-http` 的模块：承载 REST API、Prometheus `/metrics` 与双层 Actor 控制台（`:8080/ui`）、`LocalCaptureDomains` 租约纪元主备竞选、`SharedMySQLCapture` + `appendBatchAndCover` 单事务合并及 $O(1)$ 滚动分区回收。 |
| [`worker/`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker) | `pekko-cdc-worker` | 镜像 `pekko-cdc-worker`<br/>（`WorkerMain`, `role=worker`） | **无头部分片计算执行引擎（Headless Worker）**。承载 `ShardedTaskActivator` 集群单例、100 分片 9 态 `TableActor`、`createStreamingAsync` 异步物化与唤醒帧预置、$K=4$ `SubSpanBatchPipeline` + `CausalitySlotDetector`、跨节点 `SnapshotChunkWorker` 以及显式多行 SQL + Savepoint 双条件账本 `MySQLCdcApplyEngine`。**运行期零 `io.debezium`、零 `pekko-http` JAR。** |
| [`iceberg/`](../../iceberg/src/main/scala/cn/xuyinyin/magic/cdc/sink/iceberg) | `pekko-cdc-sink-iceberg` | 可选湖仓扩展模块 | 零 Hadoop 依赖的 Apache Iceberg v2 `SinkApplyEngine` 扩展实现。 |

---

## 快速体验与全量校验

```bash
# 1. 一键拉起本地 Docker 端到端验证栈（访问 http://127.0.0.1:18080/ui 查看实时 Actor 控制台）
./support/deploy/local/quickstart.sh

# 2. 运行全仓 512 条单元、协议边界与消融测试 + 820+ 文档链接与模块隔离检查
sbt "common/test; capture/test; worker/test"
python3 support/scripts/check-layout.py
```

---

## 五篇内核深度剖析长文（[`docs/zh/articles/`](articles/README.md)）

1. **[（一）从连接绑定到分片解耦：多表常驻 CDC 的执行模型与资源边界](articles/01-why-pekko-for-resident-cdc.md)** —— 拆解万表目录冷热解耦、`LocalCaptureDomains` 租约纪元与类 InnoDB `Link_buf` 前缀屏障、9 态纯函数 `TableActor`、零唤醒 `InspectActor` 内省，以及千表并发冷唤醒从 `0/1,000` 到 **`1,000/1,000` Artery 直推命中**的破局实录。
2. **[（二）一条行变更的内核生命周期：事件组组装、双路队列与目标账本](articles/02-source-and-recovery-contract.md)** —— 追踪跨回调主键配对组 $I_g$、火焰图三次热路径手术、`appendBatchAndCover` 单事务原子合并、`prevSubscriptionSeq` 双路无锁状态机，以及 Savepoint 乐观账本 + 显式多行 SQL + $K=4$ `SubSpan` 将单表吞吐推至双核 **`4,362 rows/s`** 的完整链路。
3. **[（三）跨存储域崩溃恢复与日志 Purge：`D / L / J / T` 对齐、同切点对账与 $O(1)$ 分区回收](articles/03-real-mysql-journal-failure.md)** —— 详解 `08S01 CommitUnknown` 裁决、`LIMIT 2 FOR SHARE` 僵尸 Worker 围栏、`RANGE (seq)` 滚动分区控制帧救援 $O(1)$ `DROP PARTITION`、`TTL + scope_floor` 双条件账本裁剪（65 分钟浸泡）与 `LiveXorHashVerifier.verifyAtCut` 双域 `19,996` 表零差异对账。
4. **[（四）无锁全量转流与多版本 Schema：从一致性快照切分到在线加列](articles/04-batch-to-stream-low-high.md)** —— 用双会话 SQL 反例证伪跨连接游标续扫，剖析联合主键行构造器波次对齐切片、`(B, F]` 右覆盖收敛与二级唯一键因果槽守卫、`F = B` 空表零行直切与批量围栏、`MySQL 1412` 切片自愈及流内 `schemaId` 卡缝演进。
5. **[（五）路线裁决与实测对照：表级 Actor 状态机与 Flink CDC 全局 Barrier 算子图](articles/05-pekko-vs-flink-cdc.md)** —— 逐类对照 Flink CDC 3.6 源码与 Pekko CDC `ed8a9ae`，完整呈现本地 30 轮严格等总资源单核/双核突发演进、K8s 快照与动态加表（旧表 `0.0 s` 停写）、毒丸 `region` 对照、`SIGKILL` 接管及三维工程选型决策表。
