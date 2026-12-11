---
title: "2026-12-11 域拆分实施记录：状态库与目标库分开，以及它暴露的冷启动缺陷"
subtitle: "L/J/D 与 T 分实例；已验证快照落库，记录冷启动中的缺陷与未归因现象"
date: 2026-12-11
tags: [refactor, deployment, mysql, cold-start, defect]
---

# 域拆分（①）实施记录

## 结论先行

- **基础设施已完成并验证**：`state-mysql`（32373）与 `target-mysql`（32374）各自独立、各 `512 MB` buffer pool、
  各自 PVC（不再是 `emptyDir`）、各自重启域。
- **代码与测试已完成**：同实例拒绝、单目标成为默认、`targets[]` 可选环境变量。
- **端到端已跑通**：`prov_probe` → `STREAMING / HEALTHY`，目标库 32374 的 `prov_probe_mirror` 得到
  `1=a / 2=b / 3=c`，与源表逐行相等；镜像表由系统**自动创建**。

下面区分已定位的缺陷与尚未归因的分片日志。

---

## 一、为什么必须分实例

迁移前的实测（同一实例、同一 schema）：

```text
TARGET (T)          10,318 tables    958.0 MB
STATE  (L/J/D)          30 tables    175.5 MB
innodb_buffer_pool_size               128 MB   ← 超订 9 倍
storage                               emptyDir ← pod 重建即清空
```

两个后果都已被测到：

1. **缓存压力被当成账本成本。** 账本主键是随机 SHA-256，表一旦超出实例可读缓存，每次插入就是一次随机 B+tree
   页访问：同表 277 行，顺序键 `12 ms` vs 随机键 `205 ms`（`17x`）。论文里的 `1.1 ms/行` 是这个，不是账本固有成本。
2. **一次 pod 重建抹掉整轮。** `emptyDir` 让 `L/J/D` 与 `T` 一起消失，与「这轮没产出数字」不可区分；三次累计
   计数器回退的观测都源于此。

`buffer_pool` 是**实例级**参数，所以只有换实例才能真隔离。这也回答了「同实例换 schema 行不行」：不行，仍共享
池与重启。

## 二、落地形态

| 实例 | NodePort | 承载 | pool | 限额 | 存储 |
| :--- | ---: | :--- | ---: | :--- | :--- |
| `state-mysql` | `32373` | `L` 捕获日志、`J` actor 日志、`D` 源位点、控制目录 | `512M` | `2 CPU / 2 GiB` | PVC 20Gi |
| `target-mysql` | `32374` | `T` 业务镜像 + 该目标的组账本 | `512M` | `2 CPU / 3 GiB` | PVC 40Gi |

组账本**故意留在 `T` 一侧**：它与业务 DML 在同一本地事务里提交，挪到状态实例就把本地事务变成两阶段问题，
正好毁掉 `T` 存在的理由。

清单在 [`support/deploy/kubernetes/cdc-runtime/mysql/`](../../../support/deploy/kubernetes/cdc-runtime/mysql/)，
含 `README.md`、`tuning-configmap.yaml`、两个实例清单与 `provision.sh`（从 secret 取口令，不引入第二份明文）。

## 三、代码侧三条契约

1. **`STATE_AND_TARGET_SHARE_AN_INSTANCE`**：显式配置的 MySQL 目标若解析到状态实例的 `host:port`，**启动失败**。
   不同库名但同实例也算——因为共享池与重启。
2. **唯一配置的目标成为默认**：任务不带 `targetId` 时用它。否则「配了目标但忘了带字段」会静默写回状态库，
   整个拆分变成 no-op。
3. **`targets[]` 的 `url` 为空则丢弃**：模板可带一段惰性配置，未设环境变量时不生效，也不会以「半配置」通过校验。

测试：`TargetIsolationContractSpec` 3 项 + `CdcPlatformSettingsSpec` 新增 2 项。

## 四、冷启动缺陷与分片日志

干净实例暴露了旧环境的初始化依赖。

### 1. 空域准入死锁

准入要求 `durable > ackFloor`。全新库上两者都是 `0`，于是 `0 > 0` 恒假；而**第一个订阅**正是让快照运行、
让消费者存在的前提——两者互相等待，永远解不开。实机表现：`subs=0 consumers=0`，reconciler 每 tick 打
`CAPTURE_STARTING`，任何表都无法订阅。

