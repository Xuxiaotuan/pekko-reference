# Apache Pekko 原理与架构精讲（五）：Pekko Cluster 内核原理——Gossip 协议、成员状态机、Phi Accrual 与 SBR 防脑裂

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

绝大多数分布式框架都需要外挂 ZooKeeper 或 etcd 来管集群成员列表；**Apache Pekko Cluster** 则选择了类似 Amazon Dynamo / Cassandra 的 **去中心化 P2P 架构**——所有节点平等，通过 Gossip 传播成员视图、通过自适应统计学检测故障、通过 Split Brain Resolver（SBR）裁决网络分区。

如果没搞懂这一层的底层原理，上线后遇到一次网络抖动或 K8s 节点滚动升级就可能踩出“集群永不收敛”或“双脑裂”的严重事故。这一篇把 Pekko Cluster 最核心的四套算法机制一次性讲透。

---

## 1 Gossip 协议与向量时钟（Vector Clock）：集群如何达成共识？

Pekko Cluster 里**没有全局主节点（Master）**。每个节点每隔约 `1 s` 随机挑选一个对等节点（偏好尚未同步的节点）交换彼此眼中的集群状态快照（`Gossip`）：

1. **向量时钟偏序比较（Vector Clock）**：每次有成员状态变更，修改节点的逻辑时钟递增。收到对方 Gossip 时：
   - 若我的时钟严格领先对方 → 忽略对方旧视图；
   - 若对方严格领先我 → 直接采纳对方新视图；
   - 若双方并发修改（互不包含）→ 执行确定性 **CRDT 合并（Merge）**，将两边合法的状态跃迁无损合一！
2. **Gossip 收敛（Convergence）与 Leader 职责**：
   - 当集群里所有被视为 `Reachable`（可达）的节点都看到了**同一份最新 Gossip 版本**时，称为达成 **Convergence（收敛）**；
   - 注意：Pekko Cluster 里的 **Leader 并不是选出来的新王**，它只是一个**纯确定性计算结果**——所有节点只需把自己手里的成员列表按地址排序，**排在第一位的 `Up` 节点就是 Leader**！
   - Leader 唯一特权是推进成员状态转换（如把 `Joining` 变成 `Up`，把 `Leaving` 变成 `Exiting`）。**一旦集群里存在任意一个 `Unreachable` 不可达节点，Gossip 无法全员收敛，Leader 就会立刻冻结一切成员变更（新节点加不进来、老节点退不出去、分片也不能迁）——直到该节点恢复可达或被 `Down` 移出集群！**

---

## 2 成员完整生命周期状态机

一个节点从启动加入到最终退出集群，严格沿着单调不可逆的状态机演进：

```mermaid
stateDiagram-v2
    [*] --> Joining: 发起 Join (ClusterBootstrap / Seed)
    Joining --> WeaklyUp: 网络有不可达节点时允许弱加入 (可选)
    Joining --> Up: Gossip 收敛, Leader 批准上线
    WeaklyUp --> Up: 集群恢复收敛
    Up --> Leaving: 收到优雅关闭信号 (CoordinatedShutdown)
    Leaving --> Exiting: Leader 通知分片/单例迁移完成
    Exiting --> Removed: 优雅退出完成, 移出成员表
    Up --> Down: 宕机/脑裂被 SBR 裁决 Down
    Leaving --> Down: 退出途中失联被 Down
    Down --> Removed: 彻底摘除并打入 Quarantine 黑名单
    Removed --> [*]
```

- **优雅停机（`CoordinatedShutdown`）**：在 K8s 里收到 `SIGTERM` 时，Pekko 会自动依次执行：① 停止接收外部 HTTP/流量 → ② 通知 Cluster 自己进入 `Leaving` → ③ 优雅迁移本机托管的所有 Sharding 实体与 Singleton → ④ 进入 `Exiting → Removed` → ⑤ 停止 `ActorSystem`。**千万不要在生产用 `kill -9` 代替 `SIGTERM` 做日常发布！**

---

## 3 Phi Accrual Failure Detector：为什么固定超时判死会误杀？

传统心跳检测通常设一个死阈值：“超过 5 秒没收到心跳就判死”。在真实云环境与 JVM 里这非常脆弱：设短了（3 秒），一次 3.5 秒的 Young/Mixed GC 或网卡微抖就把活节点误杀；设长了（30 秒），真宕机半分钟才发现。

Pekko 采用 Hayashibara 提出的 **Phi Accrual（$\Phi$ 累积）故障检测器**：它不输出生硬的 `true / false`，而是根据过去一段时间（默认最近 1,000 次）**实际观测到的心跳到达间隔分布（均值 $\mu$ 与标准差 $\sigma$）**，实时计算一个连续的“怀疑度指数” $\Phi$：

$$\Phi(t_{\text{now}}) = -\log_{10}\big(P_{\text{later}}(t_{\text{now}} - t_{\text{last}})\big)$$

