---
title: "同步脚本把我写的内容覆盖回了旧版，而它报告「成功」"
subtitle: "2026-12-10 · 一个方向反了的工具，比没有工具更危险"
date: 2026-12-10
tags: [defect, tooling, docs, sync, silent-loss]
---

# 同步脚本把我写的内容覆盖回了旧版，而它报告「成功」

## 1. 现象

论文里我一晚上写下的四节内容——`§8.2.17`（集群发现不对称 + 诊断被覆盖）、`§8.2.18`（建订阅耗时）、
三臂对照表、以及账本结构量表述的撤回——**全部消失**。没有任何报错，没有冲突提示。

发现方式是偶然的：重启后我在找插入锚点时，`grep §8.2.18` 返回 `0`。

```console
$ grep -c "8.2.18" docs/zh/research/2026-12-06-pekko-cdc-sharded-actor-cdc-paper.md
0
$ git show --stat --oneline 16701a4 -- docs/zh/research/...-paper.md | tail -1
 1 file changed, 5 insertions(+), 191 deletions(-)
```

**`191 deletions` 是我自己那次 commit 里的。**我当时以为那次 commit 只是加了几段。

## 2. 因果

`support/scripts/sync-research-mirrors.py` 的方向是 **vault → repo**：

```python
source = vault / name
target = repo / MIRROR_DIR / name
expected = rewrite(source.read_text(), vault, repo)
if expected == actual:
    continue
drifted.append(name)
if not args.check:
    target.write_text(expected)   # ← vault 覆盖 repo
    written.append(name)
```

它的语义是「vault 是唯一作者源，repo 是派生镜像」。这个设计本身合理，脚本注释也写了：

> the vault, which is the opposite direction, so without an entry here a later edit on either side would
> drift silently

问题在于**我的工作流和这个语义相反**。我一直在 repo 里改论文（因为要和代码、测试、commit 放在一起），
然后下意识地跑 `sync-research-mirrors.py` 去「同步」——它不是同步，它是**单向覆盖**。
于是：**

> 先写 → 再跑同步 → 同步把 vault 的旧版写回来 → 我的内容没了 → 脚本打印 `updated <path>`，
> 而我把它读成了「已同步我的改动」。

`--check` 之后打印 `10 research mirror(s) in sync`，读起来像「一切正常」。
**一个覆盖了内容的工具，报告的是「已更新」和「已同步」——这两个词都不区分方向和内容。**

## 3. 为什么这比前几条缺陷更危险

前面记录的产品缺陷至少有信号：`PAUSED`、`queued` 不动、`No coordinator found` 刷屏。
这一条没有任何信号：

| 检查项 | 结果 | 看起来像 |
| :--- | :--- | :--- |
| 命令退出码 | `0` | 成功 |
| 输出 | `updated ...` / `in sync` | 同步完成 |
| `git status` | 干净 | 没有遗留改动 |
| `check-layout.py` | PASS | 链接都对 |
| 测试 | 全绿 | 代码没事 |

**五个「一切正常」同时成立，而内容已经丢了。** 这与本文反复记的那条同型，只是升了一级：
不再是「装置出错时的信号像产品出错」，而是**装置把自己的破坏行为报告成了成功**。

## 4. 恢复

四节内容按编辑记录逐条重写，并且这次**先写 repo、再显式 `cp` 到 vault**，最后 `--check` 确认
`10 research mirror(s) in sync`。重写时顺手把数据也更新成了当天晚上跑出的 `n=3` 版本，
所以恢复后的版本比丢失的那一版更好。

同一轮还发现 vault 里的 `roadmap.md` 仍是**旧版**：P7 写着「已落地并通过单测」，
而 repo 已被另一轮工作改成了「API 返回 `evidence_incomplete`，差分补偿仍为实验路径」。
也就是说，**如果不先 `cp` 就直接跑同步，那条更正也会被旧版覆盖回去。**
这次一并反向推送了。

## 5. 已改（本次落地）

四处都改了，而且每一条都用「重做当初那个破坏动作」验证过。

### 5.1 覆盖前的丢内容检查（两方向都生效）