修法：空域（`ackFloor == 0 && durable == 0`）在宽限期后准入——没有历史可被违反。严格路径与 `durable` 路径不变，
且**不是立刻放行**（宽限期仍需要），避免「刚开始所以暂时为空」被误判。5 个用例覆盖，含「有历史但无确认时仍然拒绝」。

### 2. 持久化 schema 从未被创建

`db/mysql/pekko-persistence-schema.sql` 一直在仓库里，**但没有任何代码加载它**。部署能跑，只因为有人曾手工执行过一次。
更糟的是 `CdcTaskStoreSchema` 里两条 manifest 重写被 `catch {}` 包着，注释写着「the table or column does not exist
on a fresh install」——**代码知道表可能不存在，并选择容忍**。

实机表现：`Table 'cdc_state.snapshot' doesn't exist` → 持久化恢复失败 → 熔断器打开 → 后续每次尝试快速失败。

修法：`PersistenceSchema.ensure` 在 schema 初始化时执行捆绑 DDL。`CREATE TABLE IF NOT EXISTS` 幂等；唯一索引没有
`IF NOT EXISTS`，因此**只按错误码容忍重复索引**（MySQL 1061 / H2 42S11），其余一律抛出并指明资源名。

### 3. 诊断被重试覆盖，拿不到真实原因

`failure_detail` 两次写错，都是让一个**码**压过了唯一有信息量的东西：

- `bench_k4_102433_r2`：`automatic_recovery_exhausted: automatic_recovery_exhausted` 覆盖了真正的
  `capture_not_ready`；
- 本次：`automatic_recovery_exhausted: unclassified_failure`，而真实原因是
  `Table 'cdc_state.snapshot' doesn't exist`。**丢了两遍**——恢复原因存的是码，且只保留「最后一条」错误，
  而那时每次重试报的都是熔断器级联（`Circuit Breaker is open`），不是缺表。

修法：`HaltDiagnosis`。两条规则：**消息永远优先于码**；**保留首次错误**（重试阶梯会把原因变成一串症状，
有信息量的是最早那条）。9 个用例，含一条**差分对照**——把旧的判断表达式用同样输入跑一遍，断言它确实输出了级联。

这一条是**放大器**：修好之后，第一次失败就直接说出了缺陷 4 的名字，后面三个动作都是顺着那句话做的，没有猜。

### 4. 目标表从不自动创建（独立目标实例上必然失败）

`BootstrapTarget.claimMySql` 要求目标表**已存在**、且为空。空这一条是刻意的（防止接管已有数据），
但「已存在」隐含假设了「有人预先建好」——同实例部署时镜像表恰好都在。

实机表现：`IllegalArgumentException: bootstrap target table not found: diag_probe_mirror`。

修法：`claimMySql` 在 `targetRowCount` 判空之前，用已有的 `CdcTargetTableProvisioner.ensureTargetTable`
幂等建表（`CREATE TABLE IF NOT EXISTS`），因此表已存在时行为不变，而已有数据仍会被下一行拒绝。

### 5. 分片日志不能证明配置不一致

`number-of-shards = 100` 是哈希路由的配置；协调器日志中的 `[2] shards` 是当时已记录的分片，不是配置值。
空闲集群显示 `[0] shards` 也正常。没有证据表明任务因「只能路由到 2 个分片」而停滞，或全组 Worker 重启是必要条件。

## 五、端到端证据

```text
源表 prov_probe:        1=a  2=b  3=c
任务相位:               STREAMING / HEALTHY
目标实例 32374 库 cdc_target
  prov_probe_mirror:   1=a  2=b  3=c      ← 逐行相等
```

镜像表**由系统自动创建**（日志 `bootstrap created missing target table table=prov_probe_mirror dialect=mysql`），
不是人工预建。这一条是本次与之前几次失败的关键区别。

此处只验证快照落库和任务进入 `STREAMING`；不等同于验证增量位点推进或数据库实例重启恢复。

## 六、仍未完成

- ② 激活器复用已有的 `CAPTURE_READY` 推送，Worker 兜底改为单飞和轮转分页；万表实机与数据库查询计划仍待验证。
- ③ 已统一增量写入策略配置；默认流水线和分桶策略都已通过实机验收（见 §九、§十），三臂压测结论见 §十一。
- 论文 §8.2.0 的十行尚未重测；三臂压测只覆盖「写机制」，不等于性能表。
- 拆分前的完整备份在 `xjw:~/cdc-backup/cdc_runtime_b9f6daf-20261211-1101.sql.gz`（53 MB），含 1 万张历史镜像表；
  没有恢复到新实例（那些是实验残留，重新 bootstrap 会重建）。

