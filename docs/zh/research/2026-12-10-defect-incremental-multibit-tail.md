---
title: "多位 BIT 的第三半：快照修好了，增量写入还在拒绝每一行"
subtitle: "2026-12-10 · 一个把表从 STREAMING 打进 PAUSED 的类型收窄缺口"
date: 2026-12-10
tags: [defect, correctness, mysql-sink, bit, incremental-path]
---

# 多位 `BIT` 的第三半

外部审查的 P1-③ 说「快照读取与 `/verify` 都把 `BIT(n)` 当布尔」。我按这个范围修了 `BootstrapRowCodec`
与 `LiveXorHashVerifier`，并在真库上验证：`BIT(8)` 的 `0/1/2/7/255` 原值复制、改一个比特后 `/verify`
返回 `consistent=false`。

**但审查者提出的修法是「让快照、增量写入和校验共享保留位宽的表示」——我漏了中间那一项。**
结果是：同一张 `BIT(8)` 表，快照能把五行精确写进目标表，随后的每一条增量变更都被目标端拒绝，
表停在 `PAUSED`。这是一个只有「先订阅空表、再插入」才会暴露的缺陷：所有既有 `BIT` 用例都从
快照开始，因此都停在快照层。

## 一、现场

`bv3(id INT PRIMARY KEY, b8 BIT(8))`，先订阅、后插入：

- 快照：`5` 行，`0/1/2/7/255`，精确（P1-③ 的修复生效）
- 之后插入 `id=6, b8=9` 与 `id=7, b8=0`
- 目标表始终只有 `5` 行

任务状态：

```text
phase: PAUSED
failureCode: unclassified_failure
failureDetail: IllegalStateException: CDC value cannot be converted losslessly for target column b8
observed: 2026-12-10T17:07:19Z
```

`pekko_capture_log` 里两条 `GROUP` 帧（`seq=1731170/1731171`）都在，都在正确的订阅上。
所以**不是捕获丢了**，是消费端把批次判成了不可转换的值。第一次排查时我先看到「没有 GROUP 帧」，
那是因为帧比插入晚到十几秒，我在帧写入之前就查了；这一点本身也值得记下来——
**「没查到」和「不存在」在流式系统里不是同一件事。**

## 二、根因

捕获把 `BIT(8)` 编码成**大端字节的 base64**（Debezium `io.debezium.data.Bits`）。实测该帧的解压载荷：

```json
{"after":{"b8":"CQ==","id":6},"key":{"id":6},"op":"c", ...}
```

`CQ==` 就是 `0x09`。而目标端把 JSON 变成 JDBC 参数的地方是
[`MySQLRowValueBinder.bindValue`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLRowValueBinder.scala)，
它对 `Types.BOOLEAN | Types.BIT` 只接受 `JsBoolean`：

```scala
case Types.BOOLEAN | Types.BIT =>
  value match {
    case JsBoolean(v) => ObjectValue(column.jdbcType, Boolean.box(v))
    case _            => conversion(column)   // ← 每一行 BIT(8) 都走到这里
  }
```

MySQL 对 `BIT(1)` 和 `BIT(8)` 报同一个 `jdbcType = -7`、同一个类型名、同一个 `columnClassName`，
**位宽只在 `COLUMN_SIZE` 里**（实测 `getColumns` 对 `BIT(8)` 返回 `size=8`，`BIT(1)` 返回 `1`）。
所以这条 match 在修好快照之后仍然把整个多位列当成布尔。

## 三、修法

`bindValue` 按位宽分流，多位走新的 `multiBitValue`：

- base64 字符串 → 大端字节；
- 整数 → 按 `ceil(width/8)` 字节右对齐、左侧补零（便于手写与测试）；
- **两条都校验宽度**：字节数超过 `ceil(width/8)`、或最高字节在高位上有 `width` 之外的置位，
  一律判为转换失败。宁可停表，也不做掩码截断——截断会让目标端与源端不一致，而账本仍记录「已应用」。

`BIT(1)` 的行为不变（仍是布尔）。顺带把这条失败消息从 `unclassified_failure` 归到
`schema_incompatible`：它是一个类型收窄失败，不是一个未知故障，运维查询里不该看到「未知」。

## 四、证据

### 旧代码会失败

`worker/src/test/.../sink/mysql/IncrementalBitBindingSpec.scala`，7 个用例。`git stash` 掉主代码后：

```text
- should accept the base64 bitmap the capture produces for BIT(8)                      *** FAILED ***
- should keep values that only differ above the first bit distinguishable              *** FAILED ***
- should accept a whole number and lay it out big-endian at the declared width         *** FAILED ***
- should refuse a value wider than the declared column instead of masking it              (通过)
- should still treat BIT(1) as the boolean the capture sends                             (通过)
- should reject a non-boolean for BIT(1) rather than inventing a value                   (通过)
- should round-trip on real MySQL, including a value the boolean path would have flattened *** FAILED ***
Tests: succeeded 3, failed 4
```

后三条在旧代码上也通过，它们是**护栏**（宽度溢出、`BIT(1)` 行为不变），不计入证据。

### 端到端

1. 打 `pekko-cdc-worker:bittail`（只改 worker），滚动更新，`assert_cluster.py 4` 仍为
   `cluster OK: 4 members, roles=capture+worker`。
2. `POST /api/v1/cdc-tasks/{id}/resume`，任务从 `PAUSED / unclassified_failure` 回到
   `STREAMING / HEALTHY`，`failureCode=null`。
3. 恢复后 `448 ms` 应用了两条待处理帧：

   ```text
   01:14:39.763 CDC tail batch applied subscription=711afbbf6b2b batchSeq=0 groups=2
   ```

4. 源端与目标端逐行相等：

   ```text
   id  source  mirror
    1       0       0
    2       1       1
    3       2       2
    4       7       7
    5     255     255
    6       9       9
    7       0       0
   ```

## 五、这一条对结论的影响

- **不影响任何既有测量**：所有 benchmark 的表都没有 `BIT(n>1)` 列。
- **论文措辞**：`BIT(n>1)` 的支持范围此前只在快照层被验证过，增量层现在是首次验证；
  若论文要写「多位 BIT 支持」，应写成「快照与增量均验证」。本文的实验矩阵不含该类型，故不必改数字。
- **测试矩阵的缺口是结构性的**：快照用例永远从「建表 + 灌数据」开始，而增量缺陷只在
  「先订阅空表、再写入」时出现。这是一个可复用的教训，不是一次性疏忽。

## 六、仍未做

- 多位 `BIT` 作为**主键**未验证（分桶走 `canonicalKeyPart` 的十六进制渲染，逻辑上一致，但无实测）。
- `BIT(n>1)` 的**在线类型变更**（`BIT(8)` → `BIT(16)`）未验证。
