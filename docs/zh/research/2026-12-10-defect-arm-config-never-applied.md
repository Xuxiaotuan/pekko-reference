---
title: "三个 arm 测的是同一份配置：一次静默的 ConfigMap 写入失败，毁掉了一张已发表的表"
subtitle: "2026-12-10 · 我用「看起来一致」的结论掩盖了一次「根本没变」的实验"
date: 2026-12-10
tags: [defect, measurement, kubernetes, configmap, self-correction, retraction]
---

# 三个 arm 测的是同一份配置

## 1. 我先写了结论，后来才发现实验没做

2026-12-10 我提交了一张三臂对照表，并据此写下结论「三臂两两极差重叠，不能声明加速比」。

```text
k1a1  1362 / 598 / 1442   median 1362
k4a1  1523 / 1494 / 1300  median 1494
k1a4  1302 / 1322 / 1495  median 1322
```

那张表**是假的**。不是数据伪造，而是**三个 arm 从来没有用过不同的配置**：
所有三次臂配置写入都失败了，脚本继续往下跑，于是同一份配置被量了九次，
然后我把九次重复当成了三个臂。

发现它的方式与本次工作里其它几条一样——**不是因为它报了错，而是因为我去查了一件别的事**。
重启后我顺手核对集群配置，看到 `apply-parallelism = 1`，而发布值是 `4`。

## 2. 因果：`resourceVersion` 冲突被 `>/dev/null` 吞掉

扫描脚本的第一步是「快照原始 ConfigMap」：

```bash
kubectl -n bigdata-lab get cm pekko-cdc-worker-config -o json > "$OUT/cm-original.json"
```

`kubectl get -o json` **包含 `metadata.resourceVersion`**。之后每次 `kubectl apply -f` 都会把这个
过期的版本号一起提交，Kubernetes 的乐观并发控制于是拒绝写入：

```text
Operation cannot be fulfilled on configmaps "pekko-cdc-worker-config":
the object has been modified; please apply your changes to the latest version and try again
```

而脚本是这样调的：

```bash
roll() {
  kubectl apply -f /tmp/cm-arm.json >/dev/null      # ← 失败被吞
  kubectl -n bigdata-lab rollout restart deploy/pekko-cdc-worker >/dev/null
  kubectl -n bigdata-lab rollout status deploy/pekko-cdc-worker --timeout=420s
}
```

三个问题叠在一起：

| 问题 | 后果 |
| :--- | :--- |
| 快照带 `resourceVersion` | 每次写入必然 Conflict |
| `>/dev/null` 且无 `set -e`、不检查退出码 | 失败不中断，继续 rollout |
| `rollout status` 只验证 **pod 就绪**，不验证 **配置内容** | pod 就绪被读成「配置已生效」 |

`rollout restart` 之后 pod 确实起来了、确实 ready、确实健康——**用的是上一个 arm 的旧配置**。
从集群角度看，一切正常。

**扫描日志里的证据（我当时没看）：**

```console
$ grep -c "cannot be fulfilled" results/p2apply/sweep.out
3
$ grep "injected sub-span" results/p2apply/sweep.out
  injected sub-span-parallelism=1 apply-parallelism=1
  injected sub-span-parallelism=4 apply-parallelism=1
  injected sub-span-parallelism=1 apply-parallelism=4
```

第三行是**脚本打印的**，不是集群确认的——`injected` 只表示「我算出了这份文本」，
不表示「这份文本被应用了」。两次 `Error from server (Conflict)` 就在这几行之间，而我没读。

## 3. 为什么结论「看起来是对的」

这是本条最值得记的部分。三臂不可区分的真实原因是**它们就是同一个东西**；
但我在写作时给出的解释是「目标端 `RTT_commit ≈ 52 ms` 已饱和，所以 `K` 和
`applyParallelism` 都测不出收益」——一个与利特尔法则自洽、和本文其它测量一致的物理说明。

也就是说：**一个错误的实验，产出了一个与理论相符的结果。** 这类错误最难自查，因为
「结论符合预期」本身就是最强的确认偏误。如果三臂当时显示出差异，我反而会去查配置。

