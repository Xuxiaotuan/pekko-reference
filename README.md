# Pekko CDC

面向**多表常驻运行（Multi-Table Resident CDC）**场景设计的分布式 MySQL 实时同步引擎，基于 **Scala 2.13 / Java 17 / Apache Pekko 1.1.3 / Debezium 3.6** 构建。

不同于把每张表的同步建模为批流计算引擎上的“常驻算子拓扑”，Pekko CDC 将**源库单点 Binlog 捕获**与**表级分布式状态机调度**在物理进程与存储域上解耦：同一 MySQL 源实例只维持单条 Binlog dump 连接，成百上千张表作为轻量级 Pekko Cluster Sharding 实体按需激活、独立全量切片、独立退避自愈、空闲自动钝化（Passivate）释放堆内存。

---

## 核心架构与状态域

```mermaid
flowchart LR
  subgraph SRC["Source MySQL"]
    BINLOG["ROW/FULL Binlog +<br/>pekko_capture_control"]
    TABLES["业务源表 (InnoDB)"]
  end

  subgraph CAP["pekko-cdc-capture (Capture Role)"]
    CDS["CaptureDomainSharding<br/>(主备热切 HA)"]
    SMC["SharedMySQLCapture<br/>(Link_buf 前缀屏障)"]
  end

  subgraph STATE["State / Control MySQL"]
    D[("D: Offset / History")]
    L[("L: pekko_capture_log<br/>(Z1 压缩 + ACK 哈希链)")]
    J[("J: event_journal<br/>(表级事件溯源进度)")]
  end

  subgraph WRK["pekko-cdc-worker (Worker Role >= 2)"]
    SCW["SnapshotChunkWorker<br/>(跨节点并行无锁全量)"]
    TA["TableCdcSharding / TableActor<br/>(每表独立状态机 + 空闲钝化)"]
    TCG["TableCdcGraph<br/>(mapAsync(1) + ACK 合并)"]
  end

  subgraph TGT["Target MySQL"]
    T[("T: 业务目标表 +<br/>pekko_sync_cdc_group_ledger")]
  end

  BINLOG --> CDS --> SMC
  SMC -->|"持久追加"| L
  SMC -->|"连续前缀确认"| D
  SMC -.->|"Artery TCP 直推快路"| TA
  L -->|"缺口兜底补齐"| TCG
  TABLES -->|"无表锁主键切片"| SCW --> T
  TA --> TCG
  TCG -->|"1. 同事务幂等落库"| T
  TCG -->|"2. 持久化流进度"| J
  TCG -->|"3. 确认消费水位"| L
```

核心提交顺序不变式：**目标表 DML 与完整组去重账本同事务先行提交（`T`），再推进单表事件溯源日志（`J`），随后向共享捕获域确认消费水位（`L`），最后仅在连续前缀全部覆盖后推进源库恢复位点（`D`）。**

---

## 三模块物理结构

工程按编译期职责边界严格拆分为三个 SBT 模块（`worker` 生产运行期零 Debezium 依赖，`capture` 生产运行期零 HTTP / Sink 依赖）：

| 模块目录 | SBT Project ID | 交付产物 | 核心职责与依赖边界 |
| :--- | :--- | :--- | :--- |
| [`common/`](common/src/main/scala/cn/xuyinyin/magic/cdc) | `pekko-cdc-common` | 内部共享库 JAR | 领域代数模型（`model`）、代际栅栏 JDBC（`jdbc`）、共享日志 `L` 存储与编解码（`MySQLCaptureStore`）、分片推送协议（`TablePushProtocol`）与平台配置契约 |
| [`capture/`](capture/src/main/scala/cn/xuyinyin/magic/cdc/capture) | `pekko-cdc-capture` | 容器镜像 `pekko-cdc-capture`<br/>入口 `CaptureMain` | 独享 `io.debezium` 依赖；承载 `SharedMySQLCapture`、`MySQLCdcGroupAssembler`、`CaptureDomainSharding` 热备分片、慢表配额熔断与三层后台 GC |
| [`worker/`](worker/src/main/scala/cn/xuyinyin/magic/cdc) | `pekko-cdc-worker` | 容器镜像 `pekko-cdc-worker`<br/>入口 `WorkerMain` | 独享 `pekko-http` 与完整执行管线；承载无锁全量（`bootstrap`）、分片表实体与流图（`stream`）、目标端同事务幂等账本（`sink`）与 `/api/v1/cdc-*` 管控 API |

---

## 快速构建与验证

环境要求：**JDK 17**、**SBT 1.9.x**。

```bash
# 1. 编译全部三个模块（主代码 + 测试代码）
sbt 'Test / compile'

# 2. 运行全部单元与集成测试套件
sbt testAll

# 3. 代码格式检查（遵循 .scalafmt.conf, maxColumn = 120）
cs launch org.scalameta:scalafmt-cli_2.13:3.5.9 -- --check --config .scalafmt.conf \
  common/src capture/src worker/src

# 4. 构建两个独立角色的生产容器镜像到本地 Docker
sbt dockerBuild

# 5. 校验三模块目录结构与文档完整性
python3 support/scripts/check-layout.py
```

---

## 文档导航

仓库文档统一收敛于 [`docs/`](docs) 目录，无额外散落索引：

### 1. 工程参考指南（[`docs/guide/`](docs/guide)）
- **[架构与源码导读](docs/guide/architecture.md)**：三模块物理分层、7 个子包核心类索引、`D / L / J / T` 库表清单、HTTP API 与内置监控指标。
- **[配置与账号规范](docs/guide/configuration.md)**：`pekko.cdc.*` 完整 HOCON 配置字典、源库与状态库账号最小权限隔离边界、MySQL 初始化脚本。
- **[部署与运维手册](docs/guide/deployment.md)**：本地双角色联调、Docker Compose 演练与 Kubernetes（`CaptureDomainSharding` + `Worker HPA`）生产部署指南。

### 2. 内核设计系列文章（[`docs/articles/`](docs/articles/README.md)）
面向数据库内核与流计算开发者的五篇深度设计解析（附完整源码行号锚点与实测数据）：
1. [第一篇：多表常驻 CDC 为什么选择 Actor 分片而不是重型流算子图](docs/articles/01-why-pekko-for-resident-cdc.md)
2. [第二篇：单源共享捕获、跨回调事务组配对与 Artery 推拉自愈](docs/articles/02-source-and-recovery-contract.md)
3. [第三篇：四状态域崩溃恢复矩阵、`CommitUnknown` 自证与三层日志回收](docs/articles/03-real-mysql-journal-failure.md)
4. [第四篇：无表锁一致性快照、跨节点并行 Chunk 读取与 Online DDL 演进](docs/articles/04-batch-to-stream-low-high.md)
5. [第五篇：Pekko CDC 与 Flink CDC 3.6 的架构边界、实测数据对比与机理解释](docs/articles/05-pekko-vs-flink-cdc.md)
