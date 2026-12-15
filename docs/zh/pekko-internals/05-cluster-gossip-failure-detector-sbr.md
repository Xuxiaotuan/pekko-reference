# Apache Pekko 原理与架构精讲（五）：Pekko Cluster 内核原理——Gossip 协议、成员状态机、Phi Accrual 与 SBR 防脑裂

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

绝大多数分布式中间件（Kafka 早期版本、HBase、Flink HA、Kubernetes 本身）都需要外挂一套强一致协调组件（ZooKeeper 或 etcd）来保管集群成员列表与选主租约。**Apache Pekko Cluster** 则选择了类似 Amazon Dynamo / Apache Cassandra 的**去中心化 P2P 架构**——所有节点地位平等，没有任何外部协调器单点，纯粹依靠节点间的 Gossip 协议同步成员视图、依靠自适应统计学检测故障、依靠内置的 Split Brain Resolver（SBR）裁决网络分区。

这种无外部依赖的极简部署极具魅力，但代价是**底层分布式算法的细节不再被 ZooKeeper 遮盖**。如果团队没有吃透这层内核，上线后极易遭遇三类典型事故：
1. **集群永不收敛**：某台边缘节点失联了，结果整个集群卡死——新扩容的 Pod 永远停在 `Joining` 上不了线，想下线的旧节点也退不出去；
2. **GC 停顿引发连环误杀**：业务高峰期某个节点触发了 4 秒的 Full GC，结果刚缓过来就被邻居判定死亡、踢出集群并隔离，进而把流量全部打到剩余节点引发雪崩；
3. **机房网络分区造成脑裂双写**：交换机短时割裂把 6 节点集群劈成两半，两边各自以为对方全挂了，同时拉起 `Cluster Singleton` 和同一批 `Cluster Sharding` 实体往数据库并发写入，导致状态永久腐化。

这一篇我们把 Pekko Cluster 最核心的四套分布式算法——**Gossip 与向量时钟、成员 6 态状态机、$\phi$ 累积故障检测器（Phi Accrual）以及 SBR 防脑裂裁决器**——结合数学推导与 K8s 生产落地配置一次性讲透。

---

## 1 无中心 P2P 集群与 Gossip 协议的数学基础

Pekko Cluster 内部没有中心化 Master，每个节点都在本地运行着一个核心守护 Actor（`ClusterCoreDaemon`），持有一份不可变的集群全景状态对象 **`Gossip`**。

### 1.1 拆解 `Gossip` 核心数据结构

从 Apache Pekko 1.1 源码视角看，在集群节点间不断流转合并的 `Gossip` 对象由四个核心不可变字段构成：

```scala
// 对应 org.apache.pekko.cluster.Gossip 核心结构（概念简化版）
final case class Gossip(
    members: SortedSet[Member],                 // 按 UniqueAddress 字典序排列的所有集群成员
    overview: GossipOverview,                   // 全局观测视图：谁看过当前版本 + 谁认为谁不可达
    version: VectorClock,                       // 逻辑向量时钟，用于判断两份 Gossip 的因果偏序
    tombstones: Map[UniqueAddress, Long]        // 已移除成员的墓碑时间戳，防历史消息“借尸还魂”
)

final case class GossipOverview(
    seen: Set[UniqueAddress],                   // 已经见过并同步了当前 version 的节点集合
    reachability: Reachability                  // 二维稀疏观测矩阵：(Observer -> Subject -> Status/Version)
)
```

这四个字段严丝合缝地撑起了整个无中心成员管理协议：
- **`members`**：每个 `Member` 包含 `uniqueAddress: UniqueAddress(address, longUid)`、`upNumber: Int`（严格递增的上线序号，用来判断谁是“最老节点”）、`status: MemberStatus` 以及 `roles: Set[String]`。
- **`overview.seen`**：只要有任意节点修改了 `Gossip`（递增了 `version`），`seen` 集合会被立刻清空并重置为仅包含修改者自己；随后每当一个新节点同步了这份最新版本，就会把自己追加进 `seen` 集合。
- **`overview.reachability`**：它不是一个全局统一的布尔值，而是一张**按观测者分片的矩阵**——节点 A 标记节点 C 为 `Unreachable` 时，只更新“A 的行记录”并递增 A 自己的本地观测序号，绝不覆盖节点 B 对 C 的观测判断。这样不同节点的独立心跳结论可以无冲突地并行合并！
- **`version: VectorClock`**：一个映射 `Map[VectorClock.Node, Long]`，每当节点 $i$ 对 `Gossip` 做出变更（如批准某成员从 `Joining` 变成 `Up`），节点 $i$ 将自己的时钟分量 $V[i] \leftarrow V[i] + 1$。

### 1.2 向量时钟偏序比较与 CRDT 并发合并

给定两份分别来自本地和远端的向量时钟 $V_A$ 与 $V_B$，它们的偏序比较结果只有四种可能：

1. **`Same`**（$V_A = V_B$）：对所有节点 $k$，均有 $V_A[k] = V_B[k]$。说明双方视图完全一致，直接合并各自的 `seen` 集合即可。
2. **`Before`**（$V_A < V_B$）：对所有节点 $k$ 满足 $V_A[k] \le V_B[k]$，且至少存在一个节点 $m$ 满足 $V_A[m] < V_B[m]$。说明远端严格领先本地，本地直接采纳远端 `Gossip` 并将自己加入 `seen`。
3. **`After`**（$V_A > V_B$）：本地严格领先远端，忽略对方的旧视图（反向把自己的新视图推给对方）。
4. **`Concurrent`**（$V_A \parallel V_B$）：存在 $k_1$ 使 $V_A[k_1] > V_B[k_1]$，同时存在 $k_2$ 使 $V_A[k_2] < V_B[k_2]$。说明两个节点在未同步前**并发修改了集群状态**！

