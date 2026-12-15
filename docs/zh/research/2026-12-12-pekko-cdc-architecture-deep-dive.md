# Pekko CDC 架构深度分析：一张表什么时候可以安全并行、恢复和回收

> 准备修改代码时，请先看[逐项修改手册](2026-12-12-pekko-cdc-implementation-guide.md)。手册按本篇八个方向列出 16 项方案，标明论文出处、推导前提、具体方法、验证步骤和回退条件。

2026-12-12 · [原始研究答复](2026-12-12-pekko-cdc-review-original.md) · 本次源码基线 `0efe027`（历史分析基线，非当前分支 HEAD）

最先要解决的是两个会让目标库留下错误结果、而重试仍然报告成功的窗口。第一，数据库认为相同的两个键被分到不同通道。第二，旧变更的收据先被删除，较新变更的收据仍在。两者都在本地 MySQL 9.5.0 上用项目写入引擎复现。第一个需要把数据库的键比较规则传到并行调度层，第二个需要让目标库知道恢复时最早还会读到哪条变更。

原始记录保留了当时对 `998d920` 的评价与实验数字。本次选择随后包含同步目录分页、配额聚合和批量 Marker 加固的 `0efe027` 复核，在第 6.3 节单列随后提交的准入代码。实验使用本机已有项目测试类路径和临时数据库，未从干净检出重建发行镜像。结论分为实测、代码推断和待实施设计。下文的时限、门槛和实验矩阵均为建议，历史数据只用于提出问题。

| 优先级 | 现在能确定的事实 | 下一项可以下结论的实验 |
|---|---|---|
| P0 · 写入顺序 | 四路 SubSpan 在指定提交次序下返回成功，目标从应有 1 行变为 0 行 | 更换键类型和排序规则，枚举两种提交顺序并比较完整结果 |
| P0 · 收据回收 | 只清掉前一条收据后，重放使值从 2 退到 1 | 在实际 Worker 的 T/J 间中断，跨清理边界恢复 |
| P0 · 索引元数据 | 获取唯一索引异常会返回空集合，调用者据此选择并行策略 | 注入权限错误和瞬态超时，验证错误传播和实际策略 |
| P1 · 静默期进度 | 原实验中两批均提交，空闲 1.8 秒后 J 仍停在第一批 | 保持 Source 打开，等待计时刷新，注入并发关闭和失败 |
| P1 · PostgreSQL 身份 | 同一 WAL 事件更换前置事务后得到两个 groupId | 真槽重启和不同读取边界重放，核对持久化路由和去重 |
| P1 · 大目录 | 已限制唤醒数，读取候选集合仍可随积压扩大 | 固定每轮发送量，测扫描行数、等待时间和最老任务年龄 |
| P2 · 产品和论文 | 有同切面对账和单表实验，缺逐行诊断及同版本万表完整曲线 | 以故障后的新写入可见、对账和资源峰值共同验收 |

## 1. 一条变更跨越哪些持久化边界

以订单 `id=7` 的金额从 10 改到 20 为例。Capture 在源日志中看到变更，把它及路由信息写进共享日志 L。推送只缩短到达 Worker 的时间。目标库事务 T 写入业务行和收据。Journal J 持久化一个连续完成的前缀，随后消费 ACK 投影到状态库。源连接器偏移 D 的安全推进依赖 Capture 已留存可恢复的日志及覆盖证明。它与每张表的目标提交有不同的时间线。

```mermaid
flowchart LR
  S[源库已提交日志] --> C[Capture 解码和路由]
  C --> L[(共享日志 L)]
  L --> P[捕获覆盖证明]
  P --> D[(连接器偏移 D)]
  L -->|持久回读| W[TableActor]
  C -. 已追加后的快速推送 .-> W
  W --> T[(业务行和收据 T)]
  T --> J[(连续进度 J)]
  J --> A[消费 ACK]
  A --> G[按用途计算回收边界]
  G -.-> L
```

不能把 D、L、J、T 画成每次都同步完成的一条事务链。如果目标暂停半小时，Capture 可以继续追加 L，直到容量、保留策略或背压条件起作用。由此产生两种独立风险：上游重新读到已捕获记录，以及下游重新执行已提交记录。前者依赖稳定的捕获身份，后者依赖仍可查到的目标收据。[捕获回调](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala) · [CapturedLogReader.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CapturedLogReader.scala) · [TableCdcGraph.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala)

| 边界 | 足以支持的判断 | 仍需额外证据的判断 |
|---|---|---|
| 源事务结束、控制 Marker 绑定 | 可定位源端屏障，绑定关联订阅 | Worker 已读完、目标已写完 |
| L 中已覆盖的 GROUP | 日志可重读，身份可校验 | 目标已经可见 |
| T 中业务行及对应收据提交 | 该事务的变更已生效 | 同批的其他桶也完成、整个源事务同时可见 |
| J 持久化连续前缀 | 当前代际有可恢复游标 | 旧执行者都无法再写、其他消费者也越过该点 |
| ACK/GC | 按具体消费者、证明和回收路径判断 | 目标收据可以用同一个标量直接删除 |

