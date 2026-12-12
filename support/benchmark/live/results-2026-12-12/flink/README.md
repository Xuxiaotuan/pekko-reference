# Flink CDC 复测证据 · 2026-12-12

北京时间，基准专属集群为 1 JM、2 TM，同一工作节点，每 Pod 限制 1 CPU / 1 GiB。Flink 1.20.0，MySQL CDC 3.6.0-1.20，JDBC 3.4.0-1.20。开始前确认 Pekko Capture 和 Worker 均已缩至零且无残留 Pod，并取消了旧基准的 `dyn-add` 作业。原作业定义和数据保留。首批 `faca04d1b` 于 13:39:03–14:05:17 执行，补测 `fb54b5167` 于 14:05:29–14:12:03 执行。`stages.txt` 和 `repeat-stages.txt` 记录阶段边界。

- `excluded/` 保留与同节点建表重叠的两次接管和两次毒丸。主目录采用补测记录。时间区间和排除依据见该子目录。
- `checksums.json` 在所有工作负载完成后采集，校验前后 Flink 活动作业均为 0。19 对表、每端 1,319,075 行，行数、CRC32 异或与四列 SHA-256 全部一致。校验覆盖单表快照、多表快照及增量测试（含预热）。
- `summary.json` 由 `python3 retest-flink/summarize.py results-2026-12-12/flink` 在 `support/benchmark/live` 下生成。增量延迟在全部事务提交后开始轮询目标，包含等待写端完成的影响。毒丸记录以 10 秒为采样粒度，无法排除更短停顿。接管以强删承载任务的 TM Pod 开始计时，至新标记行可见结束。
- 只保存计时、行数、摘要、内存采样和脱敏后的故障观测。原始 SQL 与提交日志不入库。复现说明在 `retest-flink/README.md`。