发生 `Concurrent` 冲突时，Pekko 不需要回滚，也不需要锁，而是直接对两份 `Gossip` 执行**确定性 CRDT 合并（`Gossip.merge`）**：
- **`members` 合并**：对同一个 `UniqueAddress`，按成员状态的**单调偏序格**取更靠后的状态（例如一边是 `Joining`、一边已是 `Up`，合并后必然是 `Up`；一边是 `Up`、一边已被标为 `Down`，合并后必然是 `Down`）；
- **`reachability` 合并**：按观测者维度合并，同一观测者对同一目标的观测记录取本地单调版本号更高者；
- **`version` 合并**：对每个节点分量取最大值 $V_{\text{merged}}[k] = \max(V_A[k], V_B[k])$；
- **`seen` 重置**：因为生成了一份全新合并版本，重置 `seen = Set(selfUniqueAddress)`，触发新一轮全网扩散直至所有人重新收敛。

> **传播效率与带宽优化**：每个节点默认每隔 `gossip-interval = 1s` 选择一个随机对等节点同步状态。但 Pekko 并非盲目纯随机：它以 `gossip-different-view-probability = 0.8`（80% 概率）优先挑选**尚未出现在本地 `seen` 集合中**的节点，从而将 $N$ 节点集群的收敛轮次稳定压缩在 $O(\log N)$ 级别（100 节点集群通常仅需数秒即可全网收敛）。同时，节点间默认先交换体积极小的 `GossipStatus`（仅含 `VectorClock` 摘要），只有发现版本不一致时才在 Artery `control` 通道传输完整的 `GossipEnvelope`。

### 1.3 纯确定性 Leader 与收敛（Convergence）铁律

这是学习 Pekko Cluster 时最容易产生误解的核心概念：**Pekko Cluster 里的 Leader 既不是通过 Raft/Paxos 投票选出来的，也不是什么需要争抢租约的“主节点”！**

Pekko Cluster 的 Leader 纯粹是一个**基于已收敛 `Gossip` 状态的确定性计算函数**：
- 每个节点拿到本地 `Gossip` 后，只需对 `members` 按地址字典序排序，筛选出状态为 `Up`（若无则退化到 `Joining`/`WeaklyUp`）且可达的第一个成员，它就是全局 Leader（同时每个 `role` 也可以按同样规则算出各自的 Role Leader）。
- 因为一旦集群达成收敛，所有节点手里的 `Gossip` 完全一模一样，所以**无需任何一轮选主通信，全集群每个节点都会在同一时刻算出完全相同的 Leader！**

那么，**收敛（Convergence）** 的精确判定条件是什么？
对于节点集合中的所有活跃成员，必须**同时满足**以下两条：
1. **全员可见**：所有 `Up`、`Leaving`、`Exiting` 成员的 `UniqueAddress` 都已出现在 `overview.seen` 集合中（证明所有人都拿到了同一份最新 `Gossip` 版本）；
2. **零不可达记录**：在 `overview.reachability` 矩阵中，**不存在任何一条指向 `Up`/`Leaving`/`Exiting` 成员的 `Unreachable` 观测记录**！

**这就彻底解释了开篇第一桩生产悬案“集群永不收敛”的根源**：
Leader 的核心职责是推进集群成员状态机跃迁（把 `Joining` 变成 `Up`，把 `Leaving` 变成 `Exiting`）。为了保证状态变更在所有存活节点之间的一致性，**只要集群里哪怕只有 1 个节点被标记为 `Unreachable`，收敛条件立即失效，Leader 会立刻暂停一切常规成员状态跃迁！** 此时：
- 新启动的节点会一直卡在 `Joining`（或弱加入的 `WeaklyUp`），无法晋升为 `Up`；
- 准备优雅下线的节点会卡在 `Leaving`，无法进入 `Exiting`；
- Cluster Sharding 也会暂停自动分片再均衡（Rebalancing），避免在网络不明朗时把分片来回乱迁。

打破冻结只有两条出路：要么那个失联节点恢复心跳重回 `Reachable`；要么由人工或 **Split Brain Resolver（SBR）** 将其果断裁决为 **`Down`** 并移出成员表！

---

## 2 成员 6 态完整生命周期状态机与 `WeaklyUp` 权衡

一个节点从启动接入集群，到正常服役，再到优雅退场或异常被踢，严格遵循单调不可逆的状态机演进（绝不会从 `Up` 退回 `Joining`，也绝不会从 `Down` 复活回 `Up`）：

