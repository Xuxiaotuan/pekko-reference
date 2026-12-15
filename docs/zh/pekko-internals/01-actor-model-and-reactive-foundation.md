# Apache Pekko 原理与架构精讲（一）：Actor 模型与响应式哲学——为什么高并发系统需要 Apache Pekko？

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

很多人第一次听说 **Apache Pekko** 时，往往带着三个直白的问题：
1. *它和 Akka 是什么关系？现在学 Pekko 靠谱吗？*
2. *Java 21 都有虚拟线程（Virtual Threads），Go 有 goroutine + channel，为什么还要学 Actor 模型？*
3. *Pekko 到底是 RPC 框架、消息队列，还是微服务框架？它最擅长解决哪类问题？*

第一篇不急着堆砌 API，先把这几个最根本的“第一性问题”彻底讲清，帮你立起学习后续七篇的顶层坐标系。

---

## 1 Apache Pekko 的前世今生与生态版图

2022 年 9 月，Lightbend 将 Akka 2.7+ 的开源协议从 Apache-2.0 变更为商业限制更严的 BSL（Business Source License）。为了守护 JVM 生态中最成熟的分布式 Actor 运行时，社区联合核心贡献者基于 Akka 2.6.x 最后一个 Apache-2.0 版本发起分支，并正式进入 Apache 软件基金会孵化，于 **2024 年 3 月毕业成为 Apache 顶级项目（TLP）——Apache Pekko**。

目前 **Apache Pekko 1.1.x** 已经全面支持 JDK 17/21、Scala 2.13/3 与 Java API，且拥有完整的一体化生态模块：

| 模块家族 | 核心组件 | 解决的工程问题 |
| --- | --- | --- |
| **核心并发内核** | `pekko-actor-typed` | 强类型 Actor、不可变状态机、监督树、定时器与 Dispatcher 调度 |
| **网络与集群** | `pekko-remote` (Artery) / `pekko-cluster-typed` | 无中心 P2P 集群、Gossip 成员管理、Phi Accrual 故障检测与防脑裂 |
| **分布式状态原语** | `pekko-cluster-sharding` / `cluster-tools` / `distributed-data` | 百万级实体透明路由与钝化、集群单例、多分区守护、CRDT 内存同步 |
| **状态持久化与投影** | `pekko-persistence-typed` / `persistence-jdbc` / `pekko-projection` | 事件溯源（EventSourcing）、单行覆盖（DurableState）与 CQRS 读模型 |
| **响应式流与接入** | `pekko-stream` / `pekko-http` / `pekko-grpc` / `pekko-connectors` | 端到端背压流计算、跨节点 `StreamRefs`、流式 HTTP/gRPC 与 Kafka/JDBC 集成 |

---

## 2 并发模型第一性对比：共享内存锁 vs CSP 协程 vs Actor 模型

为什么高并发有状态服务用传统的“线程池 + 锁”写着写着就会变成维护噩梦？看下面这张对比表：

| 对比维度 | 传统共享内存（Java 线程 + 锁 / 虚拟线程） | CSP 模型（Go goroutine + channel） | Actor 模型（Apache Pekko） |
| --- | --- | --- | --- |
| **并发保护手段** | 多个执行流争抢同一块可变内存，靠 `synchronized / Lock / CAS` 互斥 | 执行流匿名，通过**命名 Channel** 传递消息（通常同步阻塞 rendezvous） | **命名实体（ActorRef）**封装私有状态，通过**异步邮箱（Mailbox）**串行处理消息 |
| **锁与死锁风险** | 极高（锁顺序错位、虚假唤醒、CPU 缓存行伪共享 False Sharing） | 较低，但多 Channel 交叉阻塞仍可能死锁 | **Actor 内部零锁**（严格单线程逐条消费邮箱，天然无竞态） |
| **跨机器扩展能力** | 仅限单机 JVM 内存；跨机器必须手动引入 RPC + Redis/DB 分布式锁 | Channel 仅限单进程内存；跨机器同样退回 gRPC + 注册中心 | **天生位置透明（Location Transparency）**：发往本地与远端 Pod 的代码完全一致 |
| **错误传播与容错** | 异常沿调用栈向上炸穿；后台线程静默死掉无人知晓 | `panic` 必须在 goroutine 内手动 `recover`，缺乏标准层次监管 | **原生监督树（Supervision Tree）**：故障自动上报父节点，按策略重启/退避/隔离 |
| **最适合的场景** | 无状态 CRUD Web 服务、阻塞式 I/O 扇出（虚拟线程主场） | 高并发网络代理、网关、基础设施 CLI、单机管道 | **长生命周期、高并发、强状态、跨节点分布式实体系统** |

