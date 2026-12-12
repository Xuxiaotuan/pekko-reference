# 2026-12-12 Pekko CDC 合并与验收记录

## 版本与交接

- `codex/cdc-correctness` 从 `152d2f1` 到 `0a7f8eb`，37 文件，新增 918 行、删除 285 行。Capture 6、Common 9、Worker 22，其中测试文件 10 个。用 `git diff --stat 152d2f1 0a7f8eb` 可查逐文件清单。
- `main` 上的批量主键读取、资源限制、旧所有者隔离、取消清理、跳过行数估计和绑定后唤醒等保留至 `ed20ec2`。`842495f` 双亲合并，控制服务、MySQL Capture、批量 Marker 测试自动合并，原始补丁反向检查通过。
- 首次 `sbt -batch test` 485 通过、1 失败。`MultiBitColumnSpec` 在建立连接时报 `No suitable driver`，`a7b611a` 显式加载 JDBC 驱动，仅改测试。复跑四模块 3 + 146 + 129 + 208 = 486 通过，失败、取消、中止均为 0。见[全量测试名称和计数](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/tests.txt)。

## 隔离数据库验证

**passed** · [真实数据库专项](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/database-tests.txt) 5 项均包含在全量中。MySQL 8.0.36 位字段读写 2 项，PostgreSQL 16.16 使用 `test_decoding`，CTID 空堆规划、并发更新下一致视图及重写锁、Runner 快照与 WAL 回放逐行一致共 3 项。未演练旧 profile、slot、LSN 到 `transaction-before-filter-v2` 的交接。切换前须核对身份和消费进度，冲突时停止，保留原槽和位点。

**passed** · [MySQL 迁移日志](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/ledger.txt)。模拟旧触发器及业务数据，备份恢复一致。普通账号创建触发器报 1419，使用隔离实例管理员在新库完成，未改全局参数。核验 InnoDB、`varchar(64) ascii_bin`、两外键、禁止更新和重复迁移。TTL 60 分钟，水位 0 删 0，升至 10 删 1，级联清除对应位置，保留无坐标、未过期及超水位收据。迟到拒绝和新批次接受见 `LedgerRetentionSpec`，真实库演练只验证 SQL。共享库未迁移，现场仍需确认 DDL 权限、停止旧清理器和写入者、验证备份。回收后禁止直接回滚旧版本重放。

## 研究手册逐项证据

下表区分代码和测试覆盖范围。用例名可在全量日志中检索，未覆盖部分均为 `evidence_incomplete`。