```mermaid
stateDiagram-v2
    [*] --> Joining: 发起 Join (Cluster Bootstrap / Seed)
    Joining --> WeaklyUp: 存在不可达节点无法收敛<br/>(等待 weakly-up-after = 7s 后允许弱加入)
    Joining --> Up: Gossip 收敛, Leader 批准上线
    WeaklyUp --> Up: 不可达节点恢复或被 Down, 集群重新收敛
    Up --> Leaving: 收到优雅离开指令 (CoordinatedShutdown)
    WeaklyUp --> Leaving: 弱加入状态下收到离开指令
    Leaving --> Exiting: Gossip 收敛, Leader 批准退出<br/>(触发 Sharding / Singleton 优雅移交)
    Exiting --> Removed: 各节点确认退出完成, 写入 Tombstone 并移除
    Joining --> Down: 启动期失联被裁决 Down
    WeaklyUp --> Down: 失联被裁决 Down
    Up --> Down: 宕机 / 脑裂被 SBR 裁决 Down
    Leaving --> Down: 优雅下线中途崩溃被裁决 Down
    Exiting --> Down: 退出中途失联被裁决 Down
    Down --> Removed: Leader 移除并触发 Artery Quarantine
    Removed --> [*]
```

### 2.1 六大常规状态与 `Down` 的精确语义

| 成员状态 | 触发者 | 核心物理含义与集群行为 |
| --- | --- | --- |
| **`Joining`** | 加入节点自身 / Seed | 节点已完成握手并进入 `Gossip.members`，但尚未获得 Leader 批准；此时不参与 Sharding 分片承载与 Singleton 选举。 |
| **`WeaklyUp`** | Leader（非收敛特例） | 当集群存在 `Unreachable` 节点导致无法收敛时，经过 `allow-weakly-up-members` 延迟（默认 `7s`）后，允许新节点先进入 `WeaklyUp` 开始接收无状态路由流量。 |
| **`Up`** | Leader（需收敛） | 正式服役态。获得单调递增的 `upNumber`；全面参与 Cluster Sharding、Cluster Singleton、DData 多数派读写以及 SBR 投票计数。 |
| **`Leaving`** | 节点自身 / 运维 API | 节点宣告准备优雅离开（例如 K8s 发送 `SIGTERM` 触发 `CoordinatedShutdown`），不再接受新分配的 Sharding 分片。 |
| **`Exiting`** | Leader（需收敛） | Leader 批准离开，全集群收到通知：Sharding Region 主动将本地所有分片迁移至其他 `Up` 节点，Singleton 准备交接。 |
| **`Removed`** | Leader | 节点彻底从 `Gossip.members` 剔除并写入 `tombstones`（保留周期由 `prune-gossip-tombstones-after` 控制），底层 Artery 释放或隔离连接。 |
| **`Down`** | **SBR / 管理员** | **不可逆的“死亡判决”**。一旦某个成员被标记为 `Down`，它立刻不再阻塞 Gossip 收敛，Leader 将其迅速转为 `Removed`，所有对端节点将它的旧 `UID` 永久打入 **Quarantine**。 |

### 2.2 深入理解 `WeaklyUp` 的利与弊

`pekko.cluster.allow-weakly-up-members = on`（Pekko 1.x 默认开启）是一把双刃剑：
- **核心收益**：设想 10 节点集群在滚动发布或某节点宕机但 SBR 尚未到 `stable-after` 裁决窗口的 20 秒内，恰好有 2 个新扩容 Pod 启动。如果没有 `WeaklyUp`，新 Pod 会彻底卡在 `Joining` 无法处理任何请求；有了 `WeaklyUp`，无状态 API 网关和 `GroupRouter` 可以立刻把流量导入新节点缓解压力。
- **严格边界与风险**：由于此时集群尚未收敛，可能正处于网络分区之中，因此 **Pekko Cluster 严格禁止把 `Cluster Singleton` 或 `Cluster Sharding` 的权威写入权分配给处于 `WeaklyUp` 的节点**，且 **`WeaklyUp` 节点不计入 SBR 的多数派基数**！如果你的业务 Actor 监听了 `MemberUp` 事件才初始化本地资源，需明确区分 `MemberWeaklyUp` 与 `MemberUp` 的语义边界。

下面是 Pekko Typed 中订阅集群成员事件与可达性变化的生产级监听器写法：

```scala
package cn.xuyinyin.magic.cluster

import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.ClusterEvent._
import org.apache.pekko.cluster.typed.{Cluster, Subscribe}

object ClusterMembershipObserver {

  sealed trait Event
  private final case class MemberChange(event: MemberEvent)               extends Event
  private final case class ReachabilityChange(event: ReachabilityEvent)   extends Event

  def apply(): Behavior[Event] = Behaviors.setup { ctx =>
    val cluster = Cluster(ctx.system)

    // 分别订阅成员生命周期事件与 Phi Accrual 可达性变更事件
    val memberAdapter       = ctx.messageAdapter[MemberEvent](MemberChange.apply)
    val reachabilityAdapter = ctx.messageAdapter[ReachabilityEvent](ReachabilityChange.apply)

    cluster.subscriptions ! Subscribe(memberAdapter, classOf[MemberEvent])
    cluster.subscriptions ! Subscribe(reachabilityAdapter, classOf[ReachabilityEvent])

    Behaviors.receiveMessage {
      case MemberChange(MemberUp(member)) =>
        ctx.log.info("Member is UP: {} (roles={}, upNumber={})", member.address, member.roles, member.upNumber)
        Behaviors.same

      case MemberChange(MemberWeaklyUp(member)) =>
        ctx.log.warn("Member entered WEAKLY_UP during non-convergence: {}", member.address)
        Behaviors.same

      case MemberChange(MemberRemoved(member, previousStatus)) =>
        ctx.log.warn("Member REMOVED: {} (previousStatus={})", member.address, previousStatus)
        Behaviors.same

      case ReachabilityChange(UnreachableMember(member)) =>
        ctx.log.error("ALERT: Member marked UNREACHABLE by Phi Accrual: {}", member.address)
        Behaviors.same

      case ReachabilityChange(ReachableMember(member)) =>
        ctx.log.info("RECOVERED: Member is REACHABLE again: {}", member.address)
        Behaviors.same

      case _ =>
        Behaviors.same
    }
  }
}
```

