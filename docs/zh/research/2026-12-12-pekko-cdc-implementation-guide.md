# Pekko CDC 修改手册：从论文假设到代码和验收

2026-12-12 · [原答复](2026-12-12-pekko-cdc-review-original.md) · [实验与架构分析](2026-12-12-pekko-cdc-architecture-deep-dive.md) · 本手册源码基线 `8a5ce6c`（历史分析基线，非当前分支 HEAD）

本文给维护者使用。相对链接打开当前分支，行号以基线为准，漂移时按方法名搜索。文中新增类型、SQL 条件、状态机和指标都是设计草案。标为“实测”的结果来自同日研究记录，其余预期均待实现和验证。文中“暂停”指受影响的订阅停止继续写入并保留可恢复进度，不能记成成功或跳过事件。

## 先决定改什么

| 原分析 | 本文入口 | 合并顺序及停止条件 |
|---|---|---|
| 1 一致性 | [01 提交与可见性](#m01) | 先建立故障测试和真实语义。没有跨表原子读取需求就不开发全局提交 |
| 2 写入 | [02 索引](#m02) → [03 路由](#m03) → [04 折叠和 DDL](#m04) | 同一安全修复集。先写失败用例，三项一起放行 |
| 3 恢复 | [05 清理保护](#m05) → [06 安全水位](#m06) · [07 定时刷新](#m07) | 05 可先独立止损，06 需要持久化协议升级，07 独立交付 |
| 4 PostgreSQL | [08 事件身份](#m08) | 先做真槽实验，确认插件边界再迁移 |
| 5 快照 | [09 基线与追平](#m09) → [10 分片恢复](#m10) | 先测已有恢复行为，只有重复工作显著才做动态拆片 |
| 6 万表 | [11 发现积压](#m11) · [12 激活与限流](#m12) · [13 批量屏障](#m13) | 一次只改变一个因素。测不到瓶颈时保留当前路径 |
| 7 校验 | [14 同切面对账](#m14) | 先补验证证据，再做可选诊断 |
| 8 集群与研究 | [15 故障隔离](#m15) · [16 实验设计](#m16) | 先证明恢复正确，再比较成本和性能 |

### 符号和引用规则

L 为共享捕获日志，T 为目标库提交，J 为持久化的任务进度，A 为消费确认。g 为一条需要整体提交的变更组。seq 为 L 中的位置，batchSequence 是 Worker 组批序号，两者禁止互换。下文每条“依据”给出论文位置，数据库和框架的实际行为以相应官方契约为准。论文中没有给出的字段名、阈值、SQL 和发布顺序，均为针对本项目的推演。源码示例用于比较机制，无需引入新的运行时组件。

<a id="m01"></a>
## 01　先建立故障下的提交契约

**依据**　[Carbone 等，Lightweight Asynchronous Snapshots for Distributed Dataflows，2015，4.1、4.2 算法 1 及第 5 节](https://arxiv.org/pdf/1506.08603#page=3)描述协调算子状态及恢复所需输入位置。[Akidau 等，MillWheel，PVLDB 2013，第 6 节第 6 页](https://www.vldb.org/pvldb/vol6/p1033-akidau.pdf#page=6)讨论记录身份、重复投递和持久化。两篇都不能直接证明本项目的两个数据库构成一个事务。

**推演**　同一源事务 X 更新订单和明细。订单 T 已完成、明细 T 尚未完成时，外部读者可见一新一旧。即使稍后两张表的 J 都前进，也不能消除这段已发生的观察。单表两个独立桶同理。因此先把验收对象定为指定切点的最终镜像，独立测量中间可见性。

**修改步骤**

1. 在 [TableCdcGraphSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraphSpec.scala) 的测试替身中为 sink.commit、journal.persist、acknowledgeTableBatch 和 afterAck 各加可独立释放的 Promise。记录 execution、batchSequence、原始 groupId、游标和 revision。每条用例控制一次失败，重启时保留测试持久状态、重建图，禁止直接复用旧图内存。
2. 对照 [TableCdcGraph.scala L178](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala#L178) 的 persistAndAck 和 [BootstrapJournalProgressVerifier.scala L11](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala#L11) 的 verifyOn。断言每一次 A 都能追溯到同一身份的 J；不能简单断言每次 T 都有一次 J，因为允许合并。把已提交位置、已持久化位置、已确认位置分开记录，不用 lastBatchSeqRef 代替 J。
3. 在真实目标上另开读连接，阻塞第二个桶，记录中间行和全部完成后的行。把接口说明中的“已提交”限定到对应事务。只有确需跨表一致报表时才做版本化导出，冻结成员与源边界、逐表生成该版本、统一发布清单。普通可变表只等 J 全部越线会读到快表的未来值。

| 注入点 | 重启后应看见 | 失败条件 |
|---|---|---|
| 仅收到推送，T 前退出 | 从 L 补回，最终执行一次 | 推送丢失后没有后备读取 |
| T 成功、结果回包丢失 | 识别同组证据，重放不再执行业务 DML | 值相同但 DML 又执行 |
| J 成功、A 失败 | 由持久化证据重建进度，确认可追溯 | 越过失败组或误删恢复材料 |
| 先完成批 12，批 11 失败 | J 不得跨过 11 | 仅凭最大完成号写入 12 |

本项优先提交测试与契约说明。若发生跳跃，保留现场记录并停用受影响的流水窗口，先排查排序和恢复路径。

<a id="m02"></a>
## 02　区分没有唯一索引、未知索引和读取失败

**依据**　[Lamport，Time, Clocks, and the Ordering of Events in a Distributed System，1978，The Partial Ordering](https://lamport.azurewebsites.net/pubs/time-clocks.pdf#page=1)提供偏序模型。将共享唯一键看成必须排序的依赖是本项目的选择。实际索引解释看 [MySQL STATISTICS](https://dev.mysql.com/doc/refman/8.0/en/information-schema-statistics-table.html) 和 [TiCDC 索引冲突键实现](https://github.com/pingcap/ticdc/blob/e8effbeaa49a31bf228a80e1b0bbf94931fa2451/downstreamadapter/sink/mysql/causality/helper.go#L95)。

**推演**　A 先释放邮箱 x，B 后占用 x。若只依据两个不同主键并行，B 先执行可能命中 A 的唯一键。把“权限错误”变成空列表等于删除这条依赖。即使串行，源目标唯一约束不兼容也可能更新错误的行。

1. 在 [BootstrapTarget.scala L43](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala#L43) 改 discoverSecondaryUniqueKeys。去掉 NonFatal 转空向量。最小版本保留成功返回类型，读取失败带原 cause 抛出，区分临时断连、权限不足、表未建立和不支持的索引。索引统计行与实际索引分开处理。列名为空的表达式索引不能丢掉该列后把剩余列当作完整索引。
2. 在 [CdcTableSessionFactory.scala L204](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala#L204) 核对首次建表顺序。目标尚未存在时先按既有建表流程完成创建，再以目标实际 catalog/schema 和表名重读。若当前构图早于建表，延后最终策略绑定，禁止将“表不存在”缓存成空索引。校验返回了预期主键及顺序，避免元数据权限过滤产生假空集。
3. 需要放行精细并行时再扩展成功值。按索引名和序号保留列、前缀长度、表达式、列类型、字符集、排序规则、可空性与主键身份。当前按列集合与 PK 相同就过滤的逻辑只在已证明完整等价时成立。MySQL 和 PostgreSQL 分开读取，不向 PostgreSQL 发送 MySQL 元数据 SQL。
4. 会话、回放和增量共享同一份已确认结果。若 claim 后定义变化，丢弃旧策略重建。初次部署先覆盖元数据失败，随后再启用第 03、04 项的快速路径。

**验证与回退**　在 [BootstrapTargetOwnershipReleaseSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTargetOwnershipReleaseSpec.scala) 附近新增元数据用例。分别模拟超时、空结果、表达式部分缺列、首次失败第二次成功、首次自动建表。失败期间业务 DML、收据和 A 增量均为零，连接与所有权按既有失败路径释放。可重试错误退避后重新读取；权限和能力错误给出索引与原因，不自动退回“无索引”。

<a id="m03"></a>
## 03　让并行通道服从数据库的等价关系

**依据**　[Fan 等，DTS，PVLDB 2024，5.1、5.2 节及算法 1](https://www.vldb.org/pvldb/vol17/p4001-fan.pdf#page=8)用依赖图调度冲突事务。本项目的顶点先取变更组，边表示必须先完成的冲突写，不能据此宣称源事务整体原子。沿用 [Lamport 的偏序关系](https://lamport.azurewebsites.net/pubs/time-clocks.pdf#page=1)。[MySQL 二进制排序规则说明](https://dev.mysql.com/doc/refman/8.0/en/charset-binary-collations.html)解释为何带 _bin 的文本列仍可能忽略尾空格。项目要保留的边来自数据库冲突，不能由字符串哈希是否相同决定。

**实测与推演**　原表 ('abc',1)，先删 abc 再写带尾空格的 abc。单路得到 HEX(id)=61626320、v=2，指定逆序的四路得到空表，两边都留下两条收据。必要条件为 `dbEqual(x,y) ⇒ sameLane(x,y) 或存在强制先后依赖`。反向不要求成立，多排队只影响吞吐。

| 条件 | 第一个可上线版本的决策 | 原因 |
|---|---|---|
| 元数据不完整或投影把两个合法源键合成同一目标键 | 终止建链 | 串行无法表达两行 |
| 约束兼容，但文本、混合类型或二级唯一键的冲突关系无法精确计算 | Serial，窗口 1，禁用不安全折叠 | 所有可能冲突的操作有序 |
| 完整整数主键、无其他冲突约束、编码一致 | 保留受支持的原请求策略 | 整数值可规范化，仍需检查主键迁移和跨批顺序 |
| 未验证的方言或写入插件 | 保持其已证明的能力边界，未知时保序或拒绝 | 不把 MySQL 的假设传播到其他目标 |

1. 在 [IncrementalWriteStrategy.scala](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/config/IncrementalWriteStrategy.scala) 的 effective 旁增加接受已验证键能力的纯决策逻辑。现有判断只对 Bucketed 做限制。把实际 mode、lanes、buckets、pipelineWindow 与降级原因一次算完。在 [CdcTableSessionFactory.scala L204](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala#L204) 同时传给回放、流式 sink、准入权重和图设置。不要只改 [MySQLCdcApplyEngine.scala L248](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala#L248)，外层 SubSpan 已经拆批。
2. 复核 [SubSpanBatchPipeline.scala L218](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala#L218) 的 laneForKey 和 classifyGroupLanes，以及 [MySQLCdcApplyEngine.scala L489](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala#L489) 的 primaryKeyValues。整数键按目标列序和已校验的精确整数值编码，包含复合键边界。测试数字与可接受的字符串表示、无符号大整数、删除和更新使用相同路由。不可表示的值拒绝转换。不要改 groupId 或历史 evidence。
3. 主键迁移同一组必须同时等待旧键与新键，任一后续写不能越过迁移。无法建立双键依赖时，让此前写排空后整组单事务执行。跨批窗口也要覆盖，不能只在单批内部排序。
4. [ApplyParallelismCorrectnessSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/ApplyParallelismCorrectnessSpec.scala) 当前使用 H2，保留它做快速回归。另建真实 MySQL 测试，复用 [IncrementalBitBindingSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/IncrementalBitBindingSpec.scala) 的 CDC_TEST_MYSQL_URL 环境约定，在 [SubSpanBatchPipelineSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipelineSpec.scala) 用门闩控制调度。先卡住删除，再观察创建是否进入 JDBC。修复后要求创建等待，释放删除后才允许创建。不可在串行路径等待创建完成才释放删除。

**判定**　同批、跨批、重试三组均得一行 61626320/2，两条收据，重放后字节不变。另测大小写、重音和 NO PAD 对照，按实际数据库比较结果生成预期。单独跑会话工厂入口和底层引擎，避免只测绕过策略的假对象。回滚时保留保序策略；已错写的表即使重试也可能跳过，先按第 14 项定位，再受控重建。

<a id="m04"></a>
## 04　约束 Fold，切断 DDL 前后的旧依赖

**依据**　[Budiu 等，DBSP，PVLDB 2023，4.1 节](https://www.vldb.org/pvldb/vol16/p1601-budiu.pdf#page=4)用带整数权重的集合表示变化。SQL Upsert 和唯一索引具有顺序依赖，不能直接套用交换律。[Generalized DBLog，2.4 节](https://arxiv.org/html/2609.08160v4)提示应注明证明范围。

**推演**　若初始为空，Create(k) 后 Delete(k) 与空操作终态相同。若快照已经读到 k，空操作会留下幽灵行。故同一组事件在不同起始状态下允许的优化不同。另一个反例是 A 释放 x、B 获取 x、A 再改其他字段，提前合并 A 的事件可能改变 B 执行时的约束状态。

1. [CdcZSetBatchFolder.scala L102](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/algebra/CdcZSetBatchFolder.scala#L102) 在 foldWithStats 之前明确三种行为。已证明独立的键走现有折叠；仅能证明同键连续段安全时用现有 preserveCrossKeyOrder；无法证明时直接返回原序列和零节省统计。当前 foldContiguousSameKeyOnly 仍递归折叠，不能代替完全旁路。
2. [MySQLCdcApplyEngine.scala L293](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala#L293) 和 #340 两条分支都按原始组认领，随后只折叠本次新认领事件。收据数量按原始组计，折叠结果为空也必须保留已处理证据。applyEventsBatched 目前只批处理连续同形语句，保留此行为。真库分别开关 JDBC 批改写检查等价性。
3. [SubSpanBatchPipeline.scala L187](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala#L187) 已有字段指纹变化时的 drain。用 [OnlineDdlTableGraphEvolver.scala L62](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala#L62) 在受控 DDL 边界暂停后续注册，排空已注册的 Lane、因果槽和底层写入，刷新元数据及缓存，重建策略后恢复。旧任务回调只操作旧代际。索引独立变化可能没有字段事件，外部 DDL 需先停表再变更并强制重读；周期轮询只能缩短发现时间。
4. [CdcZSetBatchFolderSpec.scala](../../../common/src/test/scala/cn/xuyinyin/magic/cdc/algebra/CdcZSetBatchFolderSpec.scala) 增加小状态枚举。先从三个键、两个唯一值和 NULL 生成源端合法序列，长度 1 至 6。每条枚举批次切点及一次失败，参考端执行原序列，待测端折叠后执行。比较全部行、最终删除、异常类型和原始组覆盖。发现差异保存最短序列与种子。

**放行**　快照已含 k 的用例最终无 k；唯一值转移后仅 B 拥有 x；DDL 失败后新策略发出的 DML 为零。若需要逐事件审计或有触发器，另比较副作用，不能仅按终态放行。回退只关闭优化，保留索引校验与排空。


<a id="m05"></a>
## 05　先封住按时间误删收据的入口

**依据**　[Lee 等，Implementing Linearizability at Large Scale and Low Latency，SOSP 2015，RIFL 第 3 节、4.2 和 4.3 节](https://web.stanford.edu/~ouster/cgi-bin/papers/rifl.pdf#page=5)将结果记录的回收与调用方重试资格关联。这里的资格由可恢复游标和写入代际决定。RIFL 没有给本系统规定 60 分钟。

**实测**　同一键按 u1、u2 从 0 改到 1 再到 2。对 u1 人工设置 61 分钟年龄，运行 60 分钟清理，删除 1 条。重放得到 Committed、AlreadyCommitted，值变回 1。这是目标端实验，线上发生还需恢复点早于 u1、清理跨过 u1 且未跨过 u2。

| 重放前还在的收据 | u1 重放 | u2 重放 | 预计终值 |
|---|---|---|---:|
| u1、u2 | 跳过 | 跳过 | 2 |
| 仅 u2 | 写 1 | 跳过 | **1** |
| 仅 u1 | 跳过 | 写 2 | 2 |
| 都不在 | 写 1 | 写 2 | 2，仅此例成立，仍重复执行 |

**推演结果**　对任意两次连续覆盖写，若只删去较早操作的证据，并允许从其之前恢复，就可能让较早操作成为最后一次实际执行的写。即使严格按时间顺序清理，也会产生这种前缀缺失。测试必须跨过清理边界，单跑全量重放无法验证安全性。

1. 在 [LedgerRetentionSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/LedgerRetentionSpec.scala) 用 H2 建上述四格逻辑测试，另在真实 MySQL 测试中调用实际 trimExpiredGroupLedger，校验索引、事务和触发器行为。测试库允许单独设置年龄或插入等价历史夹具。部署中的不可变触发器保持原样。再加两条同秒提交、分批删除中断、两张表共享账本三组用例。
2. 核对 [LedgerRetentionTick.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/LedgerRetentionTick.scala)、[LedgerRetentionGuard.scala L54](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/LedgerRetentionGuard.scala#L54) 和 [MySQLCdcApplyEngine.scala L425](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala#L425) 的入口，最终保护必须落在 [GroupLedgerStore.scala L185](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala#L185) 的实际删除处。只改异步调度会遗漏其他调用者。暂不具备第 06 项证明时，清理返回明确的“因缺水位未运行”，与成功删除零行、触发器拒绝分开统计。
3. 排查同一目标库所有版本、外部定时 SQL 和 [pekko-sync-cdc-group-ledger-retention.sql](../../../common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-retention.sql)。过渡期对整库禁用按时间删，核对 retention=0 在每条调用路径确实跳过。旧清理器仍有删除能力时新版不能上线回收。不要为通过测试去掉防篡改保护。
4. 每个观测窗口计算 `剩余小时 = 可用于账本的剩余字节 / 每小时账本及索引净增长字节`。例如预算 12 GiB、每小时增长 0.5 GiB，约 24 小时耗尽。增长为零时报告观测范围，不推断永远安全。容量紧张先限流、扩容或暂停受影响写入，禁止自动恢复无条件 TTL。

**退出条件**　重放时四格中危险状态不能由新清理程序生成。先前已经缺失的收据不会自动补回，怀疑恢复点越界的表须先对账或重建。旧版回滚必须保持危险删除入口关闭。

<a id="m06"></a>
## 06　把“最早允许重放的位置”变成目标库能执行的规则

**依据**　[RIFL 第 4.2 节](https://web.stanford.edu/~ouster/cgi-bin/papers/rifl.pdf#page=5)说明为何还可能重试的请求需要完成记录。[Burrows，The Chubby Lock Service for Loosely-Coupled Distributed Systems，OSDI 2006，2.4 节](https://storage.googleapis.com/gweb-research2023-media/pubtools/4444.pdf#page=5)讨论资源端校验持锁凭证。以下联合协议是项目设计，需要真库并发验证。

**推演**　令 R 为同一目标写入范围内，所有仍可合法重放路径各自首个可能重放位置的最小值。若两个路径从 101 和 83 开始，则 R=83。即使最高 ACK 为 200，82 才在可删侧，83 必须保留。若没有可验证的路径清单，R 未知，不作正无穷。L 序号有间隙，after=82 是排他游标时可用 83 作保守数值下界，不要求 83 一定是该订阅的 GROUP。

### 06.1　先打通每组坐标

1. [CapturedLogReader.scala L61](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CapturedLogReader.scala#L61) 的 batchFromPushed 取 pushed.sequence，#119 的 readBatch 取 entries.sequence。两条路径当前把末尾位置写到 cursor。建议在 [CdcCapturedBatch.scala](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/model/CdcCapturedBatch.scala) 为本地处理增加可选的逐组坐标，或在组装时生成 `(groupId, sequence, payload)` 的内部载体。优先避免改变跨进程协议。检查所有构造、模式匹配、copy 和 toSourceBatch 转换。旧格式缺坐标仍能去重，但不得自动回收。
2. [SubSpanBatchPipeline.scala L242](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SubSpanBatchPipeline.scala#L242) 的 planSegments 按同一元素拆分，禁止切 rows 后沿用整批位置向量。投影改变值时仍保留原身份。测试父批位置 [7,11,19] 分成 [7,19] 和 [11] 后再次合并，映射必须完全相同。bootstrap replay 若没有相同 L 坐标，先排除在删除候选之外。
3. 校验源日志重放时，同一 groupId 是否可能被分配多个 L 序号。若存在，删除仅按首次位置会漏掉较晚的副本。第一版要求一对一证据，不一致时冻结该范围、报告冲突并查明重复来源。禁止改写 groupId 或使用批次号凑齐证据。

### 06.2　持久化与并发顺序

先采用独立映射表，避免直接改变 [GroupLedgerStore.scala L119](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala#L119) 的旧表校验和不可变证据。以下为逻辑字段，实施时按现有库字符集、主键宽度、触发器和事务引擎审查迁移。

| 新增逻辑记录 | 键与内容 | 约束 |
|---|---|---|
| 写入边界 | 目标实例、库表及所有权范围作为稳定主键。值含活动谱系、订阅、epoch、R、证明版本 | 同一目标只有一个活动拥有者。换代必须覆盖旧持有者，不能由旧请求自行插入新行 |
| 收据位置 | group_id 为唯一键，保存目标范围、谱系、epoch、L 序号 | 索引按范围、谱系、epoch、序号、group_id 排列。旧行无可靠来源则不补猜测值 |

```text
写入事务
  以共享锁读取目标边界，核对活动拥有者、epoch 和已发布的 R
  旧代际或已知 seq < R 时拒绝，不返回 AlreadyCommitted
  认领原始组，核对既有 evidence 和位置，写业务 DML 及新收据映射
  同事务提交，释放锁
推进事务
  验证持久化 J、参与者全集、恢复规则与交接版本
  排他锁住同一目标边界，重验身份和证明版本，只允许同谱系 R 单调前进
  提交新边界，再按小批量删除 seq < R 且已满最低保留时间的映射及收据
```

- 在 [MySQLCdcApplyEngine.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala) 的串行事务和每个实际 bucket 事务内先锁边界，再调 [GroupLedgerStore.scala L70](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerStore.scala#L70) 的 claimNewGroups。只在父连接检查会留下检查后换代的窗口。所有路径固定锁顺序。旧写先拿共享锁，推进者必须等它结束；推进者先完成，旧写随后被拒绝。锁超时要重试或暂停，不能按成功释放额度。
- **缺坐标兼容有截止点**。未启用 R 时可以只去重。启用 R 之前必须排空并隔离所有不检查边界的旧 writer，之后任何缺坐标的写入一律拒绝或走单独不可回收范围。否则有机会绕开已发布边界。
- J 与 T 不在同一数据库。先用 [BootstrapJournalProgressVerifier.scala](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournalProgressVerifier.scala) 的适用证明和消费者身份核实来源，无法覆盖的路径不发布。禁止新增一个从 R 之前读取的合法消费者。交接与新建恢复路径必须读取 T 的当前边界并与同一版本协调。状态库回档时若 J 落后，暂停并重新建基线。只把证明版本带到目标端却允许状态库任意创建老游标，仍然不安全。
- 删除任务固定当前范围和已发布版本，按索引选一小批主键，事务内重查边界及 evidence 关联，收据和映射共同提交。删除中断只留下更多可查记录。旧代际遗留记录第一版不自动清理，另做退役证明。先公开候选数，影子运行阶段不删。

**交付顺序**　建表与只读校验 → 双写但不清理 → 排空旧版本并核对所有写入口 → 发布边界并拒绝越界写 → 小范围清理。逐步在 [GroupLedgerClaimSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/GroupLedgerClaimSpec.scala) 及真实 MySQL 双连接测试中注入停顿，覆盖发布前退出、发布后未删除、仅删部分、旧请求迟到、状态库回档。要求 v 始终为 2 或明确拒绝恢复，不能静默写回 1。第一笔物理删除后禁止回滚到不校验 R 的旧程序。回退动作是停止扩展回收范围、保留边界和双读。

<a id="m07"></a>
## 07　让空闲流也能刷新 Journal

**依据**　[MillWheel 4.6 节 Timers](https://www.vldb.org/pvldb/vol6/p1033-akidau.pdf#page=4)将定时触发与数据到达分离。这里采用处理时间计算刷新延迟，不使用其事件时间语义。参考 [Pekko 自定义流阶段](https://pekko.apache.org/docs/pekko/current/stream/stream-customize.html)，项目依赖为 1.1.3，编码时需用锁定版本编译。

**实测与推演**　batchSize=500、合并阈值 8，两批后保持源打开，1.8 秒仅见 T1、J1、A1、T2。[TableCdcGraph.scala L221](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala#L221) 只在收到下一批时检查 500 ms。若下一批永不到达，条件没有执行机会。把 500 改为 100 也无效。

1. 保留 [TableCdcGraph.scala L204](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala#L204) 的指标及有序完成输入。将单窗口和多窗口分支都输出相同的完成元组，接同一个基于 TimerGraphStageLogic 的串行阶段。保留单窗口对下一次提交的背压。首次立即刷新的现有行为单独测试。
2. 每次物化持有 pending、inFlight、timerGeneration、upstreamFinished。保存最新连续前缀及其原批次，不能给普通 Future 回调直接修改阶段状态。第一次 pending 设单调时钟 deadline；后续只替换前缀。阈值、尾批、定时或完成四种触发共用一次 flush。
3. flush 把 pending 移入 inFlight，取消关联 timer，经 persist → acknowledgeTableBatch → afterAck。删除旧 persistAndAck 开头对共享 pending 的无条件清空。第一版在刷新期间停止拉取，避免并发覆盖。Future 通过 getAsyncCallback 返回，只有本轮成功才能重新拉取。失败使阶段失败，禁止再确认后续批。
4. 正常完成等待最后一次 flush；异常取消以最后持久化 J 恢复；postStop 清理 timer。移除 rawDone 后另一路补刷前必须让阶段完成信号覆盖这条责任。监控分别记录 deadline 到开始、开始到 J、J 到 A 的耗时。

**验收**　在 [TableCdcGraphSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraphSpec.scala) 控制时钟或同步门闩。t=0 出现 pending，t=490 ms 新批到达，原 t=500 ms 触发应取最新前缀，不延到 990 ms。再测定时与关闭同到、J 失败、A 失败、长时间无输入、旧回调晚到及重物化。真实阻塞时只承诺触发目标，不承诺数据库在 500 ms 内完成。回退设 coalesceAckBatches=1 并观察 J 写入量。

<a id="m08"></a>
## 08　PostgreSQL 的同一事件在重读时必须保持同一身份

**依据**　[MillWheel 第 6 页](https://www.vldb.org/pvldb/vol6/p1033-akidau.pdf#page=6)的去重依赖稳定身份。[PostgreSQL 逻辑解码](https://www.postgresql.org/docs/current/logicaldecoding-explanation.html)说明崩溃可能重发旧变更，[槽函数文档](https://www.postgresql.org/docs/current/functions-admin.html)说明 peek 不消费记录。具体插件输出要用部署版本取样。

**合成输入实测**　B 的 LSN 都是 320。输入 [A,B] 得 ordinal=1，groupId 前缀 817f7a622c33ce87；输入 [B] 得 0 和 d327336a22754edc。根因在 [PostgresSlotWalStreamSource.scala L247](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresSlotWalStreamSource.scala#L247) 的计数器随整个 decode 调用重置。只把 ordinal 删除会让同位置多行发生碰撞。

**推演结果**　设同一事件在事务内排名 i，此前事务在本次轮询中贡献了 n 个已计数事件。旧算法的序号为 n+i。只要轮询边界使 n 改变，身份就可能改变。候选算法要把 n 从输入中消掉，同时用稳定的事务标识区分不同事务内相同的 i。

1. 先给 [PostgresWalScopeSpec.scala](../../../capture/src/test/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresWalScopeSpec.scala) 加固定原始行夹具。对 test_decoding 的 BEGIN/COMMIT、wal2json v1 的 change 数组、v2 的 B/C 分别记录事件边界。相同 B 前插入已过滤表、同名不同 schema 和另一完整事务。断言同一事件身份稳定、同位置不同事件身份不同。
2. 优先保留原始行 LSN 作为路由坐标。若插件保证事务完整，可用稳定事务结束坐标及事务内原始变更序号作**身份**，并保留源谱系和协议版本。v1 逐数组下标，v2 和文本按事务解析，过滤前编号。包括控制表、未订阅行如何计数要写成固定规则。不要仅用可重用的 XID。跨事务重置序号前先证明不同事务不会共享整套坐标。
3. [PostgresLogicalCaptureEngine.scala L139](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresLogicalCaptureEngine.scala#L139) 的 walPoint 同时参与路由，不能直接把所有行位置替换为提交 LSN。按事件路由与身份两种用途分别检查。[PostgresSlotWalStreamSource.scala L108](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresSlotWalStreamSource.scala#L108) 当前按 fetched.last 传递推进位置，[PostgresLogicalCaptureEngine.scala L216](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresLogicalCaptureEngine.scala#L216) 按解码事件形成覆盖。用“最后完整且已覆盖事务”的证明关联两者。不可识别的已订阅变化、截断事务或不完整镜像阻止推进。超大事务设置字节上限并明确失败，不能把尾部当完整事务。
4. [PostgresLogicalCaptureEngineSpec.scala](../../../capture/src/test/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresLogicalCaptureEngineSpec.scala) 要覆盖控制标记专用事务要求。把标记和被过滤表写入放在同一事务，验证原始事件计数没有因过滤而缩小。保留严格 CTID 路径的插件限制。双算旧新身份只写一份业务结果，记录同组映射，停在有证据的切换边界。旧历史按旧版本读，禁止一次升级把旧事件全部当新事件。

**真槽放行条件**　独立测试槽生成 A、B、C，多行同位置、主键迁移、TOAST、TRUNCATE 各一组。分别在 L 已写未推进槽、推进后未收到确认时断开，改变读取上限重启。记录原始输出、身份、路由、覆盖、confirmed_flush_lsn 和目标行。要求身份稳定、无重复 DML、无越界确认。未确定事务完整性前只部署观测，不更换身份算法。


<a id="m09"></a>
## 09　给常规窗口、快速快照、CTID 分别建立正确性检查

**依据**　[DBLog，2020，3.2 节算法 1](https://arxiv.org/pdf/2010.12597#page=4)用水位限定分块读取的重叠区间。[A Theoretical Study of DBLog，2026，Running Example 的 .4 至 .6](https://arxiv.org/html/2605.31475v1)演示虚拟切点及后续推进。[Generalized DBLog v4，2026，2.1 至 2.4 节](https://arxiv.org/html/2609.08160v4)区分日志前缀、坐标映射和窗口。后两篇按预印本引用，以下对项目的论证没有经过形式化验证。

**推演**　取 B=10、F=30，键 5 在位置 18 由 A 变成 B，位置 25 删除。扫描在 15、20、28 时分别读到 A、B、缺失。三种起点重放完整后像和删除都应为空。若只应用“快照中已存在的键”，则扫描后新增的键无法补齐。若先把创建删除抵消，扫描中间态可能留下旧值。

| 路径与入口 | 应核对或补写的证据 | 失败处理 |
|---|---|---|
| [BootstrapSnapshotStrategy.scala L215](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala#L215) executeWindowFold | 窗口身份、LOW、RAW 页、HIGH、折叠后 manifest 绑定同一计划，LOW 与 HIGH 已覆盖且顺序合法 | HIGH 缺失不得封存。重新读取时使用新窗口，不能复用另一窗口的 RAW |
| [BootstrapSnapshotStrategy.scala L38](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala#L38) executeFastParallelAsync | 冻结上界、所有分片的范围覆盖、B 与 F 同谱系、整个 (B,F] 可读，包含高于冻结上界的新键 | 不能证明完整后像、目标隔离或追平区间时拒绝快速路径，选已验证的普通路径或暂停 |
| [BootstrapSnapshotStrategy.scala L148](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala#L148) executePostgresCtid | 所有物理页属于同一 RR 视图，核对主键与完整镜像条件 | 事务丢失后按既有重扫流程清理本代际材料，禁用跨视图 CTID 续读 |

1. 在 [SnapshotTimeline.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/SnapshotTimeline.scala) 对每阶段记录同一 bootstrapId、revision、源位置和 L 覆盖证明引用。源坐标和 L 序号按各自比较规则检查，禁止直接比较两种数值。[BootstrapRunner.scala L405](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunner.scala#L405) 的 replay 分别确认起点排他、终点包含和下一阶段首条只消费一次。
2. 在 [BootstrapAuditor.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapAuditor.scala) 发布激活证据前检查范围、投影指纹和目标所有权。重建目标若有源中不存在的旧行 z，(B,F] 中也没有 z 时重放永远清不掉。先验证空表、同一代际可恢复目标或受控重建前提。不能把任意非空表清空来满足条件。
3. 保持 [Debezium 现有窗口机制](https://github.com/debezium/debezium/blob/main/debezium-connector-common/src/main/java/io/debezium/pipeline/source/snapshot/incremental/AbstractIncrementalSnapshotChangeEventSource.java#L202)作为算法对照。由项目现有任务状态机独立控制切换，不另起一套同时推进同一张表的快照任务。

**验收**　扩展 [BootstrapActivationFenceMySqlSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapActivationFenceMySqlSpec.scala)、[BootstrapReplayClaimMySqlSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapReplayClaimMySqlSpec.scala)、[PostgresCtidWalReplaySpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/postgres/PostgresCtidWalReplaySpec.scala)。分别注入冻结上界之外的新增、跨片主键迁移、快照中途删除、DDL、控制屏障存在但未覆盖和切换后第一条更新。先按 F 对账，再写一条新事件确认增量存活。旧日志不完整时禁止只补一个标记就恢复。

<a id="m10"></a>
## 10　快照恢复先固定计划，再决定是否拆慢片

**依据**　[Generalized DBLog 2.2、2.3 节](https://arxiv.org/html/2609.08160v4)限定坐标和窗口。[Flink ABS 第 5 节](https://arxiv.org/pdf/1506.08603#page=5)要求恢复状态和输入重放匹配。参考 [Flink CDC 3.6 的 MySqlSnapshotSplitAssigner](https://github.com/apache/flink-cdc/blob/release-3.6/flink-cdc-connect/flink-cdc-source-connectors/flink-connector-mysql-cdc/src/main/java/org/apache/flink/cdc/connectors/mysql/source/assigners/MySqlSnapshotSplitAssigner.java)对剩余、已分配和完成分片的区分。

**推演**　初次 (0,100]、(100,200]，断点后变成 (0,120]、(120,200]。若仅按 index 跳过首片，101 至 120 永远没扫到。[BootstrapSnapshotStrategy.scala L38](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotStrategy.scala#L38) 依据分布式执行器是否可用计算 waveWidth，随后调用 [BootstrapSnapshot.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshot.scala) 的 planChunks。这是重新规划时需要防御的条件，不代表当前一定会按 index 错误跳过。

1. 在第一次发放前持久化不可变计划，含计划版本、B、上界、排序规则、投影和有序边界向量。优先复用 [BootstrapStore.scala L209](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapStore.scala#L209) 的 register/spec 及现有摘要验证，若窗口命名、容量或严格 schema 校验不支持，再增加版本化存储。首轮计划成功写入前不得派发。
2. 恢复读取原计划摘要，改变并行度只改变同时领取数量。范围使用 (lower, upper]，首片从负无穷开始，最后上界与冻结值相等，验证相邻无缝、无交叠、无重复 index，空表单独判定。[ParallelChunkSnapshotExecutor.scala L50](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/ParallelChunkSnapshotExecutor.scala#L50) 的完成根按稳定顺序重算，不能按回包时间累加。
3. 常规窗口用 [BootstrapStore.scala L297](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapStore.scala#L297) 的 manifest 和 verifyFinal 检查页证据。**快速路径另算**。[BootstrapTarget.scala L446](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapTarget.scala#L446) 的 withDirectWriter 直接写入，不能仅凭扫描成功就跳过。若要复用已完成快片，需让目标端完成收据与该片最后所需写入具备可证明的原子关系。没有这种证据就按现有安全重扫路径走，不伪造 manifest。
4. 分布式调用超时后转本地之前，先使旧领取代际失效并在实际写入端拒绝迟到提交。故障测试让远端连接晚于本地回退才提交。无法阻止旧写时等待排空或失败退出，禁止两个执行者同时写不同版本。
5. 第一版先试固定小片。若 p99 仍由长尾扫描主导，再做拆分。仅允许未发放父片通过条件更新变为已拆分，事务内创建两个互补子片并记录计划版本。重复提交返回同一对孩子。新版完成根按父片位置和两个子摘要组合，旧任务保持原算法；不能执行中的片强行一分为二。

**验证与回退**　用 [BootstrapSnapshotChunkAlignmentSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/BootstrapSnapshotChunkAlignmentSpec.scala)、[BootstrapStoreSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapStoreSpec.scala) 和 [BootstrapAuditTamperMySqlSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapAuditTamperMySqlSpec.scala) 覆盖 25%、90% 中断，改变并行度，分别在页写入、封存、直接提交和完成根更新后崩溃。记录重读字节、可复用片数、最终摘要和第一条新写入延迟。若耗时主要来自目标锁，停止拆片工作。旧 reader 无法识别计划版本时拒绝接管，保留旧计划完成路径。

<a id="m11"></a>
## 11　把唤醒上限前移到积压候选查询

**依据**　[Orleans，MSR-TR-2014-41，2.1、2.6 节](https://www.microsoft.com/en-us/research/wp-content/uploads/2016/02/Orleans-MSR-TR-2014-41.pdf#page=2)分离逻辑身份、激活和持久状态。[DTS，4.1、4.2 节](https://www.vldb.org/pvldb/vol17/p4001-fan.pdf#page=6)说明资源分配的服务目标。[Canal 拉取与 ACK](https://github.com/alibaba/canal/wiki/Developer-Guide-en)可作消费进度对照，不决定本库 floor 的取法。

**推演**　[ShardedCdcWorkerService.scala L205](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/ShardedCdcWorkerService.scala#L205) 在 reserve 前已取出整个 pending 集合。即使一次只唤醒 32 张表，取数仍可能随目录和历史日志增长。假设每秒读 200 个订阅，10000 张表一圈至少 50 秒。若都要激活且每秒只允许 32 张，则至少 313 轮。发现速度和实际服务速度必须分别验收。

1. 先在代表性副本上记录 [CaptureLogQuerySupport.scala L164](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureLogQuerySupport.scala#L164) 的两条查询计划、读行数、临时表、连接占用、候选返回数和命中数。以当前查询为行为基线，不把结果直接当正确答案。[CaptureSubscriptionStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/CaptureSubscriptionStore.scala) 的 overQuotaSubscriptions 是配额路径，保留其独立语义。
2. 用 [CaptureConsumerIdentity.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/ack/CaptureConsumerIdentity.scala) 枚举同订阅下 bootstrap、历史 execution、现役 workflow。对进度 100、40，最后 GROUP=80 的例子逐个指定谁是合法消费者。若 40 仍应处理，按 100 排除将漏报；若 40 已失效，统一取 MIN 将永久唤醒。先明确任务到有效执行身份的关联，无法确定时允许多唤醒并重新核验，禁止据此推进 ACK。
3. 给 subscriptionsWithPendingStreamWork 增加稳定顺序游标和页宽。逻辑上先选 capture 内可处理的订阅键，再限定在此页内判断缺失消费者或存在越过其有效进度的 GROUP。下列仅是查询形状，列类型、索引及执行计划需实测。

```text
page = 当前 capture 内 request_id > after 的合格订阅，按 request_id 排序取 N
for subscription in page:                 // 用集合 SQL 完成，禁止每表一次往返
    缺失合法 workflow 或存在 seq 高于有效前缀的 GROUP → 加入候选
return 候选、最后检查的订阅键、是否到尾、扫描数
```

4. [CdcBootstrapKernel.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcBootstrapKernel.scala) 把查询失败与成功空页分开。[ShardedCdcWorkerService.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/ShardedCdcWorkerService.scala) 每个 capture 独立轮转，空命中页也推进，失败页不推进并退避，到尾回绕。候选多于剩余额度时先保留有界未处理余项或通过末次已检查键续取。不能每次只取相同页头的 32 个。[CdcTaskStore.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStore.scala) 的 tasksForSubscriptionIds 只接本轮有界集合，保留已有 fallback 预算。
5. 若分页仍慢才试派生积压表。令 lastSeq 单调推进，ACK 仅修改已证实前缀，禁止无条件清除 pending。读到 80、到达 81、确认 80 后仍应待处理。派生表失效时按 L 轮转重建。先影子比较候选差集，不并行派发两套请求。

**验证与回退**　扩展 [AwaitingWakeQuerySpec.scala](../../../capture/src/test/scala/cn/xuyinyin/magic/cdc/control/AwaitingWakeQuerySpec.scala) 和 [WakeOrderSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/stream/WakeOrderSpec.scala)。构造空命中页、满页、多 capture、并发新增较小键、删除游标所在行、超时后恢复、推送全丢。每个持续落后的有效订阅必须最终被选中。若超出回访预算，区分 SQL、派发和激活耗时后调整，回退原查询时保留失败指标。

<a id="m12"></a>
## 12　把准入额度与真实资源占用对齐

**依据**　[DTS，4.1 节](https://www.vldb.org/pvldb/vol17/p4001-fan.pdf#page=6)优化网络带宽分配，[Orleans 2.5、2.7 节](https://www.microsoft.com/en-us/research/wp-content/uploads/2016/02/Orleans-MSR-TR-2014-41.pdf#page=4)说明执行轮次和计时机制。下述 JDBC 额度是工程类比，论文未给出池大小。

**先证伪再改**　基线已有图激活、连接租用和异步写入准入。以下三种情形尚未证明能在正常配置发生，先在 [InFlightAdmissionSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/kernel/InFlightAdmissionSpec.scala)、[LeasedConnectionSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/kernel/LeasedConnectionSpec.scala) 和 [ApplyParallelismCorrectnessSpec.scala](../../../worker/src/test/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/ApplyParallelismCorrectnessSpec.scala) 增加测试。

| 测试与推演 | 如能复现，具体修改 | 通过条件 |
|---|---|---|
| 上限 2，请求 4。[InFlightAdmission.scala L74](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/InFlightAdmission.scala#L74) 将权重截成 2。若实际仍开 4 个连接，记账偏小 | 在 [CdcTableSessionFactory.scala L424](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/CdcTableSessionFactory.scala#L424) 先约束实际 buckets，再构造 sink 与权重。底层拒绝大于上限的请求，不能排进永远无法满足的队列 | 真实连接峰值不超预算，或初始化明确失败 |
| 一个桶失败，另一个持连接等待。观察 [MySQLCdcApplyEngine.scala L313](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala#L313) 聚合 Future 和 [AdmittedSinkApplyEngine.scala](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/AdmittedSinkApplyEngine.scala) 的释放时间 | 若提前释放，把每个 Future 先转成成功或失败结果值，等全部 finally 关闭后再聚合；保留首错及后续关闭异常。部分已提交桶按收据重放 | 阻塞期间新请求不能借用未归还额度，失败批不得推进 J |
| 队首重请求、轻请求持续进入，期间取消旧任务 | [InFlightAdmission.scala L81](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/InFlightAdmission.scala#L81) 排队项携带生命周期标志。尚未授予时移除，刚授予时在启动 DML 前重验并归还一次，已开始的等待实际结束 | 无失效任务启动、无重复归还，重任务最终可获得机会 |

**容量推演**　同一目标库可用于同步的连接若有 24，另留 4 给诊断，每个 Pod 最多分 10 的前提是同时只运行两个 Pod 且没有其他写入者。若滚动升级短时有三个，10×3=30 超限。按最大同时运行副本数重算，或先限制升级并发。状态库与目标库分别核算。检查 [GraphActivationGuard.scala L12](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/GraphActivationGuard.scala#L12) 构造失败和 [LeasedConnection.scala L17](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/kernel/LeasedConnection.scala#L17) 关闭异常，不能对同一连接重复计费。

**控制策略**　先固定预算，分层统计排队、已授予、实际 checkout 和池超时。保留增量容量，剩余额度用于快照和冷启动。只有多次压测证明静态分配无法达到约定延迟时才试动态调整，并限制单次变化和观察周期。回退到固定上限，不撤销取消检查和归还约束。

<a id="m13"></a>
## 13　批量 Marker 的收益必须与订阅身份一致性一起验证

**依据**　[DBLog 3.2 节](https://arxiv.org/pdf/2010.12597#page=4)依靠有序日志中的标记限定窗口。[Flink ABS 4.2 节](https://arxiv.org/pdf/1506.08603#page=3)提供屏障边界的思路。一个控制行带多个订阅是项目扩展，两篇论文都没有证明本协议。

**推演**　理想情况下 1000 个新订阅按每页 200 个提交，可从 1000 次控制行写入降至 5 次。前提是全部新建、没有单条回退、重试或部分既有请求。不能据此预测总耗时缩短 200 倍，状态库写入和目标建表仍然存在。

1. [BatchMarker.scala L18](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/BatchMarker.scala#L18) 已有 MaxItems=256、载荷及身份校验，[SharedMySQLCapture.scala L410](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala#L410) 已有批量与单条分支。保留现有限制，先加观测，记录每页实际新订阅数、控制行数、字节、等待事务结束时间和最终完成率。
2. 在 [BatchMarkerReaderSpec.scala](../../../capture/src/test/scala/cn/xuyinyin/magic/cdc/capture/mysql/BatchMarkerReaderSpec.scala) 让事务开始和结束之间撤销一个订阅或切换 generation。核验现有末端复查，失败不得给错误身份绑定屏障。再测同一页重复、顺序变化、重复 ID、256 与 257 项、字节超限、混入业务行。不能只检查控制行是否成功插入。
3. 用 [BatchMarkerStartupSpec.scala](../../../capture/src/test/scala/cn/xuyinyin/magic/cdc/capture/mysql/BatchMarkerStartupSpec.scala) 验证旧控制表、能力不足、开关关闭、已写批标记但 reader 重启。所有可能读取历史批标记的实例先升级，再按一个 capture 试开。对比单条模式下每个订阅的源位置合法性、恢复游标和首条业务事件，两个独立实验的物理位置无需数值相等。

**停止条件**　任何错绑、漏首条或恢复失败立即停止产生新批标记，已存在的批标记必须继续由兼容 reader 消费。只有控制行写入确为瓶颈且端到端延迟改善时才扩大开关范围。


<a id="m14"></a>
## 14　同一个切面内定位缺行、多行和错列

**依据**　[DeCandia 等，Dynamo，SOSP 2007，4.7 节](https://www.allthingsdistributed.com/files/amazon-dynamo-sosp2007.pdf#page=8)用键范围上的摘要缩小差异定位范围。[Vitess VDiff 文档](https://vitess.io/docs/24.0/reference/vreplication/vdiff/)和[行比较源码](https://github.com/vitessio/vitess/blob/main/go/vt/vttablet/tabletmanager/vdiff/table_differ.go#L176)提供工程对照。Dynamo 的副本修复算法不能替项目建立关系型数据库的同一切面。第一版无需持久化 Merkle 树。

**推演**　源为 (1,A)、(2,B)、(4,D)，目标为 (1,A)、(2,C)、(3,D)。行数相等，按键比较得到 2 错列、3 目标多行、4 目标缺行。若报告摘要后关闭旧视图再重新查表，键 2 可能已被后续更新修复，样本无法解释原报告。

1. [MySQLCaptureStore.scala L439](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/store/MySQLCaptureStore.scala#L439) 的 verificationCut 核对 V_END、covered、订阅和 observed_floor。新增旧代际高进度与新代际低进度并存的测试，检查是否已有身份约束排除此状态。若旧进度能替现役订阅背书，限制到有效消费者并复核相应 J，不能证明则拒绝建立切面。
2. 在 [LiveXorHashVerifier.scala L123](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/LiveXorHashVerifier.scala#L123) 的 verifyAtCut 入口选择摘要或逐行模式。保留锁定读、源视图、屏障、目标视图及释放锁的顺序。只在 cut.map 内、两个连接仍持有相同视图时启动诊断。当前 #80 的 scan 使用无序 SELECT *，不能直接逐行 zip。锁定扫描和后续对账分别计时，5 秒 watchdog 不等于锁持有的硬上限。
3. 先限制为主键完整、一一映射且顺序相容的投影。列名按已验证元数据引用，值走绑定参数。双方按完整主键排序，各保留一页。复合键 (a,b) 续查条件为 `a > ? OR (a = ? AND b > ?)`，对应 `ORDER BY a,b`。不兼容的排序规则返回明确原因，不能拿 Scala 字符串次序模拟数据库比较。
4. 归并时源键小则记缺行、只推进源；目标键小则记多行、只推进目标；相同则按 [CdcXorHash128.scala](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/verify/CdcXorHash128.scala) 的规范核对每一列的实际值，两边都推进。耗尽一侧仍要读完另一侧。NULL、DECIMAL 精度、BIT 宽度、时区和投影重命名都做夹具。分段摘要用相同键边界，禁止各自按第几页配对。
5. 扩展报告保留原字段，增加可选 comparisonMode、missing、extra、changed、samplesTruncated、complete 和原因。样本只留脱敏键摘要和差异列名，数量、字节、扫描时长都有限额。样本满后继续统计全量；扫描超时则标 evidence_incomplete，consistent 为空。逐行发现差异即使摘要相同也必须为 false，不能仅复用当前 count+digest 判断。

**验收与退出**　[P6HeartbeatAndP7LiveVerifierSpec.scala](../../../storage/src/test/scala/cn/xuyinyin/magic/cdc/verify/P6HeartbeatAndP7LiveVerifierSpec.scala) 加上例及一页一行测试。真实双库在锁释放后持续更新，核对报告只描述已绑定切点。超时、取消、代际变化要关闭两端资源并记录不完整原因。已有摘要模式继续可用。不能用旧样本直接覆盖当前目标，修复必须重新确认所有权和最新值。

<a id="m15"></a>
## 15　双节点先验证所有权，再调整放置

**依据**　[Chubby 2.4 节 Locks and sequencers](https://storage.googleapis.com/gweb-research2023-media/pubtools/4444.pdf#page=5)讨论迟到请求与资源端校验。[Orleans 3.2 节](https://www.microsoft.com/en-us/research/wp-content/uploads/2016/02/Orleans-MSR-TR-2014-41.pdf#page=5)提供实体位置管理的参考。应用实例迁移不会自动迁移本地数据。

**推演**　旧 Capture 持有代际 7，暂停期间租约过期，代际 8 接管。即使任意时刻状态库只登记一个 owner，只要代际 7 的旧请求仍能在 8 后提交，就存在两个有效写入者。分类器认为可以竞争，与已经获得写权限是两件事。

1. 用 [CaptureOwnership.scala L62](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CaptureOwnership.scala#L62) 的 classify 和 [LocalCaptureDomains.scala](../../../capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/LocalCaptureDomains.scala) 的接管流程建立时间线，分别记录 lease 到期、源锁可用、实际获得所有权、首次有效追加、首次新写到达目标。先在 [CaptureOwnershipClassifierSpec.scala](../../../capture/src/test/scala/cn/xuyinyin/magic/cdc/capture/runtime/CaptureOwnershipClassifierSpec.scala) 验证租约过期、源锁仍占用、探测失败、释放中、旧会话恢复。探测失败不等于锁空闲。
2. 追踪实际追加、Marker 绑定、覆盖和偏移发布事务。对每条路径先测试“校验后挂起，另一实例接管，再释放旧请求”。已有同事务校验足够就只加测试。缺口处让具体写事务校验活动代际并与交接串行，影响行数为零立即中止。外部偏移若无法同事务保护，应由连接器所有权与持久覆盖证明共同约束，不能只检查 JVM 内标志。Worker 目标写入另按第 06 项验证。
3. 仓库 [worker-deployment.yaml](../../../support/deploy/kubernetes/cdc-runtime/worker-deployment.yaml)、[capture-deployment.yaml](../../../support/deploy/kubernetes/cdc-runtime/capture-deployment.yaml) 的 nodeSelector 指向 xjw；[state-mysql.yaml](../../../support/deploy/kubernetes/cdc-runtime/mysql/state-mysql.yaml) 和 [target-mysql.yaml](../../../support/deploy/kubernetes/cdc-runtime/mysql/target-mysql.yaml) 为单副本 local-path。先只读核对 bigdata-lab 实际部署、副本、节点标签、可调度容量、PV 亲和性、服务地址、控制面与镜像。不得按清单推断当前可用性。
4. 只对计算服务先试跨主机放置。确认两个节点都具备镜像、依赖和引导条件后，用符合实际节点标签的约束替换固定 hostname，按组件分别设置 hostname 级分散偏好。若选择强制跨机，先试单节点停机后副本是否 Pending。一次变更一个组件，保留原清单和镜像版本。不要同步改数据库节点选择器或直接移动 local-path 数据。
5. 数据层独立演练备份恢复。恢复状态库后先与目标 R、源端可重放日志范围和订阅代际核对。位置倒退或源日志已清除则禁止自动续写。只有实际测试了故障后的存储、网络及控制面，才评价整机可用性。

| 经授权后按顺序验证 | 具体观察 | 立即停止的信号 |
|---|---|---|
| 测试表不兼容 DDL | 健康表持续写，故障表明确暂停 | 健康表出现不可解释的丢行 |
| 单独终止一个 Capture 进程 | 新 owner 生效，旧代际无有效追加 | 双写、源偏移超前或重复绑定 |
| T 后 J 前退出 Worker | 重放不重复 DML，后续哨兵事件到达 | 进度越过未提交组 |
| 只中断一个测试依赖的访问 | 分别核对 L 增长、池释放、恢复追平 | 磁盘预算不足或影响非测试业务 |
| 最后才考虑主机失联 | 记录计算、数据库、控制面各自状态 | 未验证恢复方案时不做断电实验 |

回退按变更逆序恢复计算清单，先确认唯一活动拥有者再恢复流量。旧进程恢复后不得绕过代际检查。本手册没有执行上述操作。

<a id="m16"></a>
## 16　用可推翻的实验决定是否继续写代码

**依据**　[Flink ABS 第 7 节](https://arxiv.org/pdf/1506.08603#page=6)给出快照开销的实验参照，[DTS 第 4、5 节](https://www.vldb.org/pvldb/vol17/p4001-fan.pdf#page=6)分别讨论资源分配和写入依赖。下面的实验规模、判定方法和参数是本项目建议。历史对照见[同规格实验第 5b 节](2026-12-09-pekko-vs-flink-cdc-live-benchmark.md)和[万表窗口记录](2026-12-11-wake-burst-state-pool.md)。

**推演**　历史样本中，128k 快照耗时相对 Flink P=4 缩短约 (12.52−10.81)/12.52=13.7%，压力吞吐相对 Flink 低约 (3865−3187)/3865=17.5%。若改以 Pekko 自己为基数，追到同一吞吐需要提高约 21.3%。分母不同不能混用。这些数值只提出实验问题，不作为新版本达标线。

| 研究问题 | 固定条件与唯一主要变量 | 原始证据与推翻条件 |
|---|---|---|
| RQ1 单表恢复是否降低故障影响 | 100 张活跃表，每张固定写入序列。一次只对一张注入写失败或 DDL。比较相同资源和相同隔离要求下的不同作业划分 | 每张健康表的最长可见间隔、受影响比例、故障表首次新写耗时。健康表同样停顿就不能声称隔离有效 |
| RQ2 冷表按需激活是否值得 | 10 张热表、总速率不变，目录 100、1000、10000。依次测常驻、按需、按需加分页，再独立增加 100 张活跃表 | 全系统 CPU、RSS、池等待、L 增长、最老等待和首条延迟。若节省内存却超出预先约定延迟或持续饥饿，不扩大部署 |
| RQ3 何时能保证最终收敛 | 交叉执行排序规则、初始状态、批次切点、T/J/A 故障、收据部分过期和旧请求迟到。每组固定输入及提交调度 | 对照未折叠保序参考结果，逐键比较。任一合法输入错行或越界 ACK 即否定当前契约，不用平均成功率掩盖 |

1. 先冻结 commit、镜像 digest、数据库版本与排序规则、资源上限、并行度、检查点、目标索引、持久化强度、初始数据、随机种子和读写观测器。记录实际启用的策略与降级原因，保留未完成任务。只对单一差异做 A/B，再集成测试。
2. 每组先交替运行至少五次，预热与冷启分开。每轮保留开始、故障注入、接管、首次故障后新写、追平、切点和逐行结果。用同一观察器计时，跨主机时注明时钟误差和轮询间隔。报告各轮中位数、范围、请求级 p95/p99、超时数和未完成数，不能把五次总耗时的最大值称为请求 p99。
3. 推荐判定顺序为逐行与恢复正确 → 无资源泄漏 → 达到业务允许的延迟与容量 → 优化是否值得。实验前填写最大可接受回访时间、恢复时间和连接预算。没有事先给定的业务目标时只报告曲线和折中，不自行宣布达标。

### 维护者的最小复核命令

以下从仓库根目录执行，按 build.sbt 中的子项目名选择现有套件。命令仅供未来修改后复核，本轮没有运行这些测试。新增用例需加入相应套件或另列 testOnly。执行前确认测试使用可清空的专用数据，尤其不要将真库夹具指向现有业务表。

```sh
sbt 'pekko-cdc-common/testOnly *CdcZSetBatchFolderSpec *P6HeartbeatAndP7LiveVerifierSpec'
sbt 'pekko-cdc-worker/testOnly *SubSpanBatchPipelineSpec *ApplyParallelismCorrectnessSpec *GroupLedgerClaimSpec *LedgerRetentionSpec *LedgerRetentionTickSpec'
sbt 'pekko-cdc-worker/testOnly *TableCdcGraphSpec *WakeOrderSpec *InFlightAdmissionSpec *LeasedConnectionSpec *BootstrapSnapshotChunkAlignmentSpec *BootstrapStoreSpec'
sbt 'pekko-cdc-capture/testOnly *AwaitingWakeQuerySpec *PostgresWalScopeSpec *PostgresLogicalCaptureEngineSpec *BatchMarkerReaderSpec *BatchMarkerStartupSpec *CaptureOwnershipClassifierSpec'
```

核对每条命令实际发现的类、用例数、失败与取消数。H2 通过只支持本地逻辑结论。MySQL 的 PAD SPACE、真实事务可见性、触发器和锁竞争，PostgreSQL 的插件输出及槽推进，Kubernetes 的跨机恢复都要单独留证。缺必要环境或取消关键用例记 evidence_incomplete。已复现的反例须同时保留旧版失败与新版通过的输出。

**每次修改留一条可复查记录**　写明本手册编号、具体论文位置、项目假设、最小反例、旧版观测、补丁提交、实际配置、修后结果、未覆盖场景及可回退到的版本。例如第 03 项只有在旧版逆序得到空表、新版得到 61626320/2、重放不变且整数并行对照仍通过时，才具备针对该反例的修复证据。若修后只是测试没有进入四路路径，必须同时给出策略降级日志和实际提交顺序。
