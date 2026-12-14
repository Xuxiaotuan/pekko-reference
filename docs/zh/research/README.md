# Pekko CDC Formal Paper, Survey & P1-P8 Verification Suite

## 2026-12-14 · Pekko-Native CDC v2 架构演进 RFC

- [**RFC-001：Pekko-Native CDC v2 架构演进设计文档（`feat/pekko-native-v2`）**](2026-12-14-rfc-pekko-native-v2-architecture.md) · 涵盖 Track A（`ByteBufferSerializer` / `DurableStateBehavior` / `ShardedDaemonProcess`）、Track B（`WorkPullingProducerController` 拉模式快照 / `ExternalShardAllocationStrategy` 热表动态漂移）与 Track C2（`SharedLogBackend` SPI / `CaptureRingBuffer` / Pekko 三副本 Epoch Quorum 顺序段 WAL）。

## 2026-12-12 · 论文、开源实现与项目架构复核

- [修改手册（16 项）](2026-12-12-pekko-cdc-implementation-guide.md) · 从论文位置、反例和推演到修改顺序、源码入口、验收与回退。
- [原始研究记录](2026-12-12-pekko-cdc-review-original.md) · 保留对 `998d920` 的评价、来源及当时的实验边界。
- [架构深度分析](2026-12-12-pekko-cdc-architecture-deep-dive.md) · 两个 MySQL 反例、快照与恢复、万表调度、对账和双节点验证设计。
- [合并与验收记录](2026-12-12-pekko-cdc-correctness-validation.md) · 合并代码变更、测试和真实数据库验证，并明确标注仍缺的生产验收证据。

## 论文与研究索引

The formal system paper, cross-engine source-code comparisons, two-phase `P1-P8` roadmap, and verified `#1-#26` lifecycle audit documents are maintained in [`docs/zh/research/`](README.md):

- [**Pekko CDC：基于共享日志与分片 Actor 的常驻多表变更捕获（2026-12-14 正式重写定稿 @ `ed8a9ae`）**](2026-12-06-pekko-cdc-sharded-actor-cdc-paper-rewrite.md) · 含单核/双核等总资源 30 轮 Pekko vs Flink 对比、两域 19,996 表切点对账、65 分钟收据 TTL 淘汰及千表冷唤醒 100% 直推消融实证
- [Sharded Virtual-Actor State Machines over a Range-Partitioned Shared Log (Archival Long Draft)](2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md)
- [Next-Generation P1-P8 Architectural Roadmap (All Implemented & Verified)](2026-12-06-pekko-cdc-roadmap.md)
- [Phase 1 (P1-P3) Detailed Implementation Specification](2026-12-06-pekko-cdc-phase1-implementation-spec.md)
- [End-to-End Lifecycle Code Audit Ledger (#1-#26)](2026-12-06-pekko-cdc-sigmod-rebuttal-and-tuning-plan.md)
- [Industrial CDC Engines Source Comparison](2026-12-06-pekko-cdc-industrial-engines-comparison.md)
- [Academic & Frontier Open-Source CDC Survey](2026-12-06-pekko-cdc-academic-and-frontier-survey.md)
- [Same-Footprint Live Benchmark Record: Pekko CDC vs Flink CDC 3.6 (2026-12-09)](2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)

## 2026-12-10 · 缺陷档案（每条都带「已修 / 未修」的明确边界）

- [集群被劈成两座岛：capture 的推送永远没有协调者](2026-12-10-defect-cluster-split-island.md)
  —— 发现不对称导致 capture 被孤立在没有 `worker` 成员的集群上，3,980 次 `No coordinator found`；已修（共享 headless Service + 测试），未修（角色缺失的升级告警）
- [修复把病因写成了自己：自动恢复耗尽后，诊断被自己的重试擦掉](2026-12-10-defect-recovery-cause-overwritten.md)
  —— 一份正确的 `capture_not_ready` 诊断存活 1.07 秒后被重试覆盖；已修三处，**已在集群复验**（`detail` 未于保留 `capture_not_ready`）
- [账本行数不是「行数」：一次 0.917 的结构量异常，原因未定](2026-12-10-defect-ledger-count-method.md)
  —— `COUNT(*)` 净增量被错当成插入量；`6` 次 `1.000`、第 `7` 次 `0.9167`，**未定，已撤回结构量表述**
- [轮转保证了「总会轮到」，却没保证「多久轮到」](2026-12-10-defect-reconcile-ordering-starvation.md)
  —— 新表在终态行后面排队；**第一个修法错了已撤回**（`CASE` 排序与 `OFFSET` 相争），真正的成本是每行两次读 + 每次发布开一条连接，tick `6,976 → 439 ms`（已实测）
- [状态库不可用时，公开 API 挂住而就绪探针仍报健康](2026-12-10-defect-api-unresponsive.md) —— 未修
- [reconcile 订阅扫描无界 + `CANCELED` 优先排序](2026-12-10-defect-reconcile-unbounded.md) —— 已修
- [reconcile 窗口轮转：第一次修复本身是个回归](2026-12-10-defect-reconcile-rotation.md) —— 已修，含自我更正
- [准入耗尽被分类成永久失败](2026-12-10-admission-classification-mechanism.md) —— 已修
- [测量脚本自身的缺陷](2026-12-10-defect-measurement-harness.md) —— 已修，含「空结果与无行不可区分」一类
- [同步脚本把我写的内容覆盖回了旧版，而它报告「成功」](2026-12-10-defect-sync-overwrote-authored-content.md)
  —— `sync-research-mirrors.py` 方向曾是 vault → repo，跑一次就盖掉 repo 侧 191 行而退出码 `0`；
  **已修**：两个方向都加丢内容检查（沙箱重现验证拒绝写入）、默认方向改为 repo → vault、输出标注方向、
  跟踪集合改为扫描目录
- [10,000 冷表的控制面规模](2026-12-10-cold10k-control-plane.md) —— 已测（控制面），未测（堆占用、排空时长）
- [把 3.05 次写拆到表上：状态库那一侧已经没有可压缩的空间了](2026-12-10-p2-write-attribution.md)
  —— `n=2` 归因：`business_mirror=1.000`、`shared_log_capture=1.003`、`group_ledger=1.000`、
  `state_journal=0.006~0.009`；**P2「状态库下沉」是阴性结果，应删或降级**
- [单表多流水线并发三臂对照](2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md)
  —— 修正后 `n=2/3/3`（臂配置已 `live:` 回读确认），**臂内极差 `2.11x` > 臂间中位差 `1.08x`**；
  `1` 次因目标实例重启被硬拒绝。结论只能写「本部署测不出」
- [三个 arm 测的是同一份配置：一次静默的 ConfigMap 写入失败，毁掉了一张已发表的表](2026-12-10-defect-arm-config-never-applied.md)
  —— **已修**：快照只存 `data`、写入走新鲜 GET、测量前 `live:` 回读断言、恢复后验 `sub-span` 已消失