---

## 3 Phi Accrual Failure Detector（$\phi$ 累积故障检测器）：数学推导与生产调参

分布式系统里最棘手的问题之一就是 FLP 不可能定理在工程上的直观体现：**在异步网络中，你永远无法 100% 区分“对端节点彻底宕机了”还是“对端仅仅是网卡拥塞或正在做 3 秒的 Full GC”**。

传统的故障检测器采用**固定超时二值模型**（例如“超过 5 秒没收到心跳就判死刑”），这种模型在云原生和 JVM 环境下注定进退两难：
- 阈值设太短（如 `3s`）：云主机宿主机 CPU 抖动或一次稍长的 G1 Evacuation Pause 就会触发大量误杀；
- 阈值设太长（如 `30s`）：真发生宕机时故障转移极其迟钝，SLA 直接崩溃。

Apache Pekko 采用了 Hayashibara 等人在 2004 年论文《*The $\varphi$ Accrual Failure Detector*》中提出的**自适应概率故障检测算法**。它不再输出生硬的 `true / false`，而是输出一个随静默时间连续单调增长的**怀疑度实数 $\phi$（Suspicion Level）**，并结合历史心跳分布动态适配当前网络质量。

### 3.1 数学模型与核心公式推导

对于任意一对互相监控的节点，接收端维护一个固定长度的滑动采样历史窗口（`max-sample-size`，默认 `1000`），记录最近 $n$ 次连续心跳的到达时间间隔：

$$H = \{\Delta t_1,\; \Delta t_2,\; \dots,\; \Delta t_n\}, \qquad \Delta t_i = T_i - T_{i-1}$$

基于当前采样窗口 $H$，在线增量计算样本均值 $\mu$ 与样本方差 $\sigma_{\text{sample}}^2$：

$$\mu = \frac{1}{n} \sum_{i=1}^{n} \Delta t_i, \qquad \sigma_{\text{sample}} = \sqrt{\frac{1}{n} \sum_{i=1}^{n} (\Delta t_i - \mu)^2}$$

为了避免在局域网极其平稳时 $\sigma_{\text{sample}}$ 趋近于 0（导致极小波动就放大成无限大的标准差倍数），Pekko 引入了最小标准差下限保护：

$$\sigma = \max\big(\sigma_{\text{sample}},\; \text{min-std-deviation}\big)$$

假设下一次心跳到达间隔服从正态分布 $\mathcal{N}(\mu, \sigma^2)$。设上一次收到心跳的时刻为 $T_{\text{last}}$，当前时刻为 $t_{\text{now}}$，引入**可接受心跳停顿宽限期** $p = \text{acceptable-heartbeat-pause}$ 后，Pekko 在实际计算中将均值偏移为 $\mu_{\text{eff}} = \mu + p$（等价于将静默时间中不超过 $p$ 的 STW GC 停顿安全吸收掉）。令当前静默时长 $\Delta t = t_{\text{now}} - T_{\text{last}}$，则“**在 $\Delta t$ 之后仍然能收到本次心跳**”的概率（即正态分布右尾概率）为：

$$P_{\text{later}}(\Delta t) = 1 - F(\Delta t) = \frac{1}{\sigma \sqrt{2\pi}} \int_{\Delta t}^{+\infty} \exp\left(-\frac{(x - \mu_{\text{eff}})^2}{2\sigma^2}\right) dx$$

其中 $F(\Delta t)$ 为分布的累积分布函数（CDF）。在 Apache Pekko 的工程实现中，为避免高成本的误差函数 `erf` 计算，采用经过精校的对称逻辑函数（Logistic Approximation）快速逼近标准正态 CDF（记标准化偏离度 $y = \frac{\Delta t - \mu_{\text{eff}}}{\sigma}$）：

$$e = \exp\big(-y \cdot (1.5976 + 0.070566 \cdot y^2)\big), \qquad P_{\text{later}}(\Delta t) \approx \begin{cases} \dfrac{1}{1 + e^{-1}} & (y > 0) \\[6pt] 1 - \dfrac{1}{1 + e} & (y \le 0) \end{cases}$$

最后，对右尾概率取以 10 为底的负对数，即得到大名鼎鼎的 **$\phi$ 怀疑度值**：

$$\phi(t_{\text{now}}) = -\log_{10}\big(P_{\text{later}}(t_{\text{now}} - T_{\text{last}})\big) = -\log_{10}\big(1 - F(t_{\text{now}} - T_{\text{last}})\big)$$

$\phi$ 值的概率直观含义一目了然：

| $\phi$ 阈值 | 误判概率 $P_{\text{later}} = 10^{-\phi}$ | 物理直觉（假定历史分布平稳） |
| :---: | :---: | --- |
| **`1.0`** | $10\%$（$10^{-1}$） | 约 10 次心跳抖动就可能误判 1 次（过于敏感） |
| **`3.0`** | $0.1\%$（$10^{-3}$） | 约千分之一误判率 |
| **`8.0`**（Pekko 默认） | $10^{-8}$ | 在稳定物理机内网下，几乎不可能误判 |
| **`10.0 ~ 12.0`**（云环境推荐） | $10^{-10} \sim 10^{-12}$ | **AWS / GCP / K8s 虚拟化网络与大内存 JVM 生产首选** |

