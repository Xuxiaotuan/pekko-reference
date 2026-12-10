---
title: "外部审查报告的四条缺陷：确认、修复、以及哪一条还不能算修好"
subtitle: "2026-12-10 · 三轮修复与逐条证据"
date: 2026-12-10
tags: [defect, correctness, mysql-sink, bit, postgres, review]
---

# 外部审查报告的四条缺陷

一位外部审查者用项目自己的组件复现了四条缺陷，给出了输入、预期与旧代码实测。我在代码里逐条确认，
写了**在旧代码上会失败**的回归用例，然后修复。下面按「能否验收」分类，而不是按报告的顺序。

| 编号 | 缺陷 | 状态 | 证据强度 |
| :--- | :--- | :--- | :--- |
| P0-① | 并行写入先提交去重账本，重试跳过数据 | **已修** | 5 个用例在旧代码上失败 |
| P0-② | 同一主键的插入与删除可能分到不同桶 | **已修** | 同上 |
| P1-③ | 多位 `BIT(n)` 在快照与校验中同时失真 | **已修，真 MySQL 验证** | 2 个用例在旧代码上失败 |
| P1-③' | 同一条缺陷的增量写入一半：多位 `BIT` 的每一条变更都被拒绝 | **已修，集群端到端** | 4 个用例在旧代码上失败；见下 |
| P1-④ | PostgreSQL 混淆同名表、回退模式漏 `TRUNCATE` | **已修（解码层）** | 3 个用例在旧代码上失败 |
| P1-④' | 订阅状态与复制槽位点不因忽略而前进 | **未验证** | 需要真 PostgreSQL |

---

## 一、两个 P0

细节见 [`2026-12-10-defect-parallel-apply-correctness.md`](2026-12-10-defect-parallel-apply-correctness.md)。
一句话概括：账本与业务行跨了事务边界，且同一行被两套哈希分到不同桶。

修复要点：

- 认领 + 折叠 + DML + 提交压进**每个桶自己的一个事务**；
- `primaryKeyValues` 让所有操作按同一规则取键，并且哈希走**规范字符串**而不是 `BoundValue.hashCode`
  ——因为 `BinaryValue` 包着 `Array[Byte]`，它的 `hashCode` 是身份哈希，二进制主键会以同样方式再错一次。

**旧代码上的失败信息**（逐条对上报告的症状）：账本 32 / 表 0；账本 32 / 表 17；残留 13 行；
复合主键残留 21 行；单路 24 vs 四路 27。

---

## 二、多位 BIT：H2 测不出，必须真库

### 报告说对了

用部署自己的 MySQL 与项目自带的 connector 确认：

```text
 id  b1 num  b1 getBool  b8 num  b8 getBool  b8 typeName
  1       0       false       0       false          BIT
  2       1        true       1        true          BIT
  3       1        true       2        true          BIT   ← 2
  4       1        true       7        true          BIT   ← 7，与 2 不可区分
  5       1        true     255        true          BIT
```

元数据**能**分辨位宽：`BIT(1)` 的 `precision=1`、`BIT(8)` 的 `precision=8`；但
`columnClassName` 两者都是 `java.lang.Boolean`——这正是陷阱：按类型名或 Java 类判都判不出来。

### 修法

`precision > 1` 的 `BIT` 按字节读写（base64，与其它二进制列同一约定），`BIT(1)` 仍返回布尔
（这是调用方依赖的既有收窄）。改动落在 `BootstrapRowCodec.read` / `bind` 与
`LiveXorHashVerifier.resultSetRowToJson` 两处。

### 为什么既有套件漏了它

**H2 的 `BIT` 是 `BOOLEAN` 的别名，没有位宽可丢。** 所以这组用例必须在真 MySQL 上跑，
无 `CDC_TEST_MYSQL_URL` 时 skip——这不是偷懒，而是承认「本地环境无法表达该缺陷」。

### 旧代码上的失败

```text
旧: a multi-bit column must not be reported as a boolean:
      Vector("boolean","boolean","boolean","boolean","boolean") was not empty
    id=3 source=2 mirror=1
```

第二条尤其关键：不只是读错，**写回也把 2 压成了 1**。

### 端到端 `/verify` 验收（当日稍后已完成；此段曾写「不可达」，是错的）

审查者建议的第二步是「单独改目标端一个比特，要求 `/verify` 返回 `consistent=false`」。
本节最初写的是「这一条目前不可达」，理由是接口返回 `evidence_incomplete` /
`SAME_CUT_NOT_ESTABLISHED` / `consistent=null`。**这个判断被后续实测推翻**：`SAME_CUT` 只在拿不到
围栏时才会走，而正常路径能拿到围栏。实测结果：

```text
目标端 id=3 由 2 改为 7  → {"consistent":false, sourceDigestHex:"cee1c101…", targetDigestHex:"e863a613…"}
目标端改回 2            → {"consistent":true,  sourceDigestHex:"cee1c101…", targetDigestHex:"cee1c101…"}
```

同一组操作在**旧镜像**上做，返回 `consistent:true` 且两侧摘要相同——因为旧代码把 `2` 和 `7`
都读成 `true`。新旧两组的差别就是这条缺陷的证据。