我事后能给出的唯一可靠判据是：**不可区分性必须有独立证据支撑**。
若三个 arm 真的等价，就该能看到「写入确实改变了某个可观测状态但吞吐不变」；
而当时我**没有任何证据证明 arm 生效过**——这本身就是「不可区分」的警号，我却把它读成了结论。

## 4. 修复（三处硬约束）

**(a) 快照只存 `data`，不存 metadata。**

```bash
kubectl -n bigdata-lab get cm pekko-cdc-worker-config \
  -o jsonpath='{.data.application-cdc-worker\.conf}' > "$OUT/cm-original.conf"
```

**(b) 写入走「先 GET 再 apply」，让 `resourceVersion` 永远是新的。**
新增 `put_conf()`：读当前对象 → 只替换 `data` 的一个键 → `kubectl apply -f -` →
**检查退出码，失败即 `exit 2`**。

**(c) 写入后、测量前，把值读回来断言。**

```text
  live: apply-parallelism=1 sub-span-parallelism=1
```

`assert_arm` 打印实际生效值，不匹配就 `exit 2`。这一行是本条最关键的可观测点：
**它把「我以为生效了」变成了「我看到生效了」。**

**(d) 恢复也要验证，而不是打印 DONE。**
结尾不但回读两行值，还断言 `sub-span-parallelism` 这一行**必须消失**（发布配置里没有它）——
一条残留即可判定恢复失败。

## 5. 修复前后，同一个动作

| | 修复前 | 修复后 |
| :--- | :--- | :--- |
| arm 写入 | `Error from server (Conflict)`，被吞 | `configmap/pekko-cdc-worker-config configured` |
| 生效确认 | 无（`injected` 只是算出了文本） | `live: apply-parallelism=1 sub-span-parallelism=1` |
| 失败处理 | 继续测量 | `exit 2`，不产出数字 |
| 恢复 | `apply` 失败 → 仍打印 DONE | 回读两值 + 断言 `sub-span` 已消失 |

## 6. 撤回

已撤回的内容：

1. 论文 §8.2.15b 的三臂表与「三臂不可区分」的结论——**该表作废**。
2. 文章 05 表格里同一组数字。
3. CHANGELOG 里 `k1a1/k4a1/k1a4 n=3` 与 `9/9 全部成功` 的表述。
4. 研究目录 README 的对应条目。

**那九次测量并非毫无价值，但它的身份变了：**

> 它不是三个臂的对照，而是**同一份发布配置的九次重复测量**。
> 作为基线方差的证据它仍然成立：`598 ~ 1523 rows/s`（`2.55x` 极差），
> 其中 `598` 那次的 `to_streaming = 42.99 s`、`p50 = 6,536 ms` 同时劣化，
> 说明低端由到达耗主导，而非目标端写入能力。

这一条我保留，因为它是一个**独立于 arm 配置**的观测。而「`K` / `applyParallelism`
在本部署测不出收益」这个结论**必须等重跑之后才能再说**。

## 7. 这一条在整批缺陷里的位置

本次工作一直在区分几类错误。这一条是第五类，也是最伤的一类：

| 类型 | 例子 | 有信号吗 |
| :--- | :--- | :--- |
| 瞬态被当永久失败 | 准入耗尽 → `unclassified_failure` | 有（`PAUSED`） |
| 永久失败被当无限瞬态 | 集群发现不对称 | 有（刷屏 WARN） |
| 采样量被当结构量 | 账本 `COUNT(*)` 差分 | 无 |
| 工具的破坏被报告成成功 | 同步脚本覆盖 191 行 | 无，且主动误导 |
| **实验根本没做，但产出了「符合理论」的结论** | 本条 | **无，且被理论背书** |

最后一类的危险在于：前四类至少会让某个数字变得可疑；这一类会让**错误的实验流程产出一个看起来
正确的科学结论**。它的唯一防线是「先证明自变量真的变了，再解释因变量为什么没变」——
而这条防线必须在写结论**之前**执行，不是之后。