当计算出的 $\phi(t_{\text{now}}) > \text{threshold}$ 时，本节点立即在本地 `GossipOverview.reachability` 中将对端标记为 `Unreachable` 并通过 Gossip 扩散；一旦稍后重新收到对端心跳，立刻恢复为 `Reachable`！

### 3.2 四大核心参数调优指南（如何彻底消灭 GC 误杀？）

理解了上面的公式，每一个调优参数的物理杠杆都变得透明无比：

1. **`heartbeat-interval`（默认 `1s`）**：心跳发送周期。一般保持 `1s` 即可；调得过小会增加无谓的系统调用，调得过大会拉长真实故障的发现时间。
2. **`threshold`（默认 `8.0`）**：判定 `Unreachable` 的 $\phi$ 红线。在 **Kubernetes / 公有云虚拟网络** 中，底层宿主机偶尔出现几百毫秒的虚拟交换机抖动，官方强烈建议将其上调至 **`10.0 ~ 12.0`**。
3. **`acceptable-heartbeat-pause`（默认 `3s`）**：**防止 JVM GC 误杀的第一神技！**
   从上面的 $\mu_{\text{eff}} = \mu + p$ 可以看出，如果把它设为 `5s`（大堆内存集群甚至可设为 `8s ~ 10s`），相当于直接给每个节点发放了一张“5 秒合法暂停免死金牌”——只要对端的 Full GC 停顿或容器 CPU Throttling 在 5 秒内结束，$\phi$ 值根本不会飙升！
   > **粗略估算真实宕机发现耗时**：$\text{检测时间} \approx \text{acceptable-heartbeat-pause} + \text{约 } 2 \sim 3 \text{ 秒}$（取决于 $\sigma$ 与 `threshold`）。例如 `pause = 5s, threshold = 12.0` 时，真实进程崩溃大约在 **7~9 秒** 内被准确标为 `Unreachable`。
4. **`min-std-deviation`（默认 `100ms`）**：防止“网络太稳反被坑”。在极低延迟同机柜千兆/万兆内网中，连续 1000 次心跳间隔可能都是 `1000ms ± 0.5ms`，若没有下限保护，$\sigma_{\text{sample}} \approx 0.5\text{ms}$；此时哪怕出现一次区区 `15ms` 的网卡微抖动，标准化偏离度 $y = 15 / 0.5 = 30$，$\phi$ 瞬间突破 `100` 引发误报！保持 `min-std-deviation = 100ms ~ 200ms` 即可彻底封堵该漏洞。

### 3.3 心跳环（Heartbeat Ring）拓扑：如何把 $O(N^2)$ 心跳风暴压成 $O(N)$？

如果一个集群有 200 台节点，且每台节点每秒向其他 199 台全网两两发心跳，每秒仅心跳包就会产生 $200 \times 199 \approx 40,000$ 次收发，随着规模扩大呈 $O(N^2)$ 爆炸。

Pekko Cluster 用一个优雅的**有序逻辑心跳环（Heartbeat Ring）**彻底根除了这个问题：
- 将集群内所有成员按 `UniqueAddress` 排序并首尾相连成一个逻辑圆环；
- 每个节点只负责监控环上紧随其后的 **`monitored-by-nr-of-members`（默认 `5`）** 个邻居（反之，每个节点也同时被环上排在它前面的 5 个邻居监控）；
- 这样无论集群扩容到 100 台还是 500 台，**每台节点每秒永远只发 5 个心跳请求、回 5 个心跳响应**，全网总心跳数严格维持在 **$5N = O(N)$**！
- 同时具备极强容错性：只要环上不是恰好连续 5 个相邻节点在同一毫秒同时掉电，任意节点的宕机都会被多个健康邻居交叉证实并通过 Gossip 瞬间通报全网。

```mermaid
flowchart LR
    N1(("Node 1<br/>10.0.0.1"))
    N2(("Node 2<br/>10.0.0.2"))
    N3(("Node 3<br/>10.0.0.3"))
    N4(("Node 4<br/>10.0.0.4"))
    N5(("Node 5<br/>10.0.0.5"))
    N6(("Node 6<br/>10.0.0.6"))

    N1 -->|HB| N2
    N1 -.->|HB| N3
    N2 -->|HB| N3
    N2 -.->|HB| N4
    N3 -->|HB| N4
    N3 -.->|HB| N5
    N4 -->|HB| N5
    N4 -.->|HB| N6
    N5 -->|HB| N6
    N5 -.->|HB| N1
    N6 -->|HB| N1
    N6 -.->|HB| N2
```
*(图示为 `monitored-by-nr-of-members = 2` 时的 6 节点心跳环示意；生产默认每节点监控环上后续 5 个邻居)*

---

## 4 Split Brain Resolver（SBR）防脑裂五大策略深度剖析

当网络分区真的发生——例如机房核心交换机光纤被挖断，把一个 5 节点集群割裂为 `{Node1, Node2, Node3}` 与 `{Node4, Node5}` 两个互不连通的孤岛——Phi Accrual 只是诚实地把对岸节点标为 `Unreachable`，集群随即冻结收敛。

