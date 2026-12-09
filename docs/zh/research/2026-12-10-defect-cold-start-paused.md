# 冷启动可靠性缺陷：新表落到 `PAUSED / checkpoint_rejected`（2026-12-10）

> 状态：**未修复**。它直接阻断了两项待补的对照（动态加表、万级冷表驻留），因此单独记录。
> 全部结论来自集群实测，没有任何一项是推测后写成的定论。

## 1. 现象

为「动态加表」对照准备五张热表时，一次性注册 `dyn_h1..dyn_h5`：

```
dyn_h1  PAUSED     checkpoint_rejected
dyn_h2  STREAMING  -
dyn_h3  PAUSED     checkpoint_rejected
dyn_h4  PAUSED     checkpoint_rejected
dyn_h5  PAUSED     checkpoint_rejected
→ 1/5 健康
```

改成**逐张**注册（去掉并发冷启动这个变量）后重新测，`dyn_h1` 仍然落到 `checkpoint_rejected`，
只有此前已经成功过的 `dyn_h2` 是 `STREAMING`。也就是说：**这不是"并发才出问题"，是单表冷启动本身就会失稳。**

此前同一环境里还出现过另一种表现：`FAILURE code=capture_not_ready
(CaptureAdmissionException: CAPTURE_SUBSCRIPTION_NOT_READY)` 连续重试后转 `PAUSED`。
两者的共同点是——**一个瞬态条件被升级为永久失败**，只是失败点不同。

## 2. `checkpoint_rejected` 的来源（已定位到代码）

`common/src/main/scala/cn/xuyinyin/magic/cdc/journal/BootstrapJournal.scala`（`update` 的尾部）：

```scala
ref.ask[BootstrapJournal.Result](r => BootstrapJournal.Write(s.revision, n, r)).flatMap { x =>
  if (x.accepted) Future.successful(x.state)
  else if (x.state.revision != s.revision && left > 0) loop(left - 1)
  else Future.failed(new CdcExecutionException(
    ExecutionFailure("checkpoint_rejected", "bootstrap-journal"), ...))
}
```

语义是：以读到的 `revision` 提交写入，被拒后重新读再试，**共 9 次**（`loop(8)`）。
9 次全部被拒 → 抛 `checkpoint_rejected` → `handleRunFailure` 把表置为 `PAUSED`。

所以现象等价于：**该表的 journal 在冷启动窗口内被另一个写入者持续抢占**，而这两个写入者都不是"错误"，
都是合法路径。候选是 bootstrap 的相位推进与流式尾图的进度写入——两者都会对同一个 journal 提交新 revision。
未做进一步的确证实验，因此这里只写"候选"，不写"根因"。

## 3. 与我自己的改动的关系（必须自查）

我在本轮把 `isEligibleToWake` 改成「worker 同时参考实时观测到的 capture 就绪状态」，
并在 capture 侧移除了排队闸门。效果是**更多 `QUEUED` 任务会更早被唤醒**。如果尾图在 bootstrap 尚未接管时
就已经开始写 journal，那么"更早唤醒"会把两个写入者的重叠窗口拉长。

这条怀疑没有被证实，也**没有反向证据**；但因为它是我本轮引入的，必须先列出来，不能默认它无关。

## 4. 为什么停下来而不是继续测

- 动态加表这一项的核心指标是「加第六张表时，前五张的写入有没有断」。前五张本身起不来，这个指标没有意义。
- 万级冷表驻留同理：如果单表冷启动就不稳，10,000 张的结论只会被这个缺陷污染。
- 继续跑只会产出"看起来像架构结论、实际是缺陷"的数字，这正是本轮明确要避免的。

## 5. 复现

```bash
# 单表冷启动（重复多次，观察是否出现 PAUSED/checkpoint_rejected）
python3 support/benchmark/live/p9_4_dynamic_add.py --arm pekko --rep 1 --out /tmp/x.json
python3 support/benchmark/live/p9_phases.py dyn_h     # 打印每张表的最新相位与 failureCode
```

## 6. 下一步（明确、可执行）

1. **确证写入者**：给 `BootstrapJournal` 的 `Write` 拒绝路径加计数与来源标记（相位推进 / 尾图进度），
   跑 20 次单表冷启动，看拒绝来自哪里。这是纯观测改动，不改语义。
2. **按证据修**：若是 bootstrap 与尾图的窗口重叠，正确做法是让尾图在 bootstrap 进入 `STREAMING`
   之前不写 journal 进度（闸门在相位上，而不是在唤醒时机上），而不是继续放大 journal 重试次数。
3. **补回被阻断的两项对照**：动态加表、万级冷表驻留。两项都已写好脚本，只等这个缺陷闭合。
