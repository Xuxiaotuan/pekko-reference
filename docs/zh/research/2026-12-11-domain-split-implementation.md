---
title: "2026-12-11 域拆分实施记录：状态库与目标库分开，以及它暴露的五个冷启动缺陷"
subtitle: "L/J/D 与 T 分实例；端到端已跑通，过程中挖出五个「只在干净环境里才暴露」的假设"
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

过程中共修复**五个**缺陷，它们的共同点：在「有人手工喂过 DDL、且积累过历史状态」的旧环境里都不会出现。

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

## 四、拆分暴露的五个冷启动缺陷

它们的共性：**旧环境里都不存在**，因为旧环境被人手工喂过 DDL、也积累过订阅行与分片状态。换成干净实例后，
五个「从未被走到」的假设同时暴露。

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

实机表现：`IllegalArgumentException: bootstrap target table not found: prov_probe_mirror`。

修法：`claimMySql` 在 `targetRowCount` 判空之前，用已有的 `CdcTargetTableProvisioner.ensureTargetTable`
幂等建表（`CREATE TABLE IF NOT EXISTS`），因此表已存在时行为不变，而已有数据仍会被下一行拒绝。

### 5. 集群换配置后 ddata 分片数残留

配置是 `number-of-shards = 100`，但 `DDataShardCoordinator` 报 `moved to the active state with [2] shards`：
`state-store-mode = ddata` 把分片分配持久在 CRDT 里，**换镜像不重置**。表已 admitted、订阅已 `CAPTURE_READY`，
任务却长期停在 `QUEUED`，日志里没有任何报错。

修法（运维层面）：把所有 worker 缩到 0 再拉起，协调器以 `[0] shards` 重建。这不是代码修复，而是一条
**部署前提**：改了分片数或分片类型之后，必须整组重启 worker。应写进运维文档，而不是留给下一个人去猜。

## 五、端到端证据

```text
源表 prov_probe:        1=a  2=b  3=c
任务相位:               STREAMING / HEALTHY
目标实例 32374 库 cdc_target
  prov_probe_mirror:   1=a  2=b  3=c      ← 逐行相等
```

镜像表**由系统自动创建**（日志 `bootstrap created missing target table table=prov_probe_mirror dialect=mysql`），
不是人工预建。这一条是本次与之前几次失败的关键区别。

仍存在的一处**前置条件**：`number-of-shards` 变更后必须整组重启 worker（缺陷 5），否则任务会静默停在 `QUEUED`。

## 六、仍未完成

- ② 激活器推式 + 闸门、③ 合并并行度旋钮尚未开始。
- 缺陷 5 只是运维绕法，没有代码守卫：改分片数后忘记重启，症状是「任务 `QUEUED` 且无任何报错」。这与 §8.2.14
  记录的两个静默活性缺陷同类，应在本轮之后补一条启动期断言（配置分片数 vs 协调器实际分片数不一致时 WARN）。
- 拆分前的完整备份在 `xjw:~/cdc-backup/cdc_runtime_b9f6daf-20261211-1101.sql.gz`（53 MB），含 1 万张历史镜像表；
  没有恢复到新实例（那些是实验残留，重新 bootstrap 会重建）。

## 七、这一轮的教训

**「能部署」与「能自举」是两件事。** 旧库之所以能跑，是因为它被手工喂过 DDL、也积累过订阅行与分片状态；
换成干净实例后，五个从未被走到的假设同时暴露。这与 §8.2.13 的两个「跑到第 N 次才现形」缺陷同源：
**系统的可用性依赖于「上一次留下的状态」，而不是依赖它能从零建起。**

还有一条更具体：**诊断本身就是一项功能。** 缺陷 3 修好之前，同一套代码的失败信息是 `unclassified_failure`；
修好之后它是 `bootstrap target table not found: prov_probe_mirror`。后者直接说出了缺陷 4 的名字，
使得修复只需顺着字面意思做，不必猜。**先把「为什么失败」做对，再修失败本身——顺序反了会付出几倍的时间。**