此时必须有人做出**生死裁决（Downing）**：到底哪一边继续活下去接管全量业务，哪一边必须立刻自我了断（`Down Self` + `CoordinatedShutdown`）？

### 4.1 为什么绝不能“不配 SBR”或盲目自动踢人？

- **如果完全不配置自动 Downing**：集群永远卡在非收敛状态，新节点加不进来、宕机节点分片永不恢复，半夜 3 点必须人工介入手动执行 `pekko cluster down`。
- **为什么早期 Akka 废弃了天真的 `auto-down-unreachable-after`？** 因为简单的“谁失联超 10 秒我就把谁标 `Down`”在网络分区时是**对称盲杀**：左侧 3 节点把右侧 2 节点标 `Down` 并重新拉起所有分片与 Singleton；与此同时，右侧 2 节点也把左侧 3 节点标 `Down` 并同样拉起全部一模一样的分片与 Singleton！结果形成**双活脑裂（Split Brain）**——两个独立的 `ShardCoordinator` 在两边同时激活同一个 `order-99` 实体并发写同一张数据库表和同一个 Event Sourcing Journal，造成不可逆的数据腐化！

**Split Brain Resolver（SBR）** 曾在 Akka 商业版中作为高价收费插件，如今在 **Apache Pekko 中完全开源且原生内置**。SBR 的核心设计哲学极其严格：**网络分区两侧的节点在不通信的前提下，各自独立运行同一套确定性裁决算法，数学上保证最多只有一侧判定自己存活，另一侧必定主动自杀！**

### 4.2 `stable-after` 冷静期与抖动防护

SBR 并不会在看到第一个 `Unreachable` 事件的瞬间就举刀砍人，而是强制经过一个 **`stable-after`（默认 `20s`）冷静期**：
- 当拓扑中出现任何不可达节点时，SBR 启动一个 `20s` 倒计时；
- 在这 `20s` 期间，如果又有新节点变得不可达、或某节点恢复可达、或成员表发生变化，**计时器立刻归零重算**；
- 只有当集群观测视图连续稳定维持整整 `20s` 不再变化后，SBR 才执行一次性原子裁决（要么 `Down` 对端不可达成员，要么 `Down` 自己所在这一侧全部成员）；
- **极端抖动兜底（`down-all-when-unstable`）**：如果网络烂到持续剧烈翻滚、超过 `3/4 * stable-after` 以上始终无法稳定，SBR 甚至会选择保守地 `Down All` 触发全员平滑重启，宁可短暂不可用也绝不冒险数据损坏！

### 4.3 五大内置裁决策略的数学逻辑与死角深挖

#### 1. `keep-majority`（多数派策略——最经典、90% 场景默认首选）
- **裁决逻辑**：统计总成员数 $N$（`Up` + `Leaving` + `Exiting`，不含 `Joining`/`WeaklyUp`）与本侧可达成员数 $R$：
  - 若 $R > N / 2$：本侧为严格多数派，裁决对端全部 `Down`，本侧存活；
  - 若 $R < N / 2$：本侧为少数派，立刻裁决**本侧全部节点 `Down`（集体自杀）**；
  - **平票破平法则（当 $N$ 为偶数且 $R = N/2$ 时，例如 4 节点裂成 2 vs 2）**：两侧各自检查“全集群按地址字典序排在最前面的那个成员（Lowest Address）”是否在自己这一侧！在自己这一侧的存活，不在自己这一侧的集体自杀。由于最低地址节点在全集群唯一且必属于其中一侧，两侧虽互不通信却能 100% 得出互斥一致的唯一胜者！
- **致命死角**：如果在极短时间内连续发生两次重叠故障（例如 5 节点先挂 2 个变成 3 节点，还没收敛前又挂 1 个），或者大规模弹性扩缩容期间瞬间暴增超过一倍新节点，需注意多数派基数变化。

#### 2. `static-quorum`（静态法定人数策略）
- **裁决逻辑**：管理员在配置中写死一个绝对下限 `quorum-size = Q`（必须严格满足 $Q > \lfloor N_{\max}/2 \rfloor$，例如固定 5 节点集群设 `quorum-size = 3`）。只有满足可达节点数 $R \ge Q$ 的一侧存活，否则整侧自杀。
- **适用与禁区**：非常适合规模恒定不变的核心有状态底座（能防止连环缩容崩塌）；**但严禁与 Kubernetes HPA 动态扩缩容混用！** 一旦 HPA 把总节点数扩到超过 $2Q - 1$，分区两侧可能同时满足 $\ge Q$ 导致脑裂；而一旦缩容到低于 $Q$，发生任何微小波动都会全军覆没。

#### 3. `keep-oldest`（保留最老节点策略）
- **裁决逻辑**：永远保留包含集群“最老成员”（`upNumber` 最小，也正是 `Cluster Singleton` 默认寄宿的节点！）的那一侧，另一侧自杀。
- **必配防坑开关 `down-if-alone = on`**：设想 10 节点集群里恰好只有那 1 个最老节点自己的网线松了，形成 `1 vs 9` 分区。如果 `down-if-alone = off`，这 1 个孤立老节点居然会把健康运行的其余 9 个节点全判死刑！开启 `down-if-alone = on` 后，孤立的单个最老节点会主动自杀，保住其余 9 个节点（同时 9 节点侧安全迁移拉起新的 Singleton）。