## 七、这一轮的教训

**「能部署」与「能自举」是两件事。** 旧库之所以能跑，是因为它被手工喂过 DDL、也积累过订阅行与分片状态；
换成干净实例后，初始化依赖随之暴露。这与 §8.2.13 的两个「跑到第 N 次才现形」缺陷同源：
**系统的可用性依赖于「上一次留下的状态」，而不是依赖它能从零建起。**

还有一条更具体：**诊断本身就是一项功能。** 缺陷 3 修好之前，同一套代码的失败信息是 `unclassified_failure`；
修好之后它是 `bootstrap target table not found: diag_probe_mirror`。后者直接说出了缺陷 4 的名字，
使得修复只需顺着字面意思做，不必猜。**先把「为什么失败」做对，再修失败本身——顺序反了会付出几倍的时间。**

## 八、激活器与分实例实机复核

Worker 兜底采用单飞门闸和轮转游标；不再每轮分页读取全目录，也不因首批候选一直无法推进而重复只取同一页。已有 `CAPTURE_READY` 推送仍是快速路径。H2 验证分页与过滤，生产门闸测试覆盖排队、执行、异常和拒绝提交。尚未用 MySQL 执行计划或万表实机压测量化扫描成本。

实机日志确认 Worker 兜底重新派发了卡在 `SCANNING` 的探测任务。随后定位到分布式切片未采用与主任务相同的默认目标；现统一切片、主任务、自动建表和 `/verify` 的目标解析。

`activator-v3` 上提交不带 `targetId` 的 `actv3_1796962627`，快照逐行相等。后续一个事务中的更新、删除和插入形成三个 `GROUP`，但独立目标缺组账本，任务以 `protocol_conflict` 暂停。按仓库 DDL 在目标实例初始化账本后，恢复同一任务，源/目标最终均为 `1=303 / 3=404`，`/verify` 返回 `verified / consistent=true`。初始化脚本已接入该 DDL。未做数据库实例故障注入，也未重测论文性能表。

## 九、统一增量写入策略配置

每个 capture 只配置一个 `write-strategy`：`serial`、`sub-span` 或 `bucketed`。不再叠加两种并发机制，也不再接受进程级旧覆盖项。只有旧 `apply-parallelism` 的部署保留原先实际生效的四路 `sub-span`，并提示迁移；显式冲突配置启动时拒绝。分桶仅用于满足约束的 MySQL 批次，不把数据库可能视为等价的字符串主键交给不同桶。

回归：407 通过、5 取消，布局门禁通过。Capture 和 Worker 各两个副本升级至 `write-strategy`，保留线上旧配置以验证兼容行为。Worker 日志出现 `mode=sub-span parallelism=4 window=4`；已有探测任务收到更新后，独立目标库最终为 `1=505 / 3=404`，`/verify` 返回 `verified / consistent=true`。此次未切换到分桶模式，也未运行三臂实机压测、万表复测或论文 §8.2.0 性能复测。

## 十、分桶策略实机验收

把 Worker 的 `write-strategy` 改成 `{ mode = "bucketed", parallelism = 4 }`（去掉旧的 `apply-parallelism`），滚动重启后提交 `bkt_probe` 任务。日志确认策略生效：

```text
CDC write strategy task=09126cea7618... mode=bucketed parallelism=4 window=1
```

负载刻意覆盖两类组：40 条各自独立的自动提交插入（每条事务一个单成员组），外加一个 4 行的多成员事务、一次更新和一次删除。源端 `bkt_probe` 与目标端 `bkt_probe_mirror` 最终都是 43 行，`SUM(id)=1123`，逐行 CRC 合计相同；`/verify` 返回 `verified / consistent=true`（`sourceDigestHex = targetDigestHex = 22d056e6…`）。

这证明分桶路径在独立目标实例上能正确落数，且单成员组（这次的主负载）不会因为分桶而丢更新。之后把 ConfigMap 恢复为验收前的旧配置并再次滚动，以免线上长期停在实验模式。

仍未由这次验收覆盖的：分桶在多成员大事务下的吞吐对比、万表复测、实例故障注入、论文 §8.2.0 复测。

**一条操作记录**：`POST /cdc-tasks/batch` 首次调用会等源端目录连接池初始化，超过 20 s 请求超时后会返回 503，但**任务其实已经建好**；重试同一 generation 会得到 `TABLE_ALREADY_SUBSCRIBED` 的暂停任务。这不是缺陷修复项，但重测时要先查任务列表再决定是否重提。