过程里还有一个方法论错误值得留档：第一次只重建了 **worker** 镜像，`/verify` 仍给出
`consistent:true`。原因是 `LiveXorHashVerifier` 在 **`common`** 里、由 **capture** 调用，
而 capture 还是旧镜像——**我验错了那一半**。补建 `pekko-cdc-capture:bitfix` 后结论才成立。

---

## 三、PostgreSQL：解码层已修，引擎层未验

### 报告说对了

```text
{"schema":"reporting","table":"orders"}  →  RowChange(..., "orders", ...)   // schema 丢了
table public.orders: TRUNCATE: ...       →  只有 TransactionCommit          // 事件丢了
```

`test_decoding` 那条更隐蔽：它把 `table reporting.orders:` 剥成 `orders` 继续处理，所以
**回退模式下的混淆发生在更深一层**。

### 修法

1. `scopedTable` 对 wal2json v2 / v1 施加与目录发现相同的 `public` 范围；
2. `test_decoding` 路径不再「剥掉 schema 继续走」，而是要求 `publicTableName` 解析成功；
3. **`TRUNCATE` 在所有模式下都解码**（原来只在 strict CTID 下有），且其表清单同样过 `public` 过滤。

一个刻意的例外：payload 里**没有** `schema` 字段时保持旧行为。若一律拒绝，某台服务器省略该字段就会
静默丢弃全部变更——那是用一个更严重的故障换一个较轻的。

### 旧代码上的失败

```text
wal2json v2 must not route a non-public schema into the public subscription:
  Vector(RowChange(16777232, 11, 0, "orders", Create, ...)) was not empty
```

```text
test_decoding: Vector(RowChange(100663312, 66, 0, "orders", Create, ...)) was not empty
```

**必须承认一个用例是空过的**：「非 public 的 TRUNCATE 不应产生事件」在旧代码上也「通过」——
因为旧代码根本不产任何 TRUNCATE。空过不等于证据，所以这一条我不计入「旧代码失败 3 条」的功劳。

### 未验证：订阅状态与复制槽位点

审查者的验收除了目标内容，还要求「看订阅状态和复制槽位点，防止事件被忽略后仍报告进度」。
这一条**需要真 PostgreSQL**，本地没有；用例只停在解码层。报告里「事件被忽略但仍报进度」这一因果，
我用代码推断（`COMMIT` 仍会产 `TransactionCommit`，槽位因此前进），**但没有实测证据**。

---

## 四、这四条对论文的影响

| 论文主张 | 受影响情况 |
| :--- | :--- |
| 「业务 DML 与账本同事务提交」 | **适用范围收窄为单连接路径**；分片路径 2026-12-10 之后才成立，且此前从未在出厂配置下执行 |
| 「同一行的事件按序处理」 | 分片路径上曾不成立（同键分桶），已修 |
| 「校验比对的语义」 | 多位 `BIT` 曾使 `2` 与 `7` 无法区分；已修，端到端 `/verify` 已验证（见 §二） |
| 「多位 `BIT` 支持」 | 快照与校验已修；**增量写入**当时仍拒绝每一行，会把表打进 `PAUSED`，已另行修复 |
| 「PostgreSQL 支持」 | 同名表跨 schema 曾混淆；解码层已修，槽位行为未验 |

**没有任何既有测量需要作废。** 四条缺陷的触发条件分别是 `applyParallelism > 1`（出厂配置下被强制为 1）
与多位 `BIT`／非 `public` schema（现有 benchmark 均未使用）。这与审查者的判断一致。

---

## 四'、补记：P1-③ 我一开始只修了两处，漏了第三处

审查者给的修法是「让快照、**增量写入**和校验共享保留位宽的表示」。我修了快照与校验，漏了增量写入。
后果不是读数偏差，而是**表直接停住**：同一张 `BIT(8)` 表，快照五行精确写入，随后每一条增量变更都被
目标端判成「不可无损转换」，任务进入 `PAUSED / unclassified_failure`。

这条只有在「先订阅空表、再插入」时才会暴露，而所有既有 `BIT` 用例都从快照开始，所以都停在快照层。
修法与证据见 [`2026-12-10-defect-incremental-multibit-tail.md`](2026-12-10-defect-incremental-multibit-tail.md)：
4 个用例在旧代码上失败，集群上恢复后 `448 ms` 补齐两条待处理帧，源端与目标端逐行相等。

同时修掉一个诊断缺陷：这条消息原先落到 `unclassified_failure`（不可重试且不说明原因），
现在归为 `schema_incompatible`。

---

## 五、方法学：这一轮唯一值得单独写的东西

四次「验证旧代码会失败」里，有一次是**空过**（非 public TRUNCATE 那条）。这提醒一件本批反复踩的事：

> **「测试通过」和「测试在守护某个东西」是两件事。**
> 判据必须是「在缺陷存在时它会失败」，而不是「在缺陷修好后它会通过」。

本次四条缺陷（加 §四' 的补记共五条），我全部执行了「stash 主代码 → 跑测试 → 确认失败 → pop」这个动作。
其中 P0 五条、BIT 两条、BIT 增量四条、PG 三条给出了具体失败信息；PG 有两条未给出（一条空过，一条靠推断）。
这类别必须写出来，否则「12 项全过」和「12 项都在守护东西」会被混为一谈——**审查报告自己也指出了这一点**：
既有 12 项测试全过，而这两个 P0 仍然复现。