#### 4. `lease-majority`（外部租约多数派——金融级/双节点集群终极方案！）
- **核心痛点**：常规 2 节点 K8s 集群（如生产高可用主备部署）在 `1 vs 1` 网络分区时，或者 3 节点发生**三角非对称分区**（A 与 B 通、B 与 C 通、但 A 与 C 断）时，纯 P2P 内存视图已无法仅靠本地推理区分真相。
- **裁决逻辑**：引入外部强一致分布式锁作为第三方仲裁者——在 K8s 上即 **Kubernetes Native Lease API（`coordination.k8s.io/v1` `Lease` 对象，底层由 etcd Raft 保障线性一致）**！
  - 发生分区后，少数派依然直接自杀；
  - 多数派（或偶数平票时的每一侧）必须先去向 K8s API Server 抢占同一把全局 `Lease` 锁；**只有成功抢到 Lease 的那一侧才允许存活，抢不到的那侧强制自杀！**
- **架构价值**：这相当于以极低成本（仅在脑裂裁决时读写一次 K8s Lease，平时零开销！）把 etcd 的 CP 强一致性借给了 Pekko Cluster，彻底终结 2 节点集群与非对称分区的脑裂死角。

#### 5. `keep-referee`（静态仲裁节点策略）
- 预设一个固定地址的仲裁节点（`address`），能连上仲裁节点的一侧存活。因为仲裁节点本身成了单点故障源，在云原生时代已基本被 `lease-majority` 取代。

### 4.4 五大 SBR 策略全景决策表

| 策略名称 | 核心裁决准则 | 容忍偶数节点平票 | 防范非对称分区 | 外部依赖 | 最佳生产适用场景 |
| --- | --- | :---: | :---: | :---: | --- |
| **`keep-majority`** | $R > N/2$（平票按最小地址破平） | 是 | 一般（依赖 `down-all` 兜底） | 无 | **3 / 5 / 7 奇数节点标准弹性集群（默认首选）** |
| **`static-quorum`** | $R \ge \text{quorum-size}$ | 仅当总节点 $< 2Q$ | 一般 | 无 | 规模固定不变的核心静态集群（忌 HPA） |
| **`keep-oldest`** | 最老节点所在侧存活（配 `down-if-alone = on`） | 是 | 一般 | 无 | 极度看重 `ClusterSingleton` 零迁移的小集群 |
| **`lease-majority`** | 多数派 + 抢占外部 K8s/DB 租约 | **完美支持（含 2 节点）** | **强（第三方线性仲裁）** | K8s API / DB | **金融级强防脑裂、2 节点双活 K8s 集群** |
| **`keep-referee`** | 能连通指定静态仲裁地址 | 是 | 弱（仲裁点为单点） | 固定仲裁节点 | 历史遗留双机房特殊拓扑（不推荐新项目） |

> **补充：什么是间接不可达（Indirectly Connected Nodes）？**
> 假设 3 节点集群中，A 能 ping 通 B，B 能 ping 通 C，但因为宿主机防火墙故障导致 A 和 C 互相收不到心跳。此时在 Gossip 视图中，A 和 C 互相标记对方 `Unreachable`，而 B 认为 A 和 C 都 `Reachable`——没有任何干净的二分切面！Pekko SBR 内置了专门的 **`IndirectlyConnected`** 探测逻辑：当处于这种非对称三角裂痕稳定超过 `stable-after` 时，SBR 会果断将涉及异常观测链路的节点一起 `Down`（必要时 `Down All`），绝不放任半瘫痪的三角拓扑拖垮整个集群的收敛与分片路由。

---

## 5 K8s 云原生集群引导（Pekko Management + Cluster Bootstrap）与生产实战模板

在传统物理机时代，大家习惯在 `application.conf` 里静态写死 `pekko.cluster.seed-nodes = ["pekko://sys@10.0.0.1:2551", ...]`。但在 **Kubernetes** 中，Pod IP 随销毁重建动态变化，且滚动发布时静态 Seed 节点可能同时重启，极易触发**“各自成群（Split Cluster Formation）”**——Pod A 连不上 Seed 于是自己建了一个单节点集群，Pod B 也自己建了一个单节点集群！

Apache Pekko 官方的云原生标准解法是 **`Pekko Management` + `Cluster Bootstrap`**：

1. **服务发现机制（`pekko-discovery`）**：
   - **`kubernetes-api`**：直接通过 Pod 内置 ServiceAccount 调用 K8s API Server 查询匹配 `app=pekko-cdc` 标签的所有 Pod IP（最灵活，无需额外 DNS 缓存等待，需配最小只读 RBAC）；
   - **`pekko-dns`**：通过查询 K8s **Headless Service（`clusterIP: None`）** 的 A/SRV 记录获取所有 Pod IP（零 K8s API 权限依赖，需注意 CoreDNS 几秒级缓存延迟）。
2. **启动防分裂铁律 `required-contact-point-nr`**：
   - 每个新启动的 Pod 会通过管理端口（默认 `8558` 的 `/bootstrap/seed-nodes` HTTP 接口）轮询发现列表里的所有邻居；
   - **只有当发现并连通至少 `required-contact-point-nr` 个候选节点（例如 3 节点集群设为 `2`，5 节点集群设为 `3`），且确认全网尚无已成型集群时，才允许按地址字典序最小的那个节点执行 `joinSelf` 建群**，其余节点随后自动 `join` 它！这就从根源上杜绝了初次启动时的集群分裂。