**项目对外契约建议。** 默认承诺单表最终镜像在指定切点收敛，显式列出完整镜像、键比较语义、DDL 支持范围、目标写入所有权和可恢复历史等前提。`single.c` 等单行组与 `pk.d + pk.c` 主键迁移组都有明确身份。一个源事务可以包含很多组，分桶并行允许不同桶分别提交。同步读取两张目标表时，调用者可能暂时看见订单头已更新、明细仍旧。即使只有一张表，也不要从每组幂等推导出源事务整体原子可见。[MySQLCdcGroupAssembler.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/MySQLCdcGroupAssembler.scala) · [MySQLCdcApplyEngine.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) · [TiCDC 事务语义对照](https://docs.pingcap.com/tidb/v8.1/ticdc-architecture/)

把这项区别写进接口和实验。对一个源事务同时改两行和两表，在目标第一笔提交后暂停下一笔，用独立连接读取中间态，再恢复并比较终态。若将来业务明确要求跨表原子可见，必须额外保存源事务边界、参与表集合和完整结束证明。同一目标数据库可由事务协调者集中提交，不同目标库需要额外的发布协议。代价是慢表会阻塞同一事务的其他参与表，应按订阅组选择这种语义。

### 1.1 用 Flink 和 MillWheel 检查恢复契约

[Flink 异步屏障快照论文](https://arxiv.org/abs/1506.08603)讨论怎样让算子状态对应一致的分布式切面。对本项目，订单表的 J 已越过源事务 X，明细表的 J 仍在 X 之前，这两个游标都可合法恢复。直接取二者最小值无法撤销订单表已对外可见的提交，来自不同 capture 的序号甚至不能直接比较。Flink 的算子快照也需要外部 Sink 协作才能提供相应的可见性。

若用户只读各表最新镜像，保留独立进度更符合故障隔离目标。若报表必须同时读到一致的订单和明细，可以先只对所选表集提供带版本的导出。冻结参与表及代际，选择同一源事务边界，对每张表取得该边界的版本化视图，全部核验后再原子发布一份清单。仅等待所有 J 超过边界仍不够，快表可能已经覆盖旧值。没有历史版本或受控暂停时，接口应明确拒绝这种导出。跨多个独立源还需要额外的一致性定义。

[MillWheel](https://research.google/pubs/millwheel-fault-tolerant-stream-processing-at-internet-scale/) 将持久化状态、记录身份、重试和去重放在一起考虑。这里应分别检查“收到过”“完成过”和“以后还会不会再收到”。可做三次故障注入，依次在收到推送但未提交、T 已提交但回包丢失、J 已写入但 ACK 失败时中断。第一种必须从 L 找回，第二种必须由收据阻止重复应用，第三种要证明恢复能重建 ACK 且不会提前清理 L。记录每次实际执行 DML 的组身份和次数，单看最终行值会漏掉重复 Upsert。

## 2. 写入顺序：让数据库决定哪些变更互相冲突

### 2.1 实测反例：两条收据都在，目标行消失

本机启动临时 MySQL 9.5.0，仅监听回环地址。调用实际 `SubSpanBatchPipeline.commit`，测试适配器把每个子批送入 `MySQLCdcApplyEngine.commitBatchConfigured`。使用项目的组编码、JDBC 绑定、折叠、Upsert、Delete 和去重账本。测试自行构造合法的两条组，省略了源 Debezium、目标所有权检查、Actor 和 K8s。它证明该提交次序能产生错写，无法估算线上发生频率。

```sql
CREATE TABLE orders (
  id VARCHAR(20) PRIMARY KEY,
  v INT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
INSERT INTO orders VALUES ('abc', 1);
SELECT _utf8mb4'abc' COLLATE utf8mb4_bin = _utf8mb4'abc ';
-- 实测为 1。第二个字符串末尾是一个 ASCII 空格。
```

每轮从相同初值、空收据表开始。输入顺序固定为 `Delete("abc", 1)`、`Create("abc ", 2)`，分别使用物理位置 100、101，行号均为 0。键列为 `id`。四路时两个规范 JSON 键分别进入 1、0 号 Lane。在删除分支进入 JDBC 之前等待 Promise，插入成功提交后释放它。串行对照按照原顺序执行，不施加逆序门闩。再次投递相同两条日志。

| 路径 | 初次返回 | 目标查询 `HEX(id)/v` | 收据数 | 再次投递 | 重试后行数 |
|---|---|---|---:|---|---:|
| 单路 | Committed | 61626320/2 | 2 | AlreadyCommitted | 1 |
| 四路，插入先提交 | Committed | 空 | 2 | AlreadyCommitted | 0 |

`utf8mb4_bin` 对非二进制文本采用 PAD SPACE。插入先到时，数据库判定唯一键冲突，Upsert 更新原行；迟到的删除再把该行删除。两个事务分别都成功，账本准确记录了两个已经执行的操作，却无法证明它们的顺序。只核对行数、收据覆盖率或重试成功率中的任意一项，都不足以判定结果正确。[MySQL 排序规则](https://dev.mysql.com/doc/refman/8.0/en/charset-binary-collations.html) · [CdcTargetTableProvisioner.scala](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/CdcTargetTableProvisioner.scala) · [SubSpanBatchPipeline.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala)

### 2.2 修复必须同时约束调度、折叠和批量执行

定义冲突键函数 C。只要两个动作可能命中同一目标唯一键，就必须满足 `C(a) ∩ C(b) ≠ ∅`，并按源顺序注册这条依赖。多算冲突损失吞吐，少算冲突会改变最终数据。当前 Bucketed 只允许整型主键进入并行分支。SubSpan 使用规范 JSON 哈希，二级唯一键检测使用列值数组序列化。字段名转小写不能覆盖值的排序规则。[IncrementalWriteStrategy.scala](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/IncrementalWriteStrategy.scala) · [CausalitySlotDetector.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/causality/CausalitySlotDetector.scala) · [MySQLCdcApplyEngine.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala)

1. 在 [BootstrapTarget.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala) 的目标元数据读取处一次生成约束描述，保留索引名、列先后、前缀长度、排序规则、可空性、表达式及缺失原因。投影后按目标列名解析，校验源端两个可共存的键能否映射到同一目标键。如果可能发生不可逆合并，阻止建链并要求修改目标定义；串行也无法表示两个同时存在的源行。
2. 在 [CdcTableSessionFactory.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala) 根据约束描述选择策略。第一版只对能证明等价关系的列放行。未知文本语义使用按索引共享的冲突槽或保序执行。涉及前缀索引、函数索引和混合复合键时保留保守路径。TiCDC 会用索引前缀和排序权重生成依赖，无法可靠比较时扩大冲突范围。不要直接把 TiDB 权重实现当作所有 MySQL 版本的精确替代。[TiCDC 固定提交](https://github.com/pingcap/ticdc/blob/e8effbeaa49a31bf228a80e1b0bbf94931fa2451/downstreamadapter/sink/mysql/causality/helper.go#L95)
3. 同一约束描述必须约束 [CdcZSetBatchFolder.scala](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/algebra/CdcZSetBatchFolder.scala)。仅关闭 Lane 并行仍允许不同 JSON 键被分组、删除提前或变更抵消。对无法证明独立的键，先逐事件按原序执行，保留每个原始组的收据。检查下游是否又按 SQL 类型重排。不能把 `preserveCrossKeyOrder` 理解为完全禁用同键折叠。
4. [OnlineDdlTableGraphEvolver.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala) 发生 DDL 时先停止接收新版本、排空旧 Lane 与冲突槽，再读取新索引描述并重建执行策略。索引变化也可能不改变行字段列表；应记录目标索引指纹，不能只看源列指纹。DDL 后目标元数据不可读时暂停受影响表。

**唯一索引发现失败。** 当前 `discoverSecondaryUniqueKeys` 捕获异常后返回空向量。后续初始化路径还会读取索引，但创建会话时已经据第一次结果选了策略。应共用一次可审计的元数据结果，区分已验证无约束、约束已知、读取失败。连接超时可重试，权限不足要给出具体原因。未知约束可能导致 MySQL Upsert 命中另一行，此时不能仅靠串行继续。注入首次读取失败、第二次成功和在线新增唯一索引，检查失败期间发出的业务 DML 数必须为零。[BootstrapTarget.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala) · [CdcTableSessionFactory.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala)

**验收矩阵。** 整数、复合整数、大小写、重音、尾空格、前缀唯一键、含 NULL 的唯一键和投影重命名分别覆盖同批、跨批、跨 DDL、失败重投。每例从相同初值执行源顺序 SQL 作参考，比较排序后的主键原始字节和所有列，随后再重放一遍。门闩必须放在可并发分支外侧并带超时。修后如果两个动作被正确串行化，直接断言第二个动作尚未进入写入，再释放第一个，避免测试自己制造死锁。

### 2.3 把事件折叠变成可验证的代数性质

DBSP 给出增量视图维护的形式体系。这里借用其等价性思路，项目实现的可观察对象是目标表最终内容。对满足约束的初始状态 S 和合法序列 E，要求 `Apply(S,E) = Apply(S,Fold(E))`。含触发器、审计流水或逐事件订阅时还须比较副作用；只观察最终镜像时才能忽略中间态。[DBSP，PVLDB 2023](https://www.vldb.org/pvldb/vol16/p1601-budiu.pdf)

| 阶段 | 输入 | 折叠条件 |
|---|---|---|
| 正常增量 | 新建后删除 | 已知起始镜像不存在该键、无其他约束观察中间态，才可抵消 |
| 快照追平 | 新建后删除 | 快照可能已读取新建行，必须保留最终删除 |
| 唯一键转移 | A 释放邮箱，B 占用邮箱 | 同时提取 before/after 的唯一值，不能让 B 越过 A |
| 主键迁移 | 删除旧键并创建新键 | 保持组的原子性，两个键的后续变更均依赖该组 |

先做有限枚举。取三个主键、两个唯一值和 NULL，生成长度 1 到 6 的合法源端操作序列。对每条序列枚举批次切点，插入一次崩溃并在不同边界重放。参考端直接执行未折叠的源顺序逻辑，待测端走真实 Fold 和写入引擎。失败时保存最短反例、输入种子、初始状态和提交次序。这样可以把算法回归和 JDBC 性能波动分开。


## 3. 故障恢复：为什么保留最近一小时仍可能写回旧值

### 3.1 真库实验：只删除第一条收据

这次用两个串行批次，排除并行顺序影响。`orders('abc',0)` 连续收到 `u1: 0→1` 和 `u2: 1→2`。目标使用同一表、协议和代际，两个稳定 groupId。逐批调用项目引擎，随后人为将 u1 的 `committed_at` 调到当前 UTC 时间前 61 分钟，u2 保持新鲜。调用 `GroupLedgerStore.trimExpiredGroupLedger(db,60,false)`，再从 u1 之前重放。

| 时点 | u1 | u2 | 最终值 | 账本 |
|---|---|---|---:|---:|
| 正常执行 | Committed | Committed | 2 | 2 |
| 全部收据存在时重放 | AlreadyCommitted | AlreadyCommitted | 2 | 2 |
| 运行清理 | 实际删去 1 条 | 保留 | 2 | 1 |
| 从旧位置重放 | Committed | AlreadyCommitted | **1** | 2 |

**这里的危险条件是恢复区间与已清理的收据区间部分重叠。** 如果两条都保留，重放全部跳过。如果两条都删除，完整有序回放在这个简单例子里仍会得到 2。只过期第一条时，旧值被重新写入，新值却被认定为已提交。只用“全删”和“全留”两种测试会漏掉这个窗口。

实验直接塑造收据年龄，使用仅含主键和证据的测试账本及时间列，没有等待一小时、修改已有实例或运行部署的不可变触发器。它证明了目标引擎在这个前提下的行为。要证明线上可达，还需要说明某个任务的持久化 J 在两笔提交之前，且清理者在它恢复前越过了第一笔。相邻提交即使只相隔很短时间，也可能被清理时钟、分批 DELETE 或一次部分失败分开。[GroupLedgerStore.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala) · [LedgerRetentionGuard.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/LedgerRetentionGuard.scala) · [pekko-sync-cdc-group-ledger-retention.sql](../../../common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql)

### 3.2 安全回收协议如何接进现有代码

RIFL 的完成记录与去重收据解决了相近问题。记录可以随结果一起提交，但回收还需要确认旧请求不会再次被当成新请求。本项目有三种坐标：源物理位置、共享日志序号、Worker 批次序号。组的稳定身份由源位置和协议决定；批次在恢复、重组和跨 Lane 拆分后会变化。目标收据当前只有 group_id、evidence、committed_at，从摘要反查不出安全边界。[RIFL，SOSP 2015](https://web.stanford.edu/~ouster/cgi-bin/papers/rifl.pdf) · [MySQLCdcGroup.scala](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/MySQLCdcGroup.scala) · [pekko-sync-cdc-group-ledger-schema.sql](../../../common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-schema.sql)

建议先把最早允许重放的 GROUP 序号记为 R，含 R 本身。范围限定为同一捕获谱系、订阅、目标表及代际。对所有仍有权写入的恢复路径取最保守的 R，只有 `seq(g) < R` 且达到最低保留时间时才允许删除。没有证明、消费者缺失、代际冲突、仍有未结束的旧请求时冻结相关范围。用 `<` 避免把可能恢复的第一条一起删掉。

| 实施阶段 | 接入点与改动 | 失败时的行为 |
|---|---|---|
| 先阻止过早回收 | 检查所有会清理同一目标库的 Worker 和定时任务。对无法界定恢复窗口的库暂时禁用纯时间清理，配套容量告警 | 增长可见。禁止仅在单个 Pod 改参数后宣布已停清理 |
| 传递稳定坐标 | 在回读与推送组装时保留每个 GROUP 的 L 序号。SubSpan 拆分、投影、折叠时校验身份与序号一起传递 | 缺坐标的新输入不得成为可回收收据。既有证据哈希保持兼容 |
| 原子写入 | 收据增加不可变的作用域和序号，或同事务写一份映射。索引从作用域和序号开始，保留 group_id 唯一性 | 旧格式记录继续支持去重，无法证明的历史行单独留存 |
| 发布可回收前缀 | J 通过持久化验证并排除旧写入者之后，才把单调边界发布到 T。目标事务校验代际及最小接受位置，拒绝低于已回收边界的迟到写入 | 发布中断仅延迟 GC。状态库回档导致恢复游标落后于 T 的边界时停止并重建基线 |
| 有界删除 | 每次只处理一个作用域的有序前缀，按锁等待、被删行数和索引开销调整批量 | 触发器拒绝、边界查询失败、无可删行分别计数 |

[CapturedLogReader.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CapturedLogReader.scala) 目前把末条 sequence 放入游标。把父批末尾位置分配给所有子组会使精确追踪失真。若仅作为保守删除上界，必须另证该上界不会提前放行且能跨重分批稳定解释。优先使用逐组真实坐标，保留原 groupId，防止重放时因改变批次形状破坏幂等性。

现有 L 也有多条回收路径。按行回收使用订阅内 `MIN(observed_floor)` 并留边界，物理分区回收另有 Journal 验证条件，ACK 链截断依赖 checkpoint 和保留帧。需要分别说明每条路径能证明什么。观察到的最大进度不能直接授权删除所有消费者的恢复证据。[CaptureAckChainStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureAckChainStore.scala) · [CaptureConsumerStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerStore.scala) · [CaptureLogPhysicalReclaimer.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/gc/CaptureLogPhysicalReclaimer.scala)

**上线实验。** 在控制的测试目标上让 u1、u2 均已提交，阻止 J 越过 u1，先执行一次 GC 再重启 Worker。要求值为 2 且两条应保留的收据均在。接着推进经验证的 J、结束旧代际并再次清理，要求可回收行数下降。最后把旧代际请求延迟到清理后释放，目标必须拒绝它。只有最后一步通过，才能说明删掉证据以后依然安全。

### 3.3 空闲 500 ms 的问题会扩大重放窗口

原记录的临时实验将 `batchSize=500`、`coalesceAckBatches=8`，连续送入两个完整批次，随后保持 Source 打开。空闲 1.8 秒时顺序为 `T₁ J₁ ACK₁ T₂`，正常停止后才补出 `J₂ ACK₂`。本次复查代码，500 ms 条件只在 `finalizeBatch` 收到新批次时检查。空轮询结果在 Source 端被过滤，正常结束才会执行最后一次刷新。这是恢复进度的延迟，不能单独据此判定丢数。[TableCdcGraph.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) · [CaptureTableGraphAccess.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala)

最小设计是把完成事件、超时事件和正常关闭交给同一个串行协调点。只为首次出现未刷新的连续前缀设一个单调时钟 deadline，后续批次更新待刷前缀但不延后 deadline。达到批数、尾批、到时或正常退出即取出当前连续前缀。J 和 ACK 之间保持单飞，持久化期间的新完成另存为下一轮。回调带物化代际与序号，旧回调不能清除新进度。失败时从最后可证明的 J 恢复，禁止跨失败批次确认。

Pekko 的 `Source.tick` 遇到背压可跳过触发，直接合并一个周期流还会改变正常结束条件。更适合在已有有序完成阶段使用单次定时器，由阶段串行处理定时与提交回调。500 ms 定义成进入刷新队列的目标，数据库阻塞时另报实际持久化延迟。[Pekko Source.tick](https://pekko.apache.org/docs/pekko/current/stream/operators/Source/tick.html) · [MillWheel，PVLDB 2013](https://research.google/pubs/millwheel-fault-tolerant-stream-processing-at-internet-scale/)

验收至少覆盖第二批恰好满、第三批先完成、J 暂停两秒、J 成功 ACK 失败、计时器同时遇到 stop、旧 Actor 的迟到回调。断言 ACK 始终不超过可验证 J，J 不跨越空洞，空闲表不用等下一条业务数据也能刷完。监控最老未刷进度年龄、J 到 ACK 延迟和每千组 Journal 写入数，检查降延迟的写放大代价。

## 4. PostgreSQL：把日志身份从一次轮询中独立出来

本次用 `decodeSlotChanges` 的严格 test_decoding 模式喂入两个已经提交的事务 A、B。A 向 public.a 插入一行，B 向 public.b 插入 id=2。B 的行位置固定 `0/140`，事务号 2，提交位置 `0/150`。分别传入 `[A,B]` 和 `[B]`，按引擎的 `walPoint` 和同一个 `MySQLCdcGroupProtocol("sub","g","lineage")` 生成组 ID。

| 输入 | B 的十进制 LSN | rowOrdinal | groupId 前 16 位 |
|---|---:|---:|---|
| A 和 B | 320 | 1 | `817f7a622c33ce87` |
| 只有 B | 320 | 0 | `d327336a22754edc` |

ordinal 在 decode 调用开始时初始化，而组身份含 row 字段。上表证明算法依赖前置输入。PostgreSQL 官方明确说明崩溃后复制槽可能回到更早位置、重新发送变更。真实槽是否会在当前批量与提交策略下产生这个组合，还需重启实验。LSN 本身也不能随意替代整组身份，wal2json v1 的事务数组可能多行共用一个输出位置。[PostgreSQL 逻辑解码](https://www.postgresql.org/docs/current/logicaldecoding-explanation.html) · [PostgresSlotWalStreamSource.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresSlotWalStreamSource.scala) · [PostgresLogicalCaptureEngine.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresLogicalCaptureEngine.scala)

**候选设计。** 为每种插件明确可重复的事务边界。可使用稳定的提交位置、事务内在原始输出中的序号、源谱系和解码协议版本。若使用提交位置，须等到事务结束，超大事务要有有界暂存或落盘。若插件提供稳定行位置，则只需区分该位置内的多个事件。序号在过滤表之前确定，控制记录、同名 schema 和未知事件也要有确定的计数规则。XID 会复用，不能单独作永久身份。修改身份算法前在旧槽和旧账本上双算对比，选取已确认的交接点并阻止跨版本静默重放。

**真库验收。** 为 test_decoding 和实际启用的 wal2json 格式分别建槽。跨三个事务生成同名 schema、主键迁移、TOAST、空值、TRUNCATE 和多行同位置输入。记录每次 peek 的原始位置、解码身份、L 覆盖、槽确认位置及目标行。在 L 追加后和推进槽之前各中断一次，改变读取上限再启动。要求同一逻辑事件保持身份、不同事件无碰撞、无法处理的已订阅变更不得被无记录地跳过。此前同名表过滤的通过记录只覆盖了一部分输入。


## 5. 从快照切到增量，怎样证明没有遗漏

### 5.1 同一个切点可以由不同时间的读组成

[DBLog 原文](https://arxiv.org/abs/2010.12597)用日志中的水位划定复制与变更重叠的区间。[2026 年正确性研究](https://arxiv.org/abs/2605.31475)提供了分析输出顺序的依据。新增的 [Generalized DBLog v4](https://arxiv.org/abs/2609.08160v4) 把问题扩展到分块并发、不同水位协议及有界位置的备份。作者在预印本中报告 Isabelle/HOL 证明、核心 Lean 4 复核和 TLA+ 有界检查。这些结果适合用来检查项目假设，并未验证这里的 Scala、JDBC 或故障恢复实现。

[BootstrapSnapshotStrategy.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala) 中三条路径的恢复条件不同。B 表示基线前的屏障，F 表示追平终点。读到 Marker 以后还要检查覆盖、路由和持久化。[SnapshotTimeline.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/SnapshotTimeline.scala) 和 [BootstrapRunner.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunner.scala) 是把物理日志位置关联到项目恢复进度的入口。

| 路径 | 哪个事实决定正确性 | 应当破坏什么条件做反向测试 |
|---|---|---|
| 常规窗口 | LOW 和 HIGH 包住 RAW 读取，区间日志修正窗口，最终切换有连续覆盖 | 丢失 HIGH 或改变已封存页，不能继续发布 |
| 快速主键路径 | 各片可在 B 与 F 之间不同时间读取，最终重放 (B,F] 的完整后像与删除 | 删去一条删除或将更新降成局部列，覆盖检查或能力检查必须阻止切换 |
| PostgreSQL CTID | 同一可重复读事务持有物理范围视图，再按 WAL 追平 | 读一半断开事务，禁止在新视图直接续用旧 CTID 边界 |

**快速路径的逐键推导。** 假定目标起点为空或已证明没有额外行，源键覆盖完整、每次读都落在合法区间内，目标按源键语义保序执行，期间没有未协调的 DDL 和外部写入。对任意键 k，若区间内没有变更，读出的值或缺失状态即 F 的状态。若有变更，最后一次完整写入决定 F 的整行，最后一次删除决定 F 时该键缺失。主键从 x 迁到 y 必须同时覆盖 x 的删除和 y 的写入，尤其在两个分片之间。此推导只说明最终逐键结果，唯一键交换可能让中间 SQL 失败，收据跳过或事件抵消也会破坏“最后一次操作确实执行”的前提。

例如先读到 x，迁移到 y，再读到 y，原始副本含两行。追平必须删除 x。反向调度可能两行都没读到，追平必须补回 y。目标若预先多出 z 且源端区间内从未出现 z，任何日志重放都无法删除它。重建应使用可证明为空的目标或先完成差异清理和所有权校验。

### 5.2 先解决断点，随后处理慢分片

[Flink CDC 3.6 的分片分配器](https://github.com/apache/flink-cdc/blob/release-3.6/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/assigners/MySqlSnapshotSplitAssigner.java)值得看的是剩余工作、已分配工作和完成位置如何恢复。[连接器说明](https://nightlies.apache.org/flink/flink-cdc-docs-release-3.6/docs/connectors/flink-sources/mysql-cdc/)列出增量快照的适用条件。[Debezium 增量快照代码](https://github.com/debezium/debezium/blob/main/debezium-connector-common/src/main/java/io/debezium/pipeline/source/snapshot/incremental/AbstractIncrementalSnapshotChangeEventSource.java#L202)适合核对窗口内同键记录和快照上下文。保留现有 Capture 与 Journal，避免两套独立快照调度器各自推进进度。

[BootstrapSnapshot.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala) 的 `planChunks` 会考虑并行波次。[ParallelChunkSnapshotExecutor.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/ParallelChunkSnapshotExecutor.scala) 的 `foldCompletionRoot` 按有序分片的 index、windowId 和 manifest 摘要累积。若崩溃后因数据分布或并行度变化重排边界，同一个 index 可能对应另一段数据。只保存“完成 90%”不足以判断可复用范围。

1. 在首次发放前固定计划版本、键比较规则、边界开闭、冻结上界、投影、B 和代际。先核对现有 [BootstrapStore.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapStore.scala) 的 manifest 与 [BootstrapAuditor.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapAuditor.scala) 已经验证的字段，只补缺项。并行度只改变领取速度。恢复先核对页摘要、目标写入证据与当前所有权，缺一项就回退到可验证前缀。
2. 收集每片扫描行数、字节、用时、重试量和等待最慢片的时间。若主要开销在目标锁或追平阶段，分片更细只会增加连接开销。先试固定小片配合动态领取。
3. 只有尾部仍由数据倾斜主导时，再允许拆分未领取父片。一次条件更新确认父片仍未发放并原子登记两个子区间。子区间必须互斥、并集等于父区间。重复请求使用同一版本与边界。已开始的片保持原计划。新版完成根按稳定树序聚合，旧版继续用原顺序，旧 reader 不识别时拒绝接管新计划。
4. 在完成 25% 和 90% 时分别中断，在页写入、封存、目标提交和 J 更新之间逐一重启。加入热点区、空洞、跨界迁移和冻结上界以外的新键。对照整表重做，记录重读字节、恢复到首条新写入的时间及 F 切面对账。若恢复更快但任一行不同，判失败。

## 6. 万表调度：先找出时间花在哪一层

### 6.1 把控制面和写入面分开测

[历史窗口](2026-12-11-wake-burst-state-pool.md)中新增进度曾从约 87 降到 7.35、0.38 张/分钟。不同窗口中有滚动更新、剩余任务数量和难度变化。三个速率不能拟合成容量曲线。用同一批任务记录每张表从首次存在积压，到被发现、被唤醒、打开图、取得连接、完成 T、推进 J 的时间。按首次启动和重新激活分组，并把直到实验结束都没完成的表单列，否则最慢任务会从分位数中消失。

| 已有改动 | 解决的成本 | 仍需测量 |
|---|---|---|
| `ad0d6c7` 同步目录按 200 分页 | 单次加载目录的规模 | 整个循环的查询次数、回访周期 |
| `bef5248` [CaptureSubscriptionStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSubscriptionStore.scala) 的 overQuotaSubscriptions | 一次聚合计算配额相关的最小进度 | 积压候选发现走不同 SQL，不能由配额性能推断 |
| `0efe027` 批量 Marker 限 256，事务结束复核身份 | 多表屏障的请求量和身份变化窗口 | [SharedMySQLCapture.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala) 批量开关默认关闭，升级所有读取者后再比较单条与批量 |

[ShardedCdcWorkerService.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/ShardedCdcWorkerService.scala) 的 `reconcileRunningTasks` 先发现候选，再由 [CdcTaskStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStore.scala) 分组加载任务。[CaptureLogQuerySupport.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogQuerySupport.scala) 的 `subscriptionsWithPendingStreamWork` 会合并两批未分页结果，一批缺 WORKFLOW 消费者，另一批使用 DISTINCT 及 `MAX(GREATEST(observed_floor,journal_floor))` 发现落后组。限制最后发送 32 次并不会使前面只查询 32 个候选。[CdcBootstrapKernel.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala) 的异常回退为空集合还会使查询失败表现得像没有积压。

**单独验证 MAX 的语义。** 令同一订阅有进度 100 和 40 的两个消费者，最后 GROUP 为 80。现有比较不会因 40 唤醒。若 40 属于仍应服务的工作流，便存在漏唤醒风险。若它是历史代际或其他用途，改成 MIN 又会造成永久唤醒。先按订阅、工作流类型、活动代际列出合法消费者，确认数据库唯一性和实际路由，再选择比较方式。配额保留和调度查询有不同目的。

### 6.2 最小优化与后备方案

- 先在副本上对 100、1000、10000 张表和 0%、1%、100% 活跃比例执行 `EXPLAIN ANALYZE`。记录实际读行、临时表、循环数、返回字节、连接占用与候选命中率。查询异常单独计数并保留上次成功扫描时间。不要仅在聚合最外层加 LIMIT，执行计划仍可能扫描全部日志。
- 先以稳定订阅键轮转取一页，再在这一页内检查消费者及是否存在更新 GROUP。给缺 WORKFLOW 和普通落后任务各留预算。游标绕回后处理并发插入的较小键。若每秒只扫描 200 个且没有推送，万表最坏约需 50 秒才回访一次，尚未计 SQL 耗时。按要求的最大回访时间反推页预算。
- 若仍不满足目标，再试可重建的积压投影。追加 GROUP 时单调推进 lastSeq，ACK 只推进已确认前缀。读取 80 后新到 81，再 ACK 80，积压必须仍在。推送丢失、投影缺失和冷启动时用 L 轮转校正。影子模式同时计算两套候选，检查漏报和最长等待，再决定是否让新路径负责唤醒。投影更新若放大热行竞争，退回分页查询。

[Canal](https://github.com/alibaba/canal/wiki/Developer-Guide-en) 的拉取、确认和回滚提供了一个对照。这里推送可以丢，恢复位置必须来自持久证据。[Orleans](https://www.microsoft.com/en-us/research/wp-content/uploads/2016/02/Orleans-MSR-TR-2014-41.pdf) 和 [Pekko Sharding](https://pekko.apache.org/docs/pekko/current/typed/cluster-sharding.html) 解释按需激活的价值。冷表释放实体之后，目录扫描、日志保留和追赶成本仍在。衡量冷表成本要同时看堆内存、状态库 CPU、L 留存空间与第一条新事件的延迟。

### 6.3 准入限制必须覆盖真实连接的生命期

[阿里云 DTS 论文，PVLDB 2024](https://www.vldb.org/pvldb/vol17/p4001-fan.pdf)研究资源受限时如何满足同步服务目标。这里可借用的是按服务目标分配资源的思路。先给稳态增量保留容量，再用余量做启动、追平与快照。分别记录排队时间、在途请求和真实连接数。热点增量 p99、最老冷表等待或连接获取超时越界时暂停扩容，连续健康后逐步恢复。每轮为最老任务保留机会，避免长期饥饿。两个 Pod 的本地上限要相加，并为运维与对账预留连接。

**增补复核。** 撰写期间已有 [c16dccb](https://github.com/xuxiaotuan/pekko-reference/commit/c16dccb3ab519e09e9e9182ee526e9c53044a7c1) 和 [8a5ce6c](https://github.com/xuxiaotuan/pekko-reference/commit/8a5ce6cece22f88de1e7a22a9b16f306b2d71c3a)。[GraphActivationGuard.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/GraphActivationGuard.scala)、[LeasedConnection.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/LeasedConnection.scala)、[InFlightAdmission.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/InFlightAdmission.scala) 与 [AdmittedSinkApplyEngine.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/AdmittedSinkApplyEngine.scala) 已经把图激活、状态库连接和写入分开约束。以下是新增的验证假设，尚未复现为缺陷。

| 触发条件 | 需要观测的事实 | 条件成立时的改法 |
|---|---|---|
| 请求权重大于总预算，normalize 截到上限 | 检查会话配置是否已把实际 buckets 一并限制，记录打开连接峰值 | 构造会话时约束实际并行度，或明确拒绝无法满足的配置 |
| FIFO 队首为重请求，后面大量轻请求，期间任务被取消 | ArrayDeque 长度、最老等待、旧代际获准后的 DML | 排队项携带取消与代际校验，过期时归还额度。先测队首阻塞再决定是否分队列 |
| [MySQLCdcApplyEngine.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) 多桶中一桶失败，另一桶持有连接 | 用门闩阻塞兄弟桶，观察 `Future.sequence` 报错后外层 transform 是否已归还额度，并提交第三个请求 | 若提前释放，逐桶在关闭后释放，或等所有桶终止再归还整批。保留首个失败及关闭异常 |

每个测试结束后都要检查在途、队列和活跃连接回到起点。新的限流策略若不能降低超时或造成冷表饥饿，先回退调度参数，保留代际检查和故障观测。


## 7. 对账：先保住同一切面，再定位错行

[Vitess VDiff 文档](https://vitess.io/docs/24.0/reference/vreplication/vdiff/)与[表比较器实现](https://github.com/vitessio/vitess/blob/main/go/vt/vttablet/tabletmanager/vdiff/table_differ.go#L176)把复制验证落实到行比较和差异报告。项目可以沿用已经建立的切面，再增加诊断能力。

[LiveXorHashVerifier.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/LiveXorHashVerifier.scala) 的 `verifyAtCut` 在 MySQL 上使用独立连接沿主键做 `FOR SHARE` 锁定读，消耗完整游标，然后固定源视图、请求屏障、等待追平并固定目标视图。锁连接关闭后才分别扫描。5 秒 watchdog 会尝试中止锁连接，调度和驱动决定真实耗时。大表在建立切面时就可能影响业务写入，需要单独记录获取锁、持有锁、等待追平和扫描各阶段的时间。

[MySQLCaptureStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala) 的 `verificationCut` 要求同订阅、已覆盖的 V_END、CAPTURE_READY，并比较切点前保留的最大 GROUP 序号与 BOOTSTRAP 或 WORKFLOW 的最大 observed_floor。这个判断依赖历史回收正确，也需要确认旧代际进度不能替现役流程作证。报告中 `status=verified` 表示已建立切点。只有同时检查 `consistent=true`，才能说行数和摘要相同。摘要相同仍存在碰撞可能，关键验收应比较逐行值。

**建议新增可选诊断模式。**

1. 在打开视图前决定是否逐行比较。复用已有投影和 [CdcXorHash128.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/CdcXorHash128.scala) 的类型规范，记录源目标表、代际、切点、投影指纹、编码版本。若源目标键的比较顺序不同，禁止直接双指针合并，改用双方一致的规范化排序或标为不支持。
2. 在同一对已固定视图内，双方按完整复合主键排序，使用上一页末键续查。源键较小时记目标缺行，目标键较小时记目标多行，键相同时逐列比较并记录差异列。只有一端耗尽时，另一端剩余记录仍要统计。不要用 OFFSET 反复扫前缀。
3. 以共同键边界分段统计行数、摘要和差异数量。样本仅存带密钥的键摘要、列名和错误类别，设数量及字节上限。限制并发验证数、视图寿命与读取速率。超预算就关闭连接并返回未完成范围，防止长事务拖住历史版本回收。
4. 原视图已关闭时，诊断必须创建新切面并单独出报告。历史报告的缺行不能直接补写，期间源端可能已经删除该行。修复需要重新确认当前所有权、源端最新状态和增量追赶边界，再独立对账。

| 验收输入 | 预期 |
|---|---|
| 两端行数相同，金额从 20 变 21 | 能定位到金额列，consistent 为假 |
| 缺一行同时多一行 | 缺失和多余各 1，不能用总数抵消 |
| 复合键跨页、NULL、BIT、多字节文本、投影重命名 | 与离线逐行比较一致，无页边界重复或遗漏 |
| 屏障未覆盖、代际变化、持锁超时 | 无有效切点时返回 evidence_incomplete，报告原因和耗时 |
| 扫描期间源表继续写入 | 本次结果只解释原切点，下一切点包含新写入 |

## 8. 两台小主机能证明什么

### 8.1 先画清故障范围

仓库中的 [worker-deployment.yaml](../../../support/deploy/kubernetes/cdc-runtime/worker-deployment.yaml) 与 [capture-deployment.yaml](../../../support/deploy/kubernetes/cdc-runtime/capture-deployment.yaml) 都指定 xjw，副本数为 2。[state-mysql.yaml](../../../support/deploy/kubernetes/cdc-runtime/mysql/state-mysql.yaml) 与 [target-mysql.yaml](../../../support/deploy/kubernetes/cdc-runtime/mysql/target-mysql.yaml) 也指定 xjw，均为单副本、local-path。这里描述的是清单。原记录里的副本数属于当时现场，不代表本轮实时状态。即使四个应用 Pod 全部在线，同机断电仍会同时影响计算与本地数据。把 Pod 分散到第二台机器只能先改善计算进程的故障范围。

[LocalCaptureDomains.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) 与 [CaptureOwnership.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CaptureOwnership.scala) 结合状态库租约和源端会话锁判断接管。应分别记录旧所有者最后一次成功追加、新所有者首次有效追加、第一条故障后新写入到达目标以及积压清空的时点。旧进程恢复后还必须验证旧代际请求被拒绝。进程退出、会话断开和租约过期出现的先后顺序可能不同。

| 在 bigdata-lab 后续验证的场景 | 判定标准 | 不能据此断言 |
|---|---|---|
| 单表不兼容 DDL，同时持续写健康表 | 受影响表有明确原因，健康表继续推进，记录额外延迟 | 状态库失效仍可工作 |
| Capture 非正常退出，持续写带序号的事务 | 接管后新写可见、旧代际无有效追加、逐行一致 | 节点断电后存储可用 |
| Worker 在 T 提交后、J 持久化前退出 | 旧批重放收敛，后续新批继续推进，无进度越过失败组 | 所有收据保留策略都安全 |
| 分别中断状态库与目标库连接 | 两类故障分别观察 L 积压、重试上限、连接归还和追平时间 | 数据目录损坏可恢复 |
| 两台机器之间失联，旧持有者稍后恢复 | 记录租约时钟、会话锁、旧写入被拒绝的证据 | 仅有两个节点即可保证多数派可用 |

下一步先只读核对节点标签、实际 Pod 落点、镜像摘要、PVC/PV 绑定、数据库位置和控制面拓扑。计算层可在确认第二节点镜像与网络可用后试用跨节点分布和故障后单机容量预算。存储层先验证备份恢复，测可接受的数据损失窗口和恢复时长，再决定是否投入复制及仲裁。状态库回档后必须与目标账本最早可恢复位置比对。无法证明时停止自动接管。以上是实验设计，本轮没有在集群上中断服务。

### 8.2 与 Flink CDC 比较时，怎样避免把负载差异当成架构优势

[历史同规格实验第 5b 节](2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)中，128k 快照 Pekko 用时 10.81 秒，Flink P=4 用时 12.52 秒。19,980 行压力写入分别为 3,187 与 3,865 行/秒，p95 分别为 4,204 与 4,340 毫秒。该样本的快照和压力吞吐各有领先。不能把单次尾延迟差解释为稳定优势，也不能用此结果估计当前万表容量。

对照时固定源库初始快照、相同写入种子、目标索引、连接上限、CPU、内存、持久化级别及观测器。列明 Flink 作业划分、检查点间隔、重启策略和 Sink 语义。Pekko 计入 Capture、Worker、状态库额外开销和日志保留。两侧都报告全系统开销和去掉共同源目标后的增量开销。若故障隔离粒度不同，同时报告相同资源与相同隔离要求两组结果。交替顺序、区分冷缓存和预热，建议每格先跑五次并保留失败与超时，波动大时继续采样。用同一观察器测源提交到目标可见，说明轮询误差。每次都保留输入数、实际可见行、错误数和对账结论。

| 研究问题 | 对照与变量 | 什么结果会推翻假说 |
|---|---|---|
| RQ1 表级恢复能否缩小故障影响 | 固定 100 张活跃表，对 1 张注入 DDL 或写入失败。比较健康表停顿数、最长停顿、p99 和故障表恢复时长 | 相同资源下健康表也普遍中断，或额外故障隔离成本抵消收益 |
| RQ2 按需激活能否降低冷表成本 | 固定 10 张热表与总写入速率，目录从 100 到 10000。对比常驻、按需、按需加分页，再测突发激活 100 张 | 节省的堆被数据库 CPU、保留日志或首条可见延迟抵消，最老任务不能在约定时间内获得服务 |
| RQ3 局部进度和事务收据何时保证收敛 | 枚举 T/J/ACK 中断、收据全留/部分删/全删、旧请求迟到、排序规则、重分批与快照重放 | 任一满足声明前提的执行出现错行、丢行、重复外部副作用或无法继续推进，就收窄契约并保留反例 |

### 8.3 建议的实施顺序与退出条件

| 顺序 | 最小可交付改动 | 放行前证据 | 出现问题时 |
|---|---|---|---|
| 1 | 将第 2、3 节两个反例固化为真库测试，索引读取失败阻断写入 | 原版本稳定复现，修复后重复执行及恢复都正确 | 不确定键走已验证的保序路径，未知约束暂停，冻结无法证明安全的清理并监测空间 |
| 2 | 统一键语义和 Fold，目标收据引入可证明的回收边界 | 逆序、部分过期、旧请求、断点、升级回滚均覆盖 | 保留旧收据和双读能力，禁止旧清理程序重新获得删除权限 |
| 3 | 串行化 Journal 定时刷新，验证 PG 身份与准入释放 | 空闲刷新、真实槽重启和失败桶门闩分别通过 | Journal 可切回逐批持久化，PG 保留旧身份读路径，限制并发 |
| 4 | 分页发现、同切面差异报告、快照计划恢复 | 影子查询不漏任务，对账能定位已知错误，重启只重做未证明部分 | 恢复原候选路径，旧计划按旧算法完成，停用高开销诊断 |
| 5 | 双节点故障与同条件性能对照 | 镜像、拓扑、时间线、对账与原始测量可复查 | 证据不全时只报告已测范围，暂停扩大规模 |

**本次验证边界。** 两次临时 MySQL 环境中均运行 ApplyParallelismCorrectnessSpec、WakeOrderSpec、IncrementalBitBindingSpec、MultiBitColumnSpec，覆盖同一组 23 项，每次 23 项成功、0 项取消。两次新探针另行构造了现有套件未排除的反例。建议把它们加入独立的真实数据库测试任务，缺数据库、用例被取消或实际执行数不足均标记 evidence_incomplete。PostgreSQL 仅有合成解码输入。未重跑 Flink 性能、万表负载、Kubernetes 故障注入或完整 CI。源码链接随当前分支移动，复查历史结论时请使用文首基线和第 6.3 节增补提交。外部 main 分支链接也会变化，引用其算法时应再次核对版本。