| 手册项 | 相对 152d2f1 的改动 | 本地测试与剩余缺口 |
|---|---|---|
| 01 提交契约 | MySQL 并行桶等待全部结果后汇总失败，避免其他桶仍在写时提前返回。 | `ApplyParallelismCorrectnessSpec` 用门闩制造部分提交。仍需串联目标提交、Journal、源确认逐点断电重放。 |
| 02 唯一索引 | 建会话前发现索引，激活时复核。主索引不可见、列信息不全或读取异常会阻断。 | `BootstrapTargetOwnershipReleaseSpec` 涉及查询超时。真实驱动的表达式索引、权限导致的部分可见仍需验证。 |
| 03 数据库等价 | 非整数主键或二级唯一键走串行，子段对文本键保序。 | `SubSpanBatchPipelineSpec` 覆盖尾空格。需真实排序规则验证大小写、重音与复合键。 |
| 04 Fold 与 DDL | 严格保序时 MySQL 和 PostgreSQL 跳过 Fold，激活时检查唯一索引变化。 | 未见完整 DDL 前后失效与重建依赖的新增测试，运行中变更仍需验证。 |
| 05 收据清理 | 删除同时要求超龄且位置已被下界覆盖。旧库跳过清理，部分迁移报错。 | `LedgerRetentionSpec` 覆盖旧库、部分迁移与保留。无坐标收据会累积，需监控容量。 |
| 06 回放下界 | MySQL 新增作用域下界与组位置表，按批次上界登记组，事务内锁定并检查起点，单调推进下界。 | `LedgerRetentionSpec` 覆盖迟到请求和 drain 收据。批次上界粒度较粗，仍需 InnoDB 并发及一致恢复验证。 |
| 07 空闲刷新 | 首个待确认批次启动定时器，串行刷新，失败中止空闲流。 | `TableCdcGraphSpec` 覆盖空闲刷新、停止不重复确认、定时持久化失败。临界到达、确认失败与重物化仍待测。 |
| 08 WAL 身份 | 用事务内序号标识事件，过滤前计数，检查读取末尾是否为匹配的提交。 | `PostgresWalScopeSpec` 覆盖不同 peek 边界及过滤。真实槽重启、超大事务和旧身份兼容待测。 |
| 09 快照切换 | 快速快照写入校验所有权、版本与激活状态，封片检查范围。 | `BootstrapSnapshotChunkAlignmentSpec` 只覆盖部分条件。CTID 实库回放通过，常规窗口与快速快照的并发变更对账及切换后首条更新仍缺实证。 |
| 10 计划恢复 | 按版本登记上界、范围、模式和封存摘要，远端超时不自动本地重写。 | `BootstrapSnapshotChunkAlignmentSpec` 拒绝缺片、替换范围。需验证崩溃恢复、迟到写和计划漂移，未见动态拆片。 |
| 11 积压候选 | 按采集实例保存分页游标，批量查询消费者位置，失败保留游标。 | `CaptureQuotaQuerySpec` 覆盖空匹配页、慢消费者、换代及查询次数。多实例总扫描成本和公平性待测。 |
| 12 准入 | 桶数受额度限制，拒绝超额权重，获得额度后复核运行期，等待并行写结束。 | `ApplyParallelismCorrectnessSpec` 间接覆盖失败等待。仍需测取消、换代、连接峰值及额度归还。 |
| 13 批量 Marker | 写入前生成批次身份与载荷，校验字段、分隔符和字节上限。 | `BatchMarkerReaderSpec` 增加歧义与超长输入。换代重试、部分订阅失败和吞吐收益待测。 |
| 14 同切面对账 | 绑定消费者和验证切点，按主键比较投影行，报告缺行、多行及变化列。 | `P6HeartbeatAndP7LiveVerifierSpec` 覆盖复合键、隐藏行值与消费者匹配。诊断有时间和容量限制，双库持续更新下的一致性待测。 |
| 15 双节点所有权 | PostgreSQL 写入锁定并核对所有者，接管时按订阅清理旧账本，分片写入检查版本。 | `BootstrapTargetOwnershipReleaseSpec` 涉及接管清理。未验证双节点分区、旧写者迟到、迁移及放置收益。 |
| 16 实验决策 | 差异包含针对性回归用例，未见完整对照实验数据。 | 仍需固定版本、负载和故障时点，记录对账、吞吐、尾延迟、恢复时间和资源峰值后再判断收益。 |

## 合并前的万表基线

`6fe4c32`，北京时间 15:03:44 起，运行编号 `coldbc75b05a`。首次准备 373.991 秒，[首次采样](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/cold-first.jsonl)对应 [HTTP 503](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/first-error.txt)。确认目录为空后复用同一批表和代次重试。下表以重试 POST 为零点，状态约每 5 秒采样一次，给出首次观测时间。

| 阶段 | 秒 |
|---|---:|
| API 返回创建 10,000 条 | 2.930 |
| 第一张 STREAMING | 15.020 |
| 100 张 STREAMING | 160.247 |
| 全部 CAPTURE_READY，41 条批量 Marker 覆盖万表 | 517.916 |
| 1,000 张 STREAMING | 1,122.499 |
| 5,000 张 STREAMING | 2,209.948 |
| 9,000 张 STREAMING | 3,075.563 |
| 10,000 张 STREAMING | 3,398.319 |