### 5.1 完整生产级 HOCON 配置（Artery + Phi Accrual + SBR + Bootstrap）

```hocon
pekko {
  actor.provider = "cluster"

  remote.artery {
    transport = tcp
    canonical {
      hostname = ${?POD_IP}
      port = 2551
    }
  }

  cluster {
    # 生产环境彻底禁止使用静态 seed-nodes，全权交给 Cluster Bootstrap
    seed-nodes = []

    # 节点角色声明（按业务拆分，如 capture / worker / api）
    roles = ["worker"]

    # 1. Phi Accrual 故障检测器（针对 K8s 云网络与大堆 JVM 调优）
    failure-detector {
      implementation-class = "org.apache.pekko.remote.PhiAccrualFailureDetector"
      heartbeat-interval = 1s
      threshold = 12.0                  # 云环境放宽至 12.0，防止虚拟网络抖动误报
      acceptable-heartbeat-pause = 5s   # 吸收 5 秒内的 JVM STW GC 或 CPU 抢占
      min-std-deviation = 150ms         # 防止极稳内网下 sigma 过小导致误判
      max-sample-size = 1000
    }

    # 2. 启用开源内置 Split Brain Resolver（SBR）
    downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
    split-brain-resolver {
      # 奇数节点推荐 keep-majority；2 节点或金融级强一致切换为 lease-majority
      active-strategy = keep-majority
      stable-after = 20s
      # 若需按特定核心角色计算多数派，可指定 role = "worker"
      role = ""
      # 如切换 lease-majority 时启用下方租约配置：
      lease-majority {
        lease-implementation = "pekko.coordination.lease.kubernetes"
        release-after = 40s
      }
    }

    # 3. 优雅停机与自愈闭环
    run-coordinated-shutdown-when-down = on
    shutdown-after-unsuccessful-join-seed-nodes = 60s
  }

  coordinated-shutdown.exit-jvm = on

  # 4. Pekko Management + Kubernetes API Cluster Bootstrap
  management {
    http {
      hostname = ${?POD_IP}
      port = 8558
    }
    cluster.bootstrap {
      contact-point-discovery {
        discovery-method = kubernetes-api
        service-name = "pekko-runtime"
        port-name = "management"
        # 必须 >= 初始集群规模的过半数（如 3 节点填 2，防首次启动双脑建群！）
        required-contact-point-nr = 2
        stable-margin = 5s
      }
    }
  }

  discovery.kubernetes-api {
    pod-label-selector = "app=%s"
  }
}
```

### 5.2 Kubernetes 滚动升级与多角色运维守则

在把 Pekko Cluster 部署进 K8s 时，还有三条血泪换来的上线守则：
1. **双节点 + 强制反亲和（`podAntiAffinity`）发布防死锁**：当集群只有 2 个物理 Worker 节点且配置了 `requiredDuringSchedulingIgnoredDuringExecution` 强制反亲和时，Deployment 的升级策略必须设为 `rollingUpdate: { maxUnavailable: 1, maxSurge: 0 }`（否则 K8s 默认先起第 3 个 Pod，却找不到第 3 台机器调度，导致整个滚动发布永久卡死）。
2. **逐个优雅滚动（One-by-One Rolling Update）**：对于 3/5 节点有状态集群，配合 `maxSurge: 1, maxUnavailable: 0` + `readinessProbe`（指向 Pekko Management `/health/ready`，仅当成员状态真正成为 `Up` 时才返回 `200`），能保证只有新 Pod 完全进入 `Up` 并加入分片承载后，K8s 才会向下一个旧 Pod 发送 `SIGTERM` 触发 `CoordinatedShutdown`，实现**零停机、零数据丢失的滚动升级**。
3. **RBAC 最小权限**：若启用 `kubernetes-api` 发现与 `lease-majority` 防脑裂，为 Pod 的 ServiceAccount 仅授予当前 Namespace 下 `pods` 的 `get/list/watch` 权限以及 `coordination.k8s.io/leases` 的 `get/create/update/list` 权限即可。

---

## 小结

Pekko Cluster 用四套严密咬合的分布式协议，在零外部中心依赖的前提下筑起了高可用集群底座：
- **Gossip + 向量时钟 + CRDT 合并** 去除了 ZooKeeper/etcd 运维单点，并用确定性排序替代了高昂的选主投票；
- **成员 6 态单调状态机** 严格刻画了从 `Joining` 到 `Removed` 的演进边界，解释了为何任何 `Unreachable` 都会触发收敛保护；
- **Phi Accrual 故障检测器 + $O(N)$ 心跳环** 用统计学概率与 `acceptable-heartbeat-pause` 优雅包容了云网络和 JVM GC 抖动；
- **内置开源 SBR（尤其是 `keep-majority` 与 `lease-majority`）** 配合 **Cluster Bootstrap** 彻底锁死了脑裂双写与启动分裂风险。

有了坚如磐石的集群成员基座之后，我们如何把百万级有状态业务实体（订单、账户、IoT 设备、数据库同步表）透明打散到几十台机器上运行、自动扩缩容迁移、空闲自动释放内存？又如何在全集群做到亚毫秒级无锁共享元数据？下一篇我们拆开 Pekko 集群之上的四大分布式王牌原语——见[第六篇：集群高级模式](06-cluster-sharding-singleton-and-crdt.md)。