## 十一、三臂写机制压测（拆分后首次）

同一张表形（`id BIGINT` 主键 + `grp INT` + `payload`），每轮先种 5,000 行，快照进入 `STREAMING` 后写 60 个事务 × 100 行，每臂 3 轮、同一镜像端口，只换写机制：

| 臂 | 配置 | 三轮 e2e 行/秒 | 中位 | p99 区间 |
|---|---|---|---|---|
| `k1a1` | `serial` | 1351 / 1444 / 1521 | **1444** | 3.6–4.0 s |
| `k4a1` | `sub-span` 4 | 1314 / 699 / 1484 | **1314** | 3.7–5.1 s |
| `k1a4` | `bucketed` 4 | 1485 / 1328 / 723 | **1328** | 3.7–8.0 s |

结构性指标三臂一致：每轮组账本都 +6,000 行（1 行/业务行），状态实例 `InnodB_rows_inserted+updated` 都是 6,224–6,280（约 1.04 行/业务行）。

**结论：在这个负载上，三种机制彼此不可区分。** 臂间中位差最大 10%（1444 vs 1314），而同一臂内极差达 2.05–2.1 倍（699→1484、723→1485）。一个低于自身噪声的差异不能当作「分桶更快」或「sub-span 没用」的证据。这与 2026-12-09 那次「臂间离散度 2.11x 大于臂间中位差 1.08x」是同一个结论，只是这次不是只因为池子小：池子从 128 MB 提到 512 MB、状态域与目标域分开后，**串行从 723 中位升到 1444**，三种写机制的相对顺序仍未因此分开。

可说的只有一点：**统一配置这件事本身有成立的理由，但它属于「删掉一个含糊的开头」，不属于「调参提速」**。三个模式都真实存在、都能落正确的数；在 100 行/事务、单分片、单目标实例、不经网络分层的条件下，提交并发不是瓶颈，至少不是能被这个测法看见的瓶颈。如果要给论文一个写机制的结论，得先把噪声源处理掉（多轮交错、同轮多臂、固定种子与固定行数、把目标侧连接数控制为常量），否则任何差值都是噪声抽签。

### 这次压测暴露的两个真实缺陷

**一、基准脚本还指向拆分前的目标库。** `env.sh` 里 `TGT_PORT=32373 / TGT_DB=cdc_runtime_b9f6daf`，而拆分后 `cdc_control` 对那个库已经没有权限。`p2_ktput.py` 于是每次读目标都拿到 0 行，等满 300 秒超时，再被行数比对判为 `REJECTED: target holds 0 rows, expected 11000`——**三臂全部作废，但脚本不会崩，只会很慢**。如果不是上一轮刚加的行数校验，这里会静静地产生一组「20 行/秒」的假数据。基础设施拆分必须把「测量脚本的端点」当成同一次变更的一部分。

**二、「state writes」在拆分后读错了实例。** 脚本从目标实例读 `Innodb_rows_inserted` 当状态域写入量，这在拆分前成立（`L/J/D` 与镜像同实例），拆分后读到的是镜像写入。现已改为 `STATE_*` 独立读数，`TGT_*` 只用于镜像行数与组账本，`env.example.sh` 同步写清三个端点的归属。

两处都是在「基础设施变了、测量没变」时才会出现的错误：结果不报错，只是安静地变成另一个量。

## 十二、万表复测（2026-12-11 18:00–18:40）

目的不是再刷一个数字，而是回答两个问题：**1 万张表能不能被目录化并保持 API 可用**，以及**排队的那一批到底会不会被推进**。上一轮的结论是「`QUEUED 9,992` 不动」，当时只能归因到激活器兜底。

### 结果

| 环节 | 实测 |
|---|---|
| 源端建 10,000 张表 | 1,302 s（7.7 张/秒） |
| 目标端建 10,000 张镜像 | 297 s（33.7 张/秒） |
| 一条正则批量注册 10,000 个任务 | 目录行数 0 → 10,000 约 60–90 s（>100 个/秒） |
| 目录 10,000 行时的列表接口 | 3–5 ms（最差一次 38.7 ms） |
| Worker 堆 | 注册前 718 MiB，观察期 715–719 MiB |
| 45 分钟后的相位 | `QUEUED 9,836` / `STREAMING 164`，仍在推进 |

**目录化成立**：一次正则、10,000 个任务、API 仍然毫秒级，worker 堆几乎不动。