绑定和启动有重叠。全绑定至全在线仍隔 2,880.403 秒。Actor 可以并发执行，但任务需要被调度、获得连接和执行配额、完成状态推进。采样能定位长等待所在阶段，无法把每秒耗时分摊到各环节。`ed20ec2` 增加绑定提交后的状态更新和唤醒，未在本轮运行。HPA 期间副本数有变化，[运行快照](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/runtime.txt)只代表 15:52:33，Capture 1 CPU / 1 GiB，单 Worker 2 CPU / 2 GiB，均在同一节点。

## 验收问题与边界

| 问题 | 证据与结论 |
|---|---|
| 重复写入、乱序覆盖 | `evidence_incomplete`。本地部分桶提交后重放、并行度 1 与 4 最终值、唯一键约束、空闲持久化失败不 ACK、复合键缺行多行错列诊断用例通过。缺少同一事务贯穿源、目标提交、Journal 和 ACK 的运行记录。最终值相同也可能发生重复执行或中间回退。真实排序规则下的尾空格、二级唯一键交换和 DDL 后在线重建仍需验证。 |
| 故障后是否一致 | `passed` 限于[合并前目标重启](../../../support/benchmark/live/results-2026-12-12/target-restart.jsonl)，不可达窗口 11.348 秒，恢复可达后 4.297 秒追平，最终 102 行逐列一致。合并版故障恢复 `evidence_incomplete`。 |
| 双节点接管 | `external_blocked`。两个节点 Ready，实际同节点。历史 Capture 三次到目标可见 8,690 / 8,348 / 8,621 ms，中位 8,621 ms。无法据此给出跨节点时间。 |
| 优化前后吞吐、尾延迟和资源 | `external_blocked`。本轮仅授权原压测收尾和恢复，未部署合并版本，没有同条件复测，差值未知。[历史基线](../../../support/benchmark/live/results-2026-12-12/README.md) 的突发 2,474 行/秒、压力 3,520 行/秒、峰值 1,647 MiB 取自其他负载。禁止与万表空库启动直接相减。 |
| 有没有丢数据 | `passed` 限于本次合并前空表基线。全在线后取表名排序前 100 张各插入一行。[传输中扫描](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/interim.json)仅见 60 行。停写并全部可见后[重扫 10,000 对表](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/reconcile.json)，两侧各 100 行，按表序号、id、HEX(v) 排序比较，缺行、多行、错值均 0，SHA-256 相同。其余 9,900 对为空。 |

从各次 INSERT 发起到目标首次观测的 P50 / P95 / P99 / 最大值为 38.117 / 67.172 / 67.405 / 67.460 秒。串行发完再轮询，包含检测等待。期间一次只读扫描可能影响尾延迟。见[原始采样](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/cold-retry.jsonl)和[分位数](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/summary.json)。在 `support/benchmark/live` 执行 `python3 summarize_cold.py results-2026-12-12/coldbc75b05a/cold-retry.jsonl` 可复算。

## 环境恢复与遗留问题

**配置恢复 passed，旧任务健康 failed**。确认试验写入结束、对账一致后，将试验两组副本缩至零，等待退出，再恢复隔离前 Capture 190、Worker 268 号修订，逐项比较 Pod spec 一致。两端均为 `998d920`，[恢复时镜像](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/restored-images.txt)为 1 + 5 就绪，Worker HPA 从 5–8 恢复为 2–8，可继续自动伸缩。原配置引用已恢复。保留隔离库和试验资源，未部署合并版。

同一证据目录的状态采样以 UTC 记录，所有者列依次为状态、epoch、租约是否有效、最后序号。[恢复前](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/before.txt)旧目录 4,996 在线、4,975 排队、29 暂停。恢复后从 ACQUIRING 转为 ACTIVE。[北京时间 16:03:11](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/last.txt)仅一个有效持有者，epoch 36，5,018 在线、4,950 排队、32 暂停。暂停增加 3。运行中 Worker 近三分钟每副本最多 1,500 行的[异常关键词统计](../../../support/benchmark/live/results-2026-12-12/coldbc75b05a/worker-errors.txt)含 47 次 SQLTransientConnectionException，按匹配数计，不能推断独立失败次数。旧版本的连接等待仍存在，未手动重置任务或变更配额。隔离万表结果不能代表旧目录恢复健康。
