---
title: "2026-12-11 域拆分实施记录：状态库与目标库分开，以及它暴露的两个冷启动缺陷"
subtitle: "L/J/D 与 T 分实例；顺带发现「空域准入死锁」与「持久化 schema 从未被创建」"
date: 2026-12-11
tags: [refactor, deployment, mysql, cold-start, defect]
---

# 域拆分（①）实施记录

## 结论先行

- **基础设施已完成并验证**：`state-mysql`（32373）与 `target-mysql`（32374）各自独立、各 `512 MB` buffer pool、
  各自 PVC（不再是 `emptyDir`）、各自重启域。
- **代码与测试已完成**：同实例拒绝、单目标成为默认、`targets[]` 可选环境变量；新增 10 个用例全通过。
- **端到端数据落地尚未确认**：探测任务最终停在 `PAUSED / automatic_recovery_exhausted: unclassified_failure`，
  而**真正原因被重试覆盖掉了**（已知缺陷），尚未定位。

这是一个诚实的中间状态：结构改对了，但「一条数据从源表走到目标库」这一步还没在拆分后的环境里跑通。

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

## 四、拆分暴露的两个冷启动缺陷（都是新发现）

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

## 五、仍未完成

- **端到端数据落地未确认。** 探测任务（`split_probe` → `split_probe_mirror`）最终 `PAUSED`，`failureCode` 为
  `automatic_recovery_exhausted: unclassified_failure`，而**底层原因已被重试覆盖**——这正是论文 §8.2.13 记录的那条
  「诊断被自己的重试擦掉」。要定位需要先让 `failureDetail` 保留首因。
- ② 激活器推式 + 闸门、③ 合并并行度旋钮尚未开始。
- 拆分前的完整备份在 `xjw:~/cdc-backup/cdc_runtime_b9f6daf-20261211-1101.sql.gz`（53 MB），含 1 万张历史镜像表；
  没有恢复到新实例（那些是实验残留，重新 bootstrap 会重建）。

## 六、这一轮的教训

**「能部署」与「能自举」是两件事。** 旧库之所以能跑，是因为它被手工喂过 DDL、也积累过订阅行；换成干净库后，
两个从未被走到的分支立刻暴露。这与 §8.2.13 的两个「跑到第 N 次才现形」缺陷同源：**系统的可用性依赖于
「上一次留下的状态」，而不是依赖它能从零建起。**