### 关键辨析：Java 21 虚拟线程会淘汰 Pekko 吗？
**完全不会，两者解决的是不同层面的问题。**
- **虚拟线程（Loom）**解决的是“**单机下用同步写法低成本挂起十万个阻塞 I/O 等待**”——它本质上依然是共享内存模型，跨虚拟线程读写同一对象照样要加锁，且它不提供集群成员管理、分片路由、故障转移、状态持久化与跨节点背压；
- **Apache Pekko**解决的是“**把成千上万个长驻有状态业务实体（如 10,000 张实时同步表、100 万台 IoT 设备影子、百万笔金融风控订单）分布到多台机器上，做到零锁并发、故障自愈、弹性扩缩与按需休眠**”。

---

## 3 Actor 模型的三条核心公理与两大设计哲学

Carl Hewitt（1973）与 Gul Agha 奠定的 Actor 模型极其简洁。一个 Actor 在收到一条消息时，只能做三件原子操作：
1. **向已知的 `ActorRef` 发送有限数量的异步消息**；
2. **创建有限数量的新子 Actor**；
3. **指定处理下一条消息时要切换的新行为（`Behavior`，即状态迁移）**。

```mermaid
flowchart LR
    S1["发送方 Actor A"] -->|"异步非阻塞 ! msg1"| MB["Actor B 邮箱 (Mailbox)"]
    S2["远端节点 Actor C"] -->|"经 Artery TCP ! msg2"| MB
    MB -->|"严格串行每次取 1 条"| ACT["Actor B (封装私有状态)"]
    ACT -->|"1. 发送消息给其他 ActorRef"| OUT1["下游 ActorRef"]
    ACT -->|"2. spawn 子 Actor"| OUT2["Child Actor (纳入监督树)"]
    ACT -->|"3. 返回下一个 Behavior(nextState)"| ACT
```

围绕这三条公理，Pekko 演化出两条深刻影响系统架构的工程哲学：

### 3.1 位置透明性（Location Transparency）
在 Pekko 里，你永远拿不到一个 Actor 实例的直接内存引用，你手里只有一个轻量级、不可变、可序列化的句柄 **`ActorRef[T]`**。
- 当 `orderActor ! Pay(100)` 执行时，调用方**根本不需要知道** `orderActor` 是在同一个 JVM 堆里，还是在 Kubernetes 另一台节点上的某个 Pod 里；
- 所有跨进程通信天然是**异步消息传递**，从语言与类型层面彻底打消了“把远程调用伪装成本地同步函数调用（传统 RPC 的致命幻觉）”带来的级联雪崩。

### 3.2 拥抱失败（“Let It Crash”）与故障隔离舱壁
传统编程习惯在每个函数里层层嵌套 `try/catch` 试图吞掉一切异常，结果往往把对象留在“半损坏的脏状态”里继续运行，酿成更隐蔽的数据污染。

Pekko 借鉴 Erlang OTP 的 **“Let It Crash”** 哲学：
- **把危险操作下沉给专职子 Actor（Error Kernel 模式）**，核心协调者保持极简无状态；
- 当子 Actor 遇到未预期异常时，允许它直接崩溃，交由父 Actor 的 **`SupervisorStrategy`** 决定是 `restart`（丢弃损坏内存、从干净初始状态或 Persistence 重建）、`restartWithBackoff`（指数退避防风暴），还是 `stop`（精准隔离该单个实体，绝不波及同节点其他 9,999 个健康实体）。

---

## 4 什么时候该用 Pekko，什么时候别用？

为了避免“拿着锤子看什么都像钉子”，给你一张最诚实的工程选型判据：

- **Pekko 的绝对主场**：
  - **多实体常驻状态机**：IoT 物联网百万设备数字孪生、游戏服务器房间/玩家实体、实时交易/风控订单状态机、像本仓 `pekko-reference` 这样单源挂接数千上万张表的常驻 CDC 引擎；
  - **去外置重组件的有状态集群**：不想同时维护 ZooKeeper + Kafka + Redis 分布式锁，希望靠纯 JVM 集群原语实现分片、选主、内存广播与背压流控；
  - **高吞吐背压流处理网关**：大文件/实时日志流式解析、多源异步聚合与协议转换（Pekko Streams + HTTP）。
- **不建议硬上 Pekko 的场景**：
  - 简单的无状态增删改查后台管理系统（直接用 Spring Boot / Play / Tapir 更省心）；
  - 批处理离线数仓与复杂多表 SQL 分析（交给 Apache Flink / Spark / StarRocks）。

---

## 小结

第一篇我们厘清了 Apache Pekko 的定位：**它不是“另一个多线程库”，而是基于 Actor 模型与位置透明性构建的分布式有状态计算运行时**。它用“单线程邮箱 + 不可变行为切换”消灭锁，用“监督树”把故障锁在单个实体舱壁内，用“统一异步消息模型”抹平单机与集群边界。

下一篇我们揭开引擎盖，看看一个 Typed Actor 在 JVM 里到底是怎么被调度的——深入拆解 `ActorSystem`、`Mailbox`、`Dispatcher` 与监管树的底层运行机制——见[第二篇：Pekko Actor Typed 内核解剖](02-typed-actor-internals-mailbox-dispatcher.md)。
