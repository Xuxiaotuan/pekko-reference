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

## 5. 该改什么（未改，已写入待办）

1. **默认方向必须与作者工作流一致**：既然日常在 repo 里改，脚本默认应是 **repo → vault**，
   而「以 vault 为准」应是一个显式参数（`--from-vault`）。
2. **覆盖前必须拒绝丢内容**：若 target 比 source 新、或 target 含 source 没有的章节，
   脚本应拒绝并列出差异行数，而不是直接 `write_text`。
3. **输出必须区分方向**：`updated <path>` 应写成
   `repo ← vault: <path>` 或 `vault ← repo: <path>`，让「我把你的改动盖掉了」不可能被读成「已同步」。
4. **`--check` 不应只说 in sync**，而应同时报告「哪一侧更新」。

在改之前，本条给出的是**操作纪律**而不是代码保证：**任何 `sync` 类脚本在跑之前，
先看它的 `src` / `dst` 是哪一边。**这和一个 `git checkout --` 一样，是一条不该靠记忆去守的规则，
但在脚本改掉之前只能靠纪律。

## 6. 这一条方法学上的位置

本次工作一直在区分三类错误，这一条属于第四类，而它是最隐蔽的：

| 类型 | 例子 | 有信号吗 |
| :--- | :--- | :--- |
| 瞬态被当永久失败 | 准入耗尽 → `unclassified_failure` | 有（`PAUSED`） |
| 永久失败被当无限瞬态 | 集群发现不对称 | 有（`No coordinator found` 刷屏） |
| 采样量被当结构量 | 账本 `COUNT(*)` 差分 | **无** |
| **工具的破坏被报告成成功** | 本条 | **无，且主动误导** |