**激活不成立**：这不是「卡死」，是**每分钟约 30 张**的稳定速率。5 分钟采样序列（任务相位 `STREAMING`）：5 → 39 → 80 → 102 → 139 → 164；同期订阅 `CAPTURE_READY` 为 163。按此外推，1 万张需要约 5.5 小时。

一处容易读错的细节：订阅表里的 `STREAMING` 只有 16，而任务表是 164。前者是订阅状态词表里的一个桶，不是任务相位；判断 worker 是否跟得上要看任务表。164 对 163 说明 **worker 严格跟住了 capture 的就绪速率，准入不是瓶颈**。

### 卡点已从 worker 移到 capture

- 9,939 个订阅停在 `state=QUEUED`，对应任务的 `captureReadiness` 是 `UNKNOWN`；worker 的 `listAwaitingWake` 只接受 `CAPTURE_READY`，所以**它没有可派发的对象**。上一轮修的兜底、轮转、单飞都没有被触发，也就无从发挥。
- `CaptureSubscriptionReconciler` 的 tick 持续报 `reconcile appears wedged ... runningForMs=80000..169000 warnings=296`：一页 256 个候选串行处理，单个约 0.7 s（查 schema、连源库做 JDBC 元数据校验、读 checkpoint、写一条 `SUBSCRIBE` marker），一页约 3 分钟，期间所有 tick 被丢弃。
- Worker 侧一拿到 `CAPTURE_READY` 就立刻自举，日志可见 `coldx_03125`、`coldx_03370` 这类分布在不同位置的表 `QUEUED -> SCANNING`，**没有看到「只处理前几页」的饥饿**；任务 `STREAMING` 也始终紧贴订阅 `CAPTURE_READY`。所以这一轮的意义是：排除 worker 激活器与准入，把问题定位到 capture 的逐表订阅路径。

另外一条与规模相关的现象：建 1 万张表在源库产生 34,225 条 schema change，Debezium 在引擎重启时用 3 秒重放了全部记录；建表速率因此只有 7.7 张/秒（目标端无 binlog 负担，是 33.7 张/秒）。

### 这一轮修掉的测量缺陷

- `cold10k.sh` / `cold10k_query.py` / `cold10k_watch.py` 仍从**目标实例**读 `pekko_cdc_tasks_v1`。拆分后该表在状态域，读目标只会得到空结果——而空结果与「任务全没了」无法区分。三处均改为 `STATE_*`。
- 新增 `cold10k_phase.py`：按固定墙钟采样相位直方图与 API 延迟。`cold10k_watch.py` 会在目录停止增长两个样本后自行退出，建表阶段目录本就是平的，用它看不到激活过程。
- 记录一条仍未修的语义问题：批量接收是同步的，10,000 个任务会让客户端在 20 s 收到 Pekko 超时，而服务端继续工作并最终建满 10,000 行。**「接收耗时」只能靠观察目录增长得到，不能看 HTTP 返回。**

### 尚未满足的

1 万张的「能被激活」还没有达标。要让 5.5 小时变成可用数字，需要把 capture 的逐表订阅改成成批：一次页面内合并 schema 校验与 checkpoint 读取，marker 批量写入，而不是每张表一次源库往返。这是结构性改动，不是参数调整。

### 另一个与规模相关的数字：状态库的稳态查询量

把两个角色分别缩到 0 再测 `Com_select`，得到的是：

| 部署 | `Com_select` |
|---|---|
| 全开（capture 2 + worker 2） | 7,771/s |
| worker 2、capture 0 | 2,617/s |
| capture 2、worker 0 | 7,810/s |

两点值得记下：

1. **稳态查询绝大部分来自 capture 进程，不是 worker**，也不是随活跃表数增长的量（同时段任务 `STREAMING` 从 202 到 202 完全不动，查询量仍然是 7.5–7.8k/s）。所以激活慢不是被这堆轮询吃掉了 CPU，而是订阅路径本身每张表要付的固定代价。
2. 两个角色单独测时相加（2.6k + 7.8k）超过全开的 7.7k，说明它们本来就在争抢同一批连接/线程，不是两个互不相干的负载。这条需要在批量化之后重测，否则无法判断收益。

为了让这个「固定代价」可度量而不是靠猜，`SharedMySQLCapture.subscribe` 已埋了分段计时（`schema` / `source-verify` / `checkpoint` / `register` / `marker`，每 200 次以 INFO 输出均值）。这版已编译通过，但尚未构建镜像上线，所以下面没有它的读数。