- **直觉含义**：$\Phi = 1$ 代表此时判对方死亡的误判概率约为 $10\%$；$\Phi = 3$ 代表误判率约 $0.1\%$；默认阈值 `threshold = 8.0`（K8s/公有云环境建议调至 **`10.0 ~ 12.0`**）！
- **自适应威力**：如果网络平时非常稳（方差极小），节点突然失联几秒内 $\Phi$ 就会迅速飙过阈值快速检出；如果网络本身存在轻微规律抖动，$\sigma$ 自动变大，系统自动放宽容忍窗口大幅降低误判！
- 关键配置项：
  ```hocon
  pekko.cluster.failure-detector {
    heartbeat-interval = 1 s
    threshold = 10.0                    # 云/K8s 环境推荐 10~12，避免 GC 误判
    acceptable-heartbeat-pause = 5 s    # 允许的最大 GC 停顿缓冲窗口
  }
  ```

---

## 4 Split Brain Resolver（SBR）：生产集群绝不可省略的防脑裂保险丝

假设你的 5 节点集群突然因为交换机故障被劈成了两半：**左侧 3 个节点 `{A, B, C}`**，**右侧 2 个节点 `{D, E}`**。两边各自都还活着，只是互相收不到心跳：
- 左侧看到 `{D, E}` 是 `Unreachable`；
- 右侧看到 `{A, B, C}` 是 `Unreachable`。

**如果不配置 SBR（Split Brain Resolver）**：两边都会无限卡死在“等待对方恢复”的状态，无法扩容、无法迁移分片；而如果错误地开启了早年废弃的 `auto-down`，左右两边会**各自把对方判死**，演变成**两个独立的活跃集群（脑裂！）**——同一张表的 `TableActor` 或同一个 `ClusterSingleton` 会在左右两边同时运行，把数据库彻底写花！

Apache Pekko **开源免费内置了工业级 Split Brain Resolver**（以前在 Akka 里可是昂贵的商业付费模块！），只需在配置中启用并选对策略：

```hocon
pekko.cluster {
  downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
  split-brain-resolver {
    active-strategy = keep-majority
    stable-after = 20s # 网络分区稳定持续 20s 后再裁决，避免瞬时网络闪断误杀
  }
}
```

### SBR 五大裁决策略对比与选型指南

| 策略名称 | 裁决规则 | 适用拓扑 | 注意事项 |
| --- | --- | --- | --- |
| **`keep-majority`（最常用）** | 存活可达节点数 **严格超过一半（`> N/2`）** 的那一侧存活，少数派主动自杀；平分（如 2 vs 2）时含地址排序最小节点的一侧胜出 | **奇数节点集群（3 / 5 / 7 节点）**及通用 K8s 弹性部署 | 最简单、无外部依赖，绝大多数业务首选 |
| **`static-quorum`** | 仅当可达节点数 `>= quorum-size`（固定配置，如 `>= 3`）才存活，否则整侧自杀 | 固定规模不常扩缩容的核心集群 | **切忌与 K8s HPA 混用**：缩容后总节点数低于 `quorum-size` 会导致全军覆没 |
| **`keep-oldest`** | 包含集群最老节点（Oldest Member）的一侧存活 | 强依赖 `ClusterSingleton`（总跑在最老节点上）的小集群 | 建议配 `down-if-alone = on`，防止最老节点单独被隔离后把其余 9 个节点全杀了 |
| **`lease-majority`** | 多数派先尝试去外部存储（如 **Kubernetes Lease API**）抢占分布式租约，抢到才活 | **金融级强防脑裂**（尤其偶数节点如 2 节点 K8s 集群！） | 引入 K8s Lease 作为第三方仲裁，连对称 2 节点也能 100% 防脑裂 |
| **`keep-referee`** | 能连通指定仲裁节点地址的一侧存活 | 特殊机房双活架构 | 仲裁节点本身成为单点，现多已被 `lease-majority` 取代 |

---

## 5 实战提醒：多角色集群下的 SBR 与 K8s 滚动更新

1. **按角色限定 SBR 范围（`role`）**：如果你像 `pekko-reference` 一样区分 `role=capture` 和 `role=worker`，可以决定 SBR 是按全集群节点数还是按某个核心角色来算多数派；
2. **双节点 `podAntiAffinity` 滚动更新守则**：当集群只有 2 个物理节点且配置了强制反亲和性时，K8s Deployment 必须设 `rollingUpdate: { maxUnavailable: 1, maxSurge: 0 }`（否则新 Pod 永远调度不出去导致发布死锁）；同时配合 K8s `terminationGracePeriodSeconds: 60` 给足 `CoordinatedShutdown` 优雅移交时间。

---

## 小结

Pekko Cluster 用 **Gossip + 向量时钟** 去除了外部协调器单点，用 **Phi Accrual** 优雅兼容了云网络与 JVM GC 抖动，用 **内置免费的 SBR** 牢牢锁死了脑裂风险。

站在稳固的 Cluster 基座之上，下一篇我们来学习构建大规模分布式有状态系统的四大王牌原语——**Cluster Sharding、Cluster Singleton、ShardedDaemonProcess 与 Distributed Data (CRDT)**——见[第六篇：集群高级模式](06-cluster-sharding-singleton-and-crdt.md)。