写入前先算：**target 里有、source 里没有的标题**。有任何一条就拒绝写入，并逐条列出。
这正是当初能拦住那个 191 行丢头的检查——`#### 8.2.17` 在当时就在 target 里、不在 source 里。
故意丢弃要显式 `--force`。

**验证方式是在沙箱里重现故障场景**，不是「看起来对」：

```text
=== the exact 2026-12-10 failure: to-repo while the repo is ahead ===
REFUSED to-repo: paper.md would delete 2 section(s) present only in the target
  - ## 8.2.17 cluster split island
  - ## 8.2.18 reconcile ordering
Nothing written for the refused documents. If the target really is stale,
re-run with --direction to-vault, or --force to discard those sections.
exit=1
=== repo content after — the 191-line loss must NOT happen ===
3          ← 三个 § 全在
```

拒绝时不仅不丢，还告诉你该用哪个参数。`--force` 下仍能故意丢弃（并打 WARNING 逐条列出）。

### 5.2 默认方向纠正为 repo → vault

文档实际是在 repo 里写的（因为要和代码、测试、commit 放一起），所以默认值改成 `to-vault`；
`to-repo` 保留给「在 vault 里改完、重新生成镜像」的场合。

### 5.3 输出必须区分方向

`updated <path>` 改成了 `wrote to-vault: <path>` / `wrote to-repo: <path>`。
「我把你的改动盖掉了」不再可能被读成「已同步」。

### 5.4 跟踪集合从「硬编码列表」改为「扫描目录」

旧版有一个 `MIRRORED` 硬编码列表。后果就是：**新写的文档如果没人记得加进去，就永远不会被同步**——
我本轮的五篇缺陷记录正处于这个状态，全靠手工 `cp`。现在集合由 `docs/zh/research/*.md` 推导
（排除 `README.md`，它是 repo 专用的索引）。

这是同一条缺陷的另一种形式：**一个靠记忆维护的清单，和没有清单差不多。**

### 5.5 顺带修掉一个会「把链接改坏」的隐患

改成扫描目录后立刻出现 4 个「differ」。逐个归一化比较后发现：其中 3 个**只是链接形式不同**
（镜像用 `../../../`，vault 用 vault-相对路径），内容完全一致；若按旧逻辑写回去，反而会把
repo-相对链接推进 vault，在那里解析到错位置。所以比较改在 **repo 规范形式**下进行：
链接只是写法不同的文档报 `in sync`，不写。

剩下 `1` 个是真实内容差异，而且**repo 侧更新**（补上了 `2026-12-09 同口径实测 11,839 rows/s`，
并给旧的 `35,585` 加上限定）。这就是默认方向的正确用法：推送过去，`1 written, 21 already in sync`。

### 5.6 仍然只报告、不创建的边界

只在一侧存在的文档（当前 `5` 个）**只报告，不创建也不删除**。一个能建、能删文件的同步工具，
可以以标题差分看不见的方式丢东西。这一条是故意的保守。


## 6. 这一条方法学上的位置

本次工作一直在区分三类错误，这一条属于第四类，而它是最隐蔽的：

| 类型 | 例子 | 有信号吗 |
| :--- | :--- | :--- |
| 瞬态被当永久失败 | 准入耗尽 → `unclassified_failure` | 有（`PAUSED`） |
| 永久失败被当无限瞬态 | 集群发现不对称 | 有（`No coordinator found` 刷屏） |
| 采样量被当结构量 | 账本 `COUNT(*)` 差分 | **无** |
| **工具的破坏被报告成成功** | 本条 | **无，且主动误导** |

---

## 7. 已修，且有可重现的验证

上面第 `5` 节列的四处都落地了。最后再强调一件与被修的 bug 无关、但与「怎么做验证」有关的事：

这条缺陷的验证**不是在真实仓库上跑一遍看它不报错**，而是在 `/tmp` 里重建当初的目录形状、
把多出来的两节放进 repo、然后跑**当初那个方向**，看它是拒绝还是继续覆盖。

因为「不报错」正是它当初的伪装。
